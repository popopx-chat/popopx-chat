import XCTest
@testable import POPOPX

/// Pins the PPXSYNC1 v1 wire against the Kotlin reference implementation
/// (`apps/multiplatform/.../PopopxDeviceSync.kt` on `feat/macos-client`). The cross-language
/// AES-GCM vector was produced by Python `cryptography` with the Kotlin layout
/// (key = SHA-256(token), nonce separate, `data` = ciphertext||tag), so it fails if this side
/// ever falls back to CryptoKit's `combined` or a different key derivation.
final class PopopxDeviceSyncWireTests: XCTestCase {

    // MARK: - Offer parsing

    private func offerURI(
        token: String = "ppx-test-token-0123456789abcdef",
        lan: String = "192.168.1.20",
        port: Int = 57231,
        sync: Int? = 57232,
        exp: Int64 = 4_102_444_800_000,
        name: String = "Office Mac",
        did: String = "DID-1"
    ) -> String {
        var query = "v=1&device=x&did=\(did)&token=\(token)"
            + "&name=\(formEncode(name))&lan=\(lan)&port=\(port)&iat=1&exp=\(exp)&sig=x"
        if let sync { query += "&sync=\(sync)" }
        return "popopx://link-device?\(query)"
    }

    func testOfferParsesValidFields() {
        let offer = PopopxLinkOffer.parse(from: offerURI())
        XCTAssertNotNil(offer)
        XCTAssertEqual(offer?.token, "ppx-test-token-0123456789abcdef")
        XCTAssertEqual(offer?.lanAddress, "192.168.1.20")
        XCTAssertEqual(offer?.port, 57231)
        XCTAssertEqual(offer?.syncPort, 57232)
        XCTAssertEqual(offer?.expiresAtMs, 4_102_444_800_000)
        XCTAssertEqual(offer?.macName, "Office Mac")
        XCTAssertEqual(offer?.deviceId, "DID-1")
        XCTAssertEqual(offer?.endpoint, "192.168.1.20:57231")
    }

    func testOfferWithoutSyncPortParsesAsNilSync() {
        let offer = PopopxLinkOffer.parse(from: offerURI(sync: nil))
        XCTAssertNotNil(offer)
        XCTAssertNil(offer?.syncPort)
    }

    func testOfferRejectsMalformed() {
        let controls: [(String, String)] = [
            ("wrong scheme", offerURI().replacingOccurrences(of: "popopx://", with: "https://")),
            ("wrong host", offerURI().replacingOccurrences(of: "link-device", with: "chat")),
            ("wrong version", offerURI().replacingOccurrences(of: "v=1", with: "v=2")),
            ("short token", offerURI(token: "0123456789abcde")),
            ("token with plus", offerURI(token: "ppx-test-token-0123456789abc+ef")),
            ("lan hostname", offerURI(lan: "example.com")),
            ("lan three octets", offerURI(lan: "192.168.1")),
            ("lan octet over 255", offerURI(lan: "999.168.1.1")),
            ("port zero", offerURI(port: 0)),
            ("port over 65535", offerURI(port: 70000)),
            ("exp zero", offerURI(exp: 0)),
            ("sync garbage", offerURI(sync: nil) + "&sync=abc"),
        ]
        for (name, uri) in controls {
            XCTAssertNil(PopopxLinkOffer.parse(from: uri), name)
        }
        XCTAssertNil(PopopxLinkOffer.parse(from: "https://example.test/link-device?v=1"))
        XCTAssertNil(PopopxLinkOffer.parse(from: "popopx://link-device"))
    }

    func testOfferExpiryIsStrictlyBeforeExp() {
        let offer = PopopxLinkOffer.parse(from: offerURI(exp: 1_000))
        XCTAssertEqual(offer?.isLive(nowMs: 999), true)
        XCTAssertEqual(offer?.isLive(nowMs: 1_000), false)
        XCTAssertEqual(offer?.isLive(nowMs: 1_001), false)
    }

