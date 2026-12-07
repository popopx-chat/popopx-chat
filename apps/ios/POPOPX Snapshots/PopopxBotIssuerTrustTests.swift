import XCTest
import CryptoKit
@testable import POPOPX

/// Pins the official `popopx-chat-BTCPay` issuer key to the receipt-verification contract.
///
/// What is provable offline, and what is not: the production private key never leaves the deployment, so no test
/// here can mint a receipt the official key actually signed. Coverage is therefore split in the same way the
/// Android twin (`cd5d4f9ac`) splits it:
///   1. material — the literal is a 65-byte x9.63 point on P-256 and fingerprints to `5bd044af12db9ce1`;
///   2. the verify() contract — a fixture-signed receipt proves the production path accepts exactly the bot's
///      encoding (DER ECDSA over SHA-256 of the canonical bytes, unpadded base64url), and a forged receipt
///      carrying the official key is refused, so the whitelist never short-circuits real EC math;
///   3. backward compatibility — a receipt from a key the list has never heard of still verifies.
/// The first real receipt the bot issues closes the remaining gap end-to-end.
final class PopopxBotIssuerTrustTests: XCTestCase {

    private let officialKey = PopopxBotIssuerTrust.officialIssuerPublicKeyBase64URL

    func testOfficialIssuerKeyIsWhitelistedAndPassesTheVerifyContract() throws {
        XCTAssertEqual(officialKey, "BHZHlz4U64c_7ob5GsSZEdVjD8PaJVsLh9KiJVm4VFZFHpbfH9UPNTGq-Zuw0H9V7wBd6zFhRvUEc4uK5nlLWJ4")
        XCTAssertEqual(PopopxBotIssuerTrust.officialIssuerFingerprint, "5bd044af12db9ce1")

        // Material: uncompressed x9.63 point, and P-256 membership is CryptoKit's answer (it rejects off-curve).
        let point = try XCTUnwrap(Data(popopxBase64URL: officialKey))
        XCTAssertEqual(point.count, 65)
        XCTAssertEqual(point.first, 0x04)
        XCTAssertNoThrow(try P256.Signing.PublicKey(x963Representation: point))

        // The same fingerprint through the module's own digest, and nil for material that is not base64url.
        XCTAssertEqual(PopopxCommerceSignature.shortDigest(point), "5bd044af12db9ce1")
        XCTAssertEqual(PopopxBotIssuerTrust.fingerprint(officialKey), "5bd044af12db9ce1")
        XCTAssertNil(PopopxBotIssuerTrust.fingerprint("not*base64url*"))

        // The list: official key present and first; an unrelated key is neither refused nor annotated.
        XCTAssertTrue(PopopxBotIssuerTrust.isTrustedIssuer(officialKey))
        XCTAssertEqual(PopopxBotIssuerTrust.trustedIssuerPublicKeysBase64URL.first, officialKey)

        // The verify() contract with a fixture key — the production call, fed the bot's exact encoding.
        let fixtureKey = P256.Signing.PrivateKey()
        let fixturePublicKey = fixtureKey.publicKey.x963Representation.popopxBase64URL
        XCTAssertFalse(PopopxBotIssuerTrust.isTrustedIssuer(fixturePublicKey))

        let canonical = PopopxCommerceSignature.canonical(
            kind: "btcpay_receipt",
            parts: ["0123456789abcdef0123456789abcdef", "badge_1m", "1", "fixture-tx-id", "1797000000000"]
        )
        XCTAssertEqual(
            String(decoding: canonical, as: UTF8.self),
            "popopx|btcpay_receipt|0123456789abcdef0123456789abcdef|badge_1m|1|fixture-tx-id|1797000000000"
        )
        let signature = try fixtureKey.signature(for: canonical).derRepresentation.popopxBase64URL

        let fixtureReceipt = PopopxBotReceiptToken(
            nonce: "0123456789abcdef0123456789abcdef",
            skuId: "badge_1m",
            quantity: 1,
            txId: "fixture-tx-id",
            issuedAtMs: 1_797_000_000_000,
            issuerPublicKeyBase64URL: fixturePublicKey,
            signatureBase64URL: signature
        )
        XCTAssertEqual(fixtureReceipt.canonicalBytes, canonical)
        XCTAssertTrue(fixtureReceipt.isIssuerSignatureValid)
        // Unlisted, yet it verifies: the carried-key gate is the compatibility promise.
        XCTAssertFalse(fixtureReceipt.isTrustedIssuer)

        // Negative control: the official key carried with a signature it did not make is refused, while the
        // annotation still says "trusted issuer" — the two answers are independent on purpose.
        let forgedReceipt = PopopxBotReceiptToken(
            nonce: "0123456789abcdef0123456789abcdef",
            skuId: "badge_1m",
            quantity: 1,
            txId: "fixture-tx-id",
            issuedAtMs: 1_797_000_000_000,
            issuerPublicKeyBase64URL: officialKey,
            signatureBase64URL: signature
        )
        XCTAssertTrue(forgedReceipt.isTrustedIssuer)
        XCTAssertEqual(forgedReceipt.issuerFingerprint, "5bd044af12db9ce1")
        XCTAssertFalse(forgedReceipt.isIssuerSignatureValid)
    }
}
