//
//  PopopxPECSWire.swift
//  POPOPX (iOS)
//
//  PECS v1.0 on the phone side of the pairing table. The embedded SDK
//  (`popopx-embedded`, MIT) owns the C wire — Noise XX sessions, binary
//  credentials, D2D routing. This file owns the artifacts a *phone* hands to a
//  device when the owner approves it, and they are the JSON layer documented in
//  `popopx-embedded-web` and executable in its `ProvisioningDemo`:
//
//  - `popopx://device-pair?...` (and its `popopx://pair` alias) — the pairing
//    QR a device shows. Public keys and a nonce only; no secrets.
//  - `POPOPX_AUTHORIZATION` — the 11-field grant, canonicalized per RFC 8785
//    JCS, signed with the owner's Ed25519 key and carried as pretty JSON with
//    a trailing `signature` field. Verification on the device is a pure
//    function: owner signature + subject/key binding + CRL epoch.
//  - `POPOPX_CRL` — the revocation envelope: a 5-field signed body (v, type,
//    epoch, issued_at, entries) plus `owner_public_key` and `signature`. A
//    newer epoch wins; an epoch is never rolled back.
//  - A PECS D2D CONTROL frame (34-byte header, flags = 0) that carries either
//    artifact over UDP for the LAN hand-off. The payload is the compact
//    canonical JSON; secrecy is not needed because both artifacts are public
//    signed statements — authenticity rides on the Ed25519 signature.
//
//  One deliberate deviation from the demo page: the demo mints the device
//  keypair in the browser. Here the keypair stays on the device; the phone only
//  ever sees the public key from the QR, exactly as the PECS provisioning
//  sequence prescribes.
//

import CryptoKit
import Foundation
import Network

// MARK: - Constants

enum PopopxPECS {
    static let pairingScheme = "popopx"
    /// `device-pair` is the form this app issues and documents; `pair` is the
    /// alias used by the embedded-web docs and demo, accepted for interop.
    static let pairingHosts: Set<String> = ["device-pair", "pair"]

    // The scope vocabulary the authorization sheet offers. These are the
    // tokens that ride the grant's `scopes` array verbatim.
    static let scopeSensorRead = "sensor.read"
    static let scopeGPIOControl = "gpio.control"
    static let scopeD2DRelay = "d2d.relay"
    static let scopeOTAVerify = "ota.verify"
    static let allScopes = [scopeSensorRead, scopeGPIOControl, scopeD2DRelay, scopeOTAVerify]

    /// The app-side convention for the PECS LAN hand-off port. A pairing QR may
    /// override it with `&port=`.
    static let lanDefaultPort = 47474

    /// PECS §7: `PECS_MAX_FRAME_SIZE` (1024) bounds a whole frame; the payload
    /// cap is 1024 - 34.
    static let d2dHeaderSize = 34
    static let maxFrameSize = 1024
    static let maxPayloadSize = maxFrameSize - d2dHeaderSize

    /// Recommended initial TTL ceiling from PECS §11.
    static let defaultTTL: UInt8 = 8
}

// MARK: - Small helpers

extension Data {
    /// Lowercase hex, the shape `key_sha256` and fingerprints use.
    var popopxPECSHex: String { map { String(format: "%02x", $0) }.joined() }

    /// Strict hex decode: an odd length or any non-hex character yields nil
    /// (an offer nonce is typed back by a person as often as it is scanned).
    init?(popopxPECSHex string: String) {
        guard string.count % 2 == 0, !string.isEmpty else { return nil }
        var bytes = Data(capacity: string.count / 2)
        var index = string.startIndex
        while index < string.endIndex {
            let next = string.index(index, offsetBy: 2)
            guard let byte = UInt8(string[index..<next], radix: 16) else { return nil }
            bytes.append(byte)
            index = next
        }
        self = bytes
    }
}

private func popopxPECSAppendLE64(_ value: UInt64, to data: inout Data) {
    var little = value.littleEndian
    withUnsafeBytes(of: &little) { data.append(contentsOf: $0) }
}

// MARK: - Challenge binding (PECS v1.2.1)

