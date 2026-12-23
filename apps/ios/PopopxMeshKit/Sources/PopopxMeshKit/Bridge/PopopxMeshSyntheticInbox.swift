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

import CryptoKit
import Foundation

public enum PopopxMeshSyntheticInboxDirection: String, Codable, Hashable, Sendable {
    case inbound
    case outbound
}

public enum PopopxMeshSyntheticInboxOutboundStatus: String, Codable, Hashable, Sendable {
    case sent
    case delivered
}

public struct PopopxMeshSyntheticInboxMessage: Codable, Hashable, Sendable {
    public let localItemId: Int64
    public let messageId: String
    public let text: String
    public let senderPublicKey: Data
    public let receivedAtMs: Int64
    /// Chat that owned the synthetic row when it was first persisted. A main SMP copy arriving in
    /// a different (duplicate) contact must not evict the user's original chat bubble.
    public let targetContactId: Int64?
    /// Row direction relative to the synthetic chat that owns it. Entries persisted before replies
    /// were journalled decode as inbound.
    public let direction: PopopxMeshSyntheticInboxDirection
    /// Delivery state of an outbound reply; nil for inbound rows.
    public let outboundStatus: PopopxMeshSyntheticInboxOutboundStatus?
    /// Wire id the core minted when the sender's main SMP copy went out. The carrier is sealed under
    /// the router UUID before that id exists, so the sender stamps it afterwards and the main copy
    /// arriving in a friend chat matches the synthetic bubble through either key.
    public let sharedMsgId: String?
    /// Whether the user has seen this synthetic row (chat opened or the row displayed). A main SMP
    /// copy replacing an already-read row must not land as unread.
    public let read: Bool

    enum CodingKeys: String, CodingKey {
        case localItemId
        case messageId
        case text
        case senderPublicKey
        case receivedAtMs
        case targetContactId
        case direction
        case outboundStatus
        case sharedMsgId
        case read
    }

    public init(
        localItemId: Int64,
        messageId: String,
        text: String,
        senderPublicKey: Data,
        receivedAtMs: Int64,
        targetContactId: Int64? = nil,
        direction: PopopxMeshSyntheticInboxDirection = .inbound,
        outboundStatus: PopopxMeshSyntheticInboxOutboundStatus? = nil,
        sharedMsgId: String? = nil,
        read: Bool = false
    ) {
        self.localItemId = localItemId
        self.messageId = messageId
        self.text = text
        self.senderPublicKey = senderPublicKey
        self.receivedAtMs = receivedAtMs
        self.targetContactId = targetContactId
        self.direction = direction
        self.outboundStatus = outboundStatus
        self.sharedMsgId = sharedMsgId
        self.read = read
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        localItemId = try container.decode(Int64.self, forKey: .localItemId)
        messageId = try container.decode(String.self, forKey: .messageId)
        text = try container.decode(String.self, forKey: .text)
        senderPublicKey = try container.decode(Data.self, forKey: .senderPublicKey)
        receivedAtMs = try container.decode(Int64.self, forKey: .receivedAtMs)
        targetContactId = try container.decodeIfPresent(Int64.self, forKey: .targetContactId)
        direction = try container.decodeIfPresent(
            PopopxMeshSyntheticInboxDirection.self,
            forKey: .direction
        ) ?? .inbound
        outboundStatus = try container.decodeIfPresent(
            PopopxMeshSyntheticInboxOutboundStatus.self,
            forKey: .outboundStatus
        )
        sharedMsgId = try container.decodeIfPresent(String.self, forKey: .sharedMsgId)
        read = try container.decodeIfPresent(Bool.self, forKey: .read) ?? false
    }

    public init(_ reverse: PopopxMeshReverseReceivedMessage) {
        self.init(
            localItemId: reverse.localItemId,
            messageId: reverse.messageId,
            text: reverse.text,
            senderPublicKey: reverse.senderPublicKey,
            receivedAtMs: reverse.receivedAtMs,
            targetContactId: reverse.targetContactId,
            sharedMsgId: reverse.sharedMsgId,
            read: reverse.read
        )
    }

