//
//  PopopxMeshReverseBridgeTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Deterministic reverse bridge vector, beacon registration/trust/TTL/LRU/replay/rate limits,
//  blind-box crypto, remote dual-send, island dedup and bridge-node `.cidmInternal` cleanup.
//

import CryptoKit
import Foundation
@testable import PopopxMeshKit
import Testing

private func reverseHex(_ data: Data) -> String {
    data.map { String(format: "%02x", $0) }.joined()
}

private func reverseSeed(_ range: ClosedRange<UInt8>) -> Data {
    Data(range.map { $0 })
}

private final class ReverseTestClock: @unchecked Sendable {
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

private final class ReverseTestTrust: @unchecked Sendable {
    private let lock = NSLock()
    private var allowed: Set<String>

    init(_ allowed: Set<String>) { self.allowed = allowed }

    var provider: @Sendable (String) -> Bool {
        { key in self.lock.withLock { self.allowed.contains(key) } }
    }

    func revoke(_ key: String) {
        lock.withLock { allowed.remove(key) }
    }
}

private struct ReverseCleanupCall: Sendable {
    let row: PopopxMeshReverseSMPRow
    let mode: PopopxMeshReverseCleanupMode
}

private actor ReverseBridgeNodeSpy {
    private(set) var cleanups: [ReverseCleanupCall] = []
    private(set) var forwarded: [PopopxMeshReverseForwardPlan] = []
    var failCleanup = false
    var failForward = false

    func setFailCleanup(_ value: Bool) { failCleanup = value }
    func setFailForward(_ value: Bool) { failForward = value }

    func cleanup(_ row: PopopxMeshReverseSMPRow, _ mode: PopopxMeshReverseCleanupMode) -> Bool {
        cleanups.append(ReverseCleanupCall(row: row, mode: mode))
        return !failCleanup
    }

    func forward(_ plan: PopopxMeshReverseForwardPlan) -> Bool {
        forwarded.append(plan)
        return !failForward
    }
}

private actor ReverseDeliveryRecorder {
    private(set) var messages: [PopopxMeshReverseReceivedMessage] = []
    var succeed = true

    func setSucceed(_ value: Bool) { succeed = value }

    func deliver(_ message: PopopxMeshReverseReceivedMessage) -> Bool {
        guard succeed else { return false }
        messages.append(message)
        return true
    }
}

private func reverseRegistrationText(
    beaconId: String,
    island: PopopxMeshIdentity,
    issuedAtMs: Int64,
    nonceByte: UInt8,
    ttlSec: Int = 1800
) -> String {
    let nonce = Data((0..<16).map { UInt8((Int(nonceByte) + $0) & 0xFF) })
    return PopopxMeshReverseBeaconRegistration(
        beaconId: beaconId,
        islandPublicKey: island.publicKey,
        ttlSec: ttlSec,
        issuedAt: issuedAtMs,
        nonce: nonce
    )!.encodedText()!
}

struct PopopxMeshReverseBridgeTests {
    private let sender = PopopxMeshIdentity(privateSeed: reverseSeed(1...32))!
    private let island = PopopxMeshIdentity(privateSeed: reverseSeed(101...132))!
    private let bridge = PopopxMeshIdentity(privateSeed: reverseSeed(201...232))!

    // MARK: - Deterministic vector

    @Test("reverse vector is byte-identical to reverse_vector.out")
    func reverseVectorByteExact() throws {
        let messageId = "reverse-msg-0001"
        let beaconId = "beacon-vector-0001"
        let text = "hello from reverse bridge vector"
        let expiresAt: Int64 = 1_800_000_000_000
        let relay = "smp://relay.vector.popopx.chat"
        let queue = "reverse-vector-queue"

        #expect(sender.meshPublicKeyHex == "07a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c")
        #expect(island.meshPublicKeyHex == "5714769d116bf76436ae74bc793d2c30ad1903c59ac5273805c7e2698b410c36")
        #expect(PopopxMeshReverseCodec.base64URL(island.publicKey) == "VxR2nRFr92Q2rnS8eT0sMK0ZA8WaxSc4BcfiaYtBDDY")

        let aad = PopopxMeshReverseCrypto.associatedData(
            messageId: messageId,
            beaconId: beaconId,
            senderPublicKey: sender.publicKey,
            islandPublicKey: island.publicKey
        )
        #expect(reverseHex(aad) == "706f706f70782e6d6573682e726576657273652e763100726576657273652d6d73672d3030303100626561636f6e2d766563746f722d303030310007a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c005714769d116bf76436ae74bc793d2c30ad1903c59ac5273805c7e2698b410c36")

        let senderPrivate = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: sender.privateSeed)
        let islandPublic = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: island.publicKey)
        let shared = try senderPrivate.sharedSecretFromKeyAgreement(with: islandPublic)
        let sharedData = shared.withUnsafeBytes { Data($0) }
        #expect(reverseHex(sharedData) == "c9ea6a3f79a000b60b076d4afc990b272f3f0b5aaa3f0b8713c209273e363863")
        let key = PopopxMeshReverseCrypto.deriveKey(sharedSecret: sharedData, aad: aad)
        let keyData = key.withUnsafeBytes { Data($0) }
        #expect(reverseHex(keyData) == "eb95311fd83140f99c52d4920961cc652902eab88533561eb576960eba97d59a")

