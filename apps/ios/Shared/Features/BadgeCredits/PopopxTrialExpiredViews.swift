//
//  PopopxTrialExpiredViews.swift
//  POPOPX (iOS)
//
//  The three trial-expired surfaces, mirroring Android's `01-trial-expired-home` and
//  `03-compose-send-locked`:
//  1. the home banner (a warning card above the conversation list, whole card tappable),
//  2. the short capsule in the home status row, where the badge capsule sits while the
//     badge is live (so expiry swaps the entry instead of hiding it),
//  3. the composer lock card that replaces the input bar in every chat except the local
//     notes folder.
//
//  One predicate decides all three: `PopopxTrialExpiredSurfaces.kind(gate:now:)` answers
//  non-nil exactly when `PopopxMembershipGate.allowsMembership(now:)` is false, and nothing
//  else. The entitlement order therefore holds by construction: an active subscription or any
//  remaining bought badge time (a 1000-day voucher included) keeps every surface hidden, and
//  only the expired-all-zero state shows them. A separate `locksComposer` adds the one
//  exemption Android also makes: the local notes folder never locks, because it never touches
//  the server network.
//
//  The expired state has two readings (2026-12-08, user ruling): a device that has ever held
//  bought time reads "⚠ Subscription expired" (renew), one that never bought reads
//  "⚠ Trial expired" (buy). The split is `PopopxMembershipGate.expiredKind`, persisted in the
//  app-group defaults so it survives relaunches; the views here only choose words — the
//  predicate and the lock behavior are identical for both kinds.
//
//  Expiry is a wall-clock event, so each host re-evaluates on a 30 s tick
//  (`popopxMembershipTick`) — the same cadence Android's `rememberPopopxMembershipPhase`
//  uses. The tick also matters while the surfaces are hidden: a badge that expires with
//  the app open must surface without waiting for a relaunch.
//
//  The actions are handed in by the hosts (`PopopxMembershipGate.shared.paywallPresented
//  = true` — the root presents the paywall with the membership notice), so the views stay
//  pure and previewable/testable apart from the singletons.
//

import SwiftUI
import POPOPXChat

// MARK: - Copy

/// English source sentences are the keys (the BadgeCredits convention): `en.lproj` is not
/// written, every other locale carries its own translation, and the i18n gate keeps the
/// sets aligned. The trial wording is byte-identical to Android's base strings so both apps
/// say the same thing in every language; the subscription wording is this round's addition.
enum PopopxTrialExpiredCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX trial expired surfaces")
    }

    /// Banner title, capsule accessibility label. Android: `popopx_trial_expired_badge`.
    static func title(_ kind: PopopxMembershipExpiryKind) -> String {
        switch kind {
        case .trialExpired: key("Trial expired")
        case .subscriptionExpired: key("Subscription expired")
        }
    }

    /// The capsule's visible word, shared by both kinds (the slot is 48 pt; the distinction lives
    /// in the accessibility label and the banner). Android: `popopx_trial_expired_capsule`.
    static let capsule = key("Expired")

    /// Android: `popopx_trial_expired_banner_body`.
    static func bannerBody(_ kind: PopopxMembershipExpiryKind) -> String {
        switch kind {
        case .trialExpired:
            key("Your complimentary server network access has ended. Message history and local data stay available; subscribe to keep sending messages and creating groups.")
        case .subscriptionExpired:
            key("Your subscription has ended. Message history and local data stay available; renew to keep sending messages and creating groups.")
        }
    }

    /// Android: `popopx_trial_expired_compose_title`.
    static func composeTitle(_ kind: PopopxMembershipExpiryKind) -> String {
        switch kind {
        case .trialExpired: key("Trial expired — sending is turned off")
        case .subscriptionExpired: key("Subscription expired — sending is turned off")
        }
    }

    /// Android: `popopx_trial_expired_compose_body`.
    static func composeBody(_ kind: PopopxMembershipExpiryKind) -> String {
        switch kind {
        case .trialExpired:
            key("You can still read history and open your local data. Subscribe to resume sending messages.")
        case .subscriptionExpired:
            key("You can still read history and open your local data. Renew to resume sending messages.")
        }
    }

    /// Reuses the existing "Subscribe" key (already translated in every locale).
    static let subscribe = key("Subscribe")
    /// Reuses the badge capsule's buy hint (already translated in every locale).
    static let subscribeHint = key("Tap to open plans and prices")
}

// MARK: - The one predicate

/// Pure decision helpers shared by the three surfaces. Static and value-in only, so a test
/// can drive every scenario through the gate's test seam without rendering anything.
enum PopopxTrialExpiredSurfaces {
    /// Non-nil exactly when the gate denies membership: trial over, no subscription, no
    /// remaining bought time. Any true arm of `allowsMembership` hides all surfaces.
    static func kind(gate: PopopxMembershipGate = .shared, now: Date = Date()) -> PopopxMembershipExpiryKind? {
        gate.expiredKind(now: now)
    }

    /// Kept for the hosts' boolean branches; equivalent to `kind(...) != nil`.
    static func shows(gate: PopopxMembershipGate = .shared, now: Date = Date()) -> Bool {
        kind(gate: gate, now: now) != nil
    }

    /// The composer locks wherever the surfaces show, except the local notes folder —
    /// it is on-device only and never needed the server network. Android parity.
    static func locksComposer(chatType: ChatType, gate: PopopxMembershipGate = .shared, now: Date = Date()) -> Bool {
        chatType != .local && shows(gate: gate, now: now)
    }
}

