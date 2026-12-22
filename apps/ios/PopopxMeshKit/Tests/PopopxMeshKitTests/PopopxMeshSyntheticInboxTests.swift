//
//  PopopxMeshSyntheticInboxTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Seams added after the revA16 three-device run:
//  - `openPayload` now exposes the authenticated inner sender key, so an inbound `PPXBRG1:` can be
//    attributed to the original sender's friend chat instead of the relay node's chat.
//  - the persisted synthetic-inbox ledger is reconciled back into a reloaded timeline and can be
//    promoted when a main-SMP copy with the same shared id arrives.
//  - and after the device screenshots showed that suppression never revisits a row stored before it
//    existed: one owner rule (`owner(of:)`) now holds in all three places that consult the ledger —
//    the reload overlay, the inbound merge, and the sweep over copies already in the database.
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

    @Test("inbound PPXBRG1 routes to the bound sender chat, the relay chat, or a standalone bridge chat")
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

        // An unbound sender never lands in the relay chat: it gets a standalone synthetic chat.
        let unresolved = await PopopxMeshBridgeInboundRouting.target(
            opened: opened,
            relayContactId: relayContactId,
            resolveSenderContactId: { _ in nil }
        )
        let expectedSynthetic = PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(
            senderMeshPublicKeyHex: sender.meshPublicKeyHex
        )
        #expect(expectedSynthetic != nil)
        #expect(unresolved == .bridgeIncoming(contactId: expectedSynthetic ?? -1))
        #expect(unresolved != .relayChat(contactId: relayContactId))
        #expect(unresolved.contactId != relayContactId)
        #expect(unresolved.isBridgeIncoming)
        #expect(!unresolved.isOriginalSender)

        // The synthetic id is stable per sender, positive, in the reserved range, and differs
        // between senders.
        let second = PopopxMeshIdentity.generate()
        let secondSynthetic = PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(
            senderMeshPublicKeyHex: second.meshPublicKeyHex
        )
        #expect(secondSynthetic != expectedSynthetic)
        let repeated = await PopopxMeshBridgeInboundRouting.target(
            opened: opened,
            relayContactId: 99,
            resolveSenderContactId: { _ in nil }
        )
        #expect(repeated == unresolved)
        let syntheticValue = try! #require(expectedSynthetic)
        #expect(syntheticValue >= PopopxMeshBridgeInboundRouting.firstBridgeIncomingContactId)
        #expect(syntheticValue < PopopxMeshBridgeInboundRouting.firstBridgeIncomingContactId
            + PopopxMeshBridgeInboundRouting.bridgeIncomingContactIdSpan)
        #expect(PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(senderMeshPublicKeyHex: "zz") == nil)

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

    @Test("unbound bridge sender registers a standalone chat and never touches the relay chat")
    func unboundSenderStandaloneChat() async throws {
        let registry = PopopxMeshBridgeIncomingChats()
        let sender = PopopxMeshIdentity.generate()
        let relayContactId: Int64 = 5
        let opened = PopopxMeshBridgeOpenedPayload(text: "hi", senderPublicKey: sender.publicKey)

        let target = await PopopxMeshBridgeInboundRouting.target(
            opened: opened,
            relayContactId: relayContactId,
            resolveSenderContactId: { _ in nil }
        )
        guard case let .bridgeIncoming(contactId) = target else {
            Issue.record("expected bridgeIncoming, got \(target)")
            return
        }
        #expect(!registry.isBridgeIncoming(contactId))
        #expect(registry.register(senderMeshPublicKeyHex: try #require(opened.senderMeshPublicKeyHex)) == contactId)
        #expect(registry.isBridgeIncoming(contactId))
        #expect(registry.senderHex(for: contactId) == sender.meshPublicKeyHex)
        #expect(!registry.isBridgeIncoming(relayContactId))
        #expect(!registry.isBridgeIncoming(contactId + 1))
        #expect(registry.register(senderMeshPublicKeyHex: "not-a-key") == nil)

        registry.recordRelayContact(contactId: contactId, relayContactId: relayContactId, beaconId: "beacon-standalone-0001")
        #expect(registry.relayContact(for: contactId) == relayContactId)
        #expect(registry.relayContact(forBeaconId: "beacon-standalone-0001") == relayContactId)
        #expect(registry.relayContact(forBeaconId: "beacon-unknown") == nil)
        #expect(registry.isRelayContactInUse(relayContactId))
        #expect(!registry.isRelayContactInUse(relayContactId + 1))
        #expect(!registry.isRelayContactInUse(0))
        registry.recordRelayContact(contactId: contactId, relayContactId: 0)
        #expect(registry.relayContact(for: contactId) == relayContactId)

        registry.recordReplyBeacon(contactId: contactId, expiresAtMs: 2_000)
        registry.recordReplyBeacon(contactId: contactId, expiresAtMs: 1_000)
        #expect(registry.replyBeaconExpiresAtMs(contactId: contactId) == 2_000)
        registry.recordReplyBeacon(contactId: contactId, expiresAtMs: 3_000)
        #expect(registry.replyBeaconExpiresAtMs(contactId: contactId) == 3_000)

        #expect(!registry.isRelayed(messageId: "msg-standalone-0001"))
        registry.markRelayed(messageId: "MSG-Standalone-0001 ")
        #expect(registry.isRelayed(messageId: "msg-standalone-0001"))
        #expect(registry.isRelayed(messageId: nil) == false)
        for index in 0..<PopopxMeshBridgeIncomingChats.maxRelayedIds {
            registry.markRelayed(messageId: "bulk-\(index)")
        }
        #expect(registry.relayedMessageIds().count == PopopxMeshBridgeIncomingChats.maxRelayedIds)
        #expect(!registry.isRelayed(messageId: "msg-standalone-0001"))
        #expect(registry.isRelayed(messageId: "bulk-\(PopopxMeshBridgeIncomingChats.maxRelayedIds - 1)"))

        registry.reset()
        #expect(!registry.isBridgeIncoming(contactId))
        #expect(registry.relayContact(for: contactId) == nil)
        #expect(!registry.isRelayContactInUse(relayContactId))
        #expect(registry.relayedMessageIds().isEmpty)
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
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(outcome.matched)
        #expect(outcome.shouldRemoveSyntheticRows)
        #expect(!outcome.crossContactRetained)
        #expect(!outcome.suppressDuplicateInbound)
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
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(bridgeOutcome.matched)
        #expect(!bridgeOutcome.shouldRemoveSyntheticRows)
        #expect(bridgeOutcome.crossContactRetained)
        #expect(bridgeOutcome.suppressDuplicateInbound)
        #expect(bridgeOutcome.targetContactId == targetContactId)

        let reverseOutcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: reverseId,
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(reverseOutcome.matched)
        #expect(!reverseOutcome.shouldRemoveSyntheticRows)
        #expect(reverseOutcome.crossContactRetained)
        #expect(reverseOutcome.suppressDuplicateInbound)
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

    @Test("duplicate-contact split: a PPXREV1 reply written to contact 20 survives the main SMP copy landing in contact 25")
    func duplicateContactSplitRetainsReverseReply() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-duplicate-contact-split-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sender = PopopxMeshIdentity.generate()
        let originalContactId: Int64 = 20
        let duplicateContactId: Int64 = 25
        let sharedId = "shared-split-reverse-0001"
        let localItemId: Int64 = -52

        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        // Offline PPXREV1 reply: the identity mapping writes it into contact 20 and the reverse ledger
        // records that target alongside the negative-id bubble rendered there.
        let reverseEntry = PopopxMeshReverseReceivedMessage(
            localItemId: localItemId,
            messageId: sharedId,
            packetId: sharedId,
            beaconId: "beacon-split-0001",
            text: "reply that must stay in contact 20",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 1_800_000_000_000,
            targetContactId: originalContactId
        )
        #expect(try reverseStore.append(reverseEntry))
        let initialRestore = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: try reverseStore.messages().map(PopopxMeshSyntheticInboxMessage.init),
            contactId: originalContactId,
            resolveSenderContactId: { _ in originalContactId },
            existingSharedMessageIds: []
        )
        #expect(initialRestore.map(\.messageId) == [sharedId])
        #expect(initialRestore.first?.localItemId == localItemId)

        // Network returns: the same shared_msg_id arrives over main SMP inside the duplicate contact 25.
        let resolveOwner: (PopopxMeshSyntheticInboxMessage) -> Int64? = {
            PopopxMeshSyntheticInboxReconciler.owner(of: $0, resolveSenderContactId: { _ in duplicateContactId })
        }
        let outcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: sharedId,
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: resolveOwner
        )
        #expect(outcome.matched)
        #expect(!outcome.shouldRemoveSyntheticRows, "the contact-20 bubble must never be replaced by a cross-contact copy")
        #expect(outcome.crossContactRetained)
        #expect(outcome.suppressDuplicateInbound, "the contact-25 copy must be suppressed as a duplicate")
        #expect(outcome.targetContactId == originalContactId)
        #expect(try reverseStore.messages().map(\.messageId) == [sharedId], "the contact-20 ledger entry stays")
        #expect(try syntheticStore.messages().isEmpty)

        // Contact 25 never gets the row: nothing to restore there, and the sweep names the inbound copy
        // so the database row is hidden or deleted instead of splitting the conversation.
        let entries = try reverseStore.messages().map(PopopxMeshSyntheticInboxMessage.init)
        let duplicateRestore = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: entries,
            contactId: duplicateContactId,
            resolveSenderContactId: { _ in duplicateContactId },
            existingSharedMessageIds: []
        )
        #expect(duplicateRestore.isEmpty)
        let copies = PopopxMeshSyntheticInboxReconciler.crossContactCopies(
            messages: entries,
            contactId: duplicateContactId,
            resolveOwner: resolveOwner,
            loadedSharedMessageIds: [sharedId]
        )
        #expect(copies == [sharedId])

        // Reload / cold start: the persisted reverse ledger still restores the bubble in contact 20 only.
        let reopenedReverse = PopopxMeshReverseInboxStore(fileURL: reverseStore.fileURL)
        let persistedReverse = try reopenedReverse.messages()
        #expect(persistedReverse.map(\.messageId) == [sharedId])
        #expect(persistedReverse.first?.targetContactId == originalContactId)
        #expect(persistedReverse.first?.localItemId == localItemId)
        let reloadedRestore = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: persistedReverse.map(PopopxMeshSyntheticInboxMessage.init),
            contactId: originalContactId,
            resolveSenderContactId: { _ in duplicateContactId },
            existingSharedMessageIds: []
        )
        #expect(reloadedRestore.map(\.messageId) == [sharedId])
        #expect(reloadedRestore.first?.localItemId == localItemId)
        #expect(reloadedRestore.first?.targetContactId == originalContactId)
    }

    @Test("undecoded mesh carrier text is filtered by prefix, never shown as a chat bubble")
    func carrierPrefixesAreFiltered() {
        // The literals are pinned on purpose: a renamed prefix that stops matching would silently
        // surface a cipher envelope as a chat message, which is the leak this filter exists to stop.
        #expect(PopopxMeshBridgeCarrier.wirePrefix == "PPXBRG1:")
        #expect(PopopxMeshBridgeDeliveryAck.wirePrefix == "PPXBRG1_ACK:")
        #expect(PopopxMeshReverseCarrier.wirePrefix == "PPXREV1:")
        #expect(PopopxMeshReverseBeaconRegistration.wirePrefix == "PPXREV1_REG:")
        #expect(PopopxMeshReverseBeaconNack.wirePrefix == "PPXREV1_REG_NACK:")
        #expect(PopopxMeshReverseAck.wirePrefix == "PPXREV1_ACK:")

        let carriers = [
            "PPXBRG1: v1=1 nonce=AAAAAAAAAAAAAAAA msg=AAAA",
            "PPXBRG1_ACK: acked_message_id=AAAA",
            "PPXREV1: beacon=23ebddcf payload=AAAA",
            "PPXREV1_REG: beacon=23ebddcf hops=0",
            "PPXREV1_ACK: msg=AAAA",
            PopopxMeshControlFrame.reverseBeaconNackPrefix + " e30",
            PopopxMeshControlFrame.pairingRequestPrefix + " x",
            PopopxMeshControlFrame.pairingAckPrefix + " x",
            PopopxMeshControlFrame.deliveryAckPrefix + " x",
            PopopxMeshControlFrame.bridgedAckPrefix + " x"
        ]
        for carrier in carriers {
            #expect(PopopxMeshWireText.isCarrierText(carrier), "leaked carrier: \(carrier.prefix(16))")
            // leading and trailing whitespace must not smuggle a carrier past the filter
            #expect(PopopxMeshWireText.isCarrierText("  \(carrier)  \n"))
        }

        // Negative controls: an ordinary reply that merely mentions a prefix, and empty text. Neither
        // may be suppressed, or the filter would eat the user's messages.
        #expect(!PopopxMeshWireText.isCarrierText("the bridge prefix is PPXBRG1: by the way"))
        #expect(!PopopxMeshWireText.isCarrierText("see you at 5"))
        #expect(!PopopxMeshWireText.isCarrierText(""))
        #expect(!PopopxMeshWireText.isCarrierText("   "))
    }

    @Test("reload sweep names the already-stored copies without touching the chat that owns the row")
    func crossContactCopiesSweep() {
        let friend = PopopxMeshIdentity.generate()
        let stranger = PopopxMeshIdentity.generate()
        let friendContactId: Int64 = 20
        let duplicateContactId: Int64 = 33
        let deletedContactId: Int64 = 77
        let liveContacts: Set<Int64> = [friendContactId, duplicateContactId]
        func entry(
            _ id: String,
            target: Int64?,
            from sender: PopopxMeshIdentity,
            local: Int64
        ) -> PopopxMeshSyntheticInboxMessage {
            PopopxMeshSyntheticInboxMessage(
                localItemId: local,
                messageId: id,
                text: "text-\(id)",
                senderPublicKey: sender.publicKey,
                receivedAtMs: local * -100,
                targetContactId: target
            )
        }
        let resolveOwner: (PopopxMeshSyntheticInboxMessage) -> Int64? = { message in
            guard let owner = PopopxMeshSyntheticInboxReconciler.owner(
                of: message,
                resolveSenderContactId: { $0 == friend.meshPublicKeyHex ? friendContactId : nil }
            ) else { return nil }
            // A contact the user deleted has no bubble left to protect: hiding the copy there would
            // take the message out of the app entirely.
            return liveContacts.contains(owner) ? owner : nil
        }
        let entries = [
            entry("own-row", target: duplicateContactId, from: friend, local: -1),
            entry("cross-row", target: friendContactId, from: friend, local: -2),
            entry("legacy-row", target: nil, from: friend, local: -3),
            entry("unbound-row", target: nil, from: stranger, local: -4),
            entry("dead-row", target: deletedContactId, from: friend, local: -5),
            entry("not-loaded", target: friendContactId, from: friend, local: -6)
        ]
        let copies = PopopxMeshSyntheticInboxReconciler.crossContactCopies(
            messages: entries,
            contactId: duplicateContactId,
            resolveOwner: resolveOwner,
            // raw ids on the way in: the ledger keys are case- and whitespace-insensitive
            loadedSharedMessageIds: ["Own-Row", " CROSS-ROW ", "legacy-row", "unbound-row", "dead-row", "plain-row"]
        )
        #expect(copies == ["cross-row", "legacy-row"])

        // Nothing loaded means nothing to sweep, however many entries the ledger holds.
        #expect(PopopxMeshSyntheticInboxReconciler.crossContactCopies(
            messages: entries,
            contactId: duplicateContactId,
            resolveOwner: resolveOwner,
            loadedSharedMessageIds: []
        ).isEmpty)
    }

    @Test("a legacy entry with no recorded target keeps its chat when a copy lands elsewhere")
    func mergeResolvesLegacySenderKey() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-synthetic-legacy-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let friend = PopopxMeshIdentity.generate()
        let friendContactId: Int64 = 20
        let duplicateContactId: Int64 = 33
        let legacyId = "shared-legacy-owner-0001"
        let storedId = "shared-stored-owner-0001"
        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        func entry(_ id: String, target: Int64?) -> PopopxMeshSyntheticInboxMessage {
            PopopxMeshSyntheticInboxMessage(
                localItemId: -31,
                messageId: id,
                text: "reply in the friend chat",
                senderPublicKey: friend.publicKey,
                receivedAtMs: 1_800_000_000_000,
                targetContactId: target
            )
        }
        #expect(try syntheticStore.append(entry(legacyId, target: nil)))
        #expect(try syntheticStore.append(entry(storedId, target: friendContactId)))
        let senderKeyOwner: (PopopxMeshSyntheticInboxMessage) -> Int64? = {
            PopopxMeshSyntheticInboxReconciler.owner(of: $0, resolveSenderContactId: { hex in
                hex == friend.meshPublicKeyHex ? friendContactId : nil
            })
        }

        let unified = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: legacyId,
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: senderKeyOwner
        )
        #expect(unified.matched)
        #expect(unified.suppressDuplicateInbound)
        #expect(unified.crossContactRetained)
        #expect(unified.targetContactId == friendContactId)
        #expect(syntheticStore.contains(messageId: legacyId), "the friend chat keeps its bubble and its ledger entry")

        // The stored-target-only rule the merge used before: no owner, so the copy promotes the entry
        // and the reply moves out of the chat the user read it in. Pinned to show what the closure buys.
        let targetOnly = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: legacyId,
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(targetOnly.matched)
        #expect(!targetOnly.suppressDuplicateInbound)
        #expect(targetOnly.shouldRemoveSyntheticRows)

        let stored = PopopxMeshSyntheticInboxStore(fileURL: syntheticStore.fileURL)
        #expect(!stored.contains(messageId: legacyId), "the weaker rule dropped the entry it could not attribute")

        // An unresolvable sender key stays conservative: the copy is the only rendering there is.
        let stranger = PopopxMeshIdentity.generate()
        let unbound = PopopxMeshSyntheticInboxMessage(
            localItemId: -32,
            messageId: "shared-unbound-0001",
            text: "reply from a key this device never bound",
            senderPublicKey: stranger.publicKey,
            receivedAtMs: 1_800_000_000_000
        )
        #expect(try syntheticStore.append(unbound))
        let unresolved = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: "shared-unbound-0001",
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: senderKeyOwner
        )
        #expect(unresolved.matched)
        #expect(!unresolved.suppressDuplicateInbound)
        #expect(unresolved.targetContactId == nil)
    }

    @Test("a synthetic row is only rendered when the ledger actually holds it")
    func journalledReflectsTheLedger() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-synthetic-journal-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sender = PopopxMeshIdentity.generate()
        func entry(_ id: String) -> PopopxMeshSyntheticInboxMessage {
            PopopxMeshSyntheticInboxMessage(
                localItemId: -41,
                messageId: id,
                text: "text-\(id)",
                senderPublicKey: sender.publicKey,
                receivedAtMs: 1_800_000_000_000,
                targetContactId: 20
            )
        }
        let store = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        #expect(PopopxMeshSyntheticInboxJournal.journalled(entry("journal-1"), in: store))
        #expect(try store.messages().map(\.messageId) == ["journal-1"])

        // A repeat delivery is already journalled: `append` answers false there without meaning failure.
        #expect(PopopxMeshSyntheticInboxJournal.journalled(entry("JOURNAL-1"), in: store))
        #expect(try store.messages().count == 1)

        // An id the ledger cannot key has nothing to restore the row from.
        #expect(!PopopxMeshSyntheticInboxJournal.journalled(entry("   "), in: store))

        // An unwritable ledger must not let the caller draw a bubble nothing can bring back.
        let blocker = directory.appendingPathComponent("blocker")
        try Data("not a directory".utf8).write(to: blocker)
        let unwritable = PopopxMeshSyntheticInboxStore(
            fileURL: blocker.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        #expect(!PopopxMeshSyntheticInboxJournal.journalled(entry("journal-2"), in: unwritable))
        #expect(try unwritable.messages().isEmpty)
    }
}

