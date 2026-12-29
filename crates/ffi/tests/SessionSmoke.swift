import Foundation

private func waitFor(_ kind: String, next: () -> TransferEvent?) -> TransferEvent {
    let deadline = Date().addingTimeInterval(20)
    while Date() < deadline {
        guard let event = next() else {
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
        _ = try localCertificate(identityDir: mac)
        let phoneCode = try localCertificate(identityDir: phone)
        let pairing = try PairingHost(identityDir: mac, address: "127.0.0.1:0")
        _ = waitFor("listening", next: pairing.nextEvent)
        let child = Process()
        child.executableURL = URL(fileURLWithPath: "/usr/bin/env")
        child.arguments = Array(CommandLine.arguments.dropFirst()) + [
            phone, root.appendingPathComponent("out").path
        ]
        let pipe = Pipe()
        child.standardInput = pipe
        try child.run()
        // Use a dynamic port for the test to avoid colliding with a real listener.
        let server = try TransferSession(
            identityDir: mac, peerCertificate: phoneCode, inbox: root.appendingPathComponent("in").path,
            address: "127.0.0.1:0", listen: true
        )
        let address = waitFor("listening", next: server.nextEvent).value
        let port = UInt16(address.split(separator: ":").last!)!
        let qr = try pairing.invitation(host: "127.0.0.1", transferPort: port)
        pipe.fileHandleForWriting.write(Data((qr + "\n").utf8))
        precondition(waitFor("request", next: pairing.nextEvent).value == phoneCode)
        pairing.respond(allow: true)
        precondition(waitFor("paired", next: pairing.nextEvent).value == phoneCode)
        pipe.fileHandleForWriting.write(Data("ready\n".utf8))
        precondition(waitFor("text", next: server.nextEvent).value == "你好，Swift")
        try server.sendText(text: "你好，Kotlin")
        let source = root.appendingPathComponent("文件 test.bin")
        let data = Data(repeating: 0x93, count: 1_050_000)
        try data.write(to: source)
        try server.sendFile(path: source.path)
        _ = waitFor("sent", next: server.nextEvent)
        let result = try Data(contentsOf: URL(fileURLWithPath: waitFor("received", next: server.nextEvent).value))
        precondition(result == data)
        server.disconnect()
        child.waitUntilExit()
        precondition(child.terminationStatus == 0)
        print("UniFFI Swift ↔ Kotlin round trip passed")
    }
}
