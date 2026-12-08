package chat.popopx.common.embedded

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.crypto.ED25519_PRIVATE_BYTES
import chat.popopx.common.crypto.ED25519_PUBLIC_BYTES
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * PECS v1.0 owner-side wire, byte-compatible with the provisioning reference in
 * `popopx-embedded-web/src/components/ProvisioningDemo.tsx` and the published field tables in
 * `popopx-embedded-web/src/content/docs-en.ts` (`POPOPX_AUTHORIZATION` grant, `POPOPX_CRL`
 * envelope, `popopx://pair?v=1&id=…&pk=…&n=…&caps=…` pairing QR):
 *
 * - The **signed bytes** of a grant are `stableStringify(body)` — keys sorted, no whitespace,
 *   `JSON.stringify` string escaping — over the 12 body fields, exactly what the demo signs with
 *   `crypto.subtle.sign({name:"Ed25519"}, …)`. The signature member is never part of its own
 *   preimage.
 * - Signatures and public keys travel as unpadded base64url, `ed25519:`-prefixed in an envelope
 *   (the display form in the docs). The prefix is stripped before verification so a bare value
 *   from the demo also verifies.
 * - `issuer` is `popx:owner:<8 hex of SHA-256(owner public key)>`; `subject` is
 *   `popx:device:<device id>`. The device id vocabulary is the demo's `POPX-XXXX-…`.
 * - The CRL body adds `epoch`/`entries` and the envelope adds `owner_public_key` +
 *   `signature`; old epochs are refused by every consumer, so the store only ever bumps it.
 *
 * The token rule from PPX-LINK applies here too: everything the phone sends is either a public
 * binding or an owner-signed artifact, so the datagrams and QR codes carry no secrets. What never
 * leaves the phone is the owner seed (see `PopopxPecsOwnerKey`).
 */

const val POPOPX_PECS_GRANT_TYPE = "POPOPX_AUTHORIZATION"
const val POPOPX_PECS_CRL_TYPE = "POPOPX_CRL"
const val POPOPX_PECS_AUTH_PREFIX = "PPX-AUTH 1 "
const val POPOPX_PECS_CRL_PREFIX = "PPX-CRL 1 "
const val POPOPX_PECS_DEFAULT_TRANSPORT = "wifi"

/** Same retry rhythm as the PPX-LINK handshake: 3 datagrams, 300 ms apart, for one Wi-Fi beacon. */
const val POPOPX_PECS_ATTEMPTS = 3
const val POPOPX_PECS_ATTEMPT_GAP_MS = 300L

/** A QR code degrades fast past this; a grant or CRL that outgrows it is a schema bug, not data. */
const val POPOPX_PECS_MAX_ENVELOPE_BYTES = 4096

/** The device-id vocabulary the demo derives from the device key (`POPX-XXXX-XXXX-…`). */
internal val popopxPecsDeviceIdPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")

/** The owner grants every embedded device in this build; iOS and the edge use the same tokens. */
object PopopxPecsScopes {
  const val SENSOR_READ = "sensor.read"
  const val GPIO_CONTROL = "gpio.control"
  const val D2D_RELAY = "d2d.relay"
  const val OTA_VERIFY = "ota.verify"

  /** Fixed order: two grants for the same device must canonicalize identically. */
  val ALL = listOf(SENSOR_READ, GPIO_CONTROL, D2D_RELAY, OTA_VERIFY)

  fun canonical(requested: Collection<String>): List<String> = ALL.filter { it in requested }
}

/** The transports a pairing QR may advertise (`caps=wifi,ble,can` in the demo payload). */
object PopopxPecsTransports {
  val ALL = listOf("wifi", "ble", "can")

  fun canonical(requested: Collection<String>): List<String> = ALL.filter { it in requested }
}

/** Grant lifetime choices of the confirmation sheet. */
enum class PopopxPecsValidity(val millis: Long) {
  HOURS_24(24L * 60 * 60 * 1000),
  DAYS_7(7L * 24 * 60 * 60 * 1000),
  DAYS_30(30L * 24 * 60 * 60 * 1000),
}

/** `popx:owner:<first 8 hex of SHA-256(owner public key)>`, the issuer id format of the docs. */
fun popopxPecsOwnerId(ownerPublicKey: ByteArray): String =
  "popx:owner:" + sha256Hex(ownerPublicKey).take(8)

