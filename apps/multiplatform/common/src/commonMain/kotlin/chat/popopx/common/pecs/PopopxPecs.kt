package chat.popopx.common.pecs

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.hexEncode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// PECS v1.0 owner-side provisioning profile: the `popopx://pair` payload a device shows after
// generating its keys, the `POPOPX_AUTHORIZATION` grant the owner signs over RFC 8785 JCS bytes,
// and the `POPOPX_CRL` envelope with the epoch that binds every grant to revocation state.
// Wire shapes are pinned against `popopx-embedded-web` (ProvisioningDemo.tsx and the provisioning
// docs): sorted-key canonical JSON, raw base64url signatures with no prefix, `ed25519:` prefixes
// only on public keys, epochs start at 41 and only grow.

object PopopxPecs {
  const val VERSION = 1
  const val AUTHORIZATION_TYPE = "POPOPX_AUTHORIZATION"
  const val CRL_TYPE = "POPOPX_CRL"

  const val SCOPE_SENSOR_READ = "sensor.read"
  const val SCOPE_GPIO_CONTROL = "gpio.control"
  const val SCOPE_D2D_RELAY = "d2d.relay"
  const val SCOPE_OTA_VERIFY = "ota.verify"

  val SCOPES = listOf(SCOPE_SENSOR_READ, SCOPE_GPIO_CONTROL, SCOPE_D2D_RELAY, SCOPE_OTA_VERIFY)

  const val INITIAL_CRL_EPOCH = 41
  const val MAX_LINK_LENGTH = 4096
  const val DEVICE_ID_PREFIX = "POPX-"

  internal const val B64URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
  internal val deviceIdRegex = Regex("^POPX-[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){3}$")
  internal val capsTokenRegex = Regex("^[a-z0-9][a-z0-9-]{0,15}$")

  internal val compactJson = Json { }
  internal val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }
}

enum class PecsLinkError {
  LENGTH, SCHEME, VERSION, DEVICE_ID, PUBLIC_KEY, NOISE_KEY, NONCE, CAPS, DUPLICATE_PARAM
}

enum class PecsValidity { DAYS_7, DAYS_30, YEAR_1, PERMANENT }

data class PecsDeviceLink(
  val id: String,
  val publicKeyBase64URL: String,
  val noisePublicKeyBase64URL: String?,
  val nonce: String?,
  val caps: List<String>,
  val raw: String,
)

data class PecsLinkResult(val link: PecsDeviceLink? = null, val error: PecsLinkError? = null)

fun validityDurationMs(validity: PecsValidity): Long? = when (validity) {
  PecsValidity.DAYS_7 -> 7L * 86_400_000L
  PecsValidity.DAYS_30 -> 30L * 86_400_000L
  PecsValidity.YEAR_1 -> 365L * 86_400_000L
  PecsValidity.PERMANENT -> null
}

fun isoInstantUtc(epochMs: Long): String {
  val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
  formatter.timeZone = TimeZone.getTimeZone("UTC")
  return formatter.format(Date(epochMs))
}

