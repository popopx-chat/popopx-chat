//
//  PopopxBusinessCardWire.swift
//  POPOPX (iOS)
//
//  The `popopx.business.card.v1` wire: one envelope, seven typed payloads, the render marker, the
//  Ed25519 identity check and the fulfilment-compliance gate.
//
//  Wire shape (snake_case on the wire, one compact JSON object after the marker):
//
//    ::POPOPX_BCARD::{"schema":"popopx.business.card.v1","id":"…","type":"catalog_item",
//      "issued_at":1734000000000,"expires_at":…,
//      "merchant":{"service_id":"…","name":"…" | {"en":"…","zh-Hans":"…"},"operator":"official"},
//      "fulfillment":"physical_goods" | "service_booking" | "digital_entitlement" | "ai_compute" | "informational",
//      "store_product_id":"…","cta_url":"https://…","sig":"<base64url Ed25519>",
//      "payload":{…one of the seven shapes below…}}
//
//  Multilingual fallback: every user-visible string may be a plain string or a `{lang: text}` map.
//  Resolution walks the device's preferred languages (exact, then prefix), then `en`, then the first
//  entry in a deterministic order — so a merchant that ships only `zh-Hans` still renders on an
//  English phone, and a card that ships both never shows a blank.
//
//  Signature: Ed25519 over the canonical UTF-8 bytes of the card WITHOUT its `sig` field
//  (`JSONEncoder` with `.sortedKeys`; `PopopxBusinessSignature.canonicalBytes`). Only a
//  `merchant_profile` card needs one to show the verified state; an unsigned card still renders,
//  with the unverified marker, because refusing to show what a merchant says is not this engine's job —
//  refusing to *claim* it was verified is.
//
//  Compliance gate (hard, test-pinned): a card whose `fulfillment` is `digital_entitlement` or
//  `ai_compute` may never surface an external pay link. `PopopxBusinessCompliance.verdict` returns
//  `.externalLinkBlocked` for such a card even when the URL is a perfectly valid https link, and the
//  renderer never builds a tappable link for digital fulfilments — only a native StoreKit 2 purchase
//  (when `store_product_id` is present) or an entitlement-voucher note. Non-digital cards may show a
//  link, but only an absolute https one.
//

import CryptoKit
import Foundation

// MARK: - Wire marker

/// The marker that carries one card inside an ordinary chat message.
enum PopopxBusinessCardWire {
    static let marker = "::POPOPX_BCARD::"

    /// Whole-message parse for a card that must render. Only a `create`-shaped, visible card is returned;
    /// control uses of the marker (none in v1 — the envelope has no update mode) are suppressed by
    /// `isControlText`, which hides a malformed line instead of showing raw protocol text in a bubble.
    ///
    /// The producer writes the machine line after (or instead of) a readable sentence, same as the other
    /// marker families: the search walks marker occurrences from the end, requires a whitespace boundary,
    /// and accepts the first suffix that decodes into a sane card.
    static func parseVisibleCard(in text: String) -> PopopxBusinessCard? {
        var searchEnd = text.endIndex
        while let range = text.range(of: marker, options: .backwards, range: text.startIndex..<searchEnd) {
            let atBoundary = range.lowerBound == text.startIndex || text[text.index(before: range.lowerBound)].isWhitespace
            if atBoundary, let card = decodeSuffix(text[range.upperBound...]) {
                return card
            }
            searchEnd = range.lowerBound
        }
        for token in text.split(whereSeparator: \.isWhitespace).reversed() {
            guard token.hasPrefix(marker) else { continue }
            return decodeSuffix(token.dropFirst(marker.count))
        }
        return nil
    }

    /// The render-suppression answer for `PopopxSysMarker.isSignalText`: anything that claims the marker
    /// but does not decode into a visible card is protocol traffic, malformed or not, and must never reach
    /// a bubble, a chat-list preview or a notification. A valid visible card is *content* and stays visible.
    static func isControlText(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(marker) else { return false }
        return parseVisibleCard(in: trimmed) == nil
    }

