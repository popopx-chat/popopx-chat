//  PopopxBotIssuerTrust.swift
//
//  The trusted-issuer list for `popopx-chat-BTCPay` purchase receipts, and the receipt-token shape it annotates.
//
//  Trust model, stated once because this is the only list in the module that names a key the device did not mint:
//  a receipt is verified against the key the token itself carries (`PopopxBotReceiptToken.isIssuerSignatureValid`),
//  and that gate does not consult this list. A receipt from a deployment this list has never heard of still verifies,
//  exactly as before — that is the backward-compatibility promise, not an accident. Membership here answers one
//  narrower question only: "is this key the official online signer?", which lets UI mark a receipt as officially
//  issued. It must never short-circuit the signature check; an unlisted key and a listed key take the same EC path.
//
//  The canonical bytes and the fingerprint formula are measured from the producer, `bot/src/commerce/receipt.ts`
//  in popopx-chat-BTCPay, and match the KMP twin `PopopxBotReceiptToken` in popopx-chat-android
//  (`chat.popopx.common.commerce.PopopxBotIssuerTrust`, commit cd5d4f9ac), so a receipt crosses all three sides.

import Foundation

/// Identity annotations for the structured-order receipt issuer.
enum PopopxBotIssuerTrust {
    /// The official BTCPay bot's ECDSA P-256 public key, x9.63 uncompressed point (0x04 ‖ X ‖ Y), unpadded base64url.
    static let officialIssuerPublicKeyBase64URL =
        "BHZHlz4U64c_7ob5GsSZEdVjD8PaJVsLh9KiJVm4VFZFHpbfH9UPNTGq-Zuw0H9V7wBd6zFhRvUEc4uK5nlLWJ4"

    /// SHA-256 over the x9.63 point, first 8 digest bytes as 16 lowercase hex — the bot's own
    /// `ReceiptSigner.publicKeyFingerprint`, and the same shape as `PopopxCommerceSignature.shortDigest`.
    static let officialIssuerFingerprint = "5bd044af12db9ce1"

    /// Append-only: a rotated-out key keeps recognising receipts it signed, so entries are never replaced.
    /// The current official key stays first.
    static let trustedIssuerPublicKeysBase64URL: [String] = [
        officialIssuerPublicKeyBase64URL,
    ]

    static func isTrustedIssuer(_ publicKeyBase64URL: String) -> Bool {
        trustedIssuerPublicKeysBase64URL.contains(publicKeyBase64URL)
    }

    /// Fingerprint of any key that decodes — official or not; nil when the material is not base64url.
    static func fingerprint(_ publicKeyBase64URL: String) -> String? {
        guard let point = Data(popopxBase64URL: publicKeyBase64URL) else { return nil }
        return PopopxCommerceSignature.shortDigest(point)
    }
}

/// One `popopx://btcpay?kind=receipt&…` token, fields in the order the bot signs them.
struct PopopxBotReceiptToken: Equatable {
    static let canonicalKind = "btcpay_receipt"

    let nonce: String
    let skuId: String
    let quantity: Int
    let txId: String
    let issuedAtMs: Int64
    let issuerPublicKeyBase64URL: String
    let signatureBase64URL: String

    /// `popopx|btcpay_receipt|<nonce>|<sku>|<quantity>|<txId>|<issuedAtMs>`, UTF-8 — the bot's `canonicalReceiptBytes`.
    var canonicalBytes: Data {
        PopopxCommerceSignature.canonical(
            kind: Self.canonicalKind,
            parts: [nonce, skuId, String(quantity), txId, String(issuedAtMs)]
        )
    }

    /// ECDSA P-256 / SHA-256 (DER, unpadded base64url) against the carried key. Independent of the trusted list.
    var isIssuerSignatureValid: Bool {
        PopopxCommerceSignature.verify(
            signatureBase64URL: signatureBase64URL,
            for: canonicalBytes,
            publicKeyBase64URL: issuerPublicKeyBase64URL
        )
    }

    /// Annotation only: whether the carried key is the official signer. Never a substitute for the check above.
    var isTrustedIssuer: Bool {
        PopopxBotIssuerTrust.isTrustedIssuer(issuerPublicKeyBase64URL)
    }

    var issuerFingerprint: String? {
        PopopxBotIssuerTrust.fingerprint(issuerPublicKeyBase64URL)
    }
}

// MARK: - POPOPX Channels v2 contract (popopx-chat-BTCPay PR #4, Android `PopopxBotChannelReceipt.kt`)

