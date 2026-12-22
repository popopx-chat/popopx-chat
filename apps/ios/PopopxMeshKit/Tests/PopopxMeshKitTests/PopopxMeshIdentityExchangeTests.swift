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
}
