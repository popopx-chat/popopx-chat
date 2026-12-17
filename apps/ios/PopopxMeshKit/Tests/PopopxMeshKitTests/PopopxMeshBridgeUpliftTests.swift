//
//  PopopxMeshBridgeUpliftTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The island's way out when the recipient is past the direct range.
//
//  Module 5 used to ask one question offline: is *this recipient* audible inside
//  `peerReachabilityTimeout`? A silent recipient fell through to `parkOrRefuse`, so a phone with a
//  trusted online bridge sitting right next to it still said nothing on any channel — the device run
//  of 2026-12-16 measured exactly that (`predictBluetooth` = `.peerOutOfRange`, zero mesh sends, the
//  reverse registration accepted a second later by the same bridge that was never asked to carry a
//  message). The uplift below is the missing branch, so every one of its doors is pinned here: the two
//  privacy switches, the hop budget, the SMP header, an empty route table, a refused flood, and the
//  addressed path that must stay untouched.
//

import Foundation
@testable import PopopxMeshKit
import Testing

private let bridgeContactLink =
    "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"

/// A route-table entry a broadcast can reach: `hopCount` 0 is a link this radio holds itself.
private func neighbour(_ identity: PopopxMeshIdentity, hopCount: Int = 0, isDirect: Bool = true) -> PopopxMeshPeer {
    PopopxMeshPeer(
        peerID: PopopxMeshPeerID(publicKey: identity.publicKey),
        meshPublicKey: identity.publicKey,
        nickname: "bridge",
        hopCount: hopCount,
        lastSeenAt: .now,
        rssi: nil,
        isDirect: isDirect
    )
}

