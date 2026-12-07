//
//  PopopxMNNModelManager.swift
//  POPOPX (iOS)
//
//  Tier 3 of the ladder, the semi-static half: the signed model catalog and the on-demand
//  weight downloader. No weight byte ever enters the repository or the .ipa — the catalog is a
//  signed envelope of Hugging Face URLs plus SHA-256 digests, and installation is a streamed
//  download → size check → SHA-256 check → chunked AES-256-GCM seal, in that order. A byte that
//  fails any check never becomes an installed model, and a half-finished install never becomes
//  visible because the manifest is written last, atomically.
//
//  Storage shape:
//    Application Support/popopx_models/
//      installed.json                     (ids, paths, digests; no weights)
//      models/<model-id>/<path>.ppxseal   (chunked AEAD, one sealed file per weight file)
//
//  The Keychain key lives under `popopx.models` and dies with Panic Wipe, together with every
//  sealed file and the decrypted working copy — the manager is a `PopopxPanicWipeHostPurge`.
//
//  The chunked format (`PPXMNN1`) exists because a weight file is gigabytes: sealing has to be
//  streamed in 1 MiB chunks with an independent GCM nonce per chunk and a file-specific AAD, so
//  a truncated or re-ordered file fails closed instead of mis-decrypting.
//

import CryptoKit
import Foundation
import PopopxMeshKit
import PopopxMeshUI

// MARK: - Catalog types

struct PopopxMNNModelFile: Codable, Equatable, Sendable {
    let path: String
    let url: String
    let sha256: String
    let bytes: Int64
}

struct PopopxMNNModelEntry: Codable, Equatable, Sendable, Identifiable {
    let id: String
    let displayName: String
    let license: String
    let quantization: String
    let parametersBillion: Double
    let contextLength: Int
    let files: [PopopxMNNModelFile]

    var totalBytes: Int64 { files.reduce(0) { $0 + $1.bytes } }
}

struct PopopxMNNModelManifest: Codable, Equatable, Sendable {
    let version: Int
    let generatedAtMs: Int64
    let models: [PopopxMNNModelEntry]
}

/// The signed envelope the app embeds. `payload` is base64 of the manifest JSON exactly as it
/// was signed; the verifier checks the signature over those bytes before decoding anything.
struct PopopxMNNCatalogEnvelope: Codable, Equatable, Sendable {
    let keyId: String
    let payload: String
    let sig: String
}

enum PopopxMNNCatalogError: Error, Equatable {
    case unreadable
    case malformedEnvelope
    case unsupportedKey(String)
    case invalidSignature
    case malformedManifest
}

struct PopopxMNNCatalogVerifier: Sendable {
    static let pinnedKeyId = "mnn-catalog-v1"
    /// Ed25519 public key for the catalog envelope. The private seed lives outside the repo
    /// (see `Vendor/mnn/README.md`); rotating it means re-signing the bundled envelope.
    static let pinnedPublicKeyBase64 = "9cH1WrAXEjFL3vbHFaZvhUK7MA50hRWVUh8u6AUbq94="

    let keyId: String
    let publicKeyBase64: String

    init(keyId: String = PopopxMNNCatalogVerifier.pinnedKeyId,
         publicKeyBase64: String = PopopxMNNCatalogVerifier.pinnedPublicKeyBase64) {
        self.keyId = keyId
        self.publicKeyBase64 = publicKeyBase64
    }

    func verify(_ data: Data) throws -> PopopxMNNModelManifest {
        let envelope: PopopxMNNCatalogEnvelope
        do {
            envelope = try JSONDecoder().decode(PopopxMNNCatalogEnvelope.self, from: data)
        } catch {
            throw PopopxMNNCatalogError.malformedEnvelope
        }
        guard envelope.keyId == keyId else { throw PopopxMNNCatalogError.unsupportedKey(envelope.keyId) }
        guard let payload = Data(base64Encoded: envelope.payload),
              let signature = Data(base64Encoded: envelope.sig),
              let keyData = Data(base64Encoded: publicKeyBase64),
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: keyData)
        else {
            throw PopopxMNNCatalogError.malformedEnvelope
        }
        guard key.isValidSignature(signature, for: payload) else {
            throw PopopxMNNCatalogError.invalidSignature
        }
        let manifest: PopopxMNNModelManifest
        do {
            manifest = try JSONDecoder().decode(PopopxMNNModelManifest.self, from: payload)
        } catch {
            throw PopopxMNNCatalogError.malformedManifest
        }
        guard !manifest.models.isEmpty,
              manifest.models.allSatisfy({ model in
                  !model.id.isEmpty && !model.files.isEmpty && model.files.allSatisfy { file in
                      file.sha256.count == 64 && file.bytes > 0 && file.url.hasPrefix("https://")
                  }
              })
        else {
            throw PopopxMNNCatalogError.malformedManifest
        }
        return manifest
    }
}

