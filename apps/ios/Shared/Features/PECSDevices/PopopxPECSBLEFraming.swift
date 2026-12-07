//
//  PopopxPECSBLEFraming.swift
//  POPOPX (iOS)
//
//  PECS v1.2.1 phone-side BLE codec. The embedded Mobile Profile fixes one
//  vendor service with an RX (write) and a TX (notify) characteristic, and
//  the v1.2.1 pairing flow adds three more: a read-only Offer, an
//  Authorization write and a CRL write. The characteristic boundary is:
//
//      RX 5ec50002 / TX 5ec50003   u16 LE length | frame   (D2D + control)
//      Offer 5ec50004              raw bytes               (121-byte 0xB8 offer)
//      Authorization 5ec50005      raw bytes               (long-write past one ATT payload)
//      CRL 5ec50006                raw bytes               (long-write past one ATT payload)
//
//  A framed unit larger than one ATT payload is sliced across consecutive
//  writes or notifications with no per-chunk header: the receiver
//  concatenates chunks until the length prefix is satisfied (the profile's
//  own reassembly rule). Raw writes slice the payload bytes verbatim at the
//  ATT window and rely on the same GATT write ordering. The chunk size
//  adapts to the negotiated MTU (20...512 bytes here), so the same codec
//  works on a 23-byte default connection and on a 517-byte extended one.
//

import CoreBluetooth
import Foundation

// MARK: - Service contract

/// The Mobile Profile v0.1 GATT allocation plus the v1.2.1 pairing
/// characteristics. UUIDs are part of the profile and must match the device
/// adapter (and the Android client) verbatim.
enum PopopxPECSBluetooth {
    static let serviceUUIDString = "5ec50001-706f-4f70-8a2b-706f706f7821"
    static let rxUUIDString = "5ec50002-706f-4f70-8a2b-706f706f7821"
    static let txUUIDString = "5ec50003-706f-4f70-8a2b-706f706f7821"
    static let offerUUIDString = "5ec50004-706f-4f70-8a2b-706f706f7821"
    static let authorizationUUIDString = "5ec50005-706f-4f70-8a2b-706f706f7821"
    static let crlUUIDString = "5ec50006-706f-4f70-8a2b-706f706f7821"

    static let serviceUUID = CBUUID(string: serviceUUIDString)
    static let rxUUID = CBUUID(string: rxUUIDString)
    static let txUUID = CBUUID(string: txUUIDString)
    static let offerUUID = CBUUID(string: offerUUIDString)
    static let authorizationUUID = CBUUID(string: authorizationUUIDString)
    static let crlUUID = CBUUID(string: crlUUIDString)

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
    /// Bounds reassembly against a hostile peer: a declared length past this
    /// is refused before a single byte is buffered beyond the prefix.
    static let maxPayloadBytes = 8192

    enum FramingError: LocalizedError, Equatable {
        case payloadTooLarge(Int)
        case invalidUnitLength(Int)
        case unitOverrun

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
            }
        }
    }

    /// One chunk never exceeds ATT MTU − 3; the MTU is clamped to the window
    /// the profile promises (20...512).
    static func chunkSize(mtu: Int) -> Int {
        max(1, min(max(mtu, PopopxPECSBluetooth.minMTU), PopopxPECSBluetooth.maxMTU) - PopopxPECSBluetooth.attOverhead)
    }

    /// Prefix | payload — the profile's `u16 LE length | frame` unit with no
    /// trailing checksum.
    static func unit(payload: Data) throws -> Data {
        guard !payload.isEmpty else { throw FramingError.invalidUnitLength(0) }
        guard payload.count <= maxPayloadBytes else { throw FramingError.payloadTooLarge(payload.count) }
        var out = Data(capacity: headerLength + payload.count)
        let length = UInt16(payload.count)
        out.append(UInt8(length & 0xFF))
        out.append(UInt8(length >> 8))
        out.append(payload)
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

    /// Raw slicing for the dedicated write characteristics (Authorization
    /// 5ec50005 and CRL 5ec50006): the payload bytes verbatim, split at the
    /// ATT payload window with no length prefix. Lengths past one write go
    /// out as consecutive `.withResponse` writes — the profile's long-write
    /// semantics for these artifacts.
    static func rawFragments(payload: Data, mtu: Int) throws -> [Data] {
        guard !payload.isEmpty else { throw FramingError.invalidUnitLength(0) }
        let chunk = chunkSize(mtu: mtu)
        var result: [Data] = []
        var offset = 0
        while offset < payload.count {
            let end = min(offset + chunk, payload.count)
            result.append(payload.subdata(in: offset..<end))
            offset = end
        }
        return result
    }

    /// Concatenates chunks until the length prefix is satisfied and hands the
    /// payload back. `feed` returns the completed payload exactly once; a
    /// stream that overruns its own declared length (a new unit starting
    /// before the previous one finished) is a protocol error and resets the
    /// receiver. The profile carries no trailer, so the completion check is
    /// the prefix alone.
    struct Reassembler {
        private var buffer: [UInt8] = []
        private var expectedTotal: Int?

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
                expectedTotal = PopopxPECSBLEFraming.headerLength + length
            }

            let total = expectedTotal!
            guard buffer.count <= total else {
                reset()
                throw PopopxPECSBLEFraming.FramingError.unitOverrun
            }
            guard buffer.count == total else { return nil }

            let payload = Data(buffer[PopopxPECSBLEFraming.headerLength..<total])
            reset()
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
