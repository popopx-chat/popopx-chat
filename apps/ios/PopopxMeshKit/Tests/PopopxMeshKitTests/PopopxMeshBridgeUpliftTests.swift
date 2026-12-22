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

    @Test("A verified face-to-face key resolves a fingerprint-only contact and uplifts with no radio sighting")
    func verifiedKeyResolvesFingerprintOnlyContactAndUplifts() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-verified")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let hex = recipient.meshPublicKeyHex
        try await store.bindFingerprint(
            contactId: 903,
            meshFingerprintHex: recipient.meshFingerprintHex,
            nickname: "FaceToFace"
        )
        #expect(await store.meshPublicKeyHexes(forContactId: 903).isEmpty, "the registration left only mesh_fp")

        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-uplift-verified-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let verified = PopopxMeshVerifiedPeersStore(
            fileURL: directory.appendingPathComponent(PopopxMeshVerifiedPeersStore.fileName)
        )
        let hub = PopopxMeshEventHub()
        let monitor = BluetoothHealthMonitor(config: PopopxMeshConfig(), hub: hub)
        await monitor.start()
        await hub.publish(.bluetoothState(.poweredOn))
        let radioDeadline = Date().addingTimeInterval(2)
        while Date() < radioDeadline {
            if await monitor.currentRadioState == .poweredOn { break }
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        #expect(await monitor.currentRadioState == .poweredOn)
        let judge = PopopxBluetoothHealthJudge(monitor: monitor, verifiedPeers: verified)
        #expect(await judge.observedMeshPublicKeyHexes().isEmpty, "the radio has heard nobody")

        let core = FakeSMPCore()
        let outbound = FakeOutbound()
        let network = FakeConnectivity()
        await network.setConnected(false)
        let router = PopopxMessageRouter(
            core: core,
            outbound: outbound,
            network: network,
            health: judge,
            store: store,
            deduplicator: PopopxMeshDeduplicator(),
            sharedDeduplicator: .inMemory(),
            clock: PopopxRoutingClock(date: { Date.now }, delay: { _ in })
        )
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await core.setBridgeHeader(header, contactId: 903)
        await outbound.setBridgeSealer(sender)
        await outbound.setBridgeCandidatePeers([neighbour(bridge)])

        // The pairing recorded the key on both sides before the radio ever hears the friend.
        await verified.record(meshPublicKeyHex: hex)
        #expect(await judge.observedMeshPublicKeyHexes() == [hex])
        #expect(await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: hex, contactId: 903))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-uplift-verified", target: .contactId(903), text: "face to face, then offline")
        )
        await monitor.stop()
        #expect(routed.outcome == .meshBridgeUplifted(recipientMeshPublicKeyHex: hex, replyBeacon: false))
        #expect(routed.bluetooth == .peerOutOfRange(peerMeshPublicKeyHex: hex))
        #expect(await store.mapping(forMeshPublicKeyHex: hex)?.contactId == 903)
        #expect(await store.meshPublicKeyHexes(forContactId: 903) == [hex])
        #expect(await outbound.bridgeBroadcasts.count == 1)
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

@Suite("PopopxMeshBridgeDeliveryReceipt")
struct PopopxMeshBridgeDeliveryReceiptTests {

