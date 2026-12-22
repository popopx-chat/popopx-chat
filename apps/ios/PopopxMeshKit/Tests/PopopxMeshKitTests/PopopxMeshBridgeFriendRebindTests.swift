//
//  PopopxMeshBridgeFriendRebindTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  A friend's mesh key can be re-bound onto a duplicate contact row when a later identity beacon
//  takes the mapping over. The rebind decision walks the remaining direct chats and picks the
//  active friend the key really belongs to: the stored nickname, the invite `mesh_fp`, the
//  chat that historically received the sender's bridged messages, or a key/fingerprint binding.
//

import Foundation
@testable import PopopxMeshKit
import Testing

private func makeCandidate(
    _ contactId: Int64,
    name: String,
    active: Bool = true,
    alternatives: [String] = [],
    keys: [String] = [],
    fingerprints: [String] = [],
    linkFingerprints: [String] = [],
    bridgeTarget: Bool = false
) -> PopopxMeshBridgeFriendCandidate {
    PopopxMeshBridgeFriendCandidate(
        contactId: contactId,
        isActiveFriend: active,
        displayName: name,
        alternativeNames: alternatives,
        meshPublicKeyHexes: keys,
        meshFingerprints: fingerprints,
        linkMeshFingerprints: linkFingerprints,
        wasBridgeTarget: bridgeTarget
    )
}

@Suite("PopopxMeshBridgeFriendRebind")
struct PopopxMeshBridgeFriendRebindTests {
    private let senderHex = String(repeating: "4b", count: 32)
    private let otherHex = String(repeating: "9c", count: 32)

    private func fingerprint(of hex: String) throws -> String {
        try #require(PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: hex))
    }

