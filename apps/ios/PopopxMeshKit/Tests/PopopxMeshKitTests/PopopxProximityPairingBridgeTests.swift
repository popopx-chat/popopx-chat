//
//  PopopxProximityPairingBridgeTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Round-5 closes D-R4-4 and N2. A face-to-face pairing must leave an ordinary friend behind:
//  the invite is minted non-incognito so the contact carries a full `contactLink` and the blind
//  relay has an SMP header to seal for it, the verified peer key stays observable while the radio
//  is silent so a fingerprint-only contact resolves and uplifts, and a pairing that fails or times
//  out discards the pending connection it opened instead of leaving an orphan row. The exchange is
//  driven through the engine's `frameTransport` seam — no radio, no MC peer.
//

import Foundation
import Testing
@testable import PopopxMeshKit

// MARK: - The verified peers ledger

@Suite("PopopxMeshVerifiedPeersStore")
struct PopopxMeshVerifiedPeersStoreTests {

    private func makeLedgerDirectory() throws -> URL {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-verified-peers-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }

    private func ledgerHex(_ byte: UInt8) -> String {
        String(repeating: String(format: "%02x", byte), count: 32)
    }

    @Test("recording canonicalizes, trims from the head, and reloads from disk")
    func recordCanonicalizesTrimsAndReloads() async throws {
        let directory = try makeLedgerDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let fileURL = directory.appendingPathComponent(PopopxMeshVerifiedPeersStore.fileName)
        let store = PopopxMeshVerifiedPeersStore(fileURL: fileURL, maxEntries: 2)
        let first = ledgerHex(0xa1)
        let second = ledgerHex(0xa2)
        let third = ledgerHex(0xa3)

        await store.record(meshPublicKeyHex: first.uppercased())
        #expect(await store.all() == [first])
        #expect(await store.contains(meshPublicKeyHex: first.uppercased()))

        await store.record(meshPublicKeyHex: "not-a-key")
        await store.record(meshPublicKeyHex: String(repeating: "a1", count: 31))
        #expect(await store.all() == [first], "a malformed key is dropped, never kept in a second spelling")

        await store.record(meshPublicKeyHex: second)
        await store.record(meshPublicKeyHex: first)
        #expect(await store.all() == [second, first], "a re-recorded key becomes the newest sighting")
        await store.record(meshPublicKeyHex: third)
        #expect(await store.all() == [first, third], "past the cap the least recently verified key goes")

        let reloaded = PopopxMeshVerifiedPeersStore(fileURL: fileURL, maxEntries: 2)
        #expect(await reloaded.all() == [first, third])
        #expect(await reloaded.contains(meshPublicKeyHex: second) == false)

        await reloaded.clear()
        #expect(await reloaded.all().isEmpty)
        #expect(await PopopxMeshVerifiedPeersStore(fileURL: fileURL).all().isEmpty, "the clear is persisted")
    }

    @Test("a corrupt ledger starts empty and recovers on the next record")
    func corruptLedgerStartsEmpty() async throws {
        let directory = try makeLedgerDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let fileURL = directory.appendingPathComponent(PopopxMeshVerifiedPeersStore.fileName)
        try Data("not json at all".utf8).write(to: fileURL)

        let store = PopopxMeshVerifiedPeersStore(fileURL: fileURL)
        #expect(await store.all().isEmpty)
        let hex = ledgerHex(0xb1)
        await store.record(meshPublicKeyHex: hex)
        #expect(await store.all() == [hex])
        #expect(await PopopxMeshVerifiedPeersStore(fileURL: fileURL).all() == [hex])
    }

