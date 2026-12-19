package chat.popopx.app.embedded

import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.embedded.POPOPX_PECS_PAIR_OFFER_BYTES
import chat.popopx.common.embedded.POPOPX_PECS_PAIR_MAGIC
import chat.popopx.common.embedded.PopopxPecsArtifactFailure
import chat.popopx.common.embedded.PopopxPecsIdentityBridge
import chat.popopx.common.embedded.PopopxPecsIdentityReason
import chat.popopx.common.embedded.PopopxPecsIdentityVerdict
import chat.popopx.common.embedded.PopopxPecsOfferDetail
import chat.popopx.common.embedded.PopopxPecsOfferError
import chat.popopx.common.embedded.PopopxPecsOfferInputLayer
import chat.popopx.common.embedded.PopopxPecsOfferResult
import chat.popopx.common.embedded.PopopxPecsOfferStage
import chat.popopx.common.embedded.PopopxPecsRevocationList
import chat.popopx.common.embedded.PopopxPecsVerifyVerdict
import chat.popopx.common.embedded.popopxPecsIdentityBridge
import chat.popopx.common.embedded.popopxPecsIdentityBridgeOverride
import chat.popopx.common.embedded.popopxPecsIdentityEligible
import chat.popopx.common.embedded.popopxPecsIdentityVerdictFromCode
import chat.popopx.common.embedded.popopxPecsIssueCredential
import chat.popopx.common.embedded.popopxPecsOfferValidate
import chat.popopx.common.embedded.popopxPecsVerifyCredential
import chat.popopx.common.embedded.popopxPecsVerifyRevocationList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

// Round I-B1: Strategy 2 identity eligibility through the shared PECS C core, exercised on the
// desktop JVM through the same JNI marshaling file the Android build compiles
// (`tools/pecs-identity/build-host.sh`). The corpus is byte-identical to the Embedded C suite
// (`tests/interop/ed25519-identity-eligibility/vectors.tsv`), so C_CORE == this JNI bridge.
class PopopxPecsIdentityEligibilityTest {
  private data class Vector(
    val caseId: String,
    val category: String,
    val pkLen: Int,
    val pkHex: String,
    val expectedEligibility: String,
    val expectedReason: String,
    val sigHex: String,
    val msgHex: String,
    val sigResult: String,
  )

  private fun loadVectors(): List<Vector> {
    val stream =
      javaClass.classLoader.getResourceAsStream("pecs-identity-eligibility-vectors.tsv")
        ?: error("pecs-identity-eligibility-vectors.tsv missing from test resources")
    return stream.bufferedReader().readLines().drop(1).filter { it.isNotBlank() }.map { line ->
      val f = line.split('\t')
      assertEquals(11, f.size, "malformed vector row: $line")
      Vector(
        caseId = f[0],
        category = f[1],
        pkLen = f[2].toInt(),
        pkHex = f[3],
        expectedEligibility = f[5],
        expectedReason = f[6],
        sigHex = f[7],
        msgHex = f[8],
        sigResult = f[9],
      )
    }
  }

  private fun keyOf(v: Vector): ByteArray =
    if (v.pkLen == 0) ByteArray(0) else requireNotNull(hexDecode(v.pkHex, 64))

  @Test
  fun everyVectorMatchesTheSharedCore() {
    val vectors = loadVectors()
    assertEquals(22, vectors.size)
    var rejected = 0
    val reasons = mutableSetOf<PopopxPecsIdentityReason>()
    for (v in vectors) {
      val verdict = popopxPecsIdentityEligible(keyOf(v))
      if (v.expectedEligibility == "eligible") {
        assertIs<PopopxPecsIdentityVerdict.Eligible>(verdict, v.caseId)
      } else {
        rejected++
        val ineligible = assertIs<PopopxPecsIdentityVerdict.Ineligible>(verdict, v.caseId)
        assertEquals(v.expectedReason, ineligible.reason.name, v.caseId)
        reasons += ineligible.reason
      }
    }
    assertEquals(16, rejected)
    assertEquals(
      setOf(
        PopopxPecsIdentityReason.INVALID_LENGTH,
        PopopxPecsIdentityReason.NON_CANONICAL,
        PopopxPecsIdentityReason.INVALID_POINT,
        PopopxPecsIdentityReason.IDENTITY,
        PopopxPecsIdentityReason.SMALL_ORDER,
        PopopxPecsIdentityReason.NOT_PRIME_ORDER,
      ),
      reasons,
    )
  }

