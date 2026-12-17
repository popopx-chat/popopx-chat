//
//  PopopxMeshSyntheticInboxTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Two seams added after the revA16 three-device run:
//  - `openPayload` now exposes the authenticated inner sender key, so an inbound `PPXBRG1:` can be
//    attributed to the original sender's friend chat instead of the relay node's chat.
//  - the persisted synthetic-inbox ledger is reconciled back into a reloaded timeline and can be
//    promoted when a main-SMP copy with the same shared id arrives.
//

import Foundation
@testable import PopopxMeshKit
import Testing

@Suite("PopopxMeshSyntheticInbox")
struct PopopxMeshSyntheticInboxTests {

    private func beacon(id: String, island: PopopxMeshIdentity) throws -> PopopxMeshReplyBeacon {
        try #require(PopopxMeshReplyBeacon(
            beaconId: id,
            relayAddress: "smp://relay.example.invalid",
            queueId: "island-queue",
            islandPublicKey: island.publicKey,
            expiresAt: PopopxMeshReverseClock.millis(
                .now.addingTimeInterval(TimeInterval(PopopxMeshReverseLimits.defaultTTLSeconds))
            )
        ))
    }

    @Test("openPayload exposes the authenticated inner sender key for both beacon and legacy payloads")
    func openPayloadExposesSender() throws {
        let sender = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let other = PopopxMeshIdentity.generate()
        let sendBeacon = try beacon(id: "beacon-sender-0001", island: sender)
        let messageId = "msg-sender-0001"

        let sealed = try #require(PopopxMeshBridgeCrypto.sealPayload(
            messageId: messageId,
            text: "hello from the island",
            replyBeacon: sendBeacon,
            sender: sender,
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex
        ))
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: sealed,
            messageId: messageId,
            recipient: recipient
        ))
        #expect(opened.text == "hello from the island")
        #expect(opened.replyBeacon == sendBeacon)
        #expect(opened.senderPublicKey == sender.publicKey)
        #expect(opened.senderMeshPublicKeyHex == sender.meshPublicKeyHex)

        // The envelope opened by a different recipient must not reveal anything.
        #expect(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: sealed,
            messageId: messageId,
            recipient: other
        ) == nil)

        let legacy = try #require(PopopxMeshBridgeCrypto.seal(
            messageId: messageId,
            text: "plain inner",
            sender: sender,
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex
        ))
        #expect(PopopxMeshBridgeCrypto.open(
            ciphertext: legacy,
            messageId: messageId,
            recipient: recipient
        ) == "plain inner")
        let legacyOpened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: legacy,
            messageId: messageId,
            recipient: recipient
        ))
        #expect(legacyOpened.text == "plain inner")
        #expect(legacyOpened.replyBeacon == nil)
        #expect(legacyOpened.senderPublicKey == sender.publicKey)
        #expect(legacyOpened.senderMeshPublicKeyHex == sender.meshPublicKeyHex)

        // `parseInnerPayload` alone has no envelope and therefore no sender key.
        let parsed = try #require(PopopxMeshBridgeCrypto.parseInnerPayload("plain inner"))
        #expect(parsed.senderPublicKey == nil)
        #expect(parsed.senderMeshPublicKeyHex == nil)
        // Malformed sender key lengths are never exposed as hex.
        let malformed = PopopxMeshBridgeOpenedPayload(text: "x", senderPublicKey: Data([1, 2, 3]))
        #expect(malformed.senderMeshPublicKeyHex == nil)
    }

    @Test("inbound PPXBRG1 routes to the bound original sender chat and falls back to the relay chat")
    func inboundRouting() async {
        let sender = PopopxMeshIdentity.generate()
        let opened = PopopxMeshBridgeOpenedPayload(text: "hi", senderPublicKey: sender.publicKey)
        let relayContactId: Int64 = 12
        let senderContactId: Int64 = 20

        let routed = await PopopxMeshBridgeInboundRouting.target(
            opened: opened,
            relayContactId: relayContactId,
            resolveSenderContactId: { hex in
                hex == sender.meshPublicKeyHex ? senderContactId : nil
            }
        )
        #expect(routed == .originalSender(contactId: senderContactId))
        #expect(routed.contactId == senderContactId)
        #expect(routed.isOriginalSender)

        // A carrier from the relay contact itself stays where it arrived.
        let same = await PopopxMeshBridgeInboundRouting.target(
            opened: opened,
            relayContactId: senderContactId,
            resolveSenderContactId: { _ in senderContactId }
        )
        #expect(same == .relayChat(contactId: senderContactId))
        #expect(!same.isOriginalSender)

        // An unbound sender keeps the existing relay-chat behaviour.
        let unresolved = await PopopxMeshBridgeInboundRouting.target(
            opened: opened,
            relayContactId: relayContactId,
            resolveSenderContactId: { _ in nil }
        )
        #expect(unresolved == .relayChat(contactId: relayContactId))

        // A payload without a sender key never calls the resolver.
        let noSender = PopopxMeshBridgeOpenedPayload(text: "legacy")
        let fallback = await PopopxMeshBridgeInboundRouting.target(
            opened: noSender,
            relayContactId: relayContactId,
            resolveSenderContactId: { _ in
                Issue.record("resolver must not run without a sender key")
                return senderContactId
            }
        )
        #expect(fallback == .relayChat(contactId: relayContactId))

        let malformed = PopopxMeshBridgeOpenedPayload(text: "bad", senderPublicKey: Data([1, 2, 3]))
        let bad = await PopopxMeshBridgeInboundRouting.target(
            opened: malformed,
            relayContactId: relayContactId,
            resolveSenderContactId: { _ in senderContactId }
        )
        #expect(bad == .relayChat(contactId: relayContactId))
    }

    @Test("synthetic inbox store persists, dedups and removes by shared id across reload")
    func storePersistence() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-synthetic-inbox-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        let sender = PopopxMeshIdentity.generate()
        func message(_ id: String, _ localItemId: Int64, ts: Int64) -> PopopxMeshSyntheticInboxMessage {
            PopopxMeshSyntheticInboxMessage(
                localItemId: localItemId,
                messageId: id,
                text: "text-\(id)",
                senderPublicKey: sender.publicKey,
                receivedAtMs: ts
            )
        }

        let store = PopopxMeshSyntheticInboxStore(fileURL: url, maxCount: 2)
        #expect(try store.append(message("id-1", -1, ts: 100)))
        #expect(try store.append(message("ID-1", -9, ts: 101)) == false)
        #expect(store.contains(messageId: "Id-1"))
        #expect(try store.append(message("id-2", -2, ts: 200)))
        #expect(try store.append(message("id-3", -3, ts: 300)))

        let reopened = PopopxMeshSyntheticInboxStore(fileURL: url, maxCount: 2)
        let loaded = try reopened.messages()
        #expect(loaded.map(\.messageId) == ["id-2", "id-3"])
        #expect(loaded.first?.senderMeshPublicKeyHex == sender.meshPublicKeyHex)
        #expect(reopened.contains(messageId: "ID-2"))
        #expect(try reopened.remove(messageId: "id-2"))
        #expect(try reopened.remove(messageId: "id-2") == false)
        #expect(try reopened.messages().map(\.messageId) == ["id-3"])
    }

    @Test("reverse inbox store matches shared ids case-insensitively and removes promoted entries")
    func reverseStoreRemove() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-reverse-inbox-remove-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        let sender = PopopxMeshIdentity.generate()
        let store = PopopxMeshReverseInboxStore(fileURL: url)
        let message = PopopxMeshReverseReceivedMessage(
            localItemId: -11,
            messageId: "shared-Reverse-1",
            packetId: "shared-Reverse-1",
            beaconId: "beacon-reverse-0001",
            text: "reply",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 1_800_000_000_000
        )
        #expect(try store.append(message))
        #expect(store.contains(messageId: "shared-reverse-1"))
        #expect(try store.remove(messageId: "SHARED-REVERSE-1"))
        #expect(!store.contains(messageId: "shared-Reverse-1"))
        #expect(try store.messages().isEmpty)
    }

    @Test("reconciler restores only missing entries addressed to the contact in chronological order")
    func reconcilerRestoresMissing() throws {
        let friend = PopopxMeshIdentity.generate()
        let other = PopopxMeshIdentity.generate()
        let contactId: Int64 = 20
        let otherContactId: Int64 = 33
        func message(
            _ id: String,
            local: Int64,
            ts: Int64,
            from sender: PopopxMeshIdentity
        ) -> PopopxMeshSyntheticInboxMessage {
            PopopxMeshSyntheticInboxMessage(
                localItemId: local,
                messageId: id,
                text: "text-\(id)",
                senderPublicKey: sender.publicKey,
                receivedAtMs: ts
            )
        }
        let resolver: [String: Int64] = [
            friend.meshPublicKeyHex: contactId,
            other.meshPublicKeyHex: otherContactId,
        ]
        let messages = [
            message("shared-new", local: -3, ts: 300, from: friend),
            message("shared-present", local: -2, ts: 200, from: friend),
            message("shared-old", local: -1, ts: 100, from: friend),
            message("shared-other", local: -4, ts: 400, from: other),
            message("SHARED-NEW", local: -5, ts: 350, from: friend),
        ]
        let restored = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: messages,
            contactId: contactId,
            resolveSenderContactId: { resolver[$0] },
            existingSharedMessageIds: ["shared-present"]
        )
        #expect(restored.map(\.messageId) == ["shared-old", "shared-new"])
        #expect(restored.map(\.localItemId) == [-1, -3])

        // A reverse-inbox message adapts to the same ledger entry shape.
        let reverse = PopopxMeshReverseReceivedMessage(
            localItemId: -7,
            messageId: "shared-reverse",
            packetId: "p",
            beaconId: "b",
            text: "reply",
            senderPublicKey: friend.publicKey,
            receivedAtMs: 50
        )
        let entry = PopopxMeshSyntheticInboxMessage(reverse)
        #expect(entry.messageId == "shared-reverse")
        #expect(entry.text == "reply")
        #expect(entry.senderMeshPublicKeyHex == friend.meshPublicKeyHex)
        let combined = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: [entry],
            contactId: contactId,
            resolveSenderContactId: { resolver[$0] },
            existingSharedMessageIds: []
        )
        #expect(combined.map(\.messageId) == ["shared-reverse"])
        let otherChat = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: [entry],
            contactId: otherContactId,
            resolveSenderContactId: { resolver[$0] },
            existingSharedMessageIds: []
        )
        #expect(otherChat.isEmpty)
    }

    @Test("same-contact main SMP copy removes the synthetic ledger entries and lets the database row take over")
    func sameContactMainCopyPromotesSyntheticEntry() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-synthetic-same-contact-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sender = PopopxMeshIdentity.generate()
        let contactId: Int64 = 20
        let messageId = "shared-same-contact-0001"

        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        let synthetic = PopopxMeshSyntheticInboxMessage(
            localItemId: -11,
            messageId: messageId,
            text: "same chat reply",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 100,
            targetContactId: contactId
        )
        let reverse = PopopxMeshReverseReceivedMessage(
            localItemId: -12,
            messageId: messageId,
            packetId: "packet-same",
            beaconId: "beacon-same-0001",
            text: "same chat reply",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 100,
            targetContactId: contactId
        )
        #expect(try syntheticStore.append(synthetic))
        #expect(try reverseStore.append(reverse))

        let outcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: messageId,
            inboundContactId: contactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore
        )
        #expect(outcome.matched)
        #expect(outcome.shouldRemoveSyntheticRows)
        #expect(!outcome.crossContactRetained)
        #expect(outcome.targetContactId == contactId)

        let reopenedSynthetic = PopopxMeshSyntheticInboxStore(fileURL: syntheticStore.fileURL)
        let reopenedReverse = PopopxMeshReverseInboxStore(fileURL: reverseStore.fileURL)
        let persistedSynthetic = try reopenedSynthetic.messages()
        let persistedReverse = try reopenedReverse.messages()
        #expect(persistedSynthetic.isEmpty)
        #expect(!reopenedSynthetic.contains(messageId: messageId))
        #expect(persistedReverse.isEmpty)
        #expect(!reopenedReverse.contains(messageId: messageId))

        let restored = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: persistedReverse.map(PopopxMeshSyntheticInboxMessage.init) + persistedSynthetic,
            contactId: contactId,
            resolveSenderContactId: { _ in contactId },
            existingSharedMessageIds: [messageId]
        )
        #expect(restored.isEmpty)
    }

    @Test("cross-contact main SMP copy retains the original chat's synthetic bubble across reload")
    func crossContactMainCopyRetainsSyntheticBubble() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-synthetic-cross-contact-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sender = PopopxMeshIdentity.generate()
        let targetContactId: Int64 = 20
        let duplicateContactId: Int64 = 33
        let syntheticId = "shared-cross-synthetic-0001"
        let reverseId = "shared-cross-reverse-0001"

        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        let bridgeEntry = PopopxMeshSyntheticInboxMessage(
            localItemId: -21,
            messageId: syntheticId,
            text: "bridge reply",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 200,
            targetContactId: targetContactId
        )
        let reverseEntry = PopopxMeshReverseReceivedMessage(
            localItemId: -22,
            messageId: reverseId,
            packetId: "packet-cross",
            beaconId: "beacon-cross-0001",
            text: "reverse reply",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 100,
            targetContactId: targetContactId
        )
        #expect(try syntheticStore.append(bridgeEntry))
        #expect(try reverseStore.append(reverseEntry))

        let bridgeOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: syntheticId,
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore
        )
        #expect(bridgeOutcome.matched)
        #expect(!bridgeOutcome.shouldRemoveSyntheticRows)
        #expect(bridgeOutcome.crossContactRetained)
        #expect(bridgeOutcome.targetContactId == targetContactId)

        let reverseOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: reverseId,
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore
        )
        #expect(reverseOutcome.matched)
        #expect(!reverseOutcome.shouldRemoveSyntheticRows)
        #expect(reverseOutcome.crossContactRetained)
        #expect(reverseOutcome.targetContactId == targetContactId)

        let reopenedSynthetic = PopopxMeshSyntheticInboxStore(fileURL: syntheticStore.fileURL)
        let reopenedReverse = PopopxMeshReverseInboxStore(fileURL: reverseStore.fileURL)
        let persistedSynthetic = try reopenedSynthetic.messages()
        let persistedReverse = try reopenedReverse.messages()
        #expect(persistedSynthetic.map(\.messageId) == [syntheticId])
        #expect(persistedSynthetic.first?.targetContactId == targetContactId)
        #expect(persistedReverse.map(\.messageId) == [reverseId])
        #expect(persistedReverse.first?.targetContactId == targetContactId)

        let entries = persistedReverse.map(PopopxMeshSyntheticInboxMessage.init) + persistedSynthetic
        let restored = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: entries,
            contactId: targetContactId,
            resolveSenderContactId: { _ in duplicateContactId },
            existingSharedMessageIds: []
        )
        #expect(restored.map(\.messageId) == [reverseId, syntheticId])
        #expect(restored.allSatisfy { $0.targetContactId == targetContactId })
        let duplicateChat = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: entries,
            contactId: duplicateContactId,
            resolveSenderContactId: { _ in targetContactId },
            existingSharedMessageIds: [reverseId, syntheticId]
        )
        #expect(duplicateChat.isEmpty)
    }
}