/** ISO-8601 UTC with second precision (`2026-12-06T12:00:00Z`), the form both docs examples use. */
fun popopxPecsIsoSecond(epochMs: Long): String =
  Instant.ofEpochMilli(Math.floorDiv(epochMs, 1000L) * 1000L).toString()

// MARK: - canonical JSON (Swift `.sortedKeys` / JS `stableStringify` shape)
//
// Both reference implementations sort keys and emit no whitespace. `JSON.stringify` escapes `"`
// `\` and the control characters (short forms for \b \t \n \f \r, \u00xx elsewhere) and leaves
// everything else, including `/` and non-ASCII, as-is — the writer below does exactly that, which
// keeps our preimage equal to the demo's for every value the schema allows.

internal fun pecsCanonicalJson(fields: Map<String, Any?>): String {
  val out = StringBuilder(256)
  appendJsonObject(out, fields)
  return out.toString()
}

private fun appendJsonObject(out: StringBuilder, fields: Map<String, Any?>) {
  out.append('{')
  var first = true
  for (key in fields.keys.sorted()) {
    val value = fields[key] ?: continue
    if (!first) out.append(',')
    first = false
    appendJsonString(out, key)
    out.append(':')
    appendJsonValue(out, value)
  }
  out.append('}')
}

private fun appendJsonValue(out: StringBuilder, value: Any) {
  when (value) {
    is String -> appendJsonString(out, value)
    is Int, is Long, is Boolean -> out.append(value.toString())
    is List<*> -> {
      out.append('[')
      value.forEachIndexed { index, item ->
        if (index > 0) out.append(',')
        when (item) {
          null -> out.append("null")
          else -> appendJsonValue(out, item)
        }
      }
      out.append(']')
    }
    // Nested objects (CRL entries) go through the same sorted-key writer as the root.
    is Map<*, *> -> {
      out.append('{')
      var first = true
      for (rawKey in value.keys.filterNotNull().sortedBy { it.toString() }) {
        val key = rawKey as? String ?: error("pecs: canonical JSON keys must be strings")
        val item = value[rawKey] ?: continue
        if (!first) out.append(',')
        first = false
        appendJsonString(out, key)
        out.append(':')
        appendJsonValue(out, item)
      }
      out.append('}')
    }
    else -> error("pecs: unsupported canonical JSON value ${value::class.simpleName}")
  }
}

private fun appendJsonString(out: StringBuilder, value: String) {
  out.append('"')
  for (ch in value) {
    when {
      ch == '"' -> out.append("\\\"")
      ch == '\\' -> out.append("\\\\")
      ch == '\b' -> out.append("\\b")
      ch == '\u000C' -> out.append("\\f")
      ch == '\n' -> out.append("\\n")
      ch == '\r' -> out.append("\\r")
      ch == '\t' -> out.append("\\t")
      ch < ' ' -> out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
      else -> out.append(ch)
    }
  }
  out.append('"')
}

/** Canonical bytes of an already-parsed envelope (the consumer-side verifier path). */
internal fun pecsCanonicalJson(element: JsonElement): String {
  val out = StringBuilder(256)
  appendCanonicalElement(out, element)
  return out.toString()
}

private fun appendCanonicalElement(out: StringBuilder, element: JsonElement) {
  when (element) {
    is JsonObject -> {
      out.append('{')
      var first = true
      for (key in element.keys.sorted()) {
        if (!first) out.append(',')
        first = false
        appendJsonString(out, key)
        out.append(':')
        appendCanonicalElement(out, element.getValue(key))
      }
      out.append('}')
    }
    is JsonArray -> {
      out.append('[')
      element.forEachIndexed { index, item ->
        if (index > 0) out.append(',')
        appendCanonicalElement(out, item)
      }
      out.append(']')
    }
    is JsonPrimitive -> if (element.isString) appendJsonString(out, element.content) else out.append(element.content)
  }
}

// MARK: - grant body and envelope

