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

public struct PopopxMeshRelayContactsStore: Sendable {
    public static let fileName = "relay_contacts.json"
    public static let schemaVersion = 1
    public static let defaultMaxCount = 128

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

    public func all() -> [Int64] {
        readStored().contactIds
    }

    public func isRelayContact(_ contactId: Int64) -> Bool {
        guard contactId > 0 else { return false }
        return readStored().contactIds.contains(contactId)
    }

    @discardableResult
    public func mark(contactId: Int64) -> Bool {
        guard contactId > 0 else { return false }
        var stored = readStored()
        guard !stored.contactIds.contains(contactId) else { return false }
        stored.contactIds.append(contactId)
        if stored.contactIds.count > maxCount {
            stored.contactIds.removeFirst(stored.contactIds.count - maxCount)
        }
        try? write(stored)
        return true
    }

    @discardableResult
    public func remove(contactId: Int64) -> Bool {
        guard contactId > 0 else { return false }
        var stored = readStored()
        let before = stored.contactIds.count
        stored.contactIds.removeAll { $0 == contactId }
        guard stored.contactIds.count != before else { return false }
        try? write(stored)
        return true
    }

    public func clear() {
        var stored = readStored()
        guard !stored.contactIds.isEmpty else { return }
        stored.contactIds = []
        try? write(stored)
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
