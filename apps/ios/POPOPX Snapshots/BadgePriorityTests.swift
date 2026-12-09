import XCTest
@testable import POPOPX

/// Pins down the display-priority rule "a valid subscription always outranks the pioneer trial".
///
/// The reported regression: while the 72-hour trial was running, a completed purchase (monthly/annual) left the capsule,
/// the Me-page badge and the benefits panel counting down **trial** hours. Two defects produced it — the display derived
/// solely from the persisted record's `source`, and a trial claim already past its eligibility check (obtaining the
/// DeviceCheck token can take ~2s) could land **after** the purchase and overwrite `source` back to `.pioneerTrial`,
/// while `max()` kept the subscription's later expiry.
///
/// These tests drive the real `PopopxBadgeManager`: `apply(storeReceipt:)` is exactly the entry the paywall settlement
/// and `Transaction.updates` use.
final class PopopxBadgePriorityTests: XCTestCase {

    /// Every test stages from a clean slate: wipe the badge slots and the in-memory mirror, so a rerun on a reused
    /// simulator sees the same initial state as the first run.
    @MainActor
    private func stageFreshDevice() {
        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        _ = PopopxCommerceKeychain.remove(.trialGuard)
        PopopxBadgeManager.shared.resetForBadgeTests()
        XCTAssertNil(PopopxBadgeManager.shared.record)
        XCTAssertEqual(PopopxBadgeManager.shared.phase, .dormant)
    }

