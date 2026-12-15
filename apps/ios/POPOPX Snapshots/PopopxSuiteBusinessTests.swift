//
//  PopopxSuiteBusinessTests.swift
//  POPOPX Snapshots
//
//  Pins the service-suite customer gate (`popopx.business.card.v1`, v1.2.0 gateway):
//
//  1. The strict decoder: shape, compliance (no external payment key on video or digital
//     entitlement cards) and Ed25519 authentication under the key pinned at redeem time. A card
//     signed by Python's canonical JSON verifies byte for byte.
//  2. The gateway HTTP client: identity preview, catalog/orders feeds with per-card verification and
//     refusal counts, action replies, session headers and status/error mapping.
//  3. The action runner: add-to-cart → order summary, confirm/cancel, booking, after-sales, approval,
//     progress and the signed `/h5/` video ticket flow. No action reaches the network with an
//     unverified card, a mismatched session or an off-gateway endpoint.
//  4. The `/h5/` ticket URL resolver and raw-chat signal suppression.
//  5. Verified raw suite cards absorbed from chat bind the contact and update the order cache once,
//     even when the gateway re-signs the same logical order under a fresh random `card_id`.
//

import CryptoKit
import XCTest
@testable import POPOPX

@MainActor
final class PopopxSuiteBusinessTests: XCTestCase {

    // MARK: - Fixtures

    private struct SignedCard {
        let object: [String: Any]
        let data: Data
        let json: String
        let cardId: String
    }

    private struct Response {
        let status: Int
        let data: Data
    }

    private final class SuiteTransportStub: PopopxSuiteHTTPTransport, @unchecked Sendable {
        struct Captured {
            let method: String
            let url: URL
            let headers: [String: String]
            let body: Data?
        }

        private let lock = NSLock()
        private var queue: [Response]
        private var captured: [Captured] = []

        init(_ responses: [Response] = []) {
            self.queue = responses
        }

        var requests: [Captured] {
            lock.lock(); defer { lock.unlock() }
            return captured
        }

        var remaining: Int {
            lock.lock(); defer { lock.unlock() }
            return queue.count
        }

        func request(
            method: String,
            url: URL,
            headers: [String: String],
            body: Data?,
            timeout: TimeInterval
        ) async throws -> (status: Int, data: Data) {
            lock.lock(); defer { lock.unlock() }
            captured.append(Captured(method: method, url: url, headers: headers, body: body))
            guard !queue.isEmpty else { return (599, Data()) }
            let next = queue.removeFirst()
            return (next.status, next.data)
        }
    }

