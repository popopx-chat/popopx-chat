//
//  PopopxBusinessRedeemTests.swift
//  POPOPX Snapshots
//
//  Pins the suite v1.2.0 redeem join end to end, minus the network:
//
//  1. The extended link grammar — the `bct_…` token (as `channel`, `token` or `code`), the suite's
//     SHA-256 hex fingerprint beside the legacy base64url one, and the optional `gateway`/`host`
//     parameter. The legacy SMP form must keep parsing exactly as before.
//  2. The client's verification chain — a 200 only becomes a stored receipt when
//     `sha256(service_public_key).hex()` equals the scanned fingerprint and the identity card's
//     Ed25519 signature verifies over the suite's canonical JSON. Every tamper answers
//     `.identityMismatch`; token, transport and envelope failures map to their own cases.
//  3. The canonical serialization itself, pinned against the exact bytes Python's
//     `json.dumps(sort_keys=True, separators=(",",":"), ensure_ascii=False)` produces.
//  4. Session persistence — the new `session_token`/`gateway` fields round-trip, and a blob written
//     before this round still decodes with them nil.
//

import CryptoKit
import XCTest
@testable import POPOPX

final class PopopxBusinessRedeemTests: XCTestCase {

    // MARK: - Fixtures

    private func b64url(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    private func hexSHA256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// A gateway-shaped redeem response for `serviceId`, signed by `key` whose SHA-256 fingerprint is
    /// what the link must pin.
    private func receiptFixture(
        serviceId: String = "shop.one",
        key: Curve25519.Signing.PrivateKey,
        displayName: String = "Tea House",
        merchantOperator: String? = nil,
        scopes: [String] = ["order.status", "booking.create"]
    ) -> (fingerprint: String, response: (Int, Data)) {
        let fingerprint = hexSHA256(key.publicKey.rawRepresentation)
        let publicKeyB64 = b64url(key.publicKey.rawRepresentation)
        var merchant: [String: Any] = [
            "service_id": serviceId,
            "display_name": displayName,
            "service_public_key": publicKeyB64,
        ]
        if let merchantOperator { merchant["operator"] = merchantOperator }
        var card: [String: Any] = [
            "schema": "popopx.business.card.v1",
            "card_id": "bcard_0123456789abcdef0123",
            "card_type": "merchant_profile",
            "merchant": [
                "service_id": serviceId,
                "display_name": displayName,
                "fingerprint": fingerprint,
            ],
            "fields": [
                "merchant_id": "mch_1",
                "industry": "retail",
                "description": "茶馆",
                "welcome_message": "Welcome!",
                "routing_mode": "manual",
            ],
            "actions": [[
                "action_id": "open_catalog",
                "label": "Browse catalog",
                "endpoint": "/api/v1/business/catalog",
                "payload_schema": ["type": "object", "properties": [String: Any]()],
                "requires_confirmation": false,
            ]],
            "issued_at_ms": 1_734_000_000_000 as Int64,
        ]
        let canonical = PopopxBusinessRedeemClient.canonicalCardBytes(card)!
        let signature = try! key.signature(for: canonical)
        card["signature"] = b64url(signature)
        let root: [String: Any] = [
            "ok": true,
            "pairwise_connection_id": "pw_abcdef0123",
            "session_token": "bcs_session_1",
            "consent": [
                "pairwise_connection_id": "pw_abcdef0123",
                "scopes": scopes,
                "status": "active",
            ],
            "merchant": merchant,
            "card": card,
        ]
        let data = try! JSONSerialization.data(withJSONObject: root)
        return (fingerprint, (200, data))
    }

    private func link(
        serviceId: String = "shop.one",
        fingerprint: String,
        extra: String = "channel=bct_token-1"
    ) -> String {
        "popopx://service/\(serviceId)?fp=\(fingerprint)&\(extra)"
    }

    private func client(
        transport: PopopxBusinessHTTPTransport,
        gateway: String? = nil
    ) -> PopopxBusinessRedeemClient {
        var client = PopopxBusinessRedeemClient()
        client.transport = transport
        client.defaults = UserDefaults(suiteName: "popopx.redeem.tests.\(UUID().uuidString)")!
        client.configuredGateway = { gateway }
        return client
    }

    private final class RedeemTransportStub: PopopxBusinessHTTPTransport, @unchecked Sendable {
        private let lock = NSLock()
        private let response: (Int, Data)
        private var captured: [(url: URL, body: [String: Any])] = []

        init(_ response: (Int, Data) = (500, Data())) {
            self.response = response
        }

        var requests: [(url: URL, body: [String: Any])] {
            lock.lock(); defer { lock.unlock() }
            return captured
        }

        func post(url: URL, body: Data, timeout: TimeInterval) async throws -> (status: Int, data: Data) {
            lock.lock()
            let parsed = (try? JSONSerialization.jsonObject(with: body)) as? [String: Any] ?? [:]
            captured.append((url, parsed))
            lock.unlock()
            return response
        }
    }

    // MARK: - 1 · Link grammar

    func testSuiteRedeemLinkParsesHexFingerprintAndBctChannel() throws {
        let fp = hexSHA256(Data("suite-key".utf8))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp)))
        XCTAssertEqual(parsed.serviceId, "shop.one")
        XCTAssertEqual(parsed.fingerprint, fp)
        XCTAssertEqual(parsed.redeemToken, "bct_token-1", "the bct_ channel is the redeem token")
        XCTAssertNil(parsed.channel, "a redeem link has no SMP channel")
        XCTAssertNil(parsed.gateway)
    }

    func testTokenAndCodeParametersAreRecognizedAndTokenWins() throws {
        let fp = hexSHA256(Data("k".utf8))
        let tokenFirst = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fp, extra: "channel=bct_chan&token=bct_explicit&code=bct_code"
        )))
        XCTAssertEqual(tokenFirst.redeemToken, "bct_explicit")
        XCTAssertNil(tokenFirst.channel)

        let codeOnly = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fp, extra: "channel=bct_chan&code=bct_code"
        )))
        XCTAssertEqual(codeOnly.redeemToken, "bct_code")
    }

    func testRedeemTokenMustCarryThePrefixAndMayNotRepeat() throws {
        let fp = hexSHA256(Data("k".utf8))
        // A prefix-less channel stays a legacy SMP channel — not a redeem token.
        let legacy = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp, extra: "channel=not-a-bct-token")))
        XCTAssertNil(legacy.redeemToken)
        XCTAssertEqual(legacy.channel, "not-a-bct-token")

        XCTAssertNil(PopopxServiceLink.parse(link(fingerprint: fp, extra: "channel=bct_a&token=nope")),
                     "an explicit token without the prefix is malformed")
        XCTAssertNil(PopopxServiceLink.parse(link(fingerprint: fp, extra: "channel=bct_a&token=bct_b&token=bct_c")))
        XCTAssertNil(PopopxServiceLink.parse(link(fingerprint: fp, extra: "channel=bct_a&gateway=x&gateway=y")))
    }

    func testGatewayAndHostAreValidatedAndNormalized() throws {
        let fp = hexSHA256(Data("k".utf8))
        let carried = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fp,
            extra: "channel=bct_a&gateway=\(percentEncoded("https://gateway.example.invalid/"))"
        )))
        XCTAssertEqual(carried.gateway, "https://gateway.example.invalid")

        // Plain http survives only for local-network gateways; cleartext to any other host is refused.
        let viaHost = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fp,
            extra: "channel=bct_a&host=\(percentEncoded("http://127.0.0.1:8090"))"
        )))
        XCTAssertEqual(viaHost.gateway, "http://127.0.0.1:8090", "loopback http is the local-suite allowance")
        XCTAssertNotNil(PopopxBusinessGateway.normalizedBaseURL("http://localhost:8090"))
        XCTAssertNil(PopopxBusinessGateway.normalizedBaseURL("http://192.0.2.10:8090"),
                     "cleartext is local-network-only")
        XCTAssertNil(PopopxBusinessGateway.normalizedBaseURL("http://shop.example.com"),
                     "cleartext is local-network-only")

        let gatewayWins = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fp,
            extra: "channel=bct_a&gateway=\(percentEncoded("https://gw.example.invalid"))"
                + "&host=\(percentEncoded("https://other.example.invalid"))"
        )))
        XCTAssertEqual(gatewayWins.gateway, "https://gw.example.invalid")

        // Broken address hints are dropped, never fatal: the token remains valid.
        let broken = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fp,
            extra: "channel=bct_a&gateway=\(percentEncoded("ftp://gw.example.invalid"))"
        )))
        XCTAssertNil(broken.gateway)
        XCTAssertEqual(broken.redeemToken, "bct_a")

        XCTAssertNil(PopopxBusinessGateway.normalizedBaseURL("https://user:pass@gw.example.invalid"))
        XCTAssertNil(PopopxBusinessGateway.normalizedBaseURL("https://gw.example.invalid?x=1"))
        XCTAssertNil(PopopxBusinessGateway.normalizedBaseURL("https:///nohost"))
    }

    func testLocalNetworkCleartextGatewayIsAcceptedAndPublicCleartextStaysRefused() throws {
        let fp = hexSHA256(Data("k".utf8))
        for gateway in [
            "http://192.168.1.23:18920",
            "http://10.0.0.5:18920",
            "http://172.16.0.5:18920",
            "http://172.31.255.1:18920",
            "http://169.254.1.1:18920",
            "http://127.0.0.1:18920",
            "http://localhost:18920",
            "http://macnode.local:18920",
            "http://[fc00::1]:18920",
            "http://[fe80::1]:18920",
        ] {
            XCTAssertNotNil(PopopxBusinessGateway.normalizedBaseURL(gateway), gateway)
        }
        for refused in [
            "http://192.0.2.10:8090",
            "http://8.8.8.8:18920",
            "http://172.32.0.1:18920",
            "http://shop.example.com",
            "http://notlocal:18920",
            "http://[2001:db8::1]:18920",
            "https://user:pass@gw.example.invalid",
            "ftp://192.168.1.23:18920",
        ] {
            XCTAssertNil(PopopxBusinessGateway.normalizedBaseURL(refused), refused)
        }

        let parsed = try XCTUnwrap(PopopxServiceLink.parse("popopx://service/net.mac.video?fp=\(fp)"
            + "&channel=bct_tok&gateway=\(percentEncoded("http://192.168.1.23:18920"))"))
        XCTAssertEqual(parsed.serviceId, "net.mac.video")
        XCTAssertEqual(parsed.gateway, "http://192.168.1.23:18920")
        XCTAssertEqual(parsed.redeemToken, "bct_tok")
    }

    func testUppercaseHexFingerprintIsNormalized() throws {
        let fp = hexSHA256(Data("k".utf8)).uppercased()
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp)))
        XCTAssertEqual(parsed.fingerprint, fp.lowercased())
    }

    func testLegacyChannelLinksKeepTheSmpFlow() throws {
        let legacyFP = b64url(Data(repeating: 7, count: 32))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: legacyFP, extra: "channel=abc%2Fdef")))
        XCTAssertEqual(parsed.channel, "abc/def")
        XCTAssertNil(parsed.redeemToken)
        XCTAssertEqual(parsed.fingerprint, legacyFP)
    }

    func testScanRouterClaimsTheSuiteLinkForm() {
        let fp = hexSHA256(Data("k".utf8))
        guard case let .businessService(text) = PopopxScanRouter.classify(link(fingerprint: fp)) else {
            return XCTFail("the suite link must classify as a business service")
        }
        XCTAssertEqual(text, link(fingerprint: fp))
    }

    // MARK: - 2 · Canonical serialization

    /// Byte-for-byte the suite's `commerce.ed25519.canonical_json`: sorted keys, compact separators,
    /// raw UTF-8, unescaped slashes.
    func testCanonicalCardBytesMatchTheSuiteSerialisation() throws {
        let card: [String: Any] = [
            "b": 2,
            "a": "https://gateway.example.invalid/api",
            "nested": ["z": true, "m": [1, 2, 3], "empty": [String: Any]()],
            "unicode": "茶馆",
            "signature": "stripped",
        ]
        let data = try XCTUnwrap(PopopxBusinessRedeemClient.canonicalCardBytes(card))
        XCTAssertEqual(
            String(decoding: data, as: UTF8.self),
            #"{"a":"https://gateway.example.invalid/api","b":2,"nested":{"empty":{},"m":[1,2,3],"z":true},"unicode":"茶馆"}"#
        )
    }

    // MARK: - 3 · Redeem outcomes

    func testRedeemSuccessYieldsTheVerifiedReceipt() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let fixture = receiptFixture(key: key)
        let transport = RedeemTransportStub(fixture.response)
        let redeemer = client(transport: transport, gateway: "https://gw.example.invalid")
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fixture.fingerprint)))

        let outcome = await redeemer.redeem(link: parsed)
        guard case let .success(receipt) = outcome else {
            return XCTFail("expected success, got \(outcome)")
        }
        XCTAssertEqual(receipt.serviceId, "shop.one")
        XCTAssertEqual(receipt.displayName, "Tea House")
        XCTAssertEqual(receipt.pairwiseConnectionID, "pw_abcdef0123")
        XCTAssertEqual(receipt.sessionToken, "bcs_session_1")
        XCTAssertEqual(receipt.scopes, ["order.status", "booking.create"])
        XCTAssertEqual(receipt.fingerprint, fixture.fingerprint)
        XCTAssertEqual(receipt.gateway, "https://gw.example.invalid")

        let request = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(request.url.absoluteString, "https://gw.example.invalid/api/v1/business/connect/redeem")
        XCTAssertEqual(request.body["token"] as? String, "bct_token-1")
        let nonce = try XCTUnwrap(request.body["client_nonce"] as? String)
        XCTAssertTrue(PopopxBusinessRedeemClient.isValidNonce(nonce), "nonce must match the suite pattern")
        XCTAssertEqual(nonce, redeemer.nonce(for: "https://gw.example.invalid", serviceId: "shop.one"))
    }

    func testNonceIsStablePerGatewayAndService() {
        let defaults = UserDefaults(suiteName: "popopx.redeem.tests.\(UUID().uuidString)")!
        var first = PopopxBusinessRedeemClient()
        first.defaults = defaults
        let a1 = first.nonce(for: "https://gw.example.invalid", serviceId: "shop.one")
        let a2 = first.nonce(for: "https://gw.example.invalid", serviceId: "shop.one")
        let b = first.nonce(for: "https://gw.example.invalid", serviceId: "shop.two")
        let c = first.nonce(for: "https://other.example.invalid", serviceId: "shop.one")
        XCTAssertEqual(a1, a2, "the same relationship must reuse its nonce")
        XCTAssertNotEqual(a1, b)
        XCTAssertNotEqual(a1, c)

        var second = PopopxBusinessRedeemClient()
        second.defaults = defaults
        XCTAssertEqual(second.nonce(for: "https://gw.example.invalid", serviceId: "shop.one"), a1,
                       "the nonce must survive a new client instance")
    }

    func testRedeemRefusesMismatchedFingerprint() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let fixture = receiptFixture(key: key)
        let otherFP = hexSHA256(Data("another-key".utf8))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: otherFP)))
        let outcome = await client(transport: RedeemTransportStub(fixture.response),
                                   gateway: "https://gw.example.invalid").redeem(link: parsed)
        XCTAssertEqual(outcome, .failure(.identityMismatch))
    }

    func testRedeemRefusesATamperedCard() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let fixture = receiptFixture(key: key)
        var root = try XCTUnwrap(JSONSerialization.jsonObject(with: fixture.response.1) as? [String: Any])
        var card = try XCTUnwrap(root["card"] as? [String: Any])
        var fields = try XCTUnwrap(card["fields"] as? [String: Any])
        fields["description"] = "tampered"
        card["fields"] = fields
        root["card"] = card
        let tampered = (200, try JSONSerialization.data(withJSONObject: root))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fixture.fingerprint)))

        let outcome = await client(transport: RedeemTransportStub(tampered),
                                   gateway: "https://gw.example.invalid").redeem(link: parsed)
        XCTAssertEqual(outcome, .failure(.identityMismatch))
    }

    func testRedeemRefusesAKeyThatDoesNotHashToTheFingerprint() async throws {
        let signerKey = Curve25519.Signing.PrivateKey()
        let fixture = receiptFixture(key: signerKey)
        // Merchant publishes a *different* key than the link's fingerprint was minted from.
        let otherKey = Curve25519.Signing.PrivateKey()
        var root = try XCTUnwrap(JSONSerialization.jsonObject(with: fixture.response.1) as? [String: Any])
        var merchant = try XCTUnwrap(root["merchant"] as? [String: Any])
        merchant["service_public_key"] = b64url(otherKey.publicKey.rawRepresentation)
        root["merchant"] = merchant
        let swapped = (200, try JSONSerialization.data(withJSONObject: root))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fixture.fingerprint)))

        let outcome = await client(transport: RedeemTransportStub(swapped),
                                   gateway: "https://gw.example.invalid").redeem(link: parsed)
        XCTAssertEqual(outcome, .failure(.identityMismatch))
    }

    func testRedeemMapsTokenRejection() async throws {
        let body = try JSONSerialization.data(withJSONObject: [
            "ok": false,
            "error": "connection_token_invalid",
            "detail": "the connection token is not active",
        ])
        let transport = RedeemTransportStub((403, body))
        let fp = hexSHA256(Data("k".utf8))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp)))
        let outcome = await client(transport: transport, gateway: "https://gw.example.invalid").redeem(link: parsed)
        XCTAssertEqual(outcome, .failure(.tokenInvalid))
    }

    func testRedeemMapsServerFailureAndMalformedBody() async throws {
        let fp = hexSHA256(Data("k".utf8))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp)))

        let serverError = await client(
            transport: RedeemTransportStub((500, Data("oops".utf8))),
            gateway: "https://gw.example.invalid"
        ).redeem(link: parsed)
        XCTAssertEqual(serverError, .failure(.gatewayUnavailable))

        let malformed = await client(
            transport: RedeemTransportStub((200, Data("not json".utf8))),
            gateway: "https://gw.example.invalid"
        ).redeem(link: parsed)
        XCTAssertEqual(malformed, .failure(.invalidResponse))

        let wrongEnvelope = await client(
            transport: RedeemTransportStub((200, try JSONSerialization.data(withJSONObject: ["ok": true]))),
            gateway: "https://gw.example.invalid"
        ).redeem(link: parsed)
        XCTAssertEqual(wrongEnvelope, .failure(.invalidResponse))
    }

    func testRedeemWithoutGatewayFailsBeforeAnyNetwork() async throws {
        let fp = hexSHA256(Data("k".utf8))
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp)))
        let transport = RedeemTransportStub((200, Data()))
        let outcome = await client(transport: transport, gateway: nil).redeem(link: parsed)
        XCTAssertEqual(outcome, .failure(.noGateway))
        XCTAssertTrue(transport.requests.isEmpty, "no gateway means no request")
    }

    func testRedeemPrefersTheCarriedGatewayOverTheConfiguredOne() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let fixture = receiptFixture(key: key)
        let transport = RedeemTransportStub(fixture.response)
        let redeemer = client(transport: transport, gateway: "https://configured.example.invalid")
        let carried = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fixture.fingerprint,
            extra: "channel=bct_token-1&gateway=\(percentEncoded("https://carried.example.invalid"))"
        )))
        let outcome = await redeemer.redeem(link: carried)
        guard case .success = outcome else { return XCTFail("expected success, got \(outcome)") }
        XCTAssertEqual(transport.requests.first?.url.absoluteString,
                       "https://carried.example.invalid/api/v1/business/connect/redeem")
    }

    /// The required no-preset leg: neither UserDefaults nor Info.plist names an endpoint, and the join
    /// succeeds purely on the decoded `&gateway=` hint — parse, request URL and stored receipt all agree.
    func testCarriedGatewayAloneCompletesTheRedeemWithoutAConfiguredEndpoint() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let fixture = receiptFixture(key: key)
        let transport = RedeemTransportStub(fixture.response)
        let redeemer = client(transport: transport, gateway: nil)
        let carried = "https://carried.example.invalid"
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fixture.fingerprint,
            extra: "channel=bct_token-1&gateway=\(percentEncoded(carried))"
        )))
        XCTAssertEqual(parsed.gateway, carried, "the percent-encoded https hint must URL-decode")

        let outcome = await redeemer.redeem(link: parsed)
        guard case let .success(receipt) = outcome else {
            return XCTFail("expected success, got \(outcome)")
        }
        XCTAssertEqual(receipt.gateway, carried, "the receipt carries the endpoint actually used")
        let request = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(request.url.absoluteString, "\(carried)/api/v1/business/connect/redeem")
        XCTAssertEqual(request.body["token"] as? String, "bct_token-1")
        XCTAssertEqual(request.body["client_nonce"] as? String,
                       redeemer.nonce(for: carried, serviceId: "shop.one"),
                       "the nonce is keyed by the carried gateway")
    }

    /// Loopback plain-http is the local-suite allowance and must reach the request unchanged.
    func testLoopbackHttpGatewayServesTheLocalSuiteRedeem() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let fixture = receiptFixture(key: key)
        let transport = RedeemTransportStub(fixture.response)
        let redeemer = client(transport: transport, gateway: nil)
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(
            fingerprint: fixture.fingerprint,
            extra: "channel=bct_token-1&gateway=\(percentEncoded("http://127.0.0.1:8090"))"
        )))
        let outcome = await redeemer.redeem(link: parsed)
        guard case .success = outcome else { return XCTFail("expected success, got \(outcome)") }
        XCTAssertEqual(transport.requests.first?.url.absoluteString,
                       "http://127.0.0.1:8090/api/v1/business/connect/redeem")
    }

    /// An illegal `gateway` scheme dies at validation: the hint never becomes a request, and with no
    /// configured endpoint the join refuses with `.noGateway` before any network call.
    func testIllegalGatewaySchemeIsRefusedBeforeAnyNetwork() async throws {
        let fp = hexSHA256(Data("k".utf8))
        let refusedHints = [
            "ftp://gw.example.invalid",
            "http://gw.example.invalid",
            "javascript:alert(1)",
            "file:///etc/passwd",
        ]
        for hint in refusedHints {
            XCTAssertNil(PopopxBusinessGateway.normalizedBaseURL(hint), hint)
            let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(
                fingerprint: fp,
                extra: "channel=bct_a&gateway=\(percentEncoded(hint))"
            )), hint)
            XCTAssertNil(parsed.gateway, "an illegal scheme must not survive the grammar: \(hint)")
            XCTAssertEqual(parsed.redeemToken, "bct_a", "only the address hint dies; the token stays valid")

            let transport = RedeemTransportStub((200, Data()))
            let outcome = await client(transport: transport, gateway: nil).redeem(link: parsed)
            XCTAssertEqual(outcome, .failure(.noGateway), hint)
            XCTAssertTrue(transport.requests.isEmpty, "an illegal gateway must not be contacted: \(hint)")
        }
    }

    // MARK: - 4 · Session persistence

    func testSessionRoundTripsRedeemFieldsAndDecodesLegacyBlobs() throws {
        let session = PopopxBusinessSession(
            serviceId: "shop.one",
            pairwiseConnectionID: "pw_1",
            displayName: "Tea House",
            operatorRaw: "",
            fingerprint: hexSHA256(Data("k".utf8)),
            scopes: ["order.status"],
            connectedAtMs: 1,
            contactId: nil,
            sessionToken: "bcs_1",
            gateway: "https://gw.example.invalid"
        )
        let data = try JSONEncoder().encode([session])
        let back = try JSONDecoder().decode([PopopxBusinessSession].self, from: data)
        XCTAssertEqual(back, [session])

        let legacy = #"[{"serviceId":"shop.one","pairwise_connection_id":"pw_1","displayName":"Tea","operatorRaw":"","fingerprint":"FP","scopes":[],"connectedAtMs":1}]"#
        let decoded = try JSONDecoder().decode([PopopxBusinessSession].self, from: Data(legacy.utf8))
        XCTAssertEqual(decoded.first?.serviceId, "shop.one")
        XCTAssertNil(decoded.first?.sessionToken, "a pre-redeem blob decodes with the new fields nil")
        XCTAssertNil(decoded.first?.gateway)
        XCTAssertNil(decoded.first?.contactId)
    }

    private func percentEncoded(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? value
    }
}
