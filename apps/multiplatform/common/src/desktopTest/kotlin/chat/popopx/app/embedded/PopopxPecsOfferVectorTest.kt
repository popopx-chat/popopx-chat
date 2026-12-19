package chat.popopx.app.embedded

import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.embedded.PopopxPecsOfferDetail
import chat.popopx.common.embedded.PopopxPecsOfferError
import chat.popopx.common.embedded.PopopxPecsOfferInputLayer
import chat.popopx.common.embedded.PopopxPecsOfferResult
import chat.popopx.common.embedded.PopopxPecsOfferStage
import chat.popopx.common.embedded.popopxPecsOfferValidate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Consumes the audited Embedded corpus byte-identically (no hand-written second copy): the two
// resources are the files whose SHA-256s are pinned in docs/embedded/round-h-offer-contract-lock.md
// and whose digest is carried inside the manifest. Every vector is executed through the production
// validator with the corpus's own now_s and the trusted context key; the two GATT transport vectors
// that no host test can produce are recorded as NOT_EXECUTABLE_IN_ANDROID_HOST_TEST, never counted
// as passes.

private const val MANIFEST_RESOURCE = "/offer-contract-manifest.json"
private const val VECTORS_RESOURCE = "/offer-contract-vectors.json"

private const val PINNED_MANIFEST_SHA256 = "cd6787d7a8082cb05565c74f9e685ddc876b7af6249fc0d5bd45118f876eb914"
private const val PINNED_VECTORS_SHA256 = "278e014ae24984a6322a86106679cc135759a555258fb8b2911fece1e761f6c1"
private const val PINNED_EMBEDDED_COMMIT = "d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11"
private const val PINNED_TRUSTED_KEY = "ed54a59fb1ac3a51239351362941b868e85a60e3d7b2485d828821dc7a69c279"

private val TRANSPORT_ONLY = setOf("negative_gatt_read_failed", "negative_gatt_disconnected")
// Round I-B1 contract delta: Strategy 2 evaluates the peer key's identity eligibility before the
// signature. Exactly one audited row flips a key byte into an encoding that is no longer an
// eligible Ed25519 identity, so its refusal class moves SIGNATURE -> IDENTITY. The corpus files
// stay byte-identical to their audit pins; the delta is enumerated here, and the post-loop
// accounting proves it fired exactly once, so any second drift fails loudly.
private val IDENTITY_GATE_DELTA = setOf("negative_tampered_pubkey")
private val STAGE_COLUMNS =
  listOf("expected_parse", "expected_decode", "expected_signature", "expected_expiry", "expected_identity_binding")

private fun resourceBytes(name: String): ByteArray =
  requireNotNull(object {}.javaClass.getResourceAsStream(name)) { "missing resource $name" }.use { it.readBytes() }

private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean
private fun JsonObject.number(key: String): Long = getValue(key).jsonPrimitive.long
private fun JsonObject.integer(key: String): Int = getValue(key).jsonPrimitive.int
private fun JsonObject.optionalRc(key: String): Int? = getValue(key).jsonPrimitive.intOrNull

private class CorpusVector(val raw: JsonObject) {
  val id: String = raw.string("id")
  val category: String = raw.string("category")
  val layer: PopopxPecsOfferInputLayer = PopopxPecsOfferInputLayer.valueOf(raw.string("input_layer"))
  val executableInCore: Boolean = raw.flag("executable_in_core")
  val nowSeconds: Long = raw.number("now_s")
  val rawLength: Int = raw.integer("raw_input_len")
  val rawSha256: String = raw.string("raw_input_sha256")
  val expectedFinal: String = raw.string("expected_final_result")
  val expectedError: String = raw.string("expected_error")
  val expectedRc: Int? = raw.optionalRc("expected_core_rc")
  val expectedIdentity: JsonObject? = raw["expected_identity"]?.jsonObject

