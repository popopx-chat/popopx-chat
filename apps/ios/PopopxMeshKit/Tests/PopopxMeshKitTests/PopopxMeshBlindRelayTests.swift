//
//  PopopxMeshBlindRelayTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Three-way stranger blind relay: an island unknown to the bridge gets an anonymous beacon grant
//  from the bridge, uplifts a `PPXBRG1:` carrier whose outer envelope names the stranger remote's
//  delivery route, and receives the remote's `PPXBRG1_ACK:` and text reply back over the bridge's
//  own return header without any contact or chat ever being created on the bridge.
//

import CryptoKit
import Foundation
@testable import PopopxMeshKit
import Testing

private func blindRelaySeed(_ range: ClosedRange<Int>) -> Data {
    Data(range.map { UInt8(truncatingIfNeeded: $0) })
}

private final class BlindRelayClock: @unchecked Sendable {
    private let lock = NSLock()
    private var current: Date

    init(_ date: Date) { current = date }

    var now: Date {
        lock.withLock { current }
    }

    func advance(_ seconds: TimeInterval) {
        lock.withLock { current = current.addingTimeInterval(seconds) }
    }
}

private final class BlindRelayEpoch: @unchecked Sendable {
    private let lock = NSLock()
    private var current: Int64

    init(_ nowMs: Int64) { current = nowMs }

    var nowMs: Int64 {
        lock.withLock { current }
    }

    func advance(_ ms: Int64) {
        lock.withLock { current += ms }
    }
}

private final class BlindRelayIDSequence: @unchecked Sendable {
    private let lock = NSLock()
    private let ids: [String]
    private var index = 0

    init(_ ids: [String]) { self.ids = ids }

    func next() -> String {
        lock.withLock {
            let id = ids[min(index, ids.count - 1)]
            index += 1
            return id
        }
    }
}

private struct BlindRelayCleanupCall: Sendable, Equatable {
    let row: PopopxMeshReverseSMPRow
    let mode: PopopxMeshReverseCleanupMode
}

private actor BlindRelaySpy {
    private(set) var cleanups: [BlindRelayCleanupCall] = []
    private(set) var forwardedCarriers: [PopopxMeshReverseForwardPlan] = []
    private(set) var forwardedAcks: [PopopxMeshBridgeAckForwardPlan] = []

    func cleanup(_ row: PopopxMeshReverseSMPRow, _ mode: PopopxMeshReverseCleanupMode) -> Bool {
        cleanups.append(BlindRelayCleanupCall(row: row, mode: mode))
        return true
    }

    func forwardCarrier(_ plan: PopopxMeshReverseForwardPlan) -> Bool {
        forwardedCarriers.append(plan)
        return true
    }

    func forwardAck(_ plan: PopopxMeshBridgeAckForwardPlan) -> Bool {
        forwardedAcks.append(plan)
        return true
    }
}

private actor BlindRelayDeliveryRecorder {
    private(set) var messages: [PopopxMeshReverseReceivedMessage] = []

    func deliver(_ message: PopopxMeshReverseReceivedMessage) -> Bool {
        messages.append(message)
        return true
    }
}

private actor BlindRelayFabric: PopopxAnonymousSMPDelivering {
    struct Delivery: Sendable, Equatable {
        let text: String
        let header: PopopxMeshSMPDeliveryHeader
    }

    private(set) var deliveries: [Delivery] = []
    private var nextReference = 1

    func deliverAnonymousText(
        _ text: String,
        to header: PopopxMeshSMPDeliveryHeader
    ) async -> Result<String, PopopxMeshBridgeError> {
        deliveries.append(Delivery(text: text, header: header))
        let reference = "relay-ref-\(nextReference)"
        nextReference += 1
        return .success(reference)
    }

    func lastDelivery() -> Delivery? { deliveries.last }

    func count() -> Int { deliveries.count }
}

private actor BlindRelaySilentHostFake: PopopxBlindRelaySilentHost {
    struct DeliveryCall: Sendable, Equatable {
        let text: String
        let link: String
        let routeId: String
        let timeout: TimeInterval
    }

    private(set) var deliveries: [DeliveryCall] = []
    private(set) var destroyed: [PopopxBlindRelayHiddenRoute] = []
    private(set) var mintRequests: [String] = []
    private let outcome: Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError>
    private let routes: PopopxBlindRelayHiddenRoutes?
    private let bindContactId: Int64?
    private let bindConnectionId: Int64?

    init(
        outcome: Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError>,
        routes: PopopxBlindRelayHiddenRoutes? = nil,
        bindContactId: Int64? = nil,
        bindConnectionId: Int64? = nil
    ) {
        self.outcome = outcome
        self.routes = routes
        self.bindContactId = bindContactId
        self.bindConnectionId = bindConnectionId
    }

    func deliverSilently(
        _ text: String,
        to link: String,
        routeId: String,
        timeout: TimeInterval
    ) async -> Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError> {
        deliveries.append(DeliveryCall(text: text, link: link, routeId: routeId, timeout: timeout))
        if let routes, let bindContactId {
            _ = routes.bindContact(routeId: routeId, contactId: bindContactId)
        }
        if let routes, let bindConnectionId {
            _ = routes.bindConnection(routeId: routeId, connectionId: bindConnectionId)
        }
        return outcome
    }

    func destroySilently(_ route: PopopxBlindRelayHiddenRoute) async {
        destroyed.append(route)
    }

    func mintReturnLink(routeId: String) async -> Result<PopopxBlindRelayMintedLink, PopopxBlindRelaySilentError> {
        mintRequests.append(routeId)
        return .failure(.mintFailed)
    }
}

private func blindRelayBase64URLEncode(_ data: Data) -> String {
    data.base64EncodedString()
        .replacingOccurrences(of: "+", with: "-")
        .replacingOccurrences(of: "/", with: "_")
        .replacingOccurrences(of: "=", with: "")
}

private func blindRelayBase64URLDecode(_ text: String) -> Data? {
    var padded = text
        .replacingOccurrences(of: "-", with: "+")
        .replacingOccurrences(of: "_", with: "/")
    while padded.count % 4 != 0 { padded.append("=") }
    return Data(base64Encoded: padded)
}

private func failureError<Success, Failure: Error & Equatable>(
    _ result: Result<Success, Failure>
) -> Failure? {
    guard case let .failure(error) = result else { return nil }
    return error
}

private func mutatedGrantText(
    _ grant: PopopxMeshReverseBeaconGrant,
    mutate: (inout [String: Any]) -> Void
) throws -> String {
    let data = try JSONEncoder().encode(grant)
    let object = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
    var dictionary = object
    mutate(&dictionary)
    let mutated = try JSONSerialization.data(withJSONObject: dictionary)
    return PopopxMeshReverseBeaconGrant.wirePrefix + blindRelayBase64URLEncode(mutated)
}

private func mutatedNackText(
    _ nack: PopopxMeshReverseBeaconNack,
    mutate: (inout [String: Any]) -> Void
) throws -> String {
    let data = try JSONEncoder().encode(nack)
    let object = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
    var dictionary = object
    mutate(&dictionary)
    let mutated = try JSONSerialization.data(withJSONObject: dictionary)
    return PopopxMeshReverseBeaconNack.wirePrefix + blindRelayBase64URLEncode(mutated)
}

struct PopopxMeshBlindRelayTests {
    private let island = PopopxMeshIdentity(privateSeed: blindRelaySeed(101...132))!
    private let remote = PopopxMeshIdentity(privateSeed: blindRelaySeed(151...182))!
    private let bridge = PopopxMeshIdentity(privateSeed: blindRelaySeed(201...232))!
    private let otherBridge = PopopxMeshIdentity(privateSeed: blindRelaySeed(251...282))!

    private let bridgeHeader = PopopxMeshSMPDeliveryHeader(
        relayAddress: "smp://bridge.relay.invalid/queue-bridge",
        recipientKey: "queue-bridge",
        queueID: "queue-bridge"
    )
    private let remoteHeader = PopopxMeshSMPDeliveryHeader(
        relayAddress: "smp://remote.relay.invalid/queue-remote",
        recipientKey: "remote-key",
        queueID: "queue-remote"
    )

    @Test("anonymous blind relay and anonymous bridge default off, link on with the mesh, and admit strangers only with both on or a per-peer grant")
    func blindRelaySettingsDefaultOffLinkWithMeshAndAdmissionTruthTable() throws {
        let suite = "popopx.blindrelay.tests.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let stranger = island.meshPublicKeyHex

        #expect(!PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.allowAnonymousBridge(defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))

        PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn(defaults: defaults)
        #expect(PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(defaults: defaults))
        #expect(PopopxMeshAdvancedSettings.allowAnonymousBridge(defaults: defaults))
        #expect(PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))
        #expect(PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger.uppercased(), defaults: defaults))

        PopopxMeshAdvancedSettings.setAllowAnonymousBridge(false, defaults: defaults)
        #expect(!PopopxMeshAdvancedSettings.allowAnonymousBridge(defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))

        PopopxMeshAdvancedSettings.setAllowAnonymousBridge(true, defaults: defaults)
        PopopxMeshAdvancedSettings.setAllowAnonymousBlindRelay(false, defaults: defaults)
        #expect(!PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))

        PopopxMeshAdvancedSettings.setAllowReverseBridgeForPeer(
            true,
            meshPublicKeyHex: stranger,
            defaults: defaults
        )
        #expect(PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))

        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(nil, defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant("", defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant("zz", defaults: defaults))
    }

    @Test("turning the mesh on links the anonymous relay on unless the owner explicitly switched it off")
    func meshEnableLinksAnonymousRelayUnlessExplicitlyOff() throws {
        let suite = "popopx.blindrelay.tests.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let stranger = island.meshPublicKeyHex

        PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn(defaults: defaults)
        #expect(PopopxMeshAdvancedSettings.allowAnonymousBridge(defaults: defaults))
        #expect(PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(defaults: defaults))
        #expect(PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))

        // An explicit off on the bridge toggle survives the next mesh turn-on and stays remembered.
        PopopxMeshAdvancedSettings.setAllowAnonymousBridge(false, defaults: defaults)
        PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn(defaults: defaults)
        #expect(!PopopxMeshAdvancedSettings.allowAnonymousBridge(defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))
        #expect(defaults.object(forKey: PopopxMeshAdvancedSettings.allowAnonymousBridgeKey) as? Bool == false)

        // An explicit off on the blind relay key survives the link too.
        PopopxMeshAdvancedSettings.setAllowAnonymousBridge(true, defaults: defaults)
        PopopxMeshAdvancedSettings.setAllowAnonymousBlindRelay(false, defaults: defaults)
        PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn(defaults: defaults)
        #expect(!PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(defaults: defaults))
        #expect(!PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, defaults: defaults))
        #expect(defaults.object(forKey: PopopxMeshAdvancedSettings.allowAnonymousBlindRelayKey) as? Bool == false)
    }

    @Test("blind island refuses strangers on a fresh defaults suite until the mesh links the relay on")
    func islandAdmissionWaitsForMeshLinkedRelay() async throws {
        let suite = "popopx.blindrelay.tests.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { key in
                let scoped = UserDefaults(suiteName: suite) ?? .standard
                return PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(key, defaults: scoped)
            },
            now: { now },
            beaconIDProvider: { "beacon-blind-0001" },
            nonceProvider: { Data(repeating: 0x51, count: 16) }
        )

