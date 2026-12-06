//
//  PacketRows.swift
//  MeshVec
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  packet, packetBad, decode, pad.
//
//  The packet cases are the mint's inputs (they were never rows themselves); every recorded byte,
//  id, flag and parser verdict is derived by the library. The decode counterexamples mutate the
//  `packet.unsigned.unpadded` row itself, the way the freeze was probed.
//

import Foundation
@testable import PopopxMeshKit

enum PacketRows {
    static let senderID = Data([0x01, 0x23, 0x45, 0x67, 0x89, 0xAB, 0xCD, 0xEF])
    static let recipientID = Data([0xFE, 0xDC, 0xBA, 0x98, 0x76, 0x54, 0x32, 0x10])
    static let broadcastID = Data(repeating: 0xFF, count: 8)
    static let fixedTimestamp: UInt64 = 1_795_614_944_000
    static let smallPayload = Data("popopx mesh payload".utf8)
    static let announcePayload = Data("{\"nickname\":\"ada\",\"pubkey\":\"".utf8)

    static func make(
        type: UInt8,
        ttl: UInt8,
        recipient: Data?,
        payload: Data,
        sender: Data = senderID,
        timestamp: UInt64 = fixedTimestamp,
        signature: Data? = nil,
        version: UInt8 = 1
    ) -> PopopxMeshPacket {
        PopopxMeshPacket(
            type: type,
            ttl: ttl,
            timestamp: timestamp,
            senderID: sender,
            recipientID: recipient,
            payload: payload,
            signature: signature,
            version: version
        )
    }

    static func cases() -> [(name: String, packet: PopopxMeshPacket)] {
        [
            ("unsigned", make(type: PopopxMeshMessageType.message.rawValue, ttl: 7, recipient: nil, payload: smallPayload)),
            ("directed", make(type: PopopxMeshMessageType.message.rawValue, ttl: 5, recipient: recipientID, payload: smallPayload)),
            ("broadcastOnes", make(type: PopopxMeshMessageType.message.rawValue, ttl: 5, recipient: broadcastID, payload: smallPayload)),
            ("signed", make(
                type: PopopxMeshMessageType.noiseEncrypted.rawValue,
                ttl: 7,
                recipient: recipientID,
                payload: smallPayload,
                signature: Data((0..<64).map { UInt8($0) })
            )),
            ("announce", make(type: PopopxMeshMessageType.announce.rawValue, ttl: 7, recipient: nil, payload: announcePayload)),
            ("emptyPayload", make(type: PopopxMeshMessageType.ping.rawValue, ttl: 1, recipient: nil, payload: Data(), timestamp: 0)),
            ("zeroTimestamp", make(
                type: PopopxMeshMessageType.pong.rawValue,
                ttl: 255,
                recipient: nil,
                payload: Data([0x00]),
                sender: Data(count: 8),
                timestamp: 0
            )),
            ("unknownType", make(type: 0x77, ttl: 3, recipient: nil, payload: smallPayload)),
        ]
    }

    static func unsignedPacket() -> PopopxMeshPacket {
        make(type: PopopxMeshMessageType.message.rawValue, ttl: 7, recipient: nil, payload: smallPayload)
    }

    static func packet() throws -> [(String, String)] {
        var rows: [(String, String)] = []
        for item in cases() {
            let packet = item.packet
            guard let raw = packet.encoded(padded: false) else {
                throw MeshVecFailure("\(item.name) refused to encode unpadded")
            }
            guard let padded = packet.encoded(padded: true) else {
                throw MeshVecFailure("\(item.name) refused to encode padded")
            }
            rows.append(("packet.\(item.name).packetID", hexString(packet.packetID)))
            rows.append(("packet.\(item.name).len", String(raw.count)))
            rows.append(("packet.\(item.name).unpadded", hexString(raw)))
            rows.append(("packet.\(item.name).padded", hexString(padded)))
            rows.append(("packet.\(item.name).isBroadcast", boolText(packet.isBroadcast)))
            rows.append(("packet.\(item.name).decodedType", String(describing: packet.decodedType)))
            rows.append(("packet.\(item.name).decodeUnpadded", boolText(PopopxMeshPacket.decode(raw) == packet)))
            rows.append(("packet.\(item.name).decodePadded", boolText(PopopxMeshPacket.decode(padded) == packet)))
            rows.append(("packet.\(item.name).packetIDLen", String(packet.packetID.count)))
        }
        return rows
    }