  fun bytes(): ByteArray =
    if (rawLength == 0) ByteArray(0) else requireNotNull(hexDecode(raw.string("raw_input_hex"), 4096))

  fun failedColumn(): String? = STAGE_COLUMNS.firstOrNull { raw.string(it) == "REJECT" }
}

private fun loadVectors(): List<CorpusVector> =
  (Json.parseToJsonElement(String(resourceBytes(VECTORS_RESOURCE), Charsets.UTF_8))
    .jsonObject.getValue("vectors") as JsonArray).map { CorpusVector(it.jsonObject) }

class PopopxPecsOfferVectorTest {
  @Test
  fun theCorpusFilesAreTheAuditedOnesAndInternallyConsistent() {
    val manifestBytes = resourceBytes(MANIFEST_RESOURCE)
    val vectorsBytes = resourceBytes(VECTORS_RESOURCE)
    assertEquals(PINNED_MANIFEST_SHA256, sha256Hex(manifestBytes), "manifest file SHA-256")
    assertEquals(PINNED_VECTORS_SHA256, sha256Hex(vectorsBytes), "vectors file SHA-256")

    val manifest = Json.parseToJsonElement(String(manifestBytes, Charsets.UTF_8)).jsonObject
    assertEquals(PINNED_EMBEDDED_COMMIT, manifest.string("embedded_commit"))
    val generator = manifest.getValue("generator").jsonObject
    assertEquals("embedded-offer-vector-generator", generator.string("name"))
    assertEquals("1.0.0", generator.string("version"))
    val digest = manifest.getValue("digest").jsonObject
    assertEquals("SHA-256", digest.string("algorithm"))
    assertEquals(PINNED_VECTORS_SHA256, digest.string("vectors_sha256"), "manifest digest == audited vectors file")
    assertEquals(
      PINNED_TRUSTED_KEY,
      manifest.getValue("trusted_context").jsonObject.string("device_public_key_hex"),
    )
    assertEquals(47, manifest.integer("vector_count"))
    assertEquals(8, manifest.integer("positive_count"))
    assertEquals(39, manifest.integer("negative_count"))
    assertEquals(44, manifest.integer("core_executable_count"))
    assertEquals(3, manifest.integer("transport_declared_count"))

    val corpus = loadVectors()
    assertEquals(47, corpus.size)
    assertEquals(47, corpus.map { it.id }.toSet().size, "vector ids are unique")
    assertEquals(8, corpus.count { it.category == "positive" })
    assertEquals(39, corpus.count { it.category == "negative" })
    assertEquals(44, corpus.count { it.executableInCore })
    assertEquals(
      TRANSPORT_ONLY + "negative_trailing_nul",
      corpus.filter { !it.executableInCore }.map { it.id }.toSet(),
      "exactly the client-framing row and the two GATT transport rows are non-core",
    )
    assertEquals(47, Json.parseToJsonElement(String(vectorsBytes, Charsets.UTF_8)).jsonObject.integer("vector_count"))

    // The manifest's own copy of every expectation must agree with the vectors file field by field.
    val manifestVectors = manifest.getValue("vectors").let { it as kotlinx.serialization.json.JsonArray }
      .map { it.jsonObject }.associateBy { it.string("id") }
    assertEquals(corpus.map { it.id }.toSet(), manifestVectors.keys)
    for (vector in corpus) {
      val mirrored = manifestVectors.getValue(vector.id)
      assertEquals(vector.category, mirrored.string("category"), "${vector.id}: category")
      assertEquals(vector.layer.name, mirrored.string("input_layer"), "${vector.id}: input_layer")
      assertEquals(vector.executableInCore, mirrored.flag("executable_in_core"), "${vector.id}: executable_in_core")
      assertEquals(vector.nowSeconds, mirrored.number("now_s"), "${vector.id}: now_s")
      assertEquals(vector.rawLength, mirrored.integer("raw_input_len"), "${vector.id}: raw_input_len")
      assertEquals(vector.rawSha256, mirrored.string("raw_input_sha256"), "${vector.id}: raw_input_sha256")
      for (column in STAGE_COLUMNS) {
        assertEquals(vector.raw.string(column), mirrored.string(column), "${vector.id}: $column")
      }
      assertEquals(vector.expectedFinal, mirrored.string("expected_final_result"), "${vector.id}: final")
      assertEquals(vector.expectedError, mirrored.string("expected_error"), "${vector.id}: error")
      assertEquals(vector.expectedRc, mirrored.optionalRc("expected_core_rc"), "${vector.id}: rc")
      assertEquals(vector.raw.string("expected_core_rc_name"), mirrored.string("expected_core_rc_name"))
    }
  }

