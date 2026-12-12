//
//  PopopxBusinessCardBubble.swift
//  POPOPX (iOS)
//
//  The native renderer for `popopx.business.card.v1`: one bubble chrome (merchant header, trust
//  badge, type label) and seven payload bodies. Mounted by `PopopxBubbleBody.businessCard`.
//
//  ### The compliance gate is the only way any link leaves this file
//  Every tappable external destination comes from `PopopxBusinessCompliance.verdict(for:)`. A card
//  whose fulfilment is `digital_entitlement` or `ai_compute` can never produce an external URL here,
//  even a valid https one — the verdict answers `.externalLinkBlocked` and the body draws the notice
//  instead. Digital cards with a `store_product_id` get a native StoreKit 2 purchase button; cards
//  without one say that only a redeemed entitlement can deliver them. This file has no other
//  `openURL` call site.
//
//  ### Verification reads the pinned fingerprint, never the card
//  `verified` is decided once per card id against the session store's join-time fingerprint (the
//  same rule the router applies before updating identity facts). The badge renders that answer; an
//  unsigned or forged card still renders as a readable card, with the unverified marker.
//
//  ### Answers are the router's
//  Approve/reject and slot picks call `PopopxBusinessRouter`, which owns the one-shot claim and the
//  uplink. The buttons only read `decisionsInFlight` and the persisted decision to decide their own
//  disabled state — they never send anything themselves.
//

import StoreKit
import SwiftUI

// MARK: - Copy