// MARK: - Installed types

struct PopopxMNNInstalledFile: Codable, Equatable, Sendable {
    let path: String
    let sha256: String
    let bytes: Int64
}

struct PopopxMNNInstalledModel: Codable, Equatable, Sendable, Identifiable {
    let id: String
    let displayName: String
    let files: [PopopxMNNInstalledFile]
    let sealedAtMs: Int64

    var totalBytes: Int64 { files.reduce(0) { $0 + $1.bytes } }
}

// MARK: - Errors

enum PopopxMNNError: Error, Equatable {
    case catalogUnavailable
    case unknownModel(String)
    case invalidPath(String)
    case notEnoughSpace(required: Int64)
    case downloadFailed(path: String)
    case sizeMismatch(path: String)
    case digestMismatch(path: String)
    case sealFailed(path: String)
    case manifestUnreadable
    case notInstalled(String)
}

/// The live transport's only non-network failure: a non-200 answer.
enum PopopxMNNTransportError: Error, Equatable {
    case badStatus(Int)
}

// MARK: - Chunked AEAD

/// `PPXMNN1` container: magic(7) ‖ u32le chunkBytes ‖ u32le chunkCount ‖ u64le plainBytes ‖
/// noncePrefix(8), then per chunk u32le(sealedLength) ‖ (nonce12 ‖ ciphertext ‖ tag).
/// Nonce = prefix ‖ u32be(index); AAD binds the model, the file path and the chunk index.
struct PopopxMNNSealer {
    static let magic = Data("PPXMNN1".utf8)
    static let chunkAADPrefix = "popopx-mnn-chunk-v1|"

    let key: SymmetricKey
    let chunkBytes: Int

    init(key: SymmetricKey, chunkBytes: Int = 1 << 20) {
        self.key = key
        self.chunkBytes = max(1024, chunkBytes)
    }

    static func sealedFilename(for path: String) -> String { path + ".ppxseal" }

    static func chunkAAD(fileAAD: String, index: Int) -> Data {
        Data("\(chunkAADPrefix)\(fileAAD)|\(index)".utf8)
    }

    func seal(plainURL: URL, to sealedURL: URL, fileAAD: String) throws {
        let plainBytes = try Self.fileSize(plainURL)
        let chunkCount = Int((plainBytes + Int64(chunkBytes) - 1) / Int64(chunkBytes))
        let prefix = Self.randomNoncePrefix()

        guard FileManager.default.createFile(atPath: sealedURL.path, contents: nil) else {
            throw PopopxMNNError.sealFailed(path: plainURL.lastPathComponent)
        }
        let input = try FileHandle(forReadingFrom: plainURL)
        let output = try FileHandle(forWritingTo: sealedURL)
        defer {
            try? input.close()
            try? output.close()
        }

        var header = Self.magic
        header.append(Self.u32le(UInt32(chunkBytes)))
        header.append(Self.u32le(UInt32(chunkCount)))
        header.append(Self.u64le(UInt64(plainBytes)))
        header.append(prefix)
        try output.write(contentsOf: header)

        for index in 0..<chunkCount {
            let plain = try input.read(upToCount: chunkBytes) ?? Data()
            let nonce = try AES.GCM.Nonce(data: prefix + Self.u32be(UInt32(index)))
            let box = try AES.GCM.seal(
                plain,
                using: key,
                nonce: nonce,
                authenticating: Self.chunkAAD(fileAAD: fileAAD, index: index)
            )
            guard let combined = box.combined else {
                throw PopopxMNNError.sealFailed(path: plainURL.lastPathComponent)
            }
            var framed = Self.u32le(UInt32(combined.count))
            framed.append(combined)
            try output.write(contentsOf: framed)
        }
    }

