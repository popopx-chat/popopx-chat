import Foundation
import Testing
@testable import PopopxMeshKit

actor HealthFailureRecorder {
    var failures: [PopopxBluetoothDeliveryFailure] = []

    func record(_ failure: PopopxBluetoothDeliveryFailure) {
        failures.append(failure)
    }

    func snapshot() -> [PopopxBluetoothDeliveryFailure] {
        failures
    }
}

@Test func ackTimeoutNotifiesTheDeliveryFailureHandler() async throws {
    var config = PopopxMeshConfig()
    config.bleAckTimeout = 0.2
    let monitor = BluetoothHealthMonitor(config: config, hub: PopopxMeshEventHub())
    let recorder = HealthFailureRecorder()
    await monitor.setDeliveryFailureHandler { failure in
        await recorder.record(failure)
    }
    await monitor.recordOutbound(
        messageId: "timeout-1",
        peerMeshPublicKeyHex: String(repeating: "ab", count: 32),
        peerIDHex: "0011223344556677"
    )
    let deadline = ContinuousClock.now + .seconds(2)
    var failures: [PopopxBluetoothDeliveryFailure] = []
    while ContinuousClock.now < deadline {
        failures = await recorder.snapshot()
        if !failures.isEmpty { break }
        try await Task.sleep(nanoseconds: 20_000_000)
    }
    #expect(failures.count == 1)
    #expect(failures.first?.messageId == "timeout-1")
    #expect(failures.first?.reason == .ackTimeout)
    #expect(await monitor.outstandingMessageCount == 0)
}

@Test func confirmDeliveryCancelsTheAckTimeout() async throws {
    var config = PopopxMeshConfig()
    config.bleAckTimeout = 0.2
    let monitor = BluetoothHealthMonitor(config: config, hub: PopopxMeshEventHub())
    let recorder = HealthFailureRecorder()
    await monitor.setDeliveryFailureHandler { failure in
        await recorder.record(failure)
    }
    await monitor.recordOutbound(
        messageId: "confirmed-1",
        peerMeshPublicKeyHex: nil,
        peerIDHex: "0011223344556677"
    )
    await monitor.confirmDelivery(messageId: "confirmed-1")
    try await Task.sleep(nanoseconds: 450_000_000)
    #expect(await recorder.snapshot().isEmpty)
    #expect(await monitor.outstandingMessageCount == 0)
}
