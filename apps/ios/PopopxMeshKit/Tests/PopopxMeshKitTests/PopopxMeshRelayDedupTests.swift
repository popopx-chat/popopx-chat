//
//  PopopxMeshRelayDedupTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Round for report §6: F1 the temporary silent route stays hidden and retained for the remote's
//  PPXBRG1_ACK and retires only when that ack lands; F2 the synthetic ledger is stamped with both
//  the carrier's router id and the main SMP copy's wire id, so `mergeMainCopy` matches either and
//  the router emits PPXBRG1_BIND once the wire id is known after an acked send; F3 the relay sent
//  ledger remembers messages that rode the anonymous return path; F7 relay transport contacts
//  never pull the friend's mesh key off the friend's chat.
//

import Foundation
@testable import PopopxMeshKit
import Testing

// MARK: - F1: hidden route retention for the ack

private actor AwaitingAckHostFake: PopopxBlindRelaySilentHost {
    private(set) var destroyed: [PopopxBlindRelayHiddenRoute] = []
    private let delivery: Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError>

    init(delivery: Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError>) {
        self.delivery = delivery
    }

    func deliverSilently(
        _ text: String,
        to link: String,
        routeId: String,
        timeout: TimeInterval
    ) async -> Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError> {
        delivery
    }

    func destroySilently(_ route: PopopxBlindRelayHiddenRoute) async {
        destroyed.append(route)
    }

    func mintReturnLink(
        routeId: String
    ) async -> Result<PopopxBlindRelayMintedLink, PopopxBlindRelaySilentError> {
        .failure(.mintFailed)
    }
}

@Suite("PopopxMeshRelayRouteRetention")
struct PopopxMeshRelayRouteRetentionTests {
    @Test("a temporary silent delivery retains the hidden route for the PPXBRG1_ACK and retires it only when the ack lands")
    func temporarySilentDeliveryRetainsRouteUntilAck() async throws {
        let nowMs: Int64 = 1_800_000_000_000
        let key = String(repeating: "A", count: 43)
        let link = "https://relay.popopx.chat/a#\(key)"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        let routes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { routes.reset() }
        let host = AwaitingAckHostFake(delivery: .success(PopopxBlindRelayDelivery(
            contactId: 501,
            connectionId: 77,
            temporary: true,
            sentItemIds: [11]
        )))
        let handler = PopopxBlindRelayProductionHandler(
            host: host,
            routes: routes,
            nowMs: { nowMs },
            routeIDProvider: { "route-await-ack" }
        )

        // The temporary send has settled (the bridge can answer the island's bridged_ack), but the
        // route must stay retained and hidden until the remote's PPXBRG1_ACK comes back.
        let result = await handler.deliverAnonymousText("PPXBRG1:payload", to: header)
        #expect(try result.get() == "smp-anon-route-await-ack")
        #expect(routes.count == 1)
        #expect(routes.tombstoneCount == 0)
        #expect(routes.hides(contactId: 501))
        #expect(routes.hides(connectionId: 77))
        let retained = try #require(routes.route(routeId: "route-await-ack"))
        #expect(retained.contactId == 501)
        #expect(retained.connectionId == 77)
        #expect(retained.link == link)
        let destroyedBeforeAck = await host.destroyed
        #expect(destroyedBeforeAck.isEmpty)

        // The ack path finds the retained route by the bound temporary ids and retires it.
        let ackedLookup = try #require(routes.route(forConnectionId: 77))
        #expect(ackedLookup.routeId == "route-await-ack")
        #expect(routes.route(forContactId: 501)?.routeId == "route-await-ack")
        let retired = try #require(routes.finish(routeId: ackedLookup.routeId))
        await host.destroySilently(retired)
        #expect(routes.count == 0)
        #expect(routes.tombstoneCount == 1)
        #expect(routes.hides(contactId: 501))
        #expect(routes.hides(connectionId: 77))
        #expect(routes.route(forConnectionId: 77) == nil)
        #expect(routes.route(forContactId: 501) == nil)
        let destroyed = await host.destroyed
        #expect(destroyed.map(\.routeId) == ["route-await-ack"])
        #expect(destroyed.first?.contactId == 501)
        #expect(destroyed.first?.connectionId == 77)
        #expect(destroyed.first?.link == link)
    }
}

