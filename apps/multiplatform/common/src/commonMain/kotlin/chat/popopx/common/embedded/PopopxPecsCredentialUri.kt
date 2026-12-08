package chat.popopx.common.embedded

import chat.popopx.common.crypto.ED25519_SIGNATURE_BYTES
import chat.popopx.common.crypto.base64UrlEncode

/**
 * The strict Credential URI pipeline of the POPOPX Mobile Profile v0.3, a byte-level mirror of
 * `popopx_pair_cred_from_uri()`, `popopx_credential_verify()` and `popopx_pairing_complete()` in
 * the audited Embedded core:
 *
 * 1. URI parse — case-sensitive literal prefix `popopx://cred?v=1&c=`, then the C
 *    `b64url_decode()` order: `len % 4 == 1` first, the decoded-size bound (`≤ 193`, the
 *    `PECS_CRED_MAX_SIZE` static assert) before the alphabet, the alphabet last, no padding,
 *    no percent decoding, `+`/`/`/`=` are not in the alphabet;
 * 2. decode — `PC` magic, version 1, label length ≤ 32, exact length, all before any
 *    signature work;
 * 3. anchor — the credential issuer must be the trust anchor the caller names;
 * 4. self-issued rule — the SELF_ISSUED flag and `issuer == subject` must agree;
 * 5. identity eligibility — issuer AND subject must pass the shared C core's Strategy 2
 *    predicate before any signature work (mixed-torsion D1/G1/G3 keys are refused as
 *    identities here, not as signatures);
 * 6. signature — Ed25519 over the encoded prefix, decided by `popopx_ed25519_verify()`
 *    through the JNI bridge; an unreachable core fails closed;
 * 7. validity window — `now < not_before` refuses, and `not_after != 0 && now > not_after`
 *    refuses (the profile's expiry rule; `0` on `not_after` means "never");
 * 8. binding — the credential subject must be the device key of the adopted offer
 *    (`popopx_pairing_complete()`'s final comparison);
 * 9. replay — a `(pairing_id, offer_nonce_hash)` pair already in the consumed ring is
 *    refused with `POPOPX_ERR_REPLAY` before any of the above can mint a second pairing.
 *
 * Errors carry the exact core return code the Embedded core would produce, so client
 * behaviour stays traceable to the C taxonomy.
 */

const val POPOPX_PECS_CRED_URI_PREFIX = "popopx://cred?v=1&c="

/** `PECS_CRED_MAX_SIZE`: the static-asserted upper bound of an encoded PC credential. */
const val POPOPX_PECS_CRED_MAX_SIZE = 193

/** `PECS_PAIR_URI_MAX`: the C core's URI buffer, shared by the offer and credential URIs. */
const val POPOPX_PECS_CRED_URI_MAX = 288

/** The `POPOPX_ERR_*` value each rejection maps to; null = no C code (client-side core loss). */
enum class PopopxPecsCredentialUriError(val coreRc: Int?) {
  CREDENTIAL_OK(0),
  CREDENTIAL_URI_INVALID(-1),
  CREDENTIAL_INPUT_TOO_LONG(-5),
  CREDENTIAL_PAYLOAD_INVALID(-12),
  CREDENTIAL_ANCHOR_MISMATCH(-12),
  CREDENTIAL_IDENTITY_INELIGIBLE(-12),
  CREDENTIAL_IDENTITY_CORE_UNAVAILABLE(null),
  CREDENTIAL_SIGNATURE_INVALID(-12),
  CREDENTIAL_SIGNATURE_CORE_UNAVAILABLE(null),
  CREDENTIAL_NOT_YET_VALID(-7),
  CREDENTIAL_EXPIRED(-7),
  CREDENTIAL_SUBJECT_MISMATCH(-12),
  CREDENTIAL_REPLAY(-4),
}

/** Where a rejection happened, in the core's own order. */
enum class PopopxPecsCredentialUriStage { PARSE, DECODE, SIGNATURE, IDENTITY, EXPIRY, BINDING, REPLAY }