    /// Lowercase hex of the original sender key, nil when the persisted key is malformed.
    public var senderMeshPublicKeyHex: String? {
        guard senderPublicKey.count == PopopxMeshIdentity.keyByteCount else { return nil }
        return senderPublicKey.popopxHex
    }

    public var isInbound: Bool { direction == .inbound }

    public var isOutbound: Bool { direction == .outbound }

    /// Outbound reply sent from a standalone bridge-incoming chat. `senderMeshPublicKeyHex` is the
    /// peer key that owns the synthetic chat; a cold launch rebuilds the sent bubble from this row.
    public static func outbound(
        contactId: Int64,
        senderMeshPublicKeyHex rawHex: String,
        localItemId: Int64,
        messageId: String,
        text: String,
        sentAtMs: Int64,
        status: PopopxMeshSyntheticInboxOutboundStatus = .sent
    ) -> PopopxMeshSyntheticInboxMessage? {
        let hex = rawHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard let senderKey = Data(popopxHex: hex),
              senderKey.count == PopopxMeshIdentity.keyByteCount
        else { return nil }
        return PopopxMeshSyntheticInboxMessage(
            localItemId: localItemId,
            messageId: messageId,
            text: text,
            senderPublicKey: senderKey,
            receivedAtMs: sentAtMs,
            targetContactId: contactId,
            direction: .outbound,
            outboundStatus: status
        )
    }

    public func withOutboundStatus(
        _ status: PopopxMeshSyntheticInboxOutboundStatus
    ) -> PopopxMeshSyntheticInboxMessage {
        PopopxMeshSyntheticInboxMessage(
            localItemId: localItemId,
            messageId: messageId,
            text: text,
            senderPublicKey: senderPublicKey,
            receivedAtMs: receivedAtMs,
            targetContactId: targetContactId,
            direction: direction,
            outboundStatus: status,
            sharedMsgId: sharedMsgId,
            read: read
        )
    }

    public func withSharedMsgId(_ sharedMsgId: String) -> PopopxMeshSyntheticInboxMessage {
        PopopxMeshSyntheticInboxMessage(
            localItemId: localItemId,
            messageId: messageId,
            text: text,
            senderPublicKey: senderPublicKey,
            receivedAtMs: receivedAtMs,
            targetContactId: targetContactId,
            direction: direction,
            outboundStatus: outboundStatus,
            sharedMsgId: sharedMsgId,
            read: read
        )
    }

