//
//  PopopxLinkDeviceWire.swift
//  POPOPX (iOS)
//
//  The phone side of the v1 linking wire (PPX-LINK / PPXSYNC1). The Mac side is the contract and
//  lives on `feat/macos-client` (`apps/multiplatform/desktop/.../pairing/`); the Android port is the
//  reference implementation this file mirrors byte for byte:
//
//  ```text
//  offer:           popopx://link-device?v=1&device=<ed25519-pub-b64url>&did=<short-id>
//                               &token=<one-time-b64url>&name=<mac-name>&lan=<ipv4>&port=<udp>
//                               &sync=<sync-udp>&iat=<ms>&exp=<ms>&sig=<ed25519(token)>
//  phone -> mac:    PPX-LINK 1 <token> <phone-name-b64url>        (UDP, plain text)
//  mac -> phone:    PPX-LINK-ACK 1 <desktop-device-id>            (UDP, to the sender socket)
//  phone <-> mac:   PPXSYNC1 envelopes and PPX-REVOKE on <lan>:<sync>
//  envelope:        PPXSYNC1|<kind>|<id>|urlencoded(k=v&…)
//  history:         HISTORY_SNAPSHOT payload = alg=AES-GCM&iv=<b64url>&data=<b64url sealed JSON>
//  revoke:          PPX-REVOKE 1 <token>            (either side, to the other side's sync port)
//  ```
//
//  Encoding compatibility notes (all measured on the Kotlin side, not guessed):
//  - the query and the envelope payload use `java.net.URLEncoder` semantics: space becomes `+`,
//    the kept set is exactly `A-Za-z0-9 . - * _`, everything else is %XX with upper-case hex;
//  - the history snapshot is AES-GCM under `SHA-256(token)` bytes; the Kotlin side keeps the IV
//    beside the ciphertext (`doFinal` output = ciphertext||tag), so this file stores
//    `ciphertext||tag` in `data` and the 12-byte nonce in `iv`, never CryptoKit's `combined`;
//  - the token is 24 random bytes in unpadded base64url and is single-use; the offer expires
//    five minutes after `iat`. The token never appears in any log line.
//

import Foundation
import CryptoKit

// MARK: - Offer

/// One `popopx://link-device` offer, parsed strictly. `nil` from `parse` means "not a link-device
/// QR" and the caller keeps its normal link handling.
struct PopopxLinkOffer: Equatable {
    /// Unpadded base64url token; validated to decode to at least 16 bytes.
    let token: String
    /// LAN IPv4 address the Mac is listening on, as printed in the QR.
    let lanAddress: String
    /// UDP port the Mac is listening on for the handshake.
    let port: Int
    /// Wall-clock expiry in epoch milliseconds (`exp`).
    let expiresAtMs: Int64
    /// Human Mac name (`name`), form-decoded; nil when absent or blank.
    let macName: String?
    /// Short desktop id (`did`), shown as the device row; nil when absent.
    let deviceId: String?
    /// The exact scanned URI, kept for diagnostics/tests.
    let rawUri: String
    /// `sync=` UDP port that carries PPXSYNC1 envelopes after linking; nil on a v1 offer without it.
    let syncPort: Int?