// MARK: - F2: dual-key synthetic ledger and wire binding

@Suite("PopopxMeshRelayDualKey")
struct PopopxMeshRelayDualKeyTests {
    @Test("stamping the wire id lets mergeMainCopy match a main copy under either key exactly once")
    func dualKeyStampMatchesWireIdAndDedupsMergeMainCopy() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-relay-dual-key-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sender = PopopxMeshIdentity.generate()
        let contactId: Int64 = 20
        let routerId = "f92bc6eb-714c-4cda-b02e-165e61138e57"
        let wireId = "aEozQVhJc08zLzlveEZWNg=="
        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        let entry = PopopxMeshSyntheticInboxMessage(
            localItemId: -11,
            messageId: routerId,
            text: "uplifted message",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 100,
            targetContactId: contactId
        )
        #expect(try syntheticStore.append(entry))
        #expect(try syntheticStore.setSharedMsgId(messageId: routerId, sharedMsgId: wireId))
        #expect(try syntheticStore.setSharedMsgId(messageId: routerId, sharedMsgId: wireId) == false)
        #expect(try syntheticStore.setSharedMsgId(messageId: "no-such-entry", sharedMsgId: wireId) == false)
        #expect(try syntheticStore.setSharedMsgId(messageId: routerId, sharedMsgId: "  ") == false)

        // The wire id matches only through the dual lookup; the strict lookup stays on the ledger key.
        #expect(syntheticStore.message(messageId: wireId) == nil)
        #expect(syntheticStore.message(matchingId: wireId)?.messageId == routerId)
        #expect(syntheticStore.message(matchingId: routerId)?.sharedMsgId == wireId)

        // Both keys are persisted: a fresh store instance still answers through the wire id.
        let reopened = PopopxMeshSyntheticInboxStore(fileURL: syntheticStore.fileURL)
        #expect(reopened.message(matchingId: wireId)?.sharedMsgId == wireId)
        #expect(try reopened.append(entry.withSharedMsgId(wireId)) == false)

        // The main SMP copy arrives under the wire id: it removes the router-id entry and names it.
        let outcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: wireId,
            inboundContactId: contactId,
            syntheticStore: reopened,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(outcome.matched)
        #expect(outcome.shouldRemoveSyntheticRows)
        #expect(!outcome.crossContactRetained)
        #expect(!outcome.suppressDuplicateInbound)
        #expect(outcome.targetContactId == contactId)
        #expect(outcome.matchedMessageId == routerId)
        #expect(try reopened.messages().isEmpty)
        #expect(try reverseStore.messages().isEmpty)
        #expect(!reopened.contains(messageId: routerId))
        #expect(reopened.message(matchingId: wireId) == nil)

        // Replaying the same main copy is idempotent: there is nothing left to match.
        let replay = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: wireId,
            inboundContactId: contactId,
            syntheticStore: reopened,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(!replay.matched)
        #expect(!replay.shouldRemoveSyntheticRows)
        #expect(replay.matchedMessageId == nil)

