//
//  PopopxMeshOutboundContract.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The engine's send side, described as a protocol so module 3 (pairing) and module 5 (router) can be
//  built and tested against a fake instead of a live radio.
//

import Foundation

/// Why a frame could not be handed to the mesh. Wraps the engine's own failure value so callers
/// get one thrown type while the event stream keeps the richer `PopopxMeshSendFailure`.
public struct PopopxMeshSendError: Error, Hashable, Sendable {
    public let messageId: String
    public let failure: PopopxMeshSendFailure

    public init(messageId: String, failure: PopopxMeshSendFailure) {
        self.messageId = messageId
        self.failure = failure
    }
}

/// The route-table filter behind the bridge-uplink candidate list, in one place: `bridgeCandidatePeers()`
/// returns what passes and the refusal diagnostics count why the rest did not, so the two readings can
/// never disagree about which peers the flood can reach.
public enum PopopxMeshBridgeCandidateFilter {
    /// A peer a broadcast can realistically reach: it has a mesh key and a hop count inside the
    /// carrier's own budget.
    public static func admits(_ peer: PopopxMeshPeer) -> Bool {
        peer.meshPublicKey != nil
            && peer.hopCount >= 0
            && peer.hopCount <= PopopxMeshHopPolicy.maxHopTTL
    }

    /// Admitted peers, best first: a direct link outranks a relay, a shorter chain outranks a longer
    /// one, and the freshest wins a tie.
    public static func candidates(from peers: [PopopxMeshPeer]) -> [PopopxMeshPeer] {
        peers.filter(admits).sorted { lhs, rhs in
            if lhs.isDirect != rhs.isDirect { return lhs.isDirect }
            if lhs.hopCount != rhs.hopCount { return lhs.hopCount < rhs.hopCount }
            return lhs.lastSeenAt > rhs.lastSeenAt
        }
    }
}

/// The counts behind one bridge-uplink refusal, reported on the router's log line so a silent island
/// is never only a screenshot: how many peers the engine holds, how many pass the candidate filter,
/// why the others were dropped, and what the reverse-beacon ledgers hold. Counts only — no keys.
public struct PopopxMeshBridgeUplinkDiagnostics: Sendable, Equatable {
    public var engineMounted: Bool
    public var fuseOn: Bool
    public var networkOnline: Bool
    public var peersCount: Int
    public var candidatesCount: Int
    public var droppedNoKeyCount: Int
    public var droppedHopCount: Int
    public var directCount: Int
    public var anonymousBeaconsCount: Int
    public var anonymousGrantsCount: Int
    public var friendBeaconsCount: Int

    public init(
        engineMounted: Bool = false,
        fuseOn: Bool = false,
        networkOnline: Bool = false,
        peersCount: Int = 0,
        candidatesCount: Int = 0,
        droppedNoKeyCount: Int = 0,
        droppedHopCount: Int = 0,
        directCount: Int = 0,
        anonymousBeaconsCount: Int = 0,
        anonymousGrantsCount: Int = 0,
        friendBeaconsCount: Int = 0
    ) {
        self.engineMounted = engineMounted
        self.fuseOn = fuseOn
        self.networkOnline = networkOnline
        self.peersCount = peersCount
        self.candidatesCount = candidatesCount
        self.droppedNoKeyCount = droppedNoKeyCount
        self.droppedHopCount = droppedHopCount
        self.directCount = directCount
        self.anonymousBeaconsCount = anonymousBeaconsCount
        self.anonymousGrantsCount = anonymousGrantsCount
        self.friendBeaconsCount = friendBeaconsCount
    }

    /// Folds the engine's route table through the candidate filter the send path uses.
    public static func summarize(
        engineMounted: Bool,
        fuseOn: Bool,
        networkOnline: Bool,
        peers: [PopopxMeshPeer],
        anonymousBeaconsCount: Int,
        anonymousGrantsCount: Int,
        friendBeaconsCount: Int
    ) -> PopopxMeshBridgeUplinkDiagnostics {
        var candidates = 0
        var droppedNoKey = 0
        var droppedHop = 0
        var direct = 0
        for peer in peers {
            if peer.isDirect { direct += 1 }
            if PopopxMeshBridgeCandidateFilter.admits(peer) {
                candidates += 1
            } else if peer.meshPublicKey == nil {
                droppedNoKey += 1
            } else {
                droppedHop += 1
            }
        }
        return PopopxMeshBridgeUplinkDiagnostics(
            engineMounted: engineMounted,
            fuseOn: fuseOn,
            networkOnline: networkOnline,
            peersCount: peers.count,
            candidatesCount: candidates,
            droppedNoKeyCount: droppedNoKey,
            droppedHopCount: droppedHop,
            directCount: direct,
            anonymousBeaconsCount: anonymousBeaconsCount,
            anonymousGrantsCount: anonymousGrantsCount,
            friendBeaconsCount: friendBeaconsCount
        )
    }

    /// The `key=value` tail the router appends to its bridge-uplink log lines.
    public var logFields: String {
        "peers_count=\(peersCount) candidates=\(candidatesCount) dropped_nokey=\(droppedNoKeyCount) dropped_hop=\(droppedHopCount) direct=\(directCount) anonymous_beacons_count=\(anonymousBeaconsCount) anonymous_grants=\(anonymousGrantsCount) friend_beacons_count=\(friendBeaconsCount) engine_mounted=\(engineMounted ? 1 : 0) fuse_on=\(fuseOn ? 1 : 0) network_online=\(networkOnline ? 1 : 0)"
    }
}

public protocol PopopxMeshOutbound: Sendable {
    /// Our X25519 public key in hex. Pairing frames quote it, so the peer we answer can bind our
    /// identity without a second handshake.
    var localMeshPublicKeyHex: String { get async }

