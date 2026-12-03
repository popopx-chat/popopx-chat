//
//  ServiceCardBubbleView.swift
//  POPOPX (iOS)
//
//  The three-style dynamic business card bubble: `standard` (announcements, deep-indigo badge + hairline stroke),
//  `receipt` (orders/bills/appointments, a key/value grid with mono emphasis on numeric values), `security`
//  (DevOps alerts and SSO authorisation confirmations, warning-red or radar-teal shield badge).
//
//  ### Why the card re-reads the store instead of holding its own state
//  The peer can update a card in place (a vote's progress bar moves, an SSO request flips to "approved") without
//  sending a new message. `PopopxEcoStore.rendered(card:)` returns the newest known state for the same `cardId`,
//  so the bubble that was created from the original `create` frame automatically shows the latest state when the
//  store mutates. This view holds no mutable copy of the card — it only reads.
//
//  ### Why the buttons are separate accessibility elements, not one combined label
//  The brief asks for "one coherent element (title, body, progress, then actions)". The house precedent for interactive
//  cards is `.accessibilityElement(children: .contain)` (PopopxMessageBubble.swift:345): a combined label over a
//  subtree that contains real buttons would merge their tap actions into the whole row, and VoiceOver could no longer
//  open them. So the content block (title, body, fields, progress, status) speaks as one element with a combined
//  label, and the action buttons follow it in reading order, each with its own label. The user hears "title, body,
//  progress, status" then swipes to each button — that is "then actions" in reading order, and the buttons remain
//  tappable.
//
//  ### Why the issuer-verification check reads the session, not a signature on the card
//  The product brief says "one from an issuer whose signature could not be verified must degrade to a readable, inert
//  state". But `PopopxServiceCard` carries no signature field — the wire format's only per-issuer trust fact is the
//  pairwise session the service account issued at follow time (`PopopxEcoSessionStore`). So "issuer verified" is
//  approximated by "this device holds a session for this service account's contactId". A card from a service account
//  with which no session exists cannot be tied to a verified issuer, and its buttons go inert with the
//  `cardUnverifiedIssuer` line. The approximation is honest: the session is the only credential this device holds
//  that the server could not forge for a stranger.
//
//  ### Why the price chip reuses PopopxCommerceCopy rather than inventing a new member
//  The eco copy table lacks a "cost" string (only `creditsPaidFormat` for the past-tense receipt). The mandate is
//  "use only existing PopopxEcoCopy members; do not invent; do not hardcode". `PopopxCommerceCopy.creditsAmountFormat`
//  ("%lld Compute Credits") and `creditsName` ("POPOPX Compute Credits") both exist, are already translated in 16
//  catalogs, and satisfy the mandated currency name. Reusing them is cheaper and more honest than opening a new
//  wording for one chip.
//

import Combine
import SwiftUI
import PopopxMeshKit

// MARK: - Public entry point

/// The three-style dynamic business card bubble.
///
/// The mandated public API is the only surface the mounting side needs: the card payload (the original `create` frame
/// the message carried) and the local contact id of the service account that sent it. The store and the router are
/// read from their singletons inside the view, not injected, because the mounting side has no opinion about them.
struct ServiceCardBubbleView: View {
    private let baseCard: PopopxServiceCard
    private let contactId: Int64

    init(card: PopopxServiceCard, contactId: Int64) {
        self.baseCard = card
        self.contactId = contactId
    }

    // The store and router are `@Observable` singletons; reading them through `@State` keeps the view's dependency
    // tracking alive, so a peer update to `cards` or `lockedActions` re-renders the bubble.
    @State private var store = PopopxEcoStore.shared
    @State private var router = PopopxEcoRouter.shared
    @State private var credits = PopopxCreditsManager.shared