data class PopopxPecsGrantBody(
  val issuer: String,
  val subject: String,
  /** `ed25519:<base64url(device public key)>`, as the docs example spells it. */
  val devicePublicKey: String,
  val scopes: List<String>,
  val transports: List<String>,
  val issuedAt: String,
  val expiresAt: String,
  val crlEpoch: Long,
  val nonceHex: String,
  /** v1.2.1 challenge digests; both null (absent) on legacy 11-field grants. */
  val pairingIdHex: String? = null,
  val offerNonceHashHex: String? = null,
) {
  internal fun grantFields(): Map<String, Any?> = linkedMapOf<String, Any?>(
    "v" to 1,
    "type" to POPOPX_PECS_GRANT_TYPE,
    "issuer" to issuer,
    "subject" to subject,
    "device_public_key" to devicePublicKey,
    "scopes" to scopes,
    "transports" to transports,
    "issued_at" to issuedAt,
    "expires_at" to expiresAt,
    "crl_epoch" to crlEpoch,
    "nonce" to nonceHex,
  ).apply {
    if (pairingIdHex != null && offerNonceHashHex != null) {
      put("pairing_id", pairingIdHex)
      put("offer_nonce_hash", offerNonceHashHex)
    }
  }

  fun canonicalJson(): String = pecsCanonicalJson(grantFields())
}

class PopopxPecsGrant(
  val body: PopopxPecsGrantBody,
  /** The exact UTF-8 the owner key signed: canonical JSON of [body]. */
  val canonicalBody: String,
  val signatureB64u: String,
  val ownerPublicKeyB64u: String,
) {
  /** Transported form: body + `owner_public_key` + `signature`, canonical key order. */
  val envelopeJson: String = pecsCanonicalJson(
    body.grantFields() + mapOf(
      "owner_public_key" to "ed25519:$ownerPublicKeyB64u",
      "signature" to "ed25519:$signatureB64u",
    )
  )
}

/**
 * Sign a `POPOPX_AUTHORIZATION` grant. The owner key must derive to [ownerPublicKey]
 * ([ed25519PublicKey] check) — a grant signed by a key other than the embedded one would verify
 * nowhere and lie about its issuer. Null on any invalid input; there is no unsigned fallback.
 */
fun buildPopopxAuthorizationGrant(
  ownerSeed: ByteArray,
  ownerPublicKey: ByteArray,
  deviceId: String,
  devicePublicKey: ByteArray,
  scopes: Collection<String>,
  transports: Collection<String>,
  nonceHex: String,
  issuedAtMs: Long,
  expiresAtMs: Long,
  crlEpoch: Long,
  pairBinding: PopopxPecsChallengeBinding? = null,
): PopopxPecsGrant? {
  if (ownerSeed.size != ED25519_PRIVATE_BYTES) return null
  if (ownerPublicKey.size != ED25519_PUBLIC_BYTES) return null
  if (devicePublicKey.size != ED25519_PUBLIC_BYTES) return null
  val derived = ed25519PublicKey(ownerSeed) ?: return null
  if (!derived.contentEquals(ownerPublicKey)) return null
  if (!popopxPecsDeviceIdPattern.matches(deviceId)) return null
  if (expiresAtMs <= issuedAtMs) return null
  if (crlEpoch < 0) return null
  val canonicalScopes = PopopxPecsScopes.canonical(scopes)
  if (canonicalScopes.isEmpty()) return null
  val canonicalTransports = PopopxPecsTransports.canonical(transports)
  if (canonicalTransports.isEmpty()) return null
  val nonce = hexDecode(nonceHex, 64) ?: return null
  if (nonce.size < 4) return null
  if (pairBinding != null) {
    if (!Regex("[0-9a-f]{64}").matches(pairBinding.pairingIdHex)) return null
    if (!Regex("[0-9a-f]{64}").matches(pairBinding.offerNonceHashHex)) return null
  }

  val body = PopopxPecsGrantBody(
    issuer = popopxPecsOwnerId(ownerPublicKey),
    subject = "popx:device:$deviceId",
    devicePublicKey = "ed25519:" + base64UrlEncode(devicePublicKey),
    scopes = canonicalScopes,
    transports = canonicalTransports,
    issuedAt = popopxPecsIsoSecond(issuedAtMs),
    expiresAt = popopxPecsIsoSecond(expiresAtMs),
    crlEpoch = crlEpoch,
    nonceHex = hexEncode(nonce),
    pairingIdHex = pairBinding?.pairingIdHex,
    offerNonceHashHex = pairBinding?.offerNonceHashHex,
  )
  val canonical = body.canonicalJson()
  val canonicalBytes = canonical.toByteArray(StandardCharsets.UTF_8)
  // Strategy 2 signer gate (`popopx_signer_sign_checked()`): never sign for an ineligible identity.
  if (popopxPecsIdentityEligible(ownerPublicKey) !is PopopxPecsIdentityVerdict.Eligible) return null
  val signature = ed25519Sign(ownerSeed, canonicalBytes) ?: return null
  // The self-check runs the shared C core verifier, never a second Ed25519 implementation.
  if (popopxPecsEd25519Verify(ownerPublicKey, canonicalBytes, signature) != PopopxPecsVerifyVerdict.Valid) {
    return null
  }
  return PopopxPecsGrant(
    body = body,
    canonicalBody = canonical,
    signatureB64u = base64UrlEncode(signature),
    ownerPublicKeyB64u = base64UrlEncode(ownerPublicKey),
  )
}

