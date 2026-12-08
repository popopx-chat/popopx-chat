//
//  PopopxPECSBinary.swift
//  POPOPX (iOS)
//
//  The canonical binary forms of the two provisioning artifacts the Mobile
//  Profile v0.3 puts on the Auth (5ec50005) and CRL (5ec50006)
//  characteristics: the issuer-signed 'PC' credential and the signed 'PR'
//  revocation list. Field-for-field the C Core layouts
//  (popopx_credential_encode / popopx_crl_encode), so the bytes the phone
//  writes are the bytes the firmware decodes.
//
//  The JSON grant and JSON CRL stay in the app for LAN delivery, copyable
//  tokens and persistence; they are never the BLE authorization payload.
//

import CryptoKit
import Foundation

// MARK: - Capabilities

/// Credential capability bits (`PECS_CAP_*`). The BLE provisioning path maps
/// app scopes onto the wire the same way the Android client does: MESSAGE is
/// always present, ROUTE + RELAY ride with the `d2d.relay` scope.
enum PopopxPECSBinaryCaps {
    static let message: UInt16 = 1 << 0
    static let route: UInt16 = 1 << 1
    static let relay: UInt16 = 1 << 2
    static let pair: UInt16 = 1 << 3

    static func capabilities(forScopes scopes: [String]) -> UInt16 {
        var caps = message
        if scopes.contains(PopopxPECS.scopeD2DRelay) {
            caps |= route | relay
        }
        return caps
    }
}

// MARK: - Little-endian field helpers

private enum PopopxPECSBinaryReader {
    static func u16(_ data: Data, _ offset: Int) -> UInt16? {
        guard data.count >= offset + 2 else { return nil }
        let base = data.startIndex + offset
        return UInt16(data[base]) | (UInt16(data[base + 1]) << 8)
    }

    static func u32(_ data: Data, _ offset: Int) -> UInt32? {
        guard data.count >= offset + 4 else { return nil }
        let base = data.startIndex + offset
        var value: UInt32 = 0
        for index in (0..<4).reversed() {
            value = (value << 8) | UInt32(data[base + index])
        }
        return value
    }

    static func u64(_ data: Data, _ offset: Int) -> UInt64? {
        guard data.count >= offset + 8 else { return nil }
        let base = data.startIndex + offset
        var value: UInt64 = 0
        for index in (0..<8).reversed() {
            value = (value << 8) | UInt64(data[base + index])
        }
        return value
    }

    static func i64(_ data: Data, _ offset: Int) -> Int64? {
        u64(data, offset).map { Int64(bitPattern: $0) }
    }

    static func slice(_ data: Data, _ offset: Int, _ count: Int) -> Data? {
        guard data.count >= offset + count else { return nil }
        let base = data.startIndex + offset
        return data[base..<(base + count)]
    }
}

extension Data {
    mutating func popopxPECSAppendU16(_ value: UInt16) {
        append(UInt8(value & 0xFF))
        append(UInt8(value >> 8))
    }

    mutating func popopxPECSAppendU32(_ value: UInt32) {
        for shift in stride(from: 0, to: 32, by: 8) {
            append(UInt8((value >> UInt32(shift)) & 0xFF))
        }
    }

    mutating func popopxPECSAppendU64(_ value: UInt64) {
        for shift in stride(from: 0, to: 64, by: 8) {
            append(UInt8((value >> UInt64(shift)) & 0xFF))
        }
    }
}

// MARK: - Credential

/// The 'PC' credential:
///
///     off  size  field
///     0    2     magic "PC"
///     2    1     version (1)
///     3    1     flags (bit0 SELF_ISSUED)
///     4    2     capabilities (u16 LE)
///     6    2     reserved (0)
///     8    8     serial (u64 LE)
///     16   8     not_before (i64 LE)
///     24   8     not_after  (i64 LE, 0 = never)
///     32   32    issuer Ed25519 public key
///     64   32    subject Ed25519 public key
///     96   1     label_len
///     97   N     label (0..32 bytes, UTF-8)
///     97+N 64    Ed25519 signature over bytes [0, 97+N)
struct PopopxPECSBinaryCredential {
    static let magic: [UInt8] = [0x50, 0x43] // "PC"
    static let version: UInt8 = 1
    static let flagSelfIssued: UInt8 = 0x01
    static let headerSize = 97
    static let maxLabelLength = 32
    static let maxSize = 193
    static let signatureSize = 64
    static let publicKeySize = 32

    var flags: UInt8
    var capabilities: UInt16
    var serial: UInt64
    var notBefore: Int64
    var notAfter: Int64
    var issuer: Data
    var subject: Data
    var label: Data

