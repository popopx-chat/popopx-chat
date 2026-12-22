//
//  PopopxMeshRelayContactsStore.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The anonymous SMP transport mints a fresh incognito contact for every bridged delivery: the
//  sender's friend identity travels inside the sealed envelope, never in that transport contact.
//  Once a carrier is attributed to its real sender chat, the transport contact is only a relay
//  leg. Remembering it here keeps the identity-beacon exchange and the awaiting-ledger takeover
//  from rebinding the friend's mesh key to that relay row, which split one friend into a pile of
//  random-name synthetic conversations.
//

import Foundation

private final class PopopxMeshRelayContactsSnapshotCache: @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [String: [Int64]] = [:]

    func withLockedIDs<T>(_ key: String, load: () -> [Int64], _ body: (inout [Int64]) -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        var ids = entries[key] ?? load()
        let result = body(&ids)
        entries[key] = ids
        return result
    }
}

public struct PopopxMeshRelayContactsStore: Sendable {
    public static let fileName = "relay_contacts.json"
    public static let schemaVersion = 1
    public static let defaultMaxCount = 128

    // View bodies and unread counters gate on `isRelayContact`; the disk read on every call made
    // that a synchronous file read per rendered row. The cache is keyed by the standardized path so
    // every instance pointing at the same file shares one snapshot.
    private static let snapshotCache = PopopxMeshRelayContactsSnapshotCache()

    private struct Stored: Codable {
        var schemaVersion: Int
        var contactIds: [Int64]
    }

    public let fileURL: URL
    public let maxCount: Int

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory()
            .appendingPathComponent(PopopxMeshRelayContactsStore.fileName),
        maxCount: Int = PopopxMeshRelayContactsStore.defaultMaxCount
    ) {
        self.fileURL = fileURL
        self.maxCount = max(1, maxCount)
    }

    private var cacheKey: String {
        fileURL.standardizedFileURL.path
    }

    public func all() -> [Int64] {
        Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().contactIds }) { $0 }
    }

    public func isRelayContact(_ contactId: Int64) -> Bool {
        guard contactId > 0 else { return false }
        return Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().contactIds }) {
            $0.contains(contactId)
        }
    }

    @discardableResult
    public func mark(contactId: Int64) -> Bool {
        guard contactId > 0 else { return false }
        return Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().contactIds }) { ids in
            guard !ids.contains(contactId) else { return false }
            ids.append(contactId)
            if ids.count > maxCount {
                ids.removeFirst(ids.count - maxCount)
            }
            try? write(Stored(schemaVersion: Self.schemaVersion, contactIds: ids))
            return true
        }
    }

    @discardableResult
    public func remove(contactId: Int64) -> Bool {
        guard contactId > 0 else { return false }
        return Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().contactIds }) { ids in
            let before = ids.count
            ids.removeAll { $0 == contactId }
            guard ids.count != before else { return false }
            try? write(Stored(schemaVersion: Self.schemaVersion, contactIds: ids))
            return true
        }
    }

    public func clear() {
        Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().contactIds }) { ids in
            guard !ids.isEmpty else { return }
            ids = []
            try? write(Stored(schemaVersion: Self.schemaVersion, contactIds: []))
        }
    }

    private func readStored() -> Stored {
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else { return Stored(schemaVersion: Self.schemaVersion, contactIds: []) }
        return stored
    }

    private func write(_ stored: Stored) throws {
        do {
            try PopopxMeshFileStore.write(stored, to: fileURL)
        } catch {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            let data = try encoder.encode(stored)
            try FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try data.write(to: fileURL, options: [.atomic])
        }
    }
}
