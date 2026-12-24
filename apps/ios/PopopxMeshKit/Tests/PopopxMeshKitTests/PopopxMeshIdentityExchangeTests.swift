//
//  PopopxMeshIdentityExchangeTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  D1: only the side that ran Accept ever bound a `mesh_fp`; the link creator learned the new
//  contact's mesh key only if the scanner told it. These cases pin the `PPXID1:` frame, the rule
//  that an adopted key must equal the Noise-authenticated sender key, the adoption ladder
//  (direct mapping -> fingerprint table -> single awaiting contact) and the persisted awaiting
//  ledger's TTL, cap and ambiguity rules.
//

import Foundation
import Testing

@testable import PopopxMeshKit

private struct IdentityExchangeFixtureError: Error { let description: String
    init(_ description: String) { self.description = description }
}

private struct IdentityExchangeFixture {
    let store: IdentityMappingStore
    let awaiting: PopopxMeshAwaitingIdentityStore
    let directory: URL
}

private func makeIdentityExchangeFixture(
    ttl: TimeInterval = PopopxMeshAwaitingIdentityStore.defaultTTL,
    maxEntries: Int = PopopxMeshAwaitingIdentityStore.defaultMaxEntries
) throws -> IdentityExchangeFixture {
    let suiteName = "chat.popopx.mesh.identity-exchange.\(UUID().uuidString)"
    guard let defaults = UserDefaults(suiteName: suiteName) else {
        throw IdentityExchangeFixtureError("UserDefaults suite unavailable")
    }
    let directory = FileManager.default.temporaryDirectory
        .appendingPathComponent("popopx-identity-exchange-\(UUID().uuidString)", isDirectory: true)
    let awaiting = PopopxMeshAwaitingIdentityStore(
        fileURL: directory.appendingPathComponent(PopopxMeshAwaitingIdentityStore.fileName),
        ttl: ttl,
        maxEntries: maxEntries
    )
    return IdentityExchangeFixture(
        store: IdentityMappingStore(defaults: defaults, secrets: MeshTestSecrets()),
        awaiting: awaiting,
        directory: directory
    )
}

private func exchangeIdentity(_ seedByte: UInt8) throws -> PopopxMeshIdentity {
    let seed = Data((0..<PopopxMeshIdentity.keyByteCount).map { UInt8(truncatingIfNeeded: Int(seedByte) &+ $0) })
    return try #require(PopopxMeshIdentity(privateSeed: seed))
}

@Suite("PopopxMeshIdentityExchange")
struct PopopxMeshIdentityExchangeTests {

    // MARK: - Frame

