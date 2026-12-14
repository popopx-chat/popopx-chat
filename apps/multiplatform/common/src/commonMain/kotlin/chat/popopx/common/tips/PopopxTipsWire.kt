package chat.popopx.common.tips

//
//  PopopxTipsWire.kt
//  commonMain
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The `popopx.tips.v1` contract family, drafted here for the same reason the channels wire was: no iOS
//  producer exists, so Android's canonical form IS the spec the Mac Node will align to.
//
//  Three artifacts:
//    - `manifest.json`  — the creator's payment routes, Ed25519-signed by the node key (TOFU-pinned like
//      the feed and channels). Shipped over the same XFTP artifact chain, so the bonded-node identity gate
//      that guards the other two artifacts guards this one too.
//    - the tip receipt — a canonical body the payer's app sends as a plain DM through the EXISTING E2E
//      session. It carries NO signature, deliberately: sender authenticity is the messaging layer's job,
//      and inventing a second signature here would imply a key this device does not have. The receipt is a
//      declaration ("I have paid"), never a proof; creators reconcile it against their own wallet.
//    - the compute ticket — the relay work record. The algorithm (session bytes, seconds, window) is frozen
//      here; the creator countersigns later. Until the P2P relay data plane ships, no session exists, so no
//      ticket can fire — that is the honest state, not a wiring gap to paper over.
//

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.discover.popopxJsonDecode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Where a tip is routed. The wire spelling is the manifest field that carries the route. */
enum class PopopxTipScheme(val wire: String) {
  BTC("btc"),
  LIGHTNING("lightning"),
  BTCPAY("btcpay"),
}

/** The creator's signed payment profile. Empty strings mean "this route is not offered". */
data class PopopxCreatorManifest(
  val schema: String,
  val generatedAt: String,
  val nodeId: String,
  val publicKey: String,
  /** On-chain address (base58/bech32 charset), or "". */
  val btc: String,
  /** lud16 Lightning address (`name@domain`), or "". Not an invoice: the wallet supplies the amount. */
  val lightning: String,
  /** Creator-chosen https payment page (BTCPay checkout, store POS…), or "". */
  val btcpay: String,
  /** Unpadded base64url Ed25519 signature over the seven-key body. */
  val signature: String,
) {
  val routes: List<PopopxTipScheme>
    get() = buildList {
      if (btc.isNotEmpty()) add(PopopxTipScheme.BTC)
      if (lightning.isNotEmpty()) add(PopopxTipScheme.LIGHTNING)
      if (btcpay.isNotEmpty()) add(PopopxTipScheme.BTCPAY)
    }

  fun addressFor(scheme: PopopxTipScheme): String = when (scheme) {
    PopopxTipScheme.BTC -> btc
    PopopxTipScheme.LIGHTNING -> lightning
    PopopxTipScheme.BTCPAY -> btcpay
  }

  internal fun stringField(key: String): String? = when (key) {
    "btc" -> btc
    "btcpay" -> btcpay
    "generatedAt" -> generatedAt
    "lightning" -> lightning
    "nodeId" -> nodeId
    "publicKey" -> publicKey
    "schema" -> schema
    "signature" -> signature
    else -> null
  }
}

/** What this device keeps between launches — the verified manifest plus the key that signed it. */
data class PopopxTipsSnapshot(
  val manifest: PopopxCreatorManifest,
  /** Milliseconds since 1970 of the last manifest whose key was NOT the pinned one (feed/channels twin). */
  val keyChangedAtMs: Long? = null,
) {
  companion object {
    fun fromJson(json: JsonElement?): PopopxTipsSnapshot? {
      val obj = json as? JsonObject ?: return null
      val manifest = PopopxTipsWire.decodeManifest(obj) ?: return null
      val keyChangedAtMs = obj["keyChangedAtMs"]?.let { (it as? JsonPrimitive)?.let { p -> if (p.isString) null else p.content.toLongOrNull() } }
      return PopopxTipsSnapshot(manifest, keyChangedAtMs)
    }

    fun toJson(snapshot: PopopxTipsSnapshot): JsonObject {
      val members = LinkedHashMap<String, JsonElement>()
      for (key in PopopxTipsWire.MANIFEST_KEYS) {
        members[key] = JsonPrimitive(snapshot.manifest.stringField(key) ?: "")
      }
      snapshot.keyChangedAtMs?.let { members["keyChangedAtMs"] = JsonPrimitive(it) }
      return JsonObject(members)
    }
  }
}

