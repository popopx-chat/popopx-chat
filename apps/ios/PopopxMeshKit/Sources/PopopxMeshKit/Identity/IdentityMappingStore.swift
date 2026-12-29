//
//  IdentityMappingStore.swift
//  PopopxMeshKit  —  module 1
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The bridge between two id spaces that otherwise never meet: a 64-hex Bluetooth mesh public key
//  (which only exists while a radio is in range) and a POPOPX `contactId` / pending-connection id
//  (which lives in the chat database). Keeping the table here means the mesh side never has to
//  open that database, and the app side never has to learn the mesh's key format.
//
//  The table is one JSON payload in the Keychain, written whole in one call. It is deliberately
//  not a file under `Documents/popopx_mesh/`: a plaintext list of which offline neighbour is which
//  of the user's contacts is exactly the kind of record that must not leave the device in a backup.
//

import CryptoKit
import Foundation

// The contract's `PopopxMeshKeychain` already implements the four methods exactly; it just does not
// claim the protocol, and its file may not be edited, so the conformance is stated here — the only
// place that can know the mapping table is the thing that consumes it.
extension PopopxMeshKeychain: PopopxMeshSecretStoring {}

/// What the app does when an offline peer asks to become a contact. Read by module 3 before it
/// touches the FFI, so the switch has one owner and one persisted value.
public enum MeshPairingPolicy: String, Codable, CaseIterable, Sendable {
    /// The default, and the safe answer for a radio anyone can switch on: an inbound request only
    /// raises the banner, and nothing reaches `/_connect` until the user approves it.
    case manualConfirm
    /// The exchange finishes on its own once the Bluetooth private session exists.
    case autoSilent
}

/// One row: a mesh key, the chat object it currently stands for, and how it got there.
public struct PopopxMeshContactMapping: Codable, Hashable, Sendable {
    /// Canonical lower-case hex, the same 64 characters `SYS_POPOPX_ACK:` carries.
    public let meshPublicKeyHex: String
    /// Nil until the pending connection becomes a real contact.
    public var contactId: Int64?
    /// The `PendingContactConnection.pccConnId` the offline `/_connect` produced; nil after the
    /// upgrade, so a stale id can never resolve to a chat again.
    public var tempConnId: Int64?
    public var createdAt: Date
    public var updatedAt: Date
    public var nickname: String?
    /// Optional SHA-256 fingerprint of the peer's mesh public key (`mesh_fp`) carried by the invite.
    public var meshFingerprintHex: String?

    public init(
        meshPublicKeyHex: String,
        contactId: Int64? = nil,
        tempConnId: Int64? = nil,
        createdAt: Date = .now,
        updatedAt: Date = .now,
        nickname: String? = nil,
        meshFingerprintHex: String? = nil
    ) {
        self.meshPublicKeyHex = meshPublicKeyHex
        self.contactId = contactId
        self.tempConnId = tempConnId
        self.createdAt = createdAt
        self.updatedAt = updatedAt
        self.nickname = nickname
        self.meshFingerprintHex = meshFingerprintHex
    }

    /// Bound to a pending connection only — module 6 lists these as "offline pairing, not yet a contact".
    public var isPending: Bool { contactId == nil && tempConnId != nil }
}

/// A `mesh_fp` binding learned from a scanned invite before the peer's full mesh public key is
/// known. Once the peer's announce arrives, the engine/health path can match the fingerprint and
/// attach the full key without a second confirmation.
public struct PopopxMeshFingerprintBinding: Codable, Hashable, Sendable {
    public let meshFingerprintHex: String
    public let contactId: Int64
    public var createdAt: Date
    public var updatedAt: Date
    public var nickname: String?

    public init(
        meshFingerprintHex: String,
        contactId: Int64,
        createdAt: Date = .now,
        updatedAt: Date = .now,
        nickname: String? = nil
    ) {
        self.meshFingerprintHex = meshFingerprintHex
        self.contactId = contactId
        self.createdAt = createdAt
        self.updatedAt = updatedAt
        self.nickname = nickname
    }
}

/// One case per panic-wipe step, because the caller has to know which step left something behind
/// on a device the user is afraid of losing.
public enum PopopxMeshWipeFailure: Hashable, Sendable {
    case keychain(reason: String)
    case preferences(reason: String)
    case cacheFiles(reason: String)
}

