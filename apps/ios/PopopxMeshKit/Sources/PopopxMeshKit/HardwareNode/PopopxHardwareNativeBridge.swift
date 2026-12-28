//
//  PopopxHardwareNativeBridge.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  61-byte phone-native bridge carrier shared with the ESP32 firmware.
//

import CryptoKit
import Foundation

public enum PopopxHardwareNativeBridge {
    public static let version: UInt8 = 0x01
    public static let overhead = 61
    public static let maxCiphertextBytes = 2048
    public static let maxPlaintextBytes = maxCiphertextBytes - overhead
    public static let maxMessageIDBytes = 128
    public static let keyByteCount = 32
    private static let domain = "popopx.mesh.bridge.v1"

    public static func normalizeMessageID(_ raw: String) throws -> String {
        let bytes = Array(raw.utf8)
        guard !bytes.contains(0) else {
            throw PopopxHardwareError.argument
        }
        var start = 0
        var end = bytes.count
        while start < end, isASCIIWhitespace(bytes[start]) {
            start += 1
        }
        while end > start, isASCIIWhitespace(bytes[end - 1]) {
            end -= 1
        }
        let length = end - start
        guard length > 0, length <= maxMessageIDBytes,
              let text = String(bytes: bytes[start..<end], encoding: .utf8)
        else {
            throw PopopxHardwareError.argument
        }
        return text
    }

    public static func publicKey(fromPrivateKey privateKey: Data) throws -> Data {
        guard privateKey.count == keyByteCount else {
            throw PopopxHardwareError.argument
        }
        guard !PopopxHardwareCodec.isZero(privateKey) else {
            throw PopopxHardwareError.argument
        }
        guard let key = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: privateKey) else {
            throw PopopxHardwareError.crypto
        }
        return key.publicKey.rawRepresentation
    }

    public static func seal(
        senderPrivateKey: Data,
        recipientPublicKey: Data,
        messageID: String,
        plaintext: Data
    ) throws -> Data {
        guard senderPrivateKey.count == keyByteCount,
              recipientPublicKey.count == keyByteCount
        else {
            throw PopopxHardwareError.argument
        }
        guard plaintext.count <= maxPlaintextBytes else {
            throw PopopxHardwareError.tooLarge
        }
        let normalizedID = try normalizeMessageID(messageID)
        guard !PopopxHardwareCodec.isZero(senderPrivateKey),
              !PopopxHardwareCodec.isZero(recipientPublicKey)
        else {
            throw PopopxHardwareError.argument
        }
        let senderKey: Curve25519.KeyAgreement.PrivateKey
        let recipientKey: Curve25519.KeyAgreement.PublicKey
        do {
            senderKey = try Curve25519.KeyAgreement.PrivateKey(
                rawRepresentation: senderPrivateKey
            )
            recipientKey = try Curve25519.KeyAgreement.PublicKey(
                rawRepresentation: recipientPublicKey
            )
        } catch {
            throw PopopxHardwareError.crypto
        }
        let senderPublicKey = senderKey.publicKey.rawRepresentation
        let shared: Data
        do {
            shared = try senderKey.sharedSecretFromKeyAgreement(with: recipientKey)
                .withUnsafeBytes { Data($0) }
        } catch {
            throw PopopxHardwareError.crypto
        }
        guard shared.count == keyByteCount, !PopopxHardwareCodec.isZero(shared) else {
            throw PopopxHardwareError.auth
        }
        let aad = try aad(
            messageID: normalizedID,
            senderPublicKey: senderPublicKey,
            recipientPublicKey: recipientPublicKey
        )
        let key = try PopopxHardwareCodec.hkdfSHA256(shared: shared, info: aad)
        let nonce = try ChaChaPoly.Nonce(data: randomNonce())
        let box: ChaChaPoly.SealedBox
        do {
            box = try ChaChaPoly.seal(plaintext, using: key, nonce: nonce, authenticating: aad)
        } catch {
            throw PopopxHardwareError.crypto
        }
        var blob = Data(capacity: overhead + plaintext.count)
        blob.append(version)
        blob.append(senderPublicKey)
        blob.append(box.combined)
        guard blob.count == overhead + plaintext.count else {
            throw PopopxHardwareError.crypto
        }
        return blob
    }

    public static func open(
        recipientPrivateKey: Data,
        blob: Data,
        messageID: String
    ) throws -> (plaintext: Data, senderPublicKey: Data) {
        guard recipientPrivateKey.count == keyByteCount else {
            throw PopopxHardwareError.argument
        }
        guard !PopopxHardwareCodec.isZero(recipientPrivateKey) else {
            throw PopopxHardwareError.argument
        }
        let normalizedID = try normalizeMessageID(messageID)
        guard blob.count >= overhead, blob.count <= maxCiphertextBytes else {
            throw PopopxHardwareError.format
        }
        let bytes = [UInt8](blob)
        guard bytes[0] == version else {
            throw PopopxHardwareError.format
        }
        let senderPublicKey = Data(bytes[1..<33])
        guard !PopopxHardwareCodec.isZero(senderPublicKey) else {
            throw PopopxHardwareError.format
        }
        let recipientKey: Curve25519.KeyAgreement.PrivateKey
        let senderKey: Curve25519.KeyAgreement.PublicKey
        do {
            recipientKey = try Curve25519.KeyAgreement.PrivateKey(
                rawRepresentation: recipientPrivateKey
            )
            senderKey = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: senderPublicKey)
        } catch {
            throw PopopxHardwareError.crypto
        }
        let recipientPublicKey = recipientKey.publicKey.rawRepresentation
        let shared: Data
        do {
            shared = try recipientKey.sharedSecretFromKeyAgreement(with: senderKey)
                .withUnsafeBytes { Data($0) }
        } catch {
            throw PopopxHardwareError.auth
        }
        guard shared.count == keyByteCount, !PopopxHardwareCodec.isZero(shared) else {
            throw PopopxHardwareError.auth
        }
        let aad = try aad(
            messageID: normalizedID,
            senderPublicKey: senderPublicKey,
            recipientPublicKey: recipientPublicKey
        )
        let key = try PopopxHardwareCodec.hkdfSHA256(shared: shared, info: aad)
        let combined = Data(bytes[33..<bytes.count])
        do {
            let box = try ChaChaPoly.SealedBox(combined: combined)
            let plaintext = try ChaChaPoly.open(box, using: key, authenticating: aad)
            return (plaintext, senderPublicKey)
        } catch {
            throw PopopxHardwareError.auth
        }
    }

    static func aad(
        messageID: String,
        senderPublicKey: Data,
        recipientPublicKey: Data
    ) throws -> Data {
        let idBytes = Data(messageID.utf8)
        guard !idBytes.isEmpty, idBytes.count <= maxMessageIDBytes,
              senderPublicKey.count == keyByteCount,
              recipientPublicKey.count == keyByteCount
        else {
            throw PopopxHardwareError.argument
        }
        var result = Data(domain.utf8)
        result.append(0)
        result.append(idBytes)
        result.append(0)
        result.append(senderPublicKey)
        result.append(recipientPublicKey)
        return result
    }

    private static func isASCIIWhitespace(_ byte: UInt8) -> Bool {
        byte == 0x20 || byte == 0x09 || byte == 0x0A || byte == 0x0D
            || byte == 0x0B || byte == 0x0C
    }

    private static func randomNonce() -> Data {
        var generator = SystemRandomNumberGenerator()
        return Data((0..<12).map { _ in UInt8.random(in: 0...255, using: &generator) })
    }
}
