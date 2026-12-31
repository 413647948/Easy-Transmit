import AppKit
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

/// Things worth announcing outside the main window.
enum Activity {
    case connected
    case text(String)
    case received(URL)
    case sent(URL)
    case queued(Int)
    case problem(String)
}

@MainActor
final class TransferModel: NSObject, ObservableObject, NetServiceDelegate {
    static let transferPort: UInt16 = 7357
    static let defaultBind = "0.0.0.0:\(transferPort)"

    enum Phase: String {
        case idle = "未连接"
        case starting = "正在准备"
        case listening = "等待手机连接"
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
    @Published private(set) var usb = false
    /// Why the listener could not start. Shown inline while retrying.
    @Published private(set) var problem: String?
    @Published var bindAddress = TransferModel.defaultBind
    @Published var draft = ""
    @Published var failure: String?
    @Published var showSettings = false
    @Published var islandEnabled = UserDefaults.standard.object(forKey: "island") as? Bool ?? true {
        didSet { UserDefaults.standard.set(islandEnabled, forKey: "island") }
    }
    @Published var clipboardSharing = UserDefaults.standard.bool(forKey: "clipboard") {
        didSet {
            UserDefaults.standard.set(clipboardSharing, forKey: "clipboard")
            Diagnostics.info("clipboard", clipboardSharing ? "sharing on" : "sharing off")
            if clipboardSharing { publishClipboard(force: true) }
        }
    }
    let activity = PassthroughSubject<Activity, Never>()
    private var preparing = false
    private var early: [URL] = []

    private var session: TransferSession?
    private var polling: Task<Void, Never>?
    private var advertisement: NetService?
    private var advertised = false
    private var failures = 0
    private var connectedAt = Date()
    private var retry: Task<Void, Never>?
    private var lastError: String?
    private var usbLink: UsbLink?
    private var usbSetup: Task<Void, Never>?
    private var pathMonitor: NWPathMonitor?
    private var clipboardWatch: Task<Void, Never>?
    private var lastClipboard = ""
    private var applyingClipboard = false
    private var clipboardCount = NSPasteboard.general.changeCount
    private var pairing = false

    var peer: Device? { devices.first }
    var active: Bool { phase != .idle }
    var connected: Bool { phase == .connected }
    var waiting: Int { max(0, outbound.count - (sending == nil ? 0 : 1)) }
    var nextFile: URL? { waiting > 0 ? outbound[outbound.count - waiting] : nil }

    /// The port phones should dial, honouring a custom address.
    var port: UInt16 {
        let bound = phase == .listening && !usb ? endpoint : bindAddress
        return bound.split(separator: ":").last.flatMap { UInt16($0) }.flatMap { $0 == 0 ? nil : $0 }
            ?? Self.transferPort
    }

    func prepare() async {
        guard local == nil, !preparing else { return }
        preparing = true
        defer { preparing = false }
        setupError = nil
        Diagnostics.info("app", "started \(Diagnostics.header)")
        do {
            let setup = try await Task.detached(priority: .userInitiated) {
                try LocalSetup.prepare()
            }.value
            local = setup
            devices = setup.trusted
            Diagnostics.info("app", "identity ready, \(devices.count) paired devices")
            if let peer {
                messages = History.load(from: setup.history, peer: peer.id)
                outbound = Queue.load(from: setup.queue, peer: peer.id)
            }
            refreshAddresses()
            watchNetwork()
            resume()
            if !early.isEmpty {
                let files = early
                early = []
                deliver(files)
            }
        } catch {
            Diagnostics.warn("app", "setup failed: \(error)")
            setupError = explanation(error)
        }
    }

    func refreshAddresses() {
        let current = localAddresses()
        if current != addresses {
            addresses = current
            Diagnostics.info("network", "local addresses: \(current.joined(separator: ", "))")
        }
    }