@Suite("PopopxMeshOptimisticOutbox")
struct PopopxMeshOptimisticOutboxTests {

    private func makeOutbox(
        name: String,
        maxCount: Int = PopopxMeshOptimisticOutbox.defaultMaxCount,
        maxAgeSeconds: TimeInterval = PopopxMeshOptimisticOutbox.defaultMaxAgeSeconds
    ) throws -> PopopxMeshOptimisticOutbox {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-outbox-\(UUID().uuidString)", isDirectory: true)
        return PopopxMeshOptimisticOutbox(
            fileURL: directory.appendingPathComponent(PopopxMeshOptimisticOutbox.fileName),
            maxCount: maxCount,
            maxAgeSeconds: maxAgeSeconds
        )
    }

    private func entry(_ messageId: String, contactId: Int64 = 20, createdAtMs: Int64) -> PopopxMeshOptimisticEntry {
        PopopxMeshOptimisticEntry(
            messageId: messageId,
            contactId: contactId,
            text: "text of \(messageId)",
            localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: createdAtMs, tail: messageId.count),
            createdAtMs: createdAtMs,
            updatedAtMs: createdAtMs
        )
    }

    @Test("appending one send twice keeps one entry, and the phase only moves forward")
    func appendIsIdempotentAndPhaseMonotonic() throws {
        let outbox = try makeOutbox(name: "idempotent")
        defer { try? FileManager.default.removeItem(at: outbox.fileURL.deletingLastPathComponent()) }
        let base: Int64 = 1_700_000_000_000

        #expect(try outbox.append(entry("dup-1", createdAtMs: base), nowMs: base))
        #expect(try !outbox.append(entry("dup-1", createdAtMs: base), nowMs: base), "a retry is the same bubble")
        #expect(try outbox.entries(nowMs: base).count == 1)

        // the ledger survives a reopen with the same row id, so a reload shows the same bubble
        let reopened = PopopxMeshOptimisticOutbox(fileURL: outbox.fileURL)
        #expect(try reopened.entries(nowMs: base).first?.localItemId
                == outbox.entries(nowMs: base).first?.localItemId)

        #expect(try outbox.note(.queued, messageId: "dup-1", nowMs: base) == false, "a new entry starts queued")
        #expect(try outbox.note(.sent, messageId: "dup-1", nowMs: base + 1))
        #expect(try !outbox.note(.queued, messageId: "dup-1", nowMs: base + 2),
                "a channel that took the message is not un-accepted by a later queue write")
        #expect(try outbox.entries(nowMs: base + 2).first?.phase == .sent)
        #expect(try outbox.note(.delivered, messageId: "dup-1", nowMs: base + 3))
        #expect(try !outbox.note(.sent, messageId: "dup-1", nowMs: base + 4),
                "a receipt is never taken back")
        #expect(try !outbox.note(.queued, messageId: "dup-1", nowMs: base + 4))
        #expect(try outbox.entries(nowMs: base + 4).first?.phase == .delivered)
        #expect(try outbox.remove(messageId: "dup-1"))
        #expect(!outbox.contains(messageId: "dup-1"))
        #expect(try !outbox.remove(messageId: "dup-1"))
    }

    @Test("a ledger file written before the phase split decodes carried as sent")
    func legacyCarriedPhaseDecodesAsSent() throws {
        let outbox = try makeOutbox(name: "legacy-carried")
        defer { try? FileManager.default.removeItem(at: outbox.fileURL.deletingLastPathComponent()) }
        try FileManager.default.createDirectory(
            at: outbox.fileURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        let legacy = #"{"schemaVersion":1,"entries":[{"messageId":"legacy-1","contactId":20,"text":"old row","localItemId":-1,"createdAtMs":1000,"phase":"carried","updatedAtMs":1000}]}"#
        try Data(legacy.utf8).write(to: outbox.fileURL)
        #expect(try outbox.entries(nowMs: 1_001).first?.phase == .sent)
        #expect(try outbox.note(.delivered, messageId: "legacy-1", nowMs: 1_002))
        #expect(try outbox.entries(nowMs: 1_002).first?.phase == .delivered)
    }

    @Test("entries expire and the ledger is capped, oldest first")
    func entriesExpireAndCap() throws {
        let outbox = try makeOutbox(name: "bounds", maxCount: 3, maxAgeSeconds: 60)
        defer { try? FileManager.default.removeItem(at: outbox.fileURL.deletingLastPathComponent()) }
        let base: Int64 = 1_700_000_000_000
        for i in 0 ..< 5 {
            #expect(try outbox.append(entry("cap-\(i)", createdAtMs: base + Int64(i)), nowMs: base + Int64(i)))
        }
        let kept = try outbox.entries(nowMs: base + 5)
        #expect(kept.map(\.messageId) == ["cap-2", "cap-3", "cap-4"], "the oldest sends are the ones dropped")

        // An entry older than the horizon has no honest state left to show.
        let fresh = try makeOutbox(name: "age", maxAgeSeconds: 60)
        defer { try? FileManager.default.removeItem(at: fresh.fileURL.deletingLastPathComponent()) }
        _ = try fresh.append(entry("old-1", createdAtMs: base), nowMs: base)
        #expect(fresh.contains(messageId: "old-1"))
        #expect(try fresh.entries(nowMs: base + 61_000).isEmpty)
    }

    @Test("restore shows only the chat's own sends that still have no database row")
    func pendingRestoreSkipsSettledSends() throws {
        let outbox = try makeOutbox(name: "restore")
        defer { try? FileManager.default.removeItem(at: outbox.fileURL.deletingLastPathComponent()) }
        let base: Int64 = 1_700_000_000_000
        _ = try outbox.append(entry("late", contactId: 20, createdAtMs: base), nowMs: base)
        _ = try outbox.append(entry("settled", contactId: 20, createdAtMs: base + 1), nowMs: base + 1)
        _ = try outbox.append(entry("other-chat", contactId: 21, createdAtMs: base + 2), nowMs: base + 2)
        // an id the database already has must not be drawn a second time
        _ = try outbox.append(entry("dup-row", contactId: 20, createdAtMs: base + 3), nowMs: base + 3)

        let pending = PopopxMeshOptimisticOutboxReconciler.pendingRestore(
            entries: try outbox.entries(nowMs: base + 10),
            contactId: 20,
            existingSharedMessageIds: ["SETTLED"]
        )
        #expect(pending.map(\.messageId) == ["late", "dup-row"], "oldest first, this chat only")
        #expect(pending.allSatisfy { $0.localItemId < 0 }, "an optimistic send never takes a database row id")
        // the key is case- and whitespace-insensitive, exactly like the inbound ledger
        let withRaw = PopopxMeshOptimisticOutboxReconciler.pendingRestore(
            entries: try outbox.entries(nowMs: base + 10),
            contactId: 20,
            existingSharedMessageIds: ["  settled  "]
        )
        #expect(withRaw.map(\.messageId) == ["late", "dup-row"])
    }

    @Test("optimistic row ids cannot collide with inbound synthetic row ids")
    func rowIdsStayInTheirOwnBand() {
        let createdAtMs: Int64 = 1_700_000_000_000
        let outbound = (0 ..< 1_000).map {
            PopopxMeshOptimisticEntry.localItemId(createdAtMs: createdAtMs, tail: $0)
        }
        let inbound = (0 ..< 1_000).map { createdAtMs * -1_000 - Int64($0) }
        #expect(Set(outbound).count == 1_000, "one id per tail, no repeats")
        #expect(outbound.allSatisfy { $0 < 0 })
        // The inbound band is [-ts*1000-999, -ts*1000]; the outbound band sits directly below it, so a
        // reply and the send it answers can never be handed the same row id.
        #expect(Set(outbound).isDisjoint(with: Set(inbound)))
        #expect(outbound.min()! == createdAtMs * -1_000 - 1_999)
        #expect(outbound.max()! == createdAtMs * -1_000 - 1_000)
        // a tail outside the band is folded back in rather than escaping it
        #expect(PopopxMeshOptimisticEntry.localItemId(createdAtMs: createdAtMs, tail: 1_500)
                == PopopxMeshOptimisticEntry.localItemId(createdAtMs: createdAtMs, tail: 500))
        #expect(PopopxMeshOptimisticEntry.localItemId(createdAtMs: createdAtMs, tail: -7)
                == PopopxMeshOptimisticEntry.localItemId(createdAtMs: createdAtMs, tail: 7))
    }
}
