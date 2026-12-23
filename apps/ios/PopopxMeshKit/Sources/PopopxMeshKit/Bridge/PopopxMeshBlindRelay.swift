//
//  PopopxMeshBlindRelay.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Blind relay for three-way stranger bridging: an offline island unknown to the online bridge may
//  register a short-lived anonymous beacon, receive the bridge's one-time return delivery header
//  inside a grant, and later have replies and receipts routed back over BLE without either side
//  ever entering the other's contact or chat list. The anonymous SMP transport is an injected seam:
//  the app supplies the queue writer, tests supply an in-memory fabric.
//

import CryptoKit
import Foundation

public extension PopopxMeshAdvancedSettings {
    static let allowAnonymousBlindRelayKey = "chat.popopx.mesh.advanced.allowAnonymousBlindRelay"

    /// Anonymous blind relay is off until the Bluetooth mesh is turned on: enabling the mesh links
    /// it on together with the anonymous bridge, and an explicit off on either key survives.
    static func allowAnonymousBlindRelay(defaults: UserDefaults = .standard) -> Bool {
        defaults.bool(forKey: allowAnonymousBlindRelayKey)
    }

    static func setAllowAnonymousBlindRelay(_ enabled: Bool, defaults: UserDefaults = .standard) {
        defaults.set(enabled, forKey: allowAnonymousBlindRelayKey)
    }

    /// Links the anonymous blind relay to the mesh fuse: turning the mesh on turns the anonymous
    /// bridge and the blind relay on with it, unless the owner already switched the relay off — an
    /// explicit `false` on either key is remembered and is never overwritten here.
    public static func enableAnonymousRelayWhenMeshTurnsOn(defaults: UserDefaults = .standard) {
        let explicitlyOff = defaults.object(forKey: allowAnonymousBridgeKey) as? Bool == false
            || defaults.object(forKey: allowAnonymousBlindRelayKey) as? Bool == false
        guard !explicitlyOff else {
            PopopxMeshLog.route.info("⚙️ anonymous relay stays off: the owner switched it off")
            return
        }
        setAllowAnonymousBridge(true, defaults: defaults)
        setAllowAnonymousBlindRelay(true, defaults: defaults)
        PopopxMeshLog.route.notice("⚙️ anonymous blind relay linked on with the mesh")
    }

    /// Whether this mesh key may register a reverse beacon without a bound friend: either the
    /// existing per-peer admission holds, or anonymous bridging plus the blind relay are both on.
    static func admitsReverseBeaconRegistrant(
        _ meshPublicKeyHex: String?,
        defaults: UserDefaults = .standard
    ) -> Bool {
        guard let canonical = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(meshPublicKeyHex) else {
            return false
        }
        if allowReverseBridgeForPeer(canonical, defaults: defaults) { return true }
        return allowAnonymousBridge(defaults: defaults) && allowAnonymousBlindRelay(defaults: defaults)
    }
}

