package chat.popopx.app.embedded

import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.embedded.POPOPX_PECS_CRED_MAX_SIZE
import chat.popopx.common.embedded.POPOPX_PECS_CRED_URI_PREFIX
import chat.popopx.common.embedded.PopopxPecsArtifactFailure
import chat.popopx.common.embedded.PopopxPecsCredential
import chat.popopx.common.embedded.PopopxPecsCredentialPairingResult
import chat.popopx.common.embedded.PopopxPecsCredentialUriDetail
import chat.popopx.common.embedded.PopopxPecsCredentialUriError
import chat.popopx.common.embedded.PopopxPecsCredentialUriResult
import chat.popopx.common.embedded.PopopxPecsCredentialUriStage
import chat.popopx.common.embedded.PopopxPecsIdentityBridge
import chat.popopx.common.embedded.PopopxPecsIdentityVerdict
import chat.popopx.common.embedded.PopopxPecsPairOffer
import chat.popopx.common.embedded.PopopxPecsPairUsedRing
import chat.popopx.common.embedded.PopopxPecsVerifyVerdict
import chat.popopx.common.embedded.popopxPecsCompleteCredentialPairing
import chat.popopx.common.embedded.popopxPecsCredentialUri
import chat.popopx.common.embedded.popopxPecsCredentialUriValidate
import chat.popopx.common.embedded.popopxPecsIdentityBridge
import chat.popopx.common.embedded.popopxPecsIdentityBridgeOverride
import chat.popopx.common.embedded.popopxPecsIssueCredential
import chat.popopx.common.embedded.popopxPecsVerifyCredential
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Round I-B2: the strict `popopx://cred?v=1&c=<base64url(PC)>` pipeline, a byte-level mirror of
// `popopx_pair_cred_from_uri()` + `popopx_credential_verify()` + `popopx_pairing_complete()`. The
// negative controls follow the Embedded C suite's own fixtures (`tests/test_pairing.c`), and the
// mixed-torsion rows come from the same 22-row corpus the C identity suite consumes.
class PopopxPecsCredentialUriTest {
  private val issuerSeed: ByteArray = ByteArray(32) { (0x40 + it).toByte() }
  private val issuerPublic: ByteArray = requireNotNull(ed25519PublicKey(issuerSeed))

  private fun subjectKey(): ByteArray = requireNotNull(ed25519PublicKey(ByteArray(32) { (0x60 + it).toByte() }))

  private fun credential(
    subject: ByteArray = subjectKey(),
    notBefore: Long = 0,
    notAfter: Long = 0,
    label: String = "device",
  ): PopopxPecsCredential = requireNotNull(
    popopxPecsIssueCredential(
      issuerSeed = issuerSeed,
      issuerPublicKey = issuerPublic,
      subjectPublicKey = subject,
      capabilities = 1,
      serial = 7,
      notBeforeSeconds = notBefore,
      notAfterSeconds = notAfter,
      label = label.encodeToByteArray(),
    ),
  )

  private fun uriOf(record: ByteArray): String = POPOPX_PECS_CRED_URI_PREFIX + base64UrlEncode(record)

  private fun rejected(result: PopopxPecsCredentialUriResult): PopopxPecsCredentialUriResult.Rejected =
    assertIs<PopopxPecsCredentialUriResult.Rejected>(result)

  private fun assertRejected(
    value: String,
    expectedError: PopopxPecsCredentialUriError,
    expectedStage: PopopxPecsCredentialUriStage,
    expectedDetail: PopopxPecsCredentialUriDetail,
    nowSeconds: Long = 0,
    trustAnchor: ByteArray = issuerPublic,
    expectedSubject: ByteArray? = null,
    case: String = "",
  ) {
    val rejection = rejected(
      popopxPecsCredentialUriValidate(value, nowSeconds, trustAnchor, expectedSubject),
    )
    val why = if (case.isEmpty()) rejection.toString() else "[$case] $rejection"
    assertEquals(expectedError, rejection.error, why)
    assertEquals(expectedStage, rejection.stage, why)
    assertEquals(expectedDetail, rejection.detail, why)
  }

