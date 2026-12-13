//
//  PopopxServiceLink.swift
//  POPOPX (iOS)
//
//  The service-suite join link: `popopx://service/<service_id>?fp=<fingerprint>&channel=<token>`.
//
//  Two generations of the same grammar share it, and the token decides which flow runs:
//
//  * Legacy SMP join — `channel` is an SMP invite channel token. The chat core connects through it,
//    exactly as a pasted invite is handed to `planAndConnect`.
//  * Suite v1.2.0 redeem join — `channel` (or an explicit `token`/`code` parameter) is a `bct_…`
//    connection token. The phone POSTs it to the suite gateway's `/api/v1/business/connect/redeem`;
//    no SMP channel exists for this kind of join.
//
//  This grammar is deliberately disjoint from the ecosystem's existing `popopx://service?uri=…&ref=…`
//  (PopopxEcoRouterAndDeepLink.swift): that form carries no path segment, this one requires exactly one.
//  A parser here can therefore never steal a link the eco handler owns, and the scan router may ask both
//  in either order — which it does, business first, because this form is the newer of the two.
//
//  No PII is part of the grammar by construction: the only parameters a link may carry are the merchant's
//  service id, the Ed25519 public-key fingerprint, the opaque connection token and an optional gateway
//  base URL. A link that also carries a phone number, an e-mail or a cross-merchant id keeps those
//  parameters ignored on the floor — they are never parsed, stored or sent anywhere.
//

import Foundation

/// One parsed `popopx://service/<service_id>?fp=<fingerprint>&channel=<token>` link.
struct PopopxServiceLink: Hashable, Sendable {
    /// The merchant's stable service id: `A-Z a-z 0-9 . _ -`, 1…64 characters.
    var serviceId: String
    /// The merchant's Ed25519 key fingerprint, pinned at scan time. Trust badges are decided against this
    /// value: a `merchant_profile` card whose signature does not verify under it renders as unverified.
    ///
    /// Two encodings exist on the wire and both are kept verbatim after validation: the legacy base64url
    /// of the 32 key bytes (43 characters), and the suite v1.2.0 form `sha256(public_key).hex()` (64
    /// lowercase hex characters). Hex is normalized to lowercase; the redeem verifier requires hex because
    /// its check is `sha256(service_public_key) == fingerprint` by construction.
    var fingerprint: String
    /// The opaque SMP invite channel for the legacy join, percent-decoded. `nil` whenever this link is a
    /// suite redeem link — the two flows are mutually exclusive and the token decides.
    var channel: String?
    /// The `bct_…` connection token to redeem at the gateway. Non-nil exactly when this link joins through
    /// `/api/v1/business/connect/redeem`, regardless of whether the token arrived as `channel`, `token`
    /// or `code`.
    var redeemToken: String?
    /// The suite gateway base URL the link itself carried (`gateway` parameter, or `host` as its alias),
    /// already validated and normalized by `PopopxBusinessGateway.normalizedBaseURL`. Optional: suite QRs
    /// minted by the stock gateway omit it, and the app-configured endpoint is the fallback.
    var gateway: String?

    static let schemePrefix = "popopx://service/"

    /// The strict entry point. Returns nil for every link it does not completely own:
    /// a missing path segment (that is the eco form), a missing or duplicated `fp`/`channel`,
    /// a fingerprint that is neither 32 bytes of base64url nor a SHA-256 hex, an empty channel,
    /// or a redeem token that does not carry the `bct_` prefix.
    ///
    /// Unknown query parameters are ignored rather than refused: the service suite may add one later,
    /// and a future field must not turn an otherwise-valid join link into "invalid QR code" on this build.
    /// A `gateway`/`host` value that fails URL validation is dropped (the configured endpoint is then
    /// used), not refused: a token is still a valid token when the address hint beside it is broken.
    static func parse(_ text: String) -> PopopxServiceLink? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count <= PopopxBusinessLimits.maximumLinkCharacters else { return nil }
        guard trimmed.hasPrefix(schemePrefix) else { return nil }
        // A fragment would be cut off by `URL` anyway; refusing it here keeps the two readers from
        // disagreeing about what was scanned.
        guard !trimmed.contains("#") else { return nil }

        let rest = trimmed.dropFirst(schemePrefix.count)
        guard let queryMark = rest.firstIndex(of: "?") else { return nil }
        let serviceId = String(rest[..<queryMark])
        let query = rest[rest.index(after: queryMark)...]
        guard isServiceId(serviceId) else { return nil }