fun parsePecsDeviceLink(input: String): PecsLinkResult {
  val text = input.trim()
  if (text.isEmpty()) return PecsLinkResult(error = PecsLinkError.SCHEME)
  if (text.length > PopopxPecs.MAX_LINK_LENGTH) return PecsLinkResult(error = PecsLinkError.LENGTH)
  val schemeEnd = text.indexOf("://")
  if (schemeEnd <= 0) return PecsLinkResult(error = PecsLinkError.SCHEME)
  if (!text.substring(0, schemeEnd).equals("popopx", ignoreCase = true)) {
    return PecsLinkResult(error = PecsLinkError.SCHEME)
  }
  val rest = text.substring(schemeEnd + 3)
  val queryStart = rest.indexOf('?')
  if (queryStart < 0) return PecsLinkResult(error = PecsLinkError.SCHEME)
  val host = rest.substring(0, queryStart)
  if (!host.equals("pair", ignoreCase = true) && !host.equals("device-pair", ignoreCase = true)) {
    return PecsLinkResult(error = PecsLinkError.SCHEME)
  }
  val params = LinkedHashMap<String, String>()
  for (pair in rest.substring(queryStart + 1).split('&')) {
    if (pair.isEmpty()) continue
    val eq = pair.indexOf('=')
    if (eq <= 0) return PecsLinkResult(error = PecsLinkError.SCHEME)
    val key = pair.substring(0, eq)
    val value = pair.substring(eq + 1)
    if (value.contains('%')) return PecsLinkResult(error = PecsLinkError.SCHEME)
    if (params.put(key, value) != null) return PecsLinkResult(error = PecsLinkError.DUPLICATE_PARAM)
  }
  if (params["v"] != "1") return PecsLinkResult(error = PecsLinkError.VERSION)

  val id = params["id"] ?: return PecsLinkResult(error = PecsLinkError.DEVICE_ID)
  if (!PopopxPecs.deviceIdRegex.matches(id)) return PecsLinkResult(error = PecsLinkError.DEVICE_ID)

  val publicKey = params["pk"] ?: return PecsLinkResult(error = PecsLinkError.PUBLIC_KEY)
  if (!isRawEd25519Key(publicKey)) return PecsLinkResult(error = PecsLinkError.PUBLIC_KEY)

  val noiseKey = params["x"]
  if (noiseKey != null && !isRawEd25519Key(noiseKey)) return PecsLinkResult(error = PecsLinkError.NOISE_KEY)

  val nonce = params["n"]
  if (nonce != null) {
    if (nonce.length !in 8..64 || nonce.length % 2 != 0 || !nonce.all { it in "0123456789abcdefABCDEF" }) {
      return PecsLinkResult(error = PecsLinkError.NONCE)
    }
  }

  val caps = mutableListOf<String>()
  params["caps"]?.let { raw ->
    if (raw.isNotEmpty()) {
      for (token in raw.split(',')) {
        if (!PopopxPecs.capsTokenRegex.matches(token)) return PecsLinkResult(error = PecsLinkError.CAPS)
        if (caps.contains(token)) return PecsLinkResult(error = PecsLinkError.CAPS)
        caps.add(token)
      }
      if (caps.size > 8) return PecsLinkResult(error = PecsLinkError.CAPS)
    }
  }

  return PecsLinkResult(
    link = PecsDeviceLink(
      id = id,
      publicKeyBase64URL = publicKey,
      noisePublicKeyBase64URL = noiseKey,
      nonce = nonce,
      caps = caps,
      raw = text,
    )
  )
}

/** A pairing-value key is the raw 32-byte form: base64url alphabet only, no padding, decodes to 32. */
private fun isRawEd25519Key(value: String): Boolean {
  if (value.any { it !in PopopxPecs.B64URL_ALPHABET }) return false
  return base64UrlDecode(value)?.size == 32
}

// MARK: - Canonical JSON (RFC 8785 shapes, matching the reference `stableStringify`)

fun canonicalJson(element: JsonElement): String = when (element) {
  is JsonObject -> element.entries
    .sortedBy { it.key }
    .joinToString(separator = ",", prefix = "{", postfix = "}") { (key, value) ->
      "${quoteJsonString(key)}:${canonicalJson(value)}"
    }
  is JsonArray -> element.joinToString(separator = ",", prefix = "[", postfix = "]") { canonicalJson(it) }
  is JsonPrimitive -> if (element is JsonNull || !element.isString) element.content else quoteJsonString(element.content)
  else -> element.toString()
}

private fun quoteJsonString(value: String): String {
  val out = StringBuilder(value.length + 2)
  out.append('"')
  for (c in value) {
    when {
      c == '"' -> out.append("\\\"")
      c == '\\' -> out.append("\\\\")
      c == '\n' -> out.append("\\n")
      c == '\r' -> out.append("\\r")
      c == '\t' -> out.append("\\t")
      c == '\b' -> out.append("\\b")
      c == '\u000C' -> out.append("\\f")
      c < ' ' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
      else -> out.append(c)
    }
  }
  out.append('"')
  return out.toString()
}

// MARK: - POPOPX_AUTHORIZATION

fun buildPecsGrant(
  link: PecsDeviceLink,
  ownerId: String,
  scopes: List<String>,
  validity: PecsValidity,
  nowMs: Long,
  crlEpoch: Int,
  nonce: String,
): JsonObject {
  val expiresAtMs = validityDurationMs(validity)?.let { nowMs + it }
  return buildJsonObject {
    put("v", PopopxPecs.VERSION)
    put("type", PopopxPecs.AUTHORIZATION_TYPE)
    put("issuer", "popx:owner:$ownerId")
    put("subject", "popx:device:${link.id}")
    put("device_public_key", "ed25519:${link.publicKeyBase64URL}")
    putJsonArray("scopes") { scopes.forEach { add(it) } }
    putJsonArray("transports") { link.caps.forEach { add(it) } }
    put("issued_at", isoInstantUtc(nowMs))
    if (expiresAtMs == null) put("expires_at", JsonNull) else put("expires_at", isoInstantUtc(expiresAtMs))
    put("crl_epoch", crlEpoch)
    put("nonce", nonce)
  }
}

