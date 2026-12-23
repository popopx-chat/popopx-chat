//
//  PopopxMeshReverseBridge.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Reverse Mesh Bridge: an offline island registers a short-lived in-memory beacon with a
//  user-authorized trusted online bridge node, attaches that beacon to outbound bridge payloads,
//  and receives E2E-encrypted replies back over BLE Mesh. The bridge node only reads the outer
//  routing fields and never holds either private key.
//

import CryptoKit
import Foundation

public enum PopopxMeshReverseLimits {
    public static let version = 1
    public static let maxCiphertextBytes = 4_096
    public static let maxPlaintextBytes = 4_035
    public static let maxCarrierTextBytes = 8_192
    public static let maxAckTextBytes = 1_024
    // Byte-identical to Android's MAX_REGISTRATION_TEXT_BYTES. This build's own registration is ~212
    // bytes, so the cap only ever binds on a peer's frame; a smaller one here would discard a beacon
    // Android considers valid and the two platforms would disagree about the same wire.
    public static let maxRegistrationTextBytes = 8_192
    public static let maxGrantTextBytes = 4_096
    // Byte-identical to Android's NACK cap: the refusal is a tiny fixed-shape JSON object, so anything
    // past this is a malformed or hostile frame rather than a bridge's answer.
    public static let maxNackTextBytes = 1_024
    public static let minBeaconIdBytes = 8
    public static let maxBeaconIdBytes = 64
    public static let defaultTTLSeconds = 1_800
    public static let minTTLSeconds = 1
    public static let maxTTLSeconds = 7_200
    public static let clockSkewMs: Int64 = 300_000
    public static let maxBeacons = 128
    public static let maxReplayEntries = 512
    public static let maxRegistrationsPerWindow = 10
    public static let maxCarriersPerWindow = 20
    public static let rateWindow: TimeInterval = 60
    public static let maxMessageIdBytes = 128
    public static let maxFieldBytes = 512
    public static let maxCachedReplyBeacons = 256
    public static let maxTrackedDeliveries = 512
    public static let refreshLeadSeconds: TimeInterval = 300
    /// How long an island waits before re-sending a registration whose beacon the bridge never
    /// granted. Without this, a silently refused (or restart-amnesiac) bridge would hold the island
    /// out of registration for the whole TTL because the fresh entry still looks live in the ledger.
    public static let grantRetrySeconds: TimeInterval = 60
    public static let reverseHopTTL = 5
    public static let cryptoHeaderBytes = 33
    public static let cryptoOverheadBytes = 61
    public static let cryptoVersion: UInt8 = 1
}

public enum PopopxMeshReverseError: Error, Hashable, Sendable {
    case unauthorizedSender
    case invalidRegistration
    case invalidVersion
    case invalidBeaconId
    case invalidPublicKey
    case invalidNonce
    case invalidTTL
    case staleRegistration
    case replayedNonce
    case rateLimited
    case unknownBeacon
    case expiredBeacon
    case beaconOwnedByOtherPeer
    case invalidCarrier
    case invalidCarrierCiphertext
    case replayedCarrier
    case invalidAck
    case invalidReplyBeacon
    case invalidPayload
    case oversized
    case cryptoFailed
    case cleanupFailed
    case deliveryFailed

    public var code: String {
        switch self {
        case .unauthorizedSender: return "reverse_unauthorized_sender"
        case .invalidRegistration: return "reverse_invalid_registration"
        case .invalidVersion: return "reverse_invalid_version"
        case .invalidBeaconId: return "reverse_invalid_beacon_id"
        case .invalidPublicKey: return "reverse_invalid_public_key"
        case .invalidNonce: return "reverse_invalid_nonce"
        case .invalidTTL: return "reverse_invalid_ttl"
        case .staleRegistration: return "reverse_stale_registration"
        case .replayedNonce: return "reverse_replayed_nonce"
        case .rateLimited: return "reverse_rate_limited"
        case .unknownBeacon: return "reverse_unknown_beacon"
        case .expiredBeacon: return "reverse_expired_beacon"
        case .beaconOwnedByOtherPeer: return "reverse_beacon_owned_by_other_peer"
        case .invalidCarrier: return "reverse_invalid_carrier"
        case .invalidCarrierCiphertext: return "reverse_invalid_ciphertext"
        case .replayedCarrier: return "reverse_replayed_carrier"
        case .invalidAck: return "reverse_invalid_ack"
        case .invalidReplyBeacon: return "reverse_invalid_reply_beacon"
        case .invalidPayload: return "reverse_invalid_payload"
        case .oversized: return "reverse_oversized"
        case .cryptoFailed: return "reverse_crypto_failed"
        case .cleanupFailed: return "reverse_cleanup_failed"
        case .deliveryFailed: return "reverse_delivery_failed"
        }
    }
}

public enum PopopxMeshReverseClock {
    public static func millis(_ date: Date) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1_000).rounded())
    }

    public static func date(millis: Int64) -> Date {
        Date(timeIntervalSince1970: Double(millis) / 1_000)
    }
}

public enum PopopxMeshReverseCodec {
    public static func base64URL(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    public static func decodeBase64URL(_ text: String) -> Data? {
        guard !text.isEmpty, text.utf8.count % 4 != 1 else { return nil }
        let bytes = Array(text.utf8)
        guard bytes.allSatisfy({ byte in
            switch byte {
            case 0x30...0x39, 0x41...0x5A, 0x61...0x7A, 0x2D, 0x5F: return true
            default: return false
            }
        }) else { return nil }
        var base64 = text
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let remainder = base64.utf8.count % 4
        if remainder > 0 {
            base64 += String(repeating: "=", count: 4 - remainder)
        }
        guard let data = Data(base64Encoded: base64), base64URL(data) == text else { return nil }
        return data
    }

    public static func encodeSorted<T: Encodable>(_ value: T) -> Data? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return try? encoder.encode(value)
    }

    public static func isValidBeaconId(_ candidate: String) -> Bool {
        let bytes = Array(candidate.utf8)
        guard bytes.count >= PopopxMeshReverseLimits.minBeaconIdBytes,
              bytes.count <= PopopxMeshReverseLimits.maxBeaconIdBytes
        else { return false }
        return bytes.allSatisfy { byte in
            switch byte {
            case 0x30...0x39, 0x41...0x5A, 0x61...0x7A, 0x5F, 0x2D: return true
            default: return false
            }
        }
    }

    /// A NACK reason token as Android emits it: `^[a-z0-9_]{1,64}$`. Anything outside this shape is
    /// malformed rather than a bridge's refusal code.
    public static func isValidNackReason(_ candidate: String) -> Bool {
        let bytes = Array(candidate.utf8)
        guard (1...64).contains(bytes.count) else { return false }
        return bytes.allSatisfy { byte in
            switch byte {
            case 0x30...0x39, 0x61...0x7A, 0x5F: return true
            default: return false
            }
        }
    }

    public static func validMessageId(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= PopopxMeshReverseLimits.maxMessageIdBytes else {
            return nil
        }
        return trimmed
    }

    public static func canonicalMeshPublicKeyHex(_ raw: String?) -> String? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard trimmed.utf8.count == PopopxMeshIdentity.keyByteCount * 2,
              trimmed.utf8.allSatisfy({ byte in
                  switch byte {
                  case 0x30...0x39, 0x61...0x66: return true
                  default: return false
                  }
              })
        else { return nil }
        return trimmed
    }

    public static func isValidRelayAddress(_ raw: String) -> Bool {
        let relay = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return relay.hasPrefix("smp://")
            && relay.utf8.count > "smp://".utf8.count
            && relay.utf8.count <= PopopxMeshReverseLimits.maxFieldBytes
    }
}

public struct PopopxMeshReplyBeacon: Codable, Hashable, Sendable {
    public static let schemaVersion = 1
    public static let wirePrefix = "reply_beacon"

    public let v: Int
    public let beaconId: String
    public let relayAddress: String
    public let queueId: String
    public let islandPub: String
    public let expiresAt: Int64

    enum CodingKeys: String, CodingKey {
        case v
        case beaconId = "beacon_id"
        case relayAddress = "relay_address"
        case queueId = "queue_id"
        case islandPub = "island_pub"
        case expiresAt = "expires_at"
    }

    public init?(
        beaconId: String,
        relayAddress: String,
        queueId: String,
        islandPublicKey: Data,
        expiresAt: Int64
    ) {
        guard PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              Self.isValidRelay(relayAddress),
              Self.isValidQueueId(queueId),
              islandPublicKey.count == PopopxMeshIdentity.keyByteCount,
              (try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandPublicKey)) != nil
        else { return nil }
        self.v = Self.schemaVersion
        self.beaconId = beaconId
        self.relayAddress = relayAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        self.queueId = queueId.trimmingCharacters(in: .whitespacesAndNewlines)
        self.islandPub = PopopxMeshReverseCodec.base64URL(islandPublicKey)
        self.expiresAt = expiresAt
    }

    private init?(
        version: Int,
        beaconId: String,
        relayAddress: String,
        queueId: String,
        islandPub: String,
        expiresAt: Int64
    ) {
        guard version == Self.schemaVersion,
              let islandRaw = PopopxMeshReverseCodec.decodeBase64URL(islandPub),
              let validated = PopopxMeshReplyBeacon(
                  beaconId: beaconId,
                  relayAddress: relayAddress,
                  queueId: queueId,
                  islandPublicKey: islandRaw,
                  expiresAt: expiresAt
              )
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let beaconId = try container.decode(String.self, forKey: .beaconId)
        let relayAddress = try container.decode(String.self, forKey: .relayAddress)
        let queueId = try container.decode(String.self, forKey: .queueId)
        let islandPub = try container.decode(String.self, forKey: .islandPub)
        let expiresAt = try container.decode(Int64.self, forKey: .expiresAt)
        guard let validated = PopopxMeshReplyBeacon(
            version: version,
            beaconId: beaconId,
            relayAddress: relayAddress,
            queueId: queueId,
            islandPub: islandPub,
            expiresAt: expiresAt
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "invalid reply_beacon")
            )
        }
        self = validated
    }

    private static func isValidRelay(_ raw: String) -> Bool {
        PopopxMeshReverseCodec.isValidRelayAddress(raw)
    }

    private static func isValidQueueId(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return !trimmed.isEmpty && trimmed.utf8.count <= PopopxMeshReverseLimits.maxFieldBytes
    }

    public var islandPublicKey: Data? {
        guard let raw = PopopxMeshReverseCodec.decodeBase64URL(islandPub), raw.count == PopopxMeshIdentity.keyByteCount
        else { return nil }
        return raw
    }

    public var isStructurallyValid: Bool {
        v == Self.schemaVersion
            && PopopxMeshReverseCodec.isValidBeaconId(beaconId)
            && Self.isValidRelay(relayAddress)
            && Self.isValidQueueId(queueId)
            && islandPublicKey != nil
    }

    public func isValid(now: Date) -> Bool {
        isStructurallyValid && expiresAt > PopopxMeshReverseClock.millis(now)
    }

    public var deliveryHeader: PopopxMeshSMPDeliveryHeader? {
        guard isStructurallyValid else { return nil }
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: relayAddress,
            recipientKey: queueId,
            queueID: queueId
        )
        return header.isValid ? header : nil
    }
}