    public func withRead(_ read: Bool = true) -> PopopxMeshSyntheticInboxMessage {
        PopopxMeshSyntheticInboxMessage(
            localItemId: localItemId,
            messageId: messageId,
            text: text,
            senderPublicKey: senderPublicKey,
            receivedAtMs: receivedAtMs,
            targetContactId: targetContactId,
            direction: direction,
            outboundStatus: outboundStatus,
            sharedMsgId: sharedMsgId,
            read: read
        )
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
        let sharedKey = Self.key(message.sharedMsgId ?? "")
        if !key.isEmpty, stored.messages.contains(where: {
            Self.key($0.messageId) == key
                || Self.key($0.sharedMsgId ?? "") == key
                || (!sharedKey.isEmpty && Self.key($0.sharedMsgId ?? "") == sharedKey)
        }) {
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

    /// Dual-key lookup: matches the carrier's router UUID (`messageId`) or the wire id the sender's
    /// SMP copy was minted under (`sharedMsgId`), so a main copy arriving under either key finds
    /// the synthetic bubble it must replace.
    public func message(matchingId rawId: String) -> PopopxMeshSyntheticInboxMessage? {
        let key = Self.key(rawId)
        guard !key.isEmpty else { return nil }
        return readStored().messages.first {
            Self.key($0.messageId) == key || Self.key($0.sharedMsgId ?? "") == key
        }
    }

    /// Stamps the wire id the core reported for a synthetic entry whose carrier was already sealed
    /// under the router UUID. Returns false when no entry matches or the wire id is unusable.
    @discardableResult
    public func setSharedMsgId(messageId: String, sharedMsgId: String) throws -> Bool {
        let key = Self.key(messageId)
        let shared = sharedMsgId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty, !shared.isEmpty else { return false }
        var stored = readStored()
        guard let index = stored.messages.firstIndex(where: { Self.key($0.messageId) == key })
        else { return false }
        guard stored.messages[index].sharedMsgId != shared else { return false }
        stored.messages[index] = stored.messages[index].withSharedMsgId(shared)
        try write(stored)
        return true
    }

    public func contains(messageId: String) -> Bool {
        message(messageId: messageId) != nil
    }

    /// Records that the user has seen the synthetic entry, matching either the carrier's router UUID
    /// or the stamped wire id. Returns false when no entry matches or its state was already the same.
    @discardableResult
    public func setRead(matchingId rawId: String, read: Bool = true) throws -> Bool {
        let key = Self.key(rawId)
        guard !key.isEmpty else { return false }
        var stored = readStored()
        guard let index = stored.messages.firstIndex(where: {
            Self.key($0.messageId) == key || Self.key($0.sharedMsgId ?? "") == key
        }) else { return false }
        guard stored.messages[index].read != read else { return false }
        stored.messages[index] = stored.messages[index].withRead(read)
        try write(stored)
        return true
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

    /// Advances the delivery state of a persisted outbound reply. Returns false when the id is not a
    /// journalled outbound row.
    @discardableResult
    public func setOutboundStatus(
        messageId: String,
        status: PopopxMeshSyntheticInboxOutboundStatus
    ) throws -> Bool {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return false }
        var stored = readStored()
        guard let index = stored.messages.firstIndex(where: { Self.key($0.messageId) == key }),
              stored.messages[index].isOutbound
        else { return false }
        guard stored.messages[index].outboundStatus != status else { return false }
        stored.messages[index] = stored.messages[index].withOutboundStatus(status)
        try write(stored)
        return true
    }

    public static func key(_ messageId: String) -> String {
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

public enum PopopxMeshSyntheticInboxJournal {
    /// Whether the ledger can be relied on for this row after trying to write it.
    ///
    /// A bubble with no entry behind it disappears on the next reload — while the main copy of the same
    /// message keeps its row in the duplicate contact, so drawing one bought the user both a vanishing
    /// reply and the duplicate this seam exists to remove. `append` answers false when the id is already
    /// journalled, which is just as good a guarantee, hence the read-back instead of a return-code test.
    public static func journalled(
        _ message: PopopxMeshSyntheticInboxMessage,
        in store: PopopxMeshSyntheticInboxStore
    ) -> Bool {
        _ = try? store.append(message)
        return store.contains(messageId: message.messageId)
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
    /// The ledger entry's own `messageId` (the router UUID the carrier was sealed under) when the
    /// match came through its `sharedMsgId`; nil for a direct key match.
    public let matchedMessageId: String?
    /// The matched entry had already been read by the user, so the main copy replacing it must keep
    /// the read state instead of landing as a fresh unread message.
    public let matchedRead: Bool

    public init(
        matched: Bool,
        shouldRemoveSyntheticRows: Bool,
        crossContactRetained: Bool,
        targetContactId: Int64?,
        suppressDuplicateInbound: Bool = false,
        matchedMessageId: String? = nil,
        matchedRead: Bool = false
    ) {
        self.matched = matched
        self.shouldRemoveSyntheticRows = shouldRemoveSyntheticRows
        self.crossContactRetained = crossContactRetained
        self.targetContactId = targetContactId
        self.suppressDuplicateInbound = suppressDuplicateInbound
        self.matchedMessageId = matchedMessageId
        self.matchedRead = matchedRead
    }

    static let unmatched = PopopxMeshSyntheticInboxMergeOutcome(
        matched: false,
        shouldRemoveSyntheticRows: false,
        crossContactRetained: false,
        targetContactId: nil
    )
}

public enum PopopxMeshSyntheticInboxReconciler {
    /// Which chat the ledger says renders the synthetic row for this message: the recorded target, or for
    /// entries written before the target was recorded, the chat bound to the authenticated sender key.
    /// Nil when the ledger cannot say.
    ///
    /// One rule for every consumer. The merge used the recorded target alone, so a legacy entry was
    /// promoted by a copy landing in a duplicate contact, which moved a reply out of the chat the user
    /// had already read it in; the reload path resolved the sender key and the two disagreed.
    public static func owner(
        of message: PopopxMeshSyntheticInboxMessage,
        resolveSenderContactId: (String) -> Int64?
    ) -> Int64? {
        if let targetContactId = message.targetContactId { return targetContactId }
        guard let senderHex = message.senderMeshPublicKeyHex else { return nil }
        return resolveSenderContactId(senderHex)
    }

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
            // Outbound replies are rebuilt by the standalone chat's own restore, never as received rows.
            guard message.isInbound,
                  owner(of: message, resolveSenderContactId: resolveSenderContactId) == contactId
            else { continue }
            let key = PopopxMeshSyntheticInboxStore.key(message.messageId)
            let sharedKey = PopopxMeshSyntheticInboxStore.key(message.sharedMsgId ?? "")
            guard !key.isEmpty,
                  !existing.contains(key),
                  sharedKey.isEmpty || !existing.contains(sharedKey),
                  !seen.contains(key),
                  sharedKey.isEmpty || !seen.contains(sharedKey)
            else { continue }
            seen.insert(key)
            if !sharedKey.isEmpty { seen.insert(sharedKey) }
            pending.append(message)
        }
        return pending.sorted {
            if $0.receivedAtMs != $1.receivedAtMs { return $0.receivedAtMs < $1.receivedAtMs }
            return $0.localItemId < $1.localItemId
        }
    }

    /// The shared ids already loaded in `contactId`'s chat that the ledger assigns to some *other* chat.
    ///
    /// Suppression at the inbound event only sees a message while it arrives, so the copies stored before
    /// that gate keep rendering after an upgrade. This is the same criterion applied to rows that are
    /// already in the database: the caller hides them from the timeline, the list preview and the banner,
    /// and may additionally delete them, because a delete that fails must not decide what the user reads.
    /// The ledger entries stay, which is what keeps the original chat's bubble on screen.
    public static func crossContactCopies(
        messages: [PopopxMeshSyntheticInboxMessage],
        contactId: Int64,
        resolveOwner: (PopopxMeshSyntheticInboxMessage) -> Int64?,
        loadedSharedMessageIds: Set<String>
    ) -> Set<String> {
        let loaded = Set(
            loadedSharedMessageIds.map { PopopxMeshSyntheticInboxStore.key($0) }.filter { !$0.isEmpty }
        )
        guard !loaded.isEmpty else { return [] }
        var copies: Set<String> = []
        for message in messages where message.isInbound {
            let key = PopopxMeshSyntheticInboxStore.key(message.messageId)
            let sharedKey = PopopxMeshSyntheticInboxStore.key(message.sharedMsgId ?? "")
            let loadedKeys = [key, sharedKey].filter { !$0.isEmpty && loaded.contains($0) }
            guard !loadedKeys.isEmpty,
                  let owner = resolveOwner(message),
                  owner != contactId
            else { continue }
            copies.formUnion(loadedKeys)
        }
        return copies
    }

    /// Resolves a main-SMP copy against the synthetic ledgers. Same-contact copies promote the
    /// entry (remove it from both ledgers so the main database row takes over); cross-contact
    /// copies (the same identity stored under a duplicate contact) leave the original ledger
    /// entries and rendered bubble intact and suppress the inbound duplicate instead.
    ///
    /// `resolveOwner` is the caller's answer to "which chat renders this row" — pass
    /// ``owner(of:resolveSenderContactId:)`` widened with the contacts the user still has, so a copy
    /// never hides the last rendering of a message whose original chat was deleted.
    public static func mergeMainCopy(
        messageId: String,
        inboundContactId: Int64,
        syntheticStore: PopopxMeshSyntheticInboxStore,
        reverseStore: PopopxMeshReverseInboxStore,
        resolveOwner: (PopopxMeshSyntheticInboxMessage) -> Int64?
    ) -> PopopxMeshSyntheticInboxMergeOutcome {
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard !key.isEmpty else { return .unmatched }
        let entries = [
            syntheticStore.message(matchingId: messageId),
            reverseStore.message(matchingId: messageId).map(PopopxMeshSyntheticInboxMessage.init)
        ].compactMap { $0 }.filter { $0.isInbound }
        guard !entries.isEmpty else { return .unmatched }
        let owners = entries.compactMap(resolveOwner)
        let matchedMessageId = entries.first?.messageId
        let matchedRead = entries.contains { $0.read }
        if let crossTarget = owners.first(where: { $0 != inboundContactId }) {
            return PopopxMeshSyntheticInboxMergeOutcome(
                matched: true,
                shouldRemoveSyntheticRows: false,
                crossContactRetained: true,
                targetContactId: crossTarget,
                suppressDuplicateInbound: true,
                matchedMessageId: matchedMessageId,
                matchedRead: matchedRead
            )
        }
        for entry in entries {
            _ = try? syntheticStore.remove(messageId: entry.messageId)
            _ = try? reverseStore.remove(messageId: entry.messageId)
        }
        _ = try? syntheticStore.remove(messageId: messageId)
        _ = try? reverseStore.remove(messageId: messageId)
        return PopopxMeshSyntheticInboxMergeOutcome(
            matched: true,
            shouldRemoveSyntheticRows: true,
            crossContactRetained: false,
            targetContactId: owners.first,
            matchedMessageId: matchedMessageId,
            matchedRead: matchedRead
        )
    }
}

public enum PopopxMeshBridgeInboundTarget: Hashable, Sendable {
    case originalSender(contactId: Int64)
    case relayChat(contactId: Int64)
    /// Standalone synthetic chat for a bridge sender with no bound friend contact. Mirrors the
    /// Android `PopopxBridgeIncomingChats` fallback so the relay chat is never polluted with
    /// another peer's plaintext.
    case bridgeIncoming(contactId: Int64)

    public var contactId: Int64 {
        switch self {
        case let .originalSender(contactId), let .relayChat(contactId), let .bridgeIncoming(contactId):
            return contactId
        }
    }

    public var isOriginalSender: Bool {
        if case .originalSender = self { return true }
        return false
    }

    public var isBridgeIncoming: Bool {
        if case .bridgeIncoming = self { return true }
        return false
    }
}

public enum PopopxMeshBridgeInboundRouting {
    public static let firstBridgeIncomingContactId: Int64 = 9_000_000_000
    public static let bridgeIncomingContactIdSpan: Int64 = 1_000_000_000

    /// Deterministic positive synthetic contact id for an unbound bridge sender, in the same
    /// numeric range Android reserves for its standalone bridge-incoming chats. Stable per sender
    /// key and never a real contact id, so reloads and repeated carriers land in one chat.
    public static func bridgeIncomingContactId(senderMeshPublicKeyHex rawHex: String) -> Int64? {
        let hex = rawHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard hex.count == PopopxMeshIdentity.keyByteCount * 2,
              hex.allSatisfy({ $0.isHexDigit })
        else { return nil }
        let digest = SHA256.hash(data: Data(hex.utf8))
        var value: UInt64 = 0
        for byte in digest.prefix(8) {
            value = (value << 8) | UInt64(byte)
        }
        return firstBridgeIncomingContactId + Int64(value % UInt64(bridgeIncomingContactIdSpan))
    }

    /// Decides which chat owns an inbound `PPXBRG1:` carrier: the friend chat bound to the sealed
    /// inner sender key when it differs from the relay chat the carrier arrived in; the relay chat
    /// itself when the carrier came from the relay contact; and a standalone bridge-incoming chat
    /// when the sender key has no bound contact (never the relay chat).
    public static func target(
        opened: PopopxMeshBridgeOpenedPayload,
        relayContactId: Int64,
        resolveSenderContactId: @Sendable (String) async -> Int64?
    ) async -> PopopxMeshBridgeInboundTarget {
        guard let senderHex = opened.senderMeshPublicKeyHex else {
            return .relayChat(contactId: relayContactId)
        }
        if let senderContactId = await resolveSenderContactId(senderHex) {
            return senderContactId == relayContactId
                ? .relayChat(contactId: relayContactId)
                : .originalSender(contactId: senderContactId)
        }
        guard let syntheticId = bridgeIncomingContactId(senderMeshPublicKeyHex: senderHex) else {
            return .relayChat(contactId: relayContactId)
        }
        return .bridgeIncoming(contactId: syntheticId)
    }
}

/// In-memory registry for standalone bridge-incoming chats: which sender key each synthetic
/// contact id stands for, which relay contact to use for outbound replies and `PPXBRG1_ACK:`, the
/// reply-beacon expiry, and which message ids were relayed (for the provenance label).
public final class PopopxMeshBridgeIncomingChats: @unchecked Sendable {
    public static let shared = PopopxMeshBridgeIncomingChats()
    public static let maxRelayedIds = 1024

    private let lock = NSLock()
    private var senderByContactId: [Int64: String] = [:]
    private var relayContactByContactId: [Int64: Int64] = [:]
    private var contactByBeaconId: [String: Int64] = [:]
    private var replyBeaconExpiryByContactId: [Int64: Int64] = [:]
    private var relayedOrder: [String] = []
    private var relayedSet: Set<String> = []

    public init() {}

    @discardableResult
    public func register(senderMeshPublicKeyHex rawHex: String) -> Int64? {
        guard let contactId = PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(
            senderMeshPublicKeyHex: rawHex
        ) else { return nil }
        let hex = rawHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        lock.lock()
        senderByContactId[contactId] = hex
        lock.unlock()
        return contactId
    }

    public func isBridgeIncoming(_ contactId: Int64) -> Bool {
        let first = PopopxMeshBridgeInboundRouting.firstBridgeIncomingContactId
        let upper = first + PopopxMeshBridgeInboundRouting.bridgeIncomingContactIdSpan
        guard contactId >= first, contactId < upper else { return false }
        lock.lock()
        defer { lock.unlock() }
        return senderByContactId[contactId] != nil
    }

    public func senderHex(for contactId: Int64) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return senderByContactId[contactId]
    }

    public func recordRelayContact(contactId: Int64, relayContactId: Int64, beaconId: String? = nil) {
        guard relayContactId > 0 else { return }
        lock.lock()
        relayContactByContactId[contactId] = relayContactId
        if let beaconId, !beaconId.isEmpty {
            contactByBeaconId[beaconId] = contactId
        }
        lock.unlock()
    }

    public func relayContact(for contactId: Int64) -> Int64? {
        lock.lock()
        defer { lock.unlock() }
        return relayContactByContactId[contactId]
    }

    public func isRelayContactInUse(_ relayContactId: Int64) -> Bool {
        guard relayContactId > 0 else { return false }
        lock.lock()
        defer { lock.unlock() }
        return relayContactByContactId.values.contains(relayContactId)
    }

    public func relayContact(forBeaconId beaconId: String) -> Int64? {
        lock.lock()
        defer { lock.unlock() }
        guard let contactId = contactByBeaconId[beaconId] else { return nil }
        return relayContactByContactId[contactId]
    }

    public func recordReplyBeacon(contactId: Int64, expiresAtMs: Int64) {
        lock.lock()
        let current = replyBeaconExpiryByContactId[contactId] ?? 0
        if expiresAtMs > current {
            replyBeaconExpiryByContactId[contactId] = expiresAtMs
        }
        lock.unlock()
    }

    public func replyBeaconExpiresAtMs(contactId: Int64) -> Int64? {
        lock.lock()
        defer { lock.unlock() }
        return replyBeaconExpiryByContactId[contactId]
    }

    public func markRelayed(messageId: String) {
        let key = messageId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !key.isEmpty else { return }
        lock.lock()
        if !relayedSet.contains(key) {
            if relayedOrder.count >= Self.maxRelayedIds {
                let evicted = relayedOrder.removeFirst()
                relayedSet.remove(evicted)
            }
            relayedOrder.append(key)
            relayedSet.insert(key)
        }
        lock.unlock()
    }

    public func isRelayed(messageId: String?) -> Bool {
        guard let raw = messageId?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty
        else { return false }
        let key = raw.lowercased()
        lock.lock()
        defer { lock.unlock() }
        return relayedSet.contains(key)
    }

    public func relayedMessageIds() -> Set<String> {
        lock.lock()
        defer { lock.unlock() }
        return relayedSet
    }

    public func reset() {
        lock.lock()
        senderByContactId.removeAll()
        relayContactByContactId.removeAll()
        contactByBeaconId.removeAll()
        replyBeaconExpiryByContactId.removeAll()
        relayedOrder.removeAll()
        relayedSet.removeAll()
        lock.unlock()
    }
}

/// Cold-launch plan for the standalone bridge-incoming chats rebuilt from the synthetic ledger:
/// which sender key owns each synthetic contact, the inbound rows the timeline overlay renders, the
/// outbound replies the chat sent, and both sides merged in timestamp order.
public struct PopopxMeshBridgeIncomingChatRestore: Sendable, Equatable {
    public struct Contact: Sendable, Equatable {
        public let contactId: Int64
        public let senderMeshPublicKeyHex: String
        public let inbound: [PopopxMeshSyntheticInboxMessage]
        public let outbound: [PopopxMeshSyntheticInboxMessage]
        /// Inbound and outbound rows in the order the conversation showed them.
        public let timeline: [PopopxMeshSyntheticInboxMessage]

        public init(
            contactId: Int64,
            senderMeshPublicKeyHex: String,
            inbound: [PopopxMeshSyntheticInboxMessage],
            outbound: [PopopxMeshSyntheticInboxMessage],
            timeline: [PopopxMeshSyntheticInboxMessage]
        ) {
            self.contactId = contactId
            self.senderMeshPublicKeyHex = senderMeshPublicKeyHex
            self.inbound = inbound
            self.outbound = outbound
            self.timeline = timeline
        }
    }

    public let contacts: [Contact]

    public init(contacts: [Contact]) {
        self.contacts = contacts
    }

    public static func plan(
        messages: [PopopxMeshSyntheticInboxMessage]
    ) -> PopopxMeshBridgeIncomingChatRestore {
        let first = PopopxMeshBridgeInboundRouting.firstBridgeIncomingContactId
        let upper = first + PopopxMeshBridgeInboundRouting.bridgeIncomingContactIdSpan
        struct Group {
            var senderHex: String
            var entries: [PopopxMeshSyntheticInboxMessage]
        }
        var groups: [Int64: Group] = [:]
        var seen: Set<String> = []
        for entry in messages {
            guard let target = entry.targetContactId,
                  target >= first, target < upper,
                  let hex = entry.senderMeshPublicKeyHex,
                  PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(
                      senderMeshPublicKeyHex: hex
                  ) == target
            else { continue }
            let key = PopopxMeshSyntheticInboxStore.key(entry.messageId)
            guard !key.isEmpty, seen.insert(key).inserted else { continue }
            if groups[target] == nil {
                groups[target] = Group(senderHex: hex, entries: [])
            }
            groups[target]?.entries.append(entry)
        }
        let contacts = groups.keys.sorted().compactMap { contactId -> Contact? in
            guard let group = groups[contactId] else { return nil }
            let ordered = group.entries.sorted {
                if $0.receivedAtMs != $1.receivedAtMs { return $0.receivedAtMs < $1.receivedAtMs }
                return $0.localItemId < $1.localItemId
            }
            return Contact(
                contactId: contactId,
                senderMeshPublicKeyHex: group.senderHex,
                inbound: ordered.filter { $0.isInbound },
                outbound: ordered.filter { $0.isOutbound },
                timeline: ordered
            )
        }
        return PopopxMeshBridgeIncomingChatRestore(contacts: contacts)
    }
}