    @Test("the judge reports radio sightings plus the verified ledger")
    func judgeUnionsRadioSightingsWithVerifiedPeers() async throws {
        let directory = try makeLedgerDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let verified = PopopxMeshVerifiedPeersStore(
            fileURL: directory.appendingPathComponent(PopopxMeshVerifiedPeersStore.fileName)
        )
        let hub = PopopxMeshEventHub()
        let monitor = BluetoothHealthMonitor(config: PopopxMeshConfig(), hub: hub)
        let judge = PopopxBluetoothHealthJudge(monitor: monitor, verifiedPeers: verified)
        #expect(await judge.observedMeshPublicKeyHexes().isEmpty)

        let verifiedKey = ledgerHex(0xc1)
        await verified.record(meshPublicKeyHex: verifiedKey)
        #expect(await monitor.allNodes().isEmpty)
        #expect(
            await judge.observedMeshPublicKeyHexes() == [verifiedKey],
            "a verified friend stays observable while the radio has heard nobody"
        )

        await monitor.start()
        let radioKey = Data((0..<32).map { UInt8($0) })
        let peer = PopopxMeshPeer(
            peerID: PopopxMeshPeerID(publicKey: radioKey),
            meshPublicKey: radioKey,
            nickname: "heard",
            hopCount: 0,
            lastSeenAt: .now,
            rssi: nil,
            isDirect: true
        )
        await hub.publish(.peerAppeared(peer))
        let deadline = Date().addingTimeInterval(2)
        var observed: [String] = []
        while Date() < deadline {
            observed = await judge.observedMeshPublicKeyHexes()
            if observed.count == 2 { break }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        await monitor.stop()
        #expect(Set(observed) == Set([verifiedKey, radioKey.popopxHex]))
    }
}

#if os(iOS)

import MultipeerConnectivity

// MARK: - The pairing engine against a stubbed core

private final class PairingFakeSecrets: PopopxMeshSecretStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String: Data] = [:]

    private static func key(_ service: String, _ account: String) -> String { service + "\u{1}" + account }

    func data(service: String, account: String) throws -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return items[Self.key(service, account)]
    }

    func set(_ data: Data, service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items[Self.key(service, account)] = data
    }

    func remove(service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items[Self.key(service, account)] = nil
    }

    func removeAll(service: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items = items.filter { !$0.key.hasPrefix(service + "\u{1}") }
    }
}

private struct PairingFixtureError: Error {}

/// One `PopopxOfflineChatCore` whose answers the test steers. Ids start at 900 so the assertions
/// can name the pending connection a pairing opened.
@available(iOS 17.0, *)
private actor PairingFakeCore: PopopxOfflineChatCore {
    private var inviteLinkToReturn = "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FAAAA%40relay.example"
    private var nextTempConnId: Int64 = 900
    private var refuses = false
    private var createDelay: Duration?
    private var acceptDelay: Duration?
    private(set) var createdIncognito: [Bool] = []
    private(set) var acceptedIncognito: [Bool] = []
    private(set) var acceptedLinks: [String] = []
    private(set) var discardedTempConnIds: [Int64] = []

    func setInviteLinkToReturn(_ link: String) { inviteLinkToReturn = link }
    func setRefuses(_ flag: Bool) { refuses = flag }
    func setCreateDelay(_ delay: Duration?) { createDelay = delay }
    func setAcceptDelay(_ delay: Duration?) { acceptDelay = delay }

    func createOfflineInvite(incognito: Bool) async throws -> PopopxOfflineInvite {
        createdIncognito.append(incognito)
        if let createDelay { try? await Task.sleep(for: createDelay) }
        if refuses { throw PairingFixtureError() }
        let id = nextTempConnId
        nextTempConnId += 1
        return PopopxOfflineInvite(inviteLink: inviteLinkToReturn, tempConnId: id)
    }

    func acceptOfflineInvite(_ inviteLink: String, incognito: Bool) async throws -> PopopxOfflineAcceptance {
        acceptedLinks.append(inviteLink)
        acceptedIncognito.append(incognito)
        if let acceptDelay { try? await Task.sleep(for: acceptDelay) }
        if refuses { throw PairingFixtureError() }
        let id = nextTempConnId
        nextTempConnId += 1
        return PopopxOfflineAcceptance(tempConnId: id, kind: .confirmation)
    }

    func discardPendingConnection(tempConnId: Int64) async {
        discardedTempConnIds.append(tempConnId)
    }
}

private func pairingHex(_ byte: UInt8) -> String {
    String(repeating: String(format: "%02x", byte), count: 32)
}

