import Foundation

private func waitFor(_ kind: String, on session: TransferSession) -> TransferEvent {
    let deadline = Date().addingTimeInterval(20)
    while Date() < deadline {
        guard let event = session.nextEvent() else {
            Thread.sleep(forTimeInterval: 0.01)
            continue
        }
        if event.kind == kind { return event }
        precondition(event.kind != "error" && event.kind != "closed", "Expected \(kind), got \(event)")
    }
    fatalError("Timed out waiting for \(kind)")
}

@main
struct SessionSmoke {
    static func main() throws {
        let files = FileManager.default
        let root = files.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? files.removeItem(at: root) }
        let mac = root.appendingPathComponent("mac").path
        let phone = root.appendingPathComponent("phone").path
        let macCode = try localCertificate(identityDir: mac)
        let phoneCode = try localCertificate(identityDir: phone)
        let server = try TransferSession(
            identityDir: mac, peerCertificate: phoneCode, inbox: root.appendingPathComponent("in").path,
            address: "127.0.0.1:0", listen: true
        )
        let child = Process()
        child.executableURL = URL(fileURLWithPath: "/usr/bin/env")
        child.arguments = Array(CommandLine.arguments.dropFirst()) + [
            phone, macCode, root.appendingPathComponent("out").path, waitFor("listening", on: server).value
        ]
        try child.run()
        precondition(waitFor("text", on: server).value == "你好，Swift")
        try server.sendText(text: "你好，Kotlin")
        let source = root.appendingPathComponent("文件 test.bin")
        let data = Data(repeating: 0x93, count: 1_050_000)
        try data.write(to: source)
        try server.sendFile(path: source.path)
        _ = waitFor("sent", on: server)
        let result = try Data(contentsOf: URL(fileURLWithPath: waitFor("received", on: server).value))
        precondition(result == data)
        server.disconnect()
        child.waitUntilExit()
        precondition(child.terminationStatus == 0)
        print("UniFFI Swift ↔ Kotlin round trip passed")
    }
}
