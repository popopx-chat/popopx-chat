//
//  PopopxHardwareStore.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Persistent hardware-friend archive (PPFS), pairing identity snapshot and
//  message builders shared with the ESP32 node pairing store.
//

import CryptoKit
import Foundation

public enum PopopxHardwareFriendArchive {
    public static let magic = "PPFS"
    public static let version: UInt8 = 1
    public static let maxFriends = 8
    public static let maxIdentifierBytes = 64
    public static let maxArchiveBytes = 5 + maxFriends * 138 + 4

    public static func encode(_ friends: [PopopxHardwareFriend]) throws -> Data {
        guard friends.count <= maxFriends else {
            throw PopopxHardwareError.full
        }
        var seen = Set<String>()
        var writer = PopopxHardwareWriter()
        writer.appendRaw(Array(magic.utf8))
        writer.append(version)
        writer.append(UInt8(friends.count))
        for friend in friends {
            guard friend.isValid,
                  !seen.contains(friend.nodeID),
                  Data(friend.nodeID.utf8).count == friend.nodeID.utf8.count,
                  Data(friend.nodeID.utf8).count <= maxIdentifierBytes
            else {
                throw PopopxHardwareError.format
            }
            seen.insert(friend.nodeID)
            let idBytes = Data(friend.nodeID.utf8)
            writer.append(UInt8(idBytes.count))
            writer.append(idBytes)
            writer.append(friend.x25519PublicKey)
            writer.append(friend.ed25519PublicKey)
            writer.append(friend.caps.rawValue)
            writer.appendUInt64(friend.pairedAtMs)
        }
        let crc = crc32(writer.data)
        writer.appendUInt32(crc)
        guard writer.data.count <= maxArchiveBytes else {
            throw PopopxHardwareError.buffer
        }
        return writer.data
    }

    public static func decode(_ data: Data) throws -> [PopopxHardwareFriend] {
        let bytes = [UInt8](data)
        guard bytes.count >= 10, bytes.count <= maxArchiveBytes else {
            throw PopopxHardwareError.format
        }
        let bodyLength = bytes.count - 4
        let storedCRC = (UInt32(bytes[bodyLength]) << 24)
            | (UInt32(bytes[bodyLength + 1]) << 16)
            | (UInt32(bytes[bodyLength + 2]) << 8)
            | UInt32(bytes[bodyLength + 3])
        let calculatedCRC = crc32(Data(bytes[0..<bodyLength]))
        guard storedCRC == calculatedCRC else {
            throw PopopxHardwareError.format
        }
        var reader = PopopxHardwareReader(Data(bytes[0..<bodyLength]))
        guard let magicBytes = reader.readBytes(4),
              magicBytes == Data(magic.utf8),
              let version = reader.readByte(),
              let count = reader.readByte(),
              version == PopopxHardwareFriendArchive.version,
              Int(count) <= maxFriends
        else {
            throw PopopxHardwareError.format
        }
        var friends: [PopopxHardwareFriend] = []
        friends.reserveCapacity(Int(count))
        var seen = Set<String>()
        for _ in 0..<Int(count) {
            guard let idLength = reader.readByte(),
                  idLength > 0,
                  Int(idLength) <= maxIdentifierBytes,
                  let idBytes = reader.readBytes(Int(idLength)),
                  let nodeID = String(data: idBytes, encoding: .utf8),
                  PopopxHardwareCodec.validIdentifier(nodeID),
                  let x25519 = reader.readBytes(32),
                  let ed25519 = reader.readBytes(32),
                  let capsByte = reader.readByte(),
                  let pairedAt = reader.readUInt64()
            else {
                throw PopopxHardwareError.format
            }
            let caps = PopopxHardwareCapabilities(rawValue: capsByte)
            guard PopopxHardwareCodec.validCaps(caps.rawValue),
                  !PopopxHardwareCodec.isZero(x25519),
                  !PopopxHardwareCodec.isZero(ed25519),
                  !seen.contains(nodeID)
            else {
                throw PopopxHardwareError.format
            }
            seen.insert(nodeID)
            friends.append(
                PopopxHardwareFriend(
                    nodeID: nodeID,
                    x25519PublicKey: x25519,
                    ed25519PublicKey: ed25519,
                    caps: caps,
                    pairedAtMs: pairedAt
                )
            )
        }
        guard reader.remaining == 0 else {
            throw PopopxHardwareError.format
        }
        return friends
    }

    static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data {
            crc ^= UInt32(byte)
            for _ in 0..<8 {
                if crc & 1 != 0 {
                    crc = (crc >> 1) ^ 0xEDB8_8320
                } else {
                    crc >>= 1
                }
            }
        }
        return crc ^ 0xFFFF_FFFF
    }
}

public struct PopopxHardwareIdentitySnapshot: Codable, Equatable, Sendable {
    public let id: String
    public let x25519PrivateKey: Data

    public init(identity: PopopxHardwarePairIdentity) {
        self.id = identity.id
        self.x25519PrivateKey = identity.x25519Private
    }