/// The phone-side twin of the embedded SDK's `popopx_pair_binding`, computed
/// exactly as `core/pairing.c` does so a device and this app agree byte for
/// byte:
///
/// ```
/// pairing_id       = SHA-256( label32("POPOPX-PECS-PAIR-v1")        ||
///                             0xB8 || peer_pub[32] || nonce[16] || i64le(not_after) )
/// offer_nonce_hash = SHA-256( label32("POPOPX-PECS-PAIR-NONCE-v1")   || nonce[16] )
/// ```
///
/// The two digests ride the signed grant, so a captured old offer cannot be
/// replayed onto a no-RTC device across a reboot: the device compares the
/// grant's binding against its *live* offer, and this app keeps a consumed
/// ring so it never signs the same challenge twice either.
struct PopopxPECSChallengeBinding: Equatable, Sendable {
    static let pairLabel = "POPOPX-PECS-PAIR-v1"
    static let nonceLabel = "POPOPX-PECS-PAIR-NONCE-v1"
    static let offerMagic: UInt8 = 0xB8
    static let nonceByteCount = 16

    let pairingID: Data
    let offerNonceHash: Data

    var pairingIDHex: String { pairingID.popopxPECSHex }
    var offerNonceHashHex: String { offerNonceHash.popopxPECSHex }

    /// nil when the offer's nonce is not the 16-byte one-time challenge that
    /// v1.2.1 binds (a legacy QR may carry any hex string; that grant then
    /// keeps the v1 11-field body).
    init?(publicKey: Data, nonce: Data, notAfter: Int64 = 0) {
        guard publicKey.count == 32, nonce.count == Self.nonceByteCount else { return nil }
        var pairDomain = Data(capacity: 32 + 1 + 32 + 16 + 8)
        pairDomain.append(Self.label32(Self.pairLabel))
        pairDomain.append(Self.offerMagic)
        pairDomain.append(publicKey)
        pairDomain.append(nonce)
        popopxPECSAppendLE64(UInt64(bitPattern: notAfter), to: &pairDomain)
        self.pairingID = Data(SHA256.hash(data: pairDomain))

        var nonceDomain = Data(capacity: 32 + 16)
        nonceDomain.append(Self.label32(Self.nonceLabel))
        nonceDomain.append(nonce)
        self.offerNonceHash = Data(SHA256.hash(data: nonceDomain))
    }

    /// The C SDK zero-pads a label into a 32-byte field (`memset(msg, 0, 32)`).
    static func label32(_ label: String) -> Data {
        var out = Data(repeating: 0, count: 32)
        let bytes = Data(label.utf8).prefix(32)
        out.replaceSubrange(0..<bytes.count, with: bytes)
        return out
    }
}

// MARK: - RFC 8785 JCS

/// JSON canonicalization for the artifacts this file signs. The subset is the
/// one the grant/CRL schema needs — strings, integers, null, arrays and
/// objects — and it follows ECMAScript `JSON.stringify` exactly where JCS
/// defers to it: object keys sort by UTF-16 code units, no whitespace, and the
/// same minimal string escapes (`\"`, `\\`, `\b`, `\t`, `\n`, `\f`, `\r`,
/// `\u00xx` for the remaining C0 controls; everything else is raw UTF-8).
enum PopopxPECSJSON {
    indirect enum Value {
        case string(String)
        case int(Int64)
        case null
        case array([Value])
        case object([(String, Value)])
    }

    /// Deliberately not `sorted()`: RFC 8785 orders by UTF-16 code units, and
    /// `String`'s default comparison is not defined that way.
    static func canonical(_ value: Value) -> String {
        switch value {
        case .string(let string):
            return escaped(string)
        case .int(let number):
            return String(number)
        case .null:
            return "null"
        case .array(let items):
            return "[" + items.map(canonical).joined(separator: ",") + "]"
        case .object(let pairs):
            let sorted = pairs.sorted { $0.0.utf16.lexicographicallyPrecedes($1.0.utf16) }
            let body = sorted.map { escaped($0.0) + ":" + canonical($0.1) }.joined(separator: ",")
            return "{" + body + "}"
        }
    }