/// Every sentence this card family shows. English source strings are the keys; the translation
/// round fills every shipped `.lproj`. Existing keys reuse their existing translations.
enum PopopxBusinessCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX business card")
    }

    static var spokenPrefix: String { key("Business card") }

    // Type names
    static var merchantProfile: String { key("Merchant profile") }
    static var catalogItem: String { key("Catalog item") }
    static var orderSummary: String { key("Order update") }
    static var bookingSlot: String { key("Booking") }
    static var quoteApproval: String { key("Quote approval") }
    static var aiTaskProgress: String { key("AI service task") }
    static var afterSalesTicket: String { key("After-sales") }

    // Trust badges
    static var official: String { key("Official") }
    static var selfHosted: String { key("Self-hosted") }
    static var community: String { key("Community") }
    static var thirdParty: String { key("Third-party") }
    static var unverifiedMerchant: String { key("Unverified merchant") }

    // Service status
    static var aiService: String { key("AI service") }
    static var humanService: String { key("Human service") }
    static var hybridService: String { key("AI + human service") }
    static var serviceOffline: String { key("Service offline") }

    // Catalog
    static var inStock: String { key("In stock") }
    static var outOfStock: String { key("Out of stock") }
    static var backorder: String { key("On backorder") }
    static var preorder: String { key("Pre-order") }
    static var specifications: String { key("Specifications") }

    // Order states
    static var placed: String { key("Placed") }
    static var paid: String { key("Paid") }
    static var fulfilling: String { key("Fulfilling") }
    static var completed: String { key("Completed") }
    static var refunded: String { key("Refunded") }
    static var cancelled: String { NSLocalizedString("Cancelled", comment: "business card state") }
    static var total: String { key("Total") }

    // Booking
    static var proposed: String { key("Proposed") }
    static var confirmed: String { key("Confirmed") }

    // Quote
    static var waitingForYou: String { key("Waiting for your decision") }
    static var youApproved: String { key("You approved this quote") }
    static var youRejected: String { key("You rejected this quote") }
    static var quoteExpired: String { key("This quote has expired") }
    static var approve: String { NSLocalizedString("Approve", comment: "business card action") }
    static var reject: String { key("Reject") }
    static var validUntilFormat: String { key("Valid until %@") }

    // AI task
    static var queued: String { key("Queued") }
    static var running: String { key("Running") }
    static var waitingApproval: String { key("Waiting for approval") }
    static var done: String { key("Done") }
    static var failed: String { key("Failed") }
    static var result: String { NSLocalizedString("Result", comment: "business card section") }

    // After-sales
    static var opened: String { key("Opened") }
    static var processing: String { key("Processing") }
    static var waitingMerchant: String { key("Waiting for merchant") }
    static var resolved: String { key("Resolved") }
    static var refundPending: String { key("Refund pending") }
    static var closed: String { key("Closed") }
    static var refundFormat: String { key("Refund %@") }

    // Digital fulfilment
    static var buyInAppStore: String { key("Buy in the App Store") }
    static var purchasing: String { key("Purchasing…") }
    static var purchased: String { key("Purchased") }
    static var purchaseFailed: String { key("Purchase failed") }
    static var digitalExternalBlocked: String { key("Digital goods can only be purchased in the App Store.") }
    static var entitlementOnly: String { key("This item is delivered through a redeemed entitlement.") }

    // Answer states
    static var sending: String { key("Sending…") }
    static var sent: String { key("Sent") }
    static var alreadyAnswered: String { key("Already answered") }
    static var noConnection: String { key("No connection to this merchant.") }
    static var sendFailed: String { key("Could not send. Try again.") }
    static var cardExpired: String { key("This card has expired.") }

    // Calendar (reuse the booking family's four outcome sentences)
    static var addToCalendar: String { PopopxBookingCopy.addToCalendar }
    static var addedToCalendar: String { PopopxBookingCopy.addedToCalendar }
    static var calendarDenied: String { PopopxBookingCopy.calendarDenied }
    static var calendarUnavailable: String { PopopxBookingCopy.calendarUnavailable }
    static var calendarFailed: String { PopopxBookingCopy.calendarFailed }

    static func operatorBadge(_ value: PopopxBusinessOperator?) -> String {
        switch value {
        case .official: official
        case .selfHosted: selfHosted
        case .community: community
        case .thirdParty: thirdParty
        case nil: unverifiedMerchant
        }
    }

    static func serviceStatus(_ status: PopopxBusinessCard.MerchantProfile.ServiceStatus) -> String {
        switch status {
        case .ai: aiService
        case .human: humanService
        case .hybrid: hybridService
        case .offline: serviceOffline
        }
    }

    static func availability(_ value: PopopxBusinessCard.CatalogItem.Availability) -> String {
        switch value {
        case .inStock: inStock
        case .outOfStock: outOfStock
        case .backorder: backorder
        case .preorder: preorder
        }
    }

    static func orderState(_ value: PopopxBusinessCard.OrderSummary.State) -> String {
        switch value {
        case .placed: placed
        case .paid: paid
        case .fulfilling: fulfilling
        case .completed: completed
        case .refunded: refunded
        case .cancelled: cancelled
        }
    }

    static func bookingState(_ value: PopopxBusinessCard.BookingSlot.State) -> String {
        switch value {
        case .proposed: proposed
        case .confirmed: confirmed
        case .cancelled: cancelled
        }
    }

    static func quoteState(_ value: PopopxBusinessCard.QuoteApproval.State) -> String {
        switch value {
        case .pending: waitingForYou
        case .approved: youApproved
        case .rejected: youRejected
        case .expired: quoteExpired
        }
    }

    static func aiState(_ value: PopopxBusinessCard.AiTaskProgress.State) -> String {
        switch value {
        case .queued: queued
        case .running: running
        case .waitingApproval: waitingApproval
        case .done: done
        case .failed: failed
        }
    }

    static func afterSalesState(_ value: PopopxBusinessCard.AfterSalesTicket.State) -> String {
        switch value {
        case .opened: opened
        case .processing: processing
        case .waitingMerchant: waitingMerchant
        case .resolved: resolved
        case .refundPending: refundPending
        case .refunded: refunded
        case .closed: closed
        }
    }

    static func typeName(_ type: PopopxBusinessCardType) -> String {
        switch type {
        case .merchantProfile: merchantProfile
        case .catalogItem: catalogItem
        case .orderSummary: orderSummary
        case .bookingSlot: bookingSlot
        case .quoteApproval: quoteApproval
        case .aiTaskProgress: aiTaskProgress
        case .afterSalesTicket: afterSalesTicket
        }
    }

    static func spoken(_ card: PopopxBusinessCard) -> String {
        var pieces = [spokenPrefix, typeName(card.type), card.displayName()]
        switch card.payload {
        case let .catalogItem(item):
            pieces.append(item.name.resolve())
            pieces.append(priceText(item.priceMinor, currency: item.currency))
        case let .orderSummary(order):
            pieces.append(order.orderId)
            pieces.append(orderState(order.state))
        case let .bookingSlot(booking):
            pieces.append(booking.service.resolve())
            pieces.append(bookingState(booking.state))
        case let .quoteApproval(quote):
            pieces.append(quote.title.resolve())
            pieces.append(priceText(quote.amountMinor, currency: quote.currency))
        case let .aiTaskProgress(task):
            pieces.append(task.agent.resolve())
            pieces.append(aiState(task.state))
        case let .afterSalesTicket(ticket):
            pieces.append(ticket.ticketId)
            pieces.append(afterSalesState(ticket.state))
        case .merchantProfile:
            break
        }
        return pieces.joined(separator: "，")
    }

    static func priceText(_ minor: Int, currency: String) -> String {
        let amount = Double(minor) / 100
        return amount.formatted(.currency(code: currency))
    }
}