  private fun corpusKey(caseId: String): ByteArray {
    val stream =
      javaClass.classLoader.getResourceAsStream("pecs-identity-eligibility-vectors.tsv")
        ?: error("pecs-identity-eligibility-vectors.tsv missing from test resources")
    for (line in stream.bufferedReader().readLines().drop(1)) {
      if (line.isBlank()) continue
      val fields = line.split('\t')
      if (fields[0] == caseId) return requireNotNull(hexDecode(fields[3], 64))
    }
    error("corpus row $caseId missing")
  }

  // MARK: - wire shape

  @Test
  fun theWireShapeIsTheProfilesOwn() {
    assertEquals("popopx://cred?v=1&c=", POPOPX_PECS_CRED_URI_PREFIX)
    assertEquals(20, POPOPX_PECS_CRED_URI_PREFIX.encodeToByteArray().size)
    // PECS_CRED_MAX_SIZE == 193 is a static assert in the embedded build; the Kotlin constant and
    // the largest constructible credential must agree with it.
    assertEquals(193, POPOPX_PECS_CRED_MAX_SIZE)
    val largest = credential(label = "L".repeat(PopopxPecsCredential.MAX_LABEL))
    assertEquals(193, largest.encoded.size)

    // The URI is unpadded base64url: no '=', no '+' or '/', and it round-trips byte for byte.
    val uri = popopxPecsCredentialUri(largest)
    assertTrue(uri.startsWith(POPOPX_PECS_CRED_URI_PREFIX))
    val payload = uri.removePrefix(POPOPX_PECS_CRED_URI_PREFIX)
    assertFalse(payload.contains('='), "no padding: $payload")
    assertFalse(payload.contains('+'), "standard-alphabet char in a base64url payload")
    assertFalse(payload.contains('/'), "standard-alphabet char in a base64url payload")
    assertEquals(0, payload.length % 4 - 2, "258 chars for 193 bytes")
    assertEquals(258, payload.length)
    assertEquals(278, uri.length, "the largest credential URI stays inside PECS_PAIR_URI_MAX 288")
    assertTrue(uri.length <= 288)

    val valid = assertIs<PopopxPecsCredentialUriResult.Valid>(
      popopxPecsCredentialUriValidate(uri, nowSeconds = 0, trustAnchor = issuerPublic, expectedSubjectKey = subjectKey()),
    )
    assertEquals(largest.encoded.toList(), valid.credential.encoded.toList())
    assertEquals(uri, valid.parsed.uriText)
    assertEquals(payload, valid.parsed.encodedPayload)
  }

  // MARK: - parse strictness (C b64url_decode order)

