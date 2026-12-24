//
//  PopopxMessageRouterTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Module 5: the seamless all-direction switch and the SMP re-routing hub. Every case is a routing *rule*, not a timing accident: the
//  3-second and 15-second windows are driven through `PopopxRoutingClock`, the public channel through a
//  fake `PopopxSMPChatCore`, the radio through a fake `PopopxBluetoothJudging`, and connectivity
//  through a fake `PopopxConnectivitySource` — so "no ACK inside smpAckTimeout" is proved in
//  milliseconds and cannot pass by sleeping.
//
//  The assertions that matter most are about the `messageId`: minted once, kept across the parallel
//  re-send, the failure re-route and the restore flush, and identical in both channels — because the
//  peer's single `PopopxMeshDeduplicator` entry is the only thing that makes two copies one message.
//  A router that re-minted on retry would deliver everything twice and look entirely healthy doing it.
//
//  Send-pipeline observation keeps the acknowledgement layers apart: `early_ble_at` is the early
//  companion dispatch, `smp_local_settle_at` is the local `sendTextOverSMP` return and explicitly
//  NOT a remote server acknowledgement, `remote_server_ack_at` is the core row reaching
//  `.sndSent`/`.sndRcvd`, and `ble_peer_ack_at` is the peer's `BLE_ACK` reaching this device.
//
//  The fakes here are internal rather than private: module 6's tests mount a real router on the same
//  fixtures, and a second copy of six fakes would be two chances for them to disagree.
//

import Foundation
import PopopxMeshKit
import Testing

// MARK: - Fixtures

/// The kit's own lock shape, copied here because `Guard` is internal to the library: `NSLock.lock()`
/// is unavailable from a non-isolated `async` body, so every suspension-free critical section in a
/// test goes through this closure instead.
final class TestMutex: @unchecked Sendable {
    private let lock = NSLock()
    func withLock<R>(_ body: () throws -> R) rethrows -> R {
        lock.lock()
        defer { lock.unlock() }
        return try body()
    }
}

/// What the host hook saw, in order: one `(messageId, phase)` pair per ledger advance.
final class OptimisticPhaseLog: @unchecked Sendable {
    private let mutex = TestMutex()
    private var items: [(messageId: String, phase: PopopxMeshOptimisticPhase)] = []

    func append(_ messageId: String, _ phase: PopopxMeshOptimisticPhase) {
        mutex.withLock { items.append((messageId, phase)) }
    }

    var all: [(messageId: String, phase: PopopxMeshOptimisticPhase)] {
        mutex.withLock { items }
    }
}

/// A `defer` body may not `await` on the toolchain the iOS CI job builds with, so async teardown that
/// still has to run when an expectation throws goes through this instead of a `defer`.
func withTeardown(_ body: () async throws -> Void, teardown: () async -> Void) async throws {
    do {
        try await body()
    } catch {
        await teardown()
        throw error
    }
    await teardown()
}

/// "Not yet" as a value a test can hold. `wait()` parks until `openNow()`, and `openNow()` is
/// synchronous so a test can put it in `defer` and never leave a continuation parked at the end.
final class Latch: @unchecked Sendable {
    private let monitor = TestMutex()
    private var isOpen = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func wait() async {
        if monitor.withLock({ isOpen }) { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            monitor.withLock {
                if isOpen {
                    continuation.resume()
                } else {
                    waiters.append(continuation)
                }
            }
        }
    }

    func openNow() {
        let parked: [CheckedContinuation<Void, Never>] = monitor.withLock {
            isOpen = true
            let waiting = waiters
            waiters = []
            return waiting
        }
        for continuation in parked { continuation.resume() }
    }

    var parkedCount: Int {
        monitor.withLock { waiters.count }
    }
}

struct FakeSMPError: Error, CustomStringConvertible {
    let description: String
}

/// A thread-safe on/off switch standing in for the app's chat-store readiness gate: the router reads
/// it from its own actor, the test flips it from wherever the test runs.
final class TestGate: @unchecked Sendable {
    private let mutex = TestMutex()
    private var open: Bool

    init(open: Bool) { self.open = open }

    var isOpen: Bool { mutex.withLock { open } }

    func setOpen(_ value: Bool) { mutex.withLock { open = value } }
}

/// The chat core, seen through module 2's widened seam. `hold` keeps the ACK from arriving, which is how
/// "no SMP server ACK inside 3 seconds" is produced without waiting three seconds.
actor FakeSMPCore: PopopxSMPChatCore {
    static let foreignMessageId = "ffffffff-ffff-ffff-ffff-ffffffffffff"

    private var hold: Latch?
    private var refuses = false
    private var wrongIdInAck = false
    private var appChatItemIDs: [String: Int64] = [:]
    private var sharedMsgIds: [String: String] = [:]
    private var bridgeHeaders: [Int64: PopopxMeshSMPDeliveryHeader] = [:]
    private var localMeshOnlyContacts: Set<Int64> = []
    private var anonymousBridgeAllowed = true
    private(set) var requests: [PopopxSMPSendRequest] = []
    private(set) var flushRequests: [PopopxSMPSendRequest] = []
    private(set) var pairingCalls = 0

    func setHold(_ hold: Latch?) { self.hold = hold }
    func setRefuses(_ flag: Bool) { refuses = flag }
    func setWrongIdInAck(_ flag: Bool) { wrongIdInAck = flag }
    /// The row ids the host's database would give these messages — what ruling 1's ack field carries.
    func setAppChatItemIDs(_ ids: [String: Int64]) { appChatItemIDs = ids }
    /// The core-generated `itemSharedMsgId` each SMP send carries on the wire.
    func setSharedMsgIds(_ ids: [String: String]) { sharedMsgIds = ids }
    func setBridgeHeader(_ header: PopopxMeshSMPDeliveryHeader?, contactId: Int64) {
        bridgeHeaders[contactId] = header
    }
    func setLocalMeshOnly(_ flag: Bool, contactId: Int64) {
        if flag { localMeshOnlyContacts.insert(contactId) } else { localMeshOnlyContacts.remove(contactId) }
    }
    func setAnonymousBridgeAllowed(_ flag: Bool) { anonymousBridgeAllowed = flag }

    func bridgeDeliveryHeader(forContactId contactId: Int64) async -> PopopxMeshSMPDeliveryHeader? {
        bridgeHeaders[contactId]
    }

    func isLocalMeshOnly(contactId: Int64) async -> Bool {
        localMeshOnlyContacts.contains(contactId)
    }

    func isAnonymousBridgeAllowed() async -> Bool {
        anonymousBridgeAllowed
    }

    /// Module 2's two methods are part of the same door; the router must never ring them.
    func createOfflineInvite(incognito: Bool) async throws -> PopopxOfflineInvite {
        pairingCalls += 1
        throw FakeSMPError(description: "the router must not start a pairing")
    }

    func acceptOfflineInvite(_ inviteLink: String, incognito: Bool) async throws -> PopopxOfflineAcceptance {
        pairingCalls += 1
        throw FakeSMPError(description: "the router must not accept a pairing")
    }

    private(set) var discardedTempConnIds: [Int64] = []

    /// Module 2's discard is on the same door; the router must never ring it either.
    func discardPendingConnection(tempConnId: Int64) async {
        discardedTempConnIds.append(tempConnId)
    }

    func sendTextOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void
    ) async throws -> PopopxSMPAck {
        requests.append(request)
        if refuses { throw FakeSMPError(description: "no ack") }
        let messageId = wrongIdInAck ? Self.foreignMessageId : request.messageId
        // The host hands the router the core-minted shared id as soon as the send starts; the ACK
        // itself may still be held below, modeling a slow SMP network path.
        if !wrongIdInAck,
           let raw = sharedMsgIds[request.messageId]?.trimmingCharacters(in: .whitespacesAndNewlines),
           !raw.isEmpty {
            onSharedMessageId(raw)
        }
        if let hold { await hold.wait() }
        return PopopxSMPAck(
            messageId: messageId,
            contactId: request.contactId,
            appChatItemId: appChatItemIDs[messageId],
            sharedMsgId: wrongIdInAck ? nil : sharedMsgIds[request.messageId]
        )
    }

    /// The restore-flush door: same send, recorded apart so a test can tell a queue flush from a
    /// message the user typed.
    func flushTextOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void
    ) async throws -> PopopxSMPAck {
        flushRequests.append(request)
        return try await sendTextOverSMP(request, onSharedMessageId: onSharedMessageId)
    }

    struct WireBindingCall: Sendable, Equatable {
        let routerId: String
        let wireId: String
        let contactId: Int64
    }

    private(set) var wireBindingCalls: [WireBindingCall] = []

    /// The late `PPXBRG1_BIND:` frame the router emits once an acked SMP copy whose carrier was
    /// sealed under a different router id reveals the core-minted wire id.
    func sendRouterWireBinding(routerId: String, wireId: String, contactId: Int64) async -> Bool {
        wireBindingCalls.append(WireBindingCall(routerId: routerId, wireId: wireId, contactId: contactId))
        return true
    }

    var sentMessageIds: [String] { requests.map(\.messageId) }
    var contactIds: [Int64] { requests.map(\.contactId) }
}

/// The mesh's send side. Records the envelope id, because "the same id went out on the radio too" is
/// the whole promise.
actor FakeOutbound: PopopxMeshOutbound {
    private var refuses = false
    private var bridgeTTL = PopopxMeshHopPolicy.defaultHopTTL
    private var bridgeSealer: PopopxMeshIdentity?
    private var activeNoiseSessions: Set<String> = []
    private var bridgeCandidates: [PopopxMeshPeer] = []
    private var bridgeDiagnostics = PopopxMeshBridgeUplinkDiagnostics()
    private var bridgeBroadcastRefused = false
    private var cachedReplyBeacon: PopopxMeshReplyBeacon?
    private(set) var sent: [(id: String, body: String, peer: String)] = []
    private(set) var envelopes: [PopopxMeshEnvelope] = []
    private(set) var broadcastTexts: [String] = []
    private(set) var bridgeCiphertextCalls = 0
    private(set) var bridgeBroadcasts: [PopopxMeshEnvelope] = []
    private(set) var beaconRequests: [String] = []
    private(set) var bridgeProbes: [String] = []
    private(set) var sessionProbes: [String] = []
    private(set) var ackTimeoutNotes: [String] = []

    func setRefuses(_ flag: Bool) { refuses = flag }
    func setBridgeHopTTL(_ ttl: Int) { bridgeTTL = ttl }
    func setBridgeSealer(_ identity: PopopxMeshIdentity?) { bridgeSealer = identity }
    func setBridgeCandidatePeers(_ peers: [PopopxMeshPeer]) { bridgeCandidates = peers }
    func setBridgeBroadcastRefused(_ flag: Bool) { bridgeBroadcastRefused = flag }
    func setReverseReplyBeacon(_ beacon: PopopxMeshReplyBeacon?) { cachedReplyBeacon = beacon }
    func setActiveNoiseSessions(_ keys: Set<String>) {
        activeNoiseSessions = Set(keys.map { $0.lowercased() })
    }

    var localMeshPublicKeyHex: String { "6c6f63616c" }

    func send(envelope: PopopxMeshEnvelope, to meshPublicKeyHex: String) async throws(PopopxMeshSendError) {
        if refuses {
            throw PopopxMeshSendError(messageId: envelope.id, failure: .noSessionWithPeer)
        }
        #expect(envelope.kind == .text, "the router sends chat text, never a control frame")
        #expect(!envelope.body.isEmpty, "the text travels inside the envelope")
        sent.append((envelope.id, envelope.body, meshPublicKeyHex))
        envelopes.append(envelope)
    }

    func sendBroadcast(text: String) async throws(PopopxMeshSendError) {
        broadcastTexts.append(text)
    }

    func bridgeCiphertext(
        messageId: String,
        text: String,
        peerMeshPublicKeyHex: String
    ) async -> Data? {
        bridgeCiphertextCalls += 1
        if let bridgeSealer {
            return PopopxMeshBridgeCrypto.seal(
                messageId: messageId,
                text: text,
                sender: bridgeSealer,
                recipientMeshPublicKeyHex: peerMeshPublicKeyHex
            )
        }
        return Data("opaque-\(messageId)".utf8)
    }

    func bridgeHopTTL() async -> Int { bridgeTTL }

    func hasActiveNoiseSession(peerMeshPublicKeyHex: String) async -> Bool {
        sessionProbes.append(peerMeshPublicKeyHex)
        return activeNoiseSessions.contains(peerMeshPublicKeyHex.lowercased())
    }

    func noteDeliveryAckTimeout(peerMeshPublicKeyHex: String) async {
        ackTimeoutNotes.append(peerMeshPublicKeyHex)
    }

    func bridgeCiphertext(
        messageId: String,
        text: String,
        replyBeacon: PopopxMeshReplyBeacon?,
        peerMeshPublicKeyHex: String
    ) async -> Data? {
        bridgeCiphertextCalls += 1
        guard let bridgeSealer else { return Data("opaque-\(messageId)".utf8) }
        guard let replyBeacon else {
            return PopopxMeshBridgeCrypto.seal(
                messageId: messageId,
                text: text,
                sender: bridgeSealer,
                recipientMeshPublicKeyHex: peerMeshPublicKeyHex
            )
        }
        return PopopxMeshBridgeCrypto.sealPayload(
            messageId: messageId,
            text: text,
            replyBeacon: replyBeacon,
            sender: bridgeSealer,
            recipientMeshPublicKeyHex: peerMeshPublicKeyHex
        )
    }

    func reverseReplyBeacon(
        forMessageId messageId: String,
        peerMeshPublicKeyHex: String
    ) async -> PopopxMeshReplyBeacon? {
        beaconRequests.append(messageId)
        return cachedReplyBeacon
    }

    func bridgeCandidatePeers() async -> [PopopxMeshPeer] { bridgeCandidates }

    func bridgeUplinkDiagnostics() async -> PopopxMeshBridgeUplinkDiagnostics { bridgeDiagnostics }
    func setBridgeUplinkDiagnostics(_ diagnostics: PopopxMeshBridgeUplinkDiagnostics) {
        bridgeDiagnostics = diagnostics
    }

    /// Mirrors the app's backend: the beacon is peer-scoped, so "do I hold one" is the same question
    /// with the value thrown away.
    func hasActiveReverseBridge(peerMeshPublicKeyHex: String) async -> Bool {
        bridgeProbes.append(peerMeshPublicKeyHex)
        return cachedReplyBeacon != nil
    }

    func broadcastBridge(envelope: PopopxMeshEnvelope) async -> Bool {
        if refuses || bridgeBroadcastRefused { return false }
        #expect(envelope.kind == .text, "an uplift carries chat text, never a control frame")
        #expect(envelope.smpBridge != nil, "the whole point of an uplift is the carrier inside it")
        bridgeBroadcasts.append(envelope)
        envelopes.append(envelope)
        return true
    }

    func bridgeCiphertextCallCount() -> Int { bridgeCiphertextCalls }
    var observedSessionProbes: [String] { sessionProbes }
    var lastEnvelope: PopopxMeshEnvelope? { envelopes.last }
    var sentMessageIds: [String] { sent.map(\.id) }
}

