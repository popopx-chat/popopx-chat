//
//  PopopxSlideToConfirm.swift
//  PopopxMeshUI
//
//  The one destructive-confirmation control: a thumb the user has to carry to the far
//  edge. It is direction-aware (LTR left-to-right, RTL right-to-left), gives progressive
//  haptics on the way, and still exposes a single accessible action, because a slider
//  that only responds to dragging is unusable with VoiceOver or Switch Control.
//

import SwiftUI

#if canImport(UIKit)
import UIKit
#endif

@MainActor
public struct PopopxSlideToConfirm: View {
    private let title: String
    private let confirmedTitle: String
    private let hint: String?
    private let systemImage: String
    private let tint: Color
    private let trackColor: Color
    private let inkColor: Color
    private let onConfirm: () -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.layoutDirection) private var layoutDirection
    @State private var progress: CGFloat = 0
    @State private var armed = false
    @State private var lastHapticStep = 0

    /// `title` is the resting instruction, `confirmedTitle` replaces it once the thumb is
    /// past halfway. Both arrive from the caller: the package has no localization catalog.
    public init(
        title: String,
        confirmedTitle: String,
        hint: String? = nil,
        systemImage: String = "chevron.right",
        tint: Color,
        trackColor: Color,
        inkColor: Color,
        onConfirm: @escaping () -> Void
    ) {
        self.title = title
        self.confirmedTitle = confirmedTitle
        self.hint = hint
        self.systemImage = systemImage
        self.tint = tint
        self.trackColor = trackColor
        self.inkColor = inkColor
        self.onConfirm = onConfirm
    }

    public var body: some View {
        GeometryReader { geometry in
            let height: CGFloat = 56
            let thumb: CGFloat = 48
            let inset: CGFloat = 4
            let travel = max(geometry.size.width - thumb - inset * 2, 1)
            let mirrored = layoutDirection == .rightToLeft

            ZStack(alignment: .leading) {
                Capsule().fill(trackColor)

                Capsule()
                    .fill(tint.opacity(0.20))
                    .frame(width: thumb + inset * 2 + progress * travel)

                Text(progress >= 0.5 ? confirmedTitle : title)
                    .font(.system(.callout, design: .rounded).weight(.semibold))
                    .foregroundStyle(progress >= 0.85 ? tint : inkColor)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .frame(maxWidth: .infinity)
                    .padding(.horizontal, thumb)

                thumbView
                    .offset(x: mirrored ? -(inset + progress * travel) : inset + progress * travel)
                    .gesture(drag(travel: travel, mirrored: mirrored))
            }
            .frame(height: height)
        }
        .frame(height: 56)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(title))
        .accessibilityHint(Text(verbatim: hint ?? ""))
        .accessibilityAddTraits(.isButton)
        // The slide is a shortcut, not the only route: an assistive technology that cannot
        // drag still gets one activation that means the same thing.
        .accessibilityAction { onConfirm() }
    }

    private var thumbView: some View {
        ZStack {
            Circle().fill(armed ? tint : tint.opacity(0.16))
            Image(systemName: systemImage)
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(armed ? inkColor : tint)
                .rotationEffect(.degrees(layoutDirection == .rightToLeft ? 180 : 0))
        }
        .frame(width: 48, height: 48)
        .padding(.vertical, 4)
    }

    private func drag(travel: CGFloat, mirrored: Bool) -> some Gesture {
        DragGesture(minimumDistance: 0)
            .onChanged { value in
                let signed = mirrored ? -value.translation.width : value.translation.width
                let next = min(max(signed / travel, 0), 1)
                progress = next
                if next >= 0.85, !armed {
                    armed = true
                    haptic(.medium)
                } else if next < 0.85 {
                    armed = false
                }
                let step = Int((next * 3).rounded(.down))
                if step > lastHapticStep, step < 3 {
                    lastHapticStep = step
                    haptic(.light)
                }
            }
            .onEnded { _ in
                if progress >= 0.85 {
                    progress = 1
                    haptic(.success)
                    onConfirm()
                } else {
                    lastHapticStep = 0
                    armed = false
                    if reduceMotion {
                        progress = 0
                    } else {
                        withAnimation(.spring(response: 0.32, dampingFraction: 0.82)) {
                            progress = 0
                        }
                    }
                }
            }
    }

    private enum Haptic { case light, medium, success }

    private func haptic(_ kind: Haptic) {
        #if canImport(UIKit)
        switch kind {
        case .light:
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
        case .medium:
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        case .success:
            UINotificationFeedbackGenerator().notificationOccurred(.success)
        }
        #endif
    }
}

#if DEBUG
private struct PopopxSlideToConfirmPreview: View {
    @State private var done = false

    var body: some View {
        VStack(spacing: 24) {
            PopopxSlideToConfirm(
                title: "Slide to erase",
                confirmedTitle: "Release to erase",
                tint: .red,
                trackColor: .red.opacity(0.08),
                inkColor: .primary
            ) { done = true }
            Text(done ? "confirmed" : "waiting")
        }
        .padding()
    }
}

struct PopopxSlideToConfirm_Previews: PreviewProvider {
    static var previews: some View {
        PopopxSlideToConfirmPreview()
    }
}
#endif