    // Follow the Mac onto a phone's hotspot without asking for a refresh.
    private func watchNetwork() {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            var names: [String] = []
            for interface in path.availableInterfaces where !names.contains(interface.name) {
                names.append(interface.name)
            }
            let summary = "\(path.status) \(names.joined(separator: ","))"
            MainActor.assumeIsolated {
                Diagnostics.info("network", "path \(summary)")
                self?.refreshAddresses()
                if let self, !self.active, self.problem != nil { self.resume() }
            }
        }
        monitor.start(queue: .main)
        pathMonitor = monitor
    }

    /// Accept the paired phone whenever the app is open.
    func resume() {
        guard !active, !pairing, peer != nil else { return }
        failures = 0
        problem = nil
        open()
    }

    func reconnect() {
        Diagnostics.info("app", "reconnect requested")
        stop()
        resume()
    }

    func setUsb(_ enabled: Bool) {
        guard enabled != usb else { return }
        Diagnostics.info("app", "usb mode \(enabled)")
        stop()
        usb = enabled
        resume()
    }

    func beginPairing() {
        pairing = true
        stop()
    }

    func endPairing() {
        if pairing { Diagnostics.info("pairing", "sheet closed without pairing") }
        pairing = false
        resume()
    }

    // Only the first remembered device is ever passed to Rust.
    func select(_ device: Device) {
        guard let local, device.id != local.device.id else { return }
        if peer?.id != device.id {
            stop()
            messages = History.load(from: local.history, peer: device.id)
            draft = ""
            outbound = Queue.load(from: local.queue, peer: device.id)
        }
        devices = [device] + devices.filter { $0.id != device.id }
        local.trusted = devices
        resume()
    }

    func listenAfterPairing(_ phone: Device, overUsb: Bool) {
        guard let local, phone.id != local.device.id else { return }
        Diagnostics.info("pairing", "saved device \(phone.id.prefix(8)) usb=\(overUsb)")
        stop()
        usb = overUsb
        pairing = false
        select(devices.first { $0.id == phone.id } ?? phone)
        resume()
    }

    func forget() {
        guard let local, let peer else { return }
        Diagnostics.info("app", "forgot device \(peer.id.prefix(8))")
        stop()
        History.remove(from: local.history, peer: peer.id)
        Queue.remove(from: local.queue, peer: peer.id)
        devices.removeFirst()
        local.trusted = devices
        messages = devices.first.map { History.load(from: local.history, peer: $0.id) } ?? []
        draft = ""
        outbound = devices.first.map { Queue.load(from: local.queue, peer: $0.id) } ?? []
        resume()
    }

    private func open() {
        retry?.cancel()
        retry = nil
        guard let local, let peer else { return }
        lastError = nil
        do {
            session = try TransferSession(identityDir: local.identity.path,
                                          peerCertificate: peer.certificate,
                                          inbox: local.inbox.path,
                                          address: usb ? Usb.address : bindAddress,
                                          listen: true)
            if phase != .recovering { phase = .starting }
            polling = Task { [weak self] in
                while !Task.isCancelled, self?.session != nil {
                    self?.drain()
                    try? await Task.sleep(nanoseconds: 100_000_000)
                }
            }
        } catch {
            lastError = explanation(error)
            Diagnostics.warn("session", "cannot open: \(explanation(error))")
            sessionEnded(interrupted: false)
        }
    }

    private func stop() {
        retry?.cancel()
        retry = nil
        endSession()
        phase = .idle
        problem = nil
    }

    func shutdown() {
        if pathMonitor != nil { Diagnostics.info("app", "shutting down") }
        pathMonitor?.cancel()
        pathMonitor = nil
        stop()
        Usb.flush()
        Diagnostics.flush()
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
        endpoint = ""
    }