// MARK: - Bubble

/// One decoded business card. The row gives it the chat context the buttons need; everything else
/// (session, verification, decision lock) is read from the singletons inside the card, the same way
/// the eco card family reads its store.
struct PopopxBusinessCardBubble: View {
    let card: PopopxBusinessCard
    let incoming: Bool
    let contactId: Int64

    @ObservedObject private var router = PopopxBusinessRouter.shared
    @State private var verified = false
    @State private var answer: PopopxBusinessRouter.AnswerOutcome?
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            header
            content
            statusLine
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.separator, lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.fluid, value: card.id, reduceMotion: reduceMotion)
        .accessibilityElement(children: .contain)
        .task(id: card.id) {
            // One Keychain read + one Ed25519 verify per card id, not per render.
            verified = router.isVerified(card: card)
        }
    }

    // MARK: Header

    private var header: some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Image(systemName: "storefront.fill")
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxIconTint.brand.ink)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(PopopxIconTint.brand.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: card.displayName())
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                HStack(spacing: PopopxMetrics.spaceXS) {
                    Text(verbatim: PopopxBusinessCopy.typeName(card.type))
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    PopopxBusinessTrustBadge(
                        operatorValue: sessionOperator,
                        verified: verified
                    )
                }
            }
            Spacer(minLength: PopopxMetrics.spaceS)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: PopopxBusinessCopy.spoken(card)))
    }

    private var sessionOperator: PopopxBusinessOperator? {
        verified ? card.merchant.operator : nil
    }

    // MARK: Body switch

    @ViewBuilder
    private var content: some View {
        switch card.payload {
        case let .merchantProfile(profile):
            ProfileBody(profile: profile)
        case let .catalogItem(item):
            CatalogBody(card: card, item: item)
        case let .orderSummary(order):
            OrderBody(order: order)
        case let .bookingSlot(booking):
            BookingBody(card: card, booking: booking, incoming: incoming, contactId: contactId, answer: $answer)
        case let .quoteApproval(quote):
            QuoteBody(card: card, quote: quote, incoming: incoming, contactId: contactId, answer: $answer)
        case let .aiTaskProgress(task):
            AiTaskBody(task: task)
        case let .afterSalesTicket(ticket):
            AfterSalesBody(ticket: ticket)
        }
    }

    // MARK: Status line

    @ViewBuilder
    private var statusLine: some View {
        if let answer {
            stateLine(text: answerText(answer), symbol: answerSymbol(answer), ink: answerInk(answer))
        } else if !card.isLive() {
            stateLine(text: PopopxBusinessCopy.cardExpired, symbol: "exclamationmark.circle", ink: PopopxPalette.labelSecondary)
        }
    }

    private func stateLine(text: String, symbol: String, ink: Color) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            Image(systemName: symbol)
                .font(PopopxType.microTag)
                .foregroundStyle(ink)
                .accessibilityHidden(true)
            Text(verbatim: text)
                .font(PopopxType.caption)
                .foregroundStyle(ink)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
    }

    private func answerText(_ outcome: PopopxBusinessRouter.AnswerOutcome) -> String {
        switch outcome {
        case .sent: PopopxBusinessCopy.sent
        case .alreadyAnswered: PopopxBusinessCopy.alreadyAnswered
        case .noSession: PopopxBusinessCopy.noConnection
        case .failed: PopopxBusinessCopy.sendFailed
        }
    }

    private func answerSymbol(_ outcome: PopopxBusinessRouter.AnswerOutcome) -> String {
        switch outcome {
        case .sent: "checkmark.seal.fill"
        case .alreadyAnswered: "lock"
        case .noSession: "exclamationmark.shield"
        case .failed: "exclamationmark.circle"
        }
    }

    private func answerInk(_ outcome: PopopxBusinessRouter.AnswerOutcome) -> Color {
        switch outcome {
        case .sent: PopopxPalette.successInk
        case .alreadyAnswered: PopopxPalette.labelSecondary
        case .noSession: PopopxPalette.dangerInk
        case .failed: PopopxPalette.dangerInk
        }
    }
}

