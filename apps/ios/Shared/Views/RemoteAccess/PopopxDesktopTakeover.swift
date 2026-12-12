//
//  PopopxDesktopTakeover.swift
//  POPOPX (iOS)
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The full-screen mutual exclusion for a "use from desktop" (remote control) session: while
//  the Mac drives POPOPX over the LAN, this phone must not also drive it — two concurrent
//  controls would fork the end-to-end encryption sequence and the local database state. So the
//  moment the session reaches `connected`, an opaque, non-dismissible lock covers every surface
//  the root view owns, and the only way out is Disconnect (or the Mac hanging up).
//

import SwiftUI
import POPOPXChat

// MARK: - State machine

/// The takeover lock is a pure function of the remote-control session: locked exactly while the
/// core reports `connected`. Every earlier state (searching, verifying a session code) keeps the
/// phone usable — the user must be able to read the code off this screen and confirm it.
enum PopopxDesktopLockState: Equatable {
    case unlocked
    case locked(deviceName: String, endpoint: String?)

    static func state(of session: RemoteCtrlSession?) -> PopopxDesktopLockState {
        guard let session, case let .connected(remoteCtrl, _) = session.sessionState else {
            return .unlocked
        }
        // `deviceViewName` falls back to the numeric id; prefer the human name the core took
        // from the desktop (ctrlDeviceName), then the pairing-reported name, then the id.
        let name = !remoteCtrl.ctrlDeviceName.isEmpty
            ? remoteCtrl.ctrlDeviceName
            : (session.ctrlAppInfo?.deviceName ?? remoteCtrl.deviceViewName)
        return .locked(deviceName: name, endpoint: session.desktopEndpoint)
    }
}

/// Whether a `remoteCtrlStopped(.disconnected)` event should be surfaced as the desktop hanging
/// up. A stop the user requested on this phone flags the session first, so their own tap never
/// raises the "desktop disconnected" notice; only a connected session the user did not stop is
/// a genuine remote hang-up.
enum PopopxDesktopStoppedNotice {
    static func isDesktopHangup(_ session: RemoteCtrlSession?) -> Bool {
        guard let session, case .connected = session.sessionState else { return false }
        return !session.userRequestedStop
    }
}

// MARK: - Side effects

/// The lock screen's two side effects: stopping the session and neutralizing the tab-level
/// swipe-back recognizers while the overlay is up.
@MainActor
enum PopopxDesktopTakeover {
    /// Confirmed Disconnect: mark the session as user-stopped (a racing stop event must not be
    /// reported as a remote hang-up), send the stop command — the core notifies the Mac and
    /// closes the LAN socket — then return to the local session without waiting for the event
    /// round-trip; the late event is ignored because the session is already gone.
    /// A failure keeps the lock screen up and clears the flag so the session keeps its meaning.
    static func disconnect() async -> Error? {
        guard var session = ChatModel.shared.remoteCtrlSession else { return nil }
        session.userRequestedStop = true
        ChatModel.shared.remoteCtrlSession = session
        do {
            try await stopRemoteCtrl()
            switchToLocalSession()
            return nil
        } catch {
            ChatModel.shared.remoteCtrlSession?.userRequestedStop = false
            return error
        }
    }

    /// Best-effort: the navigation stacks under the overlay keep their edge-swipe recognizers;
    /// a locked phone must not pop them unseen. Losing the handle only means the gesture stays
    /// as it was — the overlay itself still covers every tap.
    static func setInteractivePop(_ enabled: Bool) {
        guard let window = SceneDelegate.windowStatic, let root = window.rootViewController else { return }
        var queue: [UIViewController] = [root]
        while let vc = queue.popLast() {
            if let nav = vc as? UINavigationController {
                nav.interactivePopGestureRecognizer?.isEnabled = enabled
            }
            queue.append(contentsOf: vc.children)
            if let presented = vc.presentedViewController { queue.append(presented) }
        }
    }
}

// MARK: - Lock overlay

