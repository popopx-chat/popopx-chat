//  PopopxChannelsFetcher.swift
//
//  The transport half of Channels: fragment sources, the resumable download/decrypt spool, the
//  AVFoundation resource loader that lets playback begin before every fragment has arrived, and
//  the phase-3 mirror server that hands cached **ciphertext** fragments to other subscribers of
//  the same channel.
//
//  ### Source order
//  The creator's own base URL first, then the mirrors its signed manifest lists (phase 3 P2P
//  hints), each mirror only tried when the previous source failed a fragment. A fragment that
//  fails its SHA-256 is never retried from the same source for the same index — a source that
//  served one bad fragment is not asked for the next one until the next fragment loop.
//
//  ### Why ciphertext is cached as well as plaintext
//  The mirror server may only ever serve ciphertext (the fan that receives it still has to hold
//  the channel key to read anything), so the fetched fragment files are kept beside the
//  assembled `plain.mp4`. The plaintext file is what `AVAssetResourceLoader` serves and it never
//  leaves this device except through the screen.
//
//  ### Honest limit
//  `PopopxChannelResourceLoader` streams a growing file to `AVPlayer`, which is only meaningful
//  for MP4s whose index sits at the front (`faststart`). A tail-indexed file simply plays after
//  the whole download; no code here pretends otherwise — the UI shows download progress either
//  way, and the spool always finishes.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import AVFoundation
import CryptoKit
import Foundation
import Network
import os

// MARK: - Source URLs

enum PopopxChannelSources {
    /// https, plus http exactly on loopback — the same rule as the business gateway and the
    /// reason no production host is compiled in.
    static func normalized(_ raw: String) -> URL? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= PopopxChannelsLimits.maximumURLCharacters,
              let url = URL(string: trimmed), let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased(), !host.isEmpty
        else { return nil }
        if scheme == "https" { return url }
        if scheme == "http", ["localhost", "127.0.0.1", "::1", "[::1]"].contains(host) { return url }
        return nil
    }

    /// The creator's base URL first, then the signed mirror hints — deduplicated, invalid
    /// entries dropped. The spool walks this list for every fragment index.
    static func baseURLs(manifest: PopopxChannelsManifest) -> [URL] {
        var seen = Set<String>()
        var urls: [URL] = []
        for raw in [manifest.body.baseURL] + manifest.body.mirrors {
            guard let url = normalized(raw), seen.insert(url.absoluteString).inserted else { continue }
            urls.append(url)
        }
        return urls
    }

    /// `grantToken` is the creator-signed unlock grant (JSON, base64url) a peer mirror demands
    /// as `?g=`; the creator's own node ignores the extra query. nil while this phone holds no
    /// grant — a paid channel then only fetches from sources that do not ask for one.
    static func fragmentURL(
        base: URL, channelId: String, videoId: String, index: Int, grantToken: String? = nil
    ) -> URL? {
        guard var components = URLComponents(url: base, resolvingAgainstBaseURL: false) else {
            return nil
        }
        var path = components.percentEncodedPath
        while path.hasSuffix("/") { path.removeLast() }
        path += "/channels/\(channelId)/videos/\(videoId)/frag/\(index)"
        components.percentEncodedPath = path
        if let grantToken, !grantToken.isEmpty {
            components.queryItems = [URLQueryItem(name: "g", value: grantToken)]
        }
        return components.url
    }
}

// MARK: - Fragment client

/// The one HTTP call this module makes for media. Injectable so the loopback tests can point it
/// at a real socket without touching `URLSession.shared`.
final class PopopxChannelFragmentClient {
    private let session: URLSession

    init(session: URLSession? = nil) {
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.ephemeral
            configuration.timeoutIntervalForRequest = 20
            configuration.timeoutIntervalForResource = 60
            configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
            self.session = URLSession(configuration: configuration)
        }
    }

    func fetch(_ url: URL, expectedLength: Int) async throws -> Data {
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue("application/octet-stream", forHTTPHeaderField: "Accept")
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
            throw PopopxChannelsError.sourcesExhausted
        }
        guard data.count == expectedLength else {
            throw PopopxChannelsError.fragmentLength(index: -1)
        }
        return data
    }
}

// MARK: - Spool

/// Downloads, verifies and decrypts one video's fragments in order, resuming from whatever the
/// last run left on disk. Progress is published for the UI; appended plaintext bytes feed the
/// resource loader through `onAppend`.
@MainActor
final class PopopxChannelSpool: ObservableObject {
    enum Phase: Equatable {
        case idle
        case locked
        case downloading
        case ready
        case failed(String)
    }

