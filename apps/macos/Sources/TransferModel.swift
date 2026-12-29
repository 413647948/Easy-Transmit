import Foundation
import Combine

func explanation(_ error: Error) -> String {
    if let failure = error as? TransferError, case let .Failed(detail: detail) = failure {
        return detail
    }
    return error.localizedDescription
}

struct Message: Identifiable {
    enum Content {
        case text(String)
        case file(URL)
        case notice(String)
    }
    let id = UUID()
    let content: Content
    let outgoing: Bool
}

@MainActor
final class TransferModel: ObservableObject {
    enum Phase: String {
        case idle = "未连接"
        case starting = "正在启动"
        case listening = "等待对方连接"
        case connecting = "正在连接"
        case connected = "已连接"
    }

    @Published private(set) var local: LocalSetup?
    @Published private(set) var setupError: String?
    @Published private(set) var devices: [Device] = []
    @Published private(set) var phase = Phase.idle
    @Published private(set) var endpoint = ""
    @Published private(set) var addresses: [String] = []
    @Published private(set) var messages: [Message] = []
    @Published private(set) var sending: TransferEvent?
    @Published private(set) var receiving: TransferEvent?
    @Published private(set) var cancelling = false
    @Published var listen = true
    @Published var bindAddress = "0.0.0.0:7357"
    @Published var remoteAddress = ""
    @Published var draft = ""
    @Published var failure: String?

    private var session: TransferSession?
    private var polling: Task<Void, Never>?

    var peer: Device? { devices.first }
    var active: Bool { phase != .idle }
    var connected: Bool { phase == .connected }

    func prepare() async {
        guard local == nil else { return }
        setupError = nil
        do {
            let setup = try await Task.detached(priority: .userInitiated) {
                try LocalSetup.prepare()
            }.value
            local = setup
            devices = setup.trusted
            refreshAddresses()
        } catch {
            setupError = explanation(error)
        }
    }

    func refreshAddresses() {
        addresses = localAddresses()
    }

    // Only the first remembered device is ever passed to Rust. The sheet calls
    // this after verification; the picker can only select a remembered device.
    func select(_ device: Device) {
        guard !active, let local, device.id != local.device.id else { return }
        if peer?.id != device.id {
            messages.removeAll()
            draft = ""
        }
        devices = [device] + devices.filter { $0.id != device.id }
        local.trusted = devices
    }

    func forget() {
        guard !active, peer != nil else { return }
        devices.removeFirst()
        local?.trusted = devices
        messages.removeAll()
        draft = ""
    }

    func start() {
        guard !active, let local, let peer else { return }
        do {
            session = try TransferSession(identityDir: local.identity.path,
                                          peerCertificate: peer.certificate,
                                          inbox: local.inbox.path,
                                          address: listen ? bindAddress : remoteAddress,
                                          listen: listen)
            phase = listen ? .starting : .connecting
            polling = Task { [weak self] in
                while !Task.isCancelled, self?.active == true {
                    self?.drain()
                    try? await Task.sleep(nanoseconds: 100_000_000)
                }
            }
        } catch {
            failure = explanation(error)
        }
    }

    func disconnect() {
        guard let session else { return }
        polling?.cancel()
        polling = nil
        session.disconnect()
        self.session = nil
        sending = nil
        receiving = nil
        cancelling = false
        phase = .idle
        endpoint = ""
        append(.notice("连接已结束"))
    }

    func sendText() {
        guard connected, let session, !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else { return }
        do {
            try session.sendText(text: draft)
            draft = ""
        } catch {
            failure = explanation(error)
        }
    }

    func sendFile(_ url: URL) {
        guard connected, let session, sending == nil else { return }
        do {
            try session.sendFile(path: url.path)
            sending = TransferEvent(kind: "sending", value: url.path, transferred: 0, total: 0)
        } catch {
            failure = explanation(error)
        }
    }

    func cancelFile() {
        guard sending != nil, !cancelling else { return }
        cancelling = true
        session?.cancelFile()
    }

    private func append(_ content: Message.Content, outgoing: Bool = false) {
        if messages.count >= 100 { messages.removeFirst() }
        messages.append(Message(content: content, outgoing: outgoing))
    }

    private func drain() {
        // Yield to the UI even if the producer continuously fills its queue.
        for _ in 0..<64 {
            guard let event = session?.nextEvent() else { return }
            switch event.kind {
            case "listening":
                phase = .listening
                endpoint = event.value
                refreshAddresses()
            case "connected":
                phase = .connected
                endpoint = event.value
                append(.notice("已与 \(peer?.name ?? "对方") 建立加密连接"))
            case "text", "sent_text":
                append(.text(event.value), outgoing: event.kind == "sent_text")
            case "sending":
                sending = event
            case "receiving":
                receiving = event
            case "sent", "cancelled", "rejected":
                sending = nil
                cancelling = false
                let file = URL(fileURLWithPath: event.value)
                if event.kind == "sent" {
                    append(.file(file), outgoing: true)
                } else {
                    let reason = event.kind == "cancelled" ? "已取消发送" : "对方已有同名文件"
                    append(.notice("\(reason)：\(file.lastPathComponent)"))
                }
            case "received":
                receiving = nil
                append(.file(URL(fileURLWithPath: event.value)))
            case "peer_cancelled":
                receiving = nil
                append(.notice("对方已取消发送"))
            case "error":
                failure = event.value
            case "closed":
                disconnect()
                return
            default:
                break
            }
        }
    }
}
