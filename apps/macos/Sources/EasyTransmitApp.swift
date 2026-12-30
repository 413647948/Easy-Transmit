import AppKit
import SwiftUI

private final class AppDelegate: NSObject, NSApplicationDelegate {
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
}

@main
@MainActor
struct EasyTransmitApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = TransferModel()
    @State private var pairing = false

    var body: some Scene {
        Window("Easy-Transmit", id: "transfer") {
            ZStack {
                if let local = model.local {
                    HStack(spacing: 0) {
                        Sidebar(model: model, local: local, pairing: $pairing)
                        Divider()
                        Conversation(model: model, local: local, pairing: $pairing)
                    }
                    .sheet(isPresented: $pairing, onDismiss: model.resumeStandby) {
                        PairingSheet(local: local.device, confirm: model.select)
                    }
                } else if let error = model.setupError {
                    VStack(spacing: 12) {
                        Label("无法准备本机身份", systemImage: "exclamationmark.triangle").font(.headline)
                        Text(error).textSelection(.enabled)
                        Button("重试") { Task { await model.prepare() } }
                    }
                    .padding()
                } else {
                    ProgressView("正在准备本机身份…")
                }
            }
            .frame(minWidth: 820, minHeight: 580)
            .task { await model.prepare() }
            .onDisappear { model.disconnect() }
            .onReceive(NotificationCenter.default.publisher(for: NSApplication.willTerminateNotification)) { _ in
                model.shutdown()
            }
            .alert("操作未完成", isPresented: Binding(
                get: { model.failure != nil },
                set: { if !$0 { model.failure = nil } }
            )) {
                Button("好") { model.failure = nil }
            } message: {
                Text(model.failure ?? "")
            }
        }
        .defaultSize(width: 940, height: 660)
    }
}

private struct Sidebar: View {
    @ObservedObject var model: TransferModel
    let local: LocalSetup
    @Binding var pairing: Bool
    @State private var forgetting = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                HStack {
                    Label("本机", systemImage: "desktopcomputer").font(.headline)
                    Spacer()
                    CopyButton(title: "拷贝配对码", value: local.device.certificate)
                }
                DisclosureGroup("查看本机配对码") {
                    Text(local.device.certificate)
                        .font(.system(.caption, design: .monospaced))
                        .textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.top, 6)
                }
                Fingerprint(device: local.device)
                Divider()
                devices.disabled(model.active && !model.standingBy)
                Divider()
                connection
            }
            .padding(20)
        }
        .frame(width: 298)
        .background(.regularMaterial)
    }

    private var devices: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label("可信设备", systemImage: "checkmark.shield").font(.headline)
                Spacer()
                Button("手动配对…") {
                    model.leaveStandby()
                    pairing = true
                }
            }
            if let peer = model.peer {
                Picker("可信设备", selection: Binding(
                    get: { peer.id },
                    set: { id in
                        if let selected = model.devices.first(where: { $0.id == id }) {
                            model.select(selected)
                        }
                    }
                )) {
                    ForEach(model.devices) { device in
                        Text(device.label).tag(device.id)
                    }
                }
                .labelsHidden()
                Fingerprint(device: peer)
                Button("忘记此设备…", role: .destructive) { forgetting = true }
                    .buttonStyle(.link)
                    .alert("忘记「\(peer.name)」？", isPresented: $forgetting) {
                        Button("取消", role: .cancel) {}
                        Button("忘记", role: .destructive, action: model.forget)
                    } message: {
                        Text("再次连接前需要重新核对指纹。已收到的文件不会删除。")
                    }
            } else {
                Text("还没有已配对的设备").foregroundStyle(.secondary)
            }
        }
    }

    private var connection: some View {
        VStack(alignment: .leading, spacing: 12) {
            Label("连接方式", systemImage: "network").font(.headline)
            Picker("连接方式", selection: Binding(
                get: { !model.listen ? 1 : model.usb ? 2 : 0 },
                set: { mode in
                    model.leaveStandby()
                    model.listen = mode != 1
                    model.usb = mode == 2
                    model.resumeStandby()
                }
            )) {
                Text("本机监听").tag(0)
                Text("USB").tag(2)
                Text("连接对方").tag(1)
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            .disabled(model.active && !model.standingBy)
            if model.listen && model.usb {
                usbHints
            } else {
                TextField(model.listen ? "监听 IP:端口" : "对方 IP:端口",
                          text: model.listen ? $model.bindAddress : $model.remoteAddress)
                    .textFieldStyle(.roundedBorder)
                    .disabled(model.active)
            }
            if model.listen {
                if !model.usb { addressHints }
            } else {
                Text("请先让对方开始监听，例如 192.168.1.8:7357。")
                    .font(.caption).foregroundStyle(.secondary)
            }
            if model.active {
                Button(action: model.disconnect) {
                    Text(model.connected ? "断开连接" : "停止").frame(maxWidth: .infinity)
                }
                .controlSize(.large)
            } else {
                Button(action: model.start) {
                    Text(model.listen ? "开始监听" : "连接").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(model.peer == nil || (model.listen ? model.bindAddress : model.remoteAddress).isEmpty)
            }
            Text("打开应用后会自动等待已配对的手机，仅接收所选设备的文件。意外断开时会重试，未发完的文件会保留。")
                .font(.caption).foregroundStyle(.secondary)
        }
    }

    private var usbHints: some View {
        VStack(alignment: .leading, spacing: 5) {
            if let device = model.usbDevice {
                Label("USB 通道已就绪：\(device)", systemImage: "cable.connector")
                if !model.connected {
                    Text("请在手机上点「通过 USB 连接」。").foregroundStyle(.secondary)
                }
            } else {
                Text("用数据线连接手机，开启 USB 调试并允许这台电脑。本机需要安装 adb。")
                    .foregroundStyle(.secondary)
            }
        }
        .font(.caption)
        .fixedSize(horizontal: false, vertical: true)
    }

    private var addressHints: some View {
        let bound = model.phase == .listening ? model.endpoint : model.bindAddress
        let port = bound.split(separator: ":").last ?? "7357"
        let addresses = bound.hasPrefix("0.0.0.0:") ? model.addresses.map { "\($0):\(port)" } : [bound]
        return VStack(alignment: .leading, spacing: 5) {
            if model.discoveryUnavailable {
                Text("Bonjour 暂不可用，手机仍会尝试自动查找。")
                    .foregroundStyle(.orange)
            }
            HStack {
                Text("本机地址（手动连接时使用）").foregroundStyle(.secondary)
                Spacer()
                Button(action: model.refreshAddresses) {
                    Image(systemName: "arrow.clockwise")
                }
                .buttonStyle(.borderless)
                .help("刷新本机地址")
            }
            if addresses.isEmpty {
                Text("尚未找到本机局域网地址").foregroundStyle(.secondary)
            }
            ForEach(addresses, id: \.self) { address in
                HStack {
                    Text(address).monospacedDigit().textSelection(.enabled)
                    Spacer()
                    CopyButton(title: "拷贝", value: address).buttonStyle(.borderless)
                }
            }
        }
        .font(.caption)
    }
}
