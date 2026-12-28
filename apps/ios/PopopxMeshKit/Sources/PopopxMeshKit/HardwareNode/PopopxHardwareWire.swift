//
//  PopopxHardwareWire.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Mesh-packet framing, strict JSON codecs and fragment reassembly for ESP32 hardware
//  nodes. Mirrors the C contracts in `popopx_transport_router.c` and
//  `popopx_mesh_envelope.c`.
//

import Foundation

// MARK: - Node constants

public enum PopopxHardwareNodeProtocol {
    public static let serviceUUID = "D3A6F5A1-2C4E-4B9A-8F7D-1E2C3B4A5960"
    public static let characteristicUUID = "B7C1D4E2-5A6F-4B3C-9D8E-0F1A2B3C4D5E"
    public static let peripheralName = "POPOPX-RELAY"
    public static let advertisedName = "POPOPX"
    public static let nodeSenderID = Data("ESP32S3!".utf8)
    public static let defaultTTL: UInt8 = 5
    public static let directTTL: UInt8 = 1
    public static let firmwareMTU = 180
    public static let maxJSONBytes = 8448
    public static let minATTFrameBytes = 44
    /// 2020-01-01 00:00:00 UTC. ESP32 nodes without SNTP report uptime milliseconds.
    public static let minimumInboundTimestampMs: UInt64 = 1_577_836_800_000

    public static func resolvedInboundTimestamp(
        sentAt: UInt64,
        receivedAtMs: UInt64
    ) -> UInt64 {
        sentAt >= minimumInboundTimestampMs ? sentAt : max(receivedAtMs, 1)
    }

    public static func isHardwareName(_ name: String?) -> Bool {
        guard let trimmed = name?.trimmingCharacters(in: .whitespacesAndNewlines),
              !trimmed.isEmpty
        else { return false }
        return trimmed.caseInsensitiveCompare(peripheralName) == .orderedSame
            || trimmed.caseInsensitiveCompare(advertisedName) == .orderedSame
    }
}

// MARK: - Packet composition

public enum PopopxHardwarePacketComposer {
    public static let nodeSenderID = PopopxHardwareNodeProtocol.nodeSenderID

    public static func senderID(for identity: PopopxHardwarePairIdentity) -> Data {
        PopopxMeshPeerID(publicKey: identity.x25519Public).bytes
    }

    public static func peerID(forX25519PublicKey publicKey: Data) throws -> Data {
        guard publicKey.count == 32, !PopopxHardwareCodec.isZero(publicKey) else {
            throw PopopxHardwareError.argument
        }
        return PopopxMeshPeerID(publicKey: publicKey).bytes
    }

    public static func pairingRequestPacket(
        payload: Data,
        phone: PopopxHardwarePairIdentity,
        nodeX25519PublicKey: Data,
        timestampMs: UInt64 = PopopxMeshPacket.nowMillis,
        ttl: UInt8 = PopopxHardwareNodeProtocol.directTTL
    ) throws -> PopopxMeshPacket {
        guard !payload.isEmpty, payload.count <= 4158 else {
            throw PopopxHardwareError.format
        }
        let recipient = try peerID(forX25519PublicKey: nodeX25519PublicKey)
        return PopopxMeshPacket(
            type: PopopxMeshMessageType.pairingRequest.rawValue,
            ttl: ttl,
            timestamp: timestampMs,
            senderID: senderID(for: phone),
            recipientID: recipient,
            payload: payload
        )
    }

    public static func nativeBridgePacket(
        request: PopopxHardwareMeshBridgeRequest,
        phone: PopopxHardwarePairIdentity,
        friend: PopopxHardwareFriend,
        timestampMs: UInt64 = PopopxMeshPacket.nowMillis,
        ttl: UInt8 = PopopxHardwareNodeProtocol.defaultTTL
    ) throws -> PopopxMeshPacket {
        guard friend.isValid else { throw PopopxHardwareError.format }
        let recipient = try peerID(forX25519PublicKey: friend.x25519PublicKey)
        return PopopxMeshPacket(
            type: PopopxMeshMessageType.meshBridge.rawValue,
            ttl: ttl,
            timestamp: timestampMs,
            senderID: senderID(for: phone),
            recipientID: recipient,
            payload: try request.encodedJSON()
        )
    }

