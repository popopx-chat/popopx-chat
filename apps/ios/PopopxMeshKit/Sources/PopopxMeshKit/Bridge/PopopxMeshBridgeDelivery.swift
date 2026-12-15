//
//  PopopxMeshBridgeDelivery.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The missing glue between the router's `smpBridge` field and the bridge deliverer: sealing the
//  text as X25519 + ChaCha20-Poly1305 under the mesh identity, parsing a contact link into the SMP
//  delivery header, and the textual carrier a bridge node hands to the existing SMP send path.
//

import CryptoKit
import Foundation

public enum PopopxMeshBridgeCrypto {
    public static let version: UInt8 = 1
    public static let senderKeyBytes = 32
    public static let nonceBytes = 12
    public static let tagBytes = 16
    public static let headerBytes = 1 + senderKeyBytes
    public static let overheadBytes = headerBytes + nonceBytes + tagBytes
    private static let domain = Data("popopx.mesh.bridge.v1".utf8)

    public static func seal(
        messageId: String,
        text: String,
        sender: PopopxMeshIdentity,
        recipientMeshPublicKeyHex: String
    ) -> Data? {
        let trimmedId = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedId.isEmpty, trimmedId.utf8.count <= PopopxMeshBridgeLimits.maxMessageIdBytes,
              let recipientRaw = Data(popopxHex: recipientMeshPublicKeyHex),
              recipientRaw.count == PopopxMeshIdentity.keyByteCount,
              let recipientKey = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: recipientRaw),
              let senderPrivate = sender.keyAgreementPrivateKey(),
              let shared = try? senderPrivate.sharedSecretFromKeyAgreement(with: recipientKey)
        else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshBridgeCrypto seal nil msg=\(trimmedId.prefix(8), privacy: .public) reason=key_or_id"
            )
            return nil
        }
        let plaintext = Data(text.utf8)
        guard plaintext.count + overheadBytes <= PopopxMeshBridgeLimits.maxCiphertextBytes else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshBridgeCrypto seal nil msg=\(trimmedId.prefix(8), privacy: .public) reason=oversized plaintext_bytes=\(plaintext.count, privacy: .public)"
            )
            return nil
        }
        let aad = associatedData(
            messageId: trimmedId,
            senderPublicKey: sender.publicKey,
            recipientPublicKey: recipientRaw
        )
        let key = deriveKey(shared: shared, aad: aad)
        guard let sealed = try? ChaChaPoly.seal(plaintext, using: key, authenticating: aad)
        else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshBridgeCrypto seal nil msg=\(trimmedId.prefix(8), privacy: .public) reason=seal_failed"
            )
            return nil
        }
        let combined = sealed.combined
        var output = Data([version])
        output.append(sender.publicKey)
        output.append(combined)
        guard output.count <= PopopxMeshBridgeLimits.maxCiphertextBytes else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshBridgeCrypto seal nil msg=\(trimmedId.prefix(8), privacy: .public) reason=oversized_ciphertext"
            )
            return nil
        }
        PopopxMeshLog.bridge.notice(
            "PopopxMeshBridgeCrypto seal ok msg=\(trimmedId.prefix(8), privacy: .public) ciphertext_bytes=\(output.count, privacy: .public) plaintext_bytes=\(plaintext.count, privacy: .public)"
        )
        return output
    }

    public static func open(
        ciphertext: Data,
        messageId: String,
        recipient: PopopxMeshIdentity
    ) -> String? {
        let trimmedId = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedId.isEmpty, trimmedId.utf8.count <= PopopxMeshBridgeLimits.maxMessageIdBytes,
              ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes,
              ciphertext.count >= overheadBytes,
              ciphertext.first == version
        else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshBridgeCrypto open nil msg=\(trimmedId.prefix(8), privacy: .public) reason=shape bytes=\(ciphertext.count, privacy: .public)"
            )
            return nil
        }
        let senderRaw = ciphertext.subdata(in: 1..<(1 + senderKeyBytes))
        let combined = ciphertext.subdata(in: (1 + senderKeyBytes)..<ciphertext.count)
        guard let senderKey = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: senderRaw),
              let recipientPrivate = recipient.keyAgreementPrivateKey(),
              let shared = try? recipientPrivate.sharedSecretFromKeyAgreement(with: senderKey),
              let box = try? ChaChaPoly.SealedBox(combined: combined)
        else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshBridgeCrypto open nil msg=\(trimmedId.prefix(8), privacy: .public) reason=key_or_box"
            )
            return nil
        }
        let aad = associatedData(
            messageId: trimmedId,
            senderPublicKey: senderRaw,
            recipientPublicKey: recipient.publicKey
        )
        let key = deriveKey(shared: shared, aad: aad)
        guard let plaintext = try? ChaChaPoly.open(box, using: key, authenticating: aad),
              let opened = String(data: plaintext, encoding: .utf8)
        else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshBridgeCrypto open nil msg=\(trimmedId.prefix(8), privacy: .public) reason=auth_or_utf8"
            )
            return nil
        }
        PopopxMeshLog.bridge.notice(
            "PopopxMeshBridgeCrypto open ok msg=\(trimmedId.prefix(8), privacy: .public) ciphertext_bytes=\(ciphertext.count, privacy: .public) plaintext_bytes=\(plaintext.count, privacy: .public)"
        )
        return opened
    }

    private static func deriveKey(shared: SharedSecret, aad: Data) -> SymmetricKey {
        let material = shared.withUnsafeBytes { Data($0) }
        return HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: material),
            salt: Data(),
            info: aad,
            outputByteCount: 32
        )
    }

    private static func associatedData(
        messageId: String,
        senderPublicKey: Data,
        recipientPublicKey: Data
    ) -> Data {
        var data = domain
        data.append(0)
        data.append(Data(messageId.utf8))
        data.append(0)
        data.append(senderPublicKey)
        data.append(recipientPublicKey)
        return data
    }
}

