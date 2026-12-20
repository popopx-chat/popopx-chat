//
//  PopopxInviteCard.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Chat-bubble rendering for a message that carries a POPOPX invitation link. The link arrives
//  either as a sealed `/i/v1/` token (what `PopopxInviteShare` puts into a share text) or as a
//  plain offline/short address, wrapped in a sentence or standing alone; the bubble shows a card
//  with the code masked and a one-tap connect action instead of the raw URL. Classification reuses
//  the prefix rules of the add-friend gate (`PopopxOpaqueInviteCodec` and `PopopxOfflineBridge`)
//  and of the bridge's short-link parser, so the link a card offers is exactly a link that gate
//  would accept — and a string none of them recognises stays ordinary text.
//

import Foundation

public struct PopopxInviteCard: Hashable, Sendable {
    public enum Kind: String, Hashable, Sendable {
        /// Sealed `/i/v1/` token: carries no readable address and always opens online.
        case sealed
        /// Short address: `/i#…` (legacy key or `<linkId>/<key>`), or the `/contact#…` /
        /// `/invitation#…` share forms whose address sits in the fragment.
        case short
        /// Plain offline address (`popopx:/contact…`, `popopx:/invitation…`).
        case offline
    }

    public enum Route: Hashable, Sendable {
        /// Handed to `planAndConnect` (the online connect flow).
        case online
        /// Handed to the offline gate first (`acceptOfflineInviteLink`), which hands a rejected
        /// link back to the online flow.
        case offline
    }

    /// The token as it appears in the message, trimmed of whitespace and surrounding punctuation.
    public let link: String
    public let kind: Kind
    public let route: Route
    /// What the card shows instead of the address: a bullet prefix plus the last four
    /// alphanumerics of the code. Never contains a host, a query or the full code.
    public let maskedCode: String

    private init(link: String, kind: Kind, route: Route, maskedCode: String) {
        self.link = link
        self.kind = kind
        self.route = route
        self.maskedCode = maskedCode
    }

    // MARK: - Detection

    /// The first invitation link inside a chat message, wrapped in prose or standing alone.
    public static func detect(in text: String) -> PopopxInviteCard? {
        for rawToken in text.split(whereSeparator: { $0.isWhitespace }) {
            let token = trimWrappers(String(rawToken))
            guard !token.isEmpty else { continue }
            if let card = card(forLink: token) { return card }
            // Glued prose ("add me:https://…" or a markdown link whose title ran together
            // with the URL): retry from the first known link prefix inside the token.
            if let embedded = embeddedLink(in: token), let card = card(forLink: embedded) {
                return card
            }
        }
        return nil
    }