/** Reasons this layer can refuse a manifest, same taxonomy as the feed and channels wires. */
enum class PopopxTipsRefusal {
  MALFORMED_JSON,
  SCHEMA,
  /** A field is missing, the wrong type, or outside the shape the producer always writes. */
  SHAPE,
  EMPTY_KEY,
  EMPTY_SIG,
  SIGNATURE,
  KEY_MISMATCH,
}

sealed class PopopxTipsVerdict {
  data class Accepted(val manifest: PopopxCreatorManifest) : PopopxTipsVerdict()
  data class Refused(val reason: PopopxTipsRefusal) : PopopxTipsVerdict()
}

sealed class PopopxTipsApply {
  data class Stored(val snapshot: PopopxTipsSnapshot) : PopopxTipsApply()
  data class Refused(val reason: PopopxTipsRefusal, val state: PopopxTipsSnapshot?) : PopopxTipsApply()
}

/**
 * The payer's declaration that a payment was made. `reference` is the id the payer SAW next to the address
 * (generated when the sheet opened), so a creator can match the DM against the payment they received; it
 * proves nothing by itself and the wire says so.
 */
data class PopopxTipReceipt(
  val schema: String,
  val reference: String,
  val scheme: PopopxTipScheme,
  val amountSats: Long,
  val videoId: String,
  val claimedAtMs: Long,
)

/** A relay work record over one session window. `kind` is "relay" until transcoding/subtitles exist. */
data class PopopxComputeTicket(
  val schema: String,
  val kind: String,
  val bytes: Long,
  val startedAtMs: Long,
  val endedAtMs: Long,
)

object PopopxTipsWire {
  const val MANIFEST_SCHEMA_IDENTIFIER = "popopx.tips.manifest.v1"
  const val RECEIPT_SCHEMA_IDENTIFIER = "popopx.tips.receipt.v1"
  const val COMPUTE_SCHEMA_IDENTIFIER = "popopx.tips.compute.v1"

  const val MANIFEST_ARTIFACT_FILE_NAME = "manifest.json"

  /** A payment profile is a handful of strings; anything larger is not this artifact. */
  const val MAXIMUM_MANIFEST_BYTES = 65_536L

  /** Relay sessions below this earn nothing — a ticket for 4 KiB of clock noise is spam. */
  const val MINIMUM_TICKET_BYTES = 1_048_576L

  private const val ED25519_PUBLIC_BYTES = 32
  private const val BASE64URL_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

  /** `[.sortedKeys]` order, checked against the same measured table the other wires use. */
  internal val MANIFEST_BODY_KEYS = listOf("btc", "btcpay", "generatedAt", "lightning", "nodeId", "publicKey", "schema")
  internal val MANIFEST_KEYS = MANIFEST_BODY_KEYS + "signature"
  internal val RECEIPT_BODY_KEYS = listOf("amountSats", "claimedAtMs", "reference", "schema", "scheme", "videoId")
  internal val COMPUTE_BODY_KEYS = listOf("bytes", "endedAtMs", "kind", "schema", "startedAtMs")

  fun isArtifact(fileName: String, byteCount: Long): Boolean =
    fileName == MANIFEST_ARTIFACT_FILE_NAME && byteCount > 0L && byteCount <= MAXIMUM_MANIFEST_BYTES

  // MARK: Canonical bodies

  fun canonicalManifestBody(manifest: PopopxCreatorManifest): ByteArray =
    toUtf8(renderManifest(manifest, MANIFEST_BODY_KEYS))