    @Test("PPXBRG1_ACK round-trips the acked_message_id wire field and is filtered as carrier text")
    func bridgeDeliveryAckWireShape() throws {
        #expect(PopopxMeshBridgeDeliveryAck.wirePrefix == "PPXBRG1_ACK:")
        let ack = try #require(PopopxMeshBridgeDeliveryAck(ackedMessageId: "bridge-ack-msg-0001"))
        let text = try #require(ack.encodedText())
        #expect(text.hasPrefix("PPXBRG1_ACK:"))
        #expect(PopopxMeshWireText.isCarrierText(text))
        #expect(PopopxMeshWireText.isCarrierText("  \(text)  \n"))
        #expect(PopopxMeshBridgeDeliveryAck.decode(text) == ack)
        #expect(PopopxMeshBridgeCarrier.decode(text) == nil, "the receipt prefix is not a carrier")

        // The wire JSON names the field `acked_message_id` in sorted key order; the Android end
        // parses the same token, so the literal bytes are pinned.
        let payload = String(text.dropFirst(PopopxMeshBridgeDeliveryAck.wirePrefix.count))
        let data = try #require(PopopxMeshReverseCodec.decodeBase64URL(payload))
        let json = try #require(String(data: data, encoding: .utf8))
        #expect(json == #"{"acked_message_id":"bridge-ack-msg-0001","v":1}"#)

        #expect(PopopxMeshBridgeDeliveryAck(ackedMessageId: "   ") == nil)
        #expect(PopopxMeshBridgeDeliveryAck.decode("PPXBRG1_ACK:") == nil)
        #expect(PopopxMeshBridgeDeliveryAck.decode("PPXBRG1_ACK:not-base64!!") == nil)
        #expect(PopopxMeshBridgeDeliveryAck.decode("PPXREV1_ACK:AAAA") == nil)
        #expect(PopopxMeshBridgeDeliveryAck.decode("  \(text)") == nil, "an untrimmed frame is not a wire frame")
        let oversized = "PPXBRG1_ACK:" + String(
            repeating: "A",
            count: PopopxMeshReverseLimits.maxAckTextBytes
        )
        #expect(PopopxMeshBridgeDeliveryAck.decode(oversized) == nil)
    }