/// The commerce wire's token and digit helpers, measured from `PopopxCommercePayloads.kt`.
enum PopopxCommerceWire {
    /// Whitespace-separated tokens, in text order.
    static func tokens(_ text: String) -> [String] {
        var out: [String] = []
        var current = ""
        for character in text {
            if character.isWhitespace {
                if !current.isEmpty { out.append(current); current = "" }
            } else {
                current.append(character)
            }
        }
        if !current.isEmpty { out.append(current) }
        return out
    }

    /// Field map of one `scheme://host?...` token: authority must equal `host`, query stops at the
    /// first `#`, pairs split on `&`, first occurrence of a key wins, no percent-decoding.
    static func tokenFields(_ token: String, scheme: String, host: String) -> [String: String]? {
        let prefix = "\(scheme)://"
        guard token.hasPrefix(prefix) else { return nil }
        let afterAuthority = token.dropFirst(prefix.count)
        var authority = ""
        for character in afterAuthority {
            if character == ":" || character == "/" || character == "?" || character == "#" { break }
            authority.append(character)
        }
        guard authority == host else { return nil }
        guard let queryStart = afterAuthority.firstIndex(of: "?") else { return nil }
        var query = String(afterAuthority[afterAuthority.index(after: queryStart)...])
        if let fragment = query.firstIndex(of: "#") {
            query = String(query[..<fragment])
        }
        var fields: [String: String] = [:]
        for pair in query.split(separator: "&", omittingEmptySubsequences: false) {
            if pair.isEmpty { continue }
            guard let separator = pair.firstIndex(of: "=") else { continue }
            let key = String(pair[..<separator])
            if fields[key] == nil {
                fields[key] = String(pair[pair.index(after: separator)...])
            }
        }
        return fields
    }

    /// Nonempty all-ASCII-digit text within `maximumDigits`, parsed as Int64.
    static func digits(_ raw: String, maximumDigits: Int) -> Int64? {
        if raw.isEmpty { return nil }
        for scalar in raw.unicodeScalars {
            if scalar.value < 48 || scalar.value > 57 { return nil }
        }
        if raw.unicodeScalars.count > maximumDigits { return nil }
        return Int64(raw)
    }

    /// Kotlin's `commerceLength()`: code points, i.e. Unicode scalars.
    static func scalarLength(_ text: String) -> Int {
        text.unicodeScalars.count
    }

    /// `PopopxBotOrderToken.isValidNonce`: lowercase hex, 16..40 characters.
    static func isValidNonce(_ nonce: String) -> Bool {
        let scalars = Array(nonce.unicodeScalars)
        guard scalars.count >= 16 && scalars.count <= 40 else { return false }
        return scalars.allSatisfy { scalar in
            (scalar.value >= 48 && scalar.value <= 57) || (scalar.value >= 97 && scalar.value <= 102)
        }
    }
}

/// The four POPOPX Channels SKUs a v2 receipt may name. Deliberately separate from the badge/credit
/// catalog: the v1 lane must never name a channel SKU.
enum PopopxChannelSku: String, Equatable, CaseIterable, Sendable {
    case subMonthly = "com.popopx.channel.sub.monthly"
    case subQuarterly = "com.popopx.channel.sub.quarterly"
    case subAnnual = "com.popopx.channel.sub.annual"
    case tip = "com.popopx.channel.tip"

    var productId: String { rawValue }

    /// Calendar days one unit adds; nil for the custom-amount tip, which grants no term.
    var days: Int? {
        switch self {
        case .subMonthly: return 30
        case .subQuarterly: return 90
        case .subAnnual: return 365
        case .tip: return nil
        }
    }

    /// The bot's published fallback price text; nil means the bot quotes on order (the tip).
    var fallbackPriceText: String? {
        switch self {
        case .subMonthly: return "$9.99"
        case .subQuarterly: return "$24.99"
        case .subAnnual: return "$79.99"
        case .tip: return nil
        }
    }

    var isTip: Bool { days == nil }

    static func fromProductId(_ productId: String) -> PopopxChannelSku? {
        PopopxChannelSku(rawValue: productId)
    }

    /// The bot's signed expiry: issue time + days × quantity × one day (quantity scales the term).
    static func subscriptionExpiryMs(days: Int, quantity: Int, issuedAtMs: Int64) -> Int64 {
        issuedAtMs + Int64(days) * Int64(quantity) * 86_400_000
    }
}

