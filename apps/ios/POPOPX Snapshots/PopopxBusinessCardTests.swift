//
//  PopopxBusinessCardTests.swift
//  POPOPX Snapshots
//
//  Pins the four hard contracts of the business suite:
//
//  1. The join-link grammar (`popopx://service/<service_id>?fp=<fingerprint>&channel=<token>`): strict,
//     disjoint from the eco form, and PII can never enter it.
//  2. The seven card payloads of `popopx.business.card.v1`: each fixture decodes through the marker
//     parser into its typed payload; a wrong schema, an unknown operator or an oversized frame fails closed.
//  3. The digital-goods gate: a `digital_entitlement` / `ai_compute` card never yields an external URL,
//     even for a perfectly valid https link — only native StoreKit 2 or a redeemed entitlement.
//  4. Ed25519 identity: a signed card verifies under the pinned fingerprint, and every tamper answers false.
//
//  Plus the store round-trip (sessions / orders / decision lock / revoke) against its own Keychain service.
//

import CryptoKit
import XCTest
@testable import POPOPX

final class PopopxBusinessCardTests: XCTestCase {

    // MARK: - Fixtures

    private let marker = PopopxBusinessCardWire.marker
    private let issuedAt: Int64 = 1_734_000_000_000

    private func b64url(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    private func mintKey() -> (privateKey: Curve25519.Signing.PrivateKey, fingerprint: String) {
        let key = Curve25519.Signing.PrivateKey()
        return (key, b64url(key.publicKey.rawRepresentation))
    }

    private func link(serviceId: String = "shop.one", fingerprint: String, channel: String = "chan-token-1") -> String {
        "popopx://service/\(serviceId)?fp=\(fingerprint)&channel=\(channel)"
    }

    private func merchant(operatorValue: String = "official") -> String {
        #"{"service_id":"shop.one","name":{"en":"Tea House","zh-Hans":"茶馆"},"operator":"\#(operatorValue)"}"#
    }

    private func frame(type: String, fulfillment: String = "informational", extra: String = "", payload: String) -> String {
        """
        \(marker){"schema":"popopx.business.card.v1","id":"card-1","type":"\(type)","issued_at":\(issuedAt),\
        "merchant":\(merchant()),"fulfillment":"\(fulfillment)",\(extra.isEmpty ? "" : "\(extra),")"payload":\(payload)}
        """
    }

    private func card(from wire: String) -> PopopxBusinessCard? {
        PopopxBusinessCardWire.parseVisibleCard(in: wire)
    }

    // MARK: - 1 · Join link grammar

    func testJoinLinkParsesServiceIdFingerprintAndChannel() throws {
        let (_, fp) = mintKey()
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp)))
        XCTAssertEqual(parsed.serviceId, "shop.one")
        XCTAssertEqual(parsed.fingerprint, fp)
        XCTAssertEqual(parsed.channel, "chan-token-1")
    }

    func testJoinLinkPercentDecodesTheChannel() throws {
        let (_, fp) = mintKey()
        let parsed = try XCTUnwrap(PopopxServiceLink.parse(link(fingerprint: fp, channel: "abc%2Fdef.ghi")))
        XCTAssertEqual(parsed.channel, "abc/def.ghi")
    }

    func testJoinLinkPercentDecodesTheGatewayHintAndKeepsCleartextToLoopback() throws {
        let (_, fp) = mintKey()
        let https = try XCTUnwrap(PopopxServiceLink.parse(
            "popopx://service/shop.one?fp=\(fp)&channel=bct_chan&gateway=https%3A%2F%2Fgw.example.invalid%2Fbase"
        ))
        XCTAssertEqual(https.gateway, "https://gw.example.invalid/base", "the %-encoded hint is URL-decoded")

        let loopback = try XCTUnwrap(PopopxServiceLink.parse(
            "popopx://service/shop.one?fp=\(fp)&channel=bct_chan&gateway=http%3A%2F%2Flocalhost%3A8090"
        ))
        XCTAssertEqual(loopback.gateway, "http://localhost:8090")

        let cleartext = try XCTUnwrap(PopopxServiceLink.parse(
            "popopx://service/shop.one?fp=\(fp)&channel=bct_chan&gateway=http%3A%2F%2Fshop.example.com"
        ))
        XCTAssertNil(cleartext.gateway, "cleartext beyond loopback never survives the grammar")
        XCTAssertEqual(cleartext.redeemToken, "bct_chan", "only the address hint dies, not the token")
    }

    func testJoinLinkIgnoresUnknownParameters() throws {
        let (_, fp) = mintKey()
        let text = "popopx://service/shop.one?ref=pamphlet&fp=\(fp)&channel=tok"
        XCTAssertEqual(try XCTUnwrap(PopopxServiceLink.parse(text)).serviceId, "shop.one")
    }

    func testJoinLinkRefusesDuplicatedParameters() {
        let (_, fp) = mintKey()
        XCTAssertNil(PopopxServiceLink.parse("popopx://service/shop.one?fp=\(fp)&fp=\(fp)&channel=tok"))
        XCTAssertNil(PopopxServiceLink.parse("popopx://service/shop.one?fp=\(fp)&channel=a&channel=b"))
    }

    func testJoinLinkRefusesBadFingerprintWhitespaceChannelAndFragment() {
        let (_, fp) = mintKey()
        XCTAssertNil(PopopxServiceLink.parse(link(fingerprint: "not-a-fingerprint")), "short fingerprint")
        XCTAssertNil(PopopxServiceLink.parse(link(fingerprint: fp, channel: "has%20space")), "whitespace channel")
        XCTAssertNil(PopopxServiceLink.parse(link(fingerprint: fp) + "#frag"), "fragment")
        XCTAssertNil(PopopxServiceLink.parse(link(serviceId: "bad/id", fingerprint: fp)), "illegal service id")
        XCTAssertNil(PopopxServiceLink.parse(link(fingerprint: fp).replacingOccurrences(of: "channel=", with: "chan=")), "missing channel")
    }

    func testEcoServiceFormIsNotClaimedByTheBusinessGrammar() {
        let eco = "popopx://service?uri=https%3A%2F%2Fsmp1.example.invalid%2Fa&ref=card"
        XCTAssertFalse(PopopxServiceLink.claims(eco))
        XCTAssertNil(PopopxServiceLink.parse(eco))
        XCTAssertTrue(PopopxServiceLink.claims(link(fingerprint: "x")))
    }

    func testScanRouterClaimsTheBusinessLinkBeforeAnyOtherFlow() {
        let (_, fp) = mintKey()
        let payload = PopopxScanRouter.classify(link(fingerprint: fp))
        guard case let .businessService(text) = payload else {
            return XCTFail("expected .businessService, got \(payload)")
        }
        XCTAssertEqual(text, link(fingerprint: fp))
    }

    // MARK: - 2 · The seven payloads

    func testMerchantProfileCardDecodes() throws {
        let wire = frame(type: "merchant_profile", payload: #"{"description":"Neighbourhood tea house","status":"hybrid","scopes":["order.status","booking.create"]}"#)
        let card = try XCTUnwrap(card(from: wire))
        guard case let .merchantProfile(profile) = card.payload else { return XCTFail("wrong payload") }
        XCTAssertEqual(card.merchant.operator, .official)
        XCTAssertEqual(profile.status, .hybrid)
        XCTAssertEqual(profile.scopes, ["order.status", "booking.create"])
        XCTAssertEqual(card.displayName(preferred: ["zh-Hans"]), "茶馆")
        XCTAssertEqual(card.displayName(preferred: ["fr"]), "Tea House", "unknown language falls back to en")
    }

    func testCatalogItemCardDecodes() throws {
        let payload = #"{"name":"Jasmine tea","sku":"TEA-1","price_minor":1280,"currency":"USD","specs":[{"name":"Weight","value":"100 g"}],"availability":"in_stock","availability_detail":"Ships in 2 days"}"#
        let wire = frame(type: "catalog_item", fulfillment: "physical_goods", extra: #""cta_url":"https://shop.example.com/teas/one""#, payload: payload)
        let card = try XCTUnwrap(card(from: wire))
        guard case let .catalogItem(item) = card.payload else { return XCTFail("wrong payload") }
        XCTAssertEqual(item.priceMinor, 1280)
        XCTAssertEqual(item.currency, "USD")
        XCTAssertEqual(item.availability, .inStock)
        XCTAssertEqual(item.specs.count, 1)
    }

    func testOrderSummaryCardDecodes() throws {
        let payload = #"{"order_id":"ord-1","state":"paid","lines":[{"name":"Jasmine tea","quantity":2,"amount_minor":2560}],"total_minor":2560,"currency":"USD","note":"Packed"}"#
        let card = try XCTUnwrap(card(from: frame(type: "order_summary", fulfillment: "physical_goods", payload: payload)))
        guard case let .orderSummary(order) = card.payload else { return XCTFail("wrong payload") }
        XCTAssertEqual(order.state, .paid)
        XCTAssertEqual(order.totalMinor, 2560)
        XCTAssertEqual(order.lines.first?.quantity, 2)
    }

    func testBookingSlotCardDecodes() throws {
        let payload = #"{"booking_id":"bk-1","service":"Tea tasting","slots":[{"id":"s1","start":1734050000,"minutes":60},{"id":"s2","start":1734053600,"minutes":60}],"state":"proposed","note":"Pick one"}"#
        let card = try XCTUnwrap(card(from: frame(type: "booking_slot", fulfillment: "service_booking", payload: payload)))
        guard case let .bookingSlot(booking) = card.payload else { return XCTFail("wrong payload") }
        XCTAssertEqual(booking.state, .proposed)
        XCTAssertEqual(booking.slots.map(\.id), ["s1", "s2"])
    }

    func testQuoteApprovalCardDecodes() throws {
        let payload = #"{"quote_id":"q-1","title":"Kitchen repair","amount_minor":9900,"currency":"USD","valid_until":1734100000000,"state":"pending","lines":["Parts","Labour"]}"#
        let card = try XCTUnwrap(card(from: frame(type: "quote_approval", fulfillment: "service_booking", payload: payload)))
        guard case let .quoteApproval(quote) = card.payload else { return XCTFail("wrong payload") }
        XCTAssertEqual(quote.state, .pending)
        XCTAssertEqual(quote.amountMinor, 9900)
        XCTAssertEqual(quote.lines.count, 2)
    }

    func testAiTaskProgressCardDecodes() throws {
        let payload = #"{"task_id":"t-1","agent":"Research assistant","state":"waiting_approval","percent":40,"steps":[{"label":"Collect sources","state":"done"},{"label":"Draft","state":"active"}]}"#
        let card = try XCTUnwrap(card(from: frame(type: "ai_task_progress", fulfillment: "ai_compute", payload: payload)))
        guard case let .aiTaskProgress(task) = card.payload else { return XCTFail("wrong payload") }
        XCTAssertEqual(task.state, .waitingApproval)
        XCTAssertEqual(task.percent, 40)
        XCTAssertEqual(task.steps.last?.state, .active)
    }

    func testAfterSalesTicketCardDecodes() throws {
        let payload = #"{"ticket_id":"as-1","order_id":"ord-1","state":"refund_pending","refund_amount_minor":1280,"currency":"USD","timeline":[{"at":1734040000,"text":"Return received"}]}"#
        let card = try XCTUnwrap(card(from: frame(type: "after_sales_ticket", fulfillment: "physical_goods", payload: payload)))
        guard case let .afterSalesTicket(ticket) = card.payload else { return XCTFail("wrong payload") }
        XCTAssertEqual(ticket.state, .refundPending)
        XCTAssertEqual(ticket.refundAmountMinor, 1280)
        XCTAssertEqual(ticket.timeline.first?.text.resolve(preferred: ["en"]), "Return received")
    }

    func testCardParseSurvivesAPrecedingSentenceAndOneLineFrame() throws {
        let payload = #"{"description":"Tea house","status":"ai","scopes":[]}"#
        let wire = "Our tea house is open today. " + frame(type: "merchant_profile", payload: payload)
        XCTAssertNotNil(card(from: wire))
    }

    func testWrongSchemaUnknownOperatorAndOversizedFrameFailClosed() {
        let good = frame(type: "merchant_profile", payload: #"{"status":"ai","scopes":[]}"#)
        XCTAssertNotNil(card(from: good))

        let wrongSchema = good.replacingOccurrences(of: "popopx.business.card.v1", with: "popopx.business.card.v9")
        XCTAssertNil(card(from: wrongSchema))
        XCTAssertTrue(PopopxBusinessCardWire.isControlText(wrongSchema), "claimed but unparseable = control text")

        let unknownOperator = frame(type: "merchant_profile", payload: #"{"status":"ai","scopes":[]}"#)
            .replacingOccurrences(of: #""operator":"official""#, with: #""operator":"rogue""#)
        XCTAssertNil(card(from: unknownOperator))

        let oversized = marker + String(repeating: "x", count: PopopxBusinessLimits.maximumFrameCharacters + 1)
        XCTAssertNil(card(from: oversized))
        XCTAssertTrue(PopopxBusinessCardWire.isControlText(oversized))
        XCTAssertTrue(PopopxSysMarker.isSignalText(oversized), "the signal filter must hide a malformed frame")
        XCTAssertFalse(PopopxSysMarker.isSignalText(good), "a valid card is content, not a signal")
    }

    func testWireStringRoundTrip() throws {
        let payload = #"{"order_id":"ord-1","state":"placed","lines":[],"total_minor":0,"currency":"USD"}"#
        let parsed = try XCTUnwrap(card(from: frame(type: "order_summary", payload: payload)))
        let wire = try XCTUnwrap(PopopxBusinessCardWire.wireString(for: parsed))
        let again = try XCTUnwrap(card(from: wire))
        XCTAssertEqual(again, parsed)
    }

    // MARK: - 3 · The digital-goods gate

    private func digitalCard(fulfillment: String, cta: String?, sku: String?) throws -> PopopxBusinessCard {
        var extra: [String] = []
        if let cta { extra.append(#""cta_url":"\#(cta)""#) }
        if let sku { extra.append(#""store_product_id":"\#(sku)""#) }
        let payload = #"{"name":"Course","price_minor":990,"currency":"USD","specs":[],"availability":"in_stock"}"#
        return try XCTUnwrap(card(from: frame(
            type: "catalog_item",
            fulfillment: fulfillment,
            extra: extra.joined(separator: ","),
            payload: payload
        )))
    }

    func testDigitalCardWithHttpsLinkIsBlocked() throws {
        for fulfillment in ["digital_entitlement", "ai_compute"] {
            let card = try digitalCard(fulfillment: fulfillment, cta: "https://shop.example.com/buy", sku: nil)
            XCTAssertEqual(PopopxBusinessCompliance.verdict(for: card), .externalLinkBlocked,
                           "\(fulfillment) must never surface an external pay link")
        }
    }

    func testDigitalCardWithProductIdRequiresStoreKit() throws {
        let card = try digitalCard(fulfillment: "digital_entitlement", cta: nil, sku: "com.example.course.one")
        XCTAssertEqual(PopopxBusinessCompliance.verdict(for: card), .storeKitRequired(productId: "com.example.course.one"))
    }

    func testDigitalCardWithoutAnyProductIsEntitlementOnly() throws {
        let card = try digitalCard(fulfillment: "ai_compute", cta: nil, sku: nil)
        XCTAssertEqual(PopopxBusinessCompliance.verdict(for: card), .entitlementOnly)
    }

    func testNonDigitalCardMayOpenOnlyAbsoluteHttps() throws {
        let https = try digitalCard(fulfillment: "physical_goods", cta: "https://shop.example.com/teas/one", sku: nil)
        guard case let .externalLinkAllowed(url) = PopopxBusinessCompliance.verdict(for: https) else {
            return XCTFail("https should be allowed for physical goods")
        }
        XCTAssertEqual(url.host, "shop.example.com")

        for refused in ["http://shop.example.com/one", "shop.example.com/one", "popopx://shop/one"] {
            let card = try digitalCard(fulfillment: "physical_goods", cta: refused, sku: nil)
            XCTAssertEqual(PopopxBusinessCompliance.verdict(for: card), .externalLinkBlocked, refused)
        }
    }

    func testInformationalCardNeedsNoAction() throws {
        let card = try XCTUnwrap(card(from: frame(type: "merchant_profile", payload: #"{"status":"ai","scopes":[]}"#)))
        XCTAssertEqual(PopopxBusinessCompliance.verdict(for: card), .noActionNeeded)
    }

    func testStoreProductIdShape() {
        XCTAssertTrue(PopopxBusinessCompliance.isValidStoreProductId("com.example.course.one"))
        XCTAssertFalse(PopopxBusinessCompliance.isValidStoreProductId("has space"))
        XCTAssertFalse(PopopxBusinessCompliance.isValidStoreProductId(""))
    }

    // MARK: - 4 · Ed25519 identity

    private func signedProfile(against fingerprint: String, key: Curve25519.Signing.PrivateKey) throws -> PopopxBusinessCard {
        var card = try XCTUnwrap(self.card(from: frame(
            type: "merchant_profile",
            payload: #"{"description":"Tea house","status":"human","scopes":["order.status"]}"#
        )))
        let message = try XCTUnwrap(PopopxBusinessSignature.canonicalBytes(for: card))
        card.signature = b64url(try key.signature(for: message))
        _ = fingerprint
        return card
    }

    func testSignedCardVerifiesUnderThePinnedFingerprint() throws {
        let (key, fp) = mintKey()
        let card = try signedProfile(against: fp, key: key)
        XCTAssertTrue(PopopxBusinessSignature.verify(card: card, fingerprint: fp))
        // The same card object survives the wire and still verifies.
        let wire = try XCTUnwrap(PopopxBusinessCardWire.wireString(for: card))
        let again = try XCTUnwrap(self.card(from: wire))
        XCTAssertTrue(PopopxBusinessSignature.verify(card: again, fingerprint: fp))
    }

    func testTamperedCardAndWrongKeyDoNotVerify() throws {
        let (key, fp) = mintKey()
        var card = try signedProfile(against: fp, key: key)

        var tampered = card
        tampered.merchant.name = PopopxBusinessLocalizedText("Forged Tea House")
        XCTAssertFalse(PopopxBusinessSignature.verify(card: tampered, fingerprint: fp))

        card.signature = nil
        XCTAssertFalse(PopopxBusinessSignature.verify(card: card, fingerprint: fp), "unsigned is never verified")

        let (otherKey, _) = mintKey()
        let otherSigned = try signedProfile(against: fp, key: otherKey)
        XCTAssertFalse(PopopxBusinessSignature.verify(card: otherSigned, fingerprint: fp), "wrong key")
    }

    func testFingerprintAndShortFormShapes() {
        let (_, fp) = mintKey()
        XCTAssertTrue(PopopxBusinessSignature.isFingerprint(fp))
        XCTAssertFalse(PopopxBusinessSignature.isFingerprint("abc"))
        let short = PopopxBusinessSignature.shortForm(fingerprint: fp)
        XCTAssertEqual(short.count, 17, "eight hex bytes in two groups of four: XXXXXXXX:XXXXXXXX")
        XCTAssertEqual(short.filter { $0 == ":" }.count, 1)
    }

    // MARK: - 5 · Store round-trip

    @MainActor
    func testSessionOrderAndDecisionRoundTrip() {
        let store = PopopxBusinessSessionStore.shared
        store.clearAll()
        defer { store.clearAll() }

        let session = PopopxBusinessSession(
            serviceId: "shop.one",
            pairwiseConnectionID: "pc-1",
            displayName: "Tea House",
            operatorRaw: "official",
            fingerprint: "fp",
            scopes: ["order.status"],
            connectedAtMs: 1_734_000_000_000,
            contactId: nil
        )
        XCTAssertTrue(store.upsert(session))
        XCTAssertEqual(store.session(serviceId: "shop.one")?.pairwiseConnectionID, "pc-1")
        XCTAssertNil(store.session(serviceId: "shop.one")?.contactId)

        XCTAssertTrue(store.bindContact(contactId: 42, serviceId: "shop.one"))
        XCTAssertEqual(store.session(contactId: 42)?.serviceId, "shop.one")

        let order = PopopxBusinessOrderRecord(
            id: "ord-1", type: .orderSummary, serviceId: "shop.one",
            title: "ord-1", stateRaw: "paid", updatedAtMs: 1_734_000_100_000
        )
        XCTAssertTrue(store.upsertOrder(order))
        XCTAssertEqual(store.orders(serviceId: "shop.one").first?.stateRaw, "paid")

        XCTAssertTrue(store.claimDecision(cardId: "card-1", decision: "quote:q-1:approve"))
        XCTAssertFalse(store.claimDecision(cardId: "card-1", decision: "quote:q-1:reject"), "one answer per card")
        store.releaseDecision(cardId: "card-1")
        XCTAssertTrue(store.claimDecision(cardId: "card-1", decision: "quote:q-1:approve"), "a failed send frees the answer")

        let removed = store.revoke(serviceId: "shop.one")
        XCTAssertEqual(removed?.contactId, 42, "the caller receives the removed session to address the receipt")
        XCTAssertNil(store.session(serviceId: "shop.one"))
        XCTAssertTrue(store.orders(serviceId: "shop.one").isEmpty, "cached orders go with the session")
        XCTAssertNil(store.decision(cardId: "card-1"), "the decision lock is cleared by revoke")
    }

    @MainActor
    func testOrderRecordExcludesIdentityAndCatalogCards() throws {
        let profile = try XCTUnwrap(card(from: frame(type: "merchant_profile", payload: #"{"status":"ai","scopes":[]}"#)))
        XCTAssertNil(profile.orderRecord())
        let catalog = try XCTUnwrap(card(from: frame(
            type: "catalog_item", fulfillment: "physical_goods",
            payload: #"{"name":"Tea","price_minor":100,"currency":"USD","specs":[],"availability":"in_stock"}"#
        )))
        XCTAssertNil(catalog.orderRecord())
        let order = try XCTUnwrap(card(from: frame(
            type: "order_summary",
            payload: #"{"order_id":"ord-9","state":"fulfilling","lines":[],"total_minor":0,"currency":"USD"}"#
        )))
        XCTAssertEqual(order.orderRecord()?.stateRaw, "fulfilling")
    }
}