    let channelId: String
    let video: PopopxChannelVideo
    let plainBytes: Int64

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var completedFragments = 0
    @Published private(set) var availablePlainBytes: Int64 = 0

    /// Absolute path of the assembled plaintext file; stable across attempts.
    let plainURL: URL

    var key: Data?
    var sources: [URL]
    /// Creator-signed unlock grant presented to peer mirrors as `?g=` (see
    /// `PopopxChannelSources.fragmentURL`); nil when this phone holds none.
    var grantToken: String?
    private let client: PopopxChannelFragmentClient
    private var task: Task<Void, Never>?
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")
    /// Called on the main actor after each fragment lands, with the new total of available bytes.
    var onAppend: ((Int64) -> Void)?

    init(channelId: String, video: PopopxChannelVideo, key: Data?, sources: [URL],
         grantToken: String? = nil,
         client: PopopxChannelFragmentClient = PopopxChannelFragmentClient()) {
        self.channelId = channelId
        self.video = video
        self.key = key
        self.sources = sources
        self.grantToken = grantToken
        self.client = client
        self.plainBytes = video.plainBytes
        self.plainURL = PopopxChannelsStore.plainURL(channelId: channelId, videoId: video.videoId)
    }

    deinit {
        task?.cancel()
    }

    var totalFragments: Int { video.fragmentCount }

    func stop() {
        task?.cancel()
        task = nil
        if phase == .downloading { phase = .idle }
    }

    /// Starts (or resumes) the download. Idempotent while a download is running.
    func start() {
        loadIfNeeded()
        guard task == nil else { return }
        guard let key else {
            phase = .locked
            return
        }
        if isPlainComplete() {
            phase = .ready
            availablePlainBytes = plainBytes
            onAppend?(plainBytes)
            return
        }
        phase = .downloading
        let channelId = self.channelId
        let video = self.video
        let sources = self.sources
        let client = self.client
        let plainURL = self.plainURL
        task = Task { [weak self] in
            defer { Task { @MainActor [weak self] in self?.task = nil } }
            do {
                try Self.ensureDirectory(for: plainURL)
                var completed = try Self.completedPrefix(
                    channelId: channelId, video: video, key: key, plainURL: plainURL, onAppend: { total in
                        Task { @MainActor [weak self] in
                            self?.availablePlainBytes = total
                            self?.onAppend?(total)
                        }
                    }
                )
                await MainActor.run { [weak self] in self?.completedFragments = completed }
                let total = video.fragmentCount
                while completed < total {
                    try Task.checkCancellation()
                    let index = completed
                    let served = try await Self.fragment(
                        channelId: channelId, video: video, index: index, key: key,
                        sources: sources, grantToken: grantToken, client: client
                    )
                    try Task.checkCancellation()
                    let plain = try PopopxChannelFragmentCrypto.openFragment(
                        served, channelId: channelId, video: video, index: index, key: key
                    )
                    let cipherURL = PopopxChannelsStore.cipherURL(
                        channelId: channelId, videoId: video.videoId, index: index
                    )
                    try? served.write(to: cipherURL, options: [.atomic])
                    let handle = try FileHandle(forWritingTo: plainURL)
                    defer { try? handle.close() }
                    try handle.seekToEnd()
                    try handle.write(contentsOf: plain)
                    try handle.synchronize()
                    completed += 1
                    let appended = Int64(completed) == Int64(total) ? video.plainBytes : Int64(completed) * Int64(video.fragmentBytes)
                    await MainActor.run { [weak self] in
                        guard let self else { return }
                        self.completedFragments = completed
                        self.availablePlainBytes = appended
                        self.onAppend?(appended)
                    }
                }
                await MainActor.run { [weak self] in self?.phase = .ready }
            } catch is CancellationError {
                await MainActor.run { [weak self] in
                    if self?.phase == .downloading { self?.phase = .idle }
                }
            } catch {
                let message = (error as? LocalizedError)?.errorDescription ?? "\(error)"
                self?.log.error("channels: spool failed: \(message, privacy: .public)")
                await MainActor.run { [weak self] in self?.phase = .failed(message) }
            }
        }
    }

    private func loadIfNeeded() {
        if availablePlainBytes == 0 {
            availablePlainBytes = (try? Self.fileSize(plainURL)) ?? 0
        }
    }

    private func isPlainComplete() -> Bool {
        ((try? Self.fileSize(plainURL)) ?? 0) == plainBytes
    }