/// The validators `channel.ts` and `amounts.ts` publish for the channel-order fields.
enum PopopxChannelOrderFields {
    static let maximumTargetIDCharacters = 64
    static let maximumUSDDecimals = 8

    static func isValidChannelId(_ id: String) -> Bool { isValidTargetID(id) }
    static func isValidVideoId(_ id: String) -> Bool { isValidTargetID(id) }

    private static func isValidTargetID(_ id: String) -> Bool {
        let scalars = Array(id.unicodeScalars)
        guard scalars.count >= 1 && scalars.count <= maximumTargetIDCharacters else { return false }
        return scalars.allSatisfy { scalar in
            let value = scalar.value
            let isUpper = value >= 65 && value <= 90
            let isLower = value >= 97 && value <= 122
            let isDigit = value >= 48 && value <= 57
            return isUpper || isLower || isDigit || value == 45 || value == 95
        }
    }

    /// `amounts.ts` `validateDecimalAmount`: `^\d+(\.\d+)?$`, ≤8 fractional digits, at least one
    /// non-zero digit.
    static func isValidUsdAmount(_ raw: String) -> Bool {
        if raw.isEmpty { return false }
        let scalars = Array(raw.unicodeScalars)
        guard let dot = scalars.firstIndex(of: ".") else {
            guard scalars.allSatisfy({ $0.value >= 48 && $0.value <= 57 }) else { return false }
            return scalars.contains { $0.value >= 49 && $0.value <= 57 }
        }
        let whole = scalars[..<dot]
        let fraction = scalars[(dot + 1)...]
        if whole.isEmpty || !whole.allSatisfy({ $0.value >= 48 && $0.value <= 57 }) { return false }
        if fraction.isEmpty || fraction.count > maximumUSDDecimals
            || !fraction.allSatisfy({ $0.value >= 48 && $0.value <= 57 }) { return false }
        return (whole + fraction).contains { $0.value >= 49 && $0.value <= 57 }
    }
}

/// The channel-target fields a POPOPX Channels order token adds to the v1 `kind=order` shape.
struct PopopxChannelOrderTarget: Equatable, Sendable {
    let channelId: String
    let videoId: String?
    let amountUsd: String?

    init(channelId: String, videoId: String? = nil, amountUsd: String? = nil) {
        self.channelId = channelId
        self.videoId = videoId
        self.amountUsd = amountUsd
    }

    var isValid: Bool {
        PopopxChannelOrderFields.isValidChannelId(channelId)
            && (videoId == nil || PopopxChannelOrderFields.isValidVideoId(videoId ?? ""))
            && (amountUsd == nil || PopopxChannelOrderFields.isValidUsdAmount(amountUsd ?? ""))
    }

    /// The query fragment an order token appends after its `t` field; nil when any field is unusable.
    func queryFragment() -> String? {
        guard isValid else { return nil }
        var out = "&channel_id=\(channelId)"
        if let videoId { out += "&video_id=\(videoId)" }
        if let amountUsd { out += "&amount_usd=\(amountUsd)" }
        return out
    }

    /// Reads the three fields out of an order token's field map; nil when absent or invalid.
    static func fromFields(_ fields: [String: String]) -> PopopxChannelOrderTarget? {
        guard let channelId = fields["channel_id"] else { return nil }
        let target = PopopxChannelOrderTarget(
            channelId: channelId, videoId: fields["video_id"], amountUsd: fields["amount_usd"]
        )
        return target.isValid ? target : nil
    }
}

/// The v1 order request (`kind=order`) — the shape the channel orders extend with a target fragment.
struct PopopxBotOrderToken: Equatable, Sendable {
    static let scheme = "popopx"
    static let host = "btcpay"
    static let kind = "order"
    static let version = "1"
    static let maximumOrderQuantity = 9

    /// Active badge/credit ids plus the channel SKUs, mirroring `PopopxBotSku.fromProductId` + channels.
    static let knownProductIds: Set<String> = [
        "com.popopx.badge.node.monthly",
        "com.popopx.badge.node.quarterly",
        "com.popopx.badge.node.annual",
        "com.popopx.credits.100",
        "com.popopx.credits.500",
        "com.popopx.credits.2000",
        PopopxChannelSku.subMonthly.productId,
        PopopxChannelSku.subQuarterly.productId,
        PopopxChannelSku.subAnnual.productId,
        PopopxChannelSku.tip.productId,
    ]

    let nonce: String
    let skuId: String
    let quantity: Int
    let createdAtMs: Int64