    /// `JSON.stringify(value, null, 2)` shape: the copyable grant token and the
    /// CRL envelope are meant to be read and pasted by people, so they keep
    /// the demo's key order and its two-space layout, while the signature is
    /// still computed over the canonical body alone.
    static func pretty(_ value: Value, indent: Int = 0) -> String {
        let pad = String(repeating: " ", count: indent)
        let childPad = String(repeating: " ", count: indent + 2)
        switch value {
        case .string(let string):
            return escaped(string)
        case .int(let number):
            return String(number)
        case .null:
            return "null"
        case .array(let items):
            guard !items.isEmpty else { return "[]" }
            let body = items.map { childPad + pretty($0, indent: indent + 2) }.joined(separator: ",\n")
            return "[\n" + body + "\n" + pad + "]"
        case .object(let pairs):
            guard !pairs.isEmpty else { return "{}" }
            let body = pairs.map {
                childPad + escaped($0.0) + ": " + pretty($0.1, indent: indent + 2)
            }.joined(separator: ",\n")
            return "{\n" + body + "\n" + pad + "}"
        }
    }

    static func escaped(_ string: String) -> String {
        var out = "\""
        for scalar in string.unicodeScalars {
            switch scalar {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\u{08}": out += "\\b"
            case "\u{09}": out += "\\t"
            case "\u{0A}": out += "\\n"
            case "\u{0C}": out += "\\f"
            case "\u{0D}": out += "\\r"
            default:
                if scalar.value < 0x20 {
                    out += String(format: "\\u%04x", scalar.value)
                } else {
                    out.unicodeScalars.append(scalar)
                }
            }
        }
        return out + "\""
    }

    /// Append one trailing field to an object value (the `signature` slots).
    static func appending(_ pairs: [(String, Value)], _ key: String, _ value: Value) -> Value {
        .object(pairs + [(key, value)])
    }
}

// MARK: - Clock

enum PopopxPECSClock {
    private static let fractional: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter
    }()

    private static let plain: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter
    }()

    /// `2026-12-06T08:14:03.123Z` — the shape `Date.prototype.toISOString()` and
    /// therefore the demo's `issued_at` uses.
    static func iso(_ date: Date) -> String { fractional.string(from: date) }

    /// Accepts the fractional form this app writes and the second-precision
    /// form the PECS docs print.
    static func date(fromISO string: String) -> Date? {
        fractional.date(from: string) ?? plain.date(from: string)
    }
}

// MARK: - Device ID

/// `POPX-XXXX-XXXX-XXXX-XXXX`, Crockford base32 of the first 16 characters of
/// SHA-256(public key) — the identifier the PECS provisioning pages define.
enum PopopxPECSDeviceID {
    static let alphabet = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")

    static func make(publicKey: Data) -> String {
        let digest = Data(SHA256.hash(data: publicKey))
        var buffer: UInt32 = 0
        var bitCount = 0
        var out = ""
        outer: for byte in digest {
            buffer = (buffer << 8) | UInt32(byte)
            bitCount += 8
            while bitCount >= 5 {
                bitCount -= 5
                out.append(alphabet[Int((buffer >> UInt32(bitCount)) & 31)])
                buffer &= (1 << UInt32(bitCount)) - 1
            }
            if out.count >= 16 { break outer }
        }
        let groups = stride(from: 0, to: 16, by: 4).map { offset -> String in
            let start = out.index(out.startIndex, offsetBy: offset)
            let end = out.index(start, offsetBy: 4)
            return String(out[start..<end])
        }
        return "POPX-" + groups.joined(separator: "-")
    }

    /// Case-insensitive on the body (normalized to uppercase); the shape itself
    /// is strict — four Crockford groups under the `POPX` prefix.
    static func isValid(_ string: String) -> Bool {
        let parts = string.uppercased().split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 5, parts[0] == "POPX" else { return false }
        return parts[1...].allSatisfy { group in
            group.count == 4 && group.allSatisfy { alphabet.contains($0) }
        }
    }

    static func normalized(_ string: String) -> String { string.uppercased() }
}

// MARK: - Pairing request

