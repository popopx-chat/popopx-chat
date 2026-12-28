//
//  PopopxHardwarePairing.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  PXQ1 authorization QR, PXH1 hello, PXA1 ack and persistent friend records.
//  Wire layout mirrors popopx_node_pairing.c byte for byte.
//

import CryptoKit
import Foundation

public struct PopopxHardwareCapabilities: OptionSet, Codable, Hashable, Sendable {
    public let rawValue: UInt8

    public init(rawValue: UInt8) {
        self.rawValue = rawValue
    }

    public static let ble = PopopxHardwareCapabilities(rawValue: 0x01)
    public static let smp = PopopxHardwareCapabilities(rawValue: 0x02)
    public static let lora = PopopxHardwareCapabilities(rawValue: 0x04)
    public static let all: PopopxHardwareCapabilities = [.ble, .smp, .lora]

    public var labels: [String] {
        var result: [String] = []
        if contains(.ble) { result.append("BLE") }
        if contains(.smp) { result.append("SMP") }
        if contains(.lora) { result.append("LORA") }
        return result
    }
}

public struct PopopxHardwarePairIdentity: Sendable {
    public static let maxIdentifierBytes = 64
    public static let keyByteCount = 32
    private static let ed25519SeedDomain = "popopx.pair.ed25519.seed.v1"
    private static let x25519Basepoint = Data([9] + [UInt8](repeating: 0, count: 31))

    public let id: String
    public let x25519Private: Data
    public let x25519Public: Data
    public let ed25519Seed: Data
    public let ed25519Public: Data

    public init(id: String, x25519Private: Data) throws {
        guard PopopxHardwareCodec.validIdentifier(id) else {
            throw PopopxHardwareError.format
        }
        guard x25519Private.count == Self.keyByteCount,
              !PopopxHardwareCodec.isZero(x25519Private)
        else {
            throw PopopxHardwareError.format
        }
        let agreementKey: Curve25519.KeyAgreement.PrivateKey
        do {
            agreementKey = try Curve25519.KeyAgreement.PrivateKey(
                rawRepresentation: x25519Private
            )
        } catch {
            throw PopopxHardwareError.crypto
        }
        let publicKey = agreementKey.publicKey.rawRepresentation
        guard publicKey.count == Self.keyByteCount,
              !PopopxHardwareCodec.isZero(publicKey)
        else {
            throw PopopxHardwareError.crypto
        }
        let seedKey = SymmetricKey(data: x25519Private)
        let seed = Data(HMAC<SHA256>.authenticationCode(
            for: Data(Self.ed25519SeedDomain.utf8),
            using: seedKey
        ))
        let signingKey: Curve25519.Signing.PrivateKey
        do {
            signingKey = try Curve25519.Signing.PrivateKey(rawRepresentation: seed)
        } catch {
            throw PopopxHardwareError.crypto
        }
        let signingPublic = signingKey.publicKey.rawRepresentation
        guard !PopopxHardwareCodec.isZero(signingPublic) else {
            throw PopopxHardwareError.crypto
        }
        self.id = id
        self.x25519Private = x25519Private
        self.x25519Public = publicKey
        self.ed25519Seed = seed
        self.ed25519Public = signingPublic
    }

    public static func generate(id: String) throws -> PopopxHardwarePairIdentity {
        for _ in 0..<4 {
            let key = Curve25519.KeyAgreement.PrivateKey()
            let raw = key.rawRepresentation
            guard !PopopxHardwareCodec.isZero(raw) else { continue }
            return try PopopxHardwarePairIdentity(id: id, x25519Private: raw)
        }
        throw PopopxHardwareError.crypto
    }

    func sign(domain: String, body: Data) throws -> Data {
        let message = Self.signatureInput(domain: domain, body: body)
        guard message.count <= 512 else { throw PopopxHardwareError.buffer }
        let key: Curve25519.Signing.PrivateKey
        do {
            key = try Curve25519.Signing.PrivateKey(rawRepresentation: ed25519Seed)
        } catch {
            throw PopopxHardwareError.crypto
        }
        do {
            return try key.signature(for: message)
        } catch {
            throw PopopxHardwareError.crypto
        }
    }