    func isLive(nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> Bool {
        nowMs < expiresAtMs
    }

    /// `lan:port`, the exact destination the handshake datagram goes to.
    var endpoint: String { "\(lanAddress):\(port)" }

    private static let fieldNames: Set<String> = ["v", "device", "did", "token", "name", "lan", "port", "sync", "iat", "exp", "sig"]
    private static let tokenPattern = try! NSRegularExpression(pattern: "^[A-Za-z0-9_-]+$")
    private static let maxMacNameChars = 60
    private static let maxDeviceIdChars = 64

    static func parse(from: String) -> PopopxLinkOffer? {
        let text = from.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.hasPrefix("popopx://link-device") else { return nil }
        guard let components = URLComponents(string: text),
              components.scheme == "popopx", components.host == "link-device",
              let rawQuery = components.percentEncodedQuery else { return nil }

        // The Kotlin parser reads raw pairs and form-decodes per field; URLComponents would decode
        // the query items for us with different rules (`+` survives), so the raw query is split here.
        var fields: [String: String] = [:]
        for pair in rawQuery.split(separator: "&", omittingEmptySubsequences: false) {
            guard let separator = pair.firstIndex(of: "=") else { continue }
            let key = String(pair[pair.startIndex..<separator])
            guard fieldNames.contains(key) else { continue }
            fields[key] = String(pair[pair.index(after: separator)...])
        }
        guard fields["v"] == "1" else { return nil }

        guard let token = fields["token"], token.count >= 16,
              let tokenData = Data(popopxBase64URL: token), tokenData.count >= 16,
              tokenPattern.firstMatch(in: token, range: NSRange(location: 0, length: token.utf16.count)) != nil
        else { return nil }

        guard let rawLan = fields["lan"], let lan = formDecode(rawLan), isIPv4(lan) else { return nil }
        guard let rawPort = fields["port"], let port = Int(rawPort), (1...65535).contains(port) else { return nil }
        guard let rawExp = fields["exp"], let expires = Int64(rawExp), expires > 0 else { return nil }

        // Strict when present: a half-parsed sync port must not silently fall back to the handshake
        // port, which carries no sync listener on the Mac.
        let syncPort: Int?
        if let rawSync = fields["sync"] {
            guard let parsed = Int(rawSync), (1...65535).contains(parsed) else { return nil }
            syncPort = parsed
        } else {
            syncPort = nil
        }

        let name = fields["name"].flatMap(formDecode).map { raw in
            String(raw.split(whereSeparator: \.isWhitespace).joined(separator: " ").prefix(maxMacNameChars))
        }.flatMap { $0.isEmpty ? nil : $0 }
        let did = fields["did"].flatMap(formDecode).map {
            String($0.trimmingCharacters(in: .whitespacesAndNewlines).prefix(maxDeviceIdChars))
        }.flatMap { $0.isEmpty ? nil : $0 }

        return PopopxLinkOffer(
            token: token, lanAddress: lan, port: port, expiresAtMs: expires,
            macName: name, deviceId: did, rawUri: text, syncPort: syncPort
        )
    }

    private static func isIPv4(_ text: String) -> Bool {
        let parts = text.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        return parts.allSatisfy { part in
            !part.isEmpty && part.count <= 3 && part.allSatisfy(\.isASCII) &&
                part.allSatisfy(\.isNumber) && (Int(part) ?? 256) <= 255
        }
    }
}

/// The `PPX-LINK 1 <token> <phone-name-b64url>` datagram, exactly as the Mac's parser splits it.
func popopxLinkDatagram(offer: PopopxLinkOffer, phoneName: String?) -> String {
    let collapsed = phoneName.map { name in
        String(name.split(whereSeparator: \.isWhitespace).joined(separator: " ").prefix(64))
    }.flatMap { $0.isEmpty ? nil : $0 } ?? "POPOPX iPhone"
    let encoded = Data(collapsed.utf8).popopxBase64URL
    return "PPX-LINK 1 \(offer.token) \(encoded)"
}

// MARK: - Acknowledgement

/// The Mac's receipt to a link request: `PPX-LINK-ACK 1 <desktop-device-id>`, sent to the socket
/// the handshake came from. This line — not "the datagram left the phone" — is what makes an
/// authorization real, so the card waits for it before reporting success.
struct PopopxLinkAck: Equatable {
    let deviceId: String?

    static func parse(_ text: String) -> PopopxLinkAck? {
        let parts = text.split(separator: " ", omittingEmptySubsequences: true)
        guard parts.count >= 2, parts[0] == "PPX-LINK-ACK", parts[1] == "1" else { return nil }
        let deviceId = parts.count > 2 ? String(parts[2]) : nil
        if let deviceId, deviceId.count > 64 { return nil }
        return PopopxLinkAck(deviceId: deviceId)
    }

    /// The offer's `did` names the one desktop the user scanned; a receipt carrying any other id
    /// is not this link's. An old offer without `did` leaves the single-use token as the only
    /// guard, so any v1 ACK to that socket counts.
    func matches(expectedDeviceId: String?) -> Bool {
        guard let expected = expectedDeviceId, !expected.isEmpty else { return true }
        return deviceId == expected
    }
}

// MARK: - PPXSYNC1 envelope

enum PopopxSyncKind: String, CaseIterable {
    case contactsSnapshot = "CONTACTS_SNAPSHOT"
    case groupsSnapshot = "GROUPS_SNAPSHOT"
    case channelsSnapshot = "CHANNELS_SNAPSHOT"
    case serviceAccountsSnapshot = "SERVICE_ACCOUNTS_SNAPSHOT"
    /// Phone identity (display name / full name / bio / avatar); the Mac's
    /// `PhoneProfileSnapshot.fromPayload` reads exactly those four keys and applies the frame on
    /// the live path, so it is sent at authorization time and whenever the profile changes.
    case profileSnapshot = "PROFILE_SNAPSHOT"
    case message = "MESSAGE"
    case readReceipt = "READ_RECEIPT"
    case recall = "RECALL"
    case historySnapshot = "HISTORY_SNAPSHOT"
    /// Phone → desktop entitlement state (badge phase / tier / expiry / remaining days / credits),
    /// sealed under the pairing token like the history snapshot. A kind the original nine-kind
    /// table does not carry: a desktop that predates it decodes the kind string and ignores the
    /// envelope.
    case entitlementSnapshot = "ENTITLEMENT_SNAPSHOT"
    /// Phone → desktop gift-voucher holdings/redemptions with a timestamp watermark, sealed under
    /// the pairing token. No `GIFT_CARDS_SNAPSHOT` exists on the Mac yet, so a desktop that
    /// predates it rejects the datagram wholesale; the phone treats it as fire-and-forget.
    case giftCardsSnapshot = "GIFT_CARDS_SNAPSHOT"
    /// One signed Channels/Tips artifact (`json` = `channels.json` or `manifest.json` text). The signature inside
    /// the payload is the creator's Ed25519 — this frame is only a carrier, and a Mac that
    /// predates the kind ignores it without affecting the other snapshots.
    case channelManifest = "CHANNEL_MANIFEST"
    case revoke = "REVOKE"
}

struct PopopxSyncEnvelope: Equatable {
    let kind: PopopxSyncKind
    let id: String
    /// Insertion-ordered pairs: the encode order decides the datagram bytes, so a plain Dictionary
    /// (whose order varies per process) is not an acceptable carrier.
    let payload: [(key: String, value: String)]

