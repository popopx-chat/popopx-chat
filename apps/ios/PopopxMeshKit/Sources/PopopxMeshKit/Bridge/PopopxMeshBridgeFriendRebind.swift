//
//  PopopxMeshBridgeFriendRebind.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  A distant friend's mesh key can be re-bound onto a newer duplicate contact row when a later
//  identity beacon takes the `mesh_fp` mapping over, leaving the real friend chat holding no
//  binding at all. When a `PPXBRG1:` carrier from that key lands, the stale mapping would route
//  the message into a random-name duplicate instead of the friend's main chat. This pure decision
//  picks the active friend chat the key really belongs to from the rows the app still has: a chat
//  bound to the key/fingerprint, one that carries the stored nickname or the invite's `mesh_fp`,
//  or the chat that historically received this sender's bridged messages.
//

import Foundation

public struct PopopxMeshBridgeFriendCandidate: Hashable, Sendable {
    public let contactId: Int64
    public let isActiveFriend: Bool
    public let displayName: String
    public let alternativeNames: [String]
    public let meshPublicKeyHexes: [String]
    public let meshFingerprints: [String]
    public let linkMeshFingerprints: [String]
    public let wasBridgeTarget: Bool

    public init(
        contactId: Int64,
        isActiveFriend: Bool,
        displayName: String,
        alternativeNames: [String] = [],
        meshPublicKeyHexes: [String] = [],
        meshFingerprints: [String] = [],
        linkMeshFingerprints: [String] = [],
        wasBridgeTarget: Bool = false
    ) {
        self.contactId = contactId
        self.isActiveFriend = isActiveFriend
        self.displayName = displayName
        self.alternativeNames = alternativeNames
        self.meshPublicKeyHexes = meshPublicKeyHexes
        self.meshFingerprints = meshFingerprints
        self.linkMeshFingerprints = linkMeshFingerprints
        self.wasBridgeTarget = wasBridgeTarget
    }
}

public enum PopopxMeshBridgeFriendRebindDecision: Equatable, Sendable {
    case keep(contactId: Int64?)
    case rebind(from: Int64?, to: Int64)
}

public enum PopopxMeshBridgeFriendRebind {
    /// A candidate the table already binds to this sender key or fingerprint (not the current row,
    /// whose own binding is what is being checked).
    public static let keyBindingScore = 8
    /// The chat that first received this sender's bridged messages.
    public static let bridgeTargetScore = 5
    /// A candidate whose chat row carries the nickname stored next to the mapping.
    public static let displayNameScore = 4
    /// The candidate's connection link advertises the sender's `mesh_fp`.
    public static let linkFingerprintScore = 3
    /// A secondary profile name matches the stored nickname.
    public static let alternativeNameScore = 2

    /// Returns the contact the sender key should stay on or move to. Never moves off an active
    /// friend that is itself a matching candidate with at least the best score.
    public static func decide(
        senderMeshPublicKeyHex rawSender: String,
        currentContactId: Int64?,
        nickname: String?,
        candidates: [PopopxMeshBridgeFriendCandidate]
    ) -> PopopxMeshBridgeFriendRebindDecision {
        let trimmed = rawSender.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let senderHex = IdentityMappingStore.canonicalMeshPublicKeyHex(trimmed) else {
            return .keep(contactId: currentContactId)
        }
        let senderFingerprint = PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: senderHex)
        let wantedName = normalizedName(nickname)

        var scored: [(candidate: PopopxMeshBridgeFriendCandidate, score: Int)] = []
        for candidate in candidates where candidate.isActiveFriend {
            var score = 0
            if candidate.contactId != currentContactId {
                let keyMatch = candidate.meshPublicKeyHexes.contains {
                    $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == senderHex
                }
                let fingerprintMatch = senderFingerprint.map { fp in
                    candidate.meshFingerprints.contains {
                        $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == fp
                    }
                } ?? false
                if keyMatch || fingerprintMatch { score += keyBindingScore }
            }
            if let wantedName {
                if normalizedName(candidate.displayName) == wantedName {
                    score += displayNameScore
                } else if candidate.alternativeNames.contains(where: { normalizedName($0) == wantedName }) {
                    score += alternativeNameScore
                }
            }
            if let senderFingerprint,
               candidate.linkMeshFingerprints.contains(where: {
                   $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == senderFingerprint
               }) {
                score += linkFingerprintScore
            }
            if candidate.wasBridgeTarget { score += bridgeTargetScore }
            if score > 0 { scored.append((candidate, score)) }
        }

        guard let best = scored.max(by: { lhs, rhs in
            if lhs.score != rhs.score { return lhs.score < rhs.score }
            return lhs.candidate.contactId > rhs.candidate.contactId
        }) else {
            return .keep(contactId: currentContactId)
        }
        if best.candidate.contactId == currentContactId {
            return .keep(contactId: currentContactId)
        }
        if let currentContactId,
           let current = scored.first(where: { $0.candidate.contactId == currentContactId }),
           current.score >= best.score {
            return .keep(contactId: currentContactId)
        }
        return .rebind(from: currentContactId, to: best.candidate.contactId)
    }

    /// The chat that received this sender's earliest inbound bridged message, if the ledger has one.
    public static func earliestBridgeTargetContactId(
        senderMeshPublicKeyHex rawSender: String,
        messages: [PopopxMeshSyntheticInboxMessage]
    ) -> Int64? {
        let trimmed = rawSender.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let senderHex = IdentityMappingStore.canonicalMeshPublicKeyHex(trimmed) else { return nil }
        var earliest: (receivedAtMs: Int64, contactId: Int64)?
        for message in messages where message.isInbound {
            guard let target = message.targetContactId,
                  let sender = message.senderMeshPublicKeyHex,
                  sender.lowercased() == senderHex
            else { continue }
            if let current = earliest {
                if message.receivedAtMs < current.receivedAtMs {
                    earliest = (message.receivedAtMs, target)
                }
            } else {
                earliest = (message.receivedAtMs, target)
            }
        }
        return earliest?.contactId
    }

    private static func normalizedName(_ raw: String?) -> String? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty
        else { return nil }
        return trimmed.lowercased()
    }
}