  @Test
  fun prefixAndAlphabetRulesMatchTheCore() {
    val validPayload = popopxPecsCredentialUri(credential()).removePrefix(POPOPX_PECS_CRED_URI_PREFIX)

    // The C suite's own negative control: an offer URI is not a credential URI (ERR_ARG).
    assertRejected(
      "popopx://pair?v=1&d=AAAA",
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INVALID_PREFIX,
    )
    assertRejected(
      "",
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INVALID_PREFIX,
    )
    assertRejected(
      "POPOPX://CRED?v=1&c=$validPayload",
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INVALID_PREFIX,
    )
    assertRejected(
      "$POPOPX_PECS_CRED_URI_PREFIX$validPayload\n",
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INVALID_BASE64URL,
    )

    // Version and parameter spelling are part of the literal.
    val record = credential().encoded
    assertRejected(
      "popopx://cred?v=2&c=${base64UrlEncode(record)}",
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.UNSUPPORTED_VERSION,
    )
    assertRejected(
      "popopx://cred?v=1&x=${base64UrlEncode(record)}",
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INVALID_PARAMETER,
    )

    // No padding, no standard-alphabet chars, no whitespace, no percent decoding. Every payload
    // keeps the 223-char length (3 mod 4) so the refused character, not the size, decides.
    for ((label, mutated) in listOf(
      "padding" to "$POPOPX_PECS_CRED_URI_PREFIX${validPayload.dropLast(2)}==",
      "plus" to "$POPOPX_PECS_CRED_URI_PREFIX${validPayload.dropLast(1)}+",
      "slash" to "$POPOPX_PECS_CRED_URI_PREFIX${validPayload.dropLast(1)}/",
      "space" to "$POPOPX_PECS_CRED_URI_PREFIX${validPayload.take(10)} ${validPayload.drop(10)}",
      "percent" to "$POPOPX_PECS_CRED_URI_PREFIX${validPayload.take(10)}%2D${validPayload.drop(10)}",
    )) {
      val payloadLength = mutated.length - POPOPX_PECS_CRED_URI_PREFIX.length
      assertTrue(
        payloadLength in 223..226,
        "[$label] the case must keep the payload far below the size ceiling, was $payloadLength",
      )
      assertRejected(
        mutated,
        PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
        PopopxPecsCredentialUriStage.PARSE,
        PopopxPecsCredentialUriDetail.INVALID_BASE64URL,
        trustAnchor = issuerPublic,
        case = label,
      )
    }

    // len % 4 == 1 is refused by the need-arithmetic before the alphabet is consulted.
    // 223 default chars are 3 mod 4; appending two makes a 225-char payload, 1 mod 4.
    assertRejected(
      "$POPOPX_PECS_CRED_URI_PREFIX${validPayload}AA",
      PopopxPecsCredentialUriError.CREDENTIAL_URI_INVALID,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INVALID_BASE64URL,
    )
  }

  @Test
  fun decodedSizeCeilingIsTheCredentialStaticAssert() {
    // 194 decoded bytes (the 167-byte default fixture + 27): need > PECS_CRED_MAX_SIZE, the
    // C decoder's ERR_BUFFER (-5). One extra byte would still decode-fail at 168, not here.
    val oversized = credential().encoded + ByteArray(27)
    assertRejected(
      uriOf(oversized),
      PopopxPecsCredentialUriError.CREDENTIAL_INPUT_TOO_LONG,
      PopopxPecsCredentialUriStage.PARSE,
      PopopxPecsCredentialUriDetail.INPUT_TOO_LONG,
    )

    // 193 stays exactly at the ceiling and is accepted by the parser.
    assertIs<PopopxPecsCredentialUriResult.Valid>(
      popopxPecsCredentialUriValidate(
        popopxPecsCredentialUri(credential(label = "L".repeat(PopopxPecsCredential.MAX_LABEL))),
        nowSeconds = 0,
        trustAnchor = issuerPublic,
        expectedSubjectKey = subjectKey(),
      ),
    )
  }

  // MARK: - structural decode (popopx_credential_decode order)

  @Test
  fun decodeRefusalsMatchTheCredentialDecoder() {
    val valid = credential().encoded

    fun mutated(transform: (ByteArray) -> ByteArray): String = uriOf(transform(valid.copyOf()))

    assertRejected(
      uriOf(valid.copyOfRange(0, 160)),
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_LENGTH,
    )
    assertRejected(
      mutated { it[0] = 'X'.code.toByte(); it },
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_MAGIC,
    )
    assertRejected(
      mutated { it[2] = 2; it },
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_MAGIC,
    )
    assertRejected(
      mutated { it[96] = 33; it },
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_LENGTH,
    )
    assertRejected(
      uriOf(valid + byteArrayOf(0)),
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_LENGTH,
    )

    // The SELF_ISSUED flag and `issuer == subject` must agree (C: ERR_CREDENTIAL for both sides).
    assertRejected(
      mutated { it[3] = 1; it },
      PopopxPecsCredentialUriError.CREDENTIAL_PAYLOAD_INVALID,
      PopopxPecsCredentialUriStage.DECODE,
      PopopxPecsCredentialUriDetail.INVALID_CREDENTIAL,
    )
  }