    /// The longest run of fragments already on disk **and already folded into the plaintext
    /// file** — the plaintext file is the authority, because it is what playback reads. Cipher
    /// files without a matching prefix are left alone; they will be re-fetched if needed.
    private static func completedPrefix(
        channelId: String, video: PopopxChannelVideo, key: Data, plainURL: URL,
        onAppend: @escaping (Int64) -> Void
    ) throws -> Int {
        let existing = (try? fileSize(plainURL)) ?? 0
        if existing == video.plainBytes { return video.fragmentCount }
        // A plaintext file that is neither zero nor exactly the pre-fragment-boundary is from an
        // interrupted write; start over rather than trust a torn tail.
        let boundary = existing / Int64(video.fragmentBytes)
        if existing > 0, boundary * Int64(video.fragmentBytes) != existing {
            try? FileManager.default.removeItem(at: plainURL)
            try ensureDirectory(for: plainURL)
            try Data().write(to: plainURL, options: [.atomic])
            return 0
        }
        if existing == 0 {
            try ensureDirectory(for: plainURL)
            try Data().write(to: plainURL, options: [.atomic])
        } else {
            onAppend(existing)
        }
        return Int(boundary)
    }

    private static func fragment(
        channelId: String, video: PopopxChannelVideo, index: Int, key: Data,
        sources: [URL], grantToken: String?, client: PopopxChannelFragmentClient
    ) async throws -> Data {
        guard let expected = video.ciphertextLength(ofFragment: index),
              let expectedHash = PopopxChannelFragmentCrypto.expectedHashHex(video: video, index: index)
        else { throw PopopxChannelsError.fragmentLength(index: index) }

        let cached = PopopxChannelsStore.cipherURL(channelId: channelId, videoId: video.videoId, index: index)
        if let data = try? Data(contentsOf: cached), data.count == expected,
           PopopxChannelFragmentCrypto.sha256Hex(data) == expectedHash {
            return data
        }
        guard !sources.isEmpty else { throw PopopxChannelsError.sourcesExhausted }
        var lastError: Error = PopopxChannelsError.sourcesExhausted
        for base in sources {
            guard let source = PopopxChannelSources.fragmentURL(
                base: base, channelId: channelId, videoId: video.videoId, index: index,
                grantToken: grantToken
            ) else { continue }
            do {
                let data = try await client.fetch(source, expectedLength: expected)
                guard PopopxChannelFragmentCrypto.sha256Hex(data) == expectedHash else {
                    throw PopopxChannelsError.fragmentHash(index: index)
                }
                return data
            } catch {
                lastError = error
            }
        }
        throw lastError
    }

    private static func ensureDirectory(for fileURL: URL) throws {
        try FileManager.default.createDirectory(
            at: fileURL.deletingLastPathComponent(), withIntermediateDirectories: true
        )
    }

    static func fileSize(_ url: URL) throws -> Int64 {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        return (attributes[.size] as? NSNumber)?.int64Value ?? 0
    }
}

// MARK: - Resource loader

/// Serves the growing plaintext file to `AVPlayer`. Requests that ask for bytes the spool has not
/// produced yet stay pending and are answered on the next append; a failed spool finishes them
/// with an error instead of leaving AVFoundation waiting forever.
final class PopopxChannelResourceLoader: NSObject, AVAssetResourceLoaderDelegate {
    static let scheme = "popopxchannel"
    static let queueName = "popopx.channels.loader"

    private let plainURL: URL
    private let plainBytes: Int64
    private let queue: DispatchQueue
    private var pending: [AVAssetResourceLoadingRequest] = []
    private var available: Int64
    private var failure: Error?
    private var finished = false

    init(plainURL: URL, plainBytes: Int64, initialAvailable: Int64) {
        self.plainURL = plainURL
        self.plainBytes = plainBytes
        self.available = initialAvailable
        self.queue = DispatchQueue(label: Self.queueName, qos: .userInitiated)
    }

    static func assetURL(channelId: String, videoId: String) -> URL? {
        URL(string: "\(scheme)://local/\(PopopxChannelsStore.safeName(channelId))/\(PopopxChannelsStore.safeName(videoId))")
    }

    func noteAvailable(_ bytes: Int64) {
        queue.async { [weak self] in
            guard let self, !self.finished else { return }
            self.available = max(self.available, bytes)
            self.servicePending()
        }
    }

    func noteFailure(_ error: Error) {
        queue.async { [weak self] in
            guard let self, !self.finished else { return }
            self.failure = error
            self.finished = true
            for request in self.pending { request.finishLoading(with: error) }
            self.pending.removeAll()
        }
    }

