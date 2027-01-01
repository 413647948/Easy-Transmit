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
    case connected(String)
    case text(String, String)
    case received(URL, String)
    case sent(URL)
    case queued(Int)
    case problem(String)
}

/// One paired Android device, with its own chat, queue and live session.
@MainActor
final class PeerLink: ObservableObject, Identifiable {
    let device: Device
    nonisolated let id: String
    @Published var phase = TransferModel.Phase.listening
    @Published var messages: [Message] = []
    @Published var outbound: [URL] = []
    @Published var sending: TransferEvent?
    @Published var receiving: TransferEvent?
    @Published var cancelling = false
    @Published var draft = ""
    var session: TransferSession?
    var failures = 0
    var connectedAt = Date()

    var connected: Bool { phase == .connected }
    var waiting: Int { max(0, outbound.count - (sending == nil ? 0 : 1)) }
    var nextFile: URL? { waiting > 0 ? outbound[outbound.count - waiting] : nil }

    init(device: Device) {
        self.device = device
        self.id = device.id
    }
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
    @Published private(set) var links: [PeerLink] = []
    @Published var selectedId: String?
    /// Device whose chat window is in front. Dock and island drops go there.
    @Published var frontId: String?
    @Published private(set) var phase = Phase.idle
    @Published private(set) var endpoint = ""
    @Published private(set) var addresses: [String] = []
    @Published private(set) var messages: [Message] = []
    @Published private(set) var sending: TransferEvent?
    @Published private(set) var receiving: TransferEvent?
    @Published private(set) var cancelling = false
    @Published private(set) var discoveryUnavailable = false
    @Published private(set) var outbound: [URL] = []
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

    private var hub: TransferHub?
    private var polling: Task<Void, Never>?
    private var advertisement: NetService?
    private var advertised = false
    private var failures = 0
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
    private var linkObservers: [String: AnyCancellable] = [:]

    var peer: Device? { link(selectedId)?.device ?? devices.first }
    var selectedLink: PeerLink? { link(selectedId) ?? links.first }
    var targetLink: PeerLink? { link(frontId) ?? selectedLink }
    var active: Bool { hub != nil }
    var connected: Bool { links.contains { $0.connected } }
    var waiting: Int { selectedLink?.waiting ?? 0 }
    var nextFile: URL? { selectedLink?.nextFile }

    /// The port phones should dial, honouring a custom address.
    var port: UInt16 {
        let bound = phase == .listening && !usb ? endpoint : bindAddress
        return bound.split(separator: ":").last.flatMap { UInt16($0) }.flatMap { $0 == 0 ? nil : $0 }
            ?? Self.transferPort
    }