/// Connectivity as the router sees it: one current value, plus edges a test can push.
actor FakeConnectivity: PopopxConnectivitySource {
    private var path: PopopxNetworkPath?
    private var continuations: [AsyncStream<PopopxNetworkPath>.Continuation] = []
    private(set) var startCalls = 0

    func start() { startCalls += 1 }

    func setConnected(_ connected: Bool, interface: PopopxNetworkInterface = .wifi) {
        let next = PopopxNetworkPath(
            isConnected: connected,
            interface: connected ? interface : .none,
            blockage: connected ? .none : .notAvailable
        )
        path = next
        for continuation in continuations { continuation.yield(next) }
    }

    func currentPath() -> PopopxNetworkPath? { path }

    func pathChanges() -> AsyncStream<PopopxNetworkPath> {
        let (stream, continuation) = AsyncStream<PopopxNetworkPath>.makeStream(bufferingPolicy: .unbounded)
        continuations.append(continuation)
        if let path { continuation.yield(path) }
        return stream
    }

    var subscriptionCount: Int { continuations.count }

    /// Ends every stream, the way `NetworkStateMonitor.stop()` does, so a test can prove the router
    /// notices and can subscribe again.
    func finishAllSubscriptions() {
        for continuation in continuations { continuation.finish() }
        continuations.removeAll()
    }
}

/// Module 4's three questions, answered from a dictionary. `reachabilityAsks` is what proves the router
/// asked with `peerReachabilityTimeout` rather than with some other number.
actor FakeBluetoothJudge: PopopxBluetoothJudging {
    private var radio: PopopxBluetoothState = .poweredOn
    private var reachableKeys: Set<String> = []
    private var observedKeys: [String] = []
    private var handler: (@Sendable (PopopxBluetoothDeliveryFailure) async -> Void)?
    private var confirmationHandler: (@Sendable (String, Date) async -> Void)?
    private(set) var reachabilityAsks: [(key: String, timeout: TimeInterval)] = []
    private(set) var installCount = 0

    var radioState: PopopxBluetoothState { radio }

    func setRadio(_ state: PopopxBluetoothState) { radio = state }
    func setReachable(_ keys: Set<String>) { reachableKeys = keys }
    func setObserved(_ keys: [String]) { observedKeys = keys }

    func observedMeshPublicKeyHexes() async -> [String] { observedKeys }

    func isPeerReachable(publicKey meshPublicKeyHex: String, timeout: TimeInterval) -> Bool {
        reachabilityAsks.append((meshPublicKeyHex, timeout))
        return reachableKeys.contains(meshPublicKeyHex)
    }

    func setDeliveryFailureHandler(_ handler: (@Sendable (PopopxBluetoothDeliveryFailure) async -> Void)?) {
        self.handler = handler
        if handler != nil { installCount += 1 }
    }

    func setDeliveryConfirmationHandler(_ handler: (@Sendable (String, Date) async -> Void)?) {
        confirmationHandler = handler
    }

    /// The callback module 4 fires when no `BLE_ACK` arrives inside `bleAckTimeout`.
    func deliverFailure(_ failure: PopopxBluetoothDeliveryFailure) async {
        await handler?(failure)
    }

    /// The callback module 4 fires when the peer's `BLE_ACK:<messageId>` arrives.
    func deliverConfirmation(messageId: String, at: Date = .now) async {
        await confirmationHandler?(messageId, at)
    }

    var hasHandler: Bool { handler != nil }
    var hasConfirmationHandler: Bool { confirmationHandler != nil }
    var lastAskedTimeout: TimeInterval? { reachabilityAsks.last?.timeout }
    var askedKeys: [String] { reachabilityAsks.map(\.key) }
}

/// Captures `NotificationCenter` postings without a Combine subscription.
///
/// The `object:` filter is not decoration: several routers exist in this process at once, so a
/// collector that watches the notification name alone can be handed another router's status.
final class NotificationCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var payloads: [[AnyHashable: Any]] = []
    private var token: NSObjectProtocol?

    func observe(_ name: Notification.Name, object: Any? = nil) {
        lock.lock()
        token = NotificationCenter.default.addObserver(forName: name, object: object, queue: nil) { note in
            self.lock.lock()
            self.payloads.append(note.userInfo ?? [:])
            self.lock.unlock()
        }
        lock.unlock()
    }

    var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return payloads.count
    }

    func payload(_ index: Int) -> [AnyHashable: Any] {
        lock.lock()
        defer { lock.unlock() }
        return index < payloads.count ? payloads[index] : [:]
    }

    func stop() {
        lock.lock()
        let token = self.token
        self.token = nil
        lock.unlock()
        if let token { NotificationCenter.default.removeObserver(token) }
    }
}

/// Collects an `AsyncStream` from a task, the way a status-bar view would.
final class StatusCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var statuses: [PopopxRoutingStatus] = []

    var all: [PopopxRoutingStatus] {
        lock.lock()
        defer { lock.unlock() }
        return statuses
    }

    var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return statuses.count
    }

    func append(_ status: PopopxRoutingStatus) {
        lock.lock()
        statuses.append(status)
        lock.unlock()
    }
}

/// One test's own Keychain stand-in and `UserDefaults` suite, so no case reads another's table. The
/// real Keychain would raise a permission dialog on a CI Mac.
final class MeshTestSecrets: PopopxMeshSecretStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String: Data] = [:]

    private static func keyed(_ service: String, _ account: String) -> String { service + "\u{1}" + account }

    func data(service: String, account: String) throws -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return items[Self.keyed(service, account)]
    }

    func set(_ data: Data, service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items[Self.keyed(service, account)] = data
    }

    func remove(service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items[Self.keyed(service, account)] = nil
    }

    func removeAll(service: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items = items.filter { !$0.key.hasPrefix(service + "\u{1}") }
    }
}

struct MeshTestSandbox {
    let suiteName: String
    let secrets = MeshTestSecrets()

    init(label: String = "router") throws {
        suiteName = "chat.popopx.mesh.\(label).tests.\(UUID().uuidString)"
        guard UserDefaults(suiteName: suiteName) != nil else {
            throw FakeSMPError(description: "UserDefaults suite unavailable")
        }
    }

    func makeStore() throws -> IdentityMappingStore {
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            throw FakeSMPError(description: "UserDefaults suite unavailable")
        }
        return IdentityMappingStore(defaults: defaults, secrets: secrets)
    }

    func reset() {
        UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName)
    }
}

/// 64 lower-case hex characters, distinguishable per fixture.
func meshTestHex(_ marker: String) -> String {
    let letters = CharacterSet(charactersIn: "0123456789abcdef")
    let cleaned = String(marker.unicodeScalars.filter { letters.contains($0) })
    return String((cleaned + String(repeating: "0", count: 64)).prefix(64))
}

/// Everything a test needs to poke at after `send` returns.
struct RouterParts {
    let core: FakeSMPCore
    let outbound: FakeOutbound
    let network: FakeConnectivity
    let judge: FakeBluetoothJudge
    let deduplicator: PopopxMeshDeduplicator
    /// Non-nil when the ACK is held: open it in `defer`, or a parked `sendTextOverSMP` outlives the test.
    let ackHold: Latch?
    /// Non-nil when the clock's delay is parked: same reason.
    let clockGate: Latch?

    func openLatches() {
        ackHold?.openNow()
        clockGate?.openNow()
    }
}

/// Builds one router over one store.
///
/// `heldACK` with an instant deadline is the "no ACK inside 3 s" world: the window runs out while the
/// server has not answered. `ackInTime` with a parked deadline is the healthy world: the ACK is the
/// only possible answer. Anything else would be a race, and a routing rule proved by a race is not
/// proved.
func makeRouterParts(
    store: IdentityMappingStore,
    online: Bool = true,
    radio: PopopxBluetoothState = .poweredOn,
    reachable: Set<String> = [],
    heldACK: Bool = false,
    ackInTime: Bool = false,
    smpRefuses: Bool = false,
    wrongIdInAck: Bool = false,
    meshRefuses: Bool = false,
    activeSessions: Set<String> = [],
    config: PopopxMeshConfig = .default,
    deduplicator: PopopxMeshDeduplicator? = nil,
    sharedDeduplicator: PopopxSharedMessageDeduplicator? = nil,
    queueURL: URL? = nil,
    recordsURL: URL? = nil,
    canFlushOutboundQueue: (@Sendable () -> Bool)? = nil,
    optimisticOutbox: PopopxMeshOptimisticOutbox? = nil,
    eventHub: PopopxMeshEventHub? = nil,
    onOptimisticPhase: (@Sendable (String, PopopxMeshOptimisticPhase) -> Void)? = nil
) async -> (PopopxMessageRouter, RouterParts) {
    let core = FakeSMPCore()
    let outbound = FakeOutbound()
    let network = FakeConnectivity()
    let judge = FakeBluetoothJudge()
    let ackHold = heldACK ? Latch() : nil
    let clockGate = ackInTime ? Latch() : nil
    let dedup = deduplicator ?? PopopxMeshDeduplicator()

    await core.setHold(ackHold)
    await core.setRefuses(smpRefuses)
    await core.setWrongIdInAck(wrongIdInAck)
    await outbound.setRefuses(meshRefuses)
    await outbound.setActiveNoiseSessions(activeSessions)
    await judge.setRadio(radio)
    await judge.setReachable(reachable)
    await network.setConnected(online)

    let clock = PopopxRoutingClock(
        date: { Date.now },
        delay: { _ in
            // Parked forever when the test wants the ACK to be the only answer; a real 0 otherwise,
            // which `PopopxRoutingClock.wall` treats as "the window already ran out".
            if let gate = clockGate { await gate.wait() }
        }
    )
    let router = PopopxMessageRouter(
        core: core,
        outbound: outbound,
        network: network,
        health: judge,
        store: store,
        deduplicator: dedup,
        sharedDeduplicator: sharedDeduplicator ?? .inMemory(),
        config: config,
        clock: clock,
        queueURL: queueURL,
        recordsURL: recordsURL,
        optimisticOutbox: optimisticOutbox,
        eventHub: eventHub,
        onOptimisticPhase: onOptimisticPhase,
        canFlushOutboundQueue: canFlushOutboundQueue ?? { true }
    )
    let parts = RouterParts(
        core: core,
        outbound: outbound,
        network: network,
        judge: judge,
        deduplicator: dedup,
        ackHold: ackHold,
        clockGate: clockGate
    )
    return (router, parts)
}