    /// Canonical wire form, used by the tests and by this device's own outbound demo echo.
    /// The client never mints merchant cards on its own; it exists so a fixture can be built and read back
    /// with the exact bytes the service suite is documented to send.
    static func wireString(for card: PopopxBusinessCard) -> String? {
        guard card.isSane, let data = try? JSONEncoder().encode(card) else { return nil }
        return "\(marker)\(String(decoding: data, as: UTF8.self))"
    }

    /// One JSON document, one line, inside the frame cap.
    private static func decodeSuffix(_ suffix: Substring) -> PopopxBusinessCard? {
        let json = String(suffix)
        guard !json.isEmpty, json.count <= PopopxBusinessLimits.maximumFrameCharacters,
              !json.contains("\n"), !json.contains("\r"),
              let data = json.data(using: .utf8) else { return nil }
        let decoder = JSONDecoder()
        guard let card = try? decoder.decode(PopopxBusinessCard.self, from: data), card.isSane else { return nil }
        return card
    }

    /// Ids that may ride a `::CB::` uplink: printable ASCII, no whitespace and no colon (the callback
    /// line is concatenated without escaping, so either would split it), `[A-Za-z0-9._-]` only.
    static func isOpaqueId(_ value: String, maximumCharacters: Int = 64) -> Bool {
        !value.isEmpty && value.count <= maximumCharacters && value.unicodeScalars.allSatisfy { scalar in
            switch scalar {
            case "a"..."z", "A"..."Z", "0"..."9", ".", "_", "-":
                return true
            default:
                return false
            }
        }
    }
}

// MARK: - Localized text

/// A merchant string that may arrive as one plain string or as a `{language: text}` map.
struct PopopxBusinessLocalizedText: Codable, Hashable, Sendable {
    /// Language tag → text. Keys keep the producer's spelling (`zh-Hans`, `en`, `pt-BR` …).
    var table: [String: String]

    init(_ plain: String) {
        table = ["en": plain]
    }

    init(table: [String: String]) {
        self.table = table
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.singleValueContainer()
        if let plain = try? container.decode(String.self) {
            table = ["en": plain]
            return
        }
        table = try container.decode([String: String].self)
    }

    func encode(to encoder: any Encoder) throws {
        var container = encoder.singleValueContainer()
        // One entry encodes as the plain string, which is the shape every producer writes first.
        if table.count == 1, let only = table["en"] {
            try container.encode(only)
            return
        }
        try container.encode(table)
    }

    /// Resolution order: each preferred language exact, then its prefix family (`zh-Hans-CN` also tries
    /// `zh-Hans` and `zh`), then `en`, then the lexicographically first entry. Deterministic by construction.
    func resolve(preferred: [String] = Locale.preferredLanguages) -> String {
        for language in preferred {
            if let exact = table[language] { return exact }
            let family = language.split(separator: "-").first.map(String.init) ?? language
            if let prefixed = table.first(where: { $0.key.split(separator: "-").first.map(String.init) == family }) {
                return prefixed.value
            }
        }
        if let english = table["en"] { return english }
        return table.sorted { $0.key < $1.key }.first?.value ?? ""
    }

    var isSane: Bool {
        !table.isEmpty && table.count <= 8
            && table.allSatisfy { !$0.key.isEmpty && $0.value.count <= PopopxBusinessLimits.maximumTextCharacters }
    }
}

// MARK: - Enums

/// Who operates the merchant. Decided by the service suite and carried inside the signed profile;
/// the badge only renders this value, it never upgrades it on its own.
enum PopopxBusinessOperator: String, Codable, CaseIterable, Sendable {
    /// POPOPX-verified official operator.
    case official
    /// The merchant runs the suite on its own infrastructure.
    case selfHosted = "self_hosted"
    /// Community-operated service.
    case community
    /// A third-party integrator acting for a merchant.
    case thirdParty = "third_party"
}

/// The seven structured card kinds of `popopx.business.card.v1`.
enum PopopxBusinessCardType: String, Codable, CaseIterable, Sendable {
    case merchantProfile = "merchant_profile"
    case catalogItem = "catalog_item"
    case orderSummary = "order_summary"
    case bookingSlot = "booking_slot"
    case quoteApproval = "quote_approval"
    case aiTaskProgress = "ai_task_progress"
    case afterSalesTicket = "after_sales_ticket"
}

