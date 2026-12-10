//
//  PopopxMNNModelManager.swift
//  POPOPX (iOS)
//
//  Tier 3 of the ladder, the semi-static half: the signed model catalog and the on-demand
//  weight downloader. No weight byte ever enters the repository or the .ipa — the catalog is a
//  signed envelope of Hugging Face URLs plus SHA-256 digests, and installation is a streamed
//  download → size check → SHA-256 check → chunked AES-256-GCM seal, in that order. Each file
//  walks the signed primary first and reachable mirrors of it second (the payload stays signed
//  and untouched; size and digest still gate whatever source delivered the bytes). A byte that
//  fails any check never becomes an installed model, and a half-finished install never becomes
//  visible because the manifest is written last, atomically. Download failures carry a typed
//  cause instead of collapsing into silence, so the engines page can name the reason and offer
//  Retry.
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
    /// Additional signed download sources for this file, tried after the derived host mirrors.
    /// A mirror still has to deliver exactly `bytes` and `sha256`, so it cannot inject content.
    var mirrors: [String]? = nil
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

/// The engines page's size label. A sub-GiB pack renders as whole decimal megabytes — exactly the
/// unit the model repositories quote ("174 MB" for the 174,149,042-byte Pocket pack, where a
/// file-style label would read "174.1 MB") — and a larger pack keeps the established file-style
/// label. The 1 GiB bucket boundary mirrors the Android `popopxAiModelSizeLabel`.
enum PopopxMNNModelSize {
    static func label(_ bytes: Int64) -> String {
        guard bytes > 0, bytes < 1_073_741_824 else {
            return ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
        }
        let wholeMegabytes = (bytes + 500_000) / 1_000_000 * 1_000_000
        return ByteCountFormatter.string(fromByteCount: wholeMegabytes, countStyle: .file)
    }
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
                          && (file.mirrors ?? []).allSatisfy { $0.hasPrefix("https://") }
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

    /// Whether this sealed record was produced from exactly the given catalog entry — same
    /// file set, same sizes, same SHA-256 digests. The row's "Installed · Latest" state and the
    /// Upgrade button both key off this, so a stale record can never masquerade as current.
    func matches(_ entry: PopopxMNNModelEntry) -> Bool {
        guard id == entry.id, files.count == entry.files.count else { return false }
        let mine = Set(files.map { "\($0.path)|\($0.bytes)|\($0.sha256.lowercased())" })
        let theirs = Set(entry.files.map { "\($0.path)|\($0.bytes)|\($0.sha256.lowercased())" })
        return mine == theirs
    }
}

/// Free-space accounting for one install, as a pure function so the arithmetic is pinned by a
/// unit test. Peak usage is the staging copy plus the sealed copy living side by side — and on a
/// reinstall/upgrade the previous sealed copy still exists while the new one is downloaded, so
/// the sealed side is `max(new, old)` rather than just `new`. The old single-copy check let a
/// nearly-full phone pass intake and then die mid-seal; that is a confusing install failure.
enum PopopxMNNStorageBudget {
    static let headroomBytes: Int64 = 64 * 1024 * 1024

    static func requiredBytes(totalBytes: Int64, existingBytes: Int64) -> Int64 {
        max(totalBytes, 0) + max(max(totalBytes, 0), max(existingBytes, 0)) + headroomBytes
    }
}

// MARK: - Errors

enum PopopxMNNError: Error, Equatable {
    case catalogUnavailable
    case unknownModel(String)
    case invalidPath(String)
    case notEnoughSpace(required: Int64)
    case downloadFailed(path: String, cause: PopopxMNNTransferCause)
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

/// Why one download attempt failed. Carried up so a dead primary and a dead mirror produce a
/// readable reason instead of the old silent reset to the idle button.
enum PopopxMNNTransferCause: Equatable, Sendable {
    case unreachable
    case badStatus(Int)
    case cancelled
    case other
}

/// Ordered download sources for one signed-catalog file. The signed payload names a Hugging Face
/// URL; the mirrors are the same path on reachable mirrors of that host, derived client-side so
/// the signed bytes never change. A mirror cannot inject content: the signed size and SHA-256 are
/// still enforced on whatever source finally delivered the file.
enum PopopxMNNMirrors {
    /// Checked in order after the signed primary. `hf-mirror.com` is the Hugging Face mirror that
    /// is reachable from mainland China networks where the primary is a black hole.
    static let alternativeHosts = ["hf-mirror.com"]