/// Binds a mesh key to a pending connection and then upgrades it, which is the only way module 1's table
/// can hold "this contactId is also this radio".
func bindAsContact(
    _ store: IdentityMappingStore,
    hex: String,
    tempConnId: Int64,
    contactId: Int64
) async throws {
    _ = try await store.bind(tempConnId: tempConnId, meshPublicKeyHex: hex, nickname: nil)
    let moved = try await store.upgradePendingConnection(tempConnId: tempConnId, toFinalContactId: contactId)
    #expect(moved == 1)
}

/// The routing rules with the Bluetooth retry switched off. Each test below about a failure reaching the
/// public network is really about the *re-route*; with the retry live the router asks the radio a couple
/// of times first, so these pin that knob off rather than count retries they never set out to prove.
/// `PopopxMeshRetransmitTests` covers the retry itself.
func noBLERetryConfig() -> PopopxMeshConfig {
    var config = PopopxMeshConfig.default
    config.meshDeliveryRetries = 0
    return config
}

/// Module 4's failure value: no BLE_ACK inside `bleAckTimeout`.
func meshFailure(messageId: String, peerHex: String? = nil) -> PopopxBluetoothDeliveryFailure {
    PopopxBluetoothDeliveryFailure(
        messageId: messageId,
        peerMeshPublicKeyHex: peerHex,
        peerIDHex: "aabbccddeeff0011",
        reason: .ackTimeout
    )
}

/// Lets an asynchronous edge (a restore subscription, a status stream) settle without a fixed sleep
/// long enough to hide a real bug.
func settled(_ check: () async -> Bool) async throws {
    for _ in 0..<100 {
        if await check() { return }
        try await Task.sleep(nanoseconds: 2_000_000)
    }
}

// MARK: - Tests

@Suite(.serialized)
struct PopopxMessageRouterTests {
    // MARK: Scenario A: online → offline / weak-network downgrade

