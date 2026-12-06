//
//  CoordinationTests.swift
//  POPOPX (iOS)
//
//  Unit coverage for the shared coordination vocabulary: the retry rhythm value type, the
//  task registry the long-lived loops register with, and the status adapters that translate
//  the node wire, the mesh router and the device-sync flag into one set of cases.
//

import XCTest
import PopopxMeshKit
@testable import POPOPX

final class PopopxBackoffTests: XCTestCase {
    private func seconds(_ duration: Duration) -> Double {
        let c = duration.components
        return Double(c.seconds) + Double(c.attoseconds) / 1e18
    }

    func testFirstAttemptIsImmediate() {
        XCTAssertEqual(seconds(PopopxBackoff.creationFailover.delay(beforeAttempt: 1, random: 0.5)), 0, accuracy: 1e-9)
    }

    func testCreationFailoverGrowsAndClamps() {
        let backoff = PopopxBackoff.creationFailover
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0.5)), 0.5, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 3, random: 0.5)), 1.0, accuracy: 0.001)
        // 500 ms × 2³ = 4 s would exceed the 2 s ceiling.
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 4, random: 0.5)), 2.0, accuracy: 0.001)
    }

    func testJitterStaysWithinBounds() {
        let backoff = PopopxBackoff.nodeWireRetry
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0)), 0.2, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 1)), 0.3, accuracy: 0.001)
        // Out-of-range random sources are clamped, never amplified.
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: -4)), 0.2, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 9)), 0.3, accuracy: 0.001)
    }

    func testDeviceSyncHandshakeMatchesThePreviousFlatRhythm() {
        let backoff = PopopxBackoff.deviceSyncHandshake
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 1, random: 0.5)), 0, accuracy: 1e-9)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0.5)), 0.12, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 3, random: 0.5)), 0.12, accuracy: 0.001)
    }

    func testImmediateNeverWaits() {
        for attempt in 1...5 {
            XCTAssertEqual(seconds(PopopxBackoff.immediate.delay(beforeAttempt: attempt, random: 0.5)), 0, accuracy: 1e-9)
        }
    }
}

final class PopopxTaskRegistryTests: XCTestCase {
    private final class Flag: @unchecked Sendable {
        private let lock = NSLock()
        private var v = false

        func set() {
            lock.lock()
            v = true
            lock.unlock()
        }

        var value: Bool {
            lock.lock()
            defer { lock.unlock() }
            return v
        }
    }

    func testRegisteringTheSameIdCancelsTheOldTask() async {
        let registry = PopopxTaskRegistry.shared
        let id = "test.replace.\(UUID().uuidString)"
        let first = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register(id, domain: .ai, task: first)
        XCTAssertFalse(first.isCancelled)

        let second = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register(id, domain: .ai, task: second)
        XCTAssertTrue(first.isCancelled)
        XCTAssertFalse(second.isCancelled)

        await registry.cancel(id)
        XCTAssertTrue(second.isCancelled)
    }

    func testCancelByDomainOnlyTouchesThatDomain() async {
        let registry = PopopxTaskRegistry.shared
        let a = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        let b = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register("test.domain.a", domain: .ai, task: a)
        await registry.register("test.domain.b", domain: .copilot, task: b)

        await registry.cancel(domain: .ai)
        XCTAssertTrue(a.isCancelled)
        XCTAssertFalse(b.isCancelled)

        await registry.cancel(domain: .copilot)
        XCTAssertTrue(b.isCancelled)
    }

    func testDrainWaitsForCancelledTasks() async {
        let registry = PopopxTaskRegistry.shared
        let flag = Flag()
        let task = Task {
            try? await Task.sleep(for: .seconds(60))
            flag.set()
        }
        await registry.register("test.drain.\(UUID().uuidString)", domain: .ai, task: task)

        await registry.drain()
        // drain returns only after the loop ran to completion, not merely asked to stop.
        XCTAssertTrue(flag.value)
    }

    func testLiveCountPrunesCancelledEntries() async {
        let registry = PopopxTaskRegistry.shared
        let before = await registry.liveCount(domain: .copilot)
        let id = "test.livecount.\(UUID().uuidString)"
        let task = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register(id, domain: .copilot, task: task)
        let counted = await registry.liveCount(domain: .copilot)
        XCTAssertEqual(counted, before + 1)

        task.cancel()
        let pruned = await registry.liveCount(domain: .copilot)
        XCTAssertEqual(pruned, before)
    }
}

final class PopopxCoordinationStatusTests: XCTestCase {
    func testNodeDeliveryVocabulary() {
        XCTAssertEqual(PopopxCoordinationStatus(nodeDelivery: .delivered), .delivered)
        XCTAssertEqual(PopopxCoordinationStatus(nodeDelivery: .queued), .queued)
        if case let .failed(reason) = PopopxCoordinationStatus(nodeDelivery: .notDelivered) {
            XCTAssertFalse(reason.isEmpty)
        } else {
            XCTFail("notDelivered must read as failed")
        }
    }

    func testMeshRoutingVocabulary() {
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .smpOnline), .idle)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .pathUnknown), .idle)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .meshOnly(peerMeshPublicKeyHex: nil)), .inFlight)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .dualChannel(peerMeshPublicKeyHex: "ab")), .inFlight)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .queued(messageCount: 2)), .queued)
        if case .failed = PopopxCoordinationStatus(meshRouting: .unboundStranger) {
        } else {
            XCTFail("an unbound stranger must read as failed")
        }
    }

    func testDeviceSyncVocabulary() {
        XCTAssertEqual(PopopxCoordinationStatus.deviceSync(running: true), .inFlight)
        XCTAssertEqual(PopopxCoordinationStatus.deviceSync(running: false), .idle)
    }
}