// MARK: - The 30 s re-evaluation tick

private struct PopopxMembershipTickModifier: ViewModifier {
    @Binding var tick: Date

    func body(content: Content) -> some View {
        content.task {
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 30_000_000_000)
                tick = Date()
            }
        }
    }
}

extension View {
    /// Re-renders the host every 30 s so a date-driven expiry lands without a relaunch.
    /// Attach once per screen; read the binding in every condition that must re-derive.
    func popopxMembershipTick(_ tick: Binding<Date>) -> some View {
        modifier(PopopxMembershipTickModifier(tick: tick))
    }
}

// MARK: - 1. Home banner

/// The warning card at the top of the conversation list: high-contrast danger wash,
/// warning glyph, title, one-sentence body and a "Subscribe" chip. The whole card is the
/// button (Android makes the same card tappable end to end, chip included).
struct PopopxTrialExpiredBanner: View {
    var kind: PopopxMembershipExpiryKind
    var action: () -> Void

    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        Button(action: action) {
            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.dangerInk)
                    .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: PopopxTrialExpiredCopy.title(kind))
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.dangerInk)
                        .multilineTextAlignment(.leading)
                    Text(verbatim: PopopxTrialExpiredCopy.bannerBody(kind))
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(verbatim: PopopxTrialExpiredCopy.subscribe)
                        .font(PopopxType.caption.weight(.semibold))
                        .foregroundStyle(PopopxPalette.onDanger)
                        .padding(.horizontal, PopopxMetrics.spaceM)
                        .frame(minHeight: PopopxMetrics.spaceXL)
                        .background(PopopxPalette.dangerFill, in: Capsule())
                        .padding(.top, PopopxMetrics.space2XS)
                }

                Spacer(minLength: 0)

                Image(systemName: "chevron.right")
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .padding(.top, PopopxMetrics.space2XS)
                    .accessibilityHidden(true)
            }
            .padding(PopopxMetrics.spaceM)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.dangerFill.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                    .strokeBorder(PopopxPalette.dangerInk.opacity(0.28), lineWidth: PopopxMetrics.hairline)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .popopxCardElevation(colorScheme: colorScheme)
        // One element, not four: VoiceOver reads the title, and the hint says what
        // tapping does — the chip inside is visual, the card is the control.
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: PopopxTrialExpiredCopy.title(kind)))
        .accessibilityHint(Text(verbatim: PopopxTrialExpiredCopy.bannerBody(kind)))
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier("popopx.chats.trialExpiredBanner")
    }
}

// MARK: - 2. Home status-row capsule

/// The slot the badge capsule occupies while the badge is live. It deliberately uses a
/// solid `dangerFill` fill — the one solid capsule in the row — so the expired state is
/// the loudest reading there, and swaps in at the same 48pt height so the row does not
/// jump between states.
struct PopopxTrialExpiredCapsule: View {
    var kind: PopopxMembershipExpiryKind
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(PopopxType.microTag)
                    .accessibilityHidden(true)
                Text(verbatim: PopopxTrialExpiredCopy.capsule)
                    .font(PopopxType.secondary.weight(.semibold))
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
            }
            .foregroundStyle(PopopxPalette.onDanger)
            .padding(.horizontal, PopopxMetrics.spaceM)
            .frame(height: PopopxMetrics.space2XL)
            .background(PopopxPalette.dangerFill, in: Capsule())
            .contentShape(.capsule)
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .accessibilityLabel(Text(verbatim: PopopxTrialExpiredCopy.title(kind)))
        .accessibilityHint(Text(verbatim: PopopxTrialExpiredCopy.subscribeHint))
        .accessibilityIdentifier("popopx.header.trialExpired")
    }
}

// MARK: - 3. Composer lock card

/// Replaces the input bar while the gate denies membership: text, voice, attachments and
/// forwarding all enter through that bar, so disabling it disables every user-initiated
/// send in one place. History above stays untouched, and the in-chat badge gift cards stay
/// tappable — they ride the redemption signaling path, which this card never touches.
/// The whole card opens the paywall, same as the banner.
struct PopopxTrialExpiredComposeLock: View {
    var kind: PopopxMembershipExpiryKind
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "lock.fill")
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.onDanger)
                    .frame(width: PopopxMetrics.spaceL, height: PopopxMetrics.spaceL)
                    .background(PopopxPalette.dangerFill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                    .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: PopopxTrialExpiredCopy.composeTitle(kind))
                        .font(PopopxType.caption.weight(.semibold))
                        .foregroundStyle(PopopxPalette.dangerInk)
                        .multilineTextAlignment(.leading)
                    Text(verbatim: PopopxTrialExpiredCopy.composeBody(kind))
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Spacer(minLength: PopopxMetrics.spaceXS)

                Text(verbatim: PopopxTrialExpiredCopy.subscribe)
                    .font(PopopxType.caption.weight(.semibold))
                    .foregroundStyle(PopopxPalette.onDanger)
                    .padding(.horizontal, PopopxMetrics.spaceM)
                    .frame(minHeight: PopopxMetrics.spaceXL)
                    .background(PopopxPalette.dangerFill, in: Capsule())
            }
            .padding(PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.dangerFill.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(PopopxPalette.dangerInk.opacity(0.28), lineWidth: PopopxMetrics.hairline)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: PopopxTrialExpiredCopy.composeTitle(kind)))
        .accessibilityHint(Text(verbatim: PopopxTrialExpiredCopy.composeBody(kind)))
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier("popopx.compose.trialExpiredLock")
    }
}
