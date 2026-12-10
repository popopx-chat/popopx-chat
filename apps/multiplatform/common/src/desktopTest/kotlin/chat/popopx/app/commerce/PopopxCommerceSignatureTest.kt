package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.eco.PopopxEcoSecrets
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The commerce signature layer: canonical bytes plus ECDSA P-256 (secp256r1) over them
// (`PopopxBadgeCreditsModels.swift:1531-1608`).
//
// The point of the canonical form is that a signature is bound to ONE payload shape: change an amount, a period or
// a code's content and verification fails, and a signature minted for one payload type can never be replayed
// against another. These tests are that claim, byte by byte. The P-256 primitives themselves are pinned against
// Swift/CryptoKit ground truth in `PopopxSwiftVectorTest`.

private val GIFT = PopopxCommerceSignature.canonicalGift("voucher.1", PopopxNodeBadgePeriod.MONTHLY, 1_700_000_000_000L, "enjoy")

class PopopxCommerceSignatureTest {
  private val giver = CommerceFixture().signature
  private val other = CommerceFixture().signature

  @Test
  fun theCanonicalFormIsTheJoinedBytes() {
    assertEquals(
      "popopx|grant|voucher.1|m|1700000000000|1700000086400",
      String(PopopxCommerceSignature.canonicalGrant("voucher.1", PopopxNodeBadgePeriod.MONTHLY, 1_700_000_000_000L, 1_700_000_086_400L))
    )
    assertEquals(
      "popopx|credit_grant|voucher.1|500|1700000000000",
      String(PopopxCommerceSignature.canonicalCreditGrant("voucher.1", 500, 1_700_000_000_000L))
    )
    assertEquals(
      "popopx|chan|100|1700000000000|pubkey",
      String(PopopxCommerceSignature.canonicalChannel(100, 1_700_000_000_000L, "pubkey"))
    )
    assertEquals(
      "popopx|rp|packet.1|100|5happy new year",
      String(PopopxCommerceSignature.canonicalRedPacket("packet.1", 100, 5, "happy new year"))
    )
  }

  @Test
  fun freeTextIsAppendedAfterTheLastPartSoItCannotShiftAField() {
    // MEASURED against Swift `:642`: the note's raw bytes are appended to the joined parts with NO separator, so a
    // note that begins with `|` sits directly after the timestamp. `gift` is the only field that can absorb a pipe,
    // and it is the last one, so no earlier field can be re-aligned out of position.
    assertEquals(
      "popopx|gift|voucher.1|m|1700000000000|evil|500",
      String(PopopxCommerceSignature.canonicalGift("voucher.1", PopopxNodeBadgePeriod.MONTHLY, 1_700_000_000_000L, "|evil|500"))
    )
    assertNotEquals(
      String(GIFT),
      String(PopopxCommerceSignature.canonicalCreditGift("voucher.1", 500, 1_700_000_000_000L, "enjoy"))
    )
  }

  @Test
  fun theTimestampAndTheNoteShareTheirBoundaryExactlyAsIosSignsThem() {
    // The consequence of appending with no separator: (ts=1700, note="|x") and (ts=170, note="0|x") canonicalise to
    // the same bytes. Inherited from the Swift, kept because changing it would break every code minted on the other
    // platform, and bounded: only the two tail fields can trade bytes, never the voucher id or the period.
    val a = PopopxCommerceSignature.canonicalGift("v", PopopxNodeBadgePeriod.MONTHLY, 1_700L, "|x")
    val b = PopopxCommerceSignature.canonicalGift("v", PopopxNodeBadgePeriod.MONTHLY, 170L, "0|x")
    assertTrue(a.contentEquals(b))
  }

  @Test
  fun aSignatureVerifiesOverTheBytesItWasMadeFor() {
    val signature = giver.signatureBase64URL(GIFT)
    assertNotNull(signature)
    assertTrue(giver.verify(signature, GIFT, giver.localPublicKeyBase64URL()))
    assertTrue(giver.verifySelfIssued(signature, GIFT))
  }

  @Test
  fun tamperingWithOneSignedFieldFailsVerification() {
    val signature = giver.signatureBase64URL(GIFT)!!
    val tampered = PopopxCommerceSignature.canonicalGift("voucher.1", PopopxNodeBadgePeriod.ANNUAL, 1_700_000_000_000L, "enjoy")
    assertFalse(giver.verify(signature, tampered, giver.localPublicKeyBase64URL()))
    assertFalse(giver.verify(signature, GIFT.copyOf(GIFT.size - 1), giver.localPublicKeyBase64URL()))
  }