/// `UserDefaults` is not Sendable, so it is created and handed to the store actor inside the same
/// nonisolated region (same shape as the isolation tests).
private func makePairingStore(suiteName: String) -> IdentityMappingStore? {
    guard let defaults = UserDefaults(suiteName: suiteName) else { return nil }
    return IdentityMappingStore(defaults: defaults, secrets: PairingFakeSecrets())
}

private final class PairingFrameRecorder: @unchecked Sendable {
    private let lock = NSLock()
    private var frames: [PopopxProximityFrame] = []

    func append(_ data: Data) {
        guard let frame = PopopxProximityFrame.parse(data) else { return }
        lock.lock()
        frames.append(frame)
        lock.unlock()
    }

    var all: [PopopxProximityFrame] {
        lock.lock()
        defer { lock.unlock() }
        return frames
    }

    var containsHandshake: Bool {
        all.contains { frame in
            if case .handshake = frame { return true }
            return false
        }
    }

    var exchanges: [PopopxProximityExchange] {
        all.compactMap { frame in
            if case let .exchange(payload) = frame { return payload }
            return nil
        }
    }
}

@available(iOS 17.0, *)
@MainActor
private struct PairingEngineFixture {
    let engine: PopopxProximityEngine
    let core: PairingFakeCore
    let store: IdentityMappingStore
    let verified: PopopxMeshVerifiedPeersStore
    let suiteName: String
    let directory: URL

    func cleanup() async {
        await engine.stop()
        UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }
}

@available(iOS 17.0, *)
@MainActor
private func makePairingFixture(
    localKeyByte: UInt8,
    exchangeTimeout: TimeInterval = 20
) throws -> PairingEngineFixture {
    let suiteName = "chat.popopx.mesh.proximity.pairing.\(UUID().uuidString)"
    guard let store = makePairingStore(suiteName: suiteName) else { throw PairingFixtureError() }
    let directory = FileManager.default.temporaryDirectory
        .appendingPathComponent("popopx-proximity-pairing-\(UUID().uuidString)", isDirectory: true)
    let verified = PopopxMeshVerifiedPeersStore(
        fileURL: directory.appendingPathComponent(PopopxMeshVerifiedPeersStore.fileName)
    )
    let core = PairingFakeCore()
    let bridge = PopopxOfflineBridge(core: core, store: store)
    let engine = PopopxProximityEngine(
        bridge: bridge,
        radio: .noMeshRadio,
        localMeshPublicKeyHex: { pairingHex(localKeyByte) },
        config: PopopxProximityConfig(exchangeTimeout: exchangeTimeout),
        verifiedPeers: verified
    )
    return PairingEngineFixture(
        engine: engine,
        core: core,
        store: store,
        verified: verified,
        suiteName: suiteName,
        directory: directory
    )
}

@available(iOS 17.0, *)
@MainActor
private func withPairingFixture(
    localKeyByte: UInt8,
    exchangeTimeout: TimeInterval = 20,
    _ body: (PairingEngineFixture) async throws -> Void
) async throws {
    let fixture = try makePairingFixture(localKeyByte: localKeyByte, exchangeTimeout: exchangeTimeout)
    do {
        try await body(fixture)
    } catch {
        await fixture.cleanup()
        throw error
    }
    await fixture.cleanup()
}

@available(iOS 17.0, *)
@MainActor
private func pairingWait(
    timeout: Duration = .seconds(6),
    _ condition: () async -> Bool
) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while ContinuousClock.now < deadline {
        if await condition() { return true }
        try? await Task.sleep(for: .milliseconds(20))
    }
    return await condition()
}

