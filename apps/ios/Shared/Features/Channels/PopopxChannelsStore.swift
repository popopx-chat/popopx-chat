//  PopopxChannelsStore.swift
//
//  Everything the Channels UI reads, and the one place a manifest becomes a channel: the
//  verification chain is `PopopxChannelsManifest.verify` (TOFU-pinned per channelId) and nothing
//  here re-implements it. What this class owns:
//
//  * the accepted manifests (`channels.json` from the bonded Mac, or a `CHANNEL_MANIFEST` sync
//    frame), kept with the identity key they verified under so a relaunch cannot present content
//    that was never checked;
//  * likes, sent money-tip receipts, compute work reports and creator grants;
//  * the BTCPay order book (default-off; see `PopopxChannelsSettings`), so an invoice that was
//    paid after the user left the sheet can still be settled;
//  * the resumable ciphertext/plaintext cache layout and the content keys (Keychain).
//
//  Persistence is plain JSON under Application Support: this is cache and local preference, not
//  key material. Content keys — the only secrets here — live in the Keychain through
//  `PopopxChannelsKeyVault` and never in the JSON file.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import Foundation
import Security
import os

// MARK: - Records

struct PopopxChannelRecord: Codable, Hashable, Identifiable, Sendable {
    var channelId: String
    var manifest: PopopxChannelsManifest
    /// The conversation the update arrived in, when it arrived over chat. The sync-channel
    /// reception falls back to the bonded node's contact id (there is exactly one bond).
    var senderContactId: Int64?
    var pinnedIdentityKey: String
    var receivedAtMs: Int64

    var id: String { channelId }
}

struct PopopxChannelTipRecord: Codable, Hashable, Sendable {
    var channelId: String
    var videoId: String
    var amountSats: Int64
    var method: String
    var txReference: String
    var atMs: Int64
}

struct PopopxChannelOrderRecord: Codable, Hashable, Identifiable, Sendable {
    var nonce: String
    var channelId: String
    var amountSats: Int64
    var invoiceURL: String
    var createdAtMs: Int64
    var paid: Bool
    var receipt: String?

    var id: String { nonce }
}

struct PopopxChannelsPersistedState: Codable, Sendable {
    var records: [PopopxChannelRecord] = []
    var likes: Set<String> = []
    var tips: [PopopxChannelTipRecord] = []
    var grants: [PopopxChannelsGrant] = []
    var btcpayUnlocks: [String: Int64] = [:]
    var workReports: [PopopxChannelsWorkReport] = []
    var orders: [PopopxChannelOrderRecord] = []
}

// MARK: - Key vault

/// Content keys, one Keychain entry per channel and epoch. `AfterFirstUnlockThisDeviceOnly`:
/// a background fetch that lands before the first unlock after a reboot gets nothing, and the
/// key never leaves this device through a backup.
enum PopopxChannelsKeyVault {
    private static let service = "com.popopxchat.channels.keys"

    private static func account(channelId: String, epoch: Int) -> String {
        "\(channelId)#\(epoch)"
    }

    private static func baseQuery(channelId: String, epoch: Int) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account(channelId: channelId, epoch: epoch)
        ]
    }

    @discardableResult
    static func store(key: Data, channelId: String, epoch: Int) -> Bool {
        guard key.count == 32 else { return false }
        var query = baseQuery(channelId: channelId, epoch: epoch)
        SecItemDelete(query as CFDictionary)
        query[kSecValueData as String] = key
        query[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(query as CFDictionary, nil) == errSecSuccess
    }

    static func key(channelId: String, epoch: Int) -> Data? {
        var query = baseQuery(channelId: channelId, epoch: epoch)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data, data.count == 32
        else { return nil }
        return data
    }
}

// MARK: - Settings

/// The two switches this module adds, both default-off and both user-configured. No host is
/// compiled in: the gateway URL is typed by the user (https, or loopback http for a local suite),
/// which is also what keeps `check-no-prod-servers.sh` honest.
enum PopopxChannelsSettings {
    static let gatewayURLKey = "popopx.channels.btcpayGateway"
    static let gatewayEnabledKey = "popopx.channels.btcpayEnabled"
    static let mirrorEnabledKey = "popopx.channels.mirrorEnabled"

    static var gatewayURL: String {
        UserDefaults.standard.string(forKey: gatewayURLKey) ?? ""
    }

    static var gatewayEnabled: Bool {
        UserDefaults.standard.bool(forKey: gatewayEnabledKey)
    }

    static var mirrorEnabled: Bool {
        UserDefaults.standard.bool(forKey: mirrorEnabledKey)
    }

    /// https everywhere, plus http on loopback exactly as the business gateway allows: a local
    /// test suite is the one place a plain-http gateway exists, and non-loopback cleartext is
    /// refused rather than silently downgraded.
    static func normalizedGateway(_ raw: String) -> URL? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= PopopxChannelsLimits.maximumURLCharacters,
              let url = URL(string: trimmed), let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased(), !host.isEmpty
        else { return nil }
        if scheme == "https" { return url }
        if scheme == "http", host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]" {
            return url
        }
        return nil
    }

    static func usableGateway() -> URL? {
        guard gatewayEnabled, let url = normalizedGateway(gatewayURL) else { return nil }
        return url
    }
}

