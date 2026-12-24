//
//  PopopxMeshIdentityExchange.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  D1: the side that created the invite link never runs the scanner's Accept path, so the only
//  way it learns which mesh key belongs to the new contact is the peer telling it over the
//  encrypted channel. `PPXID1:` carries the sender's own mesh public key; the Noise envelope
//  authenticates the sender, so an adoption is only accepted when the carried key equals the key
//  the session authenticated — otherwise a peer could claim somebody else's key and hijack a
//  contact. The awaiting ledger covers the window between "contact exists" and "peer's first
//  encrypted frame arrives": a single pending contact is adopted, zero or two or more are not.
//

import Foundation

public enum PopopxMeshIdentityAdoption: Hashable, Sendable {
    /// `newlyBound` is true only when this call wrote the direct mapping, which is the caller's cue
    /// to answer with its own `PPXID1:` once; an already-bound peer does not get a reply, so the
    /// exchange terminates after one round-trip.
    case adopted(contactId: Int64, meshPublicKeyHex: String, newlyBound: Bool)
    /// The carried key is not the key the Noise session authenticated; nothing is written.
    case unverifiedSender
    /// Verified sender, but no contact is waiting and the key resolves to nobody.
    case noAwaitingContact
    case mappingStoreFailed(String)
}

public enum PopopxMeshSMPIdentityAdoption: Hashable, Sendable {
    /// `newlyBound` is true only when this call wrote the direct mapping.
    case adopted(contactId: Int64, meshPublicKeyHex: String, newlyBound: Bool)
    /// Not a `PPXID1:` frame, a malformed key, or a non-contact target.
    case invalidPayload
    /// Relay/anonymous transport contacts never take a friend's mesh identity.
    case rejectedRelayContact
    /// The contact (or the table) already pins a different key or fingerprint; nothing is written.
    case rejectedContactMismatch
    case mappingStoreFailed(String)
}

public enum PopopxMeshIdentityExchange {
    public static func identityFrame(meshPublicKeyHex: String) -> PopopxMeshControlFrame? {
        guard let canonical = IdentityMappingStore.canonicalMeshPublicKeyHex(meshPublicKeyHex) else {
            return nil
        }
        return .meshIdentity(meshPublicKey: canonical)
    }

