import XCTest
@testable import POPOPX
@testable import POPOPXChat

/// Pins the 2026-12-08 product ruling for the badge paywall (reported defect: a user holding
/// remaining badge days found the monthly/annual auto-renew buttons greyed out).
///
/// The rule now stated once in `PopopxPaywallPurchaseRules` and tested here:
/// - remaining badge days never disable a purchase — stacking is the product's intent;
/// - a tier is disabled only when **its own** period is already subscribed (switching tiers
///   belongs to Apple's management sheet);
/// - an in-flight transaction disables everything until it settles.
final class PopopxPaywallPurchaseRulesTests: XCTestCase {

    private func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1_000) }

    @MainActor
    private func stageFreshDevice() {
        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        PopopxBadgeManager.shared.resetForBadgeTests()
        XCTAssertNil(PopopxBadgeManager.shared.record)
    }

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

    /// The exact reported state: 30 / 1200 remaining days and no Apple subscription must leave
    /// every card on the badge tab purchasable.
    @MainActor
    func testRemainingDaysNeverDisableAutoRenew() async throws {
        let now = Date()
        let badge = PopopxBadgeManager.shared
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }
        stageFreshDevice()

        _ = try badge.activate(period: .monthly, source: .storePass,
                               expiresAtMs: ms(now) + 30 * 86_400_000,
                               receiptDigest: "paywall-rule-30d", now: now)
        XCTAssertTrue(gate.hasRemainingBadgeTime(now: now))
        XCTAssertTrue(PopopxPaywallPurchaseRules.canPurchaseAutoRenewable(
            period: .monthly, activeSubscriptionPeriods: [], isPurchasing: false))
        XCTAssertTrue(PopopxPaywallPurchaseRules.canPurchaseAutoRenewable(
            period: .annual, activeSubscriptionPeriods: [], isPurchasing: false))

        _ = try badge.activate(period: .annual, source: .storePass,
                               expiresAtMs: ms(now) + 1200 * 86_400_000,
                               receiptDigest: "paywall-rule-1200d", now: now)
        XCTAssertTrue(gate.hasRemainingBadgeTime(now: now))
        for section in PopopxPaywallPlan.sections(tab: .badge) {
            XCTAssertFalse(
                PopopxPaywallPurchaseRules.isDisabled(section.kind,
                                                      activeSubscriptionPeriods: [],
                                                      isPurchasing: false),
                "\(section.kind) must stay purchasable with remaining days only"
            )
        }
    }

    func testActiveSamePeriodDisablesOnlyThatTier() {
        XCTAssertFalse(PopopxPaywallPurchaseRules.canPurchaseAutoRenewable(
            period: .monthly, activeSubscriptionPeriods: [.monthly], isPurchasing: false))
        XCTAssertTrue(PopopxPaywallPurchaseRules.canPurchaseAutoRenewable(
            period: .annual, activeSubscriptionPeriods: [.monthly], isPurchasing: false))
        XCTAssertTrue(PopopxPaywallPurchaseRules.canPurchaseAutoRenewable(
            period: .monthly, activeSubscriptionPeriods: [.annual], isPurchasing: false))
        XCTAssertFalse(PopopxPaywallPurchaseRules.canPurchaseAutoRenewable(
            period: .annual, activeSubscriptionPeriods: [.annual], isPurchasing: false))
        XCTAssertFalse(PopopxPaywallPurchaseRules.canPurchaseAutoRenewable(
            period: .monthly, activeSubscriptionPeriods: [.monthly, .annual], isPurchasing: false))
    }

    func testInFlightTransactionDisablesEverything() {
        for tab in [PopopxPaywallTab.badge, .giftCard] {
            for section in PopopxPaywallPlan.sections(tab: tab) {
                XCTAssertTrue(
                    PopopxPaywallPurchaseRules.isDisabled(section.kind,
                                                          activeSubscriptionPeriods: [],
                                                          isPurchasing: true),
                    "\(section.kind) must be disabled while a transaction is in flight"
                )
            }
        }
    }

    func testPassesAndGiftsSurviveAnySubscriptionState() {
        let kinds: [PopopxPaywallSection.Kind] = [
            .oneTimePass(.monthly), .oneTimePass(.annual),
            .giftCard(.monthly), .giftCard(.annual),
        ]
        for kind in kinds {
            XCTAssertFalse(
                PopopxPaywallPurchaseRules.isDisabled(kind,
                                                      activeSubscriptionPeriods: [.monthly, .annual],
                                                      isPurchasing: false),
                "\(kind) is a separate purchase family and must not inherit the subscription block"
            )
        }
    }
}