/// The opaque, non-dismissible takeover screen. It is a plain layer of the root ZStack (not a
/// sheet), so it appears synchronously with the state change and cannot be swiped away; it does
/// not scroll and consumes every touch in the window it covers.
struct PopopxDesktopSessionLockView: View {
    let deviceName: String
    let endpoint: String?
    let onDisconnect: () -> Void

    @Environment(\.colorScheme) private var colorScheme
    @State private var connectedAt = Date()
    @State private var elapsed = durationText(0)
    @State private var timer: Timer?
    @State private var showConfirm = false

    var body: some View {
        ZStack {
            Rectangle()
                .fill(PopopxPalette.base)
                .ignoresSafeArea()
            VStack(spacing: PopopxMetrics.spaceL) {
                Spacer()
                Image(systemName: "desktopcomputer")
                    .font(.system(size: 56))
                    .foregroundStyle(PopopxPalette.brand)
                    .accessibilityHidden(true)
                Text("Desktop in control")
                    .font(PopopxType.title)
                    .foregroundStyle(PopopxPalette.label)
                    .multilineTextAlignment(.center)
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                    row(icon: "desktopcomputer", text: deviceName)
                    if let endpoint {
                        row(icon: "wifi", text: endpoint)
                    }
                    row(icon: "clock", text: String(format: Copy.connectedForFormat, elapsed), monospaced: true)
                }
                .padding(PopopxMetrics.spaceM)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background {
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                        .fill(PopopxPalette.card)
                }
                .popopxCardElevation(colorScheme: colorScheme)
                Text(Copy.explanation)
                    .font(PopopxType.body)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .multilineTextAlignment(.center)
                Spacer()
                PopopxButton(
                    Copy.disconnect,
                    systemImage: "xmark.circle",
                    role: .destructive
                ) {
                    showConfirm = true
                }
                .padding(.bottom, PopopxMetrics.spaceM)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
        }
        .contentShape(Rectangle())
        .accessibilityAddTraits(.isModal)
        .onAppear {
            timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { _ in
                elapsed = durationText(Int(Date.now.timeIntervalSince(connectedAt)))
            }
        }
        .onDisappear {
            _ = timer?.invalidate()
            timer = nil
        }
        .alert(isPresented: $showConfirm) {
            Alert(
                title: Text(Copy.confirmTitle),
                message: Text(Copy.confirmMessage),
                primaryButton: .destructive(Text(Copy.disconnect)) { onDisconnect() },
                secondaryButton: .cancel()
            )
        }
    }

    private func row(icon: String, text: String, monospaced: Bool = false) -> some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: icon)
                .frame(width: 24)
                .foregroundStyle(PopopxPalette.brand)
                .accessibilityHidden(true)
            if monospaced {
                Text(text)
                    .font(PopopxType.body)
                    .monospacedDigit()
                    .foregroundStyle(PopopxPalette.label)
            } else {
                Text(text)
                    .font(PopopxType.body)
                    .foregroundStyle(PopopxPalette.label)
            }
        }
    }

    private enum Copy {
        static let connectedForFormat = NSLocalizedString(
            "Connected for %@",
            comment: "desktop takeover lock: connected duration, %@ is the MM:SS clock"
        )
        static let explanation = NSLocalizedString(
            "The desktop is controlling POPOPX right now. To keep the end-to-end encrypted session secure, this iPhone is locked until you disconnect.",
            comment: "desktop takeover lock: body"
        )
        // Same key as the connect page's confirmation: the act is identical.
        static let confirmTitle = NSLocalizedString(
            "Disconnect desktop?",
            comment: "desktop takeover lock: disconnect confirmation title"
        )
        static let confirmMessage = NSLocalizedString(
            "The desktop session will end immediately. You will be able to use POPOPX on this iPhone again.",
            comment: "desktop takeover lock: disconnect confirmation message"
        )
        static let disconnect = NSLocalizedString(
            "Disconnect",
            comment: "desktop takeover lock: disconnect button"
        )
    }
}