// MARK: - Store

@MainActor
final class PopopxChannelsStore: ObservableObject {
    static let shared = PopopxChannelsStore()

    @Published private(set) var state = PopopxChannelsPersistedState()
    /// Bumped whenever a content key lands in the Keychain. Keys are not part of `state`, so
    /// without this the player page would never learn that its missing key has arrived.
    @Published private(set) var keyRevision = 0

    private var loaded = false
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")

    private init() {}

    // MARK: Loading / saving

    func loadIfNeeded() {
        guard !loaded else { return }
        loaded = true
        guard let data = try? Data(contentsOf: Self.stateURL()) else { return }
        if let decoded = try? JSONDecoder().decode(PopopxChannelsPersistedState.self, from: data) {
            state = decoded
        } else {
            log.error("channels: persisted state unreadable, starting empty")
        }
    }

    private func save() {
        let url = Self.stateURL()
        do {
            try FileManager.default.createDirectory(
                at: url.deletingLastPathComponent(), withIntermediateDirectories: true
            )
            let data = try JSONEncoder().encode(state)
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
    }

    nonisolated static func videoDirectory(channelId: String, videoId: String) -> URL {
        cacheRoot()
            .appendingPathComponent(Self.safeName(channelId), isDirectory: true)
            .appendingPathComponent(Self.safeName(videoId), isDirectory: true)
    }

    nonisolated static func cipherURL(channelId: String, videoId: String, index: Int) -> URL {
        videoDirectory(channelId: channelId, videoId: videoId)
            .appendingPathComponent(String(format: "frag-%06d.bin", index))
    }

    nonisolated static func plainURL(channelId: String, videoId: String) -> URL {
        videoDirectory(channelId: channelId, videoId: videoId)
            .appendingPathComponent("plain.mp4")
    }

    /// The manifest validator already restricts ids to this alphabet, so this is the second belt
    /// rather than the only one: these strings become path components.
    nonisolated static func safeName(_ raw: String) -> String {
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._")
        let sanitized = raw.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" }
        let text = String(sanitized.prefix(80))
        return text.isEmpty ? "_" : text
    }

    @discardableResult
    nonisolated static func ensureVideoDirectory(channelId: String, videoId: String) -> URL? {
        let url = videoDirectory(channelId: channelId, videoId: videoId)
        do {
            try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
            return url
        } catch {
            return nil
        }
    }

    // MARK: Queries

    var channels: [PopopxChannelRecord] { state.records }

    var channelCount: Int { state.records.count }

    /// Every published video across accepted channels, newest first.
    var allVideos: [(record: PopopxChannelRecord, video: PopopxChannelVideo)] {
        state.records.flatMap { record in
            record.manifest.body.videos.map { (record, $0) }
        }
        .sorted { $0.video.publishedAtMs > $1.video.publishedAtMs }
    }

    func record(channelId: String) -> PopopxChannelRecord? {
        state.records.first { $0.channelId == channelId }
    }

    func manifest(channelId: String) -> PopopxChannelsManifest? {
        record(channelId: channelId)?.manifest
    }

    func senderContactId(channelId: String) -> Int64? {
        record(channelId: channelId)?.senderContactId
    }

    func grant(channelId: String, now: Date = Date()) -> PopopxChannelsGrant? {
        let nowMs = Int64(now.timeIntervalSince1970 * 1_000)
        return state.grants
            .filter { $0.channelId == channelId && $0.unlocksChannel(at: nowMs) }
            .max { $0.expiresAtMs < $1.expiresAtMs }
    }

    /// Whether the channel's content may be decrypted on this device right now.
    func isUnlocked(channelId: String, now: Date = Date()) -> Bool {
        guard let record = record(channelId: channelId) else { return false }
        if !record.manifest.body.paid { return true }
        if PopopxCreditsManager.shared.ticket(forChannelId: channelId) != nil { return true }
        let nowMs = Int64(now.timeIntervalSince1970 * 1_000)
        if let expiry = state.btcpayUnlocks[channelId], nowMs < expiry { return true }
        return grant(channelId: channelId, now: now) != nil
    }

    // MARK: Ingestion

    enum IngestResult: Equatable, Sendable {
        case stored(channelId: String)
        case refused(channelId: String, reason: PopopxChannelsManifest.Refusal)
    }

    /// TOFU pinning per channel, the same rule the node feed uses: the first accepted manifest
    /// pins the identity key, and a later manifest signed by another key is refused and leaves
    /// the pinned record alone. A manifest that is not strictly newer than the stored one is not
    /// an error — it is the same update arriving twice, and answering "stored" keeps the caller
    /// simple.
    @discardableResult
    func ingest(manifest incoming: PopopxChannelsManifest, senderContactId: Int64?) -> IngestResult {
        loadIfNeeded()
        let channelId = incoming.body.channelId
        let existing = record(channelId: channelId)
        let outcome = PopopxChannelsManifest.verify(
            incoming,
            trustedPublicKey: existing?.pinnedIdentityKey,
            newerThan: existing?.manifest.body.generatedAtMs
        )
        switch outcome {
        case let .refused(reason):
            if reason == .stale, existing != nil {
                // Not newer, but verified against the pinned key: same update, second delivery.
                return .stored(channelId: channelId)
            }
            log.info("channels: manifest refused (\(reason.rawValue, privacy: .public))")
            return .refused(channelId: channelId, reason: reason)
        case let .accepted(manifest):
            let record = PopopxChannelRecord(
                channelId: channelId,
                manifest: manifest,
                senderContactId: senderContactId ?? existing?.senderContactId,
                pinnedIdentityKey: manifest.body.identityKey,
                receivedAtMs: Int64(Date().timeIntervalSince1970 * 1_000)
            )
            state.records.removeAll { $0.channelId == channelId }
            state.records.append(record)
            state.records.sort { $0.manifest.body.generatedAtMs > $1.manifest.body.generatedAtMs }
            save()
            return .stored(channelId: channelId)
        }
    }

    /// One `channels.json` update: each manifest verifies on its own; one bad item does not
    /// throw away its neighbours, and the refusal list is returned for the journal.
    @discardableResult
    func ingestUpdateFile(_ data: Data, senderContactId: Int64?) -> [IngestResult] {
        guard let update = PopopxChannelsUpdate.parse(data) else {
            return [.refused(channelId: "", reason: .protocolMismatch)]
        }
        return update.manifests.map { ingest(manifest: $0, senderContactId: senderContactId) }
    }

    // MARK: Likes

    private func likeKey(channelId: String, videoId: String) -> String {
        "\(channelId)/\(videoId)"
    }

    func isLiked(channelId: String, videoId: String) -> Bool {
        state.likes.contains(likeKey(channelId: channelId, videoId: videoId))
    }

    func setLiked(_ liked: Bool, channelId: String, videoId: String) {
        loadIfNeeded()
        let key = likeKey(channelId: channelId, videoId: videoId)
        if liked { state.likes.insert(key) } else { state.likes.remove(key) }
        save()
    }

    // MARK: Tips

    func recordTip(_ record: PopopxChannelTipRecord) {
        loadIfNeeded()
        guard !state.tips.contains(where: {
            $0.channelId == record.channelId && $0.atMs == record.atMs
                && $0.amountSats == record.amountSats && $0.method == record.method
        }) else { return }
        state.tips.append(record)
        if state.tips.count > 500 { state.tips.removeFirst(state.tips.count - 500) }
        save()
    }

    func tips(channelId: String) -> [PopopxChannelTipRecord] {
        state.tips.filter { $0.channelId == channelId }.sorted { $0.atMs > $1.atMs }
    }

    // MARK: Grants

    @discardableResult
    func applyGrant(_ grant: PopopxChannelsGrant) -> Bool {
        loadIfNeeded()
        guard let manifest = manifest(channelId: grant.channelId),
              grant.isSignatureValid(manifest: manifest)
        else { return false }
        state.grants.removeAll { $0.channelId == grant.channelId && $0.issuedAtMs == grant.issuedAtMs }
        state.grants.append(grant)
        if state.grants.count > 200 { state.grants.removeFirst(state.grants.count - 200) }
        save()
        return true
    }

    // MARK: Work reports

    func recordWorkReport(_ report: PopopxChannelsWorkReport) {
        loadIfNeeded()
        state.workReports.append(report)
        if state.workReports.count > 200 {
            state.workReports.removeFirst(state.workReports.count - 200)
        }
        save()
    }

    // MARK: BTCPay orders

    func upsertOrder(_ order: PopopxChannelOrderRecord) {
        loadIfNeeded()
        state.orders.removeAll { $0.nonce == order.nonce }
        state.orders.append(order)
        if state.orders.count > 100 { state.orders.removeFirst(state.orders.count - 100) }
        save()
    }

    func order(nonce: String) -> PopopxChannelOrderRecord? {
        state.orders.first { $0.nonce == nonce }
    }

    /// The fan paid through the gateway and the receipt verified: the channel stays open for the
    /// period the creator's price page promised, measured from now.
    func markBTCPayUnlocked(channelId: String, seconds: Int) {
        loadIfNeeded()
        let until = Int64(Date().timeIntervalSince1970 * 1_000) + Int64(max(seconds, 0)) * 1_000
        state.btcpayUnlocks[channelId] = until
        save()
    }

    func btcpayUnlockExpiry(channelId: String) -> Int64? {
        state.btcpayUnlocks[channelId]
    }

    // MARK: Keys

    func contentKey(channelId: String, epoch: Int) -> Data? {
        PopopxChannelsKeyVault.key(channelId: channelId, epoch: epoch)
    }

    @discardableResult
    func storeKey(_ key: Data, channelId: String, epoch: Int) -> Bool {
        let stored = PopopxChannelsKeyVault.store(key: key, channelId: channelId, epoch: epoch)
        if stored { keyRevision += 1 }
        return stored
    }
}