public struct PopopxMeshWipeReport: Hashable, Sendable {
    public let failures: [PopopxMeshWipeFailure]

    public init(failures: [PopopxMeshWipeFailure] = []) {
        self.failures = failures
    }

    public var isClean: Bool { failures.isEmpty }
}

/// Why the stored table could not be used as-is. Surfaced instead of swallowed, so a corrupt
/// payload can be repaired rather than silently replaced by an empty table.
public enum PopopxMappingPayloadIssue: Hashable, Sendable {
    case undecodablePayload(byteCount: Int)
    case keychainReadFailed(reason: String)
}

public enum IdentityMappingError: Error, Hashable, Sendable {
    case meshPublicKeyRejected(characterCount: Int)
    case keychainReadFailed(reason: String)
    case keychainWriteFailed(reason: String)
    /// The write failed *and* the previous payload could not be put back: the table may now be
    /// empty on a device that still shows bindings, which is the one case the user must hear about.
    case keychainRollbackFailed(reason: String)
    case payloadRejected(reason: String)
    /// Refusing to write is not a storage fault: when the old JSON cannot be read, the original payload must stay exactly as it was.
    case writeBlocked(issue: PopopxMappingPayloadIssue)
}

/// `contactId <-> meshPublicKey` is one-to-many: the same person can be reachable over Bluetooth
/// on two phones, and both keys must resolve to the one contact the user sees.
public actor IdentityMappingStore {
    public static let keychainService = "chat.popopx.mesh.identity-map"
    /// One account holds the whole table: a per-binding account would need N Keychain round trips
    /// per message and could half-commit a wipe.
    public static let keychainAccount = "identity-map.v1"
    public static let pairingPolicyDefaultsKey = "chat.popopx.mesh.pairingPolicy"
    public static let meshEnabledDefaultsKey = "chat.popopx.mesh.enabled"

    /// A nickname is stored here, not displayed by this layer, so it is clamped rather than
    /// validated: a peer-controlled string must not be able to grow the one Keychain item freely.
    public static let maxNicknameCharacters = 120

    public static let shared = IdentityMappingStore()

    /// The row is scoped to the chat database that wrote it: Keychain items outlive an app
    /// reinstall while the database does not, and a reinstalled app reading the old row would
    /// hand its rebuilt contacts the mesh keys of the discarded profile. The host injects a
    /// provider returning a short, irreversible digest of the current database passphrase
    /// (`keychainScopeDigest(forSecret:)`); the account becomes `<digest>.identity-map.v1`, and a
    /// change of scope drops the previous table from memory and reads the new scope's row, so a
    /// profile rebuilt in-process never inherits old bindings. Without a provider (package
    /// tests, non-app callers) the historical unscoped account is kept.
    public typealias KeychainScopeProvider = @Sendable () -> String?

    private nonisolated(unsafe) static var defaultKeychainScopeProvider: KeychainScopeProvider?

    /// Called once from the app at startup with a closure that reads the current database
    /// passphrase and digests it; the passphrase itself never enters an account name.
    public static func setKeychainScopeProvider(_ provider: KeychainScopeProvider?) {
        defaultKeychainScopeProvider = provider
    }

    public static func keychainScopeDigest(forSecret secret: String) -> String {
        let digest = SHA256.hash(data: Data(secret.utf8))
        return digest.prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    private let defaults: UserDefaults
    private let secrets: any PopopxMeshSecretStoring
    private let scopeProvider: KeychainScopeProvider?

    private var mappings: [String: PopopxMeshContactMapping] = [:]
    private var fingerprintBindings: [String: PopopxMeshFingerprintBinding] = [:]
    private var contactIndex: [Int64: Set<String>] = [:]
    private var pendingIndex: [Int64: Set<String>] = [:]
    private var loaded = false
    private var loadedAccount: String?
    private var payloadIssue: PopopxMappingPayloadIssue?
    private var preservedPayload: Data?

    public init(
        defaults: UserDefaults = .standard,
        secrets: any PopopxMeshSecretStoring = PopopxMeshKeychain.shared,
        scopeProvider: KeychainScopeProvider? = nil
    ) {
        self.defaults = defaults
        self.secrets = secrets
        self.scopeProvider = scopeProvider
    }

    /// The account for the current scope. A provider that yields no digest yet (database not
    /// open) gets its own row instead of the legacy unscoped one: reading that row before the
    /// database exists is exactly the reinstalled-app leak the scope closes.
    private var currentKeychainAccount: String {
        guard let provider = scopeProvider ?? Self.defaultKeychainScopeProvider else {
            return Self.keychainAccount
        }
        let scope = provider()?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return scope.isEmpty
            ? "pending-db.\(Self.keychainAccount)"
            : "\(scope).\(Self.keychainAccount)"
    }

    // MARK: - Switches

    /// Written through to `UserDefaults` immediately: a fuse that only took effect at the next
    /// launch would be worthless in panic mode.
    public var pairingPolicy: MeshPairingPolicy {
        get {
            MeshPairingPolicy(rawValue: defaults.string(forKey: Self.pairingPolicyDefaultsKey) ?? "") ?? .manualConfirm
        }
        set {
            defaults.set(newValue.rawValue, forKey: Self.pairingPolicyDefaultsKey)
            PopopxMeshLog.store.info("⚙️ pairing policy = \(newValue.rawValue, privacy: .public)")
        }
    }

    /// Global fuse, off by default: with this false the upper layers never start a radio at all,
    /// so the mesh cannot become reachable on a device whose owner has not said yes. Nothing seeds
    /// the key at launch; only the owner's switch (onboarding or settings) turns it on.
    public static func meshEnabledIsOn(defaults: UserDefaults = .standard) -> Bool {
        defaults.bool(forKey: meshEnabledDefaultsKey)
    }

    /// Global fuse, backed by `meshEnabledIsOn` / `updateMeshEnabled` below.
    public var meshEnabled: Bool {
        get { Self.meshEnabledIsOn(defaults: defaults) }
        set {
            defaults.set(newValue, forKey: Self.meshEnabledDefaultsKey)
            PopopxMeshLog.store.info("⚙️ mesh enabled = \(newValue, privacy: .public)")
        }
    }

    /// Assigning an actor's property from outside is not allowed and the switches are read by other
    /// actors, so the settings screen and module 3 go through these; they are the setters, callable.
    public func updatePairingPolicy(_ policy: MeshPairingPolicy) {
        pairingPolicy = policy
    }

    public func updateMeshEnabled(_ enabled: Bool) {
        meshEnabled = enabled
    }

    // MARK: - Reads

    /// A mesh key has one useful spelling, so the upper case a peer may send is folded instead of
    /// becoming a second row for the same person.
    public static func canonicalMeshPublicKeyHex(_ candidate: some StringProtocol) -> String? {
        guard PopopxMeshControlFrame.isMeshPublicKey(candidate) else { return nil }
        return candidate.lowercased()
    }

    public func contactId(forMeshPublicKeyHex candidate: String) -> Int64? {
        loadIfNeeded()
        guard let hex = Self.canonicalMeshPublicKeyHex(candidate) else { return nil }
        return mappings[hex]?.contactId
    }

    public func meshPublicKeyHexes(forContactId contactId: Int64) -> [String] {
        loadIfNeeded()
        return (contactIndex[contactId] ?? []).sorted()
    }

    public func contactId(forMeshFingerprintHex candidate: String) -> Int64? {
        loadIfNeeded()
        return fingerprintBindings[candidate.lowercased()]?.contactId
    }

    public func fingerprintBindings(forContactId contactId: Int64) -> [PopopxMeshFingerprintBinding] {
        loadIfNeeded()
        return fingerprintBindings.values
            .filter { $0.contactId == contactId }
            .sorted { $0.meshFingerprintHex < $1.meshFingerprintHex }
    }

    public func allFingerprintBindings() -> [PopopxMeshFingerprintBinding] {
        loadIfNeeded()
        return fingerprintBindings.values.sorted {
            if $0.createdAt != $1.createdAt { return $0.createdAt < $1.createdAt }
            return $0.meshFingerprintHex < $1.meshFingerprintHex
        }
    }

    /// Resolves a peer's announced mesh key to a contact even when only `mesh_fp` was bound at
    /// scan time: compute the key's fingerprint and consult the fingerprint table.
    public func resolveContactId(forMeshPublicKeyHex candidate: String) -> Int64? {
        if let direct = contactId(forMeshPublicKeyHex: candidate) { return direct }
        guard let hex = Self.canonicalMeshPublicKeyHex(candidate),
              let key = Data(popopxHex: hex) else { return nil }
        let fingerprint = PopopxMeshIdentity.fingerprintHex(publicKey: key)
        return contactId(forMeshFingerprintHex: fingerprint)
    }

    public func mapping(forMeshPublicKeyHex candidate: String) -> PopopxMeshContactMapping? {
        loadIfNeeded()
        guard let hex = Self.canonicalMeshPublicKeyHex(candidate) else { return nil }
        return mappings[hex]
    }

    /// The pending half of the table: what module 6 shows until `contactConnected` arrives.
    public func pendingMappings(forTempConnId tempConnId: Int64) -> [PopopxMeshContactMapping] {
        loadIfNeeded()
        return (pendingIndex[tempConnId] ?? [])
            .sorted()
            .compactMap { mappings[$0] }
    }

    public func allMappings() -> [PopopxMeshContactMapping] {
        loadIfNeeded()
        return mappings.values.sorted {
            if $0.createdAt != $1.createdAt { return $0.createdAt < $1.createdAt }
            return $0.meshPublicKeyHex < $1.meshPublicKeyHex
        }
    }

    /// The payload this store could not decode, kept verbatim so a later release can repair it
    /// instead of losing the bindings. Non-nil implies writes are blocked.
    public var preservedPayloadBytes: Data? {
        loadIfNeeded()
        return preservedPayload
    }

    public var storedPayloadIssue: PopopxMappingPayloadIssue? {
        loadIfNeeded()
        return payloadIssue
    }

    // MARK: - Writes

    /// Records an offline pairing right after `/_connect` produced the pending connection.
    @discardableResult
    public func bind(tempConnId: Int64, meshPublicKeyHex candidate: String, nickname: String?)
        throws(IdentityMappingError) -> PopopxMeshContactMapping
    {
        loadIfNeeded()
        guard let hex = Self.canonicalMeshPublicKeyHex(candidate) else {
            PopopxMeshLog.store.error(
                "🚫 bind refused: malformed mesh key (\(candidate.count, privacy: .public) characters)"
            )
            throw .meshPublicKeyRejected(characterCount: candidate.count)
        }
        let previous = mappings[hex]
        let mapping = PopopxMeshContactMapping(
            meshPublicKeyHex: hex,
            contactId: previous?.contactId,
            tempConnId: tempConnId,
            createdAt: previous?.createdAt ?? .now,
            updatedAt: .now,
            nickname: Self.clamped(nickname) ?? previous?.nickname
        )
        var next = mappings
        next[hex] = mapping
        try writeThrough(next)
        PopopxMeshLog.store.notice(
            "🔗 bound \(hex.prefix(8), privacy: .public) to pending connection :\(tempConnId, privacy: .public)"
        )
        return mapping
    }

    /// First-connect auto binding from a scanned invite: bind the new contact to the peer's mesh
    /// key and/or `mesh_fp` directly, with no pending connection step.
    @discardableResult
    public func bind(
        contactId: Int64,
        meshPublicKeyHex candidate: String,
        nickname: String?,
        meshFingerprintHex: String? = nil
    ) throws(IdentityMappingError) -> PopopxMeshContactMapping {
        loadIfNeeded()
        guard let hex = Self.canonicalMeshPublicKeyHex(candidate) else {
            throw .meshPublicKeyRejected(characterCount: candidate.count)
        }
        let fp = Self.canonicalFingerprint(meshFingerprintHex)
        let previous = mappings[hex]
        let mapping = PopopxMeshContactMapping(
            meshPublicKeyHex: hex,
            contactId: contactId,
            tempConnId: nil,
            createdAt: previous?.createdAt ?? .now,
            updatedAt: .now,
            nickname: Self.clamped(nickname) ?? previous?.nickname,
            meshFingerprintHex: fp ?? previous?.meshFingerprintHex
        )
        var next = mappings
        next[hex] = mapping
        var nextFP = fingerprintBindings
        if let fp {
            let existing = nextFP[fp]
            nextFP[fp] = PopopxMeshFingerprintBinding(
                meshFingerprintHex: fp,
                contactId: contactId,
                createdAt: existing?.createdAt ?? .now,
                updatedAt: .now,
                nickname: Self.clamped(nickname) ?? existing?.nickname
            )
        }
        try writeThrough(next, fingerprintBindings: nextFP)
        PopopxMeshLog.store.notice(
            "🔗 auto-bound \(hex.prefix(8), privacy: .public) to @\(contactId, privacy: .public)"
        )
        return mapping
    }

    /// Replaces everything a contact holds about a peer's mesh identity with one key and its
    /// fingerprint, in the same single Keychain write as `bind`. Used when a valid `PPXID1`
    /// beacon names a key the contact does not hold yet: the old rows are stale (a replaced
    /// device, or a mapping from a profile that no longer exists), and leaving them beside the
    /// new key would keep sealing to the old one.
    @discardableResult
    public func rebind(
        contactId: Int64,
        meshPublicKeyHex candidate: String,
        nickname: String?,
        meshFingerprintHex: String? = nil
    ) throws(IdentityMappingError) -> PopopxMeshContactMapping {
        loadIfNeeded()
        guard let hex = Self.canonicalMeshPublicKeyHex(candidate) else {
            throw .meshPublicKeyRejected(characterCount: candidate.count)
        }
        let fp = Self.canonicalFingerprint(meshFingerprintHex)
        var next = mappings
        let staleHexes = (contactIndex[contactId] ?? []).filter { $0 != hex }
        for staleHex in staleHexes { next[staleHex] = nil }
        let previous = next[hex]
        let mapping = PopopxMeshContactMapping(
            meshPublicKeyHex: hex,
            contactId: contactId,
            tempConnId: nil,
            createdAt: previous?.createdAt ?? .now,
            updatedAt: .now,
            nickname: Self.clamped(nickname) ?? previous?.nickname,
            meshFingerprintHex: fp ?? previous?.meshFingerprintHex
        )
        next[hex] = mapping
        var nextFP = fingerprintBindings
        let staleFingerprints = fingerprintBindings.values
            .filter { $0.contactId == contactId && $0.meshFingerprintHex != fp }
            .map(\.meshFingerprintHex)
        for staleFP in staleFingerprints { nextFP[staleFP] = nil }
        if let fp {
            let existing = nextFP[fp]
            nextFP[fp] = PopopxMeshFingerprintBinding(
                meshFingerprintHex: fp,
                contactId: contactId,
                createdAt: existing?.createdAt ?? .now,
                updatedAt: .now,
                nickname: Self.clamped(nickname) ?? existing?.nickname
            )
        }
        try writeThrough(next, fingerprintBindings: nextFP)
        PopopxMeshLog.store.notice(
            "♻️ rebound \(hex.prefix(8), privacy: .public) to @\(contactId, privacy: .public), replaced \(staleHexes.count, privacy: .public) key(s) \(staleFingerprints.count, privacy: .public) fingerprint(s)"
        )
        return mapping
    }

    @discardableResult
    public func bindFingerprint(
        contactId: Int64,
        meshFingerprintHex candidate: String,
        nickname: String? = nil
    ) throws(IdentityMappingError) -> PopopxMeshFingerprintBinding {
        loadIfNeeded()
        guard let fp = Self.canonicalFingerprint(candidate) else {
            throw .meshPublicKeyRejected(characterCount: candidate.count)
        }
        let existing = fingerprintBindings[fp]
        let binding = PopopxMeshFingerprintBinding(
            meshFingerprintHex: fp,
            contactId: contactId,
            createdAt: existing?.createdAt ?? .now,
            updatedAt: .now,
            nickname: Self.clamped(nickname) ?? existing?.nickname
        )
        var nextFP = fingerprintBindings
        nextFP[fp] = binding
        try writeThrough(mappings, fingerprintBindings: nextFP)
        PopopxMeshLog.store.notice(
            "🧬 bound mesh_fp \(fp.prefix(8), privacy: .public) to @\(contactId, privacy: .public)"
        )
        return binding
    }

    public static func canonicalFingerprint(_ candidate: String?) -> String? {
        guard let raw = candidate?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              PopopxMeshIdentity.isValidMeshFingerprint(raw) else { return nil }
        return raw
    }

    /// module 6 calls this when `contactConnected` (`Shared/Model/AppAPITypes.swift:1240`,
    /// `Contact.contactId`) names the pending connection: the row survives, the temporary id does not.
    /// - Returns: how many mesh keys moved onto the contact — more than one when the peer has
    ///  several radios.
    @discardableResult
    public func upgradePendingConnection(tempConnId: Int64, toFinalContactId contactId: Int64)
        throws(IdentityMappingError) -> Int
    {
        loadIfNeeded()
        let hexes = (pendingIndex[tempConnId] ?? []).sorted()
        guard !hexes.isEmpty else { return 0 }
        var next = mappings
        for hex in hexes {
            guard let current = next[hex] else { continue }
            next[hex] = PopopxMeshContactMapping(
                meshPublicKeyHex: hex,
                contactId: contactId,
                tempConnId: nil,
                createdAt: current.createdAt,
                updatedAt: .now,
                nickname: current.nickname,
                meshFingerprintHex: current.meshFingerprintHex
            )
        }
        try writeThrough(next)
        PopopxMeshLog.store.notice(
            "⬆️ upgraded \(hexes.count, privacy: .public) binding(s) from pending :\(tempConnId, privacy: .public) to @\(contactId, privacy: .public)"
        )
        return hexes.count
    }

    @discardableResult
    public func unbind(meshPublicKeyHex candidate: String) throws(IdentityMappingError) -> Bool {
        loadIfNeeded()
        guard let hex = Self.canonicalMeshPublicKeyHex(candidate), let removed = mappings[hex] else { return false }
        var next = mappings
        next[hex] = nil
        var nextFP = fingerprintBindings
        // The `mesh_fp` row is the same key's second identity in this table: `resolveContactId`
        // still answers for it after the direct row is gone, and the next peer appearance would
        // bind the key straight back. Drop the stored fingerprint and the one the key hashes to.
        let ownFingerprints = [removed.meshFingerprintHex, PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: hex)]
            .compactMap { $0 }
        for fp in Set(ownFingerprints) where !next.values.contains(where: { $0.meshFingerprintHex == fp }) {
            nextFP[fp] = nil
        }
        try writeThrough(next, fingerprintBindings: nextFP)
        PopopxMeshLog.store.notice("✂️ unbound \(hex.prefix(8), privacy: .public)")
        return true
    }

    /// Drops every `mesh_fp` row. The settings page lists direct key rows only, so a fingerprint
    /// pinned earlier (a scanned invite, a face-to-face pairing) must be cleared explicitly or
    /// `resolveContactId` keeps answering for peers the owner just removed.
    @discardableResult
    public func unbindAllFingerprintBindings() throws(IdentityMappingError) -> Int {
        loadIfNeeded()
        let removed = fingerprintBindings.count
        guard removed > 0 else { return 0 }
        try writeThrough(mappings, fingerprintBindings: [:])
        PopopxMeshLog.store.notice("✂️ unbound \(removed, privacy: .public) mesh_fp binding(s)")
        return removed
    }

    /// A deleted contact takes every one of that peer's radios with it.
    @discardableResult
    public func unbindAll(forContactId contactId: Int64) throws(IdentityMappingError) -> Int {
        loadIfNeeded()
        let hexes = contactIndex[contactId] ?? []
        let fps = Set(fingerprintBindings.values.filter { $0.contactId == contactId }.map(\.meshFingerprintHex))
        guard !hexes.isEmpty || !fps.isEmpty else { return 0 }
        var next = mappings
        for hex in hexes { next[hex] = nil }
        var nextFP = fingerprintBindings
        for fp in fps { nextFP[fp] = nil }
        try writeThrough(next, fingerprintBindings: nextFP)
        PopopxMeshLog.store.notice("✂️ unbound \(hexes.count + fps.count, privacy: .public) mesh binding(s) of @\(contactId, privacy: .public)")
        return hexes.count + fps.count
    }

    /// Panic mode: everything this package remembered, gone, in one call that never stops early.
    ///
    /// Every step runs even after a failure and its error is collected, because a wipe that
    /// reported success after doing half the job would be worse than one that admitted the rest —
    /// the caller acts on `isClean`. The in-memory table goes first so no reader can take a binding
    /// out of this process while the Keychain and disk copies are still being removed.
    public func emergencyWipeAllMappings() -> PopopxMeshWipeReport {
        var failures: [PopopxMeshWipeFailure] = []

        apply([:])
        fingerprintBindings = [:]
        preservedPayload = nil
        payloadIssue = nil
        loaded = true
        loadedAccount = currentKeychainAccount

        do {
            try secrets.removeAll(service: Self.keychainService)
        } catch {
            failures.append(.keychain(reason: Self.describe(error)))
        }

        defaults.removeObject(forKey: Self.pairingPolicyDefaultsKey)
        defaults.removeObject(forKey: Self.meshEnabledDefaultsKey)
        if defaults.object(forKey: Self.pairingPolicyDefaultsKey) != nil
            || defaults.object(forKey: Self.meshEnabledDefaultsKey) != nil
        {
            failures.append(.preferences(reason: "mesh switches survived removeObject"))
        }

        do {
            try Self.removeMeshCacheFiles()
        } catch {
            failures.append(.cacheFiles(reason: Self.describe(error)))
        }

        PopopxMeshLog.store.error("🧨 identity map wiped — \(failures.count, privacy: .public) step(s) failed")
        return PopopxMeshWipeReport(failures: failures)
    }

    // MARK: - Storage

    /// Rebuilding both reverse indexes from the one dictionary, instead of patching them per
    /// operation, is what makes "delete one side and the other follows" true by construction
    /// rather than by discipline.
    private func apply(_ next: [String: PopopxMeshContactMapping]) {
        mappings = next
        var contacts: [Int64: Set<String>] = [:]
        var pending: [Int64: Set<String>] = [:]
        for (hex, mapping) in next {
            if let contactId = mapping.contactId {
                contacts[contactId, default: []].insert(hex)
            } else if let tempConnId = mapping.tempConnId {
                pending[tempConnId, default: []].insert(hex)
            }
        }
        contactIndex = contacts
        pendingIndex = pending
    }

    private struct Snapshot: Codable {
        let schemaVersion: Int
        let mappings: [PopopxMeshContactMapping]
        let fingerprintBindings: [PopopxMeshFingerprintBinding]?
    }

    /// Backup before write: the payload currently in the Keychain is read first and put back if
    /// the new one is refused, so a failed upgrade leaves the table exactly as it was. The table
    /// is only swapped in memory once the Keychain has accepted it — the two copies cannot drift.
    private func writeThrough(
        _ next: [String: PopopxMeshContactMapping],
        fingerprintBindings nextFingerprints: [String: PopopxMeshFingerprintBinding]? = nil
    ) throws(IdentityMappingError) {
        loadIfNeeded()
        let account = currentKeychainAccount
        if let issue = payloadIssue {
            PopopxMeshLog.store.error(
                "🚫 write refused, stored payload preserved: \(String(describing: issue), privacy: .public)"
            )
            throw .writeBlocked(issue: issue)
        }
        let sorted = next.values.sorted { $0.meshPublicKeyHex < $1.meshPublicKeyHex }
        let payload: Data
        do {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            encoder.dateEncodingStrategy = .iso8601
            let fingerprints = (nextFingerprints ?? fingerprintBindings).values
                .sorted { $0.meshFingerprintHex < $1.meshFingerprintHex }
            payload = try encoder.encode(
                Snapshot(
                    schemaVersion: 1,
                    mappings: sorted,
                    fingerprintBindings: fingerprints.isEmpty ? nil : fingerprints
                )
            )
        } catch {
            throw .payloadRejected(reason: Self.describe(error))
        }

        let backup: Data?
        do {
            backup = try secrets.data(service: Self.keychainService, account: account)
        } catch {
            throw .keychainReadFailed(reason: Self.describe(error))
        }

        do {
            try secrets.set(payload, service: Self.keychainService, account: account)
        } catch {
            do {
                if let backup {
                    try secrets.set(backup, service: Self.keychainService, account: account)
                } else {
                    try secrets.remove(service: Self.keychainService, account: account)
                }
            } catch {
                throw .keychainRollbackFailed(reason: Self.describe(error))
            }
            throw .keychainWriteFailed(reason: Self.describe(error))
        }
        apply(next)
        if let nextFingerprints { fingerprintBindings = nextFingerprints }
    }

    private func loadIfNeeded() {
        let account = currentKeychainAccount
        if loaded && loadedAccount != account {
            // The database behind the table changed (new profile, rebuilt or replaced database):
            // the previous scope's rows must not survive in memory for even one read.
            PopopxMeshLog.store.notice(
                "🔀 identity map account switched — \(Self.accountTag(self.loadedAccount ?? ""), privacy: .public) → \(Self.accountTag(account), privacy: .public), reloading"
            )
            apply([:])
            fingerprintBindings = [:]
            payloadIssue = nil
            preservedPayload = nil
            loaded = false
        }
        guard !loaded else { return }
        loaded = true
        loadedAccount = account
        let accountTag = Self.accountTag(account)
        let payload: Data?
        do {
            payload = try secrets.data(service: Self.keychainService, account: account)
        } catch {
            payloadIssue = .keychainReadFailed(reason: Self.describe(error))
            PopopxMeshLog.store.error("❌ identity map unreadable: \(String(describing: error), privacy: .public) account=\(accountTag, privacy: .public)")
            return
        }
        guard let payload else {
            PopopxMeshLog.store.notice("📖 identity map empty — no stored row account=\(accountTag, privacy: .public)")
            return
        }
        do {
            let decoder = JSONDecoder()
            decoder.dateDecodingStrategy = .iso8601
            let snapshot = try decoder.decode(Snapshot.self, from: payload)
            apply(Dictionary(uniqueKeysWithValues: snapshot.mappings.map { ($0.meshPublicKeyHex, $0) }))
            fingerprintBindings = Dictionary(
                uniqueKeysWithValues: (snapshot.fingerprintBindings ?? []).map { ($0.meshFingerprintHex, $0) }
            )
            PopopxMeshLog.store.notice("📖 identity map loaded — \(snapshot.mappings.count, privacy: .public) binding(s), \(self.fingerprintBindings.count, privacy: .public) fingerprint(s) account=\(accountTag, privacy: .public)")
        } catch {
            preservedPayload = payload
            payloadIssue = .undecodablePayload(byteCount: payload.count)
            PopopxMeshLog.store.error(
                "⚠️ identity payload of \(payload.count, privacy: .public) bytes did not decode — kept verbatim, writes blocked until repaired account=\(accountTag, privacy: .public)"
            )
        }
    }

    /// A non-secret discriminator for diagnostics: tells the legacy, pending and digest-scoped rows
    /// apart in a log without printing an account name derived from the database passphrase.
    private static func accountTag(_ account: String) -> String {
        if account == keychainAccount { return "legacy" }
        if account == "pending-db.\(keychainAccount)" { return "pending" }
        let digest = SHA256.hash(data: Data("popopx-identity-account:\(account)".utf8))
        return "scoped-" + digest.prefix(3).map { String(format: "%02x", $0) }.joined()
    }

    private static func clamped(_ nickname: String?) -> String? {
        guard let nickname else { return nil }
        return String(nickname.prefix(maxNicknameCharacters))
    }

    /// A missing mesh directory is the clean case — nothing was ever cached. Each file is removed
    /// on its own so one stuck entry cannot leave the rest of the cache behind in a panic wipe.
    private static func removeMeshCacheFiles() throws {
        let directory = PopopxMeshPaths.meshDirectory()
        guard FileManager.default.fileExists(atPath: directory.path) else { return }
        let children = try FileManager.default.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: nil,
            options: [.skipsHiddenFiles]
        )
        var stuck: [String] = []
        for child in children {
            do {
                try FileManager.default.removeItem(at: child)
            } catch {
                stuck.append(child.lastPathComponent)
            }
        }
        guard stuck.isEmpty else {
            throw PopopxMeshStorageError.writeFailed(
                path: directory.path,
                underlying: "retained \(stuck.count) file(s)"
            )
        }
    }

    private static func describe(_ error: Error) -> String {
        String(describing: error)
    }
}
