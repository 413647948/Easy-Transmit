import AppKit
import SwiftUI

/// Critically damped-ish springs in the manner of system transitions.
enum IslandMotion {
    private static var reduced: Bool { NSWorkspace.shared.accessibilityDisplayShouldReduceMotion }
    static var expand: Animation {
        reduced ? .easeInOut(duration: 0.2) : .spring(response: 0.46, dampingFraction: 0.78)
    }
    static var collapse: Animation {
        reduced ? .easeInOut(duration: 0.2) : .spring(response: 0.38, dampingFraction: 1.0)
    }
    static var quick: Animation {
        reduced ? .easeInOut(duration: 0.15) : .spring(response: 0.28, dampingFraction: 0.86)
    }
}

private struct Reveal: ViewModifier {
    let amount: Double
    func body(content: Content) -> some View {
        content
            .opacity(amount)
            .blur(radius: (1 - amount) * 8)
            .scaleEffect(0.92 + 0.08 * amount, anchor: .top)
    }
}

private extension AnyTransition {
    static var reveal: AnyTransition {
        if NSWorkspace.shared.accessibilityDisplayShouldReduceMotion { return .opacity }
        let effect = AnyTransition.modifier(active: Reveal(amount: 0), identity: Reveal(amount: 1))
        return .asymmetric(insertion: effect.animation(.easeOut(duration: 0.28).delay(0.08)),
                           removal: effect.animation(.easeIn(duration: 0.12)))
    }
}

/// Hangs from the top edge with concave shoulders, or floats as a capsule.
struct IslandShape: Shape {
    var radius: CGFloat
    var shoulder: CGFloat
    var attached: Bool

    var animatableData: AnimatablePair<CGFloat, CGFloat> {
        get { AnimatablePair(radius, shoulder) }
        set { radius = newValue.first; shoulder = newValue.second }
    }

    func path(in rect: CGRect) -> Path {
        guard attached else {
            let r = min(radius, rect.height / 2)
            return Path(roundedRect: rect, cornerRadius: r, style: .continuous)
        }
        let s = shoulder
        let left = rect.minX + s, right = rect.maxX - s
        let r = min(radius, rect.height - s, (right - left) / 2)
        var p = Path()
        p.move(to: CGPoint(x: rect.minX, y: rect.minY))
        p.addQuadCurve(to: CGPoint(x: left, y: rect.minY + s), control: CGPoint(x: left, y: rect.minY))
        p.addLine(to: CGPoint(x: left, y: rect.maxY - r))
        p.addQuadCurve(to: CGPoint(x: left + r, y: rect.maxY), control: CGPoint(x: left, y: rect.maxY))
        p.addLine(to: CGPoint(x: right - r, y: rect.maxY))
        p.addQuadCurve(to: CGPoint(x: right, y: rect.maxY - r), control: CGPoint(x: right, y: rect.maxY))
        p.addLine(to: CGPoint(x: right, y: rect.minY + s))
        p.addQuadCurve(to: CGPoint(x: rect.maxX, y: rect.minY), control: CGPoint(x: right, y: rect.minY))
        p.closeSubpath()
        return p
    }
}

struct IslandView: View {
    @ObservedObject var state: IslandState
    let activate: () -> Void

    private var layout: IslandLayout { state.layout }

    var body: some View {
        let mode = state.mode
        let size = layout.size(mode)
        let shoulder = mode == .hidden ? 0 : layout.shoulder
        let shape = IslandShape(radius: layout.radius(mode), shoulder: shoulder, attached: layout.attached)
        let lift: CGFloat = state.targeted ? 1.03 : (state.hovering && mode != .drop ? 1.015 : 1)

        ZStack(alignment: .top) {
            shape.fill(Color.black)
                .overlay {
                    if !layout.attached { shape.stroke(Color.white.opacity(0.10), lineWidth: 1) }
                }
                .shadow(color: .black.opacity(mode == .hidden || (layout.attached && mode == .compact) ? 0 : 0.35),
                        radius: 14, y: 6)
            content(mode)
                .frame(width: size.width, height: size.height, alignment: .top)
                .clipShape(IslandShape(radius: layout.radius(mode), shoulder: 0, attached: layout.attached))
        }
        .frame(width: size.width + shoulder * 2, height: size.height)
        .contentShape(shape)
        .onTapGesture { if mode != .hidden && mode != .drop { activate() } }
        .scaleEffect(lift, anchor: .top)
        .opacity(mode == .hidden ? 0 : 1)
        .padding(.top, layout.top)
        .frame(width: IslandLayout.canvas.width, height: IslandLayout.canvas.height, alignment: .top)
        .environment(\.colorScheme, .dark)
        .foregroundStyle(.white)
    }

