//
//  PopopxSendPipelineLog.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Structured fields for the three acknowledgement layers of one outbound message. One `wire_id`
//  ties every line together so a device log can be read without guessing which timestamp means what:
//
//    wire_id              the core-minted `itemSharedMsgId` carried on the SMP wire (fallback: the
//                         router's own message id)
//    early_ble_at         the host's early shared-id callback dispatched the near-field BLE companion
//    smp_local_settle_at  the local `sendTextOverSMP` call returned — explicitly NOT a remote
//                         server acknowledgement (`smp_local_settle_source=local_sendTextOverSMP_return`,
//                         `smp_local_settle_is_remote_ack=0`)
//    remote_server_ack_at the core row independently reached `.sndSent` / `.sndRcvd`
//    ble_peer_ack_at      the peer's `BLE_ACK:<wire_id>` reached this device
//

import Foundation

public enum PopopxSendPipelineLog {
    public static let wireIDKey = "wire_id"
    public static let routerIDKey = "router_id"
    public static let earlyBLEAtKey = "early_ble_at"
    public static let smpLocalSettleAtKey = "smp_local_settle_at"
    public static let smpLocalSettleSourceKey = "smp_local_settle_source"
    public static let smpLocalSettleIsRemoteAckKey = "smp_local_settle_is_remote_ack"
    public static let remoteServerConfirmedKey = "remote_server_confirmed"
    public static let remoteServerAckAtKey = "remote_server_ack_at"
    public static let blePeerAckAtKey = "ble_peer_ack_at"

    /// The value pinned next to `smp_local_settle_at` so no reader can mistake a local
    /// `sendTextOverSMP` return for a remote server confirmation.
    public static let smpLocalSettleSource = "local_sendTextOverSMP_return"

    /// Missing timestamps render as `-` so absence is explicit and grep-friendly.
    public static let missingValue = "-"

    public static func timestamp(_ date: Date?) -> String {
        guard let date else { return missingValue }
        // A fresh formatter per call keeps this pure and Sendable under strict concurrency.
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter.string(from: date)
    }
}

public enum PopopxSendPipelineStage: String, Hashable, Sendable {
    case earlyBLE = "early_ble"
    case smpLocalSettle = "smp_local_settle"
    case remoteServerAck = "remote_server_ack"
    case blePeerAck = "ble_peer_ack"
}

public struct PopopxSendPipelineFields: Hashable, Sendable {
    public var wireId: String
    public var routerId: String?
    public var earlyBLEAt: Date?
    public var smpLocalSettleAt: Date?
    public var remoteServerAckAt: Date?
    public var blePeerAckAt: Date?

    public init(
        wireId: String,
        routerId: String? = nil,
        earlyBLEAt: Date? = nil,
        smpLocalSettleAt: Date? = nil,
        remoteServerAckAt: Date? = nil,
        blePeerAckAt: Date? = nil
    ) {
        self.wireId = wireId
        self.routerId = routerId
        self.earlyBLEAt = earlyBLEAt
        self.smpLocalSettleAt = smpLocalSettleAt
        self.remoteServerAckAt = remoteServerAckAt
        self.blePeerAckAt = blePeerAckAt
    }

    /// Every structured field, including the not-yet-observed ones as `-`.
    public var structuredFields: String {
        let settleSource = smpLocalSettleAt == nil
            ? PopopxSendPipelineLog.missingValue
            : PopopxSendPipelineLog.smpLocalSettleSource
        return [
            "\(PopopxSendPipelineLog.wireIDKey)=\(wireId)",
            "\(PopopxSendPipelineLog.routerIDKey)=\(routerId ?? PopopxSendPipelineLog.missingValue)",
            "\(PopopxSendPipelineLog.earlyBLEAtKey)=\(PopopxSendPipelineLog.timestamp(earlyBLEAt))",
            "\(PopopxSendPipelineLog.smpLocalSettleAtKey)=\(PopopxSendPipelineLog.timestamp(smpLocalSettleAt))",
            "\(PopopxSendPipelineLog.smpLocalSettleSourceKey)=\(settleSource)",
            "\(PopopxSendPipelineLog.smpLocalSettleIsRemoteAckKey)=0",
            "\(PopopxSendPipelineLog.remoteServerConfirmedKey)=\(remoteServerAckAt == nil ? 0 : 1)",
            "\(PopopxSendPipelineLog.remoteServerAckAtKey)=\(PopopxSendPipelineLog.timestamp(remoteServerAckAt))",
            "\(PopopxSendPipelineLog.blePeerAckAtKey)=\(PopopxSendPipelineLog.timestamp(blePeerAckAt))",
        ].joined(separator: " ")
    }

    public func line(stage: PopopxSendPipelineStage, detail: String = "") -> String {
        var parts = [
            "PopopxSendPipelineLog send_pipeline",
            "stage=\(stage.rawValue)",
            structuredFields,
        ]
        if !detail.isEmpty { parts.append(detail) }
        return parts.joined(separator: " ")
    }
}