/// One pairing request, from either the v0.3 binary offer
/// (`PopopxPECSOffer`) or the legacy query-code format
/// (`init?(legacyText:)`). The legacy initializer is isolated on purpose: the
/// binary offer never degrades into it, and a `pk`/`n` code is never
/// reinterpreted as a `d=` payload.
struct PopopxPECSPairRequest: Identifiable, Equatable, Sendable {
    let deviceID: String
    let publicKey: Data
    let x25519Key: Data?
    let nonce: String
    /// The signed `not_after` of a v0.3 offer, 0 for legacy codes. It feeds
    /// the challenge binding, so it must travel with the request.
    let notAfter: Int64
    let transports: [String]
    let name: String?
    let chip: String?
    let lanAddress: String?
    let lanPort: Int?
    let raw: String

    var id: String { deviceID }

    var publicKeyBase64URL: String { publicKey.popopxBase64URL }

    var endpoint: String? {
        guard let lanAddress, let lanPort else { return nil }
        return "\(lanAddress):\(lanPort)"
    }

    /// The one-time challenge when the offer carries the 16-byte v1.2.1
    /// nonce; nil for legacy codes (shorter or longer hex strings), whose
    /// grants keep the 11-field body.
    var challengeBinding: PopopxPECSChallengeBinding? {
        guard nonce.count == PopopxPECSChallengeBinding.nonceByteCount * 2,
              let bytes = Data(popopxPECSHex: nonce)
        else { return nil }
        return PopopxPECSChallengeBinding(publicKey: publicKey, nonce: bytes, notAfter: notAfter)
    }

    private static let allowedKeys: Set<String> = [
        "v", "id", "pk", "x", "n", "caps", "name", "chip", "lan", "port"
    ]

    /// The production constructor: every invariant already held by a parsed
    /// `PopopxPECSOffer` (121-byte record verified by the shared C core).
    init(offer: PopopxPECSOffer, transports: [String] = ["ble"]) {
        self.deviceID = offer.derivedDeviceID
        self.publicKey = offer.peerPublicKey
        self.x25519Key = nil
        self.nonce = offer.nonce.popopxPECSHex
        self.notAfter = offer.notAfter
        self.transports = transports
        self.name = nil
        self.chip = nil
        self.lanAddress = nil
        self.lanPort = nil
        self.raw = offer.rawURI
    }