    static func candidates(for url: URL) -> [URL] {
        guard url.host?.lowercased() == "huggingface.co" else { return [url] }
        var result = [url]
        for host in alternativeHosts {
            guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { continue }
            components.host = host
            if let mirror = components.url, !result.contains(mirror) { result.append(mirror) }
        }
        return result
    }

    /// The full ladder for one catalog file: the signed primary, the derived host mirrors, then
    /// the file's own signed mirror URLs (e.g. ModelScope beside Hugging Face). Order is fixed so
    /// tests can pin it; duplicates from overlapping rules collapse.
    static func candidates(for file: PopopxMNNModelFile) -> [URL] {
        guard let primary = URL(string: file.url) else { return [] }
        var result = candidates(for: primary)
        for raw in file.mirrors ?? [] {
            guard let mirror = URL(string: raw), !result.contains(mirror) else { continue }
            result.append(mirror)
        }
        return result
    }
}

/// What the engines page shows under a model row after a failed install. `classify` is total:
/// every error maps to a named reason or — for a user cancellation — to nil, which must not be
/// surfaced as a failure.
enum PopopxMNNInstallFailure: Equatable, Sendable {
    case network
    case http(Int)
    case notEnoughSpace
    case integrity
    case saveFailed
    case unexpected

    static func classify(_ error: Error) -> PopopxMNNInstallFailure? {
        guard let mnn = error as? PopopxMNNError else { return .unexpected }
        switch mnn {
        case .notEnoughSpace:
            return .notEnoughSpace
        case let .downloadFailed(_, cause):
            switch cause {
            case .unreachable: return .network
            case let .badStatus(code): return .http(code)
            case .cancelled: return nil
            case .other: return .unexpected
            }
        case .sizeMismatch, .digestMismatch:
            return .integrity
        case .sealFailed, .manifestUnreadable:
            return .saveFailed
        case .catalogUnavailable, .unknownModel, .invalidPath, .notInstalled:
            return .unexpected
        }
    }
}

/// Clamps reported progress to a single non-decreasing line: a failed attempt restarts its file
/// from byte zero, and the bar must not jump backwards when the mirror takes over.
private final class PopopxMNNProgressCeiling: @unchecked Sendable {
    private let lock = NSLock()
    private var best = 0.0

    func accept(_ value: Double) -> Double? {
        lock.lock()
        defer { lock.unlock() }
        let clamped = min(max(value, 0), 1)
        guard clamped > best else { return nil }
        best = clamped
        return clamped
    }
}

// MARK: - Chunked AEAD

/// Streams a file through `read(2)` instead of `FileHandle.read(upToCount:)`, which on this OS
/// keeps everything it streams resident: a 1.07 GB read left 1.13 GB of anonymous memory in the
/// process, while the same pass with `read(2)` left 0.5 MB (split-arm device calibration,
/// 2026-12-10). The seal/open/digest loops run over multi-GB model files immediately before the
/// model load, so they must not spend the load's memory budget; `readInto` keeps each file's
/// reads on one reusable buffer for the same reason.
private final class PopopxMNNChunkReader {
    private let fd: Int32

    init(url: URL) throws {
        let opened = open(url.path, O_RDONLY)
        guard opened >= 0 else { throw PopopxMNNError.manifestUnreadable }
        fd = opened
    }

    deinit { close(fd) }