    func wireString() -> String {
        "\(Self.scheme)://\(Self.host)?kind=\(Self.kind)&v=\(Self.version)&sku=\(skuId)&q=\(quantity)&n=\(nonce)&t=\(createdAtMs)"
    }

    /// The short code the order card prints: the nonce's leading 8 hex digits, uppercased.
    var shortReference: String {
        String(nonce.prefix(8)).uppercased()
    }

    /// The order token with the channel-target fragment appended (after `t`).
    func channelWireString(target: PopopxChannelOrderTarget) -> String? {
        guard let fragment = target.queryFragment() else { return nil }
        return wireString() + fragment
    }

    /// 16 random bytes printed as 32 lowercase hex characters.
    static func mintNonce() -> String {
        var generator = SystemRandomNumberGenerator()
        var nonce = ""
        nonce.reserveCapacity(32)
        for _ in 0..<16 {
            nonce += String(format: "%02x", UInt8.random(in: 0...255, using: &generator))
        }
        return nonce
    }

    static func isValidNonce(_ nonce: String) -> Bool {
        PopopxCommerceWire.isValidNonce(nonce)
    }

    static func make(
        skuId: String, quantity: Int, createdAtMs: Int64, nonce: String = mintNonce()
    ) -> PopopxBotOrderToken? {
        guard quantity >= 1 && quantity <= maximumOrderQuantity else { return nil }
        guard isValidNonce(nonce) else { return nil }
        return PopopxBotOrderToken(nonce: nonce, skuId: skuId, quantity: quantity, createdAtMs: createdAtMs)
    }

    static func parse(_ text: String) -> PopopxBotOrderToken? {
        let tokens = PopopxCommerceWire.tokens(text)
        for token in tokens.reversed() {
            if let order = parseToken(token) { return order }
        }
        return nil
    }

    static func parseToken(_ token: String) -> PopopxBotOrderToken? {
        guard let fields = PopopxCommerceWire.tokenFields(token, scheme: scheme, host: host) else { return nil }
        return order(fromFields: fields)
    }

    /// Parse an order token that also carries `channel_id` / optional `video_id` / `amount_usd`.
    static func parseChannelToken(_ token: String) -> (order: PopopxBotOrderToken, target: PopopxChannelOrderTarget)? {
        guard let fields = PopopxCommerceWire.tokenFields(token, scheme: scheme, host: host),
              let order = order(fromFields: fields),
              let target = PopopxChannelOrderTarget.fromFields(fields) else { return nil }
        return (order, target)
    }

    private static func order(fromFields fields: [String: String]) -> PopopxBotOrderToken? {
        guard fields["kind"] == kind, fields["v"] == version else { return nil }
        guard let nonce = fields["n"], isValidNonce(nonce) else { return nil }
        guard let skuId = fields["sku"], knownProductIds.contains(skuId) else { return nil }
        guard let rawQuantity = PopopxCommerceWire.digits(fields["q"] ?? "", maximumDigits: 1),
              rawQuantity >= 1, rawQuantity <= Int64(maximumOrderQuantity) else { return nil }
        guard let createdAtMs = PopopxCommerceWire.digits(fields["t"] ?? "", maximumDigits: 15) else { return nil }
        return PopopxBotOrderToken(
            nonce: nonce, skuId: skuId, quantity: Int(rawQuantity), createdAtMs: createdAtMs
        )
    }
}

/// The bot's signed v2 channel receipt (`kind=receipt&v=2`), the artifact the Mac Node verifies
/// before issuing channel keys. ECDSA P-256 / SHA-256, DER, unpadded base64url; `e` is the x9.63
/// uncompressed point — the same key shape v1 uses, never Ed25519.
struct PopopxBotChannelReceiptToken: Equatable, Sendable {
    static let scheme = PopopxBotOrderToken.scheme
    static let host = PopopxBotOrderToken.host
    static let kind = "receipt"
    static let version = "2"
    static let canonicalKind = "btcpay_channel_receipt"
    static let maximumTxIDCharacters = 80
    static let maximumPublicKeyCharacters = 120
    static let maximumSignatureCharacters = 180
    static let maximumTimeDigits = 15

    let nonce: String
    let sku: PopopxChannelSku
    let quantity: Int
    let txId: String
    let issuedAtMs: Int64
    let channelId: String
    /// The tipped video; nil for subscriptions and channel-level tips (wire omits `vid`, canonical "").
    let videoId: String?
    /// Membership expiry, or 0 for a tip.
    let expiresAtMs: Int64
    let issuerPublicKeyBase64URL: String
    let signature: String

