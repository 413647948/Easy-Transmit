import AppKit
import SwiftUI
import UniformTypeIdentifiers

struct Workspace: View {
    @ObservedObject var model: TransferModel
    let local: LocalSetup
    var openWindow: (String) -> Void

    var body: some View {
        HStack(spacing: 0) {
            if !model.links.isEmpty {
                deviceList.frame(width: 196)
                Divider()
            }
            if let link = model.selectedLink {
                Conversation(model: model, link: link, local: local, openWindow: openWindow)
            } else {
                Conversation(model: model, link: nil, local: local, openWindow: openWindow)
            }
        }
    }

    private var deviceList: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text("设备").font(.headline).padding(.horizontal, 14).padding(.top, 16).padding(.bottom, 8)
            ScrollView {
                VStack(spacing: 4) {
                    ForEach(model.links) { link in
                        DeviceRow(link: link, selected: model.selectedId == link.id) {
                            model.select(link.device)
                        } open: {
                            openWindow(link.id)
                        }
                    }
                }
                .padding(.horizontal, 8)
            }
            Spacer(minLength: 0)
        }
        .background(Color(nsColor: .windowBackgroundColor))
    }
}

private struct DeviceRow: View {
    @ObservedObject var link: PeerLink
    let selected: Bool
    let choose: () -> Void
    let open: () -> Void