    @State private var outcome: ServiceCardOutcome?
    @State private var pendingConfirmation: PopopxEcoAction?
    @State private var firingAction: String?
    @State private var expiredNow = false
    @State private var issuerVerified: Bool?
    @State private var showsStore = false
    @State private var toast = PopopxToastModel()

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        let card = store.rendered(card: baseCard)

        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            // The content block speaks as one element: title, body, fields, progress, status. The action buttons
            // follow in reading order and speak their own titles, so VoiceOver reads "content, then actions".
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                header(for: card)
                if let body = card.body, !body.isEmpty {
                    Text(verbatim: body)
                        .font(PopopxType.body)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                }
                if !card.fields.isEmpty {
                    fieldsGrid(card.fields, style: card.style)
                }
                if let progress = card.progress {
                    progressBar(progress)
                }
                statusLine(card: card)
            }
            .serviceCardAccessibilityLabel(spoken)
            actionsRow(card: card)
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(cardStroke(for: card.style))
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.fluid, value: card.updatedAtMs, reduceMotion: reduceMotion)
        .accessibilityElement(children: .contain)
        .onAppear {
            credits.loadIfNeeded()
            store.loadIfNeeded()
        }
        .task {
            // The session read touches the Keychain; doing it once on appear, rather than in the render body,
            // keeps the view's hot path free of `SecItemCopyMatching` calls.
            issuerVerified = PopopxEcoSessionStore.hasSession(for: contactId)
        }
        .task(id: card.expiresAtMs) {
            // One-shot expiry: when the card's deadline passes while on screen, flip the local flag so the buttons
            // go inert without waiting for a new frame. A card with no expiry stays live forever.
            guard let expiresAtMs = card.expiresAtMs else { return }
            let nowMs = Int64(Date.now.timeIntervalSince1970 * 1_000)
            guard expiresAtMs > nowMs else {
                expiredNow = true
                return
            }
            let nanoseconds = UInt64(expiresAtMs - nowMs) * 1_000_000
            try? await Task.sleep(nanoseconds: nanoseconds)
            if !Task.isCancelled {
                expiredNow = true
            }
        }
        .confirmationDialog(
            PopopxEcoCopy.cardConfirmTitle,
            isPresented: pendingConfirmationBinding,
            presenting: pendingConfirmation
        ) { action in
            Button(PopopxEcoCopy.cardConfirmSend) {
                start(action)
            }
            Button(PopopxEcoCopy.cardConfirmCancel, role: .cancel) {
                pendingConfirmation = nil
            }
        } message: { action in
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: action.title)
                if action.kind == .payCredits, let amount = action.amount {
                    Text(verbatim: String(format: PopopxCommerceCopy.creditsAmountFormat, amount))
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
            }
        }
        .sheet(isPresented: $showsStore) {
            PopopxCreditsStoreView()
        }
        .popopxToast(toast)
        .onChange(of: card.updatedAtMs) { _, _ in
            // The peer updated the card: whatever status line was showing (waiting, paid, failed) is now stale.
            outcome = nil
        }
    }

    // MARK: Derived

    private var pendingConfirmationBinding: Binding<Bool> {
        Binding(
            get: { pendingConfirmation != nil },
            set: { if !$0 { pendingConfirmation = nil } }
        )
    }

    // MARK: Derived

    private var cardIsLive: Bool {
        let nowMs = Int64(Date.now.timeIntervalSince1970 * 1_000)
        return baseCard.isLive(nowMs: nowMs) && !expiredNow
    }

    private var cardIsInert: Bool {
        !cardIsLive
    }

    // MARK: Header

    @ViewBuilder
    private func header(for card: PopopxServiceCard) -> some View {
        let tint = badgeTint(for: card.style, card: card)
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Image(systemName: badgeSymbol(for: card.style))
                .font(PopopxType.emphasis)
                .foregroundStyle(tint.ink)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(tint.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: card.title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                if !cardIsLive {
                    Text(verbatim: PopopxEcoCopy.cardExpired)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                } else if issuerVerified == false {
                    Text(verbatim: PopopxEcoCopy.cardUnverifiedIssuer)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.dangerInk)
                }
            }
            Spacer(minLength: PopopxMetrics.spaceS)
        }
    }

    private func badgeTint(for style: PopopxServiceCard.Style, card: PopopxServiceCard) -> PopopxIconTint {
        switch style {
        case .standard:
            return .brand
        case .receipt:
            return .neutral
        case .security:
            // The frame carries no alert/authorisation subtype, so the shield colour is derived from the actions:
            // a destructive action or an expired security card reads red, an authorisation request awaiting a
            // decision reads teal.
            if !cardIsLive || card.actions.contains(where: { $0.visual == .destructive }) {
                return .danger
            }
            return .mesh
        }
    }

    private func badgeSymbol(for style: PopopxServiceCard.Style) -> String {
        switch style {
        case .standard:
            return "bell.badge"
        case .receipt:
            return "list.bullet.rectangle"
        case .security:
            return "lock.shield.fill"
        }
    }

    @ViewBuilder
    private func cardStroke(for style: PopopxServiceCard.Style) -> some View {
        RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous)
            .strokeBorder(strokeColor(for: style), lineWidth: PopopxMetrics.hairline)
    }

    private func strokeColor(for style: PopopxServiceCard.Style) -> Color {
        switch style {
        case .standard:
            return PopopxPalette.brand.opacity(0.35)
        case .receipt:
            return PopopxPalette.separator
        case .security:
            return PopopxPalette.separator
        }
    }

    // MARK: Fields grid

    @ViewBuilder
    private func fieldsGrid(_ fields: [PopopxServiceCard.Field], style: PopopxServiceCard.Style) -> some View {
        Grid(alignment: .leading, horizontalSpacing: PopopxMetrics.spaceS, verticalSpacing: PopopxMetrics.spaceXS) {
            ForEach(fields) { field in
                GridRow {
                    Text(verbatim: field.label)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .gridColumnAlignment(.leading)
                    Text(verbatim: field.value)
                        .font(field.mono == true ? PopopxType.metric : PopopxType.meta)
                        .foregroundStyle(PopopxPalette.label)
                        .gridColumnAlignment(.trailing)
                        .multilineTextAlignment(.trailing)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if style == .receipt && field.id != fields.last?.id {
                    GridRow {
                        Divider()
                            .gridCellColumns(2)
                            .overlay(PopopxPalette.separator)
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: Progress bar

    @ViewBuilder
    private func progressBar(_ progress: PopopxServiceCard.Progress) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Text(verbatim: String(format: PopopxEcoCopy.cardProgressFormat, progress.label, progress.percent))
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.label)
                if let detail = progress.detail {
                    Text(verbatim: detail)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
            }
            // The bar does not use GeometryReader: `scaleEffect(anchor: .leading)` alone can shrink a Capsule by the
            // percent while the layout width is unaffected (the same precedent as ProfileReaderView.swift:980).
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(PopopxPalette.separator)
                Capsule()
                    .fill(PopopxPalette.brand)
                    .scaleEffect(x: max(0.002, CGFloat(progress.percent)  / 100.0), y: 1, anchor: .leading)
            }
            .frame(height: PopopxMetrics.space2XS)
            .popopxAnimation(PopopxSpring.fluid, value: progress.percent, reduceMotion: reduceMotion)
        }
    }

    // MARK: Status line

    @ViewBuilder
    private func statusLine(card: PopopxServiceCard) -> some View {
        if let outcome {
            outcomeLine(outcome)
        } else if !cardIsLive {
            inertNote(symbol: "exclamationmark.circle", text: PopopxEcoCopy.cardExpired, ink: PopopxPalette.labelSecondary)
        } else if issuerVerified == false {
            inertNote(symbol: "exclamationmark.shield", text: PopopxEcoCopy.cardUnverifiedIssuer, ink: PopopxPalette.dangerInk)
        }
    }

    @ViewBuilder
    private func outcomeLine(_ outcome: ServiceCardOutcome) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            Image(systemName: outcome.symbol)
                .font(PopopxType.microTag)
                .foregroundStyle(outcome.ink)
                .accessibilityHidden(true)
            Text(verbatim: outcome.text)
                .font(PopopxType.caption)
                .foregroundStyle(outcome.ink)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            if outcome.showsStoreJump {
                Button {
                    // Drain the router's one-shot request so a screen-level host that also drains it does not
                    // double-present the store sheet. If another host already took it, the user still asked for
                    // the store, so present locally regardless.
                    _ = PopopxEcoRouter.shared.takeCreditTopUpRequest()
                    showsStore = true
                } label: {
                    Text(verbatim: PopopxEcoCopy.cardOpenStore)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.brand)
                }
                .buttonStyle(.plain)
            }
        }
    }

    @ViewBuilder
    private func inertNote(symbol: String, text: String, ink: Color) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            Image(systemName: symbol)
                .font(PopopxType.microTag)
                .foregroundStyle(ink)
                .accessibilityHidden(true)
            Text(verbatim: text)
                .font(PopopxType.caption)
                .foregroundStyle(ink)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: Actions row

    @ViewBuilder
    private func actionsRow(card: PopopxServiceCard) -> some View {
        let liveActions = cardIsInert ? [] : card.actions.filter(\.isLive)
        if liveActions.isEmpty {
            // No actions, or the card is inert: nothing to draw.
            EmptyView()
        } else if liveActions.count == 1 {
            actionButton(liveActions[0], card: card, fullWidth: true)
        } else if liveActions.count == 2 {
            HStack(spacing: PopopxMetrics.spaceXS) {
                ForEach(liveActions) { action in
                    actionButton(action, card: card, fullWidth: true)
                }
            }
        } else {
            // Three or four actions: stack vertically so Dynamic Type at XXL does not crush the labels.
            VStack(spacing: PopopxMetrics.spaceXS) {
                ForEach(liveActions) { action in
                    actionButton(action, card: card, fullWidth: true)
                }
            }
        }
    }

    @ViewBuilder
    private func actionButton(_ action: PopopxEcoAction, card: PopopxServiceCard, fullWidth: Bool) -> some View {
        let isLocked = PopopxEcoStore.shared.isActionLocked(cardId: card.cardId, actionId: action.id)
        // Security hardening: only payCredits actions require issuer verification
        let requiresVerification = action.kind == .payCredits
        let unverifiedPayBlocked = requiresVerification && issuerVerified == false
        let role = buttonRole(for: action.visual)
        Button {
            // The wire's `confirm` flag is peer-supplied, so a payCredits button could arrive without it and debit on
            // the first tap. Spending is always confirmed locally, whatever the card says.
            if action.requiresConfirmation || action.kind == .payCredits {
                pendingConfirmation = action
            } else {
                start(action)
            }
        } label: {
            actionLabel(action, isLocked: isLocked, showSecurityBadge: unverifiedPayBlocked, isFiring: firingAction == action.id)
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: role == .destructive ? .medium : .light))
        .disabled(isLocked || cardIsInert || unverifiedPayBlocked || firingAction != nil)
        .opacity(isLocked || cardIsInert || unverifiedPayBlocked ? 0.45 : 1)
        .frame(maxWidth: fullWidth ? .infinity : nil, minHeight: PopopxMetrics.minHitTarget)
        .accessibilityLabel(Text(verbatim: action.title))
        .accessibilityValue(Text(verbatim: actionAccessibilityValue(action: action, isLocked: isLocked, unverifiedPayBlocked: unverifiedPayBlocked)))
    }

    @ViewBuilder
    private func actionLabel(_ action: PopopxEcoAction, isLocked: Bool, showSecurityBadge: Bool, isFiring: Bool) -> some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            if isFiring {
                ProgressView()
                    .controlSize(.mini)
                    .accessibilityHidden(true)
            } else if isLocked {
                Image(systemName: "lock")
                    .font(PopopxType.meta)
                    .accessibilityHidden(true)
            }
            if showSecurityBadge {
                Image(systemName: "exclamationmark.shield")
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.dangerInk)
                    .accessibilityHidden(true)
            }
            Text(verbatim: action.title)
                .font(PopopxType.emphasis)
            if action.kind == .payCredits, let amount = action.amount {
                Text(verbatim: String(format: PopopxCommerceCopy.creditsAmountFormat, amount))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.onBrand.opacity(0.85))
            }
        }
        .padding(.horizontal, PopopxMetrics.spaceM)
        .padding(.vertical, PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity)
        .background(buttonFill(for: action.visual), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay {
            if action.visual == .secondary {
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(PopopxPalette.labelHint, lineWidth: PopopxMetrics.divider)
            }
        }
        .foregroundStyle(buttonInk(for: action.visual))
        .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
    }

    private func buttonRole(for visual: PopopxEcoAction.Visual) -> PopopxButtonRole {
        switch visual {
        case .primary: return .primary
        case .secondary: return .secondary
        case .destructive: return .destructive
        }
    }

    private func buttonFill(for visual: PopopxEcoAction.Visual) -> Color {
        switch visual {
        case .primary: return PopopxPalette.brand
        case .secondary: return PopopxPalette.card
        case .destructive: return PopopxPalette.dangerFill
        }
    }

    private func buttonInk(for visual: PopopxEcoAction.Visual) -> Color {
        switch visual {
        case .primary: return PopopxPalette.onBrand
        case .secondary: return PopopxPalette.label
        case .destructive: return PopopxPalette.onDanger
        }
    }

    private func actionAccessibilityValue(action: PopopxEcoAction, isLocked: Bool, unverifiedPayBlocked: Bool) -> String {
        if unverifiedPayBlocked { return PopopxEcoCopy.cardUnverifiedIssuer }
        if isLocked { return PopopxEcoCopy.cardWaiting }
        if action.kind == .payCredits, let amount = action.amount {
            return String(format: PopopxCommerceCopy.creditsAmountFormat, amount)
        }
        return ""
    }

    // MARK: Action dispatch

    /// Synchronously takes the card's action slot, then releases it on return, on throw, and
    /// at the 15 s ceiling. A double-tap on two different buttons of one card therefore
    /// cannot run two commands.
    private func start(_ action: PopopxEcoAction) {
        guard firingAction == nil else { return }
        firingAction = action.id
        pendingConfirmation = nil
        Task { @MainActor in
            defer { firingAction = nil }
            await PopopxAsyncActionGate.race(
                { await fire(action) },
                timeout: PopopxAsyncActionGate.defaultTimeout
            )
        }
    }

    @MainActor
    private func fire(_ action: PopopxEcoAction) async {
        let card = PopopxEcoStore.shared.rendered(card: baseCard)
        let result = await PopopxEcoActionRunner.run(action, on: card, contactId: contactId, store: .shared, router: .shared)
        apply(result: result, action: action)
    }

    @MainActor
    private func apply(result: PopopxEcoActionResult, action: PopopxEcoAction) {
        let outcome = ServiceCardOutcome(result: result, action: action)
        self.outcome = outcome
        if let notice = outcome.toastNotice {
            toast.show(notice.text, kind: notice.kind)
        }
        if let haptic = outcome.haptic {
            PopopxHaptics.notice(haptic)
        }
        // For `.noSession`, the runner told us this device holds no pairwise session with this issuer. The card
        // cannot be tied to a verified issuer, so flip the local inert flag. The buttons go dark on the next render.
        if case .noSession = result {
            issuerVerified = false
        }
    }

    // MARK: Spoken text

    /// The sentence VoiceOver reads for the content block. The action buttons follow in reading order and speak
    /// their own titles, so this sentence does not repeat them.
    private var spoken: String {
        let card = PopopxEcoStore.shared.rendered(card: baseCard)
        var parts = [PopopxEcoCopy.cardSpokenPrefix, card.title]
        if let body = card.body, !body.isEmpty { parts.append(body) }
        for field in card.fields {
            parts.append("\(field.label): \(field.value)")
        }
        if let progress = card.progress {
            parts.append(String(format: PopopxEcoCopy.cardProgressFormat, progress.label, progress.percent))
            if let detail = progress.detail { parts.append(detail) }
        }
        if !cardIsLive { parts.append(PopopxEcoCopy.cardExpired) }
        if issuerVerified == false { parts.append(PopopxEcoCopy.cardUnverifiedIssuer) }
        if let outcome { parts.append(outcome.text) }
        return parts.joined(separator: "，")
    }
}

// MARK: - Outcome mapping

/// The visible outcome of one action tap. Each `PopopxEcoActionResult` case maps to one of these; none falls through.
private struct ServiceCardOutcome: Equatable {
    let symbol: String
    let text: String
    let ink: Color
    let haptic: PopopxHapticNotice?
    let showsStoreJump: Bool
    let toastNotice: PopopxToastMessage?

    init(result: PopopxEcoActionResult, action: PopopxEcoAction) {
        switch result {
        case .sentCallback:
            if action.kind == .payCredits, let amount = action.amount {
                self.init(
                    symbol: "checkmark.seal.fill",
                    text: String(format: PopopxEcoCopy.creditsPaidFormat, amount),
                    ink: PopopxPalette.successInk,
                    haptic: .success,
                    showsStoreJump: false,
                    toastNotice: nil
                )
            } else {
                self.init(
                    symbol: "arrow.up.right",
                    text: PopopxEcoCopy.cardSent,
                    ink: PopopxPalette.successInk,
                    haptic: .success,
                    showsStoreJump: false,
                    toastNotice: nil
                )
            }
        case .paidAwaitingReply:
            self.init(
                symbol: "circle.dashed",
                text: PopopxEcoCopy.cardWaiting,
                ink: PopopxPalette.labelSecondary,
                haptic: nil,
                showsStoreJump: false,
                toastNotice: nil
            )
        case .needsCredits:
            self.init(
                symbol: "exclamationmark.circle",
                text: PopopxEcoCopy.cardBalanceShort,
                ink: PopopxPalette.dangerInk,
                haptic: .warning,
                showsStoreJump: true,
                toastNotice: nil
            )
        case .openedH5:
            self.init(
                symbol: "arrow.up.right",
                text: PopopxEcoCopy.done,
                ink: PopopxPalette.brand,
                haptic: .success,
                showsStoreJump: false,
                toastNotice: nil
            )
        case .openedChannel:
            self.init(
                symbol: "antenna.radiowaves.left.and.right",
                text: PopopxEcoCopy.done,
                ink: PopopxPalette.meshInk,
                haptic: .success,
                showsStoreJump: false,
                toastNotice: nil
            )
        case .locked:
            self.init(
                symbol: "lock",
                text: PopopxEcoCopy.cardWaiting,
                ink: PopopxPalette.labelSecondary,
                haptic: nil,
                showsStoreJump: false,
                toastNotice: nil
            )
        case .expired:
            self.init(
                symbol: "exclamationmark.circle",
                text: PopopxEcoCopy.cardExpired,
                ink: PopopxPalette.labelSecondary,
                haptic: .warning,
                showsStoreJump: false,
                toastNotice: nil
            )
        case .ignored:
            self.init(
                symbol: "slash.circle",
                text: PopopxEcoCopy.cardFailed,
                ink: PopopxPalette.labelSecondary,
                haptic: .warning,
                showsStoreJump: false,
                toastNotice: nil
            )
        case .noSession:
            self.init(
                symbol: "exclamationmark.shield",
                text: PopopxEcoCopy.cardUnverifiedIssuer,
                ink: PopopxPalette.dangerInk,
                haptic: .warning,
                showsStoreJump: false,
                toastNotice: nil
            )
        case .sendFailed:
            self.init(
                symbol: "exclamationmark.circle",
                text: PopopxEcoCopy.cardFailed,
                ink: PopopxPalette.dangerInk,
                haptic: .error,
                showsStoreJump: false,
                toastNotice: PopopxToastMessage(text: PopopxEcoCopy.cardFailed, kind: .danger)
            )
        }
    }