  @Test
  fun mixedTorsionGroundSignaturesVerifyYetFailIdentityAcceptance() {
    // The strictest separation evidence: keys with a ground component pass BouncyCastle intake
    // and their signatures verify mathematically, yet the shared core refuses them as identities.
    // (Identity/small-order/non-canonical rows also "verify" in the lenient C core, but BC rejects
    // them at public-key intake, so BC can only be the oracle for the mixed-torsion rows.)
    val byId = loadVectors().associateBy { it.caseId }
    val mixed = listOf("D1_mixed8_ground_sig", "G1_mixed2_ground_sig", "G3_mixed4_ground_sig")
    for (caseId in mixed) {
      val v = requireNotNull(byId[caseId])
      assertEquals("verifies", v.sigResult, caseId)
      assertEquals("reject", v.expectedEligibility, caseId)
      val pk = keyOf(v)
      val sig = requireNotNull(hexDecode(v.sigHex, 64))
      val msg = requireNotNull(hexDecode(v.msgHex, 512))
      // BouncyCastle oracle: the signature is mathematically valid under this key...
      assertTrue(ed25519Verify(pk, msg, sig), "$caseId: signature should verify")
      // ...while the identity itself is not acceptable.
      val ineligible =
        assertIs<PopopxPecsIdentityVerdict.Ineligible>(popopxPecsIdentityEligible(pk), caseId)
      assertEquals(PopopxPecsIdentityReason.NOT_PRIME_ORDER, ineligible.reason, caseId)
    }
  }

  private fun offerRecord(publicKey: ByteArray): ByteArray {
    val record = ByteArray(POPOPX_PECS_PAIR_OFFER_BYTES)
    record[0] = POPOPX_PECS_PAIR_MAGIC.toByte()
    publicKey.copyInto(record, 1)
    return record
  }

  @Test
  fun offerGateRejectsIneligibleKeysAtIdentityStage() {
    val byId = loadVectors().associateBy { it.caseId }
    val cases =
      mapOf(
        "B1_identity_forged" to PopopxPecsIdentityReason.IDENTITY,
        "C2_order4_forged" to PopopxPecsIdentityReason.SMALL_ORDER,
        "D1_mixed8_ground_sig" to PopopxPecsIdentityReason.NOT_PRIME_ORDER,
        "E1_noncanon_identity" to PopopxPecsIdentityReason.NON_CANONICAL,
        "F1_invalid_y2" to PopopxPecsIdentityReason.INVALID_POINT,
      )
    for ((caseId, _) in cases) {
      val v = requireNotNull(byId[caseId])
      val result =
        popopxPecsOfferValidate(
          offerRecord(keyOf(v)),
          PopopxPecsOfferInputLayer.SIGNED_OFFER_BYTES,
          nowSeconds = 0,
        )
      val rejected = assertIs<PopopxPecsOfferResult.Rejected>(result, caseId)
      assertEquals(PopopxPecsOfferError.OFFER_IDENTITY_INELIGIBLE, rejected.error, caseId)
      assertEquals(PopopxPecsOfferStage.IDENTITY, rejected.stage, caseId)
      assertEquals(PopopxPecsOfferDetail.IDENTITY_INELIGIBLE, rejected.detail, caseId)
    }
    // Positive control: an eligible key passes the identity stage and fails later, at the
    // signature gate (the record's signature is all zeros), proving the gate order.
    val eligible = requireNotNull(byId["A0_rfc8032_test1"])
    val control =
      popopxPecsOfferValidate(
        offerRecord(keyOf(eligible)),
        PopopxPecsOfferInputLayer.SIGNED_OFFER_BYTES,
        nowSeconds = 0,
      )
    val controlRejected = assertIs<PopopxPecsOfferResult.Rejected>(control)
    assertEquals(PopopxPecsOfferError.OFFER_SIGNATURE_INVALID, controlRejected.error)
    assertEquals(PopopxPecsOfferStage.SIGNATURE, controlRejected.stage)
  }

  @Test
  fun credentialWithValidSignatureOverMixedSubjectIsRejectedByIdentity() {
    val mixed = requireNotNull(loadVectors().firstOrNull { it.caseId == "D1_mixed8_ground_sig" })
    val issuerSeed = ByteArray(32) { (0x40 + it).toByte() }
    val issuerPub = requireNotNull(ed25519PublicKey(issuerSeed))
    val credential =
      requireNotNull(
        popopxPecsIssueCredential(
          issuerSeed = issuerSeed,
          issuerPublicKey = issuerPub,
          subjectPublicKey = keyOf(mixed),
          capabilities = 1,
          serial = 9,
          notBeforeSeconds = 0,
          notAfterSeconds = 0,
          label = "i-b1".encodeToByteArray(),
        ),
      )
    // The issuer's signature is mathematically valid over the credential prefix...
    assertTrue(ed25519Verify(issuerPub, credential.encodedPrefix, credential.signature))
    // ...but the mixed-torsion subject is not an acceptable device identity.
    assertEquals(
      PopopxPecsArtifactFailure.IDENTITY_INELIGIBLE,
      popopxPecsVerifyCredential(credential, issuerPub, nowSeconds = 1),
    )
  }