/** The sub-category inside a stage — what the contract's client errors distinguish. */
enum class PopopxPecsCredentialUriDetail {
  OK,
  INVALID_PREFIX,
  UNSUPPORTED_VERSION,
  INVALID_PARAMETER,
  INVALID_BASE64URL,
  INPUT_TOO_LONG,
  INVALID_LENGTH,
  INVALID_MAGIC,
  INVALID_CREDENTIAL,
  ANCHOR_MISMATCH,
  IDENTITY_INELIGIBLE,
  IDENTITY_CORE_UNAVAILABLE,
  INVALID_SIGNATURE,
  SIGNATURE_CORE_UNAVAILABLE,
  NOT_YET_VALID,
  EXPIRED,
  SUBJECT_MISMATCH,
  REPLAY,
}

private val popopxPecsCredPrefixBytes = POPOPX_PECS_CRED_URI_PREFIX.encodeToByteArray()

/**
 * Bytes that reached the decode stage: the exact URI text and the base64url payload are kept
 * distinct, exactly as they arrived. Not an authorization.
 */
class PopopxPecsParsedCredentialUri internal constructor(
  /** The exact bytes handed to [popopxPecsCredentialUriValidate] — never trimmed or normalized. */
  val rawInput: ByteArray,
  /** The URI text as bytes-on-the-wire (ISO-8859-1 view). */
  val uriText: String,
  /** The `c=` payload characters. */
  val encodedPayload: String,
  /** The `PC` record the URI decoded to. */
  val decodedRecord: ByteArray,
)

sealed class PopopxPecsCredentialUriResult {
  /** Anchor, identity, signature, time and (when requested) subject binding all passed. */
  class Valid(
    val credential: PopopxPecsCredential,
    val parsed: PopopxPecsParsedCredentialUri,
  ) : PopopxPecsCredentialUriResult()

  class Rejected(
    val error: PopopxPecsCredentialUriError,
    val stage: PopopxPecsCredentialUriStage,
    val detail: PopopxPecsCredentialUriDetail,
  ) : PopopxPecsCredentialUriResult()
}

private fun popopxPecsCredentialUriReject(
  error: PopopxPecsCredentialUriError,
  stage: PopopxPecsCredentialUriStage,
  detail: PopopxPecsCredentialUriDetail,
): PopopxPecsCredentialUriResult.Rejected = PopopxPecsCredentialUriResult.Rejected(error, stage, detail)

private fun popopxPecsCredPrefixDetail(value: ByteArray): PopopxPecsCredentialUriDetail {
  val preview = String(value, 0, minOf(value.size, 64), Charsets.ISO_8859_1)
  if (!preview.startsWith("popopx://cred?v=")) return PopopxPecsCredentialUriDetail.INVALID_PREFIX
  val version = preview.removePrefix("popopx://cred?v=").substringBefore('&')
  return if (version != "1") {
    PopopxPecsCredentialUriDetail.UNSUPPORTED_VERSION
  } else {
    PopopxPecsCredentialUriDetail.INVALID_PARAMETER
  }
}

/** String convenience for the QR/paste lanes; the bytes are the UTF-8 encoding of the text. */
fun popopxPecsCredentialUriValidate(
  uri: String,
  nowSeconds: Long,
  trustAnchor: ByteArray,
  expectedSubjectKey: ByteArray? = null,
): PopopxPecsCredentialUriResult =
  popopxPecsCredentialUriValidate(uri.encodeToByteArray(), nowSeconds, trustAnchor, expectedSubjectKey)

/**
 * Run the full pipeline over one `popopx://cred?v=1&c=<base64url(PC)>` value. [nowSeconds] is
 * whole seconds; `0` is the corpus's "clockless" convention and, exactly like the C core,
 * a windowed credential (`not_before > 0` or `not_after != 0` in the past sense) still gets the
 * literal C comparisons (`0 < not_before` and `0 > not_after`).
 */
