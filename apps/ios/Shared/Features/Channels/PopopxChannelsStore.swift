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

    private var loaded = false
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")

    private init() {}

    // MARK: Loading / saving

    func loadIfNeeded() {
        guard !loaded else { return }
        loaded = true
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

    nonisolated static func readCachedShard(videoId: String, shard: PopopxChannelShard) -> Data? {
        let url = shardFileURL(videoId: videoId, shard: shard)
        guard let data = try? Data(contentsOf: url), Int64(data.count) == shard.bytes else { return nil }
        return data
    }

    @discardableResult
    nonisolated static func writeCachedShard(videoId: String, shard: PopopxChannelShard, ciphertext: Data) -> Bool {
        guard !ciphertext.isEmpty, Int64(ciphertext.count) == shard.bytes else { return false }
        let url = shardFileURL(videoId: videoId, shard: shard)
        do {
            try FileManager.default.createDirectory(
                at: url.deletingLastPathComponent(), withIntermediateDirectories: true
            )
            try ciphertext.write(to: url, options: [.atomic])
            return true
        } catch {
            return false
        }
    }

    /// Every cached ciphertext file, with its size — the mirror service lists these to serve.
    nonisolated static func cachedShardFiles() -> [(url: URL, videoId: String, index: Int, bytes: Int64)] {
        let root = cacheRoot()
        guard let videoDirs = try? FileManager.default.contentsOfDirectory(
            at: root, includingPropertiesForKeys: [.isDirectoryKey], options: [.skipsHiddenFiles]
        ) else { return [] }
        var out: [(URL, String, Int, Int64)] = []
        for videoDir in videoDirs {
            let videoId = videoDir.lastPathComponent
            guard let files = try? FileManager.default.contentsOfDirectory(
                at: videoDir, includingPropertiesForKeys: [.fileSizeKey], options: [.skipsHiddenFiles]
            ) else { continue }
            for file in files {
                let name = file.deletingPathExtension().lastPathComponent
                guard let dash = name.firstIndex(of: "-"),
                      let index = Int(name[..<dash]),
                      let values = try? file.resourceValues(forKeys: [.fileSizeKey]),
                      let size = values.fileSize else { continue }
                out.append((file, videoId, index, Int64(size)))
            }
        }
        return out
    }

    nonisolated static func cachedByteCount() -> Int64 {
        cachedShardFiles().reduce(0) { $0 + $1.bytes }
    }

    nonisolated static func cachedFragmentCount() -> Int {
        cachedShardFiles().count
    }

    @discardableResult
    nonisolated static func clearCache() -> Bool {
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
