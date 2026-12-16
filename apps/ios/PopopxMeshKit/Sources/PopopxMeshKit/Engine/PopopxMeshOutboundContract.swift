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

    /// The route table a carrier can be handed to right now, best first: a direct link outranks a
    /// relay, a shorter chain outranks a longer one. Empty means this radio has nobody to receive a
    /// broadcast, so a bridge uplift would be a flood into an empty room.
    func bridgeCandidatePeers() async -> [PopopxMeshPeer]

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

    func bridgeCandidatePeers() async -> [PopopxMeshPeer] { [] }

    func broadcastBridge(envelope: PopopxMeshEnvelope) async -> Bool { false }
}
