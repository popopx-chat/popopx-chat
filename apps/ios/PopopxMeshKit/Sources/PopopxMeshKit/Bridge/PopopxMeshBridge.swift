//
//  PopopxMeshBridge.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The Mesh-to-Internet bridge seam. An online device that receives a small opaque mesh envelope
//  carrying a valid SMP delivery header (and no `local_mesh_only` flag) may hand that opaque
//  ciphertext to the target SMP queue and return a lightweight `bridged_ack` to the BLE source.
//  This file owns the wire shapes, limits and the policy service; the radio and SMP queue are
//  injected seams, so the decision table is testable without a socket.
//

import Foundation

public enum PopopxMeshBridgeLimits {
    public static let maxCiphertextBytes = 2_048
    public static let maxMessageIdBytes = 128
    public static let maxPacketIdBytes = 128
    public static let maxHeaderFieldBytes = 512
    public static let maxDeliveriesPerWindow = 20
    public static let rateWindow: TimeInterval = 60
    public static let maxRememberedDeliveries = 512
}

public enum PopopxMeshBridgePayloadKind: String, Codable, Hashable, Sendable {
    case text
    case control
    case binary
    case file
    case media

    /// Only small chat text and control signalling may cross the bridge. Files and media streams
    /// are refused before the deliverer is ever consulted.
    public var isSmallPayload: Bool {
        self == .text || self == .control
    }
}

public enum PopopxMeshBridgeError: Error, Hashable, Sendable {
    case disabled
    case offline
    case localMeshOnly
    case invalidEnvelope
    case invalidDeliveryHeader
    case unsupportedPayload
    case oversizedCiphertext(limit: Int)
    case rateLimited
    case deliveryUnavailable
    case deliveryRejected(code: String?)

    public var code: String {
        switch self {
        case .disabled: return "bridge_disabled"
        case .offline: return "bridge_offline"
        case .localMeshOnly: return "local_mesh_only"
        case .invalidEnvelope: return "invalid_bridge_envelope"
        case .invalidDeliveryHeader: return "invalid_delivery_header"
        case .unsupportedPayload: return "unsupported_payload"
        case .oversizedCiphertext: return "oversized_ciphertext"
        case .rateLimited: return "bridge_rate_limited"
        case .deliveryUnavailable: return "delivery_unavailable"
        case let .deliveryRejected(code): return code ?? "delivery_rejected"
        }
    }
}

/// The minimal SMP delivery header a bridgeable envelope carries. It names the relay and the target
/// queue/key; the bridge never inspects or decrypts the ciphertext beside it.
public struct PopopxMeshSMPDeliveryHeader: Codable, Hashable, Sendable {
    public let relayAddress: String
    public let recipientKey: String
    public let queueID: String?

    enum CodingKeys: String, CodingKey {
        case relayAddress = "relay_address"
        case recipientKey = "recipient_key"
        case queueID = "queue_id"
    }

    public init(relayAddress: String, recipientKey: String, queueID: String? = nil) {
        self.relayAddress = relayAddress
        self.recipientKey = recipientKey
        self.queueID = queueID
    }

    public var isValid: Bool {
        let relay = relayAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        guard relay.hasPrefix("smp://"), relay.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes,
              relay.utf8.count > "smp://".utf8.count
        else { return false }
        let key = recipientKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty, key.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes else { return false }
        if let queueID {
            let trimmed = queueID.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, trimmed.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes else {
                return false
            }
        }
        return true
    }
}

public struct PopopxMeshBridgeEnvelope: Codable, Hashable, Sendable {
    public let messageId: String
    public let packetId: String
    public let smpHeader: PopopxMeshSMPDeliveryHeader
    public let ciphertext: Data
    public let payloadKind: PopopxMeshBridgePayloadKind
    public let localMeshOnly: Bool
    public let hopTTL: Int
    /// Canonical hex mesh fingerprint of the intended recipient, carried end-to-end so a stranger
    /// bridge can forward without a local friend contact. Nil for legacy peers.
    public let recipientMeshFingerprint: String?
    /// Sender-minted wire message id, carried end-to-end so the remote side can persist it next to
    /// its copy. Nil for legacy peers.
    public let sharedMsgId: String?

    enum CodingKeys: String, CodingKey {
        case messageId = "message_id"
        case packetId = "packet_id"
        case smpHeader = "smp_header"
        case ciphertext
        case payloadKind = "payload_kind"
        case localMeshOnly = "local_mesh_only"
        case hopTTL = "hop_ttl"
        case recipientMeshFingerprint = "recipient_mesh_fp"
        case sharedMsgId = "shared_msg_id"
    }

