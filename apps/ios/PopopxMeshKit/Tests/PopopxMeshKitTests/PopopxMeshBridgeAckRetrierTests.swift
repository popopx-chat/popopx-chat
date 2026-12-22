//
//  PopopxMeshBridgeAckRetrierTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The relay's `PPXBRG1_ACK:` reverse carrier keeps its wire id across a short ack timeout: the
//  island's radio can reset right as the receipt is handed back, and the router never journaled
//  this `ack-…` id, so a single timeout used to drop the double-tick receipt. The retrier re-sends
//  the same frame a few times and at once when the peer appears again.
//

import Foundation
@testable import PopopxMeshKit
import Testing

private actor AckRetrierSendSpy {
    private(set) var sent: [(carrierText: String, island: String)] = []
    private var refuseRemaining = 0

    func setRefuseCount(_ count: Int) { refuseRemaining = count }

    func send(_ carrierText: String, _ island: String) -> Bool {
        if refuseRemaining > 0 {
            refuseRemaining -= 1
            return false
        }
        sent.append((carrierText, island))
        return true
    }

    var count: Int { sent.count }
}

private final class RetrierClock: @unchecked Sendable {
    private let lock = NSLock()
    private var current: Date

    init(_ date: Date = Date(timeIntervalSince1970: 1_800_000_000)) { current = date }

    var now: Date { lock.withLock { current } }

    func advance(_ seconds: TimeInterval) {
        lock.withLock { current = current.addingTimeInterval(seconds) }
    }
}

private func ackCarrierText(
    messageId: String,
    beaconId: String = "ack-beacon-0001"
) throws -> String {
    let carrier = try #require(PopopxMeshReverseCarrier(
        beaconId: beaconId,
        messageId: messageId,
        ciphertext: Data(repeating: 0x5a, count: 64)
    ))
    return try #require(carrier.encodedText())
}

private func waitFor(
    timeout: TimeInterval = 3,
    _ check: () async -> Bool
) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if await check() { return true }
        try? await Task.sleep(nanoseconds: 2_000_000)
    }
    return await check()
}

@Suite("PopopxMeshBridgeAckRetrier")
struct PopopxMeshBridgeAckRetrierTests {
    private let islandHex = String(repeating: "ab", count: 32)
    private let otherIslandHex = String(repeating: "cd", count: 32)

    @Test("track accepts a real carrier and rejects anything else")
    func trackValidatesCarrier() async throws {
        let spy = AckRetrierSendSpy()
        let retrier = PopopxMeshBridgeAckRetrier(send: { text, island in await spy.send(text, island) })
        let text = try ackCarrierText(messageId: "ack-54b6c0de")
        #expect(await retrier.track(carrierText: text, islandMeshPublicKeyHex: islandHex) == "ack-54b6c0de")
        #expect(await retrier.pendingCount() == 1)
        #expect(await retrier.track(carrierText: "PPXREV1:garbage", islandMeshPublicKeyHex: islandHex) == nil)
        #expect(await retrier.track(carrierText: text, islandMeshPublicKeyHex: "not-a-key") == nil)
        #expect(await retrier.pendingCount() == 1)
        let entry = try #require(await retrier.pendingEntry(for: "ack-54b6c0de"))
        #expect(entry.islandMeshPublicKeyHex == islandHex)
        #expect(entry.retries == 0)
        #expect(entry.generation == 0)
        await retrier.stop()
    }

    @Test("A failure on an untracked id is not handled here")
    func untrackedFailureIsNotClaimed() async throws {
        let spy = AckRetrierSendSpy()
        let retrier = PopopxMeshBridgeAckRetrier(send: { text, island in await spy.send(text, island) })
        #expect(await retrier.deliveryFailed(messageId: "ack-unknown") == false)
        #expect(await spy.count == 0)
        await retrier.stop()
    }

    @Test("An ack timeout re-sends the same carrier and gives up after maxRetries")
    func ackTimeoutRetriesThenGivesUp() async throws {
        let spy = AckRetrierSendSpy()
        let retrier = PopopxMeshBridgeAckRetrier(
            send: { text, island in await spy.send(text, island) },
            retryInterval: 0.03,
            maxRetries: 2
        )
        let text = try ackCarrierText(messageId: "ack-retry-0001")
        #expect(await retrier.track(carrierText: text, islandMeshPublicKeyHex: islandHex) == "ack-retry-0001")

        #expect(await retrier.deliveryFailed(messageId: "ack-retry-0001") == true)
        #expect(await waitFor { await spy.count == 1 })
        #expect(await retrier.pendingEntry(for: "ack-retry-0001")?.retries == 1)
        let first = try #require(await spy.sent.first)
        #expect(first.carrierText == text, "the retried frame keeps the wire id so remote dedup collapses it")
        #expect(first.island == islandHex)

        #expect(await retrier.deliveryFailed(messageId: "ack-retry-0001") == true)
        #expect(await waitFor { await spy.count == 2 })
        #expect(await retrier.pendingEntry(for: "ack-retry-0001")?.retries == 2)

        // Third timeout: the budget is spent and the entry is dropped, not rescheduled.
        #expect(await retrier.deliveryFailed(messageId: "ack-retry-0001") == true)
        #expect(await retrier.pendingCount() == 0)
        #expect(await retrier.pendingEntry(for: "ack-retry-0001") == nil)
        try await Task.sleep(nanoseconds: 120_000_000)
        #expect(await spy.count == 2)
        await retrier.stop()
    }