/// Reports the MC link up the way `MCSession` does — through the nonisolated delegate witness —
/// and routes every frame the engine sends into `recorder` instead of a radio.
@available(iOS 17.0, *)
@MainActor
private func pairingConnect(
    _ fixture: PairingEngineFixture,
    recorder: PairingFrameRecorder,
    localSessionName: String,
    peerName: String
) async throws -> (delegate: any MCSessionDelegate, session: MCSession, peer: MCPeerID) {
    let peer = MCPeerID(displayName: peerName)
    let session = MCSession(
        peer: MCPeerID(displayName: localSessionName),
        securityIdentity: nil,
        encryptionPreference: .required
    )
    fixture.engine.frameTransport = { _, data in recorder.append(data) }
    let delegate: any MCSessionDelegate = fixture.engine
    delegate.session(session, peer: peer, didChange: .connected)
    let linked = await pairingWait { fixture.engine.phase == .linking }
    guard linked else { throw PairingFixtureError() }
    return (delegate, session, peer)
}

@available(iOS 17.0, *)
@MainActor
private func pairingFeedHandshake(
    _ delegate: any MCSessionDelegate,
    session: MCSession,
    peer: MCPeerID,
    peerKeyHex: String,
    nickname: String
) throws {
    let hello = PopopxProximityHandshake(
        meshPublicKeyHex: peerKeyHex,
        nickname: nickname,
        discoveryTokenData: nil
    )
    delegate.session(session, didReceive: try PopopxProximityFrame.handshake(hello).wireData(), fromPeer: peer)
}

@available(iOS 17.0, *)
@MainActor
private func pairingFeedExchange(
    _ delegate: any MCSessionDelegate,
    session: MCSession,
    peer: MCPeerID,
    peerKeyHex: String,
    inviteLink: String,
    nickname: String
) throws {
    let payload = PopopxProximityExchange(
        meshPublicKeyHex: peerKeyHex,
        inviteLink: inviteLink,
        nickname: nickname
    )
    delegate.session(session, didReceive: try PopopxProximityFrame.exchange(payload).wireData(), fromPeer: peer)
}

@Suite("PopopxProximityEngine pairing bridge")
struct PopopxProximityPairingBridgeTests {

    @Test("the sender mints a non-incognito invite and records the verified peer key")
    @MainActor
    func senderMintsNonIncognitoInvite() async throws {
        try await withPairingFixture(localKeyByte: 0xAA) { fixture in
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Zed")
            #expect(fixture.engine.phase == .searching)
            let link = try await pairingConnect(fixture, recorder: recorder, localSessionName: "zed-mc", peerName: "Amy")
            let greeted = await pairingWait { recorder.containsHandshake }
            #expect(greeted, "the engine greets the peer as soon as the MC link is up")

            let peerKey = pairingHex(0xCC)
            try pairingFeedHandshake(link.delegate, session: link.session, peer: link.peer, peerKeyHex: peerKey, nickname: "Amy")

            let paired = await pairingWait { fixture.engine.phase == .paired }
            #expect(paired, "the sender completes once the invite frame is out")
            #expect(fixture.engine.senderRole == .sender)
            #expect(fixture.engine.failure == nil)
            #expect(await fixture.core.createdIncognito == [false], "a face-to-face friend needs a non-incognito invite")
            #expect(await fixture.verified.all() == [peerKey])

            let payloads = recorder.exchanges
            #expect(payloads.count == 1)
            let payload = try #require(payloads.first)
            #expect(payload.meshPublicKeyHex == pairingHex(0xAA))
            #expect(payload.inviteLink == "popopx:/contact#/?v=2&smp=smp%3A%2F%2FAAAA%40relay.example")
            #expect(fixture.engine.exchange?.inviteLink == payload.inviteLink)

            let mapping = try #require(await fixture.store.mapping(forMeshPublicKeyHex: peerKey))
            #expect(mapping.tempConnId == 900)
            #expect(mapping.contactId == nil)
            #expect(mapping.isPending)
            #expect(await fixture.core.discardedTempConnIds.isEmpty)
        }
    }