    /// Structural decode only (`popopx_credential_decode`): magic, version,
    /// label bound and the exact length. Signature checking is `verify`.
    init?(decoding data: Data) {
        guard data.count >= Self.headerSize + Self.signatureSize,
              data.count <= Self.maxSize,
              data.count >= data.startIndex + Self.headerSize
        else { return nil }
        let base = data.startIndex
        guard data[base] == Self.magic[0],
              data[base + 1] == Self.magic[1],
              data[base + 2] == Self.version
        else { return nil }
        let labelLength = Int(data[base + 96])
        guard labelLength <= Self.maxLabelLength,
              data.count == Self.headerSize + labelLength + Self.signatureSize
        else { return nil }
        guard let capabilities = PopopxPECSBinaryReader.u16(data, 4),
              let serial = PopopxPECSBinaryReader.u64(data, 8),
              let notBefore = PopopxPECSBinaryReader.i64(data, 16),
              let notAfter = PopopxPECSBinaryReader.i64(data, 24),
              let issuer = PopopxPECSBinaryReader.slice(data, 32, Self.publicKeySize),
              let subject = PopopxPECSBinaryReader.slice(data, 64, Self.publicKeySize)
        else { return nil }
        self.flags = data[base + 3]
        self.capabilities = capabilities
        self.serial = serial
        self.notBefore = notBefore
        self.notAfter = notAfter
        self.issuer = issuer
        self.subject = subject
        self.label = Data(data[(base + 97)..<(base + 97 + labelLength)])
    }

    var signedPrefixLength: Int { Self.headerSize + label.count }

    /// `popopx_credential_issue()`: fill the issuer from the signing key,
    /// sign bytes [0, 97+label_len) and append the signature.
    static func issue(
        issuer: PopopxPECSOwnerIdentity,
        subjectPublicKey: Data,
        capabilities: UInt16,
        serial: UInt64,
        notBefore: Int64 = 0,
        notAfter: Int64 = 0,
        label: Data = Data("device".utf8)
    ) -> Data? {
        guard issuer.publicKey.count == publicKeySize,
              subjectPublicKey.count == publicKeySize,
              label.count <= maxLabelLength
        else { return nil }
        var out = Data(capacity: headerSize + label.count + signatureSize)
        out.append(contentsOf: magic)
        out.append(version)
        // popopx_credential_issue() flags bit0 exactly when issuer == subject.
        out.append(subjectPublicKey == issuer.publicKey ? Self.flagSelfIssued : 0)
        out.popopxPECSAppendU16(capabilities)
        out.append(0)
        out.append(0)
        out.popopxPECSAppendU64(serial)
        out.popopxPECSAppendU64(UInt64(bitPattern: notBefore))
        out.popopxPECSAppendU64(UInt64(bitPattern: notAfter))
        out.append(issuer.publicKey)
        out.append(subjectPublicKey)
        out.append(UInt8(label.count))
        out.append(label)
        guard let signature = issuer.sign(out) else { return nil }
        out.append(signature)
        return out
    }

    /// `popopx_credential_verify()` without the self-issued bootstrap special
    /// case: the anchor must equal the issuer, the Ed25519 signature must
    /// verify over the prefix, and the validity window must contain `now`.
    /// The credential is not returned when any check fails.
    static func verify(_ data: Data, anchor: Data, now: Int64) -> PopopxPECSBinaryCredential? {
        guard let credential = PopopxPECSBinaryCredential(decoding: data),
              credential.issuer == anchor,
              let base = Optional(data.startIndex)
        else { return nil }
        // Strategy 2: the issuer identity must be eligible before its
        // signature is considered — a verifying signature is not eligibility.
        guard PopopxPECSIdentityGate.isEligible(credential.issuer) else { return nil }
        let prefix = data[base..<(base + credential.signedPrefixLength)]
        let signature = data[(base + credential.signedPrefixLength)..<(base + credential.signatureLength)]
        guard PopopxPECSOwnerIdentity.verify(
            Data(signature), for: Data(prefix), publicKey: credential.issuer
        ) else { return nil }
        if credential.notBefore != 0, now < credential.notBefore { return nil }
        if credential.notAfter != 0, now >= credential.notAfter { return nil }
        return credential
    }

    /// Byte offset where the 64-byte signature starts.
    var signatureLength: Int { signedPrefixLength + Self.signatureSize }

    /// `popopx_cap_permits` shape: every bit in `required` is present.
    func permits(_ required: UInt16) -> Bool {
        capabilities & required == required
    }
}

// MARK: - Revocation list

/// The 'PR' revocation list:
///
///     off  size  field
///     0    2     magic "PR"
///     2    1     version (1)
///     3    1     flags (0)
///     4    4     epoch (u32 LE)
///     8    8     issued_at (i64 LE)
///     16   4     ttl_s (u32 LE)
///     20   4     count (u32 LE, <= 16)
///     24   32    issuer Ed25519 public key
///     56   40n   entries: subject (32) + serial (u64 LE)
///     56+40n 64  Ed25519 signature over bytes [0, 56+40n)
struct PopopxPECSBinaryCRL {
    static let magic: [UInt8] = [0x50, 0x52] // "PR"
    static let version: UInt8 = 1
    static let headerSize = 56
    static let entrySize = 40
    static let maxEntries = 16
    static let maxSize = 760
    static let minSize = 120
    static let signatureSize = 64

