import Foundation
import PopopxPECSCore

/// Strict parser for the published PECS v0.3 pairing-offer URI.
///
/// Contract source: `popopx-embedded` tag `round-i-b1-identity-eligibility`
/// (commit `31ed6e5`), `docs/en/pairing.md` + `core/pairing.c`. The pipeline
/// mirrors `popopx_pair_offer_from_uri` step for step and keeps its rc
/// vocabulary; it never normalizes, never percent-decodes, never pads and
/// never re-encodes:
///
///   transport bytes → exact 20-byte prefix → strict unpadded base64url
///   (mod4==1 → -1, decoded need > 121 → -5, then alphabet → -1)
///   → exactly 121 bytes → magic 0xB8 → identity eligibility (shared C core)
///   → signature verification (shared C core) → expiration → offer.
///
/// Eligibility runs before signature verification exactly as the C core does
/// (`core/pairing.c:345` before `:349`), so an ineligible key is reported as
/// ineligible even when its signature would also fail.
struct PopopxPECSOffer: Equatable, Sendable {
    static let uriPrefix = Data("popopx://pair?v=1&d=".utf8)
    static let uriMaxLength = 288
    static let recordLength = 121
    static let signedLength = 57
    static let peerKeyLength = 32
    static let nonceLength = 16
    static let signatureLength = 64
    static let magic: UInt8 = 0xB8

    /// The exact 121 bytes the signature covers (57-byte signed body + 64-byte
    /// signature).
    let record: Data
    let peerPublicKey: Data
    let nonce: Data
    let notAfter: Int64
    /// The URI text as read, for the sheet's raw display. Empty when the offer
    /// was parsed from record bytes directly.
    let rawURI: String

    var derivedDeviceID: String { PopopxPECSDeviceID.make(publicKey: peerPublicKey) }

    /// Both digests the signed grant must carry. `notAfter` is part of the
    /// signed body, so it feeds `pairingID`; a binding built without it would
    /// not match the device's live offer whenever the offer expires.
    var binding: PopopxPECSChallengeBinding? {
        PopopxPECSChallengeBinding(publicKey: peerPublicKey, nonce: nonce, notAfter: notAfter)
    }

    // MARK: Entry points

    /// GATT characteristic bytes, as read from `5ec50004`. The framing rules
    /// sit in front of the C parser (an embedded NUL is not representable to a
    /// C string) and do not change any corpus verdict: every other input is
    /// forwarded byte-for-byte.
    static func parse(transportBytes data: Data, nowSeconds: Int64) throws -> PopopxPECSOffer {
        if data.count > uriMaxLength { throw PopopxPECSOfferError.inputTooLong }
        if data.contains(0) { throw PopopxPECSOfferError.valueInvalid }
        return try parse(uriBytes: data, nowSeconds: nowSeconds)
    }

    /// QR scans and deep links arrive as text; UTF-8 bytes are the wire form.
    static func parse(uri: String, nowSeconds: Int64) throws -> PopopxPECSOffer {
        try parse(uriBytes: Data(uri.utf8), nowSeconds: nowSeconds)
    }

    static func parse(uriBytes data: Data, nowSeconds: Int64) throws -> PopopxPECSOffer {
        guard data.starts(with: Self.uriPrefix) else {
            throw Self.classifyPrefixFailure(data)
        }
        let payload = data.dropFirst(Self.uriPrefix.count)
        let decoded = try decodeBase64URL(payload)
        guard decoded.count == Self.recordLength else {
            throw PopopxPECSOfferError.payloadLengthInvalid
        }
        let offer = try decodeRecord(decoded, nowSeconds: nowSeconds)
        return PopopxPECSOffer(
            record: offer.record,
            peerPublicKey: offer.peerPublicKey,
            nonce: offer.nonce,
            notAfter: offer.notAfter,
            rawURI: String(decoding: data, as: UTF8.self)
        )
    }

    /// The 121-byte record without a URI around it (SIGNED_OFFER_BYTES layer).
    static func parse(recordBytes data: Data, nowSeconds: Int64) throws -> PopopxPECSOffer {
        try decodeRecord(data, nowSeconds: nowSeconds)
    }

    // MARK: Decode

