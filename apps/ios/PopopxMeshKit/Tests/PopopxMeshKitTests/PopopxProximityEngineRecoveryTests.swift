//
//  PopopxProximityEngineRecoveryTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The discovery watchdog must leave the engine in a terminal state, not a zombie. Measured on
//  device 2026-12-22: a simulator whose 30 s window had expired kept advertising, accepted a late
//  phone's MC connection, but `linkReady` refused the connect (phase was `.failed`) so no
//  handshake went out and the phone waited for an invite that could never come. After the fix the
//  watchdog closes the MC objects together with the failed phase, and `start` from that state
//  opens a fresh window.
//

#if os(iOS)

import Foundation
import PopopxMeshKit
import Testing

private final class RecoveryFakeSecrets: PopopxMeshSecretStoring, @unchecked Sendable {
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

private actor RecoveryFakeCore: PopopxOfflineChatCore {
    func createOfflineInvite(incognito: Bool) async throws -> PopopxOfflineInvite {
        PopopxOfflineInvite(inviteLink: "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FAAAA%40relay.example", tempConnId: 910)
    }

    func acceptOfflineInvite(_ inviteLink: String, incognito: Bool) async throws -> PopopxOfflineAcceptance {
        PopopxOfflineAcceptance(tempConnId: 911, kind: .confirmation)
    }

    func discardPendingConnection(tempConnId: Int64) async {}
}

/// `UserDefaults` is not Sendable, so it is created and handed to the store actor inside the same
/// nonisolated region (same shape as `makeIsolationStore` in the isolation tests).
private func makeRecoveryStore() -> IdentityMappingStore {
    let suiteName = "chat.popopx.mesh.tests.proximity.recovery.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suiteName) ?? .standard
    return IdentityMappingStore(defaults: defaults, secrets: RecoveryFakeSecrets())
}

@available(iOS 17.0, *)
@MainActor
private func makeTimedEngine(discoveryTimeout: TimeInterval) -> PopopxProximityEngine {
    let bridge = PopopxOfflineBridge(core: RecoveryFakeCore(), store: makeRecoveryStore())
    return PopopxProximityEngine(
        bridge: bridge,
        radio: .noMeshRadio,
        localMeshPublicKeyHex: { String(repeating: "b", count: 64) },
        config: PopopxProximityConfig(discoveryTimeout: discoveryTimeout)
    )
}

@available(iOS 17.0, *)
@MainActor
private func pollUntil(
    timeout: Duration = .seconds(6),
    _ condition: @MainActor @Sendable () -> Bool
) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while ContinuousClock.now < deadline {
        if condition() { return true }
        try? await Task.sleep(for: .milliseconds(20))
    }
    return condition()
}

@Suite("PopopxProximityEngine discovery timeout")
struct PopopxProximityEngineRecoveryTests {
    @MainActor
    @Test("an expired discovery window fails as nobodyFound and a fresh start opens a new window")
    func discoveryTimeoutFailsAndRestartSearchesAgain() async {
        let engine = makeTimedEngine(discoveryTimeout: 0.4)
        await engine.start(nickname: "timeout-\(UUID().uuidString.prefix(8))")
        #expect(engine.phase == .searching)

        let failed = await pollUntil(timeout: .seconds(4)) { engine.phase == .failed }
        #expect(failed, "the discovery watchdog must land on .failed")
        #expect(engine.failure == .nobodyFound)
        #expect(engine.senderRole == nil)
        #expect(engine.peerDisplayName == nil)

        await engine.stop()
        #expect(engine.phase == .stopped)

        await engine.start(nickname: "retry-\(UUID().uuidString.prefix(8))")
        #expect(engine.phase == .searching)
        #expect(engine.failure == nil)
        await engine.stop()
        #expect(engine.phase == .stopped)
    }
}

#endif