        // The reverse ledger matches the wire key the same way.
        let reverseRouterId = "e24e0e2f-5e4d-4dc7-85e9-a6bd845f7580"
        let reverseWireId = "OWdkclBhMGl0ZDs1ZVY2OQ=="
        let reverse = PopopxMeshReverseReceivedMessage(
            localItemId: -12,
            messageId: reverseRouterId,
            packetId: "packet-dual",
            beaconId: "beacon-dual-0001",
            text: "reverse reply",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 200,
            targetContactId: contactId
        )
        #expect(try reverseStore.append(reverse))
        #expect(try reverseStore.setSharedMsgId(messageId: reverseRouterId, sharedMsgId: reverseWireId))
        #expect(try reverseStore.setSharedMsgId(messageId: reverseRouterId, sharedMsgId: reverseWireId) == false)
        #expect(reverseStore.message(messageId: reverseWireId) == nil)
        #expect(reverseStore.message(matchingId: reverseWireId)?.messageId == reverseRouterId)
        let reverseOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: reverseWireId,
            inboundContactId: contactId,
            syntheticStore: reopened,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(reverseOutcome.matched)
        #expect(reverseOutcome.shouldRemoveSyntheticRows)
        #expect(reverseOutcome.targetContactId == contactId)
        #expect(reverseOutcome.matchedMessageId == reverseRouterId)
        #expect(try reverseStore.messages().isEmpty)
        #expect(reverseStore.message(matchingId: reverseWireId) == nil)
    }

    @Test("pendingRestore and crossContactCopies treat the stamped wire id as the same row")
    func dualKeyHelpersHonourTheWireId() {
        let sender = PopopxMeshIdentity.generate()
        let entry = PopopxMeshSyntheticInboxMessage(
            localItemId: -13,
            messageId: "router-cross-0001",
            text: "cross",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 300,
            targetContactId: 20,
            sharedMsgId: "wire-cross-0001"
        )
        // A main row under the wire id already exists: the synthetic row is not restored again.
        #expect(PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: [entry],
            contactId: 20,
            resolveSenderContactId: { _ in 20 },
            existingSharedMessageIds: ["WIRE-CROSS-0001"]
        ).isEmpty)
        #expect(PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: [entry],
            contactId: 20,
            resolveSenderContactId: { _ in 20 },
            existingSharedMessageIds: []
        ).map(\.messageId) == ["router-cross-0001"])
        // A stored copy under the wire id in a duplicate contact is hidden there, never in the owner.
        #expect(PopopxMeshSyntheticInboxReconciler.crossContactCopies(
            messages: [entry],
            contactId: 25,
            resolveOwner: { $0.targetContactId },
            loadedSharedMessageIds: ["wire-cross-0001"]
        ) == ["wire-cross-0001"])
        #expect(PopopxMeshSyntheticInboxReconciler.crossContactCopies(
            messages: [entry],
            contactId: 20,
            resolveOwner: { $0.targetContactId },
            loadedSharedMessageIds: ["wire-cross-0001"]
        ).isEmpty)
    }

    @Test("the PPXBRG1 carrier round-trips the router message id and the wire shared_msg_id")
    func bridgeCarrierCarriesBothMessageIdAndSharedMsgId() throws {
        let routerId = "fd7faacd-065d-43f0-9383-1a73b94a1fcd"
        let wireId = "eFBwajlDbXovTkRta2VWcA=="
        let carrier = try #require(PopopxMeshBridgeCarrier(
            messageId: routerId,
            ciphertext: Data([0x01, 0x02, 0x03, 0x04]),
            sharedMsgId: wireId
        ))
        #expect(carrier.messageId == routerId)
        #expect(carrier.sharedMsgId == wireId)
        let text = try #require(carrier.encodedText())
        #expect(text.hasPrefix("PPXBRG1:"))
        let decoded = try #require(PopopxMeshBridgeCarrier.decode(text))
        #expect(decoded.messageId == routerId)
        #expect(decoded.sharedMsgId == wireId)

        // A legacy carrier without the wire id still round-trips with nil.
        let legacy = try #require(PopopxMeshBridgeCarrier(
            messageId: routerId,
            ciphertext: Data([0x01])
        ))
        #expect(legacy.sharedMsgId == nil)
        let legacyText = try #require(legacy.encodedText())
        let legacyDecoded = try #require(PopopxMeshBridgeCarrier.decode(legacyText))
        #expect(legacyDecoded.sharedMsgId == nil)
        #expect(PopopxMeshBridgeCarrier(messageId: routerId, ciphertext: Data([0x01]), sharedMsgId: "   ") == nil)
    }

    @Test("PPXBRG1_BIND round-trips both ids and refuses malformed frames")
    func wireBindingRoundTripsAndRejectsMalformed() throws {
        let routerId = "f92bc6eb-714c-4cda-b02e-165e61138e57"
        let wireId = "aEozQVhJc08zLzlveEZWNg=="
        let binding = try #require(PopopxMeshWireBinding(messageId: routerId, sharedMsgId: wireId))
        let text = try #require(binding.encodedText())
        #expect(text.hasPrefix(PopopxMeshWireBinding.wirePrefix))
        #expect(text.hasPrefix("PPXBRG1_BIND:"))
        #expect(PopopxMeshWireBinding.decode(text) == binding)
        let parsed = try PopopxMeshWireBinding.parse(text).get()
        #expect(parsed == binding)

        // Raw UTF-8 JSON payload with the snake_case wire fields is accepted too.
        let raw = "PPXBRG1_BIND:{\"v\":1,\"message_id\":\"\(routerId)\",\"shared_msg_id\":\"\(wireId)\"}"
        #expect(PopopxMeshWireBinding.decode(raw) == binding)

        // Wrong prefix, bad base64url, wrong schema version and empty ids are refused.
        let payload = String(text.dropFirst(PopopxMeshWireBinding.wirePrefix.count))
        #expect(PopopxMeshWireBinding.decode("PPXBRG1:" + payload) == nil)
        #expect(PopopxMeshWireBinding.decode("PPXBRG1_BIND:!!!not-base64!!!") == nil)
        #expect(PopopxMeshWireBinding.decode("PPXBRG1_BIND:{\"v\":99,\"message_id\":\"a\",\"shared_msg_id\":\"b\"}") == nil)
        #expect(PopopxMeshWireBinding(messageId: "   ", sharedMsgId: wireId) == nil)
        #expect(PopopxMeshWireBinding(messageId: routerId, sharedMsgId: "   ") == nil)
    }
}

