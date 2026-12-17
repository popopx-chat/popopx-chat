//
//  PopopxMeshOptimisticOutbox.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  A send that no channel could take yet used to be invisible: the router queued it, and the bubble
//  only appeared when a later restore flushed it into the chat database. The user pressed send and
//  saw nothing, so they pressed it again.
//
//  This ledger is the mirror of the inbound synthetic inbox: one entry per message the router still
//  owes a database row for, keyed by the router's own `messageId` (which is what the host writes into
//  `itemSharedMsgId` of the local row). It is bounded and expiring, because an entry outliving its
//  message would render a send that finished days ago as still in flight.
//

import Foundation

public enum PopopxMeshOptimisticPhase: String, Codable, Hashable, Sendable {
    /// Nothing took it yet: it is in the reconnect queue, or awaiting a carrier.
    case queued
    /// A Bluetooth carrier has carried it — directly, or a trusted relay took it over with a
    /// `bridged_ack` — so the bubble shows a single tick.
    case sent
    /// The far end confirmed receipt — a Bluetooth delivery ACK or an end-to-end relay receipt —
    /// so the bubble shows a double tick.
    case delivered

    public init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        switch raw {
        case "queued": self = .queued
        // Entries written before the phase split recorded every carrier handoff as `carried`.
        case "carried", "sent": self = .sent
        case "delivered": self = .delivered
        default: self = .queued
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(rawValue)
    }
}

public struct PopopxMeshOptimisticEntry: Codable, Hashable, Sendable {
    /// The router id of the send, which the host also stores as the row's `itemSharedMsgId`.
    public let messageId: String
    public let contactId: Int64
    public let text: String
    /// The negative row id the host renders this under, so a reload and a live send agree on one id.
    public let localItemId: Int64
    public let createdAtMs: Int64
    public var phase: PopopxMeshOptimisticPhase
    public var updatedAtMs: Int64

    public init(
        messageId: String,
        contactId: Int64,
        text: String,
        localItemId: Int64,
        createdAtMs: Int64,
        phase: PopopxMeshOptimisticPhase = .queued,
        updatedAtMs: Int64
    ) {
        self.messageId = messageId
        self.contactId = contactId
        self.text = text
        self.localItemId = localItemId
        self.createdAtMs = createdAtMs
        self.phase = phase
        self.updatedAtMs = updatedAtMs
    }

    public var messageKey: String { PopopxMeshSyntheticInboxStore.key(messageId) }
}

public extension PopopxMeshOptimisticEntry {
    /// The local row id for an optimistic send. The inbound synthetic rows use `-ts * 1000 - tail`
    /// with `tail` in `0 ..< 1000`; an outbound entry takes its id from the next block of the same
    /// band, so a reply and the send it answers can never be handed the same row id.
    static func localItemId(createdAtMs: Int64, tail: Int) -> Int64 {
        let bounded = abs(tail) % 1000
        return createdAtMs * -1_000 - 1_000 - Int64(bounded)
    }
}

public struct PopopxMeshOptimisticOutbox: Sendable {
    public static let fileName = "optimistic_outbox.json"
    public static let schemaVersion = 1
    public static let defaultMaxCount = 256
    /// An entry older than this has no honest state left to show: the send it stands for either
    /// became a database row (the entry is then gone) or the queue that held it was dropped.
    public static let defaultMaxAgeSeconds: TimeInterval = 7 * 24 * 60 * 60

    private struct Stored: Codable {
        var schemaVersion: Int
        var entries: [PopopxMeshOptimisticEntry]
    }

    public let fileURL: URL
    public let maxCount: Int
    public let maxAgeSeconds: TimeInterval