        var fingerprintRaw: Substring?
        var channelRaw: Substring?
        var tokenRaw: Substring?
        var codeRaw: Substring?
        var gatewayRaw: Substring?
        var hostRaw: Substring?
        for segment in query.split(separator: "&", omittingEmptySubsequences: false) {
            guard let equals = segment.firstIndex(of: "=") else { return nil }
            let name = segment[..<equals]
            let value = segment[segment.index(after: equals)...]
            switch name {
            case "fp":
                guard fingerprintRaw == nil else { return nil }
                fingerprintRaw = value
            case "channel":
                guard channelRaw == nil else { return nil }
                channelRaw = value
            case "token":
                guard tokenRaw == nil else { return nil }
                tokenRaw = value
            case "code":
                guard codeRaw == nil else { return nil }
                codeRaw = value
            case "gateway":
                guard gatewayRaw == nil else { return nil }
                gatewayRaw = value
            case "host":
                guard hostRaw == nil else { return nil }
                hostRaw = value
            default:
                continue
            }
        }
        guard let fingerprintRaw, let channelRaw else { return nil }
        let fingerprintText = String(fingerprintRaw)
        let fingerprint: String
        if PopopxBusinessSignature.isFingerprint(fingerprintText) {
            fingerprint = fingerprintText
        } else if PopopxBusinessSignature.isHexFingerprint(fingerprintText) {
            fingerprint = fingerprintText.lowercased()
        } else {
            return nil
        }
        guard let channelToken = decodedChannel(channelRaw) else { return nil }

        // Redeem token precedence: an explicit `token`, then `code`, then a `bct_` channel. Every explicit
        // token must carry the prefix; a prefix-less one is a malformed link, not a legacy channel.
        var redeemToken: String?
        if let tokenRaw {
            guard let token = decodedRedeemToken(tokenRaw) else { return nil }
            redeemToken = token
        } else if let codeRaw {
            guard let code = decodedRedeemToken(codeRaw) else { return nil }
            redeemToken = code
        } else if channelToken.hasPrefix(PopopxBusinessGateway.redeemTokenPrefix) {
            redeemToken = channelToken
        }

        let gateway = PopopxBusinessGateway.normalizedBaseURL(
            percentDecoded(gatewayRaw) ?? ""
        ) ?? PopopxBusinessGateway.normalizedBaseURL(
            percentDecoded(hostRaw) ?? ""
        )

        return PopopxServiceLink(
            serviceId: serviceId,
            fingerprint: fingerprint,
            channel: redeemToken == nil ? channelToken : nil,
            redeemToken: redeemToken,
            gateway: gateway
        )
    }

    /// Whether a scanned string claims this grammar at all (used by the scan router to hand the text over
    /// before any other classifier can misread it). A prefix hit that fails the full parse is still claimed:
    /// telling the user "invalid service code" beats letting the generic classifier call it a chat link.
    static func claims(_ text: String) -> Bool {
        text.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix(schemePrefix)
    }

    private static func isServiceId(_ value: String) -> Bool {
        guard !value.isEmpty, value.count <= PopopxBusinessLimits.maximumServiceIdCharacters else { return false }
        return value.unicodeScalars.allSatisfy { scalar in
            switch scalar {
            case "a"..."z", "A"..."Z", "0"..."9", ".", "_", "-":
                return true
            default:
                return false
            }
        }
    }

    /// Percent-decodes the channel token and refuses the two shapes that would make it ambiguous downstream:
    /// a token with whitespace or control characters (the connect flow would split it), and an empty result.
    private static func decodedChannel(_ raw: Substring) -> String? {
        guard let decoded = percentDecoded(raw) else { return nil }
        guard decoded.count <= PopopxBusinessLimits.maximumChannelCharacters else { return nil }
        return decoded
    }

    /// A redeem token is one opaque printable-ASCII word with the `bct_` prefix — the suite's
    /// `connection_uri` mints exactly that shape, and `redeem` refuses anything else server-side too.
    private static func decodedRedeemToken(_ raw: Substring) -> String? {
        guard let decoded = percentDecoded(raw) else { return nil }
        guard decoded.hasPrefix(PopopxBusinessGateway.redeemTokenPrefix) else { return nil }
        guard decoded.count <= PopopxBusinessLimits.maximumRedeemTokenCharacters else { return nil }
        return decoded
    }

    private static func percentDecoded(_ raw: Substring?) -> String? {
        guard let raw else { return nil }
        let text = String(raw)
        guard !text.isEmpty else { return nil }
        guard let decoded = text.contains("%") ? text.removingPercentEncoding : text else { return nil }
        guard !decoded.isEmpty else { return nil }
        guard decoded.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else { return nil }
        return decoded
    }
}

/// Caps for the whole business module. Numbers, not prose: a parser that exceeds one of these drops the
/// line, the same silent-drop policy the eco frames use.
enum PopopxBusinessLimits {
    static let maximumLinkCharacters = 2_048
    static let maximumServiceIdCharacters = 64
    static let maximumChannelCharacters = 2_048
    static let maximumRedeemTokenCharacters = 512
    static let maximumGatewayCharacters = 512
    static let maximumFrameCharacters = 32_768
    static let maximumCardIdCharacters = 64
    static let maximumTitleCharacters = 160
    static let maximumTextCharacters = 2_000
    static let maximumLabelCharacters = 80
    static let maximumValueCharacters = 240
    static let maximumRows = 12
    static let maximumSteps = 8
    static let maximumScopes = 12
    static let maximumSlots = 8
    static let maximumCachedOrders = 40
    static let maximumTimelineEntries = 8
}

/// The schema tag every business card carries. The decoder refuses anything else, so a card minted for a
/// future schema version fails closed instead of half-rendering under this engine's rules.
enum PopopxBusinessSchema {
    static let identifier = "popopx.business.card.v1"
}