    func open(sealedURL: URL, to plainURL: URL, fileAAD: String) throws {
        let input = try FileHandle(forReadingFrom: sealedURL)
        defer { try? input.close() }

        guard let header = try input.read(upToCount: 31), header.count == 31,
              header.prefix(7) == Self.magic
        else {
            throw PopopxMNNError.manifestUnreadable
        }
        let storedChunkBytes = Int(Self.readU32le(header, at: 7))
        let chunkCount = Int(Self.readU32le(header, at: 11))
        let plainBytes = Self.readU64le(header, at: 15)
        let prefix = header.subdata(in: 23..<31)
        guard storedChunkBytes == chunkBytes else {
            throw PopopxMNNError.manifestUnreadable
        }

        guard FileManager.default.createFile(atPath: plainURL.path, contents: nil) else {
            throw PopopxMNNError.manifestUnreadable
        }
        let output = try FileHandle(forWritingTo: plainURL)
        defer { try? output.close() }

        var written: Int64 = 0
        for index in 0..<chunkCount {
            guard let lengthData = try input.read(upToCount: 4), lengthData.count == 4 else {
                throw PopopxMNNError.manifestUnreadable
            }
            let length = Int(Self.readU32le(lengthData, at: 0))
            guard let combined = try input.read(upToCount: length), combined.count == length else {
                throw PopopxMNNError.manifestUnreadable
            }
            let nonce = try AES.GCM.Nonce(data: prefix + Self.u32be(UInt32(index)))
            let box = try AES.GCM.SealedBox(combined: combined)
            guard Data(box.nonce) == Data(nonce) else {
                throw PopopxMNNError.manifestUnreadable
            }
            let plain = try AES.GCM.open(
                box,
                using: key,
                authenticating: Self.chunkAAD(fileAAD: fileAAD, index: index)
            )
            try output.write(contentsOf: plain)
            written += Int64(plain.count)
        }
        guard written == plainBytes else {
            throw PopopxMNNError.manifestUnreadable
        }
    }

    static func fileSize(_ url: URL) throws -> Int64 {
        let values = try url.resourceValues(forKeys: [.fileSizeKey])
        return Int64(values.fileSize ?? 0)
    }

    private static func randomNoncePrefix() -> Data {
        Data((0..<8).map { _ in UInt8.random(in: .min ... .max) })
    }

    private static func u32le(_ value: UInt32) -> Data {
        withUnsafeBytes(of: value.littleEndian) { Data($0) }
    }

    private static func u64le(_ value: UInt64) -> Data {
        withUnsafeBytes(of: value.littleEndian) { Data($0) }
    }

    private static func u32be(_ value: UInt32) -> Data {
        withUnsafeBytes(of: value.bigEndian) { Data($0) }
    }

    private static func readU32le(_ data: Data, at offset: Int) -> UInt32 {
        data.subdata(in: offset..<(offset + 4)).withUnsafeBytes { $0.loadUnaligned(as: UInt32.self) }.littleEndian
    }

    private static func readU64le(_ data: Data, at offset: Int) -> UInt64 {
        data.subdata(in: offset..<(offset + 8)).withUnsafeBytes { $0.loadUnaligned(as: UInt64.self) }.littleEndian
    }
}

// MARK: - Transport

protocol PopopxMNNFileTransport: Sendable {
    /// Streams `url` to `destination`; `progress` receives cumulative bytes for this file.
    func download(_ url: URL, to destination: URL, progress: @escaping @Sendable (Int64) -> Void) async throws
}

/// URLSession-backed transport. One ephemeral session per file; progress comes from the
/// download delegate, so the engines page can animate without polling the file system.
final class PopopxURLSessionFileTransport: PopopxMNNFileTransport, @unchecked Sendable {
    func download(_ url: URL, to destination: URL, progress: @escaping @Sendable (Int64) -> Void) async throws {
        let runner = Runner(destination: destination, progress: progress)
        try await runner.run(url)
    }