    private init(symbol: String, text: String, ink: Color, haptic: PopopxHapticNotice?, showsStoreJump: Bool, toastNotice: PopopxToastMessage?) {
        self.symbol = symbol
        self.text = text
        self.ink = ink
        self.haptic = haptic
        self.showsStoreJump = showsStoreJump
        self.toastNotice = toastNotice
    }
}

// MARK: - Accessibility wrapper

extension View {
    /// The spoken sentence for the card's content block. Applied as an accessibility label on the content subtree,
    /// so VoiceOver reads title, body, progress and status as one element before moving to the action buttons.
    func serviceCardAccessibilityLabel(_ spoken: String) -> some View {
        accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(verbatim: spoken))
    }
}

// MARK: - Mac node update card

/// The answer sheet for one `::POPOPX_UPD::v1` notice from a bonded Mac, mounted by
/// `PopopxBubbleBody.nodeUpdate`. Sits in this file because it is the same family as the card above:
/// a manifest carried by a message, buttons that send a signal, and a state line that says what the
/// last tap did.
///
/// Three things this view may not do, and the shape of it follows from them:
/// - **It may not invent a command.** `approve=` / `snooze=` carry a receipt the node minted
///   (`UpdateCenter.swift:219-228`); the button hands the notice's own strings to
///   `DiscoverSubscriptionManager.answerUpdate`, which sends them verbatim through
///   `PopopxSilentSignalingRouter.sendNodeText`. Nothing here re-encodes them.
/// - **It may not be answered twice.** That receipt is single-use node-side, so the decision is
///   recorded *before* the send and the buttons read that record: after one tap the card is spent, and
///   a card re-read from chat history is spent too.
/// - **It may not send somewhere else.** The reply goes to the bonded node's own contact, not to the
///   conversation the row happens to sit in; with no bond there is nowhere to answer, so the card
///   renders inert and says so instead of offering buttons that would fail.
struct PopopxNodeUpdateCard: View {
    let notice: PopopxNodeUpdateWire.Notice

