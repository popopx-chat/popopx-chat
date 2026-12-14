//  PopopxChannelsStore.swift
//
//  Everything the Channels UI reads, and the one place `channels.json` / `manifest.json` become
//  state: verification lives in `PopopxChannelsWire` / `PopopxTipsWire` and nothing here
//  re-implements it. What this class owns:
//
//  * the accepted channels snapshot (`popopx.channels.v1`) and creator tips manifest
//    (`popopx.tips.v1`), kept with the identity key they verified under, TOFU-pinned;
//  * likes (local, persisted), v2 channel receipts, orders, tip declarations and compute tickets;
//  * the verified-ciphertext cache (`Caches/PopopxChannels/shards`), never plaintext;
//  * the compute-tip switch and the relayed-volume ledger the mirror service meters.
//
//  Persistence is plain JSON under Application Support (cache and preferences, not key material:
//  video content keys are part of the signed snapshot itself, which is exactly why the snapshot is
//  signature-verified before it is stored).
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import Combine
import Foundation
import os

// MARK: - Records

struct PopopxChannelsOrderRecord: Codable, Equatable, Identifiable, Sendable {
    var nonce: String
    var skuId: String
    var quantity: Int
    var createdAtMs: Int64
    /// The full order token text (v1 order token + channel target fragment).
    var token: String
    var channelId: String
    var videoId: String?
    var amountUsd: String?
    var settledAtMs: Int64?

    var id: String { nonce }
}

struct PopopxChannelsTipRecord: Codable, Equatable, Sendable {
    var reference: String
    var scheme: String
    var amountSats: Int64
    var videoId: String
    var claimedAtMs: Int64
    var sentAtMs: Int64
}

struct PopopxChannelsComputeRecord: Codable, Equatable, Sendable {
    var bytes: Int64
    var startedAtMs: Int64
    var endedAtMs: Int64
    var sentAtMs: Int64
    /// The canonical `popopx.tips.compute.v1` JSON text that was sent.
    var body: String
}

private struct PopopxChannelsPersisted: Codable {
    var channelsSnapshot: Data?
    var tipsSnapshot: Data?
    var likedVideoIds: [String] = []
    var orders: [PopopxChannelsOrderRecord] = []
    var channelReceipts: [String] = []
    var tipLog: [PopopxChannelsTipRecord] = []
    var computeTickets: [PopopxChannelsComputeRecord] = []
    var computeTipEnabled: Bool = false
    var computeRelayedBytes: Int64 = 0
    var computeRelayedSeconds: Int64 = 0
    var nodeContactId: Int64?
    var allowPublicDirectAcceleration: Bool?
}

private struct PopopxChannelsCacheEntry: Codable {
    var bytes: Int64
    var storedAtMs: Int64
    var lastAccessAtMs: Int64
}

private struct PopopxChannelsCacheIndex: Codable {
    var entries: [String: PopopxChannelsCacheEntry] = [:]
}

private struct PopopxScannedShard {
    let url: URL
    let videoId: String
    let index: Int
    let bytes: Int64
    let modifiedAtMs: Int64
    var relativePath: String { "\(videoId)/\(url.lastPathComponent)" }
}

// MARK: - Store

@MainActor
final class PopopxChannelsStore: ObservableObject {
    static let shared = PopopxChannelsStore()

    @Published private(set) var channels: PopopxChannelsSnapshot?
    @Published private(set) var tips: PopopxTipsSnapshot?
    @Published private(set) var likedVideoIds: Set<String> = []
    @Published private(set) var orders: [PopopxChannelsOrderRecord] = []
    @Published private(set) var channelReceipts: [String] = []
    @Published private(set) var tipLog: [PopopxChannelsTipRecord] = []
    @Published private(set) var computeTickets: [PopopxChannelsComputeRecord] = []
    @Published private(set) var computeTipEnabled = false
    @Published private(set) var computeRelayedBytes: Int64 = 0
    @Published private(set) var computeRelayedSeconds: Int64 = 0
    @Published private(set) var nodeContactId: Int64?
    @Published private(set) var allowPublicDirectAcceleration = false

