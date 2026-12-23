//
//  PopopxRound8FixTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Round-8 regressions: a cold-started island must rebuild its stale Noise tunnel (two ack timeouts
//  in a row or an undecryptable frame reset the session and send a fresh msg1), a restored relay
//  grant renews under the same beaconId, and a synthetic inbox row the user already read must keep
//  the main SMP copy that replaces it from landing as unread.
//
//  The wire is a scripted double on purpose; a real two-phone BLE exchange is not verified here.
//

import Foundation
import PopopxMeshKit
import Testing

// MARK: - Scripted wire doubles

private final class Round8Transport: PopopxBLETransporting, @unchecked Sendable {
    private let lock = TestMutex()
    private var sentFrames: [Data] = []
    private let linkTable: [PopopxBLELink]
    private let radio: PopopxBluetoothState

    init(radio: PopopxBluetoothState = .poweredOn, links: [PopopxBLELink]) {
        self.radio = radio
        self.linkTable = links
    }

    var state: PopopxBluetoothState { get async { radio } }
    var links: [PopopxBLELink] { get async { linkTable } }

    var frames: [Data] { lock.withLock { sentFrames } }
    var packets: [PopopxMeshPacket] { frames.compactMap { PopopxMeshPacket.decode($0) } }

    func packets(of type: PopopxMeshMessageType) -> [PopopxMeshPacket] {
        packets.filter { $0.decodedType == type }
    }

    func frames(of type: PopopxMeshMessageType) -> [Data] {
        frames.filter { PopopxMeshPacket.decode($0)?.decodedType == type }
    }

    func setDelegate(_ delegate: (any PopopxBLETransportDelegate)?) async {}
    func start() async {}
    func stop() async {}

    func send(_ data: Data, to linkID: UUID) async -> Bool {
        lock.withLock { sentFrames.append(data) }
        return true
    }

    func notifySubscribers(_ data: Data) async {
        lock.withLock { sentFrames.append(data) }
    }

    func connect(to linkID: UUID) async {}
    func disconnect(_ linkID: UUID) async {}
}

private final class Round8EventLog: @unchecked Sendable {
    private let lock = TestMutex()
    private var events: [PopopxMeshEvent] = []
    private var task: Task<Void, Never>?

    func watch(_ hub: PopopxMeshEventHub) async {
        let stream = await hub.subscribe()
        task = Task { [weak self] in
            for await event in stream {
                guard let self else { return }
                self.lock.withLock { self.events.append(event) }
            }
        }
    }

    func stop() {
        task?.cancel()
        task = nil
    }

    var inboundTexts: [String] {
        lock.withLock {
            events.compactMap { event in
                guard case let .inbound(message) = event, !message.isBroadcast,
                      case let .text(body) = message.body else { return nil }
                return body
            }
        }
    }
}

private struct Round8Node {
    let engine: PopopxMeshEngine
    let transport: Round8Transport
    let log: Round8EventLog
    let link: PopopxBLELink
    let directory: URL
}

private func makeRound8Node(
    nickname: String,
    config: PopopxMeshConfig = PopopxMeshConfig()
) async throws -> Round8Node {
    let directory = URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        .appendingPathComponent("popopx-round8-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    let link = PopopxBLELink(isCentralRole: true, canSend: true, negotiatedMTU: 185)
    let transport = Round8Transport(links: [link])
    let hub = PopopxMeshEventHub()
    let engine = PopopxMeshEngine(
        config: config,
        transport: transport,
        hub: hub,
        secrets: MeshTestSecrets(),
        groupStore: PopopxGroupStore(secrets: MeshTestSecrets(), directory: directory)
    )
    let log = Round8EventLog()
    await log.watch(hub)
    await engine.start(nickname: nickname)
    return Round8Node(engine: engine, transport: transport, log: log, link: link, directory: directory)
}

private func stopRound8Node(_ node: Round8Node) async {
    node.log.stop()
    try? FileManager.default.removeItem(at: node.directory)
    await node.engine.stop()
}

private func round8Until(timeout: TimeInterval = 3, _ condition: () async -> Bool) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if await condition() { return true }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return await condition()
}

