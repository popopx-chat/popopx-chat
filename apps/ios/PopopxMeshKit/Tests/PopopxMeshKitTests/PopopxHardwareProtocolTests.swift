//
//  PopopxHardwareProtocolTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//

import CryptoKit
import Foundation
@testable import PopopxMeshKit
import Testing

private func hexData(_ hex: String) -> Data {
    var bytes: [UInt8] = []
    var index = hex.startIndex
    while index < hex.endIndex {
        let next = hex.index(index, offsetBy: 2)
        guard let byte = UInt8(hex[index..<next], radix: 16) else {
            return Data()
        }
        bytes.append(byte)
        index = next
    }
    return Data(bytes)
}

private func hexString(_ data: Data) -> String {
    data.map { String(format: "%02x", $0) }.joined()
}

private func makeNodeIdentity(id: String = "node-1") throws -> PopopxHardwarePairIdentity {
    try PopopxHardwarePairIdentity(id: id, x25519Private: Data(repeating: 0x11, count: 32))
}

private func makePhoneIdentity(id: String = "phone-1") throws -> PopopxHardwarePairIdentity {
    try PopopxHardwarePairIdentity(id: id, x25519Private: Data(repeating: 0x22, count: 32))
}

private func makeQR(
    node: PopopxHardwarePairIdentity,
    code: UInt32 = 123_456,
    issuedMs: UInt64 = 1_000,
    ttlMs: UInt64 = 60_000,
    caps: PopopxHardwareCapabilities = [.ble, .smp, .lora]
) throws -> PopopxHardwarePairQR {
    try PopopxHardwarePairQR.create(
        node: node,
        caps: caps,
        code: code,
        issuedMs: issuedMs,
        ttlMs: ttlMs,
        nonce: Data((0..<16).map { UInt8($0) })
    )
}

private func makeSMPConfig(
    host: String = "smp.relay.invalid",
    port: UInt16 = 5223,
    relay: String = "smp://smp-key@smp.relay.invalid:5223/queue-1",
    queue: String = "queue-1",
    fingerprint: String = "0011223344556677",
    keyByte: UInt8 = 0x33
) -> PopopxHardwareSMPConfig {
    PopopxHardwareSMPConfig(
        port: port,
        host: host,
        relayAddress: relay,
        queueID: queue,
        recipientFingerprint: fingerprint,
        recipientKey: Data(repeating: keyByte, count: 32)
    )
}

private func makeXFTPConfig(
    relay: String = "xftp://xftp-key@xftp.relay.invalid:443/file-1",
    queue: String = "file-1",
    keyByte: UInt8 = 0x44
) -> PopopxHardwareXFTPConfig {
    PopopxHardwareXFTPConfig(
        relayAddress: relay,
        queueID: queue,
        recipientKey: Data(repeating: keyByte, count: 32)
    )
}

@Suite("Hardware pairing PXQ1 / PXH1 / PXA1")
struct PopopxHardwarePairingTests {
    @Test func qrRoundTripsThroughURIAndVerifies() throws {
        let node = try makeNodeIdentity()
        let qr = try makeQR(node: node)
        let uri = try qr.uri
        #expect(uri.hasPrefix("popopx://pair?v=1&p="))
        let decoded = try PopopxHardwarePairQR(uri: uri)
        #expect(decoded == qr)
        #expect(decoded.nodeID == "node-1")
        #expect(decoded.nodeX25519Public == node.x25519Public)
        #expect(decoded.nodeEd25519Public == node.ed25519Public)
        #expect(decoded.code == 123_456)
        #expect(decoded.caps == [.ble, .smp, .lora])
        try decoded.verify(nowMs: 1_500)
    }

    @Test func qrRejectsTamperAndExpiryAndBadFields() throws {
        let node = try makeNodeIdentity()
        let qr = try makeQR(node: node)
        var packet = try qr.packet
        packet[packet.count - 1] ^= 0x01
        let tampered = try PopopxHardwarePairQR.parse(packet: packet)
        #expect(throws: PopopxHardwareError.auth) {
            try tampered.verify(nowMs: 1_500)
        }
        #expect(throws: PopopxHardwareError.expired) {
            try qr.verify(nowMs: 61_001)
        }
        var badMagic = try qr.packet
        badMagic[0] = UInt8(ascii: "X")
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwarePairQR.parse(packet: badMagic)
        }
        var badVersion = try qr.packet
        badVersion[4] = 2
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwarePairQR.parse(packet: badVersion)
        }
        var badReserved = try qr.packet
        badReserved[6] = 1
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwarePairQR.parse(packet: badReserved)
        }
        var badCaps = try qr.packet
        badCaps[5] = 0
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwarePairQR.parse(packet: badCaps)
        }
        var zeroKey = try qr.packet
        for offset in 29..<61 {
            zeroKey[offset] = 0
        }
        let zeroKeyQR = try PopopxHardwarePairQR.parse(packet: zeroKey)
        #expect(throws: PopopxHardwareError.auth) {
            try zeroKeyQR.verify(nowMs: 1_500)
        }
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwarePairQR(uri: "popopx://pair?v=1&p=!!!")
        }
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwarePairQR(uri: "https://example.invalid")
        }
    }

    @Test func codeFormattingAndParsing() throws {
        #expect(try PopopxHardwarePairCode.format(0) == "000000")
        #expect(try PopopxHardwarePairCode.format(999_999) == "999999")
        #expect(PopopxHardwarePairCode.parse("000123") == 123)
        #expect(PopopxHardwarePairCode.parse("12345") == nil)
        #expect(PopopxHardwarePairCode.parse("1234567") == nil)
        #expect(PopopxHardwarePairCode.parse("12a456") == nil)
        #expect(PopopxHardwarePairCode.parse("1000000") == nil)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwarePairCode.format(1_000_000)
        }
    }

    @Test func handshakeVerifiesHelloAndAck() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let qr = try makeQR(node: node)
        let created = try PopopxHardwarePairHello.create(
            phone: phone,
            qr: qr,
            code: 123_456,
            timestampMs: 1_500
        )
        #expect(created.packet.starts(with: Data("PXH1".utf8)))
        #expect(created.packet.count >= PopopxHardwarePairHello.minimumPacketBytes)
        #expect(created.packet.count <= PopopxHardwarePairHello.packetMaxBytes)
        let parsedHello = try PopopxHardwarePairHello.parse(packet: created.packet)
        #expect(parsedHello == created.hello)
        try parsedHello.verify(qr: qr, nowMs: 1_500)

        let ackBytes = try PopopxHardwarePairAck.build(
            node: node,
            caps: qr.caps,
            nodeNonce: qr.nonce,
            phoneNonce: parsedHello.phoneNonce,
            timestampMs: 1_600
        )
        #expect(ackBytes.starts(with: Data("PXA1".utf8)))
        let ack = try PopopxHardwarePairAck.parse(packet: ackBytes)
        try ack.verify(qr: qr, hello: parsedHello, nowMs: 1_700)

        let friend = try PopopxHardwareFriend(qr: qr, pairedAtMs: 1_700, peripheralIdentifier: "periph-1")
        #expect(friend.isValid)
        #expect(friend.nodeID == qr.nodeID)
        #expect(friend.x25519PublicKey == node.x25519Public)
        #expect(friend.ed25519PublicKey == node.ed25519Public)
        #expect(friend.caps == qr.caps)
    }

    @Test func pairingHelloPacketUsesDirectSingleHopTTL() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let qr = try makeQR(node: node)
        let created = try PopopxHardwarePairHello.create(
            phone: phone,
            qr: qr,
            code: 123_456,
            timestampMs: 1_500
        )
        let packet = try PopopxHardwarePacketComposer.pairingRequestPacket(
            payload: created.packet,
            phone: phone,
            nodeX25519PublicKey: node.x25519Public,
            timestampMs: 1_500
        )
        #expect(packet.decodedType == .pairingRequest)
        #expect(packet.ttl == PopopxHardwareNodeProtocol.directTTL)
        #expect(packet.ttl == 1)
        let frames = try PopopxHardwarePacketComposer.frames(for: packet)
        #expect(!frames.isEmpty)
        for frame in frames {
            let decoded = try #require(PopopxMeshPacket.decode(frame))
            #expect(decoded.ttl == PopopxHardwareNodeProtocol.directTTL)
            #expect(
                decoded.decodedType == .pairingRequest
                    || decoded.decodedType == .fragment
            )
        }
    }

    @Test func handshakeRejectsWrongCodeExpiryAndTamper() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let qr = try makeQR(node: node)
        let wrongCode = try PopopxHardwarePairHello.create(
            phone: phone,
            qr: qr,
            code: 654_321,
            timestampMs: 1_500
        )
        #expect(throws: PopopxHardwareError.codeMismatch) {
            try wrongCode.hello.verify(qr: qr, nowMs: 1_500)
        }
        let good = try PopopxHardwarePairHello.create(
            phone: phone,
            qr: qr,
            code: 123_456,
            timestampMs: 1_500
        )
        #expect(throws: PopopxHardwareError.expired) {
            try good.hello.verify(qr: qr, nowMs: 61_001)
        }
        var tamperedHello = good.packet
        tamperedHello[tamperedHello.count - 1] ^= 0x80
        let parsedTampered = try PopopxHardwarePairHello.parse(packet: tamperedHello)
        #expect(throws: PopopxHardwareError.auth) {
            try parsedTampered.verify(qr: qr, nowMs: 1_500)
        }
        let otherQR = try PopopxHardwarePairQR.create(
            node: node,
            caps: qr.caps,
            code: qr.code,
            issuedMs: 1_000,
            ttlMs: 60_000,
            nonce: Data(repeating: 0xAA, count: 16)
        )
        #expect(throws: PopopxHardwareError.auth) {
            try good.hello.verify(qr: otherQR, nowMs: 1_500)
        }

        let ackBytes = try PopopxHardwarePairAck.build(
            node: node,
            caps: qr.caps,
            nodeNonce: qr.nonce,
            phoneNonce: good.hello.phoneNonce,
            timestampMs: 1_600
        )
        var tamperedAck = ackBytes
        tamperedAck[tamperedAck.count - 1] ^= 0x40
        let badAck = try PopopxHardwarePairAck.parse(packet: tamperedAck)
        #expect(throws: PopopxHardwareError.auth) {
            try badAck.verify(qr: qr, hello: good.hello, nowMs: 1_700)
        }
        let wrongNonceAckBytes = try PopopxHardwarePairAck.build(
            node: node,
            caps: qr.caps,
            nodeNonce: qr.nonce,
            phoneNonce: Data(repeating: 0x55, count: 16),
            timestampMs: 1_600
        )
        let wrongNonceAck = try PopopxHardwarePairAck.parse(packet: wrongNonceAckBytes)
        #expect(throws: PopopxHardwareError.auth) {
            try wrongNonceAck.verify(qr: qr, hello: good.hello, nowMs: 1_700)
        }
        let wrongCapsAckBytes = try PopopxHardwarePairAck.build(
            node: node,
            caps: [.ble],
            nodeNonce: qr.nonce,
            phoneNonce: good.hello.phoneNonce,
            timestampMs: 1_600
        )
        let wrongCapsAck = try PopopxHardwarePairAck.parse(packet: wrongCapsAckBytes)
        #expect(throws: PopopxHardwareError.auth) {
            try wrongCapsAck.verify(qr: qr, hello: good.hello, nowMs: 1_700)
        }
        let validAck = try PopopxHardwarePairAck.parse(packet: ackBytes)
        #expect(throws: PopopxHardwareError.expired) {
            try validAck.verify(qr: qr, hello: good.hello, nowMs: 61_001)
        }
    }
}