public struct PopopxMeshReverseBeaconRegistration: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXREV1_REG:"
    public static let schemaVersion = 1

    public let v: Int
    public let beaconId: String
    public let islandPub: String
    public let ttlSec: Int
    public let issuedAt: Int64
    public let nonce: String

    enum CodingKeys: String, CodingKey {
        case v
        case beaconId = "beacon_id"
        case islandPub = "island_pub"
        case ttlSec = "ttl_sec"
        case issuedAt = "issued_at"
        case nonce
    }

    public init?(
        beaconId: String,
        islandPublicKey: Data,
        ttlSec: Int = PopopxMeshReverseLimits.defaultTTLSeconds,
        issuedAt: Int64,
        nonce: Data
    ) {
        guard PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              islandPublicKey.count == PopopxMeshIdentity.keyByteCount,
              (try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandPublicKey)) != nil,
              (PopopxMeshReverseLimits.minTTLSeconds...PopopxMeshReverseLimits.maxTTLSeconds).contains(ttlSec),
              issuedAt > 0,
              nonce.count == 16
        else { return nil }
        self.v = Self.schemaVersion
        self.beaconId = beaconId
        self.islandPub = PopopxMeshReverseCodec.base64URL(islandPublicKey)
        self.ttlSec = ttlSec
        self.issuedAt = issuedAt
        self.nonce = PopopxMeshReverseCodec.base64URL(nonce)
    }

    private init?(
        version: Int,
        beaconId: String,
        islandPub: String,
        ttlSec: Int,
        issuedAt: Int64,
        nonce: String
    ) {
        guard version == Self.schemaVersion,
              let islandRaw = PopopxMeshReverseCodec.decodeBase64URL(islandPub),
              let nonceRaw = PopopxMeshReverseCodec.decodeBase64URL(nonce),
              nonceRaw.count == 16,
              let validated = PopopxMeshReverseBeaconRegistration(
                  beaconId: beaconId,
                  islandPublicKey: islandRaw,
                  ttlSec: ttlSec,
                  issuedAt: issuedAt,
                  nonce: nonceRaw
              )
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let beaconId = try container.decode(String.self, forKey: .beaconId)
        let islandPub = try container.decode(String.self, forKey: .islandPub)
        let ttlSec = try container.decodeIfPresent(Int.self, forKey: .ttlSec)
            ?? PopopxMeshReverseLimits.defaultTTLSeconds
        let issuedAt = try container.decode(Int64.self, forKey: .issuedAt)
        let nonce = try container.decode(String.self, forKey: .nonce)
        guard let validated = PopopxMeshReverseBeaconRegistration(
            version: version,
            beaconId: beaconId,
            islandPub: islandPub,
            ttlSec: ttlSec,
            issuedAt: issuedAt,
            nonce: nonce
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "invalid registration")
            )
        }
        self = validated
    }

    public var islandPublicKey: Data? {
        guard let raw = PopopxMeshReverseCodec.decodeBase64URL(islandPub), raw.count == PopopxMeshIdentity.keyByteCount
        else { return nil }
        return raw
    }

    public var nonceBytes: Data? {
        guard let raw = PopopxMeshReverseCodec.decodeBase64URL(nonce), raw.count == 16 else { return nil }
        return raw
    }

    public func encodedPayload() -> String? {
        guard let data = PopopxMeshReverseCodec.encodeSorted(self) else { return nil }
        return PopopxMeshReverseCodec.base64URL(data)
    }

    public func encodedText() -> String? {
        guard let payload = encodedPayload() else { return nil }
        let text = Self.wirePrefix + payload
        guard text.utf8.count <= PopopxMeshReverseLimits.maxRegistrationTextBytes else { return nil }
        return text
    }

    private struct RawRegistration: Decodable {
        let v: Int?
        let beaconId: String?
        let islandPub: String?
        let ttlSec: Int?
        let issuedAt: Int64?
        let nonce: String?

        enum CodingKeys: String, CodingKey {
            case v
            case beaconId = "beacon_id"
            case islandPub = "island_pub"
            case ttlSec = "ttl_sec"
            case issuedAt = "issued_at"
            case nonce
        }
    }

    public static func parse(_ text: String) -> Result<PopopxMeshReverseBeaconRegistration, PopopxMeshReverseError> {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxRegistrationTextBytes,
              text.hasPrefix(wirePrefix)
        else { return .failure(.invalidRegistration) }
        let encoded = String(text.dropFirst(wirePrefix.count))
        guard let data = PopopxMeshReverseCodec.decodeBase64URL(encoded),
              let raw = try? JSONDecoder().decode(RawRegistration.self, from: data)
        else { return .failure(.invalidRegistration) }
        guard let version = raw.v else { return .failure(.invalidRegistration) }
        guard version == schemaVersion else { return .failure(.invalidVersion) }
        guard let beaconId = raw.beaconId,
              PopopxMeshReverseCodec.isValidBeaconId(beaconId)
        else { return .failure(.invalidBeaconId) }
        guard let islandPub = raw.islandPub,
              let islandRaw = PopopxMeshReverseCodec.decodeBase64URL(islandPub),
              islandRaw.count == PopopxMeshIdentity.keyByteCount,
              (try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandRaw)) != nil
        else { return .failure(.invalidPublicKey) }
        guard let nonceText = raw.nonce,
              let nonceRaw = PopopxMeshReverseCodec.decodeBase64URL(nonceText),
              nonceRaw.count == 16
        else { return .failure(.invalidNonce) }
        let ttl = raw.ttlSec ?? PopopxMeshReverseLimits.defaultTTLSeconds
        guard (PopopxMeshReverseLimits.minTTLSeconds...PopopxMeshReverseLimits.maxTTLSeconds).contains(ttl) else {
            return .failure(.invalidTTL)
        }
        guard let issuedAt = raw.issuedAt, issuedAt > 0 else {
            return .failure(.invalidRegistration)
        }
        guard let registration = PopopxMeshReverseBeaconRegistration(
            beaconId: beaconId,
            islandPublicKey: islandRaw,
            ttlSec: ttl,
            issuedAt: issuedAt,
            nonce: nonceRaw
        ) else { return .failure(.invalidRegistration) }
        return .success(registration)
    }

    public static func decode(_ text: String) -> PopopxMeshReverseBeaconRegistration? {
        try? parse(text).get()
    }
}

public struct PopopxMeshReverseCarrier: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXREV1:"
    public static let schemaVersion = 1

    public let v: Int
    public let beaconId: String
    public let ciphertext: Data
    public let messageId: String
    public let packetId: String

    enum CodingKeys: String, CodingKey {
        case v
        case beaconId = "beacon_id"
        case ciphertext
        case messageId = "message_id"
        case packetId = "packet_id"
    }

    public init?(
        beaconId: String,
        messageId: String,
        packetId: String? = nil,
        ciphertext: Data
    ) {
        guard PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              let message = PopopxMeshReverseCodec.validMessageId(messageId),
              let packet = PopopxMeshReverseCodec.validMessageId(packetId ?? messageId),
              !ciphertext.isEmpty,
              ciphertext.count <= PopopxMeshReverseLimits.maxCiphertextBytes
        else { return nil }
        self.v = Self.schemaVersion
        self.beaconId = beaconId
        self.ciphertext = ciphertext
        self.messageId = message
        self.packetId = packet
    }

    private init?(
        version: Int,
        beaconId: String,
        ciphertext: Data,
        messageId: String,
        packetId: String
    ) {
        guard version == Self.schemaVersion,
              let validated = PopopxMeshReverseCarrier(
                  beaconId: beaconId,
                  messageId: messageId,
                  packetId: packetId,
                  ciphertext: ciphertext
              )
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let beaconId = try container.decode(String.self, forKey: .beaconId)
        let ciphertext = try container.decode(Data.self, forKey: .ciphertext)
        let messageId = try container.decode(String.self, forKey: .messageId)
        let packetId = try container.decodeIfPresent(String.self, forKey: .packetId) ?? messageId
        guard let validated = PopopxMeshReverseCarrier(
            version: version,
            beaconId: beaconId,
            ciphertext: ciphertext,
            messageId: messageId,
            packetId: packetId
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "invalid reverse carrier")
            )
        }
        self = validated
    }

    public func encodedText() -> String? {
        guard let data = PopopxMeshReverseCodec.encodeSorted(self) else { return nil }
        let text = Self.wirePrefix + PopopxMeshReverseCodec.base64URL(data)
        guard text.utf8.count <= PopopxMeshReverseLimits.maxCarrierTextBytes else { return nil }
        return text
    }

    public static func parse(_ text: String) -> Result<PopopxMeshReverseCarrier, PopopxMeshReverseError> {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxCarrierTextBytes,
              text.hasPrefix(wirePrefix)
        else { return .failure(.invalidCarrier) }
        let encoded = String(text.dropFirst(wirePrefix.count))
        guard let data = PopopxMeshReverseCodec.decodeBase64URL(encoded) else {
            return .failure(.invalidCarrier)
        }
        guard let carrier = try? JSONDecoder().decode(PopopxMeshReverseCarrier.self, from: data) else {
            return .failure(.invalidCarrier)
        }
        return .success(carrier)
    }

    public static func decode(_ text: String) -> PopopxMeshReverseCarrier? {
        try? parse(text).get()
    }
}

public struct PopopxMeshReverseAck: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXREV1_ACK:"
    public static let schemaVersion = 1

    public let v: Int
    public let messageId: String
    public let beaconId: String
    public let delivered: Bool

    enum CodingKeys: String, CodingKey {
        case v
        case messageId = "message_id"
        case beaconId = "beacon_id"
        case delivered
    }

    public init?(messageId: String, beaconId: String, delivered: Bool = true) {
        guard let message = PopopxMeshReverseCodec.validMessageId(messageId),
              PopopxMeshReverseCodec.isValidBeaconId(beaconId)
        else { return nil }
        self.v = Self.schemaVersion
        self.messageId = message
        self.beaconId = beaconId
        self.delivered = delivered
    }

    private init?(version: Int, messageId: String, beaconId: String, delivered: Bool) {
        guard version == Self.schemaVersion,
              let validated = PopopxMeshReverseAck(
                  messageId: messageId,
                  beaconId: beaconId,
                  delivered: delivered
              )
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let messageId = try container.decode(String.self, forKey: .messageId)
        let beaconId = try container.decode(String.self, forKey: .beaconId)
        let delivered = try container.decode(Bool.self, forKey: .delivered)
        guard let validated = PopopxMeshReverseAck(
            version: version,
            messageId: messageId,
            beaconId: beaconId,
            delivered: delivered
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "invalid reverse ack")
            )
        }
        self = validated
    }

    public func encodedText() -> String? {
        guard let data = PopopxMeshReverseCodec.encodeSorted(self) else { return nil }
        let text = Self.wirePrefix + PopopxMeshReverseCodec.base64URL(data)
        guard text.utf8.count <= PopopxMeshReverseLimits.maxAckTextBytes else { return nil }
        return text
    }

    public static func parse(_ text: String) -> Result<PopopxMeshReverseAck, PopopxMeshReverseError> {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxAckTextBytes,
              text.hasPrefix(wirePrefix)
        else { return .failure(.invalidAck) }
        let encoded = String(text.dropFirst(wirePrefix.count))
        guard let data = PopopxMeshReverseCodec.decodeBase64URL(encoded) else {
            return .failure(.invalidAck)
        }
        guard let ack = try? JSONDecoder().decode(PopopxMeshReverseAck.self, from: data), ack.delivered else {
            return .failure(.invalidAck)
        }
        return .success(ack)
    }

    public static func decode(_ text: String) -> PopopxMeshReverseAck? {
        try? parse(text).get()
    }
}

