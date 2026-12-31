//  ComputePointOperationTracker.swift
//
//  One transaction state machine for every Compute Credits operation: progress, success receipt, failure receipt.
//  The trigger button locks on `isInProgress`; the receipt carries the signed delta and the balance after the operation.
//
//  ⚠️ Xcode project integration: this file must be dragged into the POPOPX (iOS) target by hand. The red line forbids scripts from modifying project.pbxproj.

import SwiftUI
import Observation

// MARK: - Operation kind

enum ComputePointOperationKind: String, CaseIterable, Hashable, Sendable {
    case topUp
    case redeemCode
    case redeemGiftCard
    case sendRedPacket
    case createCreditGiftCard
    case sendCreditGiftCard
    case createBadgeGiftCard
    case mintGiftCardCode
    case openRedPacket
    case exchangeBadge
    case subscribeChannel
    case unlockCosmetic

    var symbol: String {
        switch self {
        case .topUp: "plus.circle.fill"
        case .redeemCode, .redeemGiftCard: "key.fill"
        case .sendRedPacket: "gift.fill"
        case .createCreditGiftCard: "creditcard.fill"
        case .sendCreditGiftCard: "paperplane.fill"
        case .createBadgeGiftCard: "gift"
        case .mintGiftCardCode: "qrcode"
        case .openRedPacket: "envelope.open.fill"
        case .exchangeBadge: "sparkles"
        case .subscribeChannel: "checkmark.seal.fill"
        case .unlockCosmetic: "wand.and.stars"
        }
    }

    var title: String {
        switch self {
        case .topUp:
            PopopxCommerceCopy.creditsTopUpTitle
        case .redeemCode:
            NSLocalizedString("Redeem a gift code", comment: "Compute point operation: redeem code")
        case .redeemGiftCard:
            NSLocalizedString("Redeem a Compute Credits gift card", comment: "Compute point operation: redeem gift card")
        case .sendRedPacket:
            PopopxCommerceCopy.redPacketTitle
        case .createCreditGiftCard:
            NSLocalizedString("Create a Compute Credits gift card", comment: "Compute point operation: create credit gift card")
        case .sendCreditGiftCard:
            NSLocalizedString("Send a Compute Credits gift card", comment: "Compute point operation: send credit gift card")
        case .createBadgeGiftCard:
            NSLocalizedString("Create a gift badge voucher", comment: "Compute point operation: create badge gift voucher")
        case .mintGiftCardCode:
            NSLocalizedString("Generate a redemption code", comment: "Compute point operation: mint code")
        case .openRedPacket:
            NSLocalizedString("Open a Compute Credits red packet", comment: "Compute point operation: open red packet")
        case .exchangeBadge:
            NSLocalizedString("Light up a badge with Compute Credits", comment: "Compute point operation: badge exchange")
        case .subscribeChannel:
            PopopxCommerceCopy.channelSubscriptionTitle
        case .unlockCosmetic:
            NSLocalizedString("Unlock this look", comment: "Compute point operation: cosmetic unlock")
        }
    }
}

// MARK: - Receipt

struct ComputePointReceipt: Hashable, Identifiable, Sendable {
    let id: UUID
    let kind: ComputePointOperationKind
    let delta: Int
    let balanceAfter: Int
    let summary: String
    let detail: String?
    let counterparty: String?
    let occurredAtMs: Int64

    init(
        id: UUID = UUID(),
        kind: ComputePointOperationKind,
        delta: Int,
        balanceAfter: Int,
        summary: String,
        detail: String? = nil,
        counterparty: String? = nil,
        occurredAtMs: Int64 = Int64(Date().timeIntervalSince1970 * 1_000)
    ) {
        self.id = id
        self.kind = kind
        self.delta = delta
        self.balanceAfter = balanceAfter
        self.summary = summary
        self.detail = detail
        self.counterparty = counterparty
        self.occurredAtMs = occurredAtMs
    }

    var isDebit: Bool { delta < 0 }

    /// Signed delta with the ledger's real minus sign, so `+100` / `−100` / `0` read the same everywhere.
    var formattedDelta: String {
        if delta > 0 { return "+\(delta)" }
        if delta < 0 { return "−\(abs(delta))" }
        return "0"
    }
}

// MARK: - Failure

enum ComputePointFailureReason: Hashable, Sendable {
    case insufficientBalance(balance: Int, required: Int)
    case alreadyClaimed
    case expired
    case invalidCode
    case alreadyRedeemed
    case voucherUnavailable
    case rejected
    case unreachable
    case storeCancelled
    case storeUnavailable
    case productUnavailable(String)
    case purchaseFailed(String)
    case verificationFailed
    case keychainUnavailable
    case balanceTooHigh(maximum: Int)
    case storePending
    case paymentNotCredited
    case deliveryNotConfirmed
    case unknown

