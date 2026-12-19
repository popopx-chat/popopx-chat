package chat.popopx.common.localai

import chat.popopx.common.crypto.base64Decode
import chat.popopx.common.crypto.ed25519Verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * The signed catalog of downloadable MNN models — the iOS `PopopxMNNBundledCatalog` envelope,
 * byte for byte (apps/ios/Shared/Model/Coordination/PopopxMNNBundledCatalog.swift).
 *
 * This is the whole "catalog" the app ships: three Apache-2.0 MNN repositories on Hugging Face —
 * the MNN-Pocket-0.3B light tier first, then the two Qwen3 tiers — each carrying the exact byte
 * size and SHA-256 of every required file. The payload is signed with Ed25519 under
 * `mnn-catalog-v1`; the verifier refuses anything else, so editing the embedded string cannot
 * smuggle a different model past the pin. No weight bytes live here.
 *
 * The envelope was re-signed when the light tier was added (recipe:
 * apps/ios/Vendor/mnn/README.md; the private seed lives outside the repo). One more model, same
 * pin, same canonical serialisation. The iOS catalog still embeds the two-model envelope and must
 * adopt these exact bytes — two platforms trusting two different signed blobs would drift the
 * moment one model is republished.
 */
object PopopxMnnCatalog {
  /**
   * Compact envelope JSON: `{"keyId","payload","sig"}` with the manifest base64-encoded.
   * The `\/` sequences are JSON escapes of the payload/signature base64 — the parser resolves
   * them; the string is copied verbatim so the signed bytes stay the signed bytes.
   */
  val envelopeJson: String =
    """{"keyId":"mnn-catalog-v1","payload":"eyJnZW5lcmF0ZWRBdE1zIjoxNzk2OTE0MTUwOTgyLCJtb2RlbHMiOlt7ImNvbnRleHRMZW5ndGgiOjQwOTYwLCJkaXNwbGF5TmFtZSI6Ik1OTi1Qb2NrZXQtMC4zQiIsImZpbGVzIjpbeyJieXRlcyI6NTAyLCJwYXRoIjoiY29uZmlnLmpzb24iLCJzaGEyNTYiOiI4MDEzMTFkMDQ2MWRjZWZmYjRmZTA2ZjcxYTM4YjhmZmI5NjE2MDIyNjI2MTA5NTM3ZDMzNDNlY2M3NDc2MTlmIiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9NTk4tUG9ja2V0LTAuM0ItTU5OXC9yZXNvbHZlXC9tYWluXC9jb25maWcuanNvbiJ9LHsiYnl0ZXMiOjMyMzcsInBhdGgiOiJsbG1fY29uZmlnLmpzb24iLCJzaGEyNTYiOiI2NGUxYjlmYzU5MDVmYzllOTFhOGIyMDA3YzIyNWI3MGRjODJmZmIxODNlY2RiNGJmYzI4ZTAxYWM0MmFkYzQ1IiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9NTk4tUG9ja2V0LTAuM0ItTU5OXC9yZXNvbHZlXC9tYWluXC9sbG1fY29uZmlnLmpzb24ifSx7ImJ5dGVzIjo5NTMxMTIsInBhdGgiOiJsbG0ubW5uIiwic2hhMjU2IjoiZDQyYTdkOWM3MTUyYjQ1YjJiNjgwNWY5YTVhYjZkZDk1YzQ4NWFkNzE4YmU4OGVjNzIzMDg3ZDRmNWQ3MWQ3YyIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvTU5OLVBvY2tldC0wLjNCLU1OTlwvcmVzb2x2ZVwvbWFpblwvbGxtLm1ubiJ9LHsiYnl0ZXMiOjE3MTQ4MTMzMCwicGF0aCI6ImxsbS5tbm4ud2VpZ2h0Iiwic2hhMjU2IjoiYzllMGYyOTUwNzE4YzA1N2FlYjJjMjBlNWI4ZGQ2NjljZDAyNDc3YzZjMzU1YjQ2ZDE1MzI1NmEzMTJhMjQ4ZCIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvTU5OLVBvY2tldC0wLjNCLU1OTlwvcmVzb2x2ZVwvbWFpblwvbGxtLm1ubi53ZWlnaHQifSx7ImJ5dGVzIjoxNzEwODYxLCJwYXRoIjoidG9rZW5pemVyLm10b2siLCJzaGEyNTYiOiI5ZjgwNmNhZDg4ZThiZTgyZTBjYTM4Njg5MDNmMzUyOGViMWZmY2JlNGRlMTQzN2UyMDU0OWI5NGZjY2I0NDQwIiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9NTk4tUG9ja2V0LTAuM0ItTU5OXC9yZXNvbHZlXC9tYWluXC90b2tlbml6ZXIubXRvayJ9XSwiaWQiOiJtbm4tcG9ja2V0LTAuM2IiLCJsaWNlbnNlIjoiQXBhY2hlLTIuMCIsInBhcmFtZXRlcnNCaWxsaW9uIjowLjMsInF1YW50aXphdGlvbiI6IklOVDQgVzRBMTYgUUFULCBncm91cCA2NCJ9LHsiY29udGV4dExlbmd0aCI6NDA5NjAsImRpc3BsYXlOYW1lIjoiUXdlbjMgMS43QiDCtyA0LWJpdCIsImZpbGVzIjpbeyJieXRlcyI6NDU3LCJwYXRoIjoiY29uZmlnLmpzb24iLCJzaGEyNTYiOiIxMGQ3ZWQ4MWNlOTljYTMwZmZlMjA1OGM3YzdjOTdkYjE0NGQyNjZjNDE4ZmYwY2VhNGEzOGQ3ZDkwYTY3YzcxIiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9Rd2VuMy0xLjdCLU1OTlwvcmVzb2x2ZVwvbWFpblwvY29uZmlnLmpzb24ifSx7ImJ5dGVzIjo0ODY3LCJwYXRoIjoibGxtX2NvbmZpZy5qc29uIiwic2hhMjU2IjoiNzgwMTY5ZWFkZjJhZjljMzM4YjZjYjRkOWM2M2RiZDM2YjQ4MjJhOTM2YWJkODI5YzdmY2IwM2Q1OWExZDNlOSIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtMS43Qi1NTk5cL3Jlc29sdmVcL21haW5cL2xsbV9jb25maWcuanNvbiJ9LHsiYnl0ZXMiOjEyODUyNzIsInBhdGgiOiJsbG0ubW5uIiwic2hhMjU2IjoiNWZjNjQxZWI3YWJkOGE4ODRlNDY5N2NlMTIxYmRkOGJkNzBjMDNiYjg2MjE1NzcxNzc2YTM1YmNiM2I3OWZlZCIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtMS43Qi1NTk5cL3Jlc29sdmVcL21haW5cL2xsbS5tbm4ifSx7ImJ5dGVzIjoxMTI0Mjc0NjU4LCJwYXRoIjoibGxtLm1ubi53ZWlnaHQiLCJzaGEyNTYiOiIwYzdlMTE5MjkzZDNmNTBkZGM4OGQ2ODU0ZTNkYTYxZTQ0Y2ZhYjEwZjY5NmVhMDU1NTJhNmIwM2U1M2RmZWIwIiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9Rd2VuMy0xLjdCLU1OTlwvcmVzb2x2ZVwvbWFpblwvbGxtLm1ubi53ZWlnaHQifSx7ImJ5dGVzIjo0MTExNDI2LCJwYXRoIjoidG9rZW5pemVyLm10b2siLCJzaGEyNTYiOiIyNTlmNmRhNzcyYjhjMzUzNWE3Nzg0NTVmMzgyMGY1MjlkOGVkOGNjOGM4NTRkMTRiNzk5OTE3ZWQ4ZDMxOWQwIiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9Rd2VuMy0xLjdCLU1OTlwvcmVzb2x2ZVwvbWFpblwvdG9rZW5pemVyLm10b2sifV0sImlkIjoicXdlbjMtMS43Yi00Yml0IiwibGljZW5zZSI6IkFwYWNoZS0yLjAiLCJwYXJhbWV0ZXJzQmlsbGlvbiI6MS43LCJxdWFudGl6YXRpb24iOiJIUVEgNC1iaXQsIGdyb3VwIDY0In0seyJjb250ZXh0TGVuZ3RoIjo0MDk2MCwiZGlzcGxheU5hbWUiOiJRd2VuMyA0QiDCtyA0LWJpdCIsImZpbGVzIjpbeyJieXRlcyI6NDA3LCJwYXRoIjoiY29uZmlnLmpzb24iLCJzaGEyNTYiOiI1MDYwMzc0MWRjYjNjZDVmMmZiOWVjM2M2MzdjOTQ0YzExNmJmMWVmMmMxMzQwZmQzMzlmMGQyMTgyNDliOTc3IiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9Rd2VuMy00Qi1NTk5cL3Jlc29sdmVcL21haW5cL2NvbmZpZy5qc29uIn0seyJieXRlcyI6NDg2OCwicGF0aCI6ImxsbV9jb25maWcuanNvbiIsInNoYTI1NiI6ImIxNmE5ZjliZjg2NzZhZGU2NmQ5YWE0NjA3NTdiMDM4OTg3OTMxMGQ0MmYwMTgxYjU4MGE3OTU0NTM5ZThlNjciLCJ1cmwiOiJodHRwczpcL1wvaHVnZ2luZ2ZhY2UuY29cL3Rhb2Jhby1tbm5cL1F3ZW4zLTRCLU1OTlwvcmVzb2x2ZVwvbWFpblwvbGxtX2NvbmZpZy5qc29uIn0seyJieXRlcyI6MTMzNzc1MiwicGF0aCI6ImxsbS5tbm4iLCJzaGEyNTYiOiJiZmFiMzM4NzNiYzYzZjAwMTcyM2Y4YWZiMDUwY2ZkMTk2NTk4YWZiYTJiZGU0ZjRhNTdkYTU1ZGQyODc1NjRmIiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9Rd2VuMy00Qi1NTk5cL3Jlc29sdmVcL21haW5cL2xsbS5tbm4ifSx7ImJ5dGVzIjoyNDU4NTA2OTMwLCJwYXRoIjoibGxtLm1ubi53ZWlnaHQiLCJzaGEyNTYiOiJiYjE2OTE0OTEyNjkzZWE5ZGYxMjM0Nzg4MGMzN2U4NTU0YTgzMWZjZDcwMzFkYWUyZDM1MTc2MjI1N2IzNDBhIiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9Rd2VuMy00Qi1NTk5cL3Jlc29sdmVcL21haW5cL2xsbS5tbm4ud2VpZ2h0In0seyJieXRlcyI6NDExMTQyNiwicGF0aCI6InRva2VuaXplci5tdG9rIiwic2hhMjU2IjoiMjU5ZjZkYTc3MmI4YzM1MzVhNzc4NDU1ZjM4MjBmNTI5ZDhlZDhjYzhjODU0ZDE0Yjc5OTkxN2VkOGQzMTlkMCIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtNEItTU5OXC9yZXNvbHZlXC9tYWluXC90b2tlbml6ZXIubXRvayJ9XSwiaWQiOiJxd2VuMy00Yi00Yml0IiwibGljZW5zZSI6IkFwYWNoZS0yLjAiLCJwYXJhbWV0ZXJzQmlsbGlvbiI6NCwicXVhbnRpemF0aW9uIjoiSFFRIDQtYml0LCBncm91cCA2NCJ9XSwidmVyc2lvbiI6MX0=","sig":"+klzViBTYJC3ghDtFt1yK6RRcWxy72oV\/B7Q9ToW3wgpykmsr2X0GkG87IwqZ0u3LOlybI6oNcJ6RIjoxZM2Ag=="}"""

