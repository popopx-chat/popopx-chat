//
//  PopopxInviteCardTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The invite card is a rendering contract for links that the add-friend gate would accept:
//  sealed `/i/v1/` tokens, short `/i#…` addresses and plain offline `contact`/`invitation`
//  addresses. Its masked code must name nothing but the last four alphanumerics of the code —
//  never a host, a query parameter or the full token — and anything the gate would refuse
//  (service/SSO/red-packet deep links, other hosts, other short-link types, damaged tokens)
//  must stay ordinary text.
//

import Foundation
import Testing

@testable import PopopxMeshKit

private let pinnedNonce = Data((0..<PopopxOpaqueInviteCodec.nonceBytes).map { UInt8($0) })

/// The core short form of an invitation address (its query names the SMP host).
private let shortAddress = "popopx:/i#AbCdEfGh0123456789IJKL?h=smp1.example.invalid&p=5223&c=Zm9vYmFyYmF6"

/// A `<linkId>/<key>` invitation short link: both segments are unpadded base64url, key is 43 chars.
private let cslLinkId = "AbCdEfGh01234567"
private let cslKey = "AbCdEfGh0123456789IJKL" + String(repeating: "Q", count: 21)

private func sealedFixture() throws -> String {
    try #require(PopopxOpaqueInviteCodec.link(forURI: shortAddress, nonce: pinnedNonce))
}

private func sealedCode(_ link: String) -> String {
    String(link.dropFirst(PopopxOpaqueInviteCodec.linkPrefix.count))
}

@Suite("PopopxInviteCard")
struct PopopxInviteCardTests {

    // MARK: - Sealed `/i/v1/` tokens

    @Test("a sealed token is an online invite card with the code masked to its last four alphanumerics")
    func sealedTokenIsClassifiedAndMasked() throws {
        let link = try sealedFixture()
        let card = try #require(PopopxInviteCard.card(forLink: link))
        #expect(card.kind == .sealed)
        #expect(card.route == .online)
        #expect(card.link == link)
        let code = sealedCode(link)
        let suffix = String(code.filter { $0.isASCII && ($0.isLetter || $0.isNumber) }.suffix(4))
        #expect(card.maskedCode.hasPrefix("••••"))
        #expect(card.maskedCode.count == 8)
        #expect(card.maskedCode.hasSuffix(suffix))
        #expect(!card.maskedCode.contains("popopx"))
        #expect(!card.maskedCode.contains("https"))
        #expect(card.maskedCode != code)
    }

    @Test("all three sealed spellings classify the same way")
    func sealedSpellings() throws {
        let link = try sealedFixture()
        let code = sealedCode(link)
        let variants = [
            "popopx:/i/v1/" + code,
            "popopx://popopx.chat/i/v1/" + code
        ]
        for variant in variants {
            let card = try #require(PopopxInviteCard.card(forLink: variant), "spelling \(variant)")
            #expect(card.kind == .sealed)
            #expect(card.route == .online)
            #expect(card.link == variant)
            #expect(card.maskedCode.hasPrefix("••••"))
            #expect(!card.maskedCode.contains("popopx.chat"))
        }
    }

    @Test("a damaged sealed token stays ordinary text")
    func damagedSealedTokenIsNotACard() throws {
        let code = sealedCode(try sealedFixture())
        #expect(PopopxInviteCard.card(forLink: "https://popopx.chat/i/v1/@@@") == nil)
        #expect(PopopxInviteCard.card(forLink: "https://popopx.chat/i/v1/") == nil)
        #expect(PopopxInviteCard.card(forLink: "https://popopx.chat/i/v1/" + code + "/") == nil)
        #expect(PopopxInviteCard.card(forLink: "https://popopx.chat/i/v1/" + String(repeating: "A", count: 9000)) == nil)
    }

    // MARK: - Short addresses

    @Test("the legacy short address is an offline short card masked to its code suffix")
    func legacyShortAddress() throws {
        let card = try #require(PopopxInviteCard.card(forLink: shortAddress))
        #expect(card.kind == .short)
        #expect(card.route == .offline)
        #expect(card.link == shortAddress)
        #expect(card.maskedCode == "••••IJKL")
        #expect(!card.maskedCode.contains("smp1"))
        #expect(!card.maskedCode.contains("example"))
    }