/// The bridge node's answer to an anonymous beacon registration: the one-time delivery header the
/// island must stamp on replies and receipts so they travel back to the bridge's own SMP queue.
public struct PopopxMeshReverseBeaconGrant: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXREV1_REG_ACK:"
    public static let schemaVersion = 1

    public let v: Int
    public let beaconId: String
    public let islandPub: String
    public let replyBeacon: PopopxMeshReplyBeacon
    public let issuedAt: Int64

    enum CodingKeys: String, CodingKey {
        case v
        case beaconId = "beacon_id"
        case islandPub = "island_pub"
        case replyBeacon = "reply_beacon"
        case issuedAt = "issued_at"
    }

    public init?(
        beaconId: String,
        islandPublicKey: Data,
        replyBeacon: PopopxMeshReplyBeacon,
        issuedAt: Int64
    ) {
        guard PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              islandPublicKey.count == PopopxMeshIdentity.keyByteCount,
              (try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandPublicKey)) != nil,
              replyBeacon.isStructurallyValid,
              replyBeacon.beaconId == beaconId,
              replyBeacon.islandPublicKey == islandPublicKey,
              issuedAt > 0
        else { return nil }
        self.v = Self.schemaVersion
        self.beaconId = beaconId
        self.islandPub = PopopxMeshReverseCodec.base64URL(islandPublicKey)
        self.replyBeacon = replyBeacon
        self.issuedAt = issuedAt
    }

    private init?(
        version: Int,
        beaconId: String,
        islandPub: String,
        replyBeacon: PopopxMeshReplyBeacon,
        issuedAt: Int64
    ) {
        guard version == Self.schemaVersion,
              let islandRaw = PopopxMeshReverseCodec.decodeBase64URL(islandPub),
              let validated = PopopxMeshReverseBeaconGrant(
                  beaconId: beaconId,
                  islandPublicKey: islandRaw,
                  replyBeacon: replyBeacon,
                  issuedAt: issuedAt
              )
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let beaconId = try container.decode(String.self, forKey: .beaconId)
        let islandPub = try container.decode(String.self, forKey: .islandPub)
        let replyBeacon = try container.decode(PopopxMeshReplyBeacon.self, forKey: .replyBeacon)
        let issuedAt = try container.decode(Int64.self, forKey: .issuedAt)
        guard let validated = PopopxMeshReverseBeaconGrant(
            version: version,
            beaconId: beaconId,
            islandPub: islandPub,
            replyBeacon: replyBeacon,
            issuedAt: issuedAt
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "invalid grant")
            )
        }
        self = validated
    }

    public var islandPublicKey: Data? {
        guard let raw = PopopxMeshReverseCodec.decodeBase64URL(islandPub),
              raw.count == PopopxMeshIdentity.keyByteCount
        else { return nil }
        return raw
    }

    public var isStructurallyValid: Bool {
        v == Self.schemaVersion
            && PopopxMeshReverseCodec.isValidBeaconId(beaconId)
            && islandPublicKey != nil
            && replyBeacon.isStructurallyValid
            && replyBeacon.beaconId == beaconId
            && replyBeacon.islandPublicKey == islandPublicKey
            && issuedAt > 0
    }

    public func isValid(now: Date) -> Bool {
        abs(issuedAt - PopopxMeshReverseClock.millis(now)) <= PopopxMeshReverseLimits.clockSkewMs
            && replyBeacon.isValid(now: now)
    }

    public func encodedPayload() -> String? {
        guard let data = PopopxMeshReverseCodec.encodeSorted(self) else { return nil }
        return PopopxMeshReverseCodec.base64URL(data)
    }

    public func encodedText() -> String? {
        guard let payload = encodedPayload() else { return nil }
        let text = Self.wirePrefix + payload
        guard text.utf8.count <= PopopxMeshReverseLimits.maxGrantTextBytes else { return nil }
        return text
    }

    private struct RawGrant: Decodable {
        struct RawBeacon: Decodable {
            let v: Int?
            let beaconId: String?
            let relayAddress: String?
            let queueId: String?
            let islandPub: String?
            let expiresAt: Int64?

            enum CodingKeys: String, CodingKey {
                case v
                case beaconId = "beacon_id"
                case relayAddress = "relay_address"
                case queueId = "queue_id"
                case islandPub = "island_pub"
                case expiresAt = "expires_at"
            }
        }

        let v: Int?
        let beaconId: String?
        let islandPub: String?
        let replyBeacon: RawBeacon?
        let issuedAt: Int64?

        enum CodingKeys: String, CodingKey {
            case v
            case beaconId = "beacon_id"
            case islandPub = "island_pub"
            case replyBeacon = "reply_beacon"
            case issuedAt = "issued_at"
        }
    }

    public static func parse(_ text: String) -> Result<PopopxMeshReverseBeaconGrant, PopopxMeshReverseError> {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxGrantTextBytes,
              text.hasPrefix(wirePrefix)
        else { return .failure(.invalidPayload) }
        let encoded = String(text.dropFirst(wirePrefix.count))
        guard let data = PopopxMeshReverseCodec.decodeBase64URL(encoded),
              let raw = try? JSONDecoder().decode(RawGrant.self, from: data)
        else { return .failure(.invalidPayload) }
        guard let version = raw.v else { return .failure(.invalidPayload) }
        guard version == schemaVersion else { return .failure(.invalidVersion) }
        guard let beaconId = raw.beaconId,
              PopopxMeshReverseCodec.isValidBeaconId(beaconId)
        else { return .failure(.invalidBeaconId) }
        guard let islandPub = raw.islandPub,
              let islandRaw = PopopxMeshReverseCodec.decodeBase64URL(islandPub),
              islandRaw.count == PopopxMeshIdentity.keyByteCount,
              (try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandRaw)) != nil
        else { return .failure(.invalidPublicKey) }
        guard let rawBeacon = raw.replyBeacon,
              let beaconVersion = rawBeacon.v,
              beaconVersion == PopopxMeshReplyBeacon.schemaVersion,
              let beaconIdInReply = rawBeacon.beaconId,
              let relayAddress = rawBeacon.relayAddress,
              let queueId = rawBeacon.queueId,
              let beaconIslandPub = rawBeacon.islandPub,
              let expiresAt = rawBeacon.expiresAt,
              beaconIdInReply == beaconId,
              beaconIslandPub == islandPub,
              let replyBeacon = PopopxMeshReplyBeacon(
                  beaconId: beaconIdInReply,
                  relayAddress: relayAddress,
                  queueId: queueId,
                  islandPublicKey: islandRaw,
                  expiresAt: expiresAt
              )
        else { return .failure(.invalidReplyBeacon) }
        guard let issuedAt = raw.issuedAt, issuedAt > 0 else {
            return .failure(.invalidPayload)
        }
        guard let grant = PopopxMeshReverseBeaconGrant(
            beaconId: beaconId,
            islandPublicKey: islandRaw,
            replyBeacon: replyBeacon,
            issuedAt: issuedAt
        ) else { return .failure(.invalidPayload) }
        return .success(grant)
    }

    public static func decode(_ text: String) -> PopopxMeshReverseBeaconGrant? {
        try? parse(text).get()
    }
}

/// The bridge node's refusal of an anonymous beacon registration: the beacon it declined plus the
/// bridge's machine-readable reason token. The island drops the ledger entry so the next uplink
/// attempt mints a fresh beacon instead of waiting for the refused one to expire.
public struct PopopxMeshReverseBeaconNack: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXREV1_REG_NACK:"
    public static let schemaVersion = 1

    public let v: Int
    public let beaconId: String
    public let reason: String

    enum CodingKeys: String, CodingKey {
        case v
        case beaconId = "beacon_id"
        case reason
    }

    public init?(beaconId: String, reason: String) {
        guard PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              PopopxMeshReverseCodec.isValidNackReason(reason)
        else { return nil }
        self.v = Self.schemaVersion
        self.beaconId = beaconId
        self.reason = reason
    }

    private init?(version: Int, beaconId: String, reason: String) {
        guard version == Self.schemaVersion,
              let validated = PopopxMeshReverseBeaconNack(beaconId: beaconId, reason: reason)
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let beaconId = try container.decode(String.self, forKey: .beaconId)
        let reason = try container.decode(String.self, forKey: .reason)
        guard let validated = PopopxMeshReverseBeaconNack(
            version: version,
            beaconId: beaconId,
            reason: reason
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "invalid nack")
            )
        }
        self = validated
    }

    public var isStructurallyValid: Bool {
        v == Self.schemaVersion
            && PopopxMeshReverseCodec.isValidBeaconId(beaconId)
            && PopopxMeshReverseCodec.isValidNackReason(reason)
    }

    public func encodedPayload() -> String? {
        guard let data = PopopxMeshReverseCodec.encodeSorted(self) else { return nil }
        return PopopxMeshReverseCodec.base64URL(data)
    }

    public func encodedText() -> String? {
        guard let payload = encodedPayload() else { return nil }
        let text = Self.wirePrefix + payload
        guard text.utf8.count <= PopopxMeshReverseLimits.maxNackTextBytes else { return nil }
        return text
    }

    private struct RawNack: Decodable {
        let v: Int?
        let beaconId: String?
        let reason: String?

        enum CodingKeys: String, CodingKey {
            case v
            case beaconId = "beacon_id"
            case reason
        }
    }

    public static func parse(_ text: String) -> Result<PopopxMeshReverseBeaconNack, PopopxMeshReverseError> {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxNackTextBytes,
              text.hasPrefix(wirePrefix)
        else { return .failure(.invalidPayload) }
        let encoded = String(text.dropFirst(wirePrefix.count))
        guard let data = PopopxMeshReverseCodec.decodeBase64URL(encoded),
              let raw = try? JSONDecoder().decode(RawNack.self, from: data)
        else { return .failure(.invalidPayload) }
        guard let version = raw.v else { return .failure(.invalidPayload) }
        guard version == schemaVersion else { return .failure(.invalidVersion) }
        guard let beaconId = raw.beaconId,
              PopopxMeshReverseCodec.isValidBeaconId(beaconId)
        else { return .failure(.invalidBeaconId) }
        guard let reason = raw.reason,
              PopopxMeshReverseCodec.isValidNackReason(reason)
        else { return .failure(.invalidPayload) }
        // Canonical round-trip: catches reordered keys, duplicate keys, unknown keys and any
        // non-canonical encoding of the same object Android would have rejected.
        guard let nack = PopopxMeshReverseBeaconNack(beaconId: beaconId, reason: reason),
              nack.encodedPayload() == encoded
        else { return .failure(.invalidPayload) }
        return .success(nack)
    }

    public static func decode(_ text: String) -> PopopxMeshReverseBeaconNack? {
        try? parse(text).get()
    }
}