/// What fulfilling this card would hand over. The two digital values are the App Store review surface:
/// their cards may never carry an external pay link (see `PopopxBusinessCompliance`).
enum PopopxBusinessFulfillment: String, Codable, CaseIterable, Sendable {
    case physicalGoods = "physical_goods"
    /// A booked service or appointment (a person or a place performs it).
    case serviceBooking = "service_booking"
    /// A digital entitlement (membership, course, download) — StoreKit 2 or a redeemed voucher only.
    case digitalEntitlement = "digital_entitlement"
    /// AI compute sold as a service — StoreKit 2 or a redeemed voucher only.
    case aiCompute = "ai_compute"
    /// Nothing is sold: status and information cards.
    case informational
}

// MARK: - Merchant identity

/// The signed identity block that is repeated on every card, so one card alone can answer "who says so".
struct PopopxBusinessMerchant: Codable, Hashable, Sendable {
    var serviceId: String
    var name: PopopxBusinessLocalizedText
    var `operator`: PopopxBusinessOperator

    private enum CodingKeys: String, CodingKey {
        case serviceId = "service_id"
        case name
        case `operator`
    }
}

// MARK: - The card

/// One decoded business card. Value type, no local state: what a card *does* (record a decision, cache a
/// progress row) is the router's work, exactly like the eco card families.
struct PopopxBusinessCard: Codable, Hashable, Identifiable, Sendable {
    var schema: String
    var id: String
    var type: PopopxBusinessCardType
    var issuedAtMs: Int64
    var expiresAtMs: Int64?
    var merchant: PopopxBusinessMerchant
    var fulfillment: PopopxBusinessFulfillment
    /// Present only when the merchant sells through App Store IAP; the digital gate routes to it.
    var storeProductID: String?
    /// The merchant's external link (shop page, booking page). Never rendered for digital fulfilments.
    var ctaURL: String?
    /// Optional Ed25519 signature (base64url, 64 bytes) over the canonical bytes of this card minus `sig`.
    var signature: String?
    var payload: PopopxBusinessPayload

    private enum CodingKeys: String, CodingKey {
        case schema, id, type
        case issuedAtMs = "issued_at"
        case expiresAtMs = "expires_at"
        case merchant, fulfillment
        case storeProductID = "store_product_id"
        case ctaURL = "cta_url"
        case signature = "sig"
        case payload
    }

    init(
        schema: String = PopopxBusinessSchema.identifier,
        id: String,
        type: PopopxBusinessCardType,
        issuedAtMs: Int64,
        expiresAtMs: Int64? = nil,
        merchant: PopopxBusinessMerchant,
        fulfillment: PopopxBusinessFulfillment = .informational,
        storeProductID: String? = nil,
        ctaURL: String? = nil,
        signature: String? = nil,
        payload: PopopxBusinessPayload
    ) {
        self.schema = schema
        self.id = id
        self.type = type
        self.issuedAtMs = issuedAtMs
        self.expiresAtMs = expiresAtMs
        self.merchant = merchant
        self.fulfillment = fulfillment
        self.storeProductID = storeProductID
        self.ctaURL = ctaURL
        self.signature = signature
        self.payload = payload
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        schema = try container.decode(String.self, forKey: .schema)
        guard schema == PopopxBusinessSchema.identifier else {
            throw DecodingError.dataCorruptedError(forKey: .schema, in: container, debugDescription: "unknown schema")
        }
        id = try container.decode(String.self, forKey: .id)
        type = try container.decode(PopopxBusinessCardType.self, forKey: .type)
        issuedAtMs = try container.decode(Int64.self, forKey: .issuedAtMs)
        expiresAtMs = try container.decodeIfPresent(Int64.self, forKey: .expiresAtMs)
        merchant = try container.decode(PopopxBusinessMerchant.self, forKey: .merchant)
        fulfillment = try container.decodeIfPresent(PopopxBusinessFulfillment.self, forKey: .fulfillment) ?? .informational
        storeProductID = try container.decodeIfPresent(String.self, forKey: .storeProductID)
        ctaURL = try container.decodeIfPresent(String.self, forKey: .ctaURL)
        signature = try container.decodeIfPresent(String.self, forKey: .signature)
        switch type {
        case .merchantProfile:
            payload = .merchantProfile(try container.decode(MerchantProfile.self, forKey: .payload))
        case .catalogItem:
            payload = .catalogItem(try container.decode(CatalogItem.self, forKey: .payload))
        case .orderSummary:
            payload = .orderSummary(try container.decode(OrderSummary.self, forKey: .payload))
        case .bookingSlot:
            payload = .bookingSlot(try container.decode(BookingSlot.self, forKey: .payload))
        case .quoteApproval:
            payload = .quoteApproval(try container.decode(QuoteApproval.self, forKey: .payload))
        case .aiTaskProgress:
            payload = .aiTaskProgress(try container.decode(AiTaskProgress.self, forKey: .payload))
        case .afterSalesTicket:
            payload = .afterSalesTicket(try container.decode(AfterSalesTicket.self, forKey: .payload))
        }
    }