    @Test("the identity frame carries the sender's own mesh key under the PPXID1 prefix")
    func identityFrameRoundTrip() throws {
        let peer = try exchangeIdentity(0x20)
        let frame = try #require(
            PopopxMeshIdentityExchange.identityFrame(meshPublicKeyHex: peer.meshPublicKeyHex.uppercased())
        )
        let expected = PopopxMeshControlFrame.meshIdentity(meshPublicKey: peer.meshPublicKeyHex)
        #expect(frame == expected)
        #expect(frame.text == "PPXID1:" + peer.meshPublicKeyHex)
        #expect(PopopxMeshControlFrame(frame.text) == expected)
        #expect(frame.messageType == .meshIdentity)
        #expect(PopopxMeshMessageType.meshIdentity.rawValue == 0x37)
        #expect(PopopxMeshWireText.isCarrierText(frame.text))
    }

    @Test("a malformed identity frame is refused")
    func malformedIdentityFrame() throws {
        let peer = try exchangeIdentity(0x21)
        #expect(PopopxMeshControlFrame("PPXID1:") == nil)
        #expect(PopopxMeshControlFrame("PPXID1:" + String(repeating: "z", count: 64)) == nil)
        #expect(PopopxMeshControlFrame("PPXID1:" + String(peer.meshPublicKeyHex.dropLast())) == nil)
        #expect(PopopxMeshIdentityExchange.identityFrame(meshPublicKeyHex: "not-a-key") == nil)
        #expect(PopopxMeshIdentityExchange.identityFrame(meshPublicKeyHex: "") == nil)
    }

    // MARK: - Verification

    @Test("a carried key is accepted only when it equals the Noise-authenticated sender key")
    func verifiesAgainstAuthenticatedSender() throws {
        let scanner = try exchangeIdentity(0x30)
        let other = try exchangeIdentity(0x40)
        #expect(
            PopopxMeshIdentityExchange.verifiedMeshPublicKeyHex(
                carriedHex: scanner.meshPublicKeyHex.uppercased(),
                senderMeshPublicKeyHex: scanner.meshPublicKeyHex
            ) == scanner.meshPublicKeyHex
        )
        #expect(
            PopopxMeshIdentityExchange.verifiedMeshPublicKeyHex(
                carriedHex: scanner.meshPublicKeyHex,
                senderMeshPublicKeyHex: other.meshPublicKeyHex
            ) == nil
        )
        #expect(
            PopopxMeshIdentityExchange.verifiedMeshPublicKeyHex(
                carriedHex: "zz",
                senderMeshPublicKeyHex: "zz"
            ) == nil
        )
        #expect(
            PopopxMeshIdentityExchange.verifiedMeshPublicKeyHex(
                carriedHex: String(scanner.meshPublicKeyHex.dropLast()),
                senderMeshPublicKeyHex: String(scanner.meshPublicKeyHex.dropLast())
            ) == nil
        )
    }

    @Test("the fingerprint helper matches the identity's own SHA-256 fingerprint")
    func fingerprintHelper() throws {
        let peer = try exchangeIdentity(0x31)
        #expect(
            PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: peer.meshPublicKeyHex.uppercased())
                == peer.meshFingerprintHex
        )
        #expect(PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: "nope") == nil)
    }

    // MARK: - Adoption ladder

    @Test("a key that differs from the authenticated sender binds nothing and claims nothing")
    func adoptRefusesUnverifiedSender() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x50)
        let liar = try exchangeIdentity(0x60)
        await fixture.awaiting.noteAwaiting(contactId: 21, now: Date(timeIntervalSince1970: 1_000))

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: liar.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: Date(timeIntervalSince1970: 1_010)
        )
        #expect(outcome == .unverifiedSender)
        #expect(await fixture.store.allMappings().isEmpty)
        #expect(await fixture.awaiting.awaitingContactIds(now: Date(timeIntervalSince1970: 1_010)) == [21])
    }

    @Test("an already direct-mapped key is adopted without a rewrite and without a reply")
    func adoptResolvedByDirectMapping() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x51)
        try await fixture.store.bind(
            contactId: 7,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: nil
        )

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store
        )
        #expect(outcome == .adopted(
            contactId: 7,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: false
        ))
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: scanner.meshPublicKeyHex)?.contactId == 7)
        #expect(await fixture.awaiting.awaitingContactIds().isEmpty)
    }

    @Test("a key known only by mesh_fp gets the full direct mapping written on adoption")
    func adoptResolvedByFingerprint() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x52)
        let fingerprint = scanner.meshFingerprintHex
        try await fixture.store.bindFingerprint(contactId: 9, meshFingerprintHex: fingerprint)
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: scanner.meshPublicKeyHex) == nil)

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store
        )
        #expect(outcome == .adopted(
            contactId: 9,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: true
        ))
        let mapping = await fixture.store.mapping(forMeshPublicKeyHex: scanner.meshPublicKeyHex)
        #expect(mapping?.contactId == 9)
        #expect(mapping?.meshFingerprintHex == fingerprint)
        #expect(await fixture.store.resolveContactId(forMeshPublicKeyHex: scanner.meshPublicKeyHex) == 9)

        // The second frame from the same peer is already bound: no reply frame is sent.
        let again = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store
        )
        #expect(again == .adopted(
            contactId: 9,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: false
        ))
    }

    @Test("the link creator adopts the scanner through its single awaiting contact and clears the ledger")
    func adoptClaimsSoleAwaitingContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x53)
        let now = Date(timeIntervalSince1970: 2_000)
        await fixture.awaiting.noteAwaiting(contactId: 21, now: now)

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(30)
        )
        #expect(outcome == .adopted(
            contactId: 21,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: true
        ))
        let mapping = await fixture.store.mapping(forMeshPublicKeyHex: scanner.meshPublicKeyHex)
        #expect(mapping?.contactId == 21)
        #expect(mapping?.meshFingerprintHex == scanner.meshFingerprintHex)
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(30)).isEmpty)

        // Persisted state agrees after a fresh ledger instance reads the same file.
        let reopened = PopopxMeshAwaitingIdentityStore(fileURL: fixture.awaiting.fileURL)
        #expect(await reopened.claimForAdoption(now: now.addingTimeInterval(30)) == nil)
    }

    @Test("zero or several awaiting contacts never guess whose key a frame carries")
    func adoptRefusesAmbiguousAwaitingLedger() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x54)
        let now = Date(timeIntervalSince1970: 3_000)

        let withNone = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now
        )
        #expect(withNone == .noAwaitingContact)

        await fixture.awaiting.noteAwaiting(contactId: 21, now: now)
        await fixture.awaiting.noteAwaiting(contactId: 22, now: now.addingTimeInterval(1))
        let withTwo = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(2)
        )
        #expect(withTwo == .noAwaitingContact)
        #expect(await fixture.store.allMappings().isEmpty)
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(2)) == [21, 22])
    }

    @Test("a new connection over an old binding takes the peer key over instead of staying deferred")
    func adoptRebindsKeyFromOldContactToNewAwaitingContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x56)
        try await fixture.store.bind(
            contactId: 3,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: scanner.meshFingerprintHex
        )
        // The new contact's `contact_connected` arrives after the old binding was written.
        let now = Date().addingTimeInterval(5)
        await fixture.awaiting.noteAwaiting(contactId: 4, now: now)

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(1)
        )
        #expect(outcome == .adopted(
            contactId: 4,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: true
        ))
        let mapping = await fixture.store.mapping(forMeshPublicKeyHex: scanner.meshPublicKeyHex)
        #expect(mapping?.contactId == 4)
        #expect(mapping?.meshFingerprintHex == scanner.meshFingerprintHex)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 3).isEmpty)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 4) == [scanner.meshPublicKeyHex])
        #expect(await fixture.store.fingerprintBindings(forContactId: 4).map(\.meshFingerprintHex)
            == [scanner.meshFingerprintHex])
        #expect(await fixture.store.fingerprintBindings(forContactId: 3).isEmpty)
        // The new contact is no longer deferred: the awaiting entry is consumed, not left to expire.
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(1)).isEmpty)

        // The new contact now owns the key, so the next frame is an ordinary no-reply adoption.
        let again = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(2)
        )
        #expect(again == .adopted(
            contactId: 4,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: false
        ))
    }

    @Test("a stale or ambiguous awaiting ledger never pulls the key off a newer binding")
    func adoptKeepsNewerBindingOverStaleOrAmbiguousAwaiting() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x57)
        try await fixture.store.bind(
            contactId: 3,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: scanner.meshFingerprintHex
        )
        // Noted before the binding was written: a leftover of an older connection, not a new one.
        await fixture.awaiting.noteAwaiting(contactId: 4, now: Date().addingTimeInterval(-5))
        let stale = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: Date()
        )
        #expect(stale == .adopted(
            contactId: 3,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: false
        ))
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: scanner.meshPublicKeyHex)?.contactId == 3)

        // Two contacts waiting is ambiguous: the existing binding stays and nothing is guessed.
        let now = Date().addingTimeInterval(5)
        await fixture.awaiting.noteAwaiting(contactId: 4, now: now)
        await fixture.awaiting.noteAwaiting(contactId: 5, now: now.addingTimeInterval(1))
        let ambiguous = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(2)
        )
        #expect(ambiguous == .adopted(
            contactId: 3,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: false
        ))
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: scanner.meshPublicKeyHex)?.contactId == 3)
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(2)) == [4, 5])
    }

    @Test("an awaiting entry for the contact the key already maps to is cleared on adoption")
    func adoptClearsAwaitingForTheSameContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanner = try exchangeIdentity(0x58)
        try await fixture.store.bind(
            contactId: 7,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: scanner.meshFingerprintHex
        )
        await fixture.awaiting.noteAwaiting(contactId: 7, now: Date().addingTimeInterval(2))

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: scanner.meshPublicKeyHex,
            senderMeshPublicKeyHex: scanner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: Date().addingTimeInterval(3)
        )
        #expect(outcome == .adopted(
            contactId: 7,
            meshPublicKeyHex: scanner.meshPublicKeyHex,
            newlyBound: false
        ))
        #expect(await fixture.awaiting.awaitingContactIds(now: Date().addingTimeInterval(3)).isEmpty)
    }

    // MARK: - N2: a stray neighbour must not land on a contact who is already bound

    @Test("an awaiting contact that already owns a mesh key refuses a second, unrelated key")
    func adoptRefusesAwaitingContactThatAlreadyHasAMeshKey() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let bound = try exchangeIdentity(0x59)
        let stranger = try exchangeIdentity(0x5A)
        try await fixture.store.bind(
            contactId: 3,
            meshPublicKeyHex: bound.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: bound.meshFingerprintHex
        )
        let now = Date(timeIntervalSince1970: 6_000)
        await fixture.awaiting.noteAwaiting(contactId: 3, now: now)

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: stranger.meshPublicKeyHex,
            senderMeshPublicKeyHex: stranger.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(1)
        )
        #expect(outcome == .noAwaitingContact)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 3) == [bound.meshPublicKeyHex])
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: stranger.meshPublicKeyHex) == nil)
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(1)).isEmpty)
    }

    @Test("an awaiting contact that already owns a scanned fingerprint refuses a second key")
    func adoptRefusesAwaitingContactThatOnlyHasAFingerprint() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let scanned = try exchangeIdentity(0x5B)
        let stranger = try exchangeIdentity(0x5C)
        try await fixture.store.bindFingerprint(
            contactId: 11,
            meshFingerprintHex: scanned.meshFingerprintHex,
            nickname: "Scanned"
        )
        let now = Date(timeIntervalSince1970: 6_100)
        await fixture.awaiting.noteAwaiting(contactId: 11, now: now)

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: stranger.meshPublicKeyHex,
            senderMeshPublicKeyHex: stranger.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(1)
        )
        #expect(outcome == .noAwaitingContact)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 11).isEmpty)
        #expect(await fixture.store.fingerprintBindings(forContactId: 11).map(\.meshFingerprintHex)
            == [scanned.meshFingerprintHex])
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: stranger.meshPublicKeyHex) == nil)
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(1)).isEmpty)
    }

    @Test("a claimed awaiting contact who already has an identity cannot take a neighbour's key over")
    func adoptRefusesTakingAKeyOntoAnAlreadyBoundAwaitingContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let owner = try exchangeIdentity(0x5D)
        let claimed = try exchangeIdentity(0x5E)
        try await fixture.store.bind(
            contactId: 5,
            meshPublicKeyHex: owner.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: owner.meshFingerprintHex
        )
        try await fixture.store.bind(
            contactId: 3,
            meshPublicKeyHex: claimed.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: claimed.meshFingerprintHex
        )
        let now = Date().addingTimeInterval(5)
        await fixture.awaiting.noteAwaiting(contactId: 3, now: now)

        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: owner.meshPublicKeyHex,
            senderMeshPublicKeyHex: owner.meshPublicKeyHex,
            awaiting: fixture.awaiting,
            store: fixture.store,
            now: now.addingTimeInterval(1)
        )
        #expect(outcome == .adopted(
            contactId: 5,
            meshPublicKeyHex: owner.meshPublicKeyHex,
            newlyBound: false
        ))
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 5) == [owner.meshPublicKeyHex])
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 3) == [claimed.meshPublicKeyHex])
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(1)).isEmpty)
    }

    // MARK: - Awaiting ledger

    @Test("the awaiting ledger persists entries and survives a fresh instance")
    func awaitingLedgerPersists() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let now = Date(timeIntervalSince1970: 4_000)
        await fixture.awaiting.noteAwaiting(contactId: 31, now: now)
        // Re-noting the same contact refreshes it in place rather than stacking a second entry.
        await fixture.awaiting.noteAwaiting(contactId: 31, now: now.addingTimeInterval(5))
        #expect(await fixture.awaiting.awaitingContactIds(now: now.addingTimeInterval(6)) == [31])

        let reopened = PopopxMeshAwaitingIdentityStore(fileURL: fixture.awaiting.fileURL)
        #expect(await reopened.claimForAdoption(now: now.addingTimeInterval(6)) == 31)

        await reopened.cancel(contactId: 31)
        #expect(await reopened.awaitingContactIds(now: now.addingTimeInterval(6)).isEmpty)
        let second = PopopxMeshAwaitingIdentityStore(fileURL: fixture.awaiting.fileURL)
        #expect(await second.claimForAdoption(now: now.addingTimeInterval(6)) == nil)
    }

    @Test("awaiting entries expire after the TTL and the ledger keeps the newest entries under the cap")
    func awaitingLedgerBounds() async throws {
        let fixture = try makeIdentityExchangeFixture(ttl: 600, maxEntries: 2)
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let t0 = Date(timeIntervalSince1970: 5_000)
        await fixture.awaiting.noteAwaiting(contactId: 1, now: t0)
        #expect(await fixture.awaiting.claimForAdoption(now: t0.addingTimeInterval(601)) == nil)
        #expect(await fixture.awaiting.awaitingContactIds(now: t0.addingTimeInterval(601)).isEmpty)

        await fixture.awaiting.noteAwaiting(contactId: 1, now: t0)
        await fixture.awaiting.noteAwaiting(contactId: 2, now: t0.addingTimeInterval(10))
        await fixture.awaiting.noteAwaiting(contactId: 3, now: t0.addingTimeInterval(20))
        #expect(await fixture.awaiting.awaitingContactIds(now: t0.addingTimeInterval(21)) == [2, 3])

        await fixture.awaiting.clear()
        let reopened = PopopxMeshAwaitingIdentityStore(fileURL: fixture.awaiting.fileURL)
        #expect(await reopened.claimForAdoption(now: t0.addingTimeInterval(21)) == nil)
    }

    @Test("PPXID1 text is filtered from chat surfaces like every other carrier")
    func identityPrefixIsCarrierText() throws {
        let peer = try exchangeIdentity(0x55)
        #expect(PopopxMeshWireText.isCarrierText("PPXID1:" + peer.meshPublicKeyHex))
        #expect(!PopopxMeshWireText.isCarrierText("hello " + peer.meshPublicKeyHex))
    }

    // MARK: - SMP-text adoption (cross-OS parity with Android's adoptFromSmp)

    @Test("a PPXID1 frame carried as SMP text binds an unbound contact once and is a no-op afterwards")
    func adoptFromSMPBindsUnboundContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let peer = try exchangeIdentity(0x70)

        let first = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 9,
            rawText: "  PPXID1:" + peer.meshPublicKeyHex.uppercased() + "\n",
            store: fixture.store
        )
        #expect(first == .adopted(contactId: 9, meshPublicKeyHex: peer.meshPublicKeyHex, newlyBound: true))
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 9) == [peer.meshPublicKeyHex])
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: peer.meshPublicKeyHex)?.contactId == 9)
        #expect(await fixture.store.contactId(forMeshFingerprintHex: peer.meshFingerprintHex) == 9)

        let again = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 9,
            rawText: "PPXID1:" + peer.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(again == .adopted(contactId: 9, meshPublicKeyHex: peer.meshPublicKeyHex, newlyBound: false))
    }

    @Test("a contact that already pins a mesh_fp adopts only the key with that fingerprint")
    func adoptFromSMPHonorsPinnedFingerprint() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let peer = try exchangeIdentity(0x71)
        let stranger = try exchangeIdentity(0x72)
        try await fixture.store.bindFingerprint(contactId: 11, meshFingerprintHex: peer.meshFingerprintHex)

        let refused = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 11,
            rawText: "PPXID1:" + stranger.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(refused == .rejectedContactMismatch)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 11).isEmpty)

        let adopted = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 11,
            rawText: "PPXID1:" + peer.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(adopted == .adopted(contactId: 11, meshPublicKeyHex: peer.meshPublicKeyHex, newlyBound: true))
        #expect(await fixture.store.contactId(forMeshFingerprintHex: peer.meshFingerprintHex) == 11)
    }

    @Test("a contact whose pinned mesh_fp contradicts the new key refuses the second identity")
    func adoptFromSMPRefusesContactWithDifferentKey() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let owner = try exchangeIdentity(0x73)
        let other = try exchangeIdentity(0x74)
        try await fixture.store.bind(
            contactId: 12,
            meshPublicKeyHex: owner.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: owner.meshFingerprintHex
        )

        let outcome = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 12,
            rawText: "PPXID1:" + other.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(outcome == .rejectedContactMismatch)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 12) == [owner.meshPublicKeyHex])
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: other.meshPublicKeyHex) == nil)
    }

    @Test("a key or fingerprint that already belongs to another contact is not rebound")
    func adoptFromSMPRefusesKeyOwnedByAnotherContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let owner = try exchangeIdentity(0x75)
        let peer = try exchangeIdentity(0x76)
        try await fixture.store.bind(
            contactId: 13,
            meshPublicKeyHex: owner.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: owner.meshFingerprintHex
        )
        try await fixture.store.bindFingerprint(contactId: 14, meshFingerprintHex: peer.meshFingerprintHex)

        let keyHijack = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 15,
            rawText: "PPXID1:" + owner.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(keyHijack == .rejectedContactMismatch)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 15).isEmpty)
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: owner.meshPublicKeyHex)?.contactId == 13)

        let fpHijack = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 15,
            rawText: "PPXID1:" + peer.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(fpHijack == .rejectedContactMismatch)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 15).isEmpty)
        #expect(await fixture.store.mapping(forMeshPublicKeyHex: peer.meshPublicKeyHex) == nil)
        #expect(await fixture.store.contactId(forMeshFingerprintHex: peer.meshFingerprintHex) == 14)
    }

    @Test("a relay contact never adopts a mesh identity over SMP")
    func adoptFromSMPRejectsRelayContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let peer = try exchangeIdentity(0x77)

        let outcome = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 16,
            rawText: "PPXID1:" + peer.meshPublicKeyHex,
            store: fixture.store,
            isRelayContact: { $0 == 16 }
        )
        #expect(outcome == .rejectedRelayContact)
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 16).isEmpty)
        #expect(await fixture.store.allMappings().isEmpty)
    }

    @Test("malformed payloads and non-contact targets are refused before anything is written")
    func adoptFromSMPRejectsMalformedPayloadAndInvalidContact() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let peer = try exchangeIdentity(0x78)

        let payloads = [
            "",
            "hello",
            "PPXID1:",
            "PPXID1:" + String(peer.meshPublicKeyHex.dropLast()),
            "PPXID1:" + String(repeating: "z", count: 64),
            "PPXID1:" + peer.meshPublicKeyHex + " extra",
            "prefix PPXID1:" + peer.meshPublicKeyHex,
        ]
        for payload in payloads {
            let outcome = await PopopxMeshIdentityExchange.adoptFromSMP(
                contactId: 17,
                rawText: payload,
                store: fixture.store
            )
            #expect(outcome == .invalidPayload)
        }
        for invalidContact in [Int64(0), -5] {
            let outcome = await PopopxMeshIdentityExchange.adoptFromSMP(
                contactId: invalidContact,
                rawText: "PPXID1:" + peer.meshPublicKeyHex,
                store: fixture.store
            )
            #expect(outcome == .invalidPayload)
        }
        #expect(await fixture.store.allMappings().isEmpty)
        #expect(await fixture.store.allFingerprintBindings().isEmpty)
    }

    // MARK: - F4: keychain scope isolation and stale-binding replacement

    @Test("a valid new PPXID1 replaces a stale key for the same contact")
    func adoptFromSMPReplacesStaleBinding() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let stale = try exchangeIdentity(0x7c)
        let fresh = try exchangeIdentity(0x7d)
        try await fixture.store.bind(
            contactId: 6,
            meshPublicKeyHex: stale.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: stale.meshFingerprintHex
        )
        // The new invite was scanned under the rebuilt profile, so its mesh_fp is pinned too.
        try await fixture.store.bindFingerprint(contactId: 6, meshFingerprintHex: fresh.meshFingerprintHex)

        let outcome = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 6,
            rawText: "PPXID1:" + fresh.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(outcome == .adopted(contactId: 6, meshPublicKeyHex: fresh.meshPublicKeyHex, newlyBound: true))
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 6) == [fresh.meshPublicKeyHex])
        #expect(await fixture.store.contactId(forMeshPublicKeyHex: stale.meshPublicKeyHex) == nil)
        #expect(await fixture.store.contactId(forMeshFingerprintHex: stale.meshFingerprintHex) == nil)
        #expect(await fixture.store.contactId(forMeshFingerprintHex: fresh.meshFingerprintHex) == 6)
    }

    @Test("a stale binding with no fingerprint pin is replaced by a valid PPXID1")
    func adoptFromSMPReplacesUnpinnedStaleBinding() async throws {
        let fixture = try makeIdentityExchangeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let stale = try exchangeIdentity(0x7e)
        let fresh = try exchangeIdentity(0x7f)
        try await fixture.store.bind(
            contactId: 7,
            meshPublicKeyHex: stale.meshPublicKeyHex,
            nickname: nil
        )

        let outcome = await PopopxMeshIdentityExchange.adoptFromSMP(
            contactId: 7,
            rawText: "PPXID1:" + fresh.meshPublicKeyHex,
            store: fixture.store
        )
        #expect(outcome == .adopted(contactId: 7, meshPublicKeyHex: fresh.meshPublicKeyHex, newlyBound: true))
        #expect(await fixture.store.meshPublicKeyHexes(forContactId: 7) == [fresh.meshPublicKeyHex])
        #expect(await fixture.store.contactId(forMeshPublicKeyHex: stale.meshPublicKeyHex) == nil)
        #expect(await fixture.store.contactId(forMeshFingerprintHex: fresh.meshFingerprintHex) == 7)
    }

    @Test("a scoped store never reads the legacy unscoped identity-map row")
    func scopedStoreIgnoresLegacyUnscopedRow() async throws {
        let suiteName = try makeScopedIdentitySuite()
        defer { resetScopedIdentitySuite(suiteName) }
        let secrets = MeshTestSecrets()
        let peer = try exchangeIdentity(0x79)

        // An install from before the scope existed wrote the table into the unscoped account.
        let legacy = try makeScopedIdentityStore(suiteName: suiteName, secrets: secrets)
        try await legacy.bind(
            contactId: 6,
            meshPublicKeyHex: peer.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: peer.meshFingerprintHex
        )
        #expect(await legacy.meshPublicKeyHexes(forContactId: 6) == [peer.meshPublicKeyHex])

        // A reinstalled app with a rebuilt database installs a provider: the old row is invisible,
        // both before the database exists (no digest yet) and once it has its own digest.
        let pending = try makeScopedIdentityStore(suiteName: suiteName, secrets: secrets, scopeProvider: { nil })
        #expect(await pending.allMappings().isEmpty)
        #expect(await pending.meshPublicKeyHexes(forContactId: 6).isEmpty)
        let rebuilt = try makeScopedIdentityStore(
            suiteName: suiteName,
            secrets: secrets,
            scopeProvider: { "0123456789abcdef" }
        )
        #expect(await rebuilt.allMappings().isEmpty)
        #expect(await rebuilt.meshPublicKeyHexes(forContactId: 6).isEmpty)
        #expect(await rebuilt.contactId(forMeshPublicKeyHex: peer.meshPublicKeyHex) == nil)
        #expect(await rebuilt.fingerprintBindings(forContactId: 6).isEmpty)

        // The legacy row itself is untouched.
        #expect(await legacy.contactId(forMeshPublicKeyHex: peer.meshPublicKeyHex) == 6)
    }

    @Test("a scope change swaps the table in memory and returning to the old scope finds its rows")
    func scopeChangeReloadsTable() async throws {
        let suiteName = try makeScopedIdentitySuite()
        defer { resetScopedIdentitySuite(suiteName) }
        let secrets = MeshTestSecrets()
        let box = KeychainScopeBox("aaaaaaaaaaaaaaaa")
        let store = try makeScopedIdentityStore(
            suiteName: suiteName,
            secrets: secrets,
            scopeProvider: { box.current }
        )
        let first = try exchangeIdentity(0x7a)
        let second = try exchangeIdentity(0x7b)
        try await store.bind(
            contactId: 6,
            meshPublicKeyHex: first.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: first.meshFingerprintHex
        )
        #expect(await store.meshPublicKeyHexes(forContactId: 6) == [first.meshPublicKeyHex])

        // The database behind the table changed: nothing from the previous scope may be read.
        box.set("bbbbbbbbbbbbbbbb")
        #expect(await store.allMappings().isEmpty)
        #expect(await store.meshPublicKeyHexes(forContactId: 6).isEmpty)
        #expect(await store.contactId(forMeshPublicKeyHex: first.meshPublicKeyHex) == nil)
        try await store.bind(
            contactId: 6,
            meshPublicKeyHex: second.meshPublicKeyHex,
            nickname: nil,
            meshFingerprintHex: second.meshFingerprintHex
        )
        #expect(await store.meshPublicKeyHexes(forContactId: 6) == [second.meshPublicKeyHex])

        box.set("aaaaaaaaaaaaaaaa")
        #expect(await store.meshPublicKeyHexes(forContactId: 6) == [first.meshPublicKeyHex])
        #expect(await store.contactId(forMeshPublicKeyHex: second.meshPublicKeyHex) == nil)

        // Both rows really are separate Keychain items.
        let probeB = try makeScopedIdentityStore(
            suiteName: suiteName,
            secrets: secrets,
            scopeProvider: { "bbbbbbbbbbbbbbbb" }
        )
        #expect(await probeB.meshPublicKeyHexes(forContactId: 6) == [second.meshPublicKeyHex])
    }
}

private func makeScopedIdentitySuite() throws -> String {
    let suiteName = "chat.popopx.mesh.identity-scope.\(UUID().uuidString)"
    guard UserDefaults(suiteName: suiteName) != nil else {
        throw IdentityExchangeFixtureError("UserDefaults suite unavailable")
    }
    return suiteName
}

private func resetScopedIdentitySuite(_ suiteName: String) {
    UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName)
}

private func makeScopedIdentityStore(
    suiteName: String,
    secrets: MeshTestSecrets,
    scopeProvider: IdentityMappingStore.KeychainScopeProvider? = nil
) throws -> IdentityMappingStore {
    guard let defaults = UserDefaults(suiteName: suiteName) else {
        throw IdentityExchangeFixtureError("UserDefaults suite unavailable")
    }
    return IdentityMappingStore(defaults: defaults, secrets: secrets, scopeProvider: scopeProvider)
}

private final class KeychainScopeBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value: String?

    init(_ value: String?) { self.value = value }

    func set(_ newValue: String?) {
        lock.lock()
        value = newValue
        lock.unlock()
    }

    var current: String? {
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}