    public init(
        messageId: String,
        packetId: String,
        smpHeader: PopopxMeshSMPDeliveryHeader,
        ciphertext: Data,
        payloadKind: PopopxMeshBridgePayloadKind = .text,
        localMeshOnly: Bool = false,
        hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL,
        recipientMeshFingerprint: String? = nil,
        sharedMsgId: String? = nil
    ) {
        self.messageId = messageId
        self.packetId = packetId
        self.smpHeader = smpHeader
        self.ciphertext = ciphertext
        self.payloadKind = payloadKind
        self.localMeshOnly = localMeshOnly
        self.hopTTL = hopTTL
        self.recipientMeshFingerprint = recipientMeshFingerprint
        self.sharedMsgId = sharedMsgId
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        messageId = try container.decode(String.self, forKey: .messageId)
        packetId = try container.decodeIfPresent(String.self, forKey: .packetId) ?? messageId
        smpHeader = try container.decode(PopopxMeshSMPDeliveryHeader.self, forKey: .smpHeader)
        ciphertext = try container.decode(Data.self, forKey: .ciphertext)
        payloadKind = try container.decodeIfPresent(PopopxMeshBridgePayloadKind.self, forKey: .payloadKind) ?? .text
        localMeshOnly = try container.decodeIfPresent(Bool.self, forKey: .localMeshOnly) ?? false
        hopTTL = try container.decodeIfPresent(Int.self, forKey: .hopTTL) ?? PopopxMeshHopPolicy.defaultHopTTL
        recipientMeshFingerprint = try container.decodeIfPresent(String.self, forKey: .recipientMeshFingerprint)
        sharedMsgId = try container.decodeIfPresent(String.self, forKey: .sharedMsgId)
    }
}

public struct PopopxMeshBridgedAck: Codable, Hashable, Sendable {
    public let messageId: String
    public let packetId: String?
    public let accepted: Bool
    public let relayReference: String?
    public let reason: String?

    enum CodingKeys: String, CodingKey {
        case messageId = "message_id"
        case packetId = "packet_id"
        case accepted
        case relayReference = "relay_reference"
        case reason
    }

    public init(
        messageId: String,
        packetId: String? = nil,
        accepted: Bool,
        relayReference: String? = nil,
        reason: String? = nil
    ) {
        self.messageId = messageId
        self.packetId = packetId
        self.accepted = accepted
        self.relayReference = relayReference
        self.reason = reason
    }
}

public struct PopopxSMPBridgeReceipt: Hashable, Sendable {
    public let relayReference: String
    public let acceptedAt: Date

    public init(relayReference: String, acceptedAt: Date = .now) {
        self.relayReference = relayReference
        self.acceptedAt = acceptedAt
    }
}

/// The only thing the bridge needs from the Internet side: put this opaque ciphertext into its
/// target SMP queue. Production adapts the app's SMP send path; tests use a fake.
public protocol PopopxSMPBridgeDelivering: Sendable {
    func deliverBridgeEnvelope(
        _ envelope: PopopxMeshBridgeEnvelope
    ) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError>
}

public enum PopopxMeshBridgeCodec {
    public static func encode(_ envelope: PopopxMeshBridgeEnvelope) -> Data? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return try? encoder.encode(envelope)
    }

    public static func decode(_ data: Data) -> PopopxMeshBridgeEnvelope? {
        guard data.count <= 64 * 1024 else { return nil }
        return try? JSONDecoder().decode(PopopxMeshBridgeEnvelope.self, from: data)
    }
}