    func encode(to encoder: any Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(schema, forKey: .schema)
        try container.encode(id, forKey: .id)
        try container.encode(type, forKey: .type)
        try container.encode(issuedAtMs, forKey: .issuedAtMs)
        try container.encodeIfPresent(expiresAtMs, forKey: .expiresAtMs)
        try container.encode(merchant, forKey: .merchant)
        try container.encode(fulfillment, forKey: .fulfillment)
        try container.encodeIfPresent(storeProductID, forKey: .storeProductID)
        try container.encodeIfPresent(ctaURL, forKey: .ctaURL)
        try container.encodeIfPresent(signature, forKey: .signature)
        switch payload {
        case let .merchantProfile(value): try container.encode(value, forKey: .payload)
        case let .catalogItem(value): try container.encode(value, forKey: .payload)
        case let .orderSummary(value): try container.encode(value, forKey: .payload)
        case let .bookingSlot(value): try container.encode(value, forKey: .payload)
        case let .quoteApproval(value): try container.encode(value, forKey: .payload)
        case let .aiTaskProgress(value): try container.encode(value, forKey: .payload)
        case let .afterSalesTicket(value): try container.encode(value, forKey: .payload)
        }
    }

    var isSane: Bool {
        PopopxBusinessCardWire.isOpaqueId(id)
            && issuedAtMs > 0
            && (expiresAtMs == nil || expiresAtMs! > 0)
            && !merchant.serviceId.isEmpty
            && merchant.serviceId.count <= PopopxBusinessLimits.maximumServiceIdCharacters
            && merchant.name.isSane
            && (storeProductID == nil || PopopxBusinessCompliance.isValidStoreProductId(storeProductID!))
            && (ctaURL == nil || ctaURL!.count <= PopopxBusinessLimits.maximumLinkCharacters)
            && (signature == nil || (signature!.count <= 128 && PopopxBusinessSignature.decodeBase64URL(signature!)?.count == 64))
            && payload.isSane
    }

    /// Whether the card has lapsed on the caller's clock. Views and the router share this one predicate.
    func isLive(nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> Bool {
        expiresAtMs.map { nowMs < $0 } ?? true
    }

    func displayName(preferred: [String] = Locale.preferredLanguages) -> String {
        merchant.name.resolve(preferred: preferred)
    }
}

// MARK: - Payloads

enum PopopxBusinessPayload: Hashable, Sendable {
    case merchantProfile(PopopxBusinessCard.MerchantProfile)
    case catalogItem(PopopxBusinessCard.CatalogItem)
    case orderSummary(PopopxBusinessCard.OrderSummary)
    case bookingSlot(PopopxBusinessCard.BookingSlot)
    case quoteApproval(PopopxBusinessCard.QuoteApproval)
    case aiTaskProgress(PopopxBusinessCard.AiTaskProgress)
    case afterSalesTicket(PopopxBusinessCard.AfterSalesTicket)

