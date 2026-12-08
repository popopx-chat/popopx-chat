import Foundation
import PopopxPECSCore

/// Strict pipeline for the published PECS v1.1 phase-2 credential URI
/// (`popopx://cred?v=1&c=<base64url>`).
///
/// Contract source: `popopx-embedded` tag `round-i-b1-identity-eligibility`
/// (commit `31ed6e5`), `include/popopx/pecs_pairing.h` +
/// `core/pairing.c` + `core/credential.c`. The three stages mirror the C
/// functions step for step and keep their rc vocabulary:
///
///   generation      `popopx_pair_cred_uri`      record → prefix | b64url
///   parsing         `popopx_pair_cred_from_uri` prefix → strict b64url
///                   (mod4==1 → -1, decoded need > 193 → -5, then alphabet
///                   → -1) → structural decode (-12)
///   verification    `popopx_credential_verify`  anchor → flag semantics →
///                   Strategy 2 eligibility on issuer and subject →
///                   shared-core Ed25519 → validity window
///
/// Eligibility runs before the signature exactly as the C core does
/// (`core/credential.c:200` before `:207`), so an ineligible key is reported
/// as ineligible even when its signature would also fail. No CryptoKit
/// fallback exists on any step.
struct PopopxPECSCredentialURI: Equatable, Sendable {
    /// `PECS_PAIR_CRED_PREFIX`, 20 bytes — never case-folded, never trimmed.
    static let uriPrefix = Data("popopx://cred?v=1&c=".utf8)
    /// `PECS_CRED_MAX_SIZE`.
    static let credentialMaxLength = PopopxPECSBinaryCredential.maxSize

    /// The exact record bytes the signature covers (header + label + sig).
    let record: Data
    let credential: PopopxPECSBinaryCredential
    /// The URI text as read, for raw display. Empty when parsed from record
    /// bytes directly.
    let rawURI: String

    // MARK: Generation

    /// `popopx_pair_cred_uri`: encode any record up to 193 bytes. The C
    /// function does not decode first — it only bounds the length (an
    /// oversized record is ARG, not BUFFER).
    static func make(uriFor record: Data) throws -> String {
        guard record.count <= credentialMaxLength else {
            throw PopopxPECSCredentialURIError.credentialTooLong(record.count)
        }
        return String(decoding: uriPrefix, as: UTF8.self)
            + record.popopxBase64URL
    }

    /// `popopx_pair_respond`'s binding rule: the credential may only be
    /// emitted for the offer it is bound to — `credential.subject` must equal
    /// the offer's peer key. Mirrors the completion side too, where the
    /// device re-checks the subject after verification.
    static func respond(credential record: Data, to offer: PopopxPECSOffer) throws -> String {
        guard let credential = PopopxPECSBinaryCredential(decoding: record) else {
            throw PopopxPECSCredentialURIError.recordInvalid
        }
        guard credential.subject == offer.peerPublicKey else {
            throw PopopxPECSCredentialVerifyError.subjectMismatch
        }
        return try make(uriFor: record)
    }

    // MARK: Parsing

    /// GATT reads are length-bounded and may carry any byte; an embedded NUL
    /// is not representable to the C parser (which would strlen-truncate at
    /// it), so it is rejected here instead of being silently forwarded.
    static func parse(transportBytes data: Data) throws -> PopopxPECSCredentialURI {
        try parse(uriBytes: data)
    }

    /// QR scans and deep links arrive as text; UTF-8 bytes are the wire form.
    static func parse(uri: String) throws -> PopopxPECSCredentialURI {
        try parse(uriBytes: Data(uri.utf8))
    }

    static func parse(uriBytes data: Data) throws -> PopopxPECSCredentialURI {
        guard data.starts(with: uriPrefix) else {
            throw PopopxPECSCredentialURIError.uriInvalid
        }
        if data.contains(0) { throw PopopxPECSCredentialURIError.valueInvalid }
        let payload = data.dropFirst(uriPrefix.count)
        let decoded = try decodeBase64URL(payload)
        guard let credential = PopopxPECSBinaryCredential(decoding: decoded) else {
            throw PopopxPECSCredentialURIError.recordInvalid
        }
        return PopopxPECSCredentialURI(
            record: decoded,
            credential: credential,
            rawURI: String(decoding: data, as: UTF8.self)
        )
    }

    // MARK: Verification