    static func packetBad() throws -> [(String, String)] {
        let refusals: [(String, PopopxMeshPacket)] = [
            ("packetBad.senderWidth", make(type: 2, ttl: 1, recipient: nil, payload: smallPayload, sender: Data(count: 7))),
            ("packetBad.version2", make(type: 2, ttl: 1, recipient: nil, payload: smallPayload, version: 2)),
            ("packetBad.recipientWidth", make(type: 2, ttl: 1, recipient: Data(count: 7), payload: smallPayload)),
            ("packetBad.signatureWidth", make(type: 2, ttl: 1, recipient: nil, payload: smallPayload, signature: Data(count: 63))),
            ("packetBad.oversized", make(type: 2, ttl: 1, recipient: nil, payload: Data(count: 65_536))),
        ]
        return refusals.map { name, packet in
            (name, packet.encoded(padded: false) == nil ? "nil" : "ENCODED (unexpected)")
        }
    }

    static func decode(all: [String: VectorSection]) throws -> [(String, String)] {
        guard let packetSection = all["packet"], packetSection.rows.count >= 3 else {
            throw MeshVecFailure("decode needs the packet section's unpadded row")
        }
        guard let base = dataFromHex(packetSection.rows[2].value) else {
            throw MeshVecFailure("packet.unsigned.unpadded is not hex")
        }
        var rows: [(String, String)] = []
        func nilFor(_ label: String, _ bytes: Data) {
            rows.append((label, PopopxMeshPacket.decode(bytes) == nil ? "nil" : "decoded (unexpected)"))
        }
        func mutated(_ data: Data, _ block: (inout Data) -> Void) -> Data {
            var copy = data
            block(&copy)
            return copy
        }

        nilFor("decode.wrongVersion", mutated(base) { $0[0] = 2 })
        nilFor("decode.shorterThan22", Data(base.prefix(21)))
        nilFor("decode.recipientFlagWithoutBytes", mutated(base) { $0[11] |= 0x01 })
        nilFor("decode.signatureFlagWithoutBytes", mutated(base) { $0[11] |= 0x02 })
        nilFor("decode.payloadOverrun", mutated(base) { $0[12] = 0xFF; $0[13] = 0xFF })

        var trailing = base
        trailing.append(contentsOf: [0xAA, 0xBB, 0xCC])
        rows.append(("decode.trailingBytesIgnored", boolText(PopopxMeshPacket.decode(trailing) == unsignedPacket())))
        rows.append(("decode.ttlZeroAccepted", boolText(PopopxMeshPacket.decode(mutated(base) { $0[2] = 0 })?.ttl == 0)))
        nilFor("decode.empty", Data())
        nilFor("decode.garbage", Data((0..<64).map { UInt8($0) }))
        rows.append(("decode.versionNotStored", boolText(PopopxMeshPacket.decode(base)?.version == 1)))
        return rows
    }

    static func pad() -> [(String, String)] {
        var rows: [(String, String)] = []
        for size in [255, 256, 257, 511, 512, 513, 768, 769, 1023, 1024, 2047, 2048, 2049] {
            let bucket = PopopxMeshPacket.optimalBlockSize(for: size)
            let padded = PopopxMeshPacket.pad(Data(count: size), toSize: bucket)
            let unpadded = PopopxMeshPacket.unpad(padded)
            rows.append(("pad.in", String(size)))
            rows.append(("pad.bucket", String(bucket)))
            rows.append(("pad.out", String(padded.count)))
            rows.append(("pad.tail", hexString(padded.suffix(6))))
            rows.append(("pad.unpadLength", String(unpadded.count)))
            rows.append(("pad.unpadStable", boolText(unpadded.count == size)))
        }
        let foreignInputs: [(label: String, hex: String)] = [
            ("unpad.empty", ""),
            ("unpad.lastByteZero", "4100"),
            ("unpad.claimLongerThanBuffer", "414205"),
            ("unpad.mixedTail", "417a7a02"),
            ("unpad.cleanTail", "410202"),
            ("unpad.singleByteTail", "01"),
        ]
        for item in foreignInputs {
            let input = dataFromHex(item.hex) ?? Data()
            rows.append((item.label, "\(item.hex) -> \(hexString(PopopxMeshPacket.unpad(input)))"))
        }
        return rows
    }
}