    var isSane: Bool {
        switch self {
        case let .merchantProfile(value): value.isSane
        case let .catalogItem(value): value.isSane
        case let .orderSummary(value): value.isSane
        case let .bookingSlot(value): value.isSane
        case let .quoteApproval(value): value.isSane
        case let .aiTaskProgress(value): value.isSane
        case let .afterSalesTicket(value): value.isSane
        }
    }
}

extension PopopxBusinessCard {
    /// 1 · The merchant's identity card and the service desk's state.
    struct MerchantProfile: Codable, Hashable, Sendable {
        enum ServiceStatus: String, Codable, Sendable {
            case ai, human, hybrid, offline
        }

        var description: PopopxBusinessLocalizedText?
        var status: ServiceStatus
        /// The minimal scopes this service asks for, e.g. `order.status`, `booking.create`.
        var scopes: [String]

        var isSane: Bool {
            (description == nil || description!.isSane)
                && scopes.count <= PopopxBusinessLimits.maximumScopes
                && scopes.allSatisfy { !$0.isEmpty && $0.count <= PopopxBusinessLimits.maximumLabelCharacters }
                && Set(scopes).count == scopes.count
        }
    }

    /// 2 · A product or service entry.
    struct CatalogItem: Codable, Hashable, Sendable {
        enum Availability: String, Codable, Sendable {
            case inStock = "in_stock"
            case outOfStock = "out_of_stock"
            case backorder
            case preorder
        }

        struct Spec: Codable, Hashable, Sendable {
            var name: PopopxBusinessLocalizedText
            var value: PopopxBusinessLocalizedText
        }

        var name: PopopxBusinessLocalizedText
        var sku: String?
        /// Integer minor units (cents). The card never parses money from a formatted string.
        var priceMinor: Int
        var currency: String
        var specs: [Spec]
        var availability: Availability
        /// Stock count or schedule line, merchant-authored text.
        var availabilityDetail: PopopxBusinessLocalizedText?

        private enum CodingKeys: String, CodingKey {
            case name, sku, specs, availability
            case priceMinor = "price_minor"
            case currency
            case availabilityDetail = "availability_detail"
        }

        var isSane: Bool {
            name.isSane && (sku == nil || sku!.count <= PopopxBusinessLimits.maximumLabelCharacters)
                && priceMinor >= 0 && priceMinor <= 100_000_000
                && currency.count == 3 && currency.uppercased() == currency
                && specs.count <= PopopxBusinessLimits.maximumRows && specs.allSatisfy { $0.name.isSane && $0.value.isSane }
                && (availabilityDetail == nil || availabilityDetail!.isSane)
        }
    }

    /// 3 · Purchase confirmation and order state.
    struct OrderSummary: Codable, Hashable, Sendable {
        enum State: String, Codable, Sendable {
            case placed, paid, fulfilling, completed, refunded, cancelled
        }

        struct Line: Codable, Hashable, Sendable {
            var name: PopopxBusinessLocalizedText
            var quantity: Int
            var amountMinor: Int

            private enum CodingKeys: String, CodingKey {
                case name, quantity
                case amountMinor = "amount_minor"
            }

            var isSane: Bool {
                name.isSane && (1...999).contains(quantity) && amountMinor >= 0 && amountMinor <= 100_000_000
            }
        }

        var orderId: String
        var state: State
        var lines: [Line]
        var totalMinor: Int
        var currency: String
        var note: PopopxBusinessLocalizedText?

        private enum CodingKeys: String, CodingKey {
            case orderId = "order_id"
            case state, lines, currency, note
            case totalMinor = "total_minor"
        }

        var isSane: Bool {
            PopopxBusinessCardWire.isOpaqueId(orderId)
                && lines.count <= PopopxBusinessLimits.maximumRows && lines.allSatisfy(\.isSane)
                && totalMinor >= 0 && totalMinor <= 100_000_000
                && currency.count == 3 && currency.uppercased() == currency
                && (note == nil || note!.isSane)
        }
    }

    /// 4 · Booking-slot selection and confirmation.
    struct BookingSlot: Codable, Hashable, Sendable {
        enum State: String, Codable, Sendable {
            case proposed, confirmed, cancelled
        }