/// Result of minting an anonymous registration on the island: the payload to send in a
/// `PPXREV1_REG:` control frame plus the local ledger coordinates for the eventual grant.
public struct PopopxMeshBlindRelayRegistration: Hashable, Sendable {
    public let registration: PopopxMeshReverseBeaconRegistration
    public let registrationPayload: String
    public let registrationText: String
    public let beaconId: String
    public let bridgeMeshPublicKeyHex: String
    public let issuedAtMs: Int64
    public let expiresAtMs: Int64

    public init(
        registration: PopopxMeshReverseBeaconRegistration,
        registrationPayload: String,
        registrationText: String,
        beaconId: String,
        bridgeMeshPublicKeyHex: String,
        issuedAtMs: Int64,
        expiresAtMs: Int64
    ) {
        self.registration = registration
        self.registrationPayload = registrationPayload
        self.registrationText = registrationText
        self.beaconId = beaconId
        self.bridgeMeshPublicKeyHex = bridgeMeshPublicKeyHex
        self.issuedAtMs = issuedAtMs
        self.expiresAtMs = expiresAtMs
    }
}

public struct PopopxMeshBlindRelayDownlinkEntry: Hashable, Sendable {
    public let beaconId: String
    public let bridgeMeshPublicKeyHex: String
    public let islandPublicKey: Data
    public let expiresAtMs: Int64
    public let replyBeacon: PopopxMeshReplyBeacon?

    public init(
        beaconId: String,
        bridgeMeshPublicKeyHex: String,
        islandPublicKey: Data,
        expiresAtMs: Int64,
        replyBeacon: PopopxMeshReplyBeacon?
    ) {
        self.beaconId = beaconId
        self.bridgeMeshPublicKeyHex = bridgeMeshPublicKeyHex
        self.islandPublicKey = islandPublicKey
        self.expiresAtMs = expiresAtMs
        self.replyBeacon = replyBeacon
    }
}