// MARK: - F2: router emits the wire binding after an acked mesh-copy send

private let wireBindingBridgeContactLink =
    "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"

private func wireBindingNeighbour(_ identity: PopopxMeshIdentity) -> PopopxMeshPeer {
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

private func wireBindingBeacon(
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

@Suite("PopopxMessageRouterWireBinding")
struct PopopxMessageRouterWireBindingTests {
    @Test("the reconnect flush emits PPXBRG1_BIND with the router and wire ids after the SMP copy is acked")
    func upliftedFlushSendsWireBindingAfterAck() async throws {
        let sandbox = try MeshTestSandbox(label: "wire-binding-uplift")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let contactId: Int64 = 902
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_401,
            contactId: contactId
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [], ackInTime: true)
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: wireBindingBridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: contactId)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([wireBindingNeighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try wireBindingBeacon(id: "beacon-wire-bind-0001", island: sender))

        let routerId = "id-wire-binding-uplift"
        let wireId = "wire-wire-binding-uplift"
        await parts.core.setSharedMsgIds([routerId: wireId])
        let routed = await router.send(
            PopopxOutboundMessage(messageId: routerId, target: .contactId(contactId), text: "carry and bind")
        )
        #expect(routed.outcome == .meshBridgeUplifted(
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex,
            replyBeacon: true
        ))
        #expect(await parts.outbound.bridgeBroadcasts.count == 1)
        #expect(await parts.core.requests.isEmpty)
        #expect(await parts.core.wireBindingCalls.isEmpty)

        await parts.network.setConnected(true)
        let flushed = await router.flushPendingMessagesOnNetworkRestore()
        #expect(flushed == 1)
        #expect(await parts.core.sentMessageIds == [routerId])
        try await settled { await parts.core.wireBindingCalls.count == 1 }
        let call = try #require(await parts.core.wireBindingCalls.first)
        #expect(call.routerId == routerId)
        #expect(call.wireId == wireId)
        #expect(call.contactId == contactId)
        #expect(await router.pendingMessageCount == 0)
        // A second flush has nothing to replay and emits no second binding.
        let second = await router.flushPendingMessagesOnNetworkRestore()
        #expect(second == 0)
        #expect(await parts.core.wireBindingCalls.count == 1)
    }

    @Test("a flush whose wire id equals the router id emits no wire binding")
    func upliftedFlushWithoutDistinctWireIdSkipsWireBinding() async throws {
        let sandbox = try MeshTestSandbox(label: "wire-binding-same")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let contactId: Int64 = 903
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_402,
            contactId: contactId
        )
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [], ackInTime: true)
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: wireBindingBridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: contactId)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([wireBindingNeighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try wireBindingBeacon(id: "beacon-wire-bind-0002", island: sender))

        _ = await router.send(
            PopopxOutboundMessage(messageId: "id-wire-binding-same", target: .contactId(contactId), text: "carry")
        )
        await parts.network.setConnected(true)
        let flushed = await router.flushPendingMessagesOnNetworkRestore()
        #expect(flushed == 1)
        #expect(await parts.core.sentMessageIds == ["id-wire-binding-same"])
        #expect(await router.pendingMessageCount == 0)
        try await Task.sleep(nanoseconds: 20_000_000)
        #expect(await parts.core.wireBindingCalls.isEmpty)
    }

    @Test("a plain online send does not emit a wire binding even when the core reports a shared id")
    func plainOnlineSendWithSharedWireIdSkipsWireBinding() async throws {
        let sandbox = try MeshTestSandbox(label: "wire-binding-online")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let contactId: Int64 = 904
        try await bindAsContact(
            store,
            hex: meshTestHex("bb04"),
            tempConnId: 3_403,
            contactId: contactId
        )
        let (router, parts) = await makeRouterParts(store: store, online: true, reachable: [], ackInTime: true)
        defer { parts.openLatches() }
        let messageId = "id-wire-binding-online"
        await parts.core.setSharedMsgIds([messageId: "wire-wire-binding-online"])
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(contactId), text: "online only")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: contactId))
        #expect(await parts.core.sentMessageIds == [messageId])
        #expect(await parts.outbound.sent.isEmpty)
        try await Task.sleep(nanoseconds: 20_000_000)
        #expect(await parts.core.wireBindingCalls.isEmpty)
    }

    @Test("a flush the server refused emits no wire binding")
    func refusedSmpFlushSkipsWireBinding() async throws {
        let sandbox = try MeshTestSandbox(label: "wire-binding-refused")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let sender = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let contactId: Int64 = 905
        try await bindAsContact(
            store,
            hex: recipient.meshPublicKeyHex,
            tempConnId: 3_404,
            contactId: contactId
        )
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            ackInTime: true,
            smpRefuses: true
        )
        defer { parts.openLatches() }
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: wireBindingBridgeContactLink))
        await parts.core.setBridgeHeader(header, contactId: contactId)
        await parts.outbound.setBridgeSealer(sender)
        await parts.outbound.setBridgeCandidatePeers([wireBindingNeighbour(bridge)])
        await parts.outbound.setReverseReplyBeacon(try wireBindingBeacon(id: "beacon-wire-bind-0004", island: sender))

        let routerId = "id-wire-binding-refused"
        await parts.core.setSharedMsgIds([routerId: "wire-wire-binding-refused"])
        _ = await router.send(
            PopopxOutboundMessage(messageId: routerId, target: .contactId(contactId), text: "refused")
        )
        await parts.network.setConnected(true)
        let flushed = await router.flushPendingMessagesOnNetworkRestore()
        #expect(flushed == 0)
        #expect(await parts.core.sentMessageIds == [routerId])
        #expect(await router.pendingMessageCount == 1)
        try await Task.sleep(nanoseconds: 20_000_000)
        #expect(await parts.core.wireBindingCalls.isEmpty)
    }
}