    /// The pre-v0.3 `?v=1&pk=…&n=…` code. Kept for devices in the field; no
    /// path turns a binary offer into this format or vice versa.
    init?(legacyText: String) {
        let trimmed = legacyText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count <= 4096,
              let components = URLComponents(string: trimmed),
              components.scheme?.lowercased() == PopopxPECS.pairingScheme,
              let host = components.host?.lowercased(),
              PopopxPECS.pairingHosts.contains(host),
              components.user == nil, components.password == nil,
              components.path.isEmpty || components.path == "/",
              components.fragment == nil,
              let query = components.percentEncodedQuery
        else { return nil }

        var fields: [String: String] = [:]
        for pair in query.split(separator: "&", omittingEmptySubsequences: true) {
            let parts = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard parts.count == 2, !parts[0].isEmpty,
                  let key = String(parts[0]).removingPercentEncoding,
                  let value = String(parts[1]).removingPercentEncoding,
                  Self.allowedKeys.contains(key),
                  fields[key] == nil
            else { return nil }
            fields[key] = value
        }

        guard fields["v"] == "1",
              let rawPublicKey = fields["pk"],
              let publicKey = Self.decodeKey(rawPublicKey, prefixes: ["ed25519:"]),
              publicKey.count == 32,
              let nonce = fields["n"],
              Self.isValidNonce(nonce)
        else { return nil }

        var x25519Key: Data?
        if let rawX = fields["x"] {
            guard let decoded = Self.decodeKey(rawX, prefixes: ["x25519:"]), decoded.count == 32 else {
                return nil
            }
            x25519Key = decoded
        }

        // The QR's own id wins when present (the device generated it next to
        // the key); the derived fallback keeps older codes without `id` usable.
        let deviceID: String
        if let rawID = fields["id"], !rawID.isEmpty {
            guard PopopxPECSDeviceID.isValid(rawID) else { return nil }
            deviceID = PopopxPECSDeviceID.normalized(rawID)
        } else {
            deviceID = PopopxPECSDeviceID.make(publicKey: publicKey)
        }

        var transports: [String] = []
        if let caps = fields["caps"], !caps.isEmpty {
            for token in caps.split(separator: ",", omittingEmptySubsequences: true) {
                guard token.count <= 24,
                      token.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "_" || $0 == "-") })
                else { return nil }
                let lower = token.lowercased()
                if !transports.contains(lower) { transports.append(lower) }
            }
            guard transports.count <= 8 else { return nil }
        }

        let name = fields["name"].flatMap { Self.cleanLabel($0, limit: 64) }
        let chip = fields["chip"].flatMap { Self.cleanLabel($0, limit: 32) }

        var lanAddress: String?
        var lanPort: Int?
        if let lan = fields["lan"], !lan.isEmpty {
            let allowed = lan.allSatisfy { $0.isASCII && !$0.isWhitespace && !$0.isNewline }
            guard allowed, lan.count <= 64 else { return nil }
            lanAddress = lan
            if let rawPort = fields["port"] {
                guard let port = Int(rawPort), (1...65535).contains(port) else { return nil }
                lanPort = port
            } else {
                lanPort = PopopxPECS.lanDefaultPort
            }
        } else if fields["port"] != nil {
            // A port without a host names nothing.
            return nil
        }

        // Strategy 2 gate: structure first, then the shared-core eligibility
        // verdict. A key the C core rejects never becomes a pairing request,
        // so no offer path (QR, deep link, GATT read, LAN) can carry it past
        // this point.
        guard PopopxPECSIdentityGate.isEligible(publicKey) else { return nil }

        self.deviceID = deviceID
        self.publicKey = publicKey
        self.x25519Key = x25519Key
        self.nonce = nonce.lowercased()
        self.notAfter = 0
        self.transports = transports
        self.name = name
        self.chip = chip
        self.lanAddress = lanAddress
        self.lanPort = lanPort
        self.raw = trimmed
    }

    private static func decodeKey(_ raw: String, prefixes: [String]) -> Data? {
        var body = raw
        for prefix in prefixes where body.lowercased().hasPrefix(prefix) {
            body = String(body.dropFirst(prefix.count))
        }
        return Data(popopxBase64URL: body)
    }

    private static func isValidNonce(_ nonce: String) -> Bool {
        guard (1...128).contains(nonce.count) else { return false }
        return nonce.allSatisfy { $0.isHexDigit }
    }

    private static func cleanLabel(_ value: String, limit: Int) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count <= limit else { return nil }
        return trimmed
    }
}

// MARK: - Owner identity

/// The phone's long-lived Ed25519 key — the `popx:owner:*` half of every grant
/// and CRL. The seed lives in the Keychain (`popopx.pecs`, its own service so
/// the commerce and mesh namespaces stay untouched) and is re-parsed on every
/// sign; key material never sits in a static variable.
enum PopopxPECSKeychain {
    static let service = "popopx.pecs"
    static let ownerSeedAccount = "owner.seed"

    private static var accessGroup: String? { PopopxCommerceKeychain.accessGroup }

    static func read(_ account: String) -> Data? {
        var query = lookupQuery(account)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data
        else { return nil }
        return data
    }

    @discardableResult
    static func write(_ data: Data, account: String) -> Bool {
        if SecItemUpdate(lookupQuery(account) as CFDictionary, [kSecValueData as String: data] as CFDictionary) == errSecSuccess {
            return true
        }
        var add = lookupQuery(account)
        add[kSecValueData as String] = data
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    @discardableResult
    static func remove(account: String) -> Bool {
        let status = SecItemDelete(lookupQuery(account) as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }

    private static func lookupQuery(_ account: String) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        #if os(iOS) && !targetEnvironment(simulator)
        query[kSecAttrAccessGroup as String] = accessGroup
        #endif
        return query
    }
}

struct PopopxPECSOwnerIdentity {
    static let keyByteCount = 32
    static let signatureByteCount = 64

    let seed: Data
    let publicKey: Data