@Suite("Hardware encrypted channel and 61B native carrier")
struct PopopxHardwareCryptoWireTests {
    static let vectorHex = "017b4e909bbe7ffe44c465a220037d608ee35897d31ef972f07f74892cb0f73f13000102030405060708090a0bcab43700b6aecfc27e3a76930cba18ee3cd296f1dcaac086bc35fb56e8c2444bdd94f35f20330b3acc"
    static let senderPublicHex = "7b4e909bbe7ffe44c465a220037d608ee35897d31ef972f07f74892cb0f73f13"
    static let recipientPublicHex = "0faa684ed28867b97f4a6a2dee5df8ce974e76b7018e3f22a1c4cf2678570f20"

    @Test func nativeBridgeOpensDeterministicFirmwareVector() throws {
        let blob = hexData(Self.vectorHex)
        let (plaintext, senderPublic) = try PopopxHardwareNativeBridge.open(
            recipientPrivateKey: Data(repeating: 0x22, count: 32),
            blob: blob,
            messageID: " \n00112233445566778899aabbccddeeff\t"
        )
        #expect(plaintext == Data("phone-native-bridge-hello".utf8))
        #expect(hexString(senderPublic) == Self.senderPublicHex)
        #expect(
            hexString(
                try PopopxHardwareNativeBridge.publicKey(
                    fromPrivateKey: Data(repeating: 0x11, count: 32)
                )
            ) == Self.senderPublicHex
        )
        #expect(
            hexString(
                try PopopxHardwareNativeBridge.publicKey(
                    fromPrivateKey: Data(repeating: 0x22, count: 32)
                )
            ) == Self.recipientPublicHex
        )
    }

    @Test func nativeBridgeSealOpenRoundTripsAndRejectsTamper() throws {
        let senderPriv = Data(repeating: 0x11, count: 32)
        let recipientPriv = Data(repeating: 0x22, count: 32)
        let recipientPub = hexData(Self.recipientPublicHex)
        let senderPub = hexData(Self.senderPublicHex)
        let id = "00112233445566778899aabbccddeeff"
        let plaintext = Data("hello hardware".utf8)
        let sealed = try PopopxHardwareNativeBridge.seal(
            senderPrivateKey: senderPriv,
            recipientPublicKey: recipientPub,
            messageID: id,
            plaintext: plaintext
        )
        #expect(sealed.count == PopopxHardwareNativeBridge.overhead + plaintext.count)
        #expect(sealed[1..<33] == senderPub)
        let opened = try PopopxHardwareNativeBridge.open(
            recipientPrivateKey: recipientPriv,
            blob: sealed,
            messageID: " \t\(id)\n"
        )
        #expect(opened.plaintext == plaintext)
        #expect(opened.senderPublicKey == senderPub)

        var tampered = sealed
        tampered[tampered.count - 1] ^= 0x01
        #expect(throws: PopopxHardwareError.auth) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: recipientPriv,
                blob: tampered,
                messageID: id
            )
        }
        #expect(throws: PopopxHardwareError.auth) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: recipientPriv,
                blob: sealed,
                messageID: "00112233445566778899aabbccddeef0"
            )
        }
        #expect(throws: PopopxHardwareError.auth) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: Data(repeating: 0x33, count: 32),
                blob: sealed,
                messageID: id
            )
        }
        var badVersion = sealed
        badVersion[0] = 2
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: recipientPriv,
                blob: badVersion,
                messageID: id
            )
        }
        var zeroSender = sealed
        for offset in 1..<33 {
            zeroSender[offset] = 0
        }
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: recipientPriv,
                blob: zeroSender,
                messageID: id
            )
        }
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: recipientPriv,
                blob: Data(repeating: 0, count: 60),
                messageID: id
            )
        }
        #expect(throws: PopopxHardwareError.format) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: Data(repeating: 0x22, count: 32),
                blob: Data(repeating: 0, count: 2049),
                messageID: id
            )
        }
        #expect(throws: PopopxHardwareError.argument) {
            try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: Data(repeating: 0, count: 32),
                blob: sealed,
                messageID: id
            )
        }
    }

    @Test func nativeBridgeLimitsAndNormalization() throws {
        let senderPriv = Data(repeating: 0x11, count: 32)
        let recipientPub = hexData(Self.recipientPublicHex)
        let id = "00112233445566778899aabbccddeeff"
        let emptySealed = try PopopxHardwareNativeBridge.seal(
            senderPrivateKey: senderPriv,
            recipientPublicKey: recipientPub,
            messageID: id,
            plaintext: Data()
        )
        #expect(emptySealed.count == PopopxHardwareNativeBridge.overhead)
        let maxPlain = Data(repeating: 0x41, count: PopopxHardwareNativeBridge.maxPlaintextBytes)
        let maxSealed = try PopopxHardwareNativeBridge.seal(
            senderPrivateKey: senderPriv,
            recipientPublicKey: recipientPub,
            messageID: id,
            plaintext: maxPlain
        )
        #expect(maxSealed.count == 2048)
        #expect(throws: PopopxHardwareError.tooLarge) {
            try PopopxHardwareNativeBridge.seal(
                senderPrivateKey: senderPriv,
                recipientPublicKey: recipientPub,
                messageID: id,
                plaintext: Data(repeating: 0x41, count: 1988)
            )
        }
        #expect(throws: PopopxHardwareError.argument) {
            try PopopxHardwareNativeBridge.seal(
                senderPrivateKey: senderPriv,
                recipientPublicKey: recipientPub,
                messageID: " \t\n",
                plaintext: Data()
            )
        }
        #expect(throws: PopopxHardwareError.argument) {
            try PopopxHardwareNativeBridge.seal(
                senderPrivateKey: senderPriv,
                recipientPublicKey: recipientPub,
                messageID: String(repeating: "a", count: 129),
                plaintext: Data()
            )
        }
        #expect(throws: PopopxHardwareError.argument) {
            try PopopxHardwareNativeBridge.seal(
                senderPrivateKey: senderPriv,
                recipientPublicKey: recipientPub,
                messageID: "abc\u{0000}def",
                plaintext: Data()
            )
        }
        #expect(throws: PopopxHardwareError.argument) {
            try PopopxHardwareNativeBridge.seal(
                senderPrivateKey: Data(repeating: 0, count: 32),
                recipientPublicKey: recipientPub,
                messageID: id,
                plaintext: Data()
            )
        }
        #expect(throws: PopopxHardwareError.argument) {
            try PopopxHardwareNativeBridge.seal(
                senderPrivateKey: senderPriv,
                recipientPublicKey: Data(repeating: 0, count: 32),
                messageID: id,
                plaintext: Data()
            )
        }
        let nbspID = "a\u{00A0}b\u{00A0}"
        #expect(try PopopxHardwareNativeBridge.normalizeMessageID(nbspID) == nbspID)
        #expect(
            try PopopxHardwareNativeBridge.normalizeMessageID(" \t\u{000B}\u{000C}abc \r\n")
                == "abc"
        )
    }

    @Test func pairChannelSealsAndOpensForBoundFriend() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let friend = PopopxHardwareFriend(
            nodeID: node.id,
            x25519PublicKey: node.x25519Public,
            ed25519PublicKey: node.ed25519Public,
            caps: .all,
            pairedAtMs: 1
        )
        let plaintext = Data("PROVISION_OK".utf8)
        let sealed = try PopopxHardwarePairChannel.seal(
            sender: phone,
            friend: friend,
            kind: .message,
            plaintext: Data("hello".utf8)
        )
        #expect(sealed.count == 61 + 5)
        let opened = try PopopxHardwarePairChannel.open(
            recipientPrivate: node.x25519Private,
            kind: .message,
            blob: sealed
        )
        #expect(opened.plaintext == Data("hello".utf8))
        #expect(opened.senderPublicKey == phone.x25519Public)
        #expect(throws: PopopxHardwareError.auth) {
            try PopopxHardwarePairChannel.open(
                recipientPrivate: node.x25519Private,
                kind: .provision,
                blob: sealed
            )
        }
        let nodeSealed = try PopopxHardwarePairChannel.seal(
            senderPrivate: node.x25519Private,
            recipientPublic: phone.x25519Public,
            kind: .message,
            plaintext: plaintext
        )
        #expect(
            try PopopxHardwarePairChannel.open(
                recipient: phone,
                friend: friend,
                kind: .message,
                blob: nodeSealed
            ) == plaintext
        )
        let otherFriend = PopopxHardwareFriend(
            nodeID: "other",
            x25519PublicKey: Data(repeating: 0x44, count: 32),
            ed25519PublicKey: Data(repeating: 0x45, count: 32),
            caps: [.ble],
            pairedAtMs: 1
        )
        #expect(throws: PopopxHardwareError.unpaired) {
            try PopopxHardwarePairChannel.open(
                recipient: phone,
                friend: otherFriend,
                kind: .message,
                blob: nodeSealed
            )
        }
        var tampered = sealed
        tampered[tampered.count - 1] ^= 0x01
        #expect(throws: PopopxHardwareError.auth) {
            try PopopxHardwarePairChannel.open(
                recipientPrivate: node.x25519Private,
                kind: .message,
                blob: tampered
            )
        }
        #expect(throws: PopopxHardwareError.buffer) {
            try PopopxHardwarePairChannel.seal(
                senderPrivate: phone.x25519Private,
                recipientPublic: node.x25519Public,
                kind: .message,
                plaintext: Data(repeating: 1, count: 4097)
            )
        }
    }
}

