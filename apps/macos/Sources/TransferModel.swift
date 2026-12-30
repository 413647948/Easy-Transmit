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
final class TransferModel: NSObject, ObservableObject, NetServiceDelegate {
    static let transferPort: UInt16 = 7357
    static let defaultBind = "0.0.0.0:\(transferPort)"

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
    @Published private(set) var discoveryUnavailable = false
    @Published var listen = true
    @Published var bindAddress = TransferModel.defaultBind
    @Published var remoteAddress = ""
    @Published var draft = ""
    @Published var failure: String?

    private var session: TransferSession?
    private var polling: Task<Void, Never>?
    private var advertisement: NetService?
    private var outbound: [URL] = []
    private var recoveries = 0
    private var stopping = false
    private var recovery: Task<Void, Never>?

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
            if let peer {
                messages = History.load(from: setup.history, peer: peer.id)
                outbound = Queue.load(from: setup.queue, peer: peer.id)
            }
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
            persistQueue()
            messages = History.load(from: local.history, peer: device.id)
            draft = ""
            outbound = Queue.load(from: local.queue, peer: device.id)
        }
        devices = [device] + devices.filter { $0.id != device.id }
        local.trusted = devices
    }

    func listenAfterPairing(_ phone: Device) {
        guard !active, let local, phone.id != local.device.id else { return }
        select(devices.first { $0.id == phone.id } ?? phone)
        listen = true
        bindAddress = Self.defaultBind
        start()
    }

    func forget() {
        recovery?.cancel()
        recovery = nil
        guard !active, let local, let peer else { return }
        History.remove(from: local.history, peer: peer.id)
        Queue.remove(from: local.queue, peer: peer.id)
        devices.removeFirst()
        local.trusted = devices
        messages = devices.first.map { History.load(from: local.history, peer: $0.id) } ?? []
        draft = ""
        outbound = devices.first.map { Queue.load(from: local.queue, peer: $0.id) } ?? []
    }

    func start() {
        guard !active, let local, let peer else { return }
        stopping = false
        recovery?.cancel()
        recovery = nil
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
        stopping = true
        recovery?.cancel()
        recovery = nil
        recoveries = 0
        endSession(notice: queuedNotice("连接已结束"))
    }

    private func endSession(notice: String?) {
        stopAdvertising()
        polling?.cancel()
        polling = nil
        if let path = sending?.value {
            outbound.insert(URL(fileURLWithPath: path), at: 0)
        }
        session?.disconnect()
        session = nil
        sending = nil
        receiving = nil
        cancelling = false
        persistQueue()
        phase = .idle
        endpoint = ""
        if let notice { append(.notice(notice)) }
    }

    private func queuedNotice(_ prefix: String) -> String {
        outbound.isEmpty && sending == nil ? prefix : "\(prefix)。未完成的文件会在下次连接后续传"
    }

    // Use only the transfer listener's bound port (including an OS-assigned
    // port for :0). Bonjour advertises an existing socket; it must not bind one.
    private func advertiseListener() {
        stopAdvertising()
        guard listen, let local, let suffix = endpoint.split(separator: ":").last,
              let port = UInt16(suffix), port != 0 else { return }
        let name = "Easy-Transmit-" + local.device.id.prefix(16).lowercased()
        let service = NetService(domain: "local.", type: "_easytransmit._tcp.", name: name, port: Int32(port))
        advertisement = service
        service.delegate = self
        service.publish(options: .noAutoRename)
    }

    private func stopAdvertising() {
        advertisement?.delegate = nil
        advertisement?.stop()
        advertisement = nil
        discoveryUnavailable = false
    }

    nonisolated func netService(_ sender: NetService, didNotPublish errorDict: [String: NSNumber]) {
        Task { @MainActor [weak self] in
            guard let self, self.advertisement === sender else { return }
            self.stopAdvertising()
            self.discoveryUnavailable = true
        }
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
        sendFiles([url])
    }

    func sendFiles(_ urls: [URL]) {
        guard peer != nil else {
            failure = "请先选择已配对的设备"
            return
        }
        var accepted = 0
        for url in urls {
            var directory: ObjCBool = false
            guard url.isFileURL,
                  FileManager.default.fileExists(atPath: url.path, isDirectory: &directory),
                  !directory.boolValue else { continue }
            outbound.append(url)
            accepted += 1
        }
        if accepted == 0 {
            failure = "请拖入或选择普通文件，暂不支持文件夹"
            return
        }
        persistQueue()
        if connected {
            pump()
        } else {
            append(.notice("已加入待发送，连接后续传或发送"))
        }
    }

    func cancelFile() {
        guard sending != nil, !cancelling else { return }
        cancelling = true
        outbound.removeAll()
        persistQueue()
        session?.cancelFile()
    }

    private func pump() {
        guard connected, sending == nil, let session, let url = outbound.first else { return }
        outbound.removeFirst()
        sending = TransferEvent(kind: "sending", value: url.path, transferred: 0, total: 0)
        persistQueue()
        do {
            try session.sendFile(path: url.path)
        } catch {
            sending = nil
            failure = explanation(error)
            outbound.insert(url, at: 0)
            persistQueue()
        }
    }

    private func persistQueue() {
        guard let local, let peer else { return }
        var files = outbound
        if let path = sending?.value { files.insert(URL(fileURLWithPath: path), at: 0) }
        Queue.save(files, to: local.queue, peer: peer.id)
    }

    private func append(_ content: Message.Content, outgoing: Bool = false) {
        if messages.count >= History.limit { messages.removeFirst() }
        messages.append(Message(content: content, outgoing: outgoing))
        if case .notice = content { return }
        if let local, let peer { History.save(messages, to: local.history, peer: peer.id) }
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
                advertiseListener()
            case "connected":
                stopAdvertising()
                phase = .connected
                endpoint = event.value
                recoveries = 0
                append(.notice("已与 \(peer?.name ?? "对方") 建立加密连接"))
                pump()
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
                persistQueue()
                if event.kind != "cancelled" { pump() }
            case "received":
                receiving = nil
                append(.file(URL(fileURLWithPath: event.value)))
            case "peer_cancelled":
                receiving = nil
                append(.notice("对方已取消发送"))
            case "error":
                stopAdvertising()
                failure = event.value
            case "closed":
                let interrupted = phase == .connected && !stopping
                endSession(notice: interrupted ? nil : queuedNotice("连接已结束"))
                if interrupted && recoveries < 5 {
                    recoveries += 1
                    phase = listen ? .starting : .connecting
                    append(.notice("连接中断，正在重新连接"))
                    recovery = Task { [weak self] in
                        try? await Task.sleep(nanoseconds: 1_000_000_000)
                        guard let self, !self.stopping, !Task.isCancelled else { return }
                        self.phase = .idle
                        self.start()
                    }
                } else if interrupted {
                    append(.notice(queuedNotice("连接中断，请重新连接")))
                }
                return
            default:
                break
            }
        }
    }
}
