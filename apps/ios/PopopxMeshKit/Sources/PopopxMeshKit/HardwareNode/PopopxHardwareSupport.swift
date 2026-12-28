//
//  PopopxHardwareSupport.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//

import CryptoKit
import Foundation

/// Errors shared by the ESP32 hardware-node pairing, channel and provisioning codecs.
/// Cases mirror the C compatibility contract in `popopx_node_pairing.h`.
public enum PopopxHardwareError: Error, Equatable, Sendable {
    case argument
    case buffer
    case format
    case auth
    case expired
    case codeMismatch
    case notFound
    case full
    case storage
    case crypto
    case state
    case unpaired
    case tooLarge
}

struct PopopxHardwareWriter {
    private(set) var data = Data()

    mutating func append(_ byte: UInt8) {
        data.append(byte)
    }

    mutating func append(_ bytes: Data) {
        data.append(bytes)
    }

    mutating func appendRaw(_ bytes: [UInt8]) {
        data.append(contentsOf: bytes)
    }

    mutating func appendUInt16(_ value: UInt16) {
        data.append(UInt8((value >> 8) & 0xFF))
        data.append(UInt8(value & 0xFF))
    }

    mutating func appendUInt32(_ value: UInt32) {
        data.append(UInt8((value >> 24) & 0xFF))
        data.append(UInt8((value >> 16) & 0xFF))
        data.append(UInt8((value >> 8) & 0xFF))
        data.append(UInt8(value & 0xFF))
    }

    mutating func appendUInt64(_ value: UInt64) {
        appendUInt32(UInt32((value >> 32) & 0xFFFF_FFFF))
        appendUInt32(UInt32(value & 0xFFFF_FFFF))
    }

    mutating func appendCString(_ value: String, maxBytes: Int) throws {
        let bytes = Data(value.utf8)
        guard !bytes.contains(0), bytes.count <= maxBytes else {
            throw PopopxHardwareError.format
        }
        appendUInt16(UInt16(bytes.count))
        append(bytes)
    }
}

struct PopopxHardwareReader {
    private let data: Data
    private var offset: Int

    init(_ data: Data) {
        self.data = data
        self.offset = 0
    }

    var position: Int { offset }
    var remaining: Int { data.count - offset }
    var count: Int { data.count }

    mutating func readByte() -> UInt8? {
        guard offset < data.count else { return nil }
        let byte = data[offset]
        offset += 1
        return byte
    }

    mutating func readBytes(_ count: Int) -> Data? {
        guard count >= 0, offset + count <= data.count else { return nil }
        let start = data.startIndex + offset
        offset += count
        return data.subdata(in: start..<(start + count))
    }

    mutating func readUInt16() -> UInt16? {
        guard let bytes = readBytes(2) else { return nil }
        return (UInt16(bytes[0]) << 8) | UInt16(bytes[1])
    }

    mutating func readUInt32() -> UInt32? {
        guard let bytes = readBytes(4) else { return nil }
        var value: UInt32 = 0
        for byte in bytes {
            value = (value << 8) | UInt32(byte)
        }
        return value
    }

    mutating func readUInt64() -> UInt64? {
        guard let hi = readUInt32(), let lo = readUInt32() else { return nil }
        return (UInt64(hi) << 32) | UInt64(lo)
    }

    mutating func readCString(maxBytes: Int) -> String? {
        guard let length = readUInt16() else { return nil }
        let count = Int(length)
        guard count <= maxBytes, count <= remaining,
              let bytes = readBytes(count),
              !bytes.contains(0),
              let text = String(data: bytes, encoding: .utf8)
        else {
            return nil
        }
        return text
    }
}

enum PopopxHardwareCodec {
    private static let base64URLAlphabet = Array(
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".utf8
    )
    private static let base64Alphabet = Array(
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".utf8
    )
    private static let hexAlphabet = Array("0123456789abcdef".utf8)

    static func base64URLEncode(_ data: Data) -> String {
        var output = [UInt8]()
        output.reserveCapacity((data.count / 3) * 4 + 4)
        let bytes = [UInt8](data)
        var index = 0
        while index + 3 <= bytes.count {
            let value = (UInt32(bytes[index]) << 16)
                | (UInt32(bytes[index + 1]) << 8)
                | UInt32(bytes[index + 2])
            output.append(base64URLAlphabet[Int((value >> 18) & 0x3F)])
            output.append(base64URLAlphabet[Int((value >> 12) & 0x3F)])
            output.append(base64URLAlphabet[Int((value >> 6) & 0x3F)])
            output.append(base64URLAlphabet[Int(value & 0x3F)])
            index += 3
        }
        let remaining = bytes.count - index
        if remaining == 1 {
            let value = UInt32(bytes[index]) << 16
            output.append(base64URLAlphabet[Int((value >> 18) & 0x3F)])
            output.append(base64URLAlphabet[Int((value >> 12) & 0x3F)])
        } else if remaining == 2 {
            let value = (UInt32(bytes[index]) << 16) | (UInt32(bytes[index + 1]) << 8)
            output.append(base64URLAlphabet[Int((value >> 18) & 0x3F)])
            output.append(base64URLAlphabet[Int((value >> 12) & 0x3F)])
            output.append(base64URLAlphabet[Int((value >> 6) & 0x3F)])
        }
        return String(decoding: output, as: UTF8.self)
    }

    private static func base64Value(_ byte: UInt8, url: Bool) -> Int? {
        switch byte {
        case 65...90: return Int(byte - 65)
        case 97...122: return Int(byte - 97 + 26)
        case 48...57: return Int(byte - 48 + 52)
        case (url ? 45 : 43): return 62
        case (url ? 95 : 47): return 63
        default: return nil
        }
    }