    /// Sends one envelope to one peer, over the Noise session with that peer. `throws` means the
    /// frame never reached the radio — a frame that reached the radio and went unanswered is an
    /// ACK timeout, which module 4 reports.
    func send(envelope: PopopxMeshEnvelope, to meshPublicKeyHex: String) async throws(PopopxMeshSendError)

    /// The local `#mesh` plaza: unencrypted, flooded, never acknowledged.
    func sendBroadcast(text: String) async throws(PopopxMeshSendError)

    /// End-to-end ciphertext for an offline fallback that a nearby online node may bridge to the
    /// recipient's SMP queue. Nil means this outbound cannot seal for the peer, so the router sends
    /// the ordinary mesh envelope without a bridge attachment.
    func bridgeCiphertext(
        messageId: String,
        text: String,
        peerMeshPublicKeyHex: String
    ) async -> Data?

    /// Same as `bridgeCiphertext(messageId:text:peerMeshPublicKeyHex:)` with an optional reverse
    /// bridge reply beacon sealed inside the bridge payload. Defaults forward to the legacy method
    /// when no beacon is attached, so older fakes and transports keep working unchanged.
    func bridgeCiphertext(
        messageId: String,
        text: String,
        replyBeacon: PopopxMeshReplyBeacon?,
        peerMeshPublicKeyHex: String
    ) async -> Data?

    /// An active beacon issued to a trusted reverse bridge for this outbound message, or nil when
    /// no trusted bridge is registered or the beacon expired.
    func reverseReplyBeacon(
        forMessageId messageId: String,
        peerMeshPublicKeyHex: String
    ) async -> PopopxMeshReplyBeacon?

    /// True while this device holds a live, unexpired beacon for a trusted reverse bridge. Peer-scoped
    /// like the beacon itself, so the uplink can be asked about before any message exists — which is
    /// what the composer's channel strip needs. `reverseReplyBeacon` stays the send-time source: it
    /// hands back the beacon the carrier seals, not just the fact that one exists.
    func hasActiveReverseBridge(peerMeshPublicKeyHex: String) async -> Bool

    /// The hop budget stamped on mesh envelopes this node sends. Values outside `1...7` are refused
    /// by the router's bridge path and clamped by the engine.
    func bridgeHopTTL() async -> Int

    /// True when the engine already carries a live Noise session with this peer on an open direct
    /// BLE link. The router uses it to race a bridge-less direct copy alongside an online SMP send.
    func hasActiveNoiseSession(peerMeshPublicKeyHex: String) async -> Bool

    /// module 4 reported an ACK timeout for a frame sent to this peer. Forwarded so the engine can
    /// tell radio loss from a session the peer no longer holds and rebuild it with msg1. The
    /// default does nothing, so fakes and transports keep their behaviour.
    func noteDeliveryAckTimeout(peerMeshPublicKeyHex: String) async

    /// The route table a carrier can be handed to right now, best first: a direct link outranks a
    /// relay, a shorter chain outranks a longer one. Empty means this radio has nobody to receive a
    /// broadcast, so a bridge uplift would be a flood into an empty room.
    func bridgeCandidatePeers() async -> [PopopxMeshPeer]

    /// The counts behind the same gate `bridgeCandidatePeers()` and `hasActiveReverseBridge` answer,
    /// folded for the router's refusal line: the route table, the candidate filter's losses, and the
    /// reverse-beacon ledgers. Defaults to an unmounted, empty picture.
    func bridgeUplinkDiagnostics() async -> PopopxMeshBridgeUplinkDiagnostics

    /// Floods one carrier to any online neighbour without sealing a Noise session to the recipient —
    /// the island's uplink while the recipient is past the direct range. True means the frame reached
    /// the radio; a bridge node that could not settle it is not a delivery failure either, which is
    /// why no ACK guard is armed for this send.
    func broadcastBridge(envelope: PopopxMeshEnvelope) async -> Bool
}

public extension PopopxMeshOutbound {
    /// Convenience for control frames; the id is minted here so every envelope carries one.
    func send(control frame: PopopxMeshControlFrame, to meshPublicKeyHex: String) async throws(PopopxMeshSendError) {
        let messageId = UUID().uuidString.lowercased()
        return try await send(
            envelope: PopopxMeshEnvelope.control(id: messageId, frame: frame),
            to: meshPublicKeyHex
        )
    }

    func bridgeCiphertext(
        messageId: String,
        text: String,
        peerMeshPublicKeyHex: String
    ) async -> Data? { nil }

    func bridgeCiphertext(
        messageId: String,
        text: String,
        replyBeacon: PopopxMeshReplyBeacon?,
        peerMeshPublicKeyHex: String
    ) async -> Data? {
        guard replyBeacon == nil else { return nil }
        return await bridgeCiphertext(
            messageId: messageId,
            text: text,
            peerMeshPublicKeyHex: peerMeshPublicKeyHex
        )
    }

    func reverseReplyBeacon(
        forMessageId messageId: String,
        peerMeshPublicKeyHex: String
    ) async -> PopopxMeshReplyBeacon? { nil }

    func hasActiveReverseBridge(peerMeshPublicKeyHex: String) async -> Bool { false }

    func bridgeHopTTL() async -> Int { PopopxMeshHopPolicy.defaultHopTTL }

    func hasActiveNoiseSession(peerMeshPublicKeyHex: String) async -> Bool { false }

    func noteDeliveryAckTimeout(peerMeshPublicKeyHex: String) async {}

    func bridgeCandidatePeers() async -> [PopopxMeshPeer] { [] }

    func bridgeUplinkDiagnostics() async -> PopopxMeshBridgeUplinkDiagnostics { .init() }

    func broadcastBridge(envelope: PopopxMeshEnvelope) async -> Bool { false }
}