    private func queuedNotice(_ prefix: String) -> String {
        outbound.isEmpty ? prefix : "\(prefix)。未发完的文件会在连接后继续"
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
                self.problem = nil
                if !self.connected { self.phase = .listening }
            } catch {
                guard let self, !Task.isCancelled, !self.connected else { return }
                self.lastError = explanation(error)
                self.sessionEnded(interrupted: false)
            }
        }
    }

    // The listener always comes back; failures only slow the retries down.
    private func sessionEnded(interrupted: Bool) {
        let wasConnected = connected
        let error = lastError
        lastError = nil
        endSession()
        Diagnostics.drain()
        var delay: UInt64 = 0
        if wasConnected {
            if Date().timeIntervalSince(connectedAt) > 30 { failures = 0 }
            if interrupted || error != nil {
                failures += 1
                append(.notice(queuedNotice(error ?? "连接中断，正在等待手机重新连接")))
                phase = .recovering
                if failures > 1 { delay = UInt64(min(1 << min(failures - 1, 2), 4)) }
            } else {
                failures = 0
                append(.notice(queuedNotice("手机已断开")))
                phase = .starting
            }
        } else {
            failures += 1
            problem = error ?? "暂时无法等待手机连接"
            phase = .idle
            delay = UInt64(min(1 << min(failures, 4), 15))
        }
        retry = Task { [weak self] in
            // Let the previous listener release its port.
            try? await Task.sleep(nanoseconds: 200_000_000 + delay * 1_000_000_000)
            guard let self, !Task.isCancelled else { return }
            self.open()
        }
    }

    // Use only the transfer listener's bound port (including an OS-assigned
    // port for :0). Bonjour advertises an existing socket; it must not bind one.
    private func advertiseListener() {
        stopAdvertising()
        guard !usb, let local, let suffix = endpoint.split(separator: ":").last,
              let port = UInt16(suffix), port != 0 else { return }
        let name = "Easy-Transmit-" + local.device.id.prefix(16).lowercased()
        let service = NetService(domain: "local.", type: "_easytransmit._tcp.", name: name, port: Int32(port))
        advertisement = service
        service.delegate = self
        service.publish(options: .noAutoRename)
        // macOS reports nothing while local network access is denied or undecided.
        Task { @MainActor [weak self, weak service] in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            guard let self, let service, self.advertisement === service, !self.advertised else { return }
            Diagnostics.warn("discovery", "bonjour not confirmed after 5s (check local network permission)")
            self.discoveryUnavailable = true
        }
    }

    private func stopAdvertising() {
        advertisement?.delegate = nil
        advertisement?.stop()
        advertisement = nil
        advertised = false
        discoveryUnavailable = false
    }

    nonisolated func netServiceDidPublish(_ sender: NetService) {
        Diagnostics.info("discovery", "bonjour published")
        Task { @MainActor [weak self] in
            guard let self, self.advertisement === sender else { return }
            self.advertised = true
            self.discoveryUnavailable = false
        }
    }

    nonisolated func netService(_ sender: NetService, didNotPublish errorDict: [String: NSNumber]) {
        Diagnostics.warn("discovery", "bonjour failed (check local network permission): \(errorDict)")
        Task { @MainActor [weak self] in
            guard let self, self.advertisement === sender else { return }
            self.stopAdvertising()
            self.discoveryUnavailable = true
        }
    }

    var summary: String {
        "phase=\(phase) usb=\(usb) endpoint=\(endpoint) bind=\(bindAddress) " +
            "addresses=\(addresses.joined(separator: ",")) paired=\(devices.count) " +
            "local=\(local?.device.id.prefix(8) ?? "-") peer=\(peer?.id.prefix(8) ?? "-") queued=\(outbound.count)"
    }

    private func watchClipboard() {
        guard clipboardWatch == nil else { return }
        clipboardWatch = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(600))
                self?.publishClipboard()
            }
        }
    }

    private func publishClipboard(force: Bool = false) {
        guard clipboardSharing, connected, let session, !applyingClipboard else { return }
        let board = NSPasteboard.general
        if !force && board.changeCount == clipboardCount { return }
        clipboardCount = board.changeCount
        guard let text = board.string(forType: .string), !text.isEmpty, text != lastClipboard,
              text.utf8.count <= 256 * 1024 else { return }
        do {
            try session.sendClipboard(text: text)
            lastClipboard = text
        } catch {
            Diagnostics.warn("clipboard", "cannot send clipboard: \(explanation(error))")
        }
    }

    private func applyClipboard(_ text: String) {
        guard clipboardSharing, text != lastClipboard else { return }
        applyingClipboard = true
        let board = NSPasteboard.general
        board.clearContents()
        board.setString(text, forType: .string)
        clipboardCount = board.changeCount
        lastClipboard = text
        applyingClipboard = false
    }

    func sendText() {
        guard connected, let session, !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else { return }
        do {
            try session.sendText(text: draft)
            draft = ""
        } catch {
            Diagnostics.warn("transfer", "send text failed: \(explanation(error))")
            failure = explanation(error)
        }
    }

    /// Files dropped on the Dock icon or the island, possibly before setup finished.
    func deliver(_ urls: [URL]) {
        guard !urls.isEmpty else { return }
        guard local != nil else {
            early += urls
            return
        }
        guard peer != nil else {
            activity.send(.problem("请先配对手机"))
            return
        }
        let count = urls.filter(Queue.isSendable).count
        guard count > 0 else {
            activity.send(.problem("暂不支持发送文件夹"))
            return
        }
        if !connected { activity.send(.queued(count)) }
        sendFiles(urls)
    }

    /// Received files still in the inbox, including those older than the history.
    func inboxFiles() -> [URL] {
        guard let local else { return [] }
        let items = (try? FileManager.default.contentsOfDirectory(
            at: local.inbox, includingPropertiesForKeys: [.isRegularFileKey],
            options: [.skipsHiddenFiles])) ?? []
        return items.filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
    }

    func clearHistory(trashInbox: Bool) {
        guard let local else { return }
        Diagnostics.info("app", "cleared history trashInbox=\(trashInbox)")
        if let peer {
            messages = []
            History.remove(from: local.history, peer: peer.id)
        }
        guard trashInbox else { return }
        var failed = 0
        for file in inboxFiles() {
            do {
                try FileManager.default.trashItem(at: file, resultingItemURL: nil)
            } catch {
                failed += 1
                Diagnostics.warn("storage", "cannot trash inbox file: \((error as NSError).code)")
            }
        }
        if failed > 0 { failure = "有 \(failed) 个文件无法移到废纸篓" }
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
        Diagnostics.info("transfer", "queued \(accepted.count) files, skipped \(urls.count - accepted.count)")
        outbound.append(contentsOf: accepted)
        pump()
        if !active { resume() }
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
                Diagnostics.warn("transfer", "cannot start sending: \(explanation(error))")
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
        Diagnostics.drain()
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
                    problem = nil
                    refreshAddresses()
                    advertiseListener()
                }
            case "connected":
                stopAdvertising()
                phase = .connected
                endpoint = usb ? "USB" : event.value
                problem = nil
                connectedAt = Date()
                append(.notice("已与 \(peer?.name ?? "对方") 建立加密连接"))
                activity.send(.connected)
                pump()
                watchClipboard()
                publishClipboard(force: true)
            case "clipboard":
                applyClipboard(event.value)
            case "text", "sent_text":
                append(.text(event.value), outgoing: event.kind == "sent_text")
                if event.kind == "text" { activity.send(.text(event.value)) }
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
                    failures = 0
                    append(.file(file), outgoing: true)
                    activity.send(.sent(file))
                case "cancelled": append(.notice("已取消发送：\(file.lastPathComponent)"))
                case "failed":
                    append(.notice("无法读取文件或文件名不受支持，已跳过：\(file.lastPathComponent)"))
                    activity.send(.problem("无法读取文件，已跳过"))
                default:
                    append(.notice("对方已有同名文件：\(file.lastPathComponent)"))
                    activity.send(.problem("对方已有同名文件"))
                }
                pump()
            case "received":
                failures = 0
                receiving = nil
                append(.file(URL(fileURLWithPath: event.value)))
                activity.send(.received(URL(fileURLWithPath: event.value)))
            case "peer_cancelled":
                receiving = nil
                append(.notice("对方已取消发送"))
            case "error":
                stopAdvertising()
                lastError = event.value
            case "closed":
                sessionEnded(interrupted: event.value == "interrupted")
                return
            default:
                break
            }
        }
    }
}