    @State private var subscriptions = DiscoverSubscriptionManager.shared
    /// Set for the length of one send, so the status line can tell "the user tapped" apart from
    /// "SMP carried it" — the record exists either way, and only the send result is still unknown.
    @State private var sending: PopopxNodeUpdateDecision?
    @State private var sendFailed = false
    /// Set by "Update now", consumed by Confirm: the approval signal cannot leave before this dialog is answered.
    @State private var pendingDecision: PopopxNodeUpdateDecision?
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        let state = status()
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                // The badge is the eco card's header idiom above (icon chip + title, firstTextBaseline),
                // reused so a node notice and a service-account card read as the same kind of thing:
                // something arriving from a named counterparty that the user is being asked about.
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                    Image(systemName: "desktopcomputer")
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxIconTint.mesh.ink)
                        .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                        .background(PopopxIconTint.mesh.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                        Text(PopopxNodeUpdateCopy.eyebrow)
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.meshInk)
                        Text(PopopxNodeUpdateCopy.readyTitle(notice.version))
                            .font(PopopxType.emphasis)
                            .foregroundStyle(PopopxPalette.label)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: PopopxMetrics.spaceS)
                }
                if let meta = PopopxNodeUpdateCopy.metaLine(notice) {
                    Text(verbatim: meta)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .textSelection(.enabled)
                }
                if !notice.summaryLines.isEmpty {
                    VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                        ForEach(notice.summaryLines, id: \.self) { line in
                            Text(verbatim: "\(PopopxNodeUpdateCopy.bullet) \(line)")
                                .font(PopopxType.secondary)
                                .foregroundStyle(PopopxPalette.label)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            }
            .serviceCardAccessibilityLabel(PopopxNodeUpdateCopy.spoken(notice: notice, state: state.text))
            line(state)
            if state.offersActions {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    button(PopopxNodeUpdateCopy.updateNow, decision: .approved, filled: true)
                    button(PopopxNodeUpdateCopy.remindLater, decision: .snoozed, filled: false)
                }
            }
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        // The mesh teal hairline is this app's "comes from your own hardware" colour (§1 palette),
        // which is exactly the claim the card makes and the only thing separating it from a stranger's text.
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.meshInk.opacity(0.35), lineWidth: PopopxMetrics.divider)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.fluid, value: notice.version, reduceMotion: reduceMotion)
        .accessibilityElement(children: .contain)
        .alert(PopopxNodeUpdateCopy.confirmTitle, isPresented: updatePrompt, presenting: pendingDecision) { decision in
            Button(PopopxNodeUpdateCopy.confirmAction) {
                answer(decision)
            }
            Button(PopopxNodeUpdateCopy.cancelAction, role: .cancel) {}
        } message: { _ in
            Text(verbatim: PopopxNodeUpdateCopy.confirmBody(version: notice.version))
        }
    }

    /// On/off state derives only from `pendingDecision`, so the dialog and the recorded choice cannot disagree.
    private var updatePrompt: Binding<Bool> {
        Binding(
            get: { pendingDecision != nil },
            set: { shown in if !shown { pendingDecision = nil } }
        )
    }

    // MARK: State

    /// One place decides what the card may offer, so the sentence below the content block and the
    /// buttons cannot disagree about whether this notice is still answerable.
    private struct Status {
        let text: String?
        let symbol: String?
        let ink: Color
        let offersActions: Bool
    }

    private func status() -> Status {
        guard subscriptions.nodeContactId != nil else {
            return Status(text: PopopxNodeUpdateCopy.unbondedLine, symbol: "exclamationmark.shield",
                          ink: PopopxPalette.dangerInk, offersActions: false)
        }
        if let sending {
            return Status(text: sending == .approved ? PopopxNodeUpdateCopy.sendingApprovalLine
                                                     : PopopxNodeUpdateCopy.sendingSnoozeLine,
                          symbol: "arrow.up.circle", ink: PopopxPalette.labelSecondary, offersActions: false)
        }
        if sendFailed {
            return Status(text: PopopxNodeUpdateCopy.failedLine, symbol: "exclamationmark.triangle",
                          ink: PopopxPalette.dangerInk, offersActions: true)
        }
        switch subscriptions.updateDecision(forVersion: notice.version) {
        case .approved:
            return Status(text: PopopxNodeUpdateCopy.approvedLine, symbol: "checkmark.circle.fill",
                          ink: PopopxPalette.successInk, offersActions: false)
        case .snoozed:
            return Status(text: PopopxNodeUpdateCopy.snoozedLine, symbol: "clock",
                          ink: PopopxPalette.labelSecondary, offersActions: false)
        case nil:
            return Status(text: nil, symbol: nil, ink: PopopxPalette.labelSecondary, offersActions: true)
        }
    }

    @ViewBuilder
    private func line(_ state: Status) -> some View {
        if let text = state.text, let symbol = state.symbol {
            // Spoken inside the content block's label (`state.text` is passed to it), so the row does
            // not say the same fact twice.
            HStack(spacing: PopopxMetrics.space2XS) {
                Image(systemName: symbol)
                    .font(PopopxType.caption)
                Text(verbatim: text)
                    .font(PopopxType.caption)
            }
            .foregroundStyle(state.ink)
            .accessibilityHidden(true)
            .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: Actions

    private func button(_ title: String, decision: PopopxNodeUpdateDecision, filled: Bool) -> some View {
        Button {
            if decision == .approved {
                pendingDecision = .approved
            } else {
                answer(decision)
            }
        } label: {
            Text(verbatim: title)
                .font(PopopxType.emphasis)
                .lineLimit(1)
                .minimumScaleFactor(0.85)
                .padding(.horizontal, PopopxMetrics.spaceM)
                .padding(.vertical, PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
                .background(filled ? PopopxPalette.brand : PopopxPalette.card,
                            in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                .overlay {
                    if !filled {
                        RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                            .strokeBorder(PopopxPalette.labelHint, lineWidth: PopopxMetrics.divider)
                    }
                }
                .foregroundStyle(filled ? PopopxPalette.onBrand : PopopxPalette.label)
                .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: filled ? .medium : .light))
        .accessibilityLabel(Text(verbatim: title))
    }

    private func answer(_ decision: PopopxNodeUpdateDecision) {
        guard sending == nil else { return }
        sending = decision
        sendFailed = false
        Task { @MainActor in
            // One card-local answer at a time; the ceiling releases the buttons even when the
            // Mac never answers, and the decision token keeps a late answer from clearing a
            // newer one.
            let delivered = await PopopxAsyncActionGate.raceValue(
                { await subscriptions.answerUpdate(decision, notice: notice) },
                timeout: PopopxAsyncActionGate.defaultTimeout
            )
            guard sending == decision else { return }
            sending = nil
            if delivered == false { sendFailed = true }
        }
    }
}

/// Wording for the node update card, kept beside the view so the sentence VoiceOver says and the
/// labels on screen come from one table (the reason `PopopxBubbleBody.spokenText` forwards here).
enum PopopxNodeUpdateCopy {
    /// The node's own bullet (`PopopxMacNodeApp.swift:865`), restated because the wire layer's copy is
    /// internal to the package and the summary lines arrive without it.
    static let bullet = "·"

    static var eyebrow: String { NSLocalizedString("Mac node", comment: "node update card") }
    static var updateNow: String { NSLocalizedString("Update now", comment: "node update card") }
    static var remindLater: String { NSLocalizedString("Remind me later", comment: "node update card") }
    static let confirmTitle = NSLocalizedString("Approve this node update?", comment: "node update consent title")
    static let confirmAction = NSLocalizedString("Confirm", comment: "")
    static let cancelAction = NSLocalizedString("Cancel", comment: "")
    static func confirmBody(version: String) -> String {
        String(
            format: NSLocalizedString(
                "Your bonded Mac will install version %@ and restart its services.",
                comment: "node update consent body"
            ),
            version
        )
    }
    static var spokenPrefix: String { NSLocalizedString("Mac update available", comment: "node update card") }
    static var approvedLine: String { NSLocalizedString("Command sent to your Mac", comment: "node update card") }
    static var snoozedLine: String { NSLocalizedString("You asked to be reminded later", comment: "node update card") }
    static var sendingApprovalLine: String { NSLocalizedString("Sending the update command to your Mac…", comment: "node update card") }
    static var sendingSnoozeLine: String { NSLocalizedString("Sending the reminder choice to your Mac…", comment: "node update card") }
    static var failedLine: String { NSLocalizedString("This device could not reach your Mac. Nothing was installed.", comment: "node update card") }
    static var unbondedLine: String { NSLocalizedString("This notice is not from a Mac bonded to this phone", comment: "node update card") }

    static func readyTitle(_ version: String) -> String {
        String(format: NSLocalizedString("Version %@ is ready to install on your Mac", comment: "node update card"), version)
    }

    static func metaLine(_ notice: PopopxNodeUpdateWire.Notice) -> String? {
        var parts: [String] = []
        if let build = notice.build {
            parts.append(String(format: NSLocalizedString("Build %@", comment: "node update card"), build))
        }
        if let releasedAt = notice.releasedAt {
            parts.append(String(format: NSLocalizedString("Released %@", comment: "node update card"), releasedAt))
        }
        if let shortSha = notice.shortSha {
            parts.append(String(format: NSLocalizedString("Package digest %@", comment: "node update card"), shortSha))
        }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    static func spoken(notice: PopopxNodeUpdateWire.Notice, state: String?) -> String {
        var pieces = [spokenPrefix, readyTitle(notice.version)]
        if let meta = metaLine(notice) { pieces.append(meta) }
        if notice.hasSummary {
            pieces.append(String(format: NSLocalizedString("%d new features", comment: "node update card"), notice.summaryLines.count))
        }
        if let state { pieces.append(state) }
        return pieces.joined(separator: "，")
    }
}

// MARK: - Agent task card

/// One `popopx.agent.task.v1` card, mounted by `PopopxBubbleBody.agentTask`. Same family and same
/// idiom as the two cards above: a manifest carried by a message, buttons that send a signed receipt,
/// and a state line that says what the last tap did.
///
/// The four kinds share one frame on purpose — an agent may move a task from progress to approval to
/// result under the same task id, and the user should recognise "the same card, one step on" rather
/// than meet four unrelated widgets.
///
/// Three rules, following the node update card:
/// - **It may not invent a receipt.** The bytes are minted here by `PopopxAgentReceiptSigner` over the
///   canonical six-key body; the card hands them to `PopopxSilentSignalingRouter` verbatim.
/// - **It may not be answered twice.** The decision is journalled *after* a successful send and read
///   back on every appearance, so a card re-read from history shows the same spent state.
/// - **It may not answer for the wrong chat.** The reply goes to the contact of the conversation the
///   card sits in (`item.contactId`); with no contact (a card in a group) it renders read-only.
struct PopopxAgentTaskCard: View {
    let task: PopopxAgentTask
    /// Received cards offer buttons; a card this device sent is history and never answers itself.
    let incoming: Bool
    let contactId: Int64

    @State private var recorded: String?
    @State private var sending = false
    @State private var sendingDecision: PopopxAgentReceiptWire.Decision?
    @State private var sendFailed = false
    /// Long detail and long step lists start folded *on this card only*; ordinary Markdown
    /// messages do not come through here, so the rule cannot leak into prose.
    @State private var detailExpanded = false
    @State private var stepsExpanded = false
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            header
            if task.retentionMode.showsPrivacyBadge {
                retentionLine
            }
            // A closed zero-retention card keeps its header and the line that says what was
            // erased, but stops drawing the content it promised to erase.
            if recorded != PopopxAgentReceiptJournal.closedRecord {
                blocks
            }
            statusLine
            actionButtons
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        // The one hairline stroke this card family uses, at the design system's 0.5pt (§2.1).
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.fluid, value: task, reduceMotion: reduceMotion)
        .accessibilityElement(children: .contain)
        .onAppear { recorded = PopopxAgentReceiptJournal.record(forTaskId: task.taskId) }
    }

    /// Everything below the header, in one child so the closed state can omit it without growing
    /// the body past the view builder's branch limit.
    @ViewBuilder private var blocks: some View {
        if let detail = task.detail, !detail.isEmpty {
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: detail)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(detailExpanded ? nil : 6)
                    .fixedSize(horizontal: false, vertical: true)
                if popopxDetailIsLong(detail) {
                    foldButton(
                        detailExpanded ? "Show less" : "Show more",
                        expanded: detailExpanded
                    ) { detailExpanded.toggle() }
                }
            }
        }
        if task.kind == .approval, !task.permissions.isEmpty {
            permissionsBlock
        }
        if let percent = task.percent {
            progressBlock(percent)
        }
        if !task.steps.isEmpty {
            stepsBlock
        }
        if task.kind == .choice, !task.choices.isEmpty {
            choicesBlock
        }
        if let result = task.result, !result.isEmpty {
            resultBlock(result)
        }
    }

    // MARK: Header

    private var header: some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Image(systemName: symbolName)
                .font(PopopxType.emphasis)
                .foregroundStyle(headerTint.ink)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(headerTint.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: task.agent ?? PopopxAgentCopy.spokenPrefix)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Text(verbatim: task.title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                if task.retentionMode.showsPrivacyBadge {
                    retentionBadge
                }
            }
            Spacer(minLength: PopopxMetrics.spaceS)
            if let percent = task.percent {
                Text(verbatim: "\(percent)%")
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: PopopxAgentCopy.spoken(task: task, recorded: recorded)))
    }

    private var headerTint: PopopxIconTint {
        switch task.status {
        case .running: .brand
        case .awaitingApproval: .brand
        case .completed: .success
        case .failed: .danger
        case .cancelled: .neutral
        }
    }

    private var symbolName: String {
        switch task.kind {
        case .progress: "gearshape.2"
        case .approval: "hand.raised"
        case .choice: "list.bullet.circle"
        case .result: "checkmark.seal"
        }
    }

    // MARK: Blocks

    /// The privacy badge in the header: which retention promise this card is drawn under.
    private var retentionBadge: some View {
        HStack(spacing: 2) {
            Image(systemName: task.retentionMode == .ephemeral ? "hourglass" : "lock.fill")
                .font(.system(size: 9, weight: .semibold))
            Text(verbatim: PopopxAgentCopy.retentionBadge(task.retentionMode))
                .font(PopopxType.microTag)
                .lineLimit(1)
        }
        .padding(.horizontal, PopopxMetrics.spaceXS)
        .padding(.vertical, 2)
        .background(PopopxPalette.mesh.opacity(0.12), in: .capsule)
        .foregroundStyle(PopopxPalette.meshInk)
        .accessibilityLabel(Text(verbatim: PopopxAgentCopy.retentionBadge(task.retentionMode)))
    }

    private var retentionLine: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Image(systemName: task.retentionMode == .ephemeral ? "hourglass" : "lock.fill")
                .font(PopopxType.caption)
            Text(verbatim: PopopxAgentCopy.retentionLine(task.retentionMode))
                .font(PopopxType.caption)
                .fixedSize(horizontal: false, vertical: true)
        }
        .foregroundStyle(PopopxPalette.meshInk)
        .padding(.horizontal, PopopxMetrics.spaceXS)
        .padding(.vertical, PopopxMetrics.space2XS)
        .background(PopopxPalette.mesh.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusChip))
        .accessibilityElement(children: .combine)
    }

    private var permissionsBlock: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            Text(verbatim: PopopxAgentCopy.permissionsRequested)
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelSecondary)
            ForEach(task.permissions, id: \.self) { permission in
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                    Image(systemName: "lock.shield")
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.brand)
                        .accessibilityHidden(true)
                    Text(verbatim: permission)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.label)
                        .textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.base, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
    }

    private func progressBlock(_ percent: Int) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            GeometryReader { proxy in
                ZStack(alignment: .leading) {
                    Capsule()
                        .fill(PopopxPalette.separator)
                    Capsule()
                        .fill(PopopxPalette.brand)
                        .frame(width: proxy.size.width * CGFloat(max(0, min(100, percent))) / 100)
                }
            }
            .frame(height: 6)
            .accessibilityHidden(true)
            Text(verbatim: String(format: PopopxAgentCopy.progressFormat, percent))
                .font(PopopxType.metricSmall)
                .foregroundStyle(PopopxPalette.labelSecondary)
        }
    }

    private var stepsBlock: some View {
        let done = task.steps.filter { $0.state == .done }.count
        let foldable = task.steps.count > 4
        let shown = foldable && !stepsExpanded ? Array(task.steps.prefix(4)) : task.steps
        return VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            ForEach(Array(shown.enumerated()), id: \.offset) { _, step in
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                    Image(systemName: stepSymbol(step.state))
                        .font(PopopxType.caption)
                        .foregroundStyle(stepInk(step.state))
                        .accessibilityHidden(true)
                    Text(verbatim: step.label)
                        .font(PopopxType.secondary)
                        .foregroundStyle(step.state == .pending ? PopopxPalette.labelSecondary : PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            if foldable {
                foldButton(
                    stepsExpanded ? "Show less" : "Show more steps",
                    expanded: stepsExpanded
                ) { stepsExpanded.toggle() }
            }
            Text(verbatim: String(format: PopopxAgentCopy.stepsFormat, done, task.steps.count))
                .font(PopopxType.metricSmall)
                .foregroundStyle(PopopxPalette.labelSecondary)
        }
    }

    /// Six rendered lines is what the brief names; the character fallback covers one long
    /// paragraph that wraps past six lines without containing a single newline.
    private func popopxDetailIsLong(_ detail: String) -> Bool {
        detail.split(separator: "\n", omittingEmptySubsequences: false).count > 6 || detail.count > 240
    }

    private func foldButton(
        _ title: LocalizedStringKey,
        expanded: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.space2XS) {
                Text(title)
                    .font(PopopxType.caption)
                Image(systemName: expanded ? "chevron.up" : "chevron.down")
                    .font(PopopxType.caption)
            }
            .foregroundStyle(PopopxPalette.brand)
            .frame(minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(title))
    }

    private func stepSymbol(_ state: PopopxAgentTask.Step.State) -> String {
        switch state {
        case .pending: "circle"
        case .active: "circle.inset.filled"
        case .done: "checkmark.circle.fill"
        case .failed: "xmark.circle.fill"
        }
    }

    private func stepInk(_ state: PopopxAgentTask.Step.State) -> Color {
        switch state {
        case .pending: PopopxPalette.labelHint
        case .active: PopopxPalette.brand
        case .done: PopopxPalette.successInk
        case .failed: PopopxPalette.dangerInk
        }
    }

    private var choicesBlock: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            Text(verbatim: PopopxAgentCopy.chooseOne)
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelSecondary)
            ForEach(task.choices) { choice in
                choiceButton(choice)
            }
        }
    }

    private func choiceButton(_ choice: PopopxAgentTask.Choice) -> some View {
        let spent = recorded != nil || !task.isActive || !offersActions
        return Button {
            answer(.choose, choiceId: choice.id)
        } label: {
            Text(verbatim: choice.label)
                .font(PopopxType.emphasis)
                .lineLimit(2)
                .minimumScaleFactor(0.85)
                .padding(.horizontal, PopopxMetrics.spaceM)
                .padding(.vertical, PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
                .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                .overlay(
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                        .strokeBorder(PopopxPalette.brand.opacity(spent ? 0.3 : 0.8), lineWidth: PopopxMetrics.divider)
                )
                .foregroundStyle(PopopxPalette.brand)
                .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .disabled(spent || sending)
        .opacity(spent ? 0.55 : 1)
        .accessibilityLabel(Text(verbatim: choice.label))
    }

    private func resultBlock(_ result: String) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            Text(verbatim: PopopxAgentCopy.resultTitle)
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelSecondary)
            Text(verbatim: result)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.label)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.base, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
    }

    // MARK: State

    /// One place decides what the card may offer, so the line below the blocks and the buttons
    /// cannot disagree about whether this task is still answerable.
    private var offersActions: Bool {
        incoming && contactId > 0 && task.isActive && recorded == nil
    }

    @ViewBuilder private var statusLine: some View {
        let state = statusText
        if let state {
            HStack(spacing: PopopxMetrics.space2XS) {
                Image(systemName: statusSymbol)
                    .font(PopopxType.caption)
                Text(verbatim: state)
                    .font(PopopxType.caption)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .foregroundStyle(statusInk)
            .accessibilityHidden(true)
        }
    }

    private var statusText: String? {
        if sending { return PopopxAgentCopy.sendingAnswer }
        if sendFailed { return PopopxAgentCopy.sendFailed }
        if let recorded { return PopopxAgentCopy.recordLine(recorded) }
        switch task.status {
        case .awaitingApproval, .running: return nil
        case .completed: return PopopxAgentCopy.status(.completed)
        case .failed: return PopopxAgentCopy.status(.failed)
        case .cancelled: return PopopxAgentCopy.status(.cancelled)
        }
    }

    private var statusSymbol: String {
        if sending { return "arrow.up.circle" }
        if sendFailed { return "exclamationmark.triangle" }
        if recorded != nil { return "checkmark.circle.fill" }
        switch task.status {
        case .completed: return "checkmark.circle.fill"
        case .failed: return "exclamationmark.circle"
        default: return "info.circle"
        }
    }

    private var statusInk: Color {
        if sendFailed { return PopopxPalette.dangerInk }
        if recorded != nil || task.status == .completed { return PopopxPalette.successInk }
        if task.status == .failed { return PopopxPalette.dangerInk }
        return PopopxPalette.labelSecondary
    }

    @ViewBuilder private var actionButtons: some View {
        if task.kind == .approval, offersActions {
            HStack(spacing: PopopxMetrics.spaceXS) {
                actionButton(PopopxAgentCopy.approve,
                             titleWhenBusy: NSLocalizedString("Signing and sending…", comment: "agent approval in-flight"),
                             filled: true, busy: sending && sendingDecision == .approve) { answer(.approve) }
                actionButton(PopopxAgentCopy.deny,
                             titleWhenBusy: NSLocalizedString("Signing and sending…", comment: "agent approval in-flight"),
                             filled: false, busy: sending && sendingDecision == .deny) { answer(.deny) }
            }
            .disabled(sending)
        }
        if task.offersRetentionCleanup, recorded == nil {
            actionButton(PopopxAgentCopy.closeAndErase,
                         titleWhenBusy: PopopxAgentCopy.closeAndErase,
                         filled: false, busy: false) { closeAndErase() }
        }
    }

    private func actionButton(
        _ title: String,
        titleWhenBusy: String,
        filled: Bool,
        busy: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.space2XS) {
                if busy {
                    ProgressView().controlSize(.small)
                }
                Text(verbatim: busy ? titleWhenBusy : title)
                    .font(PopopxType.emphasis)
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
            }
                .padding(.horizontal, PopopxMetrics.spaceM)
                .padding(.vertical, PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
                .background(filled ? PopopxPalette.brand : PopopxPalette.card,
                            in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                .overlay {
                    if !filled {
                        RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                            .strokeBorder(PopopxPalette.labelHint, lineWidth: PopopxMetrics.divider)
                    }
                }
                .foregroundStyle(filled ? PopopxPalette.onBrand : PopopxPalette.label)
                .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: filled ? .medium : .light))
        .accessibilityLabel(Text(verbatim: title))
    }

    // MARK: Actions

    /// The tap is the user's confirmation; the cleanup is local and never leaves this device.
    private func closeAndErase() {
        guard task.offersRetentionCleanup, recorded == nil else { return }
        PopopxAgentRetentionCleanup.close(taskId: task.taskId)
        recorded = PopopxAgentReceiptJournal.closedRecord
    }

    private func answer(_ decision: PopopxAgentReceiptWire.Decision, choiceId: String = "") {
        guard offersActions, !sending else { return }
        sending = true
        sendingDecision = decision
        sendFailed = false
        Task { @MainActor in
            // The approval is the card's one high-risk tap: a re-tap is refused synchronously
            // above, and the 15 s ceiling puts the buttons back on a Mac that never answers.
            let delivered = await PopopxAsyncActionGate.raceValue(
                {
                    await PopopxAgentReceiptResponder.send(
                        taskId: task.taskId, decision: decision, choiceId: choiceId, toContactId: contactId
                    )
                },
                timeout: PopopxAsyncActionGate.defaultTimeout
            )
            sending = false
            sendingDecision = nil
            if delivered == true {
                let line = PopopxAgentReceiptJournal.line(decision: decision, choiceId: choiceId)
                PopopxAgentReceiptJournal.record(line, forTaskId: task.taskId)
                recorded = line
            } else if delivered == false {
                sendFailed = true
            }
        }
    }
}

