//  PopopxChannelsFetcher.swift
//
//  Playback of an encrypted video straight from signed shards, with no intermediate plaintext file:
//
//  * `PopopxChannelShardPlan` maps the virtual MP4's byte offsets onto shard plaintext windows
//    (each shard file is AES-GCM ciphertext = plaintext ‖ 16-byte tag, so its plaintext is
//    `bytes - 16` bytes long);
//  * `PopopxChannelResourceLoader` is the `AVAssetResourceLoaderDelegate` for the custom scheme
//    `popopxchannel://`. For every range AVPlayer asks for it loads the overlapping shards
//    (memory → verified ciphertext cache → network), runs `PopopxShardPipeline.open`
//    (SIZE → DIGEST → SIGNATURE → KEY → DECRYPT) and feeds the plaintext chunks back;
//  * only ciphertext that passed the pipeline is written to the cache.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import AVFoundation
import Foundation

// MARK: - Shard plan

struct PopopxChannelShardPlan: Equatable, Sendable {
    struct Piece: Equatable, Sendable {
        let index: Int
        let shard: PopopxChannelShard
        let plaintextOffset: Int64
        let plaintextLength: Int64
    }

    let pieces: [Piece]
    let totalLength: Int64

    init(video: PopopxChannelVideo) {
        var offset: Int64 = 0
        var out: [Piece] = []
        out.reserveCapacity(video.shards.count)
        for shard in video.shards {
            let length = max(0, shard.bytes - 16)
            out.append(Piece(
                index: shard.index, shard: shard, plaintextOffset: offset, plaintextLength: length
            ))
            offset += length
        }
        pieces = out
        totalLength = offset
    }

    /// The piece covering a plaintext byte offset.
    func piece(at offset: Int64) -> Piece? {
        pieces.first { offset >= $0.plaintextOffset && offset < $0.plaintextOffset + $0.plaintextLength }
    }
}

// MARK: - Resource loader

final class PopopxChannelResourceLoader: NSObject, AVAssetResourceLoaderDelegate, @unchecked Sendable {
    static let scheme = "popopxchannel"
    static let streamURL = URL(string: "popopxchannel://video/stream")!

    let queue = DispatchQueue(label: "com.popopx.channels.resource-loader")
    let plan: PopopxChannelShardPlan

    private let video: PopopxChannelVideo
    private let nodeKey: Data
    private let onFailure: (@Sendable (PopopxShardRefusal) -> Void)?
    private var pending: [AVAssetResourceLoadingRequest] = []
    private var processing = false
    private var plaintexts: [Int: Data] = [:]

    init(
        video: PopopxChannelVideo,
        nodeKey: Data,
        onFailure: (@Sendable (PopopxShardRefusal) -> Void)? = nil
    ) {
        self.video = video
        self.nodeKey = nodeKey
        self.plan = PopopxChannelShardPlan(video: video)
        self.onFailure = onFailure
        super.init()
    }

