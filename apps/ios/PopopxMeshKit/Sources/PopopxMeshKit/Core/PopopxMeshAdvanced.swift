//
//  PopopxMeshAdvanced.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The multi-hop hop budget, the bridge opt-in switch, the overflow risk counters and the persistent
//  cross-channel received-message ledger. Kept in one additive file so the original mesh engine keeps
//  its shape and older peers (which do not know these fields) stay wire-compatible.
//

import Foundation
import os

/// Hard protocol bounds. `defaultHopTTL` is what this build stamps on a fresh envelope; `maxHopTTL`
/// is the absolute ceiling any inbound packet or envelope is allowed to carry.
public enum PopopxMeshHopPolicy {
    public static let minHopTTL = 1
    public static let defaultHopTTL = 5
    public static let maxHopTTL = 7

    public static func clamped(_ value: Int) -> Int {
        min(maxHopTTL, max(minHopTTL, value))
    }

    public static func isValid(_ value: Int) -> Bool {
        (minHopTTL...maxHopTTL).contains(value)
    }
}

/// User-selectable advanced options. Stored in standard defaults under keys the UI also reads, but
/// every read clamps so a corrupted plist can never lift the protocol ceiling.
public enum PopopxMeshAdvancedSettings {
    public static let defaultHopTTLKey = "chat.popopx.mesh.advanced.defaultHopTTL"
    public static let allowAnonymousBridgeKey = "chat.popopx.mesh.advanced.allowAnonymousBridge"
    public static let localMeshOnlyKeyPrefix = "chat.popopx.mesh.advanced.localOnly.contact."
    public static let trustedReverseBridgeKeyPrefix = "chat.popopx.mesh.advanced.reverse.trustedBridge."
    public static let allowReverseBridgeForPeerKeyPrefix = "chat.popopx.mesh.advanced.reverse.allowPeer."

    public static func defaultHopTTL(defaults: UserDefaults = .standard) -> Int {
        guard defaults.object(forKey: defaultHopTTLKey) != nil else {
            return PopopxMeshHopPolicy.defaultHopTTL
        }
        return PopopxMeshHopPolicy.clamped(defaults.integer(forKey: defaultHopTTLKey))
    }

    public static func setDefaultHopTTL(_ value: Int, defaults: UserDefaults = .standard) {
        defaults.set(PopopxMeshHopPolicy.clamped(value), forKey: defaultHopTTLKey)
    }

    /// Anonymous Internet bridge is on by default, matching the blind relay: an online device whose
    /// mesh fuse is on forwards opaque bridge envelopes unless its owner explicitly turned it off.
    public static func allowAnonymousBridge(defaults: UserDefaults = .standard) -> Bool {
        guard defaults.object(forKey: allowAnonymousBridgeKey) != nil else { return true }
        return defaults.bool(forKey: allowAnonymousBridgeKey)
    }

    public static func setAllowAnonymousBridge(_ enabled: Bool, defaults: UserDefaults = .standard) {
        defaults.set(enabled, forKey: allowAnonymousBridgeKey)
    }

    public static func localMeshOnly(contactId: Int64, defaults: UserDefaults = .standard) -> Bool {
        defaults.bool(forKey: localMeshOnlyKeyPrefix + String(contactId))
    }

    public static func setLocalMeshOnly(
        _ enabled: Bool,
        contactId: Int64,
        defaults: UserDefaults = .standard
    ) {
        defaults.set(enabled, forKey: localMeshOnlyKeyPrefix + String(contactId))
    }

    public static func isTrustedReverseBridge(
        _ meshPublicKeyHex: String,
        defaults: UserDefaults = .standard
    ) -> Bool {
        guard let key = reversePeerKey(prefix: trustedReverseBridgeKeyPrefix, meshPublicKeyHex: meshPublicKeyHex)
        else { return false }
        return defaults.object(forKey: key) as? Bool == true
    }

    public static func setTrustedReverseBridge(
        _ enabled: Bool,
        meshPublicKeyHex: String,
        defaults: UserDefaults = .standard
    ) {
        guard let key = reversePeerKey(prefix: trustedReverseBridgeKeyPrefix, meshPublicKeyHex: meshPublicKeyHex)
        else { return }
        defaults.set(enabled, forKey: key)
    }

    public static func allowReverseBridgeForPeer(
        _ meshPublicKeyHex: String,
        defaults: UserDefaults = .standard
    ) -> Bool {
        guard let key = reversePeerKey(prefix: allowReverseBridgeForPeerKeyPrefix, meshPublicKeyHex: meshPublicKeyHex)
        else { return false }
        return defaults.object(forKey: key) as? Bool == true
    }

