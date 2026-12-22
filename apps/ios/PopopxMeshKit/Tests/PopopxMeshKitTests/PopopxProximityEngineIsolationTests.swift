//
//  PopopxProximityEngineIsolationTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  MCSession delivers its delegate callbacks on `com.apple.MCSession.callbackQueue`, not on the
//  main queue. A @MainActor engine that takes those callbacks directly traps in
//  `_checkExpectedExecutor` on that queue (EXC_BREAKPOINT, measured on iOS 27.3, 2026-12-22).
//  These cases call the delegate the way MC does — off the main actor — and prove the engine
//  still lands its state update on the main actor instead of crashing.
//

#if os(iOS)

import Foundation
import MultipeerConnectivity
import PopopxMeshKit
import Testing

private final class IsolationFakeSecrets: PopopxMeshSecretStoring, @unchecked Sendable {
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

private actor IsolationFakeCore: PopopxOfflineChatCore {
    func createOfflineInvite(incognito: Bool) async throws -> PopopxOfflineInvite {
        PopopxOfflineInvite(inviteLink: "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2FAAAA%40relay.example", tempConnId: 900)
    }

    func acceptOfflineInvite(_ inviteLink: String, incognito: Bool) async throws -> PopopxOfflineAcceptance {
        PopopxOfflineAcceptance(tempConnId: 901, kind: .confirmation)
    }

    func discardPendingConnection(tempConnId: Int64) async {}
}

/// `UserDefaults` is not Sendable, so it is created and handed to the store actor inside the same
/// nonisolated region (same shape as `MeshSandbox.makeStore` in the offline-bridge tests).
private func makeIsolationStore() -> IdentityMappingStore {
    let suiteName = "chat.popopx.mesh.tests.proximity.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: suiteName) ?? .standard
    return IdentityMappingStore(defaults: defaults, secrets: IsolationFakeSecrets())
}

@available(iOS 17.0, *)
@MainActor
private func makeProximityEngine() -> PopopxProximityEngine {
    let bridge = PopopxOfflineBridge(core: IsolationFakeCore(), store: makeIsolationStore())
    return PopopxProximityEngine(
        bridge: bridge,
        radio: .noMeshRadio,
        localMeshPublicKeyHex: { String(repeating: "a", count: 64) }
    )
}

@available(iOS 17.0, *)
@MainActor
private func pollUntil(
    timeout: Duration = .seconds(2),
    _ condition: @MainActor @Sendable () -> Bool
) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while ContinuousClock.now < deadline {
        if condition() { return true }
        try? await Task.sleep(for: .milliseconds(20))
    }
    return condition()
}

/// The callouts below run inside `Task.detached` so the delegate is invoked off the main actor,
/// the way `com.apple.MCSession.callbackQueue` invokes it. Calling the delegate synchronously on
/// the main actor would pass even with the old @MainActor witness — the trap only fires off-main.
@Suite("PopopxProximityEngine isolation")
struct PopopxProximityEngineIsolationTests {
    @Test("MC session state callback from a background queue lands on the main actor")
    func sessionStateCallbackHopsToMainActor() async {
        let engine = await makeProximityEngine()
        let peerName = "bg-peer-\(UUID().uuidString.prefix(8))"

        await Task.detached {
            let peer = MCPeerID(displayName: peerName)
            let session = MCSession(peer: peer, securityIdentity: nil, encryptionPreference: .required)
            let delegate: any MCSessionDelegate = engine
            delegate.session(session, peer: peer, didChange: .connecting)
        }.value

        let delivered = await pollUntil { engine.peerDisplayName == peerName }
        #expect(delivered, "peerDisplayName must be set from the hopped main-actor task")
        let phase = await MainActor.run { engine.phase }
        #expect(phase == .idle, "connecting alone must not move the phase")
    }

    @Test("MC session data callback from a background queue reaches the frame parser")
    func sessionDataCallbackHopsToMainActor() async {
        let engine = await makeProximityEngine()
        let oversizedCount = PopopxProximityFrame.maxWireBytes + 1

        await Task.detached {
            let peer = MCPeerID(displayName: "bg-data-peer")
            let session = MCSession(peer: peer, securityIdentity: nil, encryptionPreference: .required)
            let delegate: any MCSessionDelegate = engine
            delegate.session(session, didReceive: Data(repeating: 0x41, count: oversizedCount), fromPeer: peer)
        }.value

        let failed = await pollUntil { engine.phase == .failed }
        #expect(failed, "an oversized frame must land as a failure on the main actor")
        let failure = await MainActor.run { engine.failure }
        #expect(failure == .unrecognizedFrame(byteCount: oversizedCount))
    }
}

#endif