    @Test("the receiver accepts a non-incognito invite on the wire and records the verified peer key")
    @MainActor
    func receiverAcceptsNonIncognitoInvite() async throws {
        try await withPairingFixture(localKeyByte: 0xBB) { fixture in
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Amy")
            let link = try await pairingConnect(fixture, recorder: recorder, localSessionName: "amy-mc", peerName: "Zed")
            let greeted = await pairingWait { recorder.containsHandshake }
            #expect(greeted)

            let peerKey = pairingHex(0xDD)
            try pairingFeedHandshake(link.delegate, session: link.session, peer: link.peer, peerKeyHex: peerKey, nickname: "Zed")

            let waiting = await pairingWait { fixture.engine.phase == .exchanging && fixture.engine.senderRole == .receiver }
            #expect(waiting, "the smaller display name waits for the other side's payload")
            #expect(await fixture.core.createdIncognito.isEmpty, "only the sender mints")

            let inviteLink = "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FBBBB%40relay.example"
            let payload = PopopxProximityExchange(meshPublicKeyHex: peerKey, inviteLink: inviteLink, nickname: "Zed")
            link.delegate.session(link.session, didReceive: try PopopxProximityFrame.exchange(payload).wireData(), fromPeer: link.peer)

            let paired = await pairingWait { fixture.engine.phase == .paired }
            #expect(paired)
            #expect(fixture.engine.peerNickname == "Zed")
            #expect(await fixture.core.acceptedIncognito == [false], "the accept matches the sender's non-incognito mint")
            #expect(await fixture.core.acceptedLinks == ["popopx:/contact#/?v=2&smp=smp%3A%2F%2FBBBB%40relay.example"])
            #expect(await fixture.verified.all() == [peerKey])

            let mapping = try #require(await fixture.store.mapping(forMeshPublicKeyHex: peerKey))
            #expect(mapping.tempConnId == 900)
            #expect(mapping.isPending)
            #expect(await fixture.core.discardedTempConnIds.isEmpty)
        }
    }

    @Test("a mint refusal discards the pending connection the core opened")
    @MainActor
    func mintRefusalDiscardsPendingConnection() async throws {
        try await withPairingFixture(localKeyByte: 0xAA) { fixture in
            await fixture.core.setInviteLinkToReturn("https://example.com/contact#/?v=2")
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Zed")
            let link = try await pairingConnect(fixture, recorder: recorder, localSessionName: "zed-mc", peerName: "Amy")
            try pairingFeedHandshake(link.delegate, session: link.session, peer: link.peer, peerKeyHex: pairingHex(0xCC), nickname: "Amy")

            let failed = await pairingWait { fixture.engine.phase == .failed }
            #expect(failed)
            guard let failure = fixture.engine.failure, case .inviteMintFailed = failure else {
                Issue.record("expected inviteMintFailed, got \(String(describing: fixture.engine.failure))")
                return
            }
            let discarded = await pairingWait { await fixture.core.discardedTempConnIds == [900] }
            #expect(discarded, "the core row the mint opened must not survive a refused link")
            #expect(await fixture.store.allMappings().isEmpty)
            #expect(recorder.exchanges.isEmpty)
            #expect(await fixture.verified.all().isEmpty)
        }
    }

    @Test("an invite that cannot be sent unlinks the pending connection it bound")
    @MainActor
    func sendFailureDiscardsAndUnbinds() async throws {
        try await withPairingFixture(localKeyByte: 0xAA) { fixture in
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Zed")
            fixture.engine.frameTransport = { _, data in
                if let frame = PopopxProximityFrame.parse(data), case .exchange = frame {
                    throw PairingFixtureError()
                }
                recorder.append(data)
            }
            let peer = MCPeerID(displayName: "Amy")
            let session = MCSession(
                peer: MCPeerID(displayName: "zed-mc"),
                securityIdentity: nil,
                encryptionPreference: .required
            )
            let delegate: any MCSessionDelegate = fixture.engine
            delegate.session(session, peer: peer, didChange: .connected)
            let linked = await pairingWait { fixture.engine.phase == .linking }
            #expect(linked)

            let peerKey = pairingHex(0xCC)
            try pairingFeedHandshake(delegate, session: session, peer: peer, peerKeyHex: peerKey, nickname: "Amy")

            let failed = await pairingWait { fixture.engine.phase == .failed }
            #expect(failed)
            guard let failure = fixture.engine.failure, case .linkFailed = failure else {
                Issue.record("expected linkFailed, got \(String(describing: fixture.engine.failure))")
                return
            }
            let discarded = await pairingWait { await fixture.core.discardedTempConnIds == [900] }
            #expect(discarded, "the pending connection the bound invite opened must be deleted")
            let unbound = await pairingWait { await fixture.store.mapping(forMeshPublicKeyHex: peerKey) == nil }
            #expect(unbound, "the mesh key the invite was bound to must be unbound")
            #expect(fixture.engine.exchange == nil)
            #expect(await fixture.verified.all().isEmpty)
        }
    }