    /// Produces raw BLE frames. Frames that exceed `maxFrameBytes` are split into
    /// `.fragment` packets whose encoded size stays within `maxFrameBytes`.
    public static func frames(
        for packet: PopopxMeshPacket,
        maxFrameBytes: Int = PopopxHardwareNodeProtocol.firmwareMTU
    ) throws -> [Data] {
        guard maxFrameBytes >= PopopxHardwarePacketComposer.minimumFrameBytes else {
            throw PopopxHardwareError.buffer
        }
        guard let raw = packet.encoded(padded: false) else {
            throw PopopxHardwareError.format
        }
        if raw.count <= maxFrameBytes {
            return [raw]
        }
        let baseOverhead = PopopxMeshPacket.headerSize
            + packet.senderID.count
            + (packet.recipientID?.count ?? 0)
            + (packet.signature?.count ?? 0)
        let maxPayloadBytes = maxFrameBytes - baseOverhead
        guard maxPayloadBytes > PopopxMeshFragmentHeader.byteCount,
              let fragments = PopopxMeshFragmenter.fragment(
                  packet,
                  maxPayloadBytes: maxPayloadBytes
              )
        else {
            throw PopopxHardwareError.buffer
        }
        var frames: [Data] = []
        frames.reserveCapacity(fragments.count)
        for fragment in fragments {
            guard let data = fragment.encoded(padded: false),
                  data.count <= maxFrameBytes
            else {
                throw PopopxHardwareError.buffer
            }
            frames.append(data)
        }
        return frames
    }

    public static let minimumFrameBytes = PopopxMeshPacket.headerSize
        + PopopxMeshPeerID.byteCount
        + PopopxMeshPeerID.byteCount
        + PopopxMeshFragmentHeader.byteCount
        + 1
}

public enum PopopxHardwarePairPayload {
    public static let maxRequestPayloadBytes = 1
        + PopopxHardwarePairChannel.overhead
        + PopopxHardwarePairChannel.maxPlaintextBytes

    public static func channelRequest(
        kind: PopopxHardwarePairChannelKind,
        sealedBlob: Data
    ) throws -> Data {
        guard sealedBlob.count >= PopopxHardwarePairChannel.overhead,
              sealedBlob.count <= PopopxHardwarePairChannel.overhead
                  + PopopxHardwarePairChannel.maxPlaintextBytes
        else {
            throw PopopxHardwareError.format
        }
        guard 1 + sealedBlob.count <= maxRequestPayloadBytes else {
            throw PopopxHardwareError.buffer
        }
        var payload = Data([kind.rawValue])
        payload.append(sealedBlob)
        return payload
    }

    public static func channelReply(
        from payload: Data
    ) throws -> (kind: PopopxHardwarePairChannelKind, sealedBlob: Data) {
        guard let first = payload.first,
              let kind = PopopxHardwarePairChannelKind(rawValue: first)
        else {
            throw PopopxHardwareError.format
        }
        let blob = Data(payload.dropFirst())
        guard blob.count >= PopopxHardwarePairChannel.overhead,
              blob.count <= PopopxHardwarePairChannel.overhead
                  + PopopxHardwarePairChannel.maxPlaintextBytes
        else {
            throw PopopxHardwareError.format
        }
        return (kind, blob)
    }
}

// MARK: - Strict 0x42 bridge request JSON

public struct PopopxHardwareMeshBridgeRequest: Equatable, Sendable {
    public static let maxMessageIDBytes = 256
    public static let maxCiphertextBytes = 2048
    public static let maxJSONBytes = PopopxHardwareNodeProtocol.maxJSONBytes

    public let messageID: String
    public let ciphertext: Data

    public init(messageID: String, ciphertext: Data) throws {
        self.messageID = try PopopxHardwareNativeBridge.normalizeMessageID(messageID)
        guard ciphertext.count <= Self.maxCiphertextBytes else {
            throw PopopxHardwareError.buffer
        }
        self.ciphertext = ciphertext
    }

