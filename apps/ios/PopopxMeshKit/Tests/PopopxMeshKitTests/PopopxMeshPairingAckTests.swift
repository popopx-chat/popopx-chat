//
//  PopopxMeshPairingAckTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  PairingAck is addressed to the node that is being told it is paired: the frame carries the
//  receiver's key, and each side validates that spelling (plus the sender's own key for older peers).
//  These tests drive module 3 through its hub and outbound seam, with no radio.
//

import Foundation
@testable import PopopxMeshKit
import Testing

private final class PairingAckSecrets: PopopxMeshSecretStoring, @unchecked Sendable {
    private let lock = TestMutex()
    private var items: [String: Data] = [:]

    private static func key(_ service: String, _ account: String) -> String { service + "\u{1}" + account }

    func data(service: String, account: String) throws -> Data? {
        lock.withLock { items[Self.key(service, account)] }
    }

    func set(_ data: Data, service: String, account: String) throws {
        lock.withLock { items[Self.key(service, account)] = data }
    }

    func remove(service: String, account: String) throws {
        lock.withLock { items[Self.key(service, account)] = nil }
    }

    func removeAll(service: String) throws {
        lock.withLock {
            items = items.filter { !$0.key.hasPrefix(service + "\u{1}") }
        }
    }
}

private actor PairingAckCore: PopopxOfflineChatCore {
    func createOfflineInvite(incognito: Bool) async throws -> PopopxOfflineInvite {
        PopopxOfflineInvite(inviteLink: "popopx:/contact#/?v=2&invite=fixture", tempConnId: 41)
    }

    func acceptOfflineInvite(_ inviteLink: String, incognito: Bool) async throws -> PopopxOfflineAcceptance {
        PopopxOfflineAcceptance(tempConnId: 42, kind: .confirmation)
    }

    func discardPendingConnection(tempConnId: Int64) async {}
}

private actor PairingAckOutbound: PopopxMeshOutbound {
    let localKeyHex: String
    private(set) var sent: [(envelope: PopopxMeshEnvelope, peer: String)] = []

    init(localKeyHex: String) {
        self.localKeyHex = localKeyHex
    }

    var localMeshPublicKeyHex: String { localKeyHex }

    func send(envelope: PopopxMeshEnvelope, to meshPublicKeyHex: String) async throws(PopopxMeshSendError) {
        sent.append((envelope, meshPublicKeyHex))
    }

    func sendBroadcast(text: String) async throws(PopopxMeshSendError) {}
}

private struct PairingAckHarness {
    let manager: ManualPairingManager
    let outbound: PairingAckOutbound
    let hub: PopopxMeshEventHub
    let suiteName: String
    let localKey: String
    let peerKey: String
    let peerData: Data
}

private func pairingAckHex(_ byte: UInt8) -> String {
    String(repeating: String(format: "%02x", byte), count: 32)
}

private func makePairingAckHarness(
    localByte: UInt8 = 0xAA,
    peerByte: UInt8 = 0xBB
) async throws -> PairingAckHarness {
    let suiteName = "chat.popopx.mesh.pairing-ack.\(UUID().uuidString)"
    guard let defaults = UserDefaults(suiteName: suiteName) else {
        throw PairingAckHarnessError("UserDefaults suite unavailable")
    }
    let secrets = PairingAckSecrets()
    let store = IdentityMappingStore(defaults: defaults, secrets: secrets)
    let localKey = pairingAckHex(localByte)
    let peerKey = pairingAckHex(peerByte)
    let peerData = try #require(Data(popopxHex: peerKey))
    let hub = PopopxMeshEventHub()
    let outbound = PairingAckOutbound(localKeyHex: localKey)
    let bridge = PopopxOfflineBridge(core: PairingAckCore(), store: store)
    let manager = ManualPairingManager(outbound: outbound, bridge: bridge, store: store, hub: hub)
    await manager.startObserving()
    return PairingAckHarness(
        manager: manager,
        outbound: outbound,
        hub: hub,
        suiteName: suiteName,
        localKey: localKey,
        peerKey: peerKey,
        peerData: peerData
    )
}

private struct PairingAckHarnessError: Error, CustomStringConvertible {
    let description: String
    init(_ description: String) { self.description = description }
}