private func round8HasPeer(_ engine: PopopxMeshEngine, meshHex: String) async -> Bool {
    let peers = await engine.peers()
    return peers.contains { $0.meshPublicKey == Data(popopxHex: meshHex) }
}

private func round8Failure<Success, Failure: Error & Equatable>(
    _ result: Result<Success, Failure>
) -> Failure? {
    guard case let .failure(error) = result else { return nil }
    return error
}

/// Drives the three-message Noise XX exchange over the scripted wire: `initiator` sends msg1 and
/// msg3, `responder` answers msg2. Returns once both ends hold an active session.
private func completeRound8Handshake(
    initiator: Round8Node,
    responder: Round8Node,
    initiatorKey: String,
    responderKey: String
) async throws {
    await initiator.engine.beginHandshake(with: responderKey)
    let sentMsg1 = await round8Until { !initiator.transport.frames(of: .noiseHandshake).isEmpty }
    #expect(sentMsg1, "the initiator sends msg1")
    guard let msg1 = initiator.transport.frames(of: .noiseHandshake).first else { return }
    responder.engine.bleTransport(responder.transport, didReceive: msg1, from: responder.link.linkID)
    let answered = await round8Until { !responder.transport.frames(of: .noiseHandshake).isEmpty }
    #expect(answered, "the responder answers msg1 with msg2")
    guard let msg2 = responder.transport.frames(of: .noiseHandshake).first else { return }
    initiator.engine.bleTransport(initiator.transport, didReceive: msg2, from: initiator.link.linkID)
    let finished = await round8Until { initiator.transport.frames(of: .noiseHandshake).count >= 2 }
    #expect(finished, "the initiator answers msg2 with msg3")
    guard let msg3 = initiator.transport.frames(of: .noiseHandshake).last else { return }
    responder.engine.bleTransport(responder.transport, didReceive: msg3, from: responder.link.linkID)
    let responderKnows = await round8Until { await round8HasPeer(responder.engine, meshHex: initiatorKey) }
    #expect(responderKnows, "msg3 installs the responder session")
    let initiatorUp = await round8Until { await initiator.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: responderKey) }
    #expect(initiatorUp, "the initiator holds a session after msg2")
    let responderUp = await round8Until { await responder.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: initiatorKey) }
    #expect(responderUp, "the responder holds a session after msg3")
}

@Suite(.serialized)
struct PopopxRound8FixTests {
    // MARK: D-R7-1 engine self-healing

