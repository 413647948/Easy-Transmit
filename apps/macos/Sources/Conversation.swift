import AppKit
import SwiftUI
import UniformTypeIdentifiers

struct Conversation: View {
    @ObservedObject var model: TransferModel
    let local: LocalSetup
    @Binding var pairing: Bool
    @State private var choosingFile = false
    @State private var scanning = false
    @State private var confirmStop = false
    @State private var dropping = false

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Circle().fill(statusColor).frame(width: 9, height: 9)
                VStack(alignment: .leading, spacing: 3) {
                    Text(model.peer?.name ?? "局域网互传").font(.headline)
                    Text([model.phase.rawValue, model.endpoint].filter { !$0.isEmpty }.joined(separator: " · "))
                        .font(.caption).foregroundStyle(.secondary).textSelection(.enabled)
                }
                Spacer()
                if !model.connected && !model.messages.isEmpty {
                    scanButton
                }
                Button {
                    NSWorkspace.shared.open(local.inbox)
                } label: {
                    Label("收件箱", systemImage: "tray")
                }
            }
            .padding(18)
            Divider()
            if model.messages.isEmpty {
                welcome.frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                history
            }
            if let event = model.receiving {
                TransferRow(event: event)
            }
            if let event = model.sending {
                TransferRow(event: event, cancelling: model.cancelling, cancel: model.cancelFile)
            }
            if let next = model.nextFile {
                HStack(spacing: 12) {
                    Label("待发送 \(model.waiting) 个 · \(next.lastPathComponent)", systemImage: "clock")
                        .lineLimit(1).truncationMode(.middle)
                    Spacer()
                    if !model.connected { Text("连接后自动发送").foregroundStyle(.secondary) }
                    Button("清空", action: model.clearQueue)
                }
                .font(.caption)
                .padding(.horizontal, 18)
                .padding(.vertical, 10)
            }
            Divider()
            composer.padding(16)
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
        .sheet(isPresented: $scanning, onDismiss: model.resumeStandby) {
            ScanPairingSheet(local: local, preferUsb: model.usb, confirm: model.listenAfterPairing)
        }
        .alert("停止当前连接尝试并扫码配对？", isPresented: $confirmStop) {
            Button("取消", role: .cancel) {}
            Button("停止并配对") {
                guard !model.connected else { return }
                model.disconnect()
                scanning = true
            }
        }
    }

    private var dropHint: String {
        if model.connected { return "松开即可发送文件" }
        return model.peer == nil ? "请先配对设备" : "松开后加入待发送队列"
    }

    private var welcomeHint: String {
        if model.connected { return "可以把文件拖进这个窗口发送，一次可拖入多个普通文件。" }
        let how = !model.listen ? "让对方先开始监听，再从左侧输入对方的地址并连接。" :
            model.usb ? "本机开始监听后，请在手机上点「通过 USB 连接」。" :
            model.active ? "让 Mac 连上手机热点或同一个 Wi-Fi，在手机上打开 Easy-Transmit 就会自动连接。" :
            "点左侧「开始监听」，再在手机上打开 Easy-Transmit。"
        return how + "现在也可以先把文件拖进来排队。"
    }

    private func acceptDrop(_ providers: [NSItemProvider]) -> Bool {
        guard !providers.isEmpty else { return false }
        Task { @MainActor in
            var urls: [URL] = []
            for provider in providers {
                if let url = await droppedFile(provider) { urls.append(url) }
            }
            model.sendFiles(urls)
        }
        return true
    }

    private var scanButton: some View {
        Button {
            if model.standingBy {
                model.leaveStandby()
                scanning = true
            } else if model.active { confirmStop = true } else { scanning = true }
        } label: {
            Label("扫码配对", systemImage: "qrcode")
        }
        .buttonStyle(.borderedProminent)
        .controlSize(.large)
    }

    private var statusColor: Color {
        if model.connected { return .green }
        return model.active ? .orange : .gray
    }

    private var welcome: some View {
        VStack(spacing: 14) {
            Image(nsImage: NSApplication.shared.applicationIconImage)
                .resizable()
                .frame(width: 88, height: 88)
                .accessibilityHidden(true)
            if model.peer == nil {
                Text("在两台设备之间互传").font(.title2.bold())
                Text("让 Mac 连上手机热点或同一个 Wi-Fi，用手机扫描本机二维码并核对指纹。之后打开两端应用就会自动连接。")
                    .foregroundStyle(.secondary)
                scanButton
                Button("手动配对…") { pairing = true }.buttonStyle(.link)
            } else {
                Text(model.active ? model.phase.rawValue : "已完成配对").font(.title2.bold())
                Text(welcomeHint)
                    .foregroundStyle(.secondary)
                if !model.connected { scanButton }
            }
        }
        .multilineTextAlignment(.center)
        .padding(24)
    }

    private var history: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 14) {
                    ForEach(model.messages) { message in
                        MessageRow(message: message)
                    }
                }
                .padding(20)
            }
            .onChange(of: model.messages.last?.id) { id in
                if let id { proxy.scrollTo(id, anchor: .bottom) }
            }
        }
    }

    private var composer: some View {
        HStack(spacing: 12) {
            Button {
                choosingFile = true
            } label: {
                Label(model.connected ? "发送文件" : "添加待发送文件", systemImage: "paperclip")
            }
            .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.data],
                          allowsMultipleSelection: true) { result in
                switch result {
                case .success(let urls): model.sendFiles(urls)
                case .failure(let error): model.failure = explanation(error)
                }
            }
            TextField(model.connected ? "输入消息" : "连接后即可发送消息", text: $model.draft)
                .textFieldStyle(.roundedBorder)
                .onSubmit(model.sendText)
                .disabled(!model.connected)
            Button("发送", action: model.sendText)
                .buttonStyle(.borderedProminent)
                .disabled(!model.connected || model.draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .controlSize(.large)
        .disabled(model.peer == nil)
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
                    .background(message.outgoing ? Color.accentColor.opacity(0.14) : Color.secondary.opacity(0.10),
                                in: RoundedRectangle(cornerRadius: 12))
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
