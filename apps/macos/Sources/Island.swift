import AppKit
import Combine
import SwiftUI

struct IslandNotice: Equatable {
    enum Kind { case text, received, sent, queued, connected, problem }
    var kind: Kind
    var title: String
    var detail: String
    var files: [URL] = []
    var id = UUID()

    var symbol: String {
        switch kind {
        case .text: return "message.fill"
        case .received: return "arrow.down"
        case .sent: return "checkmark"
        case .queued: return "clock"
        case .connected: return "link"
        case .problem: return "exclamationmark"
        }
    }

    var tint: Color {
        switch kind {
        case .sent, .connected: return Color(red: 0.30, green: 0.85, blue: 0.52)
        case .queued, .problem: return Color(red: 1.0, green: 0.70, blue: 0.25)
        default: return Theme.mint
        }
    }

    var lifetime: Double {
        switch kind {
        case .text, .received: return 4.5
        case .connected: return 2.2
        default: return 2.8
        }
    }
}

struct IslandTransfer: Equatable {
    var outgoing: Bool
    var name: String
    var fraction: Double?
    var remaining: Int
}

enum IslandMode: Equatable {
    case hidden, compact, expanded, drop
}

/// Where the island sits on one screen. Sizes exclude the curved shoulders.
struct IslandLayout: Equatable {
    static let canvas = CGSize(width: 560, height: 260)
    /// Size of the camera housing, or nil on screens without one.
    var notch: CGSize?
    var top: CGFloat = 0

    var attached: Bool { notch != nil }
    var shoulder: CGFloat { attached ? 10 : 0 }

    func size(_ mode: IslandMode) -> CGSize {
        let base = notch ?? CGSize(width: 120, height: 30)
        switch mode {
        case .hidden: return attached ? CGSize(width: base.width - 8, height: base.height - 2)
                                      : CGSize(width: 90, height: 26)
        case .compact: return CGSize(width: attached ? base.width + 176 : 250, height: max(base.height, 32))
        case .expanded: return CGSize(width: max(400, base.width + 160), height: inset + 76)
        case .drop: return CGSize(width: max(400, base.width + 160), height: inset + 112)
        }
    }

    /// Space kept clear for the camera.
    var inset: CGFloat { notch?.height ?? 0 }

    func radius(_ mode: IslandMode) -> CGFloat {
        switch mode {
        case .hidden, .compact: return attached ? 12 : size(mode).height / 2
        case .expanded, .drop: return 28
        }
    }
}

@MainActor
final class IslandState: ObservableObject {
    @Published var mode = IslandMode.hidden
    @Published var layout = IslandLayout()
    @Published var notice: IslandNotice?
    @Published var transfer: IslandTransfer?
    @Published var dragging = false
    @Published var targeted = false
    @Published var hovering = false
    @Published var connected = false
    @Published var peer = "手机"
}

private final class IslandPanel: NSPanel {
    override var canBecomeKey: Bool { false }
    override var canBecomeMain: Bool { false }
    // Stay flush with the top edge, over the menu bar.
    override func constrainFrameRect(_ frameRect: NSRect, to screen: NSScreen?) -> NSRect { frameRect }
}

private final class IslandHost: NSHostingView<IslandView> {
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
}

private final class DropView: NSView {
    var onTarget: ((Bool) -> Void)?
    var onDrop: (([URL]) -> Void)?

    override init(frame: NSRect) {
        super.init(frame: frame)
        registerForDraggedTypes([.fileURL])
    }
    required init?(coder: NSCoder) { nil }

    private func files(_ info: NSDraggingInfo) -> [URL] {
        info.draggingPasteboard.readObjects(forClasses: [NSURL.self],
                                            options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
    }
    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        guard !files(sender).isEmpty else { return [] }
        onTarget?(true)
        return .copy
    }
    override func draggingUpdated(_ sender: NSDraggingInfo) -> NSDragOperation { .copy }
    override func draggingExited(_ sender: NSDraggingInfo?) { onTarget?(false) }
    override func draggingEnded(_ sender: NSDraggingInfo) { onTarget?(false) }
    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let urls = files(sender)
        guard !urls.isEmpty else {
            onTarget?(false)
            return false
        }
        onDrop?(urls)
        return true
    }
}

