//
//  PopopxBusinessSuiteWire.swift
//  POPOPX (iOS)
//
//  The service-suite half of `popopx.business.card.v1`: the signed JSON cards the v1.2.0 gateway
//  returns (and pushes) carry a typed `merchant` block, free-shaped `fields`, an action list and an
//  Ed25519 `signature` over the canonical JSON without that signature. This decoder is the strict
//  client gate — shape, then compliance, then authentication — mirroring the Android common decoder
//  byte for byte, with one addition: the `video_content` card type of the Channels feed.
//
//  Shape refusals never depend on crypto; a genuinely signed card with an unknown type or an external
//  payment key is refused before any key is touched. Only a card that passes all three gates is handed
//  to a renderer. The refusal code strings are part of the contract (`card_signature_invalid`,
//  `compliance_external_payment`, …).
//

import CoreFoundation
import CryptoKit
import Foundation

// MARK: - Limits

enum PopopxSuiteLimits {
    static let maximumCardCharacters = 32_768
    static let maximumActionsPerCard = 8
    static let maximumActionIdCharacters = 64
    static let maximumActionLabelCharacters = 80
    static let maximumEndpointCharacters = 512
    static let maximumDisplayNameCharacters = 160
    static let maximumSignatureCharacters = 128
    static let maximumResponseCharacters = 262_144
    static let maximumMineItems = 40
    static let maximumVideoTitleCharacters = 200
    static let maximumVideoDescriptionCharacters = 4_000
    static let maximumCoverURLCharacters = 500
    static let actionEndpointPrefix = "/api/v1/business/"
    static let externalPaymentKeys: Set<String> = [
        "payment_url", "checkout_url", "buy_url", "external_payment_url", "stripe_url",
    ]
}

// MARK: - Dynamic JSON value

enum PopopxSuiteJSONValue: Hashable, Sendable, Decodable {
    case null
    case bool(Bool)
    case int(Int64)
    case double(Double)
    case string(String)
    case array([PopopxSuiteJSONValue])
    case object([String: PopopxSuiteJSONValue])

    init(from decoder: any Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
            return
        }
        if let value = try? container.decode(Bool.self) {
            self = .bool(value)
            return
        }
        if let value = try? container.decode(Int64.self) {
            self = .int(value)
            return
        }
        if let value = try? container.decode(Double.self) {
            self = .double(value)
            return
        }
        if let value = try? container.decode(String.self) {
            self = .string(value)
            return
        }
        if let value = try? container.decode([PopopxSuiteJSONValue].self) {
            self = .array(value)
            return
        }
        if let value = try? container.decode([String: PopopxSuiteJSONValue].self) {
            self = .object(value)
            return
        }
        throw DecodingError.dataCorruptedError(in: container, debugDescription: "unsupported JSON value")
    }

    var stringValue: String? {
        if case let .string(value) = self { return value }
        return nil
    }

    var intValue: Int64? {
        if case let .int(value) = self { return value }
        return nil
    }

    var doubleValue: Double? {
        switch self {
        case let .int(value): return Double(value)
        case let .double(value): return value
        default: return nil
        }
    }

    var boolValue: Bool? {
        if case let .bool(value) = self { return value }
        return nil
    }

    var arrayValue: [PopopxSuiteJSONValue]? {
        if case let .array(value) = self { return value }
        return nil
    }

    var objectValue: [String: PopopxSuiteJSONValue]? {
        if case let .object(value) = self { return value }
        return nil
    }

    /// Plain Foundation tree for `JSONSerialization` output (perform bodies, canonical bytes).
    var foundationObject: Any {
        switch self {
        case .null: return NSNull()
        case let .bool(value): return value
        case let .int(value): return NSNumber(value: value)
        case let .double(value): return NSNumber(value: value)
        case let .string(value): return value
        case let .array(value): return value.map(\.foundationObject)
        case let .object(value): return value.mapValues(\.foundationObject)
        }
    }

    static func from(foundation: Any) -> PopopxSuiteJSONValue {
        if foundation is NSNull { return .null }
        if let value = foundation as? String { return .string(value) }
        if let value = foundation as? NSNumber {
            if CFGetTypeID(value) == CFBooleanGetTypeID() {
                return .bool(value.boolValue)
            }
            let double = value.doubleValue
            if double.rounded() == double, value.int64Value == Int64(double) {
                return .int(value.int64Value)
            }
            return .double(double)
        }
        if let value = foundation as? [Any] {
            return .array(value.map(from(foundation:)))
        }
        if let value = foundation as? [String: Any] {
            return .object(value.mapValues(from(foundation:)))
        }
        return .null
    }
}

