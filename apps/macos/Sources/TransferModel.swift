import Foundation
import Combine
import Network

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
    static let maxRecoveries = 6

    enum Phase: String {
        case idle = "未连接"
        case starting = "正在启动"
        case listening = "等待手机连接"
        case connecting = "正在连接"
        case recovering = "连接中断，正在恢复"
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
    // The head of the queue is the file in flight, if any. It stays queued
    // until the peer confirms it or the user cancels.
    @Published private(set) var outbound: [URL] = [] {
        didSet { persistQueue() }
    }
    @Published private(set) var usbDevice: String?
    @Published var listen = true
    @Published var usb = false
    @Published var bindAddress = TransferModel.defaultBind
    @Published var remoteAddress = ""
    @Published var draft = ""
    @Published var failure: String?

    private var session: TransferSession?
    private var polling: Task<Void, Never>?
    private var advertisement: NetService?
    private var recoveries = 0
    private var recovering = false
    private var connectedAt = Date()
    private var recovery: Task<Void, Never>?
    private var recoveryError: String?
    private var usbLink: UsbLink?
    private var usbSetup: Task<Void, Never>?
    private var pathMonitor: NWPathMonitor?
    private var standby: Task<Void, Never>?

    var peer: Device? { devices.first }
    var active: Bool { phase != .idle }
    var connected: Bool { phase == .connected }
    /// Waiting on the LAN for the paired phone. Nothing is in progress yet.
    var standingBy: Bool { listen && !usb && (phase == .starting || phase == .listening || phase == .recovering) }
    var waiting: Int { max(0, outbound.count - (sending == nil ? 0 : 1)) }
    var nextFile: URL? { waiting > 0 ? outbound[outbound.count - waiting] : nil }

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
            watchNetwork()
            standBy()
        } catch {
            setupError = explanation(error)
        }
    }

    func refreshAddresses() {
        let current = localAddresses()
        if current != addresses { addresses = current }
    }

    // Follow the Mac onto a phone's hotspot without asking for a refresh.
    private func watchNetwork() {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] _ in
            MainActor.assumeIsolated { self?.networkChanged() }
        }
        monitor.start(queue: .main)
        pathMonitor = monitor
    }

    private func networkChanged() {
        let before = addresses
        refreshAddresses()
        guard before != addresses else { return }
        if !active, standby == nil, waitingForNetwork { standBy() }
    }

    private var waitingForNetwork = false
    private var automatic = false

    /// Accept the paired phone whenever the app is open.
    private func standBy(after delay: UInt64 = 0) {
        standby?.cancel()
        standby = nil
        guard !active, peer != nil, listen, !usb else { return }
        if delay == 0 {
            open(quietly: true)
            return
        }
        standby = Task { [weak self] in
            try? await Task.sleep(nanoseconds: delay * 1_000_000_000)
            guard let self, !Task.isCancelled else { return }
            self.standby = nil
            self.standBy()
        }
    }

    // Only the first remembered device is ever passed to Rust. The sheet calls
    // this after verification; the picker can only select a remembered device.
    func select(_ device: Device) {
        guard !active || standingBy, let local, device.id != local.device.id else { return }
        if standingBy, peer?.id != device.id { leaveStandby() }
        defer { standBy() }
        if peer?.id != device.id {
            messages = History.load(from: local.history, peer: device.id)
            draft = ""
            outbound = Queue.load(from: local.queue, peer: device.id)
        }
        devices = [device] + devices.filter { $0.id != device.id }
        local.trusted = devices
    }

    func leaveStandby() {
        standby?.cancel()
        standby = nil
        waitingForNetwork = false
        guard standingBy else { return }
        recovery?.cancel()
        recovery = nil
        recovering = false
        recoveryError = nil
        endSession()
    }

    func resumeStandby() {
        standBy()
    }

    func listenAfterPairing(_ phone: Device, overUsb: Bool) {
        leaveStandby()
        guard !active, let local, phone.id != local.device.id else { return }
        select(devices.first { $0.id == phone.id } ?? phone)
        listen = true
        usb = overUsb
        if !overUsb { bindAddress = Self.defaultBind }
        start()
    }

    func forget() {
        leaveStandby()
        guard !active, let local, let peer else { return }
        defer { standBy() }
        History.remove(from: local.history, peer: peer.id)
        Queue.remove(from: local.queue, peer: peer.id)
        devices.removeFirst()
        local.trusted = devices
        messages = devices.first.map { History.load(from: local.history, peer: $0.id) } ?? []
        draft = ""
        outbound = devices.first.map { Queue.load(from: local.queue, peer: $0.id) } ?? []
    }

    func start() {
        guard !active else { return }
        standby?.cancel()
        standby = nil
        recoveries = 0
        recovering = false
        recoveryError = nil
        open()
    }

    private func open(quietly: Bool = false) {
        guard let local, let peer else { return }
        automatic = quietly
        if quietly {
            recoveries = 0
            recovering = false
            recoveryError = nil
        }
        waitingForNetwork = false
        let address = listen ? (usb ? Usb.address : bindAddress) : remoteAddress
        do {
            session = try TransferSession(identityDir: local.identity.path,
                                          peerCertificate: peer.certificate,
                                          inbox: local.inbox.path,
                                          address: address,
                                          listen: listen)
            phase = listen ? .starting : .connecting
            polling = Task { [weak self] in
                while !Task.isCancelled, self?.active == true {
                    self?.drain()
                    try? await Task.sleep(nanoseconds: 100_000_000)
                }
            }
        } catch {
            phase = .idle
            recovering = false
            failure = explanation(error)
        }
    }

    func disconnect() {
        standby?.cancel()
        standby = nil
        waitingForNetwork = false
        guard active else { return }
        recovery?.cancel()
        recovery = nil
        recovering = false
        endSession()
        append(.notice(queuedNotice("连接已结束")))
    }

    func shutdown() {
        pathMonitor?.cancel()
        pathMonitor = nil
        disconnect()
        Usb.flush()
    }

    private func endSession() {
        stopAdvertising()
        polling?.cancel()
        polling = nil
        usbSetup?.cancel()
        usbSetup = nil
        Usb.close(usbLink)
        usbLink = nil
        usbDevice = nil
        session?.disconnect()
        session = nil
        // A file the user already cancelled must not come back later.
        if cancelling, sending != nil, !outbound.isEmpty { outbound.removeFirst() }
        sending = nil
        receiving = nil
        cancelling = false
        phase = .idle
        endpoint = ""
    }

    private func queuedNotice(_ prefix: String) -> String {
        outbound.isEmpty ? prefix : "\(prefix)。未发完的文件会在下次连接后继续"
    }

    private func openUsb() {
        usbSetup = Task { [weak self] in
            do {
                let link = try await Usb.open([Self.transferPort])
                guard let self, !Task.isCancelled else {
                    Usb.close(link)
                    return
                }
                self.usbLink = link
                self.usbDevice = link.model()
                if self.phase == .starting { self.phase = .listening }
            } catch {
                guard let self, !Task.isCancelled, !self.connected else { return }
                self.recoveryError = explanation(error)
                self.sessionEnded(interrupted: false)
            }
        }
    }

    private func sessionEnded(interrupted: Bool) {
        let wasConnected = connected
        // Only a session that held up earns a fresh retry budget, so a fault
        // that recurs right after every reconnect cannot loop forever.
        if wasConnected, Date().timeIntervalSince(connectedAt) > 30 { recoveries = 0 }
        let retry = wasConnected ? interrupted : recovering
        endSession()
        if listen, !usb, wasConnected || recovering, !(retry && recoveries < Self.maxRecoveries) {
            // The phone left or stayed away; be ready when it comes back.
            if !retry, let recoveryError { failure = recoveryError }
            recovering = false
            recoveries = 0
            recoveryError = nil
            append(.notice(queuedNotice("连接已结束，等待手机重新连接")))
            standBy(after: 1)
            return
        }
        guard retry, recoveries < Self.maxRecoveries else {
            if automatic, !wasConnected, recoveryError != nil {
                // Another program may hold the port. Retry when the network changes.
                waitingForNetwork = true
                append(.notice("暂时无法等待手机连接：\(recoveryError ?? "")"))
                recovering = false
                recoveryError = nil
                return
            }
            if retry || recoveryError != nil {
                failure = recoveryError ?? "连接多次中断，请检查网络后重新连接"
            }
            recovering = false
            recoveryError = nil
            append(.notice(queuedNotice("连接已结束")))
            return
        }
        if !recovering { append(.notice("连接意外中断，正在自动恢复")) }
        recovering = true
        recoveryError = nil
        recoveries += 1
        phase = .recovering
        let delay = UInt64(min(1 << (recoveries - 1), 15))
        recovery = Task { [weak self] in
            try? await Task.sleep(nanoseconds: delay * 1_000_000_000)
            guard let self, !Task.isCancelled else { return }
            self.recovery = nil
            self.open()
        }
    }

    // Use only the transfer listener's bound port (including an OS-assigned
    // port for :0). Bonjour advertises an existing socket; it must not bind one.
    private func advertiseListener() {
        stopAdvertising()
        guard listen, !usb, let local, let suffix = endpoint.split(separator: ":").last,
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
        let accepted = urls.filter(Queue.isSendable)
        guard !accepted.isEmpty else {
            failure = "请拖入或选择普通文件，暂不支持文件夹"
            return
        }
        outbound.append(contentsOf: accepted)
        pump()
        if !active { standBy() }
    }

    func cancelFile() {
        guard sending != nil, !cancelling else { return }
        cancelling = true
        outbound = Array(outbound.prefix(1))
        session?.cancelFile()
    }

    func clearQueue() {
        outbound = sending == nil ? [] : Array(outbound.prefix(1))
    }

    private func pump() {
        guard connected, sending == nil, let session else { return }
        while let url = outbound.first {
            guard Queue.isSendable(url) else {
                outbound.removeFirst()
                append(.notice("找不到文件，已跳过：\(url.lastPathComponent)"))
                continue
            }
            do {
                try session.sendFile(path: url.path)
                sending = TransferEvent(kind: "sending", value: url.path, transferred: 0, total: 0)
            } catch {
                // The link is going down; the file stays queued for the next session.
            }
            return
        }
    }

    private func persistQueue() {
        guard let local, let peer else { return }
        Queue.save(outbound, to: local.queue, peer: peer.id)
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
                endpoint = event.value
                if usb {
                    openUsb()
                } else {
                    phase = .listening
                    refreshAddresses()
                    advertiseListener()
                }
            case "connected":
                stopAdvertising()
                phase = .connected
                endpoint = usb ? "USB" : event.value
                connectedAt = Date()
                recovering = false
                append(.notice("已与 \(peer?.name ?? "对方") 建立加密连接"))
                pump()
            case "text", "sent_text":
                append(.text(event.value), outgoing: event.kind == "sent_text")
            case "sending":
                if sending != nil { sending = event }
            case "receiving":
                receiving = event
            case "sent", "cancelled", "rejected", "failed":
                sending = nil
                cancelling = false
                if !outbound.isEmpty { outbound.removeFirst() }
                let file = URL(fileURLWithPath: event.value)
                switch event.kind {
                case "sent":
                    recoveries = 0
                    append(.file(file), outgoing: true)
                case "cancelled": append(.notice("已取消发送：\(file.lastPathComponent)"))
                case "failed": append(.notice("无法读取文件或文件名不受支持，已跳过：\(file.lastPathComponent)"))
                default: append(.notice("对方已有同名文件：\(file.lastPathComponent)"))
                }
                pump()
            case "received":
                recoveries = 0
                receiving = nil
                append(.file(URL(fileURLWithPath: event.value)))
            case "peer_cancelled":
                receiving = nil
                append(.notice("对方已取消发送"))
            case "error":
                stopAdvertising()
                recoveryError = event.value
            case "closed":
                sessionEnded(interrupted: event.value == "interrupted")
                return
            default:
                break
            }
        }
    }
}