    /// The key from the frame, only when it is a well-formed mesh key that equals the authenticated
    /// sender key (`senderMeshPublicKeyHex` comes from the Noise session, not from the payload).
    public static func verifiedMeshPublicKeyHex(
        carriedHex: String,
        senderMeshPublicKeyHex: String
    ) -> String? {
        guard let carried = IdentityMappingStore.canonicalMeshPublicKeyHex(carriedHex),
              let sender = IdentityMappingStore.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex),
              carried == sender,
              let key = Data(popopxHex: carried),
              key.count == PopopxMeshIdentity.keyByteCount
        else { return nil }
        return carried
    }

    public static func fingerprintHex(forMeshPublicKeyHex candidate: String) -> String? {
        guard let canonical = IdentityMappingStore.canonicalMeshPublicKeyHex(candidate),
              let key = Data(popopxHex: canonical),
              key.count == PopopxMeshIdentity.keyByteCount
        else { return nil }
        return PopopxMeshIdentity.fingerprintHex(publicKey: key)
    }

    /// Mirrors Android's `PopopxMeshIdentityExchange.adoptFromSmp`: a `PPXID1:` frame that arrives
    /// as ordinary SMP text has no Noise-authenticated sender key, so the SMP contact row itself is
    /// the pin. A contact with no identity yet (or only a matching `mesh_fp`) adopts the carried
    /// key. A contact whose stored key is not the announced one takes the new key over when no
    /// pinned `mesh_fp` contradicts it (pins empty, or the new key's fingerprint is among them):
    /// the old row is what is stale — a replaced device, or a mapping from a profile that no
    /// longer exists — and refusing here would leave it sealing to the old key forever. A key or
    /// fingerprint that belongs to another contact, or a contact whose pinned fingerprints all
    /// contradict the new key, fails closed without writing anything.
    public static func adoptFromSMP(
        contactId: Int64,
        rawText: String,
        store: IdentityMappingStore,
        isRelayContact: (Int64) -> Bool = { _ in false }
    ) async -> PopopxMeshSMPIdentityAdoption {
        guard contactId > 0 else { return .invalidPayload }
        let trimmed = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(PopopxMeshControlFrame.meshIdentityPrefix),
              case let .meshIdentity(carried) = PopopxMeshControlFrame(trimmed),
              let keyHex = IdentityMappingStore.canonicalMeshPublicKeyHex(carried),
              let keyData = Data(popopxHex: keyHex),
              keyData.count == PopopxMeshIdentity.keyByteCount,
              let fingerprint = fingerprintHex(forMeshPublicKeyHex: keyHex)
        else { return .invalidPayload }
        guard !isRelayContact(contactId) else { return .rejectedRelayContact }
        let ownKeys = await store.meshPublicKeyHexes(forContactId: contactId)
        if ownKeys.contains(keyHex) {
            return .adopted(contactId: contactId, meshPublicKeyHex: keyHex, newlyBound: false)
        }
        let ownFingerprints = await store.fingerprintBindings(forContactId: contactId).map(\.meshFingerprintHex)
        if let keyOwner = await store.contactId(forMeshPublicKeyHex: keyHex), keyOwner != contactId {
            return .rejectedContactMismatch
        }
        if let fingerprintOwner = await store.contactId(forMeshFingerprintHex: fingerprint),
           fingerprintOwner != contactId {
            return .rejectedContactMismatch
        }
        let pinsAgree = ownFingerprints.isEmpty || ownFingerprints.contains(fingerprint)
        if !ownKeys.isEmpty {
            guard pinsAgree else { return .rejectedContactMismatch }
            do {
                _ = try await store.rebind(
                    contactId: contactId,
                    meshPublicKeyHex: keyHex,
                    nickname: nil,
                    meshFingerprintHex: fingerprint
                )
            } catch {
                return .mappingStoreFailed(String(describing: error))
            }
            return .adopted(contactId: contactId, meshPublicKeyHex: keyHex, newlyBound: true)
        }
        guard pinsAgree else { return .rejectedContactMismatch }
        do {
            _ = try await store.bind(
                contactId: contactId,
                meshPublicKeyHex: keyHex,
                nickname: nil,
                meshFingerprintHex: fingerprint
            )
        } catch {
            return .mappingStoreFailed(String(describing: error))
        }
        return .adopted(contactId: contactId, meshPublicKeyHex: keyHex, newlyBound: true)
    }

    /// Binds the verified sender key to a contact: first through what the table already knows
    /// (direct key or `mesh_fp` from a scanned invite), then through the awaiting ledger when
    /// exactly one contact is waiting.
    ///
    /// A peer that reconnected through a fresh invite gets a new contact row; when the table still
    /// points the peer's key at the older row, a sole awaiting contact noted after that binding
    /// takes the key over, so the new chat's online and offline routes agree on one contact
    /// instead of leaving the new contact waiting forever.
    ///
    /// `isRelayContact` names contacts that are only anonymous relay transport legs (see
    /// `PopopxMeshRelayContactsStore`): they receive no identity beacon and are never adopted, so
    /// a friend's mesh key stays on the friend's chat instead of being pulled onto a random
    /// incognito row.
    public static func adopt(
        carriedMeshPublicKeyHex: String,
        senderMeshPublicKeyHex: String,
        awaiting: PopopxMeshAwaitingIdentityStore,
        store: IdentityMappingStore,
        now: Date = .now,
        isRelayContact: (Int64) -> Bool = { _ in false }
    ) async -> PopopxMeshIdentityAdoption {
        guard let senderHex = verifiedMeshPublicKeyHex(
            carriedHex: carriedMeshPublicKeyHex,
            senderMeshPublicKeyHex: senderMeshPublicKeyHex
        ) else {
            return .unverifiedSender
        }
        let fingerprint = fingerprintHex(forMeshPublicKeyHex: senderHex)

        if let existingContactId = await store.resolveContactId(forMeshPublicKeyHex: senderHex) {
            if let claim = await awaiting.awaitingClaim(now: now) {
                if claim.contactId == existingContactId {
                    await awaiting.cancel(contactId: existingContactId)
                } else if isRelayContact(claim.contactId) {
                    await awaiting.cancel(contactId: claim.contactId)
                } else if await contactAlreadyHasIdentity(claim.contactId, store: store) {
                    // The claimed contact already knows a mesh identity of its own; a stray frame
                    // from another neighbour must not stack a second key onto it.
                    await awaiting.cancel(contactId: claim.contactId)
                    PopopxMeshLog.pairing.notice(
                        "🚫 identity exchange refused: awaiting @\(claim.contactId, privacy: .public) already bound"
                    )
                } else {
                    let boundAt = await existingBoundAt(
                        senderHex: senderHex,
                        fingerprint: fingerprint,
                        existingContactId: existingContactId,
                        store: store
                    )
                    if claim.notedAt >= boundAt {
                        do {
                            _ = try await store.bind(
                                contactId: claim.contactId,
                                meshPublicKeyHex: senderHex,
                                nickname: nil,
                                meshFingerprintHex: fingerprint
                            )
                        } catch {
                            return .mappingStoreFailed(String(describing: error))
                        }
                        await awaiting.cancel(contactId: claim.contactId)
                        return .adopted(
                            contactId: claim.contactId,
                            meshPublicKeyHex: senderHex,
                            newlyBound: true
                        )
                    }
                }
            }
            if await store.mapping(forMeshPublicKeyHex: senderHex)?.contactId == existingContactId {
                return .adopted(
                    contactId: existingContactId,
                    meshPublicKeyHex: senderHex,
                    newlyBound: false
                )
            }
            do {
                _ = try await store.bind(
                    contactId: existingContactId,
                    meshPublicKeyHex: senderHex,
                    nickname: nil,
                    meshFingerprintHex: fingerprint
                )
            } catch {
                return .mappingStoreFailed(String(describing: error))
            }
            return .adopted(
                contactId: existingContactId,
                meshPublicKeyHex: senderHex,
                newlyBound: true
            )
        }

        guard let contactId = await awaiting.claimForAdoption(now: now) else {
            return .noAwaitingContact
        }
        if isRelayContact(contactId) {
            await awaiting.cancel(contactId: contactId)
            return .noAwaitingContact
        }
        if await contactAlreadyHasIdentity(contactId, store: store) {
            // Same rule as the takeover branch: only a contact that still has no identity may
            // adopt an authenticated sender key, so an unrelated BLE neighbour's `PPXID1` cannot
            // land on a friend who is already bound.
            await awaiting.cancel(contactId: contactId)
            PopopxMeshLog.pairing.notice(
                "🚫 identity exchange refused: awaiting @\(contactId, privacy: .public) already bound"
            )
            return .noAwaitingContact
        }
        do {
            _ = try await store.bind(
                contactId: contactId,
                meshPublicKeyHex: senderHex,
                nickname: nil,
                meshFingerprintHex: fingerprint
            )
        } catch {
            return .mappingStoreFailed(String(describing: error))
        }
        await awaiting.cancel(contactId: contactId)
        return .adopted(
            contactId: contactId,
            meshPublicKeyHex: senderHex,
            newlyBound: true
        )
    }

    /// True when the contact already owns a mesh key or a scanned fingerprint: an awaiting entry
    /// left behind by a contact that has since been bound must not be handed a second identity.
    private static func contactAlreadyHasIdentity(
        _ contactId: Int64,
        store: IdentityMappingStore
    ) async -> Bool {
        if !(await store.meshPublicKeyHexes(forContactId: contactId)).isEmpty { return true }
        return !(await store.fingerprintBindings(forContactId: contactId)).isEmpty
    }

    /// When the table already places `senderHex` at a contact: the direct row's `updatedAt`, else
    /// the fingerprint row's. A stale awaiting entry older than this must not pull the key back
    /// off a binding that is newer than the entry.
    private static func existingBoundAt(
        senderHex: String,
        fingerprint: String?,
        existingContactId: Int64,
        store: IdentityMappingStore
    ) async -> Date {
        if let mapping = await store.mapping(forMeshPublicKeyHex: senderHex) {
            return mapping.updatedAt
        }
        if let fingerprint {
            let bindings = await store.fingerprintBindings(forContactId: existingContactId)
            if let binding = bindings.first(where: { $0.meshFingerprintHex == fingerprint }) {
                return binding.updatedAt
            }
        }
        return .distantPast
    }
}