/// Island-side ledger for anonymous blind relays. Nothing here touches contacts or chats: every
/// entry is a TTL-bounded beacon the island itself minted for one bridge key. With a `fileURL` the
/// ledger is persisted (surviving relaunch and stop/start) so a carrier answering a grant the island
/// handed out before a restart still validates instead of failing as an unknown beacon.
public actor PopopxMeshBlindRelayIsland {
    public static let fileName = "blind_relay_island_beacons.json"
    public static let schemaVersion = 1

    private struct Entry {
        let beaconId: String
        let bridgeMeshPublicKeyHex: String
        let islandPublicKey: Data
        var nonce: String
        var issuedAtMs: Int64
        var expiresAtMs: Int64
        var replyBeacon: PopopxMeshReplyBeacon?
    }

    private struct PersistedEntry: Codable {
        var beaconId: String
        var bridgeMeshPublicKeyHex: String
        var islandPublicKeyBase64: String
        var nonce: String
        var issuedAtMs: Int64
        var expiresAtMs: Int64
        var replyBeacon: PopopxMeshReplyBeacon?
    }

    private struct Stored: Codable {
        var schemaVersion: Int
        var entries: [PersistedEntry]
    }

    private let admissionProvider: @Sendable (String) -> Bool
    private let nowProvider: @Sendable () -> Date
    private let beaconIDProvider: @Sendable () -> String
    private let nonceProvider: @Sendable () -> Data
    private let ttlSeconds: Int
    private let maxEntries: Int
    /// `nil` keeps the ledger in memory only (unit tests that do not name a file).
    private let fileURL: URL?

    private var entries: [String: Entry] = [:]
    private var latestByBridge: [String: String] = [:]
    /// Beacons whose live grant was loaded from the persisted ledger at init. A cold start keeps
    /// the grant but not the Noise session with the bridge, so the host rebuilds the tunnel for
    /// these and re-sends the registration under the same beaconId before this set is cleared.
    /// Process-scoped by nature: never persisted.
    private var restoredGrantBeaconIds: Set<String> = []

    public init(
        admissionProvider: @escaping @Sendable (String) -> Bool = {
            PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant($0)
        },
        now: @escaping @Sendable () -> Date = { Date() },
        beaconIDProvider: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() },
        nonceProvider: @escaping @Sendable () -> Data = {
            Data((0..<16).map { _ in UInt8.random(in: 0...255) })
        },
        ttlSeconds: Int = PopopxMeshReverseLimits.defaultTTLSeconds,
        maxEntries: Int = PopopxMeshReverseLimits.maxBeacons,
        fileURL: URL? = nil
    ) {
        self.admissionProvider = admissionProvider
        self.nowProvider = now
        self.beaconIDProvider = beaconIDProvider
        self.nonceProvider = nonceProvider
        self.ttlSeconds = ttlSeconds
        self.maxEntries = max(1, maxEntries)
        self.fileURL = fileURL
        guard let fileURL,
              let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data),
              stored.schemaVersion == Self.schemaVersion
        else { return }
        let nowMs = PopopxMeshReverseClock.millis(now())
        var loaded: [String: Entry] = [:]
        for item in stored.entries.sorted(by: { ($0.issuedAtMs, $0.beaconId) < ($1.issuedAtMs, $1.beaconId) }) {
            guard loaded.count < self.maxEntries else { break }
            let beaconId = item.beaconId.trimmingCharacters(in: .whitespacesAndNewlines)
            guard PopopxMeshReverseCodec.isValidBeaconId(beaconId),
                  loaded[beaconId] == nil,
                  let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(item.bridgeMeshPublicKeyHex),
                  admissionProvider(bridgeKey),
                  let islandPublicKey = Data(base64Encoded: item.islandPublicKeyBase64),
                  islandPublicKey.count == PopopxMeshIdentity.keyByteCount,
                  PopopxMeshReverseCodec.decodeBase64URL(item.nonce)?.count == 16,
                  item.expiresAtMs > nowMs
            else { continue }
            loaded[beaconId] = Entry(
                beaconId: beaconId,
                bridgeMeshPublicKeyHex: bridgeKey,
                islandPublicKey: islandPublicKey,
                nonce: item.nonce,
                issuedAtMs: item.issuedAtMs,
                expiresAtMs: item.expiresAtMs,
                replyBeacon: item.replyBeacon
            )
        }
        entries = loaded
        for (beaconId, entry) in loaded {
            if let currentId = latestByBridge[entry.bridgeMeshPublicKeyHex],
               let current = loaded[currentId],
               (current.issuedAtMs, current.expiresAtMs) >= (entry.issuedAtMs, entry.expiresAtMs)
            {
                continue
            }
            latestByBridge[entry.bridgeMeshPublicKeyHex] = beaconId
        }
        restoredGrantBeaconIds = Set(loaded.values.compactMap { entry in
            guard entry.expiresAtMs > nowMs,
                  let beacon = entry.replyBeacon, beacon.expiresAt > nowMs
            else { return nil }
            return entry.beaconId
        })
    }

    public func prepareAnonymousRegistration(
        bridgeMeshPublicKeyHex: String,
        islandIdentity: PopopxMeshIdentity,
        ttlSec: Int? = nil,
        now: Date? = nil
    ) -> Result<PopopxMeshBlindRelayRegistration, PopopxMeshReverseError> {
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(bridgeMeshPublicKeyHex),
              admissionProvider(bridgeKey)
        else { return .failure(.unauthorizedSender) }
        let ttl = ttlSec ?? ttlSeconds
        guard (PopopxMeshReverseLimits.minTTLSeconds...PopopxMeshReverseLimits.maxTTLSeconds).contains(ttl) else {
            return .failure(.invalidTTL)
        }
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        let beaconId = beaconIDProvider().trimmingCharacters(in: .whitespacesAndNewlines)
        guard PopopxMeshReverseCodec.isValidBeaconId(beaconId) else { return .failure(.invalidBeaconId) }
        let nonce = nonceProvider()
        guard nonce.count == 16 else { return .failure(.invalidNonce) }
        let expiresAtMs = nowMs + Int64(ttl) * 1_000
        guard let registration = PopopxMeshReverseBeaconRegistration(
            beaconId: beaconId,
            islandPublicKey: islandIdentity.publicKey,
            ttlSec: ttl,
            issuedAt: nowMs,
            nonce: nonce
        ),
        let payload = registration.encodedPayload(),
        let registrationText = registration.encodedText()
        else { return .failure(.invalidRegistration) }
        prune(nowMs: nowMs)
        if entries.count >= maxEntries {
            if let oldest = entries.values.min(by: { $0.expiresAtMs < $1.expiresAtMs }) {
                entries.removeValue(forKey: oldest.beaconId)
                if latestByBridge[oldest.bridgeMeshPublicKeyHex] == oldest.beaconId {
                    latestByBridge.removeValue(forKey: oldest.bridgeMeshPublicKeyHex)
                    if let replacement = entries.values
                        .filter({ $0.bridgeMeshPublicKeyHex == oldest.bridgeMeshPublicKeyHex })
                        .max(by: { ($0.issuedAtMs, $0.expiresAtMs) < ($1.issuedAtMs, $1.expiresAtMs) })
                    {
                        latestByBridge[oldest.bridgeMeshPublicKeyHex] = replacement.beaconId
                    }
                }
            }
        }
        let entry = Entry(
            beaconId: beaconId,
            bridgeMeshPublicKeyHex: bridgeKey,
            islandPublicKey: islandIdentity.publicKey,
            nonce: registration.nonce,
            issuedAtMs: nowMs,
            expiresAtMs: expiresAtMs,
            replyBeacon: nil
        )
        entries[beaconId] = entry
        latestByBridge[bridgeKey] = beaconId
        persist()
        return .success(
            PopopxMeshBlindRelayRegistration(
                registration: registration,
                registrationPayload: payload,
                registrationText: registrationText,
                beaconId: beaconId,
                bridgeMeshPublicKeyHex: bridgeKey,
                issuedAtMs: nowMs,
                expiresAtMs: expiresAtMs
            )
        )
    }

    /// Rebuilds the registration for an existing beacon: the same beaconId (the bridge's table
    /// keys its record by it, so a renewal replaces the old expiry instead of minting a second
    /// identity), fresh nonce and issuedAt so the bridge's replay key differs and the frame is not
    /// refused as a replay. The old reply beacon stays until the bridge answers with a new grant.
    public func prepareRenewal(
        beaconId: String,
        islandIdentity: PopopxMeshIdentity,
        ttlSec: Int? = nil,
        now: Date? = nil
    ) -> Result<PopopxMeshBlindRelayRegistration, PopopxMeshReverseError> {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        guard var entry = entries[beaconId], entry.expiresAtMs > nowMs else {
            return .failure(.unknownBeacon)
        }
        guard entry.islandPublicKey == islandIdentity.publicKey else { return .failure(.unknownBeacon) }
        guard admissionProvider(entry.bridgeMeshPublicKeyHex) else { return .failure(.unauthorizedSender) }
        let ttl = ttlSec ?? ttlSeconds
        guard (PopopxMeshReverseLimits.minTTLSeconds...PopopxMeshReverseLimits.maxTTLSeconds).contains(ttl) else {
            return .failure(.invalidTTL)
        }
        let nonce = nonceProvider()
        guard nonce.count == 16 else { return .failure(.invalidNonce) }
        let expiresAtMs = nowMs + Int64(ttl) * 1_000
        guard let registration = PopopxMeshReverseBeaconRegistration(
            beaconId: beaconId,
            islandPublicKey: islandIdentity.publicKey,
            ttlSec: ttl,
            issuedAt: nowMs,
            nonce: nonce
        ),
        let payload = registration.encodedPayload(),
        let registrationText = registration.encodedText()
        else { return .failure(.invalidRegistration) }
        entry.nonce = registration.nonce
        entry.issuedAtMs = nowMs
        entry.expiresAtMs = expiresAtMs
        entries[beaconId] = entry
        persist()
        return .success(
            PopopxMeshBlindRelayRegistration(
                registration: registration,
                registrationPayload: payload,
                registrationText: registrationText,
                beaconId: beaconId,
                bridgeMeshPublicKeyHex: entry.bridgeMeshPublicKeyHex,
                issuedAtMs: nowMs,
                expiresAtMs: expiresAtMs
            )
        )
    }

    public func acceptGrant(
        _ text: String,
        fromBridgeMeshPublicKeyHex rawBridge: String,
        now: Date? = nil
    ) -> Result<PopopxMeshReplyBeacon, PopopxMeshReverseError> {
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(rawBridge),
              admissionProvider(bridgeKey)
        else { return .failure(.unauthorizedSender) }
        let grant: PopopxMeshReverseBeaconGrant
        switch PopopxMeshReverseBeaconGrant.parse(text) {
        case let .success(value): grant = value
        case let .failure(error): return .failure(error)
        }
        let nowDate = now ?? nowProvider()
        let nowMs = PopopxMeshReverseClock.millis(nowDate)
        guard abs(grant.issuedAt - nowMs) <= PopopxMeshReverseLimits.clockSkewMs else {
            return .failure(.staleRegistration)
        }
        guard let islandPublicKey = grant.islandPublicKey,
              grant.replyBeacon.deliveryHeader != nil
        else { return .failure(.invalidReplyBeacon) }
        guard grant.replyBeacon.expiresAt > nowMs else { return .failure(.expiredBeacon) }
        guard var entry = entries[grant.beaconId] else { return .failure(.unknownBeacon) }
        guard entry.bridgeMeshPublicKeyHex == bridgeKey,
              entry.islandPublicKey == islandPublicKey
        else { return .failure(.unknownBeacon) }
        guard entry.expiresAtMs > nowMs else {
            entries.removeValue(forKey: grant.beaconId)
            if latestByBridge[entry.bridgeMeshPublicKeyHex] == grant.beaconId {
                latestByBridge.removeValue(forKey: entry.bridgeMeshPublicKeyHex)
            }
            persist()
            return .failure(.expiredBeacon)
        }
        let maxExpiry = nowMs + Int64(PopopxMeshReverseLimits.maxTTLSeconds) * 1_000
        entry.expiresAtMs = min(max(entry.expiresAtMs, grant.replyBeacon.expiresAt), maxExpiry)
        entry.replyBeacon = grant.replyBeacon
        entries[grant.beaconId] = entry
        // A grant taken in this process means the bridge answered us over a working tunnel: the
        // cold-start rebuild this beacon was waiting for has happened.
        restoredGrantBeaconIds.remove(grant.beaconId)
        prune(nowMs: nowMs)
        persist()
        return .success(grant.replyBeacon)
    }

    /// Apply the bridge's typed refusal: only the bridge that owns the beacon may discard it, and
    /// only the beacon named in the frame goes. `latestByBridge` is recomputed so the next uplink
    /// decision stops pointing at the dead entry.
    public func acceptNack(
        _ text: String,
        fromBridgeMeshPublicKeyHex rawBridge: String,
        now: Date? = nil
    ) -> Result<PopopxMeshReverseBeaconNack, PopopxMeshReverseError> {
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(rawBridge),
              admissionProvider(bridgeKey)
        else { return .failure(.unauthorizedSender) }
        let nack: PopopxMeshReverseBeaconNack
        switch PopopxMeshReverseBeaconNack.parse(text) {
        case let .success(value): nack = value
        case let .failure(error): return .failure(error)
        }
        prune(nowMs: PopopxMeshReverseClock.millis(now ?? nowProvider()))
        guard let entry = entries[nack.beaconId],
              entry.bridgeMeshPublicKeyHex == bridgeKey
        else { return .failure(.unknownBeacon) }
        discardBeacon(beaconId: nack.beaconId)
        return .success(nack)
    }

    public func shouldRegisterOrRefresh(
        bridgeMeshPublicKeyHex raw: String,
        now: Date? = nil
    ) -> Bool {
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(raw),
              admissionProvider(bridgeKey)
        else { return false }
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        guard let beaconId = latestByBridge[bridgeKey],
              let entry = entries[beaconId],
              entry.expiresAtMs > nowMs
        else { return true }
        guard let grant = entry.replyBeacon, grant.expiresAt > nowMs else {
            // No live grant: the bridge refused silently, lost its grant table on a relaunch, or
            // never answered. Retry on a short cadence instead of waiting out the whole TTL.
            return nowMs - entry.issuedAtMs >= Int64(PopopxMeshReverseLimits.grantRetrySeconds * 1_000)
        }
        let liveUntilMs = min(entry.expiresAtMs, grant.expiresAt)
        return liveUntilMs - nowMs <= Int64(PopopxMeshReverseLimits.refreshLeadSeconds * 1_000)
    }

    /// A grant loaded from the persisted ledger at init whose bridge tunnel this process has not
    /// rebuilt yet, if the newest beacon for that bridge is such an entry. The host reads this on
    /// `.peerAppeared`: no session → force a fresh msg1; session up → send `prepareRenewal` under
    /// the same beaconId and then `clearRestoredGrant`.
    public func restoredGrantBeaconId(
        forBridgeMeshPublicKeyHex raw: String,
        now: Date? = nil
    ) -> String? {
        guard PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(raw) != nil else { return nil }
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(raw),
              let beaconId = latestByBridge[bridgeKey],
              let entry = entries[beaconId],
              entry.expiresAtMs > nowMs,
              let beacon = entry.replyBeacon, beacon.expiresAt > nowMs,
              restoredGrantBeaconIds.contains(beaconId)
        else { return nil }
        return beaconId
    }

    /// The restored-grant rebuild for this beacon is done (renewal sent, or the beacon is gone):
    /// later peer appearances must not reset a tunnel that already exists.
    public func clearRestoredGrant(beaconId: String) {
        restoredGrantBeaconIds.remove(beaconId)
    }

    /// The newest granted return header for outbound bridged sends: exact bridge match first, then
    /// any live granted header, mirroring `PopopxMeshReverseIslandRegistry.replyBeaconForOutbound`.
    public func replyBeacon(
        forBridgeMeshPublicKeyHex rawBridge: String? = nil,
        now: Date? = nil
    ) -> PopopxMeshReplyBeacon? {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        if let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(rawBridge),
           admissionProvider(bridgeKey),
           let beaconId = latestByBridge[bridgeKey],
           let entry = entries[beaconId],
           entry.expiresAtMs > nowMs,
           let beacon = entry.replyBeacon,
           beacon.expiresAt > nowMs
        {
            return beacon
        }
        return entries.values
            .compactMap { entry -> PopopxMeshReplyBeacon? in
                guard entry.expiresAtMs > nowMs,
                      admissionProvider(entry.bridgeMeshPublicKeyHex),
                      let beacon = entry.replyBeacon,
                      beacon.expiresAt > nowMs
                else { return nil }
                return beacon
            }
            .max(by: { ($0.expiresAt, $0.beaconId) < ($1.expiresAt, $1.beaconId) })
    }

    public func latestReplyBeacon(now: Date? = nil) -> PopopxMeshReplyBeacon? {
        replyBeacon(forBridgeMeshPublicKeyHex: nil, now: now)
    }

    public func validateDownlink(
        beaconId: String,
        islandPublicKey: Data,
        bridgeMeshPublicKeyHex rawBridge: String,
        now: Date? = nil
    ) -> Result<PopopxMeshBlindRelayDownlinkEntry, PopopxMeshReverseError> {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        guard let entry = entries[beaconId] else {
            prune(nowMs: nowMs)
            return .failure(.unknownBeacon)
        }
        guard entry.expiresAtMs > nowMs else {
            entries.removeValue(forKey: beaconId)
            if latestByBridge[entry.bridgeMeshPublicKeyHex] == beaconId {
                latestByBridge.removeValue(forKey: entry.bridgeMeshPublicKeyHex)
            }
            prune(nowMs: nowMs)
            persist()
            return .failure(.expiredBeacon)
        }
        prune(nowMs: nowMs)
        guard entry.islandPublicKey == islandPublicKey else { return .failure(.unknownBeacon) }
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(rawBridge),
              bridgeKey == entry.bridgeMeshPublicKeyHex
        else { return .failure(.unauthorizedSender) }
        guard admissionProvider(bridgeKey) else { return .failure(.unauthorizedSender) }
        return .success(
            PopopxMeshBlindRelayDownlinkEntry(
                beaconId: entry.beaconId,
                bridgeMeshPublicKeyHex: entry.bridgeMeshPublicKeyHex,
                islandPublicKey: entry.islandPublicKey,
                expiresAtMs: entry.expiresAtMs,
                replyBeacon: entry.replyBeacon
            )
        )
    }

    public func discardBeacon(beaconId: String) {
        restoredGrantBeaconIds.remove(beaconId)
        guard let removed = entries.removeValue(forKey: beaconId) else { return }
        defer { persist() }
        guard latestByBridge[removed.bridgeMeshPublicKeyHex] == beaconId else { return }
        latestByBridge.removeValue(forKey: removed.bridgeMeshPublicKeyHex)
        if let replacement = entries.values
            .filter({ $0.bridgeMeshPublicKeyHex == removed.bridgeMeshPublicKeyHex })
            .max(by: { ($0.issuedAtMs, $0.expiresAtMs) < ($1.issuedAtMs, $1.expiresAtMs) })
        {
            latestByBridge[removed.bridgeMeshPublicKeyHex] = replacement.beaconId
        }
    }

    public func count(now: Date? = nil) -> Int {
        prune(nowMs: PopopxMeshReverseClock.millis(now ?? nowProvider()))
        return entries.count
    }

    /// Entries whose anonymous registration was answered with a live grant — the ones the outbound
    /// `replyBeacon` walk can hand back right now.
    public func grantedCount(now: Date? = nil) -> Int {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        return entries.values.filter { entry in
            entry.expiresAtMs > nowMs && (entry.replyBeacon.map { $0.expiresAt > nowMs } ?? false)
        }.count
    }

    public func reset() {
        entries.removeAll()
        latestByBridge.removeAll()
        restoredGrantBeaconIds.removeAll()
        persist()
    }

    private func prune(nowMs: Int64) {
        let expired = entries.values.filter { $0.expiresAtMs <= nowMs }.map(\.beaconId)
        for beaconId in expired {
            restoredGrantBeaconIds.remove(beaconId)
            if let entry = entries.removeValue(forKey: beaconId),
               latestByBridge[entry.bridgeMeshPublicKeyHex] == beaconId {
                latestByBridge.removeValue(forKey: entry.bridgeMeshPublicKeyHex)
            }
        }
    }

    private func persist() {
        guard let fileURL else { return }
        let items = entries.values
            .sorted { ($0.issuedAtMs, $0.beaconId) < ($1.issuedAtMs, $1.beaconId) }
            .map { entry in
                PersistedEntry(
                    beaconId: entry.beaconId,
                    bridgeMeshPublicKeyHex: entry.bridgeMeshPublicKeyHex,
                    islandPublicKeyBase64: entry.islandPublicKey.base64EncodedString(),
                    nonce: entry.nonce,
                    issuedAtMs: entry.issuedAtMs,
                    expiresAtMs: entry.expiresAtMs,
                    replyBeacon: entry.replyBeacon
                )
            }
        let stored = Stored(schemaVersion: Self.schemaVersion, entries: items)
        do {
            try PopopxMeshFileStore.write(stored, to: fileURL)
        } catch {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            guard let data = try? encoder.encode(stored) else { return }
            try? FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try? data.write(to: fileURL, options: [.atomic])
        }
    }
}