/** Signs the canonical bytes and returns the raw base64url signature, or null when signing fails. */
fun signPecsGrant(grant: JsonObject, signer: (ByteArray) -> String?): String? {
  val signature = signer(canonicalJson(grant).toByteArray(Charsets.UTF_8)) ?: return null
  return signature.ifEmpty { null }
}

fun pecsCredentialJson(grant: JsonObject, signature: String, pretty: Boolean = true): String {
  val credential = buildJsonObject {
    grant.forEach { (key, value) -> put(key, value) }
    put("signature", signature)
  }
  return (if (pretty) PopopxPecs.prettyJson else PopopxPecs.compactJson)
    .encodeToString(JsonObject.serializer(), credential)
}

/** Verifies a credential by dropping `signature` and checking the canonical grant bytes. */
fun verifyPecsCredential(credentialJson: String, ownerPublicKey: ByteArray): Boolean {
  val credential = runCatching { Json.parseToJsonElement(credentialJson).jsonObject }.getOrNull() ?: return false
  if (credential["type"]?.jsonPrimitive?.contentOrNull != PopopxPecs.AUTHORIZATION_TYPE) return false
  val signatureText = credential["signature"]?.jsonPrimitive?.contentOrNull ?: return false
  val signature = base64UrlDecode(signatureText) ?: return false
  val grant = JsonObject(credential.filterKeys { it != "signature" })
  return ed25519Verify(ownerPublicKey, canonicalJson(grant).toByteArray(Charsets.UTF_8), signature)
}

// MARK: - POPOPX_CRL

data class PecsCrlEntry(val id: String, val keySha256Hex: String, val revokedAtIso: String, val reason: String)

fun buildPecsCrlBody(epoch: Int, issuedAtIso: String, entries: List<PecsCrlEntry>): JsonObject = buildJsonObject {
  put("v", PopopxPecs.VERSION)
  put("type", PopopxPecs.CRL_TYPE)
  put("epoch", epoch)
  put("issued_at", issuedAtIso)
  putJsonArray("entries") {
    entries.forEach { entry ->
      addJsonObject {
        put("id", entry.id)
        put("key_sha256", entry.keySha256Hex)
        put("revoked_at", entry.revokedAtIso)
        put("reason", entry.reason)
      }
    }
  }
}

/** Returns the shipped envelope (body + `owner_public_key` + raw base64url `signature`) or null. */
fun signPecsCrlEnvelope(body: JsonObject, ownerPublicKeyBase64URL: String, signer: (ByteArray) -> String?): String? {
  val signature = signer(canonicalJson(body).toByteArray(Charsets.UTF_8)) ?: return null
  if (signature.isEmpty()) return null
  val envelope = buildJsonObject {
    body.forEach { (key, value) -> put(key, value) }
    put("owner_public_key", "ed25519:$ownerPublicKeyBase64URL")
    put("signature", signature)
  }
  return PopopxPecs.prettyJson.encodeToString(JsonObject.serializer(), envelope)
}

fun verifyPecsCrlEnvelope(crlJson: String, ownerPublicKey: ByteArray): Boolean {
  val envelope = runCatching { Json.parseToJsonElement(crlJson).jsonObject }.getOrNull() ?: return false
  if (envelope["type"]?.jsonPrimitive?.contentOrNull != PopopxPecs.CRL_TYPE) return false
  val signatureText = envelope["signature"]?.jsonPrimitive?.contentOrNull ?: return false
  val signature = base64UrlDecode(signatureText) ?: return false
  val body = JsonObject(envelope.filterKeys { it != "signature" && it != "owner_public_key" })
  return ed25519Verify(ownerPublicKey, canonicalJson(body).toByteArray(Charsets.UTF_8), signature)
}

fun crlEntriesFromEnvelope(crlJson: String): List<PecsCrlEntry>? {
  val envelope = runCatching { Json.parseToJsonElement(crlJson).jsonObject }.getOrNull() ?: return null
  val array = runCatching { envelope["entries"]!!.jsonArray }.getOrNull() ?: return null
  return array.mapNotNull { element ->
    val entry = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
    PecsCrlEntry(
      id = entry["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
      keySha256Hex = entry["key_sha256"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
      revokedAtIso = entry["revoked_at"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
      reason = entry["reason"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
    )
  }
}

fun crlEpochFromEnvelope(crlJson: String): Int? =
  runCatching { Json.parseToJsonElement(crlJson).jsonObject["epoch"]?.jsonPrimitive?.intOrNull }.getOrNull()

fun pecsKeySha256Hex(publicKeyBase64URL: String): String? {
  val bytes = base64UrlDecode(publicKeyBase64URL) ?: return null
  return chat.popopx.common.crypto.sha256Hex(bytes)
}

fun randomPecsNonce(): String = hexEncode(chat.popopx.common.crypto.randomBytes(6))