    @Test("the share-host spelling normalises to the same short card")
    func shareHostShortAddress() throws {
        let share = "https://popopx.chat/i#AbCdEfGh0123456789IJKL?h=smp1.example.invalid&p=5223&c=Zm9vYmFyYmF6"
        let card = try #require(PopopxInviteCard.card(forLink: share))
        #expect(card.kind == .short)
        #expect(card.route == .offline)
        #expect(card.maskedCode == "••••IJKL")
    }

    @Test("a <linkId>/<key> short link on the app scheme is masked to the key, not the link id")
    func cslShortLinkOffline() throws {
        let link = "popopx:/i#\(cslLinkId)/\(cslKey)?h=relay.example.invalid&p=5223"
        let card = try #require(PopopxInviteCard.card(forLink: link))
        #expect(card.kind == .short)
        #expect(card.route == .offline)
        #expect(card.maskedCode == "••••QQQQ")
        #expect(!card.maskedCode.contains("AbCd"))
        #expect(!card.maskedCode.contains("relay"))
    }

    @Test("a <linkId>/<key> short link on another relay host opens online")
    func cslShortLinkHosted() throws {
        let link = "https://relay.example.invalid/i#\(cslLinkId)/\(cslKey)"
        let card = try #require(PopopxInviteCard.card(forLink: link))
        #expect(card.kind == .short)
        #expect(card.route == .online)
        #expect(card.link == link)
        #expect(card.maskedCode == "••••QQQQ")
        #expect(!card.maskedCode.contains("relay.example.invalid"))
    }

    @Test("short links need a complete key: a truncated or empty fragment is not a card")
    func incompleteShortLinksAreRejected() {
        let shortKey = String(cslKey.prefix(42))
        #expect(PopopxInviteCard.card(forLink: "https://relay.example.invalid/i#\(cslLinkId)/\(shortKey)") == nil)
        #expect(PopopxInviteCard.card(forLink: "popopx:/i#") == nil)
        #expect(PopopxInviteCard.card(forLink: "popopx:/i#?h=smp1.example.invalid") == nil)
    }

    // MARK: - Plain offline addresses

    @Test("plain offline contact and invitation addresses are offline cards with the code masked")
    func offlineAddresses() throws {
        let contact = try #require(PopopxInviteCard.card(forLink: "popopx:/contact#/?v=2&invite=fixture"))
        #expect(contact.kind == .offline)
        #expect(contact.route == .offline)
        #expect(contact.link == "popopx:/contact#/?v=2&invite=fixture")
        #expect(contact.maskedCode == "••••ture")

        let invitation = try #require(PopopxInviteCard.card(forLink: "popopx:/invitation#?key=AAAA"))
        #expect(invitation.kind == .offline)
        #expect(invitation.route == .offline)
        #expect(invitation.maskedCode == "••••AAAA")

        let share = try #require(PopopxInviteCard.card(forLink: "https://popopx.chat/contact#/?v=2&invite=fixture"))
        #expect(share.kind == .offline)
        #expect(share.route == .offline)
        #expect(share.maskedCode == "••••ture")

        let handTyped = try #require(PopopxInviteCard.card(forLink: "popopx://contact#/?v=2&invite=fixture"))
        #expect(handTyped.kind == .offline)
        #expect(handTyped.route == .offline)
        #expect(handTyped.maskedCode == "••••ture")
    }