// MARK: - Card model

struct PopopxSuiteBusinessMerchant: Hashable, Sendable {
    let serviceId: String
    let displayName: String
    let fingerprint: String
}

struct PopopxSuiteBusinessAction: Hashable, Sendable, Identifiable {
    let actionId: String
    let label: String
    let endpoint: String
    let requiresConfirmation: Bool

    var id: String { actionId }
}

enum PopopxSuiteCardType: String, CaseIterable, Sendable {
    case merchantProfile = "merchant_profile"
    case catalogItem = "catalog_item"
    case orderSummary = "order_summary"
    case bookingSlot = "booking_slot"
    case quoteApproval = "quote_approval"
    case aiTaskProgress = "ai_task_progress"
    case afterSalesTicket = "after_sales_ticket"
    case videoContent = "video_content"
}

struct PopopxSuiteCardRefusal: Error, Equatable, Sendable {
    let code: String
}

struct PopopxSuiteBusinessCard: Hashable, Sendable {
    let cardId: String
    let cardType: PopopxSuiteCardType
    let merchant: PopopxSuiteBusinessMerchant
    let fields: [String: PopopxSuiteJSONValue]
    let actions: [PopopxSuiteBusinessAction]
    let issuedAtMs: Int64
    let signature: String
    let signedBytes: Data

    // MARK: Field accessors

    func text(_ name: String) -> String? {
        fields[name]?.stringValue
    }

    func int(_ name: String) -> Int64? {
        fields[name]?.intValue
    }

    func double(_ name: String) -> Double? {
        fields[name]?.doubleValue
    }

    func bool(_ name: String) -> Bool? {
        fields[name]?.boolValue
    }

    func object(_ name: String) -> [String: PopopxSuiteJSONValue]? {
        fields[name]?.objectValue
    }

    func array(_ name: String) -> [PopopxSuiteJSONValue]? {
        fields[name]?.arrayValue
    }

    func has(_ name: String) -> Bool {
        fields[name] != nil
    }

    /// The fields the merchant profile block carries (description, industry, certification…).
    var descriptionText: String? { text("description") }
    var industry: String? { text("industry") }
    var certificationStatus: String? { text("certification_status") }
    var availability: String? { text("availability") }
    var welcomeMessage: String? { text("welcome_message") }
    var routingMode: String? { text("routing_mode") }

    // MARK: Authentication

