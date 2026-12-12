//
//  PopopxServiceLink.swift
//  POPOPX (iOS)
//
//  The service-suite join link: `popopx://service/<service_id>?fp=<fingerprint>&channel=<token>`.
//
//  This grammar is deliberately disjoint from the ecosystem's existing `popopx://service?uri=…&ref=…`
//  (PopopxEcoRouterAndDeepLink.swift): that form carries no path segment, this one requires exactly one.
//  A parser here can therefore never steal a link the eco handler owns, and the scan router may ask both
//  in either order — which it does, business first, because this form is the newer of the two.
//
//  No PII is part of the grammar by construction: the only parameters a link may carry are the merchant's
//  service id, the Ed25519 public-key fingerprint, and the opaque connection-channel token. A link that also
//  carries a phone number, an e-mail or a cross-merchant id keeps those parameters ignored on the floor —
//  they are never parsed, stored or sent anywhere.
//

import Foundation

/// One parsed `popopx://service/<service_id>?fp=<fingerprint>&channel=<token>` link.
struct PopopxServiceLink: Hashable, Sendable {
    /// The merchant's stable service id: `A-Z a-z 0-9 . _ -`, 1…64 characters.
    var serviceId: String
    /// The merchant's Ed25519 public key, base64url of exactly 32 bytes. Trust badges are decided against
    /// this key: a `merchant_profile` card whose signature does not verify under it renders as unverified.
    var fingerprint: String
    /// The opaque channel token this device will connect through, percent-decoded. `PopopxBusinessRouter`
    /// hands it to `planAndConnect` exactly as a pasted invite is handed there; this parser only guarantees
    /// that it is one printable-ASCII token and that nothing about it was lost on the way.
    var channel: String

    static let schemePrefix = "popopx://service/"

    /// The strict entry point. Returns nil for every link it does not completely own:
    /// a missing path segment (that is the eco form), a missing or duplicated `fp`/`channel`,
    /// a fingerprint that is not 32 bytes of base64url, or a channel that carries whitespace.
    ///
    /// Unknown query parameters are ignored rather than refused: the service suite may add one later,
    /// and a future field must not turn an otherwise-valid join link into "invalid QR code" on this build.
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

        var fingerprint: Substring?
        var channelRaw: Substring?
        for segment in query.split(separator: "&", omittingEmptySubsequences: false) {
            guard let equals = segment.firstIndex(of: "=") else { return nil }
            let name = segment[..<equals]
            let value = segment[segment.index(after: equals)...]
            switch name {
            case "fp":
                guard fingerprint == nil else { return nil }
                fingerprint = value
            case "channel":
                guard channelRaw == nil else { return nil }
                channelRaw = value
            default:
                continue
            }
        }
        guard let fingerprint, let channelRaw else { return nil }
        guard PopopxBusinessSignature.isFingerprint(String(fingerprint)) else { return nil }
        guard let channel = decodedChannel(channelRaw) else { return nil }
        return PopopxServiceLink(serviceId: serviceId, fingerprint: String(fingerprint), channel: channel)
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
        let text = String(raw)
        guard !text.isEmpty else { return nil }
        guard let decoded = text.contains("%") ? text.removingPercentEncoding : text else { return nil }
        guard !decoded.isEmpty, decoded.count <= PopopxBusinessLimits.maximumChannelCharacters else { return nil }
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