/// Island-side receiver for carriers that arrive over an anonymous blind relay. Mirrors
/// `PopopxMeshReverseIslandReceiver`, validating against the blind island ledger instead of the
/// friend-bridge registry.
public actor PopopxMeshBlindRelayIslandReceiver {
    public typealias Deliver = @Sendable (PopopxMeshReverseReceivedMessage) async -> Bool

    private let island: PopopxMeshBlindRelayIsland
    private let deduplicator: PopopxSharedMessageDeduplicator
    private let identityProvider: @Sendable () async -> PopopxMeshIdentity?
    private let deliver: Deliver
    private let nowProvider: @Sendable () -> Date
    private let localIDProvider: @Sendable () -> Int64

    public init(
        island: PopopxMeshBlindRelayIsland,
        deduplicator: PopopxSharedMessageDeduplicator,
        identityProvider: @escaping @Sendable () async -> PopopxMeshIdentity?,
        deliver: @escaping Deliver,
        now: @escaping @Sendable () -> Date = { Date() },
        localIDProvider: @escaping @Sendable () -> Int64 = {
            let nanos = Int64(Date().timeIntervalSince1970 * 1_000) * -1_000
            return nanos - Int64.random(in: 0..<1_000)
        }
    ) {
        self.island = island
        self.deduplicator = deduplicator
        self.identityProvider = identityProvider
        self.deliver = deliver
        self.nowProvider = now
        self.localIDProvider = localIDProvider
    }

    public func receive(
        carrierText: String,
        senderMeshPublicKeyHex: String,
        now: Date? = nil
    ) async -> Result<PopopxMeshReverseReceiveOutcome, PopopxMeshReverseError> {
        let carrier: PopopxMeshReverseCarrier
        switch PopopxMeshReverseCarrier.parse(carrierText) {
        case let .success(value): carrier = value
        case let .failure(error): return .failure(error)
        }
        let nowDate = now ?? nowProvider()
        guard let identity = await identityProvider() else {
            return .failure(.cryptoFailed)
        }
        switch await island.validateDownlink(
            beaconId: carrier.beaconId,
            islandPublicKey: identity.publicKey,
            bridgeMeshPublicKeyHex: senderMeshPublicKeyHex,
            now: nowDate
        ) {
        case .success: break
        case let .failure(error): return .failure(error)
        }
        guard let opened = PopopxMeshReverseCrypto.open(
            ciphertext: carrier.ciphertext,
            messageId: carrier.messageId,
            beaconId: carrier.beaconId,
            island: identity
        ) else { return .failure(.cryptoFailed) }
        guard await deduplicator.claim(id: carrier.messageId, now: nowDate) else {
            return .success(.duplicate(messageId: carrier.messageId, beaconId: carrier.beaconId))
        }
        let message = PopopxMeshReverseReceivedMessage(
            localItemId: localIDProvider(),
            messageId: carrier.messageId,
            packetId: carrier.packetId,
            beaconId: carrier.beaconId,
            text: opened.text,
            senderPublicKey: opened.senderPublicKey,
            receivedAtMs: PopopxMeshReverseClock.millis(nowDate)
        )
        let delivered = await deliver(message)
        guard delivered else {
            await deduplicator.release(id: carrier.messageId)
            return .failure(.deliveryFailed)
        }
        return .success(.delivered(message))
    }
}