/// Policy gate around the SMP deliverer. Injected providers make the online switch, bridge opt-in,
/// clock and delivery fakeable without a network or socket.
public actor PopopxMeshBridgeService {
    private let enabledProvider: @Sendable () -> Bool
    private var onlineProvider: @Sendable () async -> Bool
    private let nowProvider: @Sendable () -> Date
    private let limits: PopopxMeshBridgeLimits.Type
    private var deliverer: (any PopopxSMPBridgeDelivering)?
    private var deliveryTimestamps: [String: [Date]] = [:]
    private var deliveredAcks: [String: PopopxMeshBridgedAck] = [:]
    private var deliveredOrder: [String] = []

    public init(
        enabledProvider: @escaping @Sendable () -> Bool = { PopopxMeshAdvancedSettings.allowAnonymousBridge() },
        onlineProvider: @escaping @Sendable () async -> Bool,
        deliverer: (any PopopxSMPBridgeDelivering)? = nil,
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.enabledProvider = enabledProvider
        self.onlineProvider = onlineProvider
        self.deliverer = deliverer
        self.nowProvider = now
        self.limits = PopopxMeshBridgeLimits.self
    }

    public func setDeliverer(_ deliverer: (any PopopxSMPBridgeDelivering)?) {
        self.deliverer = deliverer
    }

    public func setOnlineProvider(_ provider: @escaping @Sendable () async -> Bool) {
        onlineProvider = provider
    }

    public func currentDeliverer() -> (any PopopxSMPBridgeDelivering)? { deliverer }

    public func resetRateLimits() {
        deliveryTimestamps.removeAll()
    }

    public func handle(
        envelope: PopopxMeshBridgeEnvelope,
        sourceMeshPublicKeyHex: String?,
        now explicitNow: Date? = nil
    ) async -> Result<PopopxMeshBridgedAck, PopopxMeshBridgeError> {
        let now = explicitNow ?? nowProvider()

        guard enabledProvider() else {
            await record(.failure(.disabled))
            return .failure(.disabled)
        }
        guard await onlineProvider() else {
            await record(.failure(.offline))
            return .failure(.offline)
        }
        guard !envelope.localMeshOnly else {
            await record(.failure(.localMeshOnly))
            return .failure(.localMeshOnly)
        }
        guard envelope.payloadKind.isSmallPayload else {
            await record(.failure(.unsupportedPayload))
            return .failure(.unsupportedPayload)
        }
        guard Self.validId(envelope.messageId, limit: limits.maxMessageIdBytes),
              Self.validId(envelope.packetId, limit: limits.maxPacketIdBytes),
              PopopxMeshHopPolicy.isValid(envelope.hopTTL)
        else {
            await record(.failure(.invalidEnvelope))
            return .failure(.invalidEnvelope)
        }
        guard envelope.smpHeader.isValid else {
            await record(.failure(.invalidDeliveryHeader))
            return .failure(.invalidDeliveryHeader)
        }
        guard !envelope.ciphertext.isEmpty else {
            await record(.failure(.invalidEnvelope))
            return .failure(.invalidEnvelope)
        }
        guard envelope.ciphertext.count <= limits.maxCiphertextBytes else {
            await record(.failure(.oversizedCiphertext(limit: limits.maxCiphertextBytes)))
            return .failure(.oversizedCiphertext(limit: limits.maxCiphertextBytes))
        }
        if let existing = deliveredAcks[envelope.packetId] {
            return .success(existing)
        }
        let source = sourceMeshPublicKeyHex?.lowercased() ?? "unknown"
        guard allowDelivery(from: source, now: now) else {
            await record(.failure(.rateLimited))
            return .failure(.rateLimited)
        }
        guard let deliverer else {
            await record(.failure(.deliveryUnavailable))
            return .failure(.deliveryUnavailable)
        }
        switch await deliverer.deliverBridgeEnvelope(envelope) {
        case let .success(receipt):
            let ack = PopopxMeshBridgedAck(
                messageId: envelope.messageId,
                packetId: envelope.packetId,
                accepted: true,
                relayReference: receipt.relayReference
            )
            remember(ack, packetId: envelope.packetId)
            await record(.success(ack))
            return .success(ack)
        case let .failure(error):
            await record(.failure(error))
            return .failure(error)
        }
    }

    private func allowDelivery(from source: String, now: Date) -> Bool {
        let windowStart = now.addingTimeInterval(-limits.rateWindow)
        var stamps = (deliveryTimestamps[source] ?? []).filter { $0 >= windowStart }
        guard stamps.count < limits.maxDeliveriesPerWindow else {
            deliveryTimestamps[source] = stamps
            return false
        }
        stamps.append(now)
        deliveryTimestamps[source] = stamps
        return true
    }

    private func remember(_ ack: PopopxMeshBridgedAck, packetId: String) {
        deliveredAcks[packetId] = ack
        deliveredOrder.append(packetId)
        while deliveredOrder.count > limits.maxRememberedDeliveries {
            let oldest = deliveredOrder.removeFirst()
            deliveredAcks.removeValue(forKey: oldest)
        }
    }

    private func record(_ result: Result<PopopxMeshBridgedAck, PopopxMeshBridgeError>) async {
        switch result {
        case .success:
            await PopopxMeshSecurityRiskCounters.shared.recordBridgeAccepted()
        case .failure:
            await PopopxMeshSecurityRiskCounters.shared.recordBridgeRejected()
        }
    }

    private static func validId(_ id: String, limit: Int) -> Bool {
        let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
        return !trimmed.isEmpty && trimmed.utf8.count <= limit
    }
}