/// A beacon the island registered with a trusted bridge and has not outlived.
private func liveBeacon(
    id: String = "beacon-uplift-0001",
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

@Suite("PopopxMeshBridgeUplift")
struct PopopxMeshBridgeUpliftTests {

    @Test("Offline with the recipient past range floods the carrier, keeping the id and the sealed beacon")
    func offlineUpliftFloodsTheCarrier() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-flood")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_201, contactId: 901)

        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 901)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        let beacon = try liveBeacon(island: sender)
        await parts.outbound.setReverseReplyBeacon(beacon)

        let messageId = "id-uplift-flood"
        let text = "the island has no internet, the neighbour does"
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(901), text: text)
        )
        #expect(routed.outcome == .meshBridgeUplifted(recipientMeshPublicKeyHex: hex, replyBeacon: true))
        #expect(routed.bluetooth == .peerOutOfRange(peerMeshPublicKeyHex: hex))
        #expect(await router.currentStatus() == .meshOnly(peerMeshPublicKeyHex: hex))

        // Flooded, never addressed: an uplift has no Noise session to the recipient and must not pretend
        // to have one, and the public network is not asked for anything while this phone is offline.
        #expect(await parts.outbound.sent.isEmpty)
        #expect(await parts.core.requests.isEmpty)
        let broadcast = try #require(await parts.outbound.bridgeBroadcasts.last)
        #expect(await parts.outbound.bridgeBroadcasts.count == 1)
        #expect(broadcast.id == messageId, "the same id on every channel is what makes the recipient dedup")
        #expect(broadcast.body == text)
        #expect(broadcast.localMeshOnly == false)
        let attachment = try #require(broadcast.smpBridge)
        #expect(attachment.smpHeader == header)
        #expect(attachment.payloadKind == .text)
        #expect(attachment.ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes)

        // Return path sealed inside the carrier: the recipient's answer has somewhere to come back to.
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: attachment.ciphertext,
            messageId: messageId,
            recipient: recipient
        ))
        #expect(opened.text == text)
        #expect(opened.replyBeacon?.beaconId == beacon.beaconId)
        #expect(opened.replyBeacon?.relayAddress == "smp://relay.example.invalid")

        // Durability, not duplication: a flood arms no ACK guard, so the id also waits for the network.
        #expect(await router.pendingMessageCount == 1)
        #expect(await router.pendingMessages().first?.messageId == messageId)
        #expect(await router.pendingMessages().first?.peerMeshPublicKeyHex == hex)
        #expect(await router.pendingMessages().first?.reason == .noNetwork)
    }

    @Test("The reconnect flush sends the uplifted id over SMP once")
    func upliftedMessageFlushesUnderTheSameId() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-flush")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_202,
            contactId: 902
        )
        // `ackInTime` parks the deadline task: without it the flush's own timer can answer "no ack"
        // before the send's return reaches the router, which re-queues a message SMP already took.
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [], ackInTime: true)
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 902)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0002", island: sender))

        _ = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-flush", target: .contactId(902), text: "carry this")
        )
        #expect(await parts.outbound.bridgeBroadcasts.count == 1)

        await parts.network.setConnected(true)
        let flushed = await router.flushPendingMessagesOnNetworkRestore()
        #expect(flushed == 1)
        #expect(await parts.core.sentMessageIds == ["id-uplift-flush"])
        #expect(await router.pendingMessageCount == 0)
        // The flush is the only public send: the uplift itself never wrote to SMP.
        #expect(await parts.outbound.bridgeBroadcasts.count == 1)
        // And asking twice is not a second copy.
        let second = await router.flushPendingMessagesOnNetworkRestore()
        #expect(second == 0)
        #expect(await parts.core.sentMessageIds == ["id-uplift-flush"])
    }

    @Test("local_mesh_only keeps an out-of-range message home instead of bridging it")
    func localMeshOnlyIntercepts() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-local")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_203, contactId: 903)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 903)
        await parts.core.setLocalMeshOnly(true, contactId: 903)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(island: sender))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-local", target: .contactId(903), text: "stays local")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0,
                "a local-only contact's text must not be sealed for a stranger's relay")
        #expect(await router.pendingMessages().first?.peerMeshPublicKeyHex == hex)
    }

    @Test("allow_anonymous_bridge=0 keeps an out-of-range message home instead of bridging it")
    func anonymousBridgeSwitchOffIntercepts() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-anon")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_204,
            contactId: 904
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 904)
        await parts.core.setAnonymousBridgeAllowed(false)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0004", island: sender))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-anon", target: .contactId(904), text: "no anonymous relay")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)
    }

    @Test("Nobody in range and no registered beacon leaves the queue alone")
    func emptyRoomIntercepts() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-empty")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_205,
            contactId: 905
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 905)
        await parts.outbound.setBridgeSealer(sender)

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-empty", target: .contactId(905), text: "shouting indoors")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)
        // A flood into an empty room would only be queued inside the engine and claimed as a send.
        #expect(await parts.outbound.sent.isEmpty)
    }

    @Test("A live registered beacon is enough: the bridge does not have to be in the route table")
    func beaconAloneUplifts() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-beacon")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_206,
            contactId: 906
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 906)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0006", island: sender))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-beacon", target: .contactId(906), text: "the bridge will hear")
        )
        #expect(routed.outcome == .meshBridgeUplifted(
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex,
            replyBeacon: true
        ))
        #expect(await parts.outbound.bridgeBroadcasts.count == 1)
        let broadcast = try #require(await parts.outbound.bridgeBroadcasts.last)
        let attachment = try #require(broadcast.smpBridge)
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: attachment.ciphertext,
            messageId: "id-uplift-beacon",
            recipient: recipient
        ))
        #expect(opened.replyBeacon?.beaconId == "beacon-uplift-0006")
    }

    @Test("A neighbour with no beacon still carries the text")
    func neighbourWithoutBeaconUplifts() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-nobeacon")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_207,
            contactId: 907
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 907)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-nobeacon", target: .contactId(907), text: "one way is enough")
        )
        #expect(routed.outcome == .meshBridgeUplifted(
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex,
            replyBeacon: false
        ))
        let broadcast = try #require(await parts.outbound.bridgeBroadcasts.last)
        #expect(broadcast.smpBridge != nil)
        let attachment = try #require(broadcast.smpBridge)
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: attachment.ciphertext,
            messageId: "id-uplift-nobeacon",
            recipient: recipient
        ))
        #expect(opened.text == "one way is enough")
        #expect(opened.replyBeacon == nil, "no beacon means no return path, and the carrier says so honestly")
    }

    @Test("A flood the engine refuses falls back to the ordinary offline queue")
    func refusedBroadcastFallsBackToQueue() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-refused")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_208,
            contactId: 908
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 908)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0008", island: sender))
        await parts.outbound.setBridgeBroadcastRefused(true)

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-refused", target: .contactId(908), text: "nothing took it")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await router.pendingMessageCount == 1)
    }

    @Test("A hop budget outside the policy refuses the uplift instead of clamping it")
    func invalidHopTTLRefusesUplift() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-ttl")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_209,
            contactId: 909
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 909)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0009", island: sender))
        await parts.outbound.setBridgeHopTTL(PopopxMeshHopPolicy.maxHopTTL + 1)

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-ttl", target: .contactId(909), text: "budget is out of range")
        )
        // The addressed path downgrades to the default TTL and still sends the text. Here the carrier is
        // the send, so an out-of-range budget means nothing goes out — and the queue keeps the message.
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)
    }

    @Test("No SMP header behind the contact leaves the message in the queue, not on the radio")
    func missingHeaderIntercepts() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-noheader")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_210,
            contactId: 910
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0010", island: sender))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-noheader", target: .contactId(910), text: "no queue to write to")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)
    }

    @Test("A recipient the radio can still hear keeps the addressed send and skips the flood")
    func reachableRecipientIsNotUplifted() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-direct")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_211, contactId: 911)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 911)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0011", island: sender))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-direct", target: .contactId(911), text: "audible peer")
        )
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))
        #expect(routed.bluetooth == .reachable(peerMeshPublicKeyHex: hex))
        #expect(await parts.outbound.sentMessageIds == ["id-uplift-direct"])
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await router.pendingMessageCount == 0)
    }

    @Test("An unbound stranger is refused before the uplift is ever considered")
    func unboundStrangerIsNotUplifted() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-unbound")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0012", island: sender))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-unbound", target: .meshPublicKeyHex(meshTestHex("ee01")), text: "who?")
        )
        #expect(routed.outcome == .refusedUnboundStranger(peerMeshPublicKeyHex: nil))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await router.pendingMessageCount == 0)
    }

    @Test("An offline radio cannot carry an uplift either")
    func radioOffIsNotUplifted() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-radiooff")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_213,
            contactId: 913
        )
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            radio: .poweredOff,
            reachable: []
        )
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 913)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0013", island: sender))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-radiooff", target: .contactId(913), text: "Bluetooth is off")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
    }
}