/// A Dynamic Island style overlay at the top of the screen.
@MainActor
final class IslandController {
    private let model: TransferModel
    private let open: () -> Void
    private let state = IslandState()
    private let panel: IslandPanel
    private var screen: NSScreen?
    private var observers = Set<AnyCancellable>()
    private var monitors: [Any] = []
    private var ticker: Timer?
    private var expiry: Date?
    private var hideAt: Date?
    private var dragCount = NSPasteboard(name: .drag).changeCount
    private var nearDrop = false
    private var sentBatch = 0
    private var lastSent = ""
    private var batchEnds: Date?
    private var holdDrop: Date?

    init(model: TransferModel, open: @escaping () -> Void) {
        self.model = model
        self.open = open
        let frame = NSRect(origin: .zero, size: IslandLayout.canvas)
        panel = IslandPanel(contentRect: frame, styleMask: [.borderless, .nonactivatingPanel],
                            backing: .buffered, defer: false)
        panel.isOpaque = false
        panel.backgroundColor = .clear
        panel.hasShadow = false
        panel.level = NSWindow.Level(rawValue: NSWindow.Level.mainMenu.rawValue + 3)
        panel.collectionBehavior = [.canJoinAllSpaces, .stationary, .fullScreenAuxiliary, .ignoresCycle]
        panel.isMovable = false
        panel.hidesOnDeactivate = false
        panel.isReleasedWhenClosed = false
        panel.ignoresMouseEvents = true
        panel.animationBehavior = .none

        let drop = DropView(frame: frame)
        let host = IslandHost(rootView: IslandView(state: state) { [weak self] in self?.activate() })
        host.sizingOptions = []
        host.frame = frame
        host.autoresizingMask = [.width, .height]
        // Let the container receive drops.
        host.unregisterDraggedTypes()
        drop.addSubview(host)
        panel.contentView = drop
        drop.onTarget = { [weak self] on in
            guard let self, self.holdDrop == nil, self.state.targeted != on else { return }
            withAnimation(IslandMotion.quick) { self.state.targeted = on }
            if on { NSHapticFeedbackManager.defaultPerformer.perform(.alignment, performanceTime: .now) }
        }
        drop.onDrop = { [weak self] urls in
            guard let self else { return }
            Diagnostics.info("transfer", "island received \(urls.count) dropped files")
            self.model.deliver(urls)
            // Let a quick send go straight to its result instead of dipping through compact.
            if self.model.sending != nil { self.holdDrop = Date().addingTimeInterval(0.6) }
            self.endDrag()
            self.refresh()
        }

        model.activity.sink { [weak self] in self?.handle($0) }.store(in: &observers)
        model.$sending.combineLatest(model.$receiving, model.$outbound)
            .sink { [weak self] sending, receiving, outbound in
                self?.update(sending: sending, receiving: receiving, queued: outbound.count)
            }.store(in: &observers)
        model.$phase.sink { [weak self] in self?.state.connected = $0 == .connected }.store(in: &observers)
        model.$selectedId.sink { [weak self] id in
            self?.state.peer = self?.model.link(id)?.device.name ?? self?.model.peer?.name ?? "手机"
        }.store(in: &observers)
        model.$frontId.sink { [weak self] id in
            guard let name = self?.model.link(id)?.device.name else { return }
            self?.state.peer = name
        }.store(in: &observers)
        model.$islandEnabled.dropFirst().sink { [weak self] enabled in
            guard let self, !enabled else { return }
            self.reset()
        }.store(in: &observers)

        watchDrags()
    }

    // MARK: Content

    private func handle(_ activity: Activity) {
        guard model.islandEnabled else { return }
        switch activity {
        case .connected(let name):
            // The window already says so when it is in front.
            // Closing the window leaves the app active, so check for the window itself.
            let visible = NSApp.isActive && NSApp.windows.contains { $0.isVisible && $0.canBecomeMain }
            guard !visible, state.notice == nil else { return }
            show(IslandNotice(kind: .connected, title: "已连接", detail: name))
        case .text(let text, let name):
            let flat = String(text.prefix(300)).replacingOccurrences(of: "\n", with: " ")
            show(IslandNotice(kind: .text, title: name, detail: flat))
        case .received(let url, let name):
            var files = [url]
            if let current = state.notice, current.kind == .received { files = current.files + [url] }
            let title = files.count == 1 ? "收到文件" : "收到 \(files.count) 个文件"
            show(IslandNotice(kind: .received, title: title, detail: "\(name) · \(url.lastPathComponent)", files: files))
        case .sent(let url):
            sentBatch += 1
            lastSent = url.lastPathComponent
            batchEnds = Date().addingTimeInterval(0.4)
            startTicking()
            if holdDrop != nil, model.outbound.isEmpty {
                finishBatch()
            } else {
                // The transfer was cleared just before this; keep the island up for the result.
                refresh()
            }
        case .queued(let count):
            show(IslandNotice(kind: .queued, title: "已加入待发送", detail: "\(count) 个文件将在手机连接后发送"))
        case .problem(let text):
            show(IslandNotice(kind: .problem, title: "未能发送", detail: text))
        }
    }

