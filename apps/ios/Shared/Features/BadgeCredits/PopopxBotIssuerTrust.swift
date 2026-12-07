//  PopopxBotIssuerTrust.swift
//
//  The trusted-issuer list for `popopx-chat-BTCPay` purchase receipts, and the receipt-token shape it annotates.
//
//  Trust model, stated once because this is the only list in the module that names a key the device did not mint:
//  a receipt is verified against the key the token itself carries (`PopopxBotReceiptToken.isIssuerSignatureValid`),
//  and that gate does not consult this list. A receipt from a deployment this list has never heard of still verifies,
//  exactly as before — that is the backward-compatibility promise, not an accident. Membership here answers one
//  narrower question only: "is this key the official online signer?", which lets UI mark a receipt as officially
//  issued. It must never short-circuit the signature check; an unlisted key and a listed key take the same EC path.
//
//  The canonical bytes and the fingerprint formula are measured from the producer, `bot/src/commerce/receipt.ts`
//  in popopx-chat-BTCPay, and match the KMP twin `PopopxBotReceiptToken` in popopx-chat-android
//  (`chat.popopx.common.commerce.PopopxBotIssuerTrust`, commit cd5d4f9ac), so a receipt crosses all three sides.

import Foundation

/// Identity annotations for the structured-order receipt issuer.
enum PopopxBotIssuerTrust {
    /// The official BTCPay bot's ECDSA P-256 public key, x9.63 uncompressed point (0x04 ‖ X ‖ Y), unpadded base64url.
    static let officialIssuerPublicKeyBase64URL =
        "BHZHlz4U64c_7ob5GsSZEdVjD8PaJVsLh9KiJVm4VFZFHpbfH9UPNTGq-Zuw0H9V7wBd6zFhRvUEc4uK5nlLWJ4"

    /// SHA-256 over the x9.63 point, first 8 digest bytes as 16 lowercase hex — the bot's own
    /// `ReceiptSigner.publicKeyFingerprint`, and the same shape as `PopopxCommerceSignature.shortDigest`.
    static let officialIssuerFingerprint = "5bd044af12db9ce1"

    /// Append-only: a rotated-out key keeps recognising receipts it signed, so entries are never replaced.
    /// The current official key stays first.
    static let trustedIssuerPublicKeysBase64URL: [String] = [
        officialIssuerPublicKeyBase64URL,
    ]

    static func isTrustedIssuer(_ publicKeyBase64URL: String) -> Bool {
        trustedIssuerPublicKeysBase64URL.contains(publicKeyBase64URL)
    }

    /// Fingerprint of any key that decodes — official or not; nil when the material is not base64url.
    static func fingerprint(_ publicKeyBase64URL: String) -> String? {
        guard let point = Data(popopxBase64URL: publicKeyBase64URL) else { return nil }
        return PopopxCommerceSignature.shortDigest(point)
    }
}

/// One `popopx://btcpay?kind=receipt&…` token, fields in the order the bot signs them.
struct PopopxBotReceiptToken: Equatable {
    static let canonicalKind = "btcpay_receipt"

    let nonce: String
    let skuId: String
    let quantity: Int
    let txId: String
    let issuedAtMs: Int64
    let issuerPublicKeyBase64URL: String
    let signatureBase64URL: String

    /// `popopx|btcpay_receipt|<nonce>|<sku>|<quantity>|<txId>|<issuedAtMs>`, UTF-8 — the bot's `canonicalReceiptBytes`.
    var canonicalBytes: Data {
        PopopxCommerceSignature.canonical(
            kind: Self.canonicalKind,
            parts: [nonce, skuId, String(quantity), txId, String(issuedAtMs)]
        )
    }

    /// ECDSA P-256 / SHA-256 (DER, unpadded base64url) against the carried key. Independent of the trusted list.
    var isIssuerSignatureValid: Bool {
        PopopxCommerceSignature.verify(
            signatureBase64URL: signatureBase64URL,
            for: canonicalBytes,
            publicKeyBase64URL: issuerPublicKeyBase64URL
        )
    }

    /// Annotation only: whether the carried key is the official signer. Never a substitute for the check above.
    var isTrustedIssuer: Bool {
        PopopxBotIssuerTrust.isTrustedIssuer(issuerPublicKeyBase64URL)
    }

    var issuerFingerprint: String? {
        PopopxBotIssuerTrust.fingerprint(issuerPublicKeyBase64URL)
    }
}