// MARK: - F3: relay sent ledger

@Suite("PopopxMeshRelaySentLedger")
struct PopopxMeshRelaySentLedgerTests {
    @Test("the relay sent ledger records, persists, caps and removes message ids")
    func relaySentLedgerRecordsPersistsAndCaps() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-relay-sent-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshRelaySentLedger.fileName)
        #expect(PopopxMeshRelaySentLedger.fileName == "relay_sent_ids.json")
        let ledger = PopopxMeshRelaySentLedger(fileURL: url, maxCount: 3)

        #expect(ledger.mark(messageId: "  Msg-A  "))
        #expect(ledger.mark(messageId: "MSG-A") == false)
        #expect(ledger.mark(messageId: "   ") == false)
        #expect(ledger.contains(messageId: "msg-a"))
        #expect(ledger.contains(messageId: " MSG-A "))
        #expect(ledger.contains(messageId: "msg-b") == false)

        #expect(ledger.mark(messageId: "msg-b"))
        #expect(ledger.mark(messageId: "msg-c"))
        #expect(ledger.mark(messageId: "msg-d"))
        // The cap keeps the newest entries.
        #expect(ledger.contains(messageId: "msg-a") == false)
        #expect(ledger.contains(messageId: "msg-b"))
        #expect(ledger.contains(messageId: "msg-d"))

        let reopened = PopopxMeshRelaySentLedger(fileURL: url, maxCount: 3)
        #expect(reopened.contains(messageId: "msg-b"))
        #expect(reopened.contains(messageId: "msg-c"))
        #expect(reopened.contains(messageId: "msg-d"))
        #expect(reopened.remove(messageId: "MSG-D"))
        #expect(reopened.remove(messageId: "msg-d") == false)
        #expect(reopened.contains(messageId: "msg-d") == false)
        #expect(reopened.mark(messageId: "msg-e"))
        reopened.clear()
        #expect(reopened.contains(messageId: "msg-b") == false)
        #expect(reopened.contains(messageId: "msg-e") == false)
        let afterClear = PopopxMeshRelaySentLedger(fileURL: url)
        #expect(afterClear.contains(messageId: "msg-b") == false)
    }
}