    func testOfferToleratesJunkFieldsAndTrimsName() {
        let uri = offerURI(name: "  My   Mac  ") + "&extra=whatever"
        let offer = PopopxLinkOffer.parse(from: uri)
        XCTAssertEqual(offer?.macName, "My Mac")
        XCTAssertEqual(offer?.syncPort, 57232)
    }

    // MARK: - Handshake datagram

    func testLinkDatagramShape() {
        let offer = PopopxLinkOffer.parse(from: offerURI())!
        let line = popopxLinkDatagram(offer: offer, phoneName: "Elliot's iPhone")
        let parts = line.split(separator: " ")
        XCTAssertEqual(parts.count, 4)
        XCTAssertEqual(parts[0], "PPX-LINK")
        XCTAssertEqual(parts[1], "1")
        XCTAssertEqual(parts[2], "ppx-test-token-0123456789abcdef")
        XCTAssertEqual(linkName(parts[3]), "Elliot's iPhone")
    }

    func testLinkDatagramFallsBackAndCollapsesWhitespace() {
        let offer = PopopxLinkOffer.parse(from: offerURI())!
        let fallback = popopxLinkDatagram(offer: offer, phoneName: nil)
        XCTAssertEqual(linkName(fallback.split(separator: " ")[3]), "POPOPX iPhone")
        let blank = popopxLinkDatagram(offer: offer, phoneName: "   ")
        XCTAssertEqual(linkName(blank.split(separator: " ")[3]), "POPOPX iPhone")
        let spaced = popopxLinkDatagram(offer: offer, phoneName: "  My \t\n Phone  ")
        XCTAssertEqual(linkName(spaced.split(separator: " ")[3]), "My Phone")
    }

    // MARK: - Envelope codec

    /// The datagram's fourth field is the phone name as base64url (`PPX-LINK 1 <token> <name-b64url>`).
    private func linkName(_ part: Substring) -> String? {
        Data(popopxBase64URL: String(part)).flatMap { String(data: $0, encoding: .utf8) }
    }

    func testEnvelopeRoundtripPreservesOrderAndEscapes() {
        let envelope = PopopxSyncEnvelope(kind: .message, id: "m1-2", payload: [
            ("chat", "1"),
            ("msg", "2"),
            ("ts", "3"),
            ("text", "hi 你好 a=b&c 50% + 1"),
            ("dir", "snd"),
            ("author", "abc/def=="),
        ])
        let wire = PopopxSyncWire.encode(envelope)
        XCTAssertTrue(wire.hasPrefix("PPXSYNC1|MESSAGE|m1-2|"))
        XCTAssertFalse(wire.contains(" "), "no raw spaces on the wire")
        XCTAssertFalse(wire.contains("|", excluding: "PPXSYNC1|MESSAGE|m1-2|"), "payload pipes must be escaped")
        let decoded = PopopxSyncWire.decode(wire)
        XCTAssertEqual(decoded, envelope)
    }

    func testAllTenKindsRoundtrip() {
        for kind in PopopxSyncKind.allCases {
            let envelope = PopopxSyncEnvelope(kind: kind, id: "id", payload: [("k", "v")])
            XCTAssertEqual(PopopxSyncWire.decode(PopopxSyncWire.encode(envelope)), envelope, kind.rawValue)
        }
        XCTAssertEqual(PopopxSyncKind.allCases.count, 10)
        XCTAssertEqual(PopopxSyncKind.entitlementSnapshot.rawValue, "ENTITLEMENT_SNAPSHOT")
    }

    func testEnvelopeDecodeRejectsMalformed() {
        XCTAssertNil(PopopxSyncWire.decode("PPXSYNC1"))
        XCTAssertNil(PopopxSyncWire.decode("SYNC1|MESSAGE|x|k=v"))
        XCTAssertNil(PopopxSyncWire.decode("PPXSYNC1|NOPE|x|k=v"))
        XCTAssertNil(PopopxSyncWire.decode("PPXSYNC1|MESSAGE"))
        // A pair without '=' is skipped; the envelope still parses.
        let partial = PopopxSyncWire.decode("PPXSYNC1|MESSAGE|x|k=v&junk&z=w")
        XCTAssertEqual(partial?.payload.count, 2)
        XCTAssertEqual(partial?.value("k"), "v")
    }