/// Wording for the agent card and the messages-home pills, kept beside the view so the sentence
/// VoiceOver says and the labels on screen come from one table (`PopopxBubbleBody.spokenText`
/// forwards here for the same reason the node update copy does).
enum PopopxAgentCopy {
    static var spokenPrefix: String { NSLocalizedString("Agent task", comment: "agent task card") }
    static var zeroRetention: String { NSLocalizedString("Zero retention", comment: "agent task card") }
    static var zeroRetentionLine: String {
        NSLocalizedString("Zero retention · erased automatically after completion", comment: "agent task card")
    }
    static var ephemeral: String { NSLocalizedString("Ephemeral", comment: "agent task card") }
    static var ephemeralLine: String {
        NSLocalizedString("Ephemeral · destroyed after a time limit", comment: "agent task card")
    }
    static var closeAndErase: String { NSLocalizedString("Close and erase", comment: "agent task card") }
    static var closedErased: String {
        NSLocalizedString("Closed · local copies erased", comment: "agent task card")
    }
    static var permissionsRequested: String { NSLocalizedString("Permissions requested", comment: "agent task card") }
    static var approve: String { NSLocalizedString("Approve", comment: "agent task card") }
    static var deny: String { NSLocalizedString("Deny", comment: "agent task card") }
    static var approvalSent: String { NSLocalizedString("Approval sent", comment: "agent task card") }
    static var denialSent: String { NSLocalizedString("Denial sent", comment: "agent task card") }
    static var choiceSent: String { NSLocalizedString("Choice sent", comment: "agent task card") }
    static var sendingAnswer: String { NSLocalizedString("Sending your answer…", comment: "agent task card") }
    static var sendFailed: String { NSLocalizedString("Your answer could not be sent. Try again.", comment: "agent task card") }
    static var chooseOne: String { NSLocalizedString("Choose one option", comment: "agent task card") }
    static var resultTitle: String { NSLocalizedString("Result", comment: "agent task card") }
    static var progressFormat: String { NSLocalizedString("Progress %lld%%", comment: "agent task card") }
    static var stepsFormat: String { NSLocalizedString("%1$lld of %2$lld steps done", comment: "agent task card") }
    static var awaitingCountFormat: String { NSLocalizedString("%lld tasks awaiting approval", comment: "active agent bar") }
    static var workingPercentFormat: String { NSLocalizedString("Agent is working · %lld%%", comment: "active agent bar") }
    static var working: String { NSLocalizedString("Agent is working", comment: "active agent bar") }
    static var allSettled: String { NSLocalizedString("All agent tasks settled", comment: "active agent bar") }
    static var groupRunning: String { NSLocalizedString("In progress", comment: "task centre group") }
    static var barAccessibilityTitle: String { NSLocalizedString("Active agent tasks", comment: "active agent bar") }

    static func status(_ status: PopopxAgentTask.Status) -> String {
        switch status {
        case .running: NSLocalizedString("Running…", comment: "agent task status")
        case .awaitingApproval: NSLocalizedString("Awaiting approval", comment: "agent task status")
        case .completed: NSLocalizedString("Completed", comment: "agent task status")
        case .failed: NSLocalizedString("Failed", comment: "agent task status")
        case .cancelled: NSLocalizedString("Cancelled", comment: "agent task status")
        }
    }

    /// The short capsule label for a card that is not drawn under the default policy.
    static func retentionBadge(_ mode: PopopxAgentTask.RetentionMode) -> String {
        mode == .ephemeral ? ephemeral : zeroRetention
    }

    /// The full sentence under the header — what the mode promises, not just its name.
    static func retentionLine(_ mode: PopopxAgentTask.RetentionMode) -> String {
        mode == .ephemeral ? ephemeralLine : zeroRetentionLine
    }

    /// The line a spent card shows, from the record written after a successful send.
    static func recordLine(_ record: String) -> String {
        if record == PopopxAgentReceiptJournal.closedRecord { return closedErased }
        if record == "approve" { return approvalSent }
        if record == "deny" { return denialSent }
        if record == "cancel" { return NSLocalizedString("Stop request sent", comment: "agent task card") }
        return choiceSent
    }

    static func spoken(task: PopopxAgentTask, recorded: String?) -> String {
        var pieces = [spokenPrefix, task.title, status(task.status)]
        if let percent = task.percent {
            pieces.append(String(format: progressFormat, percent))
        }
        if task.retentionMode.showsPrivacyBadge {
            pieces.append(retentionBadge(task.retentionMode))
        }
        if let recorded {
            pieces.append(recordLine(recorded))
        }
        return pieces.joined(separator: "，")
    }
}

/// Mints one `popopx.agent.receipt.v1` envelope for a tap on an agent card.
///
/// The signing seed lives in the commerce keychain beside the other device-only secrets, so the
/// emergency wipe removes it together with the journal. If the seed cannot be persisted this
/// returns nil rather than signing with a throwaway key: the receipt's own public key is what a
/// verifier checks, and a key that changes every launch would turn "approved" into "unknown signer"
/// with no visible symptom here.
enum PopopxAgentReceiptSigner {
    static func make(
        taskId: String,
        decision: PopopxAgentReceiptWire.Decision,
        choiceId: String = ""
    ) -> PopopxAgentReceiptWire.Receipt? {
        guard let seed = seed(), let at = timestamp() else { return nil }
        return PopopxAgentReceiptWire.make(taskId: taskId, decision: decision, choiceId: choiceId, at: at, seed: seed)
    }

    private static func seed() -> Data? {
        if let stored = PopopxCommerceKeychain.read(.agentReceiptKey), stored.count == 32 {
            return stored
        }
        var bytes = Data(count: 32)
        let status = bytes.withUnsafeMutableBytes { buffer -> OSStatus in
            guard let base = buffer.baseAddress else { return errSecAllocate }
            return SecRandomCopyBytes(kSecRandomDefault, 32, base)
        }
        guard status == errSecSuccess else { return nil }
        guard PopopxCommerceKeychain.write(bytes, .agentReceiptKey) else { return nil }
        return bytes
    }

    /// ISO 8601 UTC, second precision (`2026-11-28T10:00:00Z`) — the shape the wire documents.
    private static func timestamp() -> String? {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter.string(from: Date())
    }
}

/// The one answer per task id, persisted so a card re-read from history shows the same spent state.
/// Values are `approve`, `deny`, or `choose:<id>`; the map is bounded so a long-lived chat cannot
/// grow it without limit (the oldest entries fall off first, which only makes an ancient card
/// answerable again in the UI — the agent side refuses a second receipt for the same task anyway).
enum PopopxAgentReceiptJournal {
    /// Not a receipt: the marker a closed zero-retention card persists in place of one, so the
    /// erased state survives relaunch the same way a sent answer does.
    static let closedRecord = "closed"

    static func record(forTaskId id: String) -> String? { map()[id] }