    public func encodedJSON() throws -> Data {
        guard !ciphertext.isEmpty else {
            // Empty ciphertext is syntactically accepted by the firmware parser, but a
            // caller building a request should never get here with an unsealed payload.
            throw PopopxHardwareError.format
        }
        guard Data(messageID.utf8).count <= Self.maxMessageIDBytes else {
            throw PopopxHardwareError.argument
        }
        var json = Data("{\"message_id\":".utf8)
        json.append(contentsOf: PopopxHardwareJSON.encodedString(messageID))
        json.append(contentsOf: Array(",\"ciphertext\":".utf8))
        json.append(
            contentsOf: PopopxHardwareJSON.encodedString(
                PopopxHardwareCodec.standardBase64Encode(ciphertext)
            )
        )
        json.append(UInt8(ascii: "}"))
        guard json.count <= Self.maxJSONBytes else {
            throw PopopxHardwareError.buffer
        }
        return json
    }

    public static func decode(_ data: Data) throws -> PopopxHardwareMeshBridgeRequest {
        guard data.count <= maxJSONBytes else {
            throw PopopxHardwareError.format
        }
        let fields: [String: [UInt8]]
        do {
            fields = try PopopxHardwareJSON.parseTopLevelStrings(
                [UInt8](data),
                limits: [
                    "message_id": maxMessageIDBytes,
                    "ciphertext": maxJSONBytes - 1
                ]
            )
        } catch {
            throw PopopxHardwareError.format
        }
        guard let rawIDBytes = fields["message_id"],
              !rawIDBytes.isEmpty,
              rawIDBytes.count <= maxMessageIDBytes,
              let rawID = String(bytes: rawIDBytes, encoding: .utf8),
              let rawCiphertextBytes = fields["ciphertext"],
              let rawCiphertext = String(bytes: rawCiphertextBytes, encoding: .utf8)
        else {
            throw PopopxHardwareError.format
        }
        let normalizedID: String
        do {
            normalizedID = try PopopxHardwareNativeBridge.normalizeMessageID(rawID)
        } catch {
            throw PopopxHardwareError.format
        }
        let ciphertext: Data
        do {
            ciphertext = try PopopxHardwareCodec.standardBase64Decode(rawCiphertext)
        } catch {
            throw PopopxHardwareError.format
        }
        guard ciphertext.count <= maxCiphertextBytes else {
            throw PopopxHardwareError.format
        }
        do {
            return try PopopxHardwareMeshBridgeRequest(
                messageID: normalizedID,
                ciphertext: ciphertext
            )
        } catch {
            throw PopopxHardwareError.format
        }
    }
}

enum PopopxHardwareJSON {
    private static let hexDigits: [UInt8] = Array("0123456789abcdef".utf8)

    static func encodedString(_ string: String) -> [UInt8] {
        var output: [UInt8] = [0x22]
        for byte in string.utf8 {
            switch byte {
            case 0x22:
                output.append(0x5C)
                output.append(0x22)
            case 0x5C:
                output.append(0x5C)
                output.append(0x5C)
            case 0x08:
                output.append(0x5C)
                output.append(0x62)
            case 0x0C:
                output.append(0x5C)
                output.append(0x66)
            case 0x0A:
                output.append(0x5C)
                output.append(0x6E)
            case 0x0D:
                output.append(0x5C)
                output.append(0x72)
            case 0x09:
                output.append(0x5C)
                output.append(0x74)
            case 0..<0x20:
                output.append(0x5C)
                output.append(0x75)
                output.append(0x30)
                output.append(0x30)
                output.append(hexDigits[Int(byte >> 4)])
                output.append(hexDigits[Int(byte & 0x0F)])
            default:
                output.append(byte)
            }
        }
        output.append(0x22)
        return output
    }

