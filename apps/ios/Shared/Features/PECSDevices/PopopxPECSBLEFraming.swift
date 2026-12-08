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
//      Offer 5ec50004              raw bytes               (UTF-8 pair URI, ≤288 bytes, no terminator)
//      Authorization 5ec50005      raw bytes               (one binary 'PC' credential, single write)
//      CRL 5ec50006                raw bytes               (whole 'P' write or B/K/E fragments)
//
//  A framed unit larger than one ATT payload is sliced across consecutive
//  writes or notifications with no per-chunk header: the receiver
//  concatenates chunks until the length prefix is satisfied (the profile's
//  own reassembly rule). The provisioning characteristics do not slice that
//  way: 5ec50005 defines no fragmentation, so a credential larger than the
//  write window is refused, and 5ec50006 switches to the v0.3 B/K/E
//  fragment protocol above the window. The chunk size adapts to the
//  negotiated MTU (20...512 bytes here), so the same codec works on a
//  23-byte default connection and on a 517-byte extended one.
//

import CoreBluetooth
import CryptoKit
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
    /// One ATT attribute value is capped at 512 bytes even when the
    /// negotiated MTU would permit more (517 → 514 is clamped to 512).
    static let maxWriteValueBytes = 512
}

// MARK: - CRL fragment protocol (v0.3)

