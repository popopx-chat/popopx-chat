//
//  PopopxMeshBridgeAckRetrier.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Keeps a bridge-ack reverse carrier alive across a brief BLE ack timeout. The receipt that a
//  relay sends back to an offline island is a `PPXREV1:` carrier with its own wire id (`ack-…`);
//  when the island's radio is resetting, the BLE_ACK deadline expires and this id is one the
//  router never journaled. This actor remembers the carrier so the same frame can go out again
//  (same wire id, so the remote dedup still collapses it) a few times, and at once when the peer
//  comes back.
//

import Foundation

public actor PopopxMeshBridgeAckRetrier {
    public struct Pending: Hashable, Sendable {
        public let messageId: String
        public let carrierText: String
        public let islandMeshPublicKeyHex: String
        public fileprivate(set) var retries: Int
        public fileprivate(set) var generation: Int
        public fileprivate(set) var lastAttemptAt: Date?
    }

    public static let defaultMaxRetries = 3
    public static let defaultRetryInterval: TimeInterval = 3
    public static let defaultMaxPending = 32
    public static let defaultPeerResendCooldown: TimeInterval = 1.0

    private let send: @Sendable (String, String) async -> Bool
    private let now: @Sendable () -> Date
    private let retryInterval: TimeInterval
    private let maxRetries: Int
    private let maxPending: Int
    private let peerResendCooldown: TimeInterval

    private var pending: [String: Pending] = [:]
    private var order: [String] = []
    private var retryTasks: [String: Task<Void, Never>] = [:]

    public init(
        send: @escaping @Sendable (String, String) async -> Bool,
        retryInterval: TimeInterval = PopopxMeshBridgeAckRetrier.defaultRetryInterval,
        maxRetries: Int = PopopxMeshBridgeAckRetrier.defaultMaxRetries,
        maxPending: Int = PopopxMeshBridgeAckRetrier.defaultMaxPending,
        peerResendCooldown: TimeInterval = PopopxMeshBridgeAckRetrier.defaultPeerResendCooldown,
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.send = send
        self.now = now
        self.retryInterval = max(0.001, retryInterval)
        self.maxRetries = max(0, maxRetries)
        self.maxPending = max(1, maxPending)
        self.peerResendCooldown = max(0, peerResendCooldown)
    }

    /// Remembers one `PPXREV1:` carrier sent toward an island. Returns the carrier's wire id
    /// (the key every later failure/ack reports), or nil when the text is not a valid carrier.
    @discardableResult
    public func track(carrierText: String, islandMeshPublicKeyHex: String) -> String? {
        guard let carrier = PopopxMeshReverseCarrier.decode(carrierText),
              let islandKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(islandMeshPublicKeyHex)
        else { return nil }
        let messageId = carrier.messageId
        if pending[messageId] == nil {
            order.append(messageId)
        }
        retryTasks[messageId]?.cancel()
        retryTasks[messageId] = nil
        pending[messageId] = Pending(
            messageId: messageId,
            carrierText: carrierText,
            islandMeshPublicKeyHex: islandKey,
            retries: 0,
            generation: 0,
            lastAttemptAt: now()
        )
        while order.count > maxPending {
            let dropped = order.removeFirst()
            retryTasks[dropped]?.cancel()
            retryTasks[dropped] = nil
            pending.removeValue(forKey: dropped)
        }
        PopopxMeshLog.bridge.notice(
            "PPXBRG1_ACK_RETRY: tracking id=\(messageId.prefix(8), privacy: .public) island=\(islandKey.prefix(8), privacy: .public) pending=\(self.pending.count, privacy: .public)"
        )
        return messageId
    }

    /// Called with the wire id of a BLE delivery failure. Returns true when this id belongs to a
    /// tracked ack carrier (the failure was handled here, not by the router's mesh re-route).
    public func deliveryFailed(messageId: String) async -> Bool {
        let trimmed = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let entry = pending[trimmed] else { return false }
        guard entry.retries < maxRetries else {
            drop(trimmed)
            PopopxMeshLog.bridge.warning(
                "PPXBRG1_ACK_RETRY: giving up id=\(trimmed.prefix(8), privacy: .public) retries=\(entry.retries, privacy: .public) island=\(entry.islandMeshPublicKeyHex.prefix(8), privacy: .public)"
            )
            return true
        }
        await scheduleRetry(messageId: trimmed, reason: "ack_timeout")
        return true
    }

    /// The island answered `BLE_ACK:<id>` (or the receipt came back some other way): the frame
    /// landed, so stop retrying it.
    public func acknowledged(messageId: String) {
        let trimmed = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let entry = pending.removeValue(forKey: trimmed) else { return }
        retryTasks[trimmed]?.cancel()
        retryTasks[trimmed] = nil
        if let index = order.firstIndex(of: trimmed) { order.remove(at: index) }
        PopopxMeshLog.bridge.notice(
            "PPXBRG1_ACK_RETRY: delivered id=\(trimmed.prefix(8), privacy: .public) after_retries=\(entry.retries, privacy: .public) island=\(entry.islandMeshPublicKeyHex.prefix(8), privacy: .public)"
        )
    }

    /// The peer's session is up again (or it announced itself): re-send anything still waiting for
    /// that island now instead of at the next timer tick. Does not spend retry budget; the ack
    /// deadline after the resend is what spends it.
    public func peerAppeared(meshPublicKeyHex: String) async {
        guard let islandKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(meshPublicKeyHex) else { return }
        let current = now()
        for messageId in order {
            guard var entry = pending[messageId] else { continue }
            guard entry.islandMeshPublicKeyHex == islandKey else { continue }
            guard entry.retries < maxRetries else { continue }
            if let last = entry.lastAttemptAt,
               current.timeIntervalSince(last) < peerResendCooldown {
                continue
            }
            entry.generation += 1
            entry.lastAttemptAt = current
            pending[messageId] = entry
            retryTasks[messageId]?.cancel()
            retryTasks[messageId] = nil
            let generation = entry.generation
            let attempt = entry.retries
            PopopxMeshLog.bridge.notice(
                "PPXBRG1_ACK_RETRY: resend on peer appeared id=\(messageId.prefix(8), privacy: .public) island=\(islandKey.prefix(8), privacy: .public) retries=\(attempt, privacy: .public)/\(self.maxRetries, privacy: .public)"
            )
            retryTasks[messageId] = Task { [weak self] in
                await self?.resend(messageId: messageId, generation: generation, reason: "peer_appeared")
            }
        }
    }

    public func pendingCount() -> Int { pending.count }

    public func pendingIds() -> [String] { order.filter { pending[$0] != nil } }

    public func pendingEntry(for messageId: String) -> Pending? { pending[messageId] }

    /// Cancels every scheduled retry and forgets the pending frames.
    public func stop() {
        for task in retryTasks.values { task.cancel() }
        retryTasks.removeAll()
        pending.removeAll()
        order.removeAll()
    }

    private func scheduleRetry(messageId: String, reason: String) async {
        guard var entry = pending[messageId], entry.retries < maxRetries else { return }
        entry.retries += 1
        entry.generation += 1
        pending[messageId] = entry
        let generation = entry.generation
        let attempt = entry.retries
        retryTasks[messageId]?.cancel()
        let delay = retryInterval
        PopopxMeshLog.bridge.notice(
            "PPXBRG1_ACK_RETRY: scheduled id=\(messageId.prefix(8), privacy: .public) retry=\(attempt, privacy: .public)/\(self.maxRetries, privacy: .public) reason=\(reason, privacy: .public) in=\(delay, privacy: .public)s"
        )
        retryTasks[messageId] = Task { [weak self] in
            do {
                try await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
            } catch {
                return
            }
            await self?.resend(messageId: messageId, generation: generation, reason: reason)
        }
    }

    private func resend(messageId: String, generation: Int, reason: String) async {
        guard let entry = pending[messageId], entry.generation == generation else { return }
        let sent = await send(entry.carrierText, entry.islandMeshPublicKeyHex)
        guard var current = pending[messageId], current.generation == generation else { return }
        current.lastAttemptAt = now()
        pending[messageId] = current
        let attempt = current.retries
        PopopxMeshLog.bridge.notice(
            "PPXBRG1_ACK_RETRY: resend id=\(messageId.prefix(8), privacy: .public) attempt=\(attempt, privacy: .public)/\(self.maxRetries, privacy: .public) reason=\(reason, privacy: .public) sent=\(sent ? 1 : 0, privacy: .public)"
        )
        if !sent {
            await scheduleRetry(messageId: messageId, reason: "resend_refused")
        }
    }

    private func drop(_ messageId: String) {
        pending.removeValue(forKey: messageId)
        retryTasks[messageId]?.cancel()
        retryTasks[messageId] = nil
        if let index = order.firstIndex(of: messageId) { order.remove(at: index) }
    }
}
