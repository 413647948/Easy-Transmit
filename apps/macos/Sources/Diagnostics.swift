import Foundation

// Recent diagnostic lines in two rotating files. Never pass chat text, file
// contents or names, keys, or invitations.
enum Diagnostics {
    private static let limit = 512 * 1024
    private static let queue = DispatchQueue(label: "easy-transmit.diagnostics")
    private static let directory: URL? = FileManager.default
        .urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
        .appendingPathComponent("Easy-Transmit/Logs", isDirectory: true)
    private static let formatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        formatter.timeZone = .current
        return formatter
    }()
    private static let secrets = try? NSRegularExpression(
        pattern: #"ET1\|\S+|[A-Za-z0-9+/=_-]{80,}"#)

    static func info(_ area: String, _ message: String) {
        write(Date(), "I", area, message)
    }

    static func warn(_ area: String, _ message: String) {
        write(Date(), "W", area, message)
    }

    /// Collect what the transport recorded.
    static func drain() {
        for line in takeDiagnostics() {
            write(Date(timeIntervalSince1970: Double(line.timeMs) / 1000),
                  line.warning ? "W" : "I", line.area, line.message)
        }
    }

    static func redact(_ text: String) -> String {
        let flat = text.replacingOccurrences(of: "\n", with: " ")
        guard let secrets else { return flat }
        return secrets.stringByReplacingMatches(
            in: flat, range: NSRange(flat.startIndex..., in: flat), withTemplate: "[redacted]")
    }

    private static func write(_ date: Date, _ level: String, _ area: String, _ message: String) {
        queue.async {
            guard let directory else { return }
            let files = FileManager.default
            let current = directory.appendingPathComponent("current.log")
            let previous = directory.appendingPathComponent("previous.log")
            let line = "\(formatter.string(from: date)) \(level) [\(area)] \(redact(message))\n"
            try? files.createDirectory(at: directory, withIntermediateDirectories: true,
                                       attributes: [.posixPermissions: 0o700])
            let size = (try? files.attributesOfItem(atPath: current.path)[.size] as? Int) ?? 0
            if size > limit {
                try? files.removeItem(at: previous)
                try? files.moveItem(at: current, to: previous)
            }
            if !files.fileExists(atPath: current.path) {
                files.createFile(atPath: current.path, contents: nil,
                                 attributes: [.posixPermissions: 0o600])
            }
            guard let handle = try? FileHandle(forWritingTo: current) else { return }
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: Data(line.utf8))
        }
    }

    static var header: String {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String ?? "?"
        return "Easy-Transmit \(version) (\(build)) · macOS \(ProcessInfo.processInfo.operatingSystemVersionString)"
    }

    static func export(to url: URL, summary: String) throws {
        drain()
        let body: String = queue.sync {
            guard let directory else { return "" }
            return ["previous.log", "current.log"].compactMap {
                try? String(contentsOf: directory.appendingPathComponent($0), encoding: .utf8)
            }.joined()
        }
        let text = "\(header)\n\(summary)\n\n\(body)"
        try Data(text.utf8).write(to: url, options: .atomic)
    }

    static func flush() {
        drain()
        queue.sync {}
    }
}
