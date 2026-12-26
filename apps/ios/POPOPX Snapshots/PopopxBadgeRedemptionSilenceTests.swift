//
//  PopopxBadgeRedemptionSilenceTests.swift
//  POPOPX (iOS)
//
//  Round C evidence, in four parts:
//
//  ① The expired gate never intercepts the redemption signal. The trial-expired surfaces built this round
//    (banner/capsule/composer lock) all derive from one predicate — `!PopopxMembershipGate.allowsMembership` —
//    and the only actions the gate blocks are the user-initiated UI choke points. Tapping an in-chat gift card
//    runs `PopopxSilentSignalingRouter.redeemInChat`, which this file drives under an expired gate: it reaches
//    the send layer (no gate answer, no paywall) instead of being refused. A claim that does land then lights
//    the badge through `activate(grant:)` and flips the gate immediately — that is the self-rescue path.
//
//  ② Wire parity with Android. The canonical strings below are byte-for-byte the literals Android's
//    `PopopxCommerceSignatureTest` pins on its side; the grant/credit fixtures were minted OUTSIDE this app
//    (P-256 + DER via python-cryptography) and the code fixture was framed outside it (checksum ‖ sorted-key
//    JSON, base64url) — so "iOS accepts the other side's bytes" is measured, not restated.
//
//  ③ A redemption leaves no visible conversation state. The one-time connection's temporary contact is
//    registered in `PopopxEphemeralChatRegistry` at birth and moved to the registry's tombstone set at
//    settlement; the chat-list gate (`PopopxSystemChatFilter.hides`) hides the row for that whole stretch and
//    keeps hiding it afterwards — the settlement delete emits its own asynchronous events for the contact
//    (`.contactDeletedByContact` re-enters `ChatModel.updateContact`, whose `addMissing` is `directOrUsed`,
//    which reads true when `activeConn == nil`, i.e. exactly a deleted contact), and the Android
//    real-device run of 2026-12-08 saw the visible form of that leak: a "Deleted" zombie row. The registry
//    tests drive the filter directly; the ACK/settle deletion itself runs through `apiDeleteContact`, which
//    this test host does not drive (the core is in-process; see the round report's deviations).
//
//  ④ The expired state has two readings. Once nothing entitles, `PopopxMembershipGate.expiredKind` splits
//    "trial expired" (never bought) from "subscription expired" (bought time existed and is spent), backed by
//    the persisted `hasEverBeenEntitled` memory; the surfaces pick their words from that kind.
//

import XCTest
@testable import POPOPX
@testable import POPOPXChat

final class PopopxBadgeRedemptionSilenceTests: XCTestCase {

    // MARK: - Fixtures minted outside this app (see the header)

    /// The external giver's P-256 public key (x963, unpadded base64url) — python-cryptography, not this host.
    private static let externalPublicKey = "BEpVHiYlEVoxOi6fXsEyY1LG8c7u7TVYYoLqhZimZCcms1myPqV7SSFdXw8XXbaEW5-u3KFKo-38IVMXbi166k8"

    /// `PopopxBadgeGrant` JSON in the Kotlin serializer's declaration order, base64url — exactly what an
    /// Android ACK carries. Signed over `popopx|grant|voucher.1|m|1700000000000|1700000086400`.
    private static let externalGrantPayload = "eyJ2b3VjaGVySWQiOiJ2b3VjaGVyLjEiLCJwZXJpb2QiOiJtb250aGx5IiwiZ3JhbnRlZEF0TXMiOjE3MDAwMDAwMDAwMDAsImV4cGlyZXNBdE1zIjoxNzAwMDAwMDg2NDAwLCJnaXZlclB1YmxpY0tleSI6IkJFcFZIaVlsRVZveE9pNmZYc0V5WTFMRzhjN3U3VFZZWW9McWhaaW1aQ2NtczFteVBxVjdTU0ZkWHc4WFhiYUVXNS11M0tGS28tMzhJVk1YYmkxNjZrOCIsInNpZ25hdHVyZSI6Ik1FVUNJQWgtbFd4WEpGZmpFLXZPYkhLMjh2RG5TQnpObXdxb1MyYkhkdThsTUZCSUFpRUFsS2hwUlRvbWVnS1Rub01zUGhnNk9CZVJZVENQTnowVUhXZEN3alFlb21RIn0"

    /// `PopopxCreditsGrant` JSON, same external key. Signed over `popopx|credit_grant|voucher.1|500|1700000000000`.
    private static let externalCreditGrantPayload = "eyJ2b3VjaGVySWQiOiJ2b3VjaGVyLjEiLCJjcmVkaXRzQW1vdW50Ijo1MDAsImdyYW50ZWRBdE1zIjoxNzAwMDAwMDAwMDAwLCJnaXZlclB1YmxpY0tleSI6IkJFcFZIaVlsRVZveE9pNmZYc0V5WTFMRzhjN3U3VFZZWW9McWhaaW1aQ2NtczFteVBxVjdTU0ZkWHc4WFhiYUVXNS11M0tGS28tMzhJVk1YYmkxNjZrOCIsInNpZ25hdHVyZSI6Ik1FVUNJQVYwZnAxcTNzS2VQRUpFSXJ1NVp0Z3ZYV2pvejdqYjdfNkxJYWR0amREMUFpRUFvOUZUVTAyQklnN1ZKMF82aU1sQnNwMmEtai02OEVrZkI4dzFQWXhsRG44In0"