/// Pins the "按天数购买（一次性时长包）" day packs: they must sit on the badge tab next to the
/// auto-renew tiers, state their day count and price, and settle by **accumulating** days on top
/// of the remaining time instead of resetting it.
final class PopopxPaywallDayPackTests: XCTestCase {

    private func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1_000) }

    @MainActor
    private func stageFreshDevice() {
        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        PopopxBadgeManager.shared.resetForBadgeTests()
        XCTAssertNil(PopopxBadgeManager.shared.record)
    }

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

    func testBadgeTabShowsDayPacksWithDayCountAndPrice() {
        let groups = PopopxPaywallPlan.groups(tab: .badge)
        XCTAssertEqual(groups.map(\.id), ["recurring", "oneTime"])
        let oneTime = groups[1]
        XCTAssertEqual(oneTime.title, PopopxCommerceCopy.paywallOneTimeGroupTitle)
        XCTAssertEqual(oneTime.sections.map(\.sku), [.pass30Days, .pass365Days])
        XCTAssertEqual(oneTime.sections.map(\.kind), [.oneTimePass(.monthly), .oneTimePass(.annual)])
        // The day count comes from the single format source, never a hand-written string.
        XCTAssertEqual(oneTime.sections.map(\.title), [
            String(format: PopopxCommerceCopy.passTierTitleFormat, 30),
            String(format: PopopxCommerceCopy.passTierTitleFormat, 365),
        ])
        XCTAssertEqual(oneTime.sections.map(\.actionTitle),
                       [PopopxCommerceCopy.passActionTitle, PopopxCommerceCopy.passActionTitle])
        // A pass is never a subscription, and it prices the same as the subscription of its period.
        XCTAssertFalse(PopopxNodeBadgeSku.pass30Days.isSubscription)
        XCTAssertFalse(PopopxNodeBadgeSku.pass365Days.isSubscription)
        XCTAssertEqual(PopopxNodeBadgeSku.pass30Days.fallbackPriceText,
                       PopopxNodeBadgeSku.subscriptionMonthly.fallbackPriceText)
        XCTAssertEqual(PopopxNodeBadgeSku.pass365Days.fallbackPriceText,
                       PopopxNodeBadgeSku.subscriptionAnnual.fallbackPriceText)
        // The flattened reading agrees with the grouped one (order is the on-screen order).
        XCTAssertEqual(PopopxPaywallPlan.sections(tab: .badge).map(\.sku),
                       [.subscriptionMonthly, .subscriptionAnnual, .pass30Days, .pass365Days])
    }

    func testPassProductIdsRoundTrip() {
        XCTAssertEqual(PopopxNodeBadgeSku.pass30Days.productId, "com.popopx.badge.node.pass.30d")
        XCTAssertEqual(PopopxNodeBadgeSku.pass365Days.productId, "com.popopx.badge.node.pass.365d")
        XCTAssertEqual(PopopxNodeBadgeSku.sku(for: "com.popopx.badge.node.pass.30d"), .pass30Days)
        XCTAssertEqual(PopopxNodeBadgeSku.sku(for: "com.popopx.badge.node.pass.365d"), .pass365Days)
        XCTAssertEqual(PopopxNodeBadgeSku.pass30Days.kind, .oneTimePass(.monthly))
        XCTAssertEqual(PopopxNodeBadgeSku.pass365Days.kind, .oneTimePass(.annual))
        XCTAssertEqual(PopopxNodeBadgeSku.pass30Days.oneTimePassPeriod, .monthly)
        XCTAssertNil(PopopxNodeBadgeSku.subscriptionMonthly.oneTimePassPeriod)
    }

    private func passReceipt(_ sku: PopopxNodeBadgeSku,
                             transactionId: UInt64,
                             jws: String,
                             purchasedAt: Date) -> PopopxStoreReceipt {
        PopopxStoreReceipt(
            transactionId: transactionId,
            originalTransactionId: transactionId,
            productId: sku.productId,
            jwsRepresentation: jws,
            purchasedAtMs: ms(purchasedAt),
            expiresAtMs: nil,
            isRevoked: false
        )
    }

    private func assertClose(_ actual: Int64, _ expected: Int64, _ label: String) {
        // The settlement path stamps `now` itself, so allow a couple of seconds of wall clock.
        XCTAssertLessThanOrEqual(abs(actual - expected), 2_000, "\(label): \(actual) vs \(expected)")
    }

    /// The success path the paywall runs after a pass purchase: days land on the record immediately
    /// and stack on top of whatever is left.
    @MainActor
    func testPassSettlementAccumulatesRemainingDays() async throws {
        let now = Date()
        let badge = PopopxBadgeManager.shared
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }
        stageFreshDevice()

        await badge.apply(storeReceipt: passReceipt(.pass30Days, transactionId: 9_001,
                                                   jws: "unit-pass-30", purchasedAt: now))
        let after30 = try XCTUnwrap(badge.record)
        XCTAssertEqual(after30.source, .storePass)
        XCTAssertEqual(after30.period, .monthly)
        assertClose(after30.expiresAtMs, ms(now) + 30 * 86_400_000, "first pass grants 30 days")
        guard case let .active(source, _) = badge.phase else {
            return XCTFail("expected an active phase after the pass, got \(badge.phase)")
        }
        XCTAssertEqual(source, .storePass)

        await badge.apply(storeReceipt: passReceipt(.pass365Days, transactionId: 9_002,
                                                   jws: "unit-pass-365", purchasedAt: now))
        let after365 = try XCTUnwrap(badge.record)
        assertClose(after365.expiresAtMs, after30.expiresAtMs + 365 * 86_400_000,
                    "second pass stacks instead of resetting")
        XCTAssertTrue(gate.hasRemainingBadgeTime(now: now))

        // A redelivered receipt adds nothing and keeps the time intact (digest dedupe).
        await badge.apply(storeReceipt: passReceipt(.pass30Days, transactionId: 9_001,
                                                   jws: "unit-pass-30", purchasedAt: now))
        XCTAssertEqual(badge.record?.expiresAtMs, after365.expiresAtMs)
    }
}