    @Test("PPXBRG1_ACK parses the Android base64url KATs and a raw UTF-8 JSON payload")
    func bridgeDeliveryAckAcceptsBothPayloadEncodings() throws {
        let kat = try #require(PopopxMeshBridgeDeliveryAck.decode(
            "PPXBRG1_ACK:eyJhY2tlZF9tZXNzYWdlX2lkIjoiYnJpZGdlLWFjay1tc2ctMDAwMSIsInYiOjF9"
        ))
        #expect(kat.v == 1)
        #expect(kat.ackedMessageId == "bridge-ack-msg-0001")
        // Android escapes `/` as `\/`; the unpadded base64url bytes are identical on both ends.
        let slashText = "PPXBRG1_ACK:eyJhY2tlZF9tZXNzYWdlX2lkIjoibXNnXC93aXRoXC9zbGFzaCIsInYiOjF9"
        let slashKat = try #require(PopopxMeshBridgeDeliveryAck.decode(slashText))
        #expect(slashKat.ackedMessageId == "msg/with/slash")
        #expect(slashKat.encodedText() == slashText)

        // A raw UTF-8 JSON payload decodes the same way and stays filtered as carrier text.
        let rawText = #"PPXBRG1_ACK:{"acked_message_id":"raw-json-msg-0001","v":1}"#
        let raw = try #require(PopopxMeshBridgeDeliveryAck.decode(rawText))
        #expect(raw.ackedMessageId == "raw-json-msg-0001")
        #expect(PopopxMeshWireText.isCarrierText(rawText))
        #expect(PopopxMeshBridgeDeliveryAck.decode(
            #"PPXBRG1_ACK:{"acked_message_id":"slash\/msg","v":1}"#
        )?.ackedMessageId == "slash/msg")

        #expect(PopopxMeshBridgeDeliveryAck.decode(#"PPXBRG1_ACK:{"acked_message_id":"m","v":2}"#) == nil)
        #expect(PopopxMeshBridgeDeliveryAck.decode(#"PPXBRG1_ACK:{"acked_message_id":"m"}"#) == nil)
        #expect(PopopxMeshBridgeDeliveryAck.decode(#"PPXBRG1_ACK:{"v":1}"#) == nil)
        #expect(PopopxMeshBridgeDeliveryAck.decode(#"PPXBRG1_ACK:{"acked_message_id":"m","v":1} trailing"#) == nil)
    }

    @Test("A remote receiver with a live reply_beacon builds the PPXBRG1_ACK that answers the carrier")
    func remoteReceiverBuildsDeliveryReceipt() throws {
        let island = PopopxMeshIdentity.generate()
        let sender = PopopxMeshIdentity.generate()
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-receipt-0001",
            relayAddress: "smp://relay.example.invalid",
            queueId: "island-queue",
            islandPublicKey: island.publicKey,
            expiresAt: PopopxMeshReverseClock.millis(now.addingTimeInterval(600))
        ))
        let messageId = "bridge-receipt-msg-0001"
        let sealed = try #require(PopopxMeshBridgeCrypto.sealPayload(
            messageId: messageId,
            text: "reply through the bridge",
            replyBeacon: beacon,
            sender: sender,
            recipientMeshPublicKeyHex: island.meshPublicKeyHex
        ))
        let carrier = try #require(PopopxMeshBridgeCarrier(messageId: messageId, ciphertext: sealed))
        let carrierText = try #require(carrier.encodedText())
        let decodedCarrier = try #require(PopopxMeshBridgeCarrier.decode(carrierText))
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: decodedCarrier.ciphertext,
            messageId: decodedCarrier.messageId,
            recipient: island
        ))
        let receipt = try #require(PopopxMeshBridgeDeliveryReceipt(
            carrier: decodedCarrier,
            replyBeacon: opened.replyBeacon,
            now: now
        ))
        #expect(receipt.ack.ackedMessageId == messageId)
        #expect(PopopxMeshBridgeDeliveryAck.decode(receipt.ackText) == receipt.ack)
        #expect(receipt.ackText.hasPrefix(PopopxMeshBridgeDeliveryAck.wirePrefix))
        #expect(receipt.beacon == beacon)
        #expect(receipt.deliveryHeader.relayAddress == "smp://relay.example.invalid")
        #expect(receipt.deliveryHeader.recipientKey == "island-queue")
        #expect(receipt.deliveryHeader.queueID == "island-queue")

        // A beacon past its expiry, or a carrier that never carried one, has no way home.
        #expect(PopopxMeshBridgeDeliveryReceipt(
            carrier: decodedCarrier,
            replyBeacon: opened.replyBeacon,
            now: now.addingTimeInterval(601)
        ) == nil)
        #expect(PopopxMeshBridgeDeliveryReceipt(
            carrier: decodedCarrier,
            replyBeacon: nil,
            now: now
        ) == nil)
    }

    @Test("A PPXBRG1_ACK arriving over Bluetooth moves sent → delivered in place and survives reload")
    func bridgeDeliveryReceiptAdvancesOptimisticLedger() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-receipt-optimistic")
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
        try await bindAsContact(store, hex: hex, tempConnId: 3_405, contactId: 945)
        let hub = PopopxMeshEventHub()
        let phases = OptimisticPhaseLog()
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            optimisticOutbox: outbox,
            eventHub: hub,
            onOptimisticPhase: { messageId, phase in phases.append(messageId, phase) }
        )
        defer { parts.openLatches() }
        await router.start()
        try await withTeardown {
            let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
            await parts.core.setBridgeHeader(header, contactId: 945)
            await parts.outbound.setBridgeSealer(sender)
            await parts.outbound.setBridgeCandidatePeers([neighbour(bridge)])
            await parts.outbound.setReverseReplyBeacon(try liveBeacon(island: sender))

            let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
            let messageId = "id-uplift-receipt"
            let text = "relay took it, far end stored it"
            _ = try outbox.append(
                PopopxMeshOptimisticEntry(
                    messageId: messageId,
                    contactId: 945,
                    text: text,
                    localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 11),
                    createdAtMs: nowMs,
                    updatedAtMs: nowMs
                ),
                nowMs: nowMs
            )
            let routed = await router.send(
                PopopxOutboundMessage(messageId: messageId, target: .contactId(945), text: text)
            )
            #expect(routed.outcome == .meshBridgeUplifted(recipientMeshPublicKeyHex: hex, replyBeacon: true))
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .queued)

            // The bridge node took the handoff: the clock becomes the single tick.
            await hub.publish(.bridgedAck(PopopxMeshBridgedAck(
                messageId: messageId, accepted: true, relayReference: "ref-2"
            )))
            try await settled {
                let phase = try? outbox.entries(nowMs: nowMs).first?.phase
                return phase == .sent
            }
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .sent)

            // The far end's receipt comes back over Bluetooth as a PPXBRG1_ACK text frame.
            let ackText = try #require(PopopxMeshBridgeDeliveryAck(ackedMessageId: messageId)?.encodedText())
            await hub.publish(.inbound(PopopxMeshInbound(
                messageId: "ack-event-1",
                sender: PopopxMeshPeerID(publicKey: bridge.publicKey),
                senderMeshPublicKey: bridge.publicKey,
                recipient: nil,
                hopCount: 0,
                isBroadcast: false,
                receivedAt: .now,
                body: .text(ackText)
            )))
            // The ledger write and the host repaint hook are two steps, not one: wait for both, or
            // the hook log can be read in between.
            try await settled {
                let phase = try? outbox.entries(nowMs: nowMs).first?.phase
                return phase == .delivered && phases.all.count == 2
            }
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .delivered)
            #expect(phases.all.map(\.messageId) == [messageId, messageId])
            #expect(phases.all.map(\.phase) == [.sent, .delivered])

            // Reload keeps the double tick, and a repeated frame cannot move it again.
            let reloaded = PopopxMeshOptimisticOutbox(fileURL: fileURL)
            #expect(try reloaded.entries(nowMs: nowMs).first?.phase == .delivered)
            #expect(await router.recordBridgeDeliveryReceipt(text: ackText) == false)
            #expect(try !reloaded.note(.sent, messageId: messageId, nowMs: nowMs))
        } teardown: {
            await router.stop()
        }
    }

    @Test("A reverse reply advances earlier single-tick sends of that chat, never later ones or other chats")
    func reverseReplyAdvancesEarlierOptimisticEntries() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-reverse-reply")
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let fileURL = directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        let outbox = PopopxMeshOptimisticOutbox(fileURL: fileURL)
        let store = try sandbox.makeStore()
        let phases = OptimisticPhaseLog()
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            optimisticOutbox: outbox,
            onOptimisticPhase: { messageId, phase in phases.append(messageId, phase) }
        )
        defer { parts.openLatches() }
        await router.start()
        try await withTeardown {
            let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
            let replyAt = nowMs + 5_000
            func entry(
                _ id: String,
                contact: Int64,
                at createdAtMs: Int64,
                phase: PopopxMeshOptimisticPhase
            ) -> PopopxMeshOptimisticEntry {
                PopopxMeshOptimisticEntry(
                    messageId: id,
                    contactId: contact,
                    text: "text of \(id)",
                    localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: createdAtMs, tail: 2),
                    createdAtMs: createdAtMs,
                    phase: phase,
                    updatedAtMs: createdAtMs
                )
            }
            _ = try outbox.append(entry("early-sent", contact: 946, at: replyAt - 3_000, phase: .sent), nowMs: nowMs)
            _ = try outbox.append(entry("early-queued", contact: 946, at: replyAt - 2_000, phase: .queued), nowMs: nowMs)
            _ = try outbox.append(entry("same-ms-sent", contact: 946, at: replyAt, phase: .sent), nowMs: nowMs)
            _ = try outbox.append(entry("late-sent", contact: 946, at: replyAt + 1_000, phase: .sent), nowMs: nowMs)
            _ = try outbox.append(entry("other-chat", contact: 947, at: replyAt - 3_000, phase: .sent), nowMs: nowMs)

            let advanced = await router.recordReverseReplyDelivery(contactId: 946, upToMs: replyAt)
            #expect(advanced == 1)
            #expect(phases.all.map(\.messageId) == ["early-sent"])
            #expect(phases.all.map(\.phase) == [.delivered])
            let entries = try outbox.entries(nowMs: nowMs)
            func phase(_ id: String) -> PopopxMeshOptimisticPhase? {
                entries.first(where: { $0.messageId == id })?.phase
            }
            #expect(phase("early-sent") == .delivered)
            #expect(phase("early-queued") == .queued, "only single-tick sends are implied delivered")
            #expect(phase("same-ms-sent") == .sent, "only sends strictly earlier than the reply are implied")
            #expect(phase("late-sent") == .sent)
            #expect(phase("other-chat") == .sent)
            let reloaded = PopopxMeshOptimisticOutbox(fileURL: fileURL)
            #expect(try reloaded.entries(nowMs: nowMs).first(where: { $0.messageId == "early-sent" })?.phase == .delivered)
        } teardown: {
            await router.stop()
        }
    }

    @Test("A short-link reply beacon misses local links and falls back to the inbound relay contact for PPXBRG1_ACK")
    func deliveryReceiptFallsBackToInboundRelayContact() async throws {
        let island = PopopxMeshIdentity.generate()
        let sender = PopopxMeshIdentity.generate()
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let shortLink = "https://relay.popopx.chat/a#" + String(repeating: "A", count: 43)
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-short-receipt-0001",
            relayAddress: "smp://relay.popopx.chat",
            queueId: shortLink,
            islandPublicKey: island.publicKey,
            expiresAt: PopopxMeshReverseClock.millis(now.addingTimeInterval(600))
        ))
        let messageId = "bridge-short-receipt-msg-0001"
        let sealed = try #require(PopopxMeshBridgeCrypto.sealPayload(
            messageId: messageId,
            text: "short link home",
            replyBeacon: beacon,
            sender: sender,
            recipientMeshPublicKeyHex: island.meshPublicKeyHex
        ))
        let carrier = try #require(PopopxMeshBridgeCarrier(messageId: messageId, ciphertext: sealed))
        let header = try #require(beacon.deliveryHeader)
        #expect(header.relayAddress == "smp://relay.popopx.chat")
        #expect(header.queueID == shortLink)

        // The receiver's stored link for this relay node is the full link, so header lookup misses.
        let storedFullLink =
            "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.popopx.chat%2Fqueue-target"
        #expect(!PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(
            contactLink: storedFullLink,
            header: header
        ))

        actor ReceiptProbe {
            private(set) var sent: [(text: String, contactId: Int64)] = []
            private(set) var cleaned: [(contactId: Int64, itemIds: [Int64])] = []
            private(set) var kept: [Int64] = []
            private(set) var resolveCalls = 0
            private(set) var failSend = false
            private(set) var resolved: Int64?

            func setResolved(_ id: Int64?) { resolved = id }
            func setFailSend(_ fail: Bool) { failSend = fail }
            func resolve() -> Int64? {
                resolveCalls += 1
                return resolved
            }
            func send(_ text: String, _ contactId: Int64) -> [Int64]? {
                if failSend { return nil }
                sent.append((text, contactId))
                return [7_001]
            }
            func cleanup(_ contactId: Int64, _ itemIds: [Int64]) {
                cleaned.append((contactId, itemIds))
            }
        }

        // No header match, but the inbound relay contact is known: the receipt still goes out.
        let fallbackProbe = ReceiptProbe()
        let fallbackOutcome = await PopopxMeshBridgeReceiptSender.send(
            carrier: carrier,
            replyBeacon: beacon,
            fallbackRelayContactId: 5,
            now: now,
            resolveContactId: { _ in await fallbackProbe.resolve() },
            send: { text, contactId in await fallbackProbe.send(text, contactId) },
            cleanup: { contactId, itemIds in await fallbackProbe.cleanup(contactId, itemIds) }
        )
        guard case let .sent(relayContactId, viaFallback, textBytes) = fallbackOutcome else {
            Issue.record("expected sent, got \(fallbackOutcome)")
            return
        }
        #expect(relayContactId == 5)
        #expect(viaFallback)
        let sent = await fallbackProbe.sent
        #expect(sent.count == 1)
        #expect(sent.first?.contactId == 5)
        let sentText = try #require(sent.first?.text)
        let ack = try #require(PopopxMeshBridgeDeliveryAck.decode(sentText))
        #expect(ack.ackedMessageId == messageId)
        #expect(textBytes == sentText.utf8.count)
        #expect(await fallbackProbe.cleaned.first?.contactId == 5)
        #expect(await fallbackProbe.cleaned.first?.itemIds == [7_001])

        // Without a fallback the miss is still reported as no relay contact.
        let missingProbe = ReceiptProbe()
        let missingOutcome = await PopopxMeshBridgeReceiptSender.send(
            carrier: carrier,
            replyBeacon: beacon,
            now: now,
            resolveContactId: { _ in await missingProbe.resolve() },
            send: { text, contactId in await missingProbe.send(text, contactId) },
            cleanup: { contactId, itemIds in await missingProbe.cleanup(contactId, itemIds) }
        )
        #expect(missingOutcome == .noRelayContact)
        #expect(await missingProbe.sent.isEmpty)

        // A header hit wins over the fallback, and the fallback is not marked as used.
        let resolvedProbe = ReceiptProbe()
        await resolvedProbe.setResolved(12)
        let resolvedOutcome = await PopopxMeshBridgeReceiptSender.send(
            carrier: carrier,
            replyBeacon: beacon,
            fallbackRelayContactId: 5,
            now: now,
            resolveContactId: { _ in await resolvedProbe.resolve() },
            send: { text, contactId in await resolvedProbe.send(text, contactId) },
            cleanup: { contactId, itemIds in await resolvedProbe.cleanup(contactId, itemIds) }
        )
        guard case let .sent(resolvedContact, resolvedViaFallback, _) = resolvedOutcome else {
            Issue.record("expected sent, got \(resolvedOutcome)")
            return
        }
        #expect(resolvedContact == 12)
        #expect(!resolvedViaFallback)

        // A failed send reports the contact and does not clean up.
        let failingProbe = ReceiptProbe()
        await failingProbe.setFailSend(true)
        let failingOutcome = await PopopxMeshBridgeReceiptSender.send(
            carrier: carrier,
            replyBeacon: beacon,
            fallbackRelayContactId: 5,
            now: now,
            resolveContactId: { _ in await failingProbe.resolve() },
            send: { text, contactId in await failingProbe.send(text, contactId) },
            cleanup: { contactId, itemIds in await failingProbe.cleanup(contactId, itemIds) }
        )
        #expect(failingOutcome == .sendFailed(relayContactId: 5))
        #expect(await failingProbe.cleaned.isEmpty)

        // An expired beacon never reaches the resolver.
        let expiredProbe = ReceiptProbe()
        let expiredOutcome = await PopopxMeshBridgeReceiptSender.send(
            carrier: carrier,
            replyBeacon: beacon,
            fallbackRelayContactId: 5,
            now: now.addingTimeInterval(601),
            resolveContactId: { _ in await expiredProbe.resolve() },
            send: { text, contactId in await expiredProbe.send(text, contactId) },
            cleanup: { contactId, itemIds in await expiredProbe.cleanup(contactId, itemIds) }
        )
        #expect(expiredOutcome == .skippedNoLiveBeacon)
        #expect(await expiredProbe.resolveCalls == 0)
    }

    @Test("Short-link header matching normalizes the key and rejects cross-shape links")
    func shortLinkHeaderNormalization() throws {
        let shortLink = "https://relay.popopx.chat/a#" + String(repeating: "A", count: 43)
        let shortHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: shortLink))
        #expect(shortHeader.queueID == nil)
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-normalize-0001",
            relayAddress: "smp://relay.popopx.chat",
            queueId: shortLink,
            islandPublicKey: PopopxMeshIdentity.generate().publicKey,
            expiresAt: PopopxMeshReverseClock.millis(.now.addingTimeInterval(600))
        ))
        let beaconHeader = try #require(beacon.deliveryHeader)

        #expect(PopopxMeshBridgeHeaderBuilder.normalizedShortLinkKey(shortLink) == "smp://relay.popopx.chat#" + String(repeating: "A", count: 43))
        #expect(PopopxMeshBridgeHeaderBuilder.normalizedShortLinkKey(shortLink + "?v=1") == PopopxMeshBridgeHeaderBuilder.normalizedShortLinkKey(shortLink))
        #expect(PopopxMeshBridgeHeaderBuilder.normalizedShortLinkKey("smp://relay.popopx.chat#abc") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.normalizedShortLinkKey("") == nil)

        // Short link matches its own header and the beacon header, even when a query differs.
        #expect(PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: shortLink, header: shortHeader))
        #expect(PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: shortLink + "?v=1", header: beaconHeader))
        #expect(PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: shortLink + "?v=1", header: shortHeader))

        // A short link and a full link to the same host still differ in relay shape.
        let otherHostLink = "https://other.popopx.chat/a#" + String(repeating: "A", count: 43)
        #expect(!PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: otherHostLink, header: beaconHeader))
        let storedFullLink =
            "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.popopx.chat%2Fqueue-target"
        #expect(!PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: storedFullLink, header: beaconHeader))
        #expect(!PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: shortLink, header: try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: storedFullLink))))

        // Full-link matching stays exact on relay address and queue id.
        let fullHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        #expect(PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: bridgeContactLink, header: fullHeader))
        #expect(!PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(
            contactLink: "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-other",
            header: fullHeader
        ))
        #expect(!PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(contactLink: "", header: fullHeader))
    }
}