public struct PopopxMeshBridgeOpenedPayload: Hashable, Sendable {
    public let text: String
    public let replyBeacon: PopopxMeshReplyBeacon?
    public let senderPublicKey: Data?

    public init(text: String, replyBeacon: PopopxMeshReplyBeacon? = nil, senderPublicKey: Data? = nil) {
        self.text = text
        self.replyBeacon = replyBeacon
        self.senderPublicKey = senderPublicKey
    }

    /// Lowercase hex of the authenticated inner sender key, nil when the payload came from
    /// `parseInnerPayload` (no envelope) or carries a malformed key.
    public var senderMeshPublicKeyHex: String? {
        guard let senderPublicKey, senderPublicKey.count == PopopxMeshIdentity.keyByteCount else { return nil }
        return senderPublicKey.popopxHex
    }
}

private struct PopopxMeshBridgeReplyWrapper: Codable {
    let text: String
    let replyBeacon: PopopxMeshReplyBeacon

    enum CodingKeys: String, CodingKey {
        case text
        case replyBeacon = "reply_beacon"
    }
}

public extension PopopxMeshBridgeCrypto {
    static func encodeInnerPayload(text: String, replyBeacon: PopopxMeshReplyBeacon?) -> String? {
        guard let replyBeacon else { return text }
        guard replyBeacon.isStructurallyValid else { return nil }
        let wrapper = PopopxMeshBridgeReplyWrapper(text: text, replyBeacon: replyBeacon)
        guard let data = PopopxMeshReverseCodec.encodeSorted(wrapper) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func parseInnerPayload(_ raw: String) -> PopopxMeshBridgeOpenedPayload? {
        guard let data = raw.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              object[PopopxMeshReplyBeacon.wirePrefix] != nil
        else { return PopopxMeshBridgeOpenedPayload(text: raw) }
        guard let wrapper = try? JSONDecoder().decode(PopopxMeshBridgeReplyWrapper.self, from: data) else {
            return nil
        }
        return PopopxMeshBridgeOpenedPayload(text: wrapper.text, replyBeacon: wrapper.replyBeacon)
    }

    static func sealPayload(
        messageId: String,
        text: String,
        replyBeacon: PopopxMeshReplyBeacon?,
        sender: PopopxMeshIdentity,
        recipientMeshPublicKeyHex: String
    ) -> Data? {
        guard let inner = encodeInnerPayload(text: text, replyBeacon: replyBeacon) else { return nil }
        return seal(
            messageId: messageId,
            text: inner,
            sender: sender,
            recipientMeshPublicKeyHex: recipientMeshPublicKeyHex
        )
    }

    static func openPayload(
        ciphertext: Data,
        messageId: String,
        recipient: PopopxMeshIdentity
    ) -> PopopxMeshBridgeOpenedPayload? {
        guard let opened = openEnvelope(ciphertext: ciphertext, messageId: messageId, recipient: recipient),
              let payload = parseInnerPayload(opened.text)
        else { return nil }
        return PopopxMeshBridgeOpenedPayload(
            text: payload.text,
            replyBeacon: payload.replyBeacon,
            senderPublicKey: opened.senderPublicKey
        )
    }
}

public struct PopopxMeshReverseOpened: Hashable, Sendable {
    public let text: String
    public let senderPublicKey: Data

    public init(text: String, senderPublicKey: Data) {
        self.text = text
        self.senderPublicKey = senderPublicKey
    }
}

public enum PopopxMeshReverseCrypto {
    public static let domain = Data("popopx.mesh.reverse.v1".utf8)

    public static func associatedData(
        messageId: String,
        beaconId: String,
        senderPublicKey: Data,
        islandPublicKey: Data
    ) -> Data {
        var data = domain
        data.append(0)
        data.append(Data(messageId.utf8))
        data.append(0)
        data.append(Data(beaconId.utf8))
        data.append(0)
        data.append(senderPublicKey)
        data.append(0)
        data.append(islandPublicKey)
        return data
    }

    public static func deriveKey(sharedSecret: Data, aad: Data) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: sharedSecret),
            salt: Data(),
            info: aad,
            outputByteCount: 32
        )
    }

    public static func seal(
        messageId: String,
        beaconId: String,
        text: String,
        sender: PopopxMeshIdentity,
        islandPublicKey: Data,
        nonce: Data? = nil
    ) -> Data? {
        guard PopopxMeshReverseCodec.validMessageId(messageId) == messageId,
              PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              islandPublicKey.count == PopopxMeshIdentity.keyByteCount,
              let islandKey = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandPublicKey),
              let senderKey = sender.keyAgreementPrivateKey(),
              let shared = try? senderKey.sharedSecretFromKeyAgreement(with: islandKey)
        else { return nil }
        let plaintext = Data(text.utf8)
        guard plaintext.count <= PopopxMeshReverseLimits.maxPlaintextBytes else { return nil }
        let nonceData: Data
        if let nonce {
            guard nonce.count == 12 else { return nil }
            nonceData = nonce
        } else {
            nonceData = Data((0..<12).map { _ in UInt8.random(in: 0...255) })
        }
        guard let chachaNonce = try? ChaChaPoly.Nonce(data: nonceData) else { return nil }
        let aad = associatedData(
            messageId: messageId,
            beaconId: beaconId,
            senderPublicKey: sender.publicKey,
            islandPublicKey: islandPublicKey
        )
        let sharedData = shared.withUnsafeBytes { Data($0) }
        let key = deriveKey(sharedSecret: sharedData, aad: aad)
        guard let sealed = try? ChaChaPoly.seal(plaintext, using: key, nonce: chachaNonce, authenticating: aad)
        else { return nil }
        var output = Data([PopopxMeshReverseLimits.cryptoVersion])
        output.append(sender.publicKey)
        output.append(sealed.combined)
        guard output.count <= PopopxMeshReverseLimits.maxCiphertextBytes else { return nil }
        return output
    }

    public static func open(
        ciphertext: Data,
        messageId: String,
        beaconId: String,
        island: PopopxMeshIdentity
    ) -> PopopxMeshReverseOpened? {
        guard PopopxMeshReverseCodec.validMessageId(messageId) == messageId,
              PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              ciphertext.count >= PopopxMeshReverseLimits.cryptoOverheadBytes,
              ciphertext.count <= PopopxMeshReverseLimits.maxCiphertextBytes,
              ciphertext.first == PopopxMeshReverseLimits.cryptoVersion
        else { return nil }
        let senderRaw = ciphertext.subdata(in: 1..<(1 + PopopxMeshBridgeCrypto.senderKeyBytes))
        let combined = ciphertext.subdata(in: PopopxMeshReverseLimits.cryptoHeaderBytes..<ciphertext.count)
        guard let senderKey = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: senderRaw),
              let islandKey = island.keyAgreementPrivateKey(),
              let shared = try? islandKey.sharedSecretFromKeyAgreement(with: senderKey),
              let box = try? ChaChaPoly.SealedBox(combined: combined)
        else { return nil }
        let aad = associatedData(
            messageId: messageId,
            beaconId: beaconId,
            senderPublicKey: senderRaw,
            islandPublicKey: island.publicKey
        )
        let sharedData = shared.withUnsafeBytes { Data($0) }
        let key = deriveKey(sharedSecret: sharedData, aad: aad)
        guard let plaintext = try? ChaChaPoly.open(box, using: key, authenticating: aad),
              plaintext.count <= PopopxMeshReverseLimits.maxPlaintextBytes,
              let text = String(data: plaintext, encoding: .utf8)
        else { return nil }
        return PopopxMeshReverseOpened(text: text, senderPublicKey: senderRaw)
    }
}

public struct PopopxMeshRegisteredReverseBeacon: Hashable, Sendable {
    public let beaconId: String
    public let islandMeshPublicKeyHex: String
    public let islandPublicKey: Data
    public let expiresAtMs: Int64
    public let lastUsedAtMs: Int64

    public var expiresAt: Date {
        PopopxMeshReverseClock.date(millis: expiresAtMs)
    }

    public init(
        beaconId: String,
        islandMeshPublicKeyHex: String,
        islandPublicKey: Data,
        expiresAtMs: Int64,
        lastUsedAtMs: Int64
    ) {
        self.beaconId = beaconId
        self.islandMeshPublicKeyHex = islandMeshPublicKeyHex
        self.islandPublicKey = islandPublicKey
        self.expiresAtMs = expiresAtMs
        self.lastUsedAtMs = lastUsedAtMs
    }
}