    struct Entry: Equatable {
        var subject: Data
        var serial: UInt64

        /// Serial 0 is the profile's wildcard: it revokes every serial the
        /// subject may hold, which is what a pre-binary device record maps to
        /// when it has no persisted credential serial.
        var isWildcard: Bool { serial == 0 }
    }

    var epoch: UInt32
    var issuedAt: Int64
    var ttl: UInt32
    var flags: UInt8
    var issuer: Data
    var entries: [Entry]

    init?(decoding data: Data) {
        guard data.count >= Self.minSize, data.count <= Self.maxSize,
              data.count >= data.startIndex + Self.headerSize
        else { return nil }
        let base = data.startIndex
        guard data[base] == Self.magic[0],
              data[base + 1] == Self.magic[1],
              data[base + 2] == Self.version
        else { return nil }
        guard let count = PopopxPECSBinaryReader.u32(data, 20),
              count <= UInt32(Self.maxEntries),
              data.count == Self.headerSize + Self.entrySize * Int(count) + Self.signatureSize
        else { return nil }
        guard let epoch = PopopxPECSBinaryReader.u32(data, 4),
              let issuedAt = PopopxPECSBinaryReader.i64(data, 8),
              let ttl = PopopxPECSBinaryReader.u32(data, 16),
              let issuer = PopopxPECSBinaryReader.slice(data, 24, 32)
        else { return nil }
        var entries: [Entry] = []
        entries.reserveCapacity(Int(count))
        for index in 0..<Int(count) {
            let offset = Self.headerSize + index * Self.entrySize
            guard let subject = PopopxPECSBinaryReader.slice(data, offset, 32),
                  let serial = PopopxPECSBinaryReader.u64(data, offset + 32)
            else { return nil }
            entries.append(Entry(subject: subject, serial: serial))
        }
        self.epoch = epoch
        self.issuedAt = issuedAt
        self.ttl = ttl
        self.flags = data[base + 3]
        self.issuer = issuer
        self.entries = entries
    }

    var signedPrefixLength: Int { Self.headerSize + Self.entrySize * entries.count }

    /// `popopx_crl_sign()`: fill the issuer from the signing key, sign bytes
    /// [0, 56+40n) and append the signature. Refuses more than 16 entries —
    /// the 760-byte ceiling is a wire limit, not a policy suggestion.
    static func sign(
        issuer: PopopxPECSOwnerIdentity,
        epoch: UInt32,
        issuedAt: Int64,
        ttl: UInt32 = 0,
        entries: [Entry]
    ) -> Data? {
        guard issuer.publicKey.count == 32,
              entries.count <= maxEntries,
              entries.allSatisfy({ $0.subject.count == 32 })
        else { return nil }
        var out = Data(capacity: headerSize + entrySize * entries.count + signatureSize)
        out.append(contentsOf: magic)
        out.append(version)
        out.append(0) // flags
        out.popopxPECSAppendU32(epoch)
        out.popopxPECSAppendU64(UInt64(bitPattern: issuedAt))
        out.popopxPECSAppendU32(ttl)
        out.popopxPECSAppendU32(UInt32(entries.count))
        out.append(issuer.publicKey)
        for entry in entries {
            out.append(entry.subject)
            out.popopxPECSAppendU64(entry.serial)
        }
        guard let signature = issuer.sign(out) else { return nil }
        out.append(signature)
        return out
    }

    /// Anchor + signature + optional freshness (`popopx_crl_verify` with
    /// `now`/`max_age`; pass `maxAge: 0` to skip the staleness gate).
    static func verify(
        _ data: Data,
        anchor: Data,
        now: Int64,
        maxAge: UInt32 = 0
    ) -> PopopxPECSBinaryCRL? {
        guard let crl = PopopxPECSBinaryCRL(decoding: data),
              crl.issuer == anchor,
              let base = Optional(data.startIndex)
        else { return nil }
        // Strategy 2 gate on the CRL anchor before its signature is checked.
        guard PopopxPECSIdentityGate.isEligible(crl.issuer) else { return nil }
        let prefix = data[base..<(base + crl.signedPrefixLength)]
        let signature = data[(base + crl.signedPrefixLength)..<(base + crl.signedPrefixLength + signatureSize)]
        guard PopopxPECSOwnerIdentity.verify(
            Data(signature), for: Data(prefix), publicKey: crl.issuer
        ) else { return nil }
        if maxAge != 0, crl.issuedAt > 0, crl.ttl != 0 {
            let age = now - crl.issuedAt
            if age < 0 || UInt64(age) > UInt64(crl.ttl) + UInt64(maxAge) { return nil }
        }
        return crl
    }

    /// `popopx_crl_contains()`: exact (subject, serial) or the serial-0
    /// wildcard for the subject.
    func contains(subject: Data, serial: UInt64) -> Bool {
        entries.contains { entry in
            entry.subject == subject && (entry.serial == serial || entry.isWildcard)
        }
    }
}
