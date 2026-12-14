import XCTest
@testable import POPOPX
@testable import POPOPXChat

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

    func testAllThirteenKindsRoundtrip() {
        for kind in PopopxSyncKind.allCases {
            let envelope = PopopxSyncEnvelope(kind: kind, id: "id", payload: [("k", "v")])
            XCTAssertEqual(PopopxSyncWire.decode(PopopxSyncWire.encode(envelope)), envelope, kind.rawValue)
        }
        XCTAssertEqual(PopopxSyncKind.allCases.count, 13)
        XCTAssertEqual(PopopxSyncKind.entitlementSnapshot.rawValue, "ENTITLEMENT_SNAPSHOT")
        XCTAssertEqual(PopopxSyncKind.profileSnapshot.rawValue, "PROFILE_SNAPSHOT")
        XCTAssertEqual(PopopxSyncKind.giftCardsSnapshot.rawValue, "GIFT_CARDS_SNAPSHOT")
        XCTAssertEqual(PopopxSyncKind.channelManifest.rawValue, "CHANNEL_MANIFEST")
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

    // MARK: - Roster routing (phase two)

    private let routingToken = "ppx-test-token-0123456789abcdef"

    /// The base roster row must merge exactly as before for a receiver that predates routing; the
    /// peer link and session identifiers travel only inside the sealed `route` pair.
    func testRosterRouteEnvelopeSealsLinkAndPreservesBaseRow() throws {
        let base = PopopxSyncEnvelope(kind: .contactsSnapshot, id: "c1", payload: [
            ("id", "1"),
            ("name", "Alice"),
            ("full", "Alice Full"),
            ("active", "true"),
            ("deleted", "false"),
        ])
        let route = PopopxDeviceSyncOps.PopopxRosterRoute(
            link: "smp://demo@smp.example.test/queue#key?c=abc",
            agent: "AGENT-SESSION-1",
            connid: 42,
            connstatus: "ready",
            glink: nil,
            members: nil
        )
        let envelope = try XCTUnwrap(
            PopopxDeviceSyncOps.routeEnvelope(base, routeJSON: JSONEncoder().encode(route), token: routingToken)
        )
        XCTAssertEqual(envelope.kind, .contactsSnapshot)
        XCTAssertEqual(envelope.id, "c1")
        XCTAssertEqual(envelope.payload.map(\.key), ["id", "name", "full", "active", "deleted", "route"],
                       "base keys keep their order; route is appended last")
        for pair in base.payload {
            XCTAssertEqual(envelope.value(pair.key), pair.value, pair.key)
        }

        let wire = PopopxSyncWire.encode(envelope)
        XCTAssertFalse(wire.contains("smp.example.test"), "the link must never travel as plaintext")
        XCTAssertFalse(wire.contains("AGENT-SESSION-1"))

        let decoded = try XCTUnwrap(PopopxSyncWire.decode(wire))
        XCTAssertEqual(decoded, envelope)
        let routeValue = try XCTUnwrap(decoded.value("route"))
        let opened = try XCTUnwrap(PopopxDeviceSyncOps.openRoute(routeValue, token: routingToken))
        XCTAssertEqual(try JSONDecoder().decode(PopopxDeviceSyncOps.PopopxRosterRoute.self, from: opened), route)
        XCTAssertNil(PopopxDeviceSyncOps.openRoute(routeValue, token: "other-token-0123456789"))
    }

    func testGroupRouteCarriesMemberTable() throws {
        let member = PopopxDeviceSyncOps.PopopxMemberRoute(
            id: "abcd", name: "alice", full: "Alice", role: "admin", status: "memComplete",
            link: "smp://demo@smp.example.test/q#k?c=1", agent: "AG-M", connid: 7, connstatus: "snd-ready"
        )
        let route = PopopxDeviceSyncOps.PopopxRosterRoute(
            link: nil, agent: "AG-OWN", connid: 8, connstatus: "ready",
            glink: "smp://demo@smp.example.test/group#k?c=2", members: [member]
        )
        let base = PopopxSyncEnvelope(kind: .groupsSnapshot, id: "g5", payload: [
            ("id", "5"), ("name", "Team"), ("business", "false"), ("deleted", "false"),
        ])
        let envelope = try XCTUnwrap(
            PopopxDeviceSyncOps.routeEnvelope(base, routeJSON: JSONEncoder().encode(route), token: routingToken)
        )
        let wire = PopopxSyncWire.encode(envelope)
        XCTAssertFalse(wire.contains("smp.example.test"))
        let decoded = try XCTUnwrap(PopopxSyncWire.decode(wire))
        let opened = try XCTUnwrap(PopopxDeviceSyncOps.openRoute(try XCTUnwrap(decoded.value("route")), token: routingToken))
        XCTAssertEqual(try JSONDecoder().decode(PopopxDeviceSyncOps.PopopxRosterRoute.self, from: opened), route)
        XCTAssertEqual(PopopxDeviceSyncOps.rosterRouteMemberCap, 200, "member tables are bounded so one row fits a datagram")
    }

    func testRouteWrapperFailsClosed() throws {
        let base = PopopxSyncEnvelope(kind: .contactsSnapshot, id: "c1", payload: [("id", "1")])
        let route = PopopxDeviceSyncOps.PopopxRosterRoute(
            link: "smp://demo@smp.example.test/q#k?c=1", agent: nil, connid: nil,
            connstatus: nil, glink: nil, members: nil
        )
        let envelope = try XCTUnwrap(
            PopopxDeviceSyncOps.routeEnvelope(base, routeJSON: JSONEncoder().encode(route), token: routingToken)
        )
        let value = try XCTUnwrap(envelope.value("route"))
        let wrapper = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(value.utf8)) as? [String: String])
        let data = try XCTUnwrap(Data(popopxBase64URL: try XCTUnwrap(wrapper["data"])))
        var tampered = data
        tampered[tampered.startIndex] ^= 0x01
        let forged: [String: String] = [
            "alg": "AES-GCM",
            "iv": try XCTUnwrap(wrapper["iv"]),
            "data": tampered.popopxBase64URL,
        ]
        let forgedText = try XCTUnwrap(String(
            data: try JSONSerialization.data(withJSONObject: forged), encoding: .utf8
        ))
        XCTAssertNil(PopopxDeviceSyncOps.openRoute(forgedText, token: routingToken), "tampered ciphertext must not open")
        XCTAssertNil(PopopxDeviceSyncOps.openRoute("not json", token: routingToken))
        XCTAssertNil(PopopxDeviceSyncOps.openRoute(#"{"alg":"ROT13","iv":"AAAA","data":"AAAA"}"#, token: routingToken),
                     "an unknown algorithm is not opened leniently")
    }

    func testConnStatusTextCoversEveryState() {
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.new), "new")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.prepared), "prepared")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.joined), "joined")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.requested), "requested")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.accepted), "accepted")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.sndReady), "snd-ready")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.ready), "ready")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.deleted), "deleted")
        XCTAssertEqual(PopopxDeviceSyncOps.connStatusText(.failed(connError: "boom")), "failed")
        XCTAssertNil(PopopxDeviceSyncOps.connStatusText(nil))
    }

    // MARK: - Rich history rows

    func testHistoryRowPackagesMediaFileAndQuote() throws {
        let quoteTs = Date(timeIntervalSince1970: 1_700_000_000)
        let mediaTs = Date(timeIntervalSince1970: 1_700_000_100.5)
        let item = ChatItem(
            chatDir: .directSnd,
            meta: CIMeta.getSample(11, mediaTs, "", .sndSent(sndProgress: .complete)),
            content: .sndMsgContent(msgContent: .image(text: "", image: "data:image/jpeg;base64,QUJD")),
            quotedItem: CIQuote.getSample(10, quoteTs, "original text", chatDir: .directSnd),
            file: CIFile(
                fileId: 3, fileName: "photo.jpg", fileSize: 1234,
                fileSource: CryptoFile(filePath: "photo.jpg",
                                       cryptoArgs: CryptoFileArgs(fileKey: "file-key-1", fileNonce: "file-nonce-1")),
                fileStatus: .sndComplete, fileProtocol: .xftp
            )
        )
        let row = try XCTUnwrap(PopopxDeviceSyncOps.historyRow(apiId: 7, item: item))
        XCTAssertEqual(row.chat, 7)
        XCTAssertEqual(row.msg, 11)
        XCTAssertEqual(row.ts, 1_700_000_100_500)
        XCTAssertEqual(row.text, "")
        XCTAssertEqual(row.dir, "snd")
        XCTAssertEqual(row.type, "image")
        XCTAssertEqual(row.status, "snd-sent")
        XCTAssertNil(row.author)
        XCTAssertEqual(row.thumb, "data:image/jpeg;base64,QUJD")
        XCTAssertEqual(row.file?.name, "photo.jpg")
        XCTAssertEqual(row.file?.size, 1234)
        XCTAssertEqual(row.file?.proto, "xftp")
        XCTAssertEqual(row.file?.source, "photo.jpg")
        XCTAssertEqual(row.file?.key, "file-key-1")
        XCTAssertEqual(row.file?.nonce, "file-nonce-1")
        XCTAssertEqual(row.file?.status, "complete")
        XCTAssertEqual(row.quote, PopopxDeviceSyncOps.PopopxHistoryQuote(msg: 10, ts: 1_700_000_000_000, text: "original text"))
        XCTAssertNil(row.del)
    }

    /// A recalled message must leave as a tombstone: no text, no preview, no file pointer — the
    /// original content must not outlive the deletion inside a snapshot.
    func testHistoryRowTombstoneDropsContentAndFile() throws {
        let ts = Date(timeIntervalSince1970: 1_700_000_200)
        let deletedTs = Date(timeIntervalSince1970: 1_700_000_300)
        let item = ChatItem(
            chatDir: .directRcv,
            meta: CIMeta.getSample(12, ts, "recalled body", .rcvRead, itemDeleted: .deleted(deletedTs: deletedTs)),
            content: .rcvMsgContent(msgContent: .image(text: "recalled body", image: "data:image/jpeg;base64,QUJD")),
            quotedItem: CIQuote.getSample(10, ts, "original", chatDir: .directRcv),
            file: CIFile.getSample(fileId: 4, fileName: "secret.jpg")
        )
        let row = try XCTUnwrap(PopopxDeviceSyncOps.historyRow(apiId: 7, item: item))
        XCTAssertEqual(row.type, "deleted")
        XCTAssertEqual(row.text, "")
        XCTAssertEqual(row.del, 1_700_000_300_000)
        XCTAssertEqual(row.status, "rcv-read")
        XCTAssertNil(row.thumb)
        XCTAssertNil(row.file)
        XCTAssertNil(row.quote)
    }

    func testHistoryThumbIsCappedButFilePointerSurvives() throws {
        let limit = PopopxDeviceSyncOps.historyThumbLimit
        let ts = Date(timeIntervalSince1970: 1_700_000_400)
        func imageDataURL(totalChars: Int) -> String {
            let prefix = "data:image/png;base64,"
            return prefix + String(repeating: "A", count: max(0, totalChars - prefix.count))
        }
        func row(_ image: String) -> PopopxDeviceSyncOps.PopopxHistoryRow? {
            PopopxDeviceSyncOps.historyRow(apiId: 1, item: ChatItem(
                chatDir: .directRcv,
                meta: CIMeta.getSample(21, ts, "", .rcvRead),
                content: .rcvMsgContent(msgContent: .image(text: "", image: image)),
                file: CIFile.getSample(fileId: 5, fileName: "big.png")
            ))
        }
        XCTAssertEqual(imageDataURL(totalChars: limit).count, limit)
        XCTAssertEqual(row(imageDataURL(totalChars: limit))?.thumb, imageDataURL(totalChars: limit))
        XCTAssertNil(row(imageDataURL(totalChars: limit + 1))?.thumb, "oversized previews are dropped, never truncated")
        XCTAssertEqual(row(imageDataURL(totalChars: limit + 1))?.file?.name, "big.png",
                       "the file pointer lets the desktop fetch the full media instead")
    }

    func testHistoryRowCarriesGroupMemberAuthor() throws {
        let item = ChatItem.getSample(
            13, .groupRcv(groupMember: GroupMember.sampleData),
            Date(timeIntervalSince1970: 1_700_000_500), "group hi", .rcvRead
        )
        let row = try XCTUnwrap(PopopxDeviceSyncOps.historyRow(apiId: 9, item: item))
        XCTAssertEqual(row.author, "abcd", "the member id MESSAGE frames use as author")
        XCTAssertEqual(row.dir, "rcv")
        XCTAssertEqual(row.type, "text")
    }

    func testHistoryStatusTextMapsEveryFamily() {
        XCTAssertEqual(PopopxDeviceSyncOps.historyStatusText(.sndNew), "snd-new")
        XCTAssertEqual(PopopxDeviceSyncOps.historyStatusText(.sndSent(sndProgress: .complete)), "snd-sent")
        XCTAssertEqual(PopopxDeviceSyncOps.historyStatusText(.sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)), "snd-rcvd")
        XCTAssertEqual(PopopxDeviceSyncOps.historyStatusText(.sndErrorAuth), "snd-error")
        XCTAssertEqual(PopopxDeviceSyncOps.historyStatusText(.rcvNew), "rcv-new")
        XCTAssertEqual(PopopxDeviceSyncOps.historyStatusText(.rcvRead), "rcv-read")
        XCTAssertEqual(PopopxDeviceSyncOps.historyStatusText(.invalid(text: "x")), "invalid")
        XCTAssertEqual(PopopxDeviceSyncOps.historyFileStatusText(.sndStored), "stored")
        XCTAssertEqual(PopopxDeviceSyncOps.historyFileStatusText(.rcvTransfer(rcvProgress: 1, rcvTotal: 2)), "transfer")
        XCTAssertEqual(PopopxDeviceSyncOps.historyFileStatusText(.sndComplete), "complete")
        XCTAssertEqual(PopopxDeviceSyncOps.historyFileStatusText(.rcvCancelled), "cancelled")
    }

    /// The sealed JSON contract: the original five row keys are untouched (an old receiver keeps
    /// importing), and the rich fields appear only when they carry a value.
    func testHistoryPayloadJSONKeepsLegacyKeysAndAddsRichFields() throws {
        let file = PopopxDeviceSyncOps.PopopxHistoryFile(
            name: "a.txt", size: 1, proto: "xftp", source: "a.txt", key: "k", nonce: "n",
            status: "complete", expiresMs: nil
        )
        let quote = PopopxDeviceSyncOps.PopopxHistoryQuote(msg: 2, ts: 3, text: "q")
        let row = PopopxDeviceSyncOps.PopopxHistoryRow(
            chat: 1, msg: 2, ts: 3, text: "t", dir: "snd",
            type: "file", status: "snd-sent", author: "abcd", thumb: "d", file: file, quote: quote
        )
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let plain = try encoder.encode(PopopxDeviceSyncOps.PopopxHistoryPayload(messages: [row]))
        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: plain) as? [String: Any])
        let messages = try XCTUnwrap(object["messages"] as? [[String: Any]])
        XCTAssertEqual(
            Set(messages[0].keys),
            ["chat", "msg", "ts", "text", "dir", "type", "status", "author", "thumb", "file", "quote"],
            "nil fields are absent; the legacy five keys always travel"
        )
        let fileObject = try XCTUnwrap(messages[0]["file"] as? [String: Any])
        XCTAssertEqual(Set(fileObject.keys), ["name", "size", "proto", "source", "key", "nonce", "status"])
        let quoteObject = try XCTUnwrap(messages[0]["quote"] as? [String: Any])
        XCTAssertEqual(Set(quoteObject.keys), ["msg", "ts", "text"])
    }

    // MARK: - Profile snapshot

    private func localProfile(
        displayName: String = "alice",
        fullName: String = "Alice Full",
        shortDescr: String? = nil,
        image: String? = nil
    ) -> LocalProfile {
        LocalProfile(
            profileId: 1, displayName: displayName, fullName: fullName,
            shortDescr: shortDescr, image: image, localAlias: ""
        )
    }

    func testProfileSnapshotTrimsAndRequiresName() throws {
        let snapshot = try XCTUnwrap(PopopxDeviceSyncOps.profileSnapshot(
            from: localProfile(displayName: "  Alice  ", shortDescr: "   ", image: " avatar-data ")
        ))
        XCTAssertEqual(snapshot.displayName, "Alice")
        XCTAssertEqual(snapshot.fullName, "Alice Full")
        XCTAssertNil(snapshot.shortDescr, "blank fields are absent, not empty strings")
        XCTAssertEqual(snapshot.image, "avatar-data")
        XCTAssertNil(PopopxDeviceSyncOps.profileSnapshot(from: localProfile(displayName: "   ")),
                     "a blank display name must not produce a frame the Mac rejects wholesale")
    }

    /// The payload keys are the exact four `PhoneProfileSnapshot.fromPayload` reads on the Mac.
    func testProfileEnvelopeMatchesMacContract() throws {
        let snapshot = PopopxProfileSnapshot(
            displayName: "Alice", fullName: "Alice Full", shortDescr: nil, image: "avatar-b64"
        )
        let envelope = PopopxDeviceSyncOps.profileEnvelope(snapshot)
        XCTAssertEqual(envelope.kind, .profileSnapshot)
        XCTAssertTrue(envelope.id.hasPrefix("profile-"))
        XCTAssertEqual(envelope.payload.map(\.key), ["displayName", "fullName", "image"])
        let decoded = try XCTUnwrap(PopopxSyncWire.decode(PopopxSyncWire.encode(envelope)))
        XCTAssertEqual(decoded.payload.map(\.key), ["displayName", "fullName", "image"])
        XCTAssertEqual(decoded.value("image"), "avatar-b64")

        let withBio = PopopxDeviceSyncOps.profileEnvelope(PopopxProfileSnapshot(
            displayName: "A", fullName: "B", shortDescr: "bio", image: nil
        ))
        XCTAssertEqual(withBio.payload.map(\.key), ["displayName", "fullName", "shortDescr"],
                       "empty fields are omitted rather than shipped blank")
    }

    func testProfileSignatureTracksIdentityFields() {
        let base = PopopxProfileSnapshot(
            displayName: "Alice", fullName: "Alice Full", shortDescr: nil, image: nil
        )
        let signature = PopopxDeviceSyncOps.profileSignature(base)
        XCTAssertEqual(signature, PopopxDeviceSyncOps.profileSignature(base))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.profileSignature(PopopxProfileSnapshot(
            displayName: "Alice2", fullName: "Alice Full", shortDescr: nil, image: nil
        )))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.profileSignature(PopopxProfileSnapshot(
            displayName: "Alice", fullName: "Alice Full", shortDescr: nil, image: "img"
        )))
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.profileSignature(PopopxProfileSnapshot(
            displayName: "Alice", fullName: "Alice Full", shortDescr: "bio", image: nil
        )))
    }

    // MARK: - Gift cards snapshot

    private func voucher(
        id: String,
        period: PopopxNodeBadgePeriod? = nil,
        credits: Int? = nil,
        state: PopopxVoucherState = .unused,
        mintedAtMs: Int64,
        redeemedAtMs: Int64? = nil
    ) -> PopopxNodeVoucher {
        PopopxNodeVoucher(
            voucherId: id, period: period, creditsAmount: credits, state: state,
            mintedAtMs: mintedAtMs, transactionId: "tx-\(id)", jwsDigest: "jws-digest-\(id)",
            codeDigest: nil, redeemedAtMs: redeemedAtMs, grantBase64URL: nil
        )
    }

    func testGiftCardsSnapshotSortsKindsAndWatermark() {
        let snapshot = PopopxDeviceSyncOps.giftCardsSnapshot(vouchers: [
            voucher(id: "v-badge", period: .monthly, mintedAtMs: 1_000),
            voucher(id: "v-credits", credits: 500, state: .redeemed, mintedAtMs: 500, redeemedAtMs: 4_000),
            voucher(id: "v-new", period: .annual, mintedAtMs: 3_000),
        ], nowMs: 9_000)
        XCTAssertEqual(snapshot.vouchers.map(\.id), ["v-new", "v-badge", "v-credits"], "newest mint first")
        XCTAssertEqual(snapshot.vouchers.map(\.kind), ["badge", "badge", "credits"])
        XCTAssertEqual(snapshot.vouchers.map(\.state), ["unused", "unused", "redeemed"])
        XCTAssertEqual(snapshot.vouchers.last?.credits, 500)
        XCTAssertNil(snapshot.vouchers.last?.period, "a credit voucher carries no badge period")
        XCTAssertEqual(snapshot.watermarkMs, 4_000, "watermark is the newest mint or redemption")
        XCTAssertEqual(snapshot.updatedAtMs, 9_000)

        let empty = PopopxDeviceSyncOps.giftCardsSnapshot(vouchers: [], nowMs: 1)
        XCTAssertTrue(empty.vouchers.isEmpty)
        XCTAssertEqual(empty.watermarkMs, 0)
    }

    /// Holdings ship sealed; the receipt digest, redemption-code digest and grant never do.
    func testGiftCardsEnvelopeSealsTheWallet() throws {
        let snapshot = PopopxDeviceSyncOps.giftCardsSnapshot(
            vouchers: [voucher(id: "v-badge-1", period: .monthly, mintedAtMs: 1_000)], nowMs: 2_000
        )
        let envelope = try XCTUnwrap(PopopxDeviceSyncOps.giftCardsEnvelope(snapshot, token: routingToken))
        XCTAssertEqual(envelope.kind, .giftCardsSnapshot)
        XCTAssertEqual(envelope.payload.map(\.key), ["alg", "iv", "data"])
        XCTAssertEqual(envelope.id, "gift-2000")

        let wire = PopopxSyncWire.encode(envelope)
        XCTAssertTrue(wire.hasPrefix("PPXSYNC1|GIFT_CARDS_SNAPSHOT|gift-"))
        XCTAssertFalse(wire.contains("v-badge-1"))
        XCTAssertFalse(wire.contains("monthly"))

        let decoded = try XCTUnwrap(PopopxSyncWire.decode(wire))
        let data = try XCTUnwrap(Data(popopxBase64URL: try XCTUnwrap(decoded.value("data"))))
        let iv = try XCTUnwrap(Data(popopxBase64URL: try XCTUnwrap(decoded.value("iv"))))
        let plain = try XCTUnwrap(PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: routingToken))
        XCTAssertEqual(try JSONDecoder().decode(PopopxGiftCardsSnapshot.self, from: plain), snapshot)
        XCTAssertNil(PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: "other-token-0123456789"))

        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: plain) as? [String: Any])
        XCTAssertEqual(Set(object.keys), ["vouchers", "watermarkMs", "updatedAtMs"])
        let vouchers = try XCTUnwrap(object["vouchers"] as? [[String: Any]])
        XCTAssertEqual(Set(vouchers[0].keys), ["id", "kind", "period", "state", "mintedAtMs"],
                       "only holdings ship — no jwsDigest, codeDigest or grant envelope")
    }

    func testGiftCardsSignatureIgnoresTimestampButTracksState() {
        let base = PopopxDeviceSyncOps.giftCardsSnapshot(
            vouchers: [voucher(id: "v1", period: .monthly, mintedAtMs: 1_000)], nowMs: 5_000
        )
        let signature = PopopxDeviceSyncOps.giftCardsSignature(base)
        let later = PopopxDeviceSyncOps.giftCardsSnapshot(
            vouchers: [voucher(id: "v1", period: .monthly, mintedAtMs: 1_000)], nowMs: 6_000
        )
        XCTAssertEqual(signature, PopopxDeviceSyncOps.giftCardsSignature(later),
                       "a fresh updatedAtMs alone must not trigger a resend")
        let redeemed = PopopxDeviceSyncOps.giftCardsSnapshot(
            vouchers: [voucher(id: "v1", period: .monthly, state: .redeemed, mintedAtMs: 1_000, redeemedAtMs: 4_000)],
            nowMs: 5_000
        )
        XCTAssertNotEqual(signature, PopopxDeviceSyncOps.giftCardsSignature(redeemed))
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

/// Drives the real `authorize` path against a loopback double of the Mac's Phase 3 step-one
/// listener. The double applies the same rule the Kotlin `PopopxLinkDeviceSession.handle` does —
/// `parts[0] == "PPX-LINK"` and the token at index 2 must equal the offer's — and answers with the
/// four-token receipt (`PPX-LINK-ACK 1 <did> <urlencoded-json>`). Loopback UDP only; no real host
/// is contacted and the fixtures use loopback addresses exclusively.
@MainActor
final class PopopxLinkHandshakeLoopbackTests: XCTestCase {

    private let token = "ppx-test-token-0123456789abcdef"
    private let deviceId = "DID-1"
    private let queue = DispatchQueue(label: "popopx.test.link-double")
    private var sock: Int32 = -1
    private var port: Int = 0
    private var readSource: DispatchSourceRead?
    private var startedAt = Date()
    /// Datagrams younger than this are swallowed (models a lossy first burst); the double answers
    /// the first handshake that arrives after it, like the Mac's cached-receipt retransmit path.
    private var answerAfter: TimeInterval = 0
    private var handshakeTexts: [String] = []
    private var doubleFailure: String?

    override func setUpWithError() throws {
        sock = socket(AF_INET, SOCK_DGRAM, 0)
        XCTAssertGreaterThanOrEqual(sock, 0, "cannot open the test double's socket")
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        var loopback = in_addr()
        inet_pton(AF_INET, "127.0.0.1", &loopback)
        addr.sin_addr = loopback
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(sock, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        XCTAssertEqual(bound, 0, "cannot bind the test double to loopback")
        var local = sockaddr_in()
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        let named = withUnsafeMutablePointer(to: &local) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getsockname(sock, $0, &length)
            }
        }
        XCTAssertEqual(named, 0)
        port = Int(UInt16(bigEndian: local.sin_port))

        startedAt = Date()
        // A read source, not a blocking receive loop: the handler returns as soon as the socket
        // drains, so `queue.sync` state reads can never wait on an occupied serial queue, and
        // `cancel()` gives the teardown a deterministic stop instead of an fd-close race.
        let source = DispatchSource.makeReadSource(fileDescriptor: sock, queue: queue)
        source.setEventHandler { [weak self] in self?.drain() }
        readSource = source
        source.resume()
    }

    override func tearDownWithError() throws {
        readSource?.cancel()
        readSource = nil
        queue.sync {}
        if sock >= 0 {
            close(sock)
            sock = -1
        }
        PopopxDeviceSyncManager.shared.stop()
        PopopxLinkedDeviceStore.clear()
        PopopxSyncJournal.shared.reset()
    }

    // MARK: - The Mac double

    private func drain() {
        var buffer = [UInt8](repeating: 0, count: 2048)
        while true {
            var from = sockaddr_storage()
            var fromLength = socklen_t(MemoryLayout<sockaddr_storage>.size)
            let count = withUnsafeMutablePointer(to: &from) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    recvfrom(sock, &buffer, buffer.count, MSG_DONTWAIT, $0, &fromLength)
                }
            }
            guard count > 0 else { return }
            let text = String(decoding: buffer[0..<count], as: UTF8.self)
            handle(text, from: from, fromLength: fromLength)
        }
    }

    /// The Kotlin listener's acceptance rule, nothing more: a retransmission after `answerAfter`
    /// is answered exactly like the first handshake would have been (cached receipt semantics).
    private func handle(_ text: String, from: sockaddr_storage, fromLength: socklen_t) {
        let parts = text.split(separator: " ")
        guard parts.count >= 3, parts[0] == "PPX-LINK", parts[1] == "1" else { return }
        handshakeTexts.append(text)
        guard Date().timeIntervalSince(startedAt) >= answerAfter, parts[2] == Substring(token) else { return }
        let body = formEncode("{\"status\":\"authorized\",\"deviceId\":\"\(deviceId)\",\"sync\":0,\"roster\":0}")
        let receipt = "PPX-LINK-ACK 1 \(deviceId) \(body)"
        let payload = Array(receipt.utf8)
        var destination = from
        let sent = payload.withUnsafeBytes { bytes in
            withUnsafePointer(to: &destination) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    sendto(sock, bytes.baseAddress, payload.count, 0, $0, fromLength)
                }
            }
        }
        if sent != payload.count { doubleFailure = "receipt sendto failed" }
    }

    private func handshakeSnapshot() -> [String] {
        queue.sync { handshakeTexts }
    }

    // MARK: - Fixtures

    private func offerURI() -> String {
        "popopx://link-device?v=1&device=x&did=\(deviceId)&token=\(token)"
            + "&name=\(formEncode("Office Mac"))&lan=127.0.0.1&port=\(port)&iat=1&exp=4102444800000&sig=x"
    }

    private func pendingOffer() throws -> PopopxDeviceSyncManager.PendingLinkOffer {
        let offer = try XCTUnwrap(PopopxLinkOffer.parse(from: offerURI()), "fixture is not a link-device offer")
        return PopopxDeviceSyncManager.PendingLinkOffer(offer: offer, attach: .url)
    }

    // MARK: - Tests

    func testAuthorizeLinksWhenTheMacAnswersImmediately() async throws {
        queue.sync { answerAfter = 0 }
        let pending = try pendingOffer()
        let result = await PopopxDeviceSyncManager.shared.authorize(pending, syncHistory: false, note: "Test Mac")
        XCTAssertEqual(result, .linked)
        XCTAssertNil(queue.sync { doubleFailure })

        let first = try XCTUnwrap(handshakeSnapshot().first)
        let parts = first.split(separator: " ")
        XCTAssertEqual(parts.count, 4)
        XCTAssertEqual(parts[0], "PPX-LINK")
        XCTAssertEqual(parts[1], "1")
        XCTAssertEqual(parts[2], Substring(token), "the Mac splices the token from index 2")

        let record = try XCTUnwrap(PopopxLinkedDeviceStore.record)
        XCTAssertEqual(record.deviceId, deviceId)
        XCTAssertEqual(record.lanAddress, "127.0.0.1")
        XCTAssertEqual(record.syncPort, port)
        XCTAssertFalse(record.syncHistory, "step one never carries a chat-history choice")
        XCTAssertEqual(PopopxLinkedDeviceStore.token, token)
    }

    /// The reported field failure: the first burst is lost while the Mac is still listening. The
    /// Mac re-answers retransmissions from its cached receipt for 30 s, so the phone must keep
    /// re-sending inside its wait window instead of failing on the first 2.5 s.
    func testAuthorizeLinksWhenTheMacAnswersOnlyARetransmission() async throws {
        queue.sync { answerAfter = 3.0 }
        let pending = try pendingOffer()
        let result = await PopopxDeviceSyncManager.shared.authorize(pending, syncHistory: false, note: "")
        XCTAssertEqual(result, .linked, "the wait must outlive a lost first burst")
        XCTAssertNil(queue.sync { doubleFailure })
        XCTAssertGreaterThanOrEqual(handshakeSnapshot().count, 4, "at least one retransmission past the first three sends")
        XCTAssertNotNil(PopopxLinkedDeviceStore.record)
    }

    @MainActor
    func testAuthorizeReportsNoAcknowledgementAndPersistsNothing() async throws {
        queue.sync { answerAfter = .infinity }
        // The production window waits out the first-use Local Network permission prompt; this
        // test pins the failure path, not the duration, so it shortens the wait.
        PopopxDeviceSyncManager.shared.ackWaitWindowOverride = .milliseconds(1_200)
        defer { PopopxDeviceSyncManager.shared.ackWaitWindowOverride = nil }
        let pending = try pendingOffer()
        let result = await PopopxDeviceSyncManager.shared.authorize(pending, syncHistory: false, note: "")
        XCTAssertEqual(result, .noAcknowledgement)
        XCTAssertNil(PopopxLinkedDeviceStore.record, "an unconfirmed attempt must leave the store untouched")
        XCTAssertNil(PopopxLinkedDeviceStore.token)
        XCTAssertNil(PopopxDeviceSyncManager.shared.linkedDevice)
        XCTAssertGreaterThanOrEqual(handshakeSnapshot().count, 3)
    }

    /// The receipt wait must outlast the first-use Local Network permission prompt (iOS drops
    /// the datagrams sent while it is up) while staying inside the Mac's 30 s receipt linger.
    @MainActor
    func testAckWaitWindowOutlastsThePermissionPromptAndTheLinger() {
        XCTAssertGreaterThanOrEqual(PopopxDeviceSyncManager.ackWaitWindow, .seconds(15))
        XCTAssertLessThan(PopopxDeviceSyncManager.ackWaitWindow, .seconds(30))
    }
}

private extension String {
    /// `contains` for the readable assertion above; the plain call would be ambiguous under XCTest.
    func contains(_ needle: String, excluding prefix: String) -> Bool {
        String(dropFirst(prefix.count)).contains(needle)
    }
}
