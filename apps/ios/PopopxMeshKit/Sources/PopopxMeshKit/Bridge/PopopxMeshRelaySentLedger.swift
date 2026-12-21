//
//  PopopxMeshRelaySentLedger.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The one-time anonymous SMP connections behind a `reply_beacon` are torn down after the reply
//  rides them; the core then reports the local row's normal-send leg as failed even though the
//  message reached the far end over the relay. This ledger remembers the message ids whose relay
//  send succeeded so the bubble shows single-tick "sent" instead of a misleading failure, cold
//  restarts included.
//

import Foundation

public struct PopopxMeshRelaySentLedger: Sendable {
    public static let fileName = "relay_sent_ids.json"
    public static let schemaVersion = 1
    public static let defaultMaxCount = 512

    private struct Stored: Codable {
        var schemaVersion: Int
        var messageIds: [String]
    }

    public let fileURL: URL
    public let maxCount: Int

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory()
            .appendingPathComponent(PopopxMeshRelaySentLedger.fileName),
        maxCount: Int = PopopxMeshRelaySentLedger.defaultMaxCount
    ) {
        self.fileURL = fileURL
        self.maxCount = max(1, maxCount)
    }

    public static func key(_ messageId: String) -> String {
        messageId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    /// Records that `messageId` was handed to the relay successfully. False when the id is unusable
    /// or was already recorded.
    @discardableResult
    public func mark(messageId: String) -> Bool {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return false }
        var stored = readStored()
        guard !stored.messageIds.contains(key) else { return false }
        stored.messageIds.append(key)
        if stored.messageIds.count > maxCount {
            stored.messageIds.removeFirst(stored.messageIds.count - maxCount)
        }
        try? write(stored)
        return true
    }

    public func contains(messageId: String) -> Bool {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return false }
        return readStored().messageIds.contains(key)
    }

    @discardableResult
    public func remove(messageId: String) -> Bool {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return false }
        var stored = readStored()
        let before = stored.messageIds.count
        stored.messageIds.removeAll { $0 == key }
        guard stored.messageIds.count != before else { return false }
        try? write(stored)
        return true
    }

    public func clear() {
        var stored = readStored()
        guard !stored.messageIds.isEmpty else { return }
        stored.messageIds = []
        try? write(stored)
    }

    private func readStored() -> Stored {
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else { return Stored(schemaVersion: Self.schemaVersion, messageIds: []) }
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
