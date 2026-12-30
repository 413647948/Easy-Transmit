import AppKit
import SwiftUI

func copyText(_ value: String) {
    let board = NSPasteboard.general
    board.clearContents()
    board.setString(value, forType: .string)
}

struct CopyButton: View {
    let title: String
    let value: String
    @State private var copied = false

    var body: some View {
        Button {
            copyText(value)
            copied = true
        } label: {
            Label(copied ? "已拷贝" : title, systemImage: copied ? "checkmark" : "doc.on.doc")
        }
        .task(id: copied) {
            guard copied else { return }
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            copied = false
        }
    }
}

struct Fingerprint: View {
    let device: Device

    private var grouped: String {
        stride(from: 0, to: device.id.count, by: 8)
            .map { String(device.id.dropFirst($0).prefix(8)) }
            .joined(separator: " ")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            Text("\(device.name)指纹").font(.caption).foregroundStyle(.secondary)
            Text(grouped)
                .font(.system(.caption, design: .monospaced))
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