private func pairingAckInbound(
    id: String,
    from peerData: Data,
    frame: PopopxMeshControlFrame
) -> PopopxMeshInbound {
    let sender = PopopxMeshPeerID(publicKey: peerData)
    return PopopxMeshInbound(
        messageId: id,
        sender: sender,
        senderMeshPublicKey: peerData,
        recipient: nil,
        hopCount: 0,
        isBroadcast: false,
        receivedAt: .now,
        body: .control(frame)
    )
}

private func pairingAckUntil(timeout: TimeInterval = 2, _ condition: () async -> Bool) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if await condition() { return true }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return await condition()
}

@Test("a PairingAck carrying the receiver's own key marks the peer paired")
func pairingAckWithLocalKeyPairs() async throws {
    let h = try await makePairingAckHarness()
    try await withTeardown({
        await h.hub.publish(.inbound(pairingAckInbound(
            id: "ack-local",
            from: h.peerData,
            frame: .pairingAck(meshPublicKey: h.localKey)
        )))
        let paired = await pairingAckUntil { await h.manager.state(for: h.peerKey) == .paired }
        #expect(paired)
    }, teardown: {
        await h.manager.stopObserving()
        UserDefaults(suiteName: h.suiteName)?.removePersistentDomain(forName: h.suiteName)
    })
}

@Test("a PairingAck carrying the sender's own key also marks the peer paired")
func pairingAckWithPeerKeyPairs() async throws {
    let h = try await makePairingAckHarness()
    try await withTeardown({
        await h.hub.publish(.inbound(pairingAckInbound(
            id: "ack-peer",
            from: h.peerData,
            frame: .pairingAck(meshPublicKey: h.peerKey)
        )))
        let paired = await pairingAckUntil { await h.manager.state(for: h.peerKey) == .paired }
        #expect(paired, "older peers name themselves in the ack; the receiver still resolves the pair")
    }, teardown: {
        await h.manager.stopObserving()
        UserDefaults(suiteName: h.suiteName)?.removePersistentDomain(forName: h.suiteName)
    })
}

@Test("a PairingAck for a foreign key does not pair, and a later valid ack still does")
func pairingAckForForeignKeyIsIgnored() async throws {
    let h = try await makePairingAckHarness()
    let foreignKey = pairingAckHex(0xCC)
    try await withTeardown({
        await h.hub.publish(.inbound(pairingAckInbound(
            id: "ack-foreign",
            from: h.peerData,
            frame: .pairingAck(meshPublicKey: foreignKey)
        )))
        try? await Task.sleep(nanoseconds: 150_000_000)
        #expect(await h.manager.state(for: h.peerKey) == .unlinked)

        await h.hub.publish(.inbound(pairingAckInbound(
            id: "ack-valid",
            from: h.peerData,
            frame: .pairingAck(meshPublicKey: h.localKey)
        )))
        let paired = await pairingAckUntil { await h.manager.state(for: h.peerKey) == .paired }
        #expect(paired, "the observation loop survived the rejected ack")
    }, teardown: {
        await h.manager.stopObserving()
        UserDefaults(suiteName: h.suiteName)?.removePersistentDomain(forName: h.suiteName)
    })
}

@Test("approving a request answers with a PairingAck addressed to the peer")
func approvingSendsAckAddressedToPeer() async throws {
    let h = try await makePairingAckHarness()
    try await withTeardown({
        await h.hub.publish(.inbound(pairingAckInbound(
            id: "req-1",
            from: h.peerData,
            frame: .pairingRequest(inviteLink: "popopx:/contact#/?v=2&invite=fixture")
        )))
        let arrived = await pairingAckUntil { await h.manager.pendingRequests().count == 1 }
        #expect(arrived)
        let request = try #require(await h.manager.pendingRequests().first)

        let acceptance = try await h.manager.approve(request)
        #expect(acceptance.tempConnId == 42)
        #expect(await h.manager.state(for: h.peerKey) == .paired)

        let sent = await h.outbound.sent
        let ack = try #require(sent.first { $0.envelope.body.hasPrefix(PopopxMeshControlFrame.pairingAckPrefix) })
        #expect(ack.peer == h.peerKey)
        #expect(ack.envelope.kind == .control)
        #expect(ack.envelope.body == PopopxMeshControlFrame.pairingAck(meshPublicKey: h.peerKey).text)
    }, teardown: {
        await h.manager.stopObserving()
        UserDefaults(suiteName: h.suiteName)?.removePersistentDomain(forName: h.suiteName)
    })
}