    @Test("an exchange timeout discards the pending connection a late mint opened")
    @MainActor
    func exchangeTimeoutDiscardsLatePendingConnection() async throws {
        try await withPairingFixture(localKeyByte: 0xAA, exchangeTimeout: 0.4) { fixture in
            await fixture.core.setCreateDelay(.milliseconds(900))
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Zed")
            let link = try await pairingConnect(fixture, recorder: recorder, localSessionName: "zed-mc", peerName: "Amy")
            try pairingFeedHandshake(link.delegate, session: link.session, peer: link.peer, peerKeyHex: pairingHex(0xCC), nickname: "Amy")

            let timedOut = await pairingWait(timeout: .seconds(5)) { fixture.engine.phase == .failed }
            #expect(timedOut, "the exchange watchdog must land on .failed")
            #expect(fixture.engine.failure == .exchangeTimeout)

            let discarded = await pairingWait(timeout: .seconds(5)) { await fixture.core.discardedTempConnIds == [900] }
            #expect(discarded, "the late mint's pending connection must be discarded after the timeout")
            #expect(await fixture.store.mapping(forMeshPublicKeyHex: pairingHex(0xCC)) == nil)
            #expect(await fixture.verified.all().isEmpty)
            #expect(fixture.engine.exchange == nil)
        }
    }

    // Round-5 rerun (2026-12-22): the sender completes the moment the invite frame is out, its
    // sheet auto-closes on `.paired` and its MC link drops while the receiver's accept FFI is
    // still running. The accept succeeding is the pairing; the link teardown inside the same
    // attempt must not discard it (observed on the simulator as `🧹 discarded pending :1` sixteen
    // milliseconds after `offline confirmation`, leaving a one-sided friendship).

    @Test("the receiver completes the pairing when the sender's link drops during the accept")
    @MainActor
    func receiverCompletesAcceptAfterPeerClosesLink() async throws {
        try await withPairingFixture(localKeyByte: 0xBB) { fixture in
            await fixture.core.setAcceptDelay(.milliseconds(700))
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Amy")
            let link = try await pairingConnect(fixture, recorder: recorder, localSessionName: "amy-mc", peerName: "Zed")
            let peerKey = pairingHex(0xDD)
            try pairingFeedHandshake(link.delegate, session: link.session, peer: link.peer, peerKeyHex: peerKey, nickname: "Zed")
            let waiting = await pairingWait { fixture.engine.phase == .exchanging && fixture.engine.senderRole == .receiver }
            #expect(waiting)

            try pairingFeedExchange(
                link.delegate,
                session: link.session,
                peer: link.peer,
                peerKeyHex: peerKey,
                inviteLink: "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FBBBB%40relay.example",
                nickname: "Zed"
            )
            let acceptStarted = await pairingWait { await fixture.core.acceptedLinks.count == 1 }
            #expect(acceptStarted, "the receiver is inside the accept")

            link.delegate.session(link.session, peer: link.peer, didChange: .notConnected)
            let closed = await pairingWait { fixture.engine.phase == .failed && fixture.engine.failure == .remoteClosed }
            #expect(closed, "the link teardown lands while the accept still awaits the core")

            let paired = await pairingWait { fixture.engine.phase == .paired }
            #expect(paired, "the completed acceptance is the pairing and must not be discarded")
            #expect(fixture.engine.failure == nil)
            let recorded = await pairingWait { await fixture.verified.all() == [peerKey] }
            #expect(recorded)
            #expect(await fixture.core.discardedTempConnIds.isEmpty)
            #expect(await fixture.core.acceptedIncognito == [false])
            let mapping = try #require(await fixture.store.mapping(forMeshPublicKeyHex: peerKey))
            #expect(mapping.tempConnId == 900)
            #expect(mapping.isPending)
            #expect(fixture.engine.exchange?.inviteLink == "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FBBBB%40relay.example")
        }
    }