    var isRetryable: Bool {
        switch self {
        case .alreadyClaimed, .expired, .alreadyRedeemed, .voucherUnavailable,
             .rejected, .productUnavailable, .storePending, .paymentNotCredited:
            false
        case .insufficientBalance, .invalidCode, .unreachable, .storeCancelled,
             .storeUnavailable, .purchaseFailed, .verificationFailed, .keychainUnavailable,
             .balanceTooHigh, .deliveryNotConfirmed, .unknown:
            true
        }
    }
}

struct ComputePointFailure: Hashable, Sendable {
    let kind: ComputePointOperationKind
    let reason: ComputePointFailureReason
    let message: String
    let detail: String?
    let retryable: Bool

    init(
        kind: ComputePointOperationKind,
        reason: ComputePointFailureReason,
        message: String,
        detail: String? = nil,
        retryable: Bool? = nil
    ) {
        self.kind = kind
        self.reason = reason
        self.message = message
        self.detail = detail
        self.retryable = retryable ?? reason.isRetryable
    }

    init(
        kind: ComputePointOperationKind,
        error: PopopxBadgeCreditsError,
        messageOverride: String? = nil,
        detail: String? = nil,
        retryableOverride: Bool? = nil
    ) {
        let reason: ComputePointFailureReason
        let defaultMessage: String
        switch error {
        case .storeUnavailable:
            reason = .storeUnavailable
            defaultMessage = PopopxCommerceCopy.errorStoreUnavailable
        case let .productNotFound(id):
            reason = .productUnavailable(id)
            defaultMessage = String(format: PopopxCommerceCopy.errorProductUnavailableFormat, id)
        case let .purchaseFailed(why):
            reason = .purchaseFailed(why)
            defaultMessage = String(format: PopopxCommerceCopy.errorPurchaseFailedFormat, why)
        case .purchaseCancelled:
            reason = .storeCancelled
            defaultMessage = PopopxCommerceCopy.errorPurchaseCancelled
        case .verificationFailed:
            reason = .verificationFailed
            defaultMessage = PopopxCommerceCopy.errorVerificationFailed
        case .keychainUnavailable:
            reason = .keychainUnavailable
            defaultMessage = PopopxCommerceCopy.errorKeychainUnavailable
        case let .insufficientCredits(balance, required):
            reason = .insufficientBalance(balance: balance, required: required)
            defaultMessage = String(format: PopopxCommerceCopy.errorInsufficientCreditsFormat, required, balance)
        case .voucherUnavailable:
            reason = .voucherUnavailable
            defaultMessage = PopopxCommerceCopy.errorVoucherUnavailable
        case .creditVoucherUnavailable:
            reason = .voucherUnavailable
            defaultMessage = PopopxCommerceCopy.errorCreditVoucherUnavailable
        case .voucherAlreadyRedeemed:
            reason = .alreadyRedeemed
            defaultMessage = PopopxCommerceCopy.errorVoucherAlreadyRedeemed
        case .codeMalformed:
            reason = .invalidCode
            defaultMessage = PopopxCommerceCopy.errorCodeMalformed
        case .connectionUnavailable:
            reason = .unreachable
            defaultMessage = PopopxCommerceCopy.errorConnectionUnavailable
        case .signalRejected:
            reason = .rejected
            defaultMessage = PopopxCommerceCopy.errorSignalRejected
        case .expiryInPast:
            reason = .expired
            defaultMessage = PopopxCommerceCopy.errorExpiryInPast
        case let .creditBalanceTooHigh(maximum):
            reason = .balanceTooHigh(maximum: maximum)
            defaultMessage = String(format: PopopxCommerceCopy.errorCreditBalanceTooHighFormat, maximum)
        }
        self.init(
            kind: kind,
            reason: reason,
            message: messageOverride ?? defaultMessage,
            detail: detail,
            retryable: retryableOverride
        )
    }
}

// MARK: - State machine

enum ComputePointOperationState: Equatable {
    case idle
    case inProgress(stageMessage: String)
    case succeeded(ComputePointReceipt)
    case failed(ComputePointFailure)
}

@MainActor
@Observable
final class ComputePointOperationTracker {
    private(set) var state: ComputePointOperationState = .idle
    private(set) var activeKind: ComputePointOperationKind?

    var isInProgress: Bool {
        if case .inProgress = state { return true }
        return false
    }

    var stageMessage: String? {
        if case let .inProgress(message) = state { return message }
        return nil
    }

    var receipt: ComputePointReceipt? {
        if case let .succeeded(receipt) = state { return receipt }
        return nil
    }

    var failure: ComputePointFailure? {
        if case let .failed(failure) = state { return failure }
        return nil
    }