/// Pins the 2026-12-08 relay-privacy ruling: relays on the operator's own infrastructure are
/// approved without the "unknown server" alert, while a third-party relay still asks.
///
/// The reported defect (Android device): receiving a voice message popped up "unknown XFTP
/// server" naming a production relay host. On iOS the same alert fires by default
/// (`privacyAskToApproveRelaysGroupDefault` is true), so the decision must recognise our own
/// suffixes and skip the question. Trusted suffixes come from the module's single host list
/// (`PopopxServerConfigLimits.admittedHostnameSuffixes`); this repo's tracked list carries the
/// public link domain, and a production build extends it through the git-ignored
/// `Local.xcconfig`, so no production-only domain is spelled in tracked files.
final class PopopxRelayPrivacyTests: XCTestCase {

    private let suffixes = [".popopx.chat"]

    func testHostParsingCoversTheWireShapes() {
        XCTAssertEqual(PopopxRelayPrivacy.host(of: "xftp://KEY@xftp6.popopx.chat:443"), "xftp6.popopx.chat")
        XCTAssertEqual(PopopxRelayPrivacy.host(of: "KEY@smp1.popopx.chat:5223"), "smp1.popopx.chat")
        XCTAssertEqual(PopopxRelayPrivacy.host(of: "relay.popopx.chat:443"), "relay.popopx.chat")
        XCTAssertEqual(PopopxRelayPrivacy.host(of: "  key@XFTP6.POPOPX.CHAT:443  "), "xftp6.popopx.chat")
        XCTAssertEqual(PopopxRelayPrivacy.host(of: "[::1]:443"), "::1")
        XCTAssertNil(PopopxRelayPrivacy.host(of: ""))
        XCTAssertNil(PopopxRelayPrivacy.host(of: "://"))
    }