    init?(seed: Data) {
        guard seed.count == Self.keyByteCount,
              let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: seed)
        else { return nil }
        self.seed = seed
        self.publicKey = key.publicKey.rawRepresentation
    }

    init(key: Curve25519.Signing.PrivateKey) {
        self.seed = key.rawRepresentation
        self.publicKey = key.publicKey.rawRepresentation
    }

    var publicKeyBase64URL: String { publicKey.popopxBase64URL }

    /// `popx:owner:<8 lowercase hex of SHA-256(public key)>` — the issuer label
    /// the grant carries. Deterministic, so re-scans of the same phone produce
    /// the same issuer without any stored label.
    var issuer: String {
        "popx:owner:" + Data(SHA256.hash(data: publicKey)).prefix(4).popopxPECSHex
    }

    func sign(_ data: Data) -> Data? {
        guard let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: seed) else { return nil }
        return try? key.signature(for: data)
    }

    static func verify(_ signature: Data, for data: Data, publicKey: Data) -> Bool {
        guard signature.count == signatureByteCount,
              publicKey.count == keyByteCount,
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: publicKey)
        else { return false }
        return key.isValidSignature(signature, for: data)
    }

    /// Cold-start invariant, same as the mesh group identity: a key that cannot
    /// be re-read from the Keychain would silently rotate the owner identity
    /// and orphan every grant this phone ever signed.
    ///
    /// Returns nil when the shared core rejects the key (existing seed) or a
    /// freshly generated one; an ineligible identity must never sign, and an
    /// ineligible fresh key is never written to the Keychain.
    static func loadOrMake() -> PopopxPECSOwnerIdentity? {
        if let stored = PopopxPECSKeychain.read(PopopxPECSKeychain.ownerSeedAccount),
           let restored = PopopxPECSOwnerIdentity(seed: stored) {
            guard PopopxPECSIdentityGate.isEligible(restored.publicKey) else { return nil }
            return restored
        }
        let fresh = PopopxPECSOwnerIdentity(key: Curve25519.Signing.PrivateKey())
        guard PopopxPECSIdentityGate.isEligible(fresh.publicKey) else { return nil }
        PopopxPECSKeychain.write(fresh.seed, account: PopopxPECSKeychain.ownerSeedAccount)
        return fresh
    }
}

// MARK: - Grant

/// The `POPOPX_AUTHORIZATION` body. Field-for-field the documented grant:
/// 11 members, canonicalized with `PopopxPECSJSON.canonical`, signed by the
/// owner key, and emitted as pretty JSON with `signature` appended.
struct PopopxPECSGrant {
    static let type = "POPOPX_AUTHORIZATION"
    static let version: Int64 = 1

    let issuer: String
    let subject: String
    let devicePublicKey: String
    let scopes: [String]
    let transports: [String]
    let issuedAt: Date
    /// nil = never expires; rides the body as JSON `null`.
    let expiresAt: Date?
    let crlEpoch: Int
    let nonce: String
    /// PECS v1.2.1 challenge binding. nil keeps the v1 11-field body (legacy
    /// offers); when present the body gains `pairing_id` and
    /// `offer_nonce_hash`, both inside the signature.
    var binding: PopopxPECSChallengeBinding? = nil

    func bodyValue() -> PopopxPECSJSON.Value {
        var pairs: [(String, PopopxPECSJSON.Value)] = [
            ("v", .int(Self.version)),
            ("type", .string(Self.type)),
            ("issuer", .string(issuer)),
            ("subject", .string(subject)),
            ("device_public_key", .string(devicePublicKey)),
            ("scopes", .array(scopes.map { .string($0) })),
            ("transports", .array(transports.map { .string($0) })),
            ("issued_at", .string(PopopxPECSClock.iso(issuedAt))),
            ("expires_at", expiresAt.map { .string(PopopxPECSClock.iso($0)) } ?? .null),
            ("crl_epoch", .int(Int64(crlEpoch))),
            ("nonce", .string(nonce))
        ]
        if let binding {
            pairs.append(("pairing_id", .string(binding.pairingIDHex)))
            pairs.append(("offer_nonce_hash", .string(binding.offerNonceHashHex)))
        }
        return .object(pairs)
    }

