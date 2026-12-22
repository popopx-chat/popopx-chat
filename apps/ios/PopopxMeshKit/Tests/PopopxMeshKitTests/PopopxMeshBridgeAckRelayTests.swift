//
//  PopopxMeshBridgeAckRelayTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Relay-side `PPXBRG1_ACK:` forwarding: a bridge node holding an island's active `PPXREV1_REG`
//  registration internalizes the SMP receipt row and hands the receipt back over the same reverse
//  BLE carrier path used for `PPXREV1:` carriers.
//

import CryptoKit
import Foundation
@testable import PopopxMeshKit
import Testing

private func ackRelaySeed(_ range: ClosedRange<UInt8>) -> Data {
    Data(range.map { $0 })
}

private final class AckRelayClock: @unchecked Sendable {
    private let lock = NSLock()
    private var current: Date

    init(_ date: Date) { current = date }

    var now: Date {
        lock.withLock { current }
    }

    func advance(_ seconds: TimeInterval) {
        lock.withLock { current = current.addingTimeInterval(seconds) }
    }
}

private struct AckRelayCleanupCall: Sendable, Equatable {
    let row: PopopxMeshReverseSMPRow
    let mode: PopopxMeshReverseCleanupMode
}

private actor AckRelayForwardSpy {
    private(set) var cleanups: [AckRelayCleanupCall] = []
    private(set) var forwardedAcks: [PopopxMeshBridgeAckForwardPlan] = []
    private(set) var forwardedCarriers: [PopopxMeshReverseForwardPlan] = []
    var failCleanup = false
    var failAckForward = false

    func setFailCleanup(_ value: Bool) { failCleanup = value }
    func setFailAckForward(_ value: Bool) { failAckForward = value }

    func cleanup(_ row: PopopxMeshReverseSMPRow, _ mode: PopopxMeshReverseCleanupMode) -> Bool {
        cleanups.append(AckRelayCleanupCall(row: row, mode: mode))
        return !failCleanup
    }

    func forwardCarrier(_ plan: PopopxMeshReverseForwardPlan) -> Bool {
        forwardedCarriers.append(plan)
        return true
    }

    func forwardAck(_ plan: PopopxMeshBridgeAckForwardPlan) -> Bool {
        forwardedAcks.append(plan)
        return !failAckForward
    }
}

private actor AckRelayDeliveryRecorder {
    private(set) var messages: [PopopxMeshReverseReceivedMessage] = []

    func deliver(_ message: PopopxMeshReverseReceivedMessage) -> Bool {
        messages.append(message)
        return true
    }
}

struct PopopxMeshBridgeAckRelayTests {
    private let island = PopopxMeshIdentity(privateSeed: ackRelaySeed(101...132))!
    private let relay = PopopxMeshIdentity(privateSeed: ackRelaySeed(201...232))!
    private let remote = PopopxMeshIdentity(privateSeed: ackRelaySeed(151...182))!

    private struct RelayFixture {
        let clock: AckRelayClock
        let registry: PopopxMeshReverseIslandRegistry
        let table: PopopxMeshReverseBeaconTable
        let service: PopopxMeshReverseBridgeService
        let spy: AckRelayForwardSpy
        let node: PopopxMeshReverseBridgeNode
        let beaconBundle: PopopxMeshReverseRegistrationBundle
    }