    static func verifySignature(
        publicKey: Data,
        domain: String,
        body: Data,
        signature: Data
    ) throws {
        guard publicKey.count == 32, signature.count == 64 else {
            throw PopopxHardwareError.auth
        }
        guard !PopopxHardwareCodec.isZero(publicKey) else {
            throw PopopxHardwareError.auth
        }
        let message = Self.signatureInput(domain: domain, body: body)
        guard message.count <= 512 else { throw PopopxHardwareError.buffer }
        let key: Curve25519.Signing.PublicKey
        do {
            key = try Curve25519.Signing.PublicKey(rawRepresentation: publicKey)
        } catch {
            throw PopopxHardwareError.auth
        }
        guard key.isValidSignature(signature, for: message) else {
            throw PopopxHardwareError.auth
        }
    }

    static func signatureInput(domain: String, body: Data) -> Data {
        var input = Data(domain.utf8)
        input.append(0)
        input.append(body)
        return input
    }
}

public enum PopopxHardwarePairCode {
    public static let modulus: UInt32 = 1_000_000
    public static let digitCount = 6

    public static func generate() -> UInt32 {
        var rng = SystemRandomNumberGenerator()
        var value: UInt32 = 0
        for _ in 0..<8 {
            value = UInt32.random(in: UInt32.min...UInt32.max, using: &rng)
            if value < 4_294_000_000 {
                return value % modulus
            }
        }
        return value % modulus
    }

    public static func format(_ code: UInt32) throws -> String {
        guard code < modulus else { throw PopopxHardwareError.format }
        var digits = [UInt8](repeating: UInt8(ascii: "0"), count: digitCount)
        var remaining = code
        var index = digitCount - 1
        while index >= 0 {
            digits[index] = UInt8(ascii: "0") + UInt8(remaining % 10)
            remaining /= 10
            index -= 1
        }
        return String(decoding: digits, as: UTF8.self)
    }

    /// Strict six-ASCII-digit parse used by the confirmation sheet.
    public static func parse(_ text: String) -> UInt32? {
        let bytes = Array(text.utf8)
        guard bytes.count == digitCount,
              bytes.allSatisfy({ $0 >= UInt8(ascii: "0") && $0 <= UInt8(ascii: "9") })
        else {
            return nil
        }
        var value: UInt32 = 0
        for byte in bytes {
            value = value * 10 + UInt32(byte - UInt8(ascii: "0"))
        }
        return value < modulus ? value : nil
    }
}

public struct PopopxHardwarePairQR: Equatable, Sendable {
    public static let uriPrefix = "popopx://pair?v=1&p="
    public static let uriMaxBytes = 512
    public static let packetMaxBytes = 320
    public static let minimumPacketBytes = 109 + 1 + 64
    private static let qrDomain = "popopx.pair.qr.v1"

    public let version: UInt8
    public let caps: PopopxHardwareCapabilities
    public let nodeID: String
    public let issuedMs: UInt64
    public let expiresMs: UInt64
    public let code: UInt32
    public let nodeX25519Public: Data
    public let nodeEd25519Public: Data
    public let nonce: Data
    public let signature: Data

    public init(
        version: UInt8,
        caps: PopopxHardwareCapabilities,
        nodeID: String,
        issuedMs: UInt64,
        expiresMs: UInt64,
        code: UInt32,
        nodeX25519Public: Data,
        nodeEd25519Public: Data,
        nonce: Data,
        signature: Data
    ) {
        self.version = version
        self.caps = caps
        self.nodeID = nodeID
        self.issuedMs = issuedMs
        self.expiresMs = expiresMs
        self.code = code
        self.nodeX25519Public = nodeX25519Public
        self.nodeEd25519Public = nodeEd25519Public
        self.nonce = nonce
        self.signature = signature
    }