  @Test
  fun everyVectorInTheAuditedCorpusMatchesItemByItem() {
    val manifest = Json.parseToJsonElement(String(resourceBytes(MANIFEST_RESOURCE), Charsets.UTF_8)).jsonObject
    val trustedKey = requireNotNull(
      hexDecode(manifest.getValue("trusted_context").jsonObject.string("device_public_key_hex"), 32),
    )
    assertEquals(32, trustedKey.size)

    val corpus = loadVectors()
    val record = StringBuilder("ROUND-H per-vector record (executor=PopopxPecsOfferVectorTest.everyVectorInTheAuditedCorpusMatchesItemByItem)\n")
    var corePasses = 0
    var clientFramingPasses = 0
    var notExecutable = 0
    val deltasSeen = mutableSetOf<String>()

    for (vector in corpus) {
      val bytes = assertNotNull(vector.bytes(), "${vector.id}: raw_input_hex decodes")
      assertEquals(vector.rawLength, bytes.size, "${vector.id}: raw_input_len")
      assertEquals(vector.rawSha256, sha256Hex(bytes), "${vector.id}: raw_input_sha256")

      if (vector.id in TRANSPORT_ONLY) {
        // No host test can make a GATT read fail or a link drop; the row is executed as the
        // taxonomy member it names and honestly counted as not executable here.
        assertTrue(!vector.executableInCore, "${vector.id}: declared transport-only")
        assertTrue(
          vector.expectedError in setOf("OFFER_GATT_READ_FAILED", "OFFER_GATT_DISCONNECTED"),
          "${vector.id}: declares a link-layer error",
        )
        val error = PopopxPecsOfferError.valueOf(vector.expectedError)
        assertEquals(null, error.coreRc, "${vector.id}: no core rc exists for a transport fact")
        assertEquals(null, vector.expectedRc, "${vector.id}: corpus agrees the rc is null")
        notExecutable++
        record.appendLine("${vector.id} | ${vector.layer} | NOT_EXECUTABLE_IN_ANDROID_HOST_TEST (${error.name}; covered by PopopxPecsGattReadCorrelatorTest + link state machine)")
        continue
      }

      val result = popopxPecsOfferValidate(bytes, vector.layer, vector.nowSeconds, trustedKey)
      val failedColumn = vector.failedColumn()

      if (vector.executableInCore) {
        // Corpus coherence: a REJECT column exists exactly when the final result is REJECT.
        assertEquals(failedColumn == null, vector.expectedFinal == "ACCEPT", "${vector.id}: column/final coherence")
        when (result) {
          is PopopxPecsOfferResult.Valid -> {
            assertEquals(null, failedColumn, "${vector.id}: expected ${failedColumn} REJECT, the validator accepted")
            assertEquals("ACCEPT", vector.expectedFinal)
            assertEquals("OFFER_OK", vector.expectedError, "${vector.id}: accepted error name")
            assertEquals(0, vector.expectedRc, "${vector.id}: accepted rc")
            val identity = assertNotNull(vector.expectedIdentity, "${vector.id}: accept rows carry binding digests")
            assertEquals(identity.string("peer_pub_hex"), chat.popopx.common.crypto.hexEncode(result.offer.devicePublicKey), "${vector.id}: peer_pub")
            assertEquals(identity.string("pairing_id_hex"), result.offer.binding.pairingIdHex, "${vector.id}: pairing_id")
            assertEquals(identity.string("offer_nonce_hash_hex"), result.offer.binding.offerNonceHashHex, "${vector.id}: nonce_hash")
          }
          is PopopxPecsOfferResult.Rejected -> {
            val column = assertNotNull(failedColumn, "${vector.id}: validator rejected but the corpus expects ACCEPT")
            assertEquals("REJECT", vector.expectedFinal)
            if (vector.id in IDENTITY_GATE_DELTA) {
              assertEquals(
                PopopxPecsOfferError.OFFER_IDENTITY_INELIGIBLE,
                result.error,
                "${vector.id}: Round I-B1 identity gate precedes the signature for an ineligible key",
              )
              assertEquals(PopopxPecsOfferDetail.IDENTITY_INELIGIBLE, result.detail, "${vector.id}: detail")
              assertEquals(PopopxPecsOfferStage.IDENTITY, result.stage, "${vector.id}: gate attribution")
              deltasSeen += vector.id
            } else {
              assertEquals(vector.expectedError, result.error.name, "${vector.id}: error name")
              assertEquals(stageForColumn(column, vector), result.stage, "${vector.id}: failure stage (first REJECT column = $column)")
            }
            assertEquals(vector.expectedRc, result.error.coreRc, "${vector.id}: core rc")
          }
        }
        corePasses++
        record.appendLine("${vector.id} | ${vector.layer} | core | ${vector.expectedFinal} ${vector.expectedError} rc=${vector.expectedRc} | PASS")
        continue
      }

      // The only non-core row a host test can execute: GATT framing (NUL trailer) refuses before
      // any parse, with a null core rc — the client-side boundary, not a core verdict.
      assertEquals("negative_trailing_nul", vector.id)
      val rejected = assertIs<PopopxPecsOfferResult.Rejected>(result, "${vector.id}: client framing must reject")
      assertEquals(vector.expectedError, rejected.error.name, "${vector.id}: error name")
      assertEquals(PopopxPecsOfferStage.FRAMING, rejected.stage, "${vector.id}: framing stage")
      assertEquals(PopopxPecsOfferDetail.VALUE_INVALID, rejected.detail, "${vector.id}: NUL trailer detail")
      assertEquals(vector.expectedRc, rejected.error.coreRc, "${vector.id}: no core rc")
      clientFramingPasses++
      record.appendLine("${vector.id} | ${vector.layer} | client-framing | ${vector.expectedFinal} ${vector.expectedError} rc=null | PASS")
    }

    assertEquals(44, corePasses, "all 44 core-executable vectors executed and passed")
    assertEquals(1, clientFramingPasses)
    assertEquals(2, notExecutable)
    assertEquals(IDENTITY_GATE_DELTA, deltasSeen, "the enumerated I-B1 identity-gate delta fired exactly once")
    assertEquals(47, corePasses + clientFramingPasses + notExecutable)
    println(record)
  }

  private fun stageForColumn(column: String, vector: CorpusVector): PopopxPecsOfferStage = when (column) {
    "expected_parse" -> when (vector.id) {
      "negative_empty_value", "negative_trailing_nul", "negative_value_300_bytes" -> PopopxPecsOfferStage.FRAMING
      else -> PopopxPecsOfferStage.PARSE
    }
    "expected_decode" -> PopopxPecsOfferStage.DECODE
    "expected_signature" -> PopopxPecsOfferStage.SIGNATURE
    "expected_expiry" -> PopopxPecsOfferStage.EXPIRY
    "expected_identity_binding" -> PopopxPecsOfferStage.IDENTITY
    else -> error("unexpected column $column")
  }
}