// MARK: - CRL

data class PopopxPecsCrlEntry(
  val id: String,
  val keySha256Hex: String,
  val revokedAt: String,
  val reason: String,
) {
  internal fun fields(): Map<String, Any?> = linkedMapOf(
    "id" to id,
    "key_sha256" to keySha256Hex,
    "revoked_at" to revokedAt,
    "reason" to reason,
  )
}

class PopopxPecsCrl(
  val epoch: Long,
  val issuedAt: String,
  /** Sorted by device id so two revocations of the same set produce the same bytes. */
  val entries: List<PopopxPecsCrlEntry>,
  val signatureB64u: String,
  val ownerPublicKeyB64u: String,
  val canonicalBody: String,
) {
  val envelopeJson: String = pecsCanonicalJson(
    linkedMapOf<String, Any?>(
      "v" to 1,
      "type" to POPOPX_PECS_CRL_TYPE,
      "epoch" to epoch,
      "issued_at" to issuedAt,
      "entries" to entries.map { it.fields() },
      "owner_public_key" to "ed25519:$ownerPublicKeyB64u",
      "signature" to "ed25519:$signatureB64u",
    )
  )
}

/**
 * Sign a `POPOPX_CRL` over [entries] at [epoch]. Consumers refuse an epoch they have already
 * seen, so callers must pass `ledger.epoch + 1`; this builder only enforces the floor (`>= 1`).
 */
fun buildPopopxCrl(
  ownerSeed: ByteArray,
  ownerPublicKey: ByteArray,
  epoch: Long,
  issuedAtMs: Long,
  entries: List<PopopxPecsCrlEntry>,
): PopopxPecsCrl? {
  if (ownerSeed.size != ED25519_PRIVATE_BYTES) return null
  if (ownerPublicKey.size != ED25519_PUBLIC_BYTES) return null
  val derived = ed25519PublicKey(ownerSeed) ?: return null
  if (!derived.contentEquals(ownerPublicKey)) return null
  if (epoch < 1) return null
  if (entries.isEmpty()) return null
  if (entries.any { !popopxPecsDeviceIdPattern.matches(it.id) }) return null
  if (entries.any { !Regex("[0-9a-f]{64}").matches(it.keySha256Hex) }) return null

  val sorted = entries.sortedBy { it.id }
  val bodyFields = linkedMapOf<String, Any?>(
    "v" to 1,
    "type" to POPOPX_PECS_CRL_TYPE,
    "epoch" to epoch,
    "issued_at" to popopxPecsIsoSecond(issuedAtMs),
    "entries" to sorted.map { it.fields() },
  )
  val canonical = pecsCanonicalJson(bodyFields)
  val canonicalBytes = canonical.toByteArray(StandardCharsets.UTF_8)
  // Strategy 2 signer gate (`popopx_signer_sign_checked()`): never sign for an ineligible identity.
  if (popopxPecsIdentityEligible(ownerPublicKey) !is PopopxPecsIdentityVerdict.Eligible) return null
  val signature = ed25519Sign(ownerSeed, canonicalBytes) ?: return null
  if (popopxPecsEd25519Verify(ownerPublicKey, canonicalBytes, signature) != PopopxPecsVerifyVerdict.Valid) {
    return null
  }
  return PopopxPecsCrl(
    epoch = epoch,
    issuedAt = popopxPecsIsoSecond(issuedAtMs),
    entries = sorted,
    signatureB64u = base64UrlEncode(signature),
    ownerPublicKeyB64u = base64UrlEncode(ownerPublicKey),
    canonicalBody = canonical,
  )
}

/** SHA-256 of the device public key, the CRL entry's key hash. */
fun popopxPecsKeySha256(devicePublicKey: ByteArray): String = sha256Hex(devicePublicKey)

