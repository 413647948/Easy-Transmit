import AppKit
import CoreImage
import SwiftUI

private func qrImage(_ invitation: String) -> CGImage? {
    guard let code = CIFilter(name: "CIQRCodeGenerator", parameters: [
        "inputMessage": Data(invitation.utf8),
        "inputCorrectionLevel": "M"
    ])?.outputImage else { return nil }
    // Core Image outputs one pixel per module. Keep a white four-module quiet
    // zone even in dark mode, and let SwiftUI scale without smoothing.
    let bounds = code.extent.insetBy(dx: -4, dy: -4)
    let white = CIImage(color: CIColor(red: 1, green: 1, blue: 1)).cropped(to: bounds)
    return CIContext().createCGImage(code.composited(over: white), from: bounds)
}

@MainActor
struct ScanPairingSheet: View {
    private enum Phase {
        case starting
        case scanning(CGImage)
        case reviewing(Device)
        case responding(Device?) // nil means explicitly rejected
        case stopped(String)
    }

    let local: LocalSetup
    let preferUsb: Bool
    let port: UInt16
    let confirm: (Device, Bool) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var addresses: [String] = []
    @State private var address = ""
    @State private var host: PairingHost?
    @State private var usbLink: UsbLink?
    @State private var attempt = UUID()
    @State private var phase = Phase.starting
    @State private var remaining = 120