    // MARK: - Form encoding (Java URLEncoder flavour)

    func testFormEncodingJavaSemantics() {
        XCTAssertEqual(formEncode("a b"), "a+b")
        XCTAssertEqual(formEncode("A-z_0.9*"), "A-z_0.9*")
        XCTAssertEqual(formEncode("你好"), "%E4%BD%A0%E5%A5%BD")
        XCTAssertEqual(formEncode("x=y&z"), "x%3Dy%26z")
        XCTAssertEqual(formEncode("50%"), "50%25")
        XCTAssertEqual(formEncode("+"), "%2B")
        XCTAssertEqual(formEncode("~/\\|"), "%7E%2F%5C%7C")
        XCTAssertEqual(formDecode("a+b"), "a b")
        XCTAssertEqual(formDecode("%E4%BD%A0%E5%A5%BD"), "你好")
        for text in ["plain", "two words", "符号 & = %", "emoji 🚀 mid"] {
            XCTAssertEqual(formDecode(formEncode(text)), text)
        }
    }

    // MARK: - AES-GCM snapshot (cross-language vector)

    /// Vector produced by Python `cryptography` AESGCM:
    /// key = SHA-256("ppx-test-token-0123456789abcdef"), nonce = 0x00...0x0B,
    /// data = ciphertext||tag. The plaintext is the real JSON shape `exportHistory` seals.
    func testSnapshotOpensKotlinVector() throws {
        let plaintext = #"{"messages":[{"chat":1,"msg":2,"ts":3,"text":"hello 你好","dir":"snd"}]}"#
        let data = try XCTUnwrap(Data(popopxBase64URL: "UmMb-dPhy1HS0Y7tFSWMS1MeYyT7zVg6GE9ua0mOWc7XO1j7MP2TbQQ8eCbfwLoaNyuN0LLjK_C0RNEURwvBpct1wZHOk0VEzZuIk0UOzCS316iepphwr1lK"))
        let iv = try XCTUnwrap(Data(popopxBase64URL: "AAECAwQFBgcICQoL"))
        let opened = PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: "ppx-test-token-0123456789abcdef")
        XCTAssertEqual(opened, Data(plaintext.utf8))
        XCTAssertNil(PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: "ppx-test-token-0123456789abcdeF"))
    }

    func testSnapshotSealOpenRoundtrip() throws {
        let plain = Data("chat mirror 镜像消息".utf8)
        let sealed = try XCTUnwrap(PopopxSyncCrypto.sealSnapshot(plain, token: "token-0123456789abcdef"))
        XCTAssertEqual(sealed.iv.count, 12, "Kotlin keeps a 12-byte nonce beside the ciphertext")
        XCTAssertEqual(sealed.data.count, plain.count + 16, "data must be ciphertext||tag")
        XCTAssertEqual(PopopxSyncCrypto.openSnapshot(data: sealed.data, iv: sealed.iv, token: "token-0123456789abcdef"), plain)
        XCTAssertNil(PopopxSyncCrypto.openSnapshot(data: sealed.data, iv: sealed.iv, token: "other-token-0123456789"))
        var tampered = sealed.data
        tampered[tampered.startIndex] ^= 0x01
        XCTAssertNil(PopopxSyncCrypto.openSnapshot(data: tampered, iv: sealed.iv, token: "token-0123456789abcdef"))
    }

    // MARK: - Entitlement snapshot

    private let entitlementToken = "ppx-test-token-0123456789abcdef"

    private func entitlementSnapshot(
        phase: String = "active",
        tier: String = "annual",
        expiresAtMs: Int64 = 1_795_614_944_000,
        remainingDays: Int = 30,
        creditsBalance: Int = 500,
        updatedAtMs: Int64 = 1_795_614_950_000
    ) -> PopopxEntitlementSnapshot {
        PopopxEntitlementSnapshot(
            phase: phase, tier: tier, expiresAtMs: expiresAtMs,
            remainingDays: remainingDays, creditsBalance: creditsBalance, updatedAtMs: updatedAtMs
        )
    }

    /// The sealed envelope must carry exactly the six agreed fields, all inside the ciphertext,
    /// and open back to the identical snapshot under the pairing token.
    func testEntitlementEnvelopeSealsFields() throws {
        let snapshot = entitlementSnapshot()
        let envelope = try XCTUnwrap(PopopxDeviceSyncOps.entitlementEnvelope(snapshot, token: entitlementToken))
        XCTAssertEqual(envelope.kind, .entitlementSnapshot)
        XCTAssertEqual(envelope.payload.map(\.key), ["alg", "iv", "data"])
        XCTAssertEqual(envelope.value("alg"), "AES-GCM")
        XCTAssertEqual(envelope.id, "ent-1795614950000")

        let wire = PopopxSyncWire.encode(envelope)
        XCTAssertTrue(wire.hasPrefix("PPXSYNC1|ENTITLEMENT_SNAPSHOT|ent-"))
        // Nothing from the snapshot may appear as plaintext on the LAN. (`500` is not asserted:
        // three base64url characters collide by chance roughly once in a thousand random IVs.)
        XCTAssertFalse(wire.contains("annual"))
        XCTAssertFalse(wire.contains("1795614944000"))

        let decoded = try XCTUnwrap(PopopxSyncWire.decode(wire))
        XCTAssertEqual(decoded, envelope)
        let data = try XCTUnwrap(Data(popopxBase64URL: try XCTUnwrap(decoded.value("data"))))
        let iv = try XCTUnwrap(Data(popopxBase64URL: try XCTUnwrap(decoded.value("iv"))))
        let plain = try XCTUnwrap(PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: entitlementToken))
        XCTAssertEqual(try JSONDecoder().decode(PopopxEntitlementSnapshot.self, from: plain), snapshot)

        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: plain) as? [String: Any])
        XCTAssertEqual(
            Set(object.keys),
            ["phase", "tier", "expiresAtMs", "remainingDays", "creditsBalance", "updatedAtMs"],
            "the sealed document carries exactly the six agreed fields"
        )
    }

    func testEntitlementEnvelopeFailsClosedUnderAnotherToken() throws {
        let envelope = try XCTUnwrap(PopopxDeviceSyncOps.entitlementEnvelope(entitlementSnapshot(), token: entitlementToken))
        let data = try XCTUnwrap(Data(popopxBase64URL: try XCTUnwrap(envelope.value("data"))))
        let iv = try XCTUnwrap(Data(popopxBase64URL: try XCTUnwrap(envelope.value("iv"))))
        XCTAssertNil(PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: "other-token-0123456789"))
        var tampered = data
        tampered[tampered.startIndex] ^= 0x01
        XCTAssertNil(PopopxSyncCrypto.openSnapshot(data: tampered, iv: iv, token: entitlementToken))
    }

    /// The four wire state fields follow the phase source of truth; dormant never fabricates an
    /// expiry, and trial/active keep the badge period as the tier.
    func testEntitlementFieldsFollowPhase() {
        let expiry = Date(timeIntervalSince1970: 1_795_614_944.123)

        let dormant = PopopxDeviceSyncOps.entitlementFields(for: .dormant, tier: .annual)
        XCTAssertEqual(dormant.phase, "dormant")
        XCTAssertEqual(dormant.tier, "")
        XCTAssertEqual(dormant.expiresAtMs, 0)

        let trial = PopopxDeviceSyncOps.entitlementFields(for: .trial(expiresAt: expiry), tier: .monthly)
        XCTAssertEqual(trial.phase, "trial")
        XCTAssertEqual(trial.tier, "monthly")
        XCTAssertEqual(trial.expiresAtMs, 1_795_614_944_123)

        let active = PopopxDeviceSyncOps.entitlementFields(
            for: .active(source: .appleSubscription, expiresAt: expiry), tier: .annual
        )
        XCTAssertEqual(active.phase, "active")
        XCTAssertEqual(active.tier, "annual")
        XCTAssertEqual(active.expiresAtMs, 1_795_614_944_123)

        let missingTier = PopopxDeviceSyncOps.entitlementFields(for: .active(source: .giftedVoucher, expiresAt: expiry), tier: nil)
        XCTAssertEqual(missingTier.tier, "")
    }

    /// The mirror tick sends exactly when one of the five mirrored fields moved; a fresh
    /// `updatedAtMs` alone must not count as a change.
    func testEntitlementSignatureTracksEveryField() {
        let base = entitlementSnapshot()
        let signature = PopopxDeviceSyncOps.entitlementSignature(base)
        XCTAssertEqual(signature, PopopxDeviceSyncOps.entitlementSignature(entitlementSnapshot(updatedAtMs: base.updatedAtMs + 60_000)))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.entitlementSignature(entitlementSnapshot(phase: "trial")))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.entitlementSignature(entitlementSnapshot(tier: "monthly")))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.entitlementSignature(entitlementSnapshot(expiresAtMs: base.expiresAtMs + 1)))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.entitlementSignature(entitlementSnapshot(remainingDays: base.remainingDays - 1)))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.entitlementSignature(entitlementSnapshot(creditsBalance: base.creditsBalance + 1)))
    }

    /// Whole badge days, rounded up; a dormant snapshot's `0` expiry is "no deadline", not 1970,
    /// so it must clamp to 0 rather than produce a giant negative day count.
    func testRemainingDaysRoundsUpAndClamps() {
        func days(_ untilMs: Int64, nowMs: Int64 = 1_000_000) -> Int {
            PopopxDeviceSyncOps.remainingDays(untilMs: untilMs, nowMs: nowMs)
        }
        XCTAssertEqual(days(0), 0, "dormant carries no deadline")
        XCTAssertEqual(days(1_000_000), 0, "expiring exactly now reads as no time left")
        XCTAssertEqual(days(999_999), 0, "already past clamps to 0")
        XCTAssertEqual(days(1_000_001), 1, "1 ms left still reads as a day")
        XCTAssertEqual(days(1_000_000 + 86_400_000), 1)
        XCTAssertEqual(days(1_000_000 + 86_400_000 + 1), 2)
        XCTAssertEqual(days(1_000_000 + 30 * 86_400_000), 30)
    }

    /// The live snapshot derives `remainingDays` from the same phase source the paywall uses, so
    /// the Mac sees the badge's real remaining time in the authorization envelope.
    @MainActor
    func testCurrentEntitlementSnapshotCarriesRemainingDays() throws {
        let now = Date()
        let nowMsValue = Int64(now.timeIntervalSince1970 * 1000)
        let badge = PopopxBadgeManager.shared
        defer {
            _ = PopopxCommerceKeychain.remove(.badgeRecord)
            badge.resetForBadgeTests()
            PopopxMembershipGate.shared.resetForMembershipTests(
                firstEnabledAt: Date(),
                hasActiveSubscription: false,
                badgeEntitlementExpiresAtMs: nil
            )
        }
        _ = PopopxCommerceKeychain.remove(.badgeRecord)
        badge.resetForBadgeTests()

        let dormant = PopopxDeviceSyncOps.currentEntitlementSnapshot(nowMs: nowMsValue)
        XCTAssertEqual(dormant.phase, "dormant")
        XCTAssertEqual(dormant.remainingDays, 0)

        _ = try badge.activate(period: .monthly, source: .storePass,
                               expiresAtMs: nowMsValue + 30 * 86_400_000,
                               receiptDigest: "device-sync-days-30", now: now)
        let active = PopopxDeviceSyncOps.currentEntitlementSnapshot(nowMs: nowMsValue)
        XCTAssertEqual(active.phase, "active")
        XCTAssertEqual(active.tier, "monthly")
        XCTAssertEqual(active.remainingDays, 30)
        XCTAssertEqual(active.expiresAtMs, nowMsValue + 30 * 86_400_000)
    }

    // MARK: - Manager entry points

    @MainActor
    func testManagerClaimsLinkOfferScans() throws {
        let manager = PopopxDeviceSyncManager.shared
        let offer = try XCTUnwrap(PopopxLinkOffer.parse(from: offerURI()))
        XCTAssertTrue(manager.handleScanned(text: offer.rawUri))
        XCTAssertEqual(manager.pending?.attach, .scanner)
        XCTAssertEqual(manager.pending?.offer.token, offer.token)
        XCTAssertFalse(manager.handleScanned(text: "https://example.test/i/v1/abc"))
        XCTAssertFalse(manager.handleScanned(text: "hello"))
        manager.pending = nil
    }

    @MainActor
    func testManagerClaimsLinkDeviceURLs() throws {
        let manager = PopopxDeviceSyncManager.shared
        let url = try XCTUnwrap(URL(string: offerURI()))
        XCTAssertTrue(manager.handleURLOpen(url))
        XCTAssertEqual(manager.pending?.attach, .url)
        XCTAssertEqual(manager.pending?.offer.port, 57231)
        XCTAssertFalse(manager.handleURLOpen(try XCTUnwrap(URL(string: "popopx://chat/contact/abc"))))
        XCTAssertFalse(manager.handleURLOpen(try XCTUnwrap(URL(string: "https://popopx.chat/link-device?v=1"))))
        manager.pending = nil
    }
}