public actor PopopxMeshReverseBeaconTable {
    private struct Record {
        var beaconId: String
        var islandMeshPublicKeyHex: String
        var islandPublicKey: Data
        var expiresAtMs: Int64
        var lastUsedAtMs: Int64
    }

    private let trustedProvider: @Sendable (String) -> Bool
    private let nowProvider: @Sendable () -> Date
    private let maxBeacons: Int
    private let maxReplayEntries: Int
    private let maxRegistrationsPerWindow: Int
    private let rateWindow: TimeInterval

    private var records: [String: Record] = [:]
    private var lruOrder: [String] = []
    private var registrationReplay: Set<String> = []
    private var registrationReplayOrder: [String] = []
    private var registrationTimestamps: [String: [Int64]] = [:]

    public init(
        trustedProvider: @escaping @Sendable (String) -> Bool = {
            PopopxMeshAdvancedSettings.allowReverseBridgeForPeer($0)
        },
        now: @escaping @Sendable () -> Date = { Date() },
        maxBeacons: Int = PopopxMeshReverseLimits.maxBeacons,
        maxReplayEntries: Int = PopopxMeshReverseLimits.maxReplayEntries,
        maxRegistrationsPerWindow: Int = PopopxMeshReverseLimits.maxRegistrationsPerWindow,
        rateWindow: TimeInterval = PopopxMeshReverseLimits.rateWindow
    ) {
        self.trustedProvider = trustedProvider
        self.nowProvider = now
        self.maxBeacons = max(1, maxBeacons)
        self.maxReplayEntries = max(1, maxReplayEntries)
        self.maxRegistrationsPerWindow = max(1, maxRegistrationsPerWindow)
        self.rateWindow = max(1, rateWindow)
    }

    public func handleRegistration(
        frameText: String,
        sourceMeshPublicKeyHex: String?,
        now: Date? = nil
    ) -> Result<PopopxMeshRegisteredReverseBeacon, PopopxMeshReverseError> {
        guard let source = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(sourceMeshPublicKeyHex),
              trustedProvider(source)
        else { return .failure(.unauthorizedSender) }
        let nowMs = Self.nowMs(now, provider: nowProvider)
        guard consumeRegistrationRate(source: source, nowMs: nowMs) else {
            return .failure(.rateLimited)
        }
        let registration: PopopxMeshReverseBeaconRegistration
        switch PopopxMeshReverseBeaconRegistration.parse(frameText) {
        case let .success(value): registration = value
        case let .failure(error): return .failure(error)
        }
        guard abs(registration.issuedAt - nowMs) <= PopopxMeshReverseLimits.clockSkewMs else {
            return .failure(.staleRegistration)
        }
        guard let islandPublicKey = registration.islandPublicKey, let nonce = registration.nonceBytes else {
            return .failure(.invalidRegistration)
        }
        let replayKey = "\(source)|\(registration.beaconId)|\(registration.nonce)"
        if registrationReplay.contains(replayKey) {
            return .failure(.replayedNonce)
        }
        prune(nowMs: nowMs)
        if let existing = records[registration.beaconId],
           existing.islandMeshPublicKeyHex != source {
            return .failure(.beaconOwnedByOtherPeer)
        }
        if records[registration.beaconId] == nil, records.count >= maxBeacons {
            if let oldest = lruOrder.first {
                records.removeValue(forKey: oldest)
                lruOrder.removeFirst()
            }
        }
        let expiresAtMs = nowMs + Int64(registration.ttlSec) * 1_000
        let record = Record(
            beaconId: registration.beaconId,
            islandMeshPublicKeyHex: source,
            islandPublicKey: islandPublicKey,
            expiresAtMs: expiresAtMs,
            lastUsedAtMs: nowMs
        )
        records[record.beaconId] = record
        touch(beaconId: record.beaconId)
        recordRegistrationReplay(replayKey)
        return .success(snapshot(record))
    }

    public func handleRegistration(
        _ registration: PopopxMeshReverseBeaconRegistration,
        sourceMeshPublicKeyHex: String?,
        now: Date? = nil
    ) -> Result<PopopxMeshRegisteredReverseBeacon, PopopxMeshReverseError> {
        guard let frame = registration.encodedText() else {
            return .failure(.invalidRegistration)
        }
        return handleRegistration(frameText: frame, sourceMeshPublicKeyHex: sourceMeshPublicKeyHex, now: now)
    }

    /// Re-installs a beacon recorded before a relaunch (from the persisted hidden-route island binding).
    /// The same trust checks the registration path applies still hold: a restored record is only
    /// accepted when `trustedProvider` admits its island key, its expiry is still ahead and the
    /// beacon id is not owned by another island.
    @discardableResult
    public func restore(
        beaconId: String,
        islandMeshPublicKeyHex raw: String,
        islandPublicKey: Data,
        expiresAtMs: Int64,
        now: Date? = nil
    ) -> Bool {
        guard PopopxMeshReverseCodec.isValidBeaconId(beaconId),
              let source = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(raw),
              trustedProvider(source),
              islandPublicKey.count == PopopxMeshIdentity.keyByteCount,
              (try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandPublicKey)) != nil
        else { return false }
        let nowMs = Self.nowMs(now, provider: nowProvider)
        guard expiresAtMs > nowMs else { return false }
        prune(nowMs: nowMs)
        if let existing = records[beaconId], existing.islandMeshPublicKeyHex != source {
            return false
        }
        if records[beaconId] == nil, records.count >= maxBeacons {
            if let oldest = lruOrder.first {
                records.removeValue(forKey: oldest)
                lruOrder.removeFirst()
            }
        }
        let record = Record(
            beaconId: beaconId,
            islandMeshPublicKeyHex: source,
            islandPublicKey: islandPublicKey,
            expiresAtMs: expiresAtMs,
            lastUsedAtMs: nowMs
        )
        records[beaconId] = record
        touch(beaconId: beaconId)
        return true
    }

    public func validateActiveBeacon(
        beaconId: String,
        now: Date? = nil
    ) -> Result<PopopxMeshRegisteredReverseBeacon, PopopxMeshReverseError> {
        let nowMs = Self.nowMs(now, provider: nowProvider)
        prune(nowMs: nowMs)
        guard let record = records[beaconId] else { return .failure(.unknownBeacon) }
        guard record.expiresAtMs > nowMs else {
            records.removeValue(forKey: beaconId)
            removeFromLRU(beaconId)
            return .failure(.expiredBeacon)
        }
        guard trustedProvider(record.islandMeshPublicKeyHex) else {
            return .failure(.unauthorizedSender)
        }
        var updated = record
        updated.lastUsedAtMs = nowMs
        records[beaconId] = updated
        touch(beaconId: beaconId)
        return .success(snapshot(updated))
    }

    public func activeBeacon(beaconId: String, now: Date? = nil) -> PopopxMeshRegisteredReverseBeacon? {
        try? validateActiveBeacon(beaconId: beaconId, now: now).get()
    }

    /// Newest live registration owned by one island mesh key. The reverse-bridge receipt path knows
    /// only which island produced an uplift, so it resolves the active beacon id from the island key.
    public func activeBeacon(
        forIslandMeshPublicKeyHex raw: String,
        now: Date? = nil
    ) -> PopopxMeshRegisteredReverseBeacon? {
        guard let islandKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(raw) else { return nil }
        let nowMs = Self.nowMs(now, provider: nowProvider)
        prune(nowMs: nowMs)
        guard let beaconId = lruOrder.last(where: { records[$0]?.islandMeshPublicKeyHex == islandKey }),
              let record = records[beaconId],
              trustedProvider(record.islandMeshPublicKeyHex)
        else { return nil }
        var updated = record
        updated.lastUsedAtMs = nowMs
        records[beaconId] = updated
        touch(beaconId: beaconId)
        return snapshot(updated)
    }

    @discardableResult
    public func removeExpired(now: Date? = nil) -> Int {
        let nowMs = Self.nowMs(now, provider: nowProvider)
        let before = records.count
        prune(nowMs: nowMs)
        return before - records.count
    }

    public func count(now: Date? = nil) -> Int {
        prune(nowMs: Self.nowMs(now, provider: nowProvider))
        return records.count
    }

    public func allBeacons(now: Date? = nil) -> [PopopxMeshRegisteredReverseBeacon] {
        prune(nowMs: Self.nowMs(now, provider: nowProvider))
        return lruOrder.compactMap { records[$0].map(snapshot) }
    }

    public func resetRateLimits() {
        registrationTimestamps.removeAll()
    }

    public func reset() {
        records.removeAll()
        lruOrder.removeAll()
        registrationReplay.removeAll()
        registrationReplayOrder.removeAll()
        registrationTimestamps.removeAll()
    }

    private func consumeRegistrationRate(source: String, nowMs: Int64) -> Bool {
        let cutoff = nowMs - Int64(rateWindow * 1_000)
        var times = (registrationTimestamps[source] ?? []).filter { $0 > cutoff }
        guard times.count < maxRegistrationsPerWindow else {
            registrationTimestamps[source] = times
            return false
        }
        times.append(nowMs)
        registrationTimestamps[source] = times
        return true
    }

    private func recordRegistrationReplay(_ key: String) {
        guard registrationReplay.insert(key).inserted else { return }
        registrationReplayOrder.append(key)
        while registrationReplayOrder.count > maxReplayEntries {
            let dropped = registrationReplayOrder.removeFirst()
            registrationReplay.remove(dropped)
        }
    }

    private func prune(nowMs: Int64) {
        let expired = records.values.filter { $0.expiresAtMs <= nowMs }.map(\.beaconId)
        for beaconId in expired {
            records.removeValue(forKey: beaconId)
        }
        lruOrder.removeAll { records[$0] == nil }
    }

    private func touch(beaconId: String) {
        removeFromLRU(beaconId)
        lruOrder.append(beaconId)
    }

    private func removeFromLRU(_ beaconId: String) {
        if let index = lruOrder.firstIndex(of: beaconId) {
            lruOrder.remove(at: index)
        }
    }

    private func snapshot(_ record: Record) -> PopopxMeshRegisteredReverseBeacon {
        PopopxMeshRegisteredReverseBeacon(
            beaconId: record.beaconId,
            islandMeshPublicKeyHex: record.islandMeshPublicKeyHex,
            islandPublicKey: record.islandPublicKey,
            expiresAtMs: record.expiresAtMs,
            lastUsedAtMs: record.lastUsedAtMs
        )
    }

    private static func nowMs(_ explicit: Date?, provider: @Sendable () -> Date) -> Int64 {
        PopopxMeshReverseClock.millis(explicit ?? provider())
    }
}

public struct PopopxMeshReverseForwardPlan: Hashable, Sendable {
    public let beaconId: String
    public let messageId: String
    public let packetId: String
    public let islandMeshPublicKeyHex: String
    public let islandPublicKey: Data
    public let carrierText: String
    public let hopTTL: Int
    public let expiresAtMs: Int64

    public init(
        beaconId: String,
        messageId: String,
        packetId: String,
        islandMeshPublicKeyHex: String,
        islandPublicKey: Data,
        carrierText: String,
        hopTTL: Int = PopopxMeshReverseLimits.reverseHopTTL,
        expiresAtMs: Int64
    ) {
        self.beaconId = beaconId
        self.messageId = messageId
        self.packetId = packetId
        self.islandMeshPublicKeyHex = islandMeshPublicKeyHex
        self.islandPublicKey = islandPublicKey
        self.carrierText = carrierText
        self.hopTTL = hopTTL
        self.expiresAtMs = expiresAtMs
    }
}

public struct PopopxMeshBridgeAckForwardPlan: Hashable, Sendable {
    public let beaconId: String
    public let ackedMessageId: String
    public let islandMeshPublicKeyHex: String
    public let carrierText: String
    public let hopTTL: Int
    public let expiresAtMs: Int64

    public init(
        beaconId: String,
        ackedMessageId: String,
        islandMeshPublicKeyHex: String,
        carrierText: String,
        hopTTL: Int = PopopxMeshReverseLimits.reverseHopTTL,
        expiresAtMs: Int64
    ) {
        self.beaconId = beaconId
        self.ackedMessageId = ackedMessageId
        self.islandMeshPublicKeyHex = islandMeshPublicKeyHex
        self.carrierText = carrierText
        self.hopTTL = hopTTL
        self.expiresAtMs = expiresAtMs
    }
}