// MARK: - Trust badge

/// 官方 / 自托管 / 社区 / 第三方, or the unverified marker. Rendered from the router's verification
/// answer and the merchant block's own operator value — never upgraded by the card alone.
struct PopopxBusinessTrustBadge: View {
    let operatorValue: PopopxBusinessOperator?
    let verified: Bool

    var body: some View {
        HStack(spacing: 2) {
            Image(systemName: symbol)
                .font(.system(size: 9, weight: .semibold))
            Text(verbatim: text)
                .font(PopopxType.microTag)
                .lineLimit(1)
        }
        .padding(.horizontal, PopopxMetrics.spaceXS)
        .padding(.vertical, 2)
        .background(fill, in: .capsule)
        .foregroundStyle(ink)
        .accessibilityLabel(Text(verbatim: text))
    }

    private var text: String {
        verified ? PopopxBusinessCopy.operatorBadge(operatorValue) : PopopxBusinessCopy.unverifiedMerchant
    }

    private var symbol: String {
        guard verified else { return "questionmark.shield" }
        return switch operatorValue {
        case .official: "checkmark.seal.fill"
        case .selfHosted: "server.rack"
        case .community: "person.3.fill"
        case .thirdParty: "arrow.triangle.branch"
        case nil: "questionmark.shield"
        }
    }

    private var fill: Color {
        guard verified else { return PopopxPalette.separator }
        return operatorValue == .official ? PopopxPalette.brand.opacity(0.14) : PopopxPalette.separator
    }

    private var ink: Color {
        guard verified else { return PopopxPalette.labelSecondary }
        return operatorValue == .official ? PopopxPalette.brand : PopopxPalette.labelSecondary
    }
}

// MARK: - 1 · merchant_profile

private struct ProfileBody: View {
    let profile: PopopxBusinessCard.MerchantProfile

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            if let description = profile.description {
                Text(verbatim: description.resolve())
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            statusRow
            if !profile.scopes.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    Text(verbatim: PopopxAgentCopy.permissionsRequested)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    PopopxTagFlow(values: profile.scopes)
                }
            }
        }
    }

    private var statusRow: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Image(systemName: statusSymbol)
                .font(PopopxType.caption)
                .foregroundStyle(statusInk)
                .accessibilityHidden(true)
            Text(verbatim: PopopxBusinessCopy.serviceStatus(profile.status))
                .font(PopopxType.caption)
                .foregroundStyle(statusInk)
        }
    }

    private var statusSymbol: String {
        switch profile.status {
        case .ai: "sparkles"
        case .human: "person.fill"
        case .hybrid: "person.2.fill"
        case .offline: "moon.fill"
        }
    }

    private var statusInk: Color {
        profile.status == .offline ? PopopxPalette.labelSecondary : PopopxPalette.meshInk
    }
}

/// A wrapping row of permission chips. Small on purpose: scopes are opaque ids (`order.status`), not
/// sentences, so they are drawn verbatim and never translated.
struct PopopxTagFlow: View {
    let values: [String]

    var body: some View {
        // The brief caps scopes at 12 short ids; two rows of a `Text` join is enough and keeps the
        // dynamic-type path simple (a real flow layout is not worth a tenth interaction here).
        Text(verbatim: values.joined(separator: " · "))
            .font(PopopxType.metricSmall)
            .foregroundStyle(PopopxPalette.brand)
            .fixedSize(horizontal: false, vertical: true)
    }
}

// MARK: - 2 · catalog_item