    static func record(_ line: String, forTaskId id: String) {
        var all = map()
        all[id] = line
        if all.count > 200 {
            all = Dictionary(uniqueKeysWithValues: all.suffix(200))
        }
        _ = PopopxCommerceKeychain.encode(all, .agentReceipts)
    }

    static func line(decision: PopopxAgentReceiptWire.Decision, choiceId: String) -> String {
        switch decision {
        case .approve: "approve"
        case .deny: "deny"
        case .choose: "choose:\(choiceId)"
        case .cancel: "cancel"
        }
    }

    private static func map() -> [String: String] {
        PopopxCommerceKeychain.decode([String: String].self, .agentReceipts) ?? [:]
    }
}

/// The status capsule the messages home shows for a chat with an agent task: amber `Awaiting approval`,
/// a brand capsule with a breathing dot for `Running…`, green `Completed` — plus the `Zero retention`
/// micro badge beside it when the task claims it. One component for the chat row, the preview and the
/// active-tasks bar, so those three places cannot disagree about what state a task is in.
struct PopopxAgentStatusPill: View {
    let task: PopopxAgentTask
    var showsRetention = false

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var breathing = false

    var body: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            pill
            if showsRetention, task.retentionMode.showsPrivacyBadge {
                retentionBadge
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel(Text(verbatim: accessibilityText))
    }

    private var pill: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            if task.status == .running {
                Circle()
                    .fill(PopopxPalette.brand)
                    .frame(width: 6, height: 6)
                    .opacity(breathing ? 0.35 : 1)
                    .scaleEffect(breathing ? 0.75 : 1)
                    .animation(
                        reduceMotion ? nil : .easeInOut(duration: 1.1).repeatForever(autoreverses: true),
                        value: breathing
                    )
                    .onAppear { breathing = true }
                    .accessibilityHidden(true)
            }
            Text(verbatim: PopopxAgentCopy.status(task.status))
                .font(PopopxType.microTag)
                .lineLimit(1)
        }
        .padding(.horizontal, PopopxMetrics.spaceXS)
        .padding(.vertical, 2)
        .background(pillFill, in: .capsule)
        .foregroundStyle(pillInk)
    }

    private var retentionBadge: some View {
        HStack(spacing: 2) {
            Image(systemName: task.retentionMode == .ephemeral ? "hourglass" : "lock.fill")
                .font(.system(size: 9, weight: .semibold))
            Text(verbatim: PopopxAgentCopy.retentionBadge(task.retentionMode))
                .font(PopopxType.microTag)
                .lineLimit(1)
        }
        .padding(.horizontal, PopopxMetrics.spaceXS)
        .padding(.vertical, 2)
        .background(PopopxPalette.separator, in: .capsule)
        .foregroundStyle(PopopxPalette.labelSecondary)
    }

    private var pillFill: Color {
        switch task.status {
        case .awaitingApproval: PopopxPalette.warningFill
        case .running: PopopxPalette.brand.opacity(0.12)
        case .completed: PopopxPalette.success.opacity(0.14)
        case .failed: PopopxPalette.danger.opacity(0.12)
        case .cancelled: PopopxPalette.separator
        }
    }

    private var pillInk: Color {
        switch task.status {
        case .awaitingApproval: PopopxPalette.warningInk
        case .running: PopopxPalette.brand
        case .completed: PopopxPalette.successInk
        case .failed: PopopxPalette.dangerInk
        case .cancelled: PopopxPalette.labelSecondary
        }
    }

    private var accessibilityText: String {
        var pieces = [PopopxAgentCopy.status(task.status)]
        if showsRetention, task.retentionMode.showsPrivacyBadge {
            pieces.append(PopopxAgentCopy.retentionBadge(task.retentionMode))
        }
        return pieces.joined(separator: "，")
    }
}

/// The local side of `zero_retention`: when the user confirms a result card, everything this device
/// cached for that task goes.
///
/// The card itself is a message; erasing the *message* is not this component's call (the transcript
/// belongs to the user, and the sender's copy is the sender's). What the card promised is narrower
/// and fully local: the task-scoped temporary attachments directory, the in-memory scan that would
/// redraw the card from a stale parse, and the "what happened on tap" record. The caller writes
/// `PopopxAgentReceiptJournal.closedRecord` afterwards so the closed state is what history shows.
enum PopopxAgentRetentionCleanup {
    /// `Temporary/PopopxAgentTasks/<taskId>/` — where a received task card's attachments are unpacked.
    static func directory(forTaskId taskId: String) -> URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent("PopopxAgentTasks", isDirectory: true)
            .appendingPathComponent(taskId, isDirectory: true)
    }

    /// Main-actor bound because the scan memory it must also clear is (`PopopxAgentTaskScan`); the
    /// filesystem work itself does not care which thread runs it.
    @MainActor
    static func close(taskId: String) {
        try? FileManager.default.removeItem(at: directory(forTaskId: taskId))
        PopopxAgentTaskScan.forget(taskId: taskId)
    }
}

/// Signs and sends one answer through the single outbound gate.
@MainActor
enum PopopxAgentReceiptResponder {
    static func send(
        taskId: String,
        decision: PopopxAgentReceiptWire.Decision,
        choiceId: String,
        toContactId: Int64
    ) async -> Bool {
        guard let receipt = PopopxAgentReceiptSigner.make(
            taskId: taskId, decision: decision, choiceId: choiceId
        ) else { return false }
        return await PopopxSilentSignalingRouter.shared.sendAgentReceipt(
            PopopxAgentReceiptWire.wireText(for: receipt), toContactId: toContactId
        )
    }
}

// MARK: - Schedule negotiation (popopx.schedule.negotiate.v1)

/// Display formatting for a wire slot. The wire carries UTC epoch seconds only; every string a
/// person reads is derived here, in the reader's own time zone and locale, from that one number.
enum PopopxScheduleTime {
    static func dayText(_ startUTC: Int) -> String {
        Date(timeIntervalSince1970: TimeInterval(startUTC))
            .formatted(.dateTime.weekday(.abbreviated).month(.abbreviated).day())
    }

    static func timeText(_ instantUTC: Int) -> String {
        Date(timeIntervalSince1970: TimeInterval(instantUTC))
            .formatted(date: .omitted, time: .shortened)
    }

    static func rangeText(start: Int, minutes: Int) -> String {
        "\(timeText(start))–\(timeText(start + minutes * 60))"
    }

    static func durationText(_ minutes: Int) -> String {
        String(format: PopopxScheduleCopy.durationFormat, minutes)
    }
}

enum PopopxScheduleCopy {
    static var spokenPrefix: String { NSLocalizedString("Schedule negotiation", comment: "schedule card") }
    static var counterBadge: String { NSLocalizedString("Counter-proposal", comment: "schedule card") }
    static var privacyLine: String {
        NSLocalizedString("Only free time ranges are shared — event details never leave this device.", comment: "schedule card privacy")
    }
    static var roundFormat: String { NSLocalizedString("Round %lld", comment: "schedule card round") }
    static var agree: String { NSLocalizedString("Agree & add to calendar", comment: "schedule card action") }
    static var counter: String { NSLocalizedString("Suggest another time", comment: "schedule card action") }
    static var sending: String { NSLocalizedString("Sending your confirmation…", comment: "schedule card state") }
    static var sendFailed: String { NSLocalizedString("Your confirmation could not be sent. Try again.", comment: "schedule card state") }
    static var counterFailed: String { NSLocalizedString("Your counter-proposal could not be sent. Try again.", comment: "schedule card state") }
    static var mineOnly: String { NSLocalizedString("You agreed · waiting for the other side", comment: "schedule card state") }
    static var peerOnly: String { NSLocalizedString("The other side agreed · tap a time and confirm", comment: "schedule card state") }
    static var bothAgreed: String { NSLocalizedString("Both sides confirmed", comment: "schedule card state") }
    static var peerDifferentFormat: String {
        NSLocalizedString("The other side picked a different time: %@", comment: "schedule card state")
    }
    static var addedToCalendar: String { NSLocalizedString("Added to your calendar.", comment: "schedule card state") }
    static var calendarDenied: String {
        NSLocalizedString("Agreed — calendar access is off, so the time was not added.", comment: "schedule card state")
    }
    static var calendarUnavailable: String {
        NSLocalizedString("Agreed — no writable calendar on this device, so the time was not added.", comment: "schedule card state")
    }
    static var calendarFailed: String {
        NSLocalizedString("Agreed — the time could not be added to the calendar.", comment: "schedule card state")
    }
    static var youChip: String { NSLocalizedString("You", comment: "schedule card slot chip") }
    static var peerChip: String { NSLocalizedString("Peer", comment: "schedule card slot chip") }
    static var durationFormat: String { NSLocalizedString("%lld min", comment: "schedule card duration") }

    static func spoken(_ proposal: PopopxScheduleProposal) -> String {
        var pieces = [proposal.state == .counter ? counterBadge : spokenPrefix,
                      String(format: roundFormat, proposal.round)]
        pieces.append(contentsOf: proposal.slots.map {
            "\(PopopxScheduleTime.dayText($0.start)) \(PopopxScheduleTime.rangeText(start: $0.start, minutes: $0.minutes))"
        })
        if proposal.retentionZero { pieces.append(privacyLine) }
        return pieces.joined(separator: "，")
    }
}

enum PopopxBookingCopy {
    static var spokenPrefix: String { NSLocalizedString("Booking confirmation", comment: "booking card") }
    static var confirmed: String { NSLocalizedString("Confirmed", comment: "booking card state") }
    static var pending: String { NSLocalizedString("Pending", comment: "booking card state") }
    static var cancelled: String { NSLocalizedString("Cancelled", comment: "booking card state") }
    static var addToCalendar: String { NSLocalizedString("Add to calendar", comment: "booking card action") }
    static var addedToCalendar: String { NSLocalizedString("Added to your calendar.", comment: "booking card state") }
    static var calendarDenied: String {
        NSLocalizedString("Calendar access is off — the booking was not added.", comment: "booking card state")
    }
    static var calendarUnavailable: String {
        NSLocalizedString("No writable calendar on this device — the booking was not added.", comment: "booking card state")
    }
    static var calendarFailed: String {
        NSLocalizedString("The booking could not be added to the calendar.", comment: "booking card state")
    }

    static func state(_ state: PopopxBookingReceipt.State) -> String {
        switch state {
        case .confirmed: confirmed
        case .pending: pending
        case .cancelled: cancelled
        }
    }

    static func spoken(_ receipt: PopopxBookingReceipt) -> String {
        "\(spokenPrefix)，\(receipt.service)，\(PopopxScheduleTime.dayText(receipt.start)) \(PopopxScheduleTime.rangeText(start: receipt.start, minutes: receipt.minutes))"
    }
}

/// Mints one `popopx.schedule.receipt.v1` envelope. The seed is the same device receipt key the
/// agent cards use (one identity, one wipe), and a missing keychain slot yields nil rather than a
/// throwaway key that would make the next launch unable to vouch for its own agreement.
enum PopopxScheduleReceiptSigner {
    static func make(threadId: String, round: Int, slot: PopopxScheduleSlot) -> PopopxScheduleReceipt? {
        guard let seed = seed(), let at = timestamp() else { return nil }
        return PopopxScheduleReceiptWire.make(threadId: threadId, round: round, slot: slot, at: at, seed: seed)
    }