    func detach() {
        queue.async { [weak self] in
            guard let self else { return }
            self.finished = true
            for request in self.pending { request.finishLoading() }
            self.pending.removeAll()
        }
    }

    // MARK: AVAssetResourceLoaderDelegate

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest) -> Bool {
        queue.async { [weak self] in
            guard let self else { return }
            if let failure = self.failure {
                loadingRequest.finishLoading(with: failure)
                return
            }
            self.pending.append(loadingRequest)
            self.servicePending()
        }
        return true
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        didCancel loadingRequest: AVAssetResourceLoadingRequest) {
        queue.async { [weak self] in
            self?.pending.removeAll { $0 === loadingRequest }
        }
    }

    // MARK: Serving

    private func servicePending() {
        guard !finished else { return }
        var remaining: [AVAssetResourceLoadingRequest] = []
        for request in pending {
            _ = fillInformationIfNeeded(request)
            guard let dataRequest = request.dataRequest else {
                request.finishLoading()
                continue
            }
            let offset = dataRequest.currentOffset != 0 ? dataRequest.currentOffset : dataRequest.requestedOffset
            let requestedEnd = dataRequest.requestsAllDataToEndOfResource
                ? plainBytes
                : min(plainBytes, dataRequest.requestedOffset + Int64(dataRequest.requestedLength))
            if offset >= requestedEnd {
                request.finishLoading()
                continue
            }
            let end = min(available, requestedEnd)
            if end > offset, let data = read(offset: offset, count: end - offset) {
                dataRequest.respond(with: data)
                if offset + Int64(data.count) >= requestedEnd {
                    request.finishLoading()
                    continue
                }
            }
            // The requested window is still ahead of what the spool has produced: keep the
            // request until an append (or a failure) says more.
            remaining.append(request)
        }
        pending = remaining
    }

    private func fillInformationIfNeeded(_ request: AVAssetResourceLoadingRequest) -> Bool {
        guard let information = request.contentInformationRequest else { return true }
        if information.contentLength > 0 { return true }
        information.contentType = "public.mpeg-4"
        information.contentLength = plainBytes
        information.isByteRangeAccessSupported = true
        return true
    }

    private func read(offset: Int64, count: Int64) -> Data? {
        guard count > 0, let handle = try? FileHandle(forReadingFrom: plainURL) else { return nil }
        defer { try? handle.close() }
        do {
            try handle.seek(toOffset: UInt64(offset))
        } catch {
            return nil
        }
        let chunk = min(count, 256 * 1_024)
        guard let data = try? handle.read(upToCount: Int(chunk)) else { return nil }
        return data.isEmpty ? nil : data
    }
}

// MARK: - Mirror server

/// The phase-3 serving half: an HTTP listener that answers
/// `GET /channels/<channelId>/videos/<videoId>/frag/<index>` — the exact path
/// `PopopxChannelSources.fragmentURL` builds — with a cached **ciphertext** fragment, authorised
/// by a creator-signed unlock grant presented as `?g=<token>`. Nothing decoded is ever served, and a request without a valid grant is
/// answered 403 before any file is touched.
///
/// Lifecycle is owned by `PopopxChannelsMirrorService`, which only starts it while the fan's
/// policy allows (Wi-Fi, and charging or a confirmed >50% battery) and the user turned serving
/// on. Ports are ephemeral by design: this build does not announce a listener to anyone (fan to
/// fan discovery is a later wire), it serves the fans that were told the address out of band.
final class PopopxChannelMirrorServer {
    struct Snapshot: Sendable {
        var fragmentsServed: Int
        var bytesServed: Int64
        var port: UInt16?
    }

    private let queue = DispatchQueue(label: "popopx.channels.mirror")
    private var listener: NWListener?
    private var manifests: [String: PopopxChannelsManifest] = [:]
    private var fragmentsServed = 0
    private var bytesServed: Int64 = 0
    private var boundPort: UInt16?

    static let maximumHeaderBytes = 8 * 1_024

    func update(manifest: PopopxChannelsManifest) {
        queue.async { [weak self] in
            self?.manifests[manifest.body.channelId] = manifest
        }
    }