// MARK: - F7: relay contacts and the identity adoption guard

@Suite("PopopxMeshRelayContactsStore")
struct PopopxMeshRelayContactsStoreTests {
    @Test("the relay contacts store marks, persists, caps and removes transport contact ids")
    func relayContactsStoreMarksPersistsAndCaps() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-relay-contacts-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshRelayContactsStore.fileName)
        #expect(PopopxMeshRelayContactsStore.fileName == "relay_contacts.json")
        let store = PopopxMeshRelayContactsStore(fileURL: url, maxCount: 2)

        #expect(store.mark(contactId: 0) == false)
        #expect(store.mark(contactId: -3) == false)
        #expect(store.mark(contactId: 5))
        #expect(store.mark(contactId: 5) == false)
        #expect(store.isRelayContact(5))
        #expect(store.isRelayContact(4) == false)
        #expect(store.isRelayContact(0) == false)
        #expect(store.mark(contactId: 6))
        #expect(store.mark(contactId: 7))
        // The cap keeps the newest entries.
        #expect(store.all() == [6, 7])
        #expect(store.isRelayContact(5) == false)
        #expect(store.isRelayContact(7))

        let reopened = PopopxMeshRelayContactsStore(fileURL: url, maxCount: 2)
        #expect(reopened.all() == [6, 7])
        #expect(reopened.remove(contactId: 6))
        #expect(reopened.remove(contactId: 6) == false)
        #expect(reopened.all() == [7])
        reopened.clear()
        #expect(reopened.all().isEmpty)
        #expect(PopopxMeshRelayContactsStore(fileURL: url).all().isEmpty)
    }

    @Test("relay contacts snapshots are shared across instances and load a file once per path")
    func relayContactsSnapshotSharedAcrossInstances() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-relay-contacts-cache-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshRelayContactsStore.fileName)
        let first = PopopxMeshRelayContactsStore(fileURL: url, maxCount: 4)
        let second = PopopxMeshRelayContactsStore(fileURL: url, maxCount: 4)

        #expect(first.mark(contactId: 31))
        #expect(second.isRelayContact(31))
        #expect(second.all() == [31])
        #expect(second.mark(contactId: 32))
        #expect(first.all() == [31, 32])
        #expect(first.remove(contactId: 31))
        #expect(second.all() == [32])
        #expect(second.isRelayContact(31) == false)
        second.clear()
        #expect(first.all().isEmpty)

        let seededURL = directory.appendingPathComponent("seeded")
            .appendingPathComponent(PopopxMeshRelayContactsStore.fileName)
        try FileManager.default.createDirectory(
            at: seededURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try Data(#"{"schemaVersion":1,"contactIds":[41,42]}"#.utf8).write(to: seededURL)
        let loaded = PopopxMeshRelayContactsStore(fileURL: seededURL)
        #expect(loaded.all() == [41, 42])
        #expect(loaded.isRelayContact(42))
        #expect(loaded.mark(contactId: 43))
        #expect(PopopxMeshRelayContactsStore(fileURL: seededURL).all() == [41, 42, 43])
    }
}