    @Test("A refused resend spends the retry budget and re-schedules")
    func refusedResendReschedules() async throws {
        let spy = AckRetrierSendSpy()
        await spy.setRefuseCount(1)
        let retrier = PopopxMeshBridgeAckRetrier(
            send: { text, island in await spy.send(text, island) },
            retryInterval: 0.02,
            maxRetries: 3
        )
        let text = try ackCarrierText(messageId: "ack-refused-0001")
        #expect(await retrier.track(carrierText: text, islandMeshPublicKeyHex: islandHex) == "ack-refused-0001")
        #expect(await retrier.deliveryFailed(messageId: "ack-refused-0001") == true)
        // First resend is refused, the scheduled retry's second attempt goes out.
        #expect(await waitFor { await spy.count == 1 })
        #expect(await retrier.pendingEntry(for: "ack-refused-0001")?.retries == 2)
        await retrier.stop()
    }

    @Test("An acknowledged receipt stops the retries")
    func acknowledgedStopsRetries() async throws {
        let spy = AckRetrierSendSpy()
        let retrier = PopopxMeshBridgeAckRetrier(
            send: { text, island in await spy.send(text, island) },
            retryInterval: 0.15,
            maxRetries: 3
        )
        let text = try ackCarrierText(messageId: "ack-acked-0001")
        #expect(await retrier.track(carrierText: text, islandMeshPublicKeyHex: islandHex) == "ack-acked-0001")
        #expect(await retrier.deliveryFailed(messageId: "ack-acked-0001") == true)
        await retrier.acknowledged(messageId: "ack-acked-0001")
        #expect(await retrier.pendingCount() == 0)
        #expect(await retrier.pendingEntry(for: "ack-acked-0001") == nil)
        try await Task.sleep(nanoseconds: 350_000_000)
        #expect(await spy.count == 0)
        await retrier.stop()
    }

    @Test("peerAppeared re-sends at once for that island, inside the cooldown rules")
    func peerAppearedResendsImmediately() async throws {
        let spy = AckRetrierSendSpy()
        let clock = RetrierClock()
        let retrier = PopopxMeshBridgeAckRetrier(
            send: { text, island in await spy.send(text, island) },
            retryInterval: 30,
            maxRetries: 3,
            peerResendCooldown: 1.0,
            now: { clock.now }
        )
        let text = try ackCarrierText(messageId: "ack-peer-0001")
        #expect(await retrier.track(carrierText: text, islandMeshPublicKeyHex: islandHex) == "ack-peer-0001")

        // A different island coming back must not re-send this island's carrier.
        clock.advance(2)
        await retrier.peerAppeared(meshPublicKeyHex: otherIslandHex)
        try await Task.sleep(nanoseconds: 30_000_000)
        #expect(await spy.count == 0)

        // The target island is back: the carrier goes out without waiting for the timer.
        await retrier.peerAppeared(meshPublicKeyHex: islandHex)
        #expect(await waitFor { await spy.count == 1 })
        let sent = try #require(await spy.sent.first)
        #expect(sent.carrierText == text)
        #expect(sent.island == islandHex)
        #expect(await retrier.pendingEntry(for: "ack-peer-0001")?.retries == 0, "a peer-appeared resend does not spend retry budget")

        // A second announce inside the cooldown is ignored.
        await retrier.peerAppeared(meshPublicKeyHex: islandHex)
        try await Task.sleep(nanoseconds: 40_000_000)
        #expect(await spy.count == 1)

        // Once the cooldown has passed it goes out again.
        clock.advance(2)
        await retrier.peerAppeared(meshPublicKeyHex: islandHex)
        #expect(await waitFor { await spy.count == 2 })
        await retrier.stop()
    }

    @Test("stop cancels every scheduled retry and forgets the pending frames")
    func stopClearsEverything() async throws {
        let spy = AckRetrierSendSpy()
        let retrier = PopopxMeshBridgeAckRetrier(
            send: { text, island in await spy.send(text, island) },
            retryInterval: 0.03,
            maxRetries: 3
        )
        let first = try ackCarrierText(messageId: "ack-stop-0001")
        let second = try ackCarrierText(messageId: "ack-stop-0002")
        #expect(await retrier.track(carrierText: first, islandMeshPublicKeyHex: islandHex) != nil)
        #expect(await retrier.track(carrierText: second, islandMeshPublicKeyHex: islandHex) != nil)
        #expect(await retrier.deliveryFailed(messageId: "ack-stop-0001") == true)
        await retrier.stop()
        #expect(await retrier.pendingCount() == 0)
        try await Task.sleep(nanoseconds: 150_000_000)
        #expect(await spy.count == 0)
        #expect(await retrier.deliveryFailed(messageId: "ack-stop-0001") == false)
    }
}