    func start(preferredPort: UInt16 = 0) -> UInt16? {
        var assigned: UInt16?
        let semaphore = DispatchSemaphore(value: 0)
        queue.async { [weak self] in
            guard let self, self.listener == nil else { semaphore.signal(); return }
            do {
                let parameters = NWParameters.tcp
                parameters.allowLocalEndpointReuse = true
                let port: NWEndpoint.Port = preferredPort == 0
                    ? .any
                    : (NWEndpoint.Port(rawValue: preferredPort) ?? .any)
                let listener = try NWListener(using: parameters, on: port)
                listener.newConnectionHandler = { [weak self] connection in
                    self?.handle(connection)
                }
                listener.stateUpdateHandler = { [weak self] state in
                    guard let self else { return }
                    if case let .ready = state {
                        self.boundPort = listener.port?.rawValue
                        assigned = listener.port?.rawValue
                        semaphore.signal()
                    } else if case let .failed(error) = state {
                        self.listener = nil
                        self.boundPort = nil
                        _ = error
                        semaphore.signal()
                    }
                }
                listener.start(queue: self.queue)
                self.listener = listener
            } catch {
                semaphore.signal()
            }
        }
        _ = semaphore.wait(timeout: .now() + 5)
        return assigned
    }

    func stop() {
        let semaphore = DispatchSemaphore(value: 0)
        queue.async { [weak self] in
            self?.listener?.cancel()
            self?.listener = nil
            self?.boundPort = nil
            semaphore.signal()
        }
        _ = semaphore.wait(timeout: .now() + 3)
    }

    func snapshot() -> Snapshot {
        var result = Snapshot(fragmentsServed: 0, bytesServed: 0, port: nil)
        queue.sync {
            result = Snapshot(fragmentsServed: fragmentsServed, bytesServed: bytesServed, port: boundPort)
        }
        return result
    }

    // MARK: Connections

    private func handle(_ connection: NWConnection) {
        connection.start(queue: queue)
        receiveRequest(connection, accumulated: Data())
    }

    private func receiveRequest(_ connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8_192) { [weak self] data, _, isComplete, error in
            guard let self else { connection.cancel(); return }
            var buffer = accumulated
            if let data { buffer.append(data) }
            if buffer.count > Self.maximumHeaderBytes || error != nil {
                connection.cancel()
                return
            }
            if let headerEnd = buffer.range(of: Data("\r\n\r\n".utf8)) {
                let head = buffer.subdata(in: 0..<headerEnd.lowerBound)
                self.respond(to: connection, header: head)
                return
            }
            if isComplete {
                connection.cancel()
                return
            }
            self.receiveRequest(connection, accumulated: buffer)
        }
    }

    private func respond(to connection: NWConnection, header: Data) {
        let requestLine = String(decoding: header, as: UTF8.self)
            .split(separator: "\r\n", maxSplits: 1, omittingEmptySubsequences: true)
            .first.map(String.init) ?? ""
        let parts = requestLine.split(separator: " ")
        guard parts.count >= 3, parts[0] == "GET",
              let url = URL(string: "http://mirror" + String(parts[1])),
              url.pathComponents.count == 7,
              url.pathComponents[1] == "channels",
              url.pathComponents[3] == "videos",
              url.pathComponents[5] == "frag",
              let index = Int(url.pathComponents[6]),
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let grantToken = components.queryItems?.first(where: { $0.name == "g" })?.value
        else {
            send(connection, status: "400 Bad Request", body: Data())
            return
        }
        let channelId = url.pathComponents[2]
        let videoId = url.pathComponents[4]
        guard let manifest = manifests[channelId],
              let body = Data(popopxBase64URL: grantToken),
              let grant = try? JSONDecoder().decode(PopopxChannelsGrant.self, from: body),
              grant.channelId == channelId,
              grant.unlocksChannel(at: Int64(Date().timeIntervalSince1970 * 1_000)),
              grant.isSignatureValid(manifest: manifest)
        else {
            send(connection, status: "403 Forbidden", body: Data())
            return
        }
        guard let video = manifest.body.videos.first(where: { $0.videoId == videoId }),
              let expectedLength = video.ciphertextLength(ofFragment: index)
        else {
            send(connection, status: "404 Not Found", body: Data())
            return
        }
        let fileURL = PopopxChannelsStore.cipherURL(channelId: channelId, videoId: videoId, index: index)
        guard let data = try? Data(contentsOf: fileURL), data.count == expectedLength else {
            send(connection, status: "404 Not Found", body: Data())
            return
        }
        fragmentsServed += 1
        bytesServed += Int64(data.count)
        send(connection, status: "200 OK", body: data)
    }

    private func send(_ connection: NWConnection, status: String, body: Data) {
        var response = Data("HTTP/1.1 \(status)\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n".utf8)
        response.append(body)
        connection.send(content: response, completion: .contentProcessed { _ in
            connection.cancel()
        })
    }
}