    /// Guards the read-modify-write of one file. The host appends on the main actor when the send is
    /// tapped and the router updates the phase on its own executor, so the two writers are real.
    private let lock = NSLock()

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory()
            .appendingPathComponent(PopopxMeshOptimisticOutbox.fileName),
        maxCount: Int = PopopxMeshOptimisticOutbox.defaultMaxCount,
        maxAgeSeconds: TimeInterval = PopopxMeshOptimisticOutbox.defaultMaxAgeSeconds
    ) {
        self.fileURL = fileURL
        self.maxCount = max(1, maxCount)
        self.maxAgeSeconds = max(1, maxAgeSeconds)
    }

    /// Idempotent on the message id: a retry of the same send keeps the row the user already sees.
    @discardableResult
    public func append(_ entry: PopopxMeshOptimisticEntry, nowMs: Int64) throws -> Bool {
        lock.lock()
        defer { lock.unlock() }
        var stored = readStored()
        let key = entry.messageKey
        guard !key.isEmpty, !stored.entries.contains(where: { $0.messageKey == key }) else { return false }
        stored.entries.append(entry)
        try write(prune(stored, nowMs: nowMs))
        return true
    }

    /// Phases only move forward (`queued` → `sent` → `delivered`): a carrier that accepted the
    /// message is not un-accepted by a later queue write, and a receipt is never taken back.
    @discardableResult
    public func note(_ phase: PopopxMeshOptimisticPhase, messageId: String, nowMs: Int64) throws -> Bool {
        lock.lock()
        defer { lock.unlock() }
        var stored = readStored()
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard !key.isEmpty,
              let index = stored.entries.firstIndex(where: { $0.messageKey == key }),
              stored.entries[index].phase.rank < phase.rank
        else { return false }
        stored.entries[index].phase = phase
        stored.entries[index].updatedAtMs = nowMs
        try write(prune(stored, nowMs: nowMs))
        return true
    }

    @discardableResult
    public func remove(messageId: String) throws -> Bool {
        lock.lock()
        defer { lock.unlock() }
        var stored = readStored()
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard !key.isEmpty else { return false }
        let before = stored.entries.count
        stored.entries.removeAll { $0.messageKey == key }
        guard stored.entries.count != before else { return false }
        try write(stored)
        return true
    }

    public func entries(nowMs: Int64) throws -> [PopopxMeshOptimisticEntry] {
        lock.lock()
        defer { lock.unlock() }
        return prune(readStored(), nowMs: nowMs).entries
    }

    /// The entries one chat has to re-render, oldest first.
    public func entries(contactId: Int64, nowMs: Int64) throws -> [PopopxMeshOptimisticEntry] {
        try entries(nowMs: nowMs)
            .filter { $0.contactId == contactId }
            .sorted {
                if $0.createdAtMs != $1.createdAtMs { return $0.createdAtMs < $1.createdAtMs }
                return $0.localItemId < $1.localItemId
            }
    }

    public func contains(messageId: String) -> Bool {
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard !key.isEmpty else { return false }
        lock.lock()
        defer { lock.unlock() }
        return readStored().entries.contains { $0.messageKey == key }
    }

    private func prune(_ stored: Stored, nowMs: Int64) -> Stored {
        var kept = stored
        let horizon = nowMs - Int64(maxAgeSeconds * 1_000)
        kept.entries.removeAll { $0.createdAtMs < horizon }
        if kept.entries.count > maxCount {
            kept.entries.removeFirst(kept.entries.count - maxCount)
        }
        return kept
    }

    private func readStored() -> Stored {
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else { return Stored(schemaVersion: Self.schemaVersion, entries: []) }
        return stored
    }

    private func write(_ stored: Stored) throws {
        let payload = Stored(schemaVersion: Self.schemaVersion, entries: stored.entries)
        do {
            try PopopxMeshFileStore.write(payload, to: fileURL)
        } catch {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            let data = try encoder.encode(payload)
            try FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try data.write(to: fileURL, options: [.atomic])
        }
    }
}

private extension PopopxMeshOptimisticPhase {
    var rank: Int {
        switch self {
        case .queued: 0
        case .sent: 1
        case .delivered: 2
        }
    }
}

public enum PopopxMeshOptimisticOutboxReconciler {
    /// The ledger entries a reloaded timeline still has to draw: this chat's entries whose message id
    /// is not already a row of its own, oldest first (the order the bubbles appear in).
    public static func pendingRestore(
        entries: [PopopxMeshOptimisticEntry],
        contactId: Int64,
        existingSharedMessageIds: Set<String>
    ) -> [PopopxMeshOptimisticEntry] {
        let existing = Set(
            existingSharedMessageIds.map { PopopxMeshSyntheticInboxStore.key($0) }.filter { !$0.isEmpty }
        )
        var seen: Set<String> = []
        return entries
            .filter { $0.contactId == contactId }
            .filter { !existing.contains($0.messageKey) && seen.insert($0.messageKey).inserted }
            .sorted {
                if $0.createdAtMs != $1.createdAtMs { return $0.createdAtMs < $1.createdAtMs }
                return $0.localItemId < $1.localItemId
            }
    }
}