    private func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1_000) }

    private func monthlyReceipt(transactionId: UInt64, purchasedAt: Date, expiry: Date, jws: String) -> PopopxStoreReceipt {
        PopopxStoreReceipt(
            transactionId: transactionId,
            originalTransactionId: transactionId,
            productId: PopopxNodeBadgeSku.subscriptionMonthly.productId,
            jwsRepresentation: jws,
            purchasedAtMs: ms(purchasedAt),
            expiresAtMs: ms(expiry),
            isRevoked: false
        )
    }

    // MARK: The pure priority rule

    /// `Date` keeps sub-millisecond fractions while the record stores `Int64` milliseconds; start from a
    /// millisecond-aligned instant so the expected phases compare equal without an accuracy argument.
    private func msAlignedNow() -> Date {
        Date(timeIntervalSince1970: Double(ms(Date())) / 1_000)
    }

    func testValidSubscriptionOutranksTrialRecord() {
        let now = msAlignedNow()
        let trialExpiry = now.addingTimeInterval(62 * 3_600)
        let trialRecord = PopopxBadgeRecord(
            period: .monthly,
            source: .pioneerTrial,
            issuedAtMs: ms(now),
            expiresAtMs: ms(trialExpiry),
            rotationIndex: 0,
            receiptDigest: nil,
            trialGuard: "unit-test"
        )
        let subscriptionExpiry = now.addingTimeInterval(30 * 86_400)

        XCTAssertEqual(
            PopopxBadgePhase.phase(for: trialRecord, subscriptionExpiresAt: subscriptionExpiry, now: now),
            .active(source: .appleSubscription, expiresAt: subscriptionExpiry)
        )
        // A lapsed subscription extends nothing: the trial stays visible on its own merits.
        XCTAssertEqual(
            PopopxBadgePhase.phase(for: trialRecord, subscriptionExpiresAt: now.addingTimeInterval(-1), now: now),
            .trial(expiresAt: trialExpiry)
        )
        // No record at all but a subscription Apple vouches for: still active — a failed record write must not hide paid time.
        XCTAssertEqual(
            PopopxBadgePhase.phase(for: nil, subscriptionExpiresAt: subscriptionExpiry, now: now),
            .active(source: .appleSubscription, expiresAt: subscriptionExpiry)
        )
        // Neither record nor subscription: dormant.
        XCTAssertEqual(
            PopopxBadgePhase.phase(for: nil, subscriptionExpiresAt: nil, now: now),
            .dormant
        )
    }

    func testSubscriptionPriorityPreservesStackedTime() {
        let now = msAlignedNow()
        let stackedExpiry = now.addingTimeInterval(100 * 86_400)
        let stackedRecord = PopopxBadgeRecord(
            period: .annual,
            source: .creditsExchange,
            issuedAtMs: ms(now),
            expiresAtMs: ms(stackedExpiry),
            rotationIndex: 0,
            receiptDigest: nil,
            trialGuard: nil
        )
        let subscriptionExpiry = now.addingTimeInterval(30 * 86_400)
        // The later expiry wins: switching the source to the subscription never shortens bought time.
        XCTAssertEqual(
            PopopxBadgePhase.phase(for: stackedRecord, subscriptionExpiresAt: subscriptionExpiry, now: now),
            .active(source: .appleSubscription, expiresAt: stackedExpiry)
        )
    }

    // MARK: The reported scenario

    @MainActor
    func testPurchaseOnTrialDayOneSwitchesToSubscriptionDaysImmediately() async throws {
        stageFreshDevice()
        let badge = PopopxBadgeManager.shared

        // Trial claimed 10 hours ago: day 1 of the 72-hour window, ~62 hours left.
        let claimAt = Date().addingTimeInterval(-10 * 3_600)
        let trial = await badge.issuePioneerTrialIfNeeded(now: claimAt)
        XCTAssertNotNil(trial)
        guard case let .trial(trialExpiry) = badge.phase else {
            return XCTFail("expected the staged state to be the 72h trial, got \(badge.phase)")
        }
        XCTAssertEqual(trialExpiry.timeIntervalSince(claimAt), 72 * 3_600, accuracy: 1)
        XCTAssertGreaterThan(badge.phase.remainingSeconds, 61 * 3_600)
        XCTAssertLessThan(badge.phase.remainingSeconds, 63 * 3_600)

        // The user pays for a monthly subscription on day 1; Apple reports expirationDate = purchase + 30 days.
        let purchasedAt = Date()
        let subscriptionExpiry = purchasedAt.addingTimeInterval(30 * 86_400)
        let receipt = monthlyReceipt(
            transactionId: 9_100_001,
            purchasedAt: purchasedAt,
            expiry: subscriptionExpiry,
            jws: "unit-test.jws.monthly.day-one"
        )
        await badge.apply(storeReceipt: receipt)

        // Immediately, in the same call: the state is the subscription's, not the trial's.
        guard case let .active(source, expiresAt) = badge.phase else {
            return XCTFail("a purchase on trial day 1 must flip the phase to active, got \(badge.phase)")
        }
        XCTAssertEqual(source, .appleSubscription)
        XCTAssertEqual(expiresAt, Date(timeIntervalSince1970: Double(ms(subscriptionExpiry)) / 1_000))
        XCTAssertGreaterThan(badge.phase.remainingSeconds, 29.9 * 86_400)
        // The record was healed along the way, so the provenance rows stop saying "Pioneer trial" too.
        XCTAssertEqual(badge.record?.source, .appleSubscription)
        XCTAssertEqual(badge.record?.expiresAtMs, ms(subscriptionExpiry))

        // A later claim can neither re-issue the trial nor move the display back onto it.
        let second = await badge.issuePioneerTrialIfNeeded(now: Date())
        XCTAssertNil(second)
        if case .trial = badge.phase {
            XCTFail("the display must never fall back to the trial while a subscription is valid")
        }
    }

    @MainActor
    func testLateTrialWriteAfterPurchaseCannotDowngradeDisplay() async throws {
        stageFreshDevice()
        let badge = PopopxBadgeManager.shared
        let now = Date()

        // Subscription already in force, as delivered at purchase time.
        let subscriptionExpiry = now.addingTimeInterval(30 * 86_400)
        let receipt = monthlyReceipt(
            transactionId: 9_100_002,
            purchasedAt: now,
            expiry: subscriptionExpiry,
            jws: "unit-test.jws.monthly.in-flight"
        )
        await badge.apply(storeReceipt: receipt)
        guard case let .active(preSource, _) = badge.phase, preSource == .appleSubscription else {
            return XCTFail("precondition: the subscription must be active, got \(badge.phase)")
        }

        // The trial claim that was already past its eligibility check when the purchase landed now writes:
        // source .pioneerTrial, expiry max-ed with the subscription's.
        try badge.activate(
            period: .monthly,
            source: .pioneerTrial,
            expiresAtMs: ms(now.addingTimeInterval(72 * 3_600)),
            receiptDigest: nil,
            trialGuard: "unit-test-in-flight",
            now: now
        )
        // The phase keeps following StoreKit already, and the next heartbeat repairs the record.
        badge.recompute(now: now)
        guard case let .active(source, expiresAt) = badge.phase else {
            return XCTFail("a late trial write must not move the display back to trial, got \(badge.phase)")
        }
        XCTAssertEqual(source, .appleSubscription)
        XCTAssertEqual(expiresAt, Date(timeIntervalSince1970: Double(ms(subscriptionExpiry)) / 1_000))
        XCTAssertEqual(badge.record?.source, .appleSubscription)
    }

    // MARK: Sandbox short-period display and renewal continuity

    /// The sandbox compresses a monthly plan into five minutes. The lit capsule used to round the
    /// remaining seconds up to whole days, so four minutes left rendered "1 d" while the details
    /// page said "Plan: 30 days". Below one day the capsule must use the countdown's own wording.
    ///
    /// Assertions compare against the copy helpers themselves rather than literals: the device this
    /// suite runs on may be in any locale, and the rule under test is the branch, not the wording.
    func testLitCapsuleReadsPlanDaysOrExactClockBelowOneDay() {
        // A fresh 30-day (or annual) plan keeps stating its nominal days, matching the plan row.
        XCTAssertEqual(PopopxBadgeCapsuleCopy.activeLeft(30 * 86_400 - 1), PopopxBadgeCapsuleCopy.daysClock(30))
        XCTAssertEqual(PopopxBadgeCapsuleCopy.activeLeft(365 * 86_400), PopopxBadgeCapsuleCopy.daysClock(365))
        // The sandbox window itself: the countdown wording, never a day phrase.
        XCTAssertEqual(PopopxBadgeCapsuleCopy.activeLeft(4 * 60), PopopxBadgeCapsuleCopy.clock(4 * 60))
        XCTAssertNotEqual(PopopxBadgeCapsuleCopy.activeLeft(4 * 60), PopopxBadgeCapsuleCopy.daysClock(1))
        // The last 24 hours stay on the countdown across the hour/minute shapes.
        XCTAssertEqual(PopopxBadgeCapsuleCopy.activeLeft(3 * 3_600 + 20 * 60),
                       PopopxBadgeCapsuleCopy.clock(3 * 3_600 + 20 * 60))
        XCTAssertEqual(PopopxBadgeCapsuleCopy.activeLeft(0), PopopxBadgeCapsuleCopy.clock(0))
        // The day boundary itself still rounds up.
        XCTAssertEqual(PopopxBadgeCapsuleCopy.activeLeft(86_400), PopopxBadgeCapsuleCopy.daysClock(1))
    }

    /// At expiry the 30-second heartbeat must not demote an auto-renewing subscription before
    /// `Transaction.updates` delivers the renewal (the reported device flash: capsule and
    /// "Badge lit" headline blinked away, then came back with the renewed time).
    @MainActor
    func testRenewalGraceHoldsDisplayUntilRenewalLands() async throws {
        stageFreshDevice()
        let badge = PopopxBadgeManager.shared

        let purchasedAt = msAlignedNow()
        let firstExpiry = purchasedAt.addingTimeInterval(300) // sandbox: 30 days compressed into 5 minutes
        await badge.apply(storeReceipt: monthlyReceipt(
            transactionId: 9_100_101, purchasedAt: purchasedAt, expiry: firstExpiry,
            jws: "unit-test.jws.renewal.first"))
        guard case let .active(source, _) = badge.phase, source == .appleSubscription else {
            return XCTFail("precondition: the subscription must be lit, got \(badge.phase)")
        }

        // The heartbeat fires just past expiry, before StoreKit delivers the renewal transaction.
        let heartbeat = firstExpiry.addingTimeInterval(10)
        badge.recompute(now: heartbeat)
        // The display holds: still lit, and the record was not deleted.
        XCTAssertEqual(badge.phase.capsuleState, .activeLit)
        XCTAssertEqual(badge.record?.expiresAtMs, ms(firstExpiry))

        // The renewal lands through the same entry `Transaction.updates` uses.
        let renewedExpiry = firstExpiry.addingTimeInterval(300)
        await badge.apply(storeReceipt: monthlyReceipt(
            transactionId: 9_100_102, purchasedAt: firstExpiry, expiry: renewedExpiry,
            jws: "unit-test.jws.renewal.second"))
        guard case let .active(renewedSource, renewedAt) = badge.phase, renewedSource == .appleSubscription else {
            return XCTFail("the renewal must extend the same lit phase, got \(badge.phase)")
        }
        XCTAssertEqual(renewedAt, Date(timeIntervalSince1970: Double(ms(renewedExpiry)) / 1_000))
        XCTAssertEqual(badge.record?.expiresAtMs, ms(renewedExpiry))
    }

    /// The grace is bounded and skips a known cancellation: an unpaid end still falls back to the
    /// free relays as before, it only stops the renewal blink.
    @MainActor
    func testRenewalGraceEndsWithoutRenewalAndSkipsCancelledOnes() async throws {
        stageFreshDevice()
        let badge = PopopxBadgeManager.shared

        let purchasedAt = msAlignedNow()
        let expiry = purchasedAt.addingTimeInterval(300)
        await badge.apply(storeReceipt: monthlyReceipt(
            transactionId: 9_100_201, purchasedAt: purchasedAt, expiry: expiry,
            jws: "unit-test.jws.renewal.end"))

        // Past the grace window with no renewal: demoted, record cleared — the honest fallback.
        badge.recompute(now: expiry.addingTimeInterval(PopopxCommerceLimits.subscriptionRenewalGraceSeconds + 1))
        XCTAssertEqual(badge.phase, .dormant)
        XCTAssertNil(badge.record)

        // Cancelled auto-renewal skips the grace even inside the window: nothing is coming.
        stageFreshDevice()
        await badge.apply(storeReceipt: monthlyReceipt(
            transactionId: 9_100_202, purchasedAt: purchasedAt, expiry: expiry,
            jws: "unit-test.jws.renewal.cancelled"))
        badge.setSubscriptionSnapshotForBadgeTests(PopopxSubscriptionSnapshot(
            period: .monthly, isSubscribed: false, willAutoRenew: false,
            expiresAtMs: ms(expiry), state: .cancelled))
        badge.recompute(now: expiry.addingTimeInterval(10))
        XCTAssertEqual(badge.phase, .dormant)
        XCTAssertNil(badge.record)
    }
}