    func canonicalBody() -> Data {
        Data(PopopxPECSJSON.canonical(bodyValue()).utf8)
    }

    /// The copyable credential: pretty JSON, body order then `signature`.
    func token(signature: Data) -> String {
        guard case .object(let pairs) = bodyValue() else { return "" }
        return PopopxPECSJSON.pretty(
            PopopxPECSJSON.appending(pairs, "signature", .string(signature.popopxBase64URL))
        )
    }

    /// The LAN payload: the same object without whitespace, canonical key order.
    /// A verifier re-canonicalizes the body after lifting `signature` out, so
    /// the wire form and the pretty form verify identically.
    func compactToken(signature: Data) -> String {
        guard case .object(let pairs) = bodyValue() else { return "" }
        return PopopxPECSJSON.canonical(
            PopopxPECSJSON.appending(pairs, "signature", .string(signature.popopxBase64URL))
        )
    }
}

// MARK: - CRL

enum PopopxPECSCRL {
    static let type = "POPOPX_CRL"
    static let version: Int64 = 1

    struct Entry: Codable, Equatable, Sendable {
        let deviceID: String
        let keySHA256: String
        let revokedAtISO: String
        let reason: String

        enum CodingKeys: String, CodingKey {
            case deviceID = "id"
            case keySHA256 = "key_sha256"
            case revokedAtISO = "revoked_at"
            case reason
        }

        func value() -> PopopxPECSJSON.Value {
            .object([
                ("id", .string(deviceID)),
                ("key_sha256", .string(keySHA256)),
                ("revoked_at", .string(revokedAtISO)),
                ("reason", .string(reason))
            ])
        }
    }

    struct Body {
        let epoch: Int
        let issuedAt: Date
        let entries: [Entry]

        func value() -> PopopxPECSJSON.Value {
            .object([
                ("v", .int(version)),
                ("type", .string(type)),
                ("epoch", .int(Int64(epoch))),
                ("issued_at", .string(PopopxPECSClock.iso(issuedAt))),
                ("entries", .array(entries.map { $0.value() }))
            ])
        }

        func canonical() -> Data {
            Data(PopopxPECSJSON.canonical(value()).utf8)
        }
    }

    /// Envelope: the signed body plus the owner key that made it and the
    /// signature. Signature bytes are bare base64url (the demo's
    /// `fromB64Url` form); `owner_public_key` keeps the `ed25519:` prefix the
    /// docs print.
    static func token(body: Body, ownerPublicKey: Data, signature: Data) -> String {
        guard case .object(let pairs) = body.value() else { return "" }
        let envelope = PopopxPECSJSON.appending(pairs, "owner_public_key", .string("ed25519:" + ownerPublicKey.popopxBase64URL))
        guard case .object(let withKey) = envelope else { return "" }
        return PopopxPECSJSON.pretty(
            PopopxPECSJSON.appending(withKey, "signature", .string(signature.popopxBase64URL))
        )
    }

    static func compactToken(body: Body, ownerPublicKey: Data, signature: Data) -> String {
        guard case .object(let pairs) = body.value() else { return "" }
        let envelope = PopopxPECSJSON.appending(pairs, "owner_public_key", .string("ed25519:" + ownerPublicKey.popopxBase64URL))
        guard case .object(let withKey) = envelope else { return "" }
        return PopopxPECSJSON.canonical(
            PopopxPECSJSON.appending(withKey, "signature", .string(signature.popopxBase64URL))
        )
    }

    /// Signature check over the canonical 5-field body — the only thing a CRL
    /// verifier needs before comparing epochs.
    static func verify(signature: Data, body: Body, ownerPublicKey: Data) -> Bool {
        PopopxPECSOwnerIdentity.verify(signature, for: body.canonical(), publicKey: ownerPublicKey)
    }
}

// MARK: - D2D frames