// MARK: - Who is allowed to take the offline send

/// The composer's decision table asks module 5 the same question the router asks itself at send time.
/// The device run of 2026-12-16 measured what happens when the two disagree: the router had a bridge
/// in reach and a registration the bridge had accepted one second earlier, while the composer handed
/// the draft to the host's SMP line, which queued it. So the table is pinned here, and so is the
/// router's own answer — with no frame on the radio.
@Suite("PopopxBridgeUplinkAdmission")
struct PopopxBridgeUplinkAdmissionTests {

    private let outOfRange = PopopxBluetoothPrediction.peerOutOfRange(peerMeshPublicKeyHex: "aa" + "bb")
    private let reachable = PopopxBluetoothPrediction.reachable(peerMeshPublicKeyHex: "aabb")

    @Test("Only an out-of-range recipient on a phone the path monitor has not connected can uplift")
    func truthTable() {
        #expect(PopopxBridgeUplinkAdmission.takesUplink(
            prediction: outOfRange, networkConnected: false, bridgeUplinkAvailable: true
        ))
        // Not reported yet is the router's own "not connected": an island whose monitor is still
        // silent is still an island, and the queue it would fall into is just as unreachable.
        #expect(PopopxBridgeUplinkAdmission.takesUplink(
            prediction: outOfRange, networkConnected: nil, bridgeUplinkAvailable: true
        ))
    }

    @Test("Online, uncarrier-able, or already reachable stays with the ordinary routes")
    func refusals() {
        #expect(!PopopxBridgeUplinkAdmission.takesUplink(
            prediction: outOfRange, networkConnected: true, bridgeUplinkAvailable: true
        ), "SMP is Scenario A's first leg while the public network works")
        #expect(!PopopxBridgeUplinkAdmission.takesUplink(
            prediction: outOfRange, networkConnected: false, bridgeUplinkAvailable: false
        ), "with nobody to carry the frame the router would only park it")
        for prediction in [reachable,
                           PopopxBluetoothPrediction.radioUnavailable(.poweredOff),
                           PopopxBluetoothPrediction.notBound] {
            #expect(!PopopxBridgeUplinkAdmission.takesUplink(
                prediction: prediction, networkConnected: false, bridgeUplinkAvailable: true
            ))
        }
    }
}

