//
//  PopopxMeshEvents.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The only surface the mesh exposes to the POPOPX app: a value-type event stream. Nothing in
//  here imports the app, so the app-side layers (banner, router, timeline) are consumers, never
//  dependencies.
//

import Foundation

// MARK: - Radio state

public enum PopopxBluetoothState: Hashable, Sendable {
    case unknown
    case resetting
    case unsupported
    case unauthorized
    case poweredOff
    case poweredOn

    public var isUsable: Bool { self == .poweredOn }
}

extension PopopxBluetoothState {
    /// CoreBluetooth hands a brand-new manager `.unsupported` or `.unknown` while the Bluetooth
    /// permission alert is still on screen (`CBManager.authorization == .notDetermined`) and only
    /// reports the real tier once the user answers. UI that can read the authorization status passes
    /// that fact here so the waiting window is not shown as "this device has no Bluetooth" or
    /// "Bluetooth unavailable"; a settled answer keeps those states meaning what they say.
    public func isAwaitingPermission(permissionNotDetermined: Bool) -> Bool {
        permissionNotDetermined && (self == .unsupported || self == .unknown)
    }
}

// MARK: - Peers

public struct PopopxMeshPeer: Hashable, Sendable {
    public let peerID: PopopxMeshPeerID
    /// The X25519 public key, once an announce or a Noise handshake has revealed it. `peerID`
    /// alone is not enough to build a session.
    public var meshPublicKey: Data?
    public var nickname: String?
    /// Hops away, measured as (origin TTL - received TTL); 0 when this radio holds the link.
    public var hopCount: Int
    public var lastSeenAt: Date
    public var rssi: Int8?
    /// True when a link of ours carries the peer, false when a neighbour relays for it.
    public var isDirect: Bool
}

// MARK: - Traffic

/// Optional SMP bridge attachment inside an envelope: the opaque target header and the ciphertext
/// that may be handed to the Internet bridge. The bridge node never reads the body plaintext.
public struct PopopxMeshSMPBridgeAttachment: Codable, Hashable, Sendable {
    public let smpHeader: PopopxMeshSMPDeliveryHeader
    public let ciphertext: Data
    public let payloadKind: PopopxMeshBridgePayloadKind
    /// Canonical hex mesh fingerprint of the intended recipient, when known. Lets a bridge that has
    /// never added the recipient forward it without resolving a friend contact first.
    public let recipientMeshFingerprint: String?
    /// Sender-minted wire message id. The remote side stores it next to its own copy so the later
    /// SMP main-copy reconcile is a keyed lookup instead of a body match.
    public let sharedMsgId: String?

    enum CodingKeys: String, CodingKey {
        case smpHeader = "smp_header"
        case ciphertext
        case payloadKind = "payload_kind"
        case recipientMeshFingerprint = "recipient_mesh_fp"
        case sharedMsgId = "shared_msg_id"
    }

    public init(
        smpHeader: PopopxMeshSMPDeliveryHeader,
        ciphertext: Data,
        payloadKind: PopopxMeshBridgePayloadKind = .text,
        recipientMeshFingerprint: String? = nil,
        sharedMsgId: String? = nil
    ) {
        self.smpHeader = smpHeader
        self.ciphertext = ciphertext
        self.payloadKind = payloadKind
        self.recipientMeshFingerprint = recipientMeshFingerprint
        self.sharedMsgId = sharedMsgId
    }
}

public struct PopopxMeshEnvelope: Codable, Hashable, Sendable {
    public enum Kind: String, Codable, Sendable {
        case text
        case control
    }

    /// Globally unique message id, minted by the sender and reused verbatim if the router later
    /// re-sends the same text over SMP. Every dedup and ACK in the system keys on this value.
    public let id: String
    public let sentAt: UInt64
    public let kind: Kind
    /// For `.control`, the frame text, e.g. `SYS_POPOPX_REQ:popopx:/contact#…`.
    public let body: String
    /// Multi-hop budget carried in the opaque envelope. Defaults to the protocol constant (5) and
    /// is ceiling-checked against `maxHopTTL` (7) on receipt.
    public let hopTTL: Int
    /// Wire packet id used by the sliding-window LRU dedup table. Legacy envelopes default it to `id`.
    public let packetID: String
    /// When true the message must never be bridged to the public Internet.
    public let localMeshOnly: Bool
    /// Optional SMP delivery attachment for the Mesh-to-Internet bridge.
    public let smpBridge: PopopxMeshSMPBridgeAttachment?

    enum CodingKeys: String, CodingKey {
        case id
        case sentAt
        case kind
        case body
        case hopTTL = "hop_ttl"
        case packetID = "packet_id"
        case localMeshOnly = "local_mesh_only"
        case smpBridge = "smp_bridge"
    }