    /// Starts one operation. Returns false while another operation is in flight, leaving the state untouched.
    @discardableResult
    func begin(_ kind: ComputePointOperationKind, stage: String) -> Bool {
        guard !isInProgress else { return false }
        activeKind = kind
        state = .inProgress(stageMessage: stage)
        return true
    }

    @discardableResult
    func updateStage(_ message: String) -> Bool {
        guard case .inProgress = state else { return false }
        state = .inProgress(stageMessage: message)
        return true
    }

    @discardableResult
    func succeed(_ receipt: ComputePointReceipt) -> Bool {
        guard case .inProgress = state, activeKind == receipt.kind else { return false }
        activeKind = nil
        state = .succeeded(receipt)
        return true
    }

    @discardableResult
    func fail(_ failure: ComputePointFailure) -> Bool {
        guard case .inProgress = state, activeKind == failure.kind else { return false }
        activeKind = nil
        state = .failed(failure)
        return true
    }

    func reset() {
        activeKind = nil
        state = .idle
    }
}

// MARK: - Copy

enum ComputePointOperationCopy {
    static let requestingPurchase = NSLocalizedString("Requesting purchase…", comment: "Compute point progress: StoreKit request")
    static let verifyingReceipt = NSLocalizedString("Verifying the receipt…", comment: "Compute point progress: receipt verification")
    static let verifyingVoucher = NSLocalizedString("Verifying the voucher…", comment: "Compute point progress: voucher verification")
    static let signingAndSending = NSLocalizedString("Signing and sending…", comment: "Compute point progress: signing and sending")
    static let waitingForOtherSide = NSLocalizedString("Waiting for the other side…", comment: "Compute point progress: waiting for peer")
    static let unsealingRedPacket = NSLocalizedString("Unsealing the red packet…", comment: "Compute point progress: opening red packet")
    static let creatingGiftCards = NSLocalizedString("Creating the gift cards…", comment: "Compute point progress: minting gift cards")
    static let lightingUpBadge = NSLocalizedString("Lighting up the badge…", comment: "Compute point progress: badge exchange")
    static let unlocking = NSLocalizedString("Unlocking…", comment: "Compute point progress: cosmetic unlock")
    static let generatingRedemptionCode = NSLocalizedString("Generating a redemption code…", comment: "Compute point progress: minting redemption code")

    static let redPacketAlreadyClaimed = NSLocalizedString("This red packet has already been claimed.", comment: "Compute point failure: red packet replay")
    static let redPacketExpired = NSLocalizedString("This red packet has expired.", comment: "Compute point failure: red packet expired")
    static let giftVouchersCreatedFormat = NSLocalizedString("Created %lld gift vouchers", comment: "Compute point receipt: badge gift vouchers created")
    static let sentInThisChat = NSLocalizedString("Sent in this chat.", comment: "Compute point receipt: credit gift card sent")
    static let retry = NSLocalizedString("Retry", comment: "Compute point failure: retry action")
    static let close = NSLocalizedString("Close", comment: "Compute point failure: close action")
}

// MARK: - Liquid Glass components

/// Indeterminate progress ring: a trimmed arc spinning on its own lane, static under Reduce Motion.
struct ComputePointProgressRing: View {
    var tint: Color = PopopxPalette.brand
    var size: CGFloat = PopopxMetrics.spaceXL

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var spinning = false

    var body: some View {
        ZStack {
            Circle()
                .stroke(tint.opacity(0.18), lineWidth: 3)
            Circle()
                .trim(from: 0, to: 0.3)
                .stroke(tint, style: StrokeStyle(lineWidth: 3, lineCap: .round))
                .rotationEffect(.degrees(spinning ? 360 : 0))
                .animation(
                    reduceMotion ? nil : .linear(duration: 0.9).repeatForever(autoreverses: false),
                    value: spinning
                )
        }
        .frame(width: size, height: size)
        .onAppear { spinning = true }
        .accessibilityHidden(true)
    }
}

struct ComputePointProgressBanner: View {
    let kind: ComputePointOperationKind
    let stageMessage: String

    var body: some View {
        HStack(alignment: .center, spacing: PopopxMetrics.spaceS) {
            ComputePointProgressRing()
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: kind.title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                Text(verbatim: stageMessage)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .lens,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.brand
        )
        .accessibilityElement(children: .combine)
        .accessibilityLabel(Text(verbatim: "\(kind.title) — \(stageMessage)"))
    }
}