        let nonce = Data((0..<12).map { UInt8(0xA0 + $0) })
        #expect(reverseHex(nonce) == "a0a1a2a3a4a5a6a7a8a9aaab")
        let ciphertext = try #require(PopopxMeshReverseCrypto.seal(
            messageId: messageId,
            beaconId: beaconId,
            text: text,
            sender: sender,
            islandPublicKey: island.publicKey,
            nonce: nonce
        ))
        #expect(ciphertext.count == 93)
        #expect(reverseHex(ciphertext) == "0107a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7ca0a1a2a3a4a5a6a7a8a9aaabe42fbdf1ccf258772115669f0f4707c37178f344902f2f8608d6e147c476e8d79853d8a7d3916abdd8cca7f76b00178f")
        #expect(ciphertext.base64EncodedString() == "AQejfLwUIJPIt1XcGxDobLQmN0rRaqhT7QvfwLK4bRx8oKGio6Slpqeoqaqr5C+98czyWHchFWafD0cHw3F480SQLy+GCNbhR8R26NeYU9in05FqvdjMp/drABeP")

        let replyBeacon = try #require(PopopxMeshReplyBeacon(
            beaconId: beaconId,
            relayAddress: relay,
            queueId: queue,
            islandPublicKey: island.publicKey,
            expiresAt: expiresAt
        ))
        let beaconJSON = String(data: try #require(PopopxMeshReverseCodec.encodeSorted(replyBeacon)), encoding: .utf8)
        #expect(beaconJSON == #"{"beacon_id":"beacon-vector-0001","expires_at":1800000000000,"island_pub":"VxR2nRFr92Q2rnS8eT0sMK0ZA8WaxSc4BcfiaYtBDDY","queue_id":"reverse-vector-queue","relay_address":"smp:\/\/relay.vector.popopx.chat","v":1}"#)

        let bridgePayload = try #require(PopopxMeshBridgeCrypto.encodeInnerPayload(text: text, replyBeacon: replyBeacon))
        #expect(bridgePayload == #"{"reply_beacon":{"beacon_id":"beacon-vector-0001","expires_at":1800000000000,"island_pub":"VxR2nRFr92Q2rnS8eT0sMK0ZA8WaxSc4BcfiaYtBDDY","queue_id":"reverse-vector-queue","relay_address":"smp:\/\/relay.vector.popopx.chat","v":1},"text":"hello from reverse bridge vector"}"#)

        let carrier = try #require(PopopxMeshReverseCarrier(
            beaconId: beaconId,
            messageId: messageId,
            packetId: messageId,
            ciphertext: ciphertext
        ))
        let carrierJSON = String(data: try #require(PopopxMeshReverseCodec.encodeSorted(carrier)), encoding: .utf8)
        #expect(carrierJSON == #"{"beacon_id":"beacon-vector-0001","ciphertext":"AQejfLwUIJPIt1XcGxDobLQmN0rRaqhT7QvfwLK4bRx8oKGio6Slpqeoqaqr5C+98czyWHchFWafD0cHw3F480SQLy+GCNbhR8R26NeYU9in05FqvdjMp\/drABeP","message_id":"reverse-msg-0001","packet_id":"reverse-msg-0001","v":1}"#)
        let carrierText = try #require(carrier.encodedText())
        #expect(carrierText == "PPXREV1:eyJiZWFjb25faWQiOiJiZWFjb24tdmVjdG9yLTAwMDEiLCJjaXBoZXJ0ZXh0IjoiQVFlamZMd1VJSlBJdDFYY0d4RG9iTFFtTjByUmFxaFQ3UXZmd0xLNGJSeDhvS0dpbzZTbHBxZW9xYXFyNUMrOThjenlXSGNoRldhZkQwY0h3M0Y0ODBTUUx5K0dDTmJoUjhSMjZOZVlVOWluMDVGcXZkak1wXC9kckFCZVAiLCJtZXNzYWdlX2lkIjoicmV2ZXJzZS1tc2ctMDAwMSIsInBhY2tldF9pZCI6InJldmVyc2UtbXNnLTAwMDEiLCJ2IjoxfQ")
        #expect(carrierText.utf8.count == 334)
        let parsedCarrier = try #require(PopopxMeshReverseCarrier.decode(carrierText))
        #expect(parsedCarrier.ciphertext == ciphertext)
        #expect(parsedCarrier.messageId == messageId)
        #expect(parsedCarrier.packetId == messageId)
        #expect(parsedCarrier.beaconId == beaconId)

        let registration = try #require(PopopxMeshReverseBeaconRegistration(
            beaconId: beaconId,
            islandPublicKey: island.publicKey,
            ttlSec: 1800,
            issuedAt: 1_799_999_000_000,
            nonce: Data((0..<16).map { UInt8(0xB0 + $0) })
        ))
        let registrationJSON = String(data: try #require(PopopxMeshReverseCodec.encodeSorted(registration)), encoding: .utf8)
        #expect(registrationJSON == #"{"beacon_id":"beacon-vector-0001","island_pub":"VxR2nRFr92Q2rnS8eT0sMK0ZA8WaxSc4BcfiaYtBDDY","issued_at":1799999000000,"nonce":"sLGys7S1tre4ubq7vL2-vw","ttl_sec":1800,"v":1}"#)
        let registrationFrame = try #require(registration.encodedText())
        #expect(registrationFrame == "PPXREV1_REG:eyJiZWFjb25faWQiOiJiZWFjb24tdmVjdG9yLTAwMDEiLCJpc2xhbmRfcHViIjoiVnhSMm5SRnI5MlEycm5TOGVUMHNNSzBaQThXYXhTYzRCY2ZpYVl0QkREWSIsImlzc3VlZF9hdCI6MTc5OTk5OTAwMDAwMCwibm9uY2UiOiJzTEd5czdTMXRyZTR1YnE3dkwyLXZ3IiwidHRsX3NlYyI6MTgwMCwidiI6MX0")
        let parsedRegistration = try #require(PopopxMeshReverseBeaconRegistration.decode(registrationFrame))
        #expect(parsedRegistration == registration)

        let ack = try #require(PopopxMeshReverseAck(messageId: messageId, beaconId: beaconId, delivered: true))
        let ackJSON = String(data: try #require(PopopxMeshReverseCodec.encodeSorted(ack)), encoding: .utf8)
        #expect(ackJSON == #"{"beacon_id":"beacon-vector-0001","delivered":true,"message_id":"reverse-msg-0001","v":1}"#)
        let ackText = try #require(ack.encodedText())
        #expect(ackText == "PPXREV1_ACK:eyJiZWFjb25faWQiOiJiZWFjb24tdmVjdG9yLTAwMDEiLCJkZWxpdmVyZWQiOnRydWUsIm1lc3NhZ2VfaWQiOiJyZXZlcnNlLW1zZy0wMDAxIiwidiI6MX0")
        #expect(PopopxMeshReverseAck.decode(ackText) == ack)

        let opened = try #require(PopopxMeshReverseCrypto.open(
            ciphertext: ciphertext,
            messageId: messageId,
            beaconId: beaconId,
            island: island
        ))
        #expect(opened.text == text)
        #expect(opened.senderPublicKey == sender.publicKey)

        #expect(PopopxMeshReverseCrypto.open(
            ciphertext: ciphertext,
            messageId: messageId,
            beaconId: beaconId,
            island: bridge
        ) == nil)
        #expect(PopopxMeshReverseCrypto.open(
            ciphertext: ciphertext,
            messageId: "reverse-msg-0002",
            beaconId: beaconId,
            island: island
        ) == nil)
        #expect(PopopxMeshReverseCrypto.open(
            ciphertext: ciphertext,
            messageId: messageId,
            beaconId: "beacon-vector-0002",
            island: island
        ) == nil)
    }

    @Test("bridge inner payload carries optional reply_beacon and preserves legacy raw text")
    func bridgeInnerPayload() throws {
        let beacon = try #require(PopopxMeshReplyBeacon(
            beaconId: "beacon-payload-0001",
            relayAddress: "smp://relay.payload.popopx.chat",
            queueId: "payload-queue",
            islandPublicKey: island.publicKey,
            expiresAt: 1_800_000_000_000
        ))
        let sealed = try #require(PopopxMeshBridgeCrypto.sealPayload(
            messageId: "bridge-payload-msg-1",
            text: "reply through bridge",
            replyBeacon: beacon,
            sender: sender,
            recipientMeshPublicKeyHex: island.meshPublicKeyHex
        ))
        let opened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: sealed,
            messageId: "bridge-payload-msg-1",
            recipient: island
        ))
        #expect(opened.text == "reply through bridge")
        #expect(opened.replyBeacon == beacon)
        #expect(opened.replyBeacon?.deliveryHeader?.relayAddress == "smp://relay.payload.popopx.chat")
        #expect(opened.replyBeacon?.deliveryHeader?.queueID == "payload-queue")

        let legacyCipher = try #require(PopopxMeshBridgeCrypto.seal(
            messageId: "bridge-legacy-msg-1",
            text: "legacy raw text",
            sender: sender,
            recipientMeshPublicKeyHex: island.meshPublicKeyHex
        ))
        let legacyOpened = try #require(PopopxMeshBridgeCrypto.openPayload(
            ciphertext: legacyCipher,
            messageId: "bridge-legacy-msg-1",
            recipient: island
        ))
        #expect(legacyOpened.text == "legacy raw text")
        #expect(legacyOpened.replyBeacon == nil)

        #expect(PopopxMeshBridgeCrypto.parseInnerPayload(#"{"reply_beacon":{"v":2},"text":"bad"}"#) == nil)
        #expect(PopopxMeshBridgeCrypto.parseInnerPayload("plain text")?.text == "plain text")
    }

    // MARK: - Trust switches and registration validation

    @Test("reverse trust switches default false, require canonical hex and strict true")
    func reverseTrustSettings() {
        let suite = "popopx.reverse.settings.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let trustedKey = PopopxMeshAdvancedSettings.trustedReverseBridgeKeyPrefix + bridge.meshPublicKeyHex
        let allowKey = PopopxMeshAdvancedSettings.allowReverseBridgeForPeerKeyPrefix + island.meshPublicKeyHex

        #expect(PopopxMeshAdvancedSettings.isTrustedReverseBridge(bridge.meshPublicKeyHex, defaults: defaults) == false)
        #expect(PopopxMeshAdvancedSettings.allowReverseBridgeForPeer(island.meshPublicKeyHex, defaults: defaults) == false)
        #expect(PopopxMeshAdvancedSettings.isTrustedReverseBridge("not-a-key", defaults: defaults) == false)
        #expect(PopopxMeshAdvancedSettings.allowReverseBridgeForPeer("", defaults: defaults) == false)

        PopopxMeshAdvancedSettings.setTrustedReverseBridge(true, meshPublicKeyHex: bridge.meshPublicKeyHex.uppercased(), defaults: defaults)
        #expect(PopopxMeshAdvancedSettings.isTrustedReverseBridge(bridge.meshPublicKeyHex, defaults: defaults))
        #expect(defaults.object(forKey: trustedKey) as? Bool == true)
        defaults.set("true", forKey: trustedKey)
        #expect(PopopxMeshAdvancedSettings.isTrustedReverseBridge(bridge.meshPublicKeyHex, defaults: defaults) == false)
        PopopxMeshAdvancedSettings.setTrustedReverseBridge(false, meshPublicKeyHex: bridge.meshPublicKeyHex, defaults: defaults)
        #expect(PopopxMeshAdvancedSettings.isTrustedReverseBridge(bridge.meshPublicKeyHex, defaults: defaults) == false)

        PopopxMeshAdvancedSettings.setAllowReverseBridgeForPeer(true, meshPublicKeyHex: island.meshPublicKeyHex, defaults: defaults)
        #expect(PopopxMeshAdvancedSettings.allowReverseBridgeForPeer(island.meshPublicKeyHex, defaults: defaults))
        #expect(defaults.object(forKey: allowKey) as? Bool == true)
        PopopxMeshAdvancedSettings.setAllowReverseBridgeForPeer(false, meshPublicKeyHex: island.meshPublicKeyHex, defaults: defaults)
        #expect(PopopxMeshAdvancedSettings.allowReverseBridgeForPeer(island.meshPublicKeyHex, defaults: defaults) == false)
    }

    @Test("unauthorized or anonymous senders cannot register reverse beacons")
    func unauthorizedRegistrationRejected() async {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let stranger = PopopxMeshIdentity(privateSeed: reverseSeed(33...64))!
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { $0 == self.island.meshPublicKeyHex },
            now: { now }
        )
        let frame = reverseRegistrationText(
            beaconId: "beacon-unauth-0001",
            island: stranger,
            issuedAtMs: PopopxMeshReverseClock.millis(now),
            nonceByte: 10
        )
        let missing = await table.handleRegistration(frameText: frame, sourceMeshPublicKeyHex: nil, now: now)
        #expect(missing == .failure(.unauthorizedSender))
        let malformed = await table.handleRegistration(frameText: frame, sourceMeshPublicKeyHex: "zz", now: now)
        #expect(malformed == .failure(.unauthorizedSender))
        let anonymous = await table.handleRegistration(
            frameText: frame,
            sourceMeshPublicKeyHex: stranger.meshPublicKeyHex,
            now: now
        )
        #expect(anonymous == .failure(.unauthorizedSender))
        let count = await table.count(now: now)
        #expect(count == 0)

        let trustedFrame = reverseRegistrationText(
            beaconId: "beacon-trusted-0001",
            island: island,
            issuedAtMs: PopopxMeshReverseClock.millis(now),
            nonceByte: 30
        )
        let accepted = await table.handleRegistration(
            frameText: trustedFrame,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex.uppercased(),
            now: now
        )
        #expect(accepted.isSuccess)
        let trustedCount = await table.count(now: now)
        #expect(trustedCount == 1)
    }

    @Test("registration enforces version, ids, keys, nonce, ttl, clock skew and default ttl")
    func registrationValidation() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let nowMs = PopopxMeshReverseClock.millis(now)
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { _ in true },
            now: { now },
            maxRegistrationsPerWindow: 50
        )

        func frame(_ json: String) -> String {
            PopopxMeshReverseBeaconRegistration.wirePrefix
                + PopopxMeshReverseCodec.base64URL(Data(json.utf8))
        }

        let islandPub = PopopxMeshReverseCodec.base64URL(island.publicKey)
        let nonce = PopopxMeshReverseCodec.base64URL(Data(repeating: 7, count: 16))
        let valid = #"{"beacon_id":"beacon-valid-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs),"nonce":"\#(nonce)","ttl_sec":60,"v":1}"#
        let badVersion = #"{"beacon_id":"beacon-valid-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs),"nonce":"\#(nonce)","ttl_sec":60,"v":2}"#
        let badBeacon = #"{"beacon_id":"bad","island_pub":"\#(islandPub)","issued_at":\#(nowMs),"nonce":"\#(nonce)","ttl_sec":60,"v":1}"#
        let badPub = #"{"beacon_id":"beacon-badpub-0001","island_pub":"AAAA","issued_at":\#(nowMs),"nonce":"\#(nonce)","ttl_sec":60,"v":1}"#
        let badNonce = #"{"beacon_id":"beacon-badnonce-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs),"nonce":"AAAA","ttl_sec":60,"v":1}"#
        let zeroTTL = #"{"beacon_id":"beacon-zerottl-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs),"nonce":"\#(nonce)","ttl_sec":0,"v":1}"#
        let hugeTTL = #"{"beacon_id":"beacon-hugettl-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs),"nonce":"\#(nonce)","ttl_sec":7201,"v":1}"#
        let defaultTTL = #"{"beacon_id":"beacon-defaultttl-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs),"nonce":"\#(nonce)","v":1}"#
        let stale = #"{"beacon_id":"beacon-stale-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs - 300001),"nonce":"\#(nonce)","ttl_sec":60,"v":1}"#
        let future = #"{"beacon_id":"beacon-future-0001","island_pub":"\#(islandPub)","issued_at":\#(nowMs + 300001),"nonce":"\#(nonce)","ttl_sec":60,"v":1}"#

        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(valid)).isSuccess)
        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(badVersion)) == .failure(.invalidVersion))
        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(badBeacon)) == .failure(.invalidBeaconId))
        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(badPub)) == .failure(.invalidPublicKey))
        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(badNonce)) == .failure(.invalidNonce))
        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(zeroTTL)) == .failure(.invalidTTL))
        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(hugeTTL)) == .failure(.invalidTTL))
        let parsedDefault = try #require(PopopxMeshReverseBeaconRegistration.decode(frame(defaultTTL)))
        #expect(parsedDefault.ttlSec == 1800)
        #expect(PopopxMeshReverseBeaconRegistration.parse(frame(stale)).isSuccess)
        let staleResult = await table.handleRegistration(frameText: frame(stale), sourceMeshPublicKeyHex: island.meshPublicKeyHex, now: now)
        #expect(staleResult == .failure(.staleRegistration))
        let futureResult = await table.handleRegistration(frameText: frame(future), sourceMeshPublicKeyHex: island.meshPublicKeyHex, now: now)
        #expect(futureResult == .failure(.staleRegistration))
        #expect(PopopxMeshReverseBeaconRegistration.parse("PPXREV1_REG:not*base64") == .failure(.invalidRegistration))
        #expect(PopopxMeshReverseBeaconRegistration.parse("PPXREV1_ACK:abc") == .failure(.invalidRegistration))
    }

    // MARK: - Beacon table: TTL, LRU, replay, rate, ownership

    @Test("beacon TTL expiry evicts the table entry automatically")
    func beaconTTLExpiry() async {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { _ in true },
            now: { clock.now }
        )
        let frame = reverseRegistrationText(
            beaconId: "beacon-ttl-0001",
            island: island,
            issuedAtMs: PopopxMeshReverseClock.millis(clock.now),
            nonceByte: 1,
            ttlSec: 1
        )
        let accepted = await table.handleRegistration(frameText: frame, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
        #expect(accepted.isSuccess)
        let active = await table.activeBeacon(beaconId: "beacon-ttl-0001")
        #expect(active?.beaconId == "beacon-ttl-0001")
        #expect(active?.expiresAtMs == PopopxMeshReverseClock.millis(clock.now) + 1_000)

        clock.advance(1.5)
        let expired = await table.validateActiveBeacon(beaconId: "beacon-ttl-0001")
        #expect(expired == .failure(.unknownBeacon))
        let count = await table.count()
        #expect(count == 0)

        let removed = await table.removeExpired()
        #expect(removed == 0)
    }

    @Test("beacon table is capped at max entries and evicts least recently used")
    func beaconLRUEviction() async {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { _ in true },
            now: { clock.now },
            maxBeacons: 2,
            maxRegistrationsPerWindow: 20
        )
        let issuedAt = PopopxMeshReverseClock.millis(clock.now)
        for (index, beaconId) in ["beacon-lru-a", "beacon-lru-b"].enumerated() {
            let frame = reverseRegistrationText(
                beaconId: beaconId,
                island: island,
                issuedAtMs: issuedAt,
                nonceByte: UInt8(index + 1)
            )
            let result = await table.handleRegistration(frameText: frame, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
            #expect(result.isSuccess)
        }
        _ = await table.validateActiveBeacon(beaconId: "beacon-lru-a")
        let thirdFrame = reverseRegistrationText(
            beaconId: "beacon-lru-c",
            island: island,
            issuedAtMs: issuedAt,
            nonceByte: 9
        )
        let third = await table.handleRegistration(frameText: thirdFrame, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
        #expect(third.isSuccess)
        let count = await table.count()
        #expect(count == 2)
        let evicted = await table.validateActiveBeacon(beaconId: "beacon-lru-b")
        #expect(evicted == .failure(.unknownBeacon))
        let keptA = await table.validateActiveBeacon(beaconId: "beacon-lru-a")
        let keptC = await table.validateActiveBeacon(beaconId: "beacon-lru-c")
        #expect(keptA.isSuccess)
        #expect(keptC.isSuccess)
    }

    @Test("registration replay window, per-peer rate limit and beacon ownership are enforced")
    func registrationReplayRateOwnership() async {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let secondIsland = PopopxMeshIdentity(privateSeed: reverseSeed(33...64))!
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { $0 == self.island.meshPublicKeyHex || $0 == secondIsland.meshPublicKeyHex },
            now: { clock.now },
            maxRegistrationsPerWindow: 4
        )
        let nowMs = PopopxMeshReverseClock.millis(clock.now)
        let frame = reverseRegistrationText(
            beaconId: "beacon-replay-0001",
            island: island,
            issuedAtMs: nowMs,
            nonceByte: 20
        )
        let first = await table.handleRegistration(frameText: frame, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
        #expect(first.isSuccess)
        let replay = await table.handleRegistration(frameText: frame, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
        #expect(replay == .failure(.replayedNonce))

        let secondFrame = reverseRegistrationText(
            beaconId: "beacon-replay-0001",
            island: secondIsland,
            issuedAtMs: nowMs,
            nonceByte: 40
        )
        let owned = await table.handleRegistration(frameText: secondFrame, sourceMeshPublicKeyHex: secondIsland.meshPublicKeyHex)
        #expect(owned == .failure(.beaconOwnedByOtherPeer))

        for index in 0..<2 {
            let fresh = reverseRegistrationText(
                beaconId: "beacon-rate-000\(index)",
                island: island,
                issuedAtMs: nowMs,
                nonceByte: UInt8(60 + index)
            )
            let result = await table.handleRegistration(frameText: fresh, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
            #expect(result.isSuccess)
        }
        let limitedFrame = reverseRegistrationText(
            beaconId: "beacon-rate-0009",
            island: island,
            issuedAtMs: nowMs,
            nonceByte: 90
        )
        let limited = await table.handleRegistration(frameText: limitedFrame, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
        #expect(limited == .failure(.rateLimited))
        clock.advance(61)
        let afterWindow = await table.handleRegistration(
            frameText: reverseRegistrationText(
                beaconId: "beacon-rate-0010",
                island: island,
                issuedAtMs: PopopxMeshReverseClock.millis(clock.now),
                nonceByte: 91
            ),
            sourceMeshPublicKeyHex: island.meshPublicKeyHex
        )
        #expect(afterWindow.isSuccess)
    }

    @Test("island registry accepts short-link headers and discards failed beacon sends")
    func islandRegistryShortLinkAndDiscard() async throws {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let shortLink = "https://relay.popopx.chat/a#" + String(repeating: "A", count: 43)
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: shortLink))
        #expect(header.queueID == nil)

        let discardRegistry = PopopxMeshReverseIslandRegistry(
            trustedProvider: { $0 == self.bridge.meshPublicKeyHex },
            now: { clock.now },
            beaconIDProvider: { "beacon-discard-0001" },
            nonceProvider: { Data(repeating: 0xCD, count: 16) }
        )
        let shortBundle = try await discardRegistry.registerBeacon(
            bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: self.island,
            ttlSec: 600
        ).get()
        #expect(shortBundle.replyBeacon.queueId == shortLink)
        #expect(await discardRegistry.latestBeacon(forBridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex) != nil)
        await discardRegistry.discardBeacon(beaconId: shortBundle.replyBeacon.beaconId)
        #expect(await discardRegistry.count() == 0)
        #expect(await discardRegistry.latestBeacon(forBridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex) == nil)
        #expect(await discardRegistry.shouldRegisterOrRefresh(bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex))
    }

    // MARK: - Island registry, carrier rate/replay, bridge node cleanup

    @Test("island registry registers only trusted bridges, refreshes before expiry and validates issued beacons")
    func islandRegistry() async throws {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.island.popopx.chat",
            recipientKey: "bridge-queue",
            queueID: "bridge-queue"
        )
        let registry = PopopxMeshReverseIslandRegistry(
            trustedProvider: { $0 == self.bridge.meshPublicKeyHex },
            now: { clock.now },
            beaconIDProvider: { "beacon-island-0001" },
            nonceProvider: { Data(repeating: 0xAB, count: 16) }
        )
        let untrusted = await registry.registerBeacon(
            bridgeMeshPublicKeyHex: island.meshPublicKeyHex,
            header: header,
            islandIdentity: self.island
        )
        #expect(untrusted == .failure(.unauthorizedSender))
        let invalidTTL = await registry.registerBeacon(
            bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: self.island,
            ttlSec: 7201
        )
        #expect(invalidTTL == .failure(.invalidTTL))
        let missingQueue = await registry.registerBeacon(
            bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex,
            header: PopopxMeshSMPDeliveryHeader(relayAddress: "smp://relay.island.popopx.chat", recipientKey: "bridge-queue"),
            islandIdentity: self.island
        )
        #expect(missingQueue == .failure(.invalidReplyBeacon))

        let shouldBefore = await registry.shouldRegisterOrRefresh(bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex)
        #expect(shouldBefore)
        let registered = await registry.registerBeacon(
            bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: self.island,
            ttlSec: 600
        )
        let bundle = try registered.get()
        #expect(bundle.replyBeacon.beaconId == "beacon-island-0001")
        #expect(bundle.replyBeacon.relayAddress == "smp://relay.island.popopx.chat")
        #expect(bundle.replyBeacon.queueId == "bridge-queue")
        #expect(bundle.replyBeacon.islandPublicKey == island.publicKey)
        #expect(bundle.registration.ttlSec == 600)
        #expect(bundle.registrationText.hasPrefix("PPXREV1_REG:"))
        #expect(bundle.replyBeacon.expiresAt == bundle.expiresAtMs)

        let latest = await registry.latestReplyBeacon()
        #expect(latest == bundle.replyBeacon)
        let shouldFresh = await registry.shouldRegisterOrRefresh(bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex)
        #expect(shouldFresh == false)
        clock.advance(301)
        let shouldRefresh = await registry.shouldRegisterOrRefresh(bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex)
        #expect(shouldRefresh)

        let validated = await registry.validateIssuedBeacon(
            beaconId: bundle.replyBeacon.beaconId,
            islandPublicKey: self.island.publicKey
        )
        #expect(validated.isSuccess)
        let wrongKey = await registry.validateIssuedBeacon(
            beaconId: bundle.replyBeacon.beaconId,
            islandPublicKey: self.bridge.publicKey
        )
        #expect(wrongKey == .failure(.unknownBeacon))
        clock.advance(300)
        let expired = await registry.validateIssuedBeacon(
            beaconId: bundle.replyBeacon.beaconId,
            islandPublicKey: self.island.publicKey
        )
        #expect(expired == .failure(.unknownBeacon))
        let count = await registry.count()
        #expect(count == 0)
    }

    @Test("outbound bridged send keeps the return beacon when it names a peer past the bridge")
    func outboundReplyBeacon() async throws {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let trust = ReverseTestTrust([bridge.meshPublicKeyHex])
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.outbound.popopx.chat",
            recipientKey: "outbound-queue",
            queueID: "outbound-queue"
        )
        let registry = PopopxMeshReverseIslandRegistry(
            trustedProvider: trust.provider,
            now: { clock.now },
            beaconIDProvider: { "beacon-outbound-0001" },
            nonceProvider: { Data(repeating: 0xCD, count: 16) }
        )
        let bundle = try await registry.registerBeacon(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: island,
            ttlSec: 600
        ).get()

        let exact = await registry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex)
        #expect(exact == bundle.replyBeacon)
        let pastBridge = await registry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: sender.meshPublicKeyHex)
        #expect(pastBridge == bundle.replyBeacon)
        let unknownPeer = await registry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: "zz-not-a-key")
        #expect(unknownPeer == bundle.replyBeacon)
        let noPeer = await registry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: nil)
        #expect(noPeer == bundle.replyBeacon)

        clock.advance(601)
        let expired = await registry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex)
        #expect(expired == nil)
        let expiredPastBridge = await registry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: sender.meshPublicKeyHex)
        #expect(expiredPastBridge == nil)

        let revokedRegistry = PopopxMeshReverseIslandRegistry(
            trustedProvider: trust.provider,
            now: { clock.now },
            beaconIDProvider: { "beacon-outbound-0002" },
            nonceProvider: { Data(repeating: 0xCE, count: 16) }
        )
        _ = try await revokedRegistry.registerBeacon(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: island,
            ttlSec: 600
        ).get()
        trust.revoke(bridge.meshPublicKeyHex)
        let revokedExact = await revokedRegistry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex)
        #expect(revokedExact == nil)
        let revokedPastBridge = await revokedRegistry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: sender.meshPublicKeyHex)
        #expect(revokedPastBridge == nil)
    }

    @Test("bridge service enforces carrier ciphertext shape, 20/60s rate and 512 replay window")
    func bridgeServiceCarrierLimits() async throws {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { _ in true },
            now: { clock.now }
        )
        let service = PopopxMeshReverseBridgeService(
            table: table,
            now: { clock.now },
            maxCarriersPerWindow: 20,
            rateWindow: 60,
            maxReplayEntries: 512
        )
        let nowMs = PopopxMeshReverseClock.millis(clock.now)
        let registration = reverseRegistrationText(
            beaconId: "beacon-carrier-0001",
            island: island,
            issuedAtMs: nowMs,
            nonceByte: 1,
            ttlSec: 600
        )
        let registered = await service.handleRegistration(
            frameText: registration,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex
        )
        #expect(registered.isSuccess)

        let ciphertext = try #require(PopopxMeshReverseCrypto.seal(
            messageId: "carrier-msg-0001",
            beaconId: "beacon-carrier-0001",
            text: "hello",
            sender: sender,
            islandPublicKey: island.publicKey
        ))
        let malformed = PopopxMeshReverseCodec.base64URL(try #require(PopopxMeshReverseCodec.encodeSorted(
            PopopxMeshReverseCarrier(
                beaconId: "beacon-carrier-0001",
                messageId: "carrier-msg-bad",
                ciphertext: Data(repeating: 0x02, count: 93)
            )!
        )))
        let malformedResult = await service.acceptCarrier(text: "PPXREV1:" + malformed)
        #expect(malformedResult == .failure(.invalidCarrierCiphertext))

        let first = await service.acceptCarrier(text: try #require(
            PopopxMeshReverseCarrier(
                beaconId: "beacon-carrier-0001",
                messageId: "carrier-msg-0001",
                ciphertext: ciphertext
            )?.encodedText()
        ))
        #expect(first.isSuccess)
        let replay = await service.acceptCarrier(text: try #require(
            PopopxMeshReverseCarrier(
                beaconId: "beacon-carrier-0001",
                messageId: "carrier-msg-0001",
                ciphertext: ciphertext
            )?.encodedText()
        ))
        #expect(replay == .failure(.replayedCarrier))

        for index in 0..<19 {
            let text = try #require(PopopxMeshReverseCarrier(
                beaconId: "beacon-carrier-0001",
                messageId: "carrier-msg-\(1000 + index)",
                ciphertext: ciphertext
            )?.encodedText())
            let result = await service.acceptCarrier(text: text)
            #expect(result.isSuccess)
        }
        let limitedText = try #require(PopopxMeshReverseCarrier(
            beaconId: "beacon-carrier-0001",
            messageId: "carrier-msg-limited",
            ciphertext: ciphertext
        )?.encodedText())
        let limited = await service.acceptCarrier(text: limitedText)
        #expect(limited == .failure(.rateLimited))
        clock.advance(61)
        let afterWindow = await service.acceptCarrier(text: limitedText)
        #expect(afterWindow.isSuccess)
    }

    @Test("bridge node deletes the local SMP carrier row with .cidmInternal before 5-hop BLE forwarding")
    func bridgeNodeCleanupAndForward() async throws {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let now = clock.now
        let table = PopopxMeshReverseBeaconTable(trustedProvider: { _ in true }, now: { clock.now })
        let service = PopopxMeshReverseBridgeService(table: table, now: { clock.now })
        let tracker = PopopxMeshReverseDeliveryTracker(now: { clock.now })
        let spy = ReverseBridgeNodeSpy()
        let node = PopopxMeshReverseBridgeNode(
            service: service,
            tracker: tracker,
            cleanup: { row, mode in await spy.cleanup(row, mode) },
            forward: { plan in await spy.forward(plan) },
            now: { clock.now }
        )
        let registration = reverseRegistrationText(
            beaconId: "beacon-node-0001",
            island: island,
            issuedAtMs: PopopxMeshReverseClock.millis(now),
            nonceByte: 5,
            ttlSec: 600
        )
        let registered = await service.handleRegistration(
            frameText: registration,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex
        )
        #expect(registered.isSuccess)

        let ciphertext = try #require(PopopxMeshReverseCrypto.seal(
            messageId: "node-msg-0001",
            beaconId: "beacon-node-0001",
            text: "cleanup first",
            sender: sender,
            islandPublicKey: island.publicKey
        ))
        let carrierText = try #require(PopopxMeshReverseCarrier(
            beaconId: "beacon-node-0001",
            messageId: "node-msg-0001",
            ciphertext: ciphertext
        )?.encodedText())
        let row = PopopxMeshReverseSMPRow(contactId: 777, itemId: 888)

        await spy.setFailCleanup(true)
        let failedCleanup = await node.processInboundCarrier(text: carrierText, smpRow: row, now: now)
        #expect(failedCleanup == .failure(.cleanupFailed))
        let cleanupsAfterFailure = await spy.cleanups
        let forwardedAfterFailure = await spy.forwarded
        #expect(cleanupsAfterFailure.count == 1)
        #expect(cleanupsAfterFailure.first?.mode == .cidmInternal)
        #expect(cleanupsAfterFailure.first?.row == row)
        #expect(forwardedAfterFailure.isEmpty)

        let secondCipher = try #require(PopopxMeshReverseCrypto.seal(
            messageId: "node-msg-0002",
            beaconId: "beacon-node-0001",
            text: "cleanup first retry",
            sender: sender,
            islandPublicKey: island.publicKey
        ))
        let secondText = try #require(PopopxMeshReverseCarrier(
            beaconId: "beacon-node-0001",
            messageId: "node-msg-0002",
            ciphertext: secondCipher
        )?.encodedText())
        await spy.setFailCleanup(false)
        let ok = await node.processInboundCarrier(text: secondText, smpRow: row, now: now)
        let plan = try ok.get()
        #expect(plan.hopTTL == 5)
        #expect(plan.messageId == "node-msg-0002")
        #expect(plan.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(plan.islandPublicKey == island.publicKey)
        #expect(plan.carrierText == secondText)
        let cleanupsAfterSuccess = await spy.cleanups
        let forwardedAfterSuccess = await spy.forwarded
        #expect(cleanupsAfterSuccess.count == 2)
        #expect(forwardedAfterSuccess == [plan])
        let pending = await node.takeForwardForDeliveryAck(
            messageId: "node-msg-0002",
            islandMeshPublicKeyHex: island.meshPublicKeyHex
        )
        #expect(pending?.remoteContactId == 777)
        #expect(pending?.beaconId == "beacon-node-0001")
        let wrongIsland = await node.takeForwardForDeliveryAck(
            messageId: "node-msg-0003",
            islandMeshPublicKeyHex: island.meshPublicKeyHex
        )
        #expect(wrongIsland == nil)
    }

    @Test("forward failure does not record a pending delivery")
    func bridgeNodeForwardFailure() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { _ in true },
            now: { now }
        )
        let service = PopopxMeshReverseBridgeService(table: table, now: { now })
        let tracker = PopopxMeshReverseDeliveryTracker(now: { now })
        let spy = ReverseBridgeNodeSpy()
        let node = PopopxMeshReverseBridgeNode(
            service: service,
            tracker: tracker,
            cleanup: { row, mode in await spy.cleanup(row, mode) },
            forward: { plan in await spy.forward(plan) },
            now: { now }
        )
        let registration = reverseRegistrationText(
            beaconId: "beacon-fwd-0001",
            island: island,
            issuedAtMs: PopopxMeshReverseClock.millis(now),
            nonceByte: 12,
            ttlSec: 600
        )
        let registered = await service.handleRegistration(frameText: registration, sourceMeshPublicKeyHex: island.meshPublicKeyHex)
        #expect(registered.isSuccess)
        let ciphertext = try #require(PopopxMeshReverseCrypto.seal(
            messageId: "fwd-msg-0001",
            beaconId: "beacon-fwd-0001",
            text: "no forward",
            sender: sender,
            islandPublicKey: island.publicKey
        ))
        let text = try #require(PopopxMeshReverseCarrier(
            beaconId: "beacon-fwd-0001",
            messageId: "fwd-msg-0001",
            ciphertext: ciphertext
        )?.encodedText())
        await spy.setFailForward(true)
        let result = await node.processInboundCarrier(
            text: text,
            smpRow: PopopxMeshReverseSMPRow(contactId: 1, itemId: 2),
            now: now
        )
        #expect(result == .failure(.deliveryFailed))
        let count = await tracker.pendingForwardCount()
        #expect(count == 0)
    }

    // MARK: - Remote responder dual-send + island reception/dedup

    @Test("remote reply dual-sends normal and reverse carrier with the same message id, then island dedups and acks")
    func remoteDualSendAndIslandDedup() async throws {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let now = clock.now
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.dual.popopx.chat",
            recipientKey: "dual-queue",
            queueID: "dual-queue"
        )
        let registry = PopopxMeshReverseIslandRegistry(
            trustedProvider: { $0 == self.bridge.meshPublicKeyHex },
            now: { clock.now },
            beaconIDProvider: { "beacon-dual-0001" },
            nonceProvider: { Data(repeating: 0x11, count: 16) }
        )
        let registered = await registry.registerBeacon(
            bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: self.island,
            ttlSec: 600,
            now: now
        )
        let bundle = try registered.get()
        let beacon = bundle.replyBeacon
        let contactId: Int64 = 42

        let responder = PopopxMeshReverseRemoteResponder(
            identityProvider: { self.sender },
            now: { clock.now }
        )
        let untrustedCached = await responder.cacheBeacon(
            try #require(PopopxMeshReplyBeacon(
                beaconId: "beacon-expired",
                relayAddress: header.relayAddress,
                queueId: header.queueID ?? "",
                islandPublicKey: island.publicKey,
                expiresAt: PopopxMeshReverseClock.millis(now) - 1
            )),
            contactId: contactId
        )
        #expect(untrustedCached == false)
        let cached = await responder.cacheBeacon(beacon, contactId: contactId, now: now)
        #expect(cached)

        let messageId = "dual-reply-0001"
        let replyText = "hello back over reverse bridge"
        let plan = try #require(await responder.prepareReply(
            contactId: contactId,
            messageId: messageId,
            text: replyText,
            now: now
        ))
        #expect(plan.messageId == messageId)
        #expect(plan.normalText == replyText)
        #expect(plan.beaconId == beacon.beaconId)
        #expect(plan.beacon == beacon)
        #expect(plan.reverseHeader.relayAddress == beacon.relayAddress)
        #expect(plan.reverseHeader.queueID == beacon.queueId)
        let carrier = try #require(PopopxMeshReverseCarrier.decode(plan.reverseCarrierText))
        #expect(carrier.messageId == messageId)
        #expect(carrier.packetId == messageId)
        #expect(carrier.beaconId == beacon.beaconId)
        let pendingOut = await responder.pendingOutbound(messageId: messageId, beaconId: beacon.beaconId)
        #expect(pendingOut?.delivered == false)
        #expect(pendingOut?.contactId == contactId)

        // Bridge node accepts the carrier using the registration it received from the island.
        let bridgeTable = PopopxMeshReverseBeaconTable(
            trustedProvider: { $0 == self.island.meshPublicKeyHex },
            now: { clock.now }
        )
        let bridgeService = PopopxMeshReverseBridgeService(table: bridgeTable, now: { clock.now })
        let registration = await bridgeService.handleRegistration(
            frameText: bundle.registrationText,
            sourceMeshPublicKeyHex: island.meshPublicKeyHex,
            now: now
        )
        #expect(registration.isSuccess)
        let bridgePlanResult = await bridgeService.acceptCarrier(text: plan.reverseCarrierText, now: now)
        let bridgePlan = try bridgePlanResult.get()
        #expect(bridgePlan.messageId == messageId)
        #expect(bridgePlan.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(bridgePlan.islandPublicKey == island.publicKey)
        #expect(bridgePlan.hopTTL == 5)
        #expect(bridgePlan.carrierText == plan.reverseCarrierText)

        // The bridge itself cannot decrypt the carrier ciphertext.
        let blindBridgeOpen = PopopxMeshReverseCrypto.open(
            ciphertext: carrier.ciphertext,
            messageId: carrier.messageId,
            beaconId: carrier.beaconId,
            island: bridge
        )
        #expect(blindBridgeOpen == nil)

        // Island receives over BLE, decrypts, claims the shared ledger, stores and returns ack.
        let dedup = PopopxSharedMessageDeduplicator.inMemory()
        let recorder = ReverseDeliveryRecorder()
        let receiver = PopopxMeshReverseIslandReceiver(
            registry: registry,
            deduplicator: dedup,
            identityProvider: { self.island },
            deliver: { message in await recorder.deliver(message) },
            now: { clock.now },
            localIDProvider: { 9_001 }
        )
        let first = await receiver.receive(
            carrierText: bridgePlan.carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        let outcome = try first.get()
        guard case let .delivered(message) = outcome else {
            Issue.record("expected delivered outcome")
            return
        }
        #expect(message.messageId == messageId)
        #expect(message.text == replyText)
        #expect(message.senderPublicKey == sender.publicKey)
        #expect(message.senderMeshPublicKeyHex == sender.meshPublicKeyHex)
        #expect(message.beaconId == beacon.beaconId)
        #expect(message.localItemId == 9_001)
        let deliveredMessages = await recorder.messages
        #expect(deliveredMessages.count == 1)
        let claimedBeforeSMP = await dedup.contains(id: messageId, now: now)
        #expect(claimedBeforeSMP)

        // A second BLE copy is a duplicate and does not deliver twice.
        let duplicate = await receiver.receive(
            carrierText: bridgePlan.carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        let duplicateOutcome = try duplicate.get()
        #expect(duplicateOutcome == .duplicate(messageId: messageId, beaconId: beacon.beaconId))
        let deliveredAfterDuplicate = await recorder.messages
        #expect(deliveredAfterDuplicate.count == 1)

        // Later, the island comes online and the same reply is pulled from the main SMP queue: the
        // shared ledger drops the SMP copy because the BLE reverse copy already claimed the id.
        let smpClaim = await dedup.claim(id: messageId, now: now)
        #expect(smpClaim == false)

        // Bridge node receives the island's BLE_ACK and forwards PPXREV1_ACK; the remote responder
        // marks its pending carrier delivered.
        let tracker = PopopxMeshReverseDeliveryTracker(now: { clock.now })
        await tracker.recordForward(
            plan: bridgePlan,
            remoteContactId: contactId,
            now: now
        )
        let forwarded = await tracker.takeForward(
            messageId: messageId,
            islandMeshPublicKeyHex: island.meshPublicKeyHex
        )
        #expect(forwarded?.remoteContactId == contactId)
        let ack = try #require(PopopxMeshReverseAck(messageId: messageId, beaconId: beacon.beaconId))
        let ackText = try #require(ack.encodedText())
        let parsedAck = try #require(PopopxMeshReverseAck.decode(ackText))
        let marked = await responder.markAckDelivered(parsedAck, now: now)
        #expect(marked)
        let deliveredOut = await responder.pendingOutbound(messageId: messageId, beaconId: beacon.beaconId)
        #expect(deliveredOut?.delivered == true)
        #expect(deliveredOut?.deliveredAtMs == PopopxMeshReverseClock.millis(now))

        // Expired beacon: no reverse carrier is prepared even while the normal reply proceeds.
        clock.advance(601)
        let expiredPlan = await responder.prepareReply(
            contactId: contactId,
            messageId: "dual-reply-expired",
            text: "normal only",
            now: clock.now
        )
        #expect(expiredPlan == nil)
    }

    @Test("failed island delivery releases the dedup claim so the carrier can be retried")
    func islandDeliveryFailureReleasesDedup() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.retry.popopx.chat",
            recipientKey: "retry-queue",
            queueID: "retry-queue"
        )
        let registry = PopopxMeshReverseIslandRegistry(
            trustedProvider: { $0 == self.bridge.meshPublicKeyHex },
            now: { now },
            beaconIDProvider: { "beacon-retry-0001" },
            nonceProvider: { Data(repeating: 0x22, count: 16) }
        )
        let bundle = try await registry.registerBeacon(
            bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: island,
            now: now
        ).get()
        let messageId = "retry-msg-0001"
        let ciphertext = try #require(PopopxMeshReverseCrypto.seal(
            messageId: messageId,
            beaconId: bundle.replyBeacon.beaconId,
            text: "retry me",
            sender: sender,
            islandPublicKey: island.publicKey
        ))
        let carrierText = try #require(PopopxMeshReverseCarrier(
            beaconId: bundle.replyBeacon.beaconId,
            messageId: messageId,
            ciphertext: ciphertext
        )?.encodedText())
        let dedup = PopopxSharedMessageDeduplicator.inMemory()
        let recorder = ReverseDeliveryRecorder()
        await recorder.setSucceed(false)
        let receiver = PopopxMeshReverseIslandReceiver(
            registry: registry,
            deduplicator: dedup,
            identityProvider: { self.island },
            deliver: { message in await recorder.deliver(message) },
            now: { now },
            localIDProvider: { 9_002 }
        )
        let failed = await receiver.receive(
            carrierText: carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        #expect(failed == .failure(.deliveryFailed))
        let stillClaimed = await dedup.contains(id: messageId, now: now)
        #expect(stillClaimed == false)

        await recorder.setSucceed(true)
        let retried = await receiver.receive(
            carrierText: carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        let outcome = try retried.get()
        guard case let .delivered(message) = outcome else {
            Issue.record("expected delivered outcome after retry")
            return
        }
        #expect(message.text == "retry me")
        let count = await recorder.messages.count
        #expect(count == 1)
    }

    @Test("reply beacon cache is per contact, bounded and expires automatically")
    func replyBeaconCacheExpiryAndBounds() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let cache = PopopxMeshReverseReplyBeaconCache(now: { now }, maxEntries: 2)
        let expires = PopopxMeshReverseClock.millis(now) + 2_000
        func makeBeacon(_ id: String) -> PopopxMeshReplyBeacon {
            PopopxMeshReplyBeacon(
                beaconId: id,
                relayAddress: "smp://relay.cache.popopx.chat",
                queueId: "cache-queue",
                islandPublicKey: island.publicKey,
                expiresAt: expires
            )!
        }
        let a = makeBeacon("beacon-cache-a")
        let b = makeBeacon("beacon-cache-b")
        let c = makeBeacon("beacon-cache-c")
        #expect(await cache.store(a, contactId: 1, now: now))
        #expect(await cache.store(b, contactId: 2, now: now))
        #expect(await cache.store(c, contactId: 3, now: now))
        let count = await cache.count(now: now)
        #expect(count == 2)
        let evicted = await cache.activeBeacon(contactId: 1, now: now)
        #expect(evicted == nil)
        #expect(await cache.activeBeacon(contactId: 2, now: now) == b)
        #expect(await cache.activeBeacon(contactId: 3, now: now) == c)
        #expect(await cache.store(a, contactId: 4, now: now.addingTimeInterval(2)) == false)
        let expired = await cache.activeBeacon(contactId: 2, now: now.addingTimeInterval(3))
        #expect(expired == nil)
    }

    @Test("reply beacon cache keeps the carrier sender key per contact and drops it with the beacon")
    func replyBeaconCacheSenderKey() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let expires = PopopxMeshReverseClock.millis(now) + 2_000
        let cache = PopopxMeshReverseReplyBeaconCache(now: { now }, maxEntries: 3)
        func makeBeacon(_ id: String) -> PopopxMeshReplyBeacon {
            PopopxMeshReplyBeacon(
                beaconId: id,
                relayAddress: "smp://relay.sender.popopx.chat",
                queueId: "sender-queue",
                islandPublicKey: island.publicKey,
                expiresAt: expires
            )!
        }
        let senderKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(sender.meshPublicKeyHex)

        #expect(await cache.store(
            makeBeacon("beacon-sender-a"),
            contactId: 1,
            senderMeshPublicKeyHex: sender.meshPublicKeyHex.uppercased(),
            now: now
        ))
        #expect(await cache.activeSenderMeshPublicKeyHex(contactId: 1, now: now) == senderKey)
        #expect(await cache.activeBeacon(contactId: 1, now: now) == makeBeacon("beacon-sender-a"))

        #expect(await cache.store(makeBeacon("beacon-sender-b"), contactId: 2, now: now))
        #expect(await cache.activeSenderMeshPublicKeyHex(contactId: 2, now: now) == nil)
        #expect(await cache.store(
            makeBeacon("beacon-sender-c"),
            contactId: 3,
            senderMeshPublicKeyHex: "not-a-key",
            now: now
        ))
        #expect(await cache.activeSenderMeshPublicKeyHex(contactId: 3, now: now) == nil)
        #expect(await cache.activeBeacon(contactId: 3, now: now) == makeBeacon("beacon-sender-c"))

        let expiredNow = now.addingTimeInterval(3)
        #expect(await cache.activeSenderMeshPublicKeyHex(contactId: 1, now: expiredNow) == nil)

        let clock = ReverseTestClock(now)
        let responder = PopopxMeshReverseRemoteResponder(identityProvider: { self.sender }, now: { clock.now })
        #expect(await responder.cacheBeacon(
            makeBeacon("beacon-sender-d"),
            contactId: 7,
            senderMeshPublicKeyHex: sender.meshPublicKeyHex,
            now: now
        ))
        #expect(await responder.activeBeaconSenderMeshPublicKeyHex(contactId: 7, now: now) == senderKey)
        let plan = try #require(await responder.prepareReply(
            contactId: 7,
            messageId: "sender-cache-reply-0001",
            text: "reply",
            now: now
        ))
        #expect(plan.messageId == "sender-cache-reply-0001")
        #expect(plan.beaconId == "beacon-sender-d")
        clock.advance(3)
        #expect(await responder.activeBeaconSenderMeshPublicKeyHex(contactId: 7) == nil)
    }

    @Test("a persisted reply beacon cache survives a cold start and still answers a reply")
    func replyBeaconCachePersistsAcrossColdStart() async throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-reverse-reply-cache-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshReverseReplyBeaconCache.fileName)
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let expires = PopopxMeshReverseClock.millis(now) + 60_000
        func makeBeacon(_ id: String) -> PopopxMeshReplyBeacon {
            PopopxMeshReplyBeacon(
                beaconId: id,
                relayAddress: "smp://relay.persist.popopx.chat",
                queueId: "persist-queue",
                islandPublicKey: island.publicKey,
                expiresAt: expires
            )!
        }
        let senderKey = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(sender.meshPublicKeyHex)

        let first = PopopxMeshReverseReplyBeaconCache(now: { now }, maxEntries: 4, fileURL: url)
        #expect(await first.store(
            makeBeacon("beacon-persist-a"),
            contactId: 5,
            senderMeshPublicKeyHex: sender.meshPublicKeyHex,
            now: now
        ))
        #expect(await first.store(makeBeacon("beacon-persist-b"), contactId: 7, now: now))

        // Cold start: a brand-new cache instance loads the persisted entries, keys and order.
        let reopened = PopopxMeshReverseReplyBeaconCache(now: { now }, maxEntries: 4, fileURL: url)
        #expect(await reopened.count(now: now) == 2)
        #expect(await reopened.activeBeacon(contactId: 5, now: now) == makeBeacon("beacon-persist-a"))
        #expect(await reopened.activeBeacon(contactId: 7, now: now) == makeBeacon("beacon-persist-b"))
        #expect(await reopened.activeSenderMeshPublicKeyHex(contactId: 5, now: now) == senderKey)
        #expect(await reopened.activeSenderMeshPublicKeyHex(contactId: 7, now: now) == nil)

        // The restored beacon still plans a reply (the Round-5 T4 cold-restart path).
        let responder = PopopxMeshReverseRemoteResponder(
            identityProvider: { self.sender },
            now: { now },
            cache: reopened
        )
        let plan = try #require(await responder.prepareReply(
            contactId: 5,
            messageId: "persisted-reply-0001",
            text: "hello after cold start",
            now: now
        ))
        #expect(plan.beaconId == "beacon-persist-a")
        #expect(plan.messageId == "persisted-reply-0001")

        // An expired entry is dropped on load.
        let later = now.addingTimeInterval(120)
        let expiredLoad = PopopxMeshReverseReplyBeaconCache(now: { later }, maxEntries: 4, fileURL: url)
        #expect(await expiredLoad.count(now: later) == 0)
        #expect(await expiredLoad.activeBeacon(contactId: 5, now: later) == nil)

        // Removal persists too: a third cold start sees the removal.
        await reopened.remove(contactId: 7)
        let afterRemove = PopopxMeshReverseReplyBeaconCache(now: { now }, maxEntries: 4, fileURL: url)
        #expect(await afterRemove.activeBeacon(contactId: 7, now: now) == nil)
        #expect(await afterRemove.activeBeacon(contactId: 5, now: now) != nil)
        await afterRemove.removeAll()
        let afterClear = PopopxMeshReverseReplyBeaconCache(now: { now }, maxEntries: 4, fileURL: url)
        #expect(await afterClear.count(now: now) == 0)
    }

    @Test("restored beacons keep the registration trust, expiry, ownership and LRU rules after a relaunch")
    func beaconTableRestoreAfterRelaunch() async {
        let clock = ReverseTestClock(Date(timeIntervalSince1970: 1_800_000_000))
        let nowMs = PopopxMeshReverseClock.millis(clock.now)
        let table = PopopxMeshReverseBeaconTable(
            trustedProvider: { $0 == self.island.meshPublicKeyHex || $0 == self.sender.meshPublicKeyHex },
            now: { clock.now },
            maxBeacons: 2
        )
        let expiresAt = nowMs + 60_000

        #expect(await table.restore(
            beaconId: "bad",
            islandMeshPublicKeyHex: island.meshPublicKeyHex,
            islandPublicKey: island.publicKey,
            expiresAtMs: expiresAt
        ) == false)
        #expect(await table.restore(
            beaconId: "beacon-restore-0001",
            islandMeshPublicKeyHex: "zz",
            islandPublicKey: island.publicKey,
            expiresAtMs: expiresAt
        ) == false)
        #expect(await table.restore(
            beaconId: "beacon-restore-0001",
            islandMeshPublicKeyHex: island.meshPublicKeyHex,
            islandPublicKey: Data(repeating: 1, count: 4),
            expiresAtMs: expiresAt
        ) == false)
        #expect(await table.restore(
            beaconId: "beacon-restore-0001",
            islandMeshPublicKeyHex: island.meshPublicKeyHex,
            islandPublicKey: island.publicKey,
            expiresAtMs: nowMs
        ) == false)
        #expect(await table.restore(
            beaconId: "beacon-restore-0001",
            islandMeshPublicKeyHex: bridge.meshPublicKeyHex,
            islandPublicKey: bridge.publicKey,
            expiresAtMs: expiresAt
        ) == false)
        let emptyCount = await table.count()
        #expect(emptyCount == 0)

        let restored = await table.restore(
            beaconId: "beacon-restore-0001",
            islandMeshPublicKeyHex: island.meshPublicKeyHex.uppercased(),
            islandPublicKey: island.publicKey,
            expiresAtMs: expiresAt
        )
        #expect(restored)
        let active = await table.activeBeacon(beaconId: "beacon-restore-0001")
        #expect(active?.islandMeshPublicKeyHex == island.meshPublicKeyHex)
        #expect(active?.islandPublicKey == island.publicKey)
        #expect(active?.expiresAtMs == expiresAt)
        let byIsland = await table.activeBeacon(forIslandMeshPublicKeyHex: island.meshPublicKeyHex)
        #expect(byIsland?.beaconId == "beacon-restore-0001")

        #expect(await table.restore(
            beaconId: "beacon-restore-0001",
            islandMeshPublicKeyHex: sender.meshPublicKeyHex,
            islandPublicKey: sender.publicKey,
            expiresAtMs: expiresAt
        ) == false)
        let owned = await table.activeBeacon(beaconId: "beacon-restore-0001")
        #expect(owned?.islandMeshPublicKeyHex == island.meshPublicKeyHex)

        #expect(await table.restore(
            beaconId: "beacon-restore-0002",
            islandMeshPublicKeyHex: sender.meshPublicKeyHex,
            islandPublicKey: sender.publicKey,
            expiresAtMs: expiresAt
        ))
        _ = await table.validateActiveBeacon(beaconId: "beacon-restore-0001")
        #expect(await table.restore(
            beaconId: "beacon-restore-0003",
            islandMeshPublicKeyHex: island.meshPublicKeyHex,
            islandPublicKey: island.publicKey,
            expiresAtMs: expiresAt
        ))
        let cappedCount = await table.count()
        #expect(cappedCount == 2)
        let evicted = await table.activeBeacon(beaconId: "beacon-restore-0002")
        #expect(evicted == nil)
        let keptFirst = await table.activeBeacon(beaconId: "beacon-restore-0001")
        let keptThird = await table.activeBeacon(beaconId: "beacon-restore-0003")
        #expect(keptFirst != nil)
        #expect(keptThird != nil)

        clock.advance(61)
        let expired = await table.validateActiveBeacon(beaconId: "beacon-restore-0001")
        #expect(expired == .failure(.unknownBeacon))
        let remaining = await table.count()
        #expect(remaining == 0)
    }

    @Test("inbox store persists deduped reverse messages and survives reload")
    func inboxStorePersistence() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-reverse-inbox-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let url = directory.appendingPathComponent(PopopxMeshReverseInboxStore.fileName)
        let store = PopopxMeshReverseInboxStore(fileURL: url, maxCount: 2)
        let message = PopopxMeshReverseReceivedMessage(
            localItemId: -1,
            messageId: "inbox-msg-1",
            packetId: "inbox-msg-1",
            beaconId: "beacon-inbox-0001",
            text: "persisted",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 1_800_000_000_000
        )
        #expect(try store.append(message))
        #expect(try store.append(message) == false)
        let second = PopopxMeshReverseReceivedMessage(
            localItemId: -2,
            messageId: "inbox-msg-2",
            packetId: "inbox-msg-2",
            beaconId: "beacon-inbox-0001",
            text: "second",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 1_800_000_001_000
        )
        let third = PopopxMeshReverseReceivedMessage(
            localItemId: -3,
            messageId: "inbox-msg-3",
            packetId: "inbox-msg-3",
            beaconId: "beacon-inbox-0001",
            text: "third",
            senderPublicKey: sender.publicKey,
            receivedAtMs: 1_800_000_002_000
        )
        #expect(try store.append(second))
        #expect(try store.append(third))
        let reopened = PopopxMeshReverseInboxStore(fileURL: url, maxCount: 2)
        let loaded = try reopened.messages()
        #expect(loaded.map(\.messageId) == ["inbox-msg-2", "inbox-msg-3"])
    }

    @Test("PPXREV1_REG is parsed as an encrypted control frame and ignored unencrypted by the engine")
    func registrationControlFrame() async {
        let registration = reverseRegistrationText(
            beaconId: "beacon-frame-0001",
            island: island,
            issuedAtMs: 1_799_999_000_000,
            nonceByte: 3
        )
        let parsed = PopopxMeshControlFrame(registration)
        guard case let .reverseBeaconRegistration(payload) = parsed else {
            Issue.record("registration text was not parsed as reverseBeaconRegistration")
            return
        }
        #expect(registration == "PPXREV1_REG:" + payload)
        #expect(parsed?.text == registration)
        #expect(parsed?.messageType == .reverseBeaconRegistration)
        #expect(PopopxMeshControlFrame("PPXREV1_REG:") == nil)
        let oversized = "PPXREV1_REG:" + String(repeating: "A", count: PopopxMeshReverseLimits.maxRegistrationTextBytes + 1)
        #expect(PopopxMeshControlFrame(oversized) == nil)
    }

    @Test("registration frames share Android's 8192-byte budget on the frame and payload gates")
    func registrationFrameBudgetMatchesAndroid() {
        #expect(PopopxMeshReverseLimits.maxRegistrationTextBytes == 8_192)
        #expect(
            PopopxMeshControlFrame.maxReverseRegistrationArgumentLength
                == PopopxMeshReverseLimits.maxRegistrationTextBytes
        )
        let prefix = PopopxMeshControlFrame.reverseBeaconRegistrationPrefix
        let budget = PopopxMeshReverseLimits.maxRegistrationTextBytes
        // The frame gate bounds the argument it hands on; the registration type bounds the whole text.
        #expect(PopopxMeshControlFrame(prefix + String(repeating: "A", count: budget))?.text
                    == prefix + String(repeating: "A", count: budget))
        #expect(PopopxMeshControlFrame(prefix + String(repeating: "A", count: budget + 1)) == nil)
        // Past the gate iOS used to carry: an Android island is allowed to send this, so dropping it
        // would cost the pair a beacon for no shared reason.
        let pastOldCap = prefix + String(repeating: "B", count: 3_000)
        #expect(pastOldCap.utf8.count > 2_048)
        #expect(PopopxMeshControlFrame(pastOldCap) != nil)
        if case .success = PopopxMeshReverseBeaconRegistration.parse(pastOldCap) {
            Issue.record("registration parse accepted a payload that is not base64url JSON")
        }
        // The text budget still binds: an argument at the frame gate overflows the text gate.
        let overflowing = prefix + String(repeating: "A", count: budget)
        #expect(overflowing.utf8.count > budget)
        if case .failure(.invalidRegistration) = PopopxMeshReverseBeaconRegistration.parse(overflowing) {
        } else {
            Issue.record("registration parse accepted text past the 8192-byte budget")
        }
    }

    @Test("island accepts a reverse carrier only from the bridge its beacon was registered with")
    func islandBindsCarrierSenderToRegisteredBridge() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.bind.popopx.chat",
            recipientKey: "bind-queue",
            queueID: "bind-queue"
        )
        let registry = PopopxMeshReverseIslandRegistry(
            trustedProvider: { $0 == self.bridge.meshPublicKeyHex },
            now: { now },
            beaconIDProvider: { "beacon-bind-0001" },
            nonceProvider: { Data(repeating: 0x44, count: 16) }
        )
        let bundle = try await registry.registerBeacon(
            bridgeMeshPublicKeyHex: bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: island,
            now: now
        ).get()
        let messageId = "bind-msg-0001"
        let ciphertext = try #require(PopopxMeshReverseCrypto.seal(
            messageId: messageId,
            beaconId: bundle.replyBeacon.beaconId,
            text: "bound reply",
            sender: sender,
            islandPublicKey: island.publicKey
        ))
        let carrierText = try #require(PopopxMeshReverseCarrier(
            beaconId: bundle.replyBeacon.beaconId,
            messageId: messageId,
            ciphertext: ciphertext
        )?.encodedText())
        let dedup = PopopxSharedMessageDeduplicator.inMemory()
        let recorder = ReverseDeliveryRecorder()
        let receiver = PopopxMeshReverseIslandReceiver(
            registry: registry,
            deduplicator: dedup,
            identityProvider: { self.island },
            deliver: { message in await recorder.deliver(message) },
            now: { now },
            localIDProvider: { 9_003 }
        )

        // A carrier's sender field is written by whoever seals it, so a neighbour that overheard the
        // beacon id could inject a reply of its own. Only the registered bridge may deliver it.
        let injected = await receiver.receive(
            carrierText: carrierText,
            senderMeshPublicKeyHex: sender.meshPublicKeyHex,
            now: now
        )
        #expect(injected == .failure(.unauthorizedSender))
        let injectedDeliveries = await recorder.messages
        #expect(injectedDeliveries.isEmpty)
        // Rejection happens before the ledger claim, so the legitimate copy stays deliverable.
        let claimedByInjection = await dedup.contains(id: messageId, now: now)
        #expect(claimedByInjection == false)

        let bound = await receiver.receive(
            carrierText: carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex,
            now: now
        )
        guard case let .delivered(message) = try bound.get() else {
            Issue.record("expected delivery from the registered bridge")
            return
        }
        #expect(message.text == "bound reply")
        #expect(await recorder.messages.count == 1)

        // The registry stores lowercase hex; a peer reporting the same key upper-case is that bridge.
        let uppercased = await receiver.receive(
            carrierText: carrierText,
            senderMeshPublicKeyHex: bridge.meshPublicKeyHex.uppercased(),
            now: now
        )
        let upperOutcome = try uppercased.get()
        #expect(upperOutcome == .duplicate(messageId: messageId, beaconId: bundle.replyBeacon.beaconId))

        let anonymous = await receiver.receive(
            carrierText: carrierText,
            senderMeshPublicKeyHex: "   ",
            now: now
        )
        #expect(anonymous == .failure(.unauthorizedSender))
    }

    @Test("a registration frame cannot be claimed by the carrier, reverse-ack or bridge-carrier branches")
    func registrationPrefixDoesNotCollideWithMessageBranches() throws {
        let registration = reverseRegistrationText(
            beaconId: "beacon-route-0001",
            island: island,
            issuedAtMs: 1_799_999_000_000,
            nonceByte: 5
        )
        #expect(
            PopopxMeshReverseBeaconRegistration.wirePrefix
                == PopopxMeshControlFrame.reverseBeaconRegistrationPrefix
        )
        #expect(registration.hasPrefix(PopopxMeshReverseBeaconRegistration.wirePrefix))
        #expect(!registration.hasPrefix(PopopxMeshReverseCarrier.wirePrefix))
        #expect(!registration.hasPrefix(PopopxMeshReverseAck.wirePrefix))
        #expect(!registration.hasPrefix(PopopxMeshBridgeCarrier.wirePrefix))
        if case .success = PopopxMeshReverseCarrier.parse(registration) {
            Issue.record("reverse carrier parse accepted a registration frame")
        }
        #expect(PopopxMeshReverseAck.decode(registration) == nil)
        #expect(PopopxMeshBridgeCarrier.decode(registration) == nil)
    }

    @Test("dual-send refuses plaintext beyond the reverse ciphertext budget")
    func dualSendPlaintextCap() async throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.cap.popopx.chat",
            recipientKey: "cap-queue",
            queueID: "cap-queue"
        )
        let registry = PopopxMeshReverseIslandRegistry(
            trustedProvider: { $0 == self.bridge.meshPublicKeyHex },
            now: { now },
            beaconIDProvider: { "beacon-cap-0001" },
            nonceProvider: { Data(repeating: 0x33, count: 16) }
        )
        let bundle = try await registry.registerBeacon(
            bridgeMeshPublicKeyHex: self.bridge.meshPublicKeyHex,
            header: header,
            islandIdentity: island,
            now: now
        ).get()
        let responder = PopopxMeshReverseRemoteResponder(
            identityProvider: { self.sender },
            now: { now }
        )
        #expect(await responder.cacheBeacon(bundle.replyBeacon, contactId: 7, now: now))
        let oversized = String(repeating: "a", count: PopopxMeshReverseLimits.maxPlaintextBytes + 1)
        let plan = await responder.prepareReply(
            contactId: 7,
            messageId: "cap-msg-1",
            text: oversized,
            now: now
        )
        #expect(plan == nil)
    }
}

private extension Result {
    var isSuccess: Bool {
        if case .success = self { return true }
        return false
    }
}