    public static func setAllowReverseBridgeForPeer(
        _ enabled: Bool,
        meshPublicKeyHex: String,
        defaults: UserDefaults = .standard
    ) {
        guard let key = reversePeerKey(prefix: allowReverseBridgeForPeerKeyPrefix, meshPublicKeyHex: meshPublicKeyHex)
        else { return }
        defaults.set(enabled, forKey: key)
    }

    private static func reversePeerKey(prefix: String, meshPublicKeyHex: String) -> String? {
        let canonical = meshPublicKeyHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard canonical.count == PopopxMeshIdentity.keyByteCount * 2,
              canonical.utf8.allSatisfy({ byte in
                  (byte >= 0x30 && byte <= 0x39) || (byte >= 0x61 && byte <= 0x66)
              })
        else { return nil }
        return prefix + canonical
    }
}

public struct PopopxMeshSecurityRiskSnapshot: Equatable, Sendable {
    public var hopTTLOverflowPackets: Int
    public var hopTTLOverflowEnvelopes: Int
    public var zeroTTLPackets: Int
    public var duplicatePackets: Int
    public var bridgeRejected: Int
    public var bridgeAccepted: Int

    public init(
        hopTTLOverflowPackets: Int = 0,
        hopTTLOverflowEnvelopes: Int = 0,
        zeroTTLPackets: Int = 0,
        duplicatePackets: Int = 0,
        bridgeRejected: Int = 0,
        bridgeAccepted: Int = 0
    ) {
        self.hopTTLOverflowPackets = hopTTLOverflowPackets
        self.hopTTLOverflowEnvelopes = hopTTLOverflowEnvelopes
        self.zeroTTLPackets = zeroTTLPackets
        self.duplicatePackets = duplicatePackets
        self.bridgeRejected = bridgeRejected
        self.bridgeAccepted = bridgeAccepted
    }
}

/// Flooding an overflow counter is cheap, so one actor owns every increment and snapshots are value
/// copies the UI and tests can read without locking.
public actor PopopxMeshSecurityRiskCounters {
    public static let shared = PopopxMeshSecurityRiskCounters()

    private var snapshot = PopopxMeshSecurityRiskSnapshot()

    public init() {}

    public func recordHopTTLOverflowPacket() {
        snapshot.hopTTLOverflowPackets += 1
    }

    public func recordHopTTLOverflowEnvelope() {
        snapshot.hopTTLOverflowEnvelopes += 1
    }

    public func recordZeroTTLPacket() {
        snapshot.zeroTTLPackets += 1
    }

    public func recordDuplicatePacket() {
        snapshot.duplicatePackets += 1
    }

    public func recordBridgeAccepted() {
        snapshot.bridgeAccepted += 1
    }

    public func recordBridgeRejected() {
        snapshot.bridgeRejected += 1
    }

    public func current() -> PopopxMeshSecurityRiskSnapshot { snapshot }

    public func reset() {
        snapshot = PopopxMeshSecurityRiskSnapshot()
    }
}