    public static func create(
        node: PopopxHardwarePairIdentity,
        caps: PopopxHardwareCapabilities,
        code: UInt32,
        issuedMs: UInt64,
        ttlMs: UInt64,
        nonce: Data? = nil
    ) throws -> PopopxHardwarePairQR {
        guard PopopxHardwareCodec.validCaps(caps.rawValue),
              code < PopopxHardwarePairCode.modulus,
              ttlMs > 0,
              issuedMs <= UInt64.max - ttlMs
        else {
            throw PopopxHardwareError.format
        }
        guard !node.x25519Public.isEmpty, !node.ed25519Public.isEmpty else {
            throw PopopxHardwareError.format
        }
        let nonceData: Data
        if let nonce {
            guard nonce.count == 16 else { throw PopopxHardwareError.argument }
            nonceData = nonce
        } else {
            nonceData = Data((0..<16).map { _ in UInt8.random(in: 0...255) })
        }
        var qr = PopopxHardwarePairQR(
            version: 1,
            caps: caps,
            nodeID: node.id,
            issuedMs: issuedMs,
            expiresMs: issuedMs + ttlMs,
            code: code,
            nodeX25519Public: node.x25519Public,
            nodeEd25519Public: node.ed25519Public,
            nonce: nonceData,
            signature: Data(repeating: 0, count: 64)
        )
        let body = try qr.body()
        let signature = try node.sign(domain: qrDomain, body: body)
        qr = PopopxHardwarePairQR(
            version: 1,
            caps: caps,
            nodeID: node.id,
            issuedMs: issuedMs,
            expiresMs: issuedMs + ttlMs,
            code: code,
            nodeX25519Public: node.x25519Public,
            nodeEd25519Public: node.ed25519Public,
            nonce: nonceData,
            signature: signature
        )
        return qr
    }

    public var uri: String {
        get throws {
            let body = try body()
            var packet = body
            packet.append(signature)
            guard packet.count <= Self.packetMaxBytes else {
                throw PopopxHardwareError.buffer
            }
            let uri = Self.uriPrefix + PopopxHardwareCodec.base64URLEncode(packet)
            guard uri.utf8.count <= Self.uriMaxBytes else {
                throw PopopxHardwareError.buffer
            }
            return uri
        }
    }

    public init(uri: String) throws {
        guard uri.hasPrefix(Self.uriPrefix) else {
            throw PopopxHardwareError.format
        }
        let payload = String(uri.dropFirst(Self.uriPrefix.count))
        guard !payload.isEmpty else { throw PopopxHardwareError.format }
        let packet: Data
        do {
            packet = try PopopxHardwareCodec.base64URLDecode(payload)
        } catch {
            throw PopopxHardwareError.format
        }
        self = try Self.parse(packet: packet)
    }

    public static func parse(packet: Data) throws -> PopopxHardwarePairQR {
        let bytes = [UInt8](packet)
        guard bytes.count >= minimumPacketBytes, bytes.count <= packetMaxBytes else {
            throw PopopxHardwareError.format
        }
        var reader = PopopxHardwareReader(packet)
        guard let magic = reader.readBytes(4),
              magic == Data("PXQ1".utf8),
              let version = reader.readByte(),
              let capsRaw = reader.readByte(),
              let reserved = reader.readUInt16(),
              let idLength = reader.readByte(),
              let code = reader.readUInt32(),
              let issued = reader.readUInt64(),
              let expires = reader.readUInt64(),
              let nodeX25519 = reader.readBytes(32),
              let nodeEd25519 = reader.readBytes(32),
              let nonce = reader.readBytes(16)
        else {
            throw PopopxHardwareError.format
        }
        guard idLength > 0, idLength <= PopopxHardwarePairIdentity.maxIdentifierBytes else {
            throw PopopxHardwareError.format
        }
        guard let idData = reader.readBytes(Int(idLength)),
              let nodeID = String(data: idData, encoding: .utf8),
              PopopxHardwareCodec.validIdentifier(nodeID),
              reader.position == bytes.count - 64,
              let signature = reader.readBytes(64),
              reader.position == bytes.count
        else {
            throw PopopxHardwareError.format
        }
        guard version == 1,
              reserved == 0,
              PopopxHardwareCodec.validCaps(capsRaw),
              code < PopopxHardwarePairCode.modulus
        else {
            throw PopopxHardwareError.format
        }
        return PopopxHardwarePairQR(
            version: version,
            caps: PopopxHardwareCapabilities(rawValue: capsRaw),
            nodeID: nodeID,
            issuedMs: issued,
            expiresMs: expires,
            code: code,
            nodeX25519Public: nodeX25519,
            nodeEd25519Public: nodeEd25519,
            nonce: nonce,
            signature: signature
        )
    }

