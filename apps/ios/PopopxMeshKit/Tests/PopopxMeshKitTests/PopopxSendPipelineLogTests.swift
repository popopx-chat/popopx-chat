//
//  PopopxSendPipelineLogTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The structured send-pipeline fields keep the three acknowledgement layers apart:
//    early_ble_at         near-field BLE companion dispatched from the early shared-id callback
//    smp_local_settle_at  local `sendTextOverSMP` return — explicitly NOT a remote server ACK
//    remote_server_ack_at core row independently reaching `.sndSent` / `.sndRcvd`
//    ble_peer_ack_at      peer `BLE_ACK:<wire_id>` observed by module 4
//

import Foundation
import Testing
@testable import PopopxMeshKit

@Test func sendPipelineFieldsRenderAllAcknowledgementLayersSeparately() {
    let early = Date(timeIntervalSince1970: 1_800_000_000)
    let settle = Date(timeIntervalSince1970: 1_800_000_001)
    let remote = Date(timeIntervalSince1970: 1_800_000_002)
    let ble = Date(timeIntervalSince1970: 1_800_000_003)

    var fields = PopopxSendPipelineFields(wireId: "wire-1", routerId: "router-1")
    let emptyLine = fields.line(stage: .earlyBLE)
    #expect(emptyLine.contains("PopopxSendPipelineLog send_pipeline"))
    #expect(emptyLine.contains("stage=early_ble"))
    #expect(emptyLine.contains("wire_id=wire-1"))
    #expect(emptyLine.contains("router_id=router-1"))
    #expect(emptyLine.contains("early_ble_at=-"))
    #expect(emptyLine.contains("smp_local_settle_at=-"))
    #expect(emptyLine.contains("smp_local_settle_source=-"))
    #expect(emptyLine.contains("smp_local_settle_is_remote_ack=0"))
    #expect(emptyLine.contains("remote_server_confirmed=0"))
    #expect(emptyLine.contains("remote_server_ack_at=-"))
    #expect(emptyLine.contains("ble_peer_ack_at=-"))

    fields.earlyBLEAt = early
    fields.smpLocalSettleAt = settle
    let settleLine = fields.line(stage: .smpLocalSettle)
    #expect(settleLine.contains("stage=smp_local_settle"))
    #expect(settleLine.contains("early_ble_at=\(PopopxSendPipelineLog.timestamp(early))"))
    #expect(settleLine.contains("smp_local_settle_at=\(PopopxSendPipelineLog.timestamp(settle))"))
    #expect(settleLine.contains("smp_local_settle_source=local_sendTextOverSMP_return"))
    #expect(settleLine.contains("smp_local_settle_is_remote_ack=0"))
    #expect(settleLine.contains("remote_server_confirmed=0"))
    #expect(settleLine.contains("remote_server_ack_at=-"))
    #expect(!settleLine.contains("remote_server_confirmed=1"), "local settlement is not remote confirmation")

    fields.remoteServerAckAt = remote
    let remoteLine = fields.line(stage: .remoteServerAck)
    #expect(remoteLine.contains("stage=remote_server_ack"))
    #expect(remoteLine.contains("remote_server_confirmed=1"))
    #expect(remoteLine.contains("remote_server_ack_at=\(PopopxSendPipelineLog.timestamp(remote))"))

    fields.blePeerAckAt = ble
    let bleLine = fields.line(stage: .blePeerAck)
    #expect(bleLine.contains("stage=ble_peer_ack"))
    #expect(bleLine.contains("ble_peer_ack_at=\(PopopxSendPipelineLog.timestamp(ble))"))
    #expect(PopopxSendPipelineLog.timestamp(Date(timeIntervalSince1970: 0)) == "1970-01-01T00:00:00.000Z")
}

struct PipelineAckObservation: Sendable, Equatable {
    let messageId: String
    let at: Date
}

actor PipelineAckRecorder {
    private var acks: [PipelineAckObservation] = []

    func record(_ observation: PipelineAckObservation) {
        acks.append(observation)
    }

    func snapshot() -> [PipelineAckObservation] { acks }
}

@Test func healthMonitorForwardsBlePeerAckWithObservationTime() async throws {
    var config = PopopxMeshConfig()
    config.bleAckTimeout = 2
    let monitor = BluetoothHealthMonitor(config: config, hub: PopopxMeshEventHub())
    let recorder = PipelineAckRecorder()
    await monitor.setDeliveryConfirmationHandler { messageId, at in
        await recorder.record(PipelineAckObservation(messageId: messageId, at: at))
    }
    await monitor.recordOutbound(
        messageId: "wire-ble-ack-1",
        peerMeshPublicKeyHex: String(repeating: "ab", count: 32),
        peerIDHex: "0011223344556677"
    )
    await monitor.confirmDelivery(messageId: "wire-ble-ack-1")

    let deadline = ContinuousClock.now + .seconds(2)
    var acks: [PipelineAckObservation] = []
    while ContinuousClock.now < deadline {
        acks = await recorder.snapshot()
        if !acks.isEmpty { break }
        try await Task.sleep(nanoseconds: 10_000_000)
    }
    #expect(acks.count == 1)
    #expect(acks.first?.messageId == "wire-ble-ack-1")
    #expect(acks.first?.at != nil)
    #expect(await monitor.outstandingMessageCount == 0)
    await monitor.setDeliveryConfirmationHandler(nil)
}