    private final class Runner: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
        private let destination: URL
        private let progress: @Sendable (Int64) -> Void
        private let lock = NSLock()
        private var continuation: CheckedContinuation<Void, Error>?
        private var finished = false
        private var session: URLSession?

        init(destination: URL, progress: @escaping @Sendable (Int64) -> Void) {
            self.destination = destination
            self.progress = progress
        }

        func run(_ url: URL) async throws {
            try await withCheckedThrowingContinuation { continuation in
                lock.lock()
                self.continuation = continuation
                lock.unlock()
                let configuration = URLSessionConfiguration.ephemeral
                configuration.timeoutIntervalForRequest = 60
                let session = URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
                self.session = session
                session.downloadTask(with: url).resume()
            }
        }

        private func finish(_ result: Result<Void, Error>) {
            lock.lock()
            guard !finished, let continuation else {
                lock.unlock()
                return
            }
            finished = true
            self.continuation = nil
            let session = self.session
            self.session = nil
            lock.unlock()
            session?.invalidateAndCancel()
            continuation.resume(with: result)
        }

        func urlSession(
            _ session: URLSession,
            downloadTask: URLSessionDownloadTask,
            didWriteData bytesWritten: Int64,
            totalBytesWritten: Int64,
            totalBytesExpectedToWrite: Int64
        ) {
            progress(totalBytesWritten)
        }

        func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
            if let response = downloadTask.response as? HTTPURLResponse, response.statusCode != 200 {
                finish(.failure(PopopxMNNTransportError.badStatus(response.statusCode)))
                return
            }
            do {
                try? FileManager.default.removeItem(at: destination)
                try FileManager.default.moveItem(at: location, to: destination)
            } catch {
                finish(.failure(error))
            }
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            if let error {
                finish(.failure(error))
            } else {
                finish(.success(()))
            }
        }
    }
}

// MARK: - Manager

final class PopopxMNNModelManager: @unchecked Sendable {
    static let shared = PopopxMNNModelManager()

    static let keychainService = "popopx.models"
    static let keychainAccount = "weights-key"
    private static let manifestName = "installed.json"
    private static let modelsDirName = "models"
    private static let keyLock = NSLock()

    let rootDirectory: URL
    private let secrets: any PopopxMeshSecretStoring
    private let injectedKey: SymmetricKey?
    private let deleter: PopopxMeshSecureDeleter
    private let transport: any PopopxMNNFileTransport
    private let catalogEnvelope: @Sendable () -> Data?
    private let verifier: PopopxMNNCatalogVerifier
    private let chunkBytes: Int
    private let now: @Sendable () -> Date
    private let lock = NSLock()
    private var workingDirectory: URL?