        struct Slot: Codable, Hashable, Identifiable, Sendable {
            var id: String
            /// Unix epoch seconds of the slot start (UTC). The card renders in the device's local time zone.
            var start: Int64
            var minutes: Int

            var isSane: Bool { PopopxBusinessCardWire.isOpaqueId(id) && start > 0 && (5...24 * 60).contains(minutes) }
        }

        var bookingId: String
        var service: PopopxBusinessLocalizedText
        var slots: [Slot]
        var state: State
        /// Which slot the merchant (or this device's earlier answer) settled on.
        var selectedSlotId: String?
        var note: PopopxBusinessLocalizedText?

        private enum CodingKeys: String, CodingKey {
            case bookingId = "booking_id"
            case service, slots, state, note
            case selectedSlotId = "selected_slot_id"
        }

        var isSane: Bool {
            PopopxBusinessCardWire.isOpaqueId(bookingId)
                && service.isSane
                && slots.count <= PopopxBusinessLimits.maximumSlots && slots.allSatisfy(\.isSane)
                && Set(slots.map(\.id)).count == slots.count
                && (selectedSlotId == nil || slots.contains { $0.id == selectedSlotId })
                && (note == nil || note!.isSane)
        }
    }

    /// 5 · A quote awaiting this device's approval or rejection.
    struct QuoteApproval: Codable, Hashable, Sendable {
        enum State: String, Codable, Sendable {
            case pending, approved, rejected, expired
        }

        var quoteId: String
        var title: PopopxBusinessLocalizedText
        var amountMinor: Int
        var currency: String
        var validUntilMs: Int64?
        var state: State
        var lines: [PopopxBusinessLocalizedText]

        private enum CodingKeys: String, CodingKey {
            case quoteId = "quote_id"
            case title, currency, state, lines
            case amountMinor = "amount_minor"
            case validUntilMs = "valid_until"
        }

        var isSane: Bool {
            PopopxBusinessCardWire.isOpaqueId(quoteId)
                && title.isSane && amountMinor >= 0 && amountMinor <= 100_000_000
                && currency.count == 3 && currency.uppercased() == currency
                && (validUntilMs == nil || validUntilMs! > 0)
                && lines.count <= PopopxBusinessLimits.maximumRows && lines.allSatisfy(\.isSane)
        }
    }

    /// 6 · An AI-agent service task, from queue to structured result.
    struct AiTaskProgress: Codable, Hashable, Sendable {
        enum State: String, Codable, Sendable {
            case queued, running, waitingApproval = "waiting_approval", done, failed
        }

        struct Step: Codable, Hashable, Sendable {
            enum State: String, Codable, Sendable {
                case pending, active, done, failed
            }

            var label: PopopxBusinessLocalizedText
            var state: State
        }

        var taskId: String
        var agent: PopopxBusinessLocalizedText
        var state: State
        var percent: Int?
        var steps: [Step]
        var result: PopopxBusinessLocalizedText?

        private enum CodingKeys: String, CodingKey {
            case agent, state, percent, steps, result
            case taskId = "task_id"
        }

        var isSane: Bool {
            PopopxBusinessCardWire.isOpaqueId(taskId)
                && agent.isSane
                && (percent == nil || (0...100).contains(percent!))
                && steps.count <= PopopxBusinessLimits.maximumSteps && steps.allSatisfy { $0.label.isSane }
                && (result == nil || result!.isSane)
        }
    }

    /// 7 · After-sales and refund progress.
    struct AfterSalesTicket: Codable, Hashable, Sendable {
        enum State: String, Codable, Sendable {
            case opened, processing, waitingMerchant = "waiting_merchant"
            case resolved, refundPending = "refund_pending", refunded, closed
        }

        struct TimelineEntry: Codable, Hashable, Sendable {
            var at: Int64
            var text: PopopxBusinessLocalizedText

            var isSane: Bool { at > 0 && text.isSane }
        }

        var ticketId: String
        var orderId: String?
        var state: State
        var refundAmountMinor: Int?
        var currency: String?
        var timeline: [TimelineEntry]

