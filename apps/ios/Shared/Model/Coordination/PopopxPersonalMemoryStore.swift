//
//  PopopxPersonalMemoryStore.swift
//  POPOPX (iOS)
//
//  The shelf the AI lanes read from: layered personal / project / session memories, every record
//  sealed with AES-256-GCM under a Keychain-held master key before a byte reaches the disk. The
//  store is also a `PopopxPanicWipeHostPurge`, so the shelf dies inside the wipe's mesh-sandbox
//  step instead of surviving a deletion the user consented to.
//
//  Why AES-GCM and not a database: the store is small (a personal shelf, not a transcript), so
//  one sealed file per record is the whole format, zero new dependencies, and the same code path
//  runs on device and simulator.
//

import CryptoKit
import Foundation
import PopopxMeshKit
import PopopxMeshUI

// MARK: - Scopes and records

/// Which shelf a memory sits on. `personal` spans the whole app; `project` and `session` narrow to
/// one topic or one chat, so recall never has to guess what the user meant by "remember".
enum PopopxMemoryScope: Hashable, Codable, Sendable {
    case personal
    case project(String)
    case session(chatId: Int64)
}

/// One memory, before and after sealing. The scope lives inside the sealed payload, never in a
/// filename: a chat id on disk would be metadata the encryption was supposed to hide.
struct PopopxMemoryRecord: Codable, Equatable, Sendable {
    let scope: PopopxMemoryScope
    let text: String
    let createdAt: Date
}

// MARK: - Errors

enum PopopxMemoryStoreError: Error, Equatable {
    /// AES.GCM.seal produced no combined representation — the only way that happens is a bug.
    case sealFailed
}

// MARK: - Store

/// One directory of sealed records plus the Keychain key that opens them.
///
/// `Sendable` without caveats: every stored property is immutable, the Keychain helper behind
/// `PopopxMeshSecretStoring` is the package's own `Sendable` implementation, and the only shared
/// mutable state — first-use key minting — is serialized by a static lock so two concurrent writers
/// can never mint two different keys and lose one record's bytes.
final class PopopxPersonalMemoryStore: Sendable {
    static let shared = PopopxPersonalMemoryStore()

    /// The Keychain identity of the master key. `WhenUnlockedThisDeviceOnly` comes from
    /// `PopopxMeshKeychain`: never backed up, never migratable to another device.
    static let keychainService = "popopx.memory"
    static let keychainAccount = "master-key"

    /// Bound as the AES-GCM AAD. The scope and record id are deliberately *not* authenticated:
    /// binding them would require storing them next to the ciphertext for the decryptor to read,
    /// which is exactly the metadata the sealed shelf exists to not leak. The version tag still
    /// makes a future format change fail closed instead of mis-decrypting.
    private static let aad = Data("popxmem:v1".utf8)

    private static let recordExtension = "mem"
    private static let keyLock = NSLock()

    let directory: URL
    private let secrets: any PopopxMeshSecretStoring
    /// nil reads and writes the real Keychain; a test injects a fixed key so no real item is touched.
    private let injectedKey: SymmetricKey?
    private let deleter: PopopxMeshSecureDeleter