    /// `popopx|btcpay_channel_receipt|<nonce>|<sku>|<quantity>|<txId>|<issuedAtMs>|<channelId>|<videoId or empty>|<expiresAtMs>`
    var canonicalBytes: Data {
        PopopxCommerceSignature.canonical(
            kind: Self.canonicalKind,
            parts: [
                nonce, sku.productId, String(quantity), txId, String(issuedAtMs),
                channelId, videoId ?? "", String(expiresAtMs),
            ]
        )
    }

    var isIssuerSignatureValid: Bool {
        PopopxCommerceSignature.verify(
            signatureBase64URL: signature,
            for: canonicalBytes,
            publicKeyBase64URL: issuerPublicKeyBase64URL
        )
    }

    var isTrustedIssuer: Bool {
        PopopxBotIssuerTrust.isTrustedIssuer(issuerPublicKeyBase64URL)
    }

    var issuerFingerprint: String? {
        PopopxBotIssuerTrust.fingerprint(issuerPublicKeyBase64URL)
    }

    func wireString() -> String {
        var out = "\(Self.scheme)://\(Self.host)?kind=\(Self.kind)&v=\(Self.version)&n=\(nonce)&sku=\(sku.productId)&q=\(quantity)&tx=\(txId)&t=\(issuedAtMs)&ch=\(channelId)"
        if let videoId { out += "&vid=\(videoId)" }
        out += "&x=\(expiresAtMs)&e=\(issuerPublicKeyBase64URL)&s=\(signature)"
        return out
    }

    static func parse(_ text: String) -> PopopxBotChannelReceiptToken? {
        let tokens = PopopxCommerceWire.tokens(text)
        for token in tokens.reversed() {
            if let receipt = parseToken(token) { return receipt }
        }
        return nil
    }

    static func parseToken(_ token: String) -> PopopxBotChannelReceiptToken? {
        guard let fields = PopopxCommerceWire.tokenFields(token, scheme: scheme, host: host) else { return nil }
        guard fields["kind"] == kind, fields["v"] == version else { return nil }
        guard let nonce = fields["n"], PopopxBotOrderToken.isValidNonce(nonce) else { return nil }
        guard let sku = fields["sku"].flatMap(PopopxChannelSku.fromProductId) else { return nil }
        guard let rawQuantity = PopopxCommerceWire.digits(fields["q"] ?? "", maximumDigits: 1),
              rawQuantity >= 1, rawQuantity <= Int64(PopopxBotOrderToken.maximumOrderQuantity) else { return nil }
        guard let txId = fields["tx"], !txId.isEmpty, txId.count <= maximumTxIDCharacters else { return nil }
        let txDisallowed = txId.unicodeScalars.contains { scalar in
            let value = scalar.value
            let isUpper = value >= 65 && value <= 90
            let isLower = value >= 97 && value <= 122
            let isDigit = value >= 48 && value <= 57
            return !(isUpper || isLower || isDigit || value == 45 || value == 95)
        }
        if txDisallowed { return nil }
        guard let issuedAtMs = PopopxCommerceWire.digits(fields["t"] ?? "", maximumDigits: maximumTimeDigits) else {
            return nil
        }
        guard let channelId = fields["ch"], PopopxChannelOrderFields.isValidChannelId(channelId) else { return nil }
        let videoId = fields["vid"]
        if let videoId, !PopopxChannelOrderFields.isValidVideoId(videoId) { return nil }
        guard let expiresAtMs = PopopxCommerceWire.digits(fields["x"] ?? "", maximumDigits: maximumTimeDigits) else {
            return nil
        }
        if expiresAtMs != 0 && expiresAtMs <= issuedAtMs { return nil }
        if sku.isTip {
            if rawQuantity != 1 || expiresAtMs != 0 { return nil }
        } else if expiresAtMs == 0 {
            return nil
        }
        guard let publicKey = fields["e"], !publicKey.isEmpty,
              PopopxCommerceWire.scalarLength(publicKey) <= maximumPublicKeyCharacters else { return nil }
        guard let signature = fields["s"], !signature.isEmpty,
              PopopxCommerceWire.scalarLength(signature) <= maximumSignatureCharacters else { return nil }
        return PopopxBotChannelReceiptToken(
            nonce: nonce, sku: sku, quantity: Int(rawQuantity), txId: txId, issuedAtMs: issuedAtMs,
            channelId: channelId, videoId: videoId, expiresAtMs: expiresAtMs,
            issuerPublicKeyBase64URL: publicKey, signature: signature
        )
    }
}