public struct PopopxMeshBlindRelayGrantRecord: Hashable, Sendable {
    public let beaconId: String
    public let islandMeshPublicKeyHex: String
    public let replyBeacon: PopopxMeshReplyBeacon
    public let issuedAtMs: Int64
    public let expiresAtMs: Int64

    public init(
        beaconId: String,
        islandMeshPublicKeyHex: String,
        replyBeacon: PopopxMeshReplyBeacon,
        issuedAtMs: Int64,
        expiresAtMs: Int64
    ) {
        self.beaconId = beaconId
        self.islandMeshPublicKeyHex = islandMeshPublicKeyHex
        self.replyBeacon = replyBeacon
        self.issuedAtMs = issuedAtMs
        self.expiresAtMs = expiresAtMs
    }
}

/// Bridge-side half of the blind relay: accepts an unfamiliar island's registration into the bounded
/// beacon table and answers with a grant carrying this bridge's one-time return delivery header.
/// The temporary grant ledger lives only in memory and never touches contacts or chats.
public actor PopopxMeshBlindRelayBridge {
    private let table: PopopxMeshReverseBeaconTable
    private let nowProvider: @Sendable () -> Date
    private let maxEntries: Int
    private var grants: [String: PopopxMeshBlindRelayGrantRecord] = [:]

    public init(
        table: PopopxMeshReverseBeaconTable,
        now: @escaping @Sendable () -> Date = { Date() },
        maxEntries: Int = PopopxMeshReverseLimits.maxBeacons
    ) {
        self.table = table
        self.nowProvider = now
        self.maxEntries = max(1, maxEntries)
    }

    public func registerIsland(
        frameText: String,
        sourceMeshPublicKeyHex: String?,
        returnHeader: PopopxMeshSMPDeliveryHeader,
        now: Date? = nil
    ) async -> Result<PopopxMeshReverseBeaconGrant, PopopxMeshReverseError> {
        guard let source = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(sourceMeshPublicKeyHex)
        else { return .failure(.unauthorizedSender) }
        guard returnHeader.isValid, let queueId = Self.resolveQueueId(for: returnHeader) else {
            return .failure(.invalidReplyBeacon)
        }
        let registered: PopopxMeshRegisteredReverseBeacon
        switch await table.handleRegistration(
            frameText: frameText,
            sourceMeshPublicKeyHex: source,
            now: now
        ) {
        case let .success(value): registered = value
        case let .failure(error): return .failure(error)
        }
        guard let replyBeacon = PopopxMeshReplyBeacon(
            beaconId: registered.beaconId,
            relayAddress: returnHeader.relayAddress,
            queueId: queueId,
            islandPublicKey: registered.islandPublicKey,
            expiresAt: registered.expiresAtMs
        ) else { return .failure(.invalidReplyBeacon) }
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        guard let grant = PopopxMeshReverseBeaconGrant(
            beaconId: registered.beaconId,
            islandPublicKey: registered.islandPublicKey,
            replyBeacon: replyBeacon,
            issuedAt: nowMs
        ) else { return .failure(.invalidRegistration) }
        remember(
            PopopxMeshBlindRelayGrantRecord(
                beaconId: registered.beaconId,
                islandMeshPublicKeyHex: registered.islandMeshPublicKeyHex,
                replyBeacon: replyBeacon,
                issuedAtMs: nowMs,
                expiresAtMs: registered.expiresAtMs
            ),
            nowMs: nowMs
        )
        return .success(grant)
    }

    public func issuedGrant(beaconId: String, now: Date? = nil) -> PopopxMeshBlindRelayGrantRecord? {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        guard let record = grants[beaconId], record.expiresAtMs > nowMs else { return nil }
        return record
    }

    public func count(now: Date? = nil) -> Int {
        prune(nowMs: PopopxMeshReverseClock.millis(now ?? nowProvider()))
        return grants.count
    }

    public func purge(now: Date? = nil) -> Int {
        let before = grants.count
        prune(nowMs: PopopxMeshReverseClock.millis(now ?? nowProvider()))
        return before - grants.count
    }

    public func reset() {
        grants.removeAll()
    }

    private func remember(_ record: PopopxMeshBlindRelayGrantRecord, nowMs: Int64) {
        prune(nowMs: nowMs)
        if grants[record.beaconId] == nil, grants.count >= maxEntries,
           let oldest = grants.values.min(by: { $0.expiresAtMs < $1.expiresAtMs })
        {
            grants.removeValue(forKey: oldest.beaconId)
        }
        grants[record.beaconId] = record
    }

    private func prune(nowMs: Int64) {
        let expired = grants.values.filter { $0.expiresAtMs <= nowMs }.map(\.beaconId)
        for beaconId in expired {
            grants.removeValue(forKey: beaconId)
        }
    }

    private static func resolveQueueId(for header: PopopxMeshSMPDeliveryHeader) -> String? {
        let derived = header.queueID
            ?? PopopxMeshBridgeHeaderBuilder.queueID(fromRelayAddress: header.relayAddress)
            ?? (PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: header.recipientKey) != nil
                ? header.recipientKey
                : nil)
        guard let queueId = derived?.trimmingCharacters(in: .whitespacesAndNewlines),
              !queueId.isEmpty,
              queueId.utf8.count <= PopopxMeshReverseLimits.maxFieldBytes
        else { return nil }
        return queueId
    }
}

