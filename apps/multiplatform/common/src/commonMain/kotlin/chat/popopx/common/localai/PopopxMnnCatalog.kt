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
 * This is the whole "catalog" the app ships: two Apache-2.0 Qwen3 MNN repositories on Hugging
 * Face, each carrying the exact byte size and SHA-256 of every required file. The payload is
 * signed with Ed25519 under `mnn-catalog-v1`; the verifier refuses anything else, so editing the
 * embedded string cannot smuggle a different model past the pin. No weight bytes live here.
 *
 * Why the same envelope rather than a re-signed one: the private seed lives outside the repo
 * (the iOS re-signing recipe is apps/ios/Vendor/mnn/README.md), and two platforms trusting two
 * different signed blobs would drift the moment one model is republished. One envelope, one pin.
 */
object PopopxMnnCatalog {
  /**
   * Compact envelope JSON: `{"keyId","payload","sig"}` with the manifest base64-encoded.
   * The `\/` sequences are JSON escapes of the payload/signature base64 — the parser resolves
   * them; the string is copied verbatim so the signed bytes stay the signed bytes.
   */
  val envelopeJson: String =
    """{"keyId":"mnn-catalog-v1","payload":"eyJnZW5lcmF0ZWRBdE1zIjoxNzk2NjE5NTQwMTE1LCJtb2RlbHMiOlt7ImNvbnRleHRMZW5ndGgiOjQwOTYwLCJkaXNwbGF5TmFtZSI6IlF3ZW4zIDEuN0IgwrcgNC1iaXQiLCJmaWxlcyI6W3siYnl0ZXMiOjQ1NywicGF0aCI6ImNvbmZpZy5qc29uIiwic2hhMjU2IjoiMTBkN2VkODFjZTk5Y2EzMGZmZTIwNThjN2M3Yzk3ZGIxNDRkMjY2YzQxOGZmMGNlYTRhMzhkN2Q5MGE2N2M3MSIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtMS43Qi1NTk5cL3Jlc29sdmVcL21haW5cL2NvbmZpZy5qc29uIn0seyJieXRlcyI6NDg2NywicGF0aCI6ImxsbV9jb25maWcuanNvbiIsInNoYTI1NiI6Ijc4MDE2OWVhZGYyYWY5YzMzOGI2Y2I0ZDljNjNkYmQzNmI0ODIyYTkzNmFiZDgyOWM3ZmNiMDNkNTlhMWQzZTkiLCJ1cmwiOiJodHRwczpcL1wvaHVnZ2luZ2ZhY2UuY29cL3Rhb2Jhby1tbm5cL1F3ZW4zLTEuN0ItTU5OXC9yZXNvbHZlXC9tYWluXC9sbG1fY29uZmlnLmpzb24ifSx7ImJ5dGVzIjoxMjg1MjcyLCJwYXRoIjoibGxtLm1ubiIsInNoYTI1NiI6IjVmYzY0MWViN2FiZDhhODg0ZTQ2OTdjZTEyMWJkZDhiZDcwYzAzYmI4NjIxNTc3MTc3NmEzNWJjYjNiNzlmZWQiLCJ1cmwiOiJodHRwczpcL1wvaHVnZ2luZ2ZhY2UuY29cL3Rhb2Jhby1tbm5cL1F3ZW4zLTEuN0ItTU5OXC9yZXNvbHZlXC9tYWluXC9sbG0ubW5uIn0seyJieXRlcyI6MTEyNDI3NDY1OCwicGF0aCI6ImxsbS5tbm4ud2VpZ2h0Iiwic2hhMjU2IjoiMGM3ZTExOTI5M2QzZjUwZGRjODhkNjg1NGUzZGE2MWU0NGNmYWIxMGY2OTZlYTA1NTUyYTZiMDNlNTNkZmViMCIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtMS43Qi1NTk5cL3Jlc29sdmVcL21haW5cL2xsbS5tbm4ud2VpZ2h0In0seyJieXRlcyI6NDExMTQyNiwicGF0aCI6InRva2VuaXplci5tdG9rIiwic2hhMjU2IjoiMjU5ZjZkYTc3MmI4YzM1MzVhNzc4NDU1ZjM4MjBmNTI5ZDhlZDhjYzhjODU0ZDE0Yjc5OTkxN2VkOGQzMTlkMCIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtMS43Qi1NTk5cL3Jlc29sdmVcL21haW5cL3Rva2VuaXplci5tdG9rIn1dLCJpZCI6InF3ZW4zLTEuN2ItNGJpdCIsImxpY2Vuc2UiOiJBcGFjaGUtMi4wIiwicGFyYW1ldGVyc0JpbGxpb24iOjEuNywicXVhbnRpemF0aW9uIjoiSFFRIDQtYml0LCBncm91cCA2NCJ9LHsiY29udGV4dExlbmd0aCI6NDA5NjAsImRpc3BsYXlOYW1lIjoiUXdlbjMgNEIgwrcgNC1iaXQiLCJmaWxlcyI6W3siYnl0ZXMiOjQwNywicGF0aCI6ImNvbmZpZy5qc29uIiwic2hhMjU2IjoiNTA2MDM3NDFkY2IzY2Q1ZjJmYjllYzNjNjM3Yzk0NGMxMTZiZjFlZjJjMTM0MGZkMzM5ZjBkMjE4MjQ5Yjk3NyIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtNEItTU5OXC9yZXNvbHZlXC9tYWluXC9jb25maWcuanNvbiJ9LHsiYnl0ZXMiOjQ4NjgsInBhdGgiOiJsbG1fY29uZmlnLmpzb24iLCJzaGEyNTYiOiJiMTZhOWY5YmY4Njc2YWRlNjZkOWFhNDYwNzU3YjAzODk4NzkzMTBkNDJmMDE4MWI1ODBhNzk1NDUzOWU4ZTY3IiwidXJsIjoiaHR0cHM6XC9cL2h1Z2dpbmdmYWNlLmNvXC90YW9iYW8tbW5uXC9Rd2VuMy00Qi1NTk5cL3Jlc29sdmVcL21haW5cL2xsbV9jb25maWcuanNvbiJ9LHsiYnl0ZXMiOjEzMzc3NTIsInBhdGgiOiJsbG0ubW5uIiwic2hhMjU2IjoiYmZhYjMzODczYmM2M2YwMDE3MjNmOGFmYjA1MGNmZDE5NjU5OGFmYmEyYmRlNGY0YTU3ZGE1NWRkMjg3NTY0ZiIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtNEItTU5OXC9yZXNvbHZlXC9tYWluXC9sbG0ubW5uIn0seyJieXRlcyI6MjQ1ODUwNjkzMCwicGF0aCI6ImxsbS5tbm4ud2VpZ2h0Iiwic2hhMjU2IjoiYmIxNjkxNDkxMjY5M2VhOWRmMTIzNDc4ODBjMzdlODU1NGE4MzFmY2Q3MDMxZGFlMmQzNTE3NjIyNTdiMzQwYSIsInVybCI6Imh0dHBzOlwvXC9odWdnaW5nZmFjZS5jb1wvdGFvYmFvLW1ublwvUXdlbjMtNEItTU5OXC9yZXNvbHZlXC9tYWluXC9sbG0ubW5uLndlaWdodCJ9LHsiYnl0ZXMiOjQxMTE0MjYsInBhdGgiOiJ0b2tlbml6ZXIubXRvayIsInNoYTI1NiI6IjI1OWY2ZGE3NzJiOGMzNTM1YTc3ODQ1NWYzODIwZjUyOWQ4ZWQ4Y2M4Yzg1NGQxNGI3OTk5MTdlZDhkMzE5ZDAiLCJ1cmwiOiJodHRwczpcL1wvaHVnZ2luZ2ZhY2UuY29cL3Rhb2Jhby1tbm5cL1F3ZW4zLTRCLU1OTlwvcmVzb2x2ZVwvbWFpblwvdG9rZW5pemVyLm10b2sifV0sImlkIjoicXdlbjMtNGItNGJpdCIsImxpY2Vuc2UiOiJBcGFjaGUtMi4wIiwicGFyYW1ldGVyc0JpbGxpb24iOjQsInF1YW50aXphdGlvbiI6IkhRUSA0LWJpdCwgZ3JvdXAgNjQifV0sInZlcnNpb24iOjF9","sig":"vbABMmqG\/sRUTe9+B52DTYHZAHwtenSjLZXJHSguGthheaHdmEhK0lKDsHK5dZ\/x4AiDlzKDIZd+XBeySdWzBw=="}"""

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