    /// Mirrors `b64url_decode` (`core/pairing.c:77`): the mod-4 test is an ARG
    /// error, the output-bound test an BUFFER error *before* the alphabet is
    /// consulted, and the two/three-character tail discards its pad bits
    /// instead of demanding them zero (RFC 4648 §3.5 permissive decode). The
    /// corpus pins each of those orderings.
    private static func decodeBase64URL(_ payload: Data) throws -> Data {
        let characters = [UInt8](payload)
        let n = characters.count
        guard n % 4 != 1 else { throw PopopxPECSOfferError.invalidBase64URL }
        var need = (n / 4) * 3
        if n % 4 == 2 { need += 1 } else if n % 4 == 3 { need += 2 }
        guard need <= recordLength else { throw PopopxPECSOfferError.inputTooLong }

        var out = Data(capacity: need)
        var i = 0
        while i + 4 <= n {
            let a = value(characters[i])
            let b = value(characters[i + 1])
            let c = value(characters[i + 2])
            let d = value(characters[i + 3])
            guard a >= 0, b >= 0, c >= 0, d >= 0 else {
                throw PopopxPECSOfferError.invalidBase64URL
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
            guard a >= 0, b >= 0 else { throw PopopxPECSOfferError.invalidBase64URL }
            out.append(UInt8((a << 2 | b >> 4) & 0xFF))
        case 3:
            let a = value(characters[i])
            let b = value(characters[i + 1])
            let c = value(characters[i + 2])
            guard a >= 0, b >= 0, c >= 0 else { throw PopopxPECSOfferError.invalidBase64URL }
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

    private static func decodeRecord(_ data: Data, nowSeconds: Int64) throws -> PopopxPECSOffer {
        let bytes = [UInt8](data)
        guard bytes.count == recordLength else { throw PopopxPECSOfferError.payloadLengthInvalid }
        guard bytes[0] == magic else { throw PopopxPECSOfferError.magicInvalid }

        var notAfterBits: UInt64 = 0
        for offset in (49..<57).reversed() {
            notAfterBits = (notAfterBits << 8) | UInt64(bytes[offset])
        }
        let notAfter = Int64(bitPattern: notAfterBits)
        let peer = Data(bytes[1..<33])
        let nonce = Data(bytes[33..<49])
        let signature = Data(bytes[57..<121])

        // Strategy 2 first, signature second — the same precedence the C core
        // applies. Neither step has a fallback: an unavailable core rejects.
        switch PopopxPECSIdentityGate.verdict(for: peer) {
        case .eligible:
            break
        case .ineligible(let reason):
            switch reason {
            case .identity, .smallOrder, .notPrimeOrder:
                throw PopopxPECSOfferError.identityNotEligible(reason: reason)
            default:
                throw PopopxPECSOfferError.publicKeyInvalid(reason: reason)
            }
        case .unavailable:
            throw PopopxPECSOfferError.coreUnavailable
        }

        var message = [UInt8](PopopxPECSChallengeBinding.label32(PopopxPECSChallengeBinding.pairLabel))
        message.append(contentsOf: bytes[0..<signedLength])
        guard verifySignature(publicKey: peer, message: message, signature: signature) else {
            throw PopopxPECSOfferError.signatureInvalid
        }

        if nowSeconds != 0 && notAfter != 0 && nowSeconds > notAfter {
            throw PopopxPECSOfferError.expired
        }

        return PopopxPECSOffer(
            record: Data(bytes),
            peerPublicKey: peer,
            nonce: nonce,
            notAfter: notAfter,
            rawURI: ""
        )
    }

    private static func verifySignature(publicKey: Data, message: [UInt8], signature: Data) -> Bool {
        guard publicKey.count == peerKeyLength, signature.count == signatureLength else {
            return false
        }
        return publicKey.withUnsafeBytes { key in
            signature.withUnsafeBytes { sig in
                message.withUnsafeBufferPointer { msg in
                    guard let keyBase = key.bindMemory(to: UInt8.self).baseAddress,
                          let sigBase = sig.bindMemory(to: UInt8.self).baseAddress,
                          let msgBase = msg.baseAddress
                    else { return false }
                    let rc = popopx_ed25519_verify(keyBase, msgBase, msg.count, sigBase)
                    return Int(rc) == POPOPX_OK
                }
            }
        }
    }

    /// Everything that fails the literal prefix check is a `-1`, but the
    /// version parameter gets a distinct case so a v2 offer is diagnosable
    /// without ever being accepted.
    private static func classifyPrefixFailure(_ data: Data) -> PopopxPECSOfferError {
        let pairRoot = Data("popopx://pair?".utf8)
        if data.starts(with: pairRoot) {
            let query = data.dropFirst(pairRoot.count)
            if query.starts(with: Data("v=".utf8)) {
                let body = query.dropFirst(2)
                let tokenEnd = body.firstIndex(of: UInt8(ascii: "&")) ?? body.endIndex
                let token = body[body.startIndex..<tokenEnd]
                if token != Data("1".utf8) { return .unsupportedVersion }
            }
        }
        return .uriInvalid
    }
}

/// Failures of the strict offer pipeline. `coreRc` is the rc the pinned C
/// core produces for the same input (nil where the failure is framed before a
/// C call, matching the corpus's null `expected_core_rc`).
enum PopopxPECSOfferError: Error, Equatable {
    /// The literal prefix did not match (case, host alias, parameter order,
    /// duplicate `v`, BOM/space prefix, …).
    case uriInvalid
    /// Embedded NUL: not representable to the C parser. Transport framing.
    case valueInvalid
    /// Value or decoded payload would overrun the 288-byte URI / 121-byte
    /// record bound. Fires before the alphabet, like the C core.
    case inputTooLong
    /// `v=` present but not `1`.
    case unsupportedVersion
    /// Character outside `A–Z a–z 0–9 - _` or payload length ≡ 1 mod 4.
    case invalidBase64URL
    /// Decoded record is not exactly 121 bytes.
    case payloadLengthInvalid
    /// Record magic is not 0xB8.
    case magicInvalid
    /// Ed25519 verification failed in the shared core.
    case signatureInvalid
    /// Canonical point, but identity/small-order/not-prime-order (Strategy 2).
    case identityNotEligible(reason: PopopxPECSIdentityReason)
    /// Structurally unusable key (length, encoding, non-canonical, off-curve).
    case publicKeyInvalid(reason: PopopxPECSIdentityReason)
    /// `now_s != 0 && not_after != 0 && now_s > not_after`.
    case expired
    /// The shared core could not reach a verdict. Always a rejection.
    case coreUnavailable

    var coreRc: Int? {
        switch self {
        case .uriInvalid, .unsupportedVersion, .invalidBase64URL:
            return Int(POPOPX_ERR_ARG)
        case .valueInvalid, .coreUnavailable:
            return nil
        case .inputTooLong:
            return Int(POPOPX_ERR_BUFFER)
        case .payloadLengthInvalid, .magicInvalid, .signatureInvalid,
             .identityNotEligible, .publicKeyInvalid:
            return Int(POPOPX_ERR_CREDENTIAL)
        case .expired:
            return Int(POPOPX_ERR_TIME)
        }
    }
}