  @Test
  fun aSignatureOverOneKindNeverVerifiesAsAnother() {
    // The eight kinds share one joining function, so the only thing separating a voucher's `code` signature from a
    // credit card's `credit_code` signature is the second segment. If a canonicaliser ever dropped it, a badge code
    // would become spendable as a credit code at the same voucher id.
    val code = PopopxCommerceSignature.canonicalCode("voucher.1", PopopxNodeBadgePeriod.MONTHLY, 1_700_000_000_000L, "nonce", "https://smp1.example.invalid/a")
    val creditCode = PopopxCommerceSignature.canonicalCreditCode("voucher.1", 500, 1_700_000_000_000L, "nonce", "https://smp1.example.invalid/a")
    val signature = giver.signatureBase64URL(code)!!
    assertTrue(giver.verify(signature, code, giver.localPublicKeyBase64URL()))
    assertFalse(giver.verify(signature, creditCode, giver.localPublicKeyBase64URL()))
  }

  @Test
  fun aGrantSignedElsewhereDoesNotVerifyHere() {
    // The trust model has no authority: a grant is only as good as the key inside it, and this device's key is not
    // anybody else's. `verifySelfIssued` must therefore never be a shortcut for "somebody signed this".
    val signature = giver.signatureBase64URL(GIFT)!!
    assertTrue(giver.verifySelfIssued(signature, GIFT))
    assertFalse(other.verifySelfIssued(signature, GIFT))
    assertFalse(giver.verify(signature, GIFT, other.localPublicKeyBase64URL()))
  }

  @Test
  fun missingOrUndecodableInputsAreNotVerifiableAndSayNothingMore() {
    val signature = giver.signatureBase64URL(GIFT)!!
    val publicKey = giver.localPublicKeyBase64URL()
    assertFalse(giver.verify("", GIFT, publicKey))
    assertFalse(giver.verify(signature, GIFT, ""))
    assertFalse(giver.verify("not*base64", GIFT, publicKey))
    assertFalse(giver.verify(signature, GIFT, "not*base64"))
    assertFalse(giver.verify(signature, GIFT, "AAAA"))
  }

  @Test
  fun aDeviceHoldsNoKeyUntilTheFirstSignatureIsAskedFor() {
    val fixture = CommerceFixture()
    assertFalse(fixture.signature.hasSigningKey())
    assertFalse(fixture.manager.canSign())
    // `hasSigningKey` and `canSign` must not mint: the sheets ask them to decide between "unavailable" and a form
    // the user cannot finish, and minting while asking would leave a key behind on a device that never signed.
    assertFalse(fixture.signature.hasSigningKey())
    val signature = fixture.signature.signatureBase64URL(GIFT)
    assertNotNull(signature)
    assertTrue(fixture.signature.hasSigningKey())
    assertTrue(PopopxCommerceSignature(fixture.defaults).hasSigningKey())
  }

  @Test
  fun theKeyIsStableAcrossInstancesAndARestart() {
    val fixture = CommerceFixture()
    val first = fixture.signature.localPublicKeyBase64URL()
    assertTrue(first.isNotEmpty())
    assertEquals(first, PopopxCommerceSignature(fixture.defaults).localPublicKeyBase64URL())
    assertEquals(first, fixture.signature.localPublicKeyBase64URL())
  }

  @Test
  fun aRowOfTheWrongLengthIsDestroyedRatherThanUsed() {
    val fixture = CommerceFixture()
    assertTrue(PopopxEcoSecrets.write(ByteArray(16) { 7 }, PopopxCommerceSignature.ACCOUNT_SIGNING_KEY, fixture.defaults))
    val scalar = fixture.signature.signingScalar()
    assertNotNull(scalar)
    assertEquals(32, scalar.size)
    assertTrue(fixture.signature.localPublicKeyBase64URL().isNotEmpty())
  }

  @Test
  fun anUnreadableStoredRowIsReplacedWithAWorkingIdentity() {
    // The wedge the Mac field report shipped with: ct/iv rows exist but never decrypt (a torn write —
    // ciphertext and IV from different keys — or an alias key replaced after the row was written).
    // hasSigningKey() answers false and nothing re-mints, so every mint refuses forever. The fabricated
    // pair is zeros: undecryptable under any real alias key, on any developer machine.
    val fixture = CommerceFixture()
    fixture.defaults.putString("popopx.eco.kc.popopx.commerce.signing-key.ct", base64Encode(ByteArray(80)))
    fixture.defaults.putString("popopx.eco.kc.popopx.commerce.signing-key.iv", base64Encode(ByteArray(12)))
    assertTrue(PopopxEcoSecrets.hasStoredRows(PopopxCommerceSignature.ACCOUNT_SIGNING_KEY, fixture.defaults))
    assertFalse(fixture.signature.hasSigningKey(), "the fabricated pair must not read as a usable key")

    val publicKey = fixture.signature.localPublicKeyBase64URL()
    assertTrue(publicKey.isNotEmpty(), "the mint path must repair the row instead of refusing")
    assertTrue(fixture.signature.hasSigningKey(), "the replacement row must decrypt")
    assertEquals(32, PopopxEcoSecrets.read(PopopxCommerceSignature.ACCOUNT_SIGNING_KEY, fixture.defaults)?.size)
    val signature = assertNotNull(fixture.signature.signatureBase64URL(GIFT))
    assertTrue(fixture.signature.verifySelfIssued(signature, GIFT), "the re-minted identity must actually sign")
  }