struct ComputePointReceiptCard: View {
    let receipt: ComputePointReceipt

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var appeared = false

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                Image(systemName: "checkmark.seal.fill")
                    .font(.system(size: 26, weight: .semibold))
                    .foregroundStyle(PopopxPalette.successInk)
                    .scaleEffect(appeared ? 1 : 0.6)
                    .rotationEffect(.degrees(appeared ? 0 : -16))
                    .animation(reduceMotion ? nil : PopopxSpring.snappy, value: appeared)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: receipt.kind.title)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(verbatim: receipt.summary)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
            }

            HStack(alignment: .lastTextBaseline, spacing: PopopxMetrics.spaceS) {
                Text(verbatim: receipt.formattedDelta)
                    .font(PopopxType.display)
                    .foregroundStyle(receipt.isDebit ? PopopxPalette.label : PopopxPalette.successInk)
                    .accessibilityHidden(true)
                Spacer(minLength: 0)
                VStack(alignment: .trailing, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: PopopxCommerceCopy.creditsBalance)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelHint)
                    Text(verbatim: String(format: PopopxCommerceCopy.creditsAmountFormat, receipt.balanceAfter))
                        .font(PopopxType.metric)
                        .foregroundStyle(PopopxPalette.label)
                }
            }

            if let detail = receipt.detail, !detail.isEmpty {
                Text(verbatim: detail)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let counterparty = receipt.counterparty, !counterparty.isEmpty {
                HStack(spacing: PopopxMetrics.space2XS) {
                    Image(systemName: receipt.isDebit ? "paperplane" : "person.crop.circle")
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .accessibilityHidden(true)
                    Text(verbatim: counterparty)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(1)
                }
            }
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .lens,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.success
        )
        .accessibilityElement(children: .combine)
        .onAppear { appeared = true }
    }
}

struct ComputePointFailureCard: View {
    let failure: ComputePointFailure
    var onRetry: (() -> Void)? = nil
    var onClose: (() -> Void)? = nil

    private var canRetry: Bool { failure.retryable && onRetry != nil }

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                Image(systemName: "xmark.circle.fill")
                    .font(.system(size: 22, weight: .semibold))
                    .foregroundStyle(PopopxPalette.dangerInk)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: failure.kind.title)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(verbatim: failure.message)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.dangerInk)
                        .fixedSize(horizontal: false, vertical: true)
                    if let detail = failure.detail, !detail.isEmpty {
                        Text(verbatim: detail)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                Spacer(minLength: 0)
            }
            if canRetry || onClose != nil {
                VStack(spacing: PopopxMetrics.spaceXS) {
                    if canRetry, let onRetry {
                        PopopxButton(ComputePointOperationCopy.retry, systemImage: "arrow.clockwise", role: .secondary,
                                     flashesSuccess: false) {
                            onRetry()
                        }
                    }
                    if let onClose {
                        PopopxButton(ComputePointOperationCopy.close, role: .ghost,
                                     flashesSuccess: false) {
                            onClose()
                        }
                    }
                }
            }
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .lens,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.danger
        )
        .accessibilityElement(children: .contain)
    }
}

struct ComputePointOperationStatusView: View {
    let tracker: ComputePointOperationTracker
    var onRetry: (() -> Void)? = nil
    var onClose: (() -> Void)? = nil

    @ViewBuilder var body: some View {
        switch tracker.state {
        case .idle:
            EmptyView()
        case let .inProgress(stageMessage):
            ComputePointProgressBanner(
                kind: tracker.activeKind ?? .topUp,
                stageMessage: stageMessage
            )
        case let .succeeded(receipt):
            ComputePointReceiptCard(receipt: receipt)
        case let .failed(failure):
            ComputePointFailureCard(failure: failure, onRetry: onRetry, onClose: onClose)
        }
    }
}

/// Sheet host for terminal results coming from an in-chat bubble (the bubble itself has no scroll area to host a persistent card).
struct ComputePointResultSheet: View {
    let tracker: ComputePointOperationTracker
    var onRetry: (() -> Void)? = nil
    var onClose: (() -> Void)? = nil

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        PopopxSheetContainer(PopopxCommerceCopy.creditsName) {
            ComputePointOperationStatusView(tracker: tracker)
                .padding(.horizontal, PopopxMetrics.gutter)
                .padding(.bottom, PopopxMetrics.spaceL)
        } footer: {
            VStack(spacing: PopopxMetrics.spaceXS) {
                if let failure = tracker.failure, failure.retryable, let onRetry {
                    PopopxButton(ComputePointOperationCopy.retry, systemImage: "arrow.clockwise", role: .secondary,
                                 flashesSuccess: false) {
                        onRetry()
                    }
                }
                PopopxButton(ComputePointOperationCopy.close, role: .ghost,
                             flashesSuccess: false) {
                    onClose?()
                    dismiss()
                }
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.top, PopopxMetrics.spaceS)
            .padding(.bottom, PopopxMetrics.spaceS)
        }
    }
}
