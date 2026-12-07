//
//  PopopxPECSBLEFraming.swift
//  POPOPX (iOS)
//
//  PECS v1.2.1 phone-side BLE codec. The embedded Mobile Profile fixes one
//  vendor service with an RX (write) and a TX (notify) characteristic; v1.2.1
//  adds the read-only Offer characteristic this phone reads after connecting.
//  Every unit that crosses either characteristic is:
//
//      u16 LE payload length | payload | u32 LE CRC-32/IEEE(payload)
//
//  A unit larger than one ATT payload is sliced across consecutive writes or
//  notifications with no per-chunk header: the receiver concatenates chunks
//  until the length prefix is satisfied (the profile's own reassembly rule),
//  then verifies the checksum before accepting the payload. The chunk size
//  adapts to the negotiated MTU (20...512 bytes here), so the same codec
//  works on a 23-byte default connection and on a 517-byte extended one.
//

import CoreBluetooth
import Foundation

// MARK: - Service contract

/// The Mobile Profile v0.1 GATT allocation plus the v1.2.1 Offer
/// characteristic. UUIDs are part of the profile and must match the device
/// adapter verbatim.
enum PopopxPECSBluetooth {
    static let serviceUUIDString = "5ec50001-706f-4f70-8a2b-706f706f7821"
    static let rxUUIDString = "5ec50002-706f-4f70-8a2b-706f706f7821"
    static let txUUIDString = "5ec50003-706f-4f70-8a2b-706f706f7821"
    static let offerUUIDString = "5ec50004-706f-4f70-8a2b-706f706f7821"

    static let serviceUUID = CBUUID(string: serviceUUIDString)
    static let rxUUID = CBUUID(string: rxUUIDString)
    static let txUUID = CBUUID(string: txUUIDString)
    static let offerUUID = CBUUID(string: offerUUIDString)

    /// The MTU window the framing adapts to; outside it the value is clamped.
    static let minMTU = 20
    static let maxMTU = 512
    /// ATT default before an exchange: a 23-byte MTU leaves 20 payload bytes.
    static let defaultMTU = 23
    /// ATT header overhead subtracted from the MTU to get one chunk.
    static let attOverhead = 3
}

// MARK: - Framing

enum PopopxPECSBLEFraming {
    static let headerLength = 2
    static let crcLength = 4
    /// Bounds reassembly against a hostile peer: a declared length past this
    /// is refused before a single byte is buffered beyond the prefix.
    static let maxPayloadBytes = 8192

    enum FramingError: LocalizedError, Equatable {
        case payloadTooLarge(Int)
        case invalidUnitLength(Int)
        case unitOverrun
        case checksumMismatch(expected: UInt32, actual: UInt32)

        var errorDescription: String? {
            switch self {
            case .payloadTooLarge(let size):
                return NSLocalizedString("The payload is too large for the Bluetooth channel.", comment: "PECS BLE framing: payload too large")
                    + " (\(size))"
            case .invalidUnitLength(let length):
                return NSLocalizedString("The Bluetooth frame declares an invalid length.", comment: "PECS BLE framing: invalid length")
                    + " (\(length))"
            case .unitOverrun:
                return NSLocalizedString("The Bluetooth frame stream lost alignment.", comment: "PECS BLE framing: overrun")
            case .checksumMismatch:
                return NSLocalizedString("The Bluetooth frame failed its checksum.", comment: "PECS BLE framing: checksum")
            }
        }
    }

    /// One chunk never exceeds ATT MTU − 3; the MTU is clamped to the window
    /// the profile promises (20...512).
    static func chunkSize(mtu: Int) -> Int {
        max(1, min(max(mtu, PopopxPECSBluetooth.minMTU), PopopxPECSBluetooth.maxMTU) - PopopxPECSBluetooth.attOverhead)
    }