@Suite("PopopxMeshRelayConnectionsStore")
struct PopopxMeshRelayConnectionsStoreTests {
    @Test("the relay connections store marks, persists, caps and removes pending connection ids")
    func relayConnectionsStoreMarksPersistsAndCaps() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-relay-connections-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshRelayConnectionsStore.fileName)
        #expect(PopopxMeshRelayConnectionsStore.fileName == "relay_connections.json")
        let store = PopopxMeshRelayConnectionsStore(fileURL: url, maxCount: 2)

        #expect(store.mark(connectionId: 0) == false)
        #expect(store.mark(connectionId: -4) == false)
        #expect(store.isRelayConnection(0) == false)
        #expect(store.isRelayConnection(6) == false)
        #expect(store.mark(connectionId: 6))
        #expect(store.mark(connectionId: 6) == false)
        #expect(store.isRelayConnection(6))
        #expect(store.mark(connectionId: 10))
        #expect(store.mark(connectionId: 13))
        // The cap keeps the newest entries.
        #expect(store.all() == [10, 13])
        #expect(store.isRelayConnection(6) == false)
        #expect(store.isRelayConnection(13))

        let reopened = PopopxMeshRelayConnectionsStore(fileURL: url, maxCount: 2)
        #expect(reopened.all() == [10, 13])
        #expect(reopened.remove(connectionId: 10))
        #expect(reopened.remove(connectionId: 10) == false)
        #expect(reopened.all() == [13])
        reopened.clear()
        #expect(reopened.all().isEmpty)
        #expect(PopopxMeshRelayConnectionsStore(fileURL: url).all().isEmpty)
    }

    @Test("relay connections snapshots are shared across instances and load a file once per path")
    func relayConnectionsSnapshotSharedAcrossInstances() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-relay-connections-cache-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshRelayConnectionsStore.fileName)
        let first = PopopxMeshRelayConnectionsStore(fileURL: url, maxCount: 4)
        let second = PopopxMeshRelayConnectionsStore(fileURL: url, maxCount: 4)

        #expect(first.mark(connectionId: 31))
        #expect(second.isRelayConnection(31))
        #expect(second.all() == [31])
        #expect(second.mark(connectionId: 32))
        #expect(first.all() == [31, 32])
        #expect(first.remove(connectionId: 31))
        #expect(second.all() == [32])
        #expect(second.isRelayConnection(31) == false)
        second.clear()
        #expect(first.all().isEmpty)

        let seededURL = directory.appendingPathComponent("seeded")
            .appendingPathComponent(PopopxMeshRelayConnectionsStore.fileName)
        try FileManager.default.createDirectory(
            at: seededURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try Data(#"{"schemaVersion":1,"connectionIds":[41,42]}"#.utf8).write(to: seededURL)
        let loaded = PopopxMeshRelayConnectionsStore(fileURL: seededURL)
        #expect(loaded.all() == [41, 42])
        #expect(loaded.isRelayConnection(42))
        #expect(loaded.mark(connectionId: 43))
        #expect(PopopxMeshRelayConnectionsStore(fileURL: seededURL).all() == [41, 42, 43])
    }
}

