//
//  PopopxHardwarePairChannel.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  61-byte encrypted friend channel used for hardware chat control messages
//  and PPV1 provisioning replies.
//

import CryptoKit
import Foundation

public enum PopopxHardwarePairChannelKind: UInt8, Codable, Sendable {
    case message = 1
    case provision = 2
}

public enum PopopxHardwarePairChannel {
    public static let version: UInt8 = 0x01
    public static let overhead = 61
    public static let maxPlaintextBytes = 4096
    public static let keyByteCount = 32
    private static let domain = "popopx.pair.channel.v1"

    public static func seal(
        senderPrivate: Data,
        recipientPublic: Data,
        kind: PopopxHardwarePairChannelKind,
        plaintext: Data
    ) throws -> Data {
        guard senderPrivate.count == keyByteCount,
              recipientPublic.count == keyByteCount
        else {
            throw PopopxHardwareError.argument
        }
        guard plaintext.count <= maxPlaintextBytes else {
            throw PopopxHardwareError.buffer
        }
        guard !PopopxHardwareCodec.isZero(senderPrivate),
              !PopopxHardwareCodec.isZero(recipientPublic)
        else {
            throw PopopxHardwareError.argument
        }
        let senderKey: Curve25519.KeyAgreement.PrivateKey
        let recipientKey: Curve25519.KeyAgreement.PublicKey
        do {
            senderKey = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: senderPrivate)
            recipientKey = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: recipientPublic)
        } catch {
            throw PopopxHardwareError.auth
        }
        let senderPublic = senderKey.publicKey.rawRepresentation
        let shared: SharedSecret
        do {
            shared = try senderKey.sharedSecretFromKeyAgreement(with: recipientKey)
        } catch {
            throw PopopxHardwareError.auth
        }
        let sharedData = shared.withUnsafeBytes { Data($0) }
        guard sharedData.count == keyByteCount else {
            throw PopopxHardwareError.crypto
        }
        let aad = try channelAAD(
            kind: kind.rawValue,
            senderPublic: senderPublic,
            recipientPublic: recipientPublic
        )
        let key = try PopopxHardwareCodec.hkdfSHA256(shared: sharedData, info: aad)
        let nonce = try ChaChaPoly.Nonce(data: randomNonce())
        let box: ChaChaPoly.SealedBox
        do {
            box = try ChaChaPoly.seal(plaintext, using: key, nonce: nonce, authenticating: aad)
        } catch {
            throw PopopxHardwareError.crypto
        }
        var blob = Data(capacity: overhead + plaintext.count)
        blob.append(version)
        blob.append(senderPublic)
        blob.append(box.combined)
        guard blob.count == overhead + plaintext.count else {
            throw PopopxHardwareError.crypto
        }
        return blob
    }

    public static func open(
        recipientPrivate: Data,
        kind: PopopxHardwarePairChannelKind,
        blob: Data
    ) throws -> (plaintext: Data, senderPublicKey: Data) {
        guard recipientPrivate.count == keyByteCount else {
            throw PopopxHardwareError.argument
        }
        guard kind.rawValue != 0,
              blob.count >= overhead,
              blob.count <= overhead + maxPlaintextBytes
        else {
            throw PopopxHardwareError.format
        }
        let bytes = [UInt8](blob)
        guard bytes[0] == version,
              !PopopxHardwareCodec.isZero(recipientPrivate)
        else {
            throw PopopxHardwareError.format
        }
        let senderPublic = Data(bytes[1..<33])
        guard !PopopxHardwareCodec.isZero(senderPublic) else {
            throw PopopxHardwareError.format
        }
        let ciphertextLength = bytes.count - overhead
        guard let recipientKey = try? Curve25519.KeyAgreement.PrivateKey(
            rawRepresentation: recipientPrivate
        ), let senderKey = try? Curve25519.KeyAgreement.PublicKey(
            rawRepresentation: senderPublic
        ) else {
            throw PopopxHardwareError.auth
        }
        let recipientPublic = recipientKey.publicKey.rawRepresentation
        let shared: SharedSecret
        do {
            shared = try recipientKey.sharedSecretFromKeyAgreement(with: senderKey)
        } catch {
            throw PopopxHardwareError.auth
        }
        let sharedData = shared.withUnsafeBytes { Data($0) }
        guard sharedData.count == keyByteCount else {
            throw PopopxHardwareError.crypto
        }
        let aad = try channelAAD(
            kind: kind.rawValue,
            senderPublic: senderPublic,
            recipientPublic: recipientPublic
        )
        let key = try PopopxHardwareCodec.hkdfSHA256(shared: sharedData, info: aad)
        let combined = Data(bytes[33..<bytes.count])
        do {
            let box = try ChaChaPoly.SealedBox(combined: combined)
            let plaintext = try ChaChaPoly.open(box, using: key, authenticating: aad)
            guard plaintext.count == ciphertextLength else {
                throw PopopxHardwareError.auth
            }
            return (plaintext, senderPublic)
        } catch let error as PopopxHardwareError {
            throw error
        } catch {
            throw PopopxHardwareError.auth
        }
    }

    public static func seal(
        sender: PopopxHardwarePairIdentity,
        friend: PopopxHardwareFriend,
        kind: PopopxHardwarePairChannelKind,
        plaintext: Data
    ) throws -> Data {
        try seal(
            senderPrivate: sender.x25519Private,
            recipientPublic: friend.x25519PublicKey,
            kind: kind,
            plaintext: plaintext
        )
    }

    public static func open(
        recipient: PopopxHardwarePairIdentity,
        friend: PopopxHardwareFriend,
        kind: PopopxHardwarePairChannelKind,
        blob: Data
    ) throws -> Data {
        let opened = try open(recipientPrivate: recipient.x25519Private, kind: kind, blob: blob)
        guard opened.senderPublicKey == friend.x25519PublicKey else {
            throw PopopxHardwareError.unpaired
        }
        return opened.plaintext
    }

    static func channelAAD(kind: UInt8, senderPublic: Data, recipientPublic: Data) throws -> Data {
        guard senderPublic.count == keyByteCount, recipientPublic.count == keyByteCount else {
            throw PopopxHardwareError.argument
        }
        var aad = Data(domain.utf8)
        aad.append(0)
        aad.append(kind)
        aad.append(senderPublic)
        aad.append(recipientPublic)
        return aad
    }

    private static func randomNonce() -> Data {
        var generator = SystemRandomNumberGenerator()
        return Data((0..<12).map { _ in UInt8.random(in: 0...255, using: &generator) })
    }
}