    static func parseTopLevelStrings(
        _ bytes: [UInt8],
        limits: [String: Int]
    ) throws -> [String: [UInt8]] {
        var position = 0
        skipWhitespace(bytes, &position)
        guard position < bytes.count, bytes[position] == 0x7B else {
            throw PopopxHardwareError.format
        }
        position += 1
        skipWhitespace(bytes, &position)
        var result: [String: [UInt8]] = [:]
        if position < bytes.count, bytes[position] == 0x7D {
            position += 1
            skipWhitespace(bytes, &position)
            guard position == bytes.count else {
                throw PopopxHardwareError.format
            }
            return result
        }
        while true {
            skipWhitespace(bytes, &position)
            let keyBytes = try parseString(bytes, &position, maxBytes: 47)
            let key = String(bytes: keyBytes, encoding: .utf8)
            skipWhitespace(bytes, &position)
            guard position < bytes.count, bytes[position] == 0x3A else {
                throw PopopxHardwareError.format
            }
            position += 1
            skipWhitespace(bytes, &position)
            if let key,
               result[key] == nil,
               let limit = limits[key]
            {
                result[key] = try parseString(bytes, &position, maxBytes: limit)
            } else {
                try skipValue(bytes, &position, depth: 1)
            }
            skipWhitespace(bytes, &position)
            guard position < bytes.count else {
                throw PopopxHardwareError.format
            }
            if bytes[position] == 0x2C {
                position += 1
                continue
            }
            if bytes[position] == 0x7D {
                position += 1
                break
            }
            throw PopopxHardwareError.format
        }
        skipWhitespace(bytes, &position)
        guard position == bytes.count else {
            throw PopopxHardwareError.format
        }
        return result
    }

    private static func parseString(
        _ bytes: [UInt8],
        _ position: inout Int,
        maxBytes: Int
    ) throws -> [UInt8] {
        guard position < bytes.count, bytes[position] == 0x22 else {
            throw PopopxHardwareError.format
        }
        position += 1
        var output: [UInt8] = []
        while position < bytes.count {
            let byte = bytes[position]
            position += 1
            if byte == 0x22 {
                return output
            }
            if byte < 0x20 {
                throw PopopxHardwareError.format
            }
            if byte == 0x5C {
                guard position < bytes.count else {
                    throw PopopxHardwareError.format
                }
                let escape = bytes[position]
                position += 1
                switch escape {
                case 0x22, 0x5C, 0x2F:
                    output.append(escape)
                case 0x62:
                    output.append(0x08)
                case 0x66:
                    output.append(0x0C)
                case 0x6E:
                    output.append(0x0A)
                case 0x72:
                    output.append(0x0D)
                case 0x74:
                    output.append(0x09)
                case 0x75:
                    guard position + 4 <= bytes.count else {
                        throw PopopxHardwareError.format
                    }
                    var value = 0
                    for offset in 0..<4 {
                        guard let digit = hexValue(bytes[position + offset]) else {
                            throw PopopxHardwareError.format
                        }
                        value = (value << 4) | digit
                    }
                    position += 4
                    guard value > 0, value <= 0x7F else {
                        throw PopopxHardwareError.format
                    }
                    output.append(UInt8(value))
                default:
                    throw PopopxHardwareError.format
                }
            } else {
                output.append(byte)
            }
            guard output.count <= maxBytes else {
                throw PopopxHardwareError.format
            }
        }
        throw PopopxHardwareError.format
    }

    private static func skipValue(
        _ bytes: [UInt8],
        _ position: inout Int,
        depth: Int
    ) throws {
        guard depth <= 16 else { throw PopopxHardwareError.format }
        skipWhitespace(bytes, &position)
        guard position < bytes.count else { throw PopopxHardwareError.format }
        let first = bytes[position]
        if first == 0x22 {
            _ = try parseString(bytes, &position, maxBytes: Int.max)
            return
        }
        if first == 0x7B || first == 0x5B {
            let closing: UInt8 = first == 0x7B ? 0x7D : 0x5D
            position += 1
            skipWhitespace(bytes, &position)
            if position < bytes.count, bytes[position] == closing {
                position += 1
                return
            }
            while true {
                if first == 0x7B {
                    skipWhitespace(bytes, &position)
                    _ = try parseString(bytes, &position, maxBytes: 47)
                    skipWhitespace(bytes, &position)
                    guard position < bytes.count, bytes[position] == 0x3A else {
                        throw PopopxHardwareError.format
                    }
                    position += 1
                }
                try skipValue(bytes, &position, depth: depth + 1)
                skipWhitespace(bytes, &position)
                guard position < bytes.count else {
                    throw PopopxHardwareError.format
                }
                if bytes[position] == 0x2C {
                    position += 1
                    continue
                }
                if bytes[position] == closing {
                    position += 1
                    return
                }
                throw PopopxHardwareError.format
            }
        }
        let start = position
        while position < bytes.count, !isDelimiter(bytes[position]) {
            position += 1
        }
        guard position > start else {
            throw PopopxHardwareError.format
        }
    }