    @Test("two delivery ack timeouts in a row rebuild a dead Noise session and the fresh session delivers again")
    func ackTimeoutStreakRebuildsStaleSession() async throws {
        var config = PopopxMeshConfig()
        config.handshakeTimeout = 15
        config.connectTimeout = 5
        config.maintenanceInterval = 60
        let alice = try await makeRound8Node(nickname: "Alice", config: config)
        let bob = try await makeRound8Node(nickname: "Bob", config: config)
        let aliceKey = await alice.engine.localMeshPublicKeyHex
        let bobKey = await bob.engine.localMeshPublicKeyHex

        try await withTeardown({
            try await completeRound8Handshake(
                initiator: alice,
                responder: bob,
                initiatorKey: aliceKey,
                responderKey: bobKey
            )
            let before = alice.transport.frames(of: .noiseHandshake).count
            #expect(before == 2, "msg1 + msg3")

            // One timeout can be radio loss: the session stays and no msg1 goes out.
            await alice.engine.noteDeliveryAckTimeout(peerMeshPublicKeyHex: bobKey)
            try? await Task.sleep(nanoseconds: 150_000_000)
            #expect(alice.transport.frames(of: .noiseHandshake).count == before)
            let stillActive = await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey)
            #expect(stillActive)

            // The second timeout in a row: the peer cannot be reading what we seal — reset, msg1.
            await alice.engine.noteDeliveryAckTimeout(peerMeshPublicKeyHex: bobKey)
            let resetSent = await round8Until { alice.transport.frames(of: .noiseHandshake).count > before }
            #expect(resetSent, "the second timeout resets the session and sends a fresh msg1")
            #expect(alice.transport.packets(of: .noiseHandshake).last?.payload.count == 32)
            let activeAfterReset = await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey)
            #expect(!activeAfterReset)

            // A burst while the fresh msg1 is in flight costs no extra msg1.
            let afterReset = alice.transport.frames(of: .noiseHandshake).count
            await alice.engine.noteDeliveryAckTimeout(peerMeshPublicKeyHex: bobKey)
            await alice.engine.noteDeliveryAckTimeout(peerMeshPublicKeyHex: bobKey)
            try? await Task.sleep(nanoseconds: 150_000_000)
            #expect(alice.transport.frames(of: .noiseHandshake).count == afterReset, "the in-flight handshake coalesces the burst")

            // Bob answers the fresh msg1 and the new tunnel completes on both ends.
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
            let bobAnswered = await round8Until { bob.transport.frames(of: .noiseHandshake).count >= 2 }
            #expect(bobAnswered, "bob answers the fresh msg1 with msg2")
            alice.engine.bleTransport(alice.transport, didReceive: try #require(bob.transport.frames(of: .noiseHandshake).last), from: alice.link.linkID)
            let aliceFinished = await round8Until { alice.transport.frames(of: .noiseHandshake).count > afterReset }
            #expect(aliceFinished, "alice answers msg2 with msg3")
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
            let sessionsUp = await round8Until {
                let aliceUp = await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey)
                let bobUp = await bob.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: aliceKey)
                return aliceUp && bobUp
            }
            #expect(sessionsUp, "both ends share the rebuilt session")