/// The refusal line's counts and `bridgeCandidatePeers()` share `PopopxMeshBridgeCandidateFilter`, and
/// a granted anonymous beacon is the stranger-relay fallback the host's `outboundReplyBeacon(friend)`
/// reads — the two facts that turned `bridge uplink refused reason=no_bridge_peer` into a blind spot.
@Suite("PopopxMeshBridgeUplinkDiagnostics")
struct PopopxMeshBridgeUplinkDiagnosticsTests {

    @Test("The candidate filter and the diagnostics fold one route table with one rule")
    func candidateFilterAndDiagnosticsShareOneRule() throws {
        let keyless = PopopxMeshIdentity.generate()
        let tooFar = PopopxMeshIdentity.generate()
        let relay = PopopxMeshIdentity.generate()
        let direct = PopopxMeshIdentity.generate()
        let peers: [PopopxMeshPeer] = [
            PopopxMeshPeer(
                peerID: PopopxMeshPeerID(publicKey: keyless.publicKey),
                meshPublicKey: nil,
                nickname: "keyless",
                hopCount: 0,
                lastSeenAt: .now,
                rssi: nil,
                isDirect: false
            ),
            neighbour(tooFar, hopCount: PopopxMeshHopPolicy.maxHopTTL + 1, isDirect: false),
            neighbour(relay, hopCount: 2, isDirect: false),
            neighbour(direct, hopCount: 0, isDirect: true),
        ]

        let candidates = PopopxMeshBridgeCandidateFilter.candidates(from: peers)
        #expect(candidates.map(\.peerID) == [
            PopopxMeshPeerID(publicKey: direct.publicKey),
            PopopxMeshPeerID(publicKey: relay.publicKey),
        ], "admitted only: a direct link first, then the shorter chain")

        let summary = PopopxMeshBridgeUplinkDiagnostics.summarize(
            engineMounted: true,
            fuseOn: true,
            networkOnline: false,
            peers: peers,
            anonymousBeaconsCount: 1,
            anonymousGrantsCount: 1,
            friendBeaconsCount: 0
        )
        #expect(summary.peersCount == peers.count)
        #expect(summary.candidatesCount == candidates.count)
        #expect(summary.droppedNoKeyCount == 1)
        #expect(summary.droppedHopCount == 1)
        #expect(summary.directCount == 1)
        #expect(summary.anonymousBeaconsCount == 1)
        #expect(summary.anonymousGrantsCount == 1)

        let fields = summary.logFields
        for token in [
            "peers_count=4", "candidates=2", "dropped_nokey=1", "dropped_hop=1", "direct=1",
            "anonymous_beacons_count=1", "anonymous_grants=1", "friend_beacons_count=0",
            "engine_mounted=1", "fuse_on=1", "network_online=0",
        ] {
            #expect(fields.contains(token), "the refusal line names \(token)")
        }
    }

    @Test("A stranger relay's grant answers the uplink for a friend's key with no route-table peer")
    func strangerRelayGrantImmediatelyAnswersTheUplink() async throws {
        let sandbox = try MeshTestSandbox(label: "uplift-grant-stranger")
        defer { sandbox.reset() }
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let startMs = PopopxMeshReverseClock.millis(start)
        let islandIdentity = PopopxMeshIdentity.generate()
        let strangerRelay = PopopxMeshIdentity.generate()
        let friend = PopopxMeshIdentity.generate()
        let friendHex = friend.meshPublicKeyHex
        let store = try sandbox.makeStore()
        try await bindAsContact(store, hex: friendHex, tempConnId: 3_420, contactId: 945)

        // The stranger relay itself passes the candidate filter the moment it is in the route table.
        #expect(PopopxMeshBridgeCandidateFilter.admits(neighbour(strangerRelay, hopCount: 1, isDirect: false)))

        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { start },
            beaconIDProvider: { "beacon-uplift-grant" },
            nonceProvider: { Data(repeating: 0x77, count: 16) },
            ttlSeconds: 600
        )
        let bundle = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: strangerRelay.meshPublicKeyHex,
            islandIdentity: islandIdentity,
            ttlSec: 600,
            now: start
        ).get()
        #expect(await ledger.grantedCount(now: start) == 0)
        #expect(await ledger.replyBeacon(forBridgeMeshPublicKeyHex: friendHex, now: start) == nil)

        // PPXREV1_REG_ACK arrives from the stranger; accepting it is all the island does.
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: bundle.beaconId,
            relayAddress: "smp://relay.example.invalid",
            queueId: "island-queue",
            islandPublicKey: islandIdentity.publicKey,
            expiresAt: startMs + 600_000
        ))
        let grant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: islandIdentity.publicKey,
            replyBeacon: beacon,
            issuedAt: startMs
        ))
        let accepted = try await ledger.acceptGrant(
            try #require(grant.encodedText()),
            fromBridgeMeshPublicKeyHex: strangerRelay.meshPublicKeyHex,
            now: start
        ).get()
        #expect(accepted == beacon)
        #expect(await ledger.grantedCount(now: start) == 1)

        // What PopopxMeshReverseHost.outboundReplyBeacon(friendHex) hands the router: the friend's own
        // key was never registered, and the granted stranger entry still answers for it.
        let outboundBeacon = await ledger.replyBeacon(forBridgeMeshPublicKeyHex: friendHex, now: start)
        #expect(outboundBeacon == beacon)

        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: bridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: 945)
        await parts.outbound.setBridgeSealer(islandIdentity)
        await parts.outbound.setBridgeCandidatePeers([])
        await parts.outbound.setBridgeUplinkDiagnostics(PopopxMeshBridgeUplinkDiagnostics(
            engineMounted: true,
            fuseOn: true,
            networkOnline: false,
            peersCount: 0,
            candidatesCount: 0,
            anonymousBeaconsCount: 1,
            anonymousGrantsCount: 1
        ))
        await parts.outbound.setReverseReplyBeacon(outboundBeacon)

        #expect(await router.bridgeUplinkRefusal(peerMeshPublicKeyHex: friendHex, contactId: 945) == nil)
        #expect(await router.bridgeUplinkAvailable(peerMeshPublicKeyHex: friendHex, contactId: 945))

        let messageId = "id-uplift-grant-stranger"
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(945), text: "the stranger relay said yes")
        )
        #expect(routed.outcome == .meshBridgeUplifted(recipientMeshPublicKeyHex: friendHex, replyBeacon: true))
        let broadcast = try #require(await parts.outbound.bridgeBroadcasts.last)
        let attachment = try #require(broadcast.smpBridge)
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: attachment.ciphertext,
            messageId: messageId,
            recipient: friend
        ))
        #expect(opened.replyBeacon == beacon)
    }
}
