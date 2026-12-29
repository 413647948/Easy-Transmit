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
    var centered = false

    private var grouped: String {
        stride(from: 0, to: device.id.count, by: 8)
            .map { String(device.id.dropFirst($0).prefix(8)) }
            .joined(separator: " ")
    }

    var body: some View {
        VStack(alignment: centered ? .center : .leading, spacing: 5) {
            Text("\(device.name)指纹").font(.caption).foregroundStyle(.secondary)
            Text(grouped)
                .font(.system(centered ? .body : .caption, design: .monospaced))
                .multilineTextAlignment(centered ? .center : .leading)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

struct PairingSheet: View {
    let local: Device
    let confirm: (Device) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var code = ""
    @State private var candidate: Device?
    @State private var checked = false
    @State private var problem: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack {
                Text(candidate == nil ? "添加可信设备" : "核对设备指纹").font(.title2.bold())
                Spacer()
                CopyButton(title: "拷贝本机配对码", value: local.certificate)
            }
            if let candidate {
                Text("请当面或通过可信渠道逐一核对双方的完整指纹。")
                VStack(alignment: .leading, spacing: 14) {
                    Fingerprint(device: local)
                    Divider()
                    Fingerprint(device: candidate)
                }
                .padding()
                .background(.quaternary, in: RoundedRectangle(cornerRadius: 10))
                Toggle("已核对指纹，允许连接后自动接收对方的文件", isOn: $checked)
            } else {
                Text("双方互换配对码，再核对指纹。配对码只包含公开证书。")
                    .foregroundStyle(.secondary)
                TextField("设备备注（可选）", text: $name).textFieldStyle(.roundedBorder)
                VStack(alignment: .leading, spacing: 6) {
                    Text("对方配对码").font(.headline)
                    TextEditor(text: $code)
                        .font(.system(.body, design: .monospaced))
                        .frame(height: 112)
                        .overlay(RoundedRectangle(cornerRadius: 5).stroke(.quaternary))
                }
                if let problem {
                    Text(problem).foregroundStyle(.red).fixedSize(horizontal: false, vertical: true)
                }
            }
            HStack {
                Button("取消") { dismiss() }.keyboardShortcut(.cancelAction)
                Spacer()
                if let candidate {
                    Button("返回修改") {
                        self.candidate = nil
                        checked = false
                    }
                    Button("信任并保存") {
                        confirm(candidate)
                        dismiss()
                    }
                    .keyboardShortcut(.defaultAction)
                    .disabled(!checked)
                } else {
                    Button("核对指纹", action: review)
                        .keyboardShortcut(.defaultAction)
                        .disabled(code.isEmpty)
                }
            }
        }
        .padding(24)
        .frame(width: 530)
    }

    private func review() {
        let label = name.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            let device = try Device(name: label.isEmpty ? "设备" : String(label.prefix(24)),
                                    certificate: code.trimmingCharacters(in: .whitespacesAndNewlines))
            guard device.id != local.id else {
                problem = "这是本机的配对码，请粘贴对方的配对码。"
                return
            }
            problem = nil
            candidate = device
        } catch {
            problem = explanation(error)
        }
    }
}