    private static func skipWhitespace(_ bytes: [UInt8], _ position: inout Int) {
        while position < bytes.count, isWhitespace(bytes[position]) {
            position += 1
        }
    }

    private static func isWhitespace(_ byte: UInt8) -> Bool {
        byte == 0x20 || byte == 0x09 || byte == 0x0A || byte == 0x0D
    }

    private static func isDelimiter(_ byte: UInt8) -> Bool {
        isWhitespace(byte) || byte == 0x2C || byte == 0x7D || byte == 0x5D
    }

    private static func hexValue(_ byte: UInt8) -> Int? {
        switch byte {
        case 48...57: return Int(byte - 48)
        case 65...70: return Int(byte - 65 + 10)
        case 97...102: return Int(byte - 97 + 10)
        default: return nil
        }
    }
}

// MARK: - Legacy 0x02 envelope JSON

public enum PopopxHardwareEnvelopeCodec {
    public static let maxBodyBytes = 2048
    public static let maxIdentifierBytes = 256
    public static let maxJSONBytes = 8192

    public static func decode(_ data: Data) throws -> PopopxMeshEnvelope {
        guard !data.isEmpty, data.count <= maxJSONBytes else {
            throw PopopxHardwareError.format
        }
        let bytes = [UInt8](data)
        var position = 0
        while position < bytes.count, isWhitespace(bytes[position]) {
            position += 1
        }
        if position + 3 <= bytes.count,
           bytes[position] == 0xEF,
           bytes[position + 1] == 0xBB,
           bytes[position + 2] == 0xBF
        {
            position += 3
            while position < bytes.count, isWhitespace(bytes[position]) {
                position += 1
            }
        }
        let sliced = Data(bytes[position...])
        let wire: EnvelopeWire
        do {
            wire = try JSONDecoder().decode(EnvelopeWire.self, from: sliced)
        } catch {
            throw PopopxHardwareError.format
        }
        guard Data(wire.body.utf8).count <= maxBodyBytes,
              !wire.id.isEmpty,
              Data(wire.id.utf8).count <= maxIdentifierBytes,
              let kind = PopopxMeshEnvelope.Kind(rawValue: wire.kind)
        else {
            throw PopopxHardwareError.format
        }
        let packetID = wire.packet_id ?? wire.id
        guard Data(packetID.utf8).count <= maxIdentifierBytes else {
            throw PopopxHardwareError.format
        }
        return PopopxMeshEnvelope(
            id: wire.id,
            sentAt: wire.sentAt,
            kind: kind,
            body: wire.body,
            hopTTL: wire.hop_ttl ?? PopopxMeshHopPolicy.defaultHopTTL,
            packetID: packetID,
            localMeshOnly: wire.local_mesh_only ?? false,
            smpBridge: wire.smp_bridge
        )
    }

    public static func encode(_ envelope: PopopxMeshEnvelope) throws -> Data {
        let idBytes = Data(envelope.id.utf8)
        guard !idBytes.isEmpty, idBytes.count <= maxIdentifierBytes,
              Data(envelope.body.utf8).count <= maxBodyBytes,
              Data(envelope.packetID.utf8).count <= maxIdentifierBytes
        else {
            throw PopopxHardwareError.format
        }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let data: Data
        do {
            data = try encoder.encode(envelope)
        } catch {
            throw PopopxHardwareError.format
        }
        guard data.count <= maxJSONBytes else {
            throw PopopxHardwareError.buffer
        }
        return data
    }

    private static func isWhitespace(_ byte: UInt8) -> Bool {
        byte == 0x20 || byte == 0x09 || byte == 0x0A || byte == 0x0D
    }

    private struct EnvelopeWire: Decodable {
        let id: String
        let sentAt: UInt64
        let kind: String
        let body: String
        let hop_ttl: Int?
        let packet_id: String?
        let local_mesh_only: Bool?
        let smp_bridge: PopopxMeshSMPBridgeAttachment?

        enum CodingKeys: String, CodingKey {
            case id
            case sentAt
            case kind
            case body
            case hop_ttl
            case packet_id
            case local_mesh_only
            case smp_bridge
        }
    }
}

