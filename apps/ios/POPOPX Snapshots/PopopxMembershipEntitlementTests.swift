import XCTest
@testable import POPOPX

/// Pins the Entitlement-First ruling (2026-12-08): bought time outranks trial expiry.
///
/// The reported defect: after the 72-hour trial ended, a user who had **paid** and still had more than
/// 1000 days left was asked to buy monthly/annual again. The gate only consulted StoreKit subscriptions
/// and the trial anchor, while the one-time-pass / credit-redemption / gift-voucher legs lived solely in
/// `PopopxBadgeManager.record` — so the gate blocked sends and presented the paywall while the badge
/// itself showed the paid time.
///
/// Rule under test: Active/Entitled when `hasActiveSubscription` OR the badge record's expiry is in the
/// future, whatever the trial says; blocked only when all three are absent (no subscription, no remaining
/// badge time, trial expired).
final class PopopxMembershipEntitlementTests: XCTestCase {

    private func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1_000) }

    @MainActor
    private func stageBadgeDevice() {
        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        PopopxBadgeManager.shared.resetForBadgeTests()
        XCTAssertNil(PopopxBadgeManager.shared.record)
        XCTAssertEqual(PopopxBadgeManager.shared.phase, .dormant)
    }

    /// Restore the shared singletons to a neutral, entitled state so later suites are not affected by the
    /// artificially expired anchors staged here.
    @MainActor
    private func restoreSharedState() {
        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        PopopxBadgeManager.shared.resetForBadgeTests()
        PopopxMembershipGate.shared.resetForMembershipTests(
            firstEnabledAt: Date(),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil
        )
    }

    /// Scenario ①: trial day 1 — the trial itself entitles.
    @MainActor
    func testTrialDayOneAllows() async {
        let now = Date()
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-24 * 3_600),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )
        XCTAssertTrue(gate.isTrialActive(now: now))
        XCTAssertTrue(gate.isMember)
        XCTAssertTrue(gate.allows(.sendMessage, now: now))
        XCTAssertTrue(gate.allows(.connect, now: now))
        XCTAssertFalse(gate.paywallPresented)
    }

    /// Scenario ②: trial expired, no purchase, zero remaining days — the only state that may be blocked.
    @MainActor
    func testTrialExpiredWithNothingBlocks() async {
        let now = Date()
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        // No badge record at all.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-4 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )
        XCTAssertFalse(gate.isTrialActive(now: now))
        XCTAssertFalse(gate.hasRemainingBadgeTime(now: now))
        XCTAssertFalse(gate.isMember)
        XCTAssertFalse(gate.allows(.sendMessage, now: now))
        XCTAssertTrue(gate.paywallPresented)

        // A badge record whose expiry has already passed (0 remaining days) is the same state.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-4 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: ms(now) - 1,
            now: now
        )
        XCTAssertFalse(gate.hasRemainingBadgeTime(now: now))
        XCTAssertFalse(gate.allows(.sendMessage, now: now))
        XCTAssertTrue(gate.paywallPresented)
    }

    /// Scenario ③: trial expired + purchased 1200 days — must stay entitled and must not present the
    /// monthly/annual purchase block.
    @MainActor
    func testTrialExpiredWith1200PurchasedDaysStaysEntitled() async {
        let now = Date()
        let expiryMs = ms(now) + 1200 * 86_400_000
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-4 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: expiryMs,
            now: now
        )
        XCTAssertFalse(gate.isTrialActive(now: now))
        XCTAssertTrue(gate.hasRemainingBadgeTime(now: now))
        XCTAssertTrue(gate.isMember)
        XCTAssertTrue(gate.allows(.sendMessage, now: now))
        XCTAssertTrue(gate.allows(.call, now: now))
        // The paywall is the only purchase-block presentation, and it must never be requested here.
        XCTAssertFalse(gate.paywallPresented)
    }

    /// A subscription still entitles after trial expiry with no badge time at all (the StoreKit arm of the
    /// unified predicate).
    @MainActor
    func testSubscriptionEntitlesAfterTrialExpiry() async {
        let now = Date()
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-10 * 86_400),
            hasActiveSubscription: true,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )
        XCTAssertTrue(gate.allowsMembership(now: now))
        XCTAssertTrue(gate.allows(.sendMessage, now: now))
        XCTAssertFalse(gate.paywallPresented)
    }

    /// End to end through the real badge manager: lighting a 1200-day bought record must flip the gate
    /// mirror, the display phase must read `active(.storePass)` at the paid expiry (never the trial
    /// wording), and letting the record lapse must drop the mirror again.
    @MainActor
    func testBadgeActivationFeedsGateAndDisplay() async throws {
        let now = Date()
        let expiryMs = ms(now) + 1200 * 86_400_000
        let expiry = Date(timeIntervalSince1970: Double(expiryMs) / 1_000)
        let gate = PopopxMembershipGate.shared
        let badge = PopopxBadgeManager.shared
        defer { restoreSharedState() }

        stageBadgeDevice()
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-4 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )

        let record = try badge.activate(
            period: .annual,
            source: .storePass,
            expiresAtMs: expiryMs,
            receiptDigest: "unit-test-digest",
            now: now
        )
        XCTAssertEqual(record.expiresAtMs, expiryMs)

        // Display: the paid phase, at the paid expiry — "trial expired" is unreachable from this phase.
        XCTAssertEqual(badge.phase, .active(source: .storePass, expiresAt: expiry))
        // The manager renders from the phase, so the sentence is the paid one (its source is the record's,
        // not the trial) — locale-independent by comparing against the two copy variants themselves.
        let remaining = try XCTUnwrap(badge.remainingDescription)
        XCTAssertEqual(remaining, PopopxBadgeCopy.remaining(expiresAt: expiry, source: .storePass))
        XCTAssertNotEqual(remaining, PopopxBadgeCopy.remaining(expiresAt: expiry, source: .pioneerTrial))

        // Gate: the mirror took the record's expiry even though the trial is long over.
        XCTAssertEqual(gate.badgeEntitlementExpiresAtMs, expiryMs)
        XCTAssertTrue(gate.allows(.sendMessage, now: now))
        XCTAssertFalse(gate.paywallPresented)

        // Lapse it: the record demotes and the mirror is withdrawn in the same pass.
        badge.recompute(now: expiry.addingTimeInterval(1))
        XCTAssertEqual(badge.phase, .dormant)
        XCTAssertNil(gate.badgeEntitlementExpiresAtMs)
        XCTAssertFalse(gate.hasRemainingBadgeTime(now: expiry.addingTimeInterval(1)))
    }
}