    static var defaultRoot: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("popopx_models", isDirectory: true)
    }

    init(
        rootDirectory: URL = PopopxMNNModelManager.defaultRoot,
        secrets: any PopopxMeshSecretStoring = PopopxMeshKeychain.shared,
        key: SymmetricKey? = nil,
        deleter: PopopxMeshSecureDeleter = PopopxMeshSecureDeleter(),
        transport: any PopopxMNNFileTransport = PopopxURLSessionFileTransport(),
        catalogEnvelope: @escaping @Sendable () -> Data? = { PopopxMNNBundledCatalog.envelopeData },
        verifier: PopopxMNNCatalogVerifier = PopopxMNNCatalogVerifier(),
        chunkBytes: Int = 1 << 20,
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.rootDirectory = rootDirectory
        self.secrets = secrets
        self.injectedKey = key
        self.deleter = deleter
        self.transport = transport
        self.catalogEnvelope = catalogEnvelope
        self.verifier = verifier
        self.chunkBytes = chunkBytes
        self.now = now
    }

    // MARK: Catalog

    func catalog() -> Result<[PopopxMNNModelEntry], PopopxMNNCatalogError> {
        guard let data = catalogEnvelope() else { return .failure(.unreadable) }
        do {
            return .success(try verifier.verify(data).models)
        } catch let error as PopopxMNNCatalogError {
            return .failure(error)
        } catch {
            return .failure(.malformedManifest)
        }
    }

    // MARK: Installed state

    func installed() -> [String: PopopxMNNInstalledModel] {
        (try? readManifest()) ?? [:]
    }

    func installedModel(_ id: String) -> PopopxMNNInstalledModel? {
        installed()[id]
    }

    private func modelDirectory(_ id: String) -> URL {
        rootDirectory.appendingPathComponent(Self.modelsDirName, isDirectory: true)
            .appendingPathComponent(id, isDirectory: true)
    }

    // MARK: Install

    /// Downloads, verifies, seals and records one catalog entry. The manifest write is the
    /// commit point: a failure anywhere earlier removes the partial model directory, so a
    /// broken install can never be selected by the engine.
    func install(
        _ entry: PopopxMNNModelEntry,
        progress: @escaping @Sendable (Double) -> Void = { _ in }
    ) async throws -> PopopxMNNInstalledModel {
        guard case let .success(models) = catalog(),
              let trusted = models.first(where: { $0.id == entry.id }),
              trusted == entry
        else {
            throw PopopxMNNError.catalogUnavailable
        }
        for file in entry.files {
            guard !file.path.hasPrefix("/"), !file.path.contains("..") else {
                throw PopopxMNNError.invalidPath(file.path)
            }
        }
        try checkCapacity(required: entry.totalBytes + 64 * 1024 * 1024)

        let staging = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx_mnn_staging-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: staging) }

        let total = max(entry.totalBytes, 1)
        var completed: Int64 = 0
        for file in entry.files {
            guard let url = URL(string: file.url) else { throw PopopxMNNError.downloadFailed(path: file.path) }
            let destination = staging.appendingPathComponent(file.path)
            try FileManager.default.createDirectory(
                at: destination.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            do {
                let doneBefore = completed
                try await transport.download(url, to: destination) { written in
                    let fraction = Double(doneBefore + min(written, file.bytes)) / Double(total)
                    progress(min(max(fraction, 0), 1))
                }
            } catch {
                throw PopopxMNNError.downloadFailed(path: file.path)
            }
            guard try PopopxMNNSealer.fileSize(destination) == file.bytes else {
                throw PopopxMNNError.sizeMismatch(path: file.path)
            }
            guard try Self.sha256Hex(of: destination) == file.sha256.lowercased() else {
                throw PopopxMNNError.digestMismatch(path: file.path)
            }
            completed += file.bytes
        }

        let sealedDir = modelDirectory(entry.id)
        try? FileManager.default.removeItem(at: sealedDir)
        try FileManager.default.createDirectory(at: sealedDir, withIntermediateDirectories: true)
        do {
            let key = try masterKey()
            let sealer = PopopxMNNSealer(key: key, chunkBytes: chunkBytes)
            for file in entry.files {
                let plain = staging.appendingPathComponent(file.path)
                let sealed = sealedDir.appendingPathComponent(PopopxMNNSealer.sealedFilename(for: file.path))
                try sealer.seal(plainURL: plain, to: sealed, fileAAD: "\(entry.id)|\(file.path)")
            }
        } catch {
            try? FileManager.default.removeItem(at: sealedDir)
            if let known = error as? PopopxMNNError { throw known }
            throw PopopxMNNError.sealFailed(path: entry.id)
        }

        let record = PopopxMNNInstalledModel(
            id: entry.id,
            displayName: entry.displayName,
            files: entry.files.map {
                PopopxMNNInstalledFile(path: $0.path, sha256: $0.sha256, bytes: $0.bytes)
            },
            sealedAtMs: Int64(now().timeIntervalSince1970 * 1000)
        )
        var manifest = try readManifest()
        manifest[entry.id] = record
        try writeManifest(manifest)
        progress(1.0)
        return record
    }

    /// Removes one installed model and its sealed bytes. Idempotent.
    func remove(_ id: String) throws {
        try? FileManager.default.removeItem(at: modelDirectory(id))
        var manifest = try readManifest()
        if manifest.removeValue(forKey: id) != nil {
            try writeManifest(manifest)
        }
    }

    // MARK: Working copy

    /// Decrypts an installed model into a throwaway directory and returns it. The previous
    /// working copy (if any) is erased first — there is exactly one live copy per process.
    func prepareWorkingDirectory(_ id: String) throws -> URL {
        guard let installed = installed()[id] else { throw PopopxMNNError.notInstalled(id) }
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx_mnn_work-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        do {
            let key = try masterKey()
            let sealer = PopopxMNNSealer(key: key, chunkBytes: chunkBytes)
            for file in installed.files {
                let sealed = modelDirectory(id)
                    .appendingPathComponent(PopopxMNNSealer.sealedFilename(for: file.path))
                let plain = dir.appendingPathComponent(file.path)
                try FileManager.default.createDirectory(
                    at: plain.deletingLastPathComponent(),
                    withIntermediateDirectories: true
                )
                try sealer.open(sealedURL: sealed, to: plain, fileAAD: "\(id)|\(file.path)")
            }
        } catch {
            try? FileManager.default.removeItem(at: dir)
            throw error
        }

        lock.lock()
        let previous = workingDirectory
        workingDirectory = dir
        lock.unlock()
        if let previous { try? FileManager.default.removeItem(at: previous) }
        return dir
    }

    func releaseWorkingDirectory() {
        lock.lock()
        let dir = workingDirectory
        workingDirectory = nil
        lock.unlock()
        if let dir { try? FileManager.default.removeItem(at: dir) }
    }

    var hasWorkingDirectory: Bool {
        lock.lock()
        defer { lock.unlock() }
        return workingDirectory != nil
    }

    // MARK: Panic wipe

    /// Erases the decrypted copy, then every sealed file, then the key. Safe with nothing on disk.
    @discardableResult
    func purge() throws -> [String] {
        releaseWorkingDirectory()
        let erased = try deleter.erase(directoryAt: rootDirectory)
        if injectedKey == nil {
            try secrets.removeAll(service: Self.keychainService)
        }
        return erased
    }

    // MARK: Plumbing

    private func masterKey() throws -> SymmetricKey {
        if let injectedKey { return injectedKey }
        Self.keyLock.lock()
        defer { Self.keyLock.unlock() }
        if let existing = try secrets.data(service: Self.keychainService, account: Self.keychainAccount) {
            return SymmetricKey(data: existing)
        }
        let minted = SymmetricKey(size: .bits256)
        try secrets.set(
            minted.withUnsafeBytes { Data($0) },
            service: Self.keychainService,
            account: Self.keychainAccount
        )
        return minted
    }

    private func checkCapacity(required: Int64) throws {
        let home = URL(fileURLWithPath: NSHomeDirectory())
        guard let values = try? home.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]),
              let capacity = values.volumeAvailableCapacityForImportantUsage
        else { return }
        if capacity < required {
            throw PopopxMNNError.notEnoughSpace(required: required)
        }
    }

    private func manifestURL() -> URL {
        rootDirectory.appendingPathComponent(Self.manifestName)
    }

    private func readManifest() throws -> [String: PopopxMNNInstalledModel] {
        let url = manifestURL()
        guard FileManager.default.fileExists(atPath: url.path) else { return [:] }
        do {
            let data = try Data(contentsOf: url)
            return try JSONDecoder().decode([String: PopopxMNNInstalledModel].self, from: data)
        } catch {
            throw PopopxMNNError.manifestUnreadable
        }
    }

    private func writeManifest(_ manifest: [String: PopopxMNNInstalledModel]) throws {
        try FileManager.default.createDirectory(at: rootDirectory, withIntermediateDirectories: true)
        let data = try JSONEncoder().encode(manifest)
        // Same simulator exception as the memory store: host test processes refuse the
        // protection class, devices always take it.
        #if targetEnvironment(simulator)
        try data.write(to: manifestURL(), options: .atomic)
        #else
        try data.write(to: manifestURL(), options: [.atomic, .completeFileProtection])
        #endif
    }

    private static func sha256Hex(of url: URL) throws -> String {
        let input = try FileHandle(forReadingFrom: url)
        defer { try? input.close() }
        var hasher = SHA256()
        while let chunk = try input.read(upToCount: 4 * 1024 * 1024), !chunk.isEmpty {
            hasher.update(data: chunk)
        }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }
}

// MARK: - Panic wipe conformance

extension PopopxMNNModelManager: PopopxPanicWipeHostPurge {
    var purgePath: String { rootDirectory.path }

    func panicWipePurge() async throws -> [String] {
        try purge()
    }
}
