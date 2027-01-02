import AppKit
import Combine
import SwiftUI

@main
enum EasyTransmitApp {
    @MainActor static func main() {
        let app = NSApplication.shared
        let delegate = AppDelegate()
        app.delegate = delegate
        app.setActivationPolicy(.regular)
        withExtendedLifetime(delegate) { app.run() }
    }
}

/// Owns the model for the life of the process, so transfers continue after
/// the window is closed.
@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    private let model = TransferModel()
    private var window: NSWindow?
    private var chats: [String: NSWindow] = [:]
    private var statusItem: NSStatusItem?
    private var island: IslandController?
    private var observers = Set<AnyCancellable>()
    private var launched = false
    private var openedWithFiles = false

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.mainMenu = mainMenu()
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        let menu = NSMenu()
        menu.delegate = self
        item.menu = menu
        statusItem = item
        model.$phase.sink { [weak self] phase in self?.updateStatus(phase) }.store(in: &observers)
        // A failure raised while the window is closed still needs to be seen.
        model.$failure.compactMap { $0 }.sink { [weak self] _ in self?.showWindow() }.store(in: &observers)

        island = IslandController(model: model) { [weak self] in self?.showWindow() }
        launched = true
        if !openedWithFiles { showWindow() }
        Task {
            await model.prepare()
            if openedWithFiles && (model.peer == nil || !model.islandEnabled) { showWindow() }
        }
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        showWindow()
        return true
    }

    /// Files dropped on the Dock icon or opened with Easy-Transmit.
    func application(_ application: NSApplication, open urls: [URL]) {
        let files = urls.filter(\.isFileURL)
        guard !files.isEmpty else { return }
        Diagnostics.info("transfer", "dock or finder delivered \(files.count) files")
        if !launched { openedWithFiles = true }
        model.deliver(files)
        // Without the island, the window is the only feedback.
        if launched && (!model.islandEnabled || (model.local != nil && model.peer == nil)) { showWindow() }
    }

    func applicationWillTerminate(_ notification: Notification) {
        model.shutdown()
    }

    @objc func showWindow() {
        let window = self.window ?? makeWindow()
        self.window = window
        if window.isMiniaturized { window.deminiaturize(nil) }
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    private func makeWindow() -> NSWindow {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 720, height: 660),
                              styleMask: [.titled, .closable, .miniaturizable, .resizable],
                              backing: .buffered, defer: false)
        window.title = "Easy-Transmit"
        window.isReleasedWhenClosed = false
        let host = NSHostingView(rootView: RootView(model: model, openWindow: { [weak self] id in
            self?.openChat(id)
        }))
        host.sizingOptions = []
        window.contentView = host
        window.contentMinSize = NSSize(width: 640, height: 540)
        window.setContentSize(NSSize(width: 860, height: 660))
        window.center()
        window.setFrameAutosaveName("EasyTransmitMain")
        window.delegate = self
        return window
    }

    func openChat(_ id: String) {
        guard let link = model.link(id), let local = model.local else { return }
        model.frontId = id
        if let existing = chats[id] {
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 560, height: 640),
                              styleMask: [.titled, .closable, .miniaturizable, .resizable],
                              backing: .buffered, defer: false)
        window.title = link.device.name
        window.isReleasedWhenClosed = false
        window.identifier = NSUserInterfaceItemIdentifier(id)
        let host = NSHostingView(rootView: ChatWindow(model: model, link: link, local: local))
        host.sizingOptions = []
        window.contentView = host
        window.contentMinSize = NSSize(width: 420, height: 480)
        window.delegate = self
        window.center()
        chats[id] = window
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    // MARK: Menus

    private func updateStatus(_ phase: TransferModel.Phase) {
        let symbol = phase == .connected ? "arrow.left.arrow.right.circle.fill" : "arrow.left.arrow.right.circle"
        let image = NSImage(systemSymbolName: symbol, accessibilityDescription: "Easy-Transmit")
        image?.isTemplate = true
        statusItem?.button?.image = image
        statusItem?.button?.toolTip = "Easy-Transmit · \(phase.rawValue)"
    }

    func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        if model.links.isEmpty {
            menu.addItem(NSMenuItem(title: "尚未配对手机", action: nil, keyEquivalent: ""))
        } else {
            for link in model.links {
                menu.addItem(NSMenuItem(title: "\(link.device.name) · \(link.phase.rawValue)", action: nil, keyEquivalent: ""))
            }
        }
        let waiting = model.links.reduce(0) { $0 + $1.waiting }
        if waiting > 0 {
            menu.addItem(NSMenuItem(title: "待发送 \(waiting) 个文件", action: nil, keyEquivalent: ""))
        }
        menu.addItem(.separator())
        menu.addItem(item("打开 Easy-Transmit", #selector(showWindow)))
        if !model.links.isEmpty { menu.addItem(item("发送文件…", #selector(chooseFiles))) }
        menu.addItem(item("打开收件箱", #selector(openInbox)))
        menu.addItem(.separator())
        let toggle = item("显示灵动岛", #selector(toggleIsland))
        toggle.state = model.islandEnabled ? .on : .off
        menu.addItem(toggle)
        menu.addItem(.separator())
        menu.addItem(NSMenuItem(title: "退出 Easy-Transmit", action: #selector(NSApplication.terminate(_:)),
                                keyEquivalent: "q"))
    }

    private func item(_ title: String, _ action: Selector, _ key: String = "") -> NSMenuItem {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: key)
        item.target = self
        return item
    }

    @objc private func chooseFiles() {
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = false
        panel.prompt = "发送"
        NSApp.activate(ignoringOtherApps: true)
        if panel.runModal() == .OK { model.deliver(panel.urls) }
    }

    @objc private func openInbox() {
        if let inbox = model.local?.inbox { NSWorkspace.shared.open(inbox) }
    }

    @objc private func toggleIsland() { model.islandEnabled.toggle() }

    @objc private func openSettings() {
        showWindow()
        model.showSettings = true
    }

    private func mainMenu() -> NSMenu {
        let bar = NSMenu()
        func submenu(_ title: String, _ items: [NSMenuItem]) -> NSMenu {
            let menu = NSMenu(title: title)
            for entry in items { menu.addItem(entry) }
            let holder = NSMenuItem()
            holder.submenu = menu
            bar.addItem(holder)
            return menu
        }
        func entry(_ title: String, _ action: Selector, _ key: String,
                   _ modifiers: NSEvent.ModifierFlags = .command) -> NSMenuItem {
            let item = NSMenuItem(title: title, action: action, keyEquivalent: key)
            item.keyEquivalentModifierMask = modifiers
            return item
        }
        _ = submenu("Easy-Transmit", [
            entry("关于 Easy-Transmit", #selector(NSApplication.orderFrontStandardAboutPanel(_:)), ""),
            .separator(),
            item("设置…", #selector(openSettings), ","),
            .separator(),
            entry("隐藏 Easy-Transmit", #selector(NSApplication.hide(_:)), "h"),
            entry("隐藏其他", #selector(NSApplication.hideOtherApplications(_:)), "h", [.command, .option]),
            entry("全部显示", #selector(NSApplication.unhideAllApplications(_:)), ""),
            .separator(),
            entry("退出 Easy-Transmit", #selector(NSApplication.terminate(_:)), "q"),
        ])
        _ = submenu("编辑", [
            entry("撤销", Selector(("undo:")), "z"),
            entry("重做", Selector(("redo:")), "z", [.command, .shift]),
            .separator(),
            entry("剪切", #selector(NSText.cut(_:)), "x"),
            entry("拷贝", #selector(NSText.copy(_:)), "c"),
            entry("粘贴", #selector(NSText.paste(_:)), "v"),
            entry("全选", #selector(NSText.selectAll(_:)), "a"),
        ])
        NSApp.windowsMenu = submenu("窗口", [
            entry("最小化", #selector(NSWindow.performMiniaturize(_:)), "m"),
            entry("关闭", #selector(NSWindow.performClose(_:)), "w"),
            .separator(),
            item("Easy-Transmit", #selector(showWindow), "0"),
        ])
        return bar
    }
}

extension AppDelegate: NSWindowDelegate {
    func windowDidBecomeKey(_ notification: Notification) {
        guard let window = notification.object as? NSWindow else { return }
        if let id = window.identifier?.rawValue, model.link(id) != nil {
            model.frontId = id
        } else if window === self.window {
            model.frontId = model.selectedId
        }
    }

    func windowWillClose(_ notification: Notification) {
        guard let window = notification.object as? NSWindow,
              let id = window.identifier?.rawValue else { return }
        chats[id] = nil
        if model.frontId == id { model.frontId = model.selectedId }
    }
}

private struct ChatWindow: View {
    @ObservedObject var model: TransferModel
    @ObservedObject var link: PeerLink
    let local: LocalSetup

    var body: some View {
        Conversation(model: model, link: link, local: local, openWindow: nil, showsTools: false)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

private struct RootView: View {
    @ObservedObject var model: TransferModel
    var openWindow: (String) -> Void

    var body: some View {
        ZStack {
            if let local = model.local {
                Workspace(model: model, local: local, openWindow: openWindow)
            } else if let error = model.setupError {
                VStack(spacing: 12) {
                    Label("无法准备本机身份", systemImage: "exclamationmark.triangle").font(.headline)
                    Text(error).textSelection(.enabled)
                    Button("重试") { Task { await model.prepare() } }
                }
                .padding()
            } else {
                ProgressView("正在准备…")
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .alert("操作未完成", isPresented: Binding(
            get: { model.failure != nil },
            set: { if !$0 { model.failure = nil } }
        )) {
            Button("好") { model.failure = nil }
        } message: {
            Text(model.failure ?? "")
        }
    }
}