/// Injectable queue writer for carriers whose recipient is a stranger: the app supplies the SMP
/// transport, tests supply an in-memory fabric. The bridge never reads or rewrites the text.
public protocol PopopxAnonymousSMPDelivering: Sendable {
    func deliverAnonymousText(
        _ text: String,
        to header: PopopxMeshSMPDeliveryHeader
    ) async -> Result<String, PopopxMeshBridgeError>
}

/// Closure adapter for `PopopxAnonymousSMPDelivering`, mirroring the app's
/// `PopopxMeshAppBridgeDeliverer.register` shape.
public struct PopopxAnonymousSMPHandler: PopopxAnonymousSMPDelivering {
    public typealias Deliver = @Sendable (
        String,
        PopopxMeshSMPDeliveryHeader
    ) async -> Result<String, PopopxMeshBridgeError>

    private let deliver: Deliver

    public init(_ deliver: @escaping Deliver) {
        self.deliver = deliver
    }

    public func deliverAnonymousText(
        _ text: String,
        to header: PopopxMeshSMPDeliveryHeader
    ) async -> Result<String, PopopxMeshBridgeError> {
        await deliver(text, header)
    }
}

/// Host seam mirroring `PopopxMeshAppBridgeDeliverer`: the production handler is registered at
/// launch; when absent (tests, or before bootstrap) anonymous delivery fails closed.
public final class PopopxAnonymousSMPTransport: @unchecked Sendable {
    public static let shared = PopopxAnonymousSMPTransport()

    private let lock = NSLock()
    private var handler: (any PopopxAnonymousSMPDelivering)?

    public init() {}

    public func register(_ handler: (any PopopxAnonymousSMPDelivering)?) {
        lock.lock()
        self.handler = handler
        lock.unlock()
    }

    public func currentHandler() -> (any PopopxAnonymousSMPDelivering)? {
        lock.lock()
        defer { lock.unlock() }
        return handler
    }

    public func deliver(
        _ text: String,
        to header: PopopxMeshSMPDeliveryHeader
    ) async -> Result<String, PopopxMeshBridgeError> {
        guard header.isValid else { return .failure(.invalidDeliveryHeader) }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= PopopxMeshReverseLimits.maxCarrierTextBytes else {
            return .failure(.invalidEnvelope)
        }
        guard let handler = currentHandler() else { return .failure(.deliveryUnavailable) }
        return await handler.deliverAnonymousText(text, to: header)
    }
}