    func link(_ id: String?) -> PeerLink? {
        guard let id else { return nil }
        return links.first { $0.id == id }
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
            links = devices.map { makeLink($0, setup: setup) }
            selectedId = links.first?.id
            frontId = selectedId
            mirror()
            Diagnostics.info("app", "identity ready, \(devices.count) paired devices")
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

    /// Accept every paired phone whenever the app is open.
    func resume() {
        guard !active, !pairing, !devices.isEmpty else { return }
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
    }

    func endPairing() {
        if pairing { Diagnostics.info("pairing", "sheet closed without pairing") }
        pairing = false
        resume()
    }

    func select(_ device: Device) {
        guard device.id != local?.device.id else { return }
        selectedId = device.id
        frontId = device.id
        mirror()
    }

    func listenAfterPairing(_ phone: Device, overUsb: Bool) {
        guard let local, phone.id != local.device.id else { return }
        Diagnostics.info("pairing", "saved device \(phone.id.prefix(8)) usb=\(overUsb)")
        pairing = false
        if overUsb != usb {
            stop()
            usb = overUsb
        }
        if links.contains(where: { $0.id == phone.id }) == false {
            devices.append(phone)
            local.trusted = devices
            links.append(makeLink(phone, setup: local))
        }
        select(devices.first { $0.id == phone.id } ?? phone)
        publishPeers()
        resume()
    }

    func forget() {
        if let peer { forget(peer) }
    }

    func forget(_ device: Device) {
        guard let local, let index = links.firstIndex(where: { $0.id == device.id }) else { return }
        Diagnostics.info("app", "forgot device \(device.id.prefix(8))")
        let link = links[index]
        link.session?.disconnect()
        link.session = nil
        History.remove(from: local.history, peer: device.id)
        Queue.remove(from: local.queue, peer: device.id)
        links.remove(at: index)
        devices.removeAll { $0.id == device.id }
        local.trusted = devices
        linkObservers[device.id] = nil
        if selectedId == device.id { selectedId = links.first?.id }
        if frontId == device.id { frontId = selectedId }
        mirror()
        publishPeers()
        if devices.isEmpty { stop() }
    }

    private func makeLink(_ device: Device, setup: LocalSetup) -> PeerLink {
        let link = PeerLink(device: device)
        link.messages = History.load(from: setup.history, peer: device.id)
        link.outbound = Queue.load(from: setup.queue, peer: device.id)
        linkObservers[device.id] = link.objectWillChange.sink { [weak self] _ in
            self?.objectWillChange.send()
            self?.mirror()
        }
        return link
    }

    private func mirror() {
        let link = targetLink
        messages = link?.messages ?? []
        outbound = link?.outbound ?? []
        sending = link?.sending
        receiving = link?.receiving
        cancelling = link?.cancelling ?? false
        draft = link?.draft ?? ""
        if devices.isEmpty {
            phase = .idle
        } else if links.contains(where: \.connected) {
            phase = .connected
        } else if links.contains(where: { $0.phase == .recovering }) {
            phase = .recovering
        } else if hub != nil {
            phase = .listening
        }
    }

    private func open() {
        retry?.cancel()
        retry = nil
        guard let local, !devices.isEmpty else { return }
        lastError = nil
        do {
            let hub = try TransferHub(identityDir: local.identity.path,
                                      inbox: local.inbox.path,
                                      address: usb ? Usb.address : bindAddress)
            try hub.setPeers(certificates: devices.map(\.certificate))
            self.hub = hub
            phase = .starting
            for link in links where !link.connected { link.phase = .listening }
            polling = Task { [weak self] in
                while !Task.isCancelled, self?.hub != nil {
                    self?.drain()
                    try? await Task.sleep(nanoseconds: 100_000_000)
                }
            }
        } catch {
            lastError = explanation(error)
            Diagnostics.warn("session", "cannot open: \(explanation(error))")
            listenerEnded()
        }
    }

    private func publishPeers() {
        guard let hub else { return }
        do {
            try hub.setPeers(certificates: devices.map(\.certificate))
        } catch {
            Diagnostics.warn("session", "cannot update paired devices: \(explanation(error))")
        }
    }

    private func stop() {
        retry?.cancel()
        retry = nil
        endListener()
        phase = .idle
        problem = nil
        for link in links {
            link.phase = .idle
            link.sending = nil
            link.receiving = nil
            link.cancelling = false
        }
        mirror()
    }

    func shutdown() {
        if pathMonitor != nil { Diagnostics.info("app", "shutting down") }
        pathMonitor?.cancel()
        pathMonitor = nil
        stop()
        Usb.flush()
        Diagnostics.flush()
    }

    private func endListener() {
        stopAdvertising()
        polling?.cancel()
        polling = nil
        usbSetup?.cancel()
        usbSetup = nil
        Usb.close(usbLink)
        usbLink = nil
        usbDevice = nil
        hub?.disconnect()
        hub = nil
        for link in links {
            if link.cancelling, link.sending != nil, !link.outbound.isEmpty {
                link.outbound.removeFirst()
                persist(link)
            }
            link.session?.disconnect()
            link.session = nil
        }
        endpoint = ""
    }

    private func queuedNotice(_ link: PeerLink, _ prefix: String) -> String {
        link.outbound.isEmpty ? prefix : "\(prefix)。未发完的文件会在连接后继续"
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
                self.listenerEnded()
            }
        }
    }

    // The listener always comes back; failures only slow the retries down.
    private func listenerEnded() {
        let error = lastError
        lastError = nil
        endListener()
        Diagnostics.drain()
        failures += 1
        problem = error ?? "暂时无法等待手机连接"
        phase = .idle
        let delay = UInt64(min(1 << min(failures, 4), 15))
        retry = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 200_000_000 + delay * 1_000_000_000)
            guard let self, !Task.isCancelled else { return }
            self.open()
        }
    }

    private func peerEnded(_ link: PeerLink, interrupted: Bool, error: String?) {
        let wasConnected = link.connected
        link.session = nil
        link.sending = nil
        link.receiving = nil
        link.cancelling = false
        if wasConnected {
            if Date().timeIntervalSince(link.connectedAt) > 30 { link.failures = 0 }
            if interrupted || error != nil {
                link.failures += 1
                append(link, .notice(queuedNotice(link, error ?? "连接中断，正在等待重新连接")))
                link.phase = .recovering
            } else {
                link.failures = 0
                append(link, .notice(queuedNotice(link, "设备已断开")))
                link.phase = .listening
            }
        } else {
            link.phase = hub == nil ? .idle : .listening
        }
        mirror()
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
            "connected=\(links.filter(\.connected).count) " +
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
        guard clipboardSharing, connected, !applyingClipboard else { return }
        let board = NSPasteboard.general
        if !force && board.changeCount == clipboardCount { return }
        clipboardCount = board.changeCount
        guard let text = board.string(forType: .string), !text.isEmpty, text != lastClipboard,
              text.utf8.count <= 256 * 1024 else { return }
        var sent = false
        for link in links where link.connected {
            do {
                try link.session?.sendClipboard(text: text)
                sent = true
            } catch {
                Diagnostics.warn("clipboard", "cannot send clipboard: \(explanation(error))")
            }
        }
        if sent { lastClipboard = text }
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
        publishClipboard(force: true)
    }

    func sendText() {
        if let link = selectedLink { sendText(on: link) }
    }

    func sendText(on link: PeerLink) {
        let text = link.draft
        guard link.connected, let session = link.session,
              !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        do {
            try session.sendText(text: text)
            link.draft = ""
            mirror()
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
        guard let link = targetLink else {
            activity.send(.problem("请先配对手机"))
            return
        }
        let count = urls.filter(Queue.isSendable).count
        guard count > 0 else {
            activity.send(.problem("暂不支持发送文件夹"))
            return
        }
        if !link.connected { activity.send(.queued(count)) }
        sendFiles(urls, on: link)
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
        if let link = selectedLink { clearHistory(link, trashInbox: trashInbox) }
    }

    func clearHistory(_ link: PeerLink, trashInbox: Bool) {
        guard let local else { return }
        Diagnostics.info("app", "cleared history trashInbox=\(trashInbox)")
        link.messages = []
        History.remove(from: local.history, peer: link.id)
        mirror()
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
        guard let link = selectedLink else {
            failure = "请先选择已配对的设备"
            return
        }
        sendFiles(urls, on: link)
    }

    func sendFiles(_ urls: [URL], on link: PeerLink) {
        let accepted = urls.filter(Queue.isSendable)
        guard !accepted.isEmpty else {
            failure = "请拖入或选择普通文件，暂不支持文件夹"
            return
        }
        Diagnostics.info("transfer", "queued \(accepted.count) files for \(link.id.prefix(8)), skipped \(urls.count - accepted.count)")
        link.outbound.append(contentsOf: accepted)
        persist(link)
        pump(link)
        if !active { resume() }
        mirror()
    }

    func cancelFile() {
        if let link = selectedLink { cancelFile(link) }
    }

    func cancelFile(_ link: PeerLink) {
        guard link.sending != nil, !link.cancelling else { return }
        link.cancelling = true
        link.outbound = Array(link.outbound.prefix(1))
        persist(link)
        link.session?.cancelFile()
        mirror()
    }

    func clearQueue() {
        if let link = selectedLink { clearQueue(link) }
    }

    func clearQueue(_ link: PeerLink) {
        link.outbound = link.sending == nil ? [] : Array(link.outbound.prefix(1))
        persist(link)
        mirror()
    }

    private func pump(_ link: PeerLink) {
        guard link.connected, link.sending == nil, let session = link.session else { return }
        while let url = link.outbound.first {
            guard Queue.isSendable(url) else {
                link.outbound.removeFirst()
                persist(link)
                append(link, .notice("找不到文件，已跳过：\(url.lastPathComponent)"))
                continue
            }
            do {
                try session.sendFile(path: url.path)
                link.sending = TransferEvent(kind: "sending", value: url.path, transferred: 0, total: 0)
            } catch {
                Diagnostics.warn("transfer", "cannot start sending: \(explanation(error))")
            }
            mirror()
            return
        }
    }

    private func persist(_ link: PeerLink) {
        guard let local else { return }
        Queue.save(link.outbound, to: local.queue, peer: link.id)
    }

    private func append(_ link: PeerLink, _ content: Message.Content, outgoing: Bool = false) {
        if link.messages.count >= History.limit { link.messages.removeFirst() }
        link.messages.append(Message(content: content, outgoing: outgoing))
        if case .notice = content { return }
        if let local { History.save(link.messages, to: local.history, peer: link.id) }
    }

    private func attach(_ session: TransferSession) {
        let id = session.peer()
        guard let link = link(id) else {
            session.disconnect()
            return
        }
        if let previous = link.session, previous !== session {
            previous.disconnect()
        }
        link.session = session
    }

    private func drain() {
        Diagnostics.drain()
        guard let hub else { return }
        for _ in 0..<16 {
            guard let session = hub.pollSession() else { break }
            attach(session)
        }
        for _ in 0..<32 {
            guard let event = hub.nextEvent() else { break }
            switch event.kind {
            case "listening":
                endpoint = event.value
                failures = 0
                if usb {
                    openUsb()
                } else {
                    phase = connected ? .connected : .listening
                    problem = nil
                    refreshAddresses()
                    advertiseListener()
                }
            case "error":
                lastError = event.value
            case "closed":
                if hub === self.hub { listenerEnded() }
                return
            default:
                break
            }
        }
        for link in links {
            drain(link)
        }
        mirror()
    }

    private func drain(_ link: PeerLink) {
        guard let session = link.session else { return }
        var lastError: String?
        for _ in 0..<64 {
            guard let event = session.nextEvent() else { break }
            switch event.kind {
            case "connected":
                link.phase = .connected
                link.connectedAt = Date()
                append(link, .notice("已与 \(link.device.name) 建立加密连接"))
                activity.send(.connected(link.device.name))
                pump(link)
                watchClipboard()
                publishClipboard(force: true)
            case "clipboard":
                applyClipboard(event.value)
            case "text", "sent_text":
                append(link, .text(event.value), outgoing: event.kind == "sent_text")
                if event.kind == "text" { activity.send(.text(event.value, link.device.name)) }
            case "sending":
                if link.sending != nil { link.sending = event }
            case "receiving":
                link.receiving = event
            case "sent", "cancelled", "rejected", "failed":
                link.sending = nil
                link.cancelling = false
                if !link.outbound.isEmpty { link.outbound.removeFirst() }
                persist(link)
                let file = URL(fileURLWithPath: event.value)
                switch event.kind {
                case "sent":
                    link.failures = 0
                    append(link, .file(file), outgoing: true)
                    activity.send(.sent(file))
                case "cancelled": append(link, .notice("已取消发送：\(file.lastPathComponent)"))
                case "failed":
                    append(link, .notice("无法读取文件或文件名不受支持，已跳过：\(file.lastPathComponent)"))
                    activity.send(.problem("无法读取文件，已跳过"))
                default:
                    append(link, .notice("对方已有同名文件：\(file.lastPathComponent)"))
                    activity.send(.problem("对方已有同名文件"))
                }
                pump(link)
            case "received":
                link.failures = 0
                link.receiving = nil
                append(link, .file(URL(fileURLWithPath: event.value)))
                activity.send(.received(URL(fileURLWithPath: event.value), link.device.name))
            case "peer_cancelled":
                link.receiving = nil
                append(link, .notice("对方已取消发送"))
            case "error":
                lastError = event.value
            case "closed":
                if link.session === session {
                    peerEnded(link, interrupted: event.value == "interrupted", error: lastError)
                }
                return
            default:
                break
            }
        }
    }
}