/// `PopopxMessageRouter.bridgeUplinkAvailable` has to answer with the gate `sendBridgeUplift` walks,
/// not with a summary of it: every rig below also performs the send and shows the two agree.
@Suite("PopopxMeshBridgeUpliftAvailability")
struct PopopxMeshBridgeUpliftAvailabilityTests {

    @Test("A neighbour in the route table answers available, and the send really floods")
    func neighbourAnswersAvailable() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-avail-neighbour")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_301, contactId: 921)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 921)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])

        // The question is asked without a message, and it touches nothing: no sealing, no frame.
        #expect(await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: hex, contactId: 921))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)
        #expect(await parts.outbound.bridgeProbes == [hex])

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-avail-neighbour", target: .contactId(921), text: "carry this")
        )
        #expect(routed.outcome == .meshBridgeUplifted(recipientMeshPublicKeyHex: hex, replyBeacon: false))
    }

    @Test("A live beacon with no route-table entry is still an uplink")
    func beaconAloneAnswersAvailable() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-avail-beacon")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_302, contactId: 922)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 922)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setReverseReplyBeacon(try liveBeacon(id: "beacon-uplift-0022", island: sender))

        #expect(await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: hex, contactId: 922))
    }

    @Test("A neighbour in range with no queue to deliver to is not an uplink either")
    func missingHeaderAnswersUnavailable() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-avail-noheader")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_304, contactId: 924)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])

        let available = await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: hex, contactId: 924)
        #expect(!available, "the send path's own next door is the header; the strip must not jump it")
        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-avail-noheader", target: .contactId(924), text: "nowhere to land")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await parts.outbound.bridgeBroadcasts.isEmpty)
    }

    @Test("Every door the send refuses, the answer refuses too")
    func refusalsMatchTheSend() async throws {
        for refusal in [
            (label: "empty", localOnly: false, anonymous: true,
             hopTTL: PopopxMeshHopPolicy.defaultHopTTL, candidates: [] as [PopopxMeshPeer]),
            (label: "localonly", localOnly: true, anonymous: true,
             hopTTL: PopopxMeshHopPolicy.defaultHopTTL, candidates: [neighbour(PopopxMeshIdentity.generate())]),
            (label: "nonymous", localOnly: false, anonymous: false,
             hopTTL: PopopxMeshHopPolicy.defaultHopTTL, candidates: [neighbour(PopopxMeshIdentity.generate())]),
            (label: "badttl", localOnly: false, anonymous: true,
             hopTTL: PopopxMeshHopPolicy.maxHopTTL + 2, candidates: [neighbour(PopopxMeshIdentity.generate())]),
        ] {
            let sandbox = try MeshTestSandbox(label: "uplift-avail-\(refusal.label)")
            defer { sandbox.reset() }
            let store = try sandbox.makeStore()
            let sender = PopopxMeshIdentity.generate()
            let recipient = PopopxMeshIdentity.generate()
            let hex = recipient.meshPublicKeyHex
            try await bindAsContact(store, hex: hex, tempConnId: 3_400, contactId: 930)
            let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
            defer { parts.openLatches() }
            let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
            await parts.core.setBridgeHeader(header, contactId: 930)
            await parts.core.setLocalMeshOnly(refusal.localOnly, contactId: 930)
            await parts.core.setAnonymousBridgeAllowed(refusal.anonymous)
            await parts.outbound.setBridgeSealer(sender)
            await parts.outbound.setBridgeHopTTL(refusal.hopTTL)
            await parts.outbound.setBridgeCandidatePeers(refusal.candidates)

            let available = await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: hex, contactId: 930)
            #expect(!available, "the uplink stays closed for \(refusal.label)")
            let routed = await router.send(
                PopopxOutboundMessage(messageId: "id-avail-\(refusal.label)", target: .contactId(930), text: refusal.label)
            )
            #expect(routed.outcome == .queuedOffline(.peerUnreachable), "\(refusal.label): the send agrees")
            #expect(await parts.outbound.bridgeBroadcasts.isEmpty, "\(refusal.label): nothing reached the radio")
        }
    }

    @Test("Each closed door is named, so an island silence reads as one line in the log")
    func refusalsAreNamed() async throws {
        let cases: [(label: String, localOnly: Bool, anonymous: Bool, hopTTL: Int,
                     candidates: [PopopxMeshPeer], header: Bool, expected: String?)] = [
            ("named-open", false, true, PopopxMeshHopPolicy.defaultHopTTL,
             [neighbour(PopopxMeshIdentity.generate())], true, nil),
            ("named-empty", false, true, PopopxMeshHopPolicy.defaultHopTTL, [], true, "no_bridge_peer"),
            ("named-local", true, true, PopopxMeshHopPolicy.defaultHopTTL,
             [neighbour(PopopxMeshIdentity.generate())], true, "local_mesh_only"),
            ("named-anon", false, false, PopopxMeshHopPolicy.defaultHopTTL,
             [neighbour(PopopxMeshIdentity.generate())], true, "allow_anonymous_bridge_off"),
            ("named-ttl", false, true, PopopxMeshHopPolicy.maxHopTTL + 2,
             [neighbour(PopopxMeshIdentity.generate())], true, "hop_ttl_\(PopopxMeshHopPolicy.maxHopTTL + 2)"),
            ("named-header", false, true, PopopxMeshHopPolicy.defaultHopTTL,
             [neighbour(PopopxMeshIdentity.generate())], false, "no_smp_header"),
        ]
        for item in cases {
            let sandbox = try MeshTestSandbox(label: "uplift-\(item.label)")
            defer { sandbox.reset() }
            let store = try sandbox.makeStore()
            let sender = PopopxMeshIdentity.generate()
            let recipient = PopopxMeshIdentity.generate()
            let hex = recipient.meshPublicKeyHex
            try await bindAsContact(store, hex: hex, tempConnId: 3_410, contactId: 940)
            let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
            defer { parts.openLatches() }
            if item.header {
                let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
                await parts.core.setBridgeHeader(header, contactId: 940)
            }
            await parts.core.setLocalMeshOnly(item.localOnly, contactId: 940)
            await parts.core.setAnonymousBridgeAllowed(item.anonymous)
            await parts.outbound.setBridgeSealer(sender)
            await parts.outbound.setBridgeHopTTL(item.hopTTL)
            await parts.outbound.setBridgeCandidatePeers(item.candidates)

            #expect(await router.bridgeUplinkRefusal(peerMeshPublicKeyHex: hex, contactId: 940) == item.expected,
                    "\(item.label): the door that shut is named")
            // The yes/no the composer reads cannot disagree with the name.
            #expect(await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: hex, contactId: 940)
                    == (item.expected == nil), "\(item.label): available iff nothing shut")
            #expect(await parts.outbound.bridgeBroadcasts.isEmpty, "naming the door sends nothing")
        }
        let sandbox = try MeshTestSandbox(label: "uplift-named-blank")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        #expect(await router.bridgeUplinkRefusal(peerMeshPublicKeyHex: "", contactId: 940) == "no_key")
    }

    @Test("An unknown contact id is resolved from the binding table, and a stranger's key is not uplifted")
    func resolvesContactIdAndRefusesUnknown() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-avail-resolve")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_303, contactId: 923)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 923)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])

        #expect(await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: hex, contactId: nil))
        // A key this phone has never bound has no queue to reach and no header to seal.
        let stranger = await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: meshTestHex("ee02"), contactId: nil)
        #expect(!stranger)
        let blank = await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: "", contactId: 923)
        #expect(!blank)
    }

    @Test("An accepted bridged_ack clears the pending queue and advances queued → sent → delivered")
    func bridgedAckAdvancesOptimisticLedger() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-ack-optimistic")
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let fileURL = directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        let outbox = PopopxMeshOptimisticOutbox(fileURL: fileURL)
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_403, contactId: 943)
        let hub = PopopxMeshEventHub()
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            optimisticOutbox: outbox,
            eventHub: hub
        )
        defer { parts.openLatches() }
        await router.start()
        try await withTeardown {
            let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
            await parts.core.setBridgeHeader(header, contactId: 943)
            await parts.outbound.setBridgeSealer(sender)
            await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
            await parts.outbound.setReverseReplyBeacon(try liveBeacon(island: sender))

            let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
            let messageId = "id-uplift-ack"
            let text = "relay takes it"
            _ = try outbox.append(
                PopopxMeshOptimisticEntry(
                    messageId: messageId,
                    contactId: 943,
                    text: text,
                    localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 9),
                    createdAtMs: nowMs,
                    updatedAtMs: nowMs
                ),
                nowMs: nowMs
            )
            let routed = await router.send(
                PopopxOutboundMessage(messageId: messageId, target: .contactId(943), text: text)
            )
            #expect(routed.outcome == .meshBridgeUplifted(recipientMeshPublicKeyHex: hex, replyBeacon: true))
            // Flooded but not yet accepted: the entry keeps its clock and the SMP retry entry stays.
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .queued)
            #expect(await router.pendingMessageCount == 1)

            // A refusal is not a receipt: both the queue entry and the clock stay.
            await hub.publish(.bridgedAck(PopopxMeshBridgedAck(messageId: messageId, accepted: false, reason: "busy")))
            try await Task.sleep(nanoseconds: 30_000_000)
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .queued)
            #expect(await router.pendingMessageCount == 1)

            // The relay accepted the handoff: single tick and no pending SMP retry.
            await hub.publish(.bridgedAck(PopopxMeshBridgedAck(
                messageId: messageId, accepted: true, relayReference: "ref-1"
            )))
            try await settled {
                let phase = try? outbox.entries(nowMs: nowMs).first?.phase
                let pending = await router.pendingMessageCount
                return phase == .sent && pending == 0
            }
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .sent)
            #expect(await router.pendingMessageCount == 0)

            // Reload keeps single tick.
            let reloaded = PopopxMeshOptimisticOutbox(fileURL: fileURL)
            #expect(try reloaded.entries(nowMs: nowMs).first?.phase == .sent)

            // A network restore with the queue already cleared has nothing to send over SMP.
            await parts.network.setConnected(true)
            #expect(await router.flushPendingMessagesOnNetworkRestore() == 0)
            #expect(await parts.core.flushRequests.isEmpty)
            #expect(await parts.core.sentMessageIds.isEmpty)

            // The reverse bridge relays the far end's end-to-end receipt: double tick, persisted.
            await router.recordRemoteDeliveryReceipt(messageId: messageId)
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .delivered)
            let reloadedDelivered = PopopxMeshOptimisticOutbox(fileURL: fileURL)
            #expect(try reloadedDelivered.entries(nowMs: nowMs).first?.phase == .delivered)
        } teardown: {
            await router.stop()
        }
    }
}
