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
  /** v1.2.1 challenge the issuing grant bound; null on grants issued before the binding existed. */
  val pairingIdHex: String? = null,
  val offerNonceHashHex: String? = null,
  /** CoreBluetooth `BluetoothDevice.address` of the hardware this record was paired with over BLE. */
  val bleAddress: String? = null,
  /**
   * Serial of the binary PC credential the device holds; `0` on grants issued before the binary
   * artifact existed, which a CRL entry reads as "every serial of this subject".
   */
  val credentialSerial: Long = 0L,
) {
  val isRevoked: Boolean get() = revokedAtMs != null

  fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs

  /** The subject bytes binary credentials and CRL entries are keyed on. */
  val devicePublicKeyBytes: ByteArray?
    get() = chat.popopx.common.crypto.base64UrlDecode(devicePublicKeyB64)
}

/**
 * The phone-side twin of the embedded SDK's consumed-challenge ring (`PECS_PAIR_REPLAY_SLOTS` = 4):
 * the last four `(pairing_id, offer_nonce_hash)` pairs this phone has signed against. Either digest
 * matching counts as the same offer, exactly like the OR-match in `pair_used_contains()`, so a
 * captured offer replayed after an app relaunch is refused before a second grant can exist.
 */
data class PopopxPecsPairUsedRing(
  private val entries: List<Entry> = emptyList(),
) {
  data class Entry(val pairingIdHex: String, val offerNonceHashHex: String)

  fun contains(binding: PopopxPecsChallengeBinding): Boolean =
    entries.any { it.pairingIdHex == binding.pairingIdHex || it.offerNonceHashHex == binding.offerNonceHashHex }

  fun consume(binding: PopopxPecsChallengeBinding): PopopxPecsPairUsedRing {
    val appended = entries + Entry(binding.pairingIdHex, binding.offerNonceHashHex)
    return PopopxPecsPairUsedRing(appended.takeLast(CAPACITY))
  }

  fun toList(): List<Entry> = entries

  companion object {
    const val CAPACITY = 4
    val EMPTY = PopopxPecsPairUsedRing()
  }
}

/**
 * The persistent ledger: the CRL epoch high-water mark, every authorized device, the last CRL
 * envelope this phone issued (kept verbatim so the detail page can re-show and re-push it), and
 * the consumed pairing-challenge ring.
 */
