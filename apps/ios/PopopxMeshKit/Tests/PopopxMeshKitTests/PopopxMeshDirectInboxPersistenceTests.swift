//
//  PopopxMeshDirectInboxPersistenceTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  D2 and the dual-channel scenarios the direct-BLE path now depends on: an encrypted direct
//  message from a bound friend must land in the persisted synthetic inbox (so a cold restart
//  keeps the bubble), the same id arriving over the radio twice or later over the SMP server
//  must collapse to one row, and a duplicate contact's copy must neither evict the original
//  bubble nor show a second one.
//

import Foundation
import Testing

@testable import PopopxMeshKit

private func makeScratchDirectory(_ label: String) -> URL {
    FileManager.default.temporaryDirectory
        .appendingPathComponent("popopx-\(label)-\(UUID().uuidString)", isDirectory: true)
}

@Suite("PopopxMesh direct inbound persistence and dual-channel dedup")
struct PopopxMeshDirectInboxPersistenceTests {

    private func directEntry(
        peer: PopopxMeshIdentity,
        contactId: Int64,
        messageId: String,
        localItemId: Int64,
        receivedAtMs: Int64,
        text: String = "offline hello"
    ) -> PopopxMeshSyntheticInboxMessage {
        PopopxMeshSyntheticInboxMessage(
            localItemId: localItemId,
            messageId: messageId,
            text: text,
            senderPublicKey: peer.publicKey,
            receivedAtMs: receivedAtMs,
            targetContactId: contactId
        )
    }

    // MARK: - D2: direct BLE inbound persists

