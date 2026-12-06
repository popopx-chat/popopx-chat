package chat.popopx.common.embedded

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.preferencesDir
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * One embedded device the owner has authorized, with the exact grant artifact that was handed
 * over. Everything here is public or signed — the grant envelope is the one the QR/clipboard/push
 * paths reproduce byte for byte, so re-showing a device never re-signs anything.
 */
data class PopopxEmbeddedDeviceRecord(
  val deviceId: String,
  /** Canonical unpadded base64url of the device Ed25519 public key (no `ed25519:` prefix). */
  val devicePublicKeyB64: String,
  val displayName: String?,
  val chip: String?,
  val scopes: List<String>,
  val transports: List<String>,
  val nonceHex: String,
  val issuedAtMs: Long,
  val expiresAtMs: Long,
  /** The ledger epoch the grant was issued under (`crl_epoch` of its body). */
  val issuedCrlEpoch: Long,
  val grantJson: String,
  val lanAddress: String?,
  val port: Int?,
  /** Non-null once the owner has revoked this device; the CRL carries it from then on. */
  val revokedAtMs: Long?,
) {
  val isRevoked: Boolean get() = revokedAtMs != null

  fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs
}

/**
 * The persistent ledger: the CRL epoch high-water mark, every authorized device, and the last CRL
 * envelope this phone issued (kept verbatim so the detail page can re-show and re-push it).
 */
data class PopopxEmbeddedLedger(
  val epoch: Long,
  val devices: List<PopopxEmbeddedDeviceRecord>,
  val crlJson: String?,
) {
  companion object {
    val EMPTY = PopopxEmbeddedLedger(epoch = 0, devices = emptyList(), crlJson = null)
  }
}

/** Hand-built JSON in the same shape as `PopopxLinkedDeviceStore`: a flat file under prefs. */
internal object PopopxEmbeddedLedgerCodec {
  private val json = Json { ignoreUnknownKeys = true }

  fun encode(ledger: PopopxEmbeddedLedger): String = buildJsonObject {
    put("epoch", ledger.epoch)
    put("devices", buildJsonArray {
      for (record in ledger.devices) add(encodeRecord(record))
    })
    if (ledger.crlJson != null) put("crl", ledger.crlJson)
  }.toString()

  private fun encodeRecord(record: PopopxEmbeddedDeviceRecord): JsonObject = buildJsonObject {
    put("deviceId", record.deviceId)
    put("pk", record.devicePublicKeyB64)
    if (record.displayName != null) put("name", record.displayName)
    if (record.chip != null) put("chip", record.chip)
    put("scopes", buildJsonArray { record.scopes.forEach { add(JsonPrimitive(it)) } })
    put("transports", buildJsonArray { record.transports.forEach { add(JsonPrimitive(it)) } })
    put("nonce", record.nonceHex)
    put("issuedAt", record.issuedAtMs)
    put("expiresAt", record.expiresAtMs)
    put("grantEpoch", record.issuedCrlEpoch)
    put("grant", record.grantJson)
    if (record.lanAddress != null) put("lan", record.lanAddress)
    if (record.port != null) put("port", record.port)
    if (record.revokedAtMs != null) put("revokedAt", record.revokedAtMs)
  }

