//
//  PopopxMeshSyntheticInbox.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Persisted ledger for synthesized incoming rows that do not exist in the chat core's database:
//  island reverse replies (`PPXREV1:`) and bridge carriers (`PPXBRG1:`) attributed to their inner
//  sender. The ledger is keyed by the shared message id so a reload can re-render what the main
//  database does not contain yet, and a main SMP copy can promote the entry once it lands.
//

import Foundation

public struct PopopxMeshSyntheticInboxMessage: Codable, Hashable, Sendable {
    public let localItemId: Int64
    public let messageId: String
    public let text: String
    public let senderPublicKey: Data
    public let receivedAtMs: Int64
    /// Chat that owned the synthetic row when it was first persisted. A main SMP copy arriving in
    /// a different (duplicate) contact must not evict the user's original chat bubble.
    public let targetContactId: Int64?

    public init(
        localItemId: Int64,
        messageId: String,
        text: String,
        senderPublicKey: Data,
        receivedAtMs: Int64,
        targetContactId: Int64? = nil
    ) {
        self.localItemId = localItemId
        self.messageId = messageId
        self.text = text
        self.senderPublicKey = senderPublicKey
        self.receivedAtMs = receivedAtMs
        self.targetContactId = targetContactId
    }

    public init(_ reverse: PopopxMeshReverseReceivedMessage) {
        self.init(
            localItemId: reverse.localItemId,
            messageId: reverse.messageId,
            text: reverse.text,
            senderPublicKey: reverse.senderPublicKey,
            receivedAtMs: reverse.receivedAtMs,
            targetContactId: reverse.targetContactId
        )
    }

    /// Lowercase hex of the original sender key, nil when the persisted key is malformed.
    public var senderMeshPublicKeyHex: String? {
        guard senderPublicKey.count == PopopxMeshIdentity.keyByteCount else { return nil }
        return senderPublicKey.popopxHex
    }
}

public struct PopopxMeshSyntheticInboxStore: Sendable {
    public static let fileName = "synthetic_inbox.json"
    public static let schemaVersion = 1
    public static let defaultMaxCount = 512

    private struct Stored: Codable {
        var schemaVersion: Int
        var messages: [PopopxMeshSyntheticInboxMessage]
    }