fun popopxPecsCredentialUriValidate(
  value: ByteArray,
  nowSeconds: Long,
  trustAnchor: ByteArray,
  expectedSubjectKey: ByteArray? = null,
): PopopxPecsCredentialUriResult {
  // Step 1: literal prefix, then the C b64url_decode() order (need bound before alphabet).
  if (value.size < popopxPecsCredPrefixBytes.size) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      popopxPecsCredPrefixDetail(value),
    )
  }
  for (i in popopxPecsCredPrefixBytes.indices) {
    if (value[i] != popopxPecsCredPrefixBytes[i]) {
      return popopxPecsCredentialUriReject(
        PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
        PopopxPecsCredentialUriStage.PARSE,
        popopxPecsCredPrefixDetail(value),
      )
    }
  }
  val payloadLength = value.size - popopxPecsCredPrefixBytes.size
  val need = popopxPecsB64UrlNeedPayload(payloadLength)
  if (need < 0) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INVALID_BASE64URL,
    )
  }
  if (need > POPOPX_PECS_CRED_MAX_SIZE) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_INPUT_TOO_LONG,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INPUT_TOO_LONG,
    )
  }
  for (i in popopxPecsCredPrefixBytes.size until value.size) {
    if (!popopxPecsIsB64UrlByte(value[i])) {
      return popopxPecsCredentialUriReject(
        PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
        PopopxPecsCredentialUriStage.PARSE,
        PopopxPecsCredentialUriDetail.INVALID_BASE64URL,
      )
    }
  }
  val decoded = popopxPecsB64UrlDecode(value, popopxPecsCredPrefixBytes.size)

  // Step 2: structural decode, `popopx_credential_decode()` order.
  if (decoded.size < PopopxPecsCredential.HEADER_SIZE + 64) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_LENGTH,
    )
  }
  if (decoded[0] != PopopxPecsCredential.MAGIC0 ||
    decoded[1] != PopopxPecsCredential.MAGIC1 ||
    decoded[2].toInt() != PopopxPecsCredential.VERSION
  ) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_MAGIC,
    )
  }
  val credential = PopopxPecsCredential.decode(decoded)
  if (credential == null) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_LENGTH,
    )
  }

  // Step 3: anchor match, then the self-issued consistency rule (C: both are ERR_CREDENTIAL).
  if (trustAnchor.size != 32 || !credential.issuer.contentEquals(trustAnchor)) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_ANCHOR_MISMATCH,
      PopopxPecsCredentialUriStage.SIGNATURE,
      PopopxPecsCredentialUriDetail.ANCHOR_MISMATCH,
    )
  }
  val issuerEqualsSubject = credential.issuer.contentEquals(credential.subject)
  if (credential.isSelfIssued != issuerEqualsSubject) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_CREDENTIAL,
    )
  }

  // Step 4: Strategy 2, issuer then subject, before any signature work -
  // `popopx_credential_verify()`'s eligibility order.
  for (key in listOf(credential.issuer, credential.subject)) {
    when (val verdict = popopxPecsIdentityEligible(key)) {
      is PopopxPecsIdentityVerdict.Eligible -> {}
      is PopopxPecsIdentityVerdict.Ineligible ->
        return popopxPecsCredentialUriReject(
          PopopxPecsCredentialUriError.CREDENTIAL_IDENTITY_INELIGIBLE,
          PopopxPecsCredentialUriStage.IDENTITY,
          PopopxPecsCredentialUriDetail.IDENTITY_INELIGIBLE,
        )
      is PopopxPecsIdentityVerdict.Unavailable ->
        return popopxPecsCredentialUriReject(
          PopopxPecsCredentialUriError.CREDENTIAL_IDENTITY_CORE_UNAVAILABLE,
          PopopxPecsCredentialUriStage.IDENTITY,
          PopopxPecsCredentialUriDetail.IDENTITY_CORE_UNAVAILABLE,
        )
    }
  }

  // Step 5: Ed25519 by the shared C core over the encoded prefix AS RECEIVED — the C core
  // verifies `buf[0, encoded_prefix_len)`, the raw decoded buffer, not a re-encoding. A byte in
  // one of the header's never-parsed slots (e.g. the padding at offsets 6..7) changes the signed
  // message in C but would vanish in a re-encode, so the raw slice is the message.
  val rawPrefix = decoded.copyOfRange(0, decoded.size - ED25519_SIGNATURE_BYTES)
  when (popopxPecsEd25519Verify(trustAnchor, rawPrefix, credential.signature)) {
    PopopxPecsVerifyVerdict.Valid -> {}
    PopopxPecsVerifyVerdict.Invalid ->
      return popopxPecsCredentialUriReject(
        PopopxPecsCredentialUriError.CREDENTIAL_SIGNATURE_INVALID,
        PopopxPecsCredentialUriStage.SIGNATURE,
        PopopxPecsCredentialUriDetail.INVALID_SIGNATURE,
      )
    is PopopxPecsVerifyVerdict.Unavailable ->
      return popopxPecsCredentialUriReject(
        PopopxPecsCredentialUriError.CREDENTIAL_SIGNATURE_CORE_UNAVAILABLE,
        PopopxPecsCredentialUriStage.SIGNATURE,
        PopopxPecsCredentialUriDetail.SIGNATURE_CORE_UNAVAILABLE,
      )
  }

  // Step 6: the C validity window, verbatim (`POPOPX_ERR_TIME`).
  if (nowSeconds < credential.notBeforeSeconds) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_NOT_YET_VALID,
      PopopxPecsCredentialUriStage.EXPIRY,
      PopopxPecsCredentialUriDetail.NOT_YET_VALID,
    )
  }
  if (credential.notAfterSeconds != 0L && nowSeconds > credential.notAfterSeconds) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_EXPIRED,
      PopopxPecsCredentialUriStage.EXPIRY,
      PopopxPecsCredentialUriDetail.EXPIRED,
    )
  }

  // Step 7: subject binding against the adopted offer's device key.
  if (expectedSubjectKey != null && !credential.subject.contentEquals(expectedSubjectKey)) {
    return popopxPecsCredentialUriReject(
      PopopxPecsCredentialUriError.CREDENTIAL_SUBJECT_MISMATCH,
      PopopxPecsCredentialUriStage.BINDING,
      PopopxPecsCredentialUriDetail.SUBJECT_MISMATCH,
    )
  }

  return PopopxPecsCredentialUriResult.Valid(
    credential,
    PopopxPecsParsedCredentialUri(
      rawInput = value.copyOf(),
      uriText = String(value, Charsets.ISO_8859_1),
      encodedPayload = String(
        value,
        popopxPecsCredPrefixBytes.size,
        value.size - popopxPecsCredPrefixBytes.size,
        Charsets.ISO_8859_1,
      ),
      decodedRecord = decoded,
    ),
  )
}