    public func verify(nowMs: UInt64) throws {
        let body = try body()
        guard expiresMs > issuedMs, nowMs >= issuedMs, nowMs <= expiresMs else {
            throw PopopxHardwareError.expired
        }
        try PopopxHardwarePairIdentity.verifySignature(
            publicKey: nodeEd25519Public,
            domain: Self.qrDomain,
            body: body,
            signature: signature
        )
        guard nodeX25519Public.count == 32,
              !PopopxHardwareCodec.isZero(nodeX25519Public)
        else {
            throw PopopxHardwareError.auth
        }
    }

    public var packet: Data {
        get throws {
            var packet = try body()
            packet.append(signature)
            return packet
        }
    }

    func body() throws -> Data {
        guard version == 1,
              PopopxHardwareCodec.validCaps(caps.rawValue),
              code < PopopxHardwarePairCode.modulus,
              PopopxHardwareCodec.validIdentifier(nodeID),
              nodeX25519Public.count == 32,
              nodeEd25519Public.count == 32,
              nonce.count == 16,
              signature.count == 64
        else {
            throw PopopxHardwareError.format
        }
        let idBytes = Data(nodeID.utf8)
        var writer = PopopxHardwareWriter()
        writer.appendRaw(Array("PXQ1".utf8))
        writer.append(version)
        writer.append(caps.rawValue)
        writer.appendUInt16(0)
        writer.append(UInt8(idBytes.count))
        writer.appendUInt32(code)
        writer.appendUInt64(issuedMs)
        writer.appendUInt64(expiresMs)
        writer.append(nodeX25519Public)
        writer.append(nodeEd25519Public)
        writer.append(nonce)
        writer.append(idBytes)
        return writer.data
    }
}

public struct PopopxHardwarePairHello: Equatable, Sendable {
    public static let minimumPacketBytes = 114 + 1 + 64
    public static let packetMaxBytes = 320
    private static let helloDomain = "popopx.pair.hello.v1"

    public let version: UInt8
    public let phoneID: String
    public let code: UInt32
    public let timestampMs: UInt64
    public let nodeNonce: Data
    public let phoneNonce: Data
    public let phoneX25519Public: Data
    public let phoneEd25519Public: Data
    public let signature: Data

    public init(
        version: UInt8 = 1,
        phoneID: String,
        code: UInt32,
        timestampMs: UInt64,
        nodeNonce: Data,
        phoneNonce: Data,
        phoneX25519Public: Data,
        phoneEd25519Public: Data,
        signature: Data
    ) {
        self.version = version
        self.phoneID = phoneID
        self.code = code
        self.timestampMs = timestampMs
        self.nodeNonce = nodeNonce
        self.phoneNonce = phoneNonce
        self.phoneX25519Public = phoneX25519Public
        self.phoneEd25519Public = phoneEd25519Public
        self.signature = signature
    }

    public static func create(
        phone: PopopxHardwarePairIdentity,
        qr: PopopxHardwarePairQR,
        code: UInt32,
        timestampMs: UInt64,
        phoneNonce: Data? = nil
    ) throws -> (hello: PopopxHardwarePairHello, packet: Data) {
        guard code < PopopxHardwarePairCode.modulus else {
            throw PopopxHardwareError.format
        }
        try qr.verify(nowMs: timestampMs)
        let nonceData: Data
        if let phoneNonce {
            guard phoneNonce.count == 16 else { throw PopopxHardwareError.argument }
            nonceData = phoneNonce
        } else {
            nonceData = Data((0..<16).map { _ in UInt8.random(in: 0...255) })
        }
        var hello = PopopxHardwarePairHello(
            phoneID: phone.id,
            code: code,
            timestampMs: timestampMs,
            nodeNonce: qr.nonce,
            phoneNonce: nonceData,
            phoneX25519Public: phone.x25519Public,
            phoneEd25519Public: phone.ed25519Public,
            signature: Data(repeating: 0, count: 64)
        )
        let body = try hello.body()
        let signature = try phone.sign(domain: helloDomain, body: body)
        hello = PopopxHardwarePairHello(
            phoneID: phone.id,
            code: code,
            timestampMs: timestampMs,
            nodeNonce: qr.nonce,
            phoneNonce: nonceData,
            phoneX25519Public: phone.x25519Public,
            phoneEd25519Public: phone.ed25519Public,
            signature: signature
        )
        var packet = body
        packet.append(signature)
        guard packet.count <= packetMaxBytes else { throw PopopxHardwareError.buffer }
        return (hello, packet)
    }