    /// Up to `count` bytes; nil once the file is exhausted.
    func readUpTo(_ count: Int) throws -> Data? {
        guard count > 0 else { return Data() }
        var data = Data(count: count)
        let received = try data.withUnsafeMutableBytes { raw -> Int in
            var total = 0
            while total < count {
                let n = read(fd, raw.baseAddress!.advanced(by: total), count - total)
                if n < 0 { throw PopopxMNNError.manifestUnreadable }
                if n == 0 { break }
                total += n
            }
            return total
        }
        guard received > 0 else { return nil }
        if received < count { data.removeSubrange(received..<count) }
        return data
    }

    func readExactly(_ count: Int) throws -> Data {
        guard let data = try readUpTo(count), data.count == count else {
            throw PopopxMNNError.manifestUnreadable
        }
        return data
    }

    /// Reads exactly `count` bytes into `buffer`'s existing allocation, growing it at most once.
    /// The AEAD loops call this thousands of times per model; handing them a fresh `Data` each
    /// chunk is what made the decrypt retain hundreds of MB (see class comment).
    func readInto(_ buffer: inout Data, count: Int) throws {
        guard count > 0 else {
            buffer.removeAll(keepingCapacity: true)
            return
        }
        buffer.count = count
        let received = try buffer.withUnsafeMutableBytes { raw -> Int in
            var total = 0
            while total < count {
                let n = read(fd, raw.baseAddress!.advanced(by: total), count - total)
                if n < 0 { throw PopopxMNNError.manifestUnreadable }
                if n == 0 { break }
                total += n
            }
            return total
        }
        guard received == count else { throw PopopxMNNError.manifestUnreadable }
    }
}

/// Writes with `write(2)` on a raw descriptor. `FileHandle.write(contentsOf:)` retains every
/// distinct `Data` handed to it until the handle closes: feeding it the fresh per-chunk decrypt
/// output left ~674 MB of a 1.1 GB file resident during the decrypt (probes H4/H5, 2026-12-10).
private final class PopopxMNNChunkWriter {
    private let fd: Int32
    private let path: String

    init(url: URL) throws {
        path = url.lastPathComponent
        let opened = open(url.path, O_WRONLY | O_CREAT | O_TRUNC, 0o644)
        guard opened >= 0 else { throw PopopxMNNError.sealFailed(path: path) }
        fd = opened
    }

    deinit { close(fd) }

    func write(_ data: Data) throws {
        try data.withUnsafeBytes { raw in
            var done = 0
            while done < raw.count {
                let n = Darwin.write(fd, raw.baseAddress!.advanced(by: done), raw.count - done)
                if n < 0 { throw PopopxMNNError.sealFailed(path: path) }
                done += n
            }
        }
    }
}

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
        let input = try PopopxMNNChunkReader(url: plainURL)
        let output = try PopopxMNNChunkWriter(url: sealedURL)

        var header = Self.magic
        header.append(Self.u32le(UInt32(chunkBytes)))
        header.append(Self.u32le(UInt32(chunkCount)))
        header.append(Self.u64le(UInt64(plainBytes)))
        header.append(prefix)
        try output.write(header)