public actor PopopxMeshReverseBridgeService {
    public let table: PopopxMeshReverseBeaconTable
    private let nowProvider: @Sendable () -> Date
    private let maxCarriersPerWindow: Int
    private let rateWindow: TimeInterval
    private let maxReplayEntries: Int

    private var carrierTimestamps: [String: [Int64]] = [:]
    private var replayKeys: Set<String> = []
    private var replayOrder: [String] = []

    public init(
        table: PopopxMeshReverseBeaconTable = PopopxMeshReverseBeaconTable(),
        now: @escaping @Sendable () -> Date = { Date() },
        maxCarriersPerWindow: Int = PopopxMeshReverseLimits.maxCarriersPerWindow,
        rateWindow: TimeInterval = PopopxMeshReverseLimits.rateWindow,
        maxReplayEntries: Int = PopopxMeshReverseLimits.maxReplayEntries
    ) {
        self.table = table
        self.nowProvider = now
        self.maxCarriersPerWindow = max(1, maxCarriersPerWindow)
        self.rateWindow = max(1, rateWindow)
        self.maxReplayEntries = max(1, maxReplayEntries)
    }

    public func handleRegistration(
        frameText: String,
        sourceMeshPublicKeyHex: String?,
        now: Date? = nil
    ) async -> Result<PopopxMeshRegisteredReverseBeacon, PopopxMeshReverseError> {
        await table.handleRegistration(
            frameText: frameText,
            sourceMeshPublicKeyHex: sourceMeshPublicKeyHex,
            now: now
        )
    }

    public func acceptCarrier(
        text: String,
        now: Date? = nil
    ) async -> Result<PopopxMeshReverseForwardPlan, PopopxMeshReverseError> {
        let carrier: PopopxMeshReverseCarrier
        switch PopopxMeshReverseCarrier.parse(text) {
        case let .success(value): carrier = value
        case let .failure(error): return .failure(error)
        }
        guard carrier.ciphertext.count >= PopopxMeshReverseLimits.cryptoOverheadBytes,
              carrier.ciphertext.first == PopopxMeshReverseLimits.cryptoVersion
        else { return .failure(.invalidCarrierCiphertext) }
        let nowDate = now ?? nowProvider()
        let nowMs = PopopxMeshReverseClock.millis(nowDate)
        let beacon: PopopxMeshRegisteredReverseBeacon
        switch await table.validateActiveBeacon(beaconId: carrier.beaconId, now: nowDate) {
        case let .success(value): beacon = value
        case let .failure(error): return .failure(error)
        }
        let replayKey = "\(carrier.beaconId)\u{0}\(carrier.messageId)"
        if replayKeys.contains(replayKey) {
            return .failure(.replayedCarrier)
        }
        guard consumeCarrierRate(beaconId: carrier.beaconId, nowMs: nowMs) else {
            return .failure(.rateLimited)
        }
        guard let carrierText = carrier.encodedText() else {
            return .failure(.oversized)
        }
        recordReplay(replayKey)
        return .success(
            PopopxMeshReverseForwardPlan(
                beaconId: carrier.beaconId,
                messageId: carrier.messageId,
                packetId: carrier.packetId,
                islandMeshPublicKeyHex: beacon.islandMeshPublicKeyHex,
                islandPublicKey: beacon.islandPublicKey,
                carrierText: carrierText,
                hopTTL: PopopxMeshReverseLimits.reverseHopTTL,
                expiresAtMs: beacon.expiresAtMs
            )
        )
    }

    public func reset() {
        carrierTimestamps.removeAll()
        replayKeys.removeAll()
        replayOrder.removeAll()
    }

    private func consumeCarrierRate(beaconId: String, nowMs: Int64) -> Bool {
        let cutoff = nowMs - Int64(rateWindow * 1_000)
        var times = (carrierTimestamps[beaconId] ?? []).filter { $0 > cutoff }
        guard times.count < maxCarriersPerWindow else {
            carrierTimestamps[beaconId] = times
            return false
        }
        times.append(nowMs)
        carrierTimestamps[beaconId] = times
        return true
    }

    private func recordReplay(_ key: String) {
        guard replayKeys.insert(key).inserted else { return }
        replayOrder.append(key)
        while replayOrder.count > maxReplayEntries {
            let dropped = replayOrder.removeFirst()
            replayKeys.remove(dropped)
        }
    }
}

public struct PopopxMeshIssuedReverseBeacon: Codable, Hashable, Sendable {
    public let beaconId: String
    public let bridgeMeshPublicKeyHex: String
    public let relayAddress: String
    public let queueId: String
    public let islandPublicKey: Data
    public let ttlSec: Int
    public let issuedAtMs: Int64
    public let expiresAtMs: Int64
    public let nonce: String

    public var expiresAt: Date {
        PopopxMeshReverseClock.date(millis: expiresAtMs)
    }

    public init(
        beaconId: String,
        bridgeMeshPublicKeyHex: String,
        relayAddress: String,
        queueId: String,
        islandPublicKey: Data,
        ttlSec: Int,
        issuedAtMs: Int64,
        expiresAtMs: Int64,
        nonce: String
    ) {
        self.beaconId = beaconId
        self.bridgeMeshPublicKeyHex = bridgeMeshPublicKeyHex
        self.relayAddress = relayAddress
        self.queueId = queueId
        self.islandPublicKey = islandPublicKey
        self.ttlSec = ttlSec
        self.issuedAtMs = issuedAtMs
        self.expiresAtMs = expiresAtMs
        self.nonce = nonce
    }

    public func replyBeacon() -> PopopxMeshReplyBeacon? {
        PopopxMeshReplyBeacon(
            beaconId: beaconId,
            relayAddress: relayAddress,
            queueId: queueId,
            islandPublicKey: islandPublicKey,
            expiresAt: expiresAtMs
        )
    }
}

public struct PopopxMeshReverseRegistrationBundle: Hashable, Sendable {
    public let registration: PopopxMeshReverseBeaconRegistration
    public let registrationPayload: String
    public let registrationText: String
    public let replyBeacon: PopopxMeshReplyBeacon
    public let bridgeMeshPublicKeyHex: String
    public let issuedAtMs: Int64
    public let expiresAtMs: Int64

    public init(
        registration: PopopxMeshReverseBeaconRegistration,
        registrationPayload: String,
        registrationText: String,
        replyBeacon: PopopxMeshReplyBeacon,
        bridgeMeshPublicKeyHex: String,
        issuedAtMs: Int64,
        expiresAtMs: Int64
    ) {
        self.registration = registration
        self.registrationPayload = registrationPayload
        self.registrationText = registrationText
        self.replyBeacon = replyBeacon
        self.bridgeMeshPublicKeyHex = bridgeMeshPublicKeyHex
        self.issuedAtMs = issuedAtMs
        self.expiresAtMs = expiresAtMs
    }
}