    private func b64url(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    private func hexSHA256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private func jsonData(_ object: Any) -> Data {
        try! JSONSerialization.data(withJSONObject: object)
    }

    private func response(_ object: Any, status: Int = 200) -> Response {
        Response(status: status, data: jsonData(object))
    }

    private func action(
        _ id: String,
        label: String = "Action",
        endpoint: String,
        requiresConfirmation: Bool = false
    ) -> [String: Any] {
        [
            "action_id": id,
            "label": label,
            "endpoint": endpoint,
            "requires_confirmation": requiresConfirmation,
        ]
    }

    private func signedCard(
        cardType: String = "catalog_item",
        fields: [String: Any],
        actions: [[String: Any]] = [],
        key: Curve25519.Signing.PrivateKey,
        serviceId: String = "biz.test",
        displayName: String = "Test Merchant",
        cardId: String? = nil,
        issuedAtMs: Int64 = 1_734_000_000_000
    ) -> SignedCard {
        let id = cardId ?? "bcard_\(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(18))"
        let fingerprint = hexSHA256(key.publicKey.rawRepresentation)
        let card: [String: Any] = [
            "schema": "popopx.business.card.v1",
            "card_id": id,
            "card_type": cardType,
            "merchant": [
                "service_id": serviceId,
                "display_name": displayName,
                "fingerprint": fingerprint,
            ],
            "fields": fields,
            "actions": actions,
            "issued_at_ms": issuedAtMs,
        ]
        let canonical = PopopxBusinessRedeemClient.canonicalCardBytes(card)!
        let signature = try! key.signature(for: canonical)
        var signed = card
        signed["signature"] = b64url(signature)
        let data = jsonData(signed)
        return SignedCard(
            object: signed,
            data: data,
            json: String(decoding: data, as: UTF8.self),
            cardId: id
        )
    }

    private func makeSession(
        key: Curve25519.Signing.PrivateKey,
        serviceId: String,
        gateway: String = "https://gw.example.invalid",
        sessionToken: String? = "bcs_test",
        operatorRaw: String = "self_hosted"
    ) -> PopopxBusinessSession {
        PopopxBusinessSession(
            serviceId: serviceId,
            pairwiseConnectionID: "pw_test_connection",
            displayName: "Test Merchant",
            operatorRaw: operatorRaw,
            fingerprint: hexSHA256(key.publicKey.rawRepresentation),
            scopes: ["order.status", "catalog.read"],
            connectedAtMs: 1_734_000_000_000,
            contactId: nil,
            sessionToken: sessionToken,
            gateway: gateway,
            servicePublicKey: b64url(key.publicKey.rawRepresentation),
            descriptionText: nil,
            industry: nil,
            certificationStatus: nil,
            trustLevel: "self_hosted"
        )
    }

    private func makeClient(_ transport: PopopxSuiteHTTPTransport) -> PopopxSuiteBusinessClient {
        var client = PopopxSuiteBusinessClient()
        client.transport = transport
        return client
    }

    private func refusalCode<T>(_ result: Result<T, PopopxSuiteCardRefusal>) -> String? {
        if case let .failure(refusal) = result { return refusal.code }
        return nil
    }

    private func decoded(_ signed: SignedCard, key: Curve25519.Signing.PrivateKey) -> PopopxSuiteBusinessCard {
        switch PopopxSuiteBusinessCard.parseUnverified(jsonData: signed.data) {
        case let .success(card): return card
        case let .failure(refusal): fatalError("fixture did not parse: \(refusal.code)")
        }
    }

    private func percentEncoded(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? value
    }

    private func suiteLink(
        serviceId: String = "biz.test",
        fingerprint: String,
        gateway: String? = "https://gw.example.invalid",
        token: String = "bct_token"
    ) -> PopopxServiceLink {
        var url = "popopx://service/\(serviceId)?fp=\(fingerprint)&channel=\(token)"
        if let gateway {
            url += "&gateway=\(percentEncoded(gateway))"
        }
        return PopopxServiceLink.parse(url)!
    }

    // MARK: - 1 · Strict decoder

    /// Generated with the suite's Python signer: `json.dumps(sort_keys=True, separators=(",", ":"),
    /// ensure_ascii=False)` over the card minus `signature`. Includes raw UTF-8, an unescaped `/` in a
    /// field and endpoint, and a non-ASCII action label.
    func testPythonSignedVideoCardDecodesByteForByte() throws {
        let publicKey = "elsk7RbZXqri02ojHHg1OcEQ_Rr8G-jxWVFmGU2a7hI"
        let fingerprint = "3577357f165cfe392f211f1fb3aba208c0abcb8494836f44a67325237aab72a5"
        let json = #"{"schema":"popopx.business.card.v1","card_id":"bcard_pythonfixture0001","card_type":"video_content","merchant":{"service_id":"biz.python.fixture","display_name":"Python Fixture","fingerprint":"3577357f165cfe392f211f1fb3aba208c0abcb8494836f44a67325237aab72a5"},"fields":{"video_id":"vid_py_1","title":"紫砂壶 · 冲泡演示/中文","description":"夹具","cover_url":"https://media.example.invalid/cover.jpg","duration_ms":125000,"locked":false,"player_url":"/h5/video/vid_py_1?ticket=vht_fixture"},"actions":[{"action_id":"watch_video","label":"观看","endpoint":"/api/v1/business/videos/vid_py_1/watch","requires_confirmation":false}],"issued_at_ms":1734000000123,"signature":"TGPog0IoAJql9HCPEnGrtD9K8antPnJXKuue5KRQ1mYJrXbO2KJ4b7-HDAA-FjcABFkXM2sXTIBV8pwfzzVeCw"}"#
        let decoded = PopopxSuiteBusinessCard.decode(
            jsonText: json,
            publicKeyBase64URL: publicKey,
            expectedFingerprint: fingerprint
        )
        guard case let .success(card) = decoded else {
            return XCTFail("Python-signed card was refused: \(String(describing: refusalCode(decoded)))")
        }
        XCTAssertEqual(card.cardType, .videoContent)
        XCTAssertEqual(card.cardId, "bcard_pythonfixture0001")
        XCTAssertEqual(card.text("title"), "紫砂壶 · 冲泡演示/中文")
        XCTAssertEqual(card.int("duration_ms"), 125000)
        XCTAssertEqual(card.bool("locked"), false)
        XCTAssertEqual(card.actions.count, 1)
        XCTAssertEqual(card.actions.first?.label, "观看")
        XCTAssertEqual(card.actions.first?.endpoint, "/api/v1/business/videos/vid_py_1/watch")
        XCTAssertTrue(card.verify(publicKeyBase64URL: publicKey, expectedFingerprint: fingerprint))
        XCTAssertNotNil(PopopxSuiteBusinessCardWire.parseVisibleCard(in: json))
    }

    func testTamperingKeyAndFingerprintAreRefused() throws {
        let key = Curve25519.Signing.PrivateKey()
        let card = signedCard(
            fields: [
                "item_id": "item_1",
                "title": "Tea",
                "price_minor": 12800,
                "currency": "USD",
                "fulfillment_type": "physical_goods",
            ],
            actions: [action("add_to_cart", endpoint: "/api/v1/business/cart", requiresConfirmation: true)],
            key: key
        )
        let publicKey = b64url(key.publicKey.rawRepresentation)
        let fingerprint = hexSHA256(key.publicKey.rawRepresentation)
        guard case let .success(verified) = PopopxSuiteBusinessCard.decode(
            jsonData: card.data, publicKeyBase64URL: publicKey, expectedFingerprint: fingerprint
        ) else { return XCTFail("valid card refused") }
        XCTAssertEqual(verified.text("item_id"), "item_1")

        var tampered = card.object
        var fields = tampered["fields"] as! [String: Any]
        fields["price_minor"] = 1
        tampered["fields"] = fields
        let tamperedResult = PopopxSuiteBusinessCard.decode(
            jsonData: jsonData(tampered), publicKeyBase64URL: publicKey, expectedFingerprint: fingerprint
        )
        XCTAssertEqual(refusalCode(tamperedResult), "card_signature_invalid")

        var unsigned = card.object
        unsigned.removeValue(forKey: "signature")
        XCTAssertEqual(refusalCode(PopopxSuiteBusinessCard.decode(
            jsonData: jsonData(unsigned), publicKeyBase64URL: publicKey, expectedFingerprint: fingerprint
        )), "card_signature_invalid")

        XCTAssertEqual(refusalCode(PopopxSuiteBusinessCard.decode(
            jsonData: card.data,
            publicKeyBase64URL: publicKey,
            expectedFingerprint: String(repeating: "a", count: 64)
        )), "card_fingerprint_mismatch")

        let otherKey = Curve25519.Signing.PrivateKey()
        XCTAssertEqual(refusalCode(PopopxSuiteBusinessCard.decode(
            jsonData: card.data,
            publicKeyBase64URL: b64url(otherKey.publicKey.rawRepresentation),
            expectedFingerprint: hexSHA256(otherKey.publicKey.rawRepresentation)
        )), "card_fingerprint_mismatch")

        XCTAssertEqual(refusalCode(PopopxSuiteBusinessCard.decode(
            jsonData: card.data,
            publicKeyBase64URL: "not-a-key",
            expectedFingerprint: fingerprint
        )), "card_public_key_invalid")

        XCTAssertFalse(verified.verify(
            publicKeyBase64URL: b64url(otherKey.publicKey.rawRepresentation),
            expectedFingerprint: hexSHA256(otherKey.publicKey.rawRepresentation)
        ))
    }

    func testComplianceGateRefusesExternalPaymentKeysOnVideoAndDigitalCards() {
        let key = Curve25519.Signing.PrivateKey()
        let blockedTypes: [(String, String?)] = [
            ("video_content", nil),
            ("catalog_item", "digital_entitlement"),
            ("catalog_item", "ai_compute"),
        ]
        for (type, fulfillment) in blockedTypes {
            for keyName in PopopxSuiteLimits.externalPaymentKeys {
                var fields: [String: Any] = ["title": "Locked"]
                if let fulfillment { fields["fulfillment_type"] = fulfillment }
                fields[keyName] = "https://pay.example.invalid/checkout"
                let signed = signedCard(cardType: type, fields: fields, key: key)
                XCTAssertEqual(
                    refusalCode(PopopxSuiteBusinessCard.parseUnverified(jsonData: signed.data)),
                    "compliance_external_payment",
                    "\(type)/\(String(describing: fulfillment))/\(keyName)"
                )
            }
        }
        // Nested objects and odd casing/whitespace do not bypass the gate.
        let nested = signedCard(cardType: "video_content", fields: [
            "title": "Locked",
            "detail": [" Payment_URL ": "https://pay.example.invalid/x"],
        ], key: key)
        XCTAssertEqual(
            refusalCode(PopopxSuiteBusinessCard.parseUnverified(jsonData: nested.data)),
            "compliance_external_payment"
        )
        let digitalNested = signedCard(cardType: "catalog_item", fields: [
            "fulfillment_type": "digital_entitlement",
            "items": [["checkout_url": "https://pay.example.invalid/x"]],
        ], key: key)
        XCTAssertEqual(
            refusalCode(PopopxSuiteBusinessCard.parseUnverified(jsonData: digitalNested.data)),
            "compliance_external_payment"
        )
        XCTAssertTrue(PopopxSuiteBusinessCard.hasExternalPaymentKey(
            .object(["a": .array([.object(["stripe_url": .string("x")])])])
        ))
    }

    func testShapeGatesRejectMalformedCards() {
        let key = Curve25519.Signing.PrivateKey()
        let base = signedCard(fields: ["item_id": "item_1"], key: key)

        func refused(_ mutate: (inout [String: Any]) -> Void) -> String? {
            var object = base.object
            mutate(&object)
            object.removeValue(forKey: "signature")
            return refusalCode(PopopxSuiteBusinessCard.parseUnverified(jsonData: jsonData(object)))
        }

        XCTAssertEqual(refused { $0["schema"] = "other.schema" }, "card_schema_mismatch")
        XCTAssertEqual(refused { $0["card_type"] = "mystery_card" }, "card_type_unknown")
        XCTAssertEqual(refused { $0["card_id"] = "" }, "card_id_invalid")
        XCTAssertEqual(refused { $0["card_id"] = String(repeating: "x", count: 129) }, "card_id_invalid")
        XCTAssertEqual(refused { $0["issued_at_ms"] = "now" }, "card_issued_at_invalid")
        XCTAssertEqual(refused { $0["merchant"] = ["service_id": "biz.test"] }, "card_merchant_invalid")
        XCTAssertEqual(refused { $0["fields"] = ["not", "an", "object"] }, "card_fields_invalid")
        XCTAssertEqual(refused { $0["actions"] = [["action_id": "bad"]] }, "card_action_invalid")
        XCTAssertEqual(refused { $0["actions"] = "nope" }, "card_action_invalid")

        let duplicate = signedCard(
            fields: [:],
            actions: [
                action("open_catalog", endpoint: "/api/v1/business/catalog"),
                action("open_catalog", endpoint: "/api/v1/business/catalog"),
            ],
            key: key
        )
        XCTAssertEqual(
            refusalCode(PopopxSuiteBusinessCard.parseUnverified(jsonData: duplicate.data)),
            "card_action_invalid"
        )

        let tooMany = signedCard(
            fields: [:],
            actions: (0..<9).map { action("action_\($0)", endpoint: "/api/v1/business/catalog") },
            key: key
        )
        XCTAssertEqual(
            refusalCode(PopopxSuiteBusinessCard.parseUnverified(jsonData: tooMany.data)),
            "card_action_invalid"
        )

        let externalAction = signedCard(
            fields: [:],
            actions: [action("open_catalog", endpoint: "https://evil.example.invalid/api/v1/business/catalog")],
            key: key
        )
        XCTAssertEqual(
            refusalCode(PopopxSuiteBusinessCard.parseUnverified(jsonData: externalAction.data)),
            "card_action_invalid"
        )
        XCTAssertNil(PopopxSuiteBusinessCardWire.parseVisibleCard(in: "{not json"))
        XCTAssertNil(PopopxSuiteBusinessCardWire.parseVisibleCard(in: "{}"))
    }

    func testEndpointAllowList() {
        XCTAssertTrue(PopopxSuiteBusinessCard.endpointAllowed("/api/v1/business/"))
        XCTAssertTrue(PopopxSuiteBusinessCard.endpointAllowed("/api/v1/business/orders/confirm"))
        XCTAssertTrue(PopopxSuiteBusinessCard.endpointAllowed("/api/v1/business/videos/v1?ticket=x"))
        let rejected: [String] = [
            "",
            "/api/v1/business",
            "/api/v2/business/orders",
            "api/v1/business/orders",
            "https://gw.example.invalid/api/v1/business/orders",
            "//gw.example.invalid/api/v1/business/orders",
            "/api/v1/business/../admin",
            "/api/v1/business/orders/..",
            "/api/v1/business/orders\\x",
            "/api/v1/business/orders x",
            "/api/v1/business/orders\nx",
            "/api/v1/business/订单",
            "/api/v1/business/" + String(repeating: "a", count: 500),
        ]
        for endpoint in rejected {
            XCTAssertFalse(PopopxSuiteBusinessCard.endpointAllowed(endpoint), endpoint)
        }
    }

    func testLogicalKeyIsStableAcrossFreshCardIDs() {
        let key = Curve25519.Signing.PrivateKey()
        let first = decoded(signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_1", "state": "processing"],
            key: key,
            cardId: "bcard_first"
        ), key: key)
        let second = decoded(signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_1", "state": "fulfilled"],
            key: key,
            cardId: "bcard_second"
        ), key: key)
        XCTAssertEqual(first.suiteLogicalKey, "order:ord_1")
        XCTAssertEqual(first.suiteLogicalKey, second.suiteLogicalKey)