    public init(
        id: String,
        sentAt: UInt64 = PopopxMeshPacket.nowMillis,
        kind: PopopxMeshEnvelope.Kind,
        body: String,
        hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL,
        packetID: String? = nil,
        localMeshOnly: Bool = false,
        smpBridge: PopopxMeshSMPBridgeAttachment? = nil
    ) {
        self.id = id
        self.sentAt = sentAt
        self.kind = kind
        self.body = body
        self.hopTTL = hopTTL
        self.packetID = packetID ?? id
        self.localMeshOnly = localMeshOnly
        self.smpBridge = smpBridge
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        sentAt = try container.decodeIfPresent(UInt64.self, forKey: .sentAt) ?? PopopxMeshPacket.nowMillis
        kind = try container.decode(Kind.self, forKey: .kind)
        body = try container.decode(String.self, forKey: .body)
        hopTTL = try container.decodeIfPresent(Int.self, forKey: .hopTTL) ?? PopopxMeshHopPolicy.defaultHopTTL
        packetID = try container.decodeIfPresent(String.self, forKey: .packetID) ?? id
        localMeshOnly = try container.decodeIfPresent(Bool.self, forKey: .localMeshOnly) ?? false
        smpBridge = try container.decodeIfPresent(PopopxMeshSMPBridgeAttachment.self, forKey: .smpBridge)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(id, forKey: .id)
        try container.encode(sentAt, forKey: .sentAt)
        try container.encode(kind, forKey: .kind)
        try container.encode(body, forKey: .body)
        // Defaults are omitted so legacy-sized envelopes (e.g. BLE_ACK) keep their wire size and do
        // not start fragmenting on small-MTU links; decoders restore the same defaults.
        if hopTTL != PopopxMeshHopPolicy.defaultHopTTL {
            try container.encode(hopTTL, forKey: .hopTTL)
        }
        if packetID != id {
            try container.encode(packetID, forKey: .packetID)
        }
        if localMeshOnly { try container.encode(true, forKey: .localMeshOnly) }
        if let smpBridge { try container.encode(smpBridge, forKey: .smpBridge) }
    }

    public var controlFrame: PopopxMeshControlFrame? {
        kind == .control ? PopopxMeshControlFrame(body) : nil
    }

    public func withTransport(hopTTL: Int, packetID: String? = nil) -> PopopxMeshEnvelope {
        PopopxMeshEnvelope(
            id: id,
            sentAt: sentAt,
            kind: kind,
            body: body,
            hopTTL: hopTTL,
            packetID: packetID ?? self.packetID,
            localMeshOnly: localMeshOnly,
            smpBridge: smpBridge
        )
    }

    public static func text(
        id: String,
        body: String,
        hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL,
        packetID: String? = nil,
        localMeshOnly: Bool = false,
        smpBridge: PopopxMeshSMPBridgeAttachment? = nil
    ) -> PopopxMeshEnvelope {
        PopopxMeshEnvelope(
            id: id,
            kind: .text,
            body: body,
            hopTTL: hopTTL,
            packetID: packetID,
            localMeshOnly: localMeshOnly,
            smpBridge: smpBridge
        )
    }

    public static func control(id: String, frame: PopopxMeshControlFrame) -> PopopxMeshEnvelope {
        PopopxMeshEnvelope(id: id, kind: .control, body: frame.text)
    }
}

public struct PopopxMeshInbound: Hashable, Sendable {
    public let messageId: String
    public let sender: PopopxMeshPeerID
    /// Nil until a handshake ties the 8-byte wire id to a public key.
    public let senderMeshPublicKey: Data?
    /// Nil for a broadcast.
    public let recipient: PopopxMeshPeerID?
    public let hopCount: Int
    public let isBroadcast: Bool
    public let receivedAt: Date
    public let body: PopopxMeshBody

    public var controlFrame: PopopxMeshControlFrame? {
        if case let .control(frame) = body { frame } else { nil }
    }
}

public enum PopopxMeshBody: Hashable, Sendable {
    case text(String)
    case control(PopopxMeshControlFrame)
    case binary(Data)
}

// MARK: - Events

public enum PopopxMeshSendFailure: Hashable, Sendable {
    case noLinkToPeer
    case linkDropped
    case ttlExhausted
    case oversized(payloadBytes: Int, limitBytes: Int)
    case noSessionWithPeer
    case radioUnavailable(PopopxBluetoothState)
    /// Not a loss: the mesh is up and the radio is usable, and this device's own send is held in
    /// `PopopxMeshPendingForwardQueue` for the next link that can carry it. `queued` is how many are
    /// waiting, because the honest answer to "did my message go?" is a number the UI can show rather
    /// than a retry the user cannot see.
    case pendingForward(queued: Int)
}

public enum PopopxMeshEvent: Sendable {
    case bluetoothState(PopopxBluetoothState)
    case peerAppeared(PopopxMeshPeer)
    case peerDisappeared(PopopxMeshPeerID)
    case inbound(PopopxMeshInbound)
    /// The mesh could not put a message on the radio at all. Distinct from a Bluetooth ACK
    /// timeout, which module 4 owns: this is "never left the device".
    case sendFailed(messageId: String, peer: PopopxMeshPeerID?, reason: PopopxMeshSendFailure)
    /// A bridge node answered a source's bridgeable envelope: accepted (delivered to the target SMP
    /// queue) or refused with a machine-readable reason.
    case bridgedAck(PopopxMeshBridgedAck)
}

// MARK: - Fan-out

/// One publisher, many consumers. The engine publishes; the pairing manager, the health monitor
/// and (in phase 2) the router subscribe. A subscriber that stops iterating its stream is
/// removed when its continuation finishes, so a leaked subscription cannot stall the mesh.
public actor PopopxMeshEventHub {
    public static let shared = PopopxMeshEventHub()

    private var subscriptions: [UUID: AsyncStream<PopopxMeshEvent>.Continuation] = [:]

    public init() {}

    public func subscribe(bufferingPolicy: AsyncStream<PopopxMeshEvent>.Continuation.BufferingPolicy = .unbounded)
        -> AsyncStream<PopopxMeshEvent>
    {
        let id = UUID()
        let (stream, continuation) = AsyncStream<PopopxMeshEvent>.makeStream(bufferingPolicy: bufferingPolicy)
        continuation.onTermination = { [weak self] _ in
            Task { await self?.unsubscribe(id) }
        }
        subscriptions[id] = continuation
        return stream
    }

    public func unsubscribe(_ id: UUID) {
        subscriptions[id]?.finish()
        subscriptions[id] = nil
    }

    public func publish(_ event: PopopxMeshEvent) {
        for continuation in subscriptions.values {
            continuation.yield(event)
        }
    }

    public var subscriberCount: Int { subscriptions.count }
}