public enum PopopxMeshBridgeHeaderBuilder {
    public static func header(forContactLink rawLink: String) -> PopopxMeshSMPDeliveryHeader? {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty, link.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes,
              let relay = smpRelayAddress(fromContactLink: link)
        else { return nil }
        let header = PopopxMeshSMPDeliveryHeader(
            relayAddress: relay,
            recipientKey: link,
            queueID: queueID(fromRelayAddress: relay)
        )
        return header.isValid ? header : nil
    }

    public static func smpRelayAddress(fromContactLink rawLink: String) -> String? {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let marker = link.range(of: "smp=") else { return nil }
        let remainder = link[marker.upperBound...]
        let end = remainder.firstIndex(where: { $0 == "&" || $0 == "#" }) ?? remainder.endIndex
        let encoded = String(remainder[..<end])
        guard let decoded = encoded.removingPercentEncoding?
            .trimmingCharacters(in: .whitespacesAndNewlines),
            decoded.hasPrefix("smp://"),
            decoded.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes
        else { return nil }
        return decoded
    }

    public static func queueID(fromRelayAddress rawRelay: String) -> String? {
        let relay = rawRelay.trimmingCharacters(in: .whitespacesAndNewlines)
        guard relay.hasPrefix("smp://") else { return nil }
        let base = relay.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false)[0]
        let noQuery = base.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)[0]
        guard let slash = noQuery.dropFirst("smp://".count).firstIndex(of: "/") else { return nil }
        let path = noQuery[noQuery.index(after: slash)...]
        guard let last = path.split(separator: "/").last else { return nil }
        let decoded = String(last).removingPercentEncoding?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !decoded.isEmpty, decoded.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes else {
            return nil
        }
        return decoded
    }
}

public struct PopopxMeshBridgeCarrier: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXBRG1:"
    public static let schemaVersion = 1
    public static let maxEncodedTextBytes = 8192

    public let v: Int
    public let messageId: String
    public let packetId: String
    public let ciphertext: Data

    enum CodingKeys: String, CodingKey {
        case v
        case messageId = "message_id"
        case packetId = "packet_id"
        case ciphertext
    }

    public init?(messageId: String, packetId: String? = nil, ciphertext: Data) {
        let trimmedMessage = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedPacket = (packetId ?? messageId).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedMessage.isEmpty,
              trimmedMessage.utf8.count <= PopopxMeshBridgeLimits.maxMessageIdBytes,
              !trimmedPacket.isEmpty,
              trimmedPacket.utf8.count <= PopopxMeshBridgeLimits.maxPacketIdBytes,
              !ciphertext.isEmpty,
              ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes
        else { return nil }
        self.v = Self.schemaVersion
        self.messageId = trimmedMessage
        self.packetId = trimmedPacket
        self.ciphertext = ciphertext
    }

    public init?(envelope: PopopxMeshBridgeEnvelope) {
        self.init(
            messageId: envelope.messageId,
            packetId: envelope.packetId,
            ciphertext: envelope.ciphertext
        )
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let messageId = try container.decode(String.self, forKey: .messageId)
        let packetId = try container.decodeIfPresent(String.self, forKey: .packetId) ?? messageId
        let ciphertext = try container.decode(Data.self, forKey: .ciphertext)
        guard version == Self.schemaVersion,
              let validated = PopopxMeshBridgeCarrier(
                  messageId: messageId,
                  packetId: packetId,
                  ciphertext: ciphertext
              )
        else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(codingPath: decoder.codingPath, debugDescription: "invalid bridge carrier")
            )
        }
        self = validated
    }

    public func encodedText() -> String? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(self) else { return nil }
        let text = Self.wirePrefix + Self.encodeBase64URL(data)
        guard text.utf8.count <= Self.maxEncodedTextBytes else {
            PopopxMeshLog.bridge.warning(
                "PPXBRG1: carrier encode nil msg=\(self.messageId.prefix(8), privacy: .public) reason=oversized"
            )
            return nil
        }
        PopopxMeshLog.bridge.notice(
            "PPXBRG1: carrier encoded msg=\(self.messageId.prefix(8), privacy: .public) text_bytes=\(text.utf8.count, privacy: .public) ciphertext_bytes=\(self.ciphertext.count, privacy: .public)"
        )
        return text
    }

    public static func decode(_ text: String) -> PopopxMeshBridgeCarrier? {
        guard text.utf8.count <= maxEncodedTextBytes, text.hasPrefix(wirePrefix) else { return nil }
        let encoded = String(text.dropFirst(wirePrefix.count))
        guard let data = decodeBase64URL(encoded) else {
            PopopxMeshLog.bridge.warning("PPXBRG1: carrier decode nil reason=base64url")
            return nil
        }
        guard let carrier = try? JSONDecoder().decode(PopopxMeshBridgeCarrier.self, from: data) else {
            PopopxMeshLog.bridge.warning("PPXBRG1: carrier decode nil reason=json")
            return nil
        }
        PopopxMeshLog.bridge.notice(
            "PPXBRG1: carrier decoded msg=\(carrier.messageId.prefix(8), privacy: .public) ciphertext_bytes=\(carrier.ciphertext.count, privacy: .public)"
        )
        return carrier
    }

    private static func encodeBase64URL(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    private static func decodeBase64URL(_ text: String) -> Data? {
        guard !text.isEmpty,
              text.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" })
        else { return nil }
        var base64 = text
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let remainder = base64.count % 4
        if remainder == 1 { return nil }
        if remainder > 0 { base64 += String(repeating: "=", count: 4 - remainder) }
        return Data(base64Encoded: base64)
    }
}