    /// Classifies one candidate link. Returns nil for anything that is not a POPOPX invitation:
    /// other schemes, the service/SSO deep links, short-link types that are not invitations, and
    /// damaged tokens that fail the codec's shape test.
    public static func card(forLink raw: String) -> PopopxInviteCard? {
        let link = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty else { return nil }

        // Sealed token first: `normalizedInviteLink` accepts every `https://popopx.chat/` path,
        // so a sealed link must be recognised before the offline gate could rewrite it.
        if PopopxOpaqueInviteCodec.looksLikeOpaqueLink(link),
           let prefix = PopopxOpaqueInviteCodec.openLinkPrefix(in: link) {
            let code = String(link.dropFirst(prefix.count))
            return PopopxInviteCard(link: link, kind: .sealed, route: .online, maskedCode: mask(code))
        }

        // Addresses the offline gate normalises: `popopx:/…`, the mistyped `popopx://…` and the
        // share form `https://popopx.chat/…`.
        if let canonical = PopopxOfflineBridge.normalizedInviteLink(link) {
            let body = canonical.dropFirst(PopopxOfflineBridge.schemePrefix.count)
            if body.hasPrefix("i#") {
                let key = fragmentKey(of: String(body.dropFirst(2)))
                guard !key.isEmpty else { return nil }
                return PopopxInviteCard(
                    link: link,
                    kind: .short,
                    route: .offline,
                    maskedCode: mask(key)
                )
            }
            let path = body.split(whereSeparator: { $0 == "#" || $0 == "?" || $0 == "/" }).first.map(String.init) ?? ""
            if path == "contact" || path == "invitation" {
                return PopopxInviteCard(
                    link: link,
                    kind: .offline,
                    route: .offline,
                    maskedCode: mask(offlineCode(in: canonical))
                )
            }
            return nil
        }

        // Short invitation hosted on another relay: `https://<host>/i#<linkId>/<key>`. The `/i#`
        // requirement excludes the other short-link types (`a`/`c`/`g`/`r`), which are contact
        // links rather than invitations.
        if link.contains("/i#"),
           PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: link) != nil {
            let afterHash = link.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false)
                .last.map(String.init) ?? ""
            return PopopxInviteCard(
                link: link,
                kind: .short,
                route: .online,
                maskedCode: mask(fragmentKey(of: afterHash))
            )
        }
        return nil
    }

    // MARK: - Masking

    private static let bulletPrefix = "••••"

    /// Bullets plus the last four alphanumerics of the code's source. Punctuation (`-`, `_`,
    /// `%`, `/`, `?`) is skipped so the visible suffix stays readable; a source with no
    /// alphanumerics at all masks to the bullets alone.
    private static func mask(_ source: String) -> String {
        let alphanumerics = source.filter { $0.isASCII && ($0.isLetter || $0.isNumber) }
        return bulletPrefix + String(alphanumerics.suffix(4))
    }

    /// The key part of a `#`-fragment: everything before a query, and after the last `/` (the
    /// `<linkId>/<key>` shape keeps the key in the second segment).
    private static func fragmentKey(of fragment: String) -> String {
        let beforeQuery = fragment.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)[0]
        return beforeQuery.split(separator: "/").last.map(String.init) ?? String(beforeQuery)
    }

    /// For plain offline forms the code may sit in an `invite=` / `key=` / `c=` query field; with
    /// none of them present the whole fragment is the source (it is still masked to eight glyphs).
    private static func offlineCode(in canonical: String) -> String {
        let fragment = canonical.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false)
            .last.map(String.init) ?? ""
        let parts = fragment.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        let query = parts.count > 1 ? parts[1] : ""
        for pair in query.split(separator: "&") {
            let kv = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard kv.count == 2, kv[0] == "invite" || kv[0] == "key" || kv[0] == "c" else { continue }
            if let decoded = String(kv[1]).removingPercentEncoding, !decoded.isEmpty {
                return decoded
            }
        }
        return fragment.isEmpty ? canonical : fragment
    }

    // MARK: - Token shaping

    /// Opening punctuation that can precede a link in prose or a markdown wrapper, and closing
    /// punctuation that can follow one. None of these characters can be part of a valid link
    /// (quotes and the backtick are forbidden link characters; the rest are not link bytes).
    private static let leadingWrappers: Set<Character> = [
        "\"", "'", "`", "“", "”", "‘", "’", "(", "[", "{", "<",
        "（", "【", "「", "『", "《", "〈"
    ]
    private static let trailingPunctuation: Set<Character> = [
        "\"", "'", "`", "“", "”", "‘", "’", ")", "]", "}", ">",
        ".", ",", ";", ":", "!", "?",
        "。", "，", "；", "：", "！", "？", "、", "）", "】", "」", "』", "》", "〉", "…"
    ]

    private static func trimWrappers(_ token: String) -> String {
        var trimmed = token
        while let first = trimmed.first, leadingWrappers.contains(first) {
            trimmed.removeFirst()
        }
        while let last = trimmed.last, trailingPunctuation.contains(last) {
            trimmed.removeLast()
        }
        return trimmed
    }

    /// Prefixes that can start an invitation link in a message, longest first.
    private static let detectionPrefixes: [String] = (
        PopopxOpaqueInviteCodec.openLinkPrefixes + [
            PopopxOfflineBridge.handTypedSchemePrefix,
            PopopxOfflineBridge.sharePrefix,
            PopopxOfflineBridge.schemePrefix
        ]
    ).sorted { $0.count > $1.count }

    private static func embeddedLink(in token: String) -> String? {
        var earliest: String.Index?
        for prefix in detectionPrefixes {
            guard let range = token.range(of: prefix) else { continue }
            if earliest == nil || range.lowerBound < earliest! {
                earliest = range.lowerBound
            }
        }
        guard let start = earliest, start != token.startIndex else { return nil }
        var candidate = String(token[start...])
        while let last = candidate.last, trailingPunctuation.contains(last) {
            candidate.removeLast()
        }
        return candidate.isEmpty ? nil : candidate
    }
}