/// Contacts whose mesh key is not known yet. Persisted next to the other mesh cache files so a
/// relaunch between "contact created" and "peer's first frame" does not lose the waiting state;
/// wiped with the rest of `Documents/popopx_mesh/` by the panic wipe.
public actor PopopxMeshAwaitingIdentityStore {
    public static let fileName = "identity_awaiting.json"
    public static let schemaVersion = 1
    public static let defaultTTL: TimeInterval = 30 * 60
    public static let defaultMaxEntries = 32

    public static let shared = PopopxMeshAwaitingIdentityStore()

    private struct Entry: Codable, Equatable {
        var contactId: Int64
        var notedAtMs: Int64
    }

    private struct Stored: Codable {
        var schemaVersion: Int
        var entries: [Entry]
    }

    public nonisolated let fileURL: URL
    public nonisolated let ttl: TimeInterval
    public nonisolated let maxEntries: Int

    private var loaded = false
    private var entries: [Entry] = []

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory()
            .appendingPathComponent(PopopxMeshAwaitingIdentityStore.fileName),
        ttl: TimeInterval = PopopxMeshAwaitingIdentityStore.defaultTTL,
        maxEntries: Int = PopopxMeshAwaitingIdentityStore.defaultMaxEntries
    ) {
        self.fileURL = fileURL
        self.ttl = ttl
        self.maxEntries = max(1, maxEntries)
    }

    public func noteAwaiting(contactId: Int64, now: Date = .now) {
        loadIfNeeded()
        let nowMs = Self.millis(now)
        entries.removeAll { $0.contactId == contactId }
        entries.append(Entry(contactId: contactId, notedAtMs: nowMs))
        prune(nowMs: nowMs)
        persist()
    }

    public func cancel(contactId: Int64) {
        loadIfNeeded()
        let before = entries.count
        entries.removeAll { $0.contactId == contactId }
        if entries.count != before { persist() }
    }

    /// The one contact waiting for its peer's mesh key, or nil when zero or several are waiting —
    /// an ambiguous ledger must never guess whose key a frame carries.
    public func claimForAdoption(now: Date = .now) -> Int64? {
        awaitingClaim(now: now)?.contactId
    }

    /// Like `claimForAdoption`, but also reports when the wait was noted, so a caller can tell a
    /// fresh waiting contact from a stale entry that predates an existing binding.
    public func awaitingClaim(now: Date = .now) -> (contactId: Int64, notedAt: Date)? {
        loadIfNeeded()
        prune(nowMs: Self.millis(now))
        guard entries.count == 1 else { return nil }
        let entry = entries[0]
        return (
            contactId: entry.contactId,
            notedAt: Date(timeIntervalSince1970: Double(entry.notedAtMs) / 1000)
        )
    }

    public func awaitingContactIds(now: Date = .now) -> [Int64] {
        loadIfNeeded()
        prune(nowMs: Self.millis(now))
        return entries.map(\.contactId)
    }

    public func clear() {
        loadIfNeeded()
        guard !entries.isEmpty else { return }
        entries = []
        persist()
    }

    private static func millis(_ date: Date) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1000).rounded())
    }

    private func prune(nowMs: Int64) {
        let ttlMs = Int64((max(0, ttl) * 1000).rounded())
        entries.removeAll { nowMs - $0.notedAtMs > ttlMs }
        if entries.count > maxEntries {
            entries.removeFirst(entries.count - maxEntries)
        }
    }

    private func loadIfNeeded() {
        guard !loaded else { return }
        loaded = true
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else {
            entries = []
            return
        }
        entries = stored.entries
    }

    private func persist() {
        let stored = Stored(schemaVersion: Self.schemaVersion, entries: entries)
        do {
            try PopopxMeshFileStore.write(stored, to: fileURL)
        } catch {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            guard let data = try? encoder.encode(stored) else { return }
            try? FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try? data.write(to: fileURL, options: [.atomic])
        }
    }
}