    private func show(_ notice: IslandNotice) {
        expiry = Date().addingTimeInterval(notice.lifetime)
        withAnimation(IslandMotion.expand) { state.notice = notice }
        refresh()
    }

    private func update(sending: TransferEvent?, receiving: TransferEvent?, queued: Int) {
        var next: IslandTransfer?
        if let event = sending ?? receiving {
            let outgoing = sending != nil
            next = IslandTransfer(
                outgoing: outgoing,
                name: outgoing ? URL(fileURLWithPath: event.value).lastPathComponent : "正在接收文件",
                fraction: event.total > 0 ? min(1, Double(event.transferred) / Double(event.total)) : nil,
                remaining: outgoing ? max(0, queued - 1) : 0)
        }
        guard next != state.transfer else { return }
        let changed = (next == nil) != (state.transfer == nil)
        state.transfer = next
        if changed { refresh() }
    }

    private func activate() {
        if let notice = state.notice, notice.kind == .received, !notice.files.isEmpty {
            NSWorkspace.shared.activateFileViewerSelecting(notice.files)
        } else {
            open()
        }
        dismissNotice()
    }

    private func dismissNotice() {
        expiry = nil
        withAnimation(IslandMotion.collapse) { state.notice = nil }
        refresh()
    }

    private func reset() {
        state.notice = nil
        expiry = nil
        batchEnds = nil
        sentBatch = 0
        holdDrop = nil
        state.targeted = false
        endDrag()
        apply(.hidden)
    }

    // MARK: Presentation

    private func refresh() {
        let mode: IslandMode
        if !model.islandEnabled { mode = .hidden }
        else if state.dragging { mode = nearDrop || state.targeted ? .drop : .compact }
        else if state.notice != nil { mode = .expanded }
        else if holdDrop != nil { mode = .drop }
        else if state.transfer != nil || batchEnds != nil { mode = .compact }
        else { mode = .hidden }
        if mode != .drop {
            holdDrop = nil
            if state.targeted, !state.dragging { withAnimation(IslandMotion.collapse) { state.targeted = false } }
        }
        apply(mode)
    }

    private func finishBatch() {
        batchEnds = nil
        let title = sentBatch == 1 ? "已发送" : "已发送 \(sentBatch) 个文件"
        sentBatch = 0
        if state.notice == nil || state.notice?.kind == .queued || state.notice?.kind == .connected {
            show(IslandNotice(kind: .sent, title: title, detail: lastSent))
        } else {
            refresh()
        }
    }

    private func apply(_ mode: IslandMode) {
        guard mode != state.mode else { return }
        let appearing = state.mode == .hidden
        if appearing {
            place()
            panel.orderFrontRegardless()
            startTicking()
        }
        hideAt = mode == .hidden ? Date().addingTimeInterval(0.6) : nil
        let growing = state.layout.size(mode).height * state.layout.size(mode).width
            > state.layout.size(state.mode).height * state.layout.size(state.mode).width
        withAnimation(growing ? IslandMotion.expand : IslandMotion.collapse) {
            state.mode = mode
            if mode == .hidden { state.hovering = false }
        }
        if mode == .hidden { panel.ignoresMouseEvents = true }
    }

    private func place() {
        let mouse = NSEvent.mouseLocation
        let screens = NSScreen.screens
        // Prefer the built-in display with a camera housing, except while dragging.
        let under = screens.first { NSMouseInRect(mouse, $0.frame, false) }
        let builtIn = screens.first { $0.safeAreaInsets.top > 0 }
        guard let target = (state.dragging ? under : builtIn) ?? under ?? screens.first else { return }
        screen = target
        var layout = IslandLayout()
        if target.safeAreaInsets.top > 0, let left = target.auxiliaryTopLeftArea,
           let right = target.auxiliaryTopRightArea {
            layout.notch = CGSize(width: target.frame.width - left.width - right.width,
                                  height: target.safeAreaInsets.top)
        } else {
            layout.top = max(target.frame.maxY - target.visibleFrame.maxY, 0) + 8
        }
        state.layout = layout
        let size = IslandLayout.canvas
        panel.setFrame(NSRect(x: target.frame.midX - size.width / 2, y: target.frame.maxY - size.height,
                              width: size.width, height: size.height), display: true)
    }