    public static func parse(packet: Data) throws -> PopopxHardwarePairHello {
        let bytes = [UInt8](packet)
        guard bytes.count >= minimumPacketBytes, bytes.count <= packetMaxBytes else {
            throw PopopxHardwareError.format
        }
        var reader = PopopxHardwareReader(packet)
        guard let magic = reader.readBytes(4),
              magic == Data("PXH1".utf8),
              let version = reader.readByte(),
              let idLength = reader.readByte(),
              let code = reader.readUInt32(),
              let timestamp = reader.readUInt64(),
              let nodeNonce = reader.readBytes(16),
              let phoneNonce = reader.readBytes(16),
              let phoneX25519 = reader.readBytes(32),
              let phoneEd25519 = reader.readBytes(32)
        else {
            throw PopopxHardwareError.format
        }
        guard idLength > 0, idLength <= PopopxHardwarePairIdentity.maxIdentifierBytes else {
            throw PopopxHardwareError.format
        }
        guard let idData = reader.readBytes(Int(idLength)),
              let phoneID = String(data: idData, encoding: .utf8),
              PopopxHardwareCodec.validIdentifier(phoneID),
              reader.position == bytes.count - 64,
              let signature = reader.readBytes(64),
              reader.position == bytes.count,
              version == 1,
              code < PopopxHardwarePairCode.modulus
        else {
            throw PopopxHardwareError.format
        }
        return PopopxHardwarePairHello(
            version: version,
            phoneID: phoneID,
            code: code,
            timestampMs: timestamp,
            nodeNonce: nodeNonce,
            phoneNonce: phoneNonce,
            phoneX25519Public: phoneX25519,
            phoneEd25519Public: phoneEd25519,
            signature: signature
        )
    }

    public func verify(qr: PopopxHardwarePairQR, nowMs: UInt64) throws {
        let body = try body()
        guard phoneX25519Public.count == 32,
              phoneEd25519Public.count == 32,
              !PopopxHardwareCodec.isZero(phoneX25519Public),
              !PopopxHardwareCodec.isZero(phoneEd25519Public)
        else {
            throw PopopxHardwareError.auth
        }
        try PopopxHardwarePairIdentity.verifySignature(
            publicKey: phoneEd25519Public,
            domain: Self.helloDomain,
            body: body,
            signature: signature
        )
        guard nodeNonce == qr.nonce else { throw PopopxHardwareError.auth }
        guard code == qr.code else { throw PopopxHardwareError.codeMismatch }
        guard nowMs >= qr.issuedMs, nowMs <= qr.expiresMs,
              timestampMs >= qr.issuedMs, timestampMs <= qr.expiresMs
        else {
            throw PopopxHardwareError.expired
        }
    }

    func body() throws -> Data {
        guard version == 1,
              PopopxHardwareCodec.validIdentifier(phoneID),
              code < PopopxHardwarePairCode.modulus,
              nodeNonce.count == 16,
              phoneNonce.count == 16,
              phoneX25519Public.count == 32,
              phoneEd25519Public.count == 32,
              signature.count == 64
        else {
            throw PopopxHardwareError.format
        }
        let idBytes = Data(phoneID.utf8)
        var writer = PopopxHardwareWriter()
        writer.appendRaw(Array("PXH1".utf8))
        writer.append(version)
        writer.append(UInt8(idBytes.count))
        writer.appendUInt32(code)
        writer.appendUInt64(timestampMs)
        writer.append(nodeNonce)
        writer.append(phoneNonce)
        writer.append(phoneX25519Public)
        writer.append(phoneEd25519Public)
        writer.append(idBytes)
        return writer.data
    }
}