@Suite("PPV1 provisioning codec")
struct PopopxHardwareProvisioningTests {
    @Test func smpAndXFTPRoundTripWithExactLayout() throws {
        let smp = makeSMPConfig()
        let xftp = makeXFTPConfig()
        let provision = PopopxHardwareProvision(smp: smp, xftp: xftp)
        let encoded = try provision.encoded()
        #expect(encoded.prefix(4) == Data("PPV1".utf8))
        #expect(encoded[4] == 1)
        #expect(encoded[5] == 0x03)
        #expect(encoded[6] == 0x14) // port high byte 5223 = 0x1467
        #expect(encoded[7] == 0x67)
        let decoded = try PopopxHardwareProvision(decoding: encoded)
        #expect(decoded == provision)
        #expect(decoded.smp?.recipientKey == smp.recipientKey)
        #expect(decoded.xftp?.relayAddress == xftp.relayAddress)
    }

    @Test func singleBlockFlagsAndValidation() throws {
        let smpOnly = try PopopxHardwareProvision(smp: makeSMPConfig()).encoded()
        #expect(smpOnly[5] == 0x01)
        #expect(try PopopxHardwareProvision(decoding: smpOnly).xftp == nil)
        let xftpOnly = try PopopxHardwareProvision(xftp: makeXFTPConfig()).encoded()
        #expect(xftpOnly[5] == 0x02)
        #expect(try PopopxHardwareProvision(decoding: xftpOnly).smp == nil)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision().encoded()
        }
        var badHost = makeSMPConfig()
        badHost.host = ""
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(smp: badHost).encoded()
        }
        var hugeHost = makeSMPConfig()
        hugeHost.host = String(repeating: "a", count: 129)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(smp: hugeHost).encoded()
        }
        var nulHost = makeSMPConfig()
        nulHost.host = "bad\u{0000}host"
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(smp: nulHost).encoded()
        }
        var zeroKey = makeSMPConfig()
        zeroKey.recipientKey = Data(repeating: 0, count: 32)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(smp: zeroKey).encoded()
        }
        var emptyRelay = makeXFTPConfig()
        emptyRelay.relayAddress = ""
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(xftp: emptyRelay).encoded()
        }
        // Queue and fingerprint may be empty on the wire.
        var emptyQueue = makeSMPConfig()
        emptyQueue.queueID = ""
        emptyQueue.recipientFingerprint = ""
        let decoded = try PopopxHardwareProvision(
            decoding: try PopopxHardwareProvision(smp: emptyQueue).encoded()
        )
        #expect(decoded.smp?.queueID == "")
    }

    @Test func decodeRejectsMalformedAndTrailingBytes() throws {
        let encoded = try PopopxHardwareProvision(smp: makeSMPConfig(), xftp: makeXFTPConfig()).encoded()
        var trailing = encoded
        trailing.append(0)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: trailing)
        }
        var badMagic = encoded
        badMagic[0] = UInt8(ascii: "X")
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: badMagic)
        }
        var badVersion = encoded
        badVersion[4] = 2
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: badVersion)
        }
        var zeroFlags = encoded
        zeroFlags[5] = 0
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: zeroFlags)
        }
        var extraFlags = encoded
        extraFlags[5] = 0x80
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: extraFlags)
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: Data(repeating: 0, count: 2401))
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: Data(repeating: 0, count: 5))
        }
        // Zero recipient key in SMP block.
        var zeroKey = encoded
        let keyOffset = 6 + 2 + 2 + smpHostBytes().count + 2 + smpRelayBytes().count
            + 2 + Data("queue-1".utf8).count + 2 + Data("0011223344556677".utf8).count
        for offset in keyOffset..<(keyOffset + 32) {
            zeroKey[offset] = 0
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvision(decoding: zeroKey)
        }
    }

    private func smpHostBytes() -> Data { Data("smp.relay.invalid".utf8) }
    private func smpRelayBytes() -> Data { Data("smp://smp-key@smp.relay.invalid:5223/queue-1".utf8) }

    @Test func addressLinkParametersMapToEndpoints() throws {
        let link = "popopx:/contact#/?v=2&smp=smp%3A%2F%2Fsmp-key%40smp.relay.invalid%3A5223%2Fqueue-1&xftp=xftp%3A%2F%2Fxftp-key%40xftp.relay.invalid%2Ffile-1#frag"
        let key = Data(repeating: 0x33, count: 32)
        let fingerprint = "0011223344556677"
        let smpOptional = try PopopxHardwareProvisionMapping.smpConfig(
            fromContactLink: link,
            recipientKey: key,
            recipientFingerprint: fingerprint
        )
        let smp = try #require(smpOptional)
        #expect(smp.host == "smp.relay.invalid")
        #expect(smp.port == 5223)
        #expect(smp.relayAddress == "smp://smp-key@smp.relay.invalid:5223/queue-1")
        #expect(smp.queueID == "queue-1")
        #expect(smp.recipientFingerprint == fingerprint)
        #expect(smp.recipientKey == key)
        let xftpOptional = try PopopxHardwareProvisionMapping.xftpConfig(
            fromContactLink: link,
            recipientKey: key
        )
        let xftp = try #require(xftpOptional)
        #expect(xftp.relayAddress == "xftp://xftp-key@xftp.relay.invalid/file-1")
        #expect(xftp.queueID == "file-1")
        #expect(xftp.recipientKey == key)
        let provisionOptional = try PopopxHardwareProvisionMapping.provision(
            fromContactLink: link,
            recipientKey: key,
            recipientFingerprint: fingerprint
        )
        let provision = try #require(provisionOptional)
        #expect(provision.smp?.host == "smp.relay.invalid")
        #expect(provision.smp?.recipientFingerprint == fingerprint)
        #expect(provision.xftp?.queueID == "file-1")

        let ipv6 = try #require(PopopxHardwareProvisionMapping.parseEndpoint("smp://[2001:db8::1]/q%201?x=1#frag", expectedKind: .smp))
        #expect(ipv6.host == "2001:db8::1")
        #expect(ipv6.port == 443)
        #expect(ipv6.queueID == "q 1")
        #expect(ipv6.identity == nil)
        #expect(PopopxHardwareProvisionMapping.parseEndpoint("smp://smp-key@smp.relay.invalid:5223/queue-1")?.identity == "smp-key")
        #expect(PopopxHardwareProvisionMapping.parseEndpoint("smp://host/", expectedKind: .smp) == nil)
        #expect(PopopxHardwareProvisionMapping.parseEndpoint("xftp://host:0/q") == nil)
        #expect(PopopxHardwareProvisionMapping.parseEndpoint("smp://host/q", expectedKind: .xftp) == nil)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvisionMapping.smpConfig(
                fromContactLink: link,
                recipientKey: key,
                recipientFingerprint: ""
            )
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareProvisionMapping.smpConfig(
                fromContactLink: link,
                recipientKey: key,
                recipientFingerprint: String(repeating: "f", count: 65)
            )
        }
    }

    @Test func provisioningPayloadSealsAndRoundTrips() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let friend = PopopxHardwareFriend(
            nodeID: node.id,
            x25519PublicKey: node.x25519Public,
            ed25519PublicKey: node.ed25519Public,
            caps: .all,
            pairedAtMs: 1
        )
        let provision = PopopxHardwareProvision(
            smp: makeSMPConfig(),
            xftp: makeXFTPConfig()
        )
        let built = try PopopxHardwareMessageBuilder.provisioningPayload(
            provision: provision,
            phone: phone,
            friend: friend
        )
        #expect(built.provisionBytes == (try provision.encoded()))
        #expect(built.packetPayload.first == PopopxHardwarePairChannelKind.provision.rawValue)
        #expect(built.packet.ttl == PopopxHardwareNodeProtocol.directTTL)
        #expect(built.packet.ttl == 1)
        let builtFrames = try PopopxHardwarePacketComposer.frames(
            for: built.packet,
            maxFrameBytes: 180
        )
        #expect(!builtFrames.isEmpty)
        for frame in builtFrames {
            let packet = try #require(PopopxMeshPacket.decode(frame))
            #expect(packet.ttl == PopopxHardwareNodeProtocol.directTTL)
        }
        let reply = try PopopxHardwarePairPayload.channelReply(from: built.packetPayload)
        #expect(reply.kind == .provision)
        let opened = try PopopxHardwarePairChannel.open(
            recipientPrivate: node.x25519Private,
            kind: .provision,
            blob: reply.sealedBlob
        )
        #expect(opened.plaintext == built.provisionBytes)
        #expect(try PopopxHardwareProvision(decoding: opened.plaintext) == provision)
    }

    @Test func provisioningPacketSealsSuppliedPPV1Bytes() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let friend = PopopxHardwareFriend(
            nodeID: node.id,
            x25519PublicKey: node.x25519Public,
            ed25519PublicKey: node.ed25519Public,
            caps: .all,
            pairedAtMs: 1
        )
        let provision = PopopxHardwareProvision(smp: makeSMPConfig(), xftp: makeXFTPConfig())
        let encoded = try provision.encoded()
        let built = try PopopxHardwareMessageBuilder.provisioningPacket(
            provisionBytes: encoded,
            phone: phone,
            friend: friend
        )
        #expect(built.packetPayload.first == PopopxHardwarePairChannelKind.provision.rawValue)
        #expect(built.packet.ttl == PopopxHardwareNodeProtocol.directTTL)
        #expect(built.packet.ttl == 1)
        #expect(!built.sealedBlob.contains(Data("smp.relay.invalid".utf8)))
        #expect(!built.sealedBlob.contains(encoded))
        let reply = try PopopxHardwarePairPayload.channelReply(from: built.packetPayload)
        #expect(reply.kind == .provision)
        let opened = try PopopxHardwarePairChannel.open(
            recipientPrivate: node.x25519Private,
            kind: .provision,
            blob: reply.sealedBlob
        )
        #expect(opened.plaintext == encoded)
        #expect(try PopopxHardwareProvision(decoding: opened.plaintext) == provision)
    }
}