    /// Reflected CRC-32/IEEE (poly 0xEDB88320), the same check the v1.2.1
    /// SDK uses for its persisted records.
    static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data {
            crc ^= UInt32(byte)
            for _ in 0..<8 {
                crc = (crc >> 1) ^ (0xEDB8_8320 & (0 &- (crc & 1)))
            }
        }
        return crc ^ 0xFFFF_FFFF
    }

    /// Prefix | payload | little-endian CRC over the payload.
    static func unit(payload: Data) throws -> Data {
        guard !payload.isEmpty else { throw FramingError.invalidUnitLength(0) }
        guard payload.count <= maxPayloadBytes else { throw FramingError.payloadTooLarge(payload.count) }
        var out = Data(capacity: headerLength + payload.count + crcLength)
        let length = UInt16(payload.count)
        out.append(UInt8(length & 0xFF))
        out.append(UInt8(length >> 8))
        out.append(payload)
        let crc = crc32(payload)
        out.append(UInt8(crc & 0xFF))
        out.append(UInt8((crc >> 8) & 0xFF))
        out.append(UInt8((crc >> 16) & 0xFF))
        out.append(UInt8((crc >> 24) & 0xFF))
        return out
    }

    static func fragments(payload: Data, mtu: Int) throws -> [Data] {
        let unit = try unit(payload: payload)
        let chunk = chunkSize(mtu: mtu)
        var result: [Data] = []
        var offset = 0
        while offset < unit.count {
            let end = min(offset + chunk, unit.count)
            result.append(unit.subdata(in: offset..<end))
            offset = end
        }
        return result
    }

    /// Concatenates chunks until the length prefix is satisfied, then checks
    /// the CRC. `feed` returns the completed payload exactly once; a stream
    /// that overruns its own declared length (a new unit starting before the
    /// previous one finished) is a protocol error and resets the receiver.
    struct Reassembler {
        private var buffer: [UInt8] = []
        private var expectedTotal: Int?

        private var expectedPayload: Int? {
            guard let expectedTotal else { return nil }
            return expectedTotal - PopopxPECSBLEFraming.headerLength - PopopxPECSBLEFraming.crcLength
        }

        var bufferedBytes: Int { buffer.count }
        var expectsMore: Bool { !buffer.isEmpty || expectedTotal != nil }

        mutating func feed(_ chunk: Data) throws -> Data? {
            guard !chunk.isEmpty else { return nil }
            buffer.append(contentsOf: chunk)

            if expectedTotal == nil {
                guard buffer.count >= PopopxPECSBLEFraming.headerLength else { return nil }
                let length = Int(buffer[0]) | (Int(buffer[1]) << 8)
                guard length >= 1, length <= PopopxPECSBLEFraming.maxPayloadBytes else {
                    reset()
                    throw PopopxPECSBLEFraming.FramingError.invalidUnitLength(length)
                }
                expectedTotal = PopopxPECSBLEFraming.headerLength + length + PopopxPECSBLEFraming.crcLength
            }

            let total = expectedTotal!
            guard buffer.count <= total else {
                reset()
                throw PopopxPECSBLEFraming.FramingError.unitOverrun
            }
            guard buffer.count == total, let payloadLength = expectedPayload else { return nil }

            let payload = Data(buffer[PopopxPECSBLEFraming.headerLength..<(PopopxPECSBLEFraming.headerLength + payloadLength)])
            let crcOffset = PopopxPECSBLEFraming.headerLength + payloadLength
            let declared = UInt32(buffer[crcOffset])
                | (UInt32(buffer[crcOffset + 1]) << 8)
                | (UInt32(buffer[crcOffset + 2]) << 16)
                | (UInt32(buffer[crcOffset + 3]) << 24)
            reset()
            let actual = PopopxPECSBLEFraming.crc32(payload)
            guard declared == actual else {
                throw PopopxPECSBLEFraming.FramingError.checksumMismatch(expected: declared, actual: actual)
            }
            return payload
        }

        mutating func reset() {
            buffer.removeAll(keepingCapacity: true)
            expectedTotal = nil
        }
    }
}

// MARK: - Device messages

/// One live sensor value from a `POPOPX_TELEMETRY` notification.
struct PopopxPECSTelemetryReading: Identifiable, Equatable {
    let key: String
    let value: String
    let unit: String?

    var id: String { key }
}

/// The device's answer to a write: grants, CRLs and control commands each
/// get their own ack type so a late answer to a different exchange can never
/// satisfy the current one.
struct PopopxPECSBLEReceipt: Equatable {
    enum Kind: String, CaseIterable {
        case grant
        case crl
        case control

        var ackType: String {
            switch self {
            case .grant: return "POPOPX_GRANT_ACK"
            case .crl: return "POPOPX_CRL_ACK"
            case .control: return "POPOPX_CONTROL_ACK"
            }
        }
    }

    let kind: Kind
    let status: String
    let pairingIDHex: String?
    let requestID: String?
    let detail: String?

    var isAccepted: Bool { status.lowercased() == "accepted" || status.lowercased() == "ok" }
}

/// A decoded TX unit. Unknown types are surfaced rather than dropped so the
/// caller can log or ignore them deliberately.
enum PopopxPECSBLEDeviceMessage: Equatable {
    case receipt(PopopxPECSBLEReceipt)
    case telemetry([PopopxPECSTelemetryReading])
    case unknown(String)

    static func decode(_ payload: Data) -> PopopxPECSBLEDeviceMessage? {
        guard let object = try? JSONSerialization.jsonObject(with: payload),
              let json = object as? [String: Any],
              let type = json["type"] as? String
        else { return nil }

        if let kind = PopopxPECSBLEReceipt.Kind.allCases.first(where: { $0.ackType == type }) {
            return .receipt(PopopxPECSBLEReceipt(
                kind: kind,
                status: json["status"] as? String ?? "ok",
                pairingIDHex: json["pairing_id"] as? String,
                requestID: json["request_id"] as? String,
                detail: json["detail"] as? String
            ))
        }
        if type == "POPOPX_TELEMETRY" {
            return .telemetry(readings(from: json["readings"]))
        }
        return .unknown(type)
    }

    /// Accepts both documented shapes: a map of key → value, and an array of
    /// `{key, value, unit}` objects.
    private static func readings(from value: Any?) -> [PopopxPECSTelemetryReading] {
        if let array = value as? [[String: Any]] {
            return array.compactMap { entry in
                guard let key = entry["key"] as? String else { return nil }
                return PopopxPECSTelemetryReading(
                    key: key,
                    value: stringValue(entry["value"]) ?? "",
                    unit: entry["unit"] as? String
                )
            }
        }
        if let map = value as? [String: Any] {
            return map.keys.sorted().compactMap { key in
                guard let rendered = stringValue(map[key]) else { return nil }
                return PopopxPECSTelemetryReading(key: key, value: rendered, unit: nil)
            }
        }
        return []
    }

    private static func stringValue(_ value: Any?) -> String? {
        switch value {
        case let string as String: return string
        case let number as NSNumber: return number.stringValue
        case let bool as Bool: return bool ? "true" : "false"
        default: return nil
        }
    }
}

// MARK: - Control commands

/// The phone → device control vocabulary. `query` asks for a telemetry
/// snapshot; `toggle` flips the actuator the device exposes (guarded by the
/// `gpio.control` scope in the UI).
enum PopopxPECSControlCommand: String, CaseIterable {
    case query
    case toggle

    func payload(requestID: String) -> Data {
        let json: [String: String] = [
            "type": "POPOPX_CONTROL",
            "command": rawValue,
            "request_id": requestID
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: json, options: [.sortedKeys]) else {
            return Data()
        }
        return data
    }
}
