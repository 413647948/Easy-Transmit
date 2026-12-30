import Darwin
import Foundation

struct Device: Identifiable {
    let name: String
    let certificate: String
    let id: String  // Full fingerprint, never the abbreviated display label.

    init(name: String, certificate: String) throws {
        self.name = name
        self.certificate = certificate
        id = try peerFingerprint(certificate: certificate)
    }

    var label: String { "\(name) · \(id.prefix(8))" }
}

struct LocalSetup {
    let identity: URL
    let inbox: URL
    let history: URL
    let queue: URL
    let device: Device

    static func prepare() throws -> LocalSetup {
        let files = FileManager.default
        let support = try files.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                    appropriateFor: nil, create: true)
        let root = support.appendingPathComponent("Easy-Transmit", isDirectory: true)
        let identity = root.appendingPathComponent("Identity", isDirectory: true)
        let inbox = root.appendingPathComponent("Inbox", isDirectory: true)
        let history = root.appendingPathComponent("History", isDirectory: true)
        let queue = root.appendingPathComponent("Queue", isDirectory: true)
        for directory in [root, inbox, history, queue] {
            try files.createDirectory(at: directory, withIntermediateDirectories: true,
                                      attributes: [.posixPermissions: 0o700])
        }
        // Rust owns creation of the identity directory and its private key.
        let code = try localCertificate(identityDir: identity.path)
        return try LocalSetup(identity: identity, inbox: inbox, history: history, queue: queue,
                              device: Device(name: "本机", certificate: code))
    }

    // Keep public certificates scoped to this identity. Recompute the fingerprint
    // instead of trusting a separate, potentially stale display value.
    var trusted: [Device] {
        get {
            let entries = UserDefaults.standard.array(forKey: device.id) as? [[String: String]]
            return (entries ?? []).compactMap { entry in
                guard let name = entry["name"], let code = entry["certificate"] else { return nil }
                return try? Device(name: name, certificate: code)
            }
        }
        nonmutating set {
            let entries = newValue.map { ["name": $0.name, "certificate": $0.certificate] }
            UserDefaults.standard.set(entries, forKey: device.id)
        }
    }
}

// Match the invitation parser's private and link-local IPv4 ranges. Unlike
// the loopback test client, another device cannot connect to 127.0.0.1.
func isPairingAddress(_ address: String) -> Bool {
    let octets = address.split(separator: ".", omittingEmptySubsequences: false).map { UInt8($0) }
    guard octets.count == 4, let first = octets[0], let second = octets[1],
          octets[2] != nil, octets[3] != nil else { return false }
    return first == 10 || (first == 172 && (16...31).contains(second))
        || (first == 192 && second == 168) || (first == 169 && second == 254)
}

func localAddresses() -> [String] {
    var head: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&head) == 0, let first = head else { return [] }
    defer { freeifaddrs(first) }

    // Prefer Wi-Fi/Ethernet over bridges, retaining the latter for e.g. Internet Sharing.
    var preferred: [String] = []
    var other: [String] = []
    var cursor = head
    while let current = cursor {
        let interface = current.pointee
        cursor = interface.ifa_next
        guard interface.ifa_flags & UInt32(IFF_UP) != 0,
              interface.ifa_flags & UInt32(IFF_RUNNING) != 0,
              interface.ifa_flags & UInt32(IFF_LOOPBACK | IFF_POINTOPOINT) == 0,
              let address = interface.ifa_addr, Int32(address.pointee.sa_family) == AF_INET
        else { continue }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        if getnameinfo(address, socklen_t(address.pointee.sa_len), &host, socklen_t(host.count),
                       nil, 0, NI_NUMERICHOST) == 0 {
            let ip = String(cString: host)
            guard let octet = ip.split(separator: ".").first.flatMap({ UInt8($0) }),
                  (1...223).contains(octet), octet != 127,
                  !preferred.contains(ip), !other.contains(ip) else { continue }
            if String(cString: interface.ifa_name).hasPrefix("en") {
                preferred.append(ip)
            } else {
                other.append(ip)
            }
        }
    }
    return preferred + other
}