@Suite("One-tap relay provisioning")
struct PopopxHardwareOneTapProvisioningTests {
    private func fixedRandom(_ byte: UInt8) -> (Int) -> Data {
        { count in Data(repeating: byte, count: count) }
    }

    private func sequencedRandom() -> (Int) -> Data {
        var values: [UInt8] = [0x11, 0x22, 0x33]
        var index = 0
        return { count in
            defer { index += 1 }
            let byte = values[min(index, values.count - 1)]
            return Data(repeating: byte, count: count)
        }
    }

    @Test func parseBaseEndpointAllowsQueueLessSMPWhileParseEndpointRejectsIt() throws {
        let base = try #require(
            PopopxHardwareProvisionMapping.parseBaseEndpoint(
                "smp://smp.relay.invalid:5223",
                expectedKind: .smp
            )
        )
        #expect(base.host == "smp.relay.invalid")
        #expect(base.port == 5223)
        #expect(base.queueID == "")
        #expect(PopopxHardwareProvisionMapping.parseEndpoint("smp://smp.relay.invalid:5223") == nil)
        let xftpBase = try #require(
            PopopxHardwareProvisionMapping.parseBaseEndpoint(
                "xftp://xftp.relay.invalid/",
                expectedKind: .xftp
            )
        )
        #expect(xftpBase.queueID == "")
        #expect(PopopxHardwareProvisionMapping.parseEndpoint("xftp://xftp.relay.invalid/") != nil)
        #expect(PopopxHardwareProvisionMapping.parseBaseEndpoint("SMP://smp.relay.invalid/q") == nil)
        #expect(PopopxHardwareProvisionMapping.parseBaseEndpoint("smp://smp.relay.invalid/q", expectedKind: .xftp) == nil)
    }

    @Test func fingerprintReturnsQueueWithinLimitAndHashesLonger() throws {
        #expect(PopopxHardwareProvisionMapping.fingerprint(queueID: "queue-1") == "queue-1")
        let longQueue = String(repeating: "q", count: 65)
        let hashed = PopopxHardwareProvisionMapping.fingerprint(queueID: longQueue)
        #expect(hashed.count == 32)
        #expect(hashed != longQueue)
        #expect(PopopxHardwareProvisionMapping.fingerprint(queueID: longQueue) == hashed)
        let empty = PopopxHardwareProvisionMapping.fingerprint(queueID: "")
        #expect(empty.count == 32)
    }

    @Test func generateDerivesNodeScopedQueuesAndKeyForBothRelayKinds() throws {
        let active = PopopxHardwareActiveRelayConfig(
            smpServers: ["http://ignored.invalid", "smp://smp-key@smp.relay.invalid:5223"],
            xftpServers: ["xftp://xftp-key@xftp.relay.invalid/base"]
        )
        let provision = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-abc",
                active: active,
                randomBytes: sequencedRandom()
            )
        )
        let smp = try #require(provision.smp)
        let xftp = try #require(provision.xftp)
        let expectedKey = Data(repeating: 0x33, count: 32)
        #expect(smp.host == "smp.relay.invalid")
        #expect(smp.port == 5223)
        #expect(smp.queueID == "hw-node-abc-111111111111111111111111")
        #expect(smp.relayAddress == "smp://smp-key@smp.relay.invalid:5223/hw-node-abc-111111111111111111111111")
        #expect(smp.recipientKey == expectedKey)
        #expect(smp.recipientFingerprint == PopopxHardwareProvisionMapping.nodeRecipientFingerprint(nodeID: "node-abc"))
        #expect(xftp.relayAddress == "xftp://xftp-key@xftp.relay.invalid:443/hw-node-abc-222222222222222222222222")
        #expect(xftp.queueID == "hw-node-abc-222222222222222222222222")
        #expect(xftp.recipientKey == expectedKey)
        #expect(try PopopxHardwareProvision(decoding: provision.encoded()) == provision)
    }

    @Test func generateSanitizesAndTruncatesNodeID() throws {
        let active = PopopxHardwareActiveRelayConfig(
            smpServers: ["smp://smp-key@smp.relay.invalid"],
            xftpServers: []
        )
        let provision = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "  no@de space!-abcdefghijklmnop  ",
                active: active,
                randomBytes: fixedRandom(0xAB)
            )
        )
        let smp = try #require(provision.smp)
        #expect(provision.xftp == nil)
        #expect(smp.queueID == "hw-nodespace-abcdef-\(String(repeating: "ab", count: 12))")
        let sanitized = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "n1@de! 4567890123456789tail",
                active: active,
                randomBytes: fixedRandom(0xAB)
            )
        )
        #expect(sanitized.smp?.queueID == "hw-n1de456789012345-\(String(repeating: "ab", count: 12))")

        let emptyNode = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "   ",
                active: PopopxHardwareActiveRelayConfig(
                    smpServers: [],
                    xftpServers: ["xftp://xftp-key@xftp.relay.invalid"]
                ),
                randomBytes: fixedRandom(0x01)
            )
        )
        #expect(emptyNode.smp == nil)
        #expect(emptyNode.xftp?.queueID == "hw-\(String(repeating: "01", count: 12))")
    }

    @Test func generateReturnsNilWithoutUsableRelayAndWipesOnFailure() {
        #expect(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-1",
                active: PopopxHardwareActiveRelayConfig(
                    smpServers: ["http://bad", "smp://key@relay.invalid:0/q", "smp://relay.invalid:5223/q"],
                    xftpServers: []
                ),
                randomBytes: fixedRandom(0x01)
            ) == nil
        )
        #expect(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-1",
                active: PopopxHardwareActiveRelayConfig(smpServers: [], xftpServers: []),
                randomBytes: fixedRandom(0x01)
            ) == nil
        )
        // Key generator returning a short key aborts without exposing partial configs.
        let shortKey = PopopxHardwareOneTapProvisioning.generate(
            nodeID: "node-1",
            active: PopopxHardwareActiveRelayConfig(smpServers: ["smp://smp-key@relay.invalid"], xftpServers: []),
            randomBytes: { count in
                count == 32 ? Data(repeating: 0x01, count: 31) : Data(repeating: 0x02, count: count)
            }
        )
        #expect(shortKey == nil)
    }

    @Test func generatedPPV1RelaysMatchFirmwareFullURIRules() throws {
        let active = PopopxHardwareActiveRelayConfig(
            smpServers: ["smp://smp-key@SMP.Relay.Invalid:5223/old-queue"],
            xftpServers: ["xftp://xftp-key@xftp.relay.invalid/base"]
        )
        let provision = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-abc",
                active: active,
                randomBytes: sequencedRandom()
            )
        )
        let smp = try #require(provision.smp)
        let xftp = try #require(provision.xftp)
        let smpQueue = "hw-node-abc-\(String(repeating: "11", count: 12))"
        let xftpQueue = "hw-node-abc-\(String(repeating: "22", count: 12))"
        let smpRelay = "smp://smp-key@smp.relay.invalid:5223/\(smpQueue)"
        let xftpRelay = "xftp://xftp-key@xftp.relay.invalid:443/\(xftpQueue)"
        #expect(smp.relayAddress == smpRelay)
        #expect(xftp.relayAddress == xftpRelay)
        #expect(PopopxHardwareProvisionMapping.isValidFullRelayAddress(smpRelay, expectedKind: .smp))
        #expect(PopopxHardwareProvisionMapping.isValidFullRelayAddress(xftpRelay, expectedKind: .xftp))
        #expect(!smpRelay.contains("old-queue"))
        #expect(!smpRelay.contains("?"))
        #expect(!smpRelay.contains("#"))

        let parsedSMP = try #require(
            PopopxHardwareProvisionMapping.parseEndpoint(smpRelay, expectedKind: .smp)
        )
        #expect(parsedSMP.identity == "smp-key")
        #expect(parsedSMP.host == "smp.relay.invalid")
        #expect(parsedSMP.port == 5223)
        #expect(parsedSMP.queueID == smpQueue)
        let parsedXFTP = try #require(
            PopopxHardwareProvisionMapping.parseEndpoint(xftpRelay, expectedKind: .xftp)
        )
        #expect(parsedXFTP.identity == "xftp-key")
        #expect(parsedXFTP.host == "xftp.relay.invalid")
        #expect(parsedXFTP.port == 443)
        #expect(parsedXFTP.queueID == xftpQueue)

        let firmwareSMPPattern = #"^smp://[A-Za-z0-9._~%!$&'()*+,;=-]+@[A-Za-z0-9.-]+:[0-9]{2,5}/[A-Za-z0-9._~=+-]+$"#
        let firmwareXFTPPattern = #"^xftp://[A-Za-z0-9._~%!$&'()*+,;=-]+@[A-Za-z0-9.-]+:[0-9]{2,5}/[A-Za-z0-9._~=+-]+$"#
        #expect(smpRelay.range(of: firmwareSMPPattern, options: .regularExpression) != nil)
        #expect(xftpRelay.range(of: firmwareXFTPPattern, options: .regularExpression) != nil)

        let decoded = try PopopxHardwareProvision(decoding: try provision.encoded())
        #expect(decoded.smp?.relayAddress == smpRelay)
        #expect(decoded.xftp?.relayAddress == xftpRelay)
        #expect(decoded.smp?.host == "smp.relay.invalid")
        #expect(decoded.smp?.port == 5223)
        #expect(decoded.smp?.queueID == smpQueue)
        #expect(decoded.xftp?.queueID == xftpQueue)
    }

    @Test func generatorRejectsIncompleteRelayBases() throws {
        let invalidSMPBases = [
            "smp://smp.relay.invalid:5223",
            "smp://smp.relay.invalid/queue",
            "smp://@smp.relay.invalid:5223",
            "smp://bad@key@smp.relay.invalid:5223",
            "smp://key@smp.relay.invalid:0",
            "smp://key@smp.relay.invalid:5223?x=1",
            "smp://key@smp.relay.invalid:5223#frag",
            "smp://key@smp.relay.invalid:notaport",
            "smtp://key@smp.relay.invalid:5223"
        ]
        for base in invalidSMPBases {
            let result = PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-1",
                active: PopopxHardwareActiveRelayConfig(smpServers: [base], xftpServers: []),
                randomBytes: fixedRandom(0x01)
            )
            #expect(result == nil, "expected reject for \(base)")
        }
        let invalidXFTP = [
            "xftp://xftp.relay.invalid/file",
            "xftp://@xftp.relay.invalid:443/file",
            "xftp://key@xftp.relay.invalid:0/file"
        ]
        for base in invalidXFTP {
            let result = PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-1",
                active: PopopxHardwareActiveRelayConfig(smpServers: [], xftpServers: [base]),
                randomBytes: fixedRandom(0x01)
            )
            #expect(result == nil, "expected reject for \(base)")
        }
        #expect(
            !PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                "smp://smp.relay.invalid:5223/hw-queue",
                expectedKind: .smp
            )
        )
        #expect(
            !PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                "smp://key@smp.relay.invalid/hw-queue",
                expectedKind: .smp
            )
        )
        #expect(
            PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                "smp://key@smp.relay.invalid:443/hw-queue",
                expectedKind: .smp
            )
        )
        #expect(
            PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                "smp://key@[2001:db8::1]:5223/hw-queue",
                expectedKind: .smp
            )
        )
        #expect(
            !PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                "smp://key@smp.relay.invalid:443/hw-queue?x=1",
                expectedKind: .smp
            )
        )
    }

    @Test func generatorUsesStableRecipientFingerprintAcrossRepeatedProvisioning() throws {
        let active = PopopxHardwareActiveRelayConfig(
            smpServers: ["smp://smp-key@smp.relay.invalid:5223"],
            xftpServers: ["xftp://xftp-key@xftp.relay.invalid"]
        )
        let first = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-abc",
                active: active,
                randomBytes: fixedRandom(0x11)
            )
        )
        let second = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-abc",
                active: active,
                randomBytes: fixedRandom(0x22)
            )
        )
        let expected = PopopxHardwareProvisionMapping.nodeRecipientFingerprint(nodeID: "node-abc")
        #expect(first.smp?.recipientFingerprint == expected)
        #expect(second.smp?.recipientFingerprint == expected)
        #expect(first.smp?.queueID != second.smp?.queueID)
        #expect(first.smp?.recipientKey != second.smp?.recipientKey)
        #expect(first.xftp?.queueID != second.xftp?.queueID)
        #expect(first.smp?.relayAddress != second.smp?.relayAddress)
        #expect(expected.count == 32)
        #expect(expected.utf8.count <= PopopxHardwareSMPConfig.recipientFingerprintMaxBytes)
        #expect(first.smp?.recipientKey != Data(repeating: 0, count: 32))
    }

    @Test func bootstrapOfficialLinkDerivesFullSMPBase() throws {
        let link = "https://SMP2.Relay.Invalid/g#GmCDvbPE90WY_KZxXhN0Bo-CBvEceji7i3KCZyX4sg0?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0&p=8443"
        let base = try #require(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(fromOfficialLink: link)
        )
        #expect(base == "smp://tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0=@smp2.relay.invalid:8443")
        let parsed = try #require(
            PopopxHardwareProvisionMapping.parseBaseEndpoint(base, expectedKind: .smp)
        )
        #expect(parsed.identity == "tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0=")
        #expect(parsed.host == "smp2.relay.invalid")
        #expect(parsed.port == 8443)
        let withoutPort = try #require(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(
                fromOfficialLink: "https://smp2.relay.invalid/a/#abc_def?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0"
            )
        )
        #expect(withoutPort == "smp://tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0=@smp2.relay.invalid:443")
        let invalidPortFallback = try #require(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(
                fromOfficialLink: "https://smp2.relay.invalid/g#abc?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0&p=99999"
            )
        )
        #expect(invalidPortFallback.hasSuffix(":443"))
        let padded = try #require(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(
                fromOfficialLink: "https://smp2.relay.invalid/g#abc?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0="
            )
        )
        #expect(padded == "smp://tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0=@smp2.relay.invalid:443")
        #expect(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(
                fromOfficialLink: "https://smp2.example.invalid/g#abc?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0"
            ) == nil
        )
        #expect(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(
                fromOfficialLink: "https://smp2.relay.invalid/g#abc?c=short"
            ) == nil
        )
        #expect(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(
                fromOfficialLink: "http://smp2.relay.invalid/g#abc?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0"
            ) == nil
        )
        #expect(
            PopopxHardwareProvisionMapping.bootstrapRelayBase(
                fromOfficialLink: "https://localhost/g#abc?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0"
            ) == nil
        )
    }

    @Test func canonicalRelaySupportsIPv6IdentityAndExplicitPort() throws {
        let base = try #require(
            PopopxHardwareProvisionMapping.parseBaseEndpoint(
                "smp://smp-key@[2001:db8::1]:5223/old",
                expectedKind: .smp
            )
        )
        #expect(base.identity == "smp-key")
        #expect(base.host == "2001:db8::1")
        let built = try #require(
            PopopxHardwareProvisionMapping.canonicalRelayAddress(from: base, queueID: "hw-q1")
        )
        #expect(built == "smp://smp-key@[2001:db8::1]:5223/hw-q1")
        #expect(PopopxHardwareProvisionMapping.isValidFullRelayAddress(built, expectedKind: .smp))
        #expect(
            PopopxHardwareProvisionMapping.canonicalRelayAddress(
                from: base,
                queueID: "bad/queue"
            ) == nil
        )
    }

    @Test func generateReplacesAllZeroKeyAndWipeClearsRecipientKeys() throws {
        let relay = PopopxHardwareActiveRelayConfig(
            smpServers: ["smp://smp-key@smp.relay.invalid"],
            xftpServers: ["xftp://xftp-key@xftp.relay.invalid"]
        )
        var provision = try #require(
            PopopxHardwareOneTapProvisioning.generate(
                nodeID: "node-1",
                active: relay,
                randomBytes: fixedRandom(0x00)
            )
        )
        let expectedKey = Data([1] + [UInt8](repeating: 0, count: 31))
        #expect(provision.smp?.recipientKey == expectedKey)
        #expect(provision.xftp?.recipientKey == expectedKey)
        PopopxHardwareOneTapProvisioning.wipe(&provision)
        #expect(provision.smp?.recipientKey == Data(repeating: 0, count: 32))
        #expect(provision.xftp?.recipientKey == Data(repeating: 0, count: 32))

        var optional: PopopxHardwareProvision? = PopopxHardwareProvision(smp: makeSMPConfig())
        PopopxHardwareOneTapProvisioning.wipe(&optional)
        #expect(optional?.smp?.recipientKey == Data(repeating: 0, count: 32))
    }
}