public actor PopopxMeshReverseIslandRegistry {
    private let trustedProvider: @Sendable (String) -> Bool
    private let nowProvider: @Sendable () -> Date
    private let beaconIDProvider: @Sendable () -> String
    private let nonceProvider: @Sendable () -> Data
    private let ttlSeconds: Int
    private let maxEntries: Int

    private var entries: [String: PopopxMeshIssuedReverseBeacon] = [:]
    private var latestByBridge: [String: String] = [:]

    public init(
        trustedProvider: @escaping @Sendable (String) -> Bool = {
            PopopxMeshAdvancedSettings.isTrustedReverseBridge($0)
        },
        now: @escaping @Sendable () -> Date = { Date() },
        beaconIDProvider: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() },
        nonceProvider: @escaping @Sendable () -> Data = {
            Data((0..<16).map { _ in UInt8.random(in: 0...255) })
        },
        ttlSeconds: Int = PopopxMeshReverseLimits.defaultTTLSeconds,
        maxEntries: Int = PopopxMeshReverseLimits.maxBeacons
    ) {
        self.trustedProvider = trustedProvider
        self.nowProvider = now
        self.beaconIDProvider = beaconIDProvider
        self.nonceProvider = nonceProvider
        self.ttlSeconds = ttlSeconds
        self.maxEntries = max(1, maxEntries)
    }

    public func registerBeacon(
        bridgeMeshPublicKeyHex: String,
        header: PopopxMeshSMPDeliveryHeader,
        islandIdentity: PopopxMeshIdentity,
        ttlSec: Int? = nil,
        now: Date? = nil
    ) -> Result<PopopxMeshReverseRegistrationBundle, PopopxMeshReverseError> {
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(bridgeMeshPublicKeyHex),
              trustedProvider(bridgeKey)
        else { return .failure(.unauthorizedSender) }
        guard header.isValid, let queueId = Self.resolveQueueId(for: header) else {
            return .failure(.invalidReplyBeacon)
        }
        let ttl = ttlSec ?? ttlSeconds
        guard (PopopxMeshReverseLimits.minTTLSeconds...PopopxMeshReverseLimits.maxTTLSeconds).contains(ttl) else {
            return .failure(.invalidTTL)
        }
        let nowDate = now ?? nowProvider()
        let nowMs = PopopxMeshReverseClock.millis(nowDate)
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
        ) else { return .failure(.invalidRegistration) }
        guard let payload = registration.encodedPayload(),
              let registrationText = registration.encodedText(),
              let replyBeacon = PopopxMeshReplyBeacon(
                  beaconId: beaconId,
                  relayAddress: header.relayAddress,
                  queueId: queueId,
                  islandPublicKey: islandIdentity.publicKey,
                  expiresAt: expiresAtMs
              )
        else { return .failure(.invalidRegistration) }
        let entry = PopopxMeshIssuedReverseBeacon(
            beaconId: beaconId,
            bridgeMeshPublicKeyHex: bridgeKey,
            relayAddress: replyBeacon.relayAddress,
            queueId: replyBeacon.queueId,
            islandPublicKey: islandIdentity.publicKey,
            ttlSec: ttl,
            issuedAtMs: nowMs,
            expiresAtMs: expiresAtMs,
            nonce: registration.nonce
        )
        prune(nowMs: nowMs)
        if entries.count >= maxEntries {
            if let oldest = entries.values.min(by: { $0.expiresAtMs < $1.expiresAtMs }) {
                entries.removeValue(forKey: oldest.beaconId)
                if latestByBridge[oldest.bridgeMeshPublicKeyHex] == oldest.beaconId {
                    latestByBridge.removeValue(forKey: oldest.bridgeMeshPublicKeyHex)
                }
            }
        }
        entries[beaconId] = entry
        latestByBridge[bridgeKey] = beaconId
        return .success(
            PopopxMeshReverseRegistrationBundle(
                registration: registration,
                registrationPayload: payload,
                registrationText: registrationText,
                replyBeacon: replyBeacon,
                bridgeMeshPublicKeyHex: bridgeKey,
                issuedAtMs: nowMs,
                expiresAtMs: expiresAtMs
            )
        )
    }

    public func discardBeacon(beaconId: String) {
        guard let removed = entries.removeValue(forKey: beaconId) else { return }
        guard latestByBridge[removed.bridgeMeshPublicKeyHex] == beaconId else { return }
        latestByBridge.removeValue(forKey: removed.bridgeMeshPublicKeyHex)
        if let replacement = entries.values
            .filter({ $0.bridgeMeshPublicKeyHex == removed.bridgeMeshPublicKeyHex })
            .max(by: { ($0.issuedAtMs, $0.expiresAtMs) < ($1.issuedAtMs, $1.expiresAtMs) })
        {
            latestByBridge[removed.bridgeMeshPublicKeyHex] = replacement.beaconId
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

    public func validateIssuedBeacon(
        beaconId: String,
        islandPublicKey: Data,
        now: Date? = nil
    ) -> Result<PopopxMeshIssuedReverseBeacon, PopopxMeshReverseError> {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        guard let entry = entries[beaconId] else { return .failure(.unknownBeacon) }
        guard entry.expiresAtMs > nowMs else {
            entries.removeValue(forKey: beaconId)
            if latestByBridge[entry.bridgeMeshPublicKeyHex] == beaconId {
                latestByBridge.removeValue(forKey: entry.bridgeMeshPublicKeyHex)
            }
            return .failure(.expiredBeacon)
        }
        guard entry.islandPublicKey == islandPublicKey else { return .failure(.unknownBeacon) }
        guard trustedProvider(entry.bridgeMeshPublicKeyHex) else { return .failure(.unauthorizedSender) }
        return .success(entry)
    }

    public func latestActiveBeacon(now: Date? = nil) -> PopopxMeshIssuedReverseBeacon? {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        return entries.values
            .filter { $0.expiresAtMs > nowMs && trustedProvider($0.bridgeMeshPublicKeyHex) }
            .max(by: { ($0.issuedAtMs, $0.expiresAtMs) < ($1.issuedAtMs, $1.expiresAtMs) })
    }

    public func latestReplyBeacon(now: Date? = nil) -> PopopxMeshReplyBeacon? {
        latestActiveBeacon(now: now)?.replyBeacon()
    }

    public func latestBeacon(forBridgeMeshPublicKeyHex raw: String, now: Date? = nil) -> PopopxMeshIssuedReverseBeacon? {
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(raw) else { return nil }
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        prune(nowMs: nowMs)
        guard let beaconId = latestByBridge[bridgeKey], let entry = entries[beaconId],
              entry.expiresAtMs > nowMs
        else { return nil }
        return entry
    }

    /// Beacon for an outbound bridged send. A bridged send names its destination, which is usually not
    /// the bridge carrying the return path, so an exact miss falls back to the newest live trusted beacon.
    public func replyBeaconForOutbound(bridgeMeshPublicKeyHex raw: String?, now: Date? = nil) -> PopopxMeshReplyBeacon? {
        if let raw, let entry = latestBeacon(forBridgeMeshPublicKeyHex: raw, now: now),
           trustedProvider(entry.bridgeMeshPublicKeyHex) {
            return entry.replyBeacon()
        }
        return latestReplyBeacon(now: now)
    }

    public func shouldRegisterOrRefresh(
        bridgeMeshPublicKeyHex raw: String,
        now: Date? = nil
    ) -> Bool {
        guard let bridgeKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(raw),
              trustedProvider(bridgeKey)
        else { return false }
        let nowDate = now ?? nowProvider()
        let nowMs = PopopxMeshReverseClock.millis(nowDate)
        prune(nowMs: nowMs)
        guard let beaconId = latestByBridge[bridgeKey],
              let entry = entries[beaconId],
              entry.expiresAtMs > nowMs
        else { return true }
        let remainingMs = entry.expiresAtMs - nowMs
        return remainingMs <= Int64(PopopxMeshReverseLimits.refreshLeadSeconds * 1_000)
    }

    public func count(now: Date? = nil) -> Int {
        prune(nowMs: PopopxMeshReverseClock.millis(now ?? nowProvider()))
        return entries.count
    }

    public func reset() {
        entries.removeAll()
        latestByBridge.removeAll()
    }

    private func prune(nowMs: Int64) {
        let expired = entries.values.filter { $0.expiresAtMs <= nowMs }.map(\.beaconId)
        for beaconId in expired {
            if let entry = entries.removeValue(forKey: beaconId),
               latestByBridge[entry.bridgeMeshPublicKeyHex] == beaconId {
                latestByBridge.removeValue(forKey: entry.bridgeMeshPublicKeyHex)
            }
        }
    }
}

public actor PopopxMeshReverseReplyBeaconCache {
    public static let fileName = "reverse_reply_beacons.json"
    public static let schemaVersion = 1

    private struct Cached {
        let beacon: PopopxMeshReplyBeacon
        let senderMeshPublicKeyHex: String?
        let order: Int64
    }

    private struct Persisted: Codable {
        var contactId: Int64
        var senderMeshPublicKeyHex: String?
        var order: Int64
        var beacon: PopopxMeshReplyBeacon
    }

    private struct Stored: Codable {
        var schemaVersion: Int
        var entries: [Persisted]
    }

    private let nowProvider: @Sendable () -> Date
    private let maxEntries: Int
    private let fileURL: URL?
    private var entries: [Int64: Cached] = [:]
    private var nextOrder: Int64 = 0

    public init(
        now: @escaping @Sendable () -> Date = { Date() },
        maxEntries: Int = PopopxMeshReverseLimits.maxCachedReplyBeacons,
        fileURL: URL? = nil
    ) {
        self.nowProvider = now
        self.maxEntries = max(1, maxEntries)
        self.fileURL = fileURL
        guard let fileURL,
              let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data),
              stored.schemaVersion == Self.schemaVersion
        else { return }
        let nowDate = now()
        var loaded: [Int64: Cached] = [:]
        var order: Int64 = 0
        for item in stored.entries.sorted(by: { $0.order < $1.order }) {
            guard item.beacon.isValid(now: nowDate) else { continue }
            loaded[item.contactId] = Cached(
                beacon: item.beacon,
                senderMeshPublicKeyHex: item.senderMeshPublicKeyHex,
                order: item.order
            )
            order = max(order, item.order)
        }
        while loaded.count > max(1, maxEntries),
              let oldest = loaded.min(by: { $0.value.order < $1.value.order })?.key {
            loaded.removeValue(forKey: oldest)
        }
        entries = loaded
        nextOrder = order
    }

    @discardableResult
    public func store(
        _ beacon: PopopxMeshReplyBeacon,
        contactId: Int64,
        senderMeshPublicKeyHex: String? = nil,
        now: Date? = nil
    ) -> Bool {
        let nowDate = now ?? nowProvider()
        prune(now: nowDate)
        guard beacon.isValid(now: nowDate) else {
            if entries.removeValue(forKey: contactId) != nil {
                persist()
            }
            return false
        }
        let senderKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex)
        nextOrder += 1
        entries[contactId] = Cached(beacon: beacon, senderMeshPublicKeyHex: senderKey, order: nextOrder)
        if entries.count > maxEntries,
           let oldest = entries.min(by: { $0.value.order < $1.value.order })?.key {
            entries.removeValue(forKey: oldest)
        }
        persist()
        return true
    }

    public func activeBeacon(contactId: Int64, now: Date? = nil) -> PopopxMeshReplyBeacon? {
        let nowDate = now ?? nowProvider()
        prune(now: nowDate)
        guard let cached = entries[contactId], cached.beacon.isValid(now: nowDate) else {
            entries.removeValue(forKey: contactId)
            return nil
        }
        return cached.beacon
    }

    public func activeSenderMeshPublicKeyHex(contactId: Int64, now: Date? = nil) -> String? {
        let nowDate = now ?? nowProvider()
        prune(now: nowDate)
        guard let cached = entries[contactId], cached.beacon.isValid(now: nowDate) else {
            entries.removeValue(forKey: contactId)
            return nil
        }
        return cached.senderMeshPublicKeyHex
    }

    public func remove(contactId: Int64) {
        if entries.removeValue(forKey: contactId) != nil {
            persist()
        }
    }

    public func removeAll() {
        let hadEntries = !entries.isEmpty
        entries.removeAll()
        nextOrder = 0
        if hadEntries {
            persist()
        }
    }

    public func count(now: Date? = nil) -> Int {
        prune(now: now ?? nowProvider())
        return entries.count
    }

    private func prune(now: Date) {
        let expired = entries.filter { !$0.value.beacon.isValid(now: now) }.map(\.key)
        for contactId in expired {
            entries.removeValue(forKey: contactId)
        }
    }

    private func persist() {
        guard let fileURL else { return }
        let items = entries
            .map { contactId, cached in
                Persisted(
                    contactId: contactId,
                    senderMeshPublicKeyHex: cached.senderMeshPublicKeyHex,
                    order: cached.order,
                    beacon: cached.beacon
                )
            }
            .sorted { $0.order < $1.order }
        let stored = Stored(schemaVersion: Self.schemaVersion, entries: items)
        do {
            try PopopxMeshFileStore.write(stored, to: fileURL)
        } catch {
            guard let data = try? JSONEncoder.sortedKeys.encode(stored) else { return }
            try? FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try? data.write(to: fileURL, options: [.atomic])
        }
    }
}

public struct PopopxMeshReversePendingForward: Hashable, Sendable {
    public let messageId: String
    public let packetId: String
    public let beaconId: String
    public let islandMeshPublicKeyHex: String
    public let remoteContactId: Int64
    public let carrierText: String
    public let createdAtMs: Int64
}

public struct PopopxMeshReversePendingOutbound: Hashable, Sendable {
    public let messageId: String
    public let packetId: String
    public let beaconId: String
    public let contactId: Int64
    public let carrierText: String
    public let createdAtMs: Int64
    public let delivered: Bool
    public let deliveredAtMs: Int64?
}

public actor PopopxMeshReverseDeliveryTracker {
    private let nowProvider: @Sendable () -> Date
    private let maxEntries: Int
    private var forwards: [String: PopopxMeshReversePendingForward] = [:]
    private var forwardOrder: [String] = []
    private var outbounds: [String: PopopxMeshReversePendingOutbound] = [:]
    private var outboundOrder: [String] = []

    public init(
        now: @escaping @Sendable () -> Date = { Date() },
        maxEntries: Int = PopopxMeshReverseLimits.maxTrackedDeliveries
    ) {
        self.nowProvider = now
        self.maxEntries = max(1, maxEntries)
    }

    public func recordForward(
        plan: PopopxMeshReverseForwardPlan,
        remoteContactId: Int64,
        now: Date? = nil
    ) {
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        let pending = PopopxMeshReversePendingForward(
            messageId: plan.messageId,
            packetId: plan.packetId,
            beaconId: plan.beaconId,
            islandMeshPublicKeyHex: plan.islandMeshPublicKeyHex,
            remoteContactId: remoteContactId,
            carrierText: plan.carrierText,
            createdAtMs: nowMs
        )
        if forwards[pending.messageId] == nil {
            forwardOrder.append(pending.messageId)
        }
        forwards[pending.messageId] = pending
        trimForwards()
    }

    public func takeForward(
        messageId: String,
        islandMeshPublicKeyHex: String? = nil
    ) -> PopopxMeshReversePendingForward? {
        guard let pending = forwards[messageId] else { return nil }
        if let islandHex = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(islandMeshPublicKeyHex),
           islandHex != pending.islandMeshPublicKeyHex {
            return nil
        }
        forwards.removeValue(forKey: messageId)
        forwardOrder.removeAll { $0 == messageId }
        return pending
    }

    public func pendingForward(messageId: String) -> PopopxMeshReversePendingForward? {
        forwards[messageId]
    }

    public func pendingForwardCount() -> Int { forwards.count }

    public func recordOutbound(
        contactId: Int64,
        messageId: String,
        packetId: String? = nil,
        beaconId: String,
        carrierText: String,
        now: Date? = nil
    ) {
        let key = Self.outboundKey(beaconId: beaconId, messageId: messageId)
        if outbounds[key] == nil {
            outboundOrder.append(key)
        }
        let nowMs = PopopxMeshReverseClock.millis(now ?? nowProvider())
        outbounds[key] = PopopxMeshReversePendingOutbound(
            messageId: messageId,
            packetId: packetId ?? messageId,
            beaconId: beaconId,
            contactId: contactId,
            carrierText: carrierText,
            createdAtMs: nowMs,
            delivered: false,
            deliveredAtMs: nil
        )
        trimOutbounds()
    }

    @discardableResult
    public func markOutboundDelivered(
        messageId: String,
        beaconId: String,
        now: Date? = nil
    ) -> Bool {
        let key = Self.outboundKey(beaconId: beaconId, messageId: messageId)
        guard let pending = outbounds[key] else { return false }
        if pending.delivered { return true }
        outbounds[key] = PopopxMeshReversePendingOutbound(
            messageId: pending.messageId,
            packetId: pending.packetId,
            beaconId: pending.beaconId,
            contactId: pending.contactId,
            carrierText: pending.carrierText,
            createdAtMs: pending.createdAtMs,
            delivered: true,
            deliveredAtMs: PopopxMeshReverseClock.millis(now ?? nowProvider())
        )
        return true
    }

    public func pendingOutbound(messageId: String, beaconId: String) -> PopopxMeshReversePendingOutbound? {
        outbounds[Self.outboundKey(beaconId: beaconId, messageId: messageId)]
    }

    public func removeOutbound(messageId: String, beaconId: String) {
        let key = Self.outboundKey(beaconId: beaconId, messageId: messageId)
        outbounds.removeValue(forKey: key)
        outboundOrder.removeAll { $0 == key }
    }

    public func pendingOutboundCount() -> Int { outbounds.count }

    public func clear() {
        forwards.removeAll()
        forwardOrder.removeAll()
        outbounds.removeAll()
        outboundOrder.removeAll()
    }

    private func trimForwards() {
        while forwardOrder.count > maxEntries {
            let dropped = forwardOrder.removeFirst()
            forwards.removeValue(forKey: dropped)
        }
    }

    private func trimOutbounds() {
        while outboundOrder.count > maxEntries {
            let dropped = outboundOrder.removeFirst()
            outbounds.removeValue(forKey: dropped)
        }
    }

    private static func outboundKey(beaconId: String, messageId: String) -> String {
        "\(beaconId)\u{0}\(messageId)"
    }
}

