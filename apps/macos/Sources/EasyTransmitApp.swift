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

    var body: some Scene {
        Window("Easy-Transmit", id: "transfer") {
            ZStack {
                if let local = model.local {
                    Conversation(model: model, local: local)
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
            .frame(minWidth: 560, minHeight: 540)
            .task { await model.prepare() }
            .onDisappear { model.shutdown() }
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
        .defaultSize(width: 720, height: 660)
    }
}
