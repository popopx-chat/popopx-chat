//
//  PopopxComputePointOperationTests.swift
//  POPOPX (iOS)
//
//  Pins the compute-point transaction state machine and the four entry families wired to it:
//  purchase (StoreKit top-up), redeem (code + in-chat gift card), send/share (red packet + credit gift card),
//  and receive/open (red packet unsealing). View wiring uses the same transitions asserted here.
//

import XCTest
@testable import POPOPX
@testable import POPOPXChat

@MainActor
final class PopopxComputePointOperationTests: XCTestCase {

    // MARK: - Tracker lifecycle

    func testTrackerStartsIdleWithNoDerivedValues() {
        let tracker = ComputePointOperationTracker()
        XCTAssertEqual(tracker.state, .idle)
        XCTAssertNil(tracker.activeKind)
        XCTAssertFalse(tracker.isInProgress)
        XCTAssertNil(tracker.stageMessage)
        XCTAssertNil(tracker.receipt)
        XCTAssertNil(tracker.failure)
    }

    func testBeginLocksOutReentryAndKeepsFirstOperation() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertEqual(tracker.state, .inProgress(stageMessage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertEqual(tracker.activeKind, .topUp)
        XCTAssertTrue(tracker.isInProgress)
        XCTAssertEqual(tracker.stageMessage, ComputePointOperationCopy.requestingPurchase)

        // A second tap while the first is still in flight must be refused without touching the state.
        XCTAssertFalse(tracker.begin(.sendRedPacket, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertEqual(tracker.state, .inProgress(stageMessage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertEqual(tracker.activeKind, .topUp)
    }

    func testUpdateStageOnlyWhileInProgress() {
        let tracker = ComputePointOperationTracker()
        XCTAssertFalse(tracker.updateStage(ComputePointOperationCopy.verifyingReceipt))
        XCTAssertEqual(tracker.state, .idle)

        XCTAssertTrue(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertTrue(tracker.updateStage(ComputePointOperationCopy.verifyingReceipt))
        XCTAssertEqual(tracker.stageMessage, ComputePointOperationCopy.verifyingReceipt)
        XCTAssertEqual(tracker.activeKind, .topUp)

        let receipt = ComputePointReceipt(kind: .topUp, delta: 100, balanceAfter: 100, summary: "Added")
        XCTAssertTrue(tracker.succeed(receipt))
        XCTAssertFalse(tracker.updateStage(ComputePointOperationCopy.requestingPurchase))
        XCTAssertEqual(tracker.state, .succeeded(receipt))
    }

    func testSucceedRequiresInProgressAndMatchingKind() {
        let tracker = ComputePointOperationTracker()
        let topUpReceipt = ComputePointReceipt(kind: .topUp, delta: 100, balanceAfter: 100, summary: "Added")
        XCTAssertFalse(tracker.succeed(topUpReceipt))
        XCTAssertEqual(tracker.state, .idle)

        XCTAssertTrue(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        let wrongKind = ComputePointReceipt(kind: .sendRedPacket, delta: -10, balanceAfter: 90, summary: "Sent")
        XCTAssertFalse(tracker.succeed(wrongKind))
        XCTAssertEqual(tracker.state, .inProgress(stageMessage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertEqual(tracker.activeKind, .topUp)

        XCTAssertTrue(tracker.succeed(topUpReceipt))
        XCTAssertEqual(tracker.state, .succeeded(topUpReceipt))
        XCTAssertEqual(tracker.receipt, topUpReceipt)
        XCTAssertNil(tracker.activeKind)
        XCTAssertFalse(tracker.isInProgress)

        // A duplicate completion cannot overwrite the receipt.
        let second = ComputePointReceipt(kind: .topUp, delta: 500, balanceAfter: 600, summary: "Again")
        XCTAssertFalse(tracker.succeed(second))
        XCTAssertEqual(tracker.receipt, topUpReceipt)
    }

    func testFailRequiresInProgressAndMatchingKind() {
        let tracker = ComputePointOperationTracker()
        let failure = ComputePointFailure(kind: .topUp, error: .purchaseCancelled)
        XCTAssertFalse(tracker.fail(failure))
        XCTAssertEqual(tracker.state, .idle)

        XCTAssertTrue(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        let wrongKind = ComputePointFailure(kind: .redeemCode, error: .codeMalformed)
        XCTAssertFalse(tracker.fail(wrongKind))
        XCTAssertEqual(tracker.state, .inProgress(stageMessage: ComputePointOperationCopy.requestingPurchase))

        XCTAssertTrue(tracker.fail(failure))
        XCTAssertEqual(tracker.state, .failed(failure))
        XCTAssertEqual(tracker.failure, failure)
        XCTAssertNil(tracker.activeKind)
        XCTAssertFalse(tracker.isInProgress)

        XCTAssertFalse(tracker.fail(failure))
        XCTAssertEqual(tracker.failure, failure)
    }

    func testRetryAfterFailureAndResetFromEveryPhase() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertTrue(tracker.fail(ComputePointFailure(kind: .topUp, error: .connectionUnavailable)))

        // Retry starts a fresh attempt from the failed state; the old failure is replaced by progress.
        XCTAssertTrue(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertEqual(tracker.stageMessage, ComputePointOperationCopy.requestingPurchase)
        XCTAssertNil(tracker.failure)

        tracker.reset()
        XCTAssertEqual(tracker.state, .idle)
        XCTAssertNil(tracker.activeKind)

        XCTAssertTrue(tracker.begin(.sendRedPacket, stage: ComputePointOperationCopy.signingAndSending))
        tracker.reset()
        XCTAssertFalse(tracker.isInProgress)
        // Reset must release the lock so the next tap can start.
        XCTAssertTrue(tracker.begin(.openRedPacket, stage: ComputePointOperationCopy.unsealingRedPacket))
    }

    func testBeginAllowedAfterSucceededState() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.redeemGiftCard, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertTrue(tracker.succeed(ComputePointReceipt(kind: .redeemGiftCard, delta: 100, balanceAfter: 100, summary: "Redeemed")))
        XCTAssertTrue(tracker.begin(.redeemGiftCard, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertTrue(tracker.isInProgress)
        XCTAssertNil(tracker.receipt)
    }

    // MARK: - Receipt integrity

    func testReceiptFormattedDeltaUsesLedgerMinusSign() {
        let credit = ComputePointReceipt(kind: .topUp, delta: 120, balanceAfter: 220, summary: "Added")
        XCTAssertEqual(credit.formattedDelta, "+120")
        XCTAssertFalse(credit.isDebit)

        let debit = ComputePointReceipt(kind: .sendRedPacket, delta: -80, balanceAfter: 140, summary: "Sent")
        XCTAssertEqual(debit.formattedDelta, "−80")
        XCTAssertEqual(debit.formattedDelta.unicodeScalars.first, "\u{2212}")
        XCTAssertTrue(debit.isDebit)

        let zero = ComputePointReceipt(kind: .sendCreditGiftCard, delta: 0, balanceAfter: 140, summary: "Sent")
        XCTAssertEqual(zero.formattedDelta, "0")
        XCTAssertFalse(zero.isDebit)
    }

    func testReceiptDefaultsAndExplicitFields() {
        let before = Int64(Date().timeIntervalSince1970 * 1_000)
        let defaulted = ComputePointReceipt(kind: .topUp, delta: 100, balanceAfter: 160, summary: "Added")
        let after = Int64(Date().timeIntervalSince1970 * 1_000)
        XCTAssertGreaterThanOrEqual(defaulted.occurredAtMs, before)
        XCTAssertLessThanOrEqual(defaulted.occurredAtMs, after)
        XCTAssertNil(defaulted.detail)
        XCTAssertNil(defaulted.counterparty)

        let explicitId = UUID()
        let explicit = ComputePointReceipt(
            id: explicitId,
            kind: .openRedPacket,
            delta: 25,
            balanceAfter: 185,
            summary: "25 Compute Credits",
            detail: "Opened",
            counterparty: "Lin",
            occurredAtMs: 1_700_000_000_000
        )
        XCTAssertEqual(explicit.id, explicitId)
        XCTAssertEqual(explicit.kind, .openRedPacket)
        XCTAssertEqual(explicit.delta, 25)
        XCTAssertEqual(explicit.balanceAfter, 185)
        XCTAssertEqual(explicit.summary, "25 Compute Credits")
        XCTAssertEqual(explicit.detail, "Opened")
        XCTAssertEqual(explicit.counterparty, "Lin")
        XCTAssertEqual(explicit.occurredAtMs, 1_700_000_000_000)

        let first = ComputePointReceipt(kind: .topUp, delta: 1, balanceAfter: 1, summary: "a")
        let second = ComputePointReceipt(kind: .topUp, delta: 1, balanceAfter: 1, summary: "a")
        XCTAssertNotEqual(first.id, second.id)
    }

    // MARK: - Failure mapping

    func testFailureReasonRetryabilityTable() {
        let table: [(ComputePointFailureReason, Bool)] = [
            (.insufficientBalance(balance: 10, required: 50), true),
            (.alreadyClaimed, false),
            (.expired, false),
            (.invalidCode, true),
            (.alreadyRedeemed, false),
            (.voucherUnavailable, false),
            (.rejected, false),
            (.unreachable, true),
            (.storeCancelled, true),
            (.storeUnavailable, true),
            (.productUnavailable("sku"), false),
            (.purchaseFailed("why"), true),
            (.verificationFailed, true),
            (.keychainUnavailable, true),
            (.balanceTooHigh(maximum: 10), true),
            (.storePending, false),
            (.paymentNotCredited, false),
            (.deliveryNotConfirmed, true),
            (.unknown, true),
        ]
        for (reason, expected) in table {
            XCTAssertEqual(reason.isRetryable, expected, "\(reason)")
            let failure = ComputePointFailure(kind: .topUp, reason: reason, message: "Message")
            XCTAssertEqual(failure.retryable, expected, "\(reason)")
            XCTAssertEqual(failure.reason, reason)
            XCTAssertNil(failure.detail)
        }
    }

    func testFailureRetryableOverrideWinsOverReasonDefault() {
        let forcedRetry = ComputePointFailure(kind: .openRedPacket, reason: .alreadyClaimed, message: "Claimed", retryable: true)
        XCTAssertTrue(forcedRetry.retryable)

        let forcedTerminal = ComputePointFailure(kind: .topUp, reason: .unreachable, message: "Offline", retryable: false)
        XCTAssertFalse(forcedTerminal.retryable)
    }

    func testFailureMappingFromEveryCreditsError() {
        let kind = ComputePointOperationKind.topUp

        let storeUnavailable = ComputePointFailure(kind: kind, error: .storeUnavailable)
        XCTAssertEqual(storeUnavailable.reason, .storeUnavailable)
        XCTAssertEqual(storeUnavailable.message, PopopxCommerceCopy.errorStoreUnavailable)
        XCTAssertTrue(storeUnavailable.retryable)

        let notFound = ComputePointFailure(kind: kind, error: .productNotFound("popopx.credits.100"))
        XCTAssertEqual(notFound.reason, .productUnavailable("popopx.credits.100"))
        XCTAssertEqual(notFound.message, String(format: PopopxCommerceCopy.errorProductUnavailableFormat, "popopx.credits.100"))
        XCTAssertTrue(notFound.message.contains("popopx.credits.100"))
        XCTAssertFalse(notFound.retryable)

        let purchaseFailed = ComputePointFailure(kind: kind, error: .purchaseFailed("declined"))
        XCTAssertEqual(purchaseFailed.reason, .purchaseFailed("declined"))
        XCTAssertEqual(purchaseFailed.message, String(format: PopopxCommerceCopy.errorPurchaseFailedFormat, "declined"))
        XCTAssertTrue(purchaseFailed.retryable)

        let cancelled = ComputePointFailure(kind: kind, error: .purchaseCancelled)
        XCTAssertEqual(cancelled.reason, .storeCancelled)
        XCTAssertEqual(cancelled.message, PopopxCommerceCopy.errorPurchaseCancelled)
        XCTAssertTrue(cancelled.retryable)

        let verification = ComputePointFailure(kind: kind, error: .verificationFailed)
        XCTAssertEqual(verification.reason, .verificationFailed)
        XCTAssertEqual(verification.message, PopopxCommerceCopy.errorVerificationFailed)
        XCTAssertTrue(verification.retryable)

        let keychain = ComputePointFailure(kind: kind, error: .keychainUnavailable)
        XCTAssertEqual(keychain.reason, .keychainUnavailable)
        XCTAssertEqual(keychain.message, PopopxCommerceCopy.errorKeychainUnavailable)
        XCTAssertTrue(keychain.retryable)

        // The format placeholders are (required, balance) — required must be printed first.
        let shortfall = ComputePointFailure(kind: kind, error: .insufficientCredits(balance: 40, required: 600))
        XCTAssertEqual(shortfall.reason, .insufficientBalance(balance: 40, required: 600))
        XCTAssertEqual(shortfall.message, String(format: PopopxCommerceCopy.errorInsufficientCreditsFormat, 600, 40))
        XCTAssertNotEqual(shortfall.message, String(format: PopopxCommerceCopy.errorInsufficientCreditsFormat, 40, 600))
        XCTAssertTrue(shortfall.retryable)

        let badgeVoucher = ComputePointFailure(kind: kind, error: .voucherUnavailable)
        XCTAssertEqual(badgeVoucher.reason, .voucherUnavailable)
        XCTAssertEqual(badgeVoucher.message, PopopxCommerceCopy.errorVoucherUnavailable)
        XCTAssertFalse(badgeVoucher.retryable)

        let creditVoucher = ComputePointFailure(kind: kind, error: .creditVoucherUnavailable)
        XCTAssertEqual(creditVoucher.reason, .voucherUnavailable)
        XCTAssertEqual(creditVoucher.message, PopopxCommerceCopy.errorCreditVoucherUnavailable)
        XCTAssertNotEqual(creditVoucher.message, badgeVoucher.message)
        XCTAssertFalse(creditVoucher.retryable)

        let alreadyRedeemed = ComputePointFailure(kind: kind, error: .voucherAlreadyRedeemed)
        XCTAssertEqual(alreadyRedeemed.reason, .alreadyRedeemed)
        XCTAssertEqual(alreadyRedeemed.message, PopopxCommerceCopy.errorVoucherAlreadyRedeemed)
        XCTAssertFalse(alreadyRedeemed.retryable)

        let malformed = ComputePointFailure(kind: kind, error: .codeMalformed)
        XCTAssertEqual(malformed.reason, .invalidCode)
        XCTAssertEqual(malformed.message, PopopxCommerceCopy.errorCodeMalformed)
        XCTAssertTrue(malformed.retryable)

        let offline = ComputePointFailure(kind: kind, error: .connectionUnavailable)
        XCTAssertEqual(offline.reason, .unreachable)
        XCTAssertEqual(offline.message, PopopxCommerceCopy.errorConnectionUnavailable)
        XCTAssertTrue(offline.retryable)

        let rejected = ComputePointFailure(kind: kind, error: .signalRejected)
        XCTAssertEqual(rejected.reason, .rejected)
        XCTAssertEqual(rejected.message, PopopxCommerceCopy.errorSignalRejected)
        XCTAssertFalse(rejected.retryable)

        let expired = ComputePointFailure(kind: kind, error: .expiryInPast)
        XCTAssertEqual(expired.reason, .expired)
        XCTAssertEqual(expired.message, PopopxCommerceCopy.errorExpiryInPast)
        XCTAssertFalse(expired.retryable)

        let ceiling = ComputePointFailure(kind: kind, error: .creditBalanceTooHigh(maximum: 100_000))
        XCTAssertEqual(ceiling.reason, .balanceTooHigh(maximum: 100_000))
        XCTAssertEqual(ceiling.message, String(format: PopopxCommerceCopy.errorCreditBalanceTooHighFormat, 100_000))
        XCTAssertTrue(ceiling.message.contains("100000"))
        XCTAssertTrue(ceiling.retryable)
    }

    func testFailureMappingUsesOverrides() {
        let failure = ComputePointFailure(
            kind: .redeemCode,
            error: .voucherAlreadyRedeemed,
            messageOverride: "This voucher has already been redeemed on this device.",
            detail: "No credits moved.",
            retryableOverride: true
        )
        XCTAssertEqual(failure.kind, .redeemCode)
        XCTAssertEqual(failure.reason, .alreadyRedeemed)
        XCTAssertEqual(failure.message, "This voucher has already been redeemed on this device.")
        XCTAssertEqual(failure.detail, "No credits moved.")
        XCTAssertTrue(failure.retryable)
    }

    // MARK: - Category 1: purchase (StoreKit top-up)

    func testPurchaseEntryBindingLocksAndProducesCreditReceipt() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertFalse(tracker.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertEqual(tracker.activeKind, .topUp)
        XCTAssertEqual(ComputePointOperationKind.topUp.title, PopopxCommerceCopy.creditsTopUpTitle)

        XCTAssertTrue(tracker.updateStage(ComputePointOperationCopy.verifyingReceipt))
        XCTAssertEqual(tracker.stageMessage, ComputePointOperationCopy.verifyingReceipt)
        XCTAssertEqual(tracker.activeKind, .topUp)

        let receipt = ComputePointReceipt(
            kind: .topUp,
            delta: 300,
            balanceAfter: 500,
            summary: String(format: PopopxCommerceCopy.creditsTopUpGrantedFormat, 300),
            detail: String(format: PopopxCommerceCopy.creditsAmountFormat, 300)
        )
        XCTAssertTrue(tracker.succeed(receipt))
        XCTAssertEqual(tracker.receipt, receipt)
        XCTAssertEqual(tracker.receipt?.formattedDelta, "+300")
        XCTAssertEqual(tracker.receipt?.balanceAfter, 500)
        XCTAssertFalse(tracker.isInProgress)
        XCTAssertFalse(tracker.receipt?.isDebit ?? true)
    }

    func testPurchaseEntryBindingMapsCancelPendingAndUncreditedFailures() {
        let cancelled = ComputePointOperationTracker()
        XCTAssertTrue(cancelled.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertTrue(cancelled.fail(ComputePointFailure(kind: .topUp, reason: .storeCancelled, message: PopopxCommerceCopy.errorPurchaseCancelled)))
        XCTAssertEqual(cancelled.failure?.reason, .storeCancelled)
        XCTAssertEqual(cancelled.failure?.message, PopopxCommerceCopy.errorPurchaseCancelled)
        XCTAssertEqual(cancelled.failure?.retryable, true)
        XCTAssertFalse(cancelled.isInProgress)

        let pending = ComputePointOperationTracker()
        XCTAssertTrue(pending.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertTrue(pending.fail(ComputePointFailure(kind: .topUp, reason: .storePending, message: PopopxCommerceCopy.creditsTopUpPending)))
        XCTAssertEqual(pending.failure?.reason, .storePending)
        XCTAssertEqual(pending.failure?.message, PopopxCommerceCopy.creditsTopUpPending)
        XCTAssertEqual(pending.failure?.retryable, false)

        let uncredited = ComputePointOperationTracker()
        XCTAssertTrue(uncredited.begin(.topUp, stage: ComputePointOperationCopy.requestingPurchase))
        XCTAssertTrue(uncredited.updateStage(ComputePointOperationCopy.verifyingReceipt))
        XCTAssertTrue(uncredited.fail(ComputePointFailure(kind: .topUp, reason: .paymentNotCredited, message: PopopxCommerceCopy.creditsTopUpNotCredited)))
        XCTAssertEqual(uncredited.failure?.reason, .paymentNotCredited)
        XCTAssertEqual(uncredited.failure?.message, PopopxCommerceCopy.creditsTopUpNotCredited)
        XCTAssertEqual(uncredited.failure?.retryable, false)
    }

    // MARK: - Category 2: redeem (code + in-chat gift card)

    func testRedeemCodeEntryBindingWaitsForPeerThenReceipts() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.redeemCode, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertFalse(tracker.begin(.redeemCode, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertEqual(tracker.activeKind, .redeemCode)

        XCTAssertTrue(tracker.updateStage(ComputePointOperationCopy.signingAndSending))
        XCTAssertTrue(tracker.updateStage(ComputePointOperationCopy.waitingForOtherSide))
        XCTAssertEqual(tracker.stageMessage, ComputePointOperationCopy.waitingForOtherSide)

        let receipt = ComputePointReceipt(
            kind: .redeemCode,
            delta: 500,
            balanceAfter: 800,
            summary: String(format: PopopxCommerceCopy.creditsAmountFormat, 500)
        )
        XCTAssertTrue(tracker.succeed(receipt))
        XCTAssertEqual(tracker.receipt, receipt)
        XCTAssertEqual(tracker.receipt?.formattedDelta, "+500")
        XCTAssertEqual(tracker.receipt?.balanceAfter, 800)
    }

    func testRedeemEntryBindingMapsAlreadyRedeemedAndMalformedCodes() {
        let redeemed = ComputePointOperationTracker()
        XCTAssertTrue(redeemed.begin(.redeemCode, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertTrue(redeemed.fail(ComputePointFailure(kind: .redeemCode, error: .voucherAlreadyRedeemed)))
        XCTAssertEqual(redeemed.failure?.reason, .alreadyRedeemed)
        XCTAssertEqual(redeemed.failure?.message, PopopxCommerceCopy.errorVoucherAlreadyRedeemed)
        XCTAssertEqual(redeemed.failure?.retryable, false)

        let malformed = ComputePointOperationTracker()
        XCTAssertTrue(malformed.begin(.redeemCode, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertTrue(malformed.fail(ComputePointFailure(kind: .redeemCode, error: .codeMalformed)))
        XCTAssertEqual(malformed.failure?.reason, .invalidCode)
        XCTAssertEqual(malformed.failure?.retryable, true)
    }

    func testRedeemGiftCardEntryBindingReceiptsAmountAndCounterparty() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.redeemGiftCard, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertFalse(tracker.begin(.redeemGiftCard, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertEqual(tracker.activeKind, .redeemGiftCard)
        XCTAssertEqual(
            ComputePointOperationKind.redeemGiftCard.title,
            NSLocalizedString("Redeem a Compute Credits gift card", comment: "")
        )

        let receipt = ComputePointReceipt(
            kind: .redeemGiftCard,
            delta: 100,
            balanceAfter: 250,
            summary: String(format: PopopxCommerceCopy.creditsAmountFormat, 100),
            detail: String(format: PopopxCommerceCopy.creditsGiftReceivedFormat, 100),
            counterparty: "Lin"
        )
        XCTAssertTrue(tracker.succeed(receipt))
        XCTAssertEqual(tracker.receipt, receipt)
        XCTAssertEqual(tracker.receipt?.formattedDelta, "+100")
        XCTAssertEqual(tracker.receipt?.balanceAfter, 250)
        XCTAssertEqual(tracker.receipt?.counterparty, "Lin")
        XCTAssertEqual(tracker.receipt?.detail, String(format: PopopxCommerceCopy.creditsGiftReceivedFormat, 100))

        let rejected = ComputePointOperationTracker()
        XCTAssertTrue(rejected.begin(.redeemGiftCard, stage: ComputePointOperationCopy.verifyingVoucher))
        XCTAssertTrue(rejected.fail(ComputePointFailure(kind: .redeemGiftCard, error: .creditVoucherUnavailable)))
        XCTAssertEqual(rejected.failure?.reason, .voucherUnavailable)
        XCTAssertEqual(rejected.failure?.message, PopopxCommerceCopy.errorCreditVoucherUnavailable)
        XCTAssertEqual(rejected.failure?.retryable, false)
    }

    // MARK: - Category 3: send / share

    func testSendRedPacketEntryBindingDebitsAndConfirmsBalance() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.sendRedPacket, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertFalse(tracker.begin(.sendRedPacket, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertEqual(tracker.activeKind, .sendRedPacket)
        XCTAssertEqual(ComputePointOperationKind.sendRedPacket.title, PopopxCommerceCopy.redPacketTitle)

        let receipt = ComputePointReceipt(
            kind: .sendRedPacket,
            delta: -50,
            balanceAfter: 150,
            summary: "Sent 50 credits · 1 parts",
            detail: "Claimed 0 of 1 parts.",
            counterparty: "Lin"
        )
        XCTAssertTrue(tracker.succeed(receipt))
        XCTAssertEqual(tracker.receipt, receipt)
        XCTAssertEqual(tracker.receipt?.formattedDelta, "−50")
        XCTAssertEqual(tracker.receipt?.isDebit, true)
        XCTAssertEqual(tracker.receipt?.balanceAfter, 150)
        XCTAssertEqual(tracker.receipt?.counterparty, "Lin")
    }

    func testSendRedPacketEntryBindingReportsUndeliveredAndInsufficientBalance() {
        let undelivered = ComputePointOperationTracker()
        XCTAssertTrue(undelivered.begin(.sendRedPacket, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertTrue(undelivered.fail(ComputePointFailure(
            kind: .sendRedPacket,
            reason: .deliveryNotConfirmed,
            message: "This packet was not delivered",
            detail: "The credits were taken for this packet and no second one was opened.",
            retryable: true
        )))
        XCTAssertEqual(undelivered.failure?.reason, .deliveryNotConfirmed)
        XCTAssertEqual(undelivered.failure?.message, "This packet was not delivered")
        XCTAssertEqual(undelivered.failure?.retryable, true)

        let short = ComputePointOperationTracker()
        XCTAssertTrue(short.begin(.sendRedPacket, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertTrue(short.fail(ComputePointFailure(
            kind: .sendRedPacket,
            error: .insufficientCredits(balance: 20, required: 50),
            messageOverride: "You are short 30 credits. Top up first, then come back to this screen."
        )))
        XCTAssertEqual(short.failure?.reason, .insufficientBalance(balance: 20, required: 50))
        XCTAssertEqual(short.failure?.message, "You are short 30 credits. Top up first, then come back to this screen.")
        XCTAssertEqual(short.failure?.retryable, true)
    }

    func testSendCreditGiftCardEntryBindingKeepsBalanceAndMapsDeliveryFailure() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.sendCreditGiftCard, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertFalse(tracker.begin(.sendCreditGiftCard, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertEqual(tracker.activeKind, .sendCreditGiftCard)
        XCTAssertEqual(
            ComputePointOperationKind.sendCreditGiftCard.title,
            NSLocalizedString("Send a Compute Credits gift card", comment: "")
        )

        let receipt = ComputePointReceipt(
            kind: .sendCreditGiftCard,
            delta: 0,
            balanceAfter: 420,
            summary: PopopxCommerceCopy.creditsGiftCardTitle(100),
            detail: ComputePointOperationCopy.sentInThisChat
        )
        XCTAssertTrue(tracker.succeed(receipt))
        XCTAssertEqual(tracker.receipt, receipt)
        XCTAssertEqual(tracker.receipt?.delta, 0)
        XCTAssertEqual(tracker.receipt?.formattedDelta, "0")
        XCTAssertFalse(tracker.receipt?.isDebit ?? true)
        XCTAssertEqual(tracker.receipt?.balanceAfter, 420)

        let failed = ComputePointOperationTracker()
        XCTAssertTrue(failed.begin(.sendCreditGiftCard, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertTrue(failed.fail(ComputePointFailure(
            kind: .sendCreditGiftCard,
            reason: .deliveryNotConfirmed,
            message: "The message was not sent: this chat connection is not available right now.",
            retryable: true
        )))
        XCTAssertEqual(failed.failure?.reason, .deliveryNotConfirmed)
        XCTAssertEqual(failed.failure?.retryable, true)

        let signingFailed = ComputePointOperationTracker()
        XCTAssertTrue(signingFailed.begin(.sendCreditGiftCard, stage: ComputePointOperationCopy.signingAndSending))
        XCTAssertTrue(signingFailed.fail(ComputePointFailure(
            kind: .sendCreditGiftCard,
            error: .verificationFailed,
            messageOverride: "The signature for this voucher was not created: this device's signing key is unavailable."
        )))
        XCTAssertEqual(signingFailed.failure?.reason, .verificationFailed)
        XCTAssertEqual(signingFailed.failure?.retryable, true)
    }

    // MARK: - Category 4: receive / open

    func testReceiveRedPacketEntryBindingUnsealsWithReceipt() {
        let tracker = ComputePointOperationTracker()
        XCTAssertTrue(tracker.begin(.openRedPacket, stage: ComputePointOperationCopy.unsealingRedPacket))
        XCTAssertFalse(tracker.begin(.openRedPacket, stage: ComputePointOperationCopy.unsealingRedPacket))
        XCTAssertEqual(tracker.activeKind, .openRedPacket)
        XCTAssertEqual(
            ComputePointOperationKind.openRedPacket.title,
            NSLocalizedString("Open a Compute Credits red packet", comment: "")
        )

        let receipt = ComputePointReceipt(
            kind: .openRedPacket,
            delta: 25,
            balanceAfter: 125,
            summary: String(format: PopopxCommerceCopy.creditsAmountFormat, 25),
            detail: "Opened · 25 credits credited",
            counterparty: "Weekend Ride"
        )
        XCTAssertTrue(tracker.succeed(receipt))
        XCTAssertEqual(tracker.receipt, receipt)
        XCTAssertEqual(tracker.receipt?.formattedDelta, "+25")
        XCTAssertEqual(tracker.receipt?.balanceAfter, 125)
        XCTAssertEqual(tracker.receipt?.counterparty, "Weekend Ride")
        XCTAssertEqual(tracker.receipt?.detail, "Opened · 25 credits credited")
    }

    func testReceiveRedPacketEntryBindingExplicitAlreadyClaimedAndExpiredStates() {
        let claimed = ComputePointOperationTracker()
        XCTAssertTrue(claimed.begin(.openRedPacket, stage: ComputePointOperationCopy.unsealingRedPacket))
        XCTAssertTrue(claimed.fail(ComputePointFailure(
            kind: .openRedPacket,
            reason: .alreadyClaimed,
            message: ComputePointOperationCopy.redPacketAlreadyClaimed
        )))
        XCTAssertEqual(claimed.failure?.reason, .alreadyClaimed)
        XCTAssertEqual(claimed.failure?.message, ComputePointOperationCopy.redPacketAlreadyClaimed)
        XCTAssertEqual(claimed.failure?.retryable, false)
        XCTAssertFalse(claimed.isInProgress)

        let expired = ComputePointOperationTracker()
        XCTAssertTrue(expired.begin(.openRedPacket, stage: ComputePointOperationCopy.unsealingRedPacket))
        XCTAssertTrue(expired.fail(ComputePointFailure(
            kind: .openRedPacket,
            reason: .expired,
            message: ComputePointOperationCopy.redPacketExpired
        )))
        XCTAssertEqual(expired.failure?.reason, .expired)
        XCTAssertEqual(expired.failure?.message, ComputePointOperationCopy.redPacketExpired)
        XCTAssertEqual(expired.failure?.retryable, false)
        XCTAssertFalse(expired.isInProgress)

        // The router's expiry error maps to the same terminal reason before the view swaps in its red-packet sentence.
        let mappedExpiry = ComputePointFailure(kind: .openRedPacket, error: .expiryInPast)
        XCTAssertEqual(mappedExpiry.reason, .expired)
        XCTAssertFalse(mappedExpiry.retryable)
    }

    // MARK: - Copy hygiene

    func testEveryOperationKindHasDistinctNonEmptyTitleAndSymbol() {
        let kinds = ComputePointOperationKind.allCases
        XCTAssertEqual(kinds.count, 12)
        XCTAssertEqual(Set(kinds.map(\.title)).count, kinds.count)
        for kind in kinds {
            XCTAssertFalse(kind.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, "\(kind)")
            XCTAssertFalse(kind.symbol.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, "\(kind)")
        }
    }

    func testComputePointProgressCopyIsLocalizedAndLeakFree() {
        let strings: [String] = [
            ComputePointOperationCopy.requestingPurchase,
            ComputePointOperationCopy.verifyingReceipt,
            ComputePointOperationCopy.verifyingVoucher,
            ComputePointOperationCopy.signingAndSending,
            ComputePointOperationCopy.waitingForOtherSide,
            ComputePointOperationCopy.unsealingRedPacket,
            ComputePointOperationCopy.creatingGiftCards,
            ComputePointOperationCopy.lightingUpBadge,
            ComputePointOperationCopy.unlocking,
            ComputePointOperationCopy.generatingRedemptionCode,
            ComputePointOperationCopy.redPacketAlreadyClaimed,
            ComputePointOperationCopy.redPacketExpired,
            ComputePointOperationCopy.retry,
            ComputePointOperationCopy.close,
        ]
        let forbidden = [".invalid", "://", ".onion", "popopx."]
        for string in strings {
            XCTAssertFalse(string.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            let lowered = string.lowercased()
            for token in forbidden {
                XCTAssertFalse(lowered.contains(token), "\(string) leaked \(token)")
            }
        }
        XCTAssertTrue(String(format: ComputePointOperationCopy.giftVouchersCreatedFormat, 3).contains("3"))
        XCTAssertFalse(ComputePointOperationCopy.sentInThisChat.isEmpty)
    }

    // MARK: - Button flash opt-out

    func testPopopxButtonFlashesSuccessFalseNeverFlashesGreenCheck() {
        var gate = PopopxButtonFlashGate()

        // An idle render or a busy edge never flashes; only the completion edge can.
        XCTAssertFalse(gate.busyChanged(false, flashesSuccess: false))
        XCTAssertFalse(gate.busyChanged(true, flashesSuccess: false))
        XCTAssertTrue(gate.busyWasSeen)
        XCTAssertFalse(gate.busyChanged(false, flashesSuccess: false))
        XCTAssertFalse(gate.busyWasSeen)

        // Subsequent actions stay suppressed too — the flag is a contract, not a one-shot.
        XCTAssertFalse(gate.busyChanged(true, flashesSuccess: false))
        XCTAssertFalse(gate.busyChanged(false, flashesSuccess: false))
        XCTAssertFalse(gate.busyChanged(false, flashesSuccess: false))
    }

    func testPopopxButtonFlashGateDefaultsToFlashingOnBusyToIdle() {
        var gate = PopopxButtonFlashGate()

        // idle -> idle must stay quiet even when flashing is allowed.
        XCTAssertFalse(gate.busyChanged(false, flashesSuccess: true))
        // idle -> busy arms the gate without flashing.
        XCTAssertFalse(gate.busyChanged(true, flashesSuccess: true))
        XCTAssertTrue(gate.busyWasSeen)
        // busy -> idle is the one moment the green check is earned.
        XCTAssertTrue(gate.busyChanged(false, flashesSuccess: true))
        XCTAssertFalse(gate.busyWasSeen)
        // A redundant idle observation cannot replay the flash.
        XCTAssertFalse(gate.busyChanged(false, flashesSuccess: true))
    }
}