    /// Verifies the Ed25519 signature against the key pinned at connect time and the link fingerprint
    /// (`sha256(public_key).hex()`). Pure crypto on already-parsed fields — safe to call on a card
    /// pulled from a chat message before the renderer decides whether to draw a verified badge.
    func verify(publicKeyBase64URL: String, expectedFingerprint: String) -> Bool {
        let pinned = expectedFingerprint.lowercased()
        guard PopopxBusinessSignature.isHexFingerprint(pinned) else { return false }
        guard let keyData = PopopxBusinessSignature.decodeBase64URL(publicKeyBase64URL),
              keyData.count == 32
        else { return false }
        let published = SHA256.hash(data: keyData).map { String(format: "%02x", $0) }.joined()
        guard published == pinned, merchant.fingerprint.lowercased() == pinned else { return false }
        guard signature.count <= PopopxSuiteLimits.maximumSignatureCharacters,
              let signatureData = PopopxBusinessSignature.decodeBase64URL(signature),
              signatureData.count == 64,
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: keyData)
        else { return false }
        return key.isValidSignature(signatureData, for: signedBytes)
    }

    // MARK: Decode

    /// Shape + compliance only. Used for a raw chat frame, whose verification waits for the session's
    /// pinned key; gateway responses go through `decode` and never render on a shape-only pass.
    static func parseUnverified(jsonData: Data) -> Result<PopopxSuiteBusinessCard, PopopxSuiteCardRefusal> {
        guard let text = String(data: jsonData, encoding: .utf8),
              !text.isEmpty, text.count <= PopopxSuiteLimits.maximumCardCharacters
        else { return .failure(PopopxSuiteCardRefusal(code: "card_unparseable")) }
        guard let root = try? JSONDecoder().decode(PopopxSuiteJSONValue.self, from: jsonData),
              case let .object(object) = root
        else { return .failure(PopopxSuiteCardRefusal(code: "card_unparseable")) }

        guard object["schema"]?.stringValue == PopopxBusinessSchema.identifier else {
            return .failure(PopopxSuiteCardRefusal(code: "card_schema_mismatch"))
        }
        guard let cardTypeRaw = object["card_type"]?.stringValue,
              let cardType = PopopxSuiteCardType(rawValue: cardTypeRaw)
        else { return .failure(PopopxSuiteCardRefusal(code: "card_type_unknown")) }

        guard let cardId = object["card_id"]?.stringValue,
              !cardId.isEmpty, cardId.count <= PopopxBusinessLimits.maximumCardIdCharacters
        else { return .failure(PopopxSuiteCardRefusal(code: "card_id_invalid")) }
        guard let issuedAtMs = object["issued_at_ms"]?.intValue else {
            return .failure(PopopxSuiteCardRefusal(code: "card_issued_at_invalid"))
        }
        guard let merchantObject = object["merchant"]?.objectValue,
              let serviceId = merchantObject["service_id"]?.stringValue, !serviceId.isEmpty,
              let displayName = merchantObject["display_name"]?.stringValue, !displayName.isEmpty,
              displayName.count <= PopopxSuiteLimits.maximumDisplayNameCharacters
        else { return .failure(PopopxSuiteCardRefusal(code: "card_merchant_invalid")) }
        let merchant = PopopxSuiteBusinessMerchant(
            serviceId: serviceId,
            displayName: displayName,
            fingerprint: merchantObject["fingerprint"]?.stringValue ?? ""
        )

        guard let fields = object["fields"]?.objectValue else {
            return .failure(PopopxSuiteCardRefusal(code: "card_fields_invalid"))
        }

        var actions: [PopopxSuiteBusinessAction] = []
        if let rawActions = object["actions"] {
            guard case let .array(list) = rawActions else {
                return .failure(PopopxSuiteCardRefusal(code: "card_action_invalid"))
            }
            guard list.count <= PopopxSuiteLimits.maximumActionsPerCard else {
                return .failure(PopopxSuiteCardRefusal(code: "card_action_invalid"))
            }
            for raw in list {
                guard let action = parseAction(raw),
                      !actions.contains(where: { $0.actionId == action.actionId })
                else { return .failure(PopopxSuiteCardRefusal(code: "card_action_invalid")) }
                actions.append(action)
            }
        }

        // Compliance gate before authentication: a card can never smuggle an external payment page,
        // whether it names a checkout URL in its fields or leaves the gateway namespace in an action.
        if cardType == .videoContent, hasExternalPaymentKey(fields) {
            return .failure(PopopxSuiteCardRefusal(code: "compliance_external_payment"))
        }
        if cardType == .catalogItem {
            let fulfillment = fields["fulfillment_type"]?.stringValue ?? ""
            if (fulfillment == "digital_entitlement" || fulfillment == "ai_compute"),
               hasExternalPaymentKey(fields) {
                return .failure(PopopxSuiteCardRefusal(code: "compliance_external_payment"))
            }
        }

        guard let canonical = canonicalBytes(for: object) else {
            return .failure(PopopxSuiteCardRefusal(code: "card_unparseable"))
        }
        let signature = object["signature"]?.stringValue ?? ""
        return .success(PopopxSuiteBusinessCard(
            cardId: cardId,
            cardType: cardType,
            merchant: merchant,
            fields: fields,
            actions: actions,
            issuedAtMs: issuedAtMs,
            signature: signature,
            signedBytes: canonical
        ))
    }

    /// The full gateway gate: shape + compliance, then key/fingerprint agreement and signature.
    static func decode(
        jsonData: Data,
        publicKeyBase64URL: String,
        expectedFingerprint: String
    ) -> Result<PopopxSuiteBusinessCard, PopopxSuiteCardRefusal> {
        let parsed: PopopxSuiteBusinessCard
        switch parseUnverified(jsonData: jsonData) {
        case let .success(card): parsed = card
        case let .failure(refusal): return .failure(refusal)
        }
        guard let keyData = PopopxBusinessSignature.decodeBase64URL(publicKeyBase64URL),
              keyData.count == 32
        else { return .failure(PopopxSuiteCardRefusal(code: "card_public_key_invalid")) }
        let pinned = expectedFingerprint.lowercased()
        guard PopopxBusinessSignature.isHexFingerprint(pinned) else {
            return .failure(PopopxSuiteCardRefusal(code: "card_fingerprint_mismatch"))
        }
        let published = SHA256.hash(data: keyData).map { String(format: "%02x", $0) }.joined()
        guard published == pinned, parsed.merchant.fingerprint.lowercased() == pinned else {
            return .failure(PopopxSuiteCardRefusal(code: "card_fingerprint_mismatch"))
        }
        guard parsed.signature.count <= PopopxSuiteLimits.maximumSignatureCharacters,
              let signatureData = PopopxBusinessSignature.decodeBase64URL(parsed.signature),
              signatureData.count == 64,
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: keyData),
              key.isValidSignature(signatureData, for: parsed.signedBytes)
        else { return .failure(PopopxSuiteCardRefusal(code: "card_signature_invalid")) }
        return .success(parsed)
    }

    static func decode(
        jsonText: String,
        publicKeyBase64URL: String,
        expectedFingerprint: String
    ) -> Result<PopopxSuiteBusinessCard, PopopxSuiteCardRefusal> {
        decode(jsonData: Data(jsonText.utf8), publicKeyBase64URL: publicKeyBase64URL, expectedFingerprint: expectedFingerprint)
    }

    private static func parseAction(_ raw: PopopxSuiteJSONValue) -> PopopxSuiteBusinessAction? {
        guard case let .object(object) = raw,
              let actionId = object["action_id"]?.stringValue,
              let label = object["label"]?.stringValue,
              let endpoint = object["endpoint"]?.stringValue
        else { return nil }
        guard !actionId.isEmpty, actionId.count <= PopopxSuiteLimits.maximumActionIdCharacters else { return nil }
        guard !label.isEmpty, label.count <= PopopxSuiteLimits.maximumActionLabelCharacters else { return nil }
        guard endpointAllowed(endpoint) else { return nil }
        let requiresConfirmation = object["requires_confirmation"]?.boolValue ?? false
        return PopopxSuiteBusinessAction(
            actionId: actionId,
            label: label,
            endpoint: endpoint,
            requiresConfirmation: requiresConfirmation
        )
    }

    static func endpointAllowed(_ endpoint: String) -> Bool {
        guard !endpoint.isEmpty, endpoint.count <= PopopxSuiteLimits.maximumEndpointCharacters else { return false }
        guard endpoint.hasPrefix(PopopxSuiteLimits.actionEndpointPrefix) else { return false }
        if endpoint.contains("://") || endpoint.contains("..") || endpoint.contains("\\") { return false }
        return endpoint.unicodeScalars.allSatisfy { (0x21...0x7E).contains($0.value) }
    }

    static func hasExternalPaymentKey(_ value: PopopxSuiteJSONValue) -> Bool {
        switch value {
        case let .object(dictionary):
            return dictionary.contains { name, child in
                PopopxSuiteLimits.externalPaymentKeys.contains(name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
                    || hasExternalPaymentKey(child)
            }
        case let .array(items):
            return items.contains(where: hasExternalPaymentKey)
        default:
            return false
        }
    }

    static func hasExternalPaymentKey(_ fields: [String: PopopxSuiteJSONValue]) -> Bool {
        hasExternalPaymentKey(.object(fields))
    }

    /// Canonical bytes the suite signs: sorted keys, compact separators, raw UTF-8, unescaped slashes,
    /// signature removed.
    static func canonicalBytes(for object: [String: PopopxSuiteJSONValue]) -> Data? {
        var unsigned = object
        unsigned.removeValue(forKey: "signature")
        let tree = PopopxSuiteJSONValue.object(unsigned).foundationObject
        guard JSONSerialization.isValidJSONObject(tree) else { return nil }
        return try? JSONSerialization.data(withJSONObject: tree, options: [.sortedKeys, .withoutEscapingSlashes])
    }
}

// MARK: - Raw chat frames

enum PopopxSuiteBusinessCardWire {
    /// A suite card pushed as a chat message is one compact JSON object carrying the schema tag.
    /// Shape + compliance run here; signature verification is deferred to the session's pinned key.
    static func parseVisibleCard(in text: String) -> PopopxSuiteBusinessCard? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count <= PopopxSuiteLimits.maximumCardCharacters,
              trimmed.hasPrefix("{"), trimmed.hasSuffix("}"),
              trimmed.contains("\"\(PopopxBusinessSchema.identifier)\"")
        else { return nil }
        guard case let .success(card) = PopopxSuiteBusinessCard.parseUnverified(jsonData: Data(trimmed.utf8)) else {
            return nil
        }
        return card
    }

    static func isControlText(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("{"), trimmed.contains("\"\(PopopxBusinessSchema.identifier)\"") else { return false }
        return parseVisibleCard(in: trimmed) == nil
    }
}