/** `popopx_pair_cred_uri()`: the literal prefix plus unpadded base64url of the encoded record. */
fun popopxPecsCredentialUri(credential: PopopxPecsCredential): String =
  POPOPX_PECS_CRED_URI_PREFIX + base64UrlEncode(credential.encoded)

sealed class PopopxPecsCredentialPairingResult {
  /**
   * The credential verified and bound to [binding]; [consumedRing] already contains the
   * challenge and must be persisted before the pairing is relied upon (the C core stores the
   * consumed record before it adopts an offer).
   */
  class Completed(
    val credential: PopopxPecsCredential,
    val parsed: PopopxPecsParsedCredentialUri,
    val binding: PopopxPecsChallengeBinding,
    val consumedRing: PopopxPecsPairUsedRing,
  ) : PopopxPecsCredentialPairingResult()

  class Rejected(
    val error: PopopxPecsCredentialUriError,
    val stage: PopopxPecsCredentialUriStage,
    val detail: PopopxPecsCredentialUriDetail,
  ) : PopopxPecsCredentialPairingResult()
}

/**
 * `popopx_pairing_complete()` over a credential URI: replay first (a consumed challenge is dead
 * regardless of what the URI carries, exactly like `popopx_pair_used_consume()` at accept time),
 * then the full Credential URI pipeline with the offer's device key as the required subject, then
 * the consumed ring for persistence.
 */
fun popopxPecsCompleteCredentialPairing(
  uri: ByteArray,
  offer: PopopxPecsPairOffer,
  trustAnchor: ByteArray,
  nowSeconds: Long,
  usedOffers: PopopxPecsPairUsedRing,
): PopopxPecsCredentialPairingResult {
  val binding = offer.binding
  if (usedOffers.contains(binding)) {
    return PopopxPecsCredentialPairingResult.Rejected(
      PopopxPecsCredentialUriError.CREDENTIAL_REPLAY,
      PopopxPecsCredentialUriStage.REPLAY,
      PopopxPecsCredentialUriDetail.REPLAY,
    )
  }
  return when (val result = popopxPecsCredentialUriValidate(uri, nowSeconds, trustAnchor, offer.devicePublicKey)) {
    is PopopxPecsCredentialUriResult.Valid ->
      PopopxPecsCredentialPairingResult.Completed(
        result.credential,
        result.parsed,
        binding,
        usedOffers.consume(binding),
      )
    is PopopxPecsCredentialUriResult.Rejected ->
      PopopxPecsCredentialPairingResult.Rejected(result.error, result.stage, result.detail)
  }
}
