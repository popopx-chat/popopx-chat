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

public struct PopopxMeshBridgeOpened: Hashable, Sendable {
    public let text: String
    public let senderPublicKey: Data

    public init(text: String, senderPublicKey: Data) {
        self.text = text
        self.senderPublicKey = senderPublicKey
    }

    public var senderMeshPublicKeyHex: String { senderPublicKey.popopxHex }
}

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
        openEnvelope(ciphertext: ciphertext, messageId: messageId, recipient: recipient)?.text
    }

    /// Same as `open`, and also returns the sealed sender key. The key is part of the authenticated
    /// header (AAD), so a successful open proves the original sender authored the envelope.
    public static func openEnvelope(
        ciphertext: Data,
        messageId: String,
        recipient: PopopxMeshIdentity
    ) -> PopopxMeshBridgeOpened? {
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
        return PopopxMeshBridgeOpened(text: opened, senderPublicKey: senderRaw)
    }

    /// Reads the sealed sender key out of the authenticated header without opening the box. A relay
    /// bridge node cannot decrypt island traffic, but it can still attribute an uplift to the island
    /// that sealed it so the end-to-end receipt can be routed back over Bluetooth.
    public static func senderPublicKeyHex(in ciphertext: Data) -> String? {
        guard ciphertext.count >= overheadBytes, ciphertext.first == version else { return nil }
        return ciphertext.subdata(in: 1..<(1 + senderKeyBytes)).popopxHex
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
    private static let shortLinkTypes: Set<Character> = ["a", "c", "g", "r"]
    private static let shortInvitationType: Character = "i"
    private static let shortLinkKeyLength = 43

    public static func header(forContactLink rawLink: String) -> PopopxMeshSMPDeliveryHeader? {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty, link.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes
        else { return nil }
        if let relay = smpRelayAddress(fromContactLink: link),
           let header = validatedHeader(link: link, relay: relay) {
            PopopxMeshLog.bridge.notice(
                "PopopxMeshBridgeHeaderBuilder header source=full_link relay_bytes=\(relay.utf8.count, privacy: .public)"
            )
            return header
        }
        if let relay = shortLinkRelayAddress(fromContactLink: link),
           let header = validatedHeader(link: link, relay: relay) {
            PopopxMeshLog.bridge.notice(
                "PopopxMeshBridgeHeaderBuilder header source=short_link relay_bytes=\(relay.utf8.count, privacy: .public)"
            )
            return header
        }
        return nil
    }

    private static func validatedHeader(
        link: String,
        relay: String
    ) -> PopopxMeshSMPDeliveryHeader? {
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

    /// Profile `contactLink` values prefer the shortened link (`https://<host>/a#<key>` or
    /// `popopx:/a#<key>?h=<host>`), which has no `smp=` field. The header still names the raw short
    /// link as `recipient_key` (resolvers match it against the contact's stored link) and carries a
    /// host-only relay address as a structurally valid placeholder.
    public static func shortLinkRelayAddress(fromContactLink rawLink: String) -> String? {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty, link.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes else { return nil }
        if link.hasPrefix("https://") {
            let afterScheme = link.dropFirst("https://".count)
            guard let slash = afterScheme.firstIndex(of: "/") else { return nil }
            let host = String(afterScheme[..<slash])
            guard isValidShortLinkHost(host) else { return nil }
            let body = afterScheme[afterScheme.index(after: slash)...]
            guard parseShortLinkBody(body) != nil else { return nil }
            return "smp://" + host
        }
        if link.hasPrefix("popopx:/") {
            let body = link.dropFirst("popopx:/".count)
            guard let parsed = parseShortLinkBody(body),
                  let query = parsed.query,
                  let host = popopxQueryHost(query),
                  isValidShortLinkHost(host)
            else { return nil }
            return "smp://" + host
        }
        return nil
    }

    private static func parseShortLinkBody(
        _ body: Substring
    ) -> (type: Character, key: String, query: String?)? {
        guard let hash = body.firstIndex(of: "#") else { return nil }
        let typePart = body[..<hash]
        guard typePart.count == 1, let type = typePart.first else {
            return nil
        }
        let afterHash = body[body.index(after: hash)...]
        let parts = afterHash.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        let keyPart = parts[0]
        let query = parts.count > 1 ? String(parts[1]) : nil
        if type == shortInvitationType {
            // Core invitation short links are `<linkId>/<key>` (Protocol.hs CSLInvitation); both
            // segments are unpadded base64url and the link id must be non-empty.
            guard let slash = keyPart.firstIndex(of: "/"),
                  slash != keyPart.startIndex,
                  keyPart.index(after: slash) != keyPart.endIndex
            else { return nil }
            let linkId = keyPart[..<slash]
            let key = keyPart[keyPart.index(after: slash)...]
            guard !key.contains("/"),
                  linkId.utf8.allSatisfy(isBase64URLByte),
                  key.utf8.count == shortLinkKeyLength,
                  key.utf8.allSatisfy(isBase64URLByte)
            else { return nil }
            return (type, String(key), query)
        }
        guard shortLinkTypes.contains(type) else { return nil }
        let key = String(keyPart)
        guard key.utf8.count == shortLinkKeyLength,
              key.utf8.allSatisfy(isBase64URLByte)
        else { return nil }
        return (type, key, query)
    }

    private static func popopxQueryHost(_ rawQuery: String) -> String? {
        for pair in rawQuery.split(separator: "&") {
            let parts = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard parts.count == 2, parts[0] == "h" else { continue }
            guard let decoded = String(parts[1]).removingPercentEncoding else { return nil }
            guard let host = decoded.split(separator: ",", maxSplits: 1, omittingEmptySubsequences: false)
                .first.map(String.init) else { return nil }
            return host
        }
        return nil
    }

    private static func isValidShortLinkHost(_ host: String) -> Bool {
        guard !host.isEmpty, host.utf8.count <= 255 else { return false }
        return host.utf8.allSatisfy { byte in
            switch byte {
            case 0x30...0x39, 0x41...0x5A, 0x61...0x7A, 0x2D, 0x2E, 0x3A, 0x5B, 0x5D, 0x5F:
                return true
            default:
                return false
            }
        }
    }

    private static func isBase64URLByte(_ byte: UInt8) -> Bool {
        switch byte {
        case 0x30...0x39, 0x41...0x5A, 0x61...0x7A, 0x2D, 0x5F:
            return true
        default:
            return false
        }
    }

    /// Canonical short-link identity: `<relay>#<key>` with any query stripped. Mirrors the Android
    /// `normalizeShortContactLink` so a beacon minted from a short link with one query still matches
    /// the locally stored link with another. Returns nil for non-short-link values.
    public static func normalizedShortLinkKey(_ rawValue: String) -> String? {
        let value = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let relay = shortLinkRelayAddress(fromContactLink: value),
              let hash = value.firstIndex(of: "#")
        else { return nil }
        let afterHash = value[value.index(after: hash)...]
        let key: Substring = afterHash.firstIndex(of: "?").map { afterHash[..<$0] } ?? afterHash
        guard !key.isEmpty else { return nil }
        return "\(relay)#\(key)"
    }

    /// Whether a stored contact link identifies the relay queue named by a delivery header. Exact
    /// matches on the header key/queue win; otherwise the link is parsed into a header and compared
    /// by relay address + queue id, with short links compared on their normalized key so a short
    /// link whose query differs from the beacon's still matches.
    public static func contactLinkMatchesHeader(
        contactLink rawLink: String,
        header: PopopxMeshSMPDeliveryHeader
    ) -> Bool {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty else { return false }
        let targetKey = header.recipientKey.trimmingCharacters(in: .whitespacesAndNewlines)
        if !targetKey.isEmpty, link == targetKey { return true }
        let targetQueue = header.queueID?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let targetQueue, !targetQueue.isEmpty, link == targetQueue { return true }
        let targetRelay = header.relayAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !targetRelay.isEmpty, let candidate = Self.header(forContactLink: link) else { return false }
        guard candidate.relayAddress.trimmingCharacters(in: .whitespacesAndNewlines) == targetRelay
        else { return false }
        let candidateQueue = candidate.queueID?.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedTargetQueue = (targetQueue?.isEmpty ?? true) ? nil : targetQueue
        if let candidateQueue, let normalizedTargetQueue {
            return candidateQueue == normalizedTargetQueue
        }
        guard candidateQueue == nil, let candidateKey = normalizedShortLinkKey(link) else {
            return false
        }
        for raw in [normalizedTargetQueue, targetKey].compactMap({ $0 }) where !raw.isEmpty {
            if normalizedShortLinkKey(raw) == candidateKey { return true }
        }
        return false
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
    /// Canonical hex mesh fingerprint of the intended recipient, so a bridge with no friend contact
    /// for that recipient can still route the sealed carrier.
    public let recipientMeshFingerprint: String?
    /// The recipient's public SMP delivery route (Contact/Delivery Address) carried in the outer
    /// routing envelope for stranger bridges. Nil on carriers minted by legacy peers.
    public let recipientDeliveryRoute: PopopxMeshSMPDeliveryHeader?
    /// Wire id the sender's main SMP copy was minted under, when the sender already knows it. A
    /// bridge uplift seals the carrier before that id exists, so the usual stamp is the late
    /// `PPXBRG1_BIND:` control frame; a carrier that carries it directly persists both keys too.
    public let sharedMsgId: String?

    enum CodingKeys: String, CodingKey {
        case v
        case messageId = "message_id"
        case packetId = "packet_id"
        case ciphertext
        case recipientMeshFingerprint = "recipient_mesh_fp"
        case recipientDeliveryRoute = "recipient_delivery_route"
        case sharedMsgId = "shared_msg_id"
    }

    public init?(
        messageId: String,
        packetId: String? = nil,
        ciphertext: Data,
        recipientMeshFingerprint: String? = nil,
        recipientDeliveryRoute: PopopxMeshSMPDeliveryHeader? = nil,
        sharedMsgId: String? = nil
    ) {
        let trimmedMessage = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedPacket = (packetId ?? messageId).trimmingCharacters(in: .whitespacesAndNewlines)
        var fingerprint: String?
        if let rawFingerprint = recipientMeshFingerprint {
            guard let canonical = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(rawFingerprint) else {
                return nil
            }
            fingerprint = canonical
        }
        if let recipientDeliveryRoute, !recipientDeliveryRoute.isValid { return nil }
        var validatedShared: String?
        if let rawShared = sharedMsgId {
            guard let valid = PopopxMeshReverseCodec.validMessageId(rawShared) else { return nil }
            validatedShared = valid
        }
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
        self.recipientMeshFingerprint = fingerprint
        self.recipientDeliveryRoute = recipientDeliveryRoute
        self.sharedMsgId = validatedShared
    }

    public init?(envelope: PopopxMeshBridgeEnvelope) {
        self.init(
            messageId: envelope.messageId,
            packetId: envelope.packetId,
            ciphertext: envelope.ciphertext,
            recipientMeshFingerprint: envelope.recipientMeshFingerprint,
            recipientDeliveryRoute: envelope.smpHeader,
            sharedMsgId: envelope.sharedMsgId
        )
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let messageId = try container.decode(String.self, forKey: .messageId)
        let packetId = try container.decodeIfPresent(String.self, forKey: .packetId) ?? messageId
        let ciphertext = try container.decode(Data.self, forKey: .ciphertext)
        let recipientMeshFingerprint = try container.decodeIfPresent(
            String.self,
            forKey: .recipientMeshFingerprint
        )
        let recipientDeliveryRoute = try container.decodeIfPresent(
            PopopxMeshSMPDeliveryHeader.self,
            forKey: .recipientDeliveryRoute
        )
        let sharedMsgId = try container.decodeIfPresent(String.self, forKey: .sharedMsgId)
        guard version == Self.schemaVersion,
              let validated = PopopxMeshBridgeCarrier(
                  messageId: messageId,
                  packetId: packetId,
                  ciphertext: ciphertext,
                  recipientMeshFingerprint: recipientMeshFingerprint,
                  recipientDeliveryRoute: recipientDeliveryRoute,
                  sharedMsgId: sharedMsgId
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

/// End-to-end delivery receipt for a bridge-uplifted message. The remote receiver opens and stores
/// the `PPXBRG1:` carrier, then sends this back through the `reply_beacon` it was handed; the bridge
/// node hands it to the island over Bluetooth. Only the original message id travels, so the frame
/// shares the reverse ack's size cap and JSON conventions.
public struct PopopxMeshBridgeDeliveryAck: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXBRG1_ACK:"
    public static let schemaVersion = 1

    public let v: Int
    public let ackedMessageId: String

    enum CodingKeys: String, CodingKey {
        case v
        case ackedMessageId = "acked_message_id"
    }

    public init?(ackedMessageId: String) {
        guard let message = PopopxMeshReverseCodec.validMessageId(ackedMessageId) else { return nil }
        self.v = Self.schemaVersion
        self.ackedMessageId = message
    }

    private init?(version: Int, ackedMessageId: String) {
        guard version == Self.schemaVersion,
              let validated = PopopxMeshBridgeDeliveryAck(ackedMessageId: ackedMessageId)
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let ackedMessageId = try container.decode(String.self, forKey: .ackedMessageId)
        guard let validated = PopopxMeshBridgeDeliveryAck(
            version: version,
            ackedMessageId: ackedMessageId
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(
                    codingPath: decoder.codingPath,
                    debugDescription: "invalid bridge delivery ack"
                )
            )
        }
        self = validated
    }

    public func encodedText() -> String? {
        guard let data = PopopxMeshReverseCodec.encodeSorted(self) else { return nil }
        let text = Self.wirePrefix + PopopxMeshReverseCodec.base64URL(data)
        guard text.utf8.count <= PopopxMeshReverseLimits.maxAckTextBytes else { return nil }
        return text
    }

    /// Accepts the payload in either wire encoding: canonical unpadded base64url JSON (as
    /// `encodedText` writes it) or a raw UTF-8 JSON object, which starts with `{`.
    public static func parse(_ text: String) -> Result<PopopxMeshBridgeDeliveryAck, PopopxMeshReverseError> {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxAckTextBytes,
              text.hasPrefix(wirePrefix)
        else { return .failure(.invalidAck) }
        let payload = String(text.dropFirst(wirePrefix.count))
        let data: Data
        if payload.hasPrefix("{") {
            data = Data(payload.utf8)
        } else {
            guard let decoded = PopopxMeshReverseCodec.decodeBase64URL(payload) else {
                return .failure(.invalidAck)
            }
            data = decoded
        }
        guard let ack = try? JSONDecoder().decode(PopopxMeshBridgeDeliveryAck.self, from: data) else {
            return .failure(.invalidAck)
        }
        return .success(ack)
    }

    public static func decode(_ text: String) -> PopopxMeshBridgeDeliveryAck? {
        try? parse(text).get()
    }
}

/// Late binding between the router UUID a bridge carrier was sealed under and the wire id the chat
/// core minted for the same message's main SMP copy. The carrier leaves the sender before that wire
/// id exists, so the sender sends this control frame once the SMP ack reports it; the receiver
/// stamps its synthetic ledger entry with both keys so the main copy matches through either id.
public struct PopopxMeshWireBinding: Codable, Hashable, Sendable {
    public static let wirePrefix = "PPXBRG1_BIND:"
    public static let schemaVersion = 1

    public let v: Int
    public let messageId: String
    public let sharedMsgId: String

    enum CodingKeys: String, CodingKey {
        case v
        case messageId = "message_id"
        case sharedMsgId = "shared_msg_id"
    }

    public init?(messageId: String, sharedMsgId: String) {
        guard let message = PopopxMeshReverseCodec.validMessageId(messageId),
              let shared = PopopxMeshReverseCodec.validMessageId(sharedMsgId)
        else { return nil }
        self.v = Self.schemaVersion
        self.messageId = message
        self.sharedMsgId = shared
    }

    private init?(version: Int, messageId: String, sharedMsgId: String) {
        guard version == Self.schemaVersion,
              let validated = PopopxMeshWireBinding(messageId: messageId, sharedMsgId: sharedMsgId)
        else { return nil }
        self = validated
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let version = try container.decodeIfPresent(Int.self, forKey: .v) ?? 0
        let messageId = try container.decode(String.self, forKey: .messageId)
        let sharedMsgId = try container.decode(String.self, forKey: .sharedMsgId)
        guard let validated = PopopxMeshWireBinding(
            version: version,
            messageId: messageId,
            sharedMsgId: sharedMsgId
        ) else {
            throw DecodingError.dataCorrupted(
                DecodingError.Context(
                    codingPath: decoder.codingPath,
                    debugDescription: "invalid wire binding"
                )
            )
        }
        self = validated
    }

    public func encodedText() -> String? {
        guard let data = PopopxMeshReverseCodec.encodeSorted(self) else { return nil }
        let text = Self.wirePrefix + PopopxMeshReverseCodec.base64URL(data)
        guard text.utf8.count <= PopopxMeshReverseLimits.maxAckTextBytes else { return nil }
        return text
    }

    public static func parse(_ text: String) -> Result<PopopxMeshWireBinding, PopopxMeshReverseError> {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxAckTextBytes,
              text.hasPrefix(wirePrefix)
        else { return .failure(.invalidAck) }
        let payload = String(text.dropFirst(wirePrefix.count))
        let data: Data
        if payload.hasPrefix("{") {
            data = Data(payload.utf8)
        } else {
            guard let decoded = PopopxMeshReverseCodec.decodeBase64URL(payload) else {
                return .failure(.invalidAck)
            }
            data = decoded
        }
        guard let binding = try? JSONDecoder().decode(PopopxMeshWireBinding.self, from: data) else {
            return .failure(.invalidAck)
        }
        return .success(binding)
    }

    public static func decode(_ text: String) -> PopopxMeshWireBinding? {
        try? parse(text).get()
    }
}

/// What the remote receiver sends back once it has opened and stored a `PPXBRG1:` carrier: the ack
/// text plus the bridge queue its `reply_beacon` names. Nil when the carrier carried no live beacon,
/// so there is no way home for the receipt.
public struct PopopxMeshBridgeDeliveryReceipt: Hashable, Sendable {
    public let ack: PopopxMeshBridgeDeliveryAck
    public let ackText: String
    public let beacon: PopopxMeshReplyBeacon
    public let deliveryHeader: PopopxMeshSMPDeliveryHeader

    public init?(
        carrier: PopopxMeshBridgeCarrier,
        replyBeacon: PopopxMeshReplyBeacon?,
        now: Date = Date()
    ) {
        guard let replyBeacon,
              replyBeacon.isValid(now: now),
              let header = replyBeacon.deliveryHeader,
              let ack = PopopxMeshBridgeDeliveryAck(ackedMessageId: carrier.messageId),
              let ackText = ack.encodedText()
        else { return nil }
        self.ack = ack
        self.ackText = ackText
        self.beacon = replyBeacon
        self.deliveryHeader = header
    }
}

public enum PopopxMeshBridgeReceiptOutcome: Equatable, Sendable {
    case skippedNoLiveBeacon
    case noRelayContact
    case sendFailed(relayContactId: Int64)
    case sent(relayContactId: Int64, viaFallback: Bool, textBytes: Int)
}

/// The receipt round-trip as a testable seam: resolve the relay contact named by the reply beacon's
/// delivery header, fall back to the inbound relay contact that delivered the carrier (a short-link
/// beacon and a locally stored full link never share a relay address, so header lookup alone cannot
/// find the chat), then send and clean up the temporary SMP rows.
public enum PopopxMeshBridgeReceiptSender {
    public static func send(
        carrier: PopopxMeshBridgeCarrier,
        replyBeacon: PopopxMeshReplyBeacon?,
        fallbackRelayContactId: Int64? = nil,
        now: Date = Date(),
        resolveContactId: @Sendable (PopopxMeshSMPDeliveryHeader) async -> Int64?,
        send: @Sendable (String, Int64) async -> [Int64]?,
        cleanup: @Sendable (Int64, [Int64]) async -> Void
    ) async -> PopopxMeshBridgeReceiptOutcome {
        guard let receipt = PopopxMeshBridgeDeliveryReceipt(
            carrier: carrier,
            replyBeacon: replyBeacon,
            now: now
        ) else {
            PopopxMeshLog.bridge.notice(
                "PPXBRG1_ACK: skipped msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) reason=no_live_reply_beacon"
            )
            return .skippedNoLiveBeacon
        }
        let resolved = await resolveContactId(receipt.deliveryHeader)
        let fallback = fallbackRelayContactId.flatMap { $0 > 0 ? $0 : nil }
        guard let relayContactId = resolved ?? fallback else {
            PopopxMeshLog.bridge.warning(
                "PPXBRG1_ACK: no relay contact msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) beacon=\(receipt.beacon.beaconId.prefix(8), privacy: .public)"
            )
            return .noRelayContact
        }
        let viaFallback = resolved == nil
        guard let sentIds = await send(receipt.ackText, relayContactId) else {
            PopopxMeshLog.bridge.warning(
                "PPXBRG1_ACK: send failed msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) beacon=\(receipt.beacon.beaconId.prefix(8), privacy: .public) contact=\(relayContactId, privacy: .public) fallback=\(viaFallback ? 1 : 0, privacy: .public)"
            )
            return .sendFailed(relayContactId: relayContactId)
        }
        await cleanup(relayContactId, sentIds)
        PopopxMeshLog.bridge.notice(
            "PPXBRG1_ACK: sent acked_msg_uuid=\(receipt.ack.ackedMessageId.prefix(8), privacy: .public) beacon=\(receipt.beacon.beaconId.prefix(8), privacy: .public) contact=\(relayContactId, privacy: .public) text_bytes=\(receipt.ackText.utf8.count, privacy: .public) fallback=\(viaFallback ? 1 : 0, privacy: .public)"
        )
        return .sent(relayContactId: relayContactId, viaFallback: viaFallback, textBytes: receipt.ackText.utf8.count)
    }
}