public struct PopopxMeshReverseReceivedMessage: Codable, Hashable, Sendable {
    public let localItemId: Int64
    public let messageId: String
    public let packetId: String
    public let beaconId: String
    public let text: String
    public let senderPublicKey: Data
    public let receivedAtMs: Int64
    public let targetContactId: Int64?
    public let sharedMsgId: String?
    /// Whether the user has seen this synthetic row (chat opened or the row displayed). A main SMP
    /// copy replacing an already-read row must not land as unread.
    public let read: Bool

    enum CodingKeys: String, CodingKey {
        case localItemId
        case messageId
        case packetId
        case beaconId
        case text
        case senderPublicKey
        case receivedAtMs
        case targetContactId
        case sharedMsgId
        case read
    }

    public init(
        localItemId: Int64,
        messageId: String,
        packetId: String,
        beaconId: String,
        text: String,
        senderPublicKey: Data,
        receivedAtMs: Int64,
        targetContactId: Int64? = nil,
        sharedMsgId: String? = nil,
        read: Bool = false
    ) {
        self.localItemId = localItemId
        self.messageId = messageId
        self.packetId = packetId
        self.beaconId = beaconId
        self.text = text
        self.senderPublicKey = senderPublicKey
        self.receivedAtMs = receivedAtMs
        self.targetContactId = targetContactId
        self.sharedMsgId = sharedMsgId
        self.read = read
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        localItemId = try container.decode(Int64.self, forKey: .localItemId)
        messageId = try container.decode(String.self, forKey: .messageId)
        packetId = try container.decode(String.self, forKey: .packetId)
        beaconId = try container.decode(String.self, forKey: .beaconId)
        text = try container.decode(String.self, forKey: .text)
        senderPublicKey = try container.decode(Data.self, forKey: .senderPublicKey)
        receivedAtMs = try container.decode(Int64.self, forKey: .receivedAtMs)
        targetContactId = try container.decodeIfPresent(Int64.self, forKey: .targetContactId)
        sharedMsgId = try container.decodeIfPresent(String.self, forKey: .sharedMsgId)
        read = try container.decodeIfPresent(Bool.self, forKey: .read) ?? false
    }

    public func withTargetContactId(_ targetContactId: Int64?) -> PopopxMeshReverseReceivedMessage {
        PopopxMeshReverseReceivedMessage(
            localItemId: localItemId,
            messageId: messageId,
            packetId: packetId,
            beaconId: beaconId,
            text: text,
            senderPublicKey: senderPublicKey,
            receivedAtMs: receivedAtMs,
            targetContactId: targetContactId,
            sharedMsgId: sharedMsgId,
            read: read
        )
    }

    public func withSharedMsgId(_ sharedMsgId: String) -> PopopxMeshReverseReceivedMessage {
        PopopxMeshReverseReceivedMessage(
            localItemId: localItemId,
            messageId: messageId,
            packetId: packetId,
            beaconId: beaconId,
            text: text,
            senderPublicKey: senderPublicKey,
            receivedAtMs: receivedAtMs,
            targetContactId: targetContactId,
            sharedMsgId: sharedMsgId,
            read: read
        )
    }

    public func withRead(_ read: Bool = true) -> PopopxMeshReverseReceivedMessage {
        PopopxMeshReverseReceivedMessage(
            localItemId: localItemId,
            messageId: messageId,
            packetId: packetId,
            beaconId: beaconId,
            text: text,
            senderPublicKey: senderPublicKey,
            receivedAtMs: receivedAtMs,
            targetContactId: targetContactId,
            sharedMsgId: sharedMsgId,
            read: read
        )
    }

    public var senderMeshPublicKeyHex: String {
        senderPublicKey.popopxHex
    }
}

public enum PopopxMeshReverseReceiveOutcome: Hashable, Sendable {
    case delivered(PopopxMeshReverseReceivedMessage)
    case duplicate(messageId: String, beaconId: String)
}