        var plain = Data()
        for index in 0..<chunkCount {
            let remaining = plainBytes - Int64(index) * Int64(chunkBytes)
            try input.readInto(&plain, count: Int(min(Int64(chunkBytes), remaining)))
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
            try output.write(framed)
        }
    }

    func open(sealedURL: URL, to plainURL: URL, fileAAD: String) throws {
        let input = try PopopxMNNChunkReader(url: sealedURL)

        let header = try input.readExactly(31)
        guard header.prefix(7) == Self.magic else {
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
        let output = try PopopxMNNChunkWriter(url: plainURL)

        var written: Int64 = 0
        var lengthBytes = Data(count: 4)
        var combined = Data()
        for index in 0..<chunkCount {
            try input.readInto(&lengthBytes, count: 4)
            let length = Int(Self.readU32le(lengthBytes, at: 0))
            try input.readInto(&combined, count: length)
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
            try output.write(plain)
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
                // A source that cannot produce bytes for 10 s is treated as dead and the
                // manager moves on to the next mirror; `hf-mirror.com` answers in well under a
                // second, so a streaming transfer keeps refreshing this idle timer throughout.
                configuration.timeoutIntervalForRequest = 10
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
        Self.sweepStaleWorkingDirectories(in: rootDirectory)
        let existingBytes = installed()[entry.id]?.totalBytes ?? 0
        try checkCapacity(required: PopopxMNNStorageBudget.requiredBytes(
            totalBytes: entry.totalBytes,
            existingBytes: existingBytes
        ))

        let staging = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx_mnn_staging-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: staging) }

        let total = max(entry.totalBytes, 1)
        var completed: Int64 = 0
        let ceiling = PopopxMNNProgressCeiling()
        // A host that just failed is tried last for the remaining files, so one unreachable
        // primary costs one timeout per install, not one per file.
        var failedHosts: Set<String> = []
        for file in entry.files {
            let candidates = PopopxMNNMirrors.candidates(for: file)
            guard !candidates.isEmpty else {
                throw PopopxMNNError.downloadFailed(path: file.path, cause: .other)
            }
            let destination = staging.appendingPathComponent(file.path)
            try FileManager.default.createDirectory(
                at: destination.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            let ordered = candidates.filter { !failedHosts.contains($0.host ?? "") }
                + candidates.filter { failedHosts.contains($0.host ?? "") }
            var delivered = false
            var lastCause = PopopxMNNTransferCause.unreachable
            var verificationFailure: PopopxMNNError?
            for candidate in ordered {
                let doneBefore = completed
                do {
                    try await transport.download(candidate, to: destination) { written in
                        let fraction = Double(doneBefore + min(written, file.bytes)) / Double(total)
                        if let accepted = ceiling.accept(fraction) { progress(accepted) }
                    }
                } catch {
                    lastCause = Self.transferCause(error)
                    if lastCause == .cancelled {
                        throw PopopxMNNError.downloadFailed(path: file.path, cause: .cancelled)
                    }
                    failedHosts.insert(candidate.host ?? "")
                    continue
                }
                // Wrong bytes from one source are a reason to try the next source, not to fail
                // the install — the signed digest is the same on every source.
                if try PopopxMNNSealer.fileSize(destination) != file.bytes {
                    verificationFailure = PopopxMNNError.sizeMismatch(path: file.path)
                    failedHosts.insert(candidate.host ?? "")
                    continue
                }
                if try Self.sha256Hex(of: destination) != file.sha256.lowercased() {
                    verificationFailure = PopopxMNNError.digestMismatch(path: file.path)
                    failedHosts.insert(candidate.host ?? "")
                    continue
                }
                delivered = true
                break
            }
            if !delivered {
                if let verificationFailure { throw verificationFailure }
                throw PopopxMNNError.downloadFailed(path: file.path, cause: lastCause)
            }
            completed += file.bytes
        }

        // Seal into a private directory first; the installed copy is only touched at commit time.
        // A failed seal — or a device that dies mid-write — leaves the previous install intact
        // instead of the old half-deleted state where the manifest still listed a model whose
        // sealed bytes were already gone.
        let sealedDir = modelDirectory(entry.id)
        let sealingDir = rootDirectory.appendingPathComponent(
            "\(entry.id).sealing-\(UUID().uuidString)",
            isDirectory: true
        )
        let backupDir = rootDirectory.appendingPathComponent(
            "\(entry.id).previous-\(UUID().uuidString)",
            isDirectory: true
        )
        try FileManager.default.createDirectory(at: sealingDir, withIntermediateDirectories: true)
        do {
            let key = try masterKey()
            let sealer = PopopxMNNSealer(key: key, chunkBytes: chunkBytes)
            for file in entry.files {
                let plain = staging.appendingPathComponent(file.path)
                let sealed = sealingDir.appendingPathComponent(PopopxMNNSealer.sealedFilename(for: file.path))
                try sealer.seal(plainURL: plain, to: sealed, fileAAD: "\(entry.id)|\(file.path)")
            }
        } catch {
            try? FileManager.default.removeItem(at: sealingDir)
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
        // Commit: two renames swap the fully-sealed new copy in, the manifest write is the final
        // point of no return, and any failure between the renames rolls the previous copy back.
        let fm = FileManager.default
        try fm.createDirectory(at: sealedDir.deletingLastPathComponent(), withIntermediateDirectories: true)
        var hadPrevious = false
        if fm.fileExists(atPath: sealedDir.path) {
            try fm.moveItem(at: sealedDir, to: backupDir)
            hadPrevious = true
        }
        do {
            try fm.moveItem(at: sealingDir, to: sealedDir)
            var manifest = try readManifest()
            manifest[entry.id] = record
            try writeManifest(manifest)
        } catch {
            try? fm.removeItem(at: sealedDir)
            if hadPrevious { try? fm.moveItem(at: backupDir, to: sealedDir) }
            try? fm.removeItem(at: sealingDir)
            throw error
        }
        if hadPrevious { try? fm.removeItem(at: backupDir) }
        progress(1.0)
        return record
    }

    /// Removes seal/swap leftovers from an install that was killed mid-flight. Only entries that
    /// have been untouched for an hour qualify — a live install keeps touching its own directory,
    /// so two installs running side by side never delete each other's work.
    private static func sweepStaleWorkingDirectories(in root: URL) {
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: root.path) else { return }
        let cutoff = Date().addingTimeInterval(-3_600)
        for name in names where name.contains(".sealing-") || name.contains(".previous-") {
            let url = root.appendingPathComponent(name)
            guard let modified = (try? FileManager.default.attributesOfItem(atPath: url.path))?[.modificationDate] as? Date,
                  modified < cutoff
            else { continue }
            try? FileManager.default.removeItem(at: url)
        }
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

    /// Deletes every decrypted working copy left in tmp — the tracked one, and any a crashed or
    /// jetsam-killed process never released. The plaintext weights copy is the one thing that
    /// must not outlive the process that made it, so both `prepareWorkingDirectory` and
    /// `purge()` sweep before they start.
    func sweepDecryptedWorkingCopies() {
        let fm = FileManager.default
        let tmp = fm.temporaryDirectory
        guard let names = try? fm.contentsOfDirectory(atPath: tmp.path) else { return }
        for name in names where name.hasPrefix("popopx_mnn_work-") {
            try? fm.removeItem(at: tmp.appendingPathComponent(name))
        }
    }

    /// Decrypts an installed model into a throwaway directory and returns it. The previous
    /// working copy (if any) is erased first — there is exactly one live copy per process.
    func prepareWorkingDirectory(_ id: String) throws -> URL {
        guard let installed = installed()[id] else { throw PopopxMNNError.notInstalled(id) }
        sweepDecryptedWorkingCopies()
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
        sweepDecryptedWorkingCopies()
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

    private static func transferCause(_ error: Error) -> PopopxMNNTransferCause {
        if let transport = error as? PopopxMNNTransportError {
            switch transport {
            case let .badStatus(code): return .badStatus(code)
            }
        }
        if error is CancellationError { return .cancelled }
        let nsError = error as NSError
        if nsError.domain == NSURLErrorDomain {
            return nsError.code == URLError.cancelled.rawValue ? .cancelled : .unreachable
        }
        return .other
    }

    private static func sha256Hex(of url: URL) throws -> String {
        let total = try PopopxMNNSealer.fileSize(url)
        let input = try PopopxMNNChunkReader(url: url)
        var hasher = SHA256()
        var buffer = Data()
        var remaining = total
        while remaining > 0 {
            try input.readInto(&buffer, count: Int(min(Int64(4 * 1024 * 1024), remaining)))
            hasher.update(data: buffer)
            remaining -= Int64(buffer.count)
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