@Suite("PPFS archive and friend identity")
struct PopopxHardwareStoreTests {
    @Test func archiveRoundTripsAndRejectsTamper() throws {
        let nodeA = try makeNodeIdentity(id: "node-A")
        let nodeB = try makeNodeIdentity(id: "node-B")
        let friends = [
            try PopopxHardwareFriend(
                qr: makeQR(node: nodeA),
                pairedAtMs: 100,
                peripheralIdentifier: "p1"
            ),
            try PopopxHardwareFriend(
                qr: makeQR(node: nodeB, caps: [.ble]),
                pairedAtMs: 200,
                peripheralIdentifier: nil
            )
        ]
        let archive = try PopopxHardwareFriendArchive.encode(friends)
        #expect(archive.count <= PopopxHardwareFriendArchive.maxArchiveBytes)
        #expect(archive.prefix(4) == Data("PPFS".utf8))
        let decoded = try PopopxHardwareFriendArchive.decode(archive)
        #expect(decoded.count == 2)
        #expect(decoded[0].nodeID == "node-A")
        #expect(decoded[1].nodeID == "node-B")
        #expect(decoded[0].pairedAtMs == 100)
        #expect(decoded[0].caps == .all)
        #expect(decoded[0].peripheralIdentifier == nil)
        var tampered = archive
        tampered[tampered.count - 1] ^= 0x01
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(tampered)
        }
        var magic = archive
        magic[0] = UInt8(ascii: "X")
        let fixedMagicCRC = Self.replacingCRC(magic)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(fixedMagicCRC)
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(Data(repeating: 0, count: 9))
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(Data(repeating: 0, count: 1114))
        }
        let duplicate = [friends[0], friends[0]]
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.encode(duplicate)
        }
        var many: [PopopxHardwareFriend] = []
        for index in 0..<9 {
            many.append(
                PopopxHardwareFriend(
                    nodeID: "n\(index)",
                    x25519PublicKey: nodeA.x25519Public,
                    ed25519PublicKey: nodeA.ed25519Public,
                    caps: [.ble],
                    pairedAtMs: UInt64(index)
                )
            )
        }
        #expect(throws: PopopxHardwareError.full) {
            _ = try PopopxHardwareFriendArchive.encode(many)
        }
        #expect(try PopopxHardwareFriendArchive.encode(Array(many.prefix(8))).count > 0)
    }

    @Test func archiveRejectsSemanticCorruptionWithValidCRC() throws {
        let node = try makeNodeIdentity(id: "node-A")
        let friend = try PopopxHardwareFriend(qr: makeQR(node: node), pairedAtMs: 100, peripheralIdentifier: nil)
        let archive = try PopopxHardwareFriendArchive.encode([friend])
        var badVersion = archive
        badVersion[4] = 2
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(Self.replacingCRC(badVersion))
        }
        var badCount = archive
        badCount[5] = 2
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(Self.replacingCRC(badCount))
        }
        var badID = archive
        badID[6] = 0
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(Self.replacingCRC(badID))
        }
        var zeroKey = archive
        let keyOffset = 7 + 6
        for offset in keyOffset..<(keyOffset + 32) {
            zeroKey[offset] = 0
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(Self.replacingCRC(zeroKey))
        }
        var trailing = archive
        trailing.insert(0, at: trailing.count - 4)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareFriendArchive.decode(Self.replacingCRC(trailing))
        }
    }

    @Test func identitySnapshotRoundTripsInKeychainPayload() throws {
        let identity = try makePhoneIdentity(id: "phone-snapshot")
        let snapshot = PopopxHardwareIdentitySnapshot(identity: identity)
        let encoded = try snapshot.encoded()
        let decoded = try PopopxHardwareIdentitySnapshot(decoding: encoded)
        #expect(decoded == snapshot)
        #expect(decoded.identity?.x25519Private == identity.x25519Private)
        #expect(decoded.identity?.x25519Public == identity.x25519Public)
        #expect(decoded.identity?.ed25519Public == identity.ed25519Public)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareIdentitySnapshot(decoding: Data("{}".utf8))
        }
    }

    private static func replacingCRC(_ data: Data) -> Data {
        var bytes = [UInt8](data)
        guard bytes.count >= 4 else { return data }
        let body = Data(bytes[0..<(bytes.count - 4)])
        let crc = PopopxHardwareFriendArchive.crc32(body)
        bytes[bytes.count - 4] = UInt8((crc >> 24) & 0xFF)
        bytes[bytes.count - 3] = UInt8((crc >> 16) & 0xFF)
        bytes[bytes.count - 2] = UInt8((crc >> 8) & 0xFF)
        bytes[bytes.count - 1] = UInt8(crc & 0xFF)
        return Data(bytes)
    }
}