  /** The light-tier entry the engine page badges first; matched by id, never by display name. */
  const val POCKET_MODEL_ID = "mnn-pocket-0.3b"

  /** The Ed25519 public key pin; the private seed lives outside the repo (iOS Vendor/mnn/README.md). */
  const val PINNED_KEY_ID = "mnn-catalog-v1"

  /** `PopopxMNNCatalogVerifier.pinnedPublicKeyBase64`, base64 of the raw 32-byte key. */
  const val PINNED_PUBLIC_KEY_BASE64 = "9cH1WrAXEjFL3vbHFaZvhUK7MA50hRWVUh8u6AUbq94="
}

enum class PopopxMnnCatalogError {
  UNREADABLE,
  MALFORMED_ENVELOPE,
  UNSUPPORTED_KEY,
  INVALID_SIGNATURE,
  MALFORMED_MANIFEST,
}

data class PopopxMnnFileEntry(
  val path: String,
  val bytes: Long,
  val sha256: String,
  val url: String,
)

data class PopopxMnnModelEntry(
  val id: String,
  val displayName: String,
  val license: String?,
  val parametersBillion: Double?,
  val quantization: String?,
  val contextLength: Int?,
  val files: List<PopopxMnnFileEntry>,
) {
  val totalBytes: Long get() = files.sumOf { it.bytes }
}