    /// `popopx_credential_verify`, plus the pairing-completion subject
    /// binding when `expectedSubject` is supplied
    /// (`popopx_pairing_complete`: verify first, bind second).
    func verify(
        anchor: Data,
        expectedSubject: Data? = nil,
        nowSeconds: Int64
    ) throws -> PopopxPECSBinaryCredential {
        let verified = try PopopxPECSBinaryCredential.verifyTyped(
            record, anchor: anchor, now: nowSeconds
        )
        if let expectedSubject, verified.subject != expectedSubject {
            throw PopopxPECSCredentialVerifyError.subjectMismatch
        }
        return verified
    }

    // MARK: Decode

    /// Mirrors `b64url_decode` (`core/pairing.c:77`): the mod-4 test is an
    /// ARG error, the output-bound test a BUFFER error *before* the alphabet
    /// is consulted, and the two/three-character tail discards its pad bits
    /// instead of demanding them zero (RFC 4648 §3.5 permissive decode).
    private static func decodeBase64URL(_ payload: Data) throws -> Data {
        let characters = [UInt8](payload)
        let n = characters.count
        guard n % 4 != 1 else { throw PopopxPECSCredentialURIError.invalidBase64URL }
        var need = (n / 4) * 3
        if n % 4 == 2 { need += 1 } else if n % 4 == 3 { need += 2 }
        guard need <= credentialMaxLength else {
            throw PopopxPECSCredentialURIError.payloadOverflow(need)
        }

        var out = Data(capacity: need)
        var i = 0
        while i + 4 <= n {
            let a = value(characters[i])
            let b = value(characters[i + 1])
            let c = value(characters[i + 2])
            let d = value(characters[i + 3])
            guard a >= 0, b >= 0, c >= 0, d >= 0 else {
                throw PopopxPECSCredentialURIError.invalidBase64URL
            }
            out.append(UInt8((a << 2 | b >> 4) & 0xFF))
            out.append(UInt8((b << 4 | c >> 2) & 0xFF))
            out.append(UInt8((c << 6 | d) & 0xFF))
            i += 4
        }
        switch n - i {
        case 2:
            let a = value(characters[i])
            let b = value(characters[i + 1])
            guard a >= 0, b >= 0 else { throw PopopxPECSCredentialURIError.invalidBase64URL }
            out.append(UInt8((a << 2 | b >> 4) & 0xFF))
        case 3:
            let a = value(characters[i])
            let b = value(characters[i + 1])
            let c = value(characters[i + 2])
            guard a >= 0, b >= 0, c >= 0 else {
                throw PopopxPECSCredentialURIError.invalidBase64URL
            }
            out.append(UInt8((a << 2 | b >> 4) & 0xFF))
            out.append(UInt8((b << 4 | c >> 2) & 0xFF))
        default:
            break
        }
        return out
    }

    /// `A–Z a–z 0–9 - _`, nothing else — no `+`, no `/`, no `=`, no `%`.
    private static let alphabet =
        Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".utf8)

    private static let alphabetValues: [Int8] = {
        var table = [Int8](repeating: -1, count: 256)
        for (index, byte) in alphabet.enumerated() { table[Int(byte)] = Int8(index) }
        return table
    }()

    private static func value(_ byte: UInt8) -> Int {
        Int(alphabetValues[Int(byte)])
    }
}

/// Failures of the credential-URI pipeline before (or around) the C-core
/// verify step. `coreRc` is the rc the pinned C core produces for the same
/// input (nil where the failure is framed before a C call, matching the
/// corpus's transport-declared rows).
enum PopopxPECSCredentialURIError: Error, Equatable {
    /// The literal prefix did not match (case, version, missing prefix, …).
    case uriInvalid
    /// Embedded NUL: not representable to the C parser. Transport framing.
    case valueInvalid
    /// Character outside `A–Z a–z 0–9 - _` or payload length ≡ 1 mod 4.
    case invalidBase64URL
    /// The decoded byte count would overrun the 193-byte record bound;
    /// fires before the alphabet, like the C core.
    case payloadOverflow(Int)
    /// Structural decode failed (`popopx_credential_decode`).
    case recordInvalid
    /// Generation refuses a record above `PECS_CRED_MAX_SIZE` (ARG).
    case credentialTooLong(Int)

    var coreRc: Int? {
        switch self {
        case .uriInvalid, .invalidBase64URL, .credentialTooLong:
            return Int(POPOPX_ERR_ARG)
        case .valueInvalid:
            return nil
        case .payloadOverflow:
            return Int(POPOPX_ERR_BUFFER)
        case .recordInvalid:
            return Int(POPOPX_ERR_CREDENTIAL)
        }
    }
}