@Suite("0x42 JSON, 0x02 envelope, 0x33 ACK and fragmentation")
struct PopopxHardwareWireTests {
    @Test func bridgeRequestJSONRoundTripsAndMirrorsStrictParser() throws {
        let ciphertext = Data((0..<80).map { UInt8($0) })
        let request = try PopopxHardwareMeshBridgeRequest(
            messageID: " 00112233445566778899aabbccddeeff\t",
            ciphertext: ciphertext
        )
        let json = try request.encodedJSON()
        let decoded = try PopopxHardwareMeshBridgeRequest.decode(json)
        #expect(decoded == request)
        #expect(decoded.messageID == "00112233445566778899aabbccddeeff")
        #expect(decoded.ciphertext == ciphertext)
        // Known keys in any order, escaped key, unknown nested values and whitespace.
        let custom = Data(
            "{\n \"unknown\": {\"nested\":[1,true,null,\"x\",{}]}, \"ciphertext\" : \"\(PopopxHardwareCodec.standardBase64Encode(ciphertext))\", \"message\\u005fid\":\"\\u0061bc\" }"
                .utf8
        )
        let customDecoded = try PopopxHardwareMeshBridgeRequest.decode(custom)
        #expect(customDecoded.messageID == "abc")
        #expect(customDecoded.ciphertext == ciphertext)
        // First occurrence of a duplicate key wins, like the firmware parser.
        let duplicate = Data(
            "{\"message_id\":\"first\",\"message_id\":\"second\",\"ciphertext\":\"\"}".utf8
        )
        #expect(try PopopxHardwareMeshBridgeRequest.decode(duplicate).messageID == "first")
    }

