//
//  PopopxMeshBridgeSharedMsgIdTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  A `PPXBRG1` bridge upload must carry the sender-minted wire id (`shared_msg_id`) from the
//  router's attachment all the way into the envelope JSON, so the remote side can persist both the
//  router id and the wire id and fold the later SMP main copy into the same ledger entry.
//

import Foundation
@testable import PopopxMeshKit
import Testing

private let sharedMsgIdBridgeContactLink =
    "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"

private func sharedMsgIdNeighbour(_ identity: PopopxMeshIdentity) -> PopopxMeshPeer {
    PopopxMeshPeer(
        peerID: PopopxMeshPeerID(publicKey: identity.publicKey),
        meshPublicKey: identity.publicKey,
        nickname: "bridge",
        hopCount: 0,
        lastSeenAt: .now,
        rssi: nil,
        isDirect: true
    )
}

private func sharedMsgIdBeacon(
    id: String,
    island: PopopxMeshIdentity
) throws -> PopopxMeshReplyBeacon {
    try #require(PopopxMeshReplyBeacon(
        beaconId: id,
        relayAddress: "smp://relay.example.invalid",
        queueId: "island-queue",
        islandPublicKey: island.publicKey,
        expiresAt: PopopxMeshReverseClock.millis(
            .now.addingTimeInterval(TimeInterval(PopopxMeshReverseLimits.defaultTTLSeconds))
        )
    ))
}

@Suite("PopopxMeshBridgeSharedMsgId")
struct PopopxMeshBridgeSharedMsgIdTests {

    @Test("The bridge envelope encodes sharedMsgId under the shared_msg_id wire key and round-trips")
    func bridgeEnvelopeRoundTripsSharedMsgId() throws {
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: sharedMsgIdBridgeContactLink))
        let wireId = "wire-shared-msg-0001"
        let envelope = PopopxMeshBridgeEnvelope(
            messageId: "id-envelope-shared",
            packetId: "id-envelope-shared",
            smpHeader: header,
            ciphertext: Data([0x01, 0x02, 0x03, 0x04]),
            sharedMsgId: wireId
        )
        let data = try #require(PopopxMeshBridgeCodec.encode(envelope))
        let json = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        #expect(json["shared_msg_id"] as? String == wireId)

        let decoded = try #require(PopopxMeshBridgeCodec.decode(data))
        #expect(decoded == envelope)
        #expect(decoded.sharedMsgId == wireId)

        // Legacy peers that omit the field still decode with nil.
        let legacy = PopopxMeshBridgeEnvelope(
            messageId: "id-envelope-legacy",
            packetId: "id-envelope-legacy",
            smpHeader: header,
            ciphertext: Data([0x05])
        )
        let legacyData = try #require(PopopxMeshBridgeCodec.encode(legacy))
        let legacyJSON = try #require(try JSONSerialization.jsonObject(with: legacyData) as? [String: Any])
        #expect(legacyJSON["shared_msg_id"] == nil)
        let legacyDecoded = try #require(PopopxMeshBridgeCodec.decode(legacyData))
        #expect(legacyDecoded.sharedMsgId == nil)
    }

    @Test("The mesh envelope JSON nests the attachment's shared_msg_id and round-trips it")
    func meshEnvelopeRoundTripsAttachmentSharedMsgId() throws {
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: sharedMsgIdBridgeContactLink))
        let wireId = "wire-shared-msg-0002"
        let recipientHex = String(repeating: "ab", count: 32)
        let attachment = PopopxMeshSMPBridgeAttachment(
            smpHeader: header,
            ciphertext: Data([0x0a, 0x0b, 0x0c]),
            payloadKind: .text,
            recipientMeshFingerprint: recipientHex,
            sharedMsgId: wireId
        )
        let envelope = PopopxMeshEnvelope.text(
            id: wireId,
            body: "uplink",
            smpBridge: attachment
        )
        let data = try JSONEncoder().encode(envelope)
        let json = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let bridge = try #require(json["smp_bridge"] as? [String: Any])
        #expect(bridge["shared_msg_id"] as? String == wireId)

        let decoded = try JSONDecoder().decode(PopopxMeshEnvelope.self, from: data)
        #expect(decoded.smpBridge?.sharedMsgId == wireId)
        #expect(decoded.smpBridge == attachment)
    }

    @Test("An addressed mesh send with a bridge attachment stamps the wire id into sharedMsgId")
    func addressedBridgeSendStampsWireId() async throws {
        let sandbox = try MeshTestSandbox(label: "shared-msgid-addressed")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let senderIdentity = PopopxMeshIdentity.generate()
        let targetIdentity = PopopxMeshIdentity.generate()
        let hex = targetIdentity.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_501, contactId: 911)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex])
        defer { parts.openLatches() }

        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: sharedMsgIdBridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 911)
        await parts.outbound.setBridgeSealer(senderIdentity)

        let messageId = "id-shared-addressed"
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(911), text: "addressed with wire id")
        )
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))

        let envelope = try #require(await parts.outbound.lastEnvelope)
        #expect(envelope.id == messageId)
        let attachment = try #require(envelope.smpBridge)
        #expect(attachment.sharedMsgId == messageId, "the attachment carries the same wire id the envelope was sent under")
        #expect(attachment.recipientMeshFingerprint == hex)
    }

    @Test("An offline bridge uplift stamps the message id into sharedMsgId")
    func upliftBridgeSendStampsMessageId() async throws {
        let sandbox = try MeshTestSandbox(label: "shared-msgid-uplift")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_502, contactId: 912)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: sharedMsgIdBridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 912)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([sharedMsgIdNeighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try sharedMsgIdBeacon(id: "beacon-shared-msg-0001", island: sender))

        let messageId = "id-shared-uplift"
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(912), text: "uplink with wire id")
        )
        #expect(routed.outcome == .meshBridgeUplifted(recipientMeshPublicKeyHex: hex, replyBeacon: true))

        let broadcast = try #require(await parts.outbound.bridgeBroadcasts.last)
        #expect(broadcast.id == messageId)
        let attachment = try #require(broadcast.smpBridge)
        #expect(attachment.sharedMsgId == messageId)
        #expect(attachment.recipientMeshFingerprint == hex)
    }
}