    private func islandRect(_ mode: IslandMode) -> NSRect {
        let size = state.layout.size(mode)
        let frame = panel.frame
        return NSRect(x: frame.midX - size.width / 2, y: frame.maxY - state.layout.top - size.height,
                      width: size.width, height: size.height)
    }

    // MARK: Tracking

    private func startTicking() {
        guard ticker == nil else { return }
        let timer = Timer(timeInterval: 1.0 / 30, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.tick() }
        }
        RunLoop.main.add(timer, forMode: .common)
        ticker = timer
    }

    private func tick() {
        let now = Date()
        let mouse = NSEvent.mouseLocation

        if state.dragging {
            if NSEvent.pressedMouseButtons & 1 == 0 {
                // Give a drop in progress a moment to arrive.
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
                    if NSEvent.pressedMouseButtons & 1 == 0 { self?.endDrag() }
                }
            } else if let screen {
                if !NSMouseInRect(mouse, screen.frame, false) { place() }
                let reach = islandRect(.drop).insetBy(dx: nearDrop ? -90 : -60, dy: 0)
                let zone = NSRect(x: reach.minX, y: reach.minY - (nearDrop ? 110 : 70),
                                  width: reach.width, height: 1000)
                let near = zone.contains(mouse)
                if near != nearDrop {
                    nearDrop = near
                    refresh()
                }
            }
            var target = islandRect(.drop).insetBy(dx: -20, dy: -20)
            target.size.height += 100
            panel.ignoresMouseEvents = !(state.dragging && target.contains(mouse))
        } else {
            let inside = state.mode != .hidden && islandRect(state.mode).insetBy(dx: -2, dy: -2).contains(mouse)
            if panel.ignoresMouseEvents == inside { panel.ignoresMouseEvents = !inside }
            if state.hovering != inside {
                withAnimation(IslandMotion.quick) { state.hovering = inside }
            }
            if inside, expiry != nil { expiry = max(expiry!, now.addingTimeInterval(1.5)) }
        }

        if let expiry, now >= expiry { dismissNotice() }
        if let holdDrop, now >= holdDrop {
            self.holdDrop = nil
            refresh()
        }
        if let batchEnds, now >= batchEnds {
            if state.transfer?.outgoing == true {
                self.batchEnds = now.addingTimeInterval(0.4)
            } else {
                finishBatch()
            }
        }
        if let hideAt, now >= hideAt {
            self.hideAt = nil
            panel.orderOut(nil)
        }
        if state.mode == .hidden && hideAt == nil && !state.dragging && batchEnds == nil && expiry == nil {
            ticker?.invalidate()
            ticker = nil
        }
    }

    private func watchDrags() {
        let board = NSPasteboard(name: .drag)
        let down: (NSEvent) -> Void = { [weak self] _ in
            MainActor.assumeIsolated { self?.dragCount = board.changeCount }
        }
        let dragged: (NSEvent) -> Void = { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self, !self.state.dragging, board.changeCount != self.dragCount else { return }
                self.dragCount = board.changeCount
                guard self.model.islandEnabled, self.model.peer != nil,
                      board.canReadObject(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true])
                else { return }
                self.nearDrop = false
                if self.state.mode != .hidden { self.state.dragging = true; self.place() }
                withAnimation(IslandMotion.expand) { self.state.dragging = true }
                self.startTicking()
                self.refresh()
            }
        }
        // Global mouse monitors need no accessibility permission.
        if let m = NSEvent.addGlobalMonitorForEvents(matching: .leftMouseDown, handler: down) { monitors.append(m) }
        if let m = NSEvent.addGlobalMonitorForEvents(matching: .leftMouseDragged, handler: dragged) { monitors.append(m) }
    }

    private func endDrag() {
        guard state.dragging else { return }
        nearDrop = false
        dragCount = NSPasteboard(name: .drag).changeCount
        withAnimation(IslandMotion.collapse) {
            state.dragging = false
            if holdDrop == nil { state.targeted = false }
        }
        refresh()
    }
}