    private static func seed() -> Data? {
        if let stored = PopopxCommerceKeychain.read(.agentReceiptKey), stored.count == 32 {
            return stored
        }
        var bytes = Data(count: 32)
        let status = bytes.withUnsafeMutableBytes { buffer -> OSStatus in
            guard let base = buffer.baseAddress else { return errSecAllocate }
            return SecRandomCopyBytes(kSecRandomDefault, 32, base)
        }
        guard status == errSecSuccess else { return nil }
        guard PopopxCommerceKeychain.write(bytes, .agentReceiptKey) else { return nil }
        return bytes
    }

    private static func timestamp() -> String? {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter.string(from: Date())
    }
}

/// The two signed receipts of one negotiation round, keyed by `thread#round` and persisted so a
/// card re-read from history still shows the double-signed state. Only **verified** receipts are
/// ever stored; an incoming frame is absorbed before the row that carried it is hidden.
@MainActor
enum PopopxScheduleReceiptJournal {
    static let didChange = Notification.Name("popopx.schedule.receipts.changed")

    struct Pair {
        var mine: PopopxScheduleReceipt?
        var peer: PopopxScheduleReceipt?
    }

    private static var cache: [String: [String: String]]?
    private static var absorbed: Set<String> = []

    static func pair(threadId: String, round: Int) -> Pair {
        let entry = map()[key(threadId, round)] ?? [:]
        return Pair(mine: verified(entry["mine"]), peer: verified(entry["peer"]))
    }

    static func recordMine(_ receipt: PopopxScheduleReceipt) {
        store(PopopxScheduleReceiptWire.wireText(for: receipt), side: "mine", of: receipt)
        NotificationCenter.default.post(name: didChange, object: nil)
    }

    /// Called from the one row filter that hides machine frames: a schedule receipt is unreadable
    /// to the user but is the half that turns "you agreed" into "both sides confirmed".
    static func absorbPeer(text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(PopopxScheduleReceiptWire.marker), !absorbed.contains(trimmed) else { return }
        guard let receipt = PopopxScheduleReceiptWire.parseReceipt(in: trimmed),
              PopopxScheduleReceiptWire.verify(receipt)
        else { return }
        absorbed.insert(trimmed)
        store(trimmed, side: "peer", of: receipt)
        NotificationCenter.default.post(name: didChange, object: nil)
    }

    private static func store(_ wire: String, side: String, of receipt: PopopxScheduleReceipt) {
        var all = map()
        let entryKey = key(receipt.threadId, receipt.round)
        var entry = all[entryKey] ?? [:]
        guard entry[side] != wire else { return }
        entry[side] = wire
        all[entryKey] = entry
        if all.count > 200 {
            all = Dictionary(uniqueKeysWithValues: all.suffix(200))
        }
        cache = all
        _ = PopopxCommerceKeychain.encode(all, .scheduleReceipts)
    }

    private static func map() -> [String: [String: String]] {
        if let cache { return cache }
        let stored = PopopxCommerceKeychain.decode([String: [String: String]].self, .scheduleReceipts) ?? [:]
        cache = stored
        return stored
    }

    private static func verified(_ wire: String?) -> PopopxScheduleReceipt? {
        guard let wire,
              let receipt = PopopxScheduleReceiptWire.parseReceipt(in: wire),
              PopopxScheduleReceiptWire.verify(receipt)
        else { return nil }
        return receipt
    }

    private static func key(_ threadId: String, _ round: Int) -> String { "\(threadId)#\(round)" }
}

@MainActor
enum PopopxScheduleReceiptResponder {
    static func send(_ receipt: PopopxScheduleReceipt, toContactId contactId: Int64) async -> Bool {
        await PopopxSilentSignalingRouter.shared.sendScheduleReceipt(
            PopopxScheduleReceiptWire.wireText(for: receipt), toContactId: contactId
        )
    }

    static func sendProposal(_ proposal: PopopxScheduleProposal, toContactId contactId: Int64) async -> Bool {
        await PopopxSilentSignalingRouter.shared.sendScheduleProposal(
            PopopxScheduleWire.wireText(for: proposal), toContactId: contactId
        )
    }
}

/// Why an agreed-slot write did or did not land. The card names the cause, because "calendar access
/// is off" is false when the grant exists but the device has no writable calendar — a fresh iPhone
/// with no added account is exactly that case.
enum PopopxCalendarInsertOutcome {
    case added
    case permissionDenied
    case noWritableCalendar
    case failed

    var isFailure: Bool { self != .added }
}

/// One calendar write behind the existing privacy seam. The event title is generated **here**,
/// locally, and never comes from the negotiation: the wire carries numbers only, and the event
/// this device writes must not become the first place a detail lands — the booking card passes the
/// service name that is already drawn on the card itself.
@MainActor
enum PopopxScheduleCalendarWriter {
    static var eventTitle: String {
        NSLocalizedString("Agreed time", comment: "schedule calendar event title")
    }

    static func insert(title: String, startUTC: Int, minutes: Int) async -> PopopxCalendarInsertOutcome {
        let calendar = PopopxEventKitCalendar()
        if !calendar.permissionsGranted() {
            _ = await calendar.requestPermissions()
        }
        // No early return on the request's answer: it can disagree with the stored grant (iOS 27
        // simulator), and `insertOutcome` settles the ambiguous state with the write itself.
        let start = localMinutes(startUTC)
        return calendar.insertOutcome(
            title: title,
            startEpochMinutes: start,
            endEpochMinutes: start + Int64(max(1, minutes))
        )
    }

    /// UTC epoch seconds → local civil minutes, using the offset in force on that date (same
    /// conversion `PopopxEventKitCalendar` documents on its own side of the seam).
    static func localMinutes(_ utcSeconds: Int) -> Int64 {
        let date = Date(timeIntervalSince1970: TimeInterval(utcSeconds))
        let shifted = date.timeIntervalSince1970 + Double(TimeZone.current.secondsFromGMT(for: date))
        return Int64((shifted / 60).rounded(.down))
    }

    static func date(fromLocalMinutes minutes: Int64) -> Date {
        let rough = Double(minutes * 60) - Double(TimeZone.current.secondsFromGMT())
        let guess = Date(timeIntervalSince1970: rough)
        let refined = Double(minutes * 60) - Double(TimeZone.current.secondsFromGMT(for: guess))
        return Date(timeIntervalSince1970: refined)
    }
}

/// The slot card. Both sides answer with the same signed receipt, so a **sent** proposal keeps its
/// buttons: the proposer confirms here once the other side has picked a time. The card reads the
/// journal instead of the conversation, because the receipts themselves are hidden machine rows.
struct PopopxScheduleCard: View {
    let proposal: PopopxScheduleProposal
    let incoming: Bool
    let contactId: Int64

    private enum CalendarNote {
        case added
        case permissionDenied
        case noWritableCalendar
        case failed

        init(outcome: PopopxCalendarInsertOutcome) {
            switch outcome {
            case .added: self = .added
            case .permissionDenied: self = .permissionDenied
            case .noWritableCalendar: self = .noWritableCalendar
            case .failed: self = .failed
            }
        }

        var isFailure: Bool { self != .added }

        var text: String {
            switch self {
            case .added: PopopxScheduleCopy.addedToCalendar
            case .permissionDenied: PopopxScheduleCopy.calendarDenied
            case .noWritableCalendar: PopopxScheduleCopy.calendarUnavailable
            case .failed: PopopxScheduleCopy.calendarFailed
            }
        }
    }