    public init(id: String, x25519PrivateKey: Data) throws {
        _ = try PopopxHardwarePairIdentity(id: id, x25519Private: x25519PrivateKey)
        self.id = id
        self.x25519PrivateKey = x25519PrivateKey
    }

    public var identity: PopopxHardwarePairIdentity? {
        try? PopopxHardwarePairIdentity(id: id, x25519Private: x25519PrivateKey)
    }

    public func encoded() throws -> Data {
        try JSONEncoder().encode(self)
    }

    public init(decoding data: Data) throws {
        let decoded: PopopxHardwareIdentitySnapshot
        do {
            decoded = try JSONDecoder().decode(Self.self, from: data)
        } catch {
            throw PopopxHardwareError.format
        }
        guard decoded.identity != nil else {
            throw PopopxHardwareError.format
        }
        self = decoded
    }
}

public enum PopopxHardwareMessageBuilder {
    public static func generateMessageID() -> String {
        var generator = SystemRandomNumberGenerator()
        let bytes = Data((0..<16).map { _ in UInt8.random(in: 0...255, using: &generator) })
        return PopopxHardwareCodec.hex(bytes)
    }

    public static func nativeMessage(
        text: String,
        phone: PopopxHardwarePairIdentity,
        friend: PopopxHardwareFriend,
        messageID: String? = nil,
        sentAtMs: UInt64 = PopopxMeshPacket.nowMillis,
        ttl: UInt8 = PopopxHardwareNodeProtocol.defaultTTL
    ) throws -> (
        messageID: String,
        envelope: PopopxMeshEnvelope,
        request: PopopxHardwareMeshBridgeRequest,
        packet: PopopxMeshPacket
    ) {
        guard friend.isValid else { throw PopopxHardwareError.format }
        let rawID = messageID ?? generateMessageID()
        let normalizedID = try PopopxHardwareNativeBridge.normalizeMessageID(rawID)
        let envelope = PopopxMeshEnvelope(
            id: normalizedID,
            sentAt: sentAtMs,
            kind: .text,
            body: text,
            hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
            packetID: normalizedID,
            localMeshOnly: false,
            smpBridge: nil
        )
        let envelopeData = try PopopxHardwareEnvelopeCodec.encode(envelope)
        let sealed = try PopopxHardwareNativeBridge.seal(
            senderPrivateKey: phone.x25519Private,
            recipientPublicKey: friend.x25519PublicKey,
            messageID: normalizedID,
            plaintext: envelopeData
        )
        let request = try PopopxHardwareMeshBridgeRequest(
            messageID: normalizedID,
            ciphertext: sealed
        )
        let packet = try PopopxHardwarePacketComposer.nativeBridgePacket(
            request: request,
            phone: phone,
            friend: friend,
            timestampMs: sentAtMs,
            ttl: ttl
        )
        return (normalizedID, envelope, request, packet)
    }

    public static func provisioningPayload(
        provision: PopopxHardwareProvision,
        phone: PopopxHardwarePairIdentity,
        friend: PopopxHardwareFriend
    ) throws -> (
        provisionBytes: Data,
        sealedBlob: Data,
        packetPayload: Data,
        packet: PopopxMeshPacket
    ) {
        guard friend.isValid else { throw PopopxHardwareError.format }
        let provisionBytes = try provision.encoded()
        let sealedBlob = try PopopxHardwarePairChannel.seal(
            sender: phone,
            friend: friend,
            kind: .provision,
            plaintext: provisionBytes
        )
        let payload = try PopopxHardwarePairPayload.channelRequest(
            kind: .provision,
            sealedBlob: sealedBlob
        )
        let packet = try PopopxHardwarePacketComposer.pairingRequestPacket(
            payload: payload,
            phone: phone,
            nodeX25519PublicKey: friend.x25519PublicKey,
            ttl: PopopxHardwareNodeProtocol.directTTL
        )
        return (provisionBytes, sealedBlob, payload, packet)
    }

    public static func provisioningPacket(
        provisionBytes: Data,
        phone: PopopxHardwarePairIdentity,
        friend: PopopxHardwareFriend
    ) throws -> (
        sealedBlob: Data,
        packetPayload: Data,
        packet: PopopxMeshPacket
    ) {
        guard friend.isValid else { throw PopopxHardwareError.format }
        let sealedBlob = try PopopxHardwarePairChannel.seal(
            sender: phone,
            friend: friend,
            kind: .provision,
            plaintext: provisionBytes
        )
        let payload = try PopopxHardwarePairPayload.channelRequest(
            kind: .provision,
            sealedBlob: sealedBlob
        )
        let packet = try PopopxHardwarePacketComposer.pairingRequestPacket(
            payload: payload,
            phone: phone,
            nodeX25519PublicKey: friend.x25519PublicKey,
            ttl: PopopxHardwareNodeProtocol.directTTL
        )
        return (sealedBlob, payload, packet)
    }
}
