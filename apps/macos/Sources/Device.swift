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
    let device: Device

    static func prepare() throws -> LocalSetup {
        let files = FileManager.default
        let support = try files.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                    appropriateFor: nil, create: true)
        let root = support.appendingPathComponent("Easy-Transmit", isDirectory: true)
        let identity = root.appendingPathComponent("Identity", isDirectory: true)
        let inbox = root.appendingPathComponent("Inbox", isDirectory: true)
        for directory in [root, inbox] {
            try files.createDirectory(at: directory, withIntermediateDirectories: true,
                                      attributes: [.posixPermissions: 0o700])
        }
        // Rust owns creation of the identity directory and its private key.
        let code = try localCertificate(identityDir: identity.path)
        return try LocalSetup(identity: identity, inbox: inbox,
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

func localAddresses() -> [String] {
    var head: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&head) == 0, let first = head else { return [] }
    defer { freeifaddrs(first) }

    var addresses: [String] = []
    var cursor = head
    while let current = cursor {
        let interface = current.pointee
        cursor = interface.ifa_next
        guard interface.ifa_flags & UInt32(IFF_UP) != 0,
              interface.ifa_flags & UInt32(IFF_LOOPBACK) == 0,
              let address = interface.ifa_addr, Int32(address.pointee.sa_family) == AF_INET
        else { continue }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        if getnameinfo(address, socklen_t(address.pointee.sa_len), &host, socklen_t(host.count),
                       nil, 0, NI_NUMERICHOST) == 0 {
            addresses.append(String(cString: host))
        }
    }
    return addresses
}