    func testOfficialSubdomainsAreTrustedButLookalikesAreNot() {
        for host in ["xftp6.popopx.chat", "smp1.popopx.chat", "relay.popopx.chat"] {
            XCTAssertTrue(PopopxRelayPrivacy.isTrustedRelay("KEY@\(host):443", suffixes: suffixes), host)
        }
        for host in ["evil.com", "evilpopopx.chat", "popopx.chat.evil.com", "popopx.chat", "[::1]"] {
            XCTAssertFalse(PopopxRelayPrivacy.isTrustedRelay("KEY@\(host):443", suffixes: suffixes), host)
        }
    }

    /// The default list is the module's admitted-host list, not a second private whitelist that can drift.
    func testDefaultTrustFollowsTheOperatorHostList() {
        XCTAssertTrue(PopopxRelayPrivacy.trustedHostnameSuffixes.contains(".popopx.chat"))
        XCTAssertEqual(PopopxFileRelayApproval.decision(unknownServers: ["KEY@smp1.popopx.chat:443"]),
                       .silentlyApprove)
    }

    func testAllOfficialRelaysApproveSilently() {
        let servers = ["KEY@xftp6.popopx.chat:443", "xftp://KEY@smp2.popopx.chat:443"]
        XCTAssertEqual(PopopxFileRelayApproval.decision(unknownServers: servers, suffixes: suffixes),
                       .silentlyApprove)
    }

    func testAnyStrangerRelayKeepsTheAlert() {
        XCTAssertEqual(
            PopopxFileRelayApproval.decision(
                unknownServers: ["KEY@xftp6.popopx.chat:443", "KEY@xftp.thirdparty.example:443"],
                suffixes: suffixes),
            .askUser,
            "one third-party relay is enough to ask — trust is all-or-nothing"
        )
        XCTAssertEqual(PopopxFileRelayApproval.decision(unknownServers: ["KEY@evilpopopx.chat:443"],
                                                       suffixes: suffixes), .askUser)
        XCTAssertEqual(PopopxFileRelayApproval.decision(unknownServers: ["KEY@popopx.chat.evil.com:443"],
                                                       suffixes: suffixes), .askUser)
    }

    func testEmptyOrUnparseableKeepsTheAlert() {
        XCTAssertEqual(PopopxFileRelayApproval.decision(unknownServers: [], suffixes: suffixes), .askUser)
        XCTAssertEqual(PopopxFileRelayApproval.decision(unknownServers: ["not a server at all"],
                                                       suffixes: suffixes), .askUser)
    }
}

/// Pins the link-chip copy: a bubble names the relay generically, never a real hostname.
final class PopopxRelayDisplayTextTests: XCTestCase {

    func testLinkChipNeverRendersRelayHostnames() {
        let text = popopxLinkText(.contact, ["smp1.popopx.chat"])
        XCTAssertFalse(text.contains("popopx.chat"), text)
        XCTAssertFalse(text.contains("smp1"), text)
        XCTAssertEqual(text, PopopxLinkType.contact.description + " " + viaHost(["smp1.popopx.chat"]))
    }
}