    /// A `PPX1-…` code framed outside the app: checksum(2) ‖ sorted-key JSON, `\/`-escaped, base64url —
    /// the exact shape `PopopxRedeemCode.encode` produces and Android's `PopopxRedeemCode` produces too.
    private static let externalCode = "PPX1-FVN7ImdpdmVyUHVibGljS2V5IjoiQkR3ci1CaHJLdFFfbU4zVjBLRWZSQWVGZXV5bERvNDZEbkpPb1hKM3VvSm5PZzRxWU55b2hGZWZ1aU9Da25HSG1EQ3FWQndfcDlqeGxEczFmUjhwRlJ3IiwiaW52aXRlTGluayI6InBvcG9weDpcL2FiYzEyMyIsIm1pbnRlZEF0TXMiOjE3MDAwMDAwMDAwMDAsIm5vbmNlIjoibm9uY2UtMTIzNCIsInBlcmlvZCI6Im1vbnRobHkiLCJzaWduYXR1cmUiOiJNRVVDSVFEVWlKLUUteWw3YzVMXzZUX1NNd3JibXZDZHdvbzZwWUEzWXg2WmhfQmRVQUlnRmxsQ1Y3cV90UF9Gd3RZUGVUSkNEQjRQVnJXb3hMLWo2eDByQXAtbnc2RSIsInZvdWNoZXJJZCI6InZvdWNoZXIuMSJ9"

    // MARK: - State staging