    @Test("a direct BLE inbound text journals once and survives a cold reload")
    func directInboundSurvivesColdReload() throws {
        let directory = makeScratchDirectory("direct-inbox-cold")
        defer { try? FileManager.default.removeItem(at: directory) }
        let peer = PopopxMeshIdentity.generate()
        let contactId: Int64 = 20
        let sharedId = "shared-direct-ble-0001"
        let url = directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        let store = PopopxMeshSyntheticInboxStore(fileURL: url)
        let entry = directEntry(
            peer: peer,
            contactId: contactId,
            messageId: sharedId,
            localItemId: -1_800_000_000_000_100,
            receivedAtMs: 1_800_000_000_000
        )
        #expect(PopopxMeshSyntheticInboxJournal.journalled(entry, in: store))

        // The same encrypted packet decrypted twice (mesh duplicate) must not add a second row.
        let duplicate = directEntry(
            peer: peer,
            contactId: contactId,
            messageId: sharedId.uppercased(),
            localItemId: -1_800_000_000_500_200,
            receivedAtMs: 1_800_000_000_500
        )
        #expect(PopopxMeshSyntheticInboxJournal.journalled(duplicate, in: store))

        // Cold restart: a fresh store instance reads the same ledger file.
        let reopened = PopopxMeshSyntheticInboxStore(fileURL: url)
        let loaded = try reopened.messages()
        #expect(loaded == [entry])
        #expect(loaded.first?.senderMeshPublicKeyHex == peer.meshPublicKeyHex)
        #expect(loaded.first?.targetContactId == contactId)
        #expect(loaded.first?.text == "offline hello")

        // The cold-start reconciler restores it into the friend's chat when the database lacks it.
        let pending = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: loaded,
            contactId: contactId,
            resolveSenderContactId: { _ in nil },
            existingSharedMessageIds: []
        )
        #expect(pending.map(\.messageId) == [sharedId])
    }

    @Test("an outbound reply from the same chat persists its direction and advances status across reload")
    func outboundReplySurvivesColdReload() throws {
        let directory = makeScratchDirectory("direct-inbox-outbound")
        defer { try? FileManager.default.removeItem(at: directory) }
        let peer = PopopxMeshIdentity.generate()
        let url = directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        let store = PopopxMeshSyntheticInboxStore(fileURL: url)
        let reply = try #require(
            PopopxMeshSyntheticInboxMessage.outbound(
                contactId: 20,
                senderMeshPublicKeyHex: peer.meshPublicKeyHex,
                localItemId: 1_800_000_001_000_000,
                messageId: "shared-direct-reply-0001",
                text: "offline reply",
                sentAtMs: 1_800_000_001_000
            )
        )
        #expect(try store.append(reply))
        #expect(try store.setOutboundStatus(messageId: "shared-direct-reply-0001", status: .delivered))

        let reopened = PopopxMeshSyntheticInboxStore(fileURL: url)
        let loaded = try reopened.messages()
        #expect(loaded.count == 1)
        #expect(loaded.first?.isOutbound == true)
        #expect(loaded.first?.outboundStatus == .delivered)
        #expect(loaded.first?.senderMeshPublicKeyHex == peer.meshPublicKeyHex)
        // Outbound rows are rebuilt by the chat's own restore, never as received rows.
        let pending = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: loaded,
            contactId: 20,
            resolveSenderContactId: { _ in nil },
            existingSharedMessageIds: []
        )
        #expect(pending.isEmpty)
    }

    // MARK: - Scenario 2: server + Bluetooth dual-channel dedup

    @Test("a same-contact SMP copy of the shared id promotes the synthetic row with zero duplicates")
    func serverCopyPromotesSameContact() throws {
        let directory = makeScratchDirectory("direct-inbox-server-merge")
        defer { try? FileManager.default.removeItem(at: directory) }
        let peer = PopopxMeshIdentity.generate()
        let contactId: Int64 = 20
        let sharedId = "shared-dual-channel-0001"
        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        let entry = directEntry(
            peer: peer,
            contactId: contactId,
            messageId: sharedId,
            localItemId: -1_800_000_002_000_100,
            receivedAtMs: 1_800_000_002_000
        )
        #expect(PopopxMeshSyntheticInboxJournal.journalled(entry, in: syntheticStore))

        // Network returns: the main SMP copy arrives for the same shared_msg_id in the same chat.
        let outcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: sharedId.uppercased(),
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

        let reopened = PopopxMeshSyntheticInboxStore(fileURL: syntheticStore.fileURL)
        #expect(try reopened.messages().isEmpty)
        #expect(!reopened.contains(messageId: sharedId))
        let pending = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: try reopened.messages(),
            contactId: contactId,
            resolveSenderContactId: { _ in nil },
            existingSharedMessageIds: [sharedId]
        )
        #expect(pending.isEmpty)
    }

    @Test("mixed network: a near-field BLE companion claims the shared id and the later SMP copy collapses to one row")
    func mixedNetworkBleCompanionThenServerCopy() async throws {
        let directory = makeScratchDirectory("direct-inbox-mixed-network")
        defer { try? FileManager.default.removeItem(at: directory) }
        let peer = PopopxMeshIdentity.generate()
        let contactId: Int64 = 20
        let sharedId = "shared-mixed-network-0001"
        let ledger = PopopxSharedMessageDeduplicator.inMemory()
        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )

        // The online peer's near-field companion carries the same shared id its SMP send uses; the
        // offline receiver claims that id in the shared ledger and journals one synthetic row.
        #expect(await ledger.claim(id: sharedId.uppercased()))
        let entry = directEntry(
            peer: peer,
            contactId: contactId,
            messageId: sharedId,
            localItemId: -1_800_000_004_000_100,
            receivedAtMs: 1_800_000_004_000
        )
        #expect(PopopxMeshSyntheticInboxJournal.journalled(entry, in: syntheticStore))

        // Network returns: the SMP copy with the same id can no longer claim the ledger, and the
        // reconciler matches the synthetic row for promotion — one row, not two.
        #expect(await ledger.claim(id: sharedId) == false)
        let merge = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: sharedId,
            inboundContactId: contactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(merge.matched)
        #expect(merge.shouldRemoveSyntheticRows)
        #expect(!merge.suppressDuplicateInbound)
        #expect(try syntheticStore.messages().isEmpty)
        #expect(await ledger.count() == 1)
    }

    @Test("a duplicate contact's SMP copy keeps the original BLE bubble and suppresses the copy")
    func serverCopyAcrossDuplicateContactIsSuppressed() throws {
        let directory = makeScratchDirectory("direct-inbox-duplicate-contact")
        defer { try? FileManager.default.removeItem(at: directory) }
        let peer = PopopxMeshIdentity.generate()
        let originalContactId: Int64 = 20
        let duplicateContactId: Int64 = 33
        let sharedId = "shared-dual-duplicate-0001"
        let syntheticStore = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        let entry = directEntry(
            peer: peer,
            contactId: originalContactId,
            messageId: sharedId,
            localItemId: -1_800_000_003_000_100,
            receivedAtMs: 1_800_000_003_000
        )
        #expect(PopopxMeshSyntheticInboxJournal.journalled(entry, in: syntheticStore))

        let outcome = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: sharedId,
            inboundContactId: duplicateContactId,
            syntheticStore: syntheticStore,
            reverseStore: reverseStore,
            resolveOwner: { $0.targetContactId }
        )
        #expect(outcome.matched)
        #expect(outcome.crossContactRetained)
        #expect(outcome.suppressDuplicateInbound)
        #expect(!outcome.shouldRemoveSyntheticRows)
        #expect(outcome.targetContactId == originalContactId)

        // The original chat's ledger entry survives reload and still restores there.
        let reopened = PopopxMeshSyntheticInboxStore(fileURL: syntheticStore.fileURL)
        let loaded = try reopened.messages()
        #expect(loaded.map(\.messageId) == [sharedId])
        let restored = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: loaded,
            contactId: originalContactId,
            resolveSenderContactId: { _ in nil },
            existingSharedMessageIds: []
        )
        #expect(restored.map(\.messageId) == [sharedId])

        // The duplicate contact's loaded copy of the same shared id is named for suppression.
        let copies = PopopxMeshSyntheticInboxReconciler.crossContactCopies(
            messages: loaded,
            contactId: duplicateContactId,
            resolveOwner: { $0.targetContactId },
            loadedSharedMessageIds: [sharedId]
        )
        #expect(copies == [sharedId])
    }

    // MARK: - Dedup tables

    @Test("the shared message ledger claims one shared_msg_id once across channels and reloads")
    func sharedMessageDeduplicatorIsIdempotent() async throws {
        let directory = makeScratchDirectory("shared-dedup")
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxSharedMessageDeduplicator.fileName)
        let dedup = PopopxSharedMessageDeduplicator(fileURL: url)
        let sharedId = "Shared-Dual-Channel-0002"

        #expect(await dedup.claim(id: sharedId))
        // The second channel (or a radio duplicate) carries the same id: dropped, case-insensitively.
        #expect(await dedup.claim(id: sharedId.lowercased()) == false)
        #expect(await dedup.claim(id: " " + sharedId + "\n") == false)
        #expect(await dedup.contains(id: sharedId.uppercased()))
        #expect(await dedup.count() == 1)
        #expect(await dedup.duplicateHits() == 2)

        // Persisted: a fresh actor reading the same file treats the id as already delivered.
        let reloaded = PopopxSharedMessageDeduplicator(fileURL: url)
        #expect(await reloaded.claim(id: sharedId) == false)
        #expect(await reloaded.contains(id: sharedId))
        #expect(await reloaded.count() == 1)

        // A failed delivery releases the claim so a retry of the same id is not lost.
        await reloaded.release(id: sharedId)
        #expect(await reloaded.claim(id: sharedId))
    }

    @Test("an in-memory shared message ledger grants each id exactly once")
    func sharedMessageDeduplicatorInMemory() async {
        let dedup = PopopxSharedMessageDeduplicator.inMemory()
        #expect(await dedup.claim(id: "id-a"))
        #expect(await dedup.claim(id: "id-a") == false)
        #expect(await dedup.claim(id: "id-b"))
        #expect(await dedup.duplicateHits() == 1)
    }

    @Test("a relayed duplicate packet is claimed once and then dropped for the flood window")
    func relayDeduplicatorDropsDuplicateFrames() async {
        let dedup = PopopxMeshDeduplicator()
        let packet = Data((0..<16).map { UInt8($0) })
        #expect(await dedup.claim(packetID: packet))
        // A second relaying neighbour broadcasts the same wire bytes: refused.
        #expect(await dedup.claim(packetID: packet) == false)
        await dedup.confirm(packetID: packet)
        #expect(await dedup.contains(packetID: packet))
        #expect(await dedup.note(packetID: packet) == false)

        let other = Data((16..<32).map { UInt8($0) })
        #expect(await dedup.note(packetID: other))
        #expect(await dedup.note(packetID: other) == false)
        #expect(await dedup.stats.hits == 3)
    }

    @Test("the mesh message-level table shows a repeated envelope id once")
    func relayMessageDeduplicatorIsIdempotent() async {
        let dedup = PopopxMeshDeduplicator()
        #expect(await dedup.noteMessage(id: "envelope-id-0001"))
        #expect(await dedup.noteMessage(id: "envelope-id-0001") == false)
        #expect(await dedup.noteMessage(id: "envelope-id-0002"))
        #expect(await dedup.stats.hits == 1)
        #expect(await dedup.seenMessageIDs().count == 2)
    }
}