    @Test("a full address names its SMP host in smp=, and the card never carries that host into the mask")
    func fullAddressMaskNamesNoServer() throws {
        let full = "https://popopx.chat/invitation#/?v=2&smp=smp%3A%2F%2F8yH7w55jipblnSA3Fk5l2T3BHFXTzZFvbX1CrsiDhBc%40smp7.example.invalid%2FAbCdEfGh0123456789IJKL&x3dh=MDEyMzQ1Njc4OQ%3D%3D"
        let card = try #require(PopopxInviteCard.card(forLink: full))
        #expect(card.kind == .offline)
        #expect(card.route == .offline)
        #expect(card.maskedCode.hasPrefix("••••"))
        #expect(card.maskedCode.count == 8)
        for leak in ["smp7", "example", "8yH7w55", "smp%3A", "%40", "x3dh"] {
            #expect(!card.maskedCode.contains(leak), "leaked \(leak) in \(card.maskedCode)")
        }
    }

    // MARK: - Detection in prose

    @Test("a sealed link inside a share sentence is detected")
    func detectsInsideProse() throws {
        let link = try sealedFixture()
        let card = try #require(PopopxInviteCard.detect(in: "Add me on POPOPX: \(link)"))
        #expect(card.link == link)
        #expect(card.kind == .sealed)
        #expect(card.route == .online)
    }

    @Test("surrounding punctuation and quotes are trimmed from the detected link")
    func trimsWrappers() {
        #expect(PopopxInviteCard.detect(in: "\"\(shortAddress)\"")?.link == shortAddress)
        #expect(PopopxInviteCard.detect(in: "「\(shortAddress)」")?.link == shortAddress)
        #expect(PopopxInviteCard.detect(in: "\(shortAddress)。")?.link == shortAddress)
        #expect(PopopxInviteCard.detect(in: "(\(shortAddress)),")?.link == shortAddress)
    }

    @Test("a link glued to prose or inside markdown is still recognised")
    func detectsGluedAndMarkdownLinks() throws {
        let link = try sealedFixture()
        #expect(PopopxInviteCard.detect(in: "加我\(link)。")?.link == link)
        #expect(PopopxInviteCard.detect(in: "add me:\(link)")?.link == link)
        #expect(PopopxInviteCard.detect(in: "[invite](\(link))")?.link == link)
    }

    @Test("the first invitation link in a message wins")
    func firstLinkWins() throws {
        let link = try sealedFixture()
        let card = try #require(PopopxInviteCard.detect(in: "hello \(shortAddress) then \(link)"))
        #expect(card.link == shortAddress)
        #expect(card.kind == .short)
    }

    @Test("ordinary text and non-invitation links are never cards")
    func rejectsNonInvitations() throws {
        let code = sealedCode(try sealedFixture())
        let rejected = [
            "",
            "hello world",
            "https://example.com/invite",
            "https://example.com/i/v1/\(code)",
            "https://popopx.chat/service#/?v=1",
            "popopx:/service#/?v=1",
            "popopx://sso#/?x=1",
            "popopx://redpacket#/?id=1",
            "popopx:/group#/?g=1",
            "popopx:/a#\(cslKey)",
            "popopx:/c#\(cslKey)",
            "popopx:/g#\(cslKey)",
            "popopx:/r#\(cslKey)",
            "https://popopx.chat/a#\(cslKey)",
            "https://relay.example.invalid/a#\(cslKey)",
            "https://relay.example.invalid/c#\(cslKey)",
            "\(shortAddress) trailing"
        ]
        for text in rejected {
            #expect(PopopxInviteCard.card(forLink: text) == nil, "unexpected card for \(text)")
        }
        #expect(PopopxInviteCard.detect(in: "") == nil)
        #expect(PopopxInviteCard.detect(in: "hello world") == nil)
        #expect(PopopxInviteCard.detect(in: "see https://example.com/invite") == nil)
    }

    @Test("a card does not distinguish two links that mask to the same suffix")
    func maskedCodeIsTheOnlyVisibleCode() throws {
        let first = try #require(PopopxInviteCard.card(forLink: "popopx:/i#AAAAAAAAAAAAAAAAAAAA?h=relay.example.invalid"))
        let second = try #require(PopopxInviteCard.card(forLink: "popopx:/i#BBBBBBBBBBBBBBBBBBBB?h=other.example.invalid"))
        #expect(first.maskedCode == "••••AAAA")
        #expect(second.maskedCode == "••••BBBB")
        #expect(first.link != second.link)
    }
}