        private enum CodingKeys: String, CodingKey {
            case state, currency, timeline
            case ticketId = "ticket_id"
            case orderId = "order_id"
            case refundAmountMinor = "refund_amount_minor"
        }

        var isSane: Bool {
            PopopxBusinessCardWire.isOpaqueId(ticketId)
                && (orderId == nil || PopopxBusinessCardWire.isOpaqueId(orderId!))
                && (refundAmountMinor == nil || (0...100_000_000).contains(refundAmountMinor!))
                && (currency == nil || (currency!.count == 3 && currency!.uppercased() == currency!))
                && ((refundAmountMinor == nil) == (currency == nil))
                && timeline.count <= PopopxBusinessLimits.maximumTimelineEntries && timeline.allSatisfy(\.isSane)
        }
    }
}

// MARK: - Signature

/// Ed25519 identity for the signed identity card. CryptoKit supplies the primitive; this type owns the
/// two conventions (base64url on the wire, sorted-keys JSON as the canonical document).
enum PopopxBusinessSignature {
    /// 43 base64url characters decoding to exactly 32 bytes. This is the `fp` a join link carries.
    static func isFingerprint(_ value: String) -> Bool {
        decodeBase64URL(value)?.count == 32 && value.allSatisfy(isBase64URLCharacter)
    }

    /// The suite v1.2.0 fingerprint encoding: `sha256(public_key).hex()`, 64 characters, case-insensitive
    /// here because the parser normalizes before pinning.
    static func isHexFingerprint(_ value: String) -> Bool {
        guard value.count == 64 else { return false }
        return value.unicodeScalars.allSatisfy { scalar in
            switch scalar {
            case "0"..."9", "a"..."f", "A"..."F":
                return true
            default:
                return false
            }
        }
    }

    /// The bytes a signature covers: the card without `sig`, JSON-encoded with sorted keys. Deterministic
    /// across encoder instances, which is the whole point — the suite and this decoder must agree byte for byte.
    static func canonicalBytes(for card: PopopxBusinessCard) -> Data? {
        var unsigned = card
        unsigned.signature = nil
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return try? encoder.encode(unsigned)
    }

    /// Verifies a card's `sig` against the fingerprint pinned at join time. A missing signature, an invalid
    /// base64url blob or a non-64-byte signature all answer `false` — verification is never inferred.
    static func verify(card: PopopxBusinessCard, fingerprint: String) -> Bool {
        guard let signature = card.signature,
              let signatureBytes = decodeBase64URL(signature), signatureBytes.count == 64,
              let keyBytes = decodeBase64URL(fingerprint), keyBytes.count == 32,
              let message = canonicalBytes(for: card),
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: keyBytes)
        else { return false }
        return key.isValidSignature(signatureBytes, for: message)
    }

    /// base64url without padding, as every other link vocabulary in this app already writes it.
    static func decodeBase64URL(_ value: String) -> Data? {
        var padded = value.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while padded.count % 4 != 0 { padded.append("=") }
        return Data(base64Encoded: padded)
    }

    /// The short human form: two groups of four bytes, uppercase hex, colon-separated. A suite hex
    /// fingerprint is already the hash itself, so its first eight characters are the head.
    static func shortForm(fingerprint: String) -> String {
        if isHexFingerprint(fingerprint) {
            let head = fingerprint.prefix(8).uppercased()
            return "\(head.prefix(4)):\(head.dropFirst(4))"
        }
        guard let bytes = decodeBase64URL(fingerprint), bytes.count >= 8 else { return fingerprint }
        let head = bytes.prefix(8).map { String(format: "%02X", $0) }
        return "\(head[0..<4].joined()):\(head[4..<8].joined())"
    }

    private static func isBase64URLCharacter(_ character: Character) -> Bool {
        character.isLetter || character.isNumber || character == "-" || character == "_"
    }
}

// MARK: - Compliance gate

