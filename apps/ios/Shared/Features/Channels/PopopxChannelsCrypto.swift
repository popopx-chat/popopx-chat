//  PopopxChannelsCrypto.swift
//
//  `PopopxShardPipeline` — the per-shard verification chain, twin of Android's
//  `chat.popopx.common.channels.PopopxShardPipeline` (androidMain). One shard, one order:
//
//    1. SIZE      — ciphertext length equals the signed `bytes`
//    2. DIGEST    — lowercase-hex SHA-256 of the ciphertext equals the signed `sha256`
//    3. SIGNATURE — Ed25519 over the canonical shard body with the node key
//    4. KEY       — the video carries a 32-byte AES-GCM content key
//    5. DECRYPT   — AES-128/256-GCM open with the signed 12-byte nonce, empty AAD
//
//  + `fetch` downloads a shard URL with a hard byte ceiling (http/https only, 15 s timeouts,
//  redirects follow only http/https, 64 KiB chunks) so a hostile host cannot exhaust memory.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import CryptoKit
import Foundation

enum PopopxShardRefusal: String, Error, Equatable, Sendable {
    case size = "SIZE"
    case digest = "DIGEST"
    case signature = "SIGNATURE"
    case key = "KEY"
    case decrypt = "DECRYPT"
}

enum PopopxShardVerdict: Equatable, Sendable {
    case opened(Data)
    case refused(PopopxShardRefusal)
}

enum PopopxShardPipeline {
    /// Open one downloaded shard. `nodeKey` is the 32-byte Ed25519 public key of the channel node
    /// (the same bytes `PopopxChannelsWire.keyBytes` yields).
    static func open(
        video: PopopxChannelVideo,
        shard: PopopxChannelShard,
        ciphertext: Data,
        nodeKey: Data
    ) -> PopopxShardVerdict {
        // 1. SIZE
        if ciphertext.isEmpty || Int64(ciphertext.count) != shard.bytes {
            return .refused(.size)
        }
        // 2. DIGEST — hex compare is case-insensitive on the signed side.
        if PopopxWireCrypto.sha256Hex(ciphertext) != shard.sha256.lowercased() {
            return .refused(.digest)
        }
        // 3. SIGNATURE
        let canonical = PopopxChannelsWire.canonicalShardBody(shard)
        guard let signature = PopopxWireBase64.decodeURL(shard.signature),
              PopopxWireCrypto.ed25519Verify(publicKey: nodeKey, message: canonical, signature: signature) else {
            return .refused(.signature)
        }
        // 4. KEY
        guard let keyBytes = PopopxChannelsWire.contentKeyBytes(video) else {
            return .refused(.key)
        }
        // 5. DECRYPT — GCM sealed box = ciphertext ‖ tag(16). Wrong tag length is a DECRYPT refusal.
        guard let nonceBytes = PopopxWireBase64.decodeURL(shard.iv), nonceBytes.count == 12 else {
            return .refused(.decrypt)
        }
        guard ciphertext.count >= 16 else { return .refused(.decrypt) }
        let body = ciphertext.prefix(ciphertext.count - 16)
        let tag = ciphertext.suffix(16)
        do {
            let nonce = try AES.GCM.Nonce(data: nonceBytes)
            let sealed = try AES.GCM.SealedBox(nonce: nonce, ciphertext: body, tag: tag)
            let plaintext = try AES.GCM.open(sealed, using: SymmetricKey(data: keyBytes))
            return .opened(plaintext)
        } catch {
            return .refused(.decrypt)
        }
    }

    /// Fetch the shard over the network and open it. Any fetch failure reads as SIZE, mirroring
    /// Android's `fetchAndOpen` (nil bytes → SIZE).
    static func fetchAndOpen(
        video: PopopxChannelVideo,
        shard: PopopxChannelShard,
        nodeKey: Data,
        headers: [String: String] = [:]
    ) async -> PopopxShardVerdict {
        guard let url = URL(string: shard.url),
              let ciphertext = await PopopxShardFetch.fetch(
                  url: url, maximumBytes: shard.bytes, headers: headers
              ) else {
            return .refused(.size)
        }
        return open(video: video, shard: shard, ciphertext: ciphertext, nodeKey: nodeKey)
    }
}