    private func makeRelayFixture(now: Date) async throws -> RelayFixture {
        let clock = AckRelayClock(now)
        let islandKey = island.meshPublicKeyHex
        let relayKey = relay.meshPublicKeyHex
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.ack.popopx.chat",
            recipientKey: "ack-queue",
            queueID: "ack-queue"
        )
        let registry = PopopxMeshReverseIslandRegistry(
            trustedProvider: { $0 == relayKey },
            now: { clock.now },
            beaconIDProvider: { "beacon-ack-0001" },
            nonceProvider: { Data(repeating: 0x44, count: 16) }
        )
        let bundle = try await registry.registerBeacon(
            bridgeMeshPublicKeyHex: relayKey,
            header: header,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        ).get()
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { $0 == islandKey },
            now: { clock.now }
        )
        let service = PopopxMeshReverseBridgeService(table: table, now: { clock.now })
        _ = try await service.handleRegistration(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: islandKey,
            now: now
        ).get()
        let tracker = PopopxMeshReverseDeliveryTracker(now: { clock.now })
        let spy = AckRelayForwardSpy()
        let relayIdentity = relay
        let node = PopopxMeshReverseBridgeNode(
            service: service,
            tracker: tracker,
            cleanup: { row, mode in await spy.cleanup(row, mode) },
            forward: { plan in await spy.forwardCarrier(plan) },
            forwardBridgeAck: { plan in await spy.forwardAck(plan) },
            identityProvider: { relayIdentity },
            now: { clock.now }
        )
        return RelayFixture(
            clock: clock,
            registry: registry,
            table: table,
            service: service,
            spy: spy,
            node: node,
            beaconBundle: bundle
        )
    }

    @Test("relay internalizes SMP PPXBRG1_ACK and forwards it to the registered island over the reverse BLE carrier")
    func relayForwardsBridgeAckToIsland() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let fixture = try await makeRelayFixture(now: now)

        // The relay's deliverer sees the island's bridge uplift ciphertext and attributes it to the
        // island by the sealed sender header; the island's PPXREV1_REG registration is active.
        let upliftId = "ack-relay-msg-0001"
        let ciphertext = try #require(PopopxMeshBridgeCrypto.seal(
            messageId: upliftId,
            text: "hello from the island",
            sender: island,
            recipientMeshPublicKeyHex: remote.meshPublicKeyHex
        ))
        let senderHex = try #require(PopopxMeshBridgeCrypto.senderPublicKeyHex(in: ciphertext))
        #expect(senderHex == island.meshPublicKeyHex)
        let noted = await fixture.node.noteForwardedBridgeUplift(
            messageId: upliftId,
            islandMeshPublicKeyHex: senderHex,
            now: now
        )
        #expect(noted)

        // The remote end answers over SMP with the end-to-end receipt.
        let ack = try #require(PopopxMeshBridgeDeliveryAck(ackedMessageId: upliftId))
        let ackText = try #require(ack.encodedText())
        let row = PopopxMeshReverseSMPRow(contactId: 321, itemId: 654)
        let result = await fixture.node.processInboundBridgeAck(text: ackText, smpRow: row, now: now)
        let plan = try result.get()

        #expect(plan.beaconId == fixture.beaconBundle.replyBeacon.beaconId)
        #expect(plan.ackedMessageId == upliftId)
        #expect(plan.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(plan.hopTTL == 5)
        #expect(plan.expiresAtMs == fixture.beaconBundle.expiresAtMs)
        let carrier = try #require(PopopxMeshReverseCarrier.decode(plan.carrierText))
        #expect(carrier.beaconId == plan.beaconId)
        #expect(carrier.messageId != upliftId)

        let cleanups = await fixture.spy.cleanups
        #expect(cleanups == [AckRelayCleanupCall(row: row, mode: .cidmInternal)])
        let forwarded = await fixture.spy.forwardedAcks
        #expect(forwarded == [plan])

        // The acked id is already claimed in the shared ledger (it is the island's own uplift), and
        // the fresh carrier id still delivers; the island opens the ack frame out of the carrier.
        let dedup = PopopxSharedMessageDeduplicator.inMemory()
        let claimedBefore = await dedup.claim(id: upliftId, now: now)
        #expect(claimedBefore)
        let recorder = AckRelayDeliveryRecorder()
        let receiver = PopopxMeshReverseIslandReceiver(
            registry: fixture.registry,
            deduplicator: dedup,
            identityProvider: { self.island },
            deliver: { message in await recorder.deliver(message) },
            now: { fixture.clock.now },
            localIDProvider: { 9_101 }
        )
        let received = await receiver.receive(
            carrierText: plan.carrierText,
            senderMeshPublicKeyHex: relay.meshPublicKeyHex,
            now: now
        )
        guard case let .delivered(message) = try received.get() else {
            Issue.record("expected the island to receive the forwarded receipt")
            return
        }
        #expect(message.text == ackText)
        #expect(PopopxMeshBridgeDeliveryAck.decode(message.text) == ack)
        #expect(message.beaconId == plan.beaconId)
        #expect(PopopxMeshWireText.isCarrierText(message.text))
        let delivered = await recorder.messages
        #expect(delivered.count == 1)

        // The correlation is consumed: a replayed SMP row cannot forward a second copy.
        let replay = await fixture.node.processInboundBridgeAck(
            text: ackText,
            smpRow: PopopxMeshReverseSMPRow(contactId: 321, itemId: 655),
            now: now
        )
        #expect(replay == .failure(.unknownBeacon))
        let forwardedAfterReplay = await fixture.spy.forwardedAcks
        #expect(forwardedAfterReplay.count == 1)
    }

    @Test("a relaunched bridge rebuilds its beacon table and uplift routing from the persisted route ledger")
    func relaunchedBridgeForwardsReceiptFromPersistedRouteState() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_001)
        let fixture = try await makeRelayFixture(now: now)
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-bridge-restart-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let storeURL = directory.appendingPathComponent(PopopxBlindRelayHiddenRoutes.fileName)
        let nowMs: @Sendable () -> Int64 = { PopopxMeshReverseClock.millis(now) }
        let islandKey = island.meshPublicKeyHex

        let persisted = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        defer { persisted.reset() }
        let routeId = "route-ack-restart"
        _ = try #require(persisted.register(
            routeId: routeId,
            link: "https://relay.popopx.chat/a#\(String(repeating: "B", count: 43))",
            connectionId: 77,
            beaconId: fixture.beaconBundle.replyBeacon.beaconId,
            expiresAtMs: fixture.beaconBundle.expiresAtMs
        ))
        #expect(persisted.bindIsland(
            routeId: routeId,
            islandMeshPublicKeyHex: islandKey,
            islandPublicKey: island.publicKey,
            expiresAtMs: fixture.beaconBundle.expiresAtMs
        ))
        let upliftId = "ack-restart-msg-0001"
        #expect(persisted.noteForwardedUplift(messageId: upliftId, islandMeshPublicKeyHex: islandKey))

        // Process launch: a fresh ledger reads the file, every persisted beacon is re-installed in a
        // fresh table, and the uplifts that never got their receipt are noted again.
        let reloaded = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        let table = PopopxMeshReverseBeaconTable(trustedProvider: { $0 == islandKey }, now: { now })
        var restored = 0
        for route in reloaded.activeRoutes() {
            guard let beaconId = route.beaconId,
                  let islandHex = route.islandMeshPublicKeyHex,
                  let islandPublicKey = route.islandPublicKey
            else { continue }
            if await table.restore(
                beaconId: beaconId,
                islandMeshPublicKeyHex: islandHex,
                islandPublicKey: islandPublicKey,
                expiresAtMs: route.expiresAtMs,
                now: now
            ) {
                restored += 1
            }
        }
        #expect(restored == 1)
        let service = PopopxMeshReverseBridgeService(table: table, now: { now })
        let spy = AckRelayForwardSpy()
        let relayIdentity = relay
        let node = PopopxMeshReverseBridgeNode(
            service: service,
            tracker: PopopxMeshReverseDeliveryTracker(now: { now }),
            cleanup: { row, mode in await spy.cleanup(row, mode) },
            forward: { plan in await spy.forwardCarrier(plan) },
            forwardBridgeAck: { plan in await spy.forwardAck(plan) },
            identityProvider: { relayIdentity },
            now: { now }
        )
        var renoted = 0
        for route in reloaded.activeRoutes() {
            for messageId in route.forwardedMessageIds {
                if await node.noteForwardedBridgeUplift(
                    messageId: messageId,
                    islandMeshPublicKeyHex: route.islandMeshPublicKeyHex ?? "",
                    now: now
                ) {
                    renoted += 1
                }
            }
        }
        #expect(renoted == 1)

        let ack = try #require(PopopxMeshBridgeDeliveryAck(ackedMessageId: upliftId))
        let ackText = try #require(ack.encodedText())
        let row = PopopxMeshReverseSMPRow(contactId: 321, itemId: 654)
        let result = await node.processInboundBridgeAck(text: ackText, smpRow: row, now: now)
        let plan = try result.get()
        #expect(plan.beaconId == fixture.beaconBundle.replyBeacon.beaconId)
        #expect(plan.ackedMessageId == upliftId)
        #expect(plan.islandMeshPublicKeyHex == islandKey)
        let forwarded = await spy.forwardedAcks
        #expect(forwarded == [plan])
        let cleanups = await spy.cleanups
        #expect(cleanups == [AckRelayCleanupCall(row: row, mode: .cidmInternal)])

        #expect(reloaded.clearForwardedUplift(messageId: upliftId))
        #expect(reloaded.route(routeId: routeId)?.forwardedMessageIds.isEmpty == true)
    }

    @Test("receipt forwarding requires a live registration, an internalized row, and a delivered BLE carrier")
    func relayForwardGuardsAndRetry() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let table = PopopxMeshReverseBeaconTable(trustedProvider: { _ in true }, now: { now })
        let service = PopopxMeshReverseBridgeService(table: table, now: { now })
        let spy = AckRelayForwardSpy()
        let relayIdentity = relay
        let bareNode = PopopxMeshReverseBridgeNode(
            service: service,
            tracker: PopopxMeshReverseDeliveryTracker(now: { now }),
            cleanup: { row, mode in await spy.cleanup(row, mode) },
            forward: { plan in await spy.forwardCarrier(plan) },
            forwardBridgeAck: { plan in await spy.forwardAck(plan) },
            identityProvider: { relayIdentity },
            now: { now }
        )
        let untracked = await bareNode.noteForwardedBridgeUplift(
            messageId: "ack-unregistered-0001",
            islandMeshPublicKeyHex: island.meshPublicKeyHex,
            now: now
        )
        #expect(untracked == false)
        let untrackedAckText = try #require(
            PopopxMeshBridgeDeliveryAck(ackedMessageId: "ack-unregistered-0001")?.encodedText()
        )
        let row = PopopxMeshReverseSMPRow(contactId: 11, itemId: 22)
        let unknown = await bareNode.processInboundBridgeAck(text: untrackedAckText, smpRow: row, now: now)
        #expect(unknown == .failure(.unknownBeacon))
        let badAck = await bareNode.processInboundBridgeAck(
            text: "PPXBRG1_ACK:not-base64!!",
            smpRow: row,
            now: now
        )
        #expect(badAck == .failure(.invalidAck))
        let cleanupsBefore = await spy.cleanups
        #expect(cleanupsBefore.isEmpty)

        let fixture = try await makeRelayFixture(now: now)
        let messageId = "ack-relay-retry-0001"
        let ciphertext = try #require(PopopxMeshBridgeCrypto.seal(
            messageId: messageId,
            text: "retry uplift",
            sender: island,
            recipientMeshPublicKeyHex: remote.meshPublicKeyHex
        ))
        let senderHex = try #require(PopopxMeshBridgeCrypto.senderPublicKeyHex(in: ciphertext))
        let noted = await fixture.node.noteForwardedBridgeUplift(
            messageId: messageId,
            islandMeshPublicKeyHex: senderHex,
            now: now
        )
        #expect(noted)
        let retryAckText = try #require(PopopxMeshBridgeDeliveryAck(ackedMessageId: messageId)?.encodedText())

        await fixture.spy.setFailCleanup(true)
        let failedCleanup = await fixture.node.processInboundBridgeAck(text: retryAckText, smpRow: row, now: now)
        #expect(failedCleanup == .failure(.cleanupFailed))
        let forwardedAfterCleanupFailure = await fixture.spy.forwardedAcks
        #expect(forwardedAfterCleanupFailure.isEmpty)

        await fixture.spy.setFailCleanup(false)
        await fixture.spy.setFailAckForward(true)
        let failedForward = await fixture.node.processInboundBridgeAck(text: retryAckText, smpRow: row, now: now)
        #expect(failedForward == .failure(.deliveryFailed))
        let forwardedAfterForwardFailure = await fixture.spy.forwardedAcks
        #expect(forwardedAfterForwardFailure.count == 1)

        await fixture.spy.setFailAckForward(false)
        let retried = await fixture.node.processInboundBridgeAck(text: retryAckText, smpRow: row, now: now)
        let plan = try retried.get()
        #expect(plan.ackedMessageId == messageId)
        #expect(plan.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        let cleanups = await fixture.spy.cleanups
        #expect(cleanups.allSatisfy { $0.mode == .cidmInternal })
        #expect(cleanups.count == 3)

        // An expired registration no longer resolves the island for forwarding.
        let lateId = "ack-relay-late-0001"
        let notedLate = await fixture.node.noteForwardedBridgeUplift(
            messageId: lateId,
            islandMeshPublicKeyHex: senderHex,
            now: now
        )
        #expect(notedLate)
        fixture.clock.advance(601)
        let lateAckText = try #require(PopopxMeshBridgeDeliveryAck(ackedMessageId: lateId)?.encodedText())
        let expired = await fixture.node.processInboundBridgeAck(
            text: lateAckText,
            smpRow: row,
            now: fixture.clock.now
        )
        #expect(expired == .failure(.unknownBeacon))
    }
}
