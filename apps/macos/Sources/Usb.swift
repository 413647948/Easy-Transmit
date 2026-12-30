import Foundation

// USB goes through `adb reverse`: the phone dials its own loopback address and
// adb carries the same encrypted session to this Mac.
enum Usb {
    static let host = "127.0.0.1"
    static let address = "\(host):7357"
    // Serial, so closing an old tunnel can never remove a newer one.
    private static let worker = DispatchQueue(label: "easy-transmit.usb")

    static func open(_ ports: [UInt16]) async throws -> UsbLink {
        try await withCheckedThrowingContinuation { continuation in
            worker.async {
                continuation.resume(with: Result { try UsbLink(ports: ports) })
            }
        }
    }

    static func close(_ link: UsbLink?) {
        guard let link else { return }
        worker.async { link.shutdown() }
    }

    /// Wait for pending cleanup before the process exits.
    static func flush() {
        worker.sync {}
    }
}
