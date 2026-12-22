//
//  PopopxMeshHandshakeTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The Noise XX handshake is three messages, not one. The engine used to emit msg1 and then wait for
//  a reply it never produced itself: msg2 on the responder and msg3 on the initiator were never asked
//  of the handshake state, so every private message waited out its timeout and failed with
//  `noSessionWithPeer`. These tests drive the three messages across a scripted wire, one hop at a
//  time, and check the two failure paths around them: an unanswered msg1 expires on
//  `handshakeTimeout` and leaks no parked state into the retry, and a lost msg2 is recovered when the
//  initiator's retry sends a fresh msg1 the responder can accept in place of its abandoned seat.
//
//  The wire is a fake on purpose; a real two-phone BLE exchange is not verified here.
//

import Foundation
import PopopxMeshKit
import Testing

// MARK: - Doubles

private final class HandshakeTransport: PopopxBLETransporting, @unchecked Sendable {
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

    func clearFrames() {
        lock.withLock { sentFrames.removeAll() }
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

private final class HandshakeEventLog: @unchecked Sendable {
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

    var deliveryAcks: [String] {
        lock.withLock {
            events.compactMap { event in
                guard case let .inbound(message) = event,
                      case let .control(frame) = message.body,
                      case let .deliveryAck(id) = frame else { return nil }
                return id
            }
        }
    }

    var failures: [PopopxMeshSendFailure] {
        lock.withLock {
            events.compactMap { event in
                guard case let .sendFailed(_, _, reason) = event else { return nil }
                return reason
            }
        }
    }
}

private struct HandshakeHarnessFailure: Error, CustomStringConvertible {
    let description: String
    init(_ message: String) { self.description = message }
}

private func handshakeDirectory() throws -> URL {
    let url = URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        .appendingPathComponent("popopx-handshake-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

private func handshakeUntil(timeout: TimeInterval = 3, _ condition: () async -> Bool) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if await condition() { return true }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return await condition()
}

private func makeHandshakeNode(
    nickname: String,
    config: PopopxMeshConfig = PopopxMeshConfig()
) async throws -> (
    engine: PopopxMeshEngine,
    transport: HandshakeTransport,
    log: HandshakeEventLog,
    link: PopopxBLELink,
    directory: URL
) {
    let directory = try handshakeDirectory()
    let link = PopopxBLELink(isCentralRole: true, canSend: true, negotiatedMTU: 185)
    let transport = HandshakeTransport(links: [link])
    let hub = PopopxMeshEventHub()
    let engine = PopopxMeshEngine(
        config: config,
        transport: transport,
        hub: hub,
        secrets: MeshTestSecrets(),
        groupStore: PopopxGroupStore(secrets: MeshTestSecrets(), directory: directory)
    )
    let log = HandshakeEventLog()
    await log.watch(hub)
    await engine.start(nickname: nickname)
    return (engine, transport, log, link, directory)
}

private func hasPeer(_ engine: PopopxMeshEngine, meshHex: String) async -> Bool {
    let peers = await engine.peers()
    return peers.contains { $0.meshPublicKey == Data(popopxHex: meshHex) }
}

private func expectNoSession(_ error: any Error) {
    guard let sendError = error as? PopopxMeshSendError else {
        Issue.record("expected PopopxMeshSendError, got \(error)")
        return
    }
    #expect(sendError.failure == .noSessionWithPeer)
}

// MARK: - The three messages

@Test("a Noise XX handshake emits msg1, msg2 and msg3 on the wire and both sides end with a session")
func handshakeExchangesAllThreeMessages() async throws {
    let alice = try await makeHandshakeNode(nickname: "Alice")
    let bob = try await makeHandshakeNode(nickname: "Bob")
    let aliceKey = await alice.engine.localMeshPublicKeyHex
    let bobKey = await bob.engine.localMeshPublicKeyHex

    try await withTeardown {
        await alice.engine.beginHandshake(with: bobKey)
        let sentMsg1 = await handshakeUntil { !alice.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(sentMsg1, "the initiator sends msg1")
        let msg1 = try #require(alice.transport.packets(of: .noiseHandshake).first)
        #expect(msg1.payload.count == 32, "msg1 is the ephemeral key alone")

        bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).first), from: bob.link.linkID)
        let bobAnswered = await handshakeUntil { !bob.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(bobAnswered, "the responder answers msg1 with msg2")
        let msg2 = try #require(bob.transport.packets(of: .noiseHandshake).first)
        #expect(msg2.payload.count == 96, "msg2 is e, ee, s, es and the empty payload field")

        alice.engine.bleTransport(alice.transport, didReceive: try #require(bob.transport.frames(of: .noiseHandshake).first), from: alice.link.linkID)
        let aliceFinished = await handshakeUntil { alice.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(aliceFinished, "the initiator answers msg2 with msg3")
        let msg3 = try #require(alice.transport.packets(of: .noiseHandshake).last)
        #expect(msg3.payload.count == 64, "msg3 is s, se and the empty payload field")

        bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
        let bobHasAlice = await handshakeUntil { await hasPeer(bob.engine, meshHex: aliceKey) }
        #expect(bobHasAlice, "msg3 installs the responder session under the initiator's proven key")
        let aliceHasBob = await hasPeer(alice.engine, meshHex: bobKey)
        #expect(aliceHasBob, "msg2 installed the initiator session under the peer's key")

        try await alice.engine.send(envelope: .text(id: "hs-out-1", body: "hello from initiator"), to: bobKey)
        let encryptedFromAlice = await handshakeUntil { !alice.transport.frames(of: .noiseEncrypted).isEmpty }
        #expect(encryptedFromAlice)
        let toBob = try #require(alice.transport.frames(of: .noiseEncrypted).first)
        bob.engine.bleTransport(bob.transport, didReceive: toBob, from: bob.link.linkID)
        let bobRead = await handshakeUntil { bob.log.inboundTexts.contains("hello from initiator") }
        #expect(bobRead, "the responder decrypts with the session it finalized from msg3")

        try await bob.engine.send(envelope: .text(id: "hs-reply-1", body: "hello from responder"), to: aliceKey)
        let encryptedFromBob = await handshakeUntil { bob.transport.frames(of: .noiseEncrypted).count >= 2 }
        #expect(encryptedFromBob, "the responder's reply follows its delivery acknowledgement")
        for frame in bob.transport.frames(of: .noiseEncrypted) {
            alice.engine.bleTransport(alice.transport, didReceive: frame, from: alice.link.linkID)
        }
        let aliceRead = await handshakeUntil { alice.log.inboundTexts.contains("hello from responder") }
        #expect(aliceRead, "the initiator decrypts the reply with the session it finalized after msg3")
    } teardown: {
        alice.log.stop()
        bob.log.stop()
        try? FileManager.default.removeItem(at: alice.directory)
        try? FileManager.default.removeItem(at: bob.directory)
        await alice.engine.stop()
        await bob.engine.stop()
    }
}

// MARK: - Transport write failure

@Test("hasActiveNoiseSession tracks a live direct link, not the leftover session value")
func activeNoiseSessionRequiresOpenDirectLink() async throws {
    let alice = try await makeHandshakeNode(nickname: "Alice")
    let bob = try await makeHandshakeNode(nickname: "Bob")
    let aliceKey = await alice.engine.localMeshPublicKeyHex
    let bobKey = await bob.engine.localMeshPublicKeyHex

    try await withTeardown({
        #expect(!(await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey)))

        await alice.engine.beginHandshake(with: bobKey)
        let sentMsg1 = await handshakeUntil { !alice.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(sentMsg1)
        let msg1 = try #require(alice.transport.frames(of: .noiseHandshake).first)
        bob.engine.bleTransport(bob.transport, didReceive: msg1, from: bob.link.linkID)
        let bobAnswered = await handshakeUntil { !bob.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(bobAnswered)
        let msg2 = try #require(bob.transport.frames(of: .noiseHandshake).first)
        alice.engine.bleTransport(alice.transport, didReceive: msg2, from: alice.link.linkID)
        let aliceFinished = await handshakeUntil { alice.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(aliceFinished)
        let msg3 = try #require(alice.transport.frames(of: .noiseHandshake).last)
        bob.engine.bleTransport(bob.transport, didReceive: msg3, from: bob.link.linkID)
        let bobHasAlice = await handshakeUntil { await hasPeer(bob.engine, meshHex: aliceKey) }
        #expect(bobHasAlice)

        #expect(await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey))
        #expect(await bob.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: aliceKey))
        #expect(!(await bob.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: String(repeating: "0", count: 64))))

        // A closed link keeps its old session value; the query must not treat it as active.
        bob.engine.bleTransport(bob.transport, didClose: bob.link.linkID, error: nil)
        let bobClosed = await handshakeUntil { !(await bob.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: aliceKey)) }
        #expect(bobClosed, "a closed direct link is no longer an active Noise session")
        #expect(await alice.engine.hasActiveNoiseSession(peerMeshPublicKeyHex: bobKey), "the other side's own link is still open")
    }, teardown: {
        await alice.engine.stop()
        await bob.engine.stop()
        alice.log.stop()
        bob.log.stop()
    })
}

@Test("a failed write on a link does not drop the Noise session, so the peer's ack and reply still decrypt")
func writeFailureKeepsNoiseSession() async throws {
    let alice = try await makeHandshakeNode(nickname: "Alice")
    let bob = try await makeHandshakeNode(nickname: "Bob")
    let aliceKey = await alice.engine.localMeshPublicKeyHex
    let bobKey = await bob.engine.localMeshPublicKeyHex

    try await withTeardown {
        await alice.engine.beginHandshake(with: bobKey)
        let sentMsg1 = await handshakeUntil { !alice.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(sentMsg1)
        bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).first), from: bob.link.linkID)
        let bobAnswered = await handshakeUntil { !bob.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(bobAnswered)
        alice.engine.bleTransport(alice.transport, didReceive: try #require(bob.transport.frames(of: .noiseHandshake).first), from: alice.link.linkID)
        let aliceFinished = await handshakeUntil { alice.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(aliceFinished)
        bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
        let bobHasAlice = await handshakeUntil { await hasPeer(bob.engine, meshHex: aliceKey) }
        #expect(bobHasAlice)

        try await alice.engine.send(envelope: .text(id: "keep-1", body: "first"), to: bobKey)
        let sentMessage = await handshakeUntil { !alice.transport.frames(of: .noiseEncrypted).isEmpty }
        #expect(sentMessage)
        let messageFrame = try #require(alice.transport.frames(of: .noiseEncrypted).first)
        bob.engine.bleTransport(bob.transport, didReceive: messageFrame, from: bob.link.linkID)
        let bobRead = await handshakeUntil { bob.log.inboundTexts.contains("first") }
        #expect(bobRead)
        let ackSent = await handshakeUntil { !bob.transport.frames(of: .noiseEncrypted).isEmpty }
        #expect(ackSent)
        let ackFrame = try #require(bob.transport.frames(of: .noiseEncrypted).first)

        let failuresBefore = alice.log.failures.count
        alice.engine.bleTransport(
            alice.transport,
            didFailToSend: messageFrame,
            to: alice.link.linkID,
            error: PopopxBLETransportError.linkNotFound(alice.link.linkID)
        )
        let failureReported = await handshakeUntil { alice.log.failures.count > failuresBefore }
        #expect(failureReported)

        alice.engine.bleTransport(alice.transport, didReceive: ackFrame, from: alice.link.linkID)
        let ackRead = await handshakeUntil { alice.log.deliveryAcks.contains("keep-1") }
        #expect(ackRead, "the delivery ack must decrypt through the session the failed write must not clear")

        try await bob.engine.send(envelope: .text(id: "keep-reply", body: "still here"), to: aliceKey)
        let replySent = await handshakeUntil { bob.transport.frames(of: .noiseEncrypted).count >= 2 }
        #expect(replySent)
        if let replyFrame = bob.transport.frames(of: .noiseEncrypted).last {
            alice.engine.bleTransport(alice.transport, didReceive: replyFrame, from: alice.link.linkID)
        }
        let aliceRead = await handshakeUntil { alice.log.inboundTexts.contains("still here") }
        #expect(aliceRead, "the reply must decrypt through the same session after the write failure")
    } teardown: {
        alice.log.stop()
        bob.log.stop()
        try? FileManager.default.removeItem(at: alice.directory)
        try? FileManager.default.removeItem(at: bob.directory)
        await alice.engine.stop()
        await bob.engine.stop()
    }
}

// MARK: - Timeout and retry

@Test("a silent peer times out on handshakeTimeout and the next send emits a fresh msg1")
func stalledHandshakeTimesOutAndRetriesFresh() async throws {
    var config = PopopxMeshConfig()
    config.handshakeTimeout = 0.15
    config.connectTimeout = 5
    config.maintenanceInterval = 60
    let alice = try await makeHandshakeNode(nickname: "Alice", config: config)
    let bob = try await makeHandshakeNode(nickname: "Bob")
    let bobKey = await bob.engine.localMeshPublicKeyHex

    try await withTeardown {
        let started = Date()
        do {
            try await alice.engine.send(envelope: .text(id: "stall-1", body: "first"), to: bobKey)
            Issue.record("a send whose handshake gets no reply must fail")
        } catch {
            expectNoSession(error)
        }
        let elapsed = Date().timeIntervalSince(started)
        #expect(elapsed >= 0.1, "the send waited for the handshake timeout")
        #expect(elapsed < 2, "the wait follows handshakeTimeout (0.15 s), not connectTimeout (5 s)")
        let firstRun = alice.transport.packets(of: .noiseHandshake)
        #expect(firstRun.count == 1, "one unanswered msg1 goes out")
        #expect(firstRun.first?.payload.count == 32)
        alice.transport.clearFrames()

        do {
            try await alice.engine.send(envelope: .text(id: "stall-2", body: "second"), to: bobKey)
            Issue.record("the second send also gets no reply")
        } catch {
            expectNoSession(error)
        }
        let secondRun = alice.transport.packets(of: .noiseHandshake)
        #expect(secondRun.count == 1, "the stalled handshake is dropped, so the retry does not wedge")
        #expect(secondRun.first?.payload.count == 32)
        #expect(secondRun.first?.payload != firstRun.first?.payload, "the retry starts a fresh exchange")
    } teardown: {
        alice.log.stop()
        bob.log.stop()
        try? FileManager.default.removeItem(at: alice.directory)
        try? FileManager.default.removeItem(at: bob.directory)
        await alice.engine.stop()
        await bob.engine.stop()
    }
}

@Test("a lost msg2 is recovered when the initiator's retry replaces the responder's abandoned seat")
func lostMsg2IsRecoveredByARetriedMsg1() async throws {
    var aliceConfig = PopopxMeshConfig()
    aliceConfig.handshakeTimeout = 0.15
    aliceConfig.connectTimeout = 5
    aliceConfig.maintenanceInterval = 60
    var bobConfig = PopopxMeshConfig()
    bobConfig.handshakeTimeout = 15
    bobConfig.maintenanceInterval = 60
    let alice = try await makeHandshakeNode(nickname: "Alice", config: aliceConfig)
    let bob = try await makeHandshakeNode(nickname: "Bob", config: bobConfig)
    let aliceKey = await alice.engine.localMeshPublicKeyHex
    let bobKey = await bob.engine.localMeshPublicKeyHex

    try await withTeardown {
        let firstSend = Task {
            try await alice.engine.send(envelope: .text(id: "lost-1", body: "first try"), to: bobKey)
        }
        let msg1Left = await handshakeUntil { !alice.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(msg1Left)
        bob.engine.bleTransport(
            bob.transport,
            didReceive: try #require(alice.transport.frames(of: .noiseHandshake).first),
            from: bob.link.linkID
        )
        let msg2Left = await handshakeUntil { !bob.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(msg2Left, "the responder produced msg2, and this test drops it")
        #expect(alice.transport.frames(of: .noiseEncrypted).isEmpty)

        let firstResult = await firstSend.result
        if case .success = firstResult {
            Issue.record("the first send cannot succeed while msg2 is lost")
        }
        if case let .failure(error) = firstResult {
            expectNoSession(error)
        }
        alice.transport.clearFrames()

        let secondSend = Task {
            try await alice.engine.send(envelope: .text(id: "lost-2", body: "second try"), to: bobKey)
        }
        let retryMsg1Left = await handshakeUntil { !alice.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(retryMsg1Left, "the retry starts with a fresh msg1")

        // The responder's parked seat was built for the first msg1. Consuming the fresh msg1 against it
        // fails, the seat is dropped, and the same frame is accepted as a new msg1 that produces msg2.
        bob.engine.bleTransport(
            bob.transport,
            didReceive: try #require(alice.transport.frames(of: .noiseHandshake).first),
            from: bob.link.linkID
        )
        let retryMsg2Left = await handshakeUntil { bob.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(retryMsg2Left, "the responder abandons its stale seat and answers the retry with a fresh msg2")
        let retryMsg2Frame = try #require(bob.transport.frames(of: .noiseHandshake).last)
        let retryMsg2 = try #require(bob.transport.packets(of: .noiseHandshake).last)
        #expect(retryMsg2.payload.count == 96)
        bob.transport.clearFrames()

        alice.engine.bleTransport(
            alice.transport,
            didReceive: retryMsg2Frame,
            from: alice.link.linkID
        )
        let retryMsg3Left = await handshakeUntil { alice.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(retryMsg3Left, "the initiator consumes msg2 and sends msg3")
        let retryMsg3 = try #require(alice.transport.packets(of: .noiseHandshake).last)
        #expect(retryMsg3.payload.count == 64)

        bob.engine.bleTransport(
            bob.transport,
            didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last),
            from: bob.link.linkID
        )
        let responderHasAlice = await handshakeUntil { await hasPeer(bob.engine, meshHex: aliceKey) }
        #expect(responderHasAlice, "the retried handshake installs the session")
        let secondResult = await secondSend.result
        if case let .failure(error) = secondResult {
            Issue.record("the retried send must complete the handshake first: \(error)")
        }

        let encrypted = try #require(alice.transport.frames(of: .noiseEncrypted).last)
        bob.engine.bleTransport(bob.transport, didReceive: encrypted, from: bob.link.linkID)
        let delivered = await handshakeUntil { bob.log.inboundTexts.contains("second try") }
        #expect(delivered, "the message that waited through the retry decrypts on the responder")
    } teardown: {
        alice.log.stop()
        bob.log.stop()
        try? FileManager.default.removeItem(at: alice.directory)
        try? FileManager.default.removeItem(at: bob.directory)
        await alice.engine.stop()
        await bob.engine.stop()
    }
}

// MARK: - Simultaneous msg1 collision

@Test("a simultaneous msg1 collision answers each msg1 once and refuses the crossed msg2s instead of ping-ponging")
func simultaneousMsg1CollisionDoesNotPingPong() async throws {
    var aliceConfig = PopopxMeshConfig()
    aliceConfig.handshakeTimeout = 15
    aliceConfig.connectTimeout = 5
    aliceConfig.maintenanceInterval = 60
    var bobConfig = PopopxMeshConfig()
    bobConfig.handshakeTimeout = 15
    bobConfig.connectTimeout = 5
    bobConfig.maintenanceInterval = 60
    let alice = try await makeHandshakeNode(nickname: "Alice", config: aliceConfig)
    let bob = try await makeHandshakeNode(nickname: "Bob", config: bobConfig)
    let aliceKey = await alice.engine.localMeshPublicKeyHex
    let bobKey = await bob.engine.localMeshPublicKeyHex

    try await withTeardown {
        // Both sides open a handshake at once: each parks an initiator seat and sends msg1.
        await alice.engine.beginHandshake(with: bobKey)
        await bob.engine.beginHandshake(with: aliceKey)
        let aliceSent = await handshakeUntil { alice.transport.frames(of: .noiseHandshake).count >= 1 }
        #expect(aliceSent, "Alice sends her msg1")
        let bobSent = await handshakeUntil { bob.transport.frames(of: .noiseHandshake).count >= 1 }
        #expect(bobSent, "Bob sends his msg1")
        let aliceMsg1Frame = try #require(alice.transport.frames(of: .noiseHandshake).first)
        let bobMsg1Frame = try #require(bob.transport.frames(of: .noiseHandshake).first)
        let aliceMsg1 = try #require(alice.transport.packets(of: .noiseHandshake).first)
        let bobMsg1 = try #require(bob.transport.packets(of: .noiseHandshake).first)
        #expect(aliceMsg1.payload.count == 32)
        #expect(bobMsg1.payload.count == 32)

        // Cross the two msg1s: each side's parked initiator refuses a msg1, abandons that seat, and
        // answers the other side's msg1 as a fresh responder with one msg2.
        bob.engine.bleTransport(bob.transport, didReceive: aliceMsg1Frame, from: bob.link.linkID)
        let bobAnswered = await handshakeUntil { bob.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(bobAnswered, "Bob answers Alice's msg1 with msg2")
        alice.engine.bleTransport(alice.transport, didReceive: bobMsg1Frame, from: alice.link.linkID)
        let aliceAnswered = await handshakeUntil { alice.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(aliceAnswered, "Alice answers Bob's msg1 with msg2")
        let aliceToBobMsg2Frame = try #require(alice.transport.frames(of: .noiseHandshake).last)
        let bobToAliceMsg2Frame = try #require(bob.transport.frames(of: .noiseHandshake).last)
        let aliceToBobMsg2 = try #require(alice.transport.packets(of: .noiseHandshake).last)
        let bobToAliceMsg2 = try #require(bob.transport.packets(of: .noiseHandshake).last)
        #expect(aliceToBobMsg2.payload.count == 96, "the responder reply is a real msg2")
        #expect(bobToAliceMsg2.payload.count == 96, "the responder reply is a real msg2")

        // Cross the two msg2s: each side refuses the other's msg2 against its parked responder
        // seat. A fresh responder must not take that 96-byte frame for another msg1 and answer it
        // with yet another msg2 — that would be a reply ping-pong, not a handshake.
        alice.transport.clearFrames()
        bob.transport.clearFrames()
        bob.engine.bleTransport(bob.transport, didReceive: aliceToBobMsg2Frame, from: bob.link.linkID)
        alice.engine.bleTransport(alice.transport, didReceive: bobToAliceMsg2Frame, from: alice.link.linkID)
        try await Task.sleep(nanoseconds: 400_000_000)
        #expect(bob.transport.frames(of: .noiseHandshake).isEmpty, "Bob must not answer a crossed msg2 with another msg2")
        #expect(alice.transport.frames(of: .noiseHandshake).isEmpty, "Alice must not answer a crossed msg2 with another msg2")

        // Both sides are idle again once the collision is refused; a fresh msg1 from either side
        // completes the normal three-message exchange.
        await bob.engine.beginHandshake(with: aliceKey)
        let freshMsg1Sent = await handshakeUntil { !bob.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(freshMsg1Sent, "Bob's fresh msg1 goes out after the collision")
        let freshMsg1 = try #require(bob.transport.packets(of: .noiseHandshake).last)
        #expect(freshMsg1.payload.count == 32)
        alice.engine.bleTransport(alice.transport, didReceive: try #require(bob.transport.frames(of: .noiseHandshake).last), from: alice.link.linkID)
        let freshMsg2Sent = await handshakeUntil { !alice.transport.frames(of: .noiseHandshake).isEmpty }
        #expect(freshMsg2Sent, "Alice answers the fresh msg1 with msg2")
        let freshMsg2 = try #require(alice.transport.packets(of: .noiseHandshake).last)
        #expect(freshMsg2.payload.count == 96)
        bob.engine.bleTransport(bob.transport, didReceive: try #require(alice.transport.frames(of: .noiseHandshake).last), from: bob.link.linkID)
        let freshMsg3Sent = await handshakeUntil { bob.transport.frames(of: .noiseHandshake).count >= 2 }
        #expect(freshMsg3Sent, "Bob finishes with msg3")
        let freshMsg3 = try #require(bob.transport.packets(of: .noiseHandshake).last)
        #expect(freshMsg3.payload.count == 64)
        alice.engine.bleTransport(alice.transport, didReceive: try #require(bob.transport.frames(of: .noiseHandshake).last), from: alice.link.linkID)
        let aliceHasBob = await handshakeUntil { await hasPeer(alice.engine, meshHex: bobKey) }
        #expect(aliceHasBob, "the fresh handshake installs the session on Alice")
        let bobHasAlice = await handshakeUntil { await hasPeer(bob.engine, meshHex: aliceKey) }
        #expect(bobHasAlice, "the fresh handshake installs the session on Bob")
    } teardown: {
        alice.log.stop()
        bob.log.stop()
        try? FileManager.default.removeItem(at: alice.directory)
        try? FileManager.default.removeItem(at: bob.directory)
        await alice.engine.stop()
        await bob.engine.stop()
    }
}
