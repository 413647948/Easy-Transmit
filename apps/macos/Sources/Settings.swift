import AppKit
import SwiftUI
import UniformTypeIdentifiers

struct SettingsSheet: View {
    @ObservedObject var model: TransferModel
    let local: LocalSetup
    let pair: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var forgettingId: String?
    @State private var advanced = false
    @State private var address = ""
    @State private var status: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text("设置").font(.title2.bold()).padding([.top, .horizontal], 20)
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    section("设备") {
                        if model.links.isEmpty {
                            Text("还没有已配对的设备").foregroundStyle(.secondary)
                        }
                        ForEach(model.links) { link in
                            HStack {
                                Label(link.device.name, systemImage: "iphone")
                                Spacer()
                                Text(link.phase.rawValue).font(.caption).foregroundStyle(.secondary)
                                Button("忘记…", role: .destructive) {
                                    forgettingId = link.id
                                }
                            }
                        }
                        Button("扫码配对新设备…") {
                            dismiss()
                            pair()
                        }
                    }
                    section("剪切板") {
                        Toggle("共享剪切板", isOn: $model.clipboardSharing)
                        Text("打开后，这台 Mac 复制的文字会同步到手机，手机复制的文字也会写入这台 Mac 的剪切板。手机需要让 Easy-Transmit 窗口处于前台，才能读到新复制的内容。")
                            .font(.caption).foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    section("灵动岛") {
                        Toggle("在屏幕顶部显示灵动岛", isOn: $model.islandEnabled)
                        Text("收到消息或传输文件时在屏幕顶部提示，把文件拖到那里即可发送到手机。")
                            .font(.caption).foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    section("诊断") {
                        Text("日志记录查找设备、连接和传输的步骤与错误，不包含聊天内容、文件内容和密钥。")
                            .font(.caption).foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                        HStack {
                            Button("导出诊断日志…", action: exportLogs)
                            if let status { Text(status).font(.caption).foregroundStyle(.secondary) }
                        }
                    }
                    DisclosureGroup("高级设置", isExpanded: $advanced) {
                        advancedSettings.padding(.top, 10)
                    }
                    .font(.headline)
                }
                .padding(20)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            Divider()
            HStack {
                Spacer()
                Button("完成") { dismiss() }.keyboardShortcut(.defaultAction)
            }
            .padding(14)
        }
        .frame(width: 480, height: 560)
        .alert("忘记这台设备？", isPresented: Binding(
            get: { forgettingId != nil },
            set: { if !$0 { forgettingId = nil } }
        )) {
            Button("取消", role: .cancel) { forgettingId = nil }
            Button("忘记", role: .destructive) {
                if let id = forgettingId, let device = model.link(id)?.device {
                    model.forget(device)
                }
                forgettingId = nil
            }
        } message: {
            Text("再次连接前需要重新扫码配对。已收到的文件不会删除。其他已配对设备不受影响。")
        }
        .onAppear {
            address = model.bindAddress
            model.refreshAddresses()
        }
    }

    private func section<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title).font(.headline)
            content()
        }
    }

    private var advancedSettings: some View {
        VStack(alignment: .leading, spacing: 14) {
            Fingerprint(device: local.device)
            ForEach(model.devices) { device in Fingerprint(device: device) }
            Divider()
            VStack(alignment: .leading, spacing: 6) {
                Text("本机地址").font(.subheadline.bold())
                Text("手机找不到这台 Mac 时，可在手机的「高级设置」里填写下面的地址。")
                    .font(.caption).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                if model.addresses.isEmpty {
                    Text("尚未找到本机局域网地址").font(.caption).foregroundStyle(.secondary)
                }
                ForEach(model.addresses, id: \.self) { ip in
                    HStack {
                        Text(verbatim: "\(ip):\(model.port)").monospacedDigit().textSelection(.enabled)
                        Spacer()
                        CopyButton(title: "拷贝", value: "\(ip):\(model.port)").buttonStyle(.borderless)
                    }
                }
                if model.discoveryUnavailable {
                    Text("Bonjour 暂不可用，请检查「系统设置 → 隐私与安全性 → 本地网络」。")
                        .font(.caption).foregroundStyle(.orange)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            VStack(alignment: .leading, spacing: 6) {
                Text("手动指定监听地址").font(.subheadline.bold())
                HStack {
                    TextField("IP:端口", text: $address).textFieldStyle(.roundedBorder)
                    Button("应用") {
                        model.bindAddress = address.trimmingCharacters(in: .whitespaces)
                        model.reconnect()
                    }
                    .disabled(address.isEmpty || model.usb)
                    Button("恢复默认") {
                        address = TransferModel.defaultBind
                        model.bindAddress = address
                        model.reconnect()
                    }
                }
            }
            Divider()
            VStack(alignment: .leading, spacing: 6) {
                Toggle("通过 USB 连接", isOn: Binding(get: { model.usb }, set: model.setUsb))
                if let device = model.usbDevice {
                    Label("USB 通道已就绪：\(device)。请在手机的「高级设置」里点「通过 USB 连接」。",
                          systemImage: "cable.connector")
                        .font(.caption).fixedSize(horizontal: false, vertical: true)
                } else {
                    Text("用数据线连接手机，开启 USB 调试并允许这台电脑。本机需要安装 adb。扫码配对时也可以选「USB 数据线」。")
                        .font(.caption).foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            if let problem = model.problem {
                Text(problem).font(.caption).foregroundStyle(.red)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .font(.body)
    }

    private func exportLogs() {
        let panel = NSSavePanel()
        let stamp = DateFormatter()
        stamp.dateFormat = "yyyyMMdd-HHmmss"
        panel.nameFieldStringValue = "Easy-Transmit-mac-\(stamp.string(from: Date())).log"
        panel.allowedContentTypes = [UTType(filenameExtension: "log") ?? .plainText]
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try Diagnostics.export(to: url, summary: model.summary)
            status = "已导出"
            NSWorkspace.shared.activateFileViewerSelecting([url])
        } catch {
            Diagnostics.warn("app", "log export failed: \(error)")
            status = "导出失败：\(error.localizedDescription)"
        }
    }
}