    // MARK: AVAssetResourceLoaderDelegate

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        queue.async {
            self.pending.append(loadingRequest)
            self.pump()
        }
        return true
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        didCancel loadingRequest: AVAssetResourceLoadingRequest
    ) {
        queue.async {
            self.pending.removeAll { $0 === loadingRequest }
        }
    }

    /// Forget in-memory plaintext and fail anything still queued (page changed / player torn down).
    func cancelAll() {
        queue.async {
            let queued = self.pending
            self.pending.removeAll()
            self.plaintexts.removeAll()
            let cancelled = NSError(domain: NSURLErrorDomain, code: NSURLErrorCancelled)
            for request in queued {
                request.finishLoading(with: cancelled)
            }
        }
    }

    // MARK: Serving

    private func pump() {
        guard !processing, !pending.isEmpty else { return }
        processing = true
        let request = pending.removeFirst()
        Task { [weak self] in
            await self?.serve(request)
            guard let self else { return }
            self.queue.async {
                self.processing = false
                self.pump()
            }
        }
    }

    private func serve(_ request: AVAssetResourceLoadingRequest) async {
        if request.isCancelled {
            request.finishLoading(with: NSError(domain: NSURLErrorDomain, code: NSURLErrorCancelled))
            return
        }
        if let contentInfo = request.contentInformationRequest {
            contentInfo.contentType = AVFileType.mp4.rawValue
            contentInfo.contentLength = plan.totalLength
            contentInfo.isByteRangeAccessSupported = true
        }
        guard let dataRequest = request.dataRequest else {
            if request.contentInformationRequest != nil {
                request.finishLoading()
            } else {
                request.finishLoading(with: Self.error(for: .size))
            }
            return
        }

        let total = plan.totalLength
        let offset = Int64(dataRequest.requestedOffset)
        guard offset >= 0, offset <= total else {
            request.finishLoading(with: Self.error(for: .size))
            return
        }
        let requestedLength = Int64(dataRequest.requestedLength)
        var end = total
        if requestedLength > 0 && requestedLength < total - offset {
            end = offset + requestedLength
        }

        for piece in plan.pieces {
            let pieceStart = piece.plaintextOffset
            let pieceEnd = pieceStart + piece.plaintextLength
            if pieceEnd <= offset { continue }
            if pieceStart >= end { break }
            if request.isCancelled {
                request.finishLoading(with: NSError(domain: NSURLErrorDomain, code: NSURLErrorCancelled))
                return
            }
            let plaintext: Data
            if let cached = plaintexts[piece.index] {
                plaintext = cached
            } else {
                switch await loadPlaintext(piece) {
                case let .success(data):
                    plaintexts[piece.index] = data
                    plaintext = data
                case let .failure(refusal):
                    onFailure?(refusal)
                    request.finishLoading(with: Self.error(for: refusal))
                    return
                }
            }
            let sliceStart = max(offset, pieceStart) - pieceStart
            let sliceEnd = min(end, pieceEnd) - pieceStart
            if sliceEnd > sliceStart,
               let chunk = plaintext.subdataIfPossible(Int(sliceStart)..<Int(sliceEnd)) {
                dataRequest.respond(with: chunk)
            }
        }
        request.finishLoading()
    }

    private func loadPlaintext(_ piece: PopopxChannelShardPlan.Piece) async -> Result<Data, PopopxShardRefusal> {
        if let cachedCipher = PopopxChannelsStore.readCachedShard(videoId: video.id, shard: piece.shard) {
            switch PopopxShardPipeline.open(video: video, shard: piece.shard, ciphertext: cachedCipher, nodeKey: nodeKey) {
            case let .opened(plaintext):
                return .success(plaintext)
            case .refused:
                break // a cache hit that no longer verifies is refetched from the signed URL
            }
        }
        guard let url = URL(string: piece.shard.url) else {
            return .failure(.size)
        }
        let policy = await MainActor.run { () -> (allowPublicDirect: Bool, onWifi: Bool) in
            let store = PopopxChannelsStore.shared
            store.loadIfNeeded()
            PopopxChannelPowerMonitor.shared.start()
            return (
                allowPublicDirect: store.allowPublicDirectAcceleration,
                onWifi: PopopxChannelPowerMonitor.shared.onWifi
            )
        }
        guard PopopxChannelsPrivacy.mayFetchDirectly(
            url: url,
            allowPublicDirectAcceleration: policy.allowPublicDirect,
            onWiFi: policy.onWifi,
            sameLocalWiFiCabin: false
        ) else {
            return .failure(.size)
        }
        guard let ciphertext = await PopopxShardFetch.fetch(url: url, maximumBytes: piece.shard.bytes) else {
            return .failure(.size)
        }
        switch PopopxShardPipeline.open(video: video, shard: piece.shard, ciphertext: ciphertext, nodeKey: nodeKey) {
        case let .opened(plaintext):
            PopopxChannelsStore.writeCachedShard(videoId: video.id, shard: piece.shard, ciphertext: ciphertext)
            return .success(plaintext)
        case let .refused(reason):
            return .failure(reason)
        }
    }

    private static func error(for refusal: PopopxShardRefusal) -> NSError {
        let message: String
        switch refusal {
        case .key: message = ChannelsCopy.playbackKeyMissing
        case .decrypt: message = ChannelsCopy.playbackDecryptFailed
        case .size, .digest, .signature: message = ChannelsCopy.playbackFetchFailed
        }
        return NSError(domain: "com.popopx.channels.shard", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }
}

private extension Data {
    func subdataIfPossible(_ range: Range<Int>) -> Data? {
        guard range.lowerBound >= 0, range.upperBound <= count, range.lowerBound <= range.upperBound else {
            return nil
        }
        return subdata(in: range)
    }
}