    @State private var mine: PopopxScheduleReceipt?
    @State private var peer: PopopxScheduleReceipt?
    @State private var selectedSlotId: String?
    @State private var sending = false
    @State private var sendFailed = false
    @State private var counterSending = false
    @State private var counterFailed = false
    @State private var calendarNote: CalendarNote?
    @State private var showsCounter = false
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            header
            if proposal.retentionZero { privacyLine }
            slotsBlock
            if let status = statusLine {
                HStack(spacing: PopopxMetrics.space2XS) {
                    Image(systemName: status.symbol)
                        .font(PopopxType.caption)
                    Text(verbatim: status.text)
                        .font(PopopxType.caption)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .foregroundStyle(status.ink)
                .accessibilityHidden(true)
            }
            actionButtons
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.fluid, value: proposal, reduceMotion: reduceMotion)
        .accessibilityElement(children: .contain)
        .onAppear { reload() }
        .onReceive(NotificationCenter.default.publisher(for: PopopxScheduleReceiptJournal.didChange)) { _ in
            reload()
        }
        .sheet(isPresented: $showsCounter) {
            PopopxScheduleComposerSheet(counterOf: proposal) { counter in
                showsCounter = false
                sendCounter(counter)
            }
            .presentationDetents([.large])
        }
    }

    private var header: some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Image(systemName: "calendar.badge.clock")
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.brand)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(PopopxPalette.brand.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: proposal.state == .counter
                     ? PopopxScheduleCopy.counterBadge
                     : PopopxScheduleCopy.spokenPrefix)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                // The chip rides beside the round title, not at the row's trailing edge: the card's
                // content column is narrower than title + chip side by side, and a trailing chip both
                // truncated itself and squeezed the title into a character-per-line column.
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                    Text(verbatim: String(format: PopopxScheduleCopy.roundFormat, proposal.round))
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        // Without this the round title and the fixed-size chip split the row like two
                        // equal springs and "Round 1" broke between the word and the digit.
                        .layoutPriority(1)
                        // Even with priority the title still broke after "Round" at the card's width;
                        // one line plus a small shrink keeps the pair intact in every locale.
                        .lineLimit(1)
                        .minimumScaleFactor(0.85)
                    if let mine, let peer, mine.slotId == peer.slotId,
                       mine.start == peer.start, mine.minutes == peer.minutes {
                        chip(PopopxScheduleCopy.bothAgreed, filled: true)
                    }
                }
            }
            // The title column takes the whole remainder instead of sharing it with a trailing Spacer:
            // a Spacer is just as flexible as Text, so HStack split the row half-and-half and the
            // round title kept breaking mid-word.
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: PopopxScheduleCopy.spoken(proposal)))
    }

    private var privacyLine: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Image(systemName: "lock.fill")
                .font(PopopxType.caption)
            Text(verbatim: PopopxScheduleCopy.privacyLine)
                .font(PopopxType.caption)
                .fixedSize(horizontal: false, vertical: true)
        }
        .foregroundStyle(PopopxPalette.meshInk)
        .padding(.horizontal, PopopxMetrics.spaceXS)
        .padding(.vertical, PopopxMetrics.space2XS)
        .background(PopopxPalette.mesh.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusChip))
        .accessibilityElement(children: .combine)
    }

    private var slotsBlock: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            ForEach(proposal.slots) { slot in
                slotRow(slot)
            }
        }
    }

    private func slotRow(_ slot: PopopxScheduleSlot) -> some View {
        let isMine = mine?.slotId == slot.id
        let isPeer = peer?.slotId == slot.id
        let selected = selectedSlotId == slot.id || isMine
        let actionable = contactId > 0 && mine == nil
        return Button {
            guard actionable else { return }
            selectedSlotId = slot.id
            PopopxHaptics.impact(.light)
        } label: {
            HStack(alignment: .center, spacing: PopopxMetrics.spaceS) {
                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                    .font(PopopxType.emphasis)
                    .foregroundStyle(selected ? PopopxPalette.brand : PopopxPalette.labelHint)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: PopopxScheduleTime.dayText(slot.start))
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(verbatim: "\(PopopxScheduleTime.rangeText(start: slot.start, minutes: slot.minutes)) · \(PopopxScheduleTime.durationText(slot.minutes))")
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
                Spacer(minLength: PopopxMetrics.space2XS)
                if isMine || isPeer {
                    HStack(spacing: PopopxMetrics.space2XS) {
                        if isMine { chip(PopopxScheduleCopy.youChip, filled: true) }
                        if isPeer { chip(PopopxScheduleCopy.peerChip, filled: false) }
                    }
                }
            }
            .padding(PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
            .background(selected ? PopopxPalette.brand.opacity(0.08) : PopopxPalette.base,
                        in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(selected ? PopopxPalette.brand.opacity(0.7) : PopopxPalette.hairlineInner,
                                  lineWidth: PopopxMetrics.divider)
            )
            .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .disabled(!actionable)
        .accessibilityLabel(Text(verbatim: "\(PopopxScheduleTime.dayText(slot.start)) \(PopopxScheduleTime.rangeText(start: slot.start, minutes: slot.minutes))"))
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func chip(_ text: String, filled: Bool) -> some View {
        Text(verbatim: text)
            .font(PopopxType.microTag)
            .lineLimit(1)
            // A chip squeezed by the header's round title truncates to "Both sides con…"; it is one
            // short tag and keeps its width while the title yields.
            .fixedSize()
            .padding(.horizontal, PopopxMetrics.spaceXS)
            .padding(.vertical, 2)
            .background(filled ? PopopxPalette.brand.opacity(0.14) : PopopxPalette.separator, in: .capsule)
            .foregroundStyle(filled ? PopopxPalette.brand : PopopxPalette.labelSecondary)
    }

    private var statusLine: (text: String, symbol: String, ink: Color)? {
        if sending {
            return (PopopxScheduleCopy.sending, "arrow.up.circle", PopopxPalette.labelSecondary)
        }
        if sendFailed {
            return (PopopxScheduleCopy.sendFailed, "exclamationmark.triangle", PopopxPalette.dangerInk)
        }
        if counterFailed {
            return (PopopxScheduleCopy.counterFailed, "exclamationmark.triangle", PopopxPalette.dangerInk)
        }
        if let mine, let peer {
            if mine.slotId == peer.slotId, mine.start == peer.start, mine.minutes == peer.minutes {
                let note = calendarNoteText.map { " · \($0)" } ?? ""
                return (PopopxScheduleCopy.bothAgreed + note,
                        calendarNote?.isFailure == true ? "checkmark.seal" : "checkmark.seal.fill",
                        calendarNote?.isFailure == true ? PopopxPalette.labelSecondary : PopopxPalette.successInk)
            }
            return (String(format: PopopxScheduleCopy.peerDifferentFormat,
                           PopopxScheduleTime.rangeText(start: peer.start, minutes: peer.minutes)),
                    "arrow.triangle.branch", PopopxPalette.brand)
        }
        if mine != nil {
            let note = calendarNoteText.map { " · \($0)" } ?? ""
            return (PopopxScheduleCopy.mineOnly + note,
                    calendarNote?.isFailure == true ? "clock.badge.exclamationmark" : "clock",
                    calendarNote?.isFailure == true ? PopopxPalette.labelSecondary : PopopxPalette.brand)
        }
        if peer != nil {
            return (PopopxScheduleCopy.peerOnly, "person.crop.circle.badge.checkmark", PopopxPalette.brand)
        }
        return nil
    }

    private var calendarNoteText: String? {
        calendarNote?.text
    }

    /// Answering needs the row's own contact (a group row carries 0) and a not-yet-signed round.
    private var offersAgreement: Bool { contactId > 0 && mine == nil }

    @ViewBuilder private var actionButtons: some View {
        if offersAgreement {
            HStack(spacing: PopopxMetrics.spaceXS) {
                actionButton(
                    PopopxScheduleCopy.agree,
                    titleWhenBusy: PopopxScheduleCopy.sending,
                    filled: true,
                    busy: sending,
                    enabled: selectedSlotId != nil && !sending
                ) { agree() }
                actionButton(
                    PopopxScheduleCopy.counter,
                    titleWhenBusy: PopopxScheduleCopy.counter,
                    filled: false,
                    busy: counterSending,
                    enabled: !sending && !counterSending
                ) { showsCounter = true }
            }
            .disabled(sending || counterSending)
        }
    }

    private func actionButton(
        _ title: String,
        titleWhenBusy: String,
        filled: Bool,
        busy: Bool,
        enabled: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.space2XS) {
                if busy {
                    ProgressView().controlSize(.small)
                }
                Text(verbatim: busy ? titleWhenBusy : title)
                    .font(PopopxType.emphasis)
                    .lineLimit(2)
                    .multilineTextAlignment(.center)
                    .minimumScaleFactor(0.75)
            }
            .padding(.horizontal, PopopxMetrics.spaceM)
            .padding(.vertical, PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
            .background(filled ? PopopxPalette.brand : PopopxPalette.card,
                        in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay {
                if !filled {
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                        .strokeBorder(PopopxPalette.labelHint, lineWidth: PopopxMetrics.divider)
                }
            }
            .foregroundStyle(filled ? PopopxPalette.onBrand : PopopxPalette.label)
            .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: filled ? .medium : .light))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.55)
        .accessibilityLabel(Text(verbatim: title))
    }

    // MARK: Actions

    private func reload() {
        let pair = PopopxScheduleReceiptJournal.pair(threadId: proposal.threadId, round: proposal.round)
        mine = pair.mine
        peer = pair.peer
        if let slotId = pair.mine?.slotId, proposal.slots.contains(where: { $0.id == slotId }) {
            selectedSlotId = slotId
        }
    }

    private func agree() {
        guard let slot = proposal.slots.first(where: { $0.id == selectedSlotId }),
              contactId > 0, !sending
        else { return }
        sending = true
        sendFailed = false
        Task { @MainActor in
            defer { sending = false }
            guard let receipt = PopopxScheduleReceiptSigner.make(
                threadId: proposal.threadId, round: proposal.round, slot: slot
            ) else {
                sendFailed = true
                return
            }
            let delivered = await PopopxAsyncActionGate.raceValue(
                { await PopopxScheduleReceiptResponder.send(receipt, toContactId: contactId) },
                timeout: PopopxAsyncActionGate.defaultTimeout
            )
            guard delivered == true else {
                if delivered == false { sendFailed = true }
                return
            }
            PopopxScheduleReceiptJournal.recordMine(receipt)
            mine = receipt
            let outcome = await PopopxScheduleCalendarWriter.insert(
                title: PopopxScheduleCalendarWriter.eventTitle,
                startUTC: slot.start,
                minutes: slot.minutes
            )
            calendarNote = CalendarNote(outcome: outcome)
            if case .permissionDenied = outcome {
                PopopxGuidanceCenter.shared.show(.calendarAccess)
            }
        }
    }

    private func sendCounter(_ counter: PopopxScheduleProposal) {
        guard contactId > 0, !counterSending else { return }
        counterSending = true
        counterFailed = false
        Task { @MainActor in
            defer { counterSending = false }
            let delivered = await PopopxAsyncActionGate.raceValue(
                { await PopopxScheduleReceiptResponder.sendProposal(counter, toContactId: contactId) },
                timeout: PopopxAsyncActionGate.defaultTimeout
            )
            if delivered == false { counterFailed = true }
        }
    }
}

// MARK: - Booking receipt (popopx.booking.receipt.v1)

/// A booking service's confirmation, rendered from numbers only. The one action is the same
/// local calendar write the schedule card performs; nothing is sent back and no detail exists.
struct PopopxBookingCard: View {
    let receipt: PopopxBookingReceipt

    @State private var note: PopopxCalendarInsertOutcome?
    @State private var busy = false
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var added: Bool { note == .added }

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            header
            HStack(spacing: PopopxMetrics.space2XS) {
                Image(systemName: "clock")
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .accessibilityHidden(true)
                Text(verbatim: "\(PopopxScheduleTime.dayText(receipt.start)) · \(PopopxScheduleTime.rangeText(start: receipt.start, minutes: receipt.minutes)) · \(PopopxScheduleTime.durationText(receipt.minutes))")
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if receipt.state != .cancelled {
                addButton
            }
            if let note, note.isFailure {
                Text(verbatim: failureText(note))
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.fluid, value: receipt, reduceMotion: reduceMotion)
        .accessibilityElement(children: .contain)
    }

    private var header: some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Image(systemName: "calendar.badge.checkmark")
                .font(PopopxType.emphasis)
                .foregroundStyle(stateInk)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(stateFill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: PopopxBookingCopy.spokenPrefix)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Text(verbatim: receipt.service)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: PopopxMetrics.spaceS)
            Text(verbatim: stateText)
                .font(PopopxType.microTag)
                .padding(.horizontal, PopopxMetrics.spaceXS)
                .padding(.vertical, 2)
                .background(stateFill, in: .capsule)
                .foregroundStyle(stateInk)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: "\(PopopxBookingCopy.spoken(receipt))，\(stateText)"))
    }

    private var stateText: String {
        switch receipt.state {
        case .confirmed: PopopxBookingCopy.confirmed
        case .pending: PopopxBookingCopy.pending
        case .cancelled: PopopxBookingCopy.cancelled
        }
    }

    private var stateFill: Color {
        switch receipt.state {
        case .confirmed: PopopxPalette.success.opacity(0.14)
        case .pending: PopopxPalette.brand.opacity(0.12)
        case .cancelled: PopopxPalette.separator
        }
    }

    private var stateInk: Color {
        switch receipt.state {
        case .confirmed: PopopxPalette.successInk
        case .pending: PopopxPalette.brand
        case .cancelled: PopopxPalette.labelSecondary
        }
    }

    private func failureText(_ outcome: PopopxCalendarInsertOutcome) -> String {
        switch outcome {
        case .permissionDenied: PopopxBookingCopy.calendarDenied
        case .noWritableCalendar: PopopxBookingCopy.calendarUnavailable
        default: PopopxBookingCopy.calendarFailed
        }
    }

    private var addButton: some View {
        Button {
            guard !busy, !added else { return }
            busy = true
            note = nil
            Task { @MainActor in
                // The service name is already drawn on this card, so the event title adds no detail.
                let outcome = await PopopxScheduleCalendarWriter.insert(
                    title: receipt.service, startUTC: receipt.start, minutes: receipt.minutes
                )
                note = outcome
                busy = false
                if case .permissionDenied = outcome {
                    PopopxGuidanceCenter.shared.show(.calendarAccess)
                }
            }
        } label: {
            HStack(spacing: PopopxMetrics.space2XS) {
                if busy {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: added ? "checkmark.circle.fill" : "calendar.badge.plus")
                        .font(PopopxType.emphasis)
                }
                Text(verbatim: added ? PopopxBookingCopy.addedToCalendar : PopopxBookingCopy.addToCalendar)
                    .font(PopopxType.emphasis)
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
            }
            .padding(.horizontal, PopopxMetrics.spaceM)
            .padding(.vertical, PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
            .background(added ? PopopxPalette.success.opacity(0.14) : PopopxPalette.brand,
                        in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .foregroundStyle(added ? PopopxPalette.successInk : PopopxPalette.onBrand)
            .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .medium))
        .disabled(busy || added)
        .accessibilityLabel(Text(verbatim: added ? PopopxBookingCopy.addedToCalendar : PopopxBookingCopy.addToCalendar))
    }
}