        let refused = await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        )
        #expect(failureError(refused) == .unauthorizedSender)
        let refusedCount = await ledger.count(now: now)
        #expect(refusedCount == 0)

        PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn(defaults: defaults)
        let admitted = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        ).get()
        #expect(admitted.beaconId == "beacon-blind-0001")
        let admittedCount = await ledger.count(now: now)
        #expect(admittedCount == 1)
    }

    @Test("blind island refuses strangers until the mesh links the anonymous relay on")
    func islandAdmissionFollowsSettings() async throws {
        let suite = "popopx.blindrelay.tests.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { key in
                let scoped = UserDefaults(suiteName: suite) ?? .standard
                return PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(key, defaults: scoped)
            },
            now: { now },
            beaconIDProvider: { "beacon-blind-0001" },
            nonceProvider: { Data(repeating: 0x51, count: 16) }
        )

        // Fresh defaults: the relay is untouched and not linked yet, so strangers are refused.
        let refused = await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        )
        #expect(failureError(refused) == .unauthorizedSender)
        let refreshWhileRefused = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        #expect(!refreshWhileRefused)
        let refusedCount = await ledger.count(now: now)
        #expect(refusedCount == 0)

        PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn(defaults: defaults)
        let admitted = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        ).get()
        #expect(admitted.beaconId == "beacon-blind-0001")
        #expect(admitted.registrationText.hasPrefix(PopopxMeshReverseBeaconRegistration.wirePrefix))
        let admittedCount = await ledger.count(now: now)
        #expect(admittedCount == 1)
        let refreshWhileFresh = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        #expect(!refreshWhileFresh)
    }

    @Test("blind relay grant round-trips PPXREV1_REG_ACK on the wire and rejects tampered payloads")
    func grantWireRoundTripAndNegativeCases() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let issuedAt = PopopxMeshReverseClock.millis(now)
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-grant-0001",
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: PopopxMeshReverseClock.millis(now.addingTimeInterval(600))
        ))
        let grant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: "beacon-grant-0001",
            islandPublicKey: island.publicKey,
            replyBeacon: beacon,
            issuedAt: issuedAt
        ))
        #expect(PopopxMeshReverseBeaconGrant.wirePrefix == "PPXREV1_REG_ACK:")
        #expect(PopopxMeshReverseBeaconGrant.schemaVersion == 1)
        let text = try #require(grant.encodedText())
        #expect(text.hasPrefix(PopopxMeshReverseBeaconGrant.wirePrefix))
        #expect(PopopxMeshWireText.isCarrierText(text))

        let payload = try #require(grant.encodedPayload())
        let rawData = try #require(blindRelayBase64URLDecode(payload))
        let rawJSON = try #require(String(data: rawData, encoding: .utf8))
        for field in ["\"v\":1", "\"beacon_id\"", "\"island_pub\"", "\"reply_beacon\"", "\"issued_at\""] {
            #expect(rawJSON.contains(field), "grant wire must name \(field)")
        }

        let roundTrip = try PopopxMeshReverseBeaconGrant.parse(text).get()
        #expect(roundTrip == grant)
        #expect(PopopxMeshReverseBeaconGrant.decode(text) == grant)
        #expect(roundTrip.isStructurallyValid)
        #expect(roundTrip.islandPublicKey == island.publicKey)
        #expect(roundTrip.replyBeacon == beacon)

        let frame = PopopxMeshControlFrame.reverseBeaconGrant(payload: payload)
        #expect(frame.text == text)
        #expect(frame.messageType == .reverseBeaconGrant)
        let reparsedFrame = try #require(PopopxMeshControlFrame(frame.text))
        #expect(reparsedFrame == frame)

        let skewSeconds = TimeInterval(PopopxMeshReverseLimits.clockSkewMs) / 1_000
        #expect(grant.isValid(now: now))
        #expect(grant.isValid(now: now.addingTimeInterval(skewSeconds)))
        #expect(!grant.isValid(now: now.addingTimeInterval(skewSeconds + 1)))
        #expect(!grant.isValid(now: now.addingTimeInterval(-(skewSeconds + 1))))

        // Constructor guards: a reply beacon for a different beacon/island, or a zero issued_at.
        let otherBeacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-grant-0002",
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: PopopxMeshReverseClock.millis(now.addingTimeInterval(600))
        ))
        #expect(PopopxMeshReverseBeaconGrant(
            beaconId: "beacon-grant-0001",
            islandPublicKey: island.publicKey,
            replyBeacon: otherBeacon,
            issuedAt: issuedAt
        ) == nil)
        #expect(PopopxMeshReverseBeaconGrant(
            beaconId: "beacon-grant-0001",
            islandPublicKey: island.publicKey,
            replyBeacon: beacon,
            issuedAt: 0
        ) == nil)
        #expect(PopopxMeshReverseBeaconGrant(
            beaconId: "beacon-grant-0001",
            islandPublicKey: Data(repeating: 0x01, count: 8),
            replyBeacon: beacon,
            issuedAt: issuedAt
        ) == nil)

        // Parse negatives: prefix, encoding, version, ids, key, reply beacon, issued_at, size.
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse("nope")) == .invalidPayload)
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(
            PopopxMeshReverseBeaconGrant.wirePrefix + "!!not-base64!!"
        )) == .invalidPayload)
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(
            PopopxMeshReverseBeaconGrant.wirePrefix + blindRelayBase64URLEncode(Data("{}".utf8))
        )) == .invalidPayload)
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(
            PopopxMeshReverseBeaconGrant.wirePrefix + String(
                repeating: "A",
                count: PopopxMeshReverseLimits.maxGrantTextBytes
            )
        )) == .invalidPayload)

        let wrongVersion = try mutatedGrantText(grant) { $0["v"] = 2 }
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(wrongVersion)) == .invalidVersion)
        let missingVersion = try mutatedGrantText(grant) { $0.removeValue(forKey: "v") }
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(missingVersion)) == .invalidPayload)
        let shortBeaconId = try mutatedGrantText(grant) { $0["beacon_id"] = "short" }
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(shortBeaconId)) == .invalidBeaconId)
        let shortKey = try mutatedGrantText(grant) {
            $0["island_pub"] = blindRelayBase64URLEncode(Data(repeating: 0x02, count: 8))
        }
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(shortKey)) == .invalidPublicKey)
        let mismatchedBeacon = try mutatedGrantText(grant) { dictionary in
            var reply = dictionary["reply_beacon"] as? [String: Any] ?? [:]
            reply["beacon_id"] = "beacon-grant-0002"
            dictionary["reply_beacon"] = reply
        }
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(mismatchedBeacon)) == .invalidReplyBeacon)
        let zeroIssuedAt = try mutatedGrantText(grant) { $0["issued_at"] = 0 }
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(zeroIssuedAt)) == .invalidPayload)
        let missingIssuedAt = try mutatedGrantText(grant) { $0.removeValue(forKey: "issued_at") }
        #expect(failureError(PopopxMeshReverseBeaconGrant.parse(missingIssuedAt)) == .invalidPayload)
    }

    @Test("blind relay NACK round-trips PPXREV1_REG_NACK on the wire and rejects tampered payloads")
    func nackWireRoundTripAndNegativeCases() throws {
        let nack = try #require(PopopxMeshReverseBeaconNack(
            beaconId: "beacon-nack-0001",
            reason: "mint_unavailable"
        ))
        #expect(PopopxMeshReverseBeaconNack.wirePrefix == "PPXREV1_REG_NACK:")
        #expect(PopopxMeshReverseBeaconNack.schemaVersion == 1)
        let text = try #require(nack.encodedText())
        #expect(text.hasPrefix(PopopxMeshReverseBeaconNack.wirePrefix))
        #expect(PopopxMeshWireText.isCarrierText(text))

        let payload = try #require(nack.encodedPayload())
        let rawData = try #require(blindRelayBase64URLDecode(payload))
        #expect(
            String(data: rawData, encoding: .utf8)
                == "{\"beacon_id\":\"beacon-nack-0001\",\"reason\":\"mint_unavailable\",\"v\":1}"
        )

        let roundTrip = try PopopxMeshReverseBeaconNack.parse(text).get()
        #expect(roundTrip == nack)
        #expect(PopopxMeshReverseBeaconNack.decode(text) == nack)
        #expect(roundTrip.isStructurallyValid)

        let frame = PopopxMeshControlFrame.reverseBeaconNack(payload: payload)
        #expect(frame.text == text)
        #expect(frame.messageType == .reverseBeaconNack)
        let reparsedFrame = try #require(PopopxMeshControlFrame(frame.text))
        #expect(reparsedFrame == frame)
        let prefix = PopopxMeshControlFrame.reverseBeaconNackPrefix
        #expect(PopopxMeshControlFrame(
            prefix + String(repeating: "A", count: PopopxMeshReverseLimits.maxNackTextBytes)
        ) != nil)
        #expect(PopopxMeshControlFrame(
            prefix + String(repeating: "A", count: PopopxMeshReverseLimits.maxNackTextBytes + 1)
        ) == nil)
        #expect(PopopxMeshControlFrame(prefix) == nil)

        // Constructor guards: invalid beacon id or reason shape.
        #expect(PopopxMeshReverseBeaconNack(beaconId: "short", reason: "mint_unavailable") == nil)
        #expect(PopopxMeshReverseBeaconNack(beaconId: "beacon-nack-0001", reason: "Mint") == nil)
        #expect(PopopxMeshReverseBeaconNack(beaconId: "beacon-nack-0001", reason: "") == nil)
        #expect(PopopxMeshReverseBeaconNack(
            beaconId: "beacon-nack-0001",
            reason: String(repeating: "a", count: 65)
        ) == nil)

        // Parse negatives: prefix, encoding, version, beacon id, reason, canonical form, size.
        #expect(failureError(PopopxMeshReverseBeaconNack.parse("nope")) == .invalidPayload)
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(
            PopopxMeshReverseBeaconNack.wirePrefix + "!!not-base64!!"
        )) == .invalidPayload)
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(
            PopopxMeshReverseBeaconNack.wirePrefix + blindRelayBase64URLEncode(Data("{}".utf8))
        )) == .invalidPayload)
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(
            PopopxMeshReverseBeaconNack.wirePrefix
                + String(repeating: "A", count: PopopxMeshReverseLimits.maxNackTextBytes)
        )) == .invalidPayload)
        let wrongVersion = try mutatedNackText(nack) { $0["v"] = 2 }
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(wrongVersion)) == .invalidVersion)
        let missingVersion = try mutatedNackText(nack) { $0.removeValue(forKey: "v") }
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(missingVersion)) == .invalidPayload)
        let shortBeaconId = try mutatedNackText(nack) { $0["beacon_id"] = "short" }
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(shortBeaconId)) == .invalidBeaconId)
        let badReason = try mutatedNackText(nack) { $0["reason"] = "Mint Unavailable" }
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(badReason)) == .invalidPayload)
        let missingReason = try mutatedNackText(nack) { $0.removeValue(forKey: "reason") }
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(missingReason)) == .invalidPayload)
        // Unknown keys, duplicate keys and non-canonical ordering all fail the canonical round-trip.
        let extraKey = PopopxMeshReverseBeaconNack.wirePrefix + blindRelayBase64URLEncode(Data(
            "{\"beacon_id\":\"beacon-nack-0001\",\"extra\":1,\"reason\":\"mint_unavailable\",\"v\":1}".utf8
        ))
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(extraKey)) == .invalidPayload)
        let duplicateKey = PopopxMeshReverseBeaconNack.wirePrefix + blindRelayBase64URLEncode(Data(
            "{\"beacon_id\":\"beacon-nack-0001\",\"reason\":\"mint_unavailable\",\"reason\":\"mint_failed\",\"v\":1}".utf8
        ))
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(duplicateKey)) == .invalidPayload)
        let reordered = PopopxMeshReverseBeaconNack.wirePrefix + blindRelayBase64URLEncode(Data(
            "{\"v\":1,\"beacon_id\":\"beacon-nack-0001\",\"reason\":\"mint_unavailable\"}".utf8
        ))
        #expect(failureError(PopopxMeshReverseBeaconNack.parse(reordered)) == .invalidPayload)
    }

    @Test("blind island drops only its own beacon on a PPXREV1_REG_NACK from the bridge that owns it")
    func blindIslandAcceptNackDiscardsOwnBeacon() async throws {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let startMs = PopopxMeshReverseClock.millis(start)
        let clock = BlindRelayClock(start)
        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: BlindRelayIDSequence(["beacon-nack-0001", "beacon-nack-0002"]).next,
            nonceProvider: { Data(repeating: 0x36, count: 16) },
            ttlSeconds: 600
        )
        let first = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: start
        ).get()
        let otherBundle = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: start
        ).get()
        let nack = try #require(PopopxMeshReverseBeaconNack(
            beaconId: first.beaconId,
            reason: "mint_unavailable"
        ))
        let nackText = try #require(nack.encodedText())

        // Wrong bridge: the refusal names a beacon another key owns, so nothing is dropped.
        let crossBridge = await ledger.acceptNack(
            nackText,
            fromBridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(crossBridge) == .unknownBeacon)
        let countAfterCross = await ledger.count(now: start)
        #expect(countAfterCross == 2)
        // Unknown beacon id is refused for the rightful bridge.
        let unknownNack = try #require(PopopxMeshReverseBeaconNack(
            beaconId: "beacon-nack-9999",
            reason: "mint_unavailable"
        ))
        let unknown = await ledger.acceptNack(
            try #require(unknownNack.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(unknown) == .unknownBeacon)
        // Malformed frame is refused without touching the ledger.
        let malformed = await ledger.acceptNack(
            "PPXREV1_REG_NACK:!!not-base64!!",
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(malformed) == .invalidPayload)

        // The rightful bridge's refusal drops the entry and flips the refresh decision back on.
        let applied = try await ledger.acceptNack(
            nackText,
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        ).get()
        #expect(applied == nack)
        let countAfterNack = await ledger.count(now: start)
        #expect(countAfterNack == 1)
        let refreshAfterNack = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(refreshAfterNack)
        let otherStillLive = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            now: start
        )
        #expect(!otherStillLive)
        let leftoverBeacon = await ledger.replyBeacon(
            forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(leftoverBeacon == nil)

        // A granted beacon that is then refused stops answering outbound demands immediately.
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: otherBundle.beaconId,
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: startMs + 600_000
        ))
        let grant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: otherBundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: beacon,
            issuedAt: startMs
        ))
        let accepted = try await ledger.acceptGrant(
            try #require(grant.encodedText()),
            fromBridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            now: start
        ).get()
        #expect(accepted == beacon)
        let grantedBefore = await ledger.grantedCount(now: start)
        #expect(grantedBefore == 1)
        let otherNack = try #require(PopopxMeshReverseBeaconNack(
            beaconId: otherBundle.beaconId,
            reason: "mint_failed"
        ))
        let appliedOther = try await ledger.acceptNack(
            try #require(otherNack.encodedText()),
            fromBridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            now: start
        ).get()
        #expect(appliedOther == otherNack)
        let grantedAfter = await ledger.grantedCount(now: start)
        #expect(grantedAfter == 0)
        let latestAfter = await ledger.latestReplyBeacon(now: start)
        #expect(latestAfter == nil)

        // Admission is required for acceptNack too.
        let closed = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in false },
            now: { clock.now },
            beaconIDProvider: { "beacon-closed-0001" },
            nonceProvider: { Data(repeating: 0x37, count: 16) }
        )
        let closedNack = await closed.acceptNack(
            nackText,
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(closedNack) == .unauthorizedSender)
    }

    @Test("a granted blind island beacon refreshes only in the lead window while an ungranted one retries after the grant wait")
    func blindIslandGrantedBeaconRefreshesInLeadWindow() async throws {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let clock = BlindRelayClock(start)
        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: BlindRelayIDSequence(["beacon-lead-0001", "beacon-lead-0002"]).next,
            nonceProvider: { Data(repeating: 0x45, count: 16) },
            ttlSeconds: 600
        )
        _ = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: clock.now
        ).get()
        // Still ungranted: the retry wait is shorter than the refresh lead, so the island asks again
        // long before the TTL's last minutes.
        clock.advance(PopopxMeshReverseLimits.grantRetrySeconds)
        let ungrantedRetry = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(ungrantedRetry)
        let retriedMs = PopopxMeshReverseClock.millis(clock.now)
        let bundle = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: clock.now
        ).get()
        #expect(bundle.beaconId == "beacon-lead-0002")
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: bundle.beaconId,
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: retriedMs + 600_000
        ))
        let grant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: beacon,
            issuedAt: retriedMs
        ))
        _ = try await ledger.acceptGrant(
            try #require(grant.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        ).get()
        let grantedFresh = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(!grantedFresh, "a freshly granted beacon must not be re-registered")
        clock.advance(PopopxMeshReverseLimits.refreshLeadSeconds - 1)
        let grantedBeforeLead = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(!grantedBeforeLead)
        clock.advance(1)
        let grantedInLead = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(grantedInLead, "a granted beacon refreshes once its remaining TTL reaches the lead window")
    }

    @Test("blind island ledger registers, refreshes, accepts the bridge grant, bounds its table and expires")
    func blindIslandLedgerLifecycle() async throws {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let startMs = PopopxMeshReverseClock.millis(start)
        let clock = BlindRelayClock(start)
        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-blind-0001" },
            nonceProvider: { Data(repeating: 0x33, count: 16) },
            ttlSeconds: 600
        )

        let replyBeforeGrant = await ledger.replyBeacon(
            forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(replyBeforeGrant == nil)
        let latestBeforeGrant = await ledger.latestReplyBeacon(now: start)
        #expect(latestBeforeGrant == nil)
        let grantedBefore = await ledger.grantedCount(now: start)
        #expect(grantedBefore == 0)

        let bundle = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: start
        ).get()
        #expect(bundle.beaconId == "beacon-blind-0001")
        #expect(bundle.bridgeMeshPublicKeyHex == bridge.meshPublicKeyHex)
        #expect(bundle.issuedAtMs == startMs)
        #expect(bundle.expiresAtMs == startMs + 600_000)
        #expect(bundle.registrationText.hasPrefix(PopopxMeshReverseBeaconRegistration.wirePrefix))
        let parsedRegistration = try PopopxMeshReverseBeaconRegistration.parse(bundle.registrationText).get()
        #expect(parsedRegistration == bundle.registration)

        let refreshFresh = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(!refreshFresh)
        clock.advance(PopopxMeshReverseLimits.grantRetrySeconds - 1)
        let refreshBeforeRetry = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(!refreshBeforeRetry)
        clock.advance(1)
        let refreshUngranted = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(refreshUngranted)
        // The ungranted retry cadence keeps answering past the refresh lead until a grant lands.
        clock.advance(240)
        let refreshStillUngranted = await ledger.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(refreshStillUngranted)

        // Registration input guards.
        let badBridge = await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: "zz",
            islandIdentity: island,
            ttlSec: 600,
            now: clock.now
        )
        #expect(failureError(badBridge) == .unauthorizedSender)
        let zeroTTL = await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 0,
            now: clock.now
        )
        #expect(failureError(zeroTTL) == .invalidTTL)
        let longTTL = await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: PopopxMeshReverseLimits.maxTTLSeconds + 1,
            now: clock.now
        )
        #expect(failureError(longTTL) == .invalidTTL)

        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: bundle.beaconId,
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: startMs + 600_000
        ))
        let grant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: beacon,
            issuedAt: startMs
        ))
        let grantText = try #require(grant.encodedText())

        // Stale grant, cross-bridge grant, unknown beacon and expired beacon are refused.
        let staleGrant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: beacon,
            issuedAt: startMs - PopopxMeshReverseLimits.clockSkewMs - 1_000
        ))
        let stale = await ledger.acceptGrant(
            try #require(staleGrant.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(stale) == .staleRegistration)
        let crossBridge = await ledger.acceptGrant(
            grantText,
            fromBridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(crossBridge) == .unknownBeacon)
        let foreignBeacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-grant-9999",
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: startMs + 600_000
        ))
        let foreignGrant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: "beacon-grant-9999",
            islandPublicKey: island.publicKey,
            replyBeacon: foreignBeacon,
            issuedAt: startMs
        ))
        let unknown = await ledger.acceptGrant(
            try #require(foreignGrant.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(unknown) == .unknownBeacon)
        let expiredBeacon = try #require(PopopxMeshReplyBeacon(
            beaconId: bundle.beaconId,
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: startMs - 1
        ))
        let expiredGrant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: expiredBeacon,
            issuedAt: startMs
        ))
        let expired = await ledger.acceptGrant(
            try #require(expiredGrant.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(expired) == .expiredBeacon)

        let accepted = try await ledger.acceptGrant(
            grantText,
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        ).get()
        #expect(accepted == beacon)
        let grantedAfter = await ledger.grantedCount(now: start)
        #expect(grantedAfter == 1)
        let storedBeacon = await ledger.replyBeacon(
            forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(storedBeacon == beacon)
        let latestBeacon = await ledger.latestReplyBeacon(now: start)
        #expect(latestBeacon == beacon)
        // A granted anonymous entry answers an outbound query for any admitted peer key, not only the
        // bridge that answered the registration — this is what the host's outboundReplyBeacon(friend)
        // reads when the friend never registered a bridge of their own.
        let crossKeyBeacon = await ledger.replyBeacon(
            forBridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            now: start
        )
        #expect(crossKeyBeacon == beacon)

        let downlink = try await ledger.validateDownlink(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        ).get()
        #expect(downlink.replyBeacon == beacon)
        #expect(downlink.bridgeMeshPublicKeyHex == bridge.meshPublicKeyHex)
        let wrongBridge = await ledger.validateDownlink(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            bridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(wrongBridge) == .unauthorizedSender)
        let wrongIsland = await ledger.validateDownlink(
            beaconId: bundle.beaconId,
            islandPublicKey: otherBridge.publicKey,
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(wrongIsland) == .unknownBeacon)
        let unknownDownlink = await ledger.validateDownlink(
            beaconId: "beacon-unknown-0001",
            islandPublicKey: island.publicKey,
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(unknownDownlink) == .unknownBeacon)

        // Expiry drops the entry and answers expiredBeacon.
        clock.advance(301)
        let expiredDownlink = await ledger.validateDownlink(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(failureError(expiredDownlink) == .expiredBeacon)
        let countAfterExpiry = await ledger.count(now: clock.now)
        #expect(countAfterExpiry == 0)
        let grantedAfterExpiry = await ledger.grantedCount(now: clock.now)
        #expect(grantedAfterExpiry == 0)
        let beaconAfterExpiry = await ledger.replyBeacon(
            forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(beaconAfterExpiry == nil)

        // Max entries evicts the oldest beacon and keeps the newest live.
        let bounded = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: BlindRelayIDSequence([
                "beacon-max-0001", "beacon-max-0002", "beacon-max-0003"
            ]).next,
            nonceProvider: { Data(repeating: 0x34, count: 16) },
            ttlSeconds: 600,
            maxEntries: 2
        )
        for _ in 0..<3 {
            _ = try await bounded.prepareAnonymousRegistration(
                bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
                islandIdentity: island,
                ttlSec: 600,
                now: clock.now
            ).get()
        }
        let boundedCount = await bounded.count(now: clock.now)
        #expect(boundedCount == 2)
        let third = await bounded.validateDownlink(
            beaconId: "beacon-max-0003",
            islandPublicKey: island.publicKey,
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(failureError(third) == nil)

        // Discard and reset clear the ledger.
        await bounded.discardBeacon(beaconId: "beacon-max-0003")
        let discarded = await bounded.validateDownlink(
            beaconId: "beacon-max-0003",
            islandPublicKey: island.publicKey,
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(failureError(discarded) == .unknownBeacon)
        await bounded.reset()
        let countAfterReset = await bounded.count(now: clock.now)
        #expect(countAfterReset == 0)

        // Admission is required for every entry point.
        let closed = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in false },
            now: { clock.now },
            beaconIDProvider: { "beacon-closed-0001" },
            nonceProvider: { Data(repeating: 0x35, count: 16) }
        )
        let closedRegistration = await closed.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: clock.now
        )
        #expect(failureError(closedRegistration) == .unauthorizedSender)
        let closedGrant = await closed.acceptGrant(
            grantText,
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: start
        )
        #expect(failureError(closedGrant) == .unauthorizedSender)
        let closedRefresh = await closed.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(!closedRefresh)
    }

    @Test("blind island ledger survives a relaunch with its grant and reply header, and drops expired or discarded beacons")
    func blindIslandLedgerSurvivesRelaunch() async throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-blind-island-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let storeURL = directory.appendingPathComponent(PopopxMeshBlindRelayIsland.fileName)
        let clock = BlindRelayClock(Date(timeIntervalSince1970: 1_800_000_000))
        let nowProvider: @Sendable () -> Date = { clock.now }
        let startMs = PopopxMeshReverseClock.millis(clock.now)

        let first = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            beaconIDProvider: { "beacon-persist-0001" },
            nonceProvider: { Data(repeating: 0x36, count: 16) },
            ttlSeconds: 1_200,
            fileURL: storeURL
        )
        let bundle = try await first.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 1_200,
            now: clock.now
        ).get()
        let replyBeacon = try #require(PopopxMeshReplyBeacon(
            beaconId: bundle.beaconId,
            relayAddress: bridgeHeader.relayAddress,
            queueId: "queue-bridge",
            islandPublicKey: island.publicKey,
            expiresAt: startMs + 1_200_000
        ))
        let grant = try #require(PopopxMeshReverseBeaconGrant(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            replyBeacon: replyBeacon,
            issuedAt: startMs
        ))
        let accepted = try await first.acceptGrant(
            try #require(grant.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        ).get()
        #expect(accepted == replyBeacon)

        // Relaunch two seconds later into a fresh instance, as a process restart does: the beacon,
        // its expiry and the granted reply header must all come back, so a carrier answering the
        // grant validates instead of failing as an unknown beacon.
        clock.advance(2)
        let second = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            beaconIDProvider: { "beacon-persist-0002" },
            nonceProvider: { Data(repeating: 0x37, count: 16) },
            ttlSeconds: 1_200,
            fileURL: storeURL
        )
        let restoredCount = await second.count(now: clock.now)
        #expect(restoredCount == 1)
        let restoredGranted = await second.grantedCount(now: clock.now)
        #expect(restoredGranted == 1)
        let restoredBeacon = await second.replyBeacon(
            forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(restoredBeacon == replyBeacon)
        let refreshRestored = await second.shouldRegisterOrRefresh(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        #expect(!refreshRestored, "a live restored beacon must not trigger a duplicate registration")
        let downlink = await second.validateDownlink(
            beaconId: bundle.beaconId,
            islandPublicKey: island.publicKey,
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        )
        let restoredEntry = try downlink.get()
        #expect(restoredEntry.expiresAtMs == startMs + 1_200_000)
        #expect(restoredEntry.replyBeacon == replyBeacon)

        // The bridge's NACK removes the entry, and the removal is what the next launch sees.
        let nack = try #require(PopopxMeshReverseBeaconNack(
            beaconId: bundle.beaconId,
            reason: "mint_unavailable"
        ))
        _ = try await second.acceptNack(
            try #require(nack.encodedText()),
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: clock.now
        ).get()
        let third = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            fileURL: storeURL
        )
        let countAfterNack = await third.count(now: clock.now)
        #expect(countAfterNack == 0)

        // A beacon that expired before the relaunch is dropped on load; an unadmitted bridge is too.
        let expiring = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            beaconIDProvider: { "beacon-persist-0003" },
            nonceProvider: { Data(repeating: 0x38, count: 16) },
            ttlSeconds: 600,
            fileURL: storeURL
        )
        _ = try await expiring.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: otherBridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: clock.now
        ).get()
        let relaunchLater = clock.now.addingTimeInterval(1_300)
        let expiredLoad = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { relaunchLater },
            fileURL: storeURL
        )
        let countAfterExpiry = await expiredLoad.count(now: relaunchLater)
        #expect(countAfterExpiry == 0)
        let closedLoad = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in false },
            now: nowProvider,
            fileURL: storeURL
        )
        let countWhenClosed = await closedLoad.count(now: clock.now)
        #expect(countWhenClosed == 0, "a relaunch no longer admitted to relay must not resurrect beacons")

        // Corrupt and foreign-schema files leave the ledger empty, and reset clears the file.
        try Data("not json".utf8).write(to: storeURL)
        let corruptLoad = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            fileURL: storeURL
        )
        let countAfterCorrupt = await corruptLoad.count(now: clock.now)
        #expect(countAfterCorrupt == 0)
        try Data(#"{"schemaVersion":99,"entries":[]}"#.utf8).write(to: storeURL)
        let foreignLoad = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            fileURL: storeURL
        )
        let countAfterForeign = await foreignLoad.count(now: clock.now)
        #expect(countAfterForeign == 0)

        let fifth = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            beaconIDProvider: { "beacon-persist-0005" },
            nonceProvider: { Data(repeating: 0x3A, count: 16) },
            ttlSeconds: 600,
            fileURL: storeURL
        )
        _ = try await fifth.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: clock.now
        ).get()
        let persistedBeforeReset = await fifth.count(now: clock.now)
        #expect(persistedBeforeReset == 1)
        await fifth.reset()
        let afterReset = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: nowProvider,
            fileURL: storeURL
        )
        let countAfterReset = await afterReset.count(now: clock.now)
        #expect(countAfterReset == 0, "reset clears the persisted ledger too")
    }

    @Test("blind bridge admits an unfamiliar island, answers with its own return header and shares the registration table")
    func blindBridgeGrantsOwnReturnHeaderAndSharesTable() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let clock = BlindRelayClock(now)
        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-blind-0001" },
            nonceProvider: { Data(repeating: 0x61, count: 16) }
        )
        let bundle = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        ).get()
        let table = PopopxMeshReverseBeaconTable(trustedProvider: { _ in true }, now: { clock.now })
        let blindBridge = PopopxMeshBlindRelayBridge(table: table, now: { clock.now })

        let anonymous = await blindBridge.registerIsland(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: nil,
            returnHeader: bridgeHeader,
            now: now
        )
        #expect(failureError(anonymous) == .unauthorizedSender)
        let badHeader = PopopxMeshSMPDeliveryHeader(
            relayAddress: "https://not-smp.invalid",
            recipientKey: "",
            queueID: nil
        )
        let rejectedHeader = await blindBridge.registerIsland(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            returnHeader: badHeader,
            now: now
        )
        #expect(failureError(rejectedHeader) == .invalidReplyBeacon)
        let unresolvableQueue = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://bridge.relay.invalid",
            recipientKey: "not-a-short-link",
            queueID: nil
        )
        let rejectedQueue = await blindBridge.registerIsland(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            returnHeader: unresolvableQueue,
            now: now
        )
        #expect(failureError(rejectedQueue) == .invalidReplyBeacon)
        let countBeforeGrant = await blindBridge.count(now: now)
        let tableCountBeforeGrant = await table.count(now: now)
        #expect(countBeforeGrant == 0)
        #expect(tableCountBeforeGrant == 0)

        let grant = try await blindBridge.registerIsland(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            returnHeader: bridgeHeader,
            now: now
        ).get()
        #expect(grant.beaconId == bundle.beaconId)
        #expect(grant.islandPublicKey == island.publicKey)
        #expect(grant.replyBeacon.beaconId == bundle.beaconId)
        #expect(grant.replyBeacon.relayAddress == bridgeHeader.relayAddress)
        #expect(grant.replyBeacon.queueId == "queue-bridge")
        #expect(grant.replyBeacon.islandPublicKey == island.publicKey)
        #expect(grant.replyBeacon.expiresAt == bundle.expiresAtMs)
        #expect(grant.issuedAt == PopopxMeshReverseClock.millis(now))
        let grantText = try #require(grant.encodedText())
        #expect(PopopxMeshReverseBeaconGrant.decode(grantText) == grant)

        // The shared table now serves carriers and uplifts for this island key.
        let active = await table.activeBeacon(
            forIslandMeshPublicKeyHex: island.meshPublicKeyHex,
            now: now
        )
        #expect(active?.beaconId == bundle.beaconId)
        let grantCount = await blindBridge.count(now: now)
        #expect(grantCount == 1)
        let record = await blindBridge.issuedGrant(beaconId: bundle.beaconId, now: now)
        #expect(record?.replyBeacon == grant.replyBeacon)
        #expect(record?.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        let unknownRecord = await blindBridge.issuedGrant(beaconId: "beacon-other-0009", now: now)
        #expect(unknownRecord == nil)

        // Derived queue id when the return header names only the relay address.
        let derivedLedger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-blind-0002" },
            nonceProvider: { Data(repeating: 0x62, count: 16) }
        )
        let secondBundle = try await derivedLedger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        ).get()
        let derivedHeader = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://bridge.relay.invalid/queue-derived",
            recipientKey: "derived-key",
            queueID: nil
        )
        let derivedGrant = try await blindBridge.registerIsland(
            frameText: secondBundle.registrationText,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            returnHeader: derivedHeader,
            now: now
        ).get()
        #expect(derivedGrant.replyBeacon.queueId == "queue-derived")
        #expect(derivedGrant.replyBeacon.relayAddress == "smp://bridge.relay.invalid/queue-derived")

        // A replayed registration frame is refused by the shared table.
        let replayed = await blindBridge.registerIsland(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            returnHeader: bridgeHeader,
            now: now
        )
        #expect(failureError(replayed) == .replayedNonce)

        // Expiry purges the bridge ledger and the table entry together.
        clock.advance(601)
        let grantCountAfterExpiry = await blindBridge.count(now: clock.now)
        #expect(grantCountAfterExpiry == 0)
        let recordAfterExpiry = await blindBridge.issuedGrant(beaconId: bundle.beaconId, now: clock.now)
        #expect(recordAfterExpiry == nil)
        let activeAfterExpiry = await table.activeBeacon(
            forIslandMeshPublicKeyHex: island.meshPublicKeyHex,
            now: clock.now
        )
        #expect(activeAfterExpiry == nil)
    }

    @Test("anonymous SMP transport fails closed without a handler and forwards through the registered handler")
    func anonymousTransportFailsClosedAndForwards() async throws {
        let transport = PopopxAnonymousSMPTransport()
        let header = remoteHeader
        let invalidHeader = PopopxMeshSMPDeliveryHeader(
            relayAddress: "http://insecure.invalid",
            recipientKey: "",
            queueID: ""
        )
        #expect(transport.currentHandler() == nil)
        let badHeader = await transport.deliver("PPXBRG1:payload", to: invalidHeader)
        #expect(failureError(badHeader) == .invalidDeliveryHeader)
        let empty = await transport.deliver("   ", to: header)
        #expect(failureError(empty) == .invalidEnvelope)
        let oversized = await transport.deliver(
            String(repeating: "A", count: PopopxMeshReverseLimits.maxCarrierTextBytes + 1),
            to: header
        )
        #expect(failureError(oversized) == .invalidEnvelope)
        let unavailable = await transport.deliver("PPXBRG1:payload", to: header)
        #expect(failureError(unavailable) == .deliveryUnavailable)

        let fabric = BlindRelayFabric()
        transport.register(PopopxAnonymousSMPHandler { text, target in
            await fabric.deliverAnonymousText(text, to: target)
        })
        let delivered = await transport.deliver("PPXBRG1:payload", to: header)
        let reference = try delivered.get()
        #expect(reference == "relay-ref-1")
        let fabricCount = await fabric.count()
        #expect(fabricCount == 1)
        let last = try #require(await fabric.lastDelivery())
        #expect(last.text == "PPXBRG1:payload")
        #expect(last.header == header)

        let failing = PopopxAnonymousSMPTransport()
        failing.register(PopopxAnonymousSMPHandler { _, _ in .failure(.rateLimited) })
        let failed = await failing.deliver("PPXBRG1:payload", to: header)
        #expect(failureError(failed) == .rateLimited)

        transport.register(nil)
        #expect(transport.currentHandler() == nil)
        let afterClear = await transport.deliver("PPXBRG1:payload", to: header)
        #expect(failureError(afterClear) == .deliveryUnavailable)
    }

    @Test("three-way stranger blind relay: island uplift, PPXBRG1_ACK and text reply round-trip through a bridge with no contact for either side")
    func threeWayStrangerBlindRelayRoundTrip() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let clock = BlindRelayClock(now)
        let sentinelRow = PopopxMeshReverseSMPRow(contactId: 0, itemId: 0)

        // 1. Stranger island registers an anonymous beacon with the stranger bridge over BLE.
        let islandLedger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-blind-0001" },
            nonceProvider: { Data(repeating: 0x71, count: 16) }
        )
        let registration = try await islandLedger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        ).get()
        #expect(registration.beaconId == "beacon-blind-0001")
        let registrationFrame = PopopxMeshControlFrame.reverseBeaconRegistration(
            payload: registration.registrationPayload
        )
        #expect(registrationFrame.text == registration.registrationText)

        // Bridge is a stranger to both parties: its state is only in-memory ledgers plus the
        // injected node seams; nothing here is a contact or a chat.
        let table = PopopxMeshReverseBeaconTable(trustedProvider: { _ in true }, now: { clock.now })
        let service = PopopxMeshReverseBridgeService(table: table, now: { clock.now })
        let tracker = PopopxMeshReverseDeliveryTracker(now: { clock.now })
        let spy = BlindRelaySpy()
        let bridgeIdentity = bridge
        let node = PopopxMeshReverseBridgeNode(
            service: service,
            tracker: tracker,
            cleanup: { row, mode in await spy.cleanup(row, mode) },
            forward: { plan in await spy.forwardCarrier(plan) },
            forwardBridgeAck: { plan in await spy.forwardAck(plan) },
            identityProvider: { bridgeIdentity },
            now: { clock.now }
        )
        let blindBridge = PopopxMeshBlindRelayBridge(table: table, now: { clock.now })
        let grant = try await blindBridge.registerIsland(
            frameText: registrationFrame.text,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            returnHeader: bridgeHeader,
            now: now
        ).get()
        let grantFrame = PopopxMeshControlFrame.reverseBeaconGrant(
            payload: try #require(grant.encodedPayload())
        )

        // 2. Island accepts the grant: its reply beacon is the bridge's one-time return header.
        let replyBeacon = try await islandLedger.acceptGrant(
            grantFrame.text,
            fromBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        ).get()
        #expect(replyBeacon == grant.replyBeacon)
        #expect(replyBeacon.deliveryHeader == bridgeHeader)
        let islandOutboundBeacon = await islandLedger.replyBeacon(
            forBridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        #expect(islandOutboundBeacon == replyBeacon)

        // 3. Island uplinks a PPXBRG1 carrier to the stranger remote: inner payload sealed to the
        //    remote key with the granted beacon, outer envelope carries the remote delivery route.
        let upliftId = "blind-uplift-0001"
        let uplinkText = "hello from the island"
        let ciphertext = try #require(PopopxMeshBridgeCrypto.sealPayload(
            messageId: upliftId,
            text: uplinkText,
            replyBeacon: replyBeacon,
            sender: island,
            recipientMeshPublicKeyHex: remote.meshPublicKeyHex
        ))
        let envelope = PopopxMeshBridgeEnvelope(
            messageId: upliftId,
            packetId: upliftId,
            smpHeader: remoteHeader,
            ciphertext: ciphertext,
            payloadKind: .text,
            localMeshOnly: false,
            hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
            recipientMeshFingerprint: remote.meshPublicKeyHex
        )
        let carrier = try #require(PopopxMeshBridgeCarrier(envelope: envelope))
        #expect(carrier.recipientMeshFingerprint == remote.meshPublicKeyHex)
        #expect(carrier.recipientDeliveryRoute == remoteHeader)
        let carrierText = try #require(carrier.encodedText())
        let decodedCarrier = try #require(PopopxMeshBridgeCarrier.decode(carrierText))
        #expect(decodedCarrier == carrier)
        #expect(decodedCarrier.recipientMeshFingerprint == remote.meshPublicKeyHex)
        #expect(decodedCarrier.recipientDeliveryRoute == remoteHeader)
        #expect(decodedCarrier.recipientDeliveryRoute == envelope.smpHeader)
        // Legacy carriers without the route fields still decode, with nil route.
        let legacyCarrier = try #require(PopopxMeshBridgeCarrier(
            messageId: upliftId,
            packetId: upliftId,
            ciphertext: ciphertext
        ))
        let legacyText = try #require(legacyCarrier.encodedText())
        let legacyDecoded = try #require(PopopxMeshBridgeCarrier.decode(legacyText))
        #expect(legacyDecoded.recipientMeshFingerprint == nil)
        #expect(legacyDecoded.recipientDeliveryRoute == nil)
        #expect(PopopxMeshBridgeCarrier(
            messageId: upliftId,
            ciphertext: ciphertext,
            recipientDeliveryRoute: PopopxMeshSMPDeliveryHeader(
                relayAddress: "https://not-smp.invalid",
                recipientKey: "x",
                queueID: nil
            )
        ) == nil)
        #expect(PopopxMeshBridgeCarrier(
            messageId: upliftId,
            ciphertext: ciphertext,
            recipientMeshFingerprint: "not-hex"
        ) == nil)

        // 4. Bridge has no contact for the remote: it writes the sealed text, unread and unchanged,
        //    to the route from the envelope through the anonymous SMP seam (production uses
        //    PopopxAnonymousSMPTransport.shared; a fresh instance keeps this test isolated).
        let transport = PopopxAnonymousSMPTransport()
        let fabric = BlindRelayFabric()
        transport.register(PopopxAnonymousSMPHandler { text, header in
            await fabric.deliverAnonymousText(text, to: header)
        })
        let route = try #require(decodedCarrier.recipientDeliveryRoute)
        let relayReference = try await transport.deliver(carrierText, to: route).get()
        #expect(relayReference == "relay-ref-1")
        let forwarded = try #require(await fabric.lastDelivery())
        #expect(forwarded.header == remoteHeader)
        #expect(forwarded.text == carrierText)

        // Bridge remembers which registered island sent this uplift so the receipt can go home.
        let senderHex = try #require(PopopxMeshBridgeCrypto.senderPublicKeyHex(in: decodedCarrier.ciphertext))
        #expect(senderHex == island.meshPublicKeyHex)
        let noted = await node.noteForwardedBridgeUplift(
            messageId: upliftId,
            islandMeshPublicKeyHex: senderHex,
            now: now
        )
        #expect(noted)
        let notedStranger = await node.noteForwardedBridgeUplift(
            messageId: "blind-uplift-unknown",
            islandMeshPublicKeyHex: remote.meshPublicKeyHex,
            now: now
        )
        #expect(!notedStranger)

        // 5. Remote receives the anonymous delivery: opens the inner payload and, because the
        //    sender is a stranger, routes it into a reserved standalone synthetic chat.
        let remoteCarrier = try #require(PopopxMeshBridgeCarrier.decode(forwarded.text))
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: remoteCarrier.ciphertext,
            messageId: remoteCarrier.messageId,
            recipient: remote
        ))
        #expect(opened.text == uplinkText)
        #expect(opened.senderMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(opened.replyBeacon == replyBeacon)
        let target = await PopopxMeshBridgeInboundRouting.target(
            opened: opened,
            relayContactId: 0,
            resolveSenderContactId: { _ in nil }
        )
        guard case let .bridgeIncoming(contactId: syntheticId) = target else {
            Issue.record("a stranger sender must land in a standalone bridge-incoming chat")
            return
        }
        #expect(syntheticId == PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(
            senderMeshPublicKeyHex: island.meshPublicKeyHex
        ))
        let firstIncoming = PopopxMeshBridgeInboundRouting.firstBridgeIncomingContactId
        #expect(syntheticId >= firstIncoming)
        #expect(syntheticId < firstIncoming + PopopxMeshBridgeInboundRouting.bridgeIncomingContactIdSpan)

        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-blindrelay-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = PopopxMeshSyntheticInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        )
        let inboundEntry = PopopxMeshSyntheticInboxMessage(
            localItemId: -1_800_000_000_000_001,
            messageId: upliftId,
            text: opened.text,
            senderPublicKey: try #require(opened.senderPublicKey),
            receivedAtMs: PopopxMeshReverseClock.millis(now),
            targetContactId: syntheticId
        )
        #expect(inboundEntry.isInbound)
        #expect(PopopxMeshSyntheticInboxJournal.journalled(inboundEntry, in: store))

        // 6. Remote answers with PPXBRG1_ACK: there is no relay contact to send through, so the
        //    receipt goes down the beacon's delivery route (the bridge's queue) anonymously.
        let receipt = try #require(PopopxMeshBridgeDeliveryReceipt(
            carrier: remoteCarrier,
            replyBeacon: opened.replyBeacon,
            now: now
        ))
        #expect(receipt.ack.ackedMessageId == upliftId)
        #expect(receipt.deliveryHeader == bridgeHeader)
        let receiptAttempt = await PopopxMeshBridgeReceiptSender.send(
            carrier: remoteCarrier,
            replyBeacon: opened.replyBeacon,
            fallbackRelayContactId: nil,
            now: now,
            resolveContactId: { _ in nil },
            send: { _, _ in
                Issue.record("a stranger receiver must not need a relay contact for PPXBRG1_ACK")
                return nil
            },
            cleanup: { _, _ in }
        )
        #expect(receiptAttempt == .noRelayContact)
        let ackReference = try await transport.deliver(receipt.ackText, to: receipt.deliveryHeader).get()
        #expect(ackReference == "relay-ref-2")
        let forwardedAck = try #require(await fabric.lastDelivery())
        #expect(forwardedAck.header == bridgeHeader)
        #expect(forwardedAck.text == receipt.ackText)

        // 7. Bridge internalizes the receipt row (sentinel contact, nothing visible is created) and
        //    relays the receipt to the island as a fresh sealed PPXREV1 carrier.
        let ackPlan = try await node.processInboundBridgeAck(
            text: forwardedAck.text,
            smpRow: sentinelRow,
            now: now
        ).get()
        #expect(ackPlan.ackedMessageId == upliftId)
        #expect(ackPlan.beaconId == replyBeacon.beaconId)
        #expect(ackPlan.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        let cleanupsAfterAck = await spy.cleanups
        #expect(cleanupsAfterAck == [BlindRelayCleanupCall(row: sentinelRow, mode: .cidmInternal)])
        let forwardedAckPlans = await spy.forwardedAcks
        #expect(forwardedAckPlans == [ackPlan])
        let ackCarrier = try #require(PopopxMeshReverseCarrier.decode(ackPlan.carrierText))
        #expect(ackCarrier.beaconId == replyBeacon.beaconId)
        #expect(ackCarrier.messageId != upliftId)
        #expect(ackCarrier.messageId.hasPrefix("ack-"))
        let strayAck = await node.processInboundBridgeAck(
            text: forwardedAck.text,
            smpRow: sentinelRow,
            now: now
        )
        #expect(failureError(strayAck) == .unknownBeacon)
        let malformedAck = await node.processInboundBridgeAck(
            text: "PPXBRG1_ACK:not-a-payload",
            smpRow: sentinelRow,
            now: now
        )
        #expect(failureError(malformedAck) == .invalidAck)

        // 8. Island opens the relayed receipt through the blind receiver: the double-tick ack text
        //    arrives once and a replayed carrier is reported as duplicate.
        let islandDedup = PopopxSharedMessageDeduplicator.inMemory()
        let islandInbox = BlindRelayDeliveryRecorder()
        let blindReceiver = PopopxMeshBlindRelayIslandReceiver(
            island: islandLedger,
            deduplicator: islandDedup,
            identityProvider: { island },
            deliver: { message in await islandInbox.deliver(message) },
            now: { clock.now },
            localIDProvider: { -9_100 }
        )
        let ackOutcome = try await blindReceiver.receive(
            carrierText: ackPlan.carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        ).get()
        guard case let .delivered(ackMessage) = ackOutcome else {
            Issue.record("the island must receive the relayed PPXBRG1_ACK")
            return
        }
        #expect(ackMessage.text == receipt.ackText)
        #expect(ackMessage.beaconId == replyBeacon.beaconId)
        #expect(ackMessage.senderPublicKey == bridge.publicKey)
        #expect(ackMessage.senderMeshPublicKeyHex == bridge.meshPublicKeyHex)
        #expect(PopopxMeshBridgeDeliveryAck.decode(ackMessage.text) == receipt.ack)
        let duplicateAck = try await blindReceiver.receive(
            carrierText: ackPlan.carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        ).get()
        guard case let .duplicate(duplicateId, duplicateBeacon) = duplicateAck else {
            Issue.record("a replayed receipt carrier must be a duplicate")
            return
        }
        #expect(duplicateId == ackCarrier.messageId)
        #expect(duplicateBeacon == replyBeacon.beaconId)
        let deliveredAfterAck = await islandInbox.messages
        #expect(deliveredAfterAck.count == 1)

        // 9. Remote sends a text reply from its standalone synthetic chat: sealed PPXREV1 carrier
        //    to the granted beacon's route, still with no relay contact.
        let responder = PopopxMeshReverseRemoteResponder(identityProvider: { remote }, now: { clock.now })
        let cached = await responder.cacheBeacon(replyBeacon, contactId: syntheticId, now: now)
        #expect(cached)
        let replyId = "blind-reply-0001"
        let replyText = "hi stranger, got it"
        let replyPlan = try #require(await responder.prepareReply(
            contactId: syntheticId,
            messageId: replyId,
            text: replyText,
            now: now
        ))
        #expect(replyPlan.beaconId == replyBeacon.beaconId)
        #expect(replyPlan.reverseHeader == bridgeHeader)
        #expect(replyPlan.reverseCarrierText.hasPrefix(PopopxMeshReverseCarrier.wirePrefix))
        let replyReference = try await transport.deliver(
            replyPlan.reverseCarrierText,
            to: replyPlan.reverseHeader
        ).get()
        #expect(replyReference == "relay-ref-3")
        let forwardedReply = try #require(await fabric.lastDelivery())
        #expect(forwardedReply.header == bridgeHeader)
        #expect(forwardedReply.text == replyPlan.reverseCarrierText)

        // Remote's own sent reply also survives a cold launch in the standalone chat ledger.
        let outboundEntry = try #require(PopopxMeshSyntheticInboxMessage.outbound(
            contactId: syntheticId,
            senderMeshPublicKeyHex: island.meshPublicKeyHex,
            localItemId: 1_800_000_000_250,
            messageId: replyId,
            text: replyText,
            sentAtMs: PopopxMeshReverseClock.millis(now.addingTimeInterval(1))
        ))
        #expect(PopopxMeshSyntheticInboxJournal.journalled(outboundEntry, in: store))

        // 10. Bridge validates the carrier against the blind registration table, cleans the
        //     sentinel row and forwards it to the island over BLE.
        let forwardPlan = try await node.processInboundCarrier(
            text: forwardedReply.text,
            smpRow: sentinelRow,
            now: now
        ).get()
        #expect(forwardPlan.beaconId == replyBeacon.beaconId)
        #expect(forwardPlan.messageId == replyId)
        #expect(forwardPlan.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(forwardPlan.islandPublicKey == island.publicKey)
        #expect(forwardPlan.carrierText == replyPlan.reverseCarrierText)
        let replay = await node.processInboundCarrier(
            text: forwardedReply.text,
            smpRow: sentinelRow,
            now: now
        )
        #expect(failureError(replay) == .replayedCarrier)

        // 11. Island opens the relayed reply: plaintext text, original remote sender, once.
        let replyOutcome = try await blindReceiver.receive(
            carrierText: forwardPlan.carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        ).get()
        guard case let .delivered(replyMessage) = replyOutcome else {
            Issue.record("the island must receive the relayed text reply")
            return
        }
        #expect(replyMessage.messageId == replyId)
        #expect(replyMessage.text == replyText)
        #expect(replyMessage.beaconId == replyBeacon.beaconId)
        #expect(replyMessage.senderPublicKey == remote.publicKey)
        #expect(replyMessage.senderMeshPublicKeyHex == remote.meshPublicKeyHex)
        let duplicateReply = try await blindReceiver.receive(
            carrierText: forwardPlan.carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        ).get()
        guard case .duplicate = duplicateReply else {
            Issue.record("a replayed reply carrier must be a duplicate")
            return
        }
        let deliveredAfterReply = await islandInbox.messages
        #expect(deliveredAfterReply.count == 2)
        #expect(deliveredAfterReply.last?.text == replyText)

        // 12. The stranger bridge never created a contact or chat: its ledgers are bounded
        //     in-memory records, its SMP rows were anonymous sentinels, and the remote's synthetic
        //     chat rebuilds as a single contact from the ledger on a cold launch.
        let bridgeGrants = await blindBridge.count(now: now)
        let tableCount = await table.count(now: now)
        #expect(bridgeGrants == 1)
        #expect(tableCount == 1)
        let allCleanups = await spy.cleanups
        #expect(allCleanups.count == 2)
        #expect(allCleanups.allSatisfy { $0.row.contactId == 0 && $0.row.itemId == 0 && $0.mode == .cidmInternal })
        let forwardedPlans = await spy.forwardedCarriers
        #expect(forwardedPlans == [forwardPlan])
        let coldRestore = PopopxMeshBridgeIncomingChatRestore.plan(messages: try store.messages())
        let coldContact = try #require(coldRestore.contacts.first)
        #expect(coldRestore.contacts.count == 1)
        #expect(coldContact.contactId == syntheticId)
        #expect(coldContact.senderMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(coldContact.inbound.map(\.messageId) == [upliftId])
        #expect(coldContact.outbound.map(\.messageId) == [replyId])
        #expect(coldContact.timeline.map(\.messageId) == [upliftId, replyId])
    }

    @Test("standalone bridge chat outbound replies persist, advance their status and rebuild with the inbound timeline on a cold launch")
    func syntheticInboxOutboundRepliesSurviveColdRestore() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-blindrelay-t2-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let fileURL = directory.appendingPathComponent(PopopxMeshSyntheticInboxStore.fileName)
        let store = PopopxMeshSyntheticInboxStore(fileURL: fileURL)
        let peerHex = island.meshPublicKeyHex
        let contactId = try #require(PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(
            senderMeshPublicKeyHex: peerHex
        ))

        let inbound = PopopxMeshSyntheticInboxMessage(
            localItemId: -1_800_000_000_010,
            messageId: "blind-inbound-0001",
            text: "hello from the island",
            senderPublicKey: island.publicKey,
            receivedAtMs: 1_800_000_000_000,
            targetContactId: contactId
        )
        #expect(PopopxMeshSyntheticInboxJournal.journalled(inbound, in: store))

        let outbound = try #require(PopopxMeshSyntheticInboxMessage.outbound(
            contactId: contactId,
            senderMeshPublicKeyHex: peerHex.uppercased(),
            localItemId: 1_800_000_000_250,
            messageId: "blind-reply-0001",
            text: "hi stranger, got it",
            sentAtMs: 1_800_000_000_250
        ))
        #expect(outbound.isOutbound)
        #expect(!outbound.isInbound)
        #expect(outbound.outboundStatus == .sent)
        #expect(outbound.senderMeshPublicKeyHex == peerHex)
        #expect(outbound.targetContactId == contactId)
        #expect(outbound.withOutboundStatus(.delivered).outboundStatus == .delivered)
        #expect(PopopxMeshSyntheticInboxJournal.journalled(outbound, in: store))
        #expect(PopopxMeshSyntheticInboxMessage.outbound(
            contactId: contactId,
            senderMeshPublicKeyHex: "zz",
            localItemId: 1,
            messageId: "x",
            text: "x",
            sentAtMs: 1
        ) == nil)
        #expect(PopopxMeshSyntheticInboxMessage.outbound(
            contactId: contactId,
            senderMeshPublicKeyHex: "",
            localItemId: 1,
            messageId: "x",
            text: "x",
            sentAtMs: 1
        ) == nil)

        // Cold launch: a fresh store instance reads the same file and rebuilds one contact timeline.
        let coldStore = PopopxMeshSyntheticInboxStore(fileURL: fileURL)
        let coldMessages = try coldStore.messages()
        #expect(coldMessages.count == 2)
        let plan = PopopxMeshBridgeIncomingChatRestore.plan(messages: coldMessages)
        let contact = try #require(plan.contacts.first)
        #expect(plan.contacts.count == 1)
        #expect(contact.contactId == contactId)
        #expect(contact.senderMeshPublicKeyHex == peerHex)
        #expect(contact.inbound.map(\.messageId) == ["blind-inbound-0001"])
        #expect(contact.outbound.map(\.messageId) == ["blind-reply-0001"])
        #expect(contact.timeline.map(\.messageId) == ["blind-inbound-0001", "blind-reply-0001"])
        #expect(contact.outbound.first?.outboundStatus == .sent)

        // Restore gate: the recorded target must be the deterministic synthetic chat of the key.
        let mismatched = PopopxMeshSyntheticInboxMessage(
            localItemId: -1_800_000_000_020,
            messageId: "blind-mismatch-0001",
            text: "x",
            senderPublicKey: island.publicKey,
            receivedAtMs: 1_800_000_000_100,
            targetContactId: contactId + 1
        )
        let gated = PopopxMeshBridgeIncomingChatRestore.plan(messages: [mismatched])
        #expect(gated.contacts.isEmpty)

        // Delivery ack advances the outbound status; only a journalled outbound row can move, once.
        #expect(try coldStore.setOutboundStatus(messageId: "blind-reply-0001", status: .delivered))
        #expect(try coldStore.setOutboundStatus(messageId: "blind-reply-0001", status: .delivered) == false)
        #expect(try coldStore.setOutboundStatus(messageId: "blind-inbound-0001", status: .delivered) == false)
        #expect(try coldStore.setOutboundStatus(messageId: "unknown", status: .delivered) == false)
        #expect(try coldStore.setOutboundStatus(messageId: "   ", status: .delivered) == false)
        let afterAckPlan = PopopxMeshBridgeIncomingChatRestore.plan(
            messages: try PopopxMeshSyntheticInboxStore(fileURL: fileURL).messages()
        )
        #expect(afterAckPlan.contacts.first?.outbound.first?.outboundStatus == .delivered)
        #expect(afterAckPlan.contacts.first?.timeline.count == 2)

        // Received-row restore never picks up an outbound reply, and the main-SMP copy merge only
        // matches inbound entries: an outbound reply is never promoted or removed by it.
        let pending = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: try coldStore.messages(),
            contactId: contactId,
            resolveSenderContactId: { _ in nil },
            existingSharedMessageIds: []
        )
        #expect(pending.map(\.messageId) == ["blind-inbound-0001"])
        let reverseStore = PopopxMeshReverseInboxStore(
            fileURL: directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        )
        let mergeOutbound = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: "blind-reply-0001",
            inboundContactId: contactId,
            syntheticStore: coldStore,
            reverseStore: reverseStore,
            resolveOwner: { _ in contactId }
        )
        #expect(!mergeOutbound.matched)
        #expect(coldStore.contains(messageId: "blind-reply-0001"))
        let mergeInbound = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
            messageId: "blind-inbound-0001",
            inboundContactId: contactId,
            syntheticStore: coldStore,
            reverseStore: reverseStore,
            resolveOwner: { _ in contactId }
        )
        #expect(mergeInbound.matched)
        #expect(mergeInbound.shouldRemoveSyntheticRows)
        #expect(!mergeInbound.crossContactRetained)
        #expect(!mergeInbound.suppressDuplicateInbound)
        #expect(coldStore.contains(messageId: "blind-inbound-0001") == false)
        #expect(coldStore.contains(messageId: "blind-reply-0001") == true)
    }

    @Test("synthetic inbox entries persisted before replies were journalled decode as inbound with no status")
    func legacySyntheticInboxEntriesDecodeAsInbound() throws {
        let key = Data(repeating: 0x7a, count: 32)
        let json = """
        {"localItemId":-7,"messageId":"legacy-0001","text":"old row",\
        "senderPublicKey":"\(key.base64EncodedString())","receivedAtMs":1800000000000,\
        "targetContactId":9000000001}
        """
        let decoded = try JSONDecoder().decode(
            PopopxMeshSyntheticInboxMessage.self,
            from: Data(json.utf8)
        )
        #expect(decoded.direction == .inbound)
        #expect(decoded.isInbound)
        #expect(!decoded.isOutbound)
        #expect(decoded.outboundStatus == nil)
        #expect(decoded.targetContactId == 9_000_000_001)
        #expect(decoded.senderMeshPublicKeyHex == key.popopxHex)
    }

    @Test("blind relay link deriver accepts connectable invitation links and rejects everything else")
    func blindRelayLinkDeriverAcceptsConnectableLinks() throws {
        let key = String(repeating: "A", count: 43)
        let shortLink = "https://relay.popopx.chat/a#\(key)"
        let popopxLink = "popopx:/c#\(String(repeating: "B", count: 43))?h=relay.popopx.chat%2Cbackup.popopx.chat"
        let fullLink = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.popopx.chat%2Fqueue-target"

        let shortHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: shortLink))
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: shortHeader) == shortLink)
        let popopxHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: popopxLink))
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: popopxHeader) == popopxLink)
        let fullHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: fullLink))
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: fullHeader) == fullLink)

        // Surrounding whitespace is trimmed before the link is returned.
        let paddedHeader = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.popopx.chat",
            recipientKey: "  \(shortLink)\n",
            queueID: shortLink
        )
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: paddedHeader) == shortLink)

        // A bare queue key, an invalid short link, a wrong scheme and an oversized key are rejected.
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: bridgeHeader) == nil)
        let badShort = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.popopx.chat",
            recipientKey: "https://relay.popopx.chat/a#short",
            queueID: nil
        )
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: badShort) == nil)
        let httpLink = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.popopx.chat",
            recipientKey: "http://relay.popopx.chat/a#\(key)",
            queueID: nil
        )
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: httpLink) == nil)
        let oversized = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.popopx.chat",
            recipientKey: "https://relay.popopx.chat/a#"
                + String(repeating: "A", count: PopopxMeshBridgeLimits.maxHeaderFieldBytes),
            queueID: nil
        )
        #expect(!oversized.isValid)
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: oversized) == nil)
        let invalidHeader = PopopxMeshSMPDeliveryHeader(
            relayAddress: "http://relay.popopx.chat",
            recipientKey: shortLink,
            queueID: nil
        )
        #expect(!invalidHeader.isValid)
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: invalidHeader) == nil)
    }

    @Test("minted one-time return link becomes the grant beacon's reply header and resolves back to the same link")
    func mintedReturnLinkRoundTripsThroughGrant() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let clock = BlindRelayClock(now)
        let key = String(repeating: "C", count: 43)
        let mintedLink = "https://relay.popopx.chat/r#\(key)"
        let mintedHeader = try #require(PopopxBlindRelayReturnHeader.header(forMintedLink: mintedLink))
        #expect(mintedHeader.relayAddress == "smp://relay.popopx.chat")
        #expect(mintedHeader.recipientKey == mintedLink)
        #expect(mintedHeader.queueID == mintedLink)
        #expect(mintedHeader.isValid)
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: mintedHeader) == mintedLink)
        let paddedHeader = try #require(PopopxBlindRelayReturnHeader.header(forMintedLink: "  \(mintedLink)\n"))
        #expect(paddedHeader == mintedHeader)

        let fullLink = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.popopx.chat%2Fqueue-target"
        let fullHeader = try #require(PopopxBlindRelayReturnHeader.header(forMintedLink: fullLink))
        #expect(fullHeader.relayAddress == "smp://targetKey@relay.popopx.chat/queue-target")
        #expect(fullHeader.recipientKey == fullLink)
        #expect(fullHeader.queueID == fullLink)
        #expect(fullHeader.isValid)

        #expect(PopopxBlindRelayReturnHeader.header(forMintedLink: "") == nil)
        #expect(PopopxBlindRelayReturnHeader.header(forMintedLink: "   ") == nil)
        #expect(PopopxBlindRelayReturnHeader.header(forMintedLink: "queue-bridge") == nil)
        #expect(PopopxBlindRelayReturnHeader.header(forMintedLink: "https://relay.popopx.chat/a#short") == nil)
        #expect(PopopxBlindRelayReturnHeader.header(forMintedLink: "http://relay.popopx.chat/a#\(key)") == nil)

        // The bridge resolves the minted link as the beacon's queue id and hands the island the
        // same link back as the reply header's recipient key.
        let ledger = PopopxMeshBlindRelayIsland(
            admissionProvider: { _ in true },
            now: { clock.now },
            beaconIDProvider: { "beacon-minted-0001" },
            nonceProvider: { Data(repeating: 0x73, count: 16) }
        )
        let bundle = try await ledger.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandIdentity: island,
            ttlSec: 600,
            now: now
        ).get()
        let table = PopopxMeshReverseBeaconTable(trustedProvider: { _ in true }, now: { clock.now })
        let blindBridge = PopopxMeshBlindRelayBridge(table: table, now: { clock.now })
        let grant = try await blindBridge.registerIsland(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            returnHeader: mintedHeader,
            now: now
        ).get()
        #expect(grant.replyBeacon.queueId == mintedLink)
        #expect(grant.replyBeacon.relayAddress == "smp://relay.popopx.chat")
        let replyHeader = try #require(grant.replyBeacon.deliveryHeader)
        #expect(replyHeader == mintedHeader)
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: replyHeader) == mintedLink)
    }

    @Test("hidden route registry hides bound contacts and connections, tombstones settled ids and sweeps expired routes")
    func hiddenRoutesLifecycleAndCaps() throws {
        let clock = BlindRelayClock(Date(timeIntervalSince1970: 1_800_000_000))
        let baseMs = PopopxMeshReverseClock.millis(clock.now)
        let routes = PopopxBlindRelayHiddenRoutes(nowMs: { PopopxMeshReverseClock.millis(clock.now) })
        defer { routes.reset() }

        #expect(routes.register(routeId: "", link: "x", expiresAtMs: baseMs + 1000) == nil)
        #expect(routes.register(routeId: "r0", link: "   ", expiresAtMs: baseMs + 1000) == nil)
        #expect(routes.register(routeId: "r0", link: "x", expiresAtMs: baseMs) == nil)
        #expect(routes.register(routeId: String(repeating: "r", count: 129), link: "x", expiresAtMs: baseMs + 1000) == nil)

        let expires = baseMs + 60_000
        let link = "https://relay.popopx.chat/a#key"
        let registered = try #require(routes.register(
            routeId: " route-1 ",
            link: " \(link) ",
            beaconId: "beacon-1",
            expiresAtMs: expires
        ))
        #expect(registered.routeId == "route-1")
        #expect(registered.link == link)
        #expect(registered.contactId == nil)
        #expect(registered.beaconId == "beacon-1")
        #expect(registered.createdAtMs == baseMs)
        #expect(registered.expiresAtMs == expires)
        #expect(routes.count == 1)
        #expect(!routes.hides(contactId: 11))
        #expect(!routes.hides(connectionId: 21))

        // A registration can fill in the connection and beacon; only live routes answer lookups.
        let filled = try #require(routes.register(
            routeId: "route-1",
            link: link,
            connectionId: 21,
            beaconId: "beacon-2",
            expiresAtMs: expires
        ))
        #expect(filled.connectionId == 21)
        #expect(filled.beaconId == "beacon-2")
        #expect(routes.route(routeId: "route-1") == filled)
        #expect(routes.route(forConnectionId: 21) == filled)
        #expect(routes.route(forLink: link) == filled)
        #expect(routes.route(forLink: "https://relay.popopx.chat/a#other") == nil)
        #expect(routes.route(routeId: "missing") == nil)
        #expect(routes.activeRoutes() == [filled])
        #expect(routes.hides(connectionId: 21))

        // claimConnection adopts the contact id of a bound connection; late duplicates stay hidden.
        #expect(routes.claimConnection(21, contactId: 11))
        #expect(routes.claimConnection(21, contactId: 12))
        #expect(routes.hides(contactId: 11))
        #expect(!routes.hides(contactId: 12))
        #expect(routes.route(forContactId: 11)?.contactId == 11)
        #expect(routes.route(forContactId: 12) == nil)
        #expect(!routes.claimConnection(99, contactId: 14))
        #expect(routes.bindContact(routeId: "route-1", contactId: 11))
        #expect(!routes.bindContact(routeId: "route-1", contactId: 12))
        #expect(!routes.bindContact(routeId: "missing", contactId: 13))
        #expect(!routes.bindConnection(routeId: "route-1", connectionId: 22))
        #expect(!routes.bindConnection(routeId: "missing", connectionId: 22))
        #expect(!routes.bindBeacon(routeId: "route-1", beaconId: "   ", expiresAtMs: expires))
        #expect(!routes.bindBeacon(routeId: "missing", beaconId: "beacon-x", expiresAtMs: expires))
        #expect(routes.bindBeacon(routeId: "route-1", beaconId: "beacon-3", expiresAtMs: expires + 5_000))
        #expect(routes.route(routeId: "route-1")?.expiresAtMs == expires + 5_000)
        #expect(routes.route(routeId: "route-1")?.beaconId == "beacon-3")

        // finish: record-bound ids win over the passed ids, and both become tombstones.
        let retired = try #require(routes.finish(routeId: "route-1", contactId: 99, connectionId: 98))
        #expect(retired.contactId == 11)
        #expect(retired.connectionId == 21)
        #expect(routes.count == 0)
        #expect(routes.route(routeId: "route-1") == nil)
        #expect(routes.hides(contactId: 11))
        #expect(routes.hides(connectionId: 21))
        #expect(!routes.hides(contactId: 99))
        #expect(routes.claimConnection(21, contactId: 15))
        #expect(routes.tombstoneCount == 1)
        #expect(routes.finish(routeId: "route-1") == nil)
        #expect(routes.finish(routeId: "missing", contactId: 60, connectionId: 61) == nil)
        #expect(!routes.hides(contactId: 60))
        #expect(!routes.hides(connectionId: 61))

        // abandon tombstones only what was already bound.
        let abandonUnbound = try #require(routes.register(routeId: "route-2", link: "link-2", expiresAtMs: expires))
        #expect(abandonUnbound.contactId == nil)
        #expect(routes.abandon(routeId: "route-2")?.routeId == "route-2")
        #expect(routes.count == 0)
        #expect(routes.tombstoneCount == 1)
        _ = try #require(routes.register(routeId: "route-3", link: "link-3", connectionId: 31, expiresAtMs: expires))
        #expect(routes.bindContact(routeId: "route-3", contactId: 32))
        let abandonedBound = try #require(routes.abandon(routeId: "route-3"))
        #expect(abandonedBound.contactId == 32)
        #expect(abandonedBound.connectionId == 31)
        #expect(routes.hides(contactId: 32))
        #expect(routes.hides(connectionId: 31))

        // Expired routes stop answering link lookups but stay hidden until pruned.
        let expiry = baseMs + 2_000
        _ = try #require(routes.register(routeId: "route-4", link: "link-4", connectionId: 41, expiresAtMs: expiry))
        #expect(routes.bindContact(routeId: "route-4", contactId: 42))
        clock.advance(3)
        #expect(routes.route(forLink: "link-4") == nil)
        #expect(routes.route(routeId: "route-4") != nil)
        #expect(routes.activeRoutes().isEmpty)
        #expect(routes.hides(contactId: 42))
        let purged = routes.pruneExpired()
        #expect(purged.map(\.routeId) == ["route-4"])
        #expect(purged.first == PopopxBlindRelayHiddenRoute(
            routeId: "route-4",
            link: "link-4",
            contactId: 42,
            connectionId: 41,
            beaconId: nil,
            createdAtMs: baseMs,
            expiresAtMs: expiry
        ))
        #expect(routes.hides(contactId: 42))
        #expect(routes.hides(connectionId: 41))
        #expect(routes.pruneExpired().isEmpty)

        // drainAll returns the remaining routes in id order and clears the registry.
        _ = try #require(routes.register(routeId: "route-6", link: "link-6", expiresAtMs: expires))
        _ = try #require(routes.register(routeId: "route-5", link: "link-5", connectionId: 51, expiresAtMs: expires))
        #expect(routes.bindContact(routeId: "route-5", contactId: 52))
        let drained = routes.drainAll()
        #expect(drained.map(\.routeId) == ["route-5", "route-6"])
        #expect(drained.first?.contactId == 52)
        #expect(routes.count == 0)
        #expect(routes.drainAll().isEmpty)

        // Tombstones expire after the TTL (strictly greater) and then hide nothing.
        clock.advance(3_600)
        #expect(routes.tombstoneCount >= 1)
        #expect(routes.hides(contactId: 52))
        clock.advance(1)
        #expect(routes.tombstoneCount == 0)
        #expect(!routes.hides(contactId: 52))
        #expect(!routes.hides(connectionId: 51))

        // Capacity: the 65th live route is refused while updating an existing route still works.
        let capped = PopopxBlindRelayHiddenRoutes(nowMs: { baseMs })
        defer { capped.reset() }
        for index in 0..<PopopxBlindRelayHiddenRoutes.maximumActive {
            #expect(capped.register(routeId: "cap-\(index)", link: "link-\(index)", expiresAtMs: baseMs + 10_000) != nil)
        }
        #expect(capped.count == PopopxBlindRelayHiddenRoutes.maximumActive)
        #expect(capped.register(routeId: "cap-overflow", link: "link-overflow", expiresAtMs: baseMs + 10_000) == nil)
        let updated = capped.register(routeId: "cap-0", link: "link-0-updated", expiresAtMs: baseMs + 20_000)
        #expect(updated?.link == "link-0-updated")
        #expect(capped.count == PopopxBlindRelayHiddenRoutes.maximumActive)

        // Tombstone capacity keeps the newest entries and evicts the oldest.
        let tombClock = BlindRelayClock(Date(timeIntervalSince1970: 1_800_000_000))
        let manyTombstones = PopopxBlindRelayHiddenRoutes(nowMs: { PopopxMeshReverseClock.millis(tombClock.now) })
        defer { manyTombstones.reset() }
        let tombstoneTotal = PopopxBlindRelayHiddenRoutes.maximumTombstones + 4
        for index in 0..<tombstoneTotal {
            let routeId = "tomb-\(index)"
            _ = manyTombstones.register(routeId: routeId, link: "link-\(index)", expiresAtMs: baseMs + 10_000)
            #expect(manyTombstones.bindContact(routeId: routeId, contactId: Int64(index + 1)))
            _ = manyTombstones.finish(routeId: routeId)
            tombClock.advance(0.001)
        }
        #expect(manyTombstones.count == 0)
        #expect(manyTombstones.tombstoneCount == PopopxBlindRelayHiddenRoutes.maximumTombstones)
        #expect(!manyTombstones.hides(contactId: 1))
        #expect(!manyTombstones.hides(contactId: 4))
        #expect(manyTombstones.hides(contactId: 5))
        #expect(manyTombstones.hides(contactId: Int64(tombstoneTotal)))

        capped.reset()
        #expect(capped.count == 0 && capped.tombstoneCount == 0)
    }

    @Test("hidden routes survive a relaunch: records, claims, tombstones and the expiry sweep persist through the ledger file")
    func hiddenRoutesSurviveRelaunch() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-hidden-routes-\(UUID().uuidString)", isDirectory: true)
        let storeURL = directory.appendingPathComponent(PopopxBlindRelayHiddenRoutes.fileName)
        defer { try? FileManager.default.removeItem(at: directory) }
        let clock = BlindRelayClock(Date(timeIntervalSince1970: 1_800_000_000))
        let nowMs: @Sendable () -> Int64 = { PopopxMeshReverseClock.millis(clock.now) }
        let baseMs = PopopxMeshReverseClock.millis(clock.now)
        let liveLink = "https://relay.popopx.chat/a#live"
        let expiredLink = "https://relay.popopx.chat/a#expired"

        let first = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        // Live route: the return-link connection the core assigned, then the contact that claimed it.
        _ = try #require(first.register(
            routeId: "route-live",
            link: liveLink,
            connectionId: 31,
            beaconId: "beacon-live",
            expiresAtMs: baseMs + 600_000
        ))
        #expect(first.claimConnection(31, contactId: 301))
        // Second route: no contact claimed before the relaunch, and its TTL will have run out.
        _ = try #require(first.register(
            routeId: "route-expired",
            link: expiredLink,
            connectionId: 41,
            expiresAtMs: baseMs + 1_000
        ))
        // Settled route: finish writes a tombstone that must outlive the relaunch.
        _ = try #require(first.register(
            routeId: "route-settled",
            link: "https://relay.popopx.chat/a#settled",
            connectionId: 51,
            expiresAtMs: baseMs + 600_000
        ))
        #expect(first.bindContact(routeId: "route-settled", contactId: 511))
        #expect(first.finish(routeId: "route-settled")?.contactId == 511)
        // Abandoned route: only the already-bound connection is tombstoned.
        _ = try #require(first.register(
            routeId: "route-abandoned",
            link: "https://relay.popopx.chat/a#abandoned",
            connectionId: 61,
            expiresAtMs: baseMs + 600_000
        ))
        #expect(first.abandon(routeId: "route-abandoned")?.connectionId == 61)
        #expect(FileManager.default.fileExists(atPath: storeURL.path))

        // Relaunch two seconds later: a fresh instance reads the file and still hides every bound id.
        clock.advance(2)
        let second = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(second.count == 2)
        #expect(second.tombstoneCount == 2)
        #expect(second.hides(contactId: 301))
        #expect(second.hides(connectionId: 31))
        #expect(second.hides(contactId: 511))
        #expect(second.hides(connectionId: 51))
        #expect(second.hides(connectionId: 61))
        #expect(!second.hides(contactId: 401))
        // The expired record keeps its connection hidden until the sweep, but is no longer a live lookup.
        #expect(second.route(routeId: "route-expired") != nil)
        #expect(second.route(forLink: liveLink)?.routeId == "route-live")
        #expect(second.route(forLink: expiredLink) == nil)
        #expect(second.route(routeId: "route-settled") == nil)
        #expect(second.route(routeId: "route-abandoned") == nil)

        // Claiming after a relaunch binds the contact and persists it for the next launch.
        #expect(second.claimConnection(41, contactId: 401))
        let third = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(third.hides(contactId: 401))
        #expect(third.route(forContactId: 401)?.routeId == "route-expired")
        // The sweep retires the expired route into a tombstone that survives the next relaunch too.
        let swept = third.pruneExpired()
        #expect(swept.map(\.routeId) == ["route-expired"])
        #expect(swept.first?.contactId == 401)
        let fourth = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(fourth.count == 1)
        #expect(fourth.route(routeId: "route-expired") == nil)
        #expect(fourth.hides(connectionId: 41))
        #expect(fourth.tombstoneCount == 3)

        // reset clears the file, so the next launch starts empty.
        fourth.reset()
        let fifth = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(fifth.count == 0)
        #expect(fifth.tombstoneCount == 0)
        #expect(!fifth.hides(contactId: 301))
    }

    @Test("hidden route ledger tolerates missing, corrupt and foreign-schema files and re-validates records")
    func hiddenRouteLedgerValidation() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-hidden-routes-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let storeURL = directory.appendingPathComponent(PopopxBlindRelayHiddenRoutes.fileName)
        let nowMs: @Sendable () -> Int64 = { 1_800_000_000_000 }

        // Missing file.
        let missing = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(missing.count == 0)
        // Corrupt file.
        try Data("not json".utf8).write(to: storeURL)
        #expect(PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs).count == 0)
        // Foreign schema version.
        try Data(#"{"schemaVersion":99,"records":[],"tombstones":[]}"#.utf8).write(to: storeURL)
        #expect(PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs).count == 0)
        // Invalid and duplicate records: only valid, first-seen route ids survive.
        let payload = """
        {"schemaVersion":1,"records":[
          {"routeId":"","link":"l","createdAtMs":1,"expiresAtMs":9999999999999},
          {"routeId":"ok","link":"l-ok","connectionId":7,"createdAtMs":1,"expiresAtMs":9999999999999},
          {"routeId":"ok","link":"l-dup","connectionId":8,"createdAtMs":1,"expiresAtMs":9999999999999}
        ],"tombstones":[]}
        """
        try Data(payload.utf8).write(to: storeURL)
        let loaded = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(loaded.count == 1)
        #expect(loaded.route(routeId: "ok") != nil)
        #expect(loaded.hides(connectionId: 7) || loaded.hides(connectionId: 8))
        #expect(PopopxBlindRelayHiddenRoutes.fileName == "blind_relay_hidden_routes.json")
    }

    @Test("production handler runs the hidden-route closed loop: register, silent deliver, settle and destroy")
    func productionHandlerClosedLoopSettlesAndDestroys() async throws {
        let nowMs: Int64 = 1_800_000_000_000
        let key = String(repeating: "A", count: 43)
        let link = "https://relay.popopx.chat/a#\(key)"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))

        // Temporary delivery: the registered route settles into tombstones and the host destroys it once.
        let routes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { routes.reset() }
        let host = BlindRelaySilentHostFake(
            outcome: .success(PopopxBlindRelayDelivery(
                contactId: 501,
                connectionId: 77,
                temporary: true,
                sentItemIds: [11]
            ))
        )
        let sequence = BlindRelayIDSequence(["route-1", "route-2"])
        let handler = PopopxBlindRelayProductionHandler(
            host: host,
            routes: routes,
            timeout: 12,
            nowMs: { nowMs },
            routeIDProvider: { sequence.next() }
        )
        let delivered = await handler.deliverAnonymousText("  PPXBRG1:payload  ", to: header)
        let reference = try delivered.get()
        #expect(reference == "smp-anon-route-1")
        let calls = await host.deliveries
        #expect(calls == [
            BlindRelaySilentHostFake.DeliveryCall(
                text: "PPXBRG1:payload",
                link: link,
                routeId: "route-1",
                timeout: 12
            )
        ])
        // Temporary delivery: the route is retained (bound ids stay hidden) until the remote receipt
        // settles it — the host must not destroy the anonymous connection on send settlement.
        let destroyedBeforeAck = await host.destroyed
        #expect(destroyedBeforeAck.isEmpty)
        #expect(routes.count == 1)
        #expect(routes.hides(contactId: 501))
        #expect(routes.hides(connectionId: 77))
        #expect(routes.tombstoneCount == 0)
        let retained = try #require(routes.route(routeId: "route-1"))
        #expect(retained.contactId == 501)
        #expect(retained.connectionId == 77)
        #expect(retained.link == link)
        let mintedDuringDelivery = await host.mintRequests
        #expect(mintedDuringDelivery.isEmpty)

        // The remote receipt arrives: the route settles into a tombstone and the host destroys it once.
        let retired = try #require(routes.finish(routeId: "route-1", contactId: 501, connectionId: 77))
        await host.destroySilently(retired)
        let destroyed = await host.destroyed
        #expect(destroyed.count == 1)
        #expect(destroyed.first?.routeId == "route-1")
        #expect(destroyed.first?.link == link)
        #expect(destroyed.first?.contactId == 501)
        #expect(destroyed.first?.connectionId == 77)
        #expect(routes.count == 0)
        #expect(routes.hides(contactId: 501))
        #expect(routes.hides(connectionId: 77))
        #expect(routes.tombstoneCount == 1)

        // Bound ids win over the delivery's ids and only the bound ids are tombstoned.
        let boundRoutes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { boundRoutes.reset() }
        let bindingHost = BlindRelaySilentHostFake(
            outcome: .success(PopopxBlindRelayDelivery(
                contactId: 901,
                connectionId: 89,
                temporary: true,
                sentItemIds: []
            )),
            routes: boundRoutes,
            bindContactId: 900,
            bindConnectionId: 88
        )
        let boundHandler = PopopxBlindRelayProductionHandler(
            host: bindingHost,
            routes: boundRoutes,
            nowMs: { nowMs },
            routeIDProvider: { "route-bound" }
        )
        let boundResult = await boundHandler.deliverAnonymousText("PPXBRG1:payload", to: header)
        let boundReference = try boundResult.get()
        #expect(boundReference == "smp-anon-route-bound")
        #expect(boundRoutes.count == 1)
        #expect(boundRoutes.hides(contactId: 900))
        #expect(boundRoutes.hides(connectionId: 88))
        #expect(!boundRoutes.hides(contactId: 901))
        #expect(!boundRoutes.hides(connectionId: 89))
        #expect(boundRoutes.tombstoneCount == 0)
        let boundRetained = try #require(boundRoutes.route(routeId: "route-bound"))
        #expect(boundRetained.contactId == 900)
        #expect(boundRetained.connectionId == 88)
        let boundDestroyed = await bindingHost.destroyed
        #expect(boundDestroyed.isEmpty)

        // Direct (pre-existing) contact delivery: nothing to destroy and no tombstone.
        let directRoutes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { directRoutes.reset() }
        let directHost = BlindRelaySilentHostFake(
            outcome: .success(PopopxBlindRelayDelivery(
                contactId: 601,
                connectionId: 71,
                temporary: false,
                sentItemIds: [5]
            ))
        )
        let directHandler = PopopxBlindRelayProductionHandler(
            host: directHost,
            routes: directRoutes,
            nowMs: { nowMs },
            routeIDProvider: { "route-direct" }
        )
        let directResult = await directHandler.deliverAnonymousText("PPXBRG1:payload", to: header)
        let directReference = try directResult.get()
        #expect(directReference == "smp-anon-route-direct")
        #expect(directRoutes.count == 0)
        #expect(directRoutes.tombstoneCount == 0)
        #expect(!directRoutes.hides(contactId: 601))
        #expect(!directRoutes.hides(connectionId: 71))
        let directDestroyed = await directHost.destroyed
        #expect(directDestroyed.isEmpty)

        // Failure after binding still destroys the temporary contact/connection and reports the code.
        let failRoutes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { failRoutes.reset() }
        let failHost = BlindRelaySilentHostFake(
            outcome: .failure(.sendTimedOut),
            routes: failRoutes,
            bindContactId: 701,
            bindConnectionId: 72
        )
        let failHandler = PopopxBlindRelayProductionHandler(
            host: failHost,
            routes: failRoutes,
            nowMs: { nowMs },
            routeIDProvider: { "route-fail" }
        )
        let failed = await failHandler.deliverAnonymousText("PPXBRG1:payload", to: header)
        #expect(failureError(failed) == .deliveryRejected(code: "send_timed_out"))
        #expect(failRoutes.count == 0)
        #expect(failRoutes.hides(contactId: 701))
        #expect(failRoutes.hides(connectionId: 72))
        let failDestroyed = await failHost.destroyed
        #expect(failDestroyed.count == 1)
        #expect(failDestroyed.first?.contactId == 701)
        #expect(failDestroyed.first?.connectionId == 72)

        // Failure before any bind: no destroy call and no tombstone.
        let unboundRoutes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { unboundRoutes.reset() }
        let unboundHost = BlindRelaySilentHostFake(outcome: .failure(.connectFailed))
        let unboundHandler = PopopxBlindRelayProductionHandler(
            host: unboundHost,
            routes: unboundRoutes,
            nowMs: { nowMs },
            routeIDProvider: { "route-unbound" }
        )
        let connectFailed = await unboundHandler.deliverAnonymousText("PPXBRG1:payload", to: header)
        #expect(failureError(connectFailed) == .deliveryRejected(code: "connect_failed"))
        #expect(unboundRoutes.count == 0)
        #expect(unboundRoutes.tombstoneCount == 0)
        let unboundDestroyed = await unboundHost.destroyed
        #expect(unboundDestroyed.isEmpty)

        // Invalid text and non-connectable or invalid headers are rejected before registering a route.
        let noLink = await unboundHandler.deliverAnonymousText("PPXBRG1:payload", to: bridgeHeader)
        #expect(failureError(noLink) == .deliveryRejected(code: "no_connectable_link"))
        let invalidHeader = PopopxMeshSMPDeliveryHeader(
            relayAddress: "http://insecure.invalid",
            recipientKey: link,
            queueID: nil
        )
        let invalidHeaderResult = await unboundHandler.deliverAnonymousText("PPXBRG1:payload", to: invalidHeader)
        #expect(failureError(invalidHeaderResult) == .deliveryRejected(code: "no_connectable_link"))
        let emptyText = await unboundHandler.deliverAnonymousText("   ", to: header)
        #expect(failureError(emptyText) == .invalidEnvelope)
        let oversizedText = await unboundHandler.deliverAnonymousText(
            String(repeating: "A", count: PopopxMeshReverseLimits.maxCarrierTextBytes + 1),
            to: header
        )
        #expect(failureError(oversizedText) == .invalidEnvelope)
        let rejectedCalls = await unboundHost.deliveries
        #expect(rejectedCalls.map(\.routeId) == ["route-unbound"])
        #expect(unboundRoutes.count == 0)

        // A full hidden-route registry refuses new deliveries without calling the host.
        let fullRoutes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { fullRoutes.reset() }
        for index in 0..<PopopxBlindRelayHiddenRoutes.maximumActive {
            #expect(fullRoutes.register(
                routeId: "full-\(index)",
                link: "link-\(index)",
                expiresAtMs: nowMs + 60_000
            ) != nil)
        }
        let fullHost = BlindRelaySilentHostFake(
            outcome: .success(PopopxBlindRelayDelivery(contactId: 1, connectionId: 1, temporary: true, sentItemIds: []))
        )
        let fullHandler = PopopxBlindRelayProductionHandler(
            host: fullHost,
            routes: fullRoutes,
            nowMs: { nowMs },
            routeIDProvider: { "route-overflow" }
        )
        let fullResult = await fullHandler.deliverAnonymousText("PPXBRG1:payload", to: header)
        #expect(failureError(fullResult) == .deliveryRejected(code: "hidden_routes_full"))
        #expect(fullRoutes.count == PopopxBlindRelayHiddenRoutes.maximumActive)
        let fullCalls = await fullHost.deliveries
        #expect(fullCalls.isEmpty)
    }

    @Test("registered production handler completes the hidden route lifecycle through the anonymous SMP transport")
    func anonymousTransportWithProductionHandlerClosedLoop() async throws {
        let nowMs: Int64 = 1_800_000_000_000
        let key = String(repeating: "A", count: 43)
        let link = "https://relay.popopx.chat/a#\(key)"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        let routes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { routes.reset() }
        let host = BlindRelaySilentHostFake(
            outcome: .success(PopopxBlindRelayDelivery(
                contactId: 801,
                connectionId: 81,
                temporary: true,
                sentItemIds: [1]
            ))
        )
        let transport = PopopxAnonymousSMPTransport()
        transport.register(
            PopopxBlindRelayProductionHandler(
                host: host,
                routes: routes,
                nowMs: { nowMs },
                routeIDProvider: { "route-transport" }
            )
        )
        defer { transport.register(nil) }

        #expect(transport.currentHandler() != nil)
        let result = await transport.deliver("  PPXBRG1:payload  ", to: header)
        let reference = try result.get()
        #expect(reference == "smp-anon-route-transport")
        let deliveries = await host.deliveries
        #expect(deliveries.map(\.routeId) == ["route-transport"])
        #expect(deliveries.map(\.link) == [link])
        #expect(deliveries.map(\.text) == ["PPXBRG1:payload"])
        #expect(deliveries.map(\.timeout) == [30])
        let destroyed = await host.destroyed
        #expect(destroyed.isEmpty)
        #expect(routes.count == 1)
        #expect(routes.hides(contactId: 801))
        #expect(routes.hides(connectionId: 81))
        #expect(routes.tombstoneCount == 0)
        let retained = try #require(routes.route(routeId: "route-transport"))
        #expect(retained.contactId == 801)
        #expect(retained.connectionId == 81)
    }

    @Test("a retained temporary route sweeps on TTL expiry and keeps both bound ids hidden as tombstones")
    func retainedTemporaryRouteSweepsOnExpiry() async throws {
        let epoch = BlindRelayEpoch(1_800_000_000_000)
        let key = String(repeating: "A", count: 43)
        let link = "https://relay.popopx.chat/a#\(key)"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        let routes = PopopxBlindRelayHiddenRoutes(nowMs: { epoch.nowMs })
        defer { routes.reset() }
        let host = BlindRelaySilentHostFake(
            outcome: .success(PopopxBlindRelayDelivery(
                contactId: 611,
                connectionId: 61,
                temporary: true,
                sentItemIds: []
            ))
        )
        let handler = PopopxBlindRelayProductionHandler(
            host: host,
            routes: routes,
            nowMs: { epoch.nowMs },
            routeIDProvider: { "route-retained" }
        )
        let result = await handler.deliverAnonymousText("PPXBRG1:payload", to: header)
        #expect(try result.get() == "smp-anon-route-retained")
        #expect(routes.count == 1)
        #expect(routes.hides(contactId: 611))
        #expect(routes.hides(connectionId: 61))
        #expect(routes.pruneExpired().isEmpty)
        let ttlMs = Int64(PopopxMeshReverseLimits.defaultTTLSeconds) * 1_000
        epoch.advance(ttlMs - 1)
        #expect(routes.pruneExpired().isEmpty)
        epoch.advance(1)
        let swept = routes.pruneExpired()
        #expect(swept.map(\.routeId) == ["route-retained"])
        #expect(swept.first?.contactId == 611)
        #expect(swept.first?.connectionId == 61)
        #expect(routes.count == 0)
        #expect(routes.hides(contactId: 611))
        #expect(routes.hides(connectionId: 61))
        #expect(routes.tombstoneCount == 1)
        let destroyed = await host.destroyed
        #expect(destroyed.isEmpty)
    }

    @Test("friend reply to a bridged message rides the reply_beacon return link with the same shared_msg_id")
    func friendReplyToBridgedMessageRidesReplyBeaconReturnLink() async throws {
        let nowMs: Int64 = 1_800_000_000_000
        let now = Date(timeIntervalSince1970: TimeInterval(nowMs) / 1_000)
        let key = String(repeating: "A", count: 43)
        let returnLink = "https://relay.popopx.chat/a#\(key)"
        let returnHeader = try #require(PopopxBlindRelayReturnHeader.header(forMintedLink: returnLink))
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-friend-0001",
            relayAddress: returnHeader.relayAddress,
            queueId: returnLink,
            islandPublicKey: island.publicKey,
            expiresAt: nowMs + 600_000
        ))
        let sharedId = "friend-reply-shared-0001"
        let responder = PopopxMeshReverseRemoteResponder(identityProvider: { remote }, now: { now })
        let cached = await responder.cacheBeacon(beacon, contactId: 42, now: now)
        #expect(cached)
        let plan = try #require(await responder.prepareReply(
            contactId: 42,
            messageId: sharedId,
            text: "got it, replying from the friend chat",
            now: now
        ))
        #expect(plan.messageId == sharedId)
        #expect(plan.beaconId == beacon.beaconId)
        #expect(plan.reverseHeader == returnHeader)
        #expect(plan.reverseHeader.recipientKey == returnLink)
        #expect(plan.reverseCarrierText.hasPrefix(PopopxMeshReverseCarrier.wirePrefix))
        let carrier = try #require(PopopxMeshReverseCarrier.decode(plan.reverseCarrierText))
        #expect(carrier.messageId == sharedId)
        #expect(carrier.packetId == sharedId)
        #expect(carrier.beaconId == beacon.beaconId)

        let routes = PopopxBlindRelayHiddenRoutes(nowMs: { nowMs })
        defer { routes.reset() }
        let host = BlindRelaySilentHostFake(
            outcome: .success(PopopxBlindRelayDelivery(
                contactId: 311,
                connectionId: 44,
                temporary: true,
                sentItemIds: []
            ))
        )
        let transport = PopopxAnonymousSMPTransport()
        transport.register(
            PopopxBlindRelayProductionHandler(
                host: host,
                routes: routes,
                nowMs: { nowMs },
                routeIDProvider: { "route-friend-reply" }
            )
        )
        defer { transport.register(nil) }
        let delivered = await transport.deliver(plan.reverseCarrierText, to: plan.reverseHeader)
        #expect(try delivered.get() == "smp-anon-route-friend-reply")
        let deliveries = await host.deliveries
        #expect(deliveries.map(\.link) == [returnLink])
        #expect(deliveries.map(\.text) == [plan.reverseCarrierText])
        #expect(deliveries.map(\.timeout) == [30])
        #expect(routes.count == 1)
        #expect(routes.hides(contactId: 311))
        #expect(routes.hides(connectionId: 44))
        let destroyed = await host.destroyed
        #expect(destroyed.isEmpty)
    }

    @Test("hidden routes persist the island binding and pending uplifts so a relaunched bridge rebuilds its beacon table")
    func hiddenRouteIslandBindingAndUpliftsPersist() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-hidden-island-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let storeURL = directory.appendingPathComponent(PopopxBlindRelayHiddenRoutes.fileName)
        let epoch = BlindRelayEpoch(1_800_000_000_000)
        let nowMs: @Sendable () -> Int64 = { epoch.nowMs }
        let expiresAt = epoch.nowMs + 600_000

        let first = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        defer { first.reset() }
        _ = try #require(first.register(
            routeId: "route-island",
            link: "https://relay.popopx.chat/a#island",
            connectionId: 71,
            beaconId: "beacon-island-0001",
            expiresAtMs: expiresAt
        ))

        #expect(first.bindIsland(
            routeId: "missing",
            islandMeshPublicKeyHex: island.meshPublicKeyHex,
            islandPublicKey: island.publicKey,
            expiresAtMs: expiresAt
        ) == false)
        #expect(first.bindIsland(
            routeId: "route-island",
            islandMeshPublicKeyHex: "zz",
            islandPublicKey: island.publicKey,
            expiresAtMs: expiresAt
        ) == false)
        #expect(first.bindIsland(
            routeId: "route-island",
            islandMeshPublicKeyHex: island.meshPublicKeyHex,
            islandPublicKey: Data(repeating: 1, count: 4),
            expiresAtMs: expiresAt
        ) == false)
        #expect(first.bindIsland(
            routeId: "route-island",
            islandMeshPublicKeyHex: island.meshPublicKeyHex.uppercased(),
            islandPublicKey: island.publicKey,
            expiresAtMs: expiresAt
        ))
        #expect(first.bindIsland(
            routeId: "route-island",
            islandMeshPublicKeyHex: remote.meshPublicKeyHex,
            islandPublicKey: remote.publicKey,
            expiresAtMs: expiresAt
        ) == false)
        #expect(first.route(routeId: "route-island")?.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(first.route(routeId: "route-island")?.islandPublicKey == island.publicKey)

        #expect(first.noteForwardedUplift(messageId: "uplift-1", islandMeshPublicKeyHex: island.meshPublicKeyHex))
        #expect(first.noteForwardedUplift(messageId: "uplift-1", islandMeshPublicKeyHex: island.meshPublicKeyHex.uppercased()))
        #expect(first.noteForwardedUplift(messageId: "uplift-2", islandMeshPublicKeyHex: island.meshPublicKeyHex))
        #expect(first.noteForwardedUplift(messageId: "uplift-stranger", islandMeshPublicKeyHex: remote.meshPublicKeyHex) == false)
        #expect(first.noteForwardedUplift(messageId: "   ", islandMeshPublicKeyHex: island.meshPublicKeyHex) == false)
        #expect(first.route(routeId: "route-island")?.forwardedMessageIds == ["uplift-1", "uplift-2"])
        #expect(first.noteForwardedUplift(messageId: "uplift-3", islandMeshPublicKeyHex: island.meshPublicKeyHex, maxPerRoute: 2))
        #expect(first.route(routeId: "route-island")?.forwardedMessageIds == ["uplift-2", "uplift-3"])
        #expect(first.clearForwardedUplift(messageId: "uplift-2"))
        #expect(first.clearForwardedUplift(messageId: "uplift-2") == false)
        #expect(first.route(routeId: "route-island")?.forwardedMessageIds == ["uplift-3"])

        let second = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        defer { second.reset() }
        let restored = try #require(second.route(routeId: "route-island"))
        #expect(second.activeRoutes().map(\.routeId) == ["route-island"])
        #expect(restored.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(restored.islandPublicKey == island.publicKey)
        #expect(restored.beaconId == "beacon-island-0001")
        #expect(restored.connectionId == 71)
        #expect(restored.forwardedMessageIds == ["uplift-3"])
        #expect(restored.expiresAtMs == expiresAt)

        epoch.advance(600_000)
        let third = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(third.activeRoutes().isEmpty)
    }

    @Test("a return-link mint window hides a late pending connection and survives a relaunch")
    func mintWindowHidesLateConnectionResidueAcrossRelaunch() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-mint-window-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let storeURL = directory.appendingPathComponent(PopopxBlindRelayHiddenRoutes.fileName)
        let epoch = BlindRelayEpoch(1_800_000_000_000)
        let nowMs: @Sendable () -> Int64 = { epoch.nowMs }
        let base = epoch.nowMs
        let ttl = PopopxBlindRelayHiddenRoutes.mintWindowTTLMs
        let slack = PopopxBlindRelayHiddenRoutes.mintWindowSlackMs

        let first = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(first.noteMintAttempt(routeId: "  ") == false)
        #expect(first.noteMintAttempt(routeId: "mint-route-1"))
        #expect(first.mintWindowCount == 1)
        #expect(first.hidesMintedResidue(updatedAtMs: base))
        #expect(first.hidesMintedResidue(updatedAtMs: base - slack))
        #expect(first.hidesMintedResidue(updatedAtMs: base - slack - 1) == false)
        #expect(first.hidesMintedResidue(updatedAtMs: base + ttl))
        #expect(first.hidesMintedResidue(updatedAtMs: base + ttl + 1) == false)
        #expect(first.hidesMintedResidue(updatedAtMs: 0) == false)

        let second = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(second.mintWindowCount == 1)
        #expect(second.hidesMintedResidue(updatedAtMs: base + 10_000))
        #expect(second.clearMintAttempt(routeId: "mint-route-1"))
        #expect(second.clearMintAttempt(routeId: "mint-route-1") == false)
        #expect(second.mintWindowCount == 0)
        #expect(second.hidesMintedResidue(updatedAtMs: base + 10_000) == false)
        let third = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(third.mintWindowCount == 0)

        let attempts = PopopxBlindRelayHiddenRoutes.maximumMintWindows + 4
        for index in 0..<attempts {
            epoch.advance(1_000)
            #expect(third.noteMintAttempt(routeId: "mint-\(index)"))
        }
        #expect(third.mintWindowCount == PopopxBlindRelayHiddenRoutes.maximumMintWindows)
        let keptStart = base + Int64(attempts) * 1_000
        #expect(third.hidesMintedResidue(updatedAtMs: keptStart))
        #expect(third.hidesMintedResidue(updatedAtMs: base + 1_000) == false)

        epoch.advance(ttl + 1)
        let fourth = PopopxBlindRelayHiddenRoutes(storeURL: storeURL, nowMs: nowMs)
        #expect(fourth.mintWindowCount == 0)
        third.reset()
    }

    @Test("hideConnection tombstones a minted pending connection id until the tombstone TTL runs out")
    func hideConnectionTombstoneCoversLateMintedConnection() throws {
        let epoch = BlindRelayEpoch(1_800_000_000_000)
        let routes = PopopxBlindRelayHiddenRoutes(nowMs: { epoch.nowMs })
        defer { routes.reset() }

        #expect(routes.hideConnection(connectionId: 0) == false)
        #expect(routes.hideConnection(connectionId: 901))
        #expect(routes.hides(connectionId: 901))
        #expect(routes.hides(contactId: 901) == false)
        #expect(routes.tombstoneCount == 1)

        epoch.advance(PopopxBlindRelayHiddenRoutes.tombstoneTTLMs + 1)
        #expect(routes.tombstoneCount == 0)
        #expect(routes.hides(connectionId: 901) == false)
    }
}
