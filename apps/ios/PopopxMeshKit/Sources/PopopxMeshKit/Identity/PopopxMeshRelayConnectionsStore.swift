//
//  PopopxMeshRelayConnectionsStore.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Every anonymous return link the reverse bridge mints creates a pending incognito connection in
//  the core. The route record that owns it is TTL-bound and its tombstone is pruned after an hour,
//  so a delete that times out on the relay fence left the "invited to connect" row to resurface in
//  the list once the tombstone aged out. Remembering the connection ids here is not time-bound: a
//  minted relay connection is hidden from every list for as long as its row exists.
//

import Foundation

private final class PopopxMeshRelayConnectionsSnapshotCache: @unchecked Sendable {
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

public struct PopopxMeshRelayConnectionsStore: Sendable {
    public static let fileName = "relay_connections.json"
    public static let schemaVersion = 1
    public static let defaultMaxCount = 128

    private static let snapshotCache = PopopxMeshRelayConnectionsSnapshotCache()

    private struct Stored: Codable {
        var schemaVersion: Int
        var connectionIds: [Int64]
    }

    public let fileURL: URL
    public let maxCount: Int

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory()
            .appendingPathComponent(PopopxMeshRelayConnectionsStore.fileName),
        maxCount: Int = PopopxMeshRelayConnectionsStore.defaultMaxCount
    ) {
        self.fileURL = fileURL
        self.maxCount = max(1, maxCount)
    }

    private var cacheKey: String {
        fileURL.standardizedFileURL.path
    }

    public func all() -> [Int64] {
        Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().connectionIds }) { $0 }
    }

    public func isRelayConnection(_ connectionId: Int64) -> Bool {
        guard connectionId > 0 else { return false }
        return Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().connectionIds }) {
            $0.contains(connectionId)
        }
    }

    @discardableResult
    public func mark(connectionId: Int64) -> Bool {
        guard connectionId > 0 else { return false }
        return Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().connectionIds }) { ids in
            guard !ids.contains(connectionId) else { return false }
            ids.append(connectionId)
            if ids.count > maxCount {
                ids.removeFirst(ids.count - maxCount)
            }
            try? write(Stored(schemaVersion: Self.schemaVersion, connectionIds: ids))
            return true
        }
    }

    @discardableResult
    public func remove(connectionId: Int64) -> Bool {
        guard connectionId > 0 else { return false }
        return Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().connectionIds }) { ids in
            let before = ids.count
            ids.removeAll { $0 == connectionId }
            guard ids.count != before else { return false }
            try? write(Stored(schemaVersion: Self.schemaVersion, connectionIds: ids))
            return true
        }
    }

    public func clear() {
        Self.snapshotCache.withLockedIDs(cacheKey, load: { readStored().connectionIds }) { ids in
            guard !ids.isEmpty else { return }
            ids = []
            try? write(Stored(schemaVersion: Self.schemaVersion, connectionIds: []))
        }
    }

    private func readStored() -> Stored {
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else { return Stored(schemaVersion: Self.schemaVersion, connectionIds: []) }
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