/**
 * Signature first, decode second — exactly the iOS order, and for the reason stated there: the
 * payload is only parsed after its bytes opened under the pin, so a crafted manifest can never
 * reach a JSON decoder that would then interpret it.
 */
class PopopxMnnCatalogVerifier(
  private val keyId: String = PopopxMnnCatalog.PINNED_KEY_ID,
  private val publicKeyBase64: String = PopopxMnnCatalog.PINNED_PUBLIC_KEY_BASE64,
) {
  fun verify(envelopeJson: String = PopopxMnnCatalog.envelopeJson): Result<List<PopopxMnnModelEntry>> {
    val envelope = try {
      Json.parseToJsonElement(envelopeJson).jsonObject
    } catch (e: Exception) {
      return Result.failure(PopopxMnnCatalogFailure(PopopxMnnCatalogError.MALFORMED_ENVELOPE))
    }
    val envelopeKeyId = envelope.stringOrNull("keyId")
      ?: return Result.failure(PopopxMnnCatalogFailure(PopopxMnnCatalogError.MALFORMED_ENVELOPE))
    if (envelopeKeyId != keyId) {
      return Result.failure(PopopxMnnCatalogFailure(PopopxMnnCatalogError.UNSUPPORTED_KEY))
    }
    val payload = envelope.stringOrNull("payload")?.let { base64Decode(it) }
    val signature = envelope.stringOrNull("sig")?.let { base64Decode(it) }
    val keyBytes = base64Decode(publicKeyBase64)
    if (payload == null || signature == null || keyBytes == null) {
      return Result.failure(PopopxMnnCatalogFailure(PopopxMnnCatalogError.MALFORMED_ENVELOPE))
    }
    if (!ed25519Verify(keyBytes, payload, signature)) {
      return Result.failure(PopopxMnnCatalogFailure(PopopxMnnCatalogError.INVALID_SIGNATURE))
    }
    val models = try {
      parseManifest(String(payload, Charsets.UTF_8))
    } catch (e: Exception) {
      return Result.failure(PopopxMnnCatalogFailure(PopopxMnnCatalogError.MALFORMED_MANIFEST))
    }
    return Result.success(models)
  }

  private fun parseManifest(text: String): List<PopopxMnnModelEntry> {
    val root = Json.parseToJsonElement(text).jsonObject
    val models = root["models"]?.jsonArray ?: throw IllegalArgumentException("models missing")
    if (models.isEmpty()) throw IllegalArgumentException("models empty")
    return models.map { element ->
      val model = element.jsonObject
      val id = model.stringOrNull("id")?.takeIf { it.isNotEmpty() }
        ?: throw IllegalArgumentException("model id")
      val displayName = model.stringOrNull("displayName") ?: id
      val files = model["files"]?.jsonArray?.map { fileElement ->
        val file = fileElement.jsonObject
        PopopxMnnFileEntry(
          path = file.stringOrNull("path") ?: throw IllegalArgumentException("file path"),
          bytes = file.longOrNull("bytes") ?: throw IllegalArgumentException("file bytes"),
          sha256 = file.stringOrNull("sha256")?.lowercase() ?: throw IllegalArgumentException("file sha256"),
          url = file.stringOrNull("url") ?: throw IllegalArgumentException("file url"),
        )
      } ?: throw IllegalArgumentException("files missing")
      // The same non-negotiables the iOS verifier states: a model without files, a digest that is
      // not 64 hex characters, a non-positive size or a non-https URL is a malformed manifest —
      // the whole catalog is refused, not just the entry, because the signature covered all of it.
      if (files.isEmpty()) throw IllegalArgumentException("files empty")
      for (file in files) {
        if (file.sha256.length != 64 ||
          file.bytes <= 0L ||
          !file.url.startsWith("https://")
        ) {
          throw IllegalArgumentException("file shape")
        }
      }
      PopopxMnnModelEntry(
        id = id,
        displayName = displayName,
        license = model.stringOrNull("license"),
        parametersBillion = model.doubleOrNull("parametersBillion"),
        quantization = model.stringOrNull("quantization"),
        contextLength = model.intOrNull("contextLength"),
        files = files,
      )
    }
  }

  private fun JsonObject.stringOrNull(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
  }

  private fun JsonObject.longOrNull(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.longOrNull
  }

  private fun JsonObject.doubleOrNull(key: String): Double? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.doubleOrNull
  }

  private fun JsonObject.intOrNull(key: String): Int? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.intOrNull
  }
}

/** Carries the enum without stack-trace theatre; the page maps it to localized copy. */
class PopopxMnnCatalogFailure(val error: PopopxMnnCatalogError) : Exception(error.name)