    @ViewBuilder private func content(_ mode: IslandMode) -> some View {
        ZStack(alignment: .top) {
            switch mode {
            case .hidden:
                Color.clear
            case .compact:
                compact.transition(.reveal)
            case .expanded:
                if let notice = state.notice {
                    expanded(notice).id(notice.kind).transition(.reveal)
                }
            case .drop:
                dropTarget.transition(.reveal)
            }
        }
    }

    // MARK: Compact

    private var compact: some View {
        HStack(spacing: 6) {
            if state.dragging {
                Image(systemName: "arrow.up.doc.fill").foregroundStyle(Theme.mint)
                Spacer(minLength: layout.notch?.width ?? 4)
                Text("拖到这里").foregroundStyle(.white.opacity(0.85))
            } else if let transfer = state.transfer {
                Image(systemName: transfer.outgoing ? "arrow.up.circle.fill" : "arrow.down.circle.fill")
                    .font(.system(size: 15))
                    .foregroundStyle(Theme.mint)
                if !layout.attached {
                    Text(transfer.outgoing ? transfer.name : "正在接收")
                        .lineLimit(1).truncationMode(.middle)
                        .foregroundStyle(.white.opacity(0.85))
                }
                Spacer(minLength: layout.notch?.width ?? 4)
                if let fraction = transfer.fraction {
                    Text("\(Int(fraction * 100))%").monospacedDigit().foregroundStyle(.white.opacity(0.7))
                }
                ProgressRing(fraction: transfer.fraction ?? 0.25).frame(width: 14, height: 14)
            } else {
                Image(systemName: "checkmark.circle.fill").font(.system(size: 15))
                    .foregroundStyle(Color(red: 0.30, green: 0.85, blue: 0.52))
                Spacer(minLength: layout.notch?.width ?? 4)
                Text("完成").foregroundStyle(.white.opacity(0.85))
            }
        }
        .font(.system(size: 12, weight: .medium))
        .lineLimit(1)
        .padding(.horizontal, 12)
        .frame(maxHeight: .infinity)
    }

    // MARK: Expanded

    private func expanded(_ notice: IslandNotice) -> some View {
        HStack(spacing: 12) {
            badge(notice.symbol, notice.tint)
            VStack(alignment: .leading, spacing: 3) {
                Text(verbatim: notice.title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                Text(verbatim: notice.detail)
                    .font(.system(size: 12.5))
                    .foregroundStyle(.white.opacity(0.72))
                    .lineLimit(notice.kind == .text ? 2 : 1)
                    .truncationMode(notice.kind == .text ? .tail : .middle)
            }
            Spacer(minLength: 8)
            Text(notice.kind == .received ? "查看" : "打开")
                .font(.system(size: 12, weight: .medium))
                .padding(.horizontal, 12).padding(.vertical, 6)
                .background(Color.white.opacity(state.hovering ? 0.22 : 0.14), in: Capsule())
        }
        .padding(.horizontal, 18)
        .frame(height: 76)
        .padding(.top, layout.inset)
    }

    private func badge(_ symbol: String, _ tint: Color) -> some View {
        Image(systemName: symbol)
            .font(.system(size: 17, weight: .semibold))
            .foregroundStyle(tint)
            .frame(width: 40, height: 40)
            .background(tint.opacity(0.18), in: Circle())
    }

    // MARK: Drop

    private var dropTarget: some View {
        HStack(spacing: 12) {
            badge(state.targeted ? "arrow.up" : "iphone", Theme.mint)
                .scaleEffect(state.targeted ? 1.08 : 1)
            VStack(alignment: .leading, spacing: 3) {
                Text(state.targeted ? "松开以发送" : "拖到这里发送")
                    .font(.system(size: 14, weight: .semibold))
                Text(verbatim: state.connected ? "发送到 \(state.peer)" : "\(state.peer) 未连接，连接后自动发送")
                    .font(.system(size: 12))
                    .foregroundStyle(.white.opacity(0.65))
                    .lineLimit(1)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 16)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.mint.opacity(state.targeted ? 0.16 : 0.05),
                    in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(Theme.mint.opacity(state.targeted ? 0.9 : 0.45),
                              style: StrokeStyle(lineWidth: 1.5, dash: state.targeted ? [] : [6, 5]))
        }
        .padding(12)
        .frame(height: 112)
        .padding(.top, layout.inset)
    }
}

private struct ProgressRing: View {
    let fraction: Double
    var body: some View {
        ZStack {
            Circle().stroke(Color.white.opacity(0.2), lineWidth: 2.5)
            Circle().trim(from: 0, to: max(0.03, fraction))
                .stroke(Theme.mint, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
                .rotationEffect(.degrees(-90))
                .animation(.easeOut(duration: 0.25), value: fraction)
        }
    }
}