  fun decode(text: String): PopopxEmbeddedLedger? = runCatching {
    val root = json.parseToJsonElement(text).jsonObject
    val epoch = root["epoch"]?.jsonPrimitive?.longOrNull ?: return null
    if (epoch < 0) return null
    val devices = root["devices"]?.jsonArray?.mapNotNull { element ->
      runCatching { decodeRecord(element.jsonObject) }.getOrNull()
    } ?: emptyList()
    // A device with the same id twice would make the list ambiguous; the last grant wins, which
    // is also what saveGrant does at runtime.
    val unique = devices.associateBy { it.deviceId }.values.toList()
    val crl = (root["crl"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    PopopxEmbeddedLedger(epoch = epoch, devices = unique, crlJson = crl)
  }.getOrNull()

  private fun decodeRecord(record: JsonObject): PopopxEmbeddedDeviceRecord {
    val deviceId = record.getValue("deviceId").jsonPrimitive.content
    require(popopxPecsDeviceIdPattern.matches(deviceId))
    val pk = record.getValue("pk").jsonPrimitive.content
    require(base64UrlDecode(pk)?.size == 32)
    val scopes = record["scopes"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
    val transports = record["transports"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
    val nonce = record.getValue("nonce").jsonPrimitive.content
    require(nonce.isNotEmpty())
    val issuedAt = record.getValue("issuedAt").jsonPrimitive.longOrNull ?: error("issuedAt")
    val expiresAt = record.getValue("expiresAt").jsonPrimitive.longOrNull ?: error("expiresAt")
    val grantEpoch = record.getValue("grantEpoch").jsonPrimitive.longOrNull ?: error("grantEpoch")
    val grant = record.getValue("grant").jsonPrimitive.content
    require(grant.isNotEmpty())
    val lan = (record["lan"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val port = record["port"]?.jsonPrimitive?.longOrNull?.takeIf { it in 1..65535 }?.toInt()
    val revokedAt = record["revokedAt"]?.jsonPrimitive?.longOrNull
    return PopopxEmbeddedDeviceRecord(
      deviceId = deviceId,
      devicePublicKeyB64 = pk,
      displayName = (record["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
      chip = (record["chip"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
      scopes = scopes,
      transports = transports,
      nonceHex = nonce,
      issuedAtMs = issuedAt,
      expiresAtMs = expiresAt,
      issuedCrlEpoch = grantEpoch,
      grantJson = grant,
      lanAddress = lan,
      port = port,
      revokedAtMs = revokedAt,
    )
  }
}

/**
 * Pure transition for one revocation: mark the device and bump the epoch exactly once. Kept as a
 * function so the test suite can drive it without the file or the owner key.
 */
internal fun revokeEmbeddedDevice(ledger: PopopxEmbeddedLedger, deviceId: String, nowMs: Long): PopopxEmbeddedLedger {
  var changed = false
  val devices = ledger.devices.map { record ->
    if (record.deviceId == deviceId && record.revokedAtMs == null) {
      changed = true
      record.copy(revokedAtMs = nowMs)
    } else {
      record
    }
  }
  return if (changed) ledger.copy(epoch = ledger.epoch + 1, devices = devices) else ledger
}

/** CRL entries for every revoked device, in id order (the builder sorts again, belt and braces). */
internal fun embeddedCrlEntries(devices: List<PopopxEmbeddedDeviceRecord>): List<PopopxPecsCrlEntry> =
  devices
    .filter { it.revokedAtMs != null }
    .sortedBy { it.deviceId }
    .mapNotNull { record ->
      val revokedAt = record.revokedAtMs ?: return@mapNotNull null
      val publicKey = base64UrlDecode(record.devicePublicKeyB64) ?: return@mapNotNull null
      PopopxPecsCrlEntry(
        id = record.deviceId,
        keySha256Hex = popopxPecsKeySha256(publicKey),
        revokedAt = popopxPecsIsoSecond(revokedAt),
        reason = "owner-revoked",
      )
    }

object PopopxEmbeddedDeviceStore {
  private val file = File(preferencesDir, "popopx-embedded-devices.json")

  var state by mutableStateOf(loadFrom(file))
    private set

  /** Upsert by device id: a fresh grant for the same device replaces the old artifact. */
  fun saveGrant(record: PopopxEmbeddedDeviceRecord) {
    state = state.copy(devices = state.devices.filterNot { it.deviceId == record.deviceId } + record)
    writeTo(file, state)
  }

  fun update(ledger: PopopxEmbeddedLedger) {
    state = ledger
    writeTo(file, ledger)
  }

  internal fun loadFrom(file: File): PopopxEmbeddedLedger = runCatching {
    if (!file.exists()) return PopopxEmbeddedLedger.EMPTY
    PopopxEmbeddedLedgerCodec.decode(file.readText()) ?: PopopxEmbeddedLedger.EMPTY
  }.getOrElse { e ->
    // An unreadable ledger must not take the row down with it; the grants it held are still on
    // the devices, and revoking one again is one tap.
    Log.w(TAG, "embedded: ledger unreadable (${e.javaClass.simpleName})")
    PopopxEmbeddedLedger.EMPTY
  }

  internal fun writeTo(file: File, ledger: PopopxEmbeddedLedger) {
    runCatching {
      preferencesDir.mkdirs()
      file.writeText(PopopxEmbeddedLedgerCodec.encode(ledger))
    }.onFailure { e ->
      Log.e(TAG, "embedded: ledger could not be written (${e.javaClass.simpleName})")
    }
  }
}

// MARK: - issuer glue (sheet + detail page call these; both fail closed with null/false)

/**
 * Turn a pairing offer into a signed grant and persist it. Null on any failure — no owner key, no
 * signature, no record — and the caller shows an error instead of a fake "issued".
 */
fun popopxIssueEmbeddedGrant(
  offer: PopopxDevicePairOffer,
  scopes: Collection<String>,
  validity: PopopxPecsValidity,
  nowMs: Long = System.currentTimeMillis(),
): PopopxEmbeddedDeviceRecord? {
  val seed = PopopxPecsOwnerKey.seed() ?: return null
  val ownerPublic = ed25519PublicKey(seed) ?: return null
  val grant = buildPopopxAuthorizationGrant(
    ownerSeed = seed,
    ownerPublicKey = ownerPublic,
    deviceId = offer.deviceId,
    devicePublicKey = offer.devicePublicKey,
    scopes = scopes,
    transports = offer.transports,
    nonceHex = offer.nonceHex,
    issuedAtMs = nowMs,
    expiresAtMs = nowMs + validity.millis,
    crlEpoch = PopopxEmbeddedDeviceStore.state.epoch,
  ) ?: return null
  val record = PopopxEmbeddedDeviceRecord(
    deviceId = offer.deviceId,
    devicePublicKeyB64 = base64UrlEncode(offer.devicePublicKey),
    displayName = offer.displayName,
    chip = offer.chip,
    scopes = grant.body.scopes,
    transports = grant.body.transports,
    nonceHex = grant.body.nonceHex,
    issuedAtMs = nowMs,
    expiresAtMs = nowMs + validity.millis,
    issuedCrlEpoch = grant.body.crlEpoch,
    grantJson = grant.envelopeJson,
    lanAddress = offer.lanAddress,
    port = offer.port,
    revokedAtMs = null,
  )
  PopopxEmbeddedDeviceStore.saveGrant(record)
  return record
}

/**
 * Revoke one device: sign the new CRL **first**, and only persist the revocation once the signed
 * document exists. A revocation without its CRL would leave the device refused nowhere.
 */
fun popopxRevokeEmbeddedDevice(deviceId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
  val ledger = PopopxEmbeddedDeviceStore.state
  val next = revokeEmbeddedDevice(ledger, deviceId, nowMs)
  if (next === ledger) return true // already revoked (or unknown id): nothing to undo
  val entries = embeddedCrlEntries(next.devices)
  if (entries.isEmpty()) return false
  val seed = PopopxPecsOwnerKey.seed() ?: return false
  val ownerPublic = ed25519PublicKey(seed) ?: return false
  val crl = buildPopopxCrl(seed, ownerPublic, next.epoch, nowMs, entries) ?: return false
  PopopxEmbeddedDeviceStore.update(next.copy(crlJson = crl.envelopeJson))
  return true
}