// MARK: - verification (the recipe every consumer of our artifacts runs)

/**
 * Verify a signed PECS envelope: keep `owner_public_key` and `signature` aside, canonicalize the
 * remaining members exactly like the signer did, and check Ed25519 over those bytes. Works for
 * grants and CRLs alike; the caller decides whether the type is the one it expected.
 */
fun verifyPopopxSignedEnvelope(envelopeJson: String): Boolean {
  val root = runCatching { Json.parseToJsonElement(envelopeJson) }.getOrNull() as? JsonObject ?: return false
  val ownerRaw = (root["owner_public_key"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
  val sigRaw = (root["signature"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
  val ownerKey = base64UrlDecode(ownerRaw.removePrefix("ed25519:")) ?: return false
  val signature = base64UrlDecode(sigRaw.removePrefix("ed25519:")) ?: return false
  if (ownerKey.size != ED25519_PUBLIC_BYTES || signature.size != 64) return false
  // Strategy 2: the envelope's claimed signer must be an eligible device identity.
  if (popopxPecsIdentityEligible(ownerKey) !is PopopxPecsIdentityVerdict.Eligible) return false
  val body = JsonObject(root - "owner_public_key" - "signature")
  // JsonObject is also a Map<String, JsonElement>; the cast picks the element writer (sorted keys
  // through the JSON tree), which is the recipe the signer used.
  val canonical = pecsCanonicalJson(body as JsonElement)
  return popopxPecsEd25519Verify(
    ownerKey,
    canonical.toByteArray(StandardCharsets.UTF_8),
    signature,
  ) == PopopxPecsVerifyVerdict.Valid
}

/** The `type` member of an envelope, for callers that must refuse the wrong document kind. */
fun popopxPecsEnvelopeType(envelopeJson: String): String? {
  val root = runCatching { Json.parseToJsonElement(envelopeJson) }.getOrNull() as? JsonObject ?: return null
  return (root["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

// MARK: - pairing offer

/**
 * One `popopx://device-pair?v=1&id=…&pk=…&n=…` QR (the docs' spelling is `popopx://pair`, so both
 * hosts parse). The payload contains only public bindings and a one-time nonce — the QR is not a
 * secret, only the owner key can turn it into an authorization — but every field that decides
 * what the phone signs is still validated strictly, and an offer that half-parses is refused
 * whole: a grant for a mistyped key or a wrong device id verifies nowhere.
 */
class PopopxDevicePairOffer(
  val deviceId: String,
  val devicePublicKey: ByteArray,
  /** Lower-case hex, normalized; the pairing nonce the grant must echo. */
  val nonceHex: String,
  /** Requested capabilities, filtered to [PopopxPecsScopes.ALL] in canonical order. */
  val scopes: List<String>,
  /** `caps=` transports in canonical order; never empty (defaults to wifi). */
  val transports: List<String>,
  val displayName: String?,
  val chip: String?,
  val lanAddress: String?,
  val port: Int?,
  val expiresAtMs: Long?,
  val rawUri: String,
  /**
   * The signed `not_after` of a v1.2.1 binary offer, in seconds; `0` for legacy JSON codes (their
   * grant carries no not_after and the binding defaults it to 0, matching the iOS lane).
   */
  val notAfterSeconds: Long = 0L,
) {
  val endpoint: String? get() = if (lanAddress != null && port != null) "$lanAddress:$port" else null

  fun isLive(nowMs: Long): Boolean = expiresAtMs == null || nowMs < expiresAtMs

  /**
   * The v1.2.1 challenge binding when the offer carries the 16-byte one-time nonce; null for
   * legacy codes, whose grants keep the 11-field body. Computed lazily so a parse that is never
   * signed costs no hashing.
   */
  val challengeBinding: PopopxPecsChallengeBinding?
    get() {
      if (nonceHex.length != POPOPX_PECS_PAIR_NONCE_BYTES * 2) return null
      val nonce = hexDecode(nonceHex, POPOPX_PECS_PAIR_NONCE_BYTES) ?: return null
      return PopopxPecsChallengeBinding.create(devicePublicKey, nonce, notAfterSeconds)
    }

  companion object {
    private val FIELD_NAMES = setOf("v", "id", "pk", "n", "scopes", "caps", "name", "chip", "lan", "port", "exp", "x")
    private val HOSTS = setOf("device-pair", "pair")
    private val HEX_PATTERN = Regex("[0-9a-fA-F]+")
    private const val MAX_NAME_CHARS = 60
    private const val MAX_CHIP_CHARS = 40
    private const val NONCE_MIN_BYTES = 4
    private const val NONCE_MAX_BYTES = 64

    fun parse(from: String): PopopxDevicePairOffer? {
      // Same BOM / zero-width tolerance as the PPX-LINK offer: clipboard and scanner paths can
      // prepend invisibles that would swallow an otherwise valid pairing code.
      val text = from.trim { it.isWhitespace() || it == '\uFEFF' || it == '\u200B' || it == '\u200C' || it == '\u200D' }
      // A v1.2.1 firmware prints `popopx://pair?v=1&d=<121-byte offer>`; the binary branch takes
      // that whole shape (and rejects a tampered signature) before the JSON query parser sees it.
      PopopxPecsPairOffer.fromUri(text)?.let { return offerFromBinary(it, text) }
      // Case-sensitive on purpose: the docs spell the scheme lowercase and a sibling scheme that
      // only differs by case must not reach the signing path.
      if (!text.startsWith("popopx://")) return null
      val uri = try {
        URI(text)
      } catch (e: Exception) {
        return null
      }
      if (uri.scheme != "popopx") return null
      val host = uri.host?.lowercase() ?: return null
      if (host !in HOSTS) return null
      val query = uri.rawQuery ?: return null
      val fields = HashMap<String, String>()
      for (pair in query.split('&')) {
        val separator = pair.indexOf('=')
        if (separator < 0) continue
        val key = pair.substring(0, separator)
        if (key !in FIELD_NAMES) continue
        fields[key] = pair.substring(separator + 1)
      }
      if (fields["v"] != "1") return null

      val deviceId = fields["id"] ?: return null
      if (!popopxPecsDeviceIdPattern.matches(deviceId)) return null

      val publicKey = decodePublicKey(fields["pk"] ?: return null) ?: return null

      val nonceRaw = fields["n"] ?: return null
      val nonce = if (HEX_PATTERN.matches(nonceRaw)) hexDecode(nonceRaw, NONCE_MAX_BYTES) else null
      if (nonce == null || nonce.size < NONCE_MIN_BYTES) return null

      val scopes = fields["scopes"]
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.let { PopopxPecsScopes.canonical(it) }
        .orEmpty()

      val transports = fields["caps"]
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.let { PopopxPecsTransports.canonical(it) }
        ?.takeIf { it.isNotEmpty() }
        ?: listOf(POPOPX_PECS_DEFAULT_TRANSPORT)

      val name = fields["name"]?.let { decodeComponent(it) }
        ?.split(WHITESPACE)?.filter { it.isNotEmpty() }?.joinToString(" ")
        ?.takeIf { it.isNotEmpty() }
        ?.take(MAX_NAME_CHARS)
      val chip = fields["chip"]?.let { decodeComponent(it) }
        ?.split(WHITESPACE)?.filter { it.isNotEmpty() }?.joinToString(" ")
        ?.takeIf { it.isNotEmpty() }
        ?.take(MAX_CHIP_CHARS)

      // A half-parsed endpoint must not silently drop the LAN push or point it at a typo: when
      // either member is present both must be valid.
      val lanRaw = fields["lan"]?.let { decodeComponent(it) }
      val portRaw = fields["port"]?.toIntOrNull()
      val lanAddress: String?
      val port: Int?
      if (lanRaw != null || fields.containsKey("port")) {
        if (lanRaw == null || !isIPv4(lanRaw)) return null
        if (portRaw == null || portRaw !in 1..65535) return null
        lanAddress = lanRaw
        port = portRaw
      } else {
        lanAddress = null
        port = null
      }

      // Strict when present, like the PPX-LINK `sync` port: an unreadable expiry must not turn a
      // time-limited offer into an unlimited one.
      val expires = if (fields.containsKey("exp")) {
        fields["exp"]?.toLongOrNull()?.takeIf { it > 0 } ?: return null
      } else {
        null
      }

      return PopopxDevicePairOffer(
        deviceId = deviceId,
        devicePublicKey = publicKey,
        nonceHex = hexEncode(nonce),
        scopes = scopes,
        transports = transports,
        displayName = name,
        chip = chip,
        lanAddress = lanAddress,
        port = port,
        expiresAtMs = expires,
        rawUri = text,
      )
    }

    /** The binary offer names no display/capability fields; the device id is derived from its key. */
    private fun offerFromBinary(binary: PopopxPecsPairOffer, raw: String): PopopxDevicePairOffer =
      PopopxDevicePairOffer(
        deviceId = binary.deviceId,
        devicePublicKey = binary.devicePublicKey,
        nonceHex = binary.nonceHex,
        scopes = emptyList(),
        transports = PopopxPecsTransports.canonical(listOf("wifi", "ble")),
        displayName = null,
        chip = null,
        lanAddress = null,
        port = null,
        // `not_after * 1000` overflows for large-but-valid seconds (INT64_MAX would wrap to a
        // negative millisecond value and present a live offer as expired); saturate instead.
        expiresAtMs = when {
          binary.notAfterSeconds == 0L -> null
          binary.notAfterSeconds > Long.MAX_VALUE / 1000L -> Long.MAX_VALUE
          else -> binary.notAfterSeconds * 1000L
        },
        rawUri = raw,
        notAfterSeconds = binary.notAfterSeconds,
      )

    /**
     * The public shape of a binary offer read straight off a device over GATT (Offer
     * characteristic): same fields the `popopx://pair` URI path produces, no URI to echo.
     */
    fun fromBinary(binary: PopopxPecsPairOffer): PopopxDevicePairOffer = offerFromBinary(binary, "")

    /** `pk` is unpadded base64url per the docs; a 64-char hex spelling also decodes. */
    private fun decodePublicKey(raw: String): ByteArray? {
      val value = raw.removePrefix("ed25519:")
      val decoded = if (value.length == 64 && HEX_PATTERN.matches(value)) {
        hexDecode(value, 32)
      } else {
        base64UrlDecode(value)
      } ?: return null
      return decoded.takeIf { it.size == ED25519_PUBLIC_BYTES }
    }

    private val WHITESPACE = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")

    private fun isIPv4(text: String): Boolean {
      val parts = text.split('.')
      if (parts.size != 4) return false
      return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toInt() in 0..255
      }
    }

    private fun decodeComponent(raw: String): String? {
      if (raw.isEmpty()) return null
      return try {
        // NUL/newline smuggled in percent-encoding becomes a separator, not a glyph the UI would
        // render as a box; the white-space collapse in the caller then folds it away.
        URLDecoder.decode(raw, "UTF-8").map { if (it.isISOControl()) ' ' else it }.joinToString("")
      } catch (e: IllegalArgumentException) {
        null
      }
    }
  }
}

// MARK: - datagrams

/** `PPX-AUTH 1 <base64url(envelope JSON)>`, the LAN push the device's pairing listener expects. */
fun popopxPecsDatagram(prefix: String, envelopeJson: String): String? {
  val bytes = envelopeJson.toByteArray(StandardCharsets.UTF_8)
  if (bytes.isEmpty() || bytes.size > POPOPX_PECS_MAX_ENVELOPE_BYTES) return null
  return prefix + base64UrlEncode(bytes)
}

/**
 * Push one datagram three times, 300 ms apart. True means the bytes left the device — UDP has no
 * receipt and nothing here claims one; the caller's UI must say "sent", not "delivered".
 */
suspend fun popopxPecsPushDatagram(lan: String, port: Int, payload: String, attempts: Int = POPOPX_PECS_ATTEMPTS): Boolean =
  withContext(Dispatchers.IO) {
    val target = try {
      InetAddress.getByName(lan)
    } catch (e: Exception) {
      Log.e(TAG, "pecs: push address could not be resolved (${e.javaClass.simpleName})")
      return@withContext false
    }
    try {
      DatagramSocket().use { socket ->
        val bytes = payload.toByteArray(StandardCharsets.UTF_8)
        repeat(attempts) { index ->
          socket.send(DatagramPacket(bytes, bytes.size, target, port))
          if (index < attempts - 1) delay(POPOPX_PECS_ATTEMPT_GAP_MS)
        }
      }
      true
    } catch (e: Exception) {
      // No address and no envelope in the log: both belong to the pairing window.
      Log.e(TAG, "pecs: push datagram could not be sent (${e.javaClass.simpleName})")
      false
    }
  }

/** The scanner / paste / deep-link landing slot; App() renders the confirmation sheet for it. */
object PopopxDevicePairRequests {
  var pending by mutableStateOf<PopopxDevicePairOffer?>(null)
}