    public let fileURL: URL
    public let maxCount: Int

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory().appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName),
        maxCount: Int = PopopxMeshSyntheticInboxStore.defaultMaxCount
    ) {
        self.fileURL = fileURL
        self.maxCount = max(1, maxCount)
    }

    @discardableResult
    public func append(_ message: PopopxMeshSyntheticInboxMessage) throws -> Bool {
        var stored = readStored()
        let key = Self.key(message.messageId)
        if !key.isEmpty, stored.messages.contains(where: { Self.key($0.messageId) == key }) {
            return false
        }
        stored.messages.append(message)
        if stored.messages.count > maxCount {
            stored.messages.removeFirst(stored.messages.count - maxCount)
        }
        try write(stored)
        return true
    }

    public func messages() throws -> [PopopxMeshSyntheticInboxMessage] {
        readStored().messages
    }

    public func message(messageId: String) -> PopopxMeshSyntheticInboxMessage? {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return nil }
        return readStored().messages.first { Self.key($0.messageId) == key }
    }

    public func contains(messageId: String) -> Bool {
        message(messageId: messageId) != nil
    }

    @discardableResult
    public func remove(messageId: String) throws -> Bool {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return false }
        var stored = readStored()
        let before = stored.messages.count
        stored.messages.removeAll { Self.key($0.messageId) == key }
        guard stored.messages.count != before else { return false }
        try write(stored)
        return true
    }

    static func key(_ messageId: String) -> String {
        messageId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private func readStored() -> Stored {
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else { return Stored(schemaVersion: Self.schemaVersion, messages: []) }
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

public struct PopopxMeshSyntheticInboxMergeOutcome: Equatable, Sendable {
    public let matched: Bool
    public let shouldRemoveSyntheticRows: Bool
    public let crossContactRetained: Bool
    public let targetContactId: Int64?
    /// The main-SMP copy arrived in a duplicate contact while the synthetic bubble already lives in
    /// the friend chat the message was routed to. Rendering the copy as well would show the same
    /// reply twice, so the caller must drop the inbound row instead of adding it.
    public let suppressDuplicateInbound: Bool

    public init(
        matched: Bool,
        shouldRemoveSyntheticRows: Bool,
        crossContactRetained: Bool,
        targetContactId: Int64?,
        suppressDuplicateInbound: Bool = false
    ) {
        self.matched = matched
        self.shouldRemoveSyntheticRows = shouldRemoveSyntheticRows
        self.crossContactRetained = crossContactRetained
        self.targetContactId = targetContactId
        self.suppressDuplicateInbound = suppressDuplicateInbound
    }

    static let unmatched = PopopxMeshSyntheticInboxMergeOutcome(
        matched: false,
        shouldRemoveSyntheticRows: false,
        crossContactRetained: false,
        targetContactId: nil
    )
}

public enum PopopxMeshSyntheticInboxReconciler {
    /// Persisted synthetic messages that still need a rendered row in `contactId`'s chat after a
    /// reload: entries whose owning contact (the recorded `targetContactId`, falling back to the
    /// sender key resolution for legacy entries) matches that contact and whose shared message id
    /// is not present in the main chat database, oldest first (chronological order).
    public static func pendingRestore(
        messages: [PopopxMeshSyntheticInboxMessage],
        contactId: Int64,
        resolveSenderContactId: (String) -> Int64?,
        existingSharedMessageIds: Set<String>
    ) -> [PopopxMeshSyntheticInboxMessage] {
        let existing = Set(
            existingSharedMessageIds.map { PopopxMeshSyntheticInboxStore.key($0) }.filter { !$0.isEmpty }
        )
        var seen: Set<String> = []
        var pending: [PopopxMeshSyntheticInboxMessage] = []
        for message in messages {
            let owner: Int64?
            if let targetContactId = message.targetContactId {
                owner = targetContactId
            } else if let senderHex = message.senderMeshPublicKeyHex {
                owner = resolveSenderContactId(senderHex)
            } else {
                owner = nil
            }
            guard owner == contactId else { continue }
            let key = PopopxMeshSyntheticInboxStore.key(message.messageId)
            guard !key.isEmpty, !existing.contains(key), seen.insert(key).inserted else { continue }
            pending.append(message)
        }
        return pending.sorted {
            if $0.receivedAtMs != $1.receivedAtMs { return $0.receivedAtMs < $1.receivedAtMs }
            return $0.localItemId < $1.localItemId
        }
    }

    /// Resolves a main-SMP copy against the synthetic ledgers. Same-contact copies promote the
    /// entry (remove it from both ledgers so the main database row takes over); cross-contact
    /// copies (the same identity stored under a duplicate contact) leave the original ledger
    /// entries and rendered bubble intact and suppress the inbound duplicate instead.
    public static func mergeMainCopy(
        messageId: String,
        inboundContactId: Int64,
        syntheticStore: PopopxMeshSyntheticInboxStore,
        reverseStore: PopopxMeshReverseInboxStore
    ) -> PopopxMeshSyntheticInboxMergeOutcome {
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard !key.isEmpty else { return .unmatched }
        let syntheticEntry = syntheticStore.message(messageId: messageId)
        let reverseEntry = reverseStore.message(messageId: messageId)
        guard !(syntheticEntry == nil && reverseEntry == nil) else { return .unmatched }
        let targets = [syntheticEntry?.targetContactId, reverseEntry?.targetContactId].compactMap { $0 }
        if let crossTarget = targets.first(where: { $0 != inboundContactId }) {
            return PopopxMeshSyntheticInboxMergeOutcome(
                matched: true,
                shouldRemoveSyntheticRows: false,
                crossContactRetained: true,
                targetContactId: crossTarget,
                suppressDuplicateInbound: true
            )
        }
        _ = try? syntheticStore.remove(messageId: messageId)
        _ = try? reverseStore.remove(messageId: messageId)
        return PopopxMeshSyntheticInboxMergeOutcome(
            matched: true,
            shouldRemoveSyntheticRows: true,
            crossContactRetained: false,
            targetContactId: targets.first
        )
    }
}

public enum PopopxMeshBridgeInboundTarget: Hashable, Sendable {
    case originalSender(contactId: Int64)
    case relayChat(contactId: Int64)

    public var contactId: Int64 {
        switch self {
        case let .originalSender(contactId), let .relayChat(contactId): contactId
        }
    }

    public var isOriginalSender: Bool {
        if case .originalSender = self { return true }
        return false
    }
}

public enum PopopxMeshBridgeInboundRouting {
    /// Decides which chat owns an inbound `PPXBRG1:` carrier: the friend chat bound to the sealed
    /// inner sender key when it differs from the relay chat the carrier arrived in, otherwise the
    /// relay chat itself (unresolved sender or a carrier from the relay contact).
    public static func target(
        opened: PopopxMeshBridgeOpenedPayload,
        relayContactId: Int64,
        resolveSenderContactId: @Sendable (String) async -> Int64?
    ) async -> PopopxMeshBridgeInboundTarget {
        guard let senderHex = opened.senderMeshPublicKeyHex,
              let senderContactId = await resolveSenderContactId(senderHex),
              senderContactId != relayContactId
        else { return .relayChat(contactId: relayContactId) }
        return .originalSender(contactId: senderContactId)
    }
}