  fun canonicalReceiptBody(receipt: PopopxTipReceipt): ByteArray {
    val builder = StringBuilder()
    builder.append('{')
    RECEIPT_BODY_KEYS.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      appendQuoted(builder, key)
      builder.append(':')
      when (key) {
        "amountSats" -> builder.append(receipt.amountSats.toString())
        "claimedAtMs" -> builder.append(receipt.claimedAtMs.toString())
        "reference" -> appendQuoted(builder, receipt.reference)
        "schema" -> appendQuoted(builder, receipt.schema)
        "scheme" -> appendQuoted(builder, receipt.scheme.wire)
        "videoId" -> appendQuoted(builder, receipt.videoId)
      }
    }
    builder.append('}')
    return toUtf8(builder.toString())
  }

  fun canonicalTicketBody(ticket: PopopxComputeTicket): ByteArray {
    val builder = StringBuilder()
    builder.append('{')
    COMPUTE_BODY_KEYS.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      appendQuoted(builder, key)
      builder.append(':')
      when (key) {
        "bytes" -> builder.append(ticket.bytes.toString())
        "endedAtMs" -> builder.append(ticket.endedAtMs.toString())
        "kind" -> appendQuoted(builder, ticket.kind)
        "schema" -> appendQuoted(builder, ticket.schema)
        "startedAtMs" -> builder.append(ticket.startedAtMs.toString())
      }
    }
    builder.append('}')
    return toUtf8(builder.toString())
  }

  private fun renderManifest(manifest: PopopxCreatorManifest, keys: List<String>): String {
    val builder = StringBuilder()
    builder.append('{')
    keys.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      appendQuoted(builder, key)
      builder.append(':')
      appendQuoted(builder, manifest.stringField(key) ?: "")
    }
    builder.append('}')
    return builder.toString()
  }

  private fun appendQuoted(builder: StringBuilder, text: String) {
    builder.append('"')
    escapeInto(builder, text)
    builder.append('"')
  }

  private fun toUtf8(text: String): ByteArray = text.encodeToByteArray()

  /** The same measured escape table as the feed and channels wires; the copies exist so none can drift alone. */
  private fun escapeInto(builder: StringBuilder, text: String) {
    var index = 0
    while (index < text.length) {
      val character = text[index]
      val pair = character.isHighSurrogate() &&
        index + 1 < text.length &&
        text[index + 1].isLowSurrogate()
      when {
        pair -> {
          builder.append(character).append(text[index + 1])
          index += 1
        }
        character == '"' -> builder.append("\\\"")
        character == '\\' -> builder.append("\\\\")
        character.code == 0x08 -> builder.append("\\b")
        character.code == 0x0C -> builder.append("\\f")
        character.code == 0x09 -> builder.append("\\t")
        character.code == 0x0A -> builder.append("\\n")
        character.code == 0x0D -> builder.append("\\r")
        character.code < 0x20 -> builder.append("\\u00").append(hexDigit(character.code shr 4)).append(hexDigit(character.code and 0x0F))
        else -> builder.append(character)
      }
      index += 1
    }
  }

  private fun hexDigit(nibble: Int): Char =
    if (nibble < 10) ('0' + nibble) else ('a' + (nibble - 10))

  // MARK: Parsing and verification

  fun parse(bytes: ByteArray): PopopxTipsVerdict {
    if (bytes.size > MAXIMUM_MANIFEST_BYTES) return PopopxTipsVerdict.Refused(PopopxTipsRefusal.MALFORMED_JSON)
    val obj = popopxJsonDecode(bytes.decodeToString()) as? JsonObject
      ?: return PopopxTipsVerdict.Refused(PopopxTipsRefusal.MALFORMED_JSON)
    // Schema first, like the channels wire: a frame that names another protocol is refused as such,
    // whatever its key set looks like.
    val schema = strictText(obj, "schema") ?: return PopopxTipsVerdict.Refused(PopopxTipsRefusal.SCHEMA)
    if (schema != MANIFEST_SCHEMA_IDENTIFIER) return PopopxTipsVerdict.Refused(PopopxTipsRefusal.SCHEMA)
    if (obj.keys != MANIFEST_KEYS.toSet()) return PopopxTipsVerdict.Refused(PopopxTipsRefusal.SHAPE)
    val manifest = decodeManifest(obj) ?: return PopopxTipsVerdict.Refused(PopopxTipsRefusal.SHAPE)
    return PopopxTipsVerdict.Accepted(manifest)
  }

  /** Shape gate for one manifest object; shared by [parse] and the stored snapshot's decoder. */
  internal fun decodeManifest(obj: JsonObject): PopopxCreatorManifest? {
    val schema = strictText(obj, "schema") ?: return null
    if (schema != MANIFEST_SCHEMA_IDENTIFIER) return null
    val generatedAt = strictText(obj, "generatedAt") ?: return null
    if (generatedAt.isEmpty() || generatedAt.length > 40 || instantMillis(generatedAt) == null) return null
    val nodeId = strictText(obj, "nodeId") ?: return null
    if (nodeId.isEmpty() || nodeId.length > 100) return null
    val publicKey = strictText(obj, "publicKey") ?: return null
    if (keyBytes(publicKey) == null) return null
    val signature = strictText(obj, "signature") ?: return null
    if (signature.isEmpty()) return null
    val btc = strictText(obj, "btc") ?: return null
    if (btc.isNotEmpty() && !validBtcAddress(btc)) return null
    val lightning = strictText(obj, "lightning") ?: return null
    if (lightning.isNotEmpty() && !validLightningAddress(lightning)) return null
    val btcpay = strictText(obj, "btcpay") ?: return null
    if (btcpay.isNotEmpty() && !validBtcpayUrl(btcpay)) return null
    if (btc.isEmpty() && lightning.isEmpty() && btcpay.isEmpty()) return null
    return PopopxCreatorManifest(schema, generatedAt, nodeId, publicKey, btc, lightning, btcpay, signature)
  }

  /**
   * KEY_MISMATCH first (identity), then the signature over the canonical body. No recency gate: an old
   * manifest names the same address, so replaying one changes nothing an attacker could exploit; rotation
   * is what the pin is for, and rotation always refuses.
   */
  fun verify(manifest: PopopxCreatorManifest, trustedPublicKey: String?): PopopxTipsVerdict {
    if (trustedPublicKey != null && trustedPublicKey != manifest.publicKey) {
      return PopopxTipsVerdict.Refused(PopopxTipsRefusal.KEY_MISMATCH)
    }
    val key = keyBytes(manifest.publicKey) ?: return PopopxTipsVerdict.Refused(PopopxTipsRefusal.EMPTY_KEY)
    if (!verifySignature(manifest.signature, canonicalManifestBody(manifest), key)) {
      return PopopxTipsVerdict.Refused(PopopxTipsRefusal.SIGNATURE)
    }
    return PopopxTipsVerdict.Accepted(manifest)
  }

  fun verify(bytes: ByteArray, trustedPublicKey: String?): PopopxTipsVerdict =
    when (val parsed = parse(bytes)) {
      is PopopxTipsVerdict.Refused -> parsed
      is PopopxTipsVerdict.Accepted -> verify(parsed.manifest, trustedPublicKey)
    }

  /** TOFU pin + rotation refusal; same store-side chain as the feed's and channels' [ingest]. */
  fun ingest(data: ByteArray, current: PopopxTipsSnapshot?, nowMs: Long): PopopxTipsApply =
    when (val verdict = verify(data, current?.manifest?.publicKey)) {
      is PopopxTipsVerdict.Accepted -> {
        PopopxTipsApply.Stored(PopopxTipsSnapshot(verdict.manifest, current?.keyChangedAtMs))
      }
      is PopopxTipsVerdict.Refused -> {
        val state = current
        if (verdict.reason != PopopxTipsRefusal.KEY_MISMATCH || state == null || state.keyChangedAtMs != null) {
          PopopxTipsApply.Refused(verdict.reason, state)
        } else {
          PopopxTipsApply.Refused(verdict.reason, state.copy(keyChangedAtMs = nowMs))
        }
      }
    }

  // MARK: Builders the app side owns

  /** The id the payer sees next to the address; uppercase hex, 8 characters. Not a nonce — a match key. */
  fun newReceiptReference(): String {
    val bytes = randomBytes(4)
    val digits = "0123456789ABCDEF"
    val builder = StringBuilder(8)
    for (byte in bytes) {
      val value = byte.toInt() and 0xFF
      builder.append(digits[value shr 4]).append(digits[value and 0x0F])
    }
    return builder.toString()
  }

  fun receipt(
    reference: String,
    scheme: PopopxTipScheme,
    amountSats: Long,
    videoId: String,
    claimedAtMs: Long,
  ): PopopxTipReceipt =
    PopopxTipReceipt(RECEIPT_SCHEMA_IDENTIFIER, reference, scheme, amountSats, videoId, claimedAtMs)

  /**
   * Null below [MINIMUM_TICKET_BYTES] or for a non-positive window: a ticket must record real work.
   * Any P2P relay data plane feeding this ticket is Relay-First by hard rule: shards cross the public
   * network only blind through the POPOPX encrypted relay — no public DHT or unauthenticated direct
   * node may learn this device's real IP (same-LAN Cabin discovery and the user's explicit
   * "allow public direct" setting are the only direct paths); mirroring stays within the followed
   * members of one channel, never a cross-channel subscription broadcast; relay-cached shards are
   * ciphertext under LRU + TTL cleanup.
   */
  fun relayTicket(bytes: Long, seconds: Long, endedAtMs: Long): PopopxComputeTicket? {
    if (bytes < MINIMUM_TICKET_BYTES || seconds <= 0L || endedAtMs <= 0L) return null
    val startedAtMs = endedAtMs - seconds * 1000L
    if (startedAtMs <= 0L) return null
    return PopopxComputeTicket(COMPUTE_SCHEMA_IDENTIFIER, "relay", bytes, startedAtMs, endedAtMs)
  }

  /** BIP21 amount text: sats to BTC decimals without floating point — "1000" is "0.00001". */
  fun bip21AmountText(sats: Long): String {
    val whole = sats / 100_000_000L
    val fraction = (sats % 100_000_000L).toString().padStart(8, '0').trimEnd('0')
    return if (fraction.isEmpty()) whole.toString() else "$whole.$fraction"
  }

  // MARK: Primitives

  internal fun keyBytes(text: String): ByteArray? {
    if (!isUnpaddedBase64URL(text)) return null
    val raw = base64UrlDecode(text) ?: return null
    return if (raw.size == ED25519_PUBLIC_BYTES) raw else null
  }

  internal fun verifySignature(signature: String, body: ByteArray, key: ByteArray): Boolean {
    if (!isUnpaddedBase64URL(signature)) return false
    val raw = base64UrlDecode(signature) ?: return false
    return ed25519Verify(key, body, raw)
  }

  internal fun isUnpaddedBase64URL(text: String): Boolean =
    text.isNotEmpty() && text.all { BASE64URL_ALPHABET.contains(it) } && text.length % 4 != 1

  internal fun instantMillis(text: String): Long? = try {
    kotlinx.datetime.Instant.parse(text).toEpochMilliseconds()
  } catch (_: Exception) {
    null
  }

  private fun validBtcAddress(text: String): Boolean =
    text.length in 14..100 && text.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }

  private fun validLightningAddress(text: String): Boolean {
    if (text.length !in 3..200) return false
    val at = text.indexOf('@')
    if (at <= 0 || at == text.length - 1) return false
    if (text.indexOf('@', at + 1) != -1) return false
    return text.all { it.code in 0x21..0x7E }
  }

  private fun validBtcpayUrl(text: String): Boolean =
    text.length in 9..300 && text.startsWith("https://") &&
      text.length > "https://".length && text.all { it.code in 0x21..0x7E }
}

private fun strictText(obj: JsonObject, key: String): String? {
  val primitive = obj[key] as? JsonPrimitive ?: return null
  return if (primitive.isString) primitive.content else null
}