public actor PopopxMeshReverseIslandReceiver {
    public typealias Deliver = @Sendable (PopopxMeshReverseReceivedMessage) async -> Bool

    private let registry: PopopxMeshReverseIslandRegistry
    private let deduplicator: PopopxSharedMessageDeduplicator
    private let identityProvider: @Sendable () async -> PopopxMeshIdentity?
    private let deliver: Deliver
    private let nowProvider: @Sendable () -> Date
    private let localIDProvider: @Sendable () -> Int64

    public init(
        registry: PopopxMeshReverseIslandRegistry,
        deduplicator: PopopxSharedMessageDeduplicator,
        identityProvider: @escaping @Sendable () async -> PopopxMeshIdentity?,
        deliver: @escaping Deliver,
        now: @escaping @Sendable () -> Date = { Date() },
        localIDProvider: @escaping @Sendable () -> Int64 = {
            let nanos = Int64(Date().timeIntervalSince1970 * 1_000) * -1_000
            return nanos - Int64.random(in: 0..<1_000)
        }
    ) {
        self.registry = registry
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
        let beacon: PopopxMeshIssuedReverseBeacon
        switch await registry.validateIssuedBeacon(
            beaconId: carrier.beaconId,
            islandPublicKey: identity.publicKey,
            now: nowDate
        ) {
        case let .success(entry): beacon = entry
        case let .failure(error): return .failure(error)
        }
        // A carrier's sender field is chosen by whoever wrote it, so the beacon alone would let any
        // peer that overheard a beacon id inject a reply. Only the bridge the beacon was registered
        // with may deliver it; Android binds the same way.
        let sender = senderMeshPublicKeyHex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard sender.lowercased() == beacon.bridgeMeshPublicKeyHex.lowercased() else {
            return .failure(.unauthorizedSender)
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

public enum PopopxMeshReverseCleanupMode: String, Hashable, Sendable {
    case cidmInternal
}

public struct PopopxMeshReverseSMPRow: Hashable, Sendable {
    public let contactId: Int64
    public let itemId: Int64

    public init(contactId: Int64, itemId: Int64) {
        self.contactId = contactId
        self.itemId = itemId
    }
}

public actor PopopxMeshReverseBridgeNode {
    public typealias Cleanup = @Sendable (PopopxMeshReverseSMPRow, PopopxMeshReverseCleanupMode) async -> Bool
    public typealias Forward = @Sendable (PopopxMeshReverseForwardPlan) async -> Bool
    public typealias ForwardBridgeAck = @Sendable (PopopxMeshBridgeAckForwardPlan) async -> Bool
    public typealias IdentityProvider = @Sendable () async -> PopopxMeshIdentity?

    private let service: PopopxMeshReverseBridgeService
    private let tracker: PopopxMeshReverseDeliveryTracker
    private let cleanup: Cleanup
    private let forward: Forward
    private let forwardBridgeAck: ForwardBridgeAck
    private let identityProvider: IdentityProvider
    private let nowProvider: @Sendable () -> Date
    private var forwardedUplifts: [String: String] = [:]
    private var forwardedUpliftOrder: [String] = []

    public init(
        service: PopopxMeshReverseBridgeService,
        tracker: PopopxMeshReverseDeliveryTracker,
        cleanup: @escaping Cleanup,
        forward: @escaping Forward,
        forwardBridgeAck: @escaping ForwardBridgeAck = { _ in false },
        identityProvider: @escaping IdentityProvider = { nil },
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.service = service
        self.tracker = tracker
        self.cleanup = cleanup
        self.forward = forward
        self.forwardBridgeAck = forwardBridgeAck
        self.identityProvider = identityProvider
        self.nowProvider = now
    }

    public func processInboundCarrier(
        text: String,
        smpRow: PopopxMeshReverseSMPRow,
        now: Date? = nil
    ) async -> Result<PopopxMeshReverseForwardPlan, PopopxMeshReverseError> {
        let plan: PopopxMeshReverseForwardPlan
        switch await service.acceptCarrier(text: text, now: now) {
        case let .success(value): plan = value
        case let .failure(error): return .failure(error)
        }
        guard await cleanup(smpRow, .cidmInternal) else {
            return .failure(.cleanupFailed)
        }
        guard await forward(plan) else {
            return .failure(.deliveryFailed)
        }
        await tracker.recordForward(plan: plan, remoteContactId: smpRow.contactId, now: now)
        return .success(plan)
    }

    public func takeForwardForDeliveryAck(
        messageId: String,
        islandMeshPublicKeyHex: String?
    ) async -> PopopxMeshReversePendingForward? {
        await tracker.takeForward(messageId: messageId, islandMeshPublicKeyHex: islandMeshPublicKeyHex)
    }

    /// Remembers which island sent a bridge uplift this node handed to SMP, so the far end's
    /// `PPXBRG1_ACK:` can later be routed back to that island over Bluetooth. Only islands with a
    /// live `PPXREV1_REG` registration are remembered; the map is bounded like the delivery tracker.
    @discardableResult
    public func noteForwardedBridgeUplift(
        messageId: String,
        islandMeshPublicKeyHex: String,
        now: Date? = nil
    ) async -> Bool {
        guard let trimmedId = PopopxMeshReverseCodec.validMessageId(messageId),
              let islandKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(islandMeshPublicKeyHex)
        else { return false }
        let nowDate = now ?? nowProvider()
        guard await service.table.activeBeacon(forIslandMeshPublicKeyHex: islandKey, now: nowDate) != nil
        else { return false }
        if forwardedUplifts[trimmedId] == nil {
            forwardedUpliftOrder.append(trimmedId)
        }
        forwardedUplifts[trimmedId] = islandKey
        while forwardedUpliftOrder.count > PopopxMeshReverseLimits.maxTrackedDeliveries {
            let dropped = forwardedUpliftOrder.removeFirst()
            forwardedUplifts.removeValue(forKey: dropped)
        }
        return true
    }

    /// Handles the far end's end-to-end receipt for a bridge-uplifted message on the relay side:
    /// internalize the SMP carrier row first, then wrap the canonical `PPXBRG1_ACK:` frame in a fresh
    /// reverse carrier sealed to the registered island so the existing BLE downlink can deliver it.
    public func processInboundBridgeAck(
        text: String,
        smpRow: PopopxMeshReverseSMPRow,
        now: Date? = nil
    ) async -> Result<PopopxMeshBridgeAckForwardPlan, PopopxMeshReverseError> {
        let ack: PopopxMeshBridgeDeliveryAck
        switch PopopxMeshBridgeDeliveryAck.parse(text) {
        case let .success(value): ack = value
        case let .failure(error): return .failure(error)
        }
        guard let ackText = ack.encodedText() else { return .failure(.invalidAck) }
        guard let islandKey = forwardedUplifts[ack.ackedMessageId] else {
            return .failure(.unknownBeacon)
        }
        let nowDate = now ?? nowProvider()
        guard let beacon = await service.table.activeBeacon(
            forIslandMeshPublicKeyHex: islandKey,
            now: nowDate
        ) else { return .failure(.unknownBeacon) }
        let carrierMessageId = "ack-" + UUID().uuidString.lowercased()
        guard let identity = await identityProvider(),
              let ciphertext = PopopxMeshReverseCrypto.seal(
                  messageId: carrierMessageId,
                  beaconId: beacon.beaconId,
                  text: ackText,
                  sender: identity,
                  islandPublicKey: beacon.islandPublicKey
              ),
              let carrier = PopopxMeshReverseCarrier(
                  beaconId: beacon.beaconId,
                  messageId: carrierMessageId,
                  ciphertext: ciphertext
              ),
              let carrierText = carrier.encodedText()
        else { return .failure(.cryptoFailed) }
        let plan = PopopxMeshBridgeAckForwardPlan(
            beaconId: beacon.beaconId,
            ackedMessageId: ack.ackedMessageId,
            islandMeshPublicKeyHex: beacon.islandMeshPublicKeyHex,
            carrierText: carrierText,
            hopTTL: PopopxMeshReverseLimits.reverseHopTTL,
            expiresAtMs: beacon.expiresAtMs
        )
        guard await cleanup(smpRow, .cidmInternal) else {
            return .failure(.cleanupFailed)
        }
        guard await forwardBridgeAck(plan) else {
            return .failure(.deliveryFailed)
        }
        removeForwardedUplift(ack.ackedMessageId)
        return .success(plan)
    }

    private func removeForwardedUplift(_ messageId: String) {
        forwardedUplifts.removeValue(forKey: messageId)
        if let index = forwardedUpliftOrder.firstIndex(of: messageId) {
            forwardedUpliftOrder.remove(at: index)
        }
    }
}

public struct PopopxMeshReverseDualSendPlan: Hashable, Sendable {
    public let messageId: String
    public let contactId: Int64
    public let normalText: String
    public let beaconId: String
    public let beacon: PopopxMeshReplyBeacon
    public let reverseCarrierText: String
    public let reverseHeader: PopopxMeshSMPDeliveryHeader
}

public actor PopopxMeshReverseRemoteResponder {
    private let identityProvider: @Sendable () async -> PopopxMeshIdentity?
    private let nowProvider: @Sendable () -> Date
    public let cache: PopopxMeshReverseReplyBeaconCache
    public let tracker: PopopxMeshReverseDeliveryTracker

    public init(
        identityProvider: @escaping @Sendable () async -> PopopxMeshIdentity?,
        now: @escaping @Sendable () -> Date = { Date() },
        cache: PopopxMeshReverseReplyBeaconCache? = nil,
        tracker: PopopxMeshReverseDeliveryTracker? = nil
    ) {
        self.identityProvider = identityProvider
        self.nowProvider = now
        self.cache = cache ?? PopopxMeshReverseReplyBeaconCache(now: now)
        self.tracker = tracker ?? PopopxMeshReverseDeliveryTracker(now: now)
    }

    @discardableResult
    public func cacheBeacon(
        _ beacon: PopopxMeshReplyBeacon,
        contactId: Int64,
        senderMeshPublicKeyHex: String? = nil,
        now: Date? = nil
    ) async -> Bool {
        await cache.store(
            beacon,
            contactId: contactId,
            senderMeshPublicKeyHex: senderMeshPublicKeyHex,
            now: now ?? nowProvider()
        )
    }

    public func activeBeacon(contactId: Int64, now: Date? = nil) async -> PopopxMeshReplyBeacon? {
        await cache.activeBeacon(contactId: contactId, now: now ?? nowProvider())
    }

    public func activeBeaconSenderMeshPublicKeyHex(contactId: Int64, now: Date? = nil) async -> String? {
        await cache.activeSenderMeshPublicKeyHex(contactId: contactId, now: now ?? nowProvider())
    }

    public func prepareReply(
        contactId: Int64,
        messageId: String,
        text: String,
        now: Date? = nil
    ) async -> PopopxMeshReverseDualSendPlan? {
        let nowDate = now ?? nowProvider()
        let trimmedId = PopopxMeshReverseCodec.validMessageId(messageId) ?? messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedId.isEmpty, trimmedId.utf8.count <= PopopxMeshReverseLimits.maxMessageIdBytes,
              text.utf8.count <= PopopxMeshReverseLimits.maxPlaintextBytes
        else { return nil }
        guard let beacon = await cache.activeBeacon(contactId: contactId, now: nowDate),
              let islandPublicKey = beacon.islandPublicKey,
              let header = beacon.deliveryHeader,
              let identity = await identityProvider()
        else { return nil }
        guard let ciphertext = PopopxMeshReverseCrypto.seal(
            messageId: trimmedId,
            beaconId: beacon.beaconId,
            text: text,
            sender: identity,
            islandPublicKey: islandPublicKey
        ),
        let carrier = PopopxMeshReverseCarrier(
            beaconId: beacon.beaconId,
            messageId: trimmedId,
            packetId: trimmedId,
            ciphertext: ciphertext
        ),
        let carrierText = carrier.encodedText()
        else { return nil }
        await tracker.recordOutbound(
            contactId: contactId,
            messageId: trimmedId,
            packetId: trimmedId,
            beaconId: beacon.beaconId,
            carrierText: carrierText,
            now: nowDate
        )
        return PopopxMeshReverseDualSendPlan(
            messageId: trimmedId,
            contactId: contactId,
            normalText: text,
            beaconId: beacon.beaconId,
            beacon: beacon,
            reverseCarrierText: carrierText,
            reverseHeader: header
        )
    }

    public func markAckDelivered(_ ack: PopopxMeshReverseAck, now: Date? = nil) async -> Bool {
        await tracker.markOutboundDelivered(
            messageId: ack.messageId,
            beaconId: ack.beaconId,
            now: now
        )
    }

    public func cancelOutbound(messageId: String, beaconId: String) async {
        await tracker.removeOutbound(messageId: messageId, beaconId: beaconId)
    }

    public func pendingOutbound(messageId: String, beaconId: String) async -> PopopxMeshReversePendingOutbound? {
        await tracker.pendingOutbound(messageId: messageId, beaconId: beaconId)
    }
}

public struct PopopxMeshReverseInboxStore: Sendable {
    public static let fileName = "reverse_inbox.json"
    public static let schemaVersion = 1
    public static let defaultMaxCount = 512

    private struct Stored: Codable {
        var schemaVersion: Int
        var messages: [PopopxMeshReverseReceivedMessage]
    }

    public let fileURL: URL
    public let maxCount: Int

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory().appendingPathComponent(PopopxMeshReverseInboxStore.fileName),
        maxCount: Int = PopopxMeshReverseInboxStore.defaultMaxCount
    ) {
        self.fileURL = fileURL
        self.maxCount = max(1, maxCount)
    }

    @discardableResult
    public func append(_ message: PopopxMeshReverseReceivedMessage) throws -> Bool {
        var stored = readStored()
        if stored.messages.contains(where: { $0.messageId == message.messageId }) {
            return false
        }
        stored.messages.append(message)
        if stored.messages.count > maxCount {
            stored.messages.removeFirst(stored.messages.count - maxCount)
        }
        try write(stored)
        return true
    }

    public func messages() throws -> [PopopxMeshReverseReceivedMessage] {
        readStored().messages
    }

    public func message(messageId: String) -> PopopxMeshReverseReceivedMessage? {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return nil }
        return readStored().messages.first { Self.key($0.messageId) == key }
    }

    public func message(matchingId rawId: String) -> PopopxMeshReverseReceivedMessage? {
        let key = Self.key(rawId)
        guard !key.isEmpty else { return nil }
        return readStored().messages.first {
            Self.key($0.messageId) == key || Self.key($0.sharedMsgId ?? "") == key
        }
    }

    @discardableResult
    public func setSharedMsgId(messageId: String, sharedMsgId: String) throws -> Bool {
        let key = Self.key(messageId)
        let shared = sharedMsgId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty, !shared.isEmpty else { return false }
        var stored = readStored()
        guard let index = stored.messages.firstIndex(where: { Self.key($0.messageId) == key })
        else { return false }
        guard stored.messages[index].sharedMsgId != shared else { return false }
        stored.messages[index] = stored.messages[index].withSharedMsgId(shared)
        try write(stored)
        return true
    }

    public func contains(messageId: String) -> Bool {
        message(messageId: messageId) != nil
    }

    /// Records that the user has seen the synthetic entry, matching either the carrier's router UUID
    /// or the stamped wire id. Returns false when no entry matches or its state was already the same.
    @discardableResult
    public func setRead(matchingId rawId: String, read: Bool = true) throws -> Bool {
        let key = Self.key(rawId)
        guard !key.isEmpty else { return false }
        var stored = readStored()
        guard let index = stored.messages.firstIndex(where: {
            Self.key($0.messageId) == key || Self.key($0.sharedMsgId ?? "") == key
        }) else { return false }
        guard stored.messages[index].read != read else { return false }
        stored.messages[index] = stored.messages[index].withRead(read)
        try write(stored)
        return true
    }

    @discardableResult
    public func remove(messageId: String) throws -> Bool {
        let key = Self.key(messageId)
        guard !key.isEmpty else { return false }
        var stored = readStored()
        let before = stored.messages.count
        stored.messages.removeAll { Self.key($0.messageId) == key }
        guard stored.messages.count != before else { return false }
        try write(stored)
        return true
    }

    static func key(_ messageId: String) -> String {
        messageId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private func readStored() -> Stored {
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else { return Stored(schemaVersion: Self.schemaVersion, messages: []) }
        return stored
    }

    private func write(_ stored: Stored) throws {
        do {
            try PopopxMeshFileStore.write(stored, to: fileURL)
        } catch {
            let data = try JSONEncoder.sortedKeys.encode(stored)
            try FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try data.write(to: fileURL, options: [.atomic])
        }
    }
}

private extension JSONEncoder {
    static var sortedKeys: JSONEncoder {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return encoder
    }
}