    @Test("A stale duplicate row is re-bound to the active friend that carries the stored nickname")
    func staleDuplicateRebindsToNamedFriend() throws {
        // Round-2 shape: key resolved to 8 (random-name duplicate), the real friend chat is 3.
        let decision = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: "QA16A",
            candidates: [
                makeCandidate(3, name: "QA16A"),
                makeCandidate(8, name: "ValorousAsset"),
            ]
        )
        #expect(decision == .rebind(from: 8, to: 3))
    }

    @Test("A stale duplicate row falls back to the chat that first received this sender's bridged messages")
    func staleDuplicateRebindsToBridgeTarget() {
        let decision = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: nil,
            candidates: [
                makeCandidate(3, name: "QA16A", bridgeTarget: true),
                makeCandidate(5, name: "AestheticalNarrator"),
                makeCandidate(8, name: "ValorousAsset"),
            ]
        )
        #expect(decision == .rebind(from: 8, to: 3))
    }

    @Test("A mapping that already points at an active matching friend is kept")
    func activeMatchingFriendIsKept() {
        let decision = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 3,
            nickname: "QA16A",
            candidates: [
                makeCandidate(3, name: "QA16A"),
                makeCandidate(8, name: "ValorousAsset"),
            ]
        )
        #expect(decision == .keep(contactId: 3))
    }

    @Test("The current contact's own key and fingerprint bindings are not counted as evidence for moving")
    func selfBindingsDoNotScore() throws {
        let fp = try fingerprint(of: senderHex)
        // Only the current row holds this sender's key/fingerprint: the table would not have pointed
        // here otherwise. Staying put is the only safe outcome.
        let decision = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: nil,
            candidates: [
                makeCandidate(3, name: "QA16A"),
                makeCandidate(8, name: "ValorousAsset", keys: [senderHex], fingerprints: [fp]),
            ]
        )
        #expect(decision == .keep(contactId: 8))
    }

    @Test("A different active row bound to the sender key or fingerprint is preferred")
    func keyOrFingerprintBindingRebindsEvenWithoutName() throws {
        let fp = try fingerprint(of: senderHex)
        let byKey = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: nil,
            candidates: [
                makeCandidate(5, name: "AestheticalNarrator", keys: [senderHex]),
                makeCandidate(8, name: "ValorousAsset", active: false),
            ]
        )
        #expect(byKey == .rebind(from: 8, to: 5))

        let byFingerprint = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: nil,
            candidates: [
                makeCandidate(6, name: "JaculableSalute", fingerprints: [fp]),
                makeCandidate(8, name: "ValorousAsset", active: false),
            ]
        )
        #expect(byFingerprint == .rebind(from: 8, to: 6))
    }

    @Test("The stored nickname outranks an invite-link fingerprint carried by a later duplicate")
    func nicknameOutranksLinkFingerprint() throws {
        let fp = try fingerprint(of: senderHex)
        let decision = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: "QA16A",
            candidates: [
                makeCandidate(3, name: "QA16A", alternatives: ["QA16A"], linkFingerprints: [fp]),
                makeCandidate(5, name: "AestheticalNarrator", linkFingerprints: [fp]),
                makeCandidate(8, name: "ValorousAsset", linkFingerprints: [fp]),
            ]
        )
        #expect(decision == .rebind(from: 8, to: 3))
    }

    @Test("An invite link carrying the sender's mesh_fp identifies the friend when no name is stored")
    func linkFingerprintIdentifiesFriend() throws {
        let fp = try fingerprint(of: senderHex)
        let decision = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: nil,
            nickname: nil,
            candidates: [
                makeCandidate(4, name: "FarInnocent", linkFingerprints: [fp]),
                makeCandidate(9, name: "SilentSwell"),
            ]
        )
        #expect(decision == .rebind(from: nil, to: 4))
    }

    @Test("Non-friend rows are never candidates even when their name matches")
    func inactiveCandidatesAreIgnored() {
        let decision = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: "QA16A",
            candidates: [
                makeCandidate(3, name: "QA16A", active: false),
                makeCandidate(8, name: "ValorousAsset", active: false),
            ]
        )
        #expect(decision == .keep(contactId: 8))
    }

    @Test("Equal evidence keeps the current contact and otherwise prefers the lowest contact id")
    func tieBreakKeepsCurrentThenLowestId() {
        let keepCurrent = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 5,
            nickname: "QA16A",
            candidates: [
                makeCandidate(3, name: "QA16A"),
                makeCandidate(5, name: "QA16A"),
            ]
        )
        #expect(keepCurrent == .keep(contactId: 5))

        let lowestWins = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: nil,
            nickname: "QA16A",
            candidates: [
                makeCandidate(9, name: "QA16A"),
                makeCandidate(3, name: "QA16A"),
                makeCandidate(5, name: "QA16A"),
            ]
        )
        #expect(lowestWins == .rebind(from: nil, to: 3))
    }

    @Test("An alternative profile name matches with a smaller weight than the chat row name")
    func alternativeNameMatches() {
        let altOnly = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: "QA16A",
            candidates: [
                makeCandidate(3, name: "Local Label", alternatives: ["QA16A"]),
                makeCandidate(8, name: "ValorousAsset"),
            ]
        )
        #expect(altOnly == .rebind(from: 8, to: 3))

        let rowNameWins = PopopxMeshBridgeFriendRebind.decide(
            senderMeshPublicKeyHex: senderHex,
            currentContactId: 8,
            nickname: "QA16A",
            candidates: [
                makeCandidate(3, name: "Local Label", alternatives: ["QA16A"]),
                makeCandidate(5, name: "qa16a"),
            ]
        )
        #expect(rowNameWins == .rebind(from: 8, to: 5))
    }

    @Test("An invalid sender key or empty candidate list leaves the mapping alone")
    func invalidInputsKeep() {
        let candidates = [makeCandidate(3, name: "QA16A")]
        #expect(
            PopopxMeshBridgeFriendRebind.decide(
                senderMeshPublicKeyHex: "not-hex",
                currentContactId: 8,
                nickname: "QA16A",
                candidates: candidates
            ) == .keep(contactId: 8)
        )
        #expect(
            PopopxMeshBridgeFriendRebind.decide(
                senderMeshPublicKeyHex: senderHex,
                currentContactId: 8,
                nickname: "QA16A",
                candidates: []
            ) == .keep(contactId: 8)
        )
        #expect(
            PopopxMeshBridgeFriendRebind.decide(
                senderMeshPublicKeyHex: senderHex,
                currentContactId: nil,
                nickname: "NoMatch",
                candidates: candidates
            ) == .keep(contactId: nil)
        )
    }

    @Test("earliestBridgeTargetContactId returns the first inbound target for that sender only")
    func earliestBridgeTargetPicksFirstInboundEntry() throws {
        let senderKey = try #require(Data(popopxHex: senderHex))
        let otherKey = try #require(Data(popopxHex: otherHex))
        let messages = [
            // Outbound rows carry the synthetic chat id, never a target for this lookup.
            PopopxMeshSyntheticInboxMessage(
                localItemId: 1,
                messageId: "m-out",
                text: "reply",
                senderPublicKey: senderKey,
                receivedAtMs: 50,
                targetContactId: 9,
                direction: .outbound
            ),
            PopopxMeshSyntheticInboxMessage(
                localItemId: 2,
                messageId: "m-other",
                text: "someone else",
                senderPublicKey: otherKey,
                receivedAtMs: 60,
                targetContactId: 7
            ),
            PopopxMeshSyntheticInboxMessage(
                localItemId: 3,
                messageId: "m-untargeted",
                text: "legacy",
                senderPublicKey: senderKey,
                receivedAtMs: 70,
                targetContactId: nil
            ),
            PopopxMeshSyntheticInboxMessage(
                localItemId: 4,
                messageId: "m-first",
                text: "first",
                senderPublicKey: senderKey,
                receivedAtMs: 100,
                targetContactId: 3
            ),
            PopopxMeshSyntheticInboxMessage(
                localItemId: 5,
                messageId: "m-later",
                text: "later",
                senderPublicKey: senderKey,
                receivedAtMs: 200,
                targetContactId: 5
            ),
        ]
        #expect(
            PopopxMeshBridgeFriendRebind.earliestBridgeTargetContactId(
                senderMeshPublicKeyHex: senderHex,
                messages: messages
            ) == 3
        )
        #expect(
            PopopxMeshBridgeFriendRebind.earliestBridgeTargetContactId(
                senderMeshPublicKeyHex: "not-hex",
                messages: messages
            ) == nil
        )
        #expect(
            PopopxMeshBridgeFriendRebind.earliestBridgeTargetContactId(
                senderMeshPublicKeyHex: senderHex,
                messages: []
            ) == nil
        )
    }
}