data class PopopxEmbeddedLedger(
  val epoch: Long,
  val devices: List<PopopxEmbeddedDeviceRecord>,
  val crlJson: String?,
  val pairUsed: PopopxPecsPairUsedRing = PopopxPecsPairUsedRing.EMPTY,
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
    if (ledger.pairUsed.toList().isNotEmpty()) {
      put("pairUsed", buildJsonArray {
        for (entry in ledger.pairUsed.toList()) {
          add(buildJsonObject {
            put("pairingId", entry.pairingIdHex)
            put("offerNonceHash", entry.offerNonceHashHex)
          })
        }
      })
    }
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
    if (record.pairingIdHex != null) put("pairingId", record.pairingIdHex)
    if (record.offerNonceHashHex != null) put("offerNonceHash", record.offerNonceHashHex)
    if (record.bleAddress != null) put("bleAddress", record.bleAddress)
    if (record.credentialSerial != 0L) put("credentialSerial", record.credentialSerial)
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
    val pairUsed = root["pairUsed"]?.jsonArray?.mapNotNull { element ->
      runCatching {
        val entry = element.jsonObject
        val pairingId = entry.getValue("pairingId").jsonPrimitive.content
        val nonceHash = entry.getValue("offerNonceHash").jsonPrimitive.content
        require(HEX64.matches(pairingId) && HEX64.matches(nonceHash))
        PopopxPecsPairUsedRing.Entry(pairingId, nonceHash)
      }.getOrNull()
    }?.takeLast(PopopxPecsPairUsedRing.CAPACITY).orEmpty()
    PopopxEmbeddedLedger(
      epoch = epoch,
      devices = unique,
      crlJson = crl,
      pairUsed = PopopxPecsPairUsedRing(pairUsed),
    )
  }.getOrNull()

  private val HEX64 = Regex("[0-9a-f]{64}")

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
    val pairingId = (record["pairingId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
      ?.takeIf { HEX64.matches(it) }
    val offerNonceHash = (record["offerNonceHash"] as? JsonPrimitive)?.takeIf { it.isString }?.content
      ?.takeIf { HEX64.matches(it) }
    val bleAddress = (record["bleAddress"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val credentialSerial = record["credentialSerial"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 } ?: 0L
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
      pairingIdHex = pairingId,
      offerNonceHashHex = offerNonceHash,
      bleAddress = bleAddress,
      credentialSerial = credentialSerial,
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
    saveGrant(record, consumed = null)
  }

  /**
   * Persist the device record and, when the grant bound a v1.2.1 challenge, consume that binding in
   * the same write. The caller has already refused a ring hit, so consuming here cannot mask a
   * replay: it only records the challenge that was just signed.
   */
  fun saveGrant(record: PopopxEmbeddedDeviceRecord, consumed: PopopxPecsChallengeBinding?) {
    var next = state.copy(devices = state.devices.filterNot { it.deviceId == record.deviceId } + record)
    if (consumed != null) next = next.copy(pairUsed = next.pairUsed.consume(consumed))
    state = next
    writeTo(file, next)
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

/** Why issuance stopped; the sheet turns each into its own localized line. */
enum class PopopxEmbeddedIssueFailure {
  EXPIRED,
  REPLAY,
  UNAVAILABLE,
}

sealed class PopopxEmbeddedIssueResult {
  data class Issued(
    val record: PopopxEmbeddedDeviceRecord,
    /** The binary PC credential the device must be handed over GATT; null only for legacy callers. */
    val binaryCredential: PopopxPecsCredential? = null,
  ) : PopopxEmbeddedIssueResult()

  data class Failed(val reason: PopopxEmbeddedIssueFailure) : PopopxEmbeddedIssueResult()
}

/**
 * Turn a pairing offer into a signed grant and persist it. Three checks gate the signing, in the
 * order the C responder applies them: the offer must still be live, its challenge must not be in
 * the consumed ring, and every artifact (owner key, signature, record) must exist. The binding is
 * only consumed after the signature verified, so a storage failure cannot burn a challenge.
 */
fun popopxIssueEmbeddedGrantChecked(
  offer: PopopxDevicePairOffer,
  scopes: Collection<String>,
  validity: PopopxPecsValidity,
  nowMs: Long = System.currentTimeMillis(),
): PopopxEmbeddedIssueResult {
  if (!offer.isLive(nowMs)) return PopopxEmbeddedIssueResult.Failed(PopopxEmbeddedIssueFailure.EXPIRED)
  val binding = offer.challengeBinding
  if (binding != null && PopopxEmbeddedDeviceStore.state.pairUsed.contains(binding)) {
    return PopopxEmbeddedIssueResult.Failed(PopopxEmbeddedIssueFailure.REPLAY)
  }
  val seed = PopopxPecsOwnerKey.seed() ?: return PopopxEmbeddedIssueResult.Failed(PopopxEmbeddedIssueFailure.UNAVAILABLE)
  val ownerPublic = ed25519PublicKey(seed) ?: return PopopxEmbeddedIssueResult.Failed(PopopxEmbeddedIssueFailure.UNAVAILABLE)
  val expiresAtMs = nowMs + validity.millis
  val grant = buildPopopxAuthorizationGrant(
    ownerSeed = seed,
    ownerPublicKey = ownerPublic,
    deviceId = offer.deviceId,
    devicePublicKey = offer.devicePublicKey,
    scopes = scopes,
    transports = offer.transports,
    nonceHex = offer.nonceHex,
    issuedAtMs = nowMs,
    expiresAtMs = expiresAtMs,
    crlEpoch = PopopxEmbeddedDeviceStore.state.epoch,
    pairBinding = binding,
  ) ?: return PopopxEmbeddedIssueResult.Failed(PopopxEmbeddedIssueFailure.UNAVAILABLE)
  // The binary credential is what the device's session layer verifies, so a failure to mint it is
  // an issuance failure: a record whose device could never complete a session would be a lie.
  val serial = popopxPecsNewCredentialSerial()
  val binaryCredential = popopxPecsIssueCredential(
    issuerSeed = seed,
    issuerPublicKey = ownerPublic,
    subjectPublicKey = offer.devicePublicKey,
    capabilities = PopopxPecsCaps.of(grant.body.scopes),
    serial = serial,
    notBeforeSeconds = 0,
    notAfterSeconds = expiresAtMs / 1000,
    label = "device".encodeToByteArray(),
  ) ?: return PopopxEmbeddedIssueResult.Failed(PopopxEmbeddedIssueFailure.UNAVAILABLE)
  val record = PopopxEmbeddedDeviceRecord(
    deviceId = offer.deviceId,
    devicePublicKeyB64 = base64UrlEncode(offer.devicePublicKey),
    displayName = offer.displayName,
    chip = offer.chip,
    scopes = grant.body.scopes,
    transports = grant.body.transports,
    nonceHex = grant.body.nonceHex,
    issuedAtMs = nowMs,
    expiresAtMs = expiresAtMs,
    issuedCrlEpoch = grant.body.crlEpoch,
    grantJson = grant.envelopeJson,
    lanAddress = offer.lanAddress,
    port = offer.port,
    revokedAtMs = null,
    pairingIdHex = grant.body.pairingIdHex,
    offerNonceHashHex = grant.body.offerNonceHashHex,
    bleAddress = null,
    credentialSerial = serial,
  )
  PopopxEmbeddedDeviceStore.saveGrant(record, consumed = binding)
  return PopopxEmbeddedIssueResult.Issued(record, binaryCredential)
}

/** Legacy shape for callers that only need success/failure. */
fun popopxIssueEmbeddedGrant(
  offer: PopopxDevicePairOffer,
  scopes: Collection<String>,
  validity: PopopxPecsValidity,
  nowMs: Long = System.currentTimeMillis(),
): PopopxEmbeddedDeviceRecord? =
  (popopxIssueEmbeddedGrantChecked(offer, scopes, validity, nowMs) as? PopopxEmbeddedIssueResult.Issued)?.record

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

// MARK: - binary artifacts (what the device adapter verifies)

/** A nonzero u63 serial, the identifier a binary CRL entry carries for one device. */
fun popopxPecsNewCredentialSerial(): Long {
  val bytes = chat.popopx.common.crypto.randomBytes(8)
  var value = 0L
  for (i in 0 until 8) value = value or ((bytes[i].toLong() and 0xFF) shl (8 * i))
  value = value and Long.MAX_VALUE
  return if (value == 0L) 1L else value
}

/** `(subject, serial)` pairs for the binary `PR` CRL; serial `0` revokes every serial of a subject. */
internal fun embeddedBinaryCrlEntries(devices: List<PopopxEmbeddedDeviceRecord>): List<Pair<ByteArray, Long>> =
  devices
    .filter { it.revokedAtMs != null }
    .sortedBy { it.deviceId }
    .mapNotNull { record ->
      val publicKey = record.devicePublicKeyBytes ?: return@mapNotNull null
      publicKey to record.credentialSerial
    }

/**
 * Sign the binary `PR` revocation list at the ledger's current epoch — the artifact pushed over the
 * CRL characteristic so devices distrust revoked peers. Null when nothing is revoked (an empty list
 * cannot be signed, exactly like `popopx_crl_sign()`).
 */
fun popopxMintEmbeddedBinaryCrl(
  ledger: PopopxEmbeddedLedger = PopopxEmbeddedDeviceStore.state,
  nowMs: Long = System.currentTimeMillis(),
): PopopxPecsRevocationList? {
  val entries = embeddedBinaryCrlEntries(ledger.devices)
  if (entries.isEmpty() || ledger.epoch < 1) return null
  val seed = PopopxPecsOwnerKey.seed() ?: return null
  val ownerPublic = ed25519PublicKey(seed) ?: return null
  return popopxPecsSignRevocationList(
    issuerSeed = seed,
    issuerPublicKey = ownerPublic,
    epoch = ledger.epoch,
    issuedAtSeconds = nowMs / 1000,
    ttlSeconds = 0,
    entries = entries,
  )
}

/** Persist which BLE address this record was paired with; the detail page targets it. */
fun popopxAttachEmbeddedBleAddress(deviceId: String, address: String?) {
  val ledger = PopopxEmbeddedDeviceStore.state
  val devices = ledger.devices.map { record ->
    if (record.deviceId == deviceId && record.bleAddress != address) record.copy(bleAddress = address) else record
  }
  if (devices != ledger.devices) PopopxEmbeddedDeviceStore.update(ledger.copy(devices = devices))
}

/**
 * Re-mint the binary PC credential a paired record's device holds. Same serial, capabilities and
 * window as the one written at pairing time, and Ed25519 is deterministic, so this reproduces the
 * exact bytes — re-pushing it never invalidates the serial a CRL would name.
 */
fun popopxMintEmbeddedBinaryCredential(record: PopopxEmbeddedDeviceRecord): PopopxPecsCredential? {
  val subject = record.devicePublicKeyBytes ?: return null
  val seed = PopopxPecsOwnerKey.seed() ?: return null
  val ownerPublic = ed25519PublicKey(seed) ?: return null
  return popopxPecsIssueCredential(
    issuerSeed = seed,
    issuerPublicKey = ownerPublic,
    subjectPublicKey = subject,
    capabilities = PopopxPecsCaps.of(record.scopes),
    serial = record.credentialSerial,
    notBeforeSeconds = 0,
    notAfterSeconds = record.expiresAtMs / 1000,
    label = "device".encodeToByteArray(),
  )
}

/** The offer shell (device key + nonce) a stored record needs to arm a session. */
fun popopxEmbeddedSessionOffer(record: PopopxEmbeddedDeviceRecord): PopopxPecsPairOffer? {
  val publicKey = record.devicePublicKeyBytes ?: return null
  val nonce = chat.popopx.common.crypto.hexDecode(record.nonceHex, POPOPX_PECS_PAIR_NONCE_BYTES) ?: return null
  return PopopxPecsPairOffer.fromRecord(publicKey, nonce, record.expiresAtMs / 1000)
}