    /// The app's own shelf: `Documents/popopx_memory/`, separate from the mesh sandbox so neither
    /// wipe step depends on the other's path.
    static var defaultDirectory: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("popopx_memory", isDirectory: true)
    }

    init(
        directory: URL = PopopxPersonalMemoryStore.defaultDirectory,
        secrets: any PopopxMeshSecretStoring = PopopxMeshKeychain.shared,
        key: SymmetricKey? = nil,
        deleter: PopopxMeshSecureDeleter = PopopxMeshSecureDeleter()
    ) {
        self.directory = directory
        self.secrets = secrets
        self.injectedKey = key
        self.deleter = deleter
    }

    // MARK: Writing and reading

    /// Seals one memory and writes it as its own file. `now` is a seam for tests; production
    /// callers use the clock.
    func remember(_ text: String, scope: PopopxMemoryScope, now: Date = .now) throws {
        let record = PopopxMemoryRecord(scope: scope, text: text, createdAt: now)
        let sealed = try seal(record)
        let url = directory
            .appendingPathComponent(UUID().uuidString.lowercased())
            .appendingPathExtension(Self.recordExtension)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // Shipper protection class on device; the simulator host refuses it for unsigned test
        // processes, so the relaxed class is simulator-only and a documented deviation.
        #if targetEnvironment(simulator)
        try sealed.write(to: url, options: .atomic)
        #else
        try sealed.write(to: url, options: [.atomic, .completeFileProtection])
        #endif
    }

    /// Every memory on one shelf, newest first. Scans the whole directory because filenames carry
    /// no scope — see the AAD note above; the shelf is small by design.
    func recall(_ scope: PopopxMemoryScope, limit: Int = 50) throws -> [String] {
        try records()
            .filter { $0.scope == scope }
            .sorted { $0.createdAt > $1.createdAt }
            .prefix(limit)
            .map(\.text)
    }

    /// Removes every record on one shelf; returns how many were removed.
    @discardableResult
    func forget(_ scope: PopopxMemoryScope) throws -> Int {
        var removed = 0
        for (url, record) in try recordFiles() where record.scope == scope {
            try FileManager.default.removeItem(at: url)
            removed += 1
        }
        return removed
    }

    /// Erases the whole shelf: overwrite-and-remove every file, then drop the master key. Safe to
    /// call with nothing on disk; returns the paths whose bytes were overwritten.
    @discardableResult
    func purge() throws -> [String] {
        let erased = try deleter.erase(directoryAt: directory)
        if injectedKey == nil {
            try secrets.removeAll(service: Self.keychainService)
        }
        return erased
    }

    // MARK: Cipher

    private func seal(_ record: PopopxMemoryRecord) throws -> Data {
        let json = try JSONEncoder().encode(record)
        let sealed = try AES.GCM.seal(json, using: try masterKey(), authenticating: Self.aad)
        guard let combined = sealed.combined else {
            throw PopopxMemoryStoreError.sealFailed
        }
        return combined
    }

    private func open(_ data: Data) throws -> PopopxMemoryRecord {
        let box = try AES.GCM.SealedBox(combined: data)
        let json = try AES.GCM.open(box, using: try masterKey(), authenticating: Self.aad)
        return try JSONDecoder().decode(PopopxMemoryRecord.self, from: json)
    }

    private func masterKey() throws -> SymmetricKey {
        if let injectedKey { return injectedKey }
        Self.keyLock.lock()
        defer { Self.keyLock.unlock() }
        if let existing = try secrets.data(service: Self.keychainService, account: Self.keychainAccount) {
            return SymmetricKey(data: existing)
        }
        let minted = SymmetricKey(size: .bits256)
        try secrets.set(minted.withUnsafeBytes { Data($0) }, service: Self.keychainService, account: Self.keychainAccount)
        return minted
    }

    // MARK: Directory plumbing

    private func records() throws -> [PopopxMemoryRecord] {
        try recordFiles().map(\.record)
    }

    private func recordFiles() throws -> [(url: URL, record: PopopxMemoryRecord)] {
        guard FileManager.default.fileExists(atPath: directory.path) else { return [] }
        let urls = try FileManager.default.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: nil,
            options: [.skipsHiddenFiles]
        )
        return try urls
            .filter { $0.pathExtension == Self.recordExtension }
            .map { url in (url, try open(try Data(contentsOf: url))) }
    }
}

// MARK: - Panic wipe

extension PopopxPersonalMemoryStore: PopopxPanicWipeHostPurge {
    var purgePath: String { directory.path }

    func panicWipePurge() async throws -> [String] {
        try purge()
    }
}