/// Pins the Mac's `PPX-LINK-ACK 1 <desktop-device-id>` receipt: the authorize card reports success
/// only for this line, matched against the `did` of the scanned offer, so a heuristically-timed
/// "the bytes left the socket" can never be mistaken for an authorized link.
final class PopopxLinkAckTests: XCTestCase {

    func testAckParsesTheWireShape() {
        XCTAssertEqual(PopopxLinkAck.parse("PPX-LINK-ACK 1 DID-1"), PopopxLinkAck(deviceId: "DID-1"))
        XCTAssertEqual(PopopxLinkAck.parse("PPX-LINK-ACK  1   DID-1"), PopopxLinkAck(deviceId: "DID-1"))
        // The id may be absent (older Macs answered without one); the line is still a receipt.
        XCTAssertEqual(PopopxLinkAck.parse("PPX-LINK-ACK 1"), PopopxLinkAck(deviceId: nil))
    }

    func testAckRejectsLookalikes() {
        XCTAssertNil(PopopxLinkAck.parse("PPX-LINK-ACK"))
        XCTAssertNil(PopopxLinkAck.parse("PPX-LINK-ACK 2 DID-1"), "unknown version")
        XCTAssertNil(PopopxLinkAck.parse("PPX-LINK 1 token name"), "the handshake itself is not a receipt")
        XCTAssertNil(PopopxLinkAck.parse("PPX-LINK-ACKED 1 DID-1"))
        XCTAssertNil(PopopxLinkAck.parse(""))
        XCTAssertNil(PopopxLinkAck.parse("PPX-LINK-ACK 1 " + String(repeating: "D", count: 65)),
                     "over-long device ids are malformed")
    }

    func testAckMatchesTheOffersDesktopId() {
        let ack = PopopxLinkAck(deviceId: "DID-1")
        XCTAssertTrue(ack.matches(expectedDeviceId: "DID-1"))
        XCTAssertFalse(ack.matches(expectedDeviceId: "DID-2"), "a receipt from another desktop is not this link's")
        XCTAssertTrue(ack.matches(expectedDeviceId: ""), "an empty expectation is no guard")
        XCTAssertTrue(ack.matches(expectedDeviceId: nil), "an offer without did falls back to the single-use token")

        let anonymous = PopopxLinkAck(deviceId: nil)
        XCTAssertFalse(anonymous.matches(expectedDeviceId: "DID-1"), "an id-less receipt cannot prove which desktop answered")
        XCTAssertTrue(anonymous.matches(expectedDeviceId: nil))
    }
}

private extension String {
    /// `contains` for the readable assertion above; the plain call would be ambiguous under XCTest.
    func contains(_ needle: String, excluding prefix: String) -> Bool {
        String(dropFirst(prefix.count)).contains(needle)
    }
}
