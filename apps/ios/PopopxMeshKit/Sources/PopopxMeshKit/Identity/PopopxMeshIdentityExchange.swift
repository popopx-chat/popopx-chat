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
//  contact. An authenticated sender is bound only when the mapping table already ties that key
//  to a contact (a direct row, a `mesh_fp` from a scanned invite, or a key pinned over the SMP
//  chat); being a nearby neighbour is never evidence of which contact the sender is. The
//  awaiting ledger only records contacts still waiting for a key, for diagnostics.
//

import Foundation

public enum PopopxMeshIdentityAdoption: Hashable, Sendable {
    /// `newlyBound` is true only when this call wrote the direct mapping, which is the caller's cue
    /// to answer with its own `PPXID1:` once; an already-bound peer does not get a reply, so the
    /// exchange terminates after one round-trip.
    case adopted(contactId: Int64, meshPublicKeyHex: String, newlyBound: Bool)
    /// The carried key is not the key the Noise session authenticated; nothing is written.
    case unverifiedSender
    /// Verified sender, but no direct mapping or fingerprint ties its key to a contact.
    case unresolvedSender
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

    /// Binds the verified sender key to a contact through what the table already knows: a direct
    /// mapping or a `mesh_fp` pinned from a scanned invite. An authenticated neighbour whose key
    /// matches neither is ignored, mirroring Android's fail-closed
    /// `PopopxMeshContactLinkStore.adoptPublicKey`: the awaiting ledger only lists contacts still
    /// missing a key and is never evidence that an arbitrary nearby sender belongs to one of them.
    public static func adopt(
        carriedMeshPublicKeyHex: String,
        senderMeshPublicKeyHex: String,
        awaiting: PopopxMeshAwaitingIdentityStore,
        store: IdentityMappingStore
    ) async -> PopopxMeshIdentityAdoption {
        guard let senderHex = verifiedMeshPublicKeyHex(
            carriedHex: carriedMeshPublicKeyHex,
            senderMeshPublicKeyHex: senderMeshPublicKeyHex
        ) else {
            return .unverifiedSender
        }
        guard let contactId = await store.resolveContactId(forMeshPublicKeyHex: senderHex) else {
            return .unresolvedSender
        }
        if await store.mapping(forMeshPublicKeyHex: senderHex)?.contactId == contactId {
            await awaiting.cancel(contactId: contactId)
            return .adopted(
                contactId: contactId,
                meshPublicKeyHex: senderHex,
                newlyBound: false
            )
        }
        let fingerprint = fingerprintHex(forMeshPublicKeyHex: senderHex)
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
}

/// Contacts whose mesh key is not known yet. Persisted next to the other mesh cache files so a
/// relaunch between "contact created" and "peer's first frame" keeps the deferred state for
/// diagnostics; wiped with the rest of `Documents/popopx_mesh/` by the panic wipe. Entries are
/// never a basis for binding a neighbour's key — adoption requires a direct mapping or `mesh_fp`.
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