public struct PopopxHardwarePairAck: Equatable, Sendable {
    public static let minimumPacketBytes = 111 + 1 + 64
    public static let packetMaxBytes = 320
    private static let ackDomain = "popopx.pair.ack.v1"

    public let version: UInt8
    public let caps: PopopxHardwareCapabilities
    public let nodeID: String
    public let timestampMs: UInt64
    public let nodeNonce: Data
    public let phoneNonce: Data
    public let nodeX25519Public: Data
    public let nodeEd25519Public: Data
    public let signature: Data

    public init(
        version: UInt8 = 1,
        caps: PopopxHardwareCapabilities,
        nodeID: String,
        timestampMs: UInt64,
        nodeNonce: Data,
        phoneNonce: Data,
        nodeX25519Public: Data,
        nodeEd25519Public: Data,
        signature: Data
    ) {
        self.version = version
        self.caps = caps
        self.nodeID = nodeID
        self.timestampMs = timestampMs
        self.nodeNonce = nodeNonce
        self.phoneNonce = phoneNonce
        self.nodeX25519Public = nodeX25519Public
        self.nodeEd25519Public = nodeEd25519Public
        self.signature = signature
    }

    /// Node-side builder. The phone only verifies `PXA1` bytes received from the node.
    public static func build(
        node: PopopxHardwarePairIdentity,
        caps: PopopxHardwareCapabilities,
        nodeNonce: Data,
        phoneNonce: Data,
        timestampMs: UInt64
    ) throws -> Data {
        guard PopopxHardwareCodec.validCaps(caps.rawValue),
              PopopxHardwareCodec.validIdentifier(node.id),
              nodeNonce.count == 16,
              phoneNonce.count == 16
        else {
            throw PopopxHardwareError.format
        }
        let idBytes = Data(node.id.utf8)
        var writer = PopopxHardwareWriter()
        writer.appendRaw(Array("PXA1".utf8))
        writer.append(1)
        writer.append(caps.rawValue)
        writer.append(UInt8(idBytes.count))
        writer.appendUInt64(timestampMs)
        writer.append(nodeNonce)
        writer.append(phoneNonce)
        writer.append(node.x25519Public)
        writer.append(node.ed25519Public)
        writer.append(idBytes)
        let body = writer.data
        let signature = try node.sign(domain: ackDomain, body: body)
        var packet = body
        packet.append(signature)
        guard packet.count <= packetMaxBytes else { throw PopopxHardwareError.buffer }
        return packet
    }

    public static func parse(packet: Data) throws -> PopopxHardwarePairAck {
        let bytes = [UInt8](packet)
        guard bytes.count >= minimumPacketBytes, bytes.count <= packetMaxBytes else {
            throw PopopxHardwareError.format
        }
        var reader = PopopxHardwareReader(packet)
        guard let magic = reader.readBytes(4),
              magic == Data("PXA1".utf8),
              let version = reader.readByte(),
              let capsRaw = reader.readByte(),
              let idLength = reader.readByte(),
              let timestamp = reader.readUInt64(),
              let nodeNonce = reader.readBytes(16),
              let phoneNonce = reader.readBytes(16),
              let nodeX25519 = reader.readBytes(32),
              let nodeEd25519 = reader.readBytes(32)
        else {
            throw PopopxHardwareError.format
        }
        guard idLength > 0, idLength <= PopopxHardwarePairIdentity.maxIdentifierBytes else {
            throw PopopxHardwareError.format
        }
        guard let idData = reader.readBytes(Int(idLength)),
              let nodeID = String(data: idData, encoding: .utf8),
              PopopxHardwareCodec.validIdentifier(nodeID),
              reader.position == bytes.count - 64,
              let signature = reader.readBytes(64),
              reader.position == bytes.count,
              version == 1,
              PopopxHardwareCodec.validCaps(capsRaw)
        else {
            throw PopopxHardwareError.format
        }
        return PopopxHardwarePairAck(
            version: version,
            caps: PopopxHardwareCapabilities(rawValue: capsRaw),
            nodeID: nodeID,
            timestampMs: timestamp,
            nodeNonce: nodeNonce,
            phoneNonce: phoneNonce,
            nodeX25519Public: nodeX25519,
            nodeEd25519Public: nodeEd25519,
            signature: signature
        )
    }