    @Test("the receiver completes the pairing when the exchange watchdog fires during the accept")
    @MainActor
    func receiverCompletesAcceptAfterExchangeTimeout() async throws {
        try await withPairingFixture(localKeyByte: 0xBB, exchangeTimeout: 0.8) { fixture in
            await fixture.core.setAcceptDelay(.milliseconds(1500))
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Amy")
            let link = try await pairingConnect(fixture, recorder: recorder, localSessionName: "amy-mc", peerName: "Zed")
            let peerKey = pairingHex(0xDD)
            try pairingFeedHandshake(link.delegate, session: link.session, peer: link.peer, peerKeyHex: peerKey, nickname: "Zed")
            let waiting = await pairingWait { fixture.engine.phase == .exchanging && fixture.engine.senderRole == .receiver }
            #expect(waiting)

            try pairingFeedExchange(
                link.delegate,
                session: link.session,
                peer: link.peer,
                peerKeyHex: peerKey,
                inviteLink: "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FBBBB%40relay.example",
                nickname: "Zed"
            )
            let acceptStarted = await pairingWait { await fixture.core.acceptedLinks.count == 1 }
            #expect(acceptStarted)

            let timedOut = await pairingWait(timeout: .seconds(5)) {
                fixture.engine.phase == .failed && fixture.engine.failure == .exchangeTimeout
            }
            #expect(timedOut, "the watchdog lands while the accept still awaits the core")

            let paired = await pairingWait(timeout: .seconds(6)) { fixture.engine.phase == .paired }
            #expect(paired, "a successful acceptance outlives the watchdog")
            #expect(fixture.engine.failure == nil)
            let recorded = await pairingWait { await fixture.verified.all() == [peerKey] }
            #expect(recorded)
            #expect(await fixture.core.discardedTempConnIds.isEmpty)
            let mapping = try #require(await fixture.store.mapping(forMeshPublicKeyHex: peerKey))
            #expect(mapping.tempConnId == 900)
            #expect(mapping.isPending)
        }
    }

    @Test("an accept superseded by stop discards the pending connection it opened")
    @MainActor
    func supersededAcceptDiscardsPendingConnection() async throws {
        try await withPairingFixture(localKeyByte: 0xBB) { fixture in
            await fixture.core.setAcceptDelay(.milliseconds(700))
            let recorder = PairingFrameRecorder()
            await fixture.engine.start(nickname: "Amy")
            let link = try await pairingConnect(fixture, recorder: recorder, localSessionName: "amy-mc", peerName: "Zed")
            let peerKey = pairingHex(0xDD)
            try pairingFeedHandshake(link.delegate, session: link.session, peer: link.peer, peerKeyHex: peerKey, nickname: "Zed")
            let waiting = await pairingWait { fixture.engine.phase == .exchanging && fixture.engine.senderRole == .receiver }
            #expect(waiting)

            try pairingFeedExchange(
                link.delegate,
                session: link.session,
                peer: link.peer,
                peerKeyHex: peerKey,
                inviteLink: "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FBBBB%40relay.example",
                nickname: "Zed"
            )
            let acceptStarted = await pairingWait { await fixture.core.acceptedLinks.count == 1 }
            #expect(acceptStarted)

            await fixture.engine.stop()
            #expect(fixture.engine.phase == .stopped)

            let discarded = await pairingWait { await fixture.core.discardedTempConnIds == [900] }
            #expect(discarded, "a superseded attempt's pending connection must be discarded")
            #expect(fixture.engine.phase == .stopped)
            #expect(await fixture.verified.all().isEmpty)
            #expect(await fixture.store.mapping(forMeshPublicKeyHex: peerKey) == nil)
            #expect(fixture.engine.exchange == nil)
        }
    }
}

#endif
