import AppKit
import SwiftUI

/// The palette shared with the Android app.
enum Theme {
    private static func dynamic(_ light: UInt32, _ dark: UInt32) -> Color {
        func color(_ hex: UInt32) -> NSColor {
            NSColor(srgbRed: CGFloat((hex >> 16) & 0xff) / 255, green: CGFloat((hex >> 8) & 0xff) / 255,
                    blue: CGFloat(hex & 0xff) / 255, alpha: 1)
        }
        return Color(nsColor: NSColor(name: nil) { appearance in
            color(appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light)
        })
    }

    static let mint = Color(red: 0x73 / 255, green: 0xdf / 255, blue: 0xca / 255)
    static let primary = dynamic(0x00695c, 0x73dfca)
    static let onPrimary = dynamic(0xffffff, 0x00382f)
    static let tonal = dynamic(0xd9eee8, 0x24413c)
    static let onTonal = dynamic(0x0b4a41, 0xc4ece3)
    static let bubble = dynamic(0xccf5e9, 0x124e46)
    static let fill = dynamic(0xe9efed, 0x2e3736)
}

private struct RoundButton: ButtonStyle {
    let fill: Color
    let ink: Color
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 15, weight: .semibold))
            .foregroundStyle(enabled ? ink : Color.secondary.opacity(0.7))
            .frame(width: 36, height: 36)
            .background(enabled ? fill : Color.secondary.opacity(0.14), in: Circle())
            .contentShape(Circle())
            .scaleEffect(configuration.isPressed ? 0.92 : 1)
            .opacity(configuration.isPressed ? 0.85 : 1)
            .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
            .animation(.easeOut(duration: 0.15), value: enabled)
    }
}

struct Composer: View {
    @ObservedObject var model: TransferModel
    var link: PeerLink?
    let attach: () -> Void
    @FocusState private var focused: Bool

    private var canSend: Bool {
        link?.connected == true && !(link?.draft ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        HStack(alignment: .bottom, spacing: 8) {
            Button(action: attach) { Image(systemName: "paperclip") }
                .buttonStyle(RoundButton(fill: Theme.tonal, ink: Theme.onTonal))
                .help(link?.connected == true ? "发送文件" : "添加待发送文件")
                .accessibilityLabel(link?.connected == true ? "发送文件" : "添加待发送文件")
                .keyboardShortcut("o")

            TextField("", text: draft, prompt: Text(link.map { "发消息给\($0.device.name)" } ?? "发消息给Android"), axis: .vertical)
                .textFieldStyle(.plain)
                .font(.system(size: 14))
                .lineLimit(1...5)
                .focused($focused)
                .onSubmit {
                    if let link { model.sendText(on: link) }
                    focused = true
                }
                .accessibilityLabel("发消息")
                .padding(.horizontal, 16)
                .padding(.vertical, 9)
                .frame(minHeight: 36)
                .background(Theme.fill, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                .contentShape(Rectangle())
                .onTapGesture { focused = true }
                .help(link?.connected == true ? "" : "连接后可发送")

            Button {
                if let link { model.sendText(on: link) }
            } label: { Image(systemName: "arrow.up") }
                .buttonStyle(RoundButton(fill: Theme.primary, ink: Theme.onPrimary))
                .disabled(!canSend)
                .help(link?.connected == true ? "发送" : "连接后可发送")
                .accessibilityLabel("发送")
        }
        .disabled(link == nil)
    }

    private var draft: Binding<String> {
        Binding(
            get: { link?.draft ?? "" },
            set: { link?.draft = $0 }
        )
    }
}