    @Test func bridgeRequestRejectsMalformedJSONAndLimits() throws {
        let ciphertext = Data([1, 2, 3])
        let b64 = PopopxHardwareCodec.standardBase64Encode(ciphertext)
        let invalid: [String] = [
            "",
            "[]",
            "{\"message_id\":\"x\"}",
            "{\"ciphertext\":\"\(b64)\"}",
            "{\"message_id\":\"x\",\"ciphertext\":\"\(b64)\"} trailing",
            "{\"message_id\":\"x\",\"ciphertext\":\"\(b64)\",}",
            "{\"message_id\":\"\(String(repeating: "a", count: 257))\",\"ciphertext\":\"\(b64)\"}",
            "{\"message_id\":\" \t\",\"ciphertext\":\"\(b64)\"}",
            "{\"message_id\":\"a\\u0000b\",\"ciphertext\":\"\(b64)\"}",
            "{\"message_id\":\"a\\u0080b\",\"ciphertext\":\"\(b64)\"}",
            "{\"message_id\":\"a\",\"ciphertext\":\"%%%\"}",
            "{\"message_id\":\"a\",\"ciphertext\":\"\(b64)\",\"bad\":\"raw\u{0001}control\"}",
            "{\"message_id\":\"a\",\"ciphertext\":\"\(b64)\",\"deep\":\(String(repeating: "[", count: 17))}"
        ]
        for json in invalid {
            #expect(throws: PopopxHardwareError.format) {
                _ = try PopopxHardwareMeshBridgeRequest.decode(Data(json.utf8))
            }
        }
        let tooLarge = Data(repeating: 0x41, count: 2049)
        #expect(throws: PopopxHardwareError.buffer) {
            _ = try PopopxHardwareMeshBridgeRequest(messageID: "id", ciphertext: tooLarge)
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareMeshBridgeRequest(messageID: "id", ciphertext: Data()).encodedJSON()
        }
        // A raw control byte inside an unknown string is rejected by skipValue.
        let control = Data("{\"message_id\":\"a\",\"ciphertext\":\"\(b64)\",\"k\":\"\u{0001}\"}".utf8)
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareMeshBridgeRequest.decode(control)
        }
    }

    @Test func envelopeCodecRoundTripsAndMatchesFirmwareShape() throws {
        let envelope = PopopxMeshEnvelope(
            id: "00112233445566778899aabbccddeeff",
            sentAt: 1_700_000_000_000,
            kind: .text,
            body: "hello / \"hardware\"\n",
            hopTTL: 5,
            packetID: "00112233445566778899aabbccddeeff",
            localMeshOnly: false,
            smpBridge: nil
        )
        let encoded = try PopopxHardwareEnvelopeCodec.encode(envelope)
        let decoded = try PopopxHardwareEnvelopeCodec.decode(encoded)
        #expect(decoded == envelope)
        // Firmware encoder escapes slashes; decoder must accept both forms and a BOM.
        let firmwareStyle = Data(
            "\u{FEFF} \n{\"body\":\"echo:hi\",\"id\":\"abc\",\"kind\":\"text\",\"sentAt\":42}".utf8
        )
        let firmwareDecoded = try PopopxHardwareEnvelopeCodec.decode(firmwareStyle)
        #expect(firmwareDecoded.id == "abc")
        #expect(firmwareDecoded.body == "echo:hi")
        #expect(firmwareDecoded.sentAt == 42)
        #expect(firmwareDecoded.packetID == "abc")
        #expect(firmwareDecoded.hopTTL == 5)
        #expect(firmwareDecoded.localMeshOnly == false)

        let badCases: [String] = [
            "{}",
            "{\"id\":\"a\",\"kind\":\"text\",\"body\":\"x\"}",
            "{\"id\":\"a\",\"kind\":\"other\",\"body\":\"x\",\"sentAt\":1}",
            "{\"id\":\"a\",\"kind\":\"text\",\"body\":\"x\",\"sentAt\":-1}",
            "{\"id\":\"a\",\"kind\":\"text\",\"body\":\"x\",\"sentAt\":1} trailing",
            "{\"id\":\"\",\"kind\":\"text\",\"body\":\"x\",\"sentAt\":1}",
            "{\"id\":\"\(String(repeating: "a", count: 257))\",\"kind\":\"text\",\"body\":\"x\",\"sentAt\":1}",
            "{\"id\":\"a\",\"kind\":\"text\",\"body\":\"\(String(repeating: "b", count: 2049))\",\"sentAt\":1}"
        ]
        for json in badCases {
            #expect(throws: PopopxHardwareError.format) {
                _ = try PopopxHardwareEnvelopeCodec.decode(Data(json.utf8))
            }
        }
        #expect(throws: PopopxHardwareError.format) {
            _ = try PopopxHardwareEnvelopeCodec.encode(
                PopopxMeshEnvelope(
                    id: "a",
                    sentAt: 1,
                    kind: .text,
                    body: String(repeating: "b", count: 2049)
                )
            )
        }
    }

    @Test func inboundTimestampFallsBackForUnsynchronizedFirmwareClock() {
        let floor = PopopxHardwareNodeProtocol.minimumInboundTimestampMs
        #expect(floor == 1_577_836_800_000)
        #expect(
            PopopxHardwareNodeProtocol.resolvedInboundTimestamp(
                sentAt: 5_000,
                receivedAtMs: 1_700_000_000_000
            ) == 1_700_000_000_000
        )
        #expect(
            PopopxHardwareNodeProtocol.resolvedInboundTimestamp(
                sentAt: floor - 1,
                receivedAtMs: 1_700_000_000_000
            ) == 1_700_000_000_000
        )
        #expect(
            PopopxHardwareNodeProtocol.resolvedInboundTimestamp(
                sentAt: floor,
                receivedAtMs: 1_700_000_000_000
            ) == floor
        )
        #expect(
            PopopxHardwareNodeProtocol.resolvedInboundTimestamp(
                sentAt: 1_700_000_000_123,
                receivedAtMs: 1_600_000_000_000
            ) == 1_700_000_000_123
        )
        #expect(
            PopopxHardwareNodeProtocol.resolvedInboundTimestamp(
                sentAt: 0,
                receivedAtMs: 0
            ) == 1
        )
    }

    @Test func nativeMessageBuilderSealsAndFirmwareOpens() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let friend = PopopxHardwareFriend(
            nodeID: node.id,
            x25519PublicKey: node.x25519Public,
            ed25519PublicKey: node.ed25519Public,
            caps: .all,
            pairedAtMs: 1
        )
        let built = try PopopxHardwareMessageBuilder.nativeMessage(
            text: "hi node",
            phone: phone,
            friend: friend,
            sentAtMs: 2_000
        )
        #expect(built.messageID.utf8.count == 32)
        #expect(built.packet.type == PopopxMeshMessageType.meshBridge.rawValue)
        #expect(built.packet.ttl == PopopxHardwareNodeProtocol.defaultTTL)
        #expect(built.packet.ttl == 5)
        #expect(built.packet.senderID == PopopxHardwarePacketComposer.senderID(for: phone))
        #expect(built.packet.recipientID == (try PopopxHardwarePacketComposer.peerID(forX25519PublicKey: node.x25519Public)))
        let request = try PopopxHardwareMeshBridgeRequest.decode(built.packet.payload)
        #expect(request.messageID == built.messageID)
        let opened = try PopopxHardwareNativeBridge.open(
            recipientPrivateKey: node.x25519Private,
            blob: request.ciphertext,
            messageID: request.messageID
        )
        #expect(opened.senderPublicKey == phone.x25519Public)
        let inner = try PopopxHardwareEnvelopeCodec.decode(opened.plaintext)
        #expect(inner.id == built.messageID)
        #expect(inner.body == "hi node")
        #expect(inner.kind == .text)
        #expect(inner.sentAt == 2_000)
    }

    @Test func packetFramesFragmentWithinMTUAndReassemble() async throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let friend = PopopxHardwareFriend(
            nodeID: node.id,
            x25519PublicKey: node.x25519Public,
            ed25519PublicKey: node.ed25519Public,
            caps: .all,
            pairedAtMs: 1
        )
        let provision = PopopxHardwareProvision(
            smp: makeSMPConfig(relay: "smp://" + String(repeating: "a", count: 120) + ".invalid:5223/" + String(repeating: "q", count: 120), queue: "q"),
            xftp: makeXFTPConfig(relay: "xftp://" + String(repeating: "b", count: 120) + ".invalid/" + String(repeating: "f", count: 120))
        )
        let built = try PopopxHardwareMessageBuilder.provisioningPayload(
            provision: provision,
            phone: phone,
            friend: friend
        )
        #expect(built.packet.ttl == PopopxHardwareNodeProtocol.directTTL)
        let frames = try PopopxHardwarePacketComposer.frames(
            for: built.packet,
            maxFrameBytes: 180
        )
        #expect(frames.count > 1)
        for frame in frames {
            #expect(frame.count <= 180)
            let packet = try #require(PopopxMeshPacket.decode(frame))
            #expect(packet.type == PopopxMeshMessageType.fragment.rawValue)
            #expect(packet.ttl == PopopxHardwareNodeProtocol.directTTL)
            #expect(packet.senderID == built.packet.senderID)
            #expect(packet.recipientID == built.packet.recipientID)
        }
        let assembler = PopopxHardwareInboundAssembler()
        var completed: (type: UInt8, senderID: Data, payload: Data)?
        let now = Date(timeIntervalSince1970: 100)
        for frame in frames.reversed() {
            let outcome = await assembler.accept(frame: frame, now: now)
            if case let .reassembled(type, senderID, payload) = outcome {
                completed = (type, senderID, payload)
            }
        }
        let reassembled = try #require(completed)
        #expect(reassembled.type == PopopxMeshMessageType.pairingRequest.rawValue)
        #expect(reassembled.senderID == built.packet.senderID)
        #expect(reassembled.payload == built.packet.payload)
        #expect(try PopopxHardwarePairPayload.channelReply(from: reassembled.payload).kind == .provision)
    }

    @Test func inboundAssemblerLimitsPairAndNormalStreams() async throws {
        let phone = try makePhoneIdentity()
        let node = try makeNodeIdentity()
        let sender = PopopxHardwarePacketComposer.senderID(for: phone)
        let recipient = try PopopxHardwarePacketComposer.peerID(forX25519PublicKey: node.x25519Public)
        // Normal chat envelope fragments cap at 2048 reassembled bytes.
        let tooBigNormal = PopopxMeshPacket(
            type: PopopxMeshMessageType.meshBridge.rawValue,
            ttl: 5,
            timestamp: 1,
            senderID: sender,
            recipientID: recipient,
            payload: Data(repeating: 0x41, count: 2049)
        )
        let normalFrames = try PopopxHardwarePacketComposer.frames(for: tooBigNormal, maxFrameBytes: 180)
        let assembler = PopopxHardwareInboundAssembler()
        let now = Date(timeIntervalSince1970: 200)
        var outcomes: [PopopxHardwareInboundFrame] = []
        for frame in normalFrames {
            outcomes.append(await assembler.accept(frame: frame, now: now))
        }
        #expect(outcomes.contains(.dropped))
        #expect(!outcomes.contains { if case .reassembled = $0 { true } else { false } })

        // Pair streams at maxPayload (4158) exceed the normal cap but fit the pair cap.
        var pairPayload = Data("PXH1".utf8)
        pairPayload.append(Data(repeating: 0x42, count: 4154))
        let pairPacket = PopopxMeshPacket(
            type: PopopxMeshMessageType.pairingRequest.rawValue,
            ttl: 5,
            timestamp: 1,
            senderID: sender,
            recipientID: recipient,
            payload: pairPayload
        )
        let pairFrames = try PopopxHardwarePacketComposer.frames(for: pairPacket, maxFrameBytes: 180)
        var completePayload: Data?
        for frame in pairFrames {
            if case let .reassembled(_, _, payload) = await assembler.accept(frame: frame, now: now) {
                completePayload = payload
            }
        }
        #expect(completePayload == pairPayload)
        // Expired pair stream is dropped and does not resume.
        let expiredFrames = try PopopxHardwarePacketComposer.frames(for: pairPacket, maxFrameBytes: 180)
        #expect(expiredFrames.count > 2)
        let started = Date(timeIntervalSince1970: 300)
        let late = started.addingTimeInterval(61)
        let firstOutcome = await assembler.accept(frame: expiredFrames[0], now: started)
        guard case .stored = firstOutcome else {
            Issue.record("expected stored")
            return
        }
        #expect(await assembler.accept(frame: expiredFrames[1], now: late) == .dropped)
        let restarted = await assembler.accept(frame: expiredFrames[2], now: late)
        guard case .stored = restarted else {
            Issue.record("expected restarted stored")
            return
        }
    }

    @Test func inboundClassifierRoutesNodeFramesOnly() throws {
        let node = try makeNodeIdentity()
        let phone = try makePhoneIdentity()
        let qr = try makeQR(node: node)
        let hello = try PopopxHardwarePairHello.create(
            phone: phone,
            qr: qr,
            code: qr.code,
            timestampMs: 1_500
        )
        let ackBytes = try PopopxHardwarePairAck.build(
            node: node,
            caps: qr.caps,
            nodeNonce: qr.nonce,
            phoneNonce: hello.hello.phoneNonce,
            timestampMs: 1_600
        )
        let ackMessage = PopopxHardwareInboundParser.classify(
            type: PopopxMeshMessageType.pairingAck.rawValue,
            payload: ackBytes,
            senderID: PopopxHardwareNodeProtocol.nodeSenderID
        )
        guard case let .pairingAck(ack)? = ackMessage else {
            Issue.record("expected pairing ack")
            return
        }
        #expect(ack == (try PopopxHardwarePairAck.parse(packet: ackBytes)))

        let friend = try PopopxHardwareFriend(qr: qr, pairedAtMs: 1, peripheralIdentifier: nil)
        let channelReply = try PopopxHardwarePairChannel.seal(
            sender: node,
            friend: friend,
            kind: .provision,
            plaintext: Data("PROVISION_OK".utf8)
        )
        var replyPayload = Data([PopopxHardwarePairChannelKind.provision.rawValue])
        replyPayload.append(channelReply)
        let replyMessage = PopopxHardwareInboundParser.classify(
            type: PopopxMeshMessageType.pairingAck.rawValue,
            payload: replyPayload,
            senderID: PopopxHardwareNodeProtocol.nodeSenderID
        )
        guard case let .pairingChannelReply(kind, blob)? = replyMessage else {
            Issue.record("expected channel reply")
            return
        }
        #expect(kind == .provision)
        #expect(blob == channelReply)

        let ackFrame = PopopxMeshControlFrame.bridgedAck(
            messageId: " 00112233445566778899aabbccddeeff\n"
        )
        let bridged = PopopxHardwareInboundParser.classify(
            type: PopopxMeshMessageType.bridgedAck.rawValue,
            payload: ackFrame.payload,
            senderID: PopopxHardwareNodeProtocol.nodeSenderID
        )
        #expect(bridged == .bridgedAck(messageID: "00112233445566778899aabbccddeeff"))

        let envelopeJSON = try PopopxHardwareEnvelopeCodec.encode(
            PopopxMeshEnvelope(id: "abc", sentAt: 42, kind: .text, body: "echo:hi")
        )
        let envelopeMessage = PopopxHardwareInboundParser.classify(
            type: PopopxMeshMessageType.message.rawValue,
            payload: envelopeJSON,
            senderID: PopopxHardwareNodeProtocol.nodeSenderID
        )
        guard case let .envelope(envelope)? = envelopeMessage else {
            Issue.record("expected envelope")
            return
        }
        #expect(envelope.id == "abc")
        #expect(envelope.body == "echo:hi")

        let request = try PopopxHardwareMeshBridgeRequest(
            messageID: "id",
            ciphertext: Data(repeating: 1, count: 61)
        )
        let requestMessage = PopopxHardwareInboundParser.classify(
            type: PopopxMeshMessageType.meshBridge.rawValue,
            payload: try request.encodedJSON(),
            senderID: PopopxHardwareNodeProtocol.nodeSenderID
        )
        #expect(requestMessage == .nativeBridgeRequest(request))

        // Frames from a phone/mesh sender are not mistaken for node pairing/chat replies.
        let notNode = PopopxHardwareInboundParser.classify(
            type: PopopxMeshMessageType.bridgedAck.rawValue,
            payload: ackFrame.payload,
            senderID: Data("phone123".utf8)
        )
        #expect(notNode == nil)
        #expect(
            PopopxHardwareInboundParser.classify(
                type: PopopxMeshMessageType.pairingAck.rawValue,
                payload: Data("PXA1bad".utf8),
                senderID: PopopxHardwareNodeProtocol.nodeSenderID
            ) == nil
        )
        #expect(
            PopopxHardwareInboundParser.classify(
                type: PopopxMeshMessageType.bridgedAck.rawValue,
                payload: Data("BRIDGED_ACK:   ".utf8),
                senderID: PopopxHardwareNodeProtocol.nodeSenderID
            ) == nil
        )
    }

    @Test func protocolUUIDsAndNamesAreStable() {
        #expect(PopopxHardwareNodeProtocol.serviceUUID == "D3A6F5A1-2C4E-4B9A-8F7D-1E2C3B4A5960")
        #expect(PopopxHardwareNodeProtocol.characteristicUUID == "B7C1D4E2-5A6F-4B3C-9D8E-0F1A2B3C4D5E")
        #expect(PopopxHardwareNodeProtocol.peripheralName == "POPOPX-RELAY")
        #expect(PopopxHardwareNodeProtocol.advertisedName == "POPOPX")
        #expect(PopopxHardwareNodeProtocol.directTTL == 1)
        #expect(PopopxHardwareNodeProtocol.defaultTTL == 5)
        #expect(PopopxHardwareNodeProtocol.nodeSenderID == Data("ESP32S3!".utf8))
        #expect(PopopxHardwareNodeProtocol.isHardwareName("POPOPX-RELAY"))
        #expect(PopopxHardwareNodeProtocol.isHardwareName("  popopx \n"))
        #expect(!PopopxHardwareNodeProtocol.isHardwareName("Cabin Phone"))
        #expect(!PopopxHardwareNodeProtocol.isHardwareName(""))
        #expect(!PopopxHardwareNodeProtocol.isHardwareName(nil))
    }

    @Test func meshTransportSkipsHardwareNodeAdvertisements() {
        #expect(PopopxBLETransport.isHardwareNodePeripheral(localName: "POPOPX", peripheralName: nil))
        #expect(PopopxBLETransport.isHardwareNodePeripheral(localName: "popopx-relay", peripheralName: nil))
        #expect(PopopxBLETransport.isHardwareNodePeripheral(localName: nil, peripheralName: "POPOPX-RELAY"))
        #expect(PopopxBLETransport.isHardwareNodePeripheral(localName: "Cabin Phone", peripheralName: "POPOPX"))
        #expect(!PopopxBLETransport.isHardwareNodePeripheral(localName: "Cabin Phone", peripheralName: nil))
        #expect(!PopopxBLETransport.isHardwareNodePeripheral(localName: nil, peripheralName: nil))
    }
}