/// PECS §7.1 frame writer for the LAN hand-off. Frames are CONTROL, unencrypted
/// (flags = 0): the payload is a public signed artifact, and the receiver's
/// authority comes from the Ed25519 signature inside it, not from link secrecy.
enum PopopxPECSD2D {
    static let magicP: UInt8 = 0x50 // 'P'
    static let magicX: UInt8 = 0x58 // 'X'
    static let version: UInt8 = 1
    static let typeControl: UInt8 = 2

    /// `node_id = LE64(SHA-256(public_key)[0..8])` — PECS §3.
    static func nodeID(publicKey: Data) -> UInt64 {
        let digest = Data(SHA256.hash(data: publicKey))
        var value: UInt64 = 0
        for (index, byte) in digest.prefix(8).enumerated() {
            value |= UInt64(byte) << (8 * UInt64(index))
        }
        return value
    }

    static func controlFrame(src: UInt64, dst: UInt64, seq: UInt64, ttl: UInt8, payload: Data) -> Data? {
        guard payload.count <= PopopxPECS.maxPayloadSize else { return nil }
        var frame = Data(capacity: PopopxPECS.d2dHeaderSize + payload.count)
        frame.append(contentsOf: [magicP, magicX, version, typeControl, 0, ttl, 0, 0])
        popopxPECSAppendLE64(src, to: &frame)
        popopxPECSAppendLE64(dst, to: &frame)
        popopxPECSAppendLE64(seq, to: &frame)
        let length = UInt16(payload.count)
        frame.append(UInt8(length & 0xFF))
        frame.append(UInt8(length >> 8))
        frame.append(payload)
        return frame
    }

    /// A complete CONTROL frame addressing one device, sequenced by the wall
    /// clock in milliseconds (unencrypted frames have no transport counter).
    static func controlFrame(payload: String, ownerPublicKey: Data, devicePublicKey: Data) -> Data? {
        controlFrame(
            src: nodeID(publicKey: ownerPublicKey),
            dst: nodeID(publicKey: devicePublicKey),
            seq: UInt64(Date().timeIntervalSince1970 * 1000),
            ttl: PopopxPECS.defaultTTL,
            payload: Data(payload.utf8)
        )
    }
}

// MARK: - LAN delivery

/// One-shot UDP send of a PECS CONTROL frame. UDP reports hand-off, not
/// delivery — success means the datagram left this phone towards the endpoint
/// printed on the pairing QR.
enum PopopxPECSLANPusher {
    enum PushError: LocalizedError {
        case invalidEndpoint
        case timedOut
        case transport(String)

        var errorDescription: String? {
            switch self {
            case .invalidEndpoint:
                return NSLocalizedString("The device endpoint is not valid.", comment: "PECS LAN push: invalid endpoint")
            case .timedOut:
                return NSLocalizedString("The device did not answer on this network.", comment: "PECS LAN push: timeout")
            case .transport(let message):
                return message
            }
        }
    }

    private final class FinishGate {
        private let lock = NSLock()
        private var done = false

        func tryFinish() -> Bool {
            lock.lock()
            defer { lock.unlock() }
            guard !done else { return false }
            done = true
            return true
        }
    }

    static func send(frame: Data, host: String, port: Int, completion: @escaping (Result<Void, Error>) -> Void) {
        guard let nwPort = NWEndpoint.Port(rawValue: UInt16(clamping: port)) else {
            completion(.failure(PushError.invalidEndpoint))
            return
        }
        let connection = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: .udp)
        let gate = FinishGate()

        func finish(_ result: Result<Void, Error>) {
            guard gate.tryFinish() else { return }
            connection.cancel()
            completion(result)
        }

        connection.stateUpdateHandler = { state in
            switch state {
            case .ready:
                connection.send(content: frame, completion: .contentProcessed { error in
                    if let error {
                        finish(.failure(PushError.transport(error.localizedDescription)))
                    } else {
                        finish(.success(()))
                    }
                })
            case .failed(let error):
                finish(.failure(PushError.transport(error.localizedDescription)))
            case .waiting(let error):
                finish(.failure(PushError.transport(error.localizedDescription)))
            default:
                break
            }
        }
        connection.start(queue: .main)
        DispatchQueue.main.asyncAfter(deadline: .now() + 3) {
            finish(.failure(PushError.timedOut))
        }
    }
}