// MARK: - Inbound reassembly and classification

public enum PopopxHardwareInboundFrame: Equatable, Sendable {
    case packet(PopopxMeshPacket)
    case reassembled(type: UInt8, senderID: Data, payload: Data)
    case stored
    case dropped
}

public enum PopopxHardwareInboundMessage: Equatable, Sendable {
    case pairingAck(PopopxHardwarePairAck)
    case pairingChannelReply(kind: PopopxHardwarePairChannelKind, sealedBlob: Data)
    case bridgedAck(messageID: String)
    case envelope(PopopxMeshEnvelope)
    case nativeBridgeRequest(PopopxHardwareMeshBridgeRequest)
}

public enum PopopxHardwareInboundParser {
    public static func classify(packet: PopopxMeshPacket) -> PopopxHardwareInboundMessage? {
        classify(
            type: packet.type,
            payload: packet.payload,
            senderID: packet.senderID
        )
    }

    public static func classify(
        type: UInt8,
        payload: Data,
        senderID: Data
    ) -> PopopxHardwareInboundMessage? {
        guard senderID == PopopxHardwareNodeProtocol.nodeSenderID else {
            return nil
        }
        switch PopopxMeshMessageType(rawValue: type) {
        case .pairingAck:
            if payload.starts(with: Data("PXA1".utf8)) {
                guard let ack = try? PopopxHardwarePairAck.parse(packet: payload) else {
                    return nil
                }
                return .pairingAck(ack)
            }
            guard let reply = try? PopopxHardwarePairPayload.channelReply(from: payload) else {
                return nil
            }
            return .pairingChannelReply(
                kind: reply.kind,
                sealedBlob: reply.sealedBlob
            )
        case .bridgedAck:
            guard let text = String(data: payload, encoding: .utf8),
                  case let .bridgedAck(messageID) = PopopxMeshControlFrame(text),
                  let normalized = try? PopopxHardwareNativeBridge.normalizeMessageID(messageID)
            else {
                return nil
            }
            return .bridgedAck(messageID: normalized)
        case .message:
            guard let envelope = try? PopopxHardwareEnvelopeCodec.decode(payload) else {
                return nil
            }
            return .envelope(envelope)
        case .meshBridge:
            guard let request = try? PopopxHardwareMeshBridgeRequest.decode(payload) else {
                return nil
            }
            return .nativeBridgeRequest(request)
        default:
            return nil
        }
    }
}

public actor PopopxHardwareInboundAssembler {
    private let pairingAssembler = PopopxMeshFragmentAssembler(
        lifetime: 60,
        maxInFlight: 16,
        maxReassembledBytes: 5120
    )
    private let normalAssembler = PopopxMeshFragmentAssembler(
        lifetime: 30,
        maxInFlight: 128,
        maxReassembledBytes: 2048
    )

    public init() {}

    public func accept(
        frame: Data,
        now: Date = Date()
    ) async -> PopopxHardwareInboundFrame {
        guard let packet = PopopxMeshPacket.decode(frame) else {
            return .dropped
        }
        return await accept(packet: packet, now: now)
    }

    public func accept(
        packet: PopopxMeshPacket,
        now: Date = Date()
    ) async -> PopopxHardwareInboundFrame {
        guard packet.type == PopopxMeshMessageType.fragment.rawValue else {
            return .packet(packet)
        }
        guard let header = PopopxMeshFragmentHeader(packet: packet) else {
            return .dropped
        }
        let syntheticallyPairing = header.originalType == PopopxMeshMessageType.pairingRequest.rawValue
            || header.originalType == PopopxMeshMessageType.pairingAck.rawValue
        let assembler = syntheticallyPairing ? pairingAssembler : normalAssembler
        guard let outcome = await assembler.append(packet, now: now) else {
            return .dropped
        }
        switch outcome {
        case .stored:
            return .stored
        case let .complete(key, originalType, data):
            return .reassembled(
                type: originalType,
                senderID: Self.bigEndianBytes(key.sender),
                payload: data
            )
        case .rejected:
            return .dropped
        }
    }

    private static func bigEndianBytes(_ value: UInt64) -> Data {
        var big = value.bigEndian
        return withUnsafeBytes(of: &big) { Data($0) }
    }
}
