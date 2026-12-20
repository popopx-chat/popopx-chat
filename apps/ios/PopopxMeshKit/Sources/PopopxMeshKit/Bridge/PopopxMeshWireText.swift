//
//  PopopxMeshWireText.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Bridge and reverse-bearer traffic travels over the ordinary SMP text channel as a single
//  token-prefixed message. A row that still carries one of these prefixes is protocol payload that no
//  layer decoded (wrong key, disabled bridge, older build), so it must never surface as a chat bubble,
//  a conversation preview or a notification.
//

import Foundation

public enum PopopxMeshWireText {
    /// The carrier prefixes, read from the wire types themselves so a renamed prefix moves this filter
    /// with it instead of leaving undecoded traffic visible.
    public static let carrierPrefixes: [String] = [
        PopopxMeshBridgeCarrier.wirePrefix,
        PopopxMeshBridgeDeliveryAck.wirePrefix,
        PopopxMeshReverseBeaconRegistration.wirePrefix,
        PopopxMeshReverseBeaconGrant.wirePrefix,
        PopopxMeshReverseBeaconNack.wirePrefix,
        PopopxMeshReverseCarrier.wirePrefix,
        PopopxMeshReverseAck.wirePrefix,
        PopopxMeshControlFrame.pairingRequestPrefix,
        PopopxMeshControlFrame.pairingAckPrefix,
        PopopxMeshControlFrame.deliveryAckPrefix,
        PopopxMeshControlFrame.bridgedAckPrefix,
        PopopxMeshControlFrame.meshIdentityPrefix
    ]

    public static func isCarrierText(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        return carrierPrefixes.contains { trimmed.hasPrefix($0) }
    }
}