/// One persistent ledger shared by the Bluetooth mesh path and the Internet SMP path. Both channels
/// preserve the sender's message id verbatim, so whichever copy arrives first claims it and the
/// other is dropped before it can produce a second row, bubble, unread increment or side effect.
///
/// The table is bounded twice (age and count) and persisted as JSON in the mesh directory with a
/// plain-atomic fallback, because the host's macOS test runner rejects file-protection options.
public actor PopopxSharedMessageDeduplicator {
    public static let shared = PopopxSharedMessageDeduplicator(fileURL: nil)

    public static let fileName = "received_message_ids.json"
    public static let defaultMaxAge: TimeInterval = 7 * 24 * 60 * 60
    public static let defaultMaxCount = 2_048

    private struct Entry: Codable, Hashable {
        var id: String
        var seenAtMs: UInt64
    }

    private struct Stored: Codable {
        var schemaVersion: Int
        var entries: [Entry]
    }

    private let fileURL: URL?
    private let persists: Bool
    private let maxAge: TimeInterval
    private let maxCount: Int

    private var entries: [Entry] = []
    private var index: Set<String> = []
    private var loaded = false
    private var hits = 0

    public init(
        fileURL: URL? = nil,
        persists: Bool = true,
        maxAge: TimeInterval = PopopxSharedMessageDeduplicator.defaultMaxAge,
        maxCount: Int = PopopxSharedMessageDeduplicator.defaultMaxCount
    ) {
        self.fileURL = fileURL
        self.persists = persists
        self.maxAge = max(0, maxAge)
        self.maxCount = max(1, maxCount)
    }

    /// An isolated ledger for tests: same semantics and bounds, nothing on disk.
    public static func inMemory(
        maxAge: TimeInterval = PopopxSharedMessageDeduplicator.defaultMaxAge,
        maxCount: Int = PopopxSharedMessageDeduplicator.defaultMaxCount
    ) -> PopopxSharedMessageDeduplicator {
        PopopxSharedMessageDeduplicator(fileURL: nil, persists: false, maxAge: maxAge, maxCount: maxCount)
    }

    public static func defaultFileURL() -> URL {
        PopopxMeshPaths.meshDirectory().appendingPathComponent(fileName)
    }

    /// Normalizes ids uniformly so an uppercase UUID from one channel and a lowercase copy from the
    /// other still collide. Oversized or empty ids are never remembered (returns nil).
    public nonisolated static func normalize(_ id: String) -> String? {
        let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 128 else { return nil }
        return trimmed.lowercased()
    }

    /// true the first time an id is seen (recorded immediately), false if any earlier delivery
    /// already claimed it.
    public func claim(id: String, now: Date = Date()) -> Bool {
        ensureLoaded()
        guard let key = Self.normalize(id) else { return true }
        prune(now: now)
        if index.contains(key) {
            hits += 1
            PopopxMeshLog.store.notice(
                "PopopxSharedMessageDeduplicator duplicate id=\(key.prefix(8), privacy: .public) hits=\(self.hits, privacy: .public)"
            )
            return false
        }
        entries.append(Entry(id: key, seenAtMs: Self.millis(now)))
        index.insert(key)
        trimToCount()
        persist()
        return true
    }

    /// Same as `claim` but without recording; useful for rendering and diagnostics.
    public func contains(id: String, now: Date = Date()) -> Bool {
        ensureLoaded()
        guard let key = Self.normalize(id) else { return false }
        prune(now: now)
        return index.contains(key)
    }

    /// Records an id that was already shown by an older path, so a later mesh/SMP copy is dropped.
    public func record(id: String, now: Date = Date()) {
        _ = claim(id: id, now: now)
    }

    /// Drops a claim made before delivery failed, so a retry of the same id is not treated as a duplicate.
    public func release(id: String) {
        ensureLoaded()
        guard let key = Self.normalize(id), let indexPosition = entries.firstIndex(where: { $0.id == key })
        else { return }
        entries.remove(at: indexPosition)
        index.remove(key)
        persist()
    }

    public func count(now: Date = Date()) -> Int {
        ensureLoaded()
        prune(now: now)
        return entries.count
    }

    public func duplicateHits() -> Int { hits }

    public func reset() {
        entries.removeAll()
        index.removeAll()
        loaded = true
        if let url = resolvedFileURL() {
            try? FileManager.default.removeItem(at: url)
        }
    }

    /// Reloads what is on disk; exposed so a test can prove persistence with a fresh actor.
    public func reload() {
        entries.removeAll()
        index.removeAll()
        loaded = false
        ensureLoaded()
    }

    // MARK: Persistence

    private func resolvedFileURL() -> URL? {
        guard persists else { return nil }
        return fileURL ?? Self.defaultFileURL()
    }

    private func ensureLoaded() {
        guard !loaded else { return }
        loaded = true
        guard let url = resolvedFileURL(),
              let data = try? Data(contentsOf: url),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else { return }
        for entry in stored.entries where index.insert(entry.id).inserted {
            entries.append(entry)
        }
        entries.sort { $0.seenAtMs < $1.seenAtMs }
        trimToCount()
    }

    private func prune(now: Date) {
        guard maxAge > 0 else { return }
        let cutoff = Self.millis(now.addingTimeInterval(-maxAge))
        var kept: [Entry] = []
        kept.reserveCapacity(entries.count)
        var nextIndex = Set<String>()
        for entry in entries where entry.seenAtMs >= cutoff {
            kept.append(entry)
            nextIndex.insert(entry.id)
        }
        if kept.count != entries.count {
            entries = kept
            index = nextIndex
            persist()
        }
    }

    private func trimToCount() {
        guard entries.count > maxCount else { return }
        let drop = entries.count - maxCount
        for entry in entries.prefix(drop) {
            index.remove(entry.id)
        }
        entries.removeFirst(drop)
    }

    private func persist() {
        guard let url = resolvedFileURL() else { return }
        let stored = Stored(schemaVersion: 1, entries: entries)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(stored) else { return }
        do {
            try FileManager.default.createDirectory(
                at: url.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            do {
                try data.write(to: url, options: [.atomic, .completeFileProtection])
            } catch {
                try data.write(to: url, options: [.atomic])
            }
        } catch {
            PopopxMeshLog.store.error("shared dedup ledger not persisted: \(String(describing: error), privacy: .public)")
        }
    }

    private static func millis(_ date: Date) -> UInt64 {
        UInt64(max(0, date.timeIntervalSince1970) * 1_000)
    }
}