    var body: some View {
        Button(action: choose) {
            HStack(spacing: 8) {
                Circle().fill(link.connected ? Color.green : Color.orange).frame(width: 8, height: 8)
                VStack(alignment: .leading, spacing: 2) {
                    Text(link.device.name).lineLimit(1)
                    Text(link.phase.rawValue).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 7)
            .background(selected ? Color.accentColor.opacity(0.16) : Color.clear, in: RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button("在新窗口打开", action: open)
        }
    }
}

struct Conversation: View {
    @ObservedObject var model: TransferModel
    var link: PeerLink?
    let local: LocalSetup
    var openWindow: ((String) -> Void)?
    var showsTools = true
    @State private var choosingFile = false
    @State private var scanning = false
    @State private var pairAfterSettings = false
    @State private var dropping = false
    @State private var tipping = false

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Circle().fill(statusColor).frame(width: 9, height: 9)
                VStack(alignment: .leading, spacing: 3) {
                    Text(link?.device.name ?? "Easy-Transmit").font(.headline)
                    Text(model.usb ? "\(link?.phase.rawValue ?? model.phase.rawValue) · USB" : (link?.phase.rawValue ?? model.phase.rawValue))
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                if showsTools {
                    Button {
                        tipping = true
                    } label: {
                        Label("打赏", systemImage: "cup.and.saucer")
                    }
                    .help("向作者表示心意")
                    if let link, let openWindow {
                        Button {
                            openWindow(link.id)
                        } label: {
                            Label("新窗口", systemImage: "macwindow.badge.plus")
                        }
                        .help("在新窗口打开")
                    }
                    Button {
                        NSWorkspace.shared.open(local.inbox)
                    } label: {
                        Label("收件箱", systemImage: "tray")
                    }
                    .help("收件箱")
                    Button(action: confirmCleanup) {
                        Label("清理", systemImage: "trash")
                    }
                    .help("清理聊天记录")
                    Button {
                        model.showSettings = true
                    } label: {
                        Label("设置", systemImage: "gearshape")
                    }
                    .help("设置")
                }
            }
            .labelStyle(.iconOnly)
            .padding(18)
            if let problem = model.problem {
                HStack {
                    Label(problem, systemImage: "exclamationmark.triangle")
                        .font(.caption).lineLimit(2)
                    Spacer()
                    Button("重试", action: model.reconnect)
                }
                .padding(.horizontal, 18)
                .padding(.bottom, 10)
            }
            Divider()
            if link?.messages.isEmpty ?? true {
                welcome.frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                history
            }
            if let event = link?.receiving {
                TransferRow(event: event)
            }
            if let event = link?.sending {
                TransferRow(event: event, cancelling: link?.cancelling ?? false) {
                    if let link { model.cancelFile(link) }
                }
            }
            if let link, let next = link.nextFile {
                HStack(spacing: 12) {
                    Label("待发送 \(link.waiting) 个 · \(next.lastPathComponent)", systemImage: "clock")
                        .lineLimit(1).truncationMode(.middle)
                    Spacer()
                    if !link.connected { Text("连接后自动发送").foregroundStyle(.secondary) }
                    Button("清空") { model.clearQueue(link) }
                }
                .font(.caption)
                .padding(.horizontal, 18)
                .padding(.vertical, 10)
            }
            composer.padding(.horizontal, 16).padding(.vertical, 12)
        }
        .background(Color(nsColor: .textBackgroundColor))
        .overlay {
            if dropping {
                RoundedRectangle(cornerRadius: 12)
                    .strokeBorder(Color.accentColor, style: StrokeStyle(lineWidth: 3, dash: [8]))
                    .padding(10)
                    .overlay {
                        Text(dropHint)
                            .font(.headline)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 10)
                            .background(.regularMaterial, in: Capsule())
                    }
                    .allowsHitTesting(false)
            }
        }
        .onDrop(of: [.fileURL], isTargeted: $dropping, perform: acceptDrop)
        .sheet(isPresented: $scanning, onDismiss: model.endPairing) {
            ScanPairingSheet(local: local, preferUsb: model.usb, port: model.port,
                             confirm: model.listenAfterPairing)
        }
        .sheet(isPresented: $model.showSettings, onDismiss: {
            if pairAfterSettings {
                pairAfterSettings = false
                startPairing()
            }
        }) {
            SettingsSheet(model: model, local: local) { pairAfterSettings = true }
        }
        .sheet(isPresented: $tipping) {
            TipSheet { tipping = false }
        }
    }

    private func startPairing() {
        model.beginPairing()
        scanning = true
    }

    private var dropHint: String {
        if link?.connected == true { return "松开即可发送文件" }
        return link == nil ? "请先配对设备" : "松开后加入待发送队列"
    }

    private var welcomeHint: String {
        if link?.connected == true { return "把文件拖进这个窗口、程序坞图标或屏幕顶部，即可发送到这台设备。" }
        let how = model.usb ? "请在手机的「设置 → 高级设置」里点「通过 USB 连接」。" :
            "让 Mac 连上手机热点或同一个 Wi-Fi，在手机上打开 Easy-Transmit 就会自动连接。"
        return how + "现在也可以先把文件拖进来排队。"
    }

    private func acceptDrop(_ providers: [NSItemProvider]) -> Bool {
        guard !providers.isEmpty else { return false }
        Task { @MainActor in
            var urls: [URL] = []
            for provider in providers {
                if let url = await droppedFile(provider) { urls.append(url) }
            }
            if let link { model.sendFiles(urls, on: link) }
        }
        return true
    }

    private var scanButton: some View {
        Button(action: startPairing) {
            Label("扫码配对", systemImage: "qrcode")
        }
        .buttonStyle(.borderedProminent)
        .controlSize(.large)
    }

    private var statusColor: Color {
        if link?.connected == true { return .green }
        return link != nil || model.active ? .orange : .gray
    }

    private var welcome: some View {
        VStack(spacing: 14) {
            Image(nsImage: NSApplication.shared.applicationIconImage)
                .resizable()
                .frame(width: 88, height: 88)
                .accessibilityHidden(true)
            if link == nil {
                Text("在两台设备之间互传").font(.title2.bold())
                Text("让 Mac 连上手机热点或同一个 Wi-Fi，用手机扫描本机二维码，再点「允许」。之后打开两端应用就会自动连接。")
                    .foregroundStyle(.secondary)
                scanButton
            } else {
                Text(link?.phase.rawValue ?? "已完成配对").font(.title2.bold())
                Text(welcomeHint)
                    .foregroundStyle(.secondary)
            }
        }
        .multilineTextAlignment(.center)
        .padding(24)
    }

    private var history: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 14) {
                    ForEach(link?.messages ?? []) { message in
                        MessageRow(message: message)
                    }
                }
                .padding(20)
            }
            .onChange(of: link?.messages.last?.id) { id in
                if let id { proxy.scrollTo(id, anchor: .bottom) }
            }
        }
    }

    private var composer: some View {
        Composer(model: model, link: link) { choosingFile = true }
            .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.data],
                          allowsMultipleSelection: true) { result in
                switch result {
                case .success(let urls):
                    if let link { model.sendFiles(urls, on: link) }
                case .failure(let error):
                    Diagnostics.warn("transfer", "file importer failed: \(error)")
                    model.failure = explanation(error)
                }
            }
    }

    private func confirmCleanup() {
        let files = model.inboxFiles()
        let alert = NSAlert()
        alert.messageText = "清理聊天记录？"
        alert.informativeText = "只清理这台 Mac 上与当前设备的记录，手机上的记录不受影响。"
        let clear = alert.addButton(withTitle: "清理")
        clear.hasDestructiveAction = true
        alert.addButton(withTitle: "取消")
        if !files.isEmpty {
            let total = files.reduce(0) { sum, url in
                sum + ((try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
            }
            let size = ByteCountFormatter.string(fromByteCount: Int64(total), countStyle: .file)
            alert.informativeText += "已收到的文件默认保留在收件箱。"
            alert.showsSuppressionButton = true
            alert.suppressionButton?.title = "同时把收件箱里的 \(files.count) 个文件（\(size)）移到废纸篓"
            alert.suppressionButton?.state = .off
        }
        let finish: (NSApplication.ModalResponse) -> Void = { response in
            guard response == .alertFirstButtonReturn else { return }
            let trash = !files.isEmpty && alert.suppressionButton?.state == .on
            withAnimation(.easeOut(duration: 0.2)) {
                if let link { model.clearHistory(link, trashInbox: trash) }
            }
        }
        if let window = NSApp.keyWindow {
            alert.beginSheetModal(for: window, completionHandler: finish)
        } else {
            finish(alert.runModal())
        }
    }
}

private struct MessageRow: View {
    let message: Message
    @State private var expanded = false

    var body: some View {
        if case let .notice(text) = message.content {
            Text(text).font(.caption).foregroundStyle(.secondary)
        } else {
            HStack {
                if message.outgoing { Spacer(minLength: 50) }
                bubble
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
                    .background(message.outgoing ? Theme.bubble : Theme.fill,
                                in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                if !message.outgoing { Spacer(minLength: 50) }
            }
        }
    }

    @ViewBuilder private var bubble: some View {
        switch message.content {
        case .text(let text):
            VStack(alignment: .leading, spacing: 6) {
                let preview = text.prefix(2048)
                Text(verbatim: expanded ? text : String(preview))
                    .textSelection(.enabled)
                if preview.endIndex != text.endIndex {
                    Button(expanded ? "收起" : "展开全文") { expanded.toggle() }
                        .buttonStyle(.link)
                }
            }
            .contextMenu { Button("拷贝全文") { copyText(text) } }
        case .file(let url):
            VStack(alignment: .leading, spacing: 7) {
                Label(url.lastPathComponent, systemImage: "doc").font(.headline)
                if message.outgoing {
                    Text("对方已保存").font(.caption).foregroundStyle(.secondary)
                } else {
                    Button("在访达中显示") {
                        NSWorkspace.shared.activateFileViewerSelecting([url])
                    }
                    .buttonStyle(.link)
                }
            }
        case .notice:
            EmptyView()
        }
    }
}

private struct TransferRow: View {
    let event: TransferEvent
    var cancelling = false
    var cancel: (() -> Void)?

    var body: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 7) {
                HStack {
                    Text(cancel == nil ? "正在接收文件" : "正在发送 · \(URL(fileURLWithPath: event.value).lastPathComponent)")
                        .lineLimit(1).truncationMode(.middle)
                    Spacer()
                    if event.total > 0 {
                        Text("\(bytes(event.transferred)) / \(bytes(event.total))")
                            .monospacedDigit().foregroundStyle(.secondary)
                    }
                }
                if event.total > 0 {
                    ProgressView(value: Double(event.transferred), total: Double(event.total))
                } else {
                    ProgressView().progressViewStyle(.linear)
                }
            }
            if let cancel {
                Button(cancelling ? "取消中…" : "取消", action: cancel).disabled(cancelling)
            }
        }
        .font(.caption)
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
    }

    private func bytes(_ value: UInt64) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(clamping: value), countStyle: .file)
    }
}

private struct TipSheet: View {
    let close: () -> Void

    var body: some View {
        VStack(spacing: 14) {
            Text("向作者表示心意").font(.title2.bold())
            Text("如果喜欢这款软件，请给作者打赏，金额随意。")
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            if let image = tipImage {
                Image(nsImage: image)
                    .resizable()
                    .interpolation(.none)
                    .scaledToFit()
                    .frame(width: 240, height: 240)
                    .padding(8)
                    .background(Color.white)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
            }
            Button("关闭", action: close)
                .keyboardShortcut(.defaultAction)
        }
        .padding(24)
        .frame(width: 320)
    }

    private var tipImage: NSImage? {
        guard let url = Bundle.main.url(forResource: "tip_wechat", withExtension: "png") else { return nil }
        return NSImage(contentsOf: url)
    }
}

private func droppedFile(_ provider: NSItemProvider) async -> URL? {
    await withCheckedContinuation { continuation in
        provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
            let url: URL?
            if let value = item as? URL {
                url = value
            } else if let data = item as? Data {
                url = URL(dataRepresentation: data, relativeTo: nil)
            } else if let text = item as? String {
                url = URL(string: text)
            } else {
                url = nil
            }
            continuation.resume(returning: url)
        }
    }
}