private struct CatalogBody: View {
    let card: PopopxBusinessCard
    let item: PopopxBusinessCard.CatalogItem

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(alignment: .firstTextBaseline) {
                Text(verbatim: item.name.resolve())
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: PopopxMetrics.spaceS)
                Text(verbatim: PopopxBusinessCopy.priceText(item.priceMinor, currency: item.currency))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.label)
            }
            availabilityRow
            if !item.specs.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    Text(verbatim: PopopxBusinessCopy.specifications)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    Grid(alignment: .leading, horizontalSpacing: PopopxMetrics.spaceS, verticalSpacing: PopopxMetrics.space2XS) {
                        ForEach(Array(item.specs.enumerated()), id: \.offset) { _, spec in
                            GridRow {
                                Text(verbatim: spec.name.resolve())
                                    .font(PopopxType.caption)
                                    .foregroundStyle(PopopxPalette.labelSecondary)
                                Text(verbatim: spec.value.resolve())
                                    .font(PopopxType.meta)
                                    .foregroundStyle(PopopxPalette.label)
                                    .multilineTextAlignment(.trailing)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            PopopxBusinessComplianceRow(card: card)
        }
    }

    private var availabilityRow: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Image(systemName: item.availability == .inStock ? "checkmark.circle.fill" : "clock.badge.exclamationmark")
                .font(PopopxType.caption)
                .foregroundStyle(item.availability == .inStock ? PopopxPalette.successInk : PopopxPalette.warningInk)
                .accessibilityHidden(true)
            Text(verbatim: PopopxBusinessCopy.availability(item.availability))
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            if let detail = item.availabilityDetail {
                Text(verbatim: detail.resolve())
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

// MARK: - Compliance row (the one transaction surface)

/// Draws the verdict: StoreKit button, entitlement note, blocked notice, or an https link button.
/// This view is the only place a business card can produce a tap that leaves the app.
private struct PopopxBusinessComplianceRow: View {
    let card: PopopxBusinessCard
    @Environment(\.openURL) private var openURL

    var body: some View {
        switch PopopxBusinessCompliance.verdict(for: card) {
        case let .storeKitRequired(productId):
            PopopxBusinessPurchaseButton(productId: productId)
        case .entitlementOnly:
            note(PopopxBusinessCopy.entitlementOnly, symbol: "ticket.fill", ink: PopopxPalette.labelSecondary)
        case .externalLinkBlocked:
            note(PopopxBusinessCopy.digitalExternalBlocked, symbol: "exclamationmark.shield", ink: PopopxPalette.dangerInk)
        case let .externalLinkAllowed(url):
            Button {
                openURL(url)
            } label: {
                Text(verbatim: card.ctaTextFallback)
                    .font(PopopxType.emphasis)
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
                    .padding(.horizontal, PopopxMetrics.spaceM)
                    .padding(.vertical, PopopxMetrics.spaceS)
                    .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
                    .background(PopopxPalette.brand, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    .foregroundStyle(PopopxPalette.onBrand)
            }
            .buttonStyle(PopopxPressButtonStyle(feedback: .medium))
            .accessibilityLabel(Text(verbatim: card.ctaTextFallback))
        case .noActionNeeded:
            EmptyView()
        }
    }

    private func note(_ text: String, symbol: String, ink: Color) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.space2XS) {
            Image(systemName: symbol)
                .font(PopopxType.caption)
                .foregroundStyle(ink)
                .accessibilityHidden(true)
            Text(verbatim: text)
                .font(PopopxType.caption)
                .foregroundStyle(ink)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

private extension PopopxBusinessCard {
    /// The external-link button's own label. The grammar carries no CTA title, so the button says
    /// "Open" — one reused key rather than a merchant-invented sentence.
    var ctaTextFallback: String { NSLocalizedString("Open", comment: "business card external link") }
}

// MARK: - StoreKit 2 purchase

/// The native purchase path for a digital card. Direct StoreKit 2 — a product matters only inside
/// this app's own storefront, which is exactly the rule the compliance gate enforces.
struct PopopxBusinessPurchaseButton: View {
    let productId: String
    @State private var state: PurchaseState = .idle

    private enum PurchaseState {
        case idle, purchasing, purchased, failed
    }

    var body: some View {
        Button {
            purchase()
        } label: {
            HStack(spacing: PopopxMetrics.spaceXS) {
                switch state {
                case .idle:
                    Image(systemName: "cart.fill").font(PopopxType.caption)
                case .purchasing:
                    ProgressView().controlSize(.mini)
                case .purchased:
                    Image(systemName: "checkmark.circle.fill").font(PopopxType.caption)
                case .failed:
                    Image(systemName: "exclamationmark.circle").font(PopopxType.caption)
                }
                Text(verbatim: label)
                    .font(PopopxType.emphasis)
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
            }
            .padding(.horizontal, PopopxMetrics.spaceM)
            .padding(.vertical, PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
            .background(state == .purchased ? PopopxPalette.separator : PopopxPalette.brand,
                        in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .foregroundStyle(state == .purchased ? PopopxPalette.labelSecondary : PopopxPalette.onBrand)
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .medium))
        .disabled(state == .purchasing || state == .purchased)
        .accessibilityLabel(Text(verbatim: label))
    }

    private var label: String {
        switch state {
        case .idle: PopopxBusinessCopy.buyInAppStore
        case .purchasing: PopopxBusinessCopy.purchasing
        case .purchased: PopopxBusinessCopy.purchased
        case .failed: PopopxBusinessCopy.purchaseFailed
        }
    }

    private func purchase() {
        guard state == .idle else { return }
        state = .purchasing
        Task { @MainActor in
            do {
                let products = try await Product.products(for: [productId])
                guard let product = products.first else {
                    state = .failed
                    return
                }
                switch try await product.purchase() {
                case let .success(verification):
                    if case let .verified(transaction) = verification {
                        await transaction.finish()
                        state = .purchased
                    } else {
                        state = .failed
                    }
                case .userCancelled, .pending:
                    state = .idle
                @unknown default:
                    state = .idle
                }
            } catch {
                state = .failed
            }
        }
    }
}

// MARK: - 3 · order_summary

private struct OrderBody: View {
    let order: PopopxBusinessCard.OrderSummary

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack {
                Text(verbatim: order.orderId)
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Spacer(minLength: PopopxMetrics.spaceS)
                PopopxBusinessStateChip(text: PopopxBusinessCopy.orderState(order.state))
            }
            Grid(alignment: .leading, horizontalSpacing: PopopxMetrics.spaceS, verticalSpacing: PopopxMetrics.space2XS) {
                ForEach(Array(order.lines.enumerated()), id: \.offset) { _, line in
                    GridRow {
                        Text(verbatim: "\(line.name.resolve()) ×\(line.quantity)")
                            .font(PopopxType.secondary)
                            .foregroundStyle(PopopxPalette.label)
                        Text(verbatim: PopopxBusinessCopy.priceText(line.amountMinor, currency: order.currency))
                            .font(PopopxType.meta)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .gridColumnAlignment(.trailing)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            Divider().overlay(PopopxPalette.separator)
            HStack {
                Text(verbatim: PopopxBusinessCopy.total)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Spacer(minLength: PopopxMetrics.spaceS)
                Text(verbatim: PopopxBusinessCopy.priceText(order.totalMinor, currency: order.currency))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.label)
            }
            if let note = order.note {
                Text(verbatim: note.resolve())
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

// MARK: - 4 · booking_slot

private struct BookingBody: View {
    let card: PopopxBusinessCard
    let booking: PopopxBusinessCard.BookingSlot
    let incoming: Bool
    let contactId: Int64
    @Binding var answer: PopopxBusinessRouter.AnswerOutcome?

    @ObservedObject private var router = PopopxBusinessRouter.shared
    @State private var calendarOutcome: PopopxCalendarInsertOutcome?
    @State private var localChoice: String?

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack {
                Text(verbatim: booking.service.resolve())
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: PopopxMetrics.spaceS)
                PopopxBusinessStateChip(text: PopopxBusinessCopy.bookingState(booking.state))
            }
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                ForEach(booking.slots) { slot in
                    slotRow(slot)
                }
            }
            if let chosen = chosenSlot {
                calendarBlock(chosen)
            }
            if let note = booking.note {
                Text(verbatim: note.resolve())
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    /// The slot this card acts on: the merchant's confirmation, or this device's own pick while the
    /// proposal is still open.
    private var chosenSlot: PopopxBusinessCard.BookingSlot.Slot? {
        let id = booking.selectedSlotId ?? localChoice
        guard let id else { return nil }
        return booking.slots.first { $0.id == id }
    }

    private var answered: Bool {
        PopopxBusinessSessionStore.shared.decision(cardId: card.id) != nil
    }

    @ViewBuilder
    private func slotRow(_ slot: PopopxBusinessCard.BookingSlot.Slot) -> some View {
        let selectable = offersSelection
        let isChosen = chosenSlot?.id == slot.id
        Button {
            choose(slot)
        } label: {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: isChosen ? "largecircle.fill.circle" : "circle")
                    .font(PopopxType.caption)
                    .foregroundStyle(isChosen ? PopopxPalette.brand : PopopxPalette.labelHint)
                    .accessibilityHidden(true)
                Text(verbatim: slotText(slot))
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.label)
                    .multilineTextAlignment(.leading)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }
            .frame(minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!selectable)
        .opacity(selectable || isChosen ? 1 : 0.7)
        .accessibilityLabel(Text(verbatim: slotText(slot)))
    }

    private var offersSelection: Bool {
        incoming && contactId > 0 && booking.state == .proposed && card.isLive() && !answered
            && !router.decisionsInFlight.contains(card.id)
    }

    private func slotText(_ slot: PopopxBusinessCard.BookingSlot.Slot) -> String {
        let start = Int(slot.start)
        return "\(PopopxScheduleTime.dayText(start)) \(PopopxScheduleTime.rangeText(start: start, minutes: slot.minutes))"
    }

    private func choose(_ slot: PopopxBusinessCard.BookingSlot.Slot) {
        guard offersSelection else { return }
        localChoice = slot.id
        Task { @MainActor in
            answer = await router.chooseBookingSlot(card: card, slotId: slot.id)
            if answer != .sent {
                localChoice = nil
            }
        }
    }

    // MARK: Calendar

    @ViewBuilder
    private func calendarBlock(_ slot: PopopxBusinessCard.BookingSlot.Slot) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            if let calendarOutcome {
                Text(verbatim: calendarText(calendarOutcome))
                    .font(PopopxType.caption)
                    .foregroundStyle(calendarOutcome.isFailure ? PopopxPalette.labelSecondary : PopopxPalette.successInk)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                Button {
                    writeCalendar(slot)
                } label: {
                    HStack(spacing: PopopxMetrics.space2XS) {
                        Image(systemName: "calendar.badge.plus")
                            .font(PopopxType.caption)
                        Text(verbatim: PopopxBusinessCopy.addToCalendar)
                            .font(PopopxType.caption)
                    }
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text(verbatim: PopopxBusinessCopy.addToCalendar))
            }
        }
    }

    private func writeCalendar(_ slot: PopopxBusinessCard.BookingSlot.Slot) {
        Task { @MainActor in
            calendarOutcome = await PopopxScheduleCalendarWriter.insert(
                title: booking.service.resolve(),
                startUTC: Int(slot.start),
                minutes: slot.minutes
            )
        }
    }

    private func calendarText(_ outcome: PopopxCalendarInsertOutcome) -> String {
        switch outcome {
        case .added: PopopxBusinessCopy.addedToCalendar
        case .permissionDenied: PopopxBusinessCopy.calendarDenied
        case .noWritableCalendar: PopopxBusinessCopy.calendarUnavailable
        case .failed: PopopxBusinessCopy.calendarFailed
        }
    }
}

// MARK: - 5 · quote_approval

private struct QuoteBody: View {
    let card: PopopxBusinessCard
    let quote: PopopxBusinessCard.QuoteApproval
    let incoming: Bool
    let contactId: Int64
    @Binding var answer: PopopxBusinessRouter.AnswerOutcome?

    @ObservedObject private var router = PopopxBusinessRouter.shared

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack {
                Text(verbatim: quote.title.resolve())
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: PopopxMetrics.spaceS)
                PopopxBusinessStateChip(text: PopopxBusinessCopy.quoteState(quote.state))
            }
            Text(verbatim: PopopxBusinessCopy.priceText(quote.amountMinor, currency: quote.currency))
                .font(PopopxType.metric)
                .foregroundStyle(PopopxPalette.label)
            if !quote.lines.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    ForEach(Array(quote.lines.enumerated()), id: \.offset) { _, line in
                        Text(verbatim: "· \(line.resolve())")
                            .font(PopopxType.secondary)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
            if let validUntilMs = quote.validUntilMs {
                Text(verbatim: String(
                    format: PopopxBusinessCopy.validUntilFormat,
                    Date(timeIntervalSince1970: Double(validUntilMs) / 1000)
                        .formatted(date: .abbreviated, time: .shortened)
                ))
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            }
            buttons
        }
    }

    private var offersActions: Bool {
        incoming && contactId > 0 && quote.state == .pending && card.isLive()
            && PopopxBusinessSessionStore.shared.decision(cardId: card.id) == nil
            && !router.decisionsInFlight.contains(card.id)
    }

    @ViewBuilder
    private var buttons: some View {
        if PopopxBusinessSessionStore.shared.decision(cardId: card.id) != nil {
            // Spent: the state chip and the button row tell the same story — nothing to press.
            EmptyView()
        } else if offersActions {
            HStack(spacing: PopopxMetrics.spaceXS) {
                decisionButton(PopopxBusinessCopy.approve, approve: true, filled: true)
                decisionButton(PopopxBusinessCopy.reject, approve: false, filled: false)
            }
        }
    }

    private func decisionButton(_ title: String, approve: Bool, filled: Bool) -> some View {
        Button {
            Task { @MainActor in
                answer = await router.answerQuote(card: card, approve: approve)
            }
        } label: {
            HStack(spacing: PopopxMetrics.space2XS) {
                if router.decisionsInFlight.contains(card.id) {
                    ProgressView().controlSize(.mini)
                }
                Text(verbatim: title)
                    .font(PopopxType.emphasis)
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
            }
            .padding(.horizontal, PopopxMetrics.spaceM)
            .padding(.vertical, PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
            .background(filled ? PopopxPalette.brand : PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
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
        .disabled(router.decisionsInFlight.contains(card.id))
        .accessibilityLabel(Text(verbatim: title))
    }
}

// MARK: - 6 · ai_task_progress

private struct AiTaskBody: View {
    let task: PopopxBusinessCard.AiTaskProgress

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack {
                Text(verbatim: task.agent.resolve())
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: PopopxMetrics.spaceS)
                PopopxBusinessStateChip(text: PopopxBusinessCopy.aiState(task.state))
            }
            if let percent = task.percent {
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    ZStack(alignment: .leading) {
                        Capsule().fill(PopopxPalette.separator)
                        Capsule()
                            .fill(PopopxPalette.brand)
                            .scaleEffect(x: CGFloat(max(0, min(100, percent))) / 100, y: 1, anchor: .leading)
                    }
                    .frame(height: PopopxMetrics.space2XS)
                    .accessibilityHidden(true)
                    Text(verbatim: "\(percent)%")
                        .font(PopopxType.metricSmall)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
            }
            if !task.steps.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    ForEach(Array(task.steps.enumerated()), id: \.offset) { _, step in
                        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                            Image(systemName: stepSymbol(step.state))
                                .font(PopopxType.caption)
                                .foregroundStyle(stepInk(step.state))
                                .accessibilityHidden(true)
                            Text(verbatim: step.label.resolve())
                                .font(PopopxType.secondary)
                                .foregroundStyle(step.state == .pending ? PopopxPalette.labelSecondary : PopopxPalette.label)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            }
            if let result = task.result {
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: PopopxBusinessCopy.result)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    Text(verbatim: result.resolve())
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                }
                .padding(PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(PopopxPalette.base, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            }
        }
    }

    private func stepSymbol(_ state: PopopxBusinessCard.AiTaskProgress.Step.State) -> String {
        switch state {
        case .pending: "circle"
        case .active: "circle.inset.filled"
        case .done: "checkmark.circle.fill"
        case .failed: "xmark.circle.fill"
        }
    }

    private func stepInk(_ state: PopopxBusinessCard.AiTaskProgress.Step.State) -> Color {
        switch state {
        case .pending: PopopxPalette.labelHint
        case .active: PopopxPalette.brand
        case .done: PopopxPalette.successInk
        case .failed: PopopxPalette.dangerInk
        }
    }
}

// MARK: - 7 · after_sales_ticket

private struct AfterSalesBody: View {
    let ticket: PopopxBusinessCard.AfterSalesTicket

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack {
                Text(verbatim: ticket.ticketId)
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Spacer(minLength: PopopxMetrics.spaceS)
                PopopxBusinessStateChip(text: PopopxBusinessCopy.afterSalesState(ticket.state))
            }
            if let refund = ticket.refundAmountMinor, let currency = ticket.currency {
                Text(verbatim: String(format: PopopxBusinessCopy.refundFormat, PopopxBusinessCopy.priceText(refund, currency: currency)))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.label)
            }
            if !ticket.timeline.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    ForEach(Array(ticket.timeline.enumerated()), id: \.offset) { _, entry in
                        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                            Text(verbatim: Date(timeIntervalSince1970: Double(entry.at) / 1000)
                                .formatted(date: .abbreviated, time: .shortened))
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelHint)
                            Text(verbatim: entry.text.resolve())
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            }
        }
    }
}

// MARK: - State chip

/// One capsule for every state enum, so seven payloads cannot grow seven styles.
struct PopopxBusinessStateChip: View {
    let text: String

    var body: some View {
        Text(verbatim: text)
            .font(PopopxType.microTag)
            .lineLimit(1)
            .padding(.horizontal, PopopxMetrics.spaceXS)
            .padding(.vertical, 2)
            .background(PopopxPalette.separator, in: .capsule)
            .foregroundStyle(PopopxPalette.labelSecondary)
    }
}