// MARK: - Capped HTTP fetcher

private final class PopopxShardFetchBox: @unchecked Sendable {
    private let lock = NSLock()
    private var finished = false
    private let continuation: CheckedContinuation<Data?, Never>
    private var data = Data()
    private let maximumBytes: Int64
    private var session: URLSession?
    private var task: URLSessionDataTask?

    init(maximumBytes: Int64, continuation: CheckedContinuation<Data?, Never>) {
        self.maximumBytes = maximumBytes
        self.continuation = continuation
    }

    func finish(_ value: Data?) {
        lock.lock()
        if finished {
            lock.unlock()
            return
        }
        finished = true
        let session = self.session
        let task = self.task
        self.session = nil
        self.task = nil
        lock.unlock()
        task?.cancel()
        session?.invalidateAndCancel()
        continuation.resume(returning: value)
    }

    func attach(session: URLSession, task: URLSessionDataTask) {
        lock.lock()
        let alreadyFinished = finished
        if !alreadyFinished {
            self.session = session
            self.task = task
        }
        lock.unlock()
        if alreadyFinished {
            session.invalidateAndCancel()
        }
    }

    func isFinished() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return finished
    }

    func append(_ chunk: Data) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if finished { return false }
        if Int64(data.count) + Int64(chunk.count) > maximumBytes {
            return false
        }
        data.append(chunk)
        return true
    }

    func currentBytes() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        return Int64(data.count)
    }

    func takeData() -> Data {
        lock.lock()
        defer { lock.unlock() }
        return data
    }
}

private final class PopopxShardFetchDelegate: NSObject, URLSessionDataDelegate {
    private let box: PopopxShardFetchBox

    init(box: PopopxShardFetchBox) {
        self.box = box
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse,
              let scheme = http.url?.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              (200...299).contains(http.statusCode) else {
            completionHandler(.cancel)
            box.finish(nil)
            return
        }
        if http.expectedContentLength > 0 && http.expectedContentLength > box.currentBytesMaximum {
            completionHandler(.cancel)
            box.finish(nil)
            return
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        if !box.append(data) {
            box.finish(nil)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error {
            _ = error
            box.finish(nil)
        } else {
            box.finish(box.takeData())
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        let scheme = request.url?.scheme?.lowercased() ?? ""
        if scheme == "http" || scheme == "https" {
            completionHandler(request)
        } else {
            completionHandler(nil)
            box.finish(nil)
        }
    }
}

extension PopopxShardFetchBox {
    var currentBytesMaximum: Int64 { maximumBytes }
}

enum PopopxShardFetch {
    static let timeoutSeconds: TimeInterval = 15

    /// Download `url` into memory, failing (nil) on anything unexpected: non-http(s), non-2xx,
    /// oversize, timeout, transport error.
    static func fetch(url: URL, maximumBytes: Int64, headers: [String: String] = [:]) async -> Data? {
        let scheme = url.scheme?.lowercased() ?? ""
        guard scheme == "http" || scheme == "https", maximumBytes > 0 else { return nil }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = timeoutSeconds
        configuration.timeoutIntervalForResource = timeoutSeconds
        configuration.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        configuration.urlCache = nil
        configuration.httpShouldSetCookies = false

        return await withCheckedContinuation { (continuation: CheckedContinuation<Data?, Never>) in
            let box = PopopxShardFetchBox(maximumBytes: maximumBytes, continuation: continuation)
            let delegate = PopopxShardFetchDelegate(box: box)
            let queue = OperationQueue()
            queue.maxConcurrentOperationCount = 1
            let session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: queue)
            var request = URLRequest(url: url)
            request.httpMethod = "GET"
            for (name, value) in headers {
                request.setValue(value, forHTTPHeaderField: name)
            }
            let task = session.dataTask(with: request)
            box.attach(session: session, task: task)
            task.resume()
        }
    }
}