/// The fulfilment verdict the renderer must obey. Computed once per card, pinned by unit tests.
enum PopopxBusinessComplianceVerdict: Equatable, Sendable {
    /// Non-digital card with an absolute https link the user may open in a browser.
    case externalLinkAllowed(URL)
    /// No link to show: a digital card carried an external pay link (or a malformed one), or a non-digital
    /// card carried a link this device refuses (non-https scheme).
    case externalLinkBlocked
    /// Digital card that must be bought through native StoreKit 2 with this product id.
    case storeKitRequired(productId: String)
    /// Digital card with no App Store product: only an already-redeemed entitlement can satisfy it.
    case entitlementOnly
    /// Informational card with nothing to transact.
    case noActionNeeded
}

/// The hard gate between a card and any transaction surface.
enum PopopxBusinessCompliance {
    static func isDigital(_ fulfillment: PopopxBusinessFulfillment) -> Bool {
        fulfillment == .digitalEntitlement || fulfillment == .aiCompute
    }

    /// The one decision the renderer is allowed to consult. Digital fulfilments never yield an external
    /// URL — a valid https link is still refused, because App Store policy requires IAP or a redeemed
    /// entitlement for this content, and a client that renders the link becomes the payment path.
    static func verdict(for card: PopopxBusinessCard) -> PopopxBusinessComplianceVerdict {
        if isDigital(card.fulfillment) {
            if card.ctaURL != nil {
                return .externalLinkBlocked
            }
            if let sku = card.storeProductID {
                return .storeKitRequired(productId: sku)
            }
            return .entitlementOnly
        }
        if let raw = card.ctaURL {
            if let url = httpsURL(raw) { return .externalLinkAllowed(url) }
            return .externalLinkBlocked
        }
        return .noActionNeeded
    }

    /// Absolute https with a host, nothing else. `http`, custom schemes and scheme-less strings are refused:
    /// on iOS a scheme-less or custom-scheme target resolves as a file path (the regression the privacy-link
    /// round proved), and http is plaintext.
    static func httpsURL(_ raw: String) -> URL? {
        guard raw.count <= PopopxBusinessLimits.maximumLinkCharacters,
              let url = URL(string: raw),
              url.scheme?.lowercased() == "https",
              let host = url.host, !host.isEmpty
        else { return nil }
        return url
    }

    /// App Store product ids are dotted ASCII identifiers; anything else is refused before StoreKit sees it.
    static func isValidStoreProductId(_ value: String) -> Bool {
        !value.isEmpty && value.count <= 128 && value.unicodeScalars.allSatisfy { scalar in
            switch scalar {
            case "a"..."z", "A"..."Z", "0"..."9", ".", "_", "-":
                return true
            default:
                return false
            }
        }
    }
}

// MARK: - Order cache summary

/// One row of the "my orders and service progress" cache: everything the list needs, nothing that could
/// reconstruct the card. State is kept as its raw wire value; the page localizes it at display time, so a
/// cache written by an older build keeps rendering after the copy changes.
struct PopopxBusinessOrderRecord: Codable, Hashable, Identifiable, Sendable {
    var id: String
    var type: PopopxBusinessCardType
    var serviceId: String
    var title: String
    var stateRaw: String
    var updatedAtMs: Int64
}

extension PopopxBusinessCard {
    /// A cache row, or nil for the two card kinds that are not progress (identity and catalogue).
    func orderRecord(preferred: [String] = Locale.preferredLanguages) -> PopopxBusinessOrderRecord? {
        let title: String
        let stateRaw: String
        switch payload {
        case .merchantProfile, .catalogItem:
            return nil
        case .orderSummary(let value):
            title = value.orderId
            stateRaw = value.state.rawValue
        case .bookingSlot(let value):
            title = value.service.resolve(preferred: preferred)
            stateRaw = value.state.rawValue
        case .quoteApproval(let value):
            title = value.title.resolve(preferred: preferred)
            stateRaw = value.state.rawValue
        case .aiTaskProgress(let value):
            title = value.agent.resolve(preferred: preferred)
            stateRaw = value.state.rawValue
        case .afterSalesTicket(let value):
            title = value.ticketId
            stateRaw = value.state.rawValue
        }
        return PopopxBusinessOrderRecord(
            id: id,
            type: type,
            serviceId: merchant.serviceId,
            title: title,
            stateRaw: stateRaw,
            updatedAtMs: issuedAtMs
        )
    }
}