            // The rebuilt session carries a message again.
            try await alice.engine.send(envelope: .text(id: "r8-after-reset", body: "after reset"), to: bobKey)
            let sentText = await round8Until { !alice.transport.frames(of: .noiseEncrypted).isEmpty }
            #expect(sentText)
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseEncrypted).last), from: bob.link.linkID)
            let bobRead = await round8Until { bob.log.inboundTexts.contains("after reset") }
            #expect(bobRead, "the message sealed under the rebuilt session decrypts on bob")

            // Session up cleared the streak and the cooldown: two fresh timeouts reset again.
            let settled = alice.transport.frames(of: .noiseHandshake).count
            await alice.engine.noteDeliveryAckTimeout(peerMeshPublicKeyHex: bobKey)
            try? await Task.sleep(nanoseconds: 150_000_000)
            #expect(alice.transport.frames(of: .noiseHandshake).count == settled, "one timeout after session up is radio loss again")
            await alice.engine.noteDeliveryAckTimeout(peerMeshPublicKeyHex: bobKey)
            let resetAgain = await round8Until { alice.transport.frames(of: .noiseHandshake).count > settled }
            #expect(resetAgain, "the streak restarts after the session came up")
        }, teardown: {
            await stopRound8Node(alice)
            await stopRound8Node(bob)
        })
    }

    @Test("a frame sealed under the retired session resets the session and sends a fresh msg1")
    func undecryptableFrameResetsSessionAndSendsFreshMsg1() async throws {
        var config = PopopxMeshConfig()
        config.handshakeTimeout = 15
        config.connectTimeout = 5
        config.maintenanceInterval = 60
        let alice = try await makeRound8Node(nickname: "Alice", config: config)
        let bob = try await makeRound8Node(nickname: "Bob", config: config)
        let aliceKey = await alice.engine.localMeshPublicKeyHex
        let bobKey = await bob.engine.localMeshPublicKeyHex

        try await withTeardown({
            try await completeRound8Handshake(
                initiator: alice,
                responder: bob,
                initiatorKey: aliceKey,
                responderKey: bobKey
            )

            // Bob seals a message under the first session; it is held back from alice for now.
            try await bob.engine.send(envelope: .text(id: "r8-old-session", body: "sealed under the old session"), to: aliceKey)
            let sentOld = await round8Until { !bob.transport.frames(of: .noiseEncrypted).isEmpty }
            #expect(sentOld)
            let oldFrame = try #require(bob.transport.frames(of: .noiseEncrypted).first)

            // Alice re-handshakes (what a cold start's restored grant does); bob answers the fresh msg1.
            let beforeForce = alice.transport.frames(of: .noiseHandshake).count
            await alice.engine.forceRehandshake(with: bobKey)
            let forcedMsg1 = await round8Until { alice.transport.frames(of: .noiseHandshake).count > beforeForce }
            #expect(forcedMsg1, "forceRehandshake sends a fresh msg1")
            #expect(alice.transport.packets(of: .noiseHandshake).last?.payload.count == 32)
            let activeAfterForce = await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey)
            #expect(!activeAfterForce)

            let bobHandshakeBefore = bob.transport.frames(of: .noiseHandshake).count
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
            let bobAnswered = await round8Until { bob.transport.frames(of: .noiseHandshake).count > bobHandshakeBefore }
            #expect(bobAnswered, "bob answers the fresh msg1")
            alice.engine.bleTransport(alice.transport, didReceive: try #require(bob.transport.frames(of: .noiseHandshake).last), from: alice.link.linkID)
            let aliceFinished = await round8Until { alice.transport.frames(of: .noiseHandshake).count > beforeForce + 1 }
            #expect(aliceFinished, "alice finishes the exchange with msg3")
            let aliceSessionBack = await round8Until { await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey) }
            #expect(aliceSessionBack, "alice holds the new session")
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
            let bobSessionBack = await round8Until { await bob.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: aliceKey) }
            #expect(bobSessionBack, "bob holds the new session")

            // The frame sealed under the retired session cannot open under the new keys.
            let afterRebuild = alice.transport.frames(of: .noiseHandshake).count
            alice.engine.bleTransport(alice.transport, didReceive: oldFrame, from: alice.link.linkID)
            let healed = await round8Until { alice.transport.frames(of: .noiseHandshake).count > afterRebuild }
            #expect(healed, "an undecryptable frame resets the session and sends msg1")
            #expect(alice.transport.packets(of: .noiseHandshake).last?.payload.count == 32)
            let activeAfterHeal = await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey)
            #expect(!activeAfterHeal)

            // A second copy of the same stale frame coalesces into the msg1 already in flight.
            let afterHeal = alice.transport.frames(of: .noiseHandshake).count
            alice.engine.bleTransport(alice.transport, didReceive: oldFrame, from: alice.link.linkID)
            try? await Task.sleep(nanoseconds: 150_000_000)
            #expect(alice.transport.frames(of: .noiseHandshake).count == afterHeal, "no msg1 storm for repeated stale frames")

            // The healed handshake completes and the new session carries a message again.
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
            let bobAnsweredAgain = await round8Until { bob.transport.frames(of: .noiseHandshake).count > bobHandshakeBefore + 1 }
            #expect(bobAnsweredAgain)
            alice.engine.bleTransport(alice.transport, didReceive: try #require(bob.transport.frames(of: .noiseHandshake).last), from: alice.link.linkID)
            let aliceFinishedAgain = await round8Until { alice.transport.frames(of: .noiseHandshake).count > afterHeal }
            #expect(aliceFinishedAgain)
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
            let bothUp = await round8Until {
                let aliceUp = await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey)
                let bobUp = await bob.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: aliceKey)
                return aliceUp && bobUp
            }
            #expect(bothUp)

            try await alice.engine.send(envelope: .text(id: "r8-healed", body: "healed tunnel"), to: bobKey)
            let sentHealed = await round8Until { !alice.transport.frames(of: .noiseEncrypted).isEmpty }
            #expect(sentHealed)
            bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseEncrypted).last), from: bob.link.linkID)
            let bobReadHealed = await round8Until { bob.log.inboundTexts.contains("healed tunnel") }
            #expect(bobReadHealed)
        }, teardown: {
            await stopRound8Node(alice)
            await stopRound8Node(bob)
        })
    }

    @Test("forceRehandshake leaves an in-flight handshake alone and ignores keys that are not mesh keys")
    func forceRehandshakeGuards() async throws {
        var config = PopopxMeshConfig()
        config.handshakeTimeout = 15
        config.connectTimeout = 5
        config.maintenanceInterval = 60
        let alice = try await makeRound8Node(nickname: "Alice", config: config)
        let bob = try await makeRound8Node(nickname: "Bob", config: config)
        let bobKey = await bob.engine.localMeshPublicKeyHex

        try await withTeardown({
            await alice.engine.forceRehandshake(with: "not-a-mesh-key")
            try? await Task.sleep(nanoseconds: 150_000_000)
            #expect(alice.transport.frames(of: .noiseHandshake).isEmpty, "a malformed key sends nothing")

            await alice.engine.beginHandshake(with: bobKey)
            let sentMsg1 = await round8Until { alice.transport.frames(of: .noiseHandshake).count == 1 }
            #expect(sentMsg1)
            await alice.engine.forceRehandshake(with: bobKey)
            try? await Task.sleep(nanoseconds: 150_000_000)
            #expect(alice.transport.frames(of: .noiseHandshake).count == 1, "the fresh in-flight handshake is left alone")
        }, teardown: {
            await stopRound8Node(alice)
            await stopRound8Node(bob)
        })
    }

    // MARK: D-R7-1 restored grant renewal

    @Test("a cold-start restored grant is rebuilt under the same beaconId with a fresh nonce, and clears once cleared or granted")
    func restoredGrantRebuildsUnderSameBeacon() async throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-round8-island-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let storeURL = directory.appendingPathComponent(PopopxMeshBlindRelayIsland.fileName)
        let clock = Round8Clock(Date(timeIntervalSince1970: 1_800_000_000))
        let island = PopopxMeshIdentity.generate()
        let otherIsland = PopopxMeshIdentity.generate()
        let bridge = PopopxMeshIdentity.generate()
        let otherBridge = PopopxMeshIdentity.generate()
        let startMs = PopopxMeshReverseClock.millis(clock.now)
        let relayAddress = "smp://bridge.relay.invalid/queue-bridge"

        let first = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-round8-0001" },
            nonceProvider: { Data(repeating: 0x41, count: 16) },
            ttlSeconds: 1_200,
            fileURL: storeURL
        )
        let bundle = try await first.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 1_200,
            now: clock.now
        ).get()
        #expect(bundle.beaconId == "beacon-round8-0001")
        let firstRestored = await first.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(firstRestored == nil)

        let replyBeacon = try #require(PopopxMeshReplyBeacon(
            beaconId: bundle.beaconId,
            relayAddress: relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: startMs + 1_200_000
        ))
        let grant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: replyBeacon,
            issuedAt: startMs
        ))
        let accepted = try await first.acceptGrant(
            try #require(grant.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        ).get()
        #expect(accepted == replyBeacon)
        let inProcessRestored = await first.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(inProcessRestored == nil, "a grant taken in this process is not a restored grant")

        // Cold start: a fresh instance loads the live grant from the ledger and flags it for rebuild.
        clock.advance(2)
        let second = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-round8-0002" },
            nonceProvider: { Data(repeating: 0x42, count: 16) },
            ttlSeconds: 1_200,
            fileURL: storeURL
        )
        let restoredOnColdStart = await second.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(restoredOnColdStart == bundle.beaconId)
        let otherBridgeRestored = await second.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex, now: clock.now)
        #expect(otherBridgeRestored == nil)
        let malformedRestored = await second.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: "not-a-key", now: clock.now)
        #expect(malformedRestored == nil)

        // The renewal keeps the bridge's beaconId, mints a fresh nonce and issuedAt, and keeps the old
        // reply header until the bridge answers with a new grant.
        let renewMs = PopopxMeshReverseClock.millis(clock.now)
        let renewal = try await second.prepareRenewal(
            beaconId: bundle.beaconId,
            islandIdentity: island,
            ttlSec: 1_200,
            now: clock.now
        ).get()
        #expect(renewal.beaconId == bundle.beaconId)
        #expect(renewal.registration.beaconId == bundle.beaconId)
        #expect(renewal.registration.nonce != bundle.registration.nonce, "a renewal mints a fresh nonce so the bridge does not refuse it as a replay")
        #expect(renewal.registration.issuedAt == renewMs)
        #expect(renewal.issuedAtMs == renewMs)
        #expect(renewal.expiresAtMs == renewMs + 1_200_000)
        #expect(renewal.bridgeMeshPublicKeyHex == bridge.meshPublicKeyHex)
        let replyHeaderAfterRenewal = await second.replyBeacon(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(replyHeaderAfterRenewal == replyBeacon, "the old reply header stays until the bridge answers")
        let restoredAfterRenewal = await second.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(restoredAfterRenewal == bundle.beaconId, "the host clears the restored flag after the renewal goes out")

        // Guard rails: unknown beacon, a foreign island, a zero TTL.
        let unknown = await second.prepareRenewal(
            beaconId: "beacon-round8-9999",
            islandIdentity: island,
            ttlSec: 1_200,
            now: clock.now
        )
        #expect(round8Failure(unknown) == .unknownBeacon)
        let foreign = await second.prepareRenewal(
            beaconId: bundle.beaconId,
            islandIdentity: otherIsland,
            ttlSec: 1_200,
            now: clock.now
        )
        #expect(round8Failure(foreign) == .unknownBeacon)
        let zeroTTL = await second.prepareRenewal(
            beaconId: bundle.beaconId,
            islandIdentity: island,
            ttlSec: 0,
            now: clock.now
        )
        #expect(round8Failure(zeroTTL) == .invalidTTL)

        // The host's clear ends the rebuild for this beacon.
        await second.clearRestoredGrant(beaconId: bundle.beaconId)
        let restoredAfterClear = await second.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(restoredAfterClear == nil)

        // A fresh grant accepted after the cold start also clears the restored flag.
        clock.advance(2)
        let third = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-round8-0003" },
            nonceProvider: { Data(repeating: 0x43, count: 16) },
            ttlSeconds: 1_200,
            fileURL: storeURL
        )
        let restoredAgain = await third.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(restoredAgain == bundle.beaconId, "a still-live grant is restored again on the next cold start")
        let thirdMs = PopopxMeshReverseClock.millis(clock.now)
        let freshReply = try #require(PopopxMeshReplyBeacon(
            beaconId: bundle.beaconId,
            relayAddress: relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: thirdMs + 1_200_000
        ))
        let freshGrant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: freshReply,
            issuedAt: thirdMs
        ))
        let regranted = try await third.acceptGrant(
            try #require(freshGrant.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        ).get()
        #expect(regranted == freshReply)
        let restoredAfterRegrant = await third.restoredGrantBeaconId(forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex, now: clock.now)
        #expect(restoredAfterRegrant == nil, "the bridge's fresh grant is the rebuild's answer")
    }

    // MARK: D-R7-3 synthetic read state

    @Test("legacy synthetic rows decode as unread and the read mark persists across a reopen")
    func syntheticReadStateRoundTrips() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-round8-synthetic-read-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sender = PopopxMeshIdentity.generate()

        // Rows persisted before `read` existed decode as unread.
        let fullSynthetic = PopopxMeshSyntheticInboxMessage(
            localItemId: -31,
            messageId: "R8-LEGACY-SYN",
            text: "legacy",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 100,
            targetContactId: 20
        )
        let syntheticEncoded = try JSONEncoder().encode(fullSynthetic)
        var syntheticObject = try #require(JSONSerialization.jsonObject(with: syntheticEncoded) as? [String: Any])
        syntheticObject.removeValue(forKey: "read")
        let legacySyntheticData = try JSONSerialization.data(withJSONObject: syntheticObject)
        let legacySynthetic = try JSONDecoder().decode(PopopxMeshSyntheticInboxMessage.self, from: legacySyntheticData)
        #expect(!legacySynthetic.read)
        #expect(legacySynthetic.messageId == "R8-LEGACY-SYN")

        let fullReverse = PopopxMeshReverseReceivedMessage(
            localItemId: -32,
            messageId: "R8-LEGACY-REV",
            packetId: "packet-legacy",
            beaconId: "beacon-legacy-0001",
            text: "legacy",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 100,
            targetContactId: 20
        )
        let reverseEncoded = try JSONEncoder().encode(fullReverse)
        var reverseObject = try #require(JSONSerialization.jsonObject(with: reverseEncoded) as? [String: Any])
        reverseObject.removeValue(forKey: "read")
        let legacyReverseData = try JSONSerialization.data(withJSONObject: reverseObject)
        let legacyReverse = try JSONDecoder().decode(PopopxMeshReverseReceivedMessage.self, from: legacyReverseData)
        #expect(!legacyReverse.read)
        #expect(legacyReverse.messageId == "R8-LEGACY-REV")

        // A marked copy flips the flag and keeps every other field; the source stays a value.
        let markedSynthetic = fullSynthetic.withRead()
        #expect(markedSynthetic.read)
        #expect(!fullSynthetic.read)
        #expect(markedSynthetic.messageId == fullSynthetic.messageId)
        #expect(markedSynthetic.text == fullSynthetic.text)
        #expect(markedSynthetic.senderPublicKey == fullSynthetic.senderPublicKey)
        #expect(markedSynthetic.targetContactId == fullSynthetic.targetContactId)
        let markedReverse = fullReverse.withRead()
        #expect(markedReverse.read)
        #expect(!fullReverse.read)
        #expect(markedReverse.packetId == fullReverse.packetId)
        #expect(markedReverse.beaconId == fullReverse.beaconId)

        // Synthetic store: mark by router UUID, by stamped wire id (case-insensitive), and persist.
        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        #expect(try syntheticStore.append(fullSynthetic))
        #expect(syntheticStore.message(messageId: "R8-LEGACY-SYN")?.read == false)
        #expect(try syntheticStore.setRead(matchingId: "R8-LEGACY-SYN"))
        #expect(try syntheticStore.setRead(matchingId: "R8-LEGACY-SYN") == false, "the second mark is a no-op")
        #expect(syntheticStore.message(messageId: "R8-LEGACY-SYN")?.read == true)

        let sharedSynthetic = PopopxMeshSyntheticInboxMessage(
            localItemId: -33,
            messageId: "R8-SYN-SHARED",
            text: "shared",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 200,
            targetContactId: 20,
            sharedMsgId: "R8-WIRE-SHARED"
        )
        #expect(try syntheticStore.append(sharedSynthetic))
        #expect(try syntheticStore.setRead(matchingId: "r8-wire-shared"), "the stamped wire id matches case-insensitively")
        #expect(syntheticStore.message(messageId: "R8-SYN-SHARED")?.read == true)
        #expect(try syntheticStore.setRead(matchingId: "R8-MISSING") == false)
        #expect(try syntheticStore.setRead(matchingId: "   ") == false)

        let reopenedSynthetic = PopopxMeshSyntheticInboxStore(fileURL: syntheticStore.fileURL)
        #expect(reopenedSynthetic.message(messageId: "R8-LEGACY-SYN")?.read == true)
        #expect(reopenedSynthetic.message(messageId: "R8-SYN-SHARED")?.read == true)

        // Reverse store: same contract.
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        #expect(try reverseStore.append(fullReverse))
        #expect(try reverseStore.setRead(matchingId: "R8-LEGACY-REV"))
        #expect(try reverseStore.setRead(matchingId: "R8-LEGACY-REV") == false)
        let secondReverse = PopopxMeshReverseReceivedMessage(
            localItemId: -34,
            messageId: "R8-REV-SHARED",
            packetId: "packet-shared",
            beaconId: "beacon-legacy-0001",
            text: "shared",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 300,
            targetContactId: 20,
            sharedMsgId: "R8-REV-WIRE-SHARED"
        )
        #expect(try reverseStore.append(secondReverse))
        #expect(try reverseStore.setRead(matchingId: "r8-rev-wire-shared"))
        #expect(try reverseStore.setRead(matchingId: "R8-REV-MISSING") == false)
        let reopenedReverse = PopopxMeshReverseInboxStore(fileURL: reverseStore.fileURL)
        #expect(reopenedReverse.message(messageId: "R8-LEGACY-REV")?.read == true)
        #expect(reopenedReverse.message(messageId: "R8-REV-SHARED")?.read == true)
    }

    @Test("a main SMP copy replacing an already-read synthetic row reports the read state")
    func mainCopyReplacingReadSyntheticRowReportsMatchedRead() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-round8-merge-read-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sender = PopopxMeshIdentity.generate()
        let contactId: Int64 = 20
        let duplicateContactId: Int64 = 33

        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )

        func syntheticRow(_ id: String) -> PopopxMeshSyntheticInboxMessage {
            PopopxMeshSyntheticInboxMessage(
                localItemId: -41,
                messageId: id,
                text: "reply",
                senderPublicKey: sender.publicKey,
                receivedAtMs: 100,
                targetContactId: contactId
            )
        }

        // Same contact: a read synthetic row is promoted, and the caller is told to keep it read.
        #expect(try syntheticStore.append(syntheticRow("R8-MERGE-READ")))
        #expect(try syntheticStore.setRead(matchingId: "R8-MERGE-READ"))
        let readOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: "R8-MERGE-READ",
            inboundContactId: contactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(readOutcome.matched)
        #expect(readOutcome.shouldRemoveSyntheticRows)
        #expect(!readOutcome.crossContactRetained)
        #expect(readOutcome.matchedRead, "the main copy must land read instead of adding an unread badge")
        #expect(!syntheticStore.contains(messageId: "R8-MERGE-READ"))

        // Control: an unread row reports unread.
        #expect(try syntheticStore.append(syntheticRow("R8-MERGE-UNREAD")))
        let unreadOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: "R8-MERGE-UNREAD",
            inboundContactId: contactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(unreadOutcome.matched)
        #expect(unreadOutcome.shouldRemoveSyntheticRows)
        #expect(!unreadOutcome.matchedRead)

        // Cross-contact duplicate: the friend chat's read bubble stays and the report carries read.
        #expect(try syntheticStore.append(syntheticRow("R8-MERGE-CROSS-READ").withRead()))
        let crossOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: "R8-MERGE-CROSS-READ",
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(crossOutcome.matched)
        #expect(crossOutcome.crossContactRetained)
        #expect(crossOutcome.suppressDuplicateInbound)
        #expect(crossOutcome.matchedRead)
        #expect(syntheticStore.contains(messageId: "R8-MERGE-CROSS-READ"), "the original bubble stays in the friend chat")

        // A reverse-ledger entry marked through its stamped wire id carries read into the merge.
        let reverseRead = PopopxMeshReverseReceivedMessage(
            localItemId: -42,
            messageId: "R8-REV-MERGE-READ",
            packetId: "packet-rev-merge",
            beaconId: "beacon-merge-0001",
            text: "reply",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 100,
            targetContactId: contactId,
            sharedMsgId: "R8-REV-WIRE-READ"
        )
        #expect(try reverseStore.append(reverseRead))
        #expect(try reverseStore.setRead(matchingId: "R8-REV-WIRE-READ"))
        let reverseOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: "R8-REV-WIRE-READ",
            inboundContactId: contactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(reverseOutcome.matched)
        #expect(reverseOutcome.shouldRemoveSyntheticRows)
        #expect(reverseOutcome.matchedRead)
        #expect(!reverseStore.contains(messageId: "R8-REV-MERGE-READ"))
    }
}

private final class Round8Clock: @unchecked Sendable {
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