    static func base64URLDecode(_ string: String) throws -> Data {
        try base64Decode(Array(string.utf8), url: true)
    }

    static func base64URLDecode(_ data: Data) throws -> Data {
        try base64Decode([UInt8](data), url: true)
    }

    static func standardBase64Decode(_ string: String) throws -> Data {
        try base64Decode(Array(string.utf8), url: false)
    }

    private static func base64Decode(_ bytes: [UInt8], url: Bool) throws -> Data {
        guard !bytes.isEmpty else {
            if url { throw PopopxHardwareError.format }
            return Data()
        }
        guard bytes.count % 4 != 1 else { throw PopopxHardwareError.format }
        var output = Data()
        output.reserveCapacity((bytes.count / 4) * 3 + 2)
        var index = 0
        while index < bytes.count {
            let chunk = min(4, bytes.count - index)
            if bytes[index] == UInt8(ascii: "=") {
                throw PopopxHardwareError.format
            }
            guard let v0 = base64Value(bytes[index], url: url) else {
                throw PopopxHardwareError.format
            }
            guard index + 1 < bytes.count,
                  let v1 = base64Value(bytes[index + 1], url: url)
            else {
                throw PopopxHardwareError.format
            }
            if chunk == 2 {
                guard v1 & 0x0F == 0 else { throw PopopxHardwareError.format }
                output.append(UInt8((v0 << 2) | (v1 >> 4)))
                index += 2
                break
            }
            if bytes[index + 2] == UInt8(ascii: "=") {
                guard url == false, chunk == 4, bytes[index + 3] == UInt8(ascii: "=") else {
                    throw PopopxHardwareError.format
                }
                output.append(UInt8((v0 << 2) | (v1 >> 4)))
                index += 4
                break
            }
            guard let v2 = base64Value(bytes[index + 2], url: url) else {
                throw PopopxHardwareError.format
            }
            if chunk == 3 {
                guard v2 & 0x03 == 0 else { throw PopopxHardwareError.format }
                output.append(UInt8((v0 << 2) | (v1 >> 4)))
                output.append(UInt8(((v1 & 0x0F) << 4) | (v2 >> 2)))
                index += 3
                break
            }
            if bytes[index + 3] == UInt8(ascii: "=") {
                guard url == false else { throw PopopxHardwareError.format }
                guard v2 & 0x03 == 0 else { throw PopopxHardwareError.format }
                output.append(UInt8((v0 << 2) | (v1 >> 4)))
                output.append(UInt8(((v1 & 0x0F) << 4) | (v2 >> 2)))
                index += 4
                break
            }
            guard let v3 = base64Value(bytes[index + 3], url: url) else {
                throw PopopxHardwareError.format
            }
            output.append(UInt8((v0 << 2) | (v1 >> 4)))
            output.append(UInt8(((v1 & 0x0F) << 4) | (v2 >> 2)))
            output.append(UInt8(((v2 & 0x03) << 6) | v3))
            index += 4
        }
        guard index >= bytes.count else { throw PopopxHardwareError.format }
        return output
    }

    static func standardBase64Encode(_ data: Data) -> String {
        var output = [UInt8]()
        output.reserveCapacity(((data.count + 2) / 3) * 4)
        let bytes = [UInt8](data)
        var index = 0
        while index + 3 <= bytes.count {
            let value = (UInt32(bytes[index]) << 16)
                | (UInt32(bytes[index + 1]) << 8)
                | UInt32(bytes[index + 2])
            output.append(base64Alphabet[Int((value >> 18) & 0x3F)])
            output.append(base64Alphabet[Int((value >> 12) & 0x3F)])
            output.append(base64Alphabet[Int((value >> 6) & 0x3F)])
            output.append(base64Alphabet[Int(value & 0x3F)])
            index += 3
        }
        let remaining = bytes.count - index
        if remaining > 0 {
            var value = UInt32(bytes[index]) << 16
            if remaining == 2 {
                value |= UInt32(bytes[index + 1]) << 8
            }
            output.append(base64Alphabet[Int((value >> 18) & 0x3F)])
            output.append(base64Alphabet[Int((value >> 12) & 0x3F)])
            output.append(remaining == 2 ? base64Alphabet[Int((value >> 6) & 0x3F)] : UInt8(ascii: "="))
            output.append(UInt8(ascii: "="))
        }
        return String(decoding: output, as: UTF8.self)
    }

    static func hex(_ data: Data) -> String {
        var output = [UInt8]()
        output.reserveCapacity(data.count * 2)
        for byte in data {
            output.append(hexAlphabet[Int(byte >> 4)])
            output.append(hexAlphabet[Int(byte & 0x0F)])
        }
        return String(decoding: output, as: UTF8.self)
    }

    static func isZero(_ data: Data) -> Bool {
        data.allSatisfy { $0 == 0 }
    }

    static func validIdentifier(_ id: String) -> Bool {
        let bytes = Array(id.utf8)
        guard !bytes.isEmpty, bytes.count <= 64 else { return false }
        return bytes.allSatisfy { $0 >= 0x21 && $0 <= 0x7E }
    }

    static func validCaps(_ caps: UInt8) -> Bool {
        caps != 0 && (caps & ~0x07) == 0
    }

    static func hkdfSHA256(
        shared: Data,
        info: Data,
        outputByteCount: Int = 32
    ) throws -> SymmetricKey {
        guard shared.count == 32 else { throw PopopxHardwareError.argument }
        let key = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: shared),
            salt: Data(repeating: 0, count: 32),
            info: info,
            outputByteCount: outputByteCount
        )
        return key
    }
}