  // MARK: - anchor, subject binding, signature

  @Test
  fun anchorAndSubjectBindingAreCheckedAgainstTheCallersKeys() {
    val stranger = requireNotNull(ed25519PublicKey(ByteArray(32) { (0x80 + it).toByte() }))
    val uri = popopxPecsCredentialUri(credential())

    assertRejected(
      uri,
      PopopxPecsCredentialUriError.CREDENTIAL_ANCHOR_MISMATCH,
      PopopxPecsCredentialUriStage.SIGNATURE,
      PopopxPecsCredentialUriDetail.ANCHOR_MISMATCH,
      trustAnchor = stranger,
    )

    assertRejected(
      uri,
      PopopxPecsCredentialUriError.CREDENTIAL_SUBJECT_MISMATCH,
      PopopxPecsCredentialUriStage.BINDING,
      PopopxPecsCredentialUriDetail.SUBJECT_MISMATCH,
      expectedSubject = stranger,
    )

    // The positive control: the same URI passes with the right anchor and subject.
    assertIs<PopopxPecsCredentialUriResult.Valid>(
      popopxPecsCredentialUriValidate(uri, 0, issuerPublic, subjectKey()),
    )

    // A flipped signature byte is a signature failure, not an identity one.
    assertRejected(
      uriOf(credential().encoded.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }),
      PopopxPecsCredentialUriError.CREDENTIAL_SIGNATURE_INVALID,
      PopopxPecsCredentialUriStage.SIGNATURE,
      PopopxPecsCredentialUriDetail.INVALID_SIGNATURE,
    )
  }

  // MARK: - Strategy 2 identity gate before the signature

  @Test
  fun mixedTorsionSubjectsAreIdentityFailuresNotSignatureFailures() {
    for (caseId in listOf("D1_mixed8_ground_sig", "G1_mixed2_ground_sig", "G3_mixed4_ground_sig")) {
      val mixed = corpusKey(caseId)
      val subject = credential(subject = mixed)
      // BC oracle: the issuer's signature over the prefix is mathematically valid under this
      // credential, so only the identity gate can be what refuses it.
      assertTrue(ed25519Verify(issuerPublic, subject.encodedPrefix, subject.signature), caseId)
      val rejection = rejected(
        popopxPecsCredentialUriValidate(popopxPecsCredentialUri(subject), 0, issuerPublic, mixed),
      )
      assertEquals(PopopxPecsCredentialUriError.CREDENTIAL_IDENTITY_INELIGIBLE, rejection.error, caseId)
      assertEquals(PopopxPecsCredentialUriStage.IDENTITY, rejection.stage, caseId)
      assertEquals(PopopxPecsCredentialUriDetail.IDENTITY_INELIGIBLE, rejection.detail, caseId)
    }

    // An ineligible issuer is refused at the identity stage even though the signature is all
    // zeros: eligibility runs strictly before signature verification, the C core's order.
    val mixed = corpusKey("D1_mixed8_ground_sig")
    val record =
      PopopxPecsCredential.encodePrefix(
        flags = 0x01,
        capabilities = 1,
        serial = 1,
        notBeforeSeconds = 0,
        notAfterSeconds = 0,
        issuer = mixed,
        subject = mixed,
        label = "x".encodeToByteArray(),
      ) + ByteArray(64)
    val rejection = rejected(popopxPecsCredentialUriValidate(uriOf(record), 0, mixed))
    assertEquals(PopopxPecsCredentialUriError.CREDENTIAL_IDENTITY_INELIGIBLE, rejection.error)
    assertEquals(PopopxPecsCredentialUriStage.IDENTITY, rejection.stage)
  }

  // MARK: - the C validity window

  @Test
  fun validityWindowFollowsTheCoreComparisons() {
    val uri = popopxPecsCredentialUri(credential(notAfter = 1_000))

    // not_after != 0 && now > not_after refuses; equality still passes.
    assertRejected(
      uri,
      PopopxPecsCredentialUriError.CREDENTIAL_EXPIRED,
      PopopxPecsCredentialUriStage.EXPIRY,
      PopopxPecsCredentialUriDetail.EXPIRED,
      nowSeconds = 1_001,
    )
    assertIs<PopopxPecsCredentialUriResult.Valid>(
      popopxPecsCredentialUriValidate(uri, 1_000, issuerPublic, subjectKey()),
    )
    // now == 0 is the C "clockless" convention: 0 > not_after is never true.
    assertIs<PopopxPecsCredentialUriResult.Valid>(
      popopxPecsCredentialUriValidate(uri, 0, issuerPublic, subjectKey()),
    )

    val windowed = popopxPecsCredentialUri(credential(notBefore = 500, notAfter = 1_000))
    assertRejected(
      windowed,
      PopopxPecsCredentialUriError.CREDENTIAL_NOT_YET_VALID,
      PopopxPecsCredentialUriStage.EXPIRY,
      PopopxPecsCredentialUriDetail.NOT_YET_VALID,
      nowSeconds = 499,
    )
    assertIs<PopopxPecsCredentialUriResult.Valid>(
      popopxPecsCredentialUriValidate(windowed, 500, issuerPublic, subjectKey()),
    )
  }

  // MARK: - pairing completion and the replay ring

  /** The offer's device key: the corpus's prime key, distinct from the default credential subject. */
  private fun deviceKey(): ByteArray = corpusKey("A1_prime_key_valid_sig")

  private fun offer(): PopopxPecsPairOffer = requireNotNull(
    PopopxPecsPairOffer.fromRecord(deviceKey(), ByteArray(16) { (0xA0 + it).toByte() }, 2_000),
  )

  @Test
  fun completionConsumesTheChallengeAndRefusesAReplay() {
    val target = offer()
    assertFalse(target.devicePublicKey.contentEquals(subjectKey()), "fixture keys must differ")
    val credential = credential(subject = target.devicePublicKey, notAfter = 2_000)
    val uri = popopxPecsCredentialUri(credential)

    val completed = assertIs<PopopxPecsCredentialPairingResult.Completed>(
      popopxPecsCompleteCredentialPairing(uri.encodeToByteArray(), target, issuerPublic, 1_500, PopopxPecsPairUsedRing.EMPTY),
    )
    assertEquals(credential.encoded.toList(), completed.credential.encoded.toList())
    assertEquals(target.binding, completed.binding)
    assertTrue(completed.consumedRing.contains(target.binding))
    assertEquals(1, completed.consumedRing.toList().size)

    // Second completion against the consumed ring: POPOPX_ERR_REPLAY (-4), replay stage.
    val replay = assertIs<PopopxPecsCredentialPairingResult.Rejected>(
      popopxPecsCompleteCredentialPairing(
        uri.encodeToByteArray(), target, issuerPublic, 1_500, completed.consumedRing,
      ),
    )
    assertEquals(PopopxPecsCredentialUriError.CREDENTIAL_REPLAY, replay.error)
    assertEquals(PopopxPecsCredentialUriStage.REPLAY, replay.stage)
    assertEquals(PopopxPecsCredentialUriDetail.REPLAY, replay.detail)
    assertEquals(-4, replay.error.coreRc)

    // Replay-first must not mask validity on a fresh ring: a tampered URI is still a signature
    // rejection, not a replay.
    val tampered = uriOf(credential.encoded.copyOf().also { it[2 + 5] = (it[2 + 5].toInt() xor 4).toByte() })
    val tamperedResult = assertIs<PopopxPecsCredentialPairingResult.Rejected>(
      popopxPecsCompleteCredentialPairing(
        tampered.encodeToByteArray(), target, issuerPublic, 1_500, PopopxPecsPairUsedRing.EMPTY,
      ),
    )
    assertEquals(PopopxPecsCredentialUriStage.SIGNATURE, tamperedResult.stage)

    // A credential minted for another subject never completes this offer's pairing.
    val foreign = credential(subject = subjectKey(), notAfter = 2_000)
    val foreignResult = assertIs<PopopxPecsCredentialPairingResult.Rejected>(
      popopxPecsCompleteCredentialPairing(
        popopxPecsCredentialUri(foreign).encodeToByteArray(),
        target,
        issuerPublic,
        1_500,
        PopopxPecsPairUsedRing.EMPTY,
      ),
    )
    assertEquals(PopopxPecsCredentialUriError.CREDENTIAL_SUBJECT_MISMATCH, foreignResult.error)
    assertEquals(PopopxPecsCredentialUriStage.BINDING, foreignResult.stage)
  }

  // MARK: - fail-closed core loss

  @Test
  fun unavailableCoreFailsClosedAtIdentityAndSignatureStages() {
    val uri = popopxPecsCredentialUri(credential())
    val real = popopxPecsIdentityBridge()
    val previous = popopxPecsIdentityBridgeOverride
    try {
      popopxPecsIdentityBridgeOverride =
        object : PopopxPecsIdentityBridge {
          override fun eligible(publicKey: ByteArray) =
            PopopxPecsIdentityVerdict.Unavailable("simulated missing core")

          override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray) =
            PopopxPecsVerifyVerdict.Unavailable("simulated missing core")
        }
      val identityLoss = rejected(popopxPecsCredentialUriValidate(uri, 0, issuerPublic))
      assertEquals(PopopxPecsCredentialUriError.CREDENTIAL_IDENTITY_CORE_UNAVAILABLE, identityLoss.error)
      assertEquals(PopopxPecsCredentialUriDetail.IDENTITY_CORE_UNAVAILABLE, identityLoss.detail)
      assertNull(identityLoss.error.coreRc, "client-side loss carries no C return code")

      // Eligibility works, verification does not: the signature stage fails closed on its own.
      popopxPecsIdentityBridgeOverride =
        object : PopopxPecsIdentityBridge {
          override fun eligible(publicKey: ByteArray) = real.eligible(publicKey)

          override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray) =
            PopopxPecsVerifyVerdict.Unavailable("simulated missing core")
        }
      val signatureLoss = rejected(popopxPecsCredentialUriValidate(uri, 0, issuerPublic))
      assertEquals(PopopxPecsCredentialUriError.CREDENTIAL_SIGNATURE_CORE_UNAVAILABLE, signatureLoss.error)
      assertEquals(PopopxPecsCredentialUriStage.SIGNATURE, signatureLoss.stage)
      assertEquals(PopopxPecsCredentialUriDetail.SIGNATURE_CORE_UNAVAILABLE, signatureLoss.detail)

      // The helper the GATT lane runs has the same fail-closed signature surface.
      assertEquals(
        PopopxPecsArtifactFailure.SIGNATURE_CORE_UNAVAILABLE,
        popopxPecsVerifyCredential(credential(), issuerPublic, nowSeconds = 1),
      )
    } finally {
      popopxPecsIdentityBridgeOverride = previous
    }

    // Restored bridge: the same URI verifies.
    assertIs<PopopxPecsCredentialUriResult.Valid>(
      popopxPecsCredentialUriValidate(uri, 0, issuerPublic, subjectKey()),
    )
  }

  @Test
  fun base64EncodeNeverPadsThePayload() {
    // A sanity pin that the wire encoder is the unpadded variant, with a control: the padded
    // standard-alphabet form would not parse.
    val record = ByteArray(4) { (0x10 + it).toByte() }
    assertEquals(6, base64UrlEncode(record).length, "4 bytes -> 6 unpadded chars")
    assertFalse(base64UrlEncode(record).contains('='))
    assertTrue(base64Encode(record).contains('='), "control: the standard form pads")
  }
}