/// The CRL characteristic's two forms. A write whose first byte is the CRL
/// magic 'P' is one whole signed CRL — the legacy form, kept for payloads
/// that fit a single ATT write and for devices that predate v0.3. Anything
/// larger goes out as BEGIN → CHUNK → COMPLETE frames, each one physical
/// `.withResponse` write at offset 0 (the profile has no GATT long writes).
enum PopopxPECSBLECRLFragment {
    static let beginOpcode: UInt8 = 0x42   // 'B'
    static let chunkOpcode: UInt8 = 0x4B   // 'K'
    static let completeOpcode: UInt8 = 0x45 // 'E'
    static let beginHeaderLength = 3       // opcode | tx_id | part
    static let chunkHeaderLength = 6       // opcode | tx_id | seq u16 | offset u16
    static let completeLength = 2          // opcode | tx_id
    /// BEGIN logical payload: declared total u16 LE | epoch u32 LE | SHA-256
    /// of the whole CRL (32). Sliced by the write capacity into one to three
    /// ordered parts (17 / 17 / 4 at the default 20-byte write window).
    static let beginPayloadLength = 2 + 4 + 32
    /// `PECS_BLE_CRL_LEGACY_MIN` = 56-byte header + 64-byte signature.
    static let minPayloadBytes = 120
    /// `PECS_CRL_MAX_SIZE` = header + 16 entries + signature.
    static let maxPayloadBytes = 760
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
        case crlLengthOutOfRange(Int)
        case crlEpochRequired
        case credentialPayloadInvalid(Int)
        case crlPayloadInvalid(Int)
        case crlEpochMismatch(record: Int, header: Int)
        case crlEpochRegression(last: Int, attempted: Int)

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
            case .crlLengthOutOfRange(let size):
                return NSLocalizedString("The revocation list length is outside the profile window.", comment: "PECS BLE framing: CRL length")
                    + " (\(size))"
            case .crlEpochRequired:
                return NSLocalizedString("The revocation list cannot be fragmented without its epoch.", comment: "PECS BLE framing: CRL epoch missing")
            case .credentialPayloadInvalid(let size):
                return NSLocalizedString("The authorization payload is not a PECS credential.", comment: "PECS BLE framing: credential type")
                    + " (\(size))"
            case .crlPayloadInvalid(let size):
                return NSLocalizedString("The revocation payload is not a PECS revocation list.", comment: "PECS BLE framing: CRL type")
                    + " (\(size))"
            case .crlEpochMismatch(let record, let header):
                return NSLocalizedString("The revocation epoch does not match its fragment header.", comment: "PECS BLE framing: CRL epoch mismatch")
                    + " (\(record) / \(header))"
            case .crlEpochRegression(let last, let attempted):
                return NSLocalizedString("The device already holds a newer revocation epoch.", comment: "PECS BLE framing: CRL epoch regression")
                    + " (\(last) / \(attempted))"
            }
        }
    }

    /// One chunk never exceeds the profile's write window:
    /// `min(negotiated MTU − 3, 512)`, with the MTU clamped to 20...512.
    static func chunkSize(mtu: Int) -> Int {
        let window = max(mtu, PopopxPECSBluetooth.minMTU) - PopopxPECSBluetooth.attOverhead
        return max(1, min(window, PopopxPECSBluetooth.maxWriteValueBytes))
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

    /// Raw-slice helper retained for the framing tests: payload bytes
    /// verbatim, split at the ATT payload window with no length prefix. The
    /// shipped provisioning push does not use it — a 'PC' credential above
    /// the window is refused (5ec50005 has no fragmentation) and a 'PR'
    /// list switches to B/K/E — but the tests pin the raw-slice arithmetic
    /// against it.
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

    /// One CRL push as its physical writes. Only a structurally valid 'PR'
    /// list is accepted — the payload type gate is what keeps the legacy
    /// JSON envelope off this characteristic. The 120-byte profile floor
    /// (`PECS_BLE_CRL_LEGACY_MIN`) and 760-byte ceiling hold in both forms:
    /// a payload that fits a single write goes out whole and verbatim — first
    /// byte included, which keeps the 'P'-leading whole-CRL form working
    /// against pre-v0.3 devices. Anything larger is the v0.3 fragment
    /// protocol on 5ec50006: BEGIN (`'B' | tx_id | part | slice` over the
    /// 38-byte logical payload total u16 LE | epoch u32 LE | SHA-256 of the
    /// whole CRL), ordered CHUNKs (`'K' | tx_id | seq u16 LE | offset u16 LE
    /// | data`), then COMPLETE (`'E' | tx_id`). The BEGIN epoch must equal
    /// the epoch carried inside the record itself. The device drops a
    /// reassembly on a gap, a duplicate, a wrong tx_id, a stale epoch or a
    /// digest mismatch, so only the exact frame sequence below is accepted.
    static func crlFragments(
        payload: Data,
        mtu: Int,
        epoch: Int?,
        transactionID: UInt8
    ) throws -> [Data] {
        guard !payload.isEmpty else { throw FramingError.invalidUnitLength(0) }
        guard payload.count >= PopopxPECSBLECRLFragment.minPayloadBytes,
              payload.count <= PopopxPECSBLECRLFragment.maxPayloadBytes
        else { throw FramingError.crlLengthOutOfRange(payload.count) }
        guard let crl = PopopxPECSBinaryCRL(decoding: payload) else {
            throw FramingError.crlPayloadInvalid(payload.count)
        }
        let capacity = chunkSize(mtu: mtu)
        if payload.count <= capacity {
            return [payload]
        }
        guard let epoch, (0...Int(UInt32.max)).contains(epoch) else {
            throw FramingError.crlEpochRequired
        }
        guard UInt32(epoch) == crl.epoch else {
            throw FramingError.crlEpochMismatch(record: Int(crl.epoch), header: epoch)
        }

        var beginPayload = Data(capacity: PopopxPECSBLECRLFragment.beginPayloadLength)
        let total = UInt16(payload.count)
        beginPayload.append(UInt8(total & 0xFF))
        beginPayload.append(UInt8(total >> 8))
        var littleEpoch = UInt32(epoch).littleEndian
        withUnsafeBytes(of: &littleEpoch) { beginPayload.append(contentsOf: $0) }
        beginPayload.append(contentsOf: SHA256.hash(data: payload))

        var frames: [Data] = []
        let partWidth = capacity - PopopxPECSBLECRLFragment.beginHeaderLength
        var beginOffset = 0
        var part: UInt8 = 0
        while beginOffset < beginPayload.count {
            let end = min(beginOffset + partWidth, beginPayload.count)
            var frame = Data(capacity: PopopxPECSBLECRLFragment.beginHeaderLength + end - beginOffset)
            frame.append(PopopxPECSBLECRLFragment.beginOpcode)
            frame.append(transactionID)
            frame.append(part)
            frame.append(beginPayload.subdata(in: beginOffset..<end))
            frames.append(frame)
            part += 1
            beginOffset = end
        }

        let dataWidth = capacity - PopopxPECSBLECRLFragment.chunkHeaderLength
        var offset = 0
        var seq: UInt16 = 0
        while offset < payload.count {
            let end = min(offset + dataWidth, payload.count)
            var frame = Data(capacity: PopopxPECSBLECRLFragment.chunkHeaderLength + end - offset)
            frame.append(PopopxPECSBLECRLFragment.chunkOpcode)
            frame.append(transactionID)
            frame.append(UInt8(seq & 0xFF))
            frame.append(UInt8(seq >> 8))
            let absolute = UInt16(offset)
            frame.append(UInt8(absolute & 0xFF))
            frame.append(UInt8(absolute >> 8))
            frame.append(payload.subdata(in: offset..<end))
            frames.append(frame)
            seq += 1
            offset = end
        }

        frames.append(Data([PopopxPECSBLECRLFragment.completeOpcode, transactionID]))
        return frames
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

// MARK: - Authorization status (v0.3)

/// The binary status behind the Authorization characteristic (5ec50005):
/// `state (1) | reason (1) | UTF-8 text`, no terminator. The state walks
/// IDLE (0, nothing pushed yet) → RECEIVED (1, push queued) → VERIFYING
/// (2) → STORED (3, verified and persisted, handle reload pending) →
/// APPLIED (4, device reinitialised with the new credential), or FAILED
/// (5) with the low 8 bits of the applying `POPOPX_ERR_*` code in the
/// reason byte. The device keeps the status across disconnects on purpose,
/// so reconnecting and reading it back answers "did my last credential
/// become live".
struct PopopxPECSAuthStatus: Equatable {
    enum State: UInt8, CaseIterable {
        case idle = 0
        case received = 1
        case verifying = 2
        case stored = 3
        case applied = 4
        case failed = 5
    }

    let rawState: UInt8
    let reason: UInt8
    let text: String

    /// nil when the device reports a state newer than this build knows; the
    /// raw byte stays readable.
    var state: State? { State(rawValue: rawState) }

    /// The reason byte is the low 8 bits of a signed `POPOPX_ERR_*` code.
    var signedReason: Int8 { Int8(bitPattern: reason) }

    var isApplied: Bool { state == .applied }
    var isFailed: Bool { state == .failed || state == nil }

    /// A status shorter than the two fixed bytes is not a status at all;
    /// trailing text is trimmed and an unreadable tail degrades to "".
    static func decode(_ data: Data) -> PopopxPECSAuthStatus? {
        guard data.count >= 2 else { return nil }
        let head = [UInt8](data.prefix(2))
        let text = String(data: data.dropFirst(2), encoding: .utf8)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return PopopxPECSAuthStatus(rawState: head[0], reason: head[1], text: text)
    }

    /// One sentence for the device pages. The device's own text (English,
    /// firmware-owned) rides along separately as the technical detail.
    var localizedHeadline: String {
        switch state {
        case .idle:
            return NSLocalizedString("The device is awaiting a credential.", comment: "PECS BLE: auth state idle")
        case .received:
            return NSLocalizedString("The device received the credential and queued it.", comment: "PECS BLE: auth state received")
        case .verifying:
            return NSLocalizedString("The device is verifying the credential…", comment: "PECS BLE: auth state verifying")
        case .stored:
            return NSLocalizedString("Credential stored — the device applies it on its next reload.", comment: "PECS BLE: auth state stored")
        case .applied:
            return NSLocalizedString("Credential applied on the device.", comment: "PECS BLE: auth state applied")
        case .failed:
            return String(
                format: NSLocalizedString("The device rejected the credential (code %d).", comment: "PECS BLE: auth state failed"),
                Int(signedReason)
            )
        case nil:
            return NSLocalizedString("The device reported an unknown credential state.", comment: "PECS BLE: auth state unknown")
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