    /// Cached ciphertext shards expire after 24 hours and are evicted LRU beyond 64 MiB / 512 files.
    nonisolated static let cacheTTLMs: Int64 = 24 * 60 * 60 * 1_000
    nonisolated static let cacheMaximumBytes: Int64 = 64 * 1024 * 1024
    nonisolated static let cacheMaximumEntries = 512
    private static let cacheLock = NSLock()

    private var loaded = false
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")

    private init() {}

    // MARK: Loading / saving

    func loadIfNeeded() {
        guard !loaded else { return }
        loaded = true
        defer { Self.pruneCache() }
        guard let data = try? Data(contentsOf: Self.stateURL()),
              let persisted = try? JSONDecoder().decode(PopopxChannelsPersisted.self, from: data) else {
            return
        }
        if let snapshotData = persisted.channelsSnapshot {
            channels = PopopxChannelsSnapshot.fromJSON(snapshotData)
        }
        if let tipsData = persisted.tipsSnapshot {
            tips = PopopxTipsSnapshot.fromJSON(tipsData)
        }
        likedVideoIds = Set(persisted.likedVideoIds)
        orders = persisted.orders
        channelReceipts = persisted.channelReceipts
        tipLog = persisted.tipLog
        computeTickets = persisted.computeTickets
        computeTipEnabled = persisted.computeTipEnabled
        computeRelayedBytes = persisted.computeRelayedBytes
        computeRelayedSeconds = persisted.computeRelayedSeconds
        nodeContactId = persisted.nodeContactId
        allowPublicDirectAcceleration = persisted.allowPublicDirectAcceleration ?? false
    }

    private func save() {
        var persisted = PopopxChannelsPersisted()
        persisted.channelsSnapshot = channels?.toJSON()
        persisted.tipsSnapshot = tips?.toJSON()
        persisted.likedVideoIds = Array(likedVideoIds).sorted()
        persisted.orders = orders
        persisted.channelReceipts = channelReceipts
        persisted.tipLog = tipLog
        persisted.computeTickets = computeTickets
        persisted.computeTipEnabled = computeTipEnabled
        persisted.computeRelayedBytes = computeRelayedBytes
        persisted.computeRelayedSeconds = computeRelayedSeconds
        persisted.nodeContactId = nodeContactId
        persisted.allowPublicDirectAcceleration = allowPublicDirectAcceleration
        let url = Self.stateURL()
        do {
            try FileManager.default.createDirectory(
                at: url.deletingLastPathComponent(), withIntermediateDirectories: true
            )
            let data = try JSONEncoder().encode(persisted)
            try data.write(to: url, options: [.atomic])
        } catch {
            log.error("channels: state could not be written")
        }
    }

    // MARK: Directory layout

    nonisolated static func rootDirectory() -> URL {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return support.appendingPathComponent("PopopxChannels", isDirectory: true)
    }

    nonisolated static func stateURL() -> URL {
        rootDirectory().appendingPathComponent("state.json")
    }

    nonisolated static func cacheRoot() -> URL {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        return caches.appendingPathComponent("PopopxChannels", isDirectory: true)
            .appendingPathComponent("shards", isDirectory: true)
    }

    nonisolated static func safeName(_ text: String) -> String {
        let allowed = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-")
        return String(text.map { allowed.contains($0) ? $0 : "_" })
    }

    /// Location of one cached ciphertext shard. The digest prefix is part of the name so a new
    /// snapshot with a different shard can never read the old bytes as the new one.
    nonisolated static func shardFileURL(videoId: String, shard: PopopxChannelShard) -> URL {
        cacheRoot()
            .appendingPathComponent(safeName(videoId), isDirectory: true)
            .appendingPathComponent("\(shard.index)-\(shard.sha256.prefix(16)).bin")
    }

    nonisolated private static func cacheIndexURL() -> URL {
        cacheRoot().appendingPathComponent(".index.json")
    }

    nonisolated private static func cacheKey(videoId: String, shard: PopopxChannelShard) -> String {
        "\(safeName(videoId))/\(shard.index)-\(shard.sha256.prefix(16)).bin"
    }