    private var codeSide: CGFloat {
        // Leave room for the window chrome, fingerprint and actions on small displays.
        min(380, max(260, (NSScreen.main?.visibleFrame.height ?? 768) - 320))
    }

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Label("扫码配对", systemImage: "qrcode").font(.title2.bold())
                Spacer()
                if host != nil {
                    Text("剩余 \(remaining) 秒").monospacedDigit().foregroundStyle(.secondary)
                }
            }
            switch phase {
            case .starting:
                ProgressView("正在生成一次性邀请…")
            case .scanning(let image):
                Picker("连接方式", selection: Binding(
                    get: { address }, set: { refresh(preferred: $0) }
                )) {
                    ForEach(addresses, id: \.self) { option in
                        Text(option == Usb.host ? "USB 数据线" : "局域网 \(option)").tag(option)
                    }
                }
                Image(decorative: image, scale: 1)
                    .resizable().interpolation(.none)
                    .frame(width: codeSide, height: codeSide)
                    .accessibilityLabel("一次性配对二维码")
                Text(address == Usb.host ? "保持数据线连接，用手机扫码。请勿分享二维码或截图。" :
                        "用同一热点或 Wi-Fi 下的手机扫码。请勿分享二维码或截图。")
                    .foregroundStyle(.secondary)
            case .reviewing(let phone):
                VStack(spacing: 14) {
                    Image(systemName: "iphone")
                        .font(.system(size: 44))
                        .foregroundStyle(Color.accentColor)
                    Text("允许「\(phone.name)」连接这台 Mac？").font(.headline)
                    Text("如果刚才是你用这部手机扫的码，请点「允许」。之后两台设备会自动连接并互传文件。")
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .multilineTextAlignment(.center)
                .padding(.vertical, 20)
            case .responding:
                ProgressView("正在回复手机…")
            case .stopped(let reason):
                Text(reason).fixedSize(horizontal: false, vertical: true)
                if address == Usb.host, let lan = addresses.first(where: { $0 != Usb.host }) {
                    Button("改用局域网配对") { refresh(preferred: lan) }
                } else if address != Usb.host {
                    Button("改用 USB 数据线配对") { refresh(preferred: Usb.host) }
                }
            }
            HStack {
                Button("取消") {
                    cancel()
                    dismiss()
                }
                .keyboardShortcut(.cancelAction)
                Spacer()
                switch phase {
                case .reviewing(let phone):
                    Button("拒绝", role: .destructive) { respond(nil) }
                    Button("允许") { respond(phone) }
                        .buttonStyle(.borderedProminent)
                        .disabled(!checked)
                case .scanning, .stopped:
                    Button("刷新二维码") { refresh(preferred: address) }
                default:
                    EmptyView()
                }
            }
        }
        .padding(20)
        .frame(width: 512)
        .task(id: attempt) { await run() }
        .onDisappear(perform: cancel)
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.willTerminateNotification)) { _ in
            cancel()
        }
    }

    private func respond(_ device: Device?) {
        guard case .reviewing = phase else { return }
        phase = .responding(device)
        host?.respond(allow: device != nil)
    }

    private func cancel() {
        host?.cancel()
        host = nil
        Usb.close(usbLink)
        usbLink = nil
    }

    private func refresh(preferred: String) {
        cancel()
        address = preferred
        phase = .starting
        attempt = UUID()
    }

    private func run() async {
        guard !Task.isCancelled else { return }
        let lan = localAddresses().filter(isPairingAddress)
        addresses = lan + [Usb.host]
        if !addresses.contains(address) {
            if preferUsb {
                address = Usb.host
            } else if let first = lan.first {
                address = first
            } else {
                phase = .stopped("未找到本机局域网 IPv4 地址，请连接手机热点、Wi-Fi 或以太网后刷新，或改用 USB 数据线。")
                return
            }
        }
        let overUsb = address == Usb.host
        remaining = 120
        let started = ContinuousClock.now
        do {
            let current = try PairingHost(identityDir: local.identity.path,
                                          address: overUsb ? "\(Usb.host):0" : "0.0.0.0:0")
            host = current
            // Refresh replaces the host. A cancelled task must not process its
            // queued events as a response to a newer invitation.
            defer {
                if host === current { cancel() }
                Diagnostics.drain()
            }
            var paired: Device?
            while !Task.isCancelled, host === current {
                Diagnostics.drain()
                while let event = current.nextEvent() {
                    switch event.kind {
                    case "listening":
                        let invitation = try current.invitation(host: address, transferPort: overUsb ? TransferModel.transferPort : port)
                        if overUsb, let port = event.value.split(separator: ":").last.flatMap({ UInt16($0) }) {
                            let link = try await Usb.open([port])
                            guard !Task.isCancelled, host === current else {
                                Usb.close(link)
                                return
                            }
                            usbLink = link
                        }
                        guard let image = qrImage(invitation) else {
                            phase = .stopped("无法生成二维码，请刷新重试。")
                            return
                        }
                        phase = .scanning(image)
                    case "request":
                        let name = current.peerName()
                        let phone = try Device(name: name.isEmpty ? "手机" : name, certificate: event.value)
                        guard case .scanning = phase, phone.id != local.device.id else {
                            phase = .stopped("无效的配对请求。")
                            return
                        }
                        phase = .reviewing(phone)
                    case "paired":
                        guard case .responding(let approved?) = phase,
                              approved.certificate == event.value else {
                            phase = .stopped("配对结果与刚才允许的设备不一致。")
                            return
                        }
                        paired = approved
                    case "error":
                        phase = .stopped(event.value)
                        return
                    case "closed":
                        host = nil
                        if let paired {
                            dismiss()
                            confirm(paired, overUsb)
                        } else if case .responding(nil) = phase {
                            phase = .stopped("已拒绝配对。")
                        } else {
                            phase = .stopped("邀请已结束，请刷新二维码。")
                        }
                        return
                    default:
                        break
                    }
                }
                let elapsed = Int(started.duration(to: .now).components.seconds)
                guard elapsed < 120 || paired != nil else {
                    phase = .stopped("邀请已过期，请刷新二维码。")
                    return
                }
                remaining = max(0, 120 - elapsed)
                try await Task.sleep(nanoseconds: 100_000_000)
            }
        } catch is CancellationError {
            return
        } catch {
            Diagnostics.warn("pairing", "sheet failed: \(explanation(error))")
            phase = .stopped(explanation(error))
        }
    }
}