        let noOrderId = decoded(signedCard(
            cardType: "order_summary",
            fields: ["state": "processing"],
            key: key,
            cardId: "bcard_fallback"
        ), key: key)
        XCTAssertEqual(noOrderId.suiteLogicalKey, "order:bcard_fallback")

        let expectations: [(String, [String: Any], String)] = [
            ("video_content", ["video_id": "vid_1"], "video:vid_1"),
            ("catalog_item", ["item_id": "item_1"], "item:item_1"),
            ("booking_slot", ["slot_id": "slot_1", "workflow_id": "wf_1"], "slot:slot_1"),
            ("booking_slot", ["workflow_id": "wf_2"], "booking:wf_2"),
            ("quote_approval", ["workflow_id": "wf_3"], "quote:wf_3"),
            ("ai_task_progress", ["task_id": "task_1"], "task:task_1"),
            ("after_sales_ticket", ["ticket_id": "ticket_1"], "ticket:ticket_1"),
            ("merchant_profile", [:], "profile:biz.test"),
        ]
        for (type, fields, expected) in expectations {
            let card = decoded(signedCard(cardType: type, fields: fields, key: key), key: key)
            XCTAssertEqual(card.suiteLogicalKey, expected, type)
        }
    }

    // MARK: - 2 · Raw chat frames and suppression

    func testRawSuiteCardParsingAndSignalSuppression() {
        let key = Curve25519.Signing.PrivateKey()
        let valid = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_raw", "state": "processing"],
            key: key
        )
        let parsed = PopopxSuiteBusinessCardWire.parseVisibleCard(in: "\n \(valid.json) \n")
        XCTAssertEqual(parsed?.text("order_id"), "ord_raw")
        XCTAssertFalse(PopopxSuiteBusinessCardWire.isControlText(valid.json))
        XCTAssertFalse(PopopxSysMarker.isSignalText(valid.json), "a visible card must render as a bubble")

        let malformed = #"{"schema":"popopx.business.card.v1","card_type":"order_summary"}"#
        XCTAssertNil(PopopxSuiteBusinessCardWire.parseVisibleCard(in: malformed))
        XCTAssertTrue(PopopxSuiteBusinessCardWire.isControlText(malformed))
        XCTAssertTrue(PopopxSysMarker.isSignalText(malformed), "a broken suite control line must stay hidden")
        XCTAssertFalse(PopopxSuiteBusinessCardWire.isControlText("hello"))
        XCTAssertFalse(PopopxSuiteBusinessCardWire.isControlText(#"{"schema":"other"}"#))
        XCTAssertFalse(PopopxSysMarker.isSignalText("hello"))
    }

    // MARK: - 3 · Identity preview

    func testIdentityPreviewParserVerifiesFingerprintAndFiltersCapabilities() {
        let key = Curve25519.Signing.PrivateKey()
        let fingerprint = hexSHA256(key.publicKey.rawRepresentation)
        let body = jsonData([
            "ok": true,
            "service": [
                "service_id": "biz.test",
                "service_name": "  Tea House  ",
                "trust_level": "self_hosted",
                "lifecycle_state": "active",
                "public_key": b64url(key.publicKey.rawRepresentation),
                "capabilities": ["catalog", "bad space", "video", "x/y", ""],
            ],
        ])
        let result = PopopxBusinessIdentityPreviewParser.parse(
            data: body, serviceId: "biz.test", fingerprint: fingerprint
        )
        guard case let .success(preview) = result else { return XCTFail("preview refused") }
        XCTAssertEqual(preview.serviceName, "Tea House")
        XCTAssertEqual(preview.trustLevel, "self_hosted")
        XCTAssertEqual(preview.lifecycleState, "active")
        XCTAssertEqual(preview.capabilities, ["catalog", "video", "x/y"])
        XCTAssertEqual(preview.publicKeyBase64URL, b64url(key.publicKey.rawRepresentation))

        XCTAssertEqual(
            PopopxBusinessIdentityPreviewParser.parse(
                data: body, serviceId: "biz.other", fingerprint: fingerprint
            ),
            .failure(.identityMismatch)
        )
        XCTAssertEqual(
            PopopxBusinessIdentityPreviewParser.parse(
                data: body,
                serviceId: "biz.test",
                fingerprint: String(repeating: "0", count: 64)
            ),
            .failure(.identityMismatch)
        )
        XCTAssertEqual(
            PopopxBusinessIdentityPreviewParser.parse(
                data: jsonData(["ok": false]),
                serviceId: "biz.test",
                fingerprint: fingerprint
            ),
            .failure(.invalidResponse)
        )
        XCTAssertEqual(
            PopopxBusinessIdentityPreviewParser.parse(
                data: Data("not json".utf8),
                serviceId: "biz.test",
                fingerprint: fingerprint
            ),
            .failure(.invalidResponse)
        )
    }

    func testIdentityPreviewParserAcceptsTrustBadgeAliasForSelfHostedNodes() {
        let key = Curve25519.Signing.PrivateKey()
        let fingerprint = hexSHA256(key.publicKey.rawRepresentation)
        let body = jsonData([
            "ok": true,
            "service": [
                "service_id": "net.mac.video",
                "service_name": "Mac Node 视频号",
                "trust_badge": "self_hosted",
                "lifecycle_state": "active",
                "public_key": b64url(key.publicKey.rawRepresentation),
                "capabilities": ["video_channel"],
            ],
        ])
        let result = PopopxBusinessIdentityPreviewParser.parse(
            data: body, serviceId: "net.mac.video", fingerprint: fingerprint
        )
        guard case let .success(preview) = result else { return XCTFail("preview refused") }
        XCTAssertEqual(preview.trustLevel, "self_hosted", "trust_badge is the self-hosted node alias")
        XCTAssertEqual(preview.capabilities, ["video_channel"])

        let explicit = jsonData([
            "ok": true,
            "service": [
                "service_id": "net.mac.video",
                "service_name": "Mac Node 视频号",
                "trust_level": "community",
                "trust_badge": "self_hosted",
                "public_key": b64url(key.publicKey.rawRepresentation),
            ],
        ])
        guard case let .success(primary) = PopopxBusinessIdentityPreviewParser.parse(
            data: explicit, serviceId: "net.mac.video", fingerprint: fingerprint
        ) else { return XCTFail("preview refused") }
        XCTAssertEqual(primary.trustLevel, "community", "explicit trust_level stays authoritative")
    }

    func testClientIdentityPreviewUsesCarriedGatewayAndMapsErrors() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let fingerprint = hexSHA256(key.publicKey.rawRepresentation)
        let identity: [String: Any] = [
            "ok": true,
            "service": [
                "service_id": "biz.test",
                "service_name": "Tea House",
                "trust_level": "self_hosted",
                "lifecycle_state": "active",
                "public_key": b64url(key.publicKey.rawRepresentation),
                "capabilities": ["catalog", "video"],
            ],
        ]
        let stub = SuiteTransportStub([response(identity)])
        let result = await makeClient(stub).fetchIdentityPreview(link: suiteLink(fingerprint: fingerprint))
        guard case let .success(preview) = result else { return XCTFail("preview failed") }
        XCTAssertEqual(preview.serviceName, "Tea House")
        XCTAssertEqual(stub.requests.count, 1)
        XCTAssertEqual(stub.requests[0].method, "GET")
        XCTAssertEqual(
            stub.requests[0].url.absoluteString,
            "https://gw.example.invalid/api/v1/suite/identity/services/biz.test"
        )
        XCTAssertNil(stub.requests[0].headers["X-Business-Session"], "preview is public")

        let notFound = SuiteTransportStub([
            response(["ok": false, "error": "unknown_service"], status: 404),
        ])
        let missing = await makeClient(notFound).fetchIdentityPreview(link: suiteLink(fingerprint: fingerprint))
        XCTAssertEqual(missing, .failure(.gatewayRejected(code: "unknown_service")))

        let down = SuiteTransportStub([Response(status: 503, data: Data())])
        let unavailable = await makeClient(down).fetchIdentityPreview(link: suiteLink(fingerprint: fingerprint))
        XCTAssertEqual(unavailable, .failure(.gatewayUnavailable))

        let mismatch = SuiteTransportStub([response(identity)])
        let wrong = await makeClient(mismatch).fetchIdentityPreview(
            link: suiteLink(fingerprint: String(repeating: "1", count: 64))
        )
        XCTAssertEqual(wrong, .failure(.identityMismatch))

        let offline = SuiteTransportStub()
        let noGateway = await makeClient(offline).fetchIdentityPreview(
            link: suiteLink(fingerprint: fingerprint, gateway: nil)
        )
        XCTAssertEqual(noGateway, .failure(.noGateway))
        XCTAssertTrue(offline.requests.isEmpty)
    }

    // MARK: - 4 · Client feeds and actions

    func testCatalogAndOrdersVerifyEveryCardAndCountRefusals() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let session = makeSession(key: key, serviceId: "biz.test")
        let catalog = signedCard(
            fields: [
                "item_id": "item_tea",
                "title": "Tea",
                "price_minor": 12800,
                "currency": "USD",
                "fulfillment_type": "physical_goods",
            ],
            actions: [action("add_to_cart", endpoint: "/api/v1/business/cart", requiresConfirmation: true)],
            key: key
        )
        var tampered = catalog.object
        var tamperedFields = tampered["fields"] as! [String: Any]
        tamperedFields["price_minor"] = 1
        tampered["fields"] = tamperedFields
        let video = signedCard(
            cardType: "video_content",
            fields: [
                "video_id": "vid_1",
                "title": "Demo",
                "duration_ms": 65000,
                "locked": false,
            ],
            actions: [action("watch_video", endpoint: "/api/v1/business/videos/vid_1/watch")],
            key: key
        )
        let wrongService = signedCard(
            cardType: "video_content",
            fields: ["video_id": "vid_2", "title": "Other"],
            key: key,
            serviceId: "biz.other"
        )
        let order = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_1", "state": "processing", "title": "Order", "total_minor": 12800, "currency": "USD"],
            key: key
        )
        let stub = SuiteTransportStub([
            response([
                "ok": true,
                "cards": [catalog.object, tampered],
                "video_cards": [video.object, wrongService.object],
            ]),
            response([
                "ok": true,
                "cards": [order.object],
                "video_cards": [video.object],
            ]),
        ])
        let client = makeClient(stub)

        let catalogResult = await client.fetchCatalog(session: session)
        guard case let .success(catalogSet) = catalogResult else { return XCTFail("catalog failed") }
        XCTAssertEqual(catalogSet.cards.map(\.cardId), [catalog.cardId])
        XCTAssertEqual(catalogSet.videoCards.map(\.cardId), [video.cardId])
        XCTAssertEqual(catalogSet.refused, 2, "tampered item and wrong-service video are counted, never rendered")

        let ordersResult = await client.fetchOrders(session: session)
        guard case let .success(orderSet) = ordersResult else { return XCTFail("orders failed") }
        XCTAssertEqual(orderSet.cards.map(\.cardId), [order.cardId])
        XCTAssertTrue(orderSet.videoCards.isEmpty, "orders feed ignores video_cards")
        XCTAssertEqual(orderSet.refused, 0)

        let catalogRequest = stub.requests[0]
        XCTAssertEqual(catalogRequest.method, "GET")
        XCTAssertEqual(catalogRequest.url.absoluteString, "https://gw.example.invalid/api/v1/business/catalog")
        XCTAssertEqual(catalogRequest.headers["X-Business-Pairwise"], "pw_test_connection")
        XCTAssertEqual(catalogRequest.headers["X-Business-Session"], "bcs_test")
        XCTAssertEqual(catalogRequest.headers["X-Business-Merchant"], "biz.test")
        XCTAssertNil(catalogRequest.body)
        XCTAssertEqual(stub.requests[1].url.absoluteString, "https://gw.example.invalid/api/v1/business/orders")
    }

    func testDirectNodeWithoutOrdersRouteReturnsAnEmptyFeed() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let session = makeSession(key: key, serviceId: "net.mac.video", gateway: "http://192.168.1.23:18920")
        let stub = SuiteTransportStub([
            response(["ok": false, "error": "not_found"], status: 404),
        ])
        let result = await makeClient(stub).fetchOrders(session: session)
        guard case let .success(set) = result else { return XCTFail("404 not_found must be an empty orders feed") }
        XCTAssertEqual(set, .empty)
        XCTAssertEqual(stub.requests.count, 1)

        // Auth and server failures still surface as errors rather than an empty feed.
        let unauthorized = SuiteTransportStub([response(["ok": false, "error": "session_revoked"], status: 401)])
        let denied = await makeClient(unauthorized).fetchOrders(session: session)
        guard case let .failure(error) = denied, error.isUnauthorized else {
            return XCTFail("401 must remain unauthorized")
        }
        let missing = SuiteTransportStub([response(["ok": false, "error": "video_missing"], status: 404)])
        let refused = await makeClient(missing).fetchOrders(session: session)
        guard case .failure(.gatewayRejected(code: "video_missing", status: 404)) = refused else {
            return XCTFail("a non-not_found 404 must stay an error")
        }
    }

    func testDirectNodeAndOnlineSessionsKeepSeparatePairwiseIDs() async throws {
        let store = PopopxBusinessSessionStore.shared
        let suffix = UUID().uuidString.lowercased()
        let directId = "direct.video.\(suffix)"
        let onlineId = "biz.online.\(suffix)"
        defer {
            _ = store.revoke(serviceId: directId)
            _ = store.revoke(serviceId: onlineId)
        }
        var direct = makeSession(
            key: Curve25519.Signing.PrivateKey(),
            serviceId: directId,
            gateway: "http://192.168.1.23:18920"
        )
        direct.pairwiseConnectionID = "pw_direct_\(suffix)"
        var online = makeSession(
            key: Curve25519.Signing.PrivateKey(),
            serviceId: onlineId,
            gateway: "https://suite.example.invalid"
        )
        online.pairwiseConnectionID = "pw_online_\(suffix)"
        XCTAssertTrue(store.upsert(direct))
        XCTAssertTrue(store.upsert(online))
        XCTAssertNotEqual(direct.pairwiseConnectionID, online.pairwiseConnectionID)

        let stub = SuiteTransportStub([
            response(["ok": true, "cards": [], "video_cards": []]),
            response(["ok": true, "cards": [], "video_cards": []]),
        ])
        let client = makeClient(stub)
        guard case .success = await client.fetchCatalog(session: direct),
              case .success = await client.fetchCatalog(session: online) else {
            return XCTFail("both gateways should serve an empty catalog")
        }
        XCTAssertEqual(stub.requests[0].url.absoluteString, "http://192.168.1.23:18920/api/v1/business/catalog")
        XCTAssertEqual(stub.requests[0].headers["X-Business-Pairwise"], direct.pairwiseConnectionID)
        XCTAssertEqual(stub.requests[0].headers["X-Business-Merchant"], directId)
        XCTAssertEqual(stub.requests[1].url.absoluteString, "https://suite.example.invalid/api/v1/business/catalog")
        XCTAssertEqual(stub.requests[1].headers["X-Business-Pairwise"], online.pairwiseConnectionID)
        XCTAssertEqual(stub.requests[1].headers["X-Business-Merchant"], onlineId)

        let revoked = store.revoke(serviceId: directId)
        XCTAssertEqual(revoked?.pairwiseConnectionID, direct.pairwiseConnectionID)
        XCTAssertNil(store.session(serviceId: directId))
        XCTAssertEqual(store.session(serviceId: onlineId), online,
                       "revoking the self-hosted node must not touch the online session")
    }

    func testClientPerformRepliesHeadersAndErrorMapping() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let session = makeSession(key: key, serviceId: "biz.test")
        let updatedOrder = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_9", "state": "confirmed"],
            key: key
        )
        let extraCard = signedCard(
            cardType: "after_sales_ticket",
            fields: ["ticket_id": "ticket_1", "state": "open"],
            key: key
        )
        let video = signedCard(
            cardType: "video_content",
            fields: ["video_id": "vid_9", "title": "V"],
            key: key
        )
        let stub = SuiteTransportStub([
            response([
                "ok": true,
                "card": updatedOrder.object,
                "cards": [extraCard.object],
                "video_cards": [video.object],
                "message": "done",
            ]),
        ])
        let client = makeClient(stub)
        let outcome = await client.perform(
            session: session,
            endpoint: "/api/v1/business/orders/confirm",
            payload: .object(["order_id": .string("ord_9")])
        )
        guard case let .success(result) = outcome else { return XCTFail("perform failed") }
        XCTAssertEqual(result.card?.cardId, updatedOrder.cardId)
        XCTAssertEqual(result.cards.map(\.cardId), [extraCard.cardId])
        XCTAssertEqual(result.videoCards.map(\.cardId), [video.cardId])
        XCTAssertEqual(result.message, "done")
        let request = stub.requests[0]
        XCTAssertEqual(request.method, "POST")
        XCTAssertEqual(request.url.absoluteString, "https://gw.example.invalid/api/v1/business/orders/confirm")
        let body = (try? JSONSerialization.jsonObject(with: request.body ?? Data())) as? [String: Any]
        XCTAssertEqual(body?["order_id"] as? String, "ord_9")

        let invalid = await client.perform(session: session, endpoint: "/api/v1/business/../admin")
        XCTAssertEqual(invalid, .failure(.invalidEndpoint))
        XCTAssertEqual(stub.requests.count, 1, "an invalid endpoint never reaches the transport")

        let unauthorizedStub = SuiteTransportStub([
            response(["ok": false, "error": "session_expired"], status: 401),
            response(["ok": false, "error": "forbidden"], status: 403),
            response(["ok": false, "error": "order_not_cancellable"], status: 400),
            Response(status: 500, data: Data()),
            response(["ok": true, "card": tampered(updatedOrder.object)]),
        ])
        let probe = makeClient(unauthorizedStub)
        let expired = await probe.perform(session: session, endpoint: "/api/v1/business/mine")
        XCTAssertEqual(expired, .failure(.unauthorized(code: "session_expired")))
        if case let .failure(error) = expired {
            XCTAssertTrue(error.isUnauthorized)
        } else {
            XCTFail("expected unauthorized")
        }
        let forbidden = await probe.perform(session: session, endpoint: "/api/v1/business/mine")
        XCTAssertEqual(forbidden, .failure(.unauthorized(code: "forbidden")))
        let rejected = await probe.perform(
            session: session,
            endpoint: "/api/v1/business/orders/cancel",
            payload: .object(["order_id": .string("ord_9")])
        )
        XCTAssertEqual(rejected, .failure(.gatewayRejected(code: "order_not_cancellable", status: 400)))
        let serverError = await probe.perform(session: session, endpoint: "/api/v1/business/mine")
        XCTAssertEqual(serverError, .failure(.gatewayUnavailable))
        let refused = await probe.perform(session: session, endpoint: "/api/v1/business/mine")
        XCTAssertEqual(refused, .failure(.cardRefused(code: "card_signature_invalid")))
    }

    private func tampered(_ object: [String: Any]) -> [String: Any] {
        var copy = object
        var fields = copy["fields"] as! [String: Any]
        fields["state"] = "hijacked"
        copy["fields"] = fields
        return copy
    }

    func testClientDisconnectPostsReasonAndMapsGatewayErrors() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let session = makeSession(key: key, serviceId: "biz.test")
        let stub = SuiteTransportStub([response(["ok": true, "disconnected": true])])
        let outcome = await makeClient(stub).disconnect(session: session)
        guard case let .success(tree) = outcome else { return XCTFail("disconnect failed") }
        XCTAssertEqual(tree.objectValue?["disconnected"]?.boolValue, true)
        let request = stub.requests[0]
        XCTAssertEqual(request.method, "POST")
        XCTAssertEqual(request.url.absoluteString, "https://gw.example.invalid/api/v1/business/connect/disconnect")
        let body = (try? JSONSerialization.jsonObject(with: request.body ?? Data())) as? [String: Any]
        XCTAssertEqual(body?["reason"] as? String, "user_initiated")
        XCTAssertEqual(request.headers["X-Business-Session"], "bcs_test")

        let failed = SuiteTransportStub([Response(status: 503, data: Data())])
        let failure = await makeClient(failed).disconnect(session: session)
        XCTAssertEqual(failure, .failure(.gatewayUnavailable))

        let missingToken = makeSession(key: key, serviceId: "biz.test", sessionToken: nil)
        let offline = SuiteTransportStub()
        let refused = await makeClient(offline).disconnect(session: missingToken)
        XCTAssertEqual(refused, .failure(.missingSession))
        XCTAssertTrue(offline.requests.isEmpty)
    }

    // MARK: - 5 · Action runner

    func testAddToCartPlacesOrderAndCachesTheSignedSummary() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let serviceId = "biz.cart.\(UUID().uuidString.lowercased())"
        defer { _ = PopopxBusinessSessionStore.shared.removeOrders(serviceId: serviceId) }
        let session = makeSession(key: key, serviceId: serviceId)
        let item = signedCard(
            fields: [
                "item_id": "item_tea",
                "title": "Tea",
                "price_minor": 12800,
                "currency": "USD",
                "fulfillment_type": "physical_goods",
            ],
            actions: [action("add_to_cart", endpoint: "/api/v1/business/cart", requiresConfirmation: true)],
            key: key,
            serviceId: serviceId
        )
        let order = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_cart", "state": "pending_confirmation", "title": "Order", "total_minor": 12800, "currency": "USD"],
            key: key,
            serviceId: serviceId
        )
        let stub = SuiteTransportStub([
            response(["ok": true, "cart": ["cart_id": "cart_1"]]),
            response(["ok": true, "card": order.object]),
        ])
        let card = decoded(item, key: key)
        let outcome = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: session, client: makeClient(stub)
        )
        guard case let .orderPlaced(placed) = outcome else {
            return XCTFail("expected orderPlaced, got \(outcome)")
        }
        XCTAssertEqual(placed.cardId, order.cardId)
        XCTAssertEqual(stub.requests.count, 2)
        XCTAssertEqual(stub.requests[0].url.absoluteString, "https://gw.example.invalid/api/v1/business/cart")
        let cartBody = (try? JSONSerialization.jsonObject(with: stub.requests[0].body ?? Data())) as? [String: Any]
        let items = cartBody?["items"] as? [[String: Any]]
        XCTAssertEqual(items?.first?["item_id"] as? String, "item_tea")
        XCTAssertEqual(items?.first?["quantity"] as? Int, 1)
        XCTAssertEqual(stub.requests[1].url.absoluteString, "https://gw.example.invalid/api/v1/business/orders")
        let orderBody = (try? JSONSerialization.jsonObject(with: stub.requests[1].body ?? Data())) as? [String: Any]
        XCTAssertEqual(orderBody?["cart_id"] as? String, "cart_1")
    }

    func testLockedVideoUnlockUsesRequiredItemAndPlacesOrder() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let serviceId = "biz.unlock.\(UUID().uuidString.lowercased())"
        defer { _ = PopopxBusinessSessionStore.shared.removeOrders(serviceId: serviceId) }
        let session = makeSession(key: key, serviceId: serviceId)
        let video = signedCard(
            cardType: "video_content",
            fields: [
                "video_id": "vid_locked",
                "title": "Locked",
                "locked": true,
                "required_item_id": "item_digital",
            ],
            actions: [action("add_to_cart", endpoint: "/api/v1/business/cart", requiresConfirmation: true)],
            key: key,
            serviceId: serviceId
        )
        let order = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_unlock", "state": "pending_confirmation"],
            key: key,
            serviceId: serviceId
        )
        let stub = SuiteTransportStub([
            response(["ok": true, "cart": ["cart_id": "cart_unlock"]]),
            response(["ok": true, "card": order.object]),
        ])
        let card = decoded(video, key: key)
        let outcome = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: session, client: makeClient(stub)
        )
        guard case let .orderPlaced(placed) = outcome else {
            return XCTFail("expected orderPlaced, got \(outcome)")
        }
        XCTAssertEqual(placed.text("order_id"), "ord_unlock")
        let cartBody = (try? JSONSerialization.jsonObject(with: stub.requests[0].body ?? Data())) as? [String: Any]
        let items = cartBody?["items"] as? [[String: Any]]
        XCTAssertEqual(items?.first?["item_id"] as? String, "item_digital")
    }

    func testConfirmOrderAfterSalesApprovalAndBookingFlows() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let serviceId = "biz.flows.\(UUID().uuidString.lowercased())"
        defer { _ = PopopxBusinessSessionStore.shared.removeOrders(serviceId: serviceId) }
        let session = makeSession(key: key, serviceId: serviceId)
        let client: (SuiteTransportStub) -> PopopxSuiteBusinessClient = { [self] stub in makeClient(stub) }

        // confirm_order
        let order = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_confirm", "state": "pending_confirmation"],
            actions: [action("confirm_order", endpoint: "/api/v1/business/orders/confirm", requiresConfirmation: true)],
            key: key,
            serviceId: serviceId
        )
        let confirmed = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_confirm", "state": "confirmed"],
            key: key,
            serviceId: serviceId
        )
        let confirmStub = SuiteTransportStub([response(["ok": true, "card": confirmed.object])])
        let orderCard = decoded(order, key: key)
        let confirmOutcome = await PopopxSuiteCardActionRunner.run(
            action: orderCard.actions[0], card: orderCard, session: session, client: client(confirmStub)
        )
        guard case let .cardUpdated(confirmedCard) = confirmOutcome else {
            return XCTFail("expected cardUpdated for confirm_order, got \(confirmOutcome)")
        }
        XCTAssertEqual(confirmedCard.text("state"), "confirmed")
        let confirmBody = (try? JSONSerialization.jsonObject(with: confirmStub.requests[0].body ?? Data())) as? [String: Any]
        XCTAssertEqual(confirmBody?["order_id"] as? String, "ord_confirm")
        XCTAssertNil(confirmBody?["approve"])

        // request_after_sales
        let ticket = signedCard(
            cardType: "after_sales_ticket",
            fields: ["ticket_id": "ticket_1", "state": "open"],
            key: key,
            serviceId: serviceId
        )
        let afterSalesOrder = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_after", "state": "fulfilled"],
            actions: [action("request_after_sales", endpoint: "/api/v1/business/after-sales")],
            key: key,
            serviceId: serviceId
        )
        let afterStub = SuiteTransportStub([response(["ok": true, "card": ticket.object])])
        let afterCard = decoded(afterSalesOrder, key: key)
        let afterOutcome = await PopopxSuiteCardActionRunner.run(
            action: afterCard.actions[0], card: afterCard, session: session, client: client(afterStub)
        )
        guard case let .cardUpdated(ticketCard) = afterOutcome else {
            return XCTFail("expected cardUpdated for after-sales, got \(afterOutcome)")
        }
        XCTAssertEqual(ticketCard.cardType, .afterSalesTicket)
        let afterBody = (try? JSONSerialization.jsonObject(with: afterStub.requests[0].body ?? Data())) as? [String: Any]
        XCTAssertEqual(afterBody?["kind"] as? String, "refund")
        XCTAssertEqual(afterBody?["order_id"] as? String, "ord_after")
        XCTAssertEqual(afterBody?["reason"] as? String, PopopxSuiteCopy.afterSalesReason)

        // book_slot on a catalog item → GET with item_id → slot cards
        let slot = signedCard(
            cardType: "booking_slot",
            fields: ["slot_id": "slot_1", "workflow_id": "wf_slot", "state": "proposed"],
            key: key,
            serviceId: serviceId
        )
        let bookableItem = signedCard(
            fields: [
                "item_id": "item_table",
                "title": "Table",
                "fulfillment_type": "local_service",
            ],
            actions: [action("book_slot", endpoint: "/api/v1/business/booking/slots")],
            key: key,
            serviceId: serviceId
        )
        let slotsStub = SuiteTransportStub([response(["ok": true, "cards": [slot.object]])])
        let bookableCard = decoded(bookableItem, key: key)
        let slotsOutcome = await PopopxSuiteCardActionRunner.run(
            action: bookableCard.actions[0], card: bookableCard, session: session, client: client(slotsStub)
        )
        guard case let .slots(slots) = slotsOutcome else {
            return XCTFail("expected slots, got \(slotsOutcome)")
        }
        XCTAssertEqual(slots.map(\.cardId), [slot.cardId])
        XCTAssertEqual(slotsStub.requests[0].method, "GET")
        XCTAssertEqual(
            slotsStub.requests[0].url.absoluteString,
            "https://gw.example.invalid/api/v1/business/booking/slots?item_id=item_table"
        )

        // book_slot on a slot card → POST slot_id
        let bookedSlot = signedCard(
            cardType: "booking_slot",
            fields: ["slot_id": "slot_1", "workflow_id": "wf_slot", "state": "confirmed"],
            key: key,
            serviceId: serviceId
        )
        let slotCard = decoded(slot, key: key)
        let slotAction = PopopxSuiteBusinessAction(
            actionId: "book_slot",
            label: "Book",
            endpoint: "/api/v1/business/booking/confirm",
            requiresConfirmation: true
        )
        let slotStub = SuiteTransportStub([response(["ok": true, "card": bookedSlot.object])])
        let slotOutcome = await PopopxSuiteCardActionRunner.run(
            action: slotAction, card: slotCard, session: session, client: client(slotStub)
        )
        guard case let .cardUpdated(booked) = slotOutcome else {
            return XCTFail("expected cardUpdated for slot booking, got \(slotOutcome)")
        }
        XCTAssertEqual(booked.text("state"), "confirmed")
        let slotBody = (try? JSONSerialization.jsonObject(with: slotStub.requests[0].body ?? Data())) as? [String: Any]
        XCTAssertEqual(slotBody?["slot_id"] as? String, "slot_1")

        // approve quote → POST workflow_id + approve=true
        let quote = signedCard(
            cardType: "quote_approval",
            fields: ["workflow_id": "wf_quote", "state": "pending"],
            actions: [action("approve", endpoint: "/api/v1/business/quotes/answer")],
            key: key,
            serviceId: serviceId
        )
        let approved = signedCard(
            cardType: "quote_approval",
            fields: ["workflow_id": "wf_quote", "state": "approved"],
            key: key,
            serviceId: serviceId
        )
        let quoteStub = SuiteTransportStub([response(["ok": true, "card": approved.object])])
        let quoteCard = decoded(quote, key: key)
        let quoteOutcome = await PopopxSuiteCardActionRunner.run(
            action: quoteCard.actions[0], card: quoteCard, session: session, client: client(quoteStub)
        )
        guard case let .cardUpdated(approvedCard) = quoteOutcome else {
            return XCTFail("expected cardUpdated for quote, got \(quoteOutcome)")
        }
        XCTAssertEqual(approvedCard.text("state"), "approved")
        let quoteBody = (try? JSONSerialization.jsonObject(with: quoteStub.requests[0].body ?? Data())) as? [String: Any]
        XCTAssertEqual(quoteBody?["workflow_id"] as? String, "wf_quote")
        XCTAssertEqual(quoteBody?["approve"] as? Bool, true)
    }

    func testWatchVideoResolvesSignedH5TicketAndRefusesOffGatewayURL() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let serviceId = "biz.video.\(UUID().uuidString.lowercased())"
        let session = makeSession(key: key, serviceId: serviceId)
        let video = signedCard(
            cardType: "video_content",
            fields: ["video_id": "vid_1", "title": "Demo", "duration_ms": 65000, "locked": false],
            actions: [action("watch_video", endpoint: "/api/v1/business/videos/vid_1/watch")],
            key: key,
            serviceId: serviceId
        )
        let card = decoded(video, key: key)

        let okStub = SuiteTransportStub([
            response(["ok": true, "player_url": "/h5/video/vid_1?ticket=vht_abc"]),
        ])
        let outcome = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: session, client: makeClient(okStub)
        )
        guard case let .player(url, title, updated) = outcome else {
            return XCTFail("expected player, got \(outcome)")
        }
        XCTAssertEqual(url.absoluteString, "https://gw.example.invalid/h5/video/vid_1?ticket=vht_abc")
        XCTAssertEqual(title, "Demo")
        XCTAssertNil(updated)
        XCTAssertEqual(okStub.requests[0].method, "GET")
        XCTAssertEqual(
            okStub.requests[0].url.absoluteString,
            "https://gw.example.invalid/api/v1/business/videos/vid_1/watch"
        )

        let offOrigin = SuiteTransportStub([
            response(["ok": true, "player_url": "https://evil.example.invalid/h5/video/vid_1?ticket=vht_abc"]),
        ])
        let refused = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: session, client: makeClient(offOrigin)
        )
        XCTAssertEqual(refused, .failed(PopopxSuiteCopy.videoPageFailed))

        let missingTicket = SuiteTransportStub([
            response(["ok": true, "player_url": "/h5/video/vid_1"]),
        ])
        let missing = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: session, client: makeClient(missingTicket)
        )
        XCTAssertEqual(missing, .failed(PopopxSuiteCopy.videoPageFailed))
    }

    func testRunnerRefusesBeforeNetworkWhenGateFails() async throws {
        let key = Curve25519.Signing.PrivateKey()
        let serviceId = "biz.gate.\(UUID().uuidString.lowercased())"
        let session = makeSession(key: key, serviceId: serviceId)
        let order = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_gate", "state": "pending_confirmation"],
            actions: [action("confirm_order", endpoint: "/api/v1/business/orders/confirm")],
            key: key,
            serviceId: serviceId
        )
        let card = decoded(order, key: key)
        let stub = SuiteTransportStub()
        let client = makeClient(stub)

        var wrongSession = session
        wrongSession.serviceId = "biz.other"
        let mismatch = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: wrongSession, client: client
        )
        XCTAssertEqual(mismatch, .failed(PopopxSuiteCopy.sessionExpired))

        var wrongKey = session
        let otherKey = Curve25519.Signing.PrivateKey()
        wrongKey.fingerprint = hexSHA256(otherKey.publicKey.rawRepresentation)
        wrongKey.servicePublicKey = b64url(otherKey.publicKey.rawRepresentation)
        let unverified = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: wrongKey, client: client
        )
        XCTAssertEqual(unverified, .failed(PopopxSuiteCopy.cardUnverified))

        var pinnedFingerprintOnly = session
        pinnedFingerprintOnly.fingerprint = hexSHA256(otherKey.publicKey.rawRepresentation)
        let mismatchedPinned = await PopopxSuiteCardActionRunner.run(
            action: card.actions[0], card: card, session: pinnedFingerprintOnly, client: client
        )
        XCTAssertEqual(mismatchedPinned, .failed(PopopxSuiteCopy.cardUnverified))

        let unknown = PopopxSuiteBusinessAction(
            actionId: "unknown_action", label: "?", endpoint: "/api/v1/business/mine", requiresConfirmation: false
        )
        let unsupported = await PopopxSuiteCardActionRunner.run(
            action: unknown, card: card, session: session, client: client
        )
        XCTAssertEqual(unsupported, .failed(PopopxSuiteCopy.actionUnsupported))

        let external = PopopxSuiteBusinessAction(
            actionId: "confirm_order", label: "?", endpoint: "https://evil.example.invalid/api/v1/business/orders/confirm",
            requiresConfirmation: false
        )
        let endpoint = await PopopxSuiteCardActionRunner.run(
            action: external, card: card, session: session, client: client
        )
        XCTAssertEqual(endpoint, .failed(PopopxSuiteCopy.actionUnsupported))

        let noItem = decoded(signedCard(
            fields: ["title": "No item"],
            actions: [action("add_to_cart", endpoint: "/api/v1/business/cart")],
            key: key,
            serviceId: serviceId
        ), key: key)
        let itemMissing = await PopopxSuiteCardActionRunner.run(
            action: noItem.actions[0], card: noItem, session: session, client: client
        )
        XCTAssertEqual(itemMissing, .failed(PopopxSuiteCopy.itemMissing))

        let noOrderId = decoded(signedCard(
            cardType: "order_summary",
            fields: ["state": "pending_confirmation"],
            actions: [action("confirm_order", endpoint: "/api/v1/business/orders/confirm")],
            key: key,
            serviceId: serviceId
        ), key: key)
        let orderMissing = await PopopxSuiteCardActionRunner.run(
            action: noOrderId.actions[0], card: noOrderId, session: session, client: client
        )
        XCTAssertEqual(orderMissing, .failed(PopopxSuiteCopy.orderMissing))

        XCTAssertTrue(stub.requests.isEmpty, "every gate must refuse before any network call")
    }

    // MARK: - 6 · Ticket URL resolver and copy helpers

    func testTicketURLResolverAllowsOnlySameOriginH5WithTicket() {
        let gateway = "https://gw.example.invalid"
        XCTAssertEqual(
            PopopxTicketURLResolver.resolve(
                playerURL: "/h5/video/vid_1?ticket=vht_1", gateway: gateway, videoId: "vid_1"
            )?.absoluteString,
            "https://gw.example.invalid/h5/video/vid_1?ticket=vht_1"
        )
        XCTAssertNotNil(PopopxTicketURLResolver.resolve(
            playerURL: "https://gw.example.invalid/h5/video/vid_1?ticket=vht_1&lang=zh",
            gateway: gateway,
            videoId: "vid_1"
        ))
        XCTAssertNotNil(PopopxTicketURLResolver.resolve(
            playerURL: "/h5/video/vid_1?ticket=vht_1",
            gateway: "http://127.0.0.1:8090",
            videoId: "vid_1"
        ))
        XCTAssertNotNil(PopopxTicketURLResolver.resolve(
            playerURL: "/h5/video/vid_1?ticket=vht_1", gateway: gateway
        ))
        XCTAssertNotNil(PopopxTicketURLResolver.resolve(
            playerURL: "/h5/video/%E8%A7%86%E9%A2%91?ticket=vht_1", gateway: gateway, videoId: "视频"
        ))

        let rejected: [String] = [
            "/api/v1/business/orders",
            "/h5/../api?ticket=vht_1",
            "/h5x/video/vid_1?ticket=vht_1",
            "//evil.example.invalid/h5/video/vid_1?ticket=vht_1",
            "https://evil.example.invalid/h5/video/vid_1?ticket=vht_1",
            "http://gw.example.invalid/h5/video/vid_1?ticket=vht_1",
            "https://gw.example.invalid:444/h5/video/vid_1?ticket=vht_1",
            "https://user@gw.example.invalid/h5/video/vid_1?ticket=vht_1",
            "https://gw.example.invalid/h5/video/vid_1?ticket=vht_1#frag",
            "https://gw.example.invalid/h5/video/vid_1",
            "https://gw.example.invalid/h5/video/vid_1?ticket=",
            "https://gw.example.invalid/h5/video/vid_2?ticket=vht_1",
            "javascript:alert(1)",
            "/h5/video/vid_1?ticket=vht_1\\x",
            "/h5/video/vid_1?ticket=vht 1",
            "/h5/video/vid_1?ticket=vht_1\nx",
        ]
        for playerURL in rejected {
            XCTAssertNil(
                PopopxTicketURLResolver.resolve(playerURL: playerURL, gateway: gateway, videoId: "vid_1"),
                playerURL
            )
        }
        XCTAssertNil(PopopxTicketURLResolver.resolve(
            playerURL: "/h5/video/vid_1?ticket=vht_1", gateway: "http://192.0.2.1:8090", videoId: "vid_1"
        ))
        XCTAssertNil(PopopxTicketURLResolver.resolve(
            playerURL: "/h5/video/vid_1?ticket=vht_1", gateway: "ftp://gw.example.invalid", videoId: "vid_1"
        ))
    }

    func testCoverURLDurationAndFulfillmentHelpers() {
        XCTAssertNotNil(PopopxSuiteCopy.coverURL("https://media.example.invalid/cover.jpg"))
        XCTAssertNil(PopopxSuiteCopy.coverURL("ftp://media.example.invalid/cover.jpg"))
        XCTAssertNil(PopopxSuiteCopy.coverURL("https://user:pass@media.example.invalid/cover.jpg"))
        XCTAssertNil(PopopxSuiteCopy.coverURL("https://media.example.invalid/a b.jpg"))
        XCTAssertNil(PopopxSuiteCopy.coverURL("https://media.example.invalid/" + String(repeating: "a", count: 500)))
        XCTAssertNil(PopopxSuiteCopy.coverURL(nil))

        XCTAssertEqual(PopopxSuiteCopy.durationText(milliseconds: 125_000), "2:05")
        XCTAssertEqual(PopopxSuiteCopy.durationText(milliseconds: 3_725_000), "1:02:05")
        XCTAssertEqual(PopopxSuiteCopy.durationText(milliseconds: -5), "0:00")

        XCTAssertEqual(PopopxSuiteCopy.fulfillmentName("physical_goods"), PopopxSuiteCopy.physicalGoods)
        XCTAssertEqual(PopopxSuiteCopy.fulfillmentName("digital_entitlement"), PopopxSuiteCopy.digitalEntitlement)
        XCTAssertEqual(PopopxSuiteCopy.fulfillmentName("local_service"), PopopxSuiteCopy.localService)
        XCTAssertEqual(PopopxSuiteCopy.fulfillmentName("ai_compute"), PopopxSuiteCopy.aiCompute)
        XCTAssertNil(PopopxSuiteCopy.fulfillmentName("other"))
        XCTAssertTrue(PopopxSuiteCopy.isDigital("digital_entitlement"))
        XCTAssertTrue(PopopxSuiteCopy.isDigital("AI_COMPUTE"))
        XCTAssertFalse(PopopxSuiteCopy.isDigital("physical_goods"))

        let key = Curve25519.Signing.PrivateKey()
        let card = decoded(signedCard(
            cardType: "catalog_item",
            fields: ["title": "Tea"], key: key
        ), key: key)
        XCTAssertTrue(PopopxSuiteCopy.spoken(card).contains("Tea"))
    }

    // MARK: - 7 · Incoming suite card absorption

    func testRouterBindsContactAndUpdatesOrderCacheOnlyForVerifiedCards() throws {
        let key = Curve25519.Signing.PrivateKey()
        let otherKey = Curve25519.Signing.PrivateKey()
        let serviceId = "biz.router.\(UUID().uuidString.lowercased())"
        let store = PopopxBusinessSessionStore.shared
        XCTAssertTrue(store.upsert(makeSession(key: key, serviceId: serviceId)))
        defer { _ = store.revoke(serviceId: serviceId) }

        let first = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_push", "state": "processing", "title": "Order"],
            key: key,
            serviceId: serviceId,
            cardId: "bcard_push_a"
        )
        PopopxBusinessRouter.shared.observeIncoming(
            chatType: .direct, chatId: 987_654_321, itemId: 1, text: first.json
        )
        XCTAssertEqual(store.session(serviceId: serviceId)?.contactId, 987_654_321)
        XCTAssertEqual(store.orders(serviceId: serviceId).count, 1)
        XCTAssertEqual(store.orders(serviceId: serviceId).first?.stateRaw, "processing")

        // Same logical order re-signed with a fresh card_id must replace, not duplicate.
        let second = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_push", "state": "fulfilled", "title": "Order"],
            key: key,
            serviceId: serviceId,
            cardId: "bcard_push_b"
        )
        PopopxBusinessRouter.shared.observeIncoming(
            chatType: .direct, chatId: 987_654_322, itemId: 2, text: second.json
        )
        XCTAssertEqual(store.orders(serviceId: serviceId).count, 1, "fresh card_id must not duplicate the order row")
        XCTAssertEqual(store.orders(serviceId: serviceId).first?.stateRaw, "fulfilled")
        XCTAssertEqual(store.session(serviceId: serviceId)?.contactId, 987_654_322)

        // Another key cannot bind the contact or overwrite the cached state.
        let forged = signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_push", "state": "cancelled", "title": "Order"],
            key: otherKey,
            serviceId: serviceId,
            cardId: "bcard_forged"
        )
        PopopxBusinessRouter.shared.observeIncoming(
            chatType: .direct, chatId: 111_111_111, itemId: 3, text: forged.json
        )
        XCTAssertEqual(store.session(serviceId: serviceId)?.contactId, 987_654_322)
        XCTAssertEqual(store.orders(serviceId: serviceId).first?.stateRaw, "fulfilled")

        // Group frames never count as pairwise cards.
        PopopxBusinessRouter.shared.observeIncoming(
            chatType: .group, chatId: 222_222_222, itemId: 4, text: first.json
        )
        XCTAssertEqual(store.session(serviceId: serviceId)?.contactId, 987_654_322)
        XCTAssertEqual(store.orders(serviceId: serviceId).first?.stateRaw, "fulfilled")

        // A session without the pinned key cannot verify anything.
        XCTAssertFalse(PopopxSuiteCopy.sessionVerified(nil))
    }

    // MARK: - 6 · Local card status

    func testLocalActionStatusClearsOnlyWhenARefreshedCardDiffers() {
        let key = Curve25519.Signing.PrivateKey()
        let processing = decoded(signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_local_status", "state": "processing"],
            key: key,
            cardId: "bcard_local_a"
        ), key: key)
        let fulfilled = decoded(signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_local_status", "state": "fulfilled"],
            key: key,
            cardId: "bcard_local_b"
        ), key: key)
        let resigned = decoded(signedCard(
            cardType: "order_summary",
            fields: ["order_id": "ord_local_status", "state": "processing"],
            key: key,
            cardId: "bcard_local_c",
            issuedAtMs: 1_734_000_009_000
        ), key: key)

        XCTAssertFalse(PopopxSuiteCardStatusPolicy.clearsStatusOnRemoteCardChange(
            from: processing, to: processing, busy: false
        ))
        XCTAssertFalse(PopopxSuiteCardStatusPolicy.clearsStatusOnRemoteCardChange(
            from: processing, to: resigned, busy: false
        ))
        XCTAssertFalse(PopopxSuiteCardStatusPolicy.clearsStatusOnRemoteCardChange(
            from: processing, to: fulfilled, busy: true
        ))
        XCTAssertTrue(PopopxSuiteCardStatusPolicy.clearsStatusOnRemoteCardChange(
            from: processing, to: fulfilled, busy: false
        ))
    }
}