    public func verify(
        qr: PopopxHardwarePairQR,
        hello: PopopxHardwarePairHello,
        nowMs: UInt64
    ) throws {
        let bytes = [UInt8](try packet())
        guard bytes.count >= Self.minimumPacketBytes else {
            throw PopopxHardwareError.format
        }
        let body = Data(bytes.prefix(bytes.count - 64))
        try PopopxHardwarePairIdentity.verifySignature(
            publicKey: qr.nodeEd25519Public,
            domain: Self.ackDomain,
            body: body,
            signature: signature
        )
        guard caps == qr.caps,
              nodeID == qr.nodeID,
              nodeX25519Public == qr.nodeX25519Public,
              nodeEd25519Public == qr.nodeEd25519Public,
              nodeNonce == qr.nonce,
              phoneNonce == hello.phoneNonce
        else {
            throw PopopxHardwareError.auth
        }
        guard nowMs >= qr.issuedMs, nowMs <= qr.expiresMs,
              timestampMs >= qr.issuedMs, timestampMs <= qr.expiresMs
        else {
            throw PopopxHardwareError.expired
        }
    }

    public func packet() throws -> Data {
        guard version == 1,
              PopopxHardwareCodec.validCaps(caps.rawValue),
              PopopxHardwareCodec.validIdentifier(nodeID),
              nodeNonce.count == 16,
              phoneNonce.count == 16,
              nodeX25519Public.count == 32,
              nodeEd25519Public.count == 32,
              signature.count == 64
        else {
            throw PopopxHardwareError.format
        }
        let idBytes = Data(nodeID.utf8)
        var writer = PopopxHardwareWriter()
        writer.appendRaw(Array("PXA1".utf8))
        writer.append(version)
        writer.append(caps.rawValue)
        writer.append(UInt8(idBytes.count))
        writer.appendUInt64(timestampMs)
        writer.append(nodeNonce)
        writer.append(phoneNonce)
        writer.append(nodeX25519Public)
        writer.append(nodeEd25519Public)
        writer.append(idBytes)
        var packet = writer.data
        packet.append(signature)
        return packet
    }
}

public struct PopopxHardwareFriend: Codable, Equatable, Hashable, Sendable, Identifiable {
    public let nodeID: String
    public let x25519PublicKey: Data
    public let ed25519PublicKey: Data
    public let caps: PopopxHardwareCapabilities
    public let pairedAtMs: UInt64
    public var peripheralIdentifier: String?
    public var displayName: String?

    public var id: String { nodeID }

    public init(
        nodeID: String,
        x25519PublicKey: Data,
        ed25519PublicKey: Data,
        caps: PopopxHardwareCapabilities,
        pairedAtMs: UInt64,
        peripheralIdentifier: String? = nil,
        displayName: String? = nil
    ) {
        self.nodeID = nodeID
        self.x25519PublicKey = x25519PublicKey
        self.ed25519PublicKey = ed25519PublicKey
        self.caps = caps
        self.pairedAtMs = pairedAtMs
        self.peripheralIdentifier = peripheralIdentifier
        self.displayName = displayName
    }

    public var isValid: Bool {
        PopopxHardwareCodec.validIdentifier(nodeID)
            && x25519PublicKey.count == 32
            && ed25519PublicKey.count == 32
            && !PopopxHardwareCodec.isZero(x25519PublicKey)
            && !PopopxHardwareCodec.isZero(ed25519PublicKey)
            && PopopxHardwareCodec.validCaps(caps.rawValue)
    }

    public init(qr: PopopxHardwarePairQR, pairedAtMs: UInt64, peripheralIdentifier: String?) throws {
        self.init(
            nodeID: qr.nodeID,
            x25519PublicKey: qr.nodeX25519Public,
            ed25519PublicKey: qr.nodeEd25519Public,
            caps: qr.caps,
            pairedAtMs: pairedAtMs,
            peripheralIdentifier: peripheralIdentifier
        )
        guard isValid else { throw PopopxHardwareError.format }
    }
}