  @Test
  fun storedRowsAreReportedWithoutDecrypting() {
    val fixture = CommerceFixture()
    assertFalse(PopopxEcoSecrets.hasStoredRows(PopopxCommerceSignature.ACCOUNT_SIGNING_KEY, fixture.defaults))
    fixture.defaults.putString("popopx.eco.kc.popopx.commerce.signing-key.ct", "AA==")
    assertTrue(
      PopopxEcoSecrets.hasStoredRows(PopopxCommerceSignature.ACCOUNT_SIGNING_KEY, fixture.defaults),
      "one surviving slot is still a row the repair must report",
    )
    assertFalse(
      PopopxEcoSecrets.contains(PopopxCommerceSignature.ACCOUNT_SIGNING_KEY, fixture.defaults),
      "a half row is not a usable secret",
    )
  }

  @Test
  fun theShortDigestIsTheFirstEightSha256BytesAsHex() {
    // SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad. A known answer, so neither
    // a changed hex encoding nor a different slice length can pass, and the ledger's dedupe keys depend on it.
    assertEquals("ba7816bf8f01cfea", PopopxCommerceSignature.shortDigest("abc"))
    assertEquals("ba7816bf8f01cfea", PopopxCommerceSignature.shortDigest("abc".encodeToByteArray()))
    assertEquals(32, PopopxCommerceSignature.digest("abc").size)
  }

  // MARK: official BTCPay signer trust

  @Test
  fun theOfficialBtcpaySignerIsWhitelistedAndPassesTheVerifyContract() {
    val key = PopopxCommerceSignature.BTCPAY_RECEIPT_SIGNER_PUBLIC_KEY_BASE64URL
    // The shipped text must be the key the bot's keygen printed: a 65-byte x9.63 point, on the P-256 curve,
    // whose fingerprint is the quoted `5bd044af12db9ce1`. verify() cannot say these facts out loud — a
    // malformed key and a wrong signature both answer false — so the shape is asserted directly.
    val point = assertNotNull(base64UrlDecode(key), "the whitelist entry must be base64url")
    assertEquals(65, point.size, "x9.63 uncompressed point")
    assertEquals(0x04, point[0].toInt(), "uncompressed marker")
    assertTrue(isOnP256Curve(point), "the key must be a point on P-256")
    assertEquals("5bd044af12db9ce1", PopopxCommerceSignature.trustedSignerFingerprint(key), "the fingerprint keygen prints")
    assertEquals(PopopxCommerceSignature.BTCPAY_RECEIPT_SIGNER_FINGERPRINT, PopopxCommerceSignature.trustedSignerFingerprint(key))
    assertNull(PopopxCommerceSignature.trustedSignerFingerprint("not*base64"), "undecodable text has no fingerprint")

    // Whitelisted — while the fixture's own key is not listed.
    assertTrue(PopopxCommerceSignature.isTrustedSigner(key))
    assertFalse(PopopxCommerceSignature.isTrustedSigner(giver.localPublicKeyBase64URL()))
    assertEquals(key, PopopxCommerceSignature.trustedSignerPublicKeys.first(), "official first")

    // Identity is never a validity shortcut: the official key carried over a foreign signature still fails the
    // gate, and that run is also the proof the verifier ACCEPTS the key material — the exact point goes through
    // the EC maths and answers false instead of being refused as malformed or throwing. A literal positive
    // needs one signature from the bot's private key, which never leaves the deployment; the positive control
    // of the same verify() call is the fixture roundtrip beside it.
    val signature = assertNotNull(giver.signatureBase64URL(GIFT))
    assertFalse(giver.verify(signature, GIFT, key), "carrying the official key does not make a foreign signature pass")
    assertTrue(giver.verify(signature, GIFT, giver.localPublicKeyBase64URL()), "positive control: same verify() call, signature under its own key")
  }
}

/**
 * Curve membership for a decoded x9.63 point — `verify()` collapses "key not on the curve" and "signature wrong"
 * into the same false, so the one fact that must be pinned about the shipped key is checked here.
 */
private fun isOnP256Curve(point: ByteArray): Boolean {
  if (point.size != 65 || point[0] != 0x04.toByte()) return false
  val p = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
  val a = p.subtract(BigInteger.valueOf(3))
  val b = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
  val x = BigInteger(1, point.copyOfRange(1, 33))
  val y = BigInteger(1, point.copyOfRange(33, 65))
  if (x >= p || y >= p) return false
  return y.multiply(y).mod(p) == x.multiply(x).multiply(x).add(a.multiply(x)).add(b).mod(p)
}