    init(kind: PopopxSyncKind, id: String, payload: [(key: String, value: String)]) {
        self.kind = kind
        self.id = id
        self.payload = payload
    }

    func value(_ key: String) -> String? { payload.first { $0.key == key }?.value }

    /// Hand-written: tuples do not conform to `Equatable`, so the compiler cannot synthesize this.
    static func == (lhs: PopopxSyncEnvelope, rhs: PopopxSyncEnvelope) -> Bool {
        lhs.kind == rhs.kind && lhs.id == rhs.id && lhs.payload.count == rhs.payload.count
            && zip(lhs.payload, rhs.payload).allSatisfy { $0.key == $1.key && $0.value == $1.value }
    }
}

enum PopopxSyncWire {
    static let maxDatagram = 65_507

    static func encode(_ envelope: PopopxSyncEnvelope) -> String {
        let body = envelope.payload.map { "\(formEncode($0.key))=\(formEncode($0.value))" }.joined(separator: "&")
        return "PPXSYNC1|\(envelope.kind.rawValue)|\(formEncode(envelope.id))|\(body)"
    }

    static func decode(_ text: String) -> PopopxSyncEnvelope? {
        let parts = text.split(separator: "|", maxSplits: 3, omittingEmptySubsequences: false)
        guard parts.count == 4, parts[0] == "PPXSYNC1",
              let kind = PopopxSyncKind(rawValue: String(parts[1])),
              let id = formDecode(String(parts[2])) else { return nil }
        var payload: [(key: String, value: String)] = []
        for pair in parts[3].split(separator: "&", omittingEmptySubsequences: true) {
            let kv = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard kv.count == 2, let key = formDecode(String(kv[0])), let value = formDecode(String(kv[1])) else { continue }
            payload.append((key, value))
        }
        return PopopxSyncEnvelope(kind: kind, id: id, payload: payload)
    }
}

// MARK: - History snapshot crypto

enum PopopxSyncCrypto {
    /// HKDF-lite, the exact Kotlin rule: SHA-256 of the single-use pairing token, raw bytes as key.
    static func snapshotKey(token: String) -> SymmetricKey {
        SymmetricKey(data: Data(SHA256.hash(data: Data(token.utf8))))
    }

    /// AES-GCM, `ciphertext||tag` + 12-byte nonce — the layout `java.crypto` `doFinal` produces.
    static func sealSnapshot(_ plain: Data, token: String) -> (data: Data, iv: Data)? {
        guard let sealed = try? AES.GCM.seal(plain, using: snapshotKey(token: token)) else { return nil }
        return (sealed.ciphertext + sealed.tag, Data(sealed.nonce))
    }

    static func openSnapshot(data: Data, iv: Data, token: String) -> Data? {
        guard data.count > 16, iv.count == 12,
              let box = try? AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: iv),
                                               ciphertext: data.prefix(data.count - 16),
                                               tag: data.suffix(16)),
              let plain = try? AES.GCM.open(box, using: snapshotKey(token: token))
        else { return nil }
        return plain
    }
}

// MARK: - application/x-www-form-urlencoded, Java flavour

/// `URLEncoder.encode(s, "UTF-8")`: space becomes `+`, the kept set is `A-Z a-z 0-9 . - * _`,
/// everything else percent-encoded with upper-case hex. The allowed set is spelled out in ASCII on
/// purpose: `CharacterSet.alphanumerics` is Unicode-aware, so it would let CJK text through unescaped
/// while Java escapes every byte of it — a silent mismatch on exactly the messages this sync carries.
func formEncode(_ text: String) -> String {
    let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.-*_")
    let encoded = text.addingPercentEncoding(withAllowedCharacters: allowed) ?? text
    return encoded.replacingOccurrences(of: "%20", with: "+")
}

/// `URLDecoder.decode(s, "UTF-8")`: `+` becomes space, then percent-decoding; nil on malformed
/// percent escapes (the Kotlin call sites treat a decode failure as "field unusable").
func formDecode(_ raw: String) -> String? {
    raw.replacingOccurrences(of: "+", with: " ").removingPercentEncoding
}
