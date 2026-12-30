import Foundation

// Pending outbound paths only. The source files stay where the user chose them.
enum Queue {
    static func load(from directory: URL, peer: String) -> [URL] {
        guard let url = file(in: directory, peer: peer),
              let data = try? Data(contentsOf: url),
              let rows = try? JSONSerialization.jsonObject(with: data) as? [String]
        else { return [] }
        return rows.compactMap { path in
            guard path.hasPrefix("/"), path.utf8.count <= 4096 else { return nil }
            // Missing files are reported and skipped when their turn comes.
            return URL(fileURLWithPath: path)
        }
    }

    static func isSendable(_ url: URL) -> Bool {
        var directory: ObjCBool = false
        return url.isFileURL
            && FileManager.default.fileExists(atPath: url.path, isDirectory: &directory)
            && !directory.boolValue
    }

    static func save(_ files: [URL], to directory: URL, peer: String) {
        guard let url = file(in: directory, peer: peer) else { return }
        do {
            if files.isEmpty {
                try? FileManager.default.removeItem(at: url)
                return
            }
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                                    attributes: [.posixPermissions: 0o700])
            let data = try JSONSerialization.data(withJSONObject: files.map(\.path))
            try data.write(to: url, options: .atomic)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
        } catch {
            // A failed queue write must not interrupt the current transfer.
        }
    }

    static func remove(from directory: URL, peer: String) {
        guard let url = file(in: directory, peer: peer) else { return }
        try? FileManager.default.removeItem(at: url)
    }

    private static func file(in directory: URL, peer: String) -> URL? {
        guard peer.count == 64, peer.allSatisfy(\.isHexDigit) else { return nil }
        return directory.appendingPathComponent("\(peer).json")
    }
}