    nonisolated private static func loadIndexLocked() -> PopopxChannelsCacheIndex {
        guard let data = try? Data(contentsOf: cacheIndexURL()),
              let index = try? JSONDecoder().decode(PopopxChannelsCacheIndex.self, from: data) else {
            return PopopxChannelsCacheIndex()
        }
        return index
    }

    nonisolated private static func saveIndexLocked(_ index: PopopxChannelsCacheIndex) {
        let url = cacheIndexURL()
        if index.entries.isEmpty {
            if FileManager.default.fileExists(atPath: url.path) {
                try? FileManager.default.removeItem(at: url)
            }
            return
        }
        do {
            try FileManager.default.createDirectory(
                at: url.deletingLastPathComponent(), withIntermediateDirectories: true
            )
            let data = try JSONEncoder().encode(index)
            try data.write(to: url, options: [.atomic])
        } catch {
            // The cache remains readable; the next cleanup rebuilds the metadata.
        }
    }

    nonisolated private static func scanCachedShardsLocked() -> [String: PopopxScannedShard] {
        let root = cacheRoot()
        guard let videoDirs = try? FileManager.default.contentsOfDirectory(
            at: root, includingPropertiesForKeys: [.isDirectoryKey], options: [.skipsHiddenFiles]
        ) else { return [:] }
        var out: [String: PopopxScannedShard] = [:]
        for videoDir in videoDirs {
            guard (try? videoDir.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true else { continue }
            let videoId = videoDir.lastPathComponent
            guard let files = try? FileManager.default.contentsOfDirectory(
                at: videoDir, includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey],
                options: [.skipsHiddenFiles]
            ) else { continue }
            for file in files {
                let name = file.deletingPathExtension().lastPathComponent
                guard let dash = name.firstIndex(of: "-"),
                      let index = Int(name[..<dash]),
                      let values = try? file.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey]),
                      let size = values.fileSize else { continue }
                let modifiedAtMs = values.contentModificationDate.map {
                    Int64($0.timeIntervalSince1970 * 1_000)
                } ?? 0
                let shard = PopopxScannedShard(
                    url: file, videoId: videoId, index: index, bytes: Int64(size), modifiedAtMs: modifiedAtMs
                )
                out[shard.relativePath] = shard
            }
        }
        return out
    }

    nonisolated private static func fileModificationMs(_ url: URL) -> Int64? {
        guard let date = try? url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate else {
            return nil
        }
        return Int64(date.timeIntervalSince1970 * 1_000)
    }

    /// Reconcile metadata with disk, expire old shards, then evict least-recently-used entries
    /// until both the byte ceiling and the entry ceiling are satisfied.
    nonisolated private static func pruneLocked(
        nowMs: Int64,
        ttlMs: Int64,
        maximumBytes: Int64,
        maximumEntries: Int
    ) -> PopopxChannelsCacheIndex {
        var index = loadIndexLocked()
        let files = scanCachedShardsLocked()
        for key in Array(index.entries.keys) where files[key] == nil {
            index.entries.removeValue(forKey: key)
        }
        for (key, file) in files {
            if var entry = index.entries[key] {
                if entry.bytes != file.bytes {
                    entry.bytes = file.bytes
                    index.entries[key] = entry
                }
            } else {
                index.entries[key] = PopopxChannelsCacheEntry(
                    bytes: file.bytes, storedAtMs: file.modifiedAtMs, lastAccessAtMs: file.modifiedAtMs
                )
            }
        }
        if ttlMs >= 0 {
            let expired = index.entries.filter { _, entry in
                nowMs >= entry.storedAtMs && nowMs - entry.storedAtMs > ttlMs
            }.map(\.key)
            for key in expired {
                if let url = files[key]?.url {
                    try? FileManager.default.removeItem(at: url)
                }
                index.entries.removeValue(forKey: key)
            }
        }
        var total = index.entries.values.reduce(Int64(0)) { $0 + $1.bytes }
        if total > maximumBytes || index.entries.count > maximumEntries {
            let ordered = index.entries.sorted { lhs, rhs in
                if lhs.value.lastAccessAtMs != rhs.value.lastAccessAtMs {
                    return lhs.value.lastAccessAtMs < rhs.value.lastAccessAtMs
                }
                if lhs.value.storedAtMs != rhs.value.storedAtMs {
                    return lhs.value.storedAtMs < rhs.value.storedAtMs
                }
                return lhs.key < rhs.key
            }
            for (key, entry) in ordered {
                if total <= maximumBytes && index.entries.count <= maximumEntries { break }
                if let url = files[key]?.url {
                    try? FileManager.default.removeItem(at: url)
                }
                index.entries.removeValue(forKey: key)
                total -= entry.bytes
            }
        }
        saveIndexLocked(index)
        return index
    }

    nonisolated static func pruneCache(
        nowMs: Int64 = PopopxChannelsStore.nowMs(),
        ttlMs: Int64 = PopopxChannelsStore.cacheTTLMs,
        maximumBytes: Int64 = PopopxChannelsStore.cacheMaximumBytes,
        maximumEntries: Int = PopopxChannelsStore.cacheMaximumEntries
    ) {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        _ = pruneLocked(
            nowMs: nowMs, ttlMs: ttlMs, maximumBytes: maximumBytes, maximumEntries: maximumEntries
        )
    }

    nonisolated static func readCachedShard(
        videoId: String,
        shard: PopopxChannelShard,
        nowMs: Int64 = PopopxChannelsStore.nowMs(),
        ttlMs: Int64 = PopopxChannelsStore.cacheTTLMs
    ) -> Data? {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        let url = shardFileURL(videoId: videoId, shard: shard)
        guard let data = try? Data(contentsOf: url), Int64(data.count) == shard.bytes else { return nil }
        let key = cacheKey(videoId: videoId, shard: shard)
        var index = loadIndexLocked()
        let storedAt = index.entries[key]?.storedAtMs ?? fileModificationMs(url) ?? nowMs
        if ttlMs >= 0 && nowMs >= storedAt && nowMs - storedAt > ttlMs {
            try? FileManager.default.removeItem(at: url)
            index.entries.removeValue(forKey: key)
            saveIndexLocked(index)
            return nil
        }
        index.entries[key] = PopopxChannelsCacheEntry(
            bytes: Int64(data.count), storedAtMs: storedAt, lastAccessAtMs: nowMs
        )
        saveIndexLocked(index)
        return data
    }

    @discardableResult
    nonisolated static func writeCachedShard(
        videoId: String,
        shard: PopopxChannelShard,
        ciphertext: Data,
        nowMs: Int64 = PopopxChannelsStore.nowMs()
    ) -> Bool {
        guard !ciphertext.isEmpty, Int64(ciphertext.count) == shard.bytes else { return false }
        cacheLock.lock()
        defer { cacheLock.unlock() }
        let url = shardFileURL(videoId: videoId, shard: shard)
        do {
            try FileManager.default.createDirectory(
                at: url.deletingLastPathComponent(), withIntermediateDirectories: true
            )
            try ciphertext.write(to: url, options: [.atomic])
        } catch {
            return false
        }
        let key = cacheKey(videoId: videoId, shard: shard)
        var index = loadIndexLocked()
        index.entries[key] = PopopxChannelsCacheEntry(
            bytes: Int64(ciphertext.count), storedAtMs: nowMs, lastAccessAtMs: nowMs
        )
        saveIndexLocked(index)
        _ = pruneLocked(
            nowMs: nowMs, ttlMs: cacheTTLMs, maximumBytes: cacheMaximumBytes,
            maximumEntries: cacheMaximumEntries
        )
        return true
    }

    /// Every cached ciphertext file, with its size — after automatic TTL/LRU pruning.
    nonisolated static func cachedShardFiles() -> [(url: URL, videoId: String, index: Int, bytes: Int64)] {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        _ = pruneLocked(
            nowMs: nowMs(), ttlMs: cacheTTLMs, maximumBytes: cacheMaximumBytes,
            maximumEntries: cacheMaximumEntries
        )
        return scanCachedShardsLocked().values
            .map { (url: $0.url, videoId: $0.videoId, index: $0.index, bytes: $0.bytes) }
            .sorted { lhs, rhs in
                if lhs.videoId != rhs.videoId { return lhs.videoId < rhs.videoId }
                if lhs.index != rhs.index { return lhs.index < rhs.index }
                return lhs.url.lastPathComponent < rhs.url.lastPathComponent
            }
    }

    nonisolated static func cachedByteCount() -> Int64 {
        cachedShardFiles().reduce(0) { $0 + $1.bytes }
    }

    nonisolated static func cachedFragmentCount() -> Int {
        cachedShardFiles().count
    }

    @discardableResult
    nonisolated static func clearCache() -> Bool {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        let root = cacheRoot()
        do {
            if FileManager.default.fileExists(atPath: root.path) {
                try FileManager.default.removeItem(at: root)
            }
            return true
        } catch {
            return false
        }
    }

    // MARK: Ingestion

    @discardableResult
    func ingestChannels(data: Data, nowMs: Int64 = PopopxChannelsStore.nowMs(), senderContactId: Int64? = nil) -> PopopxChannelsApply {
        loadIfNeeded()
        let result = PopopxChannelsWire.ingest(data: data, current: channels, nowMs: nowMs)
        switch result {
        case let .stored(snapshot):
            channels = snapshot
            if let senderContactId { nodeContactId = senderContactId }
            save()
        case let .refused(reason, state):
            if reason == .keyMismatch, let state, state != channels {
                channels = state
                save()
            }
            log.log("channels: feed refused (\(reason.rawValue, privacy: .public))")
        }
        return result
    }

    @discardableResult
    func ingestTips(data: Data, nowMs: Int64 = PopopxChannelsStore.nowMs(), senderContactId: Int64? = nil) -> PopopxTipsApply {
        loadIfNeeded()
        let result = PopopxTipsWire.ingest(data: data, current: tips, nowMs: nowMs)
        switch result {
        case let .stored(snapshot):
            tips = snapshot
            if let senderContactId { nodeContactId = senderContactId }
            save()
        case let .refused(reason, state):
            if reason == .keyMismatch, let state, state != tips {
                tips = state
                save()
            }
            log.log("channels: tips manifest refused (\(reason.rawValue, privacy: .public))")
        }
        return result
    }

    func recordNodeContact(_ contactId: Int64) {
        loadIfNeeded()
        if nodeContactId != contactId {
            nodeContactId = contactId
            save()
        }
    }

    // MARK: Videos

    /// Newest first; equal timestamps keep the envelope order.
    var videos: [PopopxChannelVideo] {
        guard let snapshot = channels else { return [] }
        return snapshot.videos.enumerated()
            .sorted { lhs, rhs in
                let l = lhs.element.publishedAtMs
                let r = rhs.element.publishedAtMs
                return l != r ? l > r : lhs.offset < rhs.offset
            }
            .map(\.element)
    }

    func video(id: String) -> PopopxChannelVideo? {
        videos.first { $0.id == id }
    }

    /// The channel target id an order or receipt names: the snapshot's `nodeId`, when it is a
    /// valid `[A-Za-z0-9_-]{1,64}` identifier.
    var channelId: String? {
        guard let nodeId = channels?.nodeId, PopopxChannelOrderFields.isValidChannelId(nodeId) else { return nil }
        return nodeId
    }

    // MARK: Likes

    func isLiked(_ videoId: String) -> Bool {
        loadIfNeeded()
        return likedVideoIds.contains(videoId)
    }

    @discardableResult
    func toggleLike(_ videoId: String) -> Bool {
        loadIfNeeded()
        let nowLiked: Bool
        if likedVideoIds.contains(videoId) {
            likedVideoIds.remove(videoId)
            nowLiked = false
        } else {
            likedVideoIds.insert(videoId)
            nowLiked = true
        }
        save()
        return nowLiked
    }

    // MARK: Orders and receipts

    func recordOrder(_ record: PopopxChannelsOrderRecord) {
        loadIfNeeded()
        if let index = orders.firstIndex(where: { $0.nonce == record.nonce }) {
            orders[index] = record
        } else {
            orders.append(record)
            if orders.count > 200 { orders.removeFirst(orders.count - 200) }
        }
        save()
    }

    @discardableResult
    func markOrderSettled(nonce: String, atMs: Int64) -> Bool {
        loadIfNeeded()
        guard let index = orders.firstIndex(where: { $0.nonce == nonce }) else { return false }
        if orders[index].settledAtMs == nil {
            orders[index].settledAtMs = atMs
            save()
        }
        return true
    }

    func parsedReceipts() -> [PopopxBotChannelReceiptToken] {
        loadIfNeeded()
        return channelReceipts.compactMap { PopopxBotChannelReceiptToken.parseToken($0) }
    }

    func hasReceipt(nonce: String) -> Bool {
        loadIfNeeded()
        return channelReceipts.contains { PopopxBotChannelReceiptToken.parseToken($0)?.nonce == nonce }
    }

    /// Store one verified v2 receipt; returns true when it was new.
    @discardableResult
    func storeReceipt(_ token: PopopxBotChannelReceiptToken) -> Bool {
        loadIfNeeded()
        guard token.isIssuerSignatureValid else { return false }
        if hasReceipt(nonce: token.nonce) { return false }
        channelReceipts.append(token.wireString())
        if channelReceipts.count > 200 { channelReceipts.removeFirst(channelReceipts.count - 200) }
        save()
        return true
    }

    /// The active subscription receipt for a channel at `nowMs`, if any (longest remaining term wins).
    func activeSubscription(channelId: String, nowMs: Int64 = PopopxChannelsStore.nowMs()) -> PopopxBotChannelReceiptToken? {
        parsedReceipts()
            .filter { !$0.sku.isTip && $0.channelId == channelId && $0.expiresAtMs > nowMs }
            .max { $0.expiresAtMs < $1.expiresAtMs }
    }

    func newestReceipt(channelId: String, nowMs: Int64 = PopopxChannelsStore.nowMs()) -> PopopxBotChannelReceiptToken? {
        let matching = parsedReceipts().filter { $0.channelId == channelId }
        let active = matching.filter { !$0.sku.isTip && $0.expiresAtMs > nowMs }
        if let active = active.max(by: { $0.expiresAtMs < $1.expiresAtMs }) { return active }
        return matching.max { $0.issuedAtMs < $1.issuedAtMs }
    }

    // MARK: Tip declarations

    func recordTip(_ record: PopopxChannelsTipRecord) {
        loadIfNeeded()
        tipLog.append(record)
        if tipLog.count > 200 { tipLog.removeFirst(tipLog.count - 200) }
        save()
    }

    // MARK: Compute ledger

    func setComputeTipEnabled(_ enabled: Bool) {
        loadIfNeeded()
        if computeTipEnabled != enabled {
            computeTipEnabled = enabled
            save()
        }
    }

    /// Explicit user opt-in for public direct acceleration. Off by default: shard sharing stays
    /// Relay-First and the mirror listener stays loopback-only.
    func setAllowPublicDirectAcceleration(_ enabled: Bool) {
        loadIfNeeded()
        if allowPublicDirectAcceleration != enabled {
            allowPublicDirectAcceleration = enabled
            save()
        }
    }

    func addRelayed(bytes: Int64, seconds: Int64) {
        loadIfNeeded()
        guard bytes > 0 || seconds > 0 else { return }
        computeRelayedBytes += max(0, bytes)
        computeRelayedSeconds += max(0, seconds)
        save()
    }

    func recordComputeTicket(_ record: PopopxChannelsComputeRecord) {
        loadIfNeeded()
        computeTickets.append(record)
        if computeTickets.count > 100 { computeTickets.removeFirst(computeTickets.count - 100) }
        save()
    }

    // MARK: Clock

    nonisolated static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1_000)
    }
}