  @Test
  fun crlGateRejectsIneligibleAnchorBeforeSignature() {
    val mixed = requireNotNull(loadVectors().firstOrNull { it.caseId == "D1_mixed8_ground_sig" })
    val anchor = keyOf(mixed)
    val list =
      PopopxPecsRevocationList(
        epoch = 1,
        issuedAtSeconds = 0,
        ttlSeconds = 0,
        issuer = anchor,
        entries = emptyList(),
        signature = ByteArray(64),
      )
    // The all-zero signature would normally fail the signature gate; identity ordering must
    // report the anchor's ineligibility first.
    assertEquals(
      PopopxPecsArtifactFailure.IDENTITY_INELIGIBLE,
      popopxPecsVerifyRevocationList(list, anchor, nowSeconds = 1),
    )
  }

  @Test
  fun productionGatesFailClosedWhenSharedCoreUnavailable() {
    val prime = requireNotNull(loadVectors().firstOrNull { it.caseId == "A1_prime_key_valid_sig" })
    val primeKey = keyOf(prime)
    val issuerSeed = ByteArray(32) { (0x40 + it).toByte() }
    val issuerPub = requireNotNull(ed25519PublicKey(issuerSeed))
    val credential =
      requireNotNull(
        popopxPecsIssueCredential(
          issuerSeed, issuerPub, primeKey, 1, 1, 0, 0, "i-b1".encodeToByteArray(),
        ),
      )
    val crl =
      PopopxPecsRevocationList(
        epoch = 1, issuedAtSeconds = 0, ttlSeconds = 0, issuer = issuerPub,
        entries = emptyList(), signature = ByteArray(64),
      )
    val previous = popopxPecsIdentityBridgeOverride
    popopxPecsIdentityBridgeOverride =
      object : PopopxPecsIdentityBridge {
        override fun eligible(publicKey: ByteArray) =
          PopopxPecsIdentityVerdict.Unavailable("simulated missing core")

        override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray) =
          PopopxPecsVerifyVerdict.Unavailable("simulated missing core")
      }
    try {
      val offer =
        popopxPecsOfferValidate(
          offerRecord(primeKey),
          PopopxPecsOfferInputLayer.SIGNED_OFFER_BYTES,
          nowSeconds = 0,
        )
      val rejected = assertIs<PopopxPecsOfferResult.Rejected>(offer)
      assertEquals(PopopxPecsOfferError.OFFER_IDENTITY_CORE_UNAVAILABLE, rejected.error)
      assertEquals(PopopxPecsOfferDetail.IDENTITY_CORE_UNAVAILABLE, rejected.detail)

      assertEquals(
        PopopxPecsArtifactFailure.IDENTITY_CORE_UNAVAILABLE,
        popopxPecsVerifyCredential(credential, issuerPub, nowSeconds = 1),
      )
      assertEquals(
        PopopxPecsArtifactFailure.IDENTITY_CORE_UNAVAILABLE,
        popopxPecsVerifyRevocationList(crl, issuerPub, nowSeconds = 1),
      )
    } finally {
      popopxPecsIdentityBridgeOverride = previous
    }
    // Restored bridge: the same credential now reaches the signature/time stages instead.
    assertEquals(null, popopxPecsVerifyCredential(credential, issuerPub, nowSeconds = 1))
  }

  @Test
  fun jniCodeMappingIsStable() {
    assertIs<PopopxPecsIdentityVerdict.Eligible>(popopxPecsIdentityVerdictFromCode(0))
    for (reason in PopopxPecsIdentityReason.entries) {
      val verdict = popopxPecsIdentityVerdictFromCode(reason.code)
      assertEquals(reason, assertIs<PopopxPecsIdentityVerdict.Ineligible>(verdict).reason)
    }
    assertIs<PopopxPecsIdentityVerdict.Unavailable>(popopxPecsIdentityVerdictFromCode(-1))
    assertIs<PopopxPecsIdentityVerdict.Unavailable>(popopxPecsIdentityVerdictFromCode(99))
    // The bridge in this lane is the real host build; a regression to a dormant lane shows up
    // here as Unavailable and fails the corpus test above with a clear message.
    assertIs<PopopxPecsIdentityVerdict.Eligible>(
      popopxPecsIdentityEligible(
        requireNotNull(hexDecode("5866666666666666666666666666666666666666666666666666666666666666", 64)),
      ),
    )
  }
}