@Suite("PopopxMeshRelayIdentityGuard")
struct PopopxMeshRelayIdentityGuardTests {
    private func makeAwaiting() -> (PopopxMeshAwaitingIdentityStore, URL) {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-relay-identity-\(UUID().uuidString)", isDirectory: true)
        let awaiting = PopopxMeshAwaitingIdentityStore(
            fileURL: directory.appendingPathComponent(PopopxMeshAwaitingIdentityStore.fileName)
        )
        return (awaiting, directory)
    }

    @Test("an awaiting relay contact never takes the friend's mesh key off its bound chat")
    func adoptSkipsRelayContactClaim() async throws {
        let sandbox = try MeshTestSandbox(label: "relay-adopt")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (awaiting, directory) = makeAwaiting()
        defer { try? FileManager.default.removeItem(at: directory) }
        let friend = PopopxMeshIdentity.generate()
        try await store.bind(
            contactId: 3,
            meshPublicKeyHex: friend.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: friend.meshFingerprintHex
        )
        // The anonymous SMP transport minted contact 5 after the friend binding was written.
        let now = Date().addingTimeInterval(5)
        await awaiting.noteAwaiting(contactId: 5, now: now)

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: friend.meshPublicKeyHex,
            senderMeshPublicKeyHex: friend.meshPublicKeyHex,
            awaiting: awaiting,
            store: store,
            now: now.addingTimeInterval(1),
            isRelayContact: { $0 == 5 }
        )
        #expect(outcome == .adopted(
            contactId: 3,
            meshPublicKeyHex: friend.meshPublicKeyHex,
            newlyBound: false
        ))
        #expect(await store.mapping(forMeshPublicKeyHex: friend.meshPublicKeyHex)?.contactId == 3)
        #expect(await store.meshPublicKeyHexes(forContactId: 5).isEmpty)
        #expect(await awaiting.awaitingContactIds(now: now.addingTimeInterval(1)).isEmpty)
    }

    @Test("a sole awaiting relay contact is cancelled instead of adopted, and a real waiting contact after it still binds")
    func adoptRefusesRelayContactClaim() async throws {
        let sandbox = try MeshTestSandbox(label: "relay-adopt-sole")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (awaiting, directory) = makeAwaiting()
        defer { try? FileManager.default.removeItem(at: directory) }
        let friend = PopopxMeshIdentity.generate()
        let now = Date(timeIntervalSince1970: 5_000)

        await awaiting.noteAwaiting(contactId: 9, now: now)
        let refused = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: friend.meshPublicKeyHex,
            senderMeshPublicKeyHex: friend.meshPublicKeyHex,
            awaiting: awaiting,
            store: store,
            now: now.addingTimeInterval(1),
            isRelayContact: { $0 == 9 }
        )
        #expect(refused == .noAwaitingContact)
        #expect(await store.mapping(forMeshPublicKeyHex: friend.meshPublicKeyHex) == nil)
        #expect(await awaiting.awaitingContactIds(now: now.addingTimeInterval(1)).isEmpty)

        await awaiting.noteAwaiting(contactId: 10, now: now.addingTimeInterval(2))
        let adopted = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: friend.meshPublicKeyHex,
            senderMeshPublicKeyHex: friend.meshPublicKeyHex,
            awaiting: awaiting,
            store: store,
            now: now.addingTimeInterval(3),
            isRelayContact: { $0 == 9 }
        )
        #expect(adopted == .adopted(
            contactId: 10,
            meshPublicKeyHex: friend.meshPublicKeyHex,
            newlyBound: true
        ))
        #expect(await store.mapping(forMeshPublicKeyHex: friend.meshPublicKeyHex)?.contactId == 10)
        #expect(await awaiting.awaitingContactIds(now: now.addingTimeInterval(3)).isEmpty)
    }
}