    @Test("Scenario A: online and bound goes over SMP and never touches the radio")
    func onlineBoundUsesSMP() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa01")
        try await bindAsContact(store, hex: hex, tempConnId: 501, contactId: 77)
        let (router, parts) = await makeRouterParts(store: store, online: true, reachable: [hex], ackInTime: true)
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-online", target: .contactId(77), text: "hi")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 77))
        #expect(routed.bluetooth == .reachable(peerMeshPublicKeyHex: hex))
        #expect(await parts.core.requests.count == 1)
        #expect(await parts.core.requests.first?.text == "hi")
        #expect(await parts.core.requests.first?.messageId == "id-online")
        #expect(await parts.core.requests.first?.contactId == 77)
        #expect(await parts.outbound.sent.isEmpty, "a healthy public path must not light the radio")
        #expect(await parts.core.pairingCalls == 0, "the router must not start a pairing")
        #expect(await router.pendingMessageCount == 0)
        #expect(await router.currentStatus() == .smpOnline)
    }

    @Test("Near-field race: online with an active Noise neighbor sends SMP and a bridge-less BLE copy with one id")
    func nearFieldActiveSessionRacesBothChannels() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa11")
        try await bindAsContact(store, hex: hex, tempConnId: 511, contactId: 91)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            ackInTime: true,
            activeSessions: [hex]
        )
        defer { parts.openLatches() }

        // A bridge header and sealer are available: the near-field companion must still stay bridge-less.
        let link = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        await parts.core.setBridgeHeader(header, contactId: 91)
        await parts.outbound.setBridgeSealer(PopopxMeshIdentity.generate())

        let messageId = "id-nearfield-dual"
        let sharedMsgId = "AAECAwQFBgcICQoL"
        await parts.core.setSharedMsgIds([messageId: sharedMsgId])
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(91), text: "near field race")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 91))
        #expect(await parts.core.sentMessageIds == [messageId])
        try await settled { await parts.outbound.sentMessageIds == [sharedMsgId] }
        #expect(
            await parts.outbound.sentMessageIds == [sharedMsgId],
            "the BLE companion uses the core itemSharedMsgId that the SMP wire carries"
        )
        #expect(await parts.outbound.sent.first?.peer == hex)
        #expect(await parts.outbound.sent.first?.body == "near field race")
        #expect(await parts.outbound.observedSessionProbes == [hex])
        let envelope = try #require(await parts.outbound.lastEnvelope)
        #expect(envelope.id == sharedMsgId)
        #expect(envelope.smpBridge == nil, "near-field companion must not attach smpBridge")
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0, "no bridge ciphertext is sealed for a nearby race")
        #expect(await router.pendingMessageCount == 0)
        #expect(await router.currentStatus() == .smpOnline)
    }

    @Test("Near-field race: a host without itemSharedMsgId falls back to the router id on BLE")
    func nearFieldWithoutSharedIDFallsBackToRouterID() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa15")
        try await bindAsContact(store, hex: hex, tempConnId: 515, contactId: 95)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            ackInTime: true,
            activeSessions: [hex]
        )
        defer { parts.openLatches() }

        let messageId = "id-nearfield-fallback"
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(95), text: "fallback id")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 95))
        #expect(await parts.core.sentMessageIds == [messageId])
        #expect(await parts.outbound.sentMessageIds == [messageId])
        let envelope = try #require(await parts.outbound.lastEnvelope)
        #expect(envelope.id == messageId)
        #expect(envelope.smpBridge == nil)
    }

    @Test("Near-field race: no active Noise neighbor leaves the healthy path SMP-only")
    func nearFieldWithoutActiveSessionStaysSMPOnly() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa12")
        try await bindAsContact(store, hex: hex, tempConnId: 512, contactId: 92)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            ackInTime: true
        )
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-smp-only", target: .contactId(92), text: "online only")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 92))
        #expect(await parts.core.sentMessageIds == ["id-smp-only"])
        #expect(await parts.outbound.observedSessionProbes == [hex], "the engine is asked whether a session exists")
        #expect(await parts.outbound.sent.isEmpty, "without an active Noise session the radio stays idle")
        #expect(await parts.outbound.lastEnvelope == nil)
    }

    @Test("Near-field race: localMeshOnly skips the companion and keeps SMP-only")
    func nearFieldRaceRespectsLocalMeshOnly() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa13")
        try await bindAsContact(store, hex: hex, tempConnId: 513, contactId: 93)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            ackInTime: true,
            activeSessions: [hex]
        )
        defer { parts.openLatches() }
        await parts.core.setLocalMeshOnly(true, contactId: 93)

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-localonly", target: .contactId(93), text: "private local only")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 93))
        #expect(await parts.core.sentMessageIds == ["id-localonly"])
        #expect(await parts.outbound.sent.isEmpty, "a localMeshOnly contact never gets the SMP companion")
        #expect(await parts.outbound.observedSessionProbes.isEmpty)
    }

    @Test("Near-field race: early shared id dispatches BLE while SMP and its deadline are still held")
    func nearFieldEarlySharedIDDispatchesWhileSMPHeld() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa14")
        try await bindAsContact(store, hex: hex, tempConnId: 514, contactId: 94)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            heldACK: true,
            ackInTime: true,
            activeSessions: [hex]
        )
        defer { parts.openLatches() }

        let link = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        await parts.core.setBridgeHeader(header, contactId: 94)
        await parts.outbound.setBridgeSealer(PopopxMeshIdentity.generate())

        let messageId = "id-nearfield-slow"
        let sharedMsgId = "AAECAwQFBgcICQoL"
        await parts.core.setSharedMsgIds([messageId: sharedMsgId])
        let sendTask = Task {
            await router.send(
                PopopxOutboundMessage(messageId: messageId, target: .contactId(94), text: "weak smp near field")
            )
        }

        // Both latches stay closed: the SMP ACK is held and the 3-second deadline is parked. Seeing
        // the companion here proves it launched from the early shared-id callback, not settlement.
        try await settled { await parts.outbound.sentMessageIds == [sharedMsgId] }
        try await settled {
            let fields = await router.sendPipelineFields(forWireId: sharedMsgId)
            return fields?.earlyBLEAt != nil
        }
        let earlyFields = try #require(await router.sendPipelineFields(forWireId: sharedMsgId))
        #expect(earlyFields.wireId == sharedMsgId)
        #expect(earlyFields.routerId == messageId)
        #expect(earlyFields.earlyBLEAt != nil)
        #expect(earlyFields.smpLocalSettleAt == nil, "local settlement is still pending while the SMP call is held")
        #expect(earlyFields.remoteServerAckAt == nil)
        #expect(earlyFields.blePeerAckAt == nil)
        #expect(await parts.core.sentMessageIds == [messageId])
        #expect(await parts.outbound.sentMessageIds == [sharedMsgId], "the BLE copy uses the early shared id")
        #expect(await parts.outbound.envelopes.count == 1)
        #expect(await parts.outbound.lastEnvelope?.smpBridge == nil)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)

        // Let the timeout expire now: the already-dispatched companion must satisfy the parallel
        // outcome without adding a second or bridged copy.
        parts.clockGate?.openNow()
        let routed = await sendTask.value
        #expect(routed.outcome == .smpUnacknowledgedMeshParallel(contactId: 94, peerMeshPublicKeyHex: hex))
        #expect(await parts.outbound.sentMessageIds == [sharedMsgId], "the companion copy is the only mesh send")
        #expect(await parts.outbound.envelopes.count == 1)
        #expect(await parts.outbound.lastEnvelope?.smpBridge == nil)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)
        #expect(await router.currentStatus() == .dualChannel(peerMeshPublicKeyHex: hex))
    }

    @Test("Send pipeline: early BLE, local SMP settle, remote row ACK and peer BLE_ACK stay distinct")
    func sendPipelineSeparatesAckLayers() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa16")
        try await bindAsContact(store, hex: hex, tempConnId: 516, contactId: 96)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            heldACK: true,
            ackInTime: true,
            activeSessions: [hex]
        )
        defer { parts.openLatches() }
        await router.start()

        let messageId = "id-pipeline-layers"
        let sharedMsgId = "AAECAwQFBgcICQoL-pipeline"
        await parts.core.setSharedMsgIds([messageId: sharedMsgId])
        await parts.core.setAppChatItemIDs([messageId: 9001])
        let sendTask = Task {
            await router.send(
                PopopxOutboundMessage(messageId: messageId, target: .contactId(96), text: "three layers")
            )
        }

        // Layer 1: the early callback claims the companion while SMP is still held.
        try await settled {
            let fields = await router.sendPipelineFields(forWireId: sharedMsgId)
            return fields?.earlyBLEAt != nil
        }
        let earlyFields = try #require(await router.sendPipelineFields(forWireId: sharedMsgId))
        #expect(earlyFields.earlyBLEAt != nil)
        #expect(earlyFields.smpLocalSettleAt == nil, "the local settlement is still pending")

        // Layer 2: the local send call returns. This is local settlement, not remote confirmation.
        parts.ackHold?.openNow()
        let routed = await sendTask.value
        #expect(routed.outcome == .smpAcknowledged(contactId: 96))
        try await settled {
            let fields = await router.sendPipelineFields(forWireId: sharedMsgId)
            return fields?.smpLocalSettleAt != nil
        }
        let settledFields = try #require(await router.sendPipelineFields(forWireId: sharedMsgId))
        let earlyAt = try #require(settledFields.earlyBLEAt)
        let settleAt = try #require(settledFields.smpLocalSettleAt)
        #expect(earlyAt <= settleAt)
        #expect(settledFields.routerId == messageId)
        #expect(settledFields.remoteServerAckAt == nil, "a local return is not a remote server ACK")
        #expect(settledFields.blePeerAckAt == nil)
        let localLine = settledFields.line(stage: .smpLocalSettle)
        #expect(localLine.contains("wire_id=\(sharedMsgId)"))
        #expect(localLine.contains("early_ble_at=\(PopopxSendPipelineLog.timestamp(earlyAt))"))
        #expect(localLine.contains("smp_local_settle_at=\(PopopxSendPipelineLog.timestamp(settleAt))"))
        #expect(localLine.contains("smp_local_settle_source=local_sendTextOverSMP_return"))
        #expect(localLine.contains("smp_local_settle_is_remote_ack=0"))
        #expect(localLine.contains("remote_server_confirmed=0"))
        #expect(localLine.contains("remote_server_ack_at=-"))
        #expect(localLine.contains("ble_peer_ack_at=-"))

        // Layer 3a: the core row reaches .sndSent/.sndRcvd independently of the local return.
        let remoteAt = Date(timeIntervalSince1970: 1_800_100_000)
        #expect(await router.recordRemoteServerAck(wireId: sharedMsgId, appChatItemId: 9001, at: remoteAt))
        #expect(
            await router.recordRemoteServerAck(
                wireId: sharedMsgId,
                appChatItemId: 9001,
                at: remoteAt.addingTimeInterval(5)
            ) == false,
            "the first remote confirmation wins"
        )
        let remoteFields = try #require(await router.sendPipelineFields(forWireId: sharedMsgId))
        #expect(remoteFields.remoteServerAckAt == remoteAt)
        #expect(remoteFields.smpLocalSettleAt == settleAt)
        let remoteLine = remoteFields.line(stage: .remoteServerAck)
        #expect(remoteLine.contains("stage=remote_server_ack"))
        #expect(remoteLine.contains("remote_server_confirmed=1"))
        #expect(remoteLine.contains("remote_server_ack_at=\(PopopxSendPipelineLog.timestamp(remoteAt))"))

        // Layer 3b: the peer's BLE_ACK arrives through module 4's confirmation sink.
        let bleAt = Date(timeIntervalSince1970: 1_800_100_010)
        await parts.judge.deliverConfirmation(messageId: sharedMsgId, at: bleAt)
        try await settled {
            let fields = await router.sendPipelineFields(forWireId: sharedMsgId)
            return fields?.blePeerAckAt != nil
        }
        let allFields = try #require(await router.sendPipelineFields(forWireId: sharedMsgId))
        #expect(allFields.blePeerAckAt == bleAt)
        let bleLine = allFields.line(stage: .blePeerAck)
        #expect(bleLine.contains("stage=ble_peer_ack"))
        #expect(bleLine.contains("ble_peer_ack_at=\(PopopxSendPipelineLog.timestamp(bleAt))"))

        // Ordinary direct traffic the router never observed is not added to the ledger.
        #expect(
            await router.recordRemoteServerAck(
                wireId: "untracked-wire-id",
                appChatItemId: 99_999,
                at: remoteAt
            ) == false
        )
        await router.stop()
    }

    @Test("Send pipeline: remote row ACK resolves the router-keyed row through the flushed app item id")
    func sendPipelineRemoteAckResolvesFlushedRow() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa17")
        try await bindAsContact(store, hex: hex, tempConnId: 517, contactId: 97)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            ackInTime: true
        )
        defer { parts.openLatches() }

        let messageId = "id-pipeline-smp-only"
        let appItemId: Int64 = 4242
        await parts.core.setAppChatItemIDs([messageId: appItemId])
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(97), text: "smp only")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 97))
        try await settled {
            let fields = await router.sendPipelineFields(forWireId: messageId)
            return fields?.smpLocalSettleAt != nil
        }
        let localFields = try #require(await router.sendPipelineFields(forWireId: messageId))
        #expect(localFields.earlyBLEAt == nil, "no active Noise session means no early BLE companion")
        #expect(localFields.smpLocalSettleAt != nil)
        #expect(localFields.remoteServerAckAt == nil)
        let remoteAt = Date(timeIntervalSince1970: 1_800_200_000)
        #expect(await router.recordRemoteServerAck(wireId: nil, appChatItemId: appItemId, at: remoteAt))
        let fields = try #require(await router.sendPipelineFields(forWireId: messageId))
        #expect(fields.routerId == messageId)
        #expect(fields.remoteServerAckAt == remoteAt)
    }

    @Test("Scenario A: offline and the peer is on the radio falls back to the mesh")
    func offlineFallsBackToMesh() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa02")
        try await bindAsContact(store, hex: hex, tempConnId: 502, contactId: 78)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex])
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-mesh", target: .contactId(78), text: "moved closer")
        )
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))
        #expect(await parts.outbound.sentMessageIds == ["id-mesh"])
        #expect(await parts.core.requests.isEmpty, "no path, so no SMP request at all")
        #expect(await router.currentStatus() == .meshOnly(peerMeshPublicKeyHex: hex))
    }

    @Test("Scenario A rule 1: no SMP ACK in 3s and a reachable peer puts the same id on the mesh too")
    func slowSMPAddsParallelMesh() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa03")
        try await bindAsContact(store, hex: hex, tempConnId: 503, contactId: 79)
        let (router, parts) = await makeRouterParts(store: store, online: true, reachable: [hex], heldACK: true)
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-parallel", target: .contactId(79), text: "weak network")
        )
        #expect(
            routed.outcome == .smpUnacknowledgedMeshParallel(contactId: 79, peerMeshPublicKeyHex: hex),
            "the window measures an ACK, so the SMP send must still be in flight underneath it"
        )
        #expect(await parts.core.sentMessageIds == ["id-parallel"])
        #expect(await parts.outbound.sentMessageIds == ["id-parallel"], "the mesh copy keeps the id")
        #expect(await parts.outbound.sent.first?.peer == hex)
        #expect(await router.currentStatus() == .dualChannel(peerMeshPublicKeyHex: hex))
        #expect(await router.pendingMessageCount == 0, "a parallel send is not a failure")
    }

    @Test("Scenario A: a slow SMP with no mesh to add is reported, not swallowed")
    func slowSMPWithoutMeshStaysUnacknowledged() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa04")
        try await bindAsContact(store, hex: hex, tempConnId: 504, contactId: 80)
        // Reachable set empty: the peer left range, so there is no second channel to add.
        let (router, parts) = await makeRouterParts(store: store, online: true, heldACK: true)
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-slow", target: .contactId(80), text: "public network only")
        )
        #expect(routed.outcome == .smpUnacknowledgedNoMesh(contactId: 80))
        #expect(routed.bluetooth == .peerOutOfRange(peerMeshPublicKeyHex: hex))
        #expect(await parts.outbound.sent.isEmpty)
    }

    @Test("Scenario A: an ACK naming a different id is not an ACK")
    func ackWithForeignIdIsNoAck() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("aa05")
        try await bindAsContact(store, hex: hex, tempConnId: 505, contactId: 81)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            heldACK: true,
            wrongIdInAck: true
        )
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-wrong", target: .contactId(81), text: "the wrong id")
        )
        #expect(routed.outcome == .smpUnacknowledgedMeshParallel(contactId: 81, peerMeshPublicKeyHex: hex))
        // The late ACK names somebody else's message: it cannot deliver ours, and must not queue it.
        #expect(await router.unacknowledgedMeshMessages.isEmpty)
        #expect(await parts.core.sentMessageIds == ["id-wrong"])
    }

    // MARK: Scenario B pre-send prediction

    @Test("Pre-send prediction: a peer silent past peerReachabilityTimeout skips Bluetooth")
    func preJudgeSkipsOutOfRangePeer() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("bb01")
        try await bindAsContact(store, hex: hex, tempConnId: 601, contactId: 88)
        let (router, parts) = await makeRouterParts(store: store, online: true, ackInTime: true)
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-silent", target: .contactId(88), text: "out of range")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 88))
        #expect(routed.bluetooth == .peerOutOfRange(peerMeshPublicKeyHex: hex))
        #expect(await parts.outbound.sent.isEmpty, "a peer silent for 15 seconds cannot occupy the send window")
        #expect(await parts.judge.lastAskedTimeout == PopopxMeshConfig.default.peerReachabilityTimeout)
        #expect(await parts.judge.askedKeys == [hex])
    }

    @Test("Pre-send prediction: our own radio off skips Bluetooth")
    func preJudgeSkipsWhenRadioIsOff() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("bb02")
        try await bindAsContact(store, hex: hex, tempConnId: 602, contactId: 89)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            radio: .poweredOff,
            reachable: [hex],
            ackInTime: true
        )
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-off", target: .contactId(89), text: "Bluetooth is off")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 89))
        #expect(routed.bluetooth == .radioUnavailable(.poweredOff))
        #expect(await parts.judge.askedKeys.isEmpty, "a dead radio must not even be asked")
        #expect(await parts.outbound.sent.isEmpty)
    }

    @Test("Pre-send prediction: an unknown mesh key is not bound, so there is no radio to predict about")
    func preJudgeHasNothingToPredictForAStranger() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (router, parts) = await makeRouterParts(store: store, online: true, ackInTime: true)
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-unknown", target: .meshPublicKeyHex(meshTestHex("bb03")), text: "stranger")
        )
        #expect(routed.bluetooth == .notBound)
        #expect(await parts.judge.askedKeys.isEmpty)
        #expect(routed.outcome == .refusedUnboundStranger(peerMeshPublicKeyHex: nil))
    }

    // MARK: Scenario B in flight: onBluetoothDeliveryFailed

    @Test("In-flight timeout re-routing: a delivery failure re-sends over SMP with the original messageId")
    func deliveryFailureReroutesKeepingID() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("cc01")
        try await bindAsContact(store, hex: hex, tempConnId: 701, contactId: 99)
        // Offline at send time, so the mesh is the first channel; the failure arrives afterwards.
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex], ackInTime: true, config: noBLERetryConfig())
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-ble", target: .contactId(99), text: "Bluetooth first")
        )
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))
        #expect(await parts.core.requests.isEmpty)

        // The path comes back, then BLE_ACK times out at 5 s.
        await parts.network.setConnected(true)
        let outcome = await router.onBluetoothDeliveryFailed(messageId: "id-ble", peerMeshKey: hex)
        #expect(outcome == .smpAcknowledged(contactId: 99))
        let requests = await parts.core.requests
        #expect(requests.map(\.messageId) == ["id-ble"], "re-routing must keep the original messageId")
        #expect(requests.map(\.text) == ["Bluetooth first"])
        #expect(requests.map(\.contactId) == [99])
        #expect(await parts.outbound.sentMessageIds == ["id-ble"], "one Bluetooth copy, one public-network copy, the same id")
        #expect(await router.pendingMessageCount == 0)
    }

    @Test("In-flight re-routing is idempotent: the second failure of one id does not re-send")
    func secondFailureOfSameIDIsDuplicate() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("cc02")
        try await bindAsContact(store, hex: hex, tempConnId: 702, contactId: 100)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex], heldACK: true, config: noBLERetryConfig())
        defer { parts.openLatches() }

        _ = await router.send(
            PopopxOutboundMessage(messageId: "id-twice", target: .contactId(100), text: "relay repeated flood")
        )
        await parts.network.setConnected(true)
        let first = await router.onBluetoothDeliveryFailed(messageId: "id-twice", peerMeshKey: hex)
        #expect(first == .smpUnacknowledgedNoMesh(contactId: 100))
        let second = await router.onBluetoothDeliveryFailed(messageId: "id-twice", peerMeshKey: hex)
        #expect(second == .duplicate(messageId: "id-twice"))
        #expect(await parts.core.sentMessageIds == ["id-twice"], "one id may be re-delivered over the public network only once")
    }

    @Test("In flight: a failure for an id this router never journaled re-sends nothing")
    func failureForUnknownIDDoesNothing() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (router, parts) = await makeRouterParts(store: store, online: true)
        defer { parts.openLatches() }

        let outcome = await router.onBluetoothDeliveryFailed(messageId: "id-ghost", peerMeshKey: meshTestHex("cc03"))
        #expect(outcome == .nothingToReroute(messageId: "id-ghost"))
        #expect(await parts.core.requests.isEmpty)
        #expect(await parts.outbound.sent.isEmpty)
        #expect(await router.pendingMessageCount == 0, "there is no text to queue either")
    }

    @Test("A BLE_ACK timeout is handed to the engine so a dead session can be rebuilt; other failures are not")
    func ackTimeoutIsHandedToTheEngine() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (router, parts) = await makeRouterParts(store: store, online: true)
        defer { parts.openLatches() }
        let hex = meshTestHex("cc07")

        let timedOut = await router.onBluetoothDeliveryFailed(meshFailure(messageId: "id-timeout", peerHex: hex))
        #expect(timedOut == .nothingToReroute(messageId: "id-timeout"))
        #expect(await parts.outbound.ackTimeoutNotes == [hex])

        let linkLost = PopopxBluetoothDeliveryFailure(
            messageId: "id-link-lost",
            peerMeshPublicKeyHex: hex,
            peerIDHex: "aabbccddeeff0011",
            reason: .linkLost
        )
        _ = await router.onBluetoothDeliveryFailed(linkLost)
        let keyless = PopopxBluetoothDeliveryFailure(
            messageId: "id-keyless",
            peerMeshPublicKeyHex: nil,
            peerIDHex: "aabbccddeeff0011",
            reason: .ackTimeout
        )
        _ = await router.onBluetoothDeliveryFailed(keyless)
        #expect(await parts.outbound.ackTimeoutNotes == [hex], "only a keyed ack timeout reaches the engine")
    }

    @Test("In flight: a failure while offline parks the message in unacknowledgedMeshMessages")
    func failureWhileOfflineQueues() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("cc04")
        try await bindAsContact(store, hex: hex, tempConnId: 704, contactId: 101)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex], config: noBLERetryConfig())
        defer { parts.openLatches() }

        _ = await router.send(PopopxOutboundMessage(messageId: "id-park", target: .contactId(101), text: "offline"))
        let outcome = await router.onBluetoothDeliveryFailed(messageId: "id-park", peerMeshKey: hex)
        #expect(outcome == .queuedOffline(.peerUnreachable))
        let queue = await router.unacknowledgedMeshMessages
        #expect(queue.count == 1)
        let parked = try #require(queue["id-park"])
        #expect(parked.messageId == "id-park", "the queue entry is addressed by the same id")
        #expect(parked.text == "offline")
        #expect(parked.peerMeshPublicKeyHex == hex)
        #expect(parked.reason == .peerUnreachable)
        #expect(await parts.core.requests.isEmpty)
    }

    @Test("Module 4 linkage: start() installs the sink once, and one callback re-sends once")
    func failureHandlerInstalledThroughModuleFour() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("cc05")
        try await bindAsContact(store, hex: hex, tempConnId: 705, contactId: 102)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex], ackInTime: true, config: noBLERetryConfig())
        defer { parts.openLatches() }

        await router.start()
        #expect(await parts.judge.hasHandler)
        #expect(await parts.judge.hasConfirmationHandler)
        // Repeated starts — the global fuse gets toggled — must not leave two sinks or two re-sends.
        await router.start()
        await router.start()

        _ = await router.send(PopopxOutboundMessage(messageId: "id-sink", target: .contactId(102), text: "linkage"))
        await parts.network.setConnected(true)
        await parts.judge.deliverFailure(meshFailure(messageId: "id-sink", peerHex: hex))
        #expect(await parts.core.sentMessageIds == ["id-sink"], "the sink reached the router at all")
        #expect(await parts.core.requests.count == 1, "one callback, one re-send, however many installs")
        await router.stop()
        #expect(await parts.judge.hasHandler == false, "stop() retracts the sink")
        #expect(await parts.judge.hasConfirmationHandler == false, "stop() retracts the BLE_ACK sink")
    }

    @Test("Module 4 linkage: a failure that names no mesh key still re-sends to the bound contact")
    func failureWithoutPeerKeyStillResolvesContact() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("cc06")
        try await bindAsContact(store, hex: hex, tempConnId: 706, contactId: 103)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex], ackInTime: true, config: noBLERetryConfig())
        defer { parts.openLatches() }

        _ = await router.send(
            PopopxOutboundMessage(messageId: "id-nokey", target: .contactId(103), text: "the relay only knows the wire id")
        )
        await parts.network.setConnected(true)
        // A relay can drop a flood before the sender's key is known, and module 4 still reports it.
        let outcome = await router.onBluetoothDeliveryFailed(messageId: "id-nokey", peerMeshKey: nil)
        #expect(outcome == .smpAcknowledged(contactId: 103))
        #expect(await parts.core.sentMessageIds == ["id-nokey"], "the id is kept even without the peer key")
    }

    // MARK: The pure-offline fallback and the network-restore flush

    @Test("Pure-offline fallback: neither channel can take it, so it waits in unacknowledgedMeshMessages")
    func offlineAndUnreachableQueues() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd01")
        try await bindAsContact(store, hex: hex, tempConnId: 801, contactId: 110)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }
        #expect(await router.currentStatus() == .pathUnknown, "no send has happened yet, so nothing is claimed")

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-queue", target: .contactId(110), text: "neither path works")
        )
        #expect(routed.outcome == .queuedOffline(.peerUnreachable))
        #expect(await router.pendingMessageCount == 1)
        #expect(await router.currentStatus() == .queued(messageCount: 1))
        #expect(await parts.core.requests.isEmpty)

        // The same id again must not grow a second entry: that is the retry-safety half of the rule.
        let again = await router.send(
            PopopxOutboundMessage(messageId: "id-queue", target: .contactId(110), text: "neither path works")
        )
        #expect(again.outcome == .duplicate(messageId: "id-queue"))
        #expect(await router.pendingMessageCount == 1)
    }

    @Test("Pure-offline fallback: the mesh refusing the frame queues under meshRefused")
    func meshRefusalQueues() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd02")
        try await bindAsContact(store, hex: hex, tempConnId: 802, contactId: 111)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex], meshRefuses: true)
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-refused", target: .contactId(111), text: "the frame was refused")
        )
        #expect(routed.outcome == .queuedOffline(.meshRefused))
        #expect(await router.pendingMessageCount == 1)
        #expect(await parts.outbound.sent.isEmpty, "refused means the frame never reached the radio")
    }

    @Test("optimistic outbox: a send no channel took is journaled as queued, once")
    func queuedOfflineNotesOptimisticEntry() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let outbox = PopopxMeshOptimisticOutbox(
            fileURL: directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        )
        let store = try sandbox.makeStore()
        let hex = meshTestHex("de01")
        try await bindAsContact(store, hex: hex, tempConnId: 860, contactId: 160)
        let (router, parts) = await makeRouterParts(
            store: store, online: false, reachable: [], optimisticOutbox: outbox
        )
        defer { parts.openLatches() }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
        // what the host's tap-time insert does: the entry exists before the router has a verdict
        _ = try outbox.append(
            PopopxMeshOptimisticEntry(
                messageId: "opt-queue",
                contactId: 160,
                text: "sent with no link",
                localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 1),
                createdAtMs: nowMs,
                updatedAtMs: nowMs
            ),
            nowMs: nowMs
        )

        _ = await router.send(
            PopopxOutboundMessage(messageId: "opt-queue", target: .contactId(160), text: "sent with no link")
        )
        let entries = try outbox.entries(contactId: 160, nowMs: nowMs)
        #expect(entries.map(\.messageId) == ["opt-queue"], "one send, one ledger entry")
        #expect(entries.first?.phase == .queued)
        #expect(entries.first?.text == "sent with no link")
        #expect(outbox.contains(messageId: "opt-queue"))

        _ = await router.send(
            PopopxOutboundMessage(messageId: "opt-queue", target: .contactId(160), text: "sent with no link")
        )
        #expect(try outbox.entries(nowMs: nowMs).count == 1, "a retry of one send is not a second bubble")
    }

    @Test("optimistic outbox: a mesh send moves its entry to sent, and never back")
    func meshSendNotesSentPhase() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let outbox = PopopxMeshOptimisticOutbox(
            fileURL: directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        )
        let store = try sandbox.makeStore()
        let hex = meshTestHex("de02")
        try await bindAsContact(store, hex: hex, tempConnId: 861, contactId: 161)
        let (router, parts) = await makeRouterParts(
            store: store, online: false, reachable: [hex], optimisticOutbox: outbox
        )
        defer { parts.openLatches() }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)

        // The host writes the entry at tap time, before the router has any verdict at all.
        _ = try outbox.append(
            PopopxMeshOptimisticEntry(
                messageId: "opt-carried",
                contactId: 161,
                text: "over the radio",
                localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 7),
                createdAtMs: nowMs,
                updatedAtMs: nowMs
            ),
            nowMs: nowMs
        )
        let routed = await router.send(
            PopopxOutboundMessage(messageId: "opt-carried", target: .contactId(161), text: "over the radio")
        )
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))
        #expect(try outbox.entries(contactId: 161, nowMs: nowMs).first?.phase == .sent)
        #expect(try outbox.entries(nowMs: nowMs).count == 1, "the verdict updates the row, it does not add one")
        // A later queue write cannot un-accept a radio that already took the message.
        #expect(try !outbox.note(.queued, messageId: "opt-carried", nowMs: nowMs))
        #expect(try outbox.entries(nowMs: nowMs).first?.phase == .sent)
    }

    @Test("optimistic outbox: queued → sent → delivered, the hook fires, and a reload keeps delivered")
    func optimisticPhasesAdvanceAndPersistAcrossReload() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let fileURL = directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        let outbox = PopopxMeshOptimisticOutbox(fileURL: fileURL)
        let store = try sandbox.makeStore()
        let hex = meshTestHex("de04")
        try await bindAsContact(store, hex: hex, tempConnId: 863, contactId: 163)
        let phases = OptimisticPhaseLog()
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [hex],
            optimisticOutbox: outbox,
            onOptimisticPhase: { messageId, phase in phases.append(messageId, phase) }
        )
        defer { parts.openLatches() }
        await router.start()
        try await withTeardown {
            let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
            _ = try outbox.append(
                PopopxMeshOptimisticEntry(
                    messageId: "opt-stage",
                    contactId: 163,
                    text: "clock → tick → tick tick",
                    localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 5),
                    createdAtMs: nowMs,
                    updatedAtMs: nowMs
                ),
                nowMs: nowMs
            )
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .queued, "the tap-time row is a clock")

            let routed = await router.send(
                PopopxOutboundMessage(messageId: "opt-stage", target: .contactId(163), text: "clock → tick → tick tick")
            )
            #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .sent, "a radio took it: single tick")
            #expect(await router.pendingMessageCount == 0, "the BLE send leaves no SMP retry behind")

            // The peer's BLE_ACK reaches module 4 and is relayed to the router's confirmation handler.
            await parts.judge.deliverConfirmation(messageId: "opt-stage")
            #expect(try outbox.entries(nowMs: nowMs).first?.phase == .delivered, "receipt: double tick")
            #expect(phases.all.map(\.messageId) == ["opt-stage", "opt-stage"])
            #expect(phases.all.map(\.phase) == [.sent, .delivered])

            // A fresh ledger over the same file (reload / cold start) still reads delivered.
            let reloaded = PopopxMeshOptimisticOutbox(fileURL: fileURL)
            #expect(try reloaded.entries(nowMs: nowMs).first?.phase == .delivered)
            #expect(try !reloaded.note(.sent, messageId: "opt-stage", nowMs: nowMs), "a receipt is never taken back")
        } teardown: {
            await router.stop()
        }
    }

    @Test("optimistic outbox: BLE-sent message is not re-sent over SMP on restore, pure queued still flushes")
    func bleSentMessageIsNotFlushedOnNetworkRestore() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let outbox = PopopxMeshOptimisticOutbox(
            fileURL: directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        )
        let store = try sandbox.makeStore()
        let hex = meshTestHex("de05")
        try await bindAsContact(store, hex: hex, tempConnId: 864, contactId: 164)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [hex],
            ackInTime: true,
            optimisticOutbox: outbox
        )
        defer { parts.openLatches() }
        await router.start()
        try await withTeardown {
            let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
            for (index, id) in ["opt-ble", "opt-pure"].enumerated() {
                _ = try outbox.append(
                    PopopxMeshOptimisticEntry(
                        messageId: id,
                        contactId: 164,
                        text: "text of \(id)",
                        localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: index),
                        createdAtMs: nowMs,
                        updatedAtMs: nowMs
                    ),
                    nowMs: nowMs
                )
            }

            // 1. Peer reachable: the radio carries the first message; it must not wait in the SMP queue.
            let ble = await router.send(
                PopopxOutboundMessage(messageId: "opt-ble", target: .contactId(164), text: "text of opt-ble")
            )
            #expect(ble.outcome == .meshSent(peerMeshPublicKeyHex: hex))
            #expect(await router.pendingMessageCount == 0)
            #expect(try outbox.entries(nowMs: nowMs).first(where: { $0.messageId == "opt-ble" })?.phase == .sent)

            // 2. Peer out of range and no bridge carrier: the second message is only locally queued.
            await parts.judge.setReachable([])
            let pure = await router.send(
                PopopxOutboundMessage(messageId: "opt-pure", target: .contactId(164), text: "text of opt-pure")
            )
            #expect(pure.outcome == .queuedOffline(.peerUnreachable))
            #expect(await router.pendingMessageCount == 1)
            #expect(try outbox.entries(nowMs: nowMs).first(where: { $0.messageId == "opt-pure" })?.phase == .queued)
            #expect(await parts.outbound.sentMessageIds == ["opt-ble"], "the radio carried only the first")

            // 3. Restore the public network: the path edge flushes only the pure-queued message.
            await parts.network.setConnected(true)
            try await settled { await router.pendingMessageCount == 0 }
            #expect(await parts.core.flushRequests.map(\.messageId) == ["opt-pure"],
                    "flushTextOverSMP is called for the pure-queued id only")
            #expect(await parts.core.sentMessageIds == ["opt-pure"],
                    "the BLE-sent id is never handed to the public network")
            #expect(!(await parts.core.sentMessageIds.contains("opt-ble")))
            #expect(!(await parts.core.flushRequests.contains(where: { $0.messageId == "opt-ble" })))
            #expect(try outbox.entries(nowMs: nowMs).first(where: { $0.messageId == "opt-ble" })?.phase == .sent)
            #expect(try !outbox.contains(messageId: "opt-pure"), "the flushed row is owned by the database now")
        } teardown: {
            await router.stop()
        }
    }

    @Test("optimistic outbox: a flushed backlog message carries its queue time as sentAt, not the flush moment")
    func flushedMessageKeepsQueueTimeAsSentAt() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let outbox = PopopxMeshOptimisticOutbox(
            fileURL: directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        )
        let store = try sandbox.makeStore()
        let hex = meshTestHex("de06")
        try await bindAsContact(store, hex: hex, tempConnId: 865, contactId: 165)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            ackInTime: true,
            optimisticOutbox: outbox
        )
        defer { parts.openLatches() }
        await router.start()
        try await withTeardown {
            let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
            _ = try outbox.append(
                PopopxMeshOptimisticEntry(
                    messageId: "opt-queued-time",
                    contactId: 165,
                    text: "queued while offline",
                    localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 6),
                    createdAtMs: nowMs,
                    updatedAtMs: nowMs
                ),
                nowMs: nowMs
            )
            let queued = await router.send(
                PopopxOutboundMessage(
                    messageId: "opt-queued-time",
                    target: .contactId(165),
                    text: "queued while offline"
                )
            )
            #expect(queued.outcome == .queuedOffline(.peerUnreachable))
            let queuedAt = try #require(await router.pendingMessages().first?.queuedAt)

            // The restore lands well after the queue time, so a request stamped at flush time
            // cannot equal the queue time.
            try await Task.sleep(nanoseconds: 50_000_000)
            await parts.network.setConnected(true)
            try await settled { await router.pendingMessageCount == 0 }

            let flushed = try #require(await parts.core.flushRequests.first)
            #expect(flushed.messageId == "opt-queued-time")
            #expect(flushed.sentAt == queuedAt,
                    "the flushed request keeps the queue time so the re-rendered bubble keeps its time label")
            #expect(flushed.sentAt.timeIntervalSinceNow < -0.03,
                    "the sent time is the queue time, not the flush moment")
        } teardown: {
            await router.stop()
        }
    }

    @Test("optimistic outbox: an acknowledged SMP send drops the entry, a refusal drops it too")
    func settledSendsDropTheOptimisticEntry() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let outbox = PopopxMeshOptimisticOutbox(
            fileURL: directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName)
        )
        let store = try sandbox.makeStore()
        let hex = meshTestHex("de03")
        try await bindAsContact(store, hex: hex, tempConnId: 862, contactId: 162)
        let (router, parts) = await makeRouterParts(
            store: store, online: true, ackInTime: true, optimisticOutbox: outbox
        )
        defer { parts.openLatches() }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
        _ = try outbox.append(
            PopopxMeshOptimisticEntry(
                messageId: "opt-ack",
                contactId: 162,
                text: "the public network took it",
                localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 3),
                createdAtMs: nowMs,
                updatedAtMs: nowMs
            ),
            nowMs: nowMs
        )
        #expect(outbox.contains(messageId: "opt-ack"))

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "opt-ack", target: .contactId(162), text: "the public network took it")
        )
        #expect(routed.outcome == .smpAcknowledged(contactId: 162))
        // The ack is recorded by the send's own task, so the ledger drop is an asynchronous edge.
        try await settled { !outbox.contains(messageId: "opt-ack") }
        #expect(!outbox.contains(messageId: "opt-ack"), "the database row owns the bubble now")
        #expect(try outbox.entries(nowMs: nowMs).isEmpty)

        // A send nothing can ever carry is refused, and its bubble must not linger as a promise.
        let (stranger, strangerParts) = await makeRouterParts(
            store: try sandbox.makeStore(), online: false, reachable: [], optimisticOutbox: outbox
        )
        defer { strangerParts.openLatches() }
        _ = try outbox.append(
            PopopxMeshOptimisticEntry(
                messageId: "opt-refused",
                contactId: 777,
                text: "no route at all",
                localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: nowMs, tail: 4),
                createdAtMs: nowMs,
                phase: .sent,
                updatedAtMs: nowMs
            ),
            nowMs: nowMs
        )
        let refused = await stranger.send(
            PopopxOutboundMessage(messageId: "opt-refused", target: .tempConnId(777), text: "no route at all")
        )
        #expect(refused.outcome == .refusedUnboundStranger(peerMeshPublicKeyHex: nil))
        #expect(!outbox.contains(messageId: "opt-refused"))
    }

    @Test("flushPendingMessagesOnNetworkRestore re-sends the backlog in order, keeping every id")
    func flushReplaysBacklogInOrder() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd03")
        try await bindAsContact(store, hex: hex, tempConnId: 803, contactId: 112)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [], ackInTime: true)
        defer { parts.openLatches() }

        _ = await router.send(PopopxOutboundMessage(messageId: "aaa-1", target: .contactId(112), text: "the first message"))
        _ = await router.send(PopopxOutboundMessage(messageId: "aaa-2", target: .contactId(112), text: "the second message"))
        _ = await router.send(PopopxOutboundMessage(messageId: "aaa-3", target: .contactId(112), text: "the third message"))
        #expect(await router.pendingMessageCount == 3)

        await parts.network.setConnected(true)
        #expect(await router.flushPendingMessagesOnNetworkRestore() == 3)
        #expect(await router.pendingMessageCount == 0)
        #expect(await parts.core.sentMessageIds == ["aaa-1", "aaa-2", "aaa-3"], "the flush order = the input order")
        #expect(await parts.core.contactIds == [112, 112, 112])
        #expect(await router.currentStatus() == .smpOnline)
    }

    @Test("flush is a no-op while offline and leaves the queue untouched")
    func flushRefusesWhileOffline() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd04")
        try await bindAsContact(store, hex: hex, tempConnId: 804, contactId: 113)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        _ = await router.send(PopopxOutboundMessage(messageId: "id-stay", target: .contactId(113), text: "wait here"))
        #expect(await router.flushPendingMessagesOnNetworkRestore() == 0)
        #expect(await router.pendingMessageCount == 1)
        #expect(await parts.core.requests.isEmpty, "a flush must not invent a public request")
        // Asking twice while offline changes nothing either.
        #expect(await router.flushPendingMessagesOnNetworkRestore() == 0)
        #expect(await router.pendingMessageCount == 1)
    }

    @Test("flush keeps a message addressed to an unupgraded connId queued, not lost")
    func flushKeepsPendingConnectionEntries() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd05")
        _ = try await store.bind(tempConnId: 805, meshPublicKeyHex: hex, nickname: nil)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        // Offline and the peer is out of range, with no contact behind it: queued, not refused — the
        // mesh key exists, so a flush could one day carry it.
        let queued = await router.send(
            PopopxOutboundMessage(messageId: "id-pending", target: .tempConnId(805), text: "not a contact yet")
        )
        // The blocker at send time is the radio, not the missing contact: `.awaitingContactUpgrade` is
        // reserved for a peer with no binding at all, and this one has a mesh key. The label only
        // changes below, once the network is back and the absent contact is the only thing left.
        #expect(queued.outcome == .queuedOffline(.peerUnreachable))

        await parts.network.setConnected(true)
        // Online, but a pending connection has no SMP queue to write to: it stays, with its id.
        #expect(await router.flushPendingMessagesOnNetworkRestore() == 0)
        let entry = try #require(await router.unacknowledgedMeshMessages["id-pending"])
        #expect(entry.reason == .awaitingContactUpgrade)
        #expect(entry.target == .tempConnId(805))
        #expect(entry.text == "not a contact yet")
        #expect(await parts.core.requests.isEmpty)
    }

    @Test("Network-restore flush: start()'s own subscription flushes on the restore edge, unasked")
    func restoreEdgeFlushesAutomatically() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd06")
        try await bindAsContact(store, hex: hex, tempConnId: 806, contactId: 114)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [], ackInTime: true)
        defer { parts.openLatches() }
        await router.start()

        try await withTeardown {
            _ = await router.send(PopopxOutboundMessage(messageId: "id-edge", target: .contactId(114), text: "the network is back"))
            #expect(await router.pendingMessageCount == 1)

            await parts.network.setConnected(true)
            try await settled { await router.pendingMessageCount == 0 }
            #expect(await parts.core.sentMessageIds == ["id-edge"], "NWPathMonitor's restore edge flushes on its own")
        } teardown: {
            await router.stop()
        }
    }

    @Test("a restore edge while the chat DB is closed is deferred, not sent — then flushed once it reopens")
    func restoreEdgeWhileStoreClosedDefersThenResumes() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd16")
        try await bindAsContact(store, hex: hex, tempConnId: 816, contactId: 1161)
        let storeOpen = TestGate(open: false)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            ackInTime: true,
            canFlushOutboundQueue: { storeOpen.isOpen }
        )
        defer { parts.openLatches() }
        await router.start()

        try await withTeardown {
            _ = await router.send(PopopxOutboundMessage(messageId: "id-defer", target: .contactId(1161), text: "queued while offline"))
            #expect(await router.pendingMessageCount == 1)

            // The network comes back while the app is suspended and the chat DB is closed:
            // NWPathMonitor sees the restore edge, the router must not call the core at all.
            await parts.network.setConnected(true)
            try await settled { await router.needsResumeFlush }
            #expect(await router.needsResumeFlush)
            #expect(await parts.core.requests.isEmpty, "no SMP send while the chat DB is closed")
            #expect(await parts.core.flushRequests.isEmpty)
            #expect(await router.pendingMessageCount == 1, "the message stays queued, nothing is lost")
            #expect(await router.currentStatus() == .queued(messageCount: 1), "no online status while the flush is deferred")

            // Still closed: a resume call is a no-op and keeps the pending intent.
            #expect(await router.resumeQueueFlushIfNeeded() == 0)
            #expect(await router.needsResumeFlush)
            #expect(await parts.core.requests.isEmpty)

            // The app comes back to the foreground and the store reopens: the deferred flush runs.
            storeOpen.setOpen(true)
            #expect(await router.resumeQueueFlushIfNeeded() == 1)
            #expect(await router.pendingMessageCount == 0)
            #expect(await router.needsResumeFlush == false)
            #expect(await parts.core.sentMessageIds == ["id-defer"])
            #expect(await parts.core.flushRequests.map(\.messageId) == ["id-defer"], "a restore flush goes through the flush door")
            #expect(await router.currentStatus() == .smpOnline)

            // A message typed in the foreground afterwards is an ordinary send, not a flush.
            let routed = await router.send(PopopxOutboundMessage(messageId: "id-typed", target: .contactId(1161), text: "typed while active"))
            #expect(routed.outcome == .smpAcknowledged(contactId: 1161))
            #expect(await parts.core.flushRequests.map(\.messageId) == ["id-defer"], "only the restore flush uses the flush door")
        } teardown: {
            await router.stop()
        }
    }

    @Test("flushPendingMessagesOnNetworkRestore while the chat DB is closed defers instead of sending")
    func directFlushWhileStoreClosedDefers() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd17")
        try await bindAsContact(store, hex: hex, tempConnId: 817, contactId: 1171)
        let storeOpen = TestGate(open: false)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            ackInTime: true,
            canFlushOutboundQueue: { storeOpen.isOpen }
        )
        defer { parts.openLatches() }
        await router.start()

        try await withTeardown {
            _ = await router.send(PopopxOutboundMessage(messageId: "id-closed", target: .contactId(1171), text: "deferred"))
            #expect(await router.pendingMessageCount == 1)

            // A caller asking to flush while the store is closed gets 0 and leaves a breadcrumb.
            #expect(await router.flushPendingMessagesOnNetworkRestore() == 0)
            #expect(await router.needsResumeFlush)
            #expect(await parts.core.requests.isEmpty)
            #expect(await router.pendingMessageCount == 1)

            // Reopening the store while offline does not send anything either.
            storeOpen.setOpen(true)
            #expect(await router.resumeQueueFlushIfNeeded() == 0)
            #expect(await router.needsResumeFlush)
            #expect(await parts.core.requests.isEmpty)

            // The path comes up: the restore edge now flushes through the flush door.
            await parts.network.setConnected(true)
            try await settled { await router.pendingMessageCount == 0 }
            #expect(await router.pendingMessageCount == 0)
            #expect(await parts.core.flushRequests.map(\.messageId) == ["id-closed"])
            #expect(await router.needsResumeFlush == false)
        } teardown: {
            await router.stop()
        }
    }

    @Test("a resumed flush that fails keeps the message queued for the next resume")
    func resumedFlushFailureRequeuesSilently() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd18")
        try await bindAsContact(store, hex: hex, tempConnId: 818, contactId: 1181)
        let storeOpen = TestGate(open: false)
        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            ackInTime: true,
            canFlushOutboundQueue: { storeOpen.isOpen }
        )
        defer { parts.openLatches() }
        await router.start()

        try await withTeardown {
            _ = await router.send(PopopxOutboundMessage(messageId: "id-retry", target: .contactId(1181), text: "first try fails"))
            await parts.network.setConnected(true)
            try await settled { await router.needsResumeFlush }
            #expect(await parts.core.requests.isEmpty)

            // Store reopens, but the transport is momentarily broken: the flush fails and requeues.
            await parts.core.setRefuses(true)
            storeOpen.setOpen(true)
            #expect(await router.resumeQueueFlushIfNeeded() == 0)
            try await settled { await router.unacknowledgedMeshMessages["id-retry"]?.reason == .smpUnacknowledged }
            let entry = try #require(await router.unacknowledgedMeshMessages["id-retry"])
            #expect(entry.reason == .smpUnacknowledged)
            #expect(entry.text == "first try fails")
            #expect(await parts.core.flushRequests.map(\.messageId) == ["id-retry"])

            // The next resume (queue non-empty, path connected, store open) replays it successfully.
            await parts.core.setRefuses(false)
            #expect(await router.resumeQueueFlushIfNeeded() == 1)
            #expect(await router.pendingMessageCount == 0)
            #expect(await parts.core.flushRequests.map(\.messageId) == ["id-retry", "id-retry"])
            #expect(await router.currentStatus() == .smpOnline)
        } teardown: {
            await router.stop()
        }
    }

    @Test("a failing flush puts the message back with its original queuedAt and text")
    func failedFlushRequeuesWithoutLosingAnything() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd07")
        try await bindAsContact(store, hex: hex, tempConnId: 807, contactId: 115)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        _ = await router.send(PopopxOutboundMessage(messageId: "id-back", target: .contactId(115), text: "try again"))
        let before = try #require(await router.unacknowledgedMeshMessages["id-back"])

        // Now online, but the chat core throws: the entry must come back exactly as it was.
        await parts.network.setConnected(true)
        await parts.core.setRefuses(true)
        #expect(await router.flushPendingMessagesOnNetworkRestore() == 0)
        let after = try #require(await router.unacknowledgedMeshMessages["id-back"])
        #expect(after.messageId == before.messageId)
        #expect(after.text == before.text)
        #expect(after.queuedAt == before.queuedAt, "a failed restore must not restart the clock")
        #expect(after.reason == .smpUnacknowledged)
        #expect(await parts.core.sentMessageIds == ["id-back"])
    }

    @Test("the offline queue survives a relaunch through its own file")
    func queuePersistsAcrossRouters() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd08")
        try await bindAsContact(store, hex: hex, tempConnId: 808, contactId: 116)
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-router-\(UUID().uuidString)", isDirectory: true)
        let queueURL = directory.appendingPathComponent(PopopxMeshPaths.unacknowledgedQueueName)
        defer { try? FileManager.default.removeItem(at: directory) }

        let (first, firstParts) = await makeRouterParts(store: store, online: false, reachable: [], queueURL: queueURL)
        _ = await first.send(PopopxOutboundMessage(messageId: "id-disk", target: .contactId(116), text: "written to disk"))
        #expect(FileManager.default.fileExists(atPath: queueURL.path))
        firstParts.openLatches()

        // A brand-new router, nothing in memory, reads back what the last run left.
        let (second, secondParts) = await makeRouterParts(
            store: store,
            online: true,
            ackInTime: true,
            queueURL: queueURL
        )
        defer { secondParts.openLatches() }
        await second.start()
        #expect(await second.pendingMessageCount == 1)
        #expect(await second.flushPendingMessagesOnNetworkRestore() == 1)
        #expect(await secondParts.core.sentMessageIds == ["id-disk"])
        #expect(await second.unacknowledgedMeshMessages.isEmpty)
        await second.stop()
    }

    // MARK: - Ruling 1: one message, two ids

    /// What the merged timeline can only learn from here: a flushed message also has a row id in the
    /// host's own database. Losing that pair is what makes the same text show twice after a restore.
    @Test("a flush whose ack names the stored row records the pairing")
    func flushRecordsAppChatItemID() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("df01")
        try await bindAsContact(store, hex: hex, tempConnId: 880, contactId: 180)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [], ackInTime: true)
        defer { parts.openLatches() }
        await parts.core.setAppChatItemIDs(["id-pair": 90_001])

        _ = await router.send(PopopxOutboundMessage(messageId: "id-pair", target: .contactId(180), text: "re-delivered"))
        #expect(await router.pendingMessageCount == 1)
        await parts.network.setConnected(true)
        // `ackInTime` parks the router's SMP deadline so the fake's ACK is the only answer, which is
        // how the other flush-count tests here (`flushReplaysBacklogInOrder`, the written-to-disk one) stay
        // deterministic. On the default 0-delay clock the deadline passes first: the flush reports 0 and
        // re-queues, the late ACK then delivers the message and records the pair, and the assertion
        // below measures the scheduler instead of the rule. That is what the two failures of this test
        // in a full-suite run were; the product behaviour was right both times.
        #expect(await router.flushPendingMessagesOnNetworkRestore() == 1)
        #expect(await parts.core.sentMessageIds == ["id-pair"], "a re-delivery may be handed over only once")
        #expect(await router.recordedFlushedAppChatItemIDs() == ["id-pair": 90_001])
    }

    @Test("an ack for someone else's id names no row")
    func foreignAckRecordsNoPairing() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("df02")
        try await bindAsContact(store, hex: hex, tempConnId: 881, contactId: 181)
        let (router, parts) = await makeRouterParts(store: store, online: true, reachable: [], wrongIdInAck: true)
        defer { parts.openLatches() }
        // The row id is filed under the id the fake will actually answer with, so the only thing that
        // can keep it out of the pairing is the router refusing an ack that named a different message.
        await parts.core.setAppChatItemIDs([FakeSMPCore.foreignMessageId: 90_002])

        _ = await router.send(PopopxOutboundMessage(messageId: "id-foreign", target: .contactId(181), text: "the wrong name"))
        #expect(await router.recordedFlushedAppChatItemIDs().isEmpty)
    }

    @Test("the pairing outlives the queue it came from")
    func pairingSurvivesRelaunchWithEmptyQueue() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("df03")
        try await bindAsContact(store, hex: hex, tempConnId: 882, contactId: 182)
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-pairs-\(UUID().uuidString)", isDirectory: true)
        let queueURL = directory.appendingPathComponent(PopopxMeshPaths.unacknowledgedQueueName)
        defer { try? FileManager.default.removeItem(at: directory) }

        // `ackInTime` for the same reason as `flushRecordsAppChatItemID`: the flush's reported count is
        // only deterministic when the ACK, not the parked deadline, is the answer.
        let (first, firstParts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [],
            ackInTime: true,
            queueURL: queueURL
        )
        defer { firstParts.openLatches() }
        await firstParts.core.setAppChatItemIDs(["id-keep": 90_003])
        _ = await first.send(PopopxOutboundMessage(messageId: "id-keep", target: .contactId(182), text: "disk pair"))
        await firstParts.network.setConnected(true)
        #expect(await first.flushPendingMessagesOnNetworkRestore() == 1)
        #expect(await first.pendingMessageCount == 0)

        // A second router, empty backlog: the file it reads holds no messages, only the pairing. The
        // queue and its pairs are read by `start()`, so a router that never started knows nothing.
        let (second, secondParts) = await makeRouterParts(store: store, online: true, reachable: [], queueURL: queueURL)
        defer { secondParts.openLatches() }
        await second.start()
        try await withTeardown {
            #expect(await second.pendingMessageCount == 0)
            #expect(await second.recordedFlushedAppChatItemIDs() == ["id-keep": 90_003])
        } teardown: {
            await second.stop()
        }
    }

    @Test("the pairing list is capped and drops the oldest flush")
    func pairingListIsCappedOldestFirst() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("df04")
        try await bindAsContact(store, hex: hex, tempConnId: 883, contactId: 183)
        let cap = PopopxMessageRouter.maxTrackedFlushedAppItems
        let (router, parts) = await makeRouterParts(store: store, online: true, reachable: [], ackInTime: true)
        defer { parts.openLatches() }
        await parts.core.setAppChatItemIDs(
            Dictionary(uniqueKeysWithValues: (0...cap).map { ("cap-\($0)", Int64(1_000 + $0)) })
        )

        for index in 0...cap {
            _ = await router.send(PopopxOutboundMessage(messageId: "cap-\(index)", target: .contactId(183), text: "message \(index)"))
        }
        try await settled { await router.recordedFlushedAppChatItemIDs().count == cap }
        let kept = await router.recordedFlushedAppChatItemIDs()
        #expect(kept["cap-0"] == nil, "the oldest flush is the one dropped")
        #expect(kept["cap-\(cap)"] == Int64(1_000 + cap), "the newest is kept")
        #expect(kept.count == cap)
    }

    @Test("the queue is capped, and the entries a restore cannot reach are the oldest")
    func queueIsCapped() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("dd09")
        try await bindAsContact(store, hex: hex, tempConnId: 809, contactId: 117)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        let overflow = PopopxMessageRouter.maxUnacknowledgedMessages + 8
        for index in 0..<overflow {
            _ = await router.send(
                PopopxOutboundMessage(messageId: String(format: "q-%04d", index), target: .contactId(117), text: "backlog")
            )
        }
        #expect(await router.pendingMessageCount == PopopxMessageRouter.maxUnacknowledgedMessages)
        let pending = await router.pendingMessages()
        #expect(pending.first?.messageId == "q-0008", "the 8 oldest were dropped")
        #expect(pending.last?.messageId == String(format: "q-%04d", overflow - 1))
    }

    // MARK: The unbound-stranger prompt

    @Test("Unbound stranger: no card and no radio yields the prompt's sentence, and nothing was sent")
    func unboundStrangerRefusesWithItsSentence() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let stranger = meshTestHex("ee01")
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-stranger", target: .meshPublicKeyHex(stranger), text: "who are you?")
        )
        #expect(routed.outcome == .refusedUnboundStranger(peerMeshPublicKeyHex: nil))
        #expect(routed.bluetooth == .notBound)
        #expect(await parts.core.requests.isEmpty)
        #expect(await parts.outbound.sent.isEmpty)
        #expect(await router.pendingMessageCount == 0, "a stranger's message cannot be promised a flush")
        #expect(await router.trackedAttemptCount == 0, "a refusal is not an attempt in flight")

        let status = await router.currentStatus()
        #expect(status == .unboundStranger)
        #expect(
            status.displayText == PopopxMessageRouter.unboundStrangerStatusText,
            "the banner copy is the prompt's sentence, verbatim"
        )
        #expect(status.displayText == PopopxMessageRouter.unboundStrangerStatusText)
        #expect(await router.unboundStrangerStatus() == PopopxMessageRouter.unboundStrangerStatusText)
    }

    @Test("the stranger banner lifts when module 6 says the card arrived")
    func strangerBannerLiftsAfterUpgrade() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let stranger = meshTestHex("ee06")
        let (router, parts) = await makeRouterParts(store: store, online: true, ackInTime: true)
        defer { parts.openLatches() }

        _ = await router.send(
            PopopxOutboundMessage(messageId: "id-stranger-off", target: .meshPublicKeyHex(stranger), text: "who are you?")
        )
        #expect(await router.currentStatus() == .unboundStranger)

        await router.refreshStatus(afterUpgradeContact: 199)
        #expect(await router.currentStatus() == .smpOnline)
        #expect(await router.unboundStrangerStatus() == nil)
    }

    @Test("the status surface replays its first value, then every change, and posts notifications")
    func statusStreamAndNotification() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("ee02")
        try await bindAsContact(store, hex: hex, tempConnId: 901, contactId: 120)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        let collector = NotificationCollector()
        collector.observe(PopopxMessageRouter.statusNotification, object: router)
        defer { collector.stop() }

        let seen = StatusCollector()
        let stream = await router.statusChanges()
        let reader = Task {
            for await status in stream {
                seen.append(status)
                if seen.count >= 3 { break }
            }
        }
        try await settled { seen.count >= 1 }
        #expect(seen.all.first == .pathUnknown, "the current value comes before anything has been sent")

        _ = await router.send(PopopxOutboundMessage(messageId: "id-status", target: .contactId(120), text: "backlog"))
        try await settled { seen.count >= 2 }
        #expect(seen.all.contains(.queued(messageCount: 1)))

        _ = await router.send(PopopxOutboundMessage(messageId: "id-status-2", target: .contactId(120), text: "more backlog"))
        try await settled { collector.count >= 2 }
        let firstPayload = collector.payload(0)
        #expect(firstPayload[PopopxMessageRouter.statusCodeKey] as? String == "queued")
        #expect(
            firstPayload[PopopxMessageRouter.statusTextKey] as? String == PopopxRoutingStatus.queued(messageCount: 1).displayText
        )
        reader.cancel()
        await router.stop()
        // `stop()` finishes every stream: a leaked `for await` cannot outlive the router.
        try await settled { await router.statusSubscriptionCount == 0 }
    }

    @Test("a healthy SMP send publishes no banner text at all")
    func onlineStatusHasNoBanner() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("ee03")
        try await bindAsContact(store, hex: hex, tempConnId: 902, contactId: 121)
        let (router, parts) = await makeRouterParts(store: store, online: true, reachable: [hex], ackInTime: true)
        defer { parts.openLatches() }

        _ = await router.send(PopopxOutboundMessage(messageId: "id-quiet", target: .contactId(121), text: "all clear"))
        let status = await router.currentStatus()
        #expect(status == .smpOnline)
        #expect(status.displayText == nil)
        #expect(await router.unboundStrangerStatus() == nil)
    }

    // MARK: Idempotent dedup on the globally unique messageId

    @Test("shouldDeliver answers once per id, from the one deduplicator the system has")
    func shouldDeliverIsIdempotent() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let dedup = PopopxMeshDeduplicator()
        let shared = PopopxSharedMessageDeduplicator.inMemory()
        let (first, firstParts) = await makeRouterParts(
            store: store, deduplicator: dedup, sharedDeduplicator: shared
        )
        let (second, secondParts) = await makeRouterParts(
            store: store, deduplicator: dedup, sharedDeduplicator: shared
        )
        defer { firstParts.openLatches(); secondParts.openLatches() }

        #expect(await first.shouldDeliver(messageId: "shared-id"))
        #expect(await first.shouldDeliver(messageId: "shared-id") == false)
        // A different router, the same answer: the memory belongs to the deduplicator, not to a router.
        #expect(await second.shouldDeliver(messageId: "shared-id") == false)
        #expect(await second.shouldDeliver(messageId: "brand-new"))
        #expect(await dedup.noteMessage(id: "shared-id") == false)
    }

    @Test("recordIncoming stores an offline message once per id, however it arrived")
    func recordIncomingDeduplicatesByID() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (router, parts) = await makeRouterParts(store: store, online: true)
        defer { parts.openLatches() }

        let record = PopopxMeshOfflineRecord(
            messageId: "in-1",
            target: .tempConnId(903),
            peerMeshPublicKeyHex: meshTestHex("ee04"),
            text: "received while offline"
        )
        #expect(await router.recordIncoming(record))
        #expect(await router.recordIncoming(record) == false, "the same message must not be stored twice")
        let records = await router.offlineRecords(for: .tempConnId(903))
        #expect(records.count == 1)
        #expect(records.first?.text == "received while offline")
        #expect(records.first?.receivedAt == record.receivedAt)
    }

    @Test("an SMP copy and a mesh copy carry one id, so the peer sees one message")
    func oneIdAcrossChannels() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("ee05")
        try await bindAsContact(store, hex: hex, tempConnId: 904, contactId: 122)
        let dedup = PopopxMeshDeduplicator()
        let (router, parts) = await makeRouterParts(
            store: store,
            online: true,
            reachable: [hex],
            heldACK: true,
            deduplicator: dedup
        )
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-both", target: .contactId(122), text: "concurrent send")
        )
        #expect(routed.outcome == .smpUnacknowledgedMeshParallel(contactId: 122, peerMeshPublicKeyHex: hex))
        let meshIDs = await parts.outbound.sentMessageIds
        let smpIDs = await parts.core.sentMessageIds
        #expect(meshIDs == smpIDs, "both channels must use exactly the same ids")
        // The peer's side of the promise: whichever copy lands first is shown, the other is dropped.
        #expect(await dedup.noteMessage(id: "id-both"))
        #expect(await dedup.noteMessage(id: "id-both") == false)
    }

    @Test("the envelope handed to the mesh quotes the router's id, not a freshly minted one")
    func envelopeIDIsTheRoutersID() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("ee07")
        try await bindAsContact(store, hex: hex, tempConnId: 908, contactId: 123)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex])
        defer { parts.openLatches() }

        let routed = await router.send(
            PopopxOutboundMessage(messageId: "id-envelope", target: .contactId(123), text: "envelope")
        )
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))
        let sent = await parts.outbound.sent
        #expect(sent.count == 1)
        #expect(sent.first?.id == "id-envelope")
        #expect(sent.first?.body == "envelope")
    }

    // MARK: Module 6's migration entry point

    @Test("migrateQueuedMessages re-files the backlog and the records, and only the address moves")
    func migrationMovesQueueAndRecords() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("ff01")
        _ = try await store.bind(tempConnId: 905, meshPublicKeyHex: hex, nickname: nil)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [])
        defer { parts.openLatches() }

        _ = await router.send(PopopxOutboundMessage(messageId: "mig-1", target: .tempConnId(905), text: "queued"))
        _ = await router.send(PopopxOutboundMessage(messageId: "mig-2", target: .tempConnId(905), text: "queued as well"))
        _ = await router.recordIncoming(
            PopopxMeshOfflineRecord(
                messageId: "in-mig",
                target: .tempConnId(905),
                peerMeshPublicKeyHex: hex,
                text: "from the peer"
            )
        )

        let report = await router.migrateQueuedMessages(fromTempConnId: 905, toContactId: 200)
        #expect(report.movedQueuedMessages == 2)
        #expect(report.movedOfflineRecords == 1)
        let pending = await router.pendingMessages()
        #expect(pending.map(\.messageId) == ["mig-1", "mig-2"], "the ids do not move, only the address")
        #expect(pending.allSatisfy { $0.target == .contactId(200) })
        #expect(pending.allSatisfy { $0.reason == .noNetwork })
        #expect(await router.offlineRecords(for: .contactId(200)).count == 1)
        #expect(await router.offlineRecords(for: .tempConnId(905)).isEmpty)
        // Nothing left under the temp id, so a second migration is a no-op.
        #expect(await router.migrateQueuedMessages(fromTempConnId: 905, toContactId: 200).isEmpty)
    }

    // MARK: Lifecycle

    @Test("start() observes the path; stop() leaves no timer, no subscription and no hung send")
    func lifecycleRetractsEverything() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("ff02")
        try await bindAsContact(store, hex: hex, tempConnId: 906, contactId: 130)
        let (router, parts) = await makeRouterParts(store: store, online: true, reachable: [hex], ackInTime: true)
        defer { parts.openLatches() }

        await router.start()
        #expect(await router.isObservingNetwork)
        #expect(await parts.network.startCalls >= 1, "the router boots its own connectivity source")
        #expect(await parts.network.subscriptionCount == 1)

        let inflight = Task { await router.sendText("still sending", toContactId: 130) }
        try await settled { await router.outstandingTimerCount == 1 }
        await router.stop()
        #expect(await router.outstandingTimerCount == 0, "no timer may be woken once the fuse is off")
        #expect(await router.isObservingNetwork == false)
        // `send` was parked in the ACK window; stop() must resume it rather than orphan it.
        let routed = await inflight.value
        #expect(routed.messageId.count == 36)

        // An id-less second stop is harmless.
        await router.stop()
    }

    @Test("stop() on a router that was never started is harmless and idempotent")
    func stopWithoutStartIsSafe() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (router, parts) = await makeRouterParts(store: store, online: true)
        defer { parts.openLatches() }

        await router.stop()
        await router.stop()
        #expect(await router.isObservingNetwork == false)
        #expect(await router.outstandingTimerCount == 0)
        #expect(await parts.judge.hasHandler == false)
        #expect(await parts.judge.hasConfirmationHandler == false)
        #expect(await router.pendingMessageCount == 0)
    }

    @Test("a router whose stream ended re-subscribes on the next start instead of holding a dead handle")
    func restartAfterStreamFinished() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let (router, parts) = await makeRouterParts(store: store, online: false)
        defer { parts.openLatches() }

        await router.start()
        #expect(await router.isObservingNetwork)
        // The global fuse stopped the monitor, which finished every stream it had handed out.
        await parts.network.finishAllSubscriptions()
        try await settled { await router.isObservingNetwork == false }

        await router.start()
        #expect(await router.isObservingNetwork)
        #expect(await parts.network.subscriptionCount == 1, "the stale stream was replaced, not stacked")
        await router.stop()
    }

    @Test("sendText mints one lower-case UUID id and uses it everywhere")
    func sendTextMintsOneID() async throws {
        let sandbox = try MeshTestSandbox()
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let hex = meshTestHex("ff03")
        try await bindAsContact(store, hex: hex, tempConnId: 907, contactId: 140)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex])
        defer { parts.openLatches() }

        let routed = await router.sendText("the convenience method", toContactId: 140)
        #expect(routed.target == .contactId(140))
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))
        let minted = routed.messageId
        #expect(minted.count == 36, "a lower-case UUID, the spelling the engine uses")
        #expect(minted == minted.lowercased())
        #expect(await parts.outbound.sentMessageIds == [minted])
        // And it is a per-call mint, not a per-router one.
        #expect(PopopxOutboundMessage.newMessageId() != PopopxOutboundMessage.newMessageId())
    }
}