    private func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1_000) }

    @MainActor
    private func stageExpiredDevice(now: Date) {
        PopopxMembershipGate.shared.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-4 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )
    }

    /// Restore the shared singletons to a neutral, entitled state so later suites are not affected.
    /// The vault keeps its in-memory tables across tests; the Keychain slots are cleared here, and
    /// tests that stage received credit grants also call `PopopxP2PVoucherVault.shared.resetForVaultTests()`.
    @MainActor
    private func restoreSharedState() {
        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        _ = PopopxCommerceKeychain.remove(.grants)
        _ = PopopxCommerceKeychain.remove(.creditGrants)
        _ = PopopxCommerceKeychain.remove(.wallet)
        _ = PopopxCommerceKeychain.remove(.ledger)
        _ = PopopxCommerceKeychain.remove(.replayGuard)
        PopopxBadgeManager.shared.resetForBadgeTests()
        PopopxCreditsManager.shared.resetForCreditsTests()
        PopopxSilentSignalingRouter.shared.resetForSignalingTests()
        PopopxMembershipGate.shared.resetForMembershipTests(
            firstEnabledAt: Date(),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil
        )
        // The bought-time memory is persisted; tests that exercised it put the key back to absent so a later
        // suite cannot inherit "subscription expired" from this one.
        groupDefaults.removeObject(forKey: PopopxMembershipGate.everEntitledKey)
        PopopxEphemeralChatRegistry.removeAll()
    }

    @MainActor
    private func waitUntil(timeout: TimeInterval = 2, _ condition: () -> Bool) async -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return true }
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        return condition()
    }

    // MARK: - ① The expired surfaces and the unblocked redemption signal

    /// The one predicate behind banner, capsule and composer lock: visible only when nothing entitles.
    @MainActor
    func testExpiredSurfacesAppearOnlyWhenNothingEntitles() {
        let now = Date()
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        // Trial day 1: hidden.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-24 * 3_600),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )
        XCTAssertFalse(PopopxTrialExpiredSurfaces.shows(gate: gate, now: now))

        // Expired with nothing, with an expired record, and with a lapsed subscription: shown.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-4 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )
        XCTAssertTrue(PopopxTrialExpiredSurfaces.shows(gate: gate, now: now))
        // Never bought, all zero: the trial reading, not the subscription reading.
        XCTAssertEqual(PopopxTrialExpiredSurfaces.kind(gate: gate, now: now), .trialExpired)
        XCTAssertTrue(PopopxTrialExpiredSurfaces.locksComposer(chatType: .direct, gate: gate, now: now))
        // The local notes folder never locks — it is on-device only (Android parity).
        XCTAssertFalse(PopopxTrialExpiredSurfaces.locksComposer(chatType: .local, gate: gate, now: now))

        // Expired but has bought time before (spent now): the subscription reading.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-10 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: nil,
            hasEverBeenEntitled: true,
            now: now
        )
        XCTAssertEqual(PopopxTrialExpiredSurfaces.kind(gate: gate, now: now), .subscriptionExpired)

        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-10 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: ms(now) - 1,
            hasEverBeenEntitled: true,
            now: now
        )
        XCTAssertTrue(PopopxTrialExpiredSurfaces.shows(gate: gate, now: now))
        XCTAssertEqual(PopopxTrialExpiredSurfaces.kind(gate: gate, now: now), .subscriptionExpired)

        // The brief's headline: 1200 bought days must keep the notice off even though the trial is over.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-4 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: ms(now) + 1_200 * 86_400_000,
            now: now
        )
        XCTAssertFalse(PopopxTrialExpiredSurfaces.shows(gate: gate, now: now))
        XCTAssertNil(PopopxTrialExpiredSurfaces.kind(gate: gate, now: now))
        XCTAssertFalse(PopopxTrialExpiredSurfaces.locksComposer(chatType: .direct, gate: gate, now: now))

        // An active subscription keeps them off too, trial long gone and no badge time.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-10 * 86_400),
            hasActiveSubscription: true,
            badgeEntitlementExpiresAtMs: nil,
            now: now
        )
        XCTAssertFalse(PopopxTrialExpiredSurfaces.shows(gate: gate, now: now))
        XCTAssertNil(PopopxTrialExpiredSurfaces.kind(gate: gate, now: now))
    }

    /// The two expired readings use different words (the vocabulary check; the kind split itself is above):
    /// a spent subscriber must never be told "Trial expired", and vice versa. Every one of the four sentences
    /// that change with the kind must actually change.
    @MainActor
    func testTrialAndSubscriptionExpiredSurfacesReadDifferently() {
        XCTAssertNotEqual(
            PopopxTrialExpiredCopy.title(.trialExpired),
            PopopxTrialExpiredCopy.title(.subscriptionExpired)
        )
        XCTAssertNotEqual(
            PopopxTrialExpiredCopy.bannerBody(.trialExpired),
            PopopxTrialExpiredCopy.bannerBody(.subscriptionExpired)
        )
        XCTAssertNotEqual(
            PopopxTrialExpiredCopy.composeTitle(.trialExpired),
            PopopxTrialExpiredCopy.composeTitle(.subscriptionExpired)
        )
        XCTAssertNotEqual(
            PopopxTrialExpiredCopy.composeBody(.trialExpired),
            PopopxTrialExpiredCopy.composeBody(.subscriptionExpired)
        )
    }

    /// The bought-time memory: `noteBoughtEntitlement` (what every non-trial badge activation calls) flips a
    /// never-bought expired device from the trial reading to the subscription reading, and persists the flag
    /// so the split survives a relaunch.
    @MainActor
    func testTheBoughtTimeMemoryFlipsAndPersistsTheExpiredReading() {
        let now = Date()
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        stageExpiredDevice(now: now)
        XCTAssertEqual(gate.expiredKind(now: now), .trialExpired)
        groupDefaults.removeObject(forKey: PopopxMembershipGate.everEntitledKey)

        gate.noteBoughtEntitlement()
        XCTAssertTrue(gate.hasEverBeenEntitled)
        XCTAssertEqual(gate.expiredKind(now: now), .subscriptionExpired)
        // Persisted: a fresh process seeds the memory from this flag.
        XCTAssertTrue(groupDefaults.bool(forKey: PopopxMembershipGate.everEntitledKey))

        // And the entitlement priority is untouched: any remaining bought time outranks the split entirely.
        gate.resetForMembershipTests(
            firstEnabledAt: now.addingTimeInterval(-10 * 86_400),
            hasActiveSubscription: false,
            badgeEntitlementExpiresAtMs: ms(now) + 100 * 86_400_000,
            now: now
        )
        XCTAssertNil(gate.expiredKind(now: now))
    }

    /// With the gate expired, a user-initiated send is blocked (paywall raised), but tapping an in-chat gift
    /// card still reaches the send layer: `redeemInChat` answers with the transport failure, not a gate
    /// refusal, and raises no paywall of its own. The chat id has no chat on purpose — the flow must get past
    /// the signal checks before asking the model, and a chat-model lookup answers nil without touching the core.
    @MainActor
    func testExpiredGateBlocksAUserSendButNeverTheRedemptionSignal() async throws {
        let now = Date()
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        stageExpiredDevice(now: now)

        // Control: the same expired gate does block a user-initiated send.
        XCTAssertFalse(gate.allows(.sendMessage, now: now))
        XCTAssertTrue(gate.paywallPresented)
        gate.paywallPresented = false

        // The tapped card's payload is minted by this device exactly as the bubble builds it.
        let payload = try XCTUnwrap(
            PopopxGiftCardPayload.make(
                voucherId: "voucher.1",
                period: .monthly,
                note: "self-rescue",
                mintedAtMs: 1_700_000_000_000
            ),
            "the identity key must be mintable in the test host"
        )
        XCTAssertTrue(payload.isSignatureValid)

        let outcome = await PopopxSilentSignalingRouter.shared.redeemInChat(payload, contactId: 999_000_042)
        // Reached the send layer: the failure is "no such chat", never a membership refusal.
        XCTAssertEqual(outcome, .failed(.connectionUnavailable))
        XCTAssertFalse(gate.paywallPresented, "the redemption signal must not raise the membership paywall")
        // And the tap itself changed no entitlement — the device is still in the expired state.
        XCTAssertTrue(PopopxTrialExpiredSurfaces.shows(gate: gate, now: Date()))
    }

    /// The ACK pipeline's cooperating pieces, driven end to end on the component seam the router uses:
    /// decode → vault record → badge activation. `activate(grant:)` re-derives the expiry from the
    /// RECIPIENT's clock (`stackedExpiryMs`), so the signed giver-side `expiresAtMs` cannot shorten or
    /// predate this device's time, and the gate flips in the same pass.
    @MainActor
    func testAnExternalGrantLightsTheBadgeAndUnlocksImmediately() async throws {
        let now = Date()
        let gate = PopopxMembershipGate.shared
        let badge = PopopxBadgeManager.shared
        defer { restoreSharedState() }

        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        badge.resetForBadgeTests()
        stageExpiredDevice(now: now)
        XCTAssertFalse(gate.allowsMembership(now: now))

        let grant = try XCTUnwrap(PopopxSilentSignalingRouter.decodedGrant(Self.externalGrantPayload))
        XCTAssertEqual(grant.voucherId, "voucher.1")
        XCTAssertEqual(grant.period, .monthly)
        XCTAssertEqual(grant.grantedAtMs, 1_700_000_000_000)
        XCTAssertEqual(grant.expiresAtMs, 1_700_000_086_400)
        XCTAssertEqual(grant.giverPublicKey, Self.externalPublicKey)
        XCTAssertTrue(grant.isSignatureValid)

        // The router's order verbatim: vault first (a failed write aborts before lighting)…
        let recorded = await PopopxP2PVoucherVault.shared.record(grant)
        XCTAssertTrue(recorded)

        // …then the badge write, from the recipient's clock.
        let record = try badge.activate(grant: grant)
        XCTAssertEqual(record.source, .giftedVoucher)
        XCTAssertEqual(record.period, .monthly)
        let expected = ms(now) + 30 * 86_400_000
        XCTAssertEqual(Double(record.expiresAtMs), Double(expected), accuracy: 5_000)
        XCTAssertEqual(badge.phase, .active(
            source: .giftedVoucher,
            expiresAt: Date(timeIntervalSince1970: Double(record.expiresAtMs) / 1_000)
        ))

        // A redeemed voucher counts as bought time: should this 30-day balance ever run out, the split must
        // read "Subscription expired", not "Trial expired".
        XCTAssertTrue(gate.hasEverBeenEntitled)

        // Unlock is immediate and on every surface, with no relaunch in between.
        XCTAssertEqual(gate.badgeEntitlementExpiresAtMs, record.expiresAtMs)
        XCTAssertTrue(gate.allowsMembership())
        XCTAssertFalse(PopopxTrialExpiredSurfaces.shows(gate: gate, now: Date()))
        XCTAssertFalse(PopopxTrialExpiredSurfaces.locksComposer(chatType: .direct, gate: gate, now: Date()))
    }

    /// Days accumulate: a grant lands on top of time already bought, never over it.
    @MainActor
    func testGrantDaysStackOnTopOfExistingBoughtTime() async throws {
        let now = Date()
        let badge = PopopxBadgeManager.shared
        let gate = PopopxMembershipGate.shared
        defer { restoreSharedState() }

        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        badge.resetForBadgeTests()
        stageExpiredDevice(now: now)

        let firstExpiry = ms(now) + 100 * 86_400_000
        try badge.activate(
            period: .annual,
            source: .storePass,
            expiresAtMs: firstExpiry,
            receiptDigest: "round-c-stack-baseline",
            now: now
        )
        XCTAssertEqual(badge.record?.expiresAtMs, firstExpiry)

        let grant = try XCTUnwrap(PopopxSilentSignalingRouter.decodedGrant(Self.externalGrantPayload))
        let record = try badge.activate(grant: grant)
        XCTAssertEqual(record.expiresAtMs, firstExpiry + 30 * 86_400_000,
                       "30 gifted days must extend the existing 100, not reset them")
        XCTAssertTrue(gate.allowsMembership())
    }

    // MARK: - ② Cross-platform payloads

    /// Canonical bytes pinned identically on the Android side
    /// (`PopopxCommerceSignatureTest.theCanonicalFormIsTheJoinedBytes` and the note-boundary test).
    /// A signature minted on either platform is over exactly these strings.
    func testCanonicalBytesMatchTheAndroidPinnedLiterals() {
        XCTAssertEqual(
            String(data: PopopxCommerceSignature.canonical(
                kind: "grant",
                parts: ["voucher.1", PopopxNodeBadgePeriod.monthly.wireValue, "1700000000000", "1700000086400"]
            ), encoding: .utf8),
            "popopx|grant|voucher.1|m|1700000000000|1700000086400"
        )
        XCTAssertEqual(
            String(data: PopopxCommerceSignature.canonical(
                kind: "credit_grant",
                parts: ["voucher.1", "500", "1700000000000"]
            ), encoding: .utf8),
            "popopx|credit_grant|voucher.1|500|1700000000000"
        )
        // The free-text tail is appended with no separator; `gift` is the kind that absorbs a pipe.
        let gift = PopopxGiftCardPayload(
            voucherId: "voucher.1",
            period: .monthly,
            note: "|evil|500",
            mintedAtMs: 1_700_000_000_000,
            signature: "irrelevant"
        )
        XCTAssertEqual(
            String(data: gift.canonicalBytes, encoding: .utf8),
            "popopx|gift|voucher.1|m|1700000000000|evil|500"
        )
    }

    /// The exact bytes an Android ACK carries decode here, and the same key fails the moment one signed
    /// field changes. The payload is Kotlin-ordered JSON; the signature is a foreign DER.
    @MainActor
    func testExternallyMintedGrantDecodesFromTheKotlinJsonOrder() throws {
        let grant = try XCTUnwrap(PopopxSilentSignalingRouter.decodedGrant(Self.externalGrantPayload))
        XCTAssertTrue(grant.isSignatureValid)
        XCTAssertEqual(
            String(data: grant.canonicalBytes, encoding: .utf8),
            "popopx|grant|voucher.1|m|1700000000000|1700000086400"
        )

        // Negative control 1: the same signature over an annual period must not verify.
        let retargeted = PopopxBadgeGrant(
            voucherId: grant.voucherId,
            period: .annual,
            grantedAtMs: grant.grantedAtMs,
            expiresAtMs: grant.expiresAtMs,
            giverPublicKey: grant.giverPublicKey,
            signature: grant.signature
        )
        XCTAssertFalse(retargeted.isSignatureValid)
        let retargetedPayload = Data(
            "{\"voucherId\":\"voucher.1\",\"period\":\"annual\",\"grantedAtMs\":1700000000000,\"expiresAtMs\":1700000086400,\"giverPublicKey\":\"\(Self.externalPublicKey)\",\"signature\":\"\(grant.signature)\"}".utf8
        ).popopxBase64URL
        XCTAssertNil(PopopxSilentSignalingRouter.decodedGrant(retargetedPayload))

        // Negative control 2: the signal-size ceiling refuses over-long frames before any parsing.
        XCTAssertNil(PopopxSilentSignalingRouter.decodedGrant(String(repeating: "A", count: 1_025)))
    }

    /// The two grant families never cross: the badge ACK is not decodable as a credit grant and vice versa,
    /// although both are signed by the same external key.
    @MainActor
    func testGrantFamiliesStayDisjoint() throws {
        let credit = try XCTUnwrap(PopopxSilentSignalingRouter.decodedCreditGrant(Self.externalCreditGrantPayload))
        XCTAssertEqual(credit.creditsAmount, 500)
        XCTAssertTrue(credit.isSignatureValid)
        XCTAssertNil(PopopxSilentSignalingRouter.decodedGrant(Self.externalCreditGrantPayload))
        XCTAssertNil(PopopxSilentSignalingRouter.decodedCreditGrant(Self.externalGrantPayload))
    }

    /// A `PPX1-` code framed outside the app decodes to a fully valid envelope, and re-encoding it here
    /// reproduces the input byte for byte (checksum ‖ sorted-key JSON, `\/`-escaped, base64url).
    func testExternallyFramedRedeemCodeRoundTripsByteIdentically() throws {
        let envelope = try XCTUnwrap(PopopxRedeemCode.decode(Self.externalCode))
        XCTAssertEqual(envelope.voucherId, "voucher.1")
        XCTAssertEqual(envelope.period, .monthly)
        XCTAssertEqual(envelope.inviteLink, "popopx:/abc123")
        XCTAssertEqual(envelope.nonce, "nonce-1234")
        XCTAssertTrue(envelope.isSignatureValid)
        XCTAssertEqual(PopopxRedeemCode.encode(envelope), Self.externalCode)

        // One flipped body character must fail the checksum, not parse into a different voucher.
        var tampered = Self.externalCode
        let index = tampered.index(tampered.startIndex, offsetBy: 12)
        tampered.replaceSubrange(index...index, with: tampered[index] == "A" ? "B" : "A")
        XCTAssertNil(PopopxRedeemCode.decode(tampered))
    }

    /// The bubble's human line + machine line parse back into the signed payload, and a hand-edited period
    /// in the machine line fails the signature — the tap can never redeem a card other than the one signed.
    @MainActor
    func testGiftCardBubbleTextRoundTripsAndRejectsARetargetedWire() async throws {
        let payload = try XCTUnwrap(PopopxGiftCardPayload.make(
            voucherId: "voucher.1",
            period: .monthly,
            note: "happy",
            mintedAtMs: 1_700_000_000_000
        ))
        let text = PopopxCommerceCardText.messageText(gift: payload)
        let parsed = try XCTUnwrap(PopopxGiftCardPayload.parse(from: text))
        XCTAssertEqual(parsed.voucherId, payload.voucherId)
        XCTAssertEqual(parsed.period, .monthly)
        XCTAssertEqual(parsed.note, "happy")
        XCTAssertEqual(parsed.mintedAtMs, payload.mintedAtMs)
        XCTAssertTrue(parsed.isSignatureValid)

        let retargeted = text.replacingOccurrences(of: "&p=m", with: "&p=y")
        let tampered = try XCTUnwrap(PopopxGiftCardPayload.parse(from: retargeted))
        XCTAssertEqual(tampered.period, .annual)
        XCTAssertFalse(tampered.isSignatureValid)
        // `redeemInChat` refuses exactly here, before any signal leaves the device.
        let outcome = await PopopxSilentSignalingRouter.shared
            .redeemInChat(tampered, contactId: 999_000_042)
        XCTAssertEqual(outcome, .failed(.signalRejected))
    }

    // MARK: - ③ The temporary chat never becomes visible — not even after the async delete

    /// The chat-list gate hides the redemption's temporary contact from birth and — the Android real-device
    /// finding — keeps hiding it after settlement. The async SMP events that follow the delete
    /// (`contactDeletedByContact`, replayed `contactConnected`) re-run `ChatModel.updateContact`, whose
    /// `addMissing` is `contact.directOrUsed` — `true` for any contact with no active connection — so without
    /// the tombstone they re-insert a row titled "Deleted". With it the filter refuses the ghost's exact
    /// shape, and keeps refusing it across a relaunch.
    @MainActor
    func testTombstonedRedemptionChatStaysHiddenAfterTheAsyncDeleteEvent() throws {
        defer { PopopxEphemeralChatRegistry.removeAll() }
        PopopxEphemeralChatRegistry.removeAll()

        var contact = Contact.sampleData
        contact.contactId = 4_242
        let chat = ChatInfo.direct(contact: contact)
        let none: Set<PopopxSystemChatRef> = []

        XCTAssertFalse(PopopxSystemChatFilter.hides(chat, refs: none), "control: a plain contact is visible")

        PopopxEphemeralChatRegistry.register(contactId: 4_242)
        PopopxEphemeralChatRegistry.register(contactId: 4_242)  // idempotent
        XCTAssertTrue(PopopxEphemeralChatRegistry.contains(contactId: 4_242))
        XCTAssertTrue(PopopxSystemChatFilter.hides(chat, refs: none))
        // Other chats are untouched by the registry.
        var other = Contact.sampleData
        other.contactId = 4_243
        XCTAssertFalse(PopopxSystemChatFilter.hides(.direct(contact: other), refs: none))
        XCTAssertFalse(PopopxSystemChatFilter.hides(.local(noteFolder: NoteFolder.sampleData), refs: none))

        // Persistence: the live set survives as JSON in the app-group defaults.
        let stored = try XCTUnwrap(groupDefaults.data(forKey: PopopxEphemeralChatRegistry.storageKey))
        XCTAssertEqual(try JSONDecoder().decode([Int64].self, from: stored), [4_242])

        // Settlement (ACK received, temporary contact deleted): the id leaves the live set and is tombstoned.
        PopopxEphemeralChatRegistry.tombstone(contactId: 4_242)
        let liveAfter = try XCTUnwrap(groupDefaults.data(forKey: PopopxEphemeralChatRegistry.storageKey))
        XCTAssertEqual(try JSONDecoder().decode([Int64].self, from: liveAfter), [], "live set withdrawn")
        let buried = try XCTUnwrap(groupDefaults.data(forKey: PopopxEphemeralChatRegistry.tombstoneKey))
        XCTAssertEqual(try JSONDecoder().decode([Int64].self, from: buried), [4_242])
        XCTAssertTrue(PopopxEphemeralChatRegistry.contains(contactId: 4_242), "still hidden via the tombstone")
        XCTAssertTrue(PopopxSystemChatFilter.hides(chat, refs: none))

        // The zombie's exact shape: the core's late event carries the contact with no active connection, so
        // `directOrUsed` is `true` and `updateContact(addMissing:)` wants the row back. The filter still
        // refuses it — this is the assertion that locks the "0 deleted ghost rows" requirement.
        var deleted = contact
        deleted.activeConn = nil
        XCTAssertTrue(deleted.directOrUsed, "the mechanism that re-inserts the ghost row")
        XCTAssertTrue(PopopxSystemChatFilter.hides(.direct(contact: deleted), refs: none))

        // Simulated relaunch: in-memory caches drop, the persisted tombstone answers, the ghost stays hidden.
        PopopxEphemeralChatRegistry.reloadForTests()
        XCTAssertTrue(PopopxEphemeralChatRegistry.contains(contactId: 4_242))
        XCTAssertTrue(PopopxSystemChatFilter.hides(.direct(contact: deleted), refs: none))

        // The test seam clears both sets; the plain chat is visible again (no app code ever does this).
        PopopxEphemeralChatRegistry.removeAll()
        XCTAssertFalse(PopopxEphemeralChatRegistry.contains(contactId: 4_242))
        XCTAssertFalse(PopopxSystemChatFilter.hides(chat, refs: none))
    }

    /// Both sets are bounded oldest-first: sixteen live redemptions and sixty-four settled ids are the
    /// ceilings. An evicted id returning to view is the deliberate failure mode in both cases (a hidden row
    /// the user cannot reach is worse than a stale empty one they can delete).
    @MainActor
    func testEphemeralRegistrySetsAreBoundedOldestFirst() throws {
        defer { PopopxEphemeralChatRegistry.removeAll() }
        PopopxEphemeralChatRegistry.removeAll()

        for id in Int64(5_000)..<Int64(5_017) {
            PopopxEphemeralChatRegistry.register(contactId: id)
        }
        XCTAssertFalse(PopopxEphemeralChatRegistry.contains(contactId: 5_000), "oldest live entry evicted")
        XCTAssertTrue(PopopxEphemeralChatRegistry.contains(contactId: 5_016))

        let stored = try XCTUnwrap(groupDefaults.data(forKey: PopopxEphemeralChatRegistry.storageKey))
        let ids = try JSONDecoder().decode([Int64].self, from: stored)
        XCTAssertEqual(ids.count, PopopxEphemeralChatRegistry.maximumEntries)

        let first = Int64(6_000)
        let last = first + Int64(PopopxEphemeralChatRegistry.maximumTombstones)
        for id in first...last {
            PopopxEphemeralChatRegistry.tombstone(contactId: id)
        }
        XCTAssertFalse(PopopxEphemeralChatRegistry.contains(contactId: first), "oldest tombstone evicted")
        XCTAssertTrue(PopopxEphemeralChatRegistry.contains(contactId: last))

        let buried = try XCTUnwrap(groupDefaults.data(forKey: PopopxEphemeralChatRegistry.tombstoneKey))
        XCTAssertEqual(
            try JSONDecoder().decode([Int64].self, from: buried).count,
            PopopxEphemeralChatRegistry.maximumTombstones
        )
    }

    // MARK: - ⑤ Incoming commerce validation and the read-only channel boundary

    /// Incoming compute-credit gift cards are signed by the giver's device, so `verifySelfIssued` can never
    /// pass here. The recipient path accepts a foreign signature, validates field integrity and the fixed
    /// denomination, credits only from the giver-signed ACK grant, and blocks every duplicate path.
    @MainActor
    func testIncomingCreditGiftCardRedemptionCreditsBalanceAndBlocksDuplicates() async throws {
        defer { restoreSharedState() }
        restoreSharedState()
        await PopopxP2PVoucherVault.shared.resetForVaultTests()

        let credits = PopopxCreditsManager.shared
        let router = PopopxSilentSignalingRouter.shared
        let contactId: Int64 = 999_000_043
        XCTAssertEqual(credits.balance, 0)
        XCTAssertTrue(credits.ledger.isEmpty)

        let incomingPayload = PopopxCreditGiftPayload(
            voucherId: "voucher.1",
            creditsAmount: 500,
            note: "cross-device",
            mintedAtMs: 1_700_000_000_000,
            signature: "foreign-device-signature"
        )
        XCTAssertTrue(incomingPayload.isWellFormedForIncoming)
        XCTAssertTrue(incomingPayload.isAmountAuthorized)
        XCTAssertFalse(incomingPayload.isSignatureValid)

        // Outgoing/local redemption still insists on the local self-signature.
        let selfPath = await router.redeemCreditInChat(incomingPayload, contactId: contactId)
        XCTAssertEqual(selfPath, .failed(.signalRejected))

        // Incoming redemption skips the local-key check; without a live core chat the REQ reaches the send layer.
        let incomingPath = await router.redeemCreditInChat(incomingPayload, contactId: contactId, incoming: true)
        XCTAssertEqual(incomingPath, .failed(.connectionUnavailable))

        // The badge leg follows the same split: foreign signature accepted incoming, refused outgoing.
        let foreignBadge = PopopxGiftCardPayload(
            voucherId: "voucher.foreign-badge",
            period: .monthly,
            note: "",
            mintedAtMs: 1_700_000_000_000,
            signature: "foreign-device-signature"
        )
        XCTAssertTrue(foreignBadge.isWellFormedForIncoming)
        XCTAssertFalse(foreignBadge.isSignatureValid)
        let badgeSelfPath = await router.redeemInChat(foreignBadge, contactId: contactId)
        XCTAssertEqual(badgeSelfPath, .failed(.signalRejected))
        let badgeIncomingPath = await router.redeemInChat(foreignBadge, contactId: contactId, incoming: true)
        XCTAssertEqual(badgeIncomingPath, .failed(.connectionUnavailable))

        // A denomination outside the fixed tiers is refused before any signal leaves the device.
        let illegalTier = PopopxCreditGiftPayload(
            voucherId: "voucher.1",
            creditsAmount: 999,
            note: "",
            mintedAtMs: 1_700_000_000_000,
            signature: "foreign-device-signature"
        )
        XCTAssertFalse(illegalTier.isAmountAuthorized)
        XCTAssertFalse(illegalTier.isWellFormedForIncoming)
        let illegalOutcome = await router.redeemCreditInChat(illegalTier, contactId: contactId, incoming: true)
        XCTAssertEqual(illegalOutcome, .failed(.signalRejected))

        // Malformed fields (empty id, over-long note) are also refused before transport is consulted.
        let malformed = PopopxCreditGiftPayload(
            voucherId: "",
            creditsAmount: 500,
            note: "",
            mintedAtMs: 1_700_000_000_000,
            signature: "foreign-device-signature"
        )
        XCTAssertFalse(malformed.isWellFormedForIncoming)
        let malformedOutcome = await router.redeemCreditInChat(malformed, contactId: contactId, incoming: true)
        XCTAssertEqual(malformedOutcome, .failed(.signalRejected))
        let overlongNoteBadge = PopopxGiftCardPayload(
            voucherId: "voucher.foreign-badge",
            period: .monthly,
            note: String(repeating: "x", count: PopopxCommerceLimits.maximumNoteCharacters + 1),
            mintedAtMs: 0,
            signature: "foreign-device-signature"
        )
        XCTAssertFalse(overlongNoteBadge.isWellFormedForIncoming)

        // ACK leg: the giver-signed grant is the authenticity source and credits this device's wallet.
        let grant = try XCTUnwrap(PopopxSilentSignalingRouter.decodedCreditGrant(Self.externalCreditGrantPayload))
        XCTAssertEqual(grant.voucherId, "voucher.1")
        XCTAssertEqual(grant.creditsAmount, 500)
        XCTAssertEqual(grant.grantedAtMs, 1_700_000_000_000)
        XCTAssertTrue(grant.isSignatureValid)

        router.stageAwaitingAckForTests(voucherId: grant.voucherId, contactId: contactId)
        let ackWire = PopopxSysMarker.wireString(
            for: PopopxCommerceSignal(kind: .creditChatRedeemAcknowledge, payload: Self.externalCreditGrantPayload)
        )
        router.observeIncoming(chatType: .direct, chatId: contactId, itemId: -1, text: ackWire)
        let credited = await waitUntil {
            credits.balance == 500
                && router.outcomesByVoucher[grant.voucherId] == .redeemedCredits(amount: 500, grantedAtMs: 1_700_000_000_000)
        }
        XCTAssertTrue(credited, "the verified credit grant must credit the wallet")
        XCTAssertEqual(credits.balance, 500)
        XCTAssertTrue(credits.hasRedeemed(voucherId: grant.voucherId))
        XCTAssertEqual(credits.ledger.filter { $0.kind == .creditGiftReceived }.count, 1)
        XCTAssertNil(router.awaitingAckVoucherIdForTests(contactId: contactId))

        // Duplicate path 1: tapping the same card again is stopped by the local replay ledger before sending.
        let duplicateRedeem = await router.redeemCreditInChat(incomingPayload, contactId: contactId, incoming: true)
        XCTAssertEqual(duplicateRedeem, .failed(.voucherAlreadyRedeemed))

        // Duplicate path 2: a replayed ACK that slips through the in-flight gate cannot credit twice.
        router.stageAwaitingAckForTests(voucherId: grant.voucherId, contactId: contactId)
        router.observeIncoming(chatType: .direct, chatId: contactId, itemId: -2, text: ackWire)
        let replayedAckSettled = await waitUntil {
            router.awaitingAckVoucherIdForTests(contactId: contactId) == nil
        }
        XCTAssertTrue(replayedAckSettled)
        try? await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(credits.balance, 500)
        XCTAssertEqual(credits.ledger.filter { $0.kind == .creditGiftReceived }.count, 1)

        // Duplicate path 3: the wallet's own guard refuses the same grant synchronously.
        let secondCredit = try credits.creditGiftCard(grant: grant)
        XCTAssertFalse(secondCredit)
        XCTAssertEqual(credits.balance, 500)
        XCTAssertEqual(credits.ledger.filter { $0.kind == .creditGiftReceived }.count, 1)

        await PopopxP2PVoucherVault.shared.resetForVaultTests()
    }

    /// A channel is a read-only broadcast surface for every commerce card except the channel threshold
    /// card itself. The mount site resolves the target through `cardTarget`, so nil here is what parks the
    /// gift card, credit gift card and red packet in their `readOnly` state in a channel.
    func testChannelContextKeepsCommerceCardsReadOnly() {
        let creditGift = PopopxCreditGiftPayload(
            voucherId: "voucher.channel",
            creditsAmount: 500,
            note: "",
            mintedAtMs: 1_700_000_000_000,
            signature: "foreign"
        )
        let gift = PopopxGiftCardPayload(
            voucherId: "voucher.channel2",
            period: .monthly,
            note: "",
            mintedAtMs: 1_700_000_000_000,
            signature: "foreign"
        )
        let packet = PopopxRedPacketPayload(
            packetId: "packet.channel",
            amount: 50,
            recipients: 5,
            note: "",
            signature: "foreign"
        )
        let channelCard = PopopxChannelAccessPayload(
            price: 200,
            publishedAtMs: 1_700_000_000_000,
            issuerPublicKeyBase64URL: "foreign-key",
            signature: "foreign"
        )

        for card in [PopopxCommerceContent.creditGift(creditGift), .gift(gift), .packet(packet)] {
            XCTAssertNil(
                PopopxCommerceTarget.cardTarget(for: card, chatType: .group, chatId: 42, isChannel: true),
                "\(card) must be read-only inside a channel"
            )
        }
        // Positive control: the channel threshold card itself still resolves to the channel.
        XCTAssertEqual(
            PopopxCommerceTarget.cardTarget(for: .channel(channelCard), chatType: .group, chatId: 42, isChannel: true),
            .group(42)
        )
        // Positive control: outside channels the same cards keep their group / direct targets.
        XCTAssertEqual(
            PopopxCommerceTarget.cardTarget(for: .creditGift(creditGift), chatType: .group, chatId: 42, isChannel: false),
            .group(42)
        )
        XCTAssertEqual(
            PopopxCommerceTarget.cardTarget(for: .packet(packet), chatType: .direct, chatId: 7, isChannel: false),
            .contact(7)
        )
        // Conversations with no peer (local notes) stay read-only.
        XCTAssertNil(
            PopopxCommerceTarget.cardTarget(for: .gift(gift), chatType: .local, chatId: 9, isChannel: false)
        )
    }
}
