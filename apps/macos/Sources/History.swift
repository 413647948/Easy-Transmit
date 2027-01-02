import Foundation

// Local transcript only. Notices stay in memory; files keep the path shown in the conversation.
enum History {
    static let limit = 100

    static func load(from directory: URL, peer: String) -> [Message] {
        guard let url = file(in: directory, peer: peer),
              let data = try? Data(contentsOf: url),
              let rows = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]]
        else { return [] }
        return rows.suffix(limit).compactMap(message)
    }

    static func save(_ messages: [Message], to directory: URL, peer: String) {
        guard let url = file(in: directory, peer: peer) else { return }
        let rows: [[String: Any]] = messages.suffix(limit).compactMap { message in
            switch message.content {
            case .text(let text):
                return ["kind": "text", "text": text, "outgoing": message.outgoing]
            case .file(let path):
                return ["kind": "file", "path": path.path, "outgoing": message.outgoing]
            case .notice:
                return nil
            }
        }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                                    attributes: [.posixPermissions: 0o700])
            let data = try JSONSerialization.data(withJSONObject: rows)
            try data.write(to: url, options: .atomic)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
        } catch {
            // History is best-effort. A failed write must not interrupt a transfer.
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

    private static func message(_ row: [String: Any]) -> Message? {
        let outgoing = row["outgoing"] as? Bool ?? false
        switch row["kind"] as? String {
        case "text":
            guard let text = row["text"] as? String, !text.isEmpty, text.utf8.count <= 256 * 1024
            else { return nil }
            return Message(content: .text(text), outgoing: outgoing)
        case "file":
            guard let path = row["path"] as? String, path.hasPrefix("/"), path.utf8.count <= 4096
            else { return nil }
            return Message(content: .file(URL(fileURLWithPath: path)), outgoing: outgoing)
        default:
            return nil
        }
    }
}
