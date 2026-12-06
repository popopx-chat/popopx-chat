package chat.popopx.desktop.devices

import chat.popopx.common.pecs.PecsCrlEntry
import chat.popopx.common.pecs.PecsDeviceLink
import chat.popopx.common.pecs.PecsValidity
import chat.popopx.common.pecs.PopopxPecs
import chat.popopx.common.pecs.buildPecsCrlBody
import chat.popopx.common.pecs.buildPecsGrant
import chat.popopx.common.pecs.crlEpochFromEnvelope
import chat.popopx.common.pecs.crlEntriesFromEnvelope
import chat.popopx.common.pecs.isoInstantUtc
import chat.popopx.common.pecs.pecsCredentialJson
import chat.popopx.common.pecs.pecsKeySha256Hex
import chat.popopx.common.pecs.randomPecsNonce
import chat.popopx.common.pecs.signPecsCrlEnvelope
import chat.popopx.common.pecs.signPecsGrant
import chat.popopx.common.pecs.validityDurationMs
import chat.popopx.common.platform.preferencesDir
import chat.popopx.desktop.pairing.DesktopDeviceIdentity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

// The embedded-devices ledger: every POPOPX_AUTHORIZATION this Mac has signed, plus the current
// POPOPX_CRL envelope. The file holds public credentials only — no private keys; the signing key
// stays in the same secret store as the desktop device identity (PairingKeychain).

data class PecsStoredGrant(
  val id: String,
  val publicKeyBase64URL: String,
  val scopes: List<String>,
  val transports: List<String>,
  val issuedAtIso: String,
  val expiresAtIso: String?,
  val expiresAtMs: Long?,
  val crlEpoch: Int,
  val nonce: String,
  val credentialJson: String,
  val keySha256Hex: String,
  val revoked: Boolean,
  val revokedAtIso: String?,
)

data class PecsLedgerSnapshot(
  val crlEpoch: Int = PopopxPecs.INITIAL_CRL_EPOCH,
  val crlJson: String? = null,
  val grants: List<PecsStoredGrant> = emptyList(),
)

object PopopxEmbeddedDevicesStore {
  private val json = Json { ignoreUnknownKeys = true }

  private fun storeFile(dir: File): File = File(dir, "embedded-devices.json")

  fun load(dir: File = preferencesDir): PecsLedgerSnapshot {
    val file = storeFile(dir)
    if (!file.isFile) return PecsLedgerSnapshot()
    val root = runCatching { json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
      ?: return PecsLedgerSnapshot()
    val crlEpoch = root["crlEpoch"]?.jsonPrimitive?.intOrNull ?: PopopxPecs.INITIAL_CRL_EPOCH
    val crlJson = root["crlJson"]?.jsonPrimitive?.contentOrNull
    val grants = runCatching {
      root["grants"]!!.jsonArray.mapNotNull { element -> parseGrant(element.jsonObject) }
    }.getOrDefault(emptyList())
    return PecsLedgerSnapshot(crlEpoch = crlEpoch, crlJson = crlJson, grants = grants)
  }

  fun save(snapshot: PecsLedgerSnapshot, dir: File = preferencesDir) {
    val root = buildJsonObject {
      put("v", 1)
      put("crlEpoch", snapshot.crlEpoch)
      if (snapshot.crlJson == null) put("crlJson", JsonNull) else put("crlJson", snapshot.crlJson)
      put("grants", JsonArray(snapshot.grants.map { grantJson(it) }))
    }
    runCatching {
      dir.mkdirs()
      storeFile(dir).writeText(root.toString())
    }
  }

  /** Signs the grant with the desktop identity key; returns the updated ledger and the new record. */
  fun recordIssue(
    snapshot: PecsLedgerSnapshot,
    link: PecsDeviceLink,
    scopes: List<String>,
    validity: PecsValidity,
    identity: DesktopDeviceIdentity,
    nowMs: Long,
    dir: File = preferencesDir,
  ): Pair<PecsLedgerSnapshot, PecsStoredGrant>? {
    val nonce = link.nonce ?: randomPecsNonce()
    val grant = buildPecsGrant(
      link = link,
      ownerId = identity.deviceId,
      scopes = scopes,
      validity = validity,
      nowMs = nowMs,
      crlEpoch = snapshot.crlEpoch,
      nonce = nonce,
    )
    val signature = signPecsGrant(grant) { identity.sign(it) } ?: return null
    val credential = pecsCredentialJson(grant, signature, pretty = true)
    val record = PecsStoredGrant(
      id = link.id,
      publicKeyBase64URL = link.publicKeyBase64URL,
      scopes = scopes,
      transports = link.caps,
      issuedAtIso = isoInstantUtc(nowMs),
      expiresAtIso = validityDurationMs(validity)?.let { isoInstantUtc(nowMs + it) },
      expiresAtMs = validityDurationMs(validity)?.let { nowMs + it },
      crlEpoch = snapshot.crlEpoch,
      nonce = nonce,
      credentialJson = credential,
      keySha256Hex = pecsKeySha256Hex(link.publicKeyBase64URL) ?: return null,
      revoked = false,
      revokedAtIso = null,
    )
    val next = snapshot.copy(grants = snapshot.grants + record)
    save(next, dir)
    return next to record
  }

  /** Appends the device to the CRL, bumps the epoch by one and signs the whole envelope again. */
  fun recordRevoke(
    snapshot: PecsLedgerSnapshot,
    id: String,
    identity: DesktopDeviceIdentity,
    nowMs: Long,
    dir: File = preferencesDir,
  ): PecsLedgerSnapshot? {
    val target = snapshot.grants.firstOrNull { it.id == id } ?: return null
    if (target.revoked) return snapshot
    val existing = snapshot.crlJson?.let { crlEntriesFromEnvelope(it) } ?: emptyList()
    val entries = if (existing.any { it.id == id }) existing else existing + PecsCrlEntry(
      id = id,
      keySha256Hex = target.keySha256Hex,
      revokedAtIso = isoInstantUtc(nowMs),
      reason = "device-lost",
    )
    val currentEpoch = snapshot.crlJson?.let { crlEpochFromEnvelope(it) } ?: PopopxPecs.INITIAL_CRL_EPOCH
    val nextEpoch = maxOf(snapshot.crlEpoch, currentEpoch) + 1
    val body = buildPecsCrlBody(nextEpoch, isoInstantUtc(nowMs), entries)
    val envelope = signPecsCrlEnvelope(body, identity.publicKeyBase64URL) { identity.sign(it) } ?: return null
    val next = snapshot.copy(
      crlEpoch = nextEpoch,
      crlJson = envelope,
      grants = snapshot.grants.map {
        if (it.id == id) it.copy(revoked = true, revokedAtIso = isoInstantUtc(nowMs)) else it
      },
    )
    save(next, dir)
    return next
  }

  private fun parseGrant(objectJson: JsonObject): PecsStoredGrant? = runCatching {
    PecsStoredGrant(
      id = objectJson["id"]!!.jsonPrimitive.content,
      publicKeyBase64URL = objectJson["publicKey"]!!.jsonPrimitive.content,
      scopes = objectJson["scopes"]!!.jsonArray.map { it.jsonPrimitive.content },
      transports = objectJson["transports"]!!.jsonArray.map { it.jsonPrimitive.content },
      issuedAtIso = objectJson["issuedAt"]!!.jsonPrimitive.content,
      expiresAtIso = objectJson["expiresAt"]?.jsonPrimitive?.contentOrNull,
      expiresAtMs = objectJson["expiresAtMs"]?.jsonPrimitive?.longOrNull,
      crlEpoch = objectJson["crlEpoch"]?.jsonPrimitive?.intOrNull ?: PopopxPecs.INITIAL_CRL_EPOCH,
      nonce = objectJson["nonce"]!!.jsonPrimitive.content,
      credentialJson = objectJson["credentialJson"]!!.jsonPrimitive.content,
      keySha256Hex = objectJson["keySha256"]!!.jsonPrimitive.content,
      revoked = objectJson["revoked"]?.jsonPrimitive?.booleanOrNull ?: false,
      revokedAtIso = objectJson["revokedAt"]?.jsonPrimitive?.contentOrNull,
    )
  }.getOrNull()

  private fun grantJson(grant: PecsStoredGrant): JsonObject = buildJsonObject {
    put("id", grant.id)
    put("publicKey", grant.publicKeyBase64URL)
    put("scopes", JsonArray(grant.scopes.map { JsonPrimitive(it) }))
    put("transports", JsonArray(grant.transports.map { JsonPrimitive(it) }))
    put("issuedAt", grant.issuedAtIso)
    if (grant.expiresAtIso == null) put("expiresAt", JsonNull) else put("expiresAt", grant.expiresAtIso)
    if (grant.expiresAtMs == null) put("expiresAtMs", JsonNull) else put("expiresAtMs", grant.expiresAtMs)
    put("crlEpoch", grant.crlEpoch)
    put("nonce", grant.nonce)
    put("credentialJson", grant.credentialJson)
    put("keySha256", grant.keySha256Hex)
    put("revoked", grant.revoked)
    if (grant.revokedAtIso == null) put("revokedAt", JsonNull) else put("revokedAt", grant.revokedAtIso)
  }
}

// MARK: - LAN push

/** Accepts only literal IPv4 or bracketed IPv6 literals: the contract is `IP:Port`, not a hostname. */
fun parsePecsUdpTarget(target: String): Pair<String, Int>? {
  val text = target.trim()
  val colon = text.lastIndexOf(':')
  if (colon <= 0 || colon == text.length - 1) return null
  var host = text.substring(0, colon)
  val port = text.substring(colon + 1).toIntOrNull() ?: return null
  if (port !in 1..65535) return null
  if (host.startsWith("[") && host.endsWith("]")) {
    host = host.substring(1, host.length - 1)
    if (host.isEmpty() || host.any { it != ':' && Character.digit(it, 16) < 0 }) return null
  } else {
    val octets = host.split('.')
    if (octets.size != 4) return null
    for (octet in octets) {
      if (octet.isEmpty() || octet.length > 3 || octet.any { it !in '0'..'9' }) return null
      if (octet.toInt() > 255) return null
    }
  }
  return host to port
}

/** One UDP datagram with the credential or CRL JSON; returns the byte count sent. */
fun pushPecsUdp(target: String, payload: String): Result<Int> = runCatching {
  val (host, port) = parsePecsUdpTarget(target)
    ?: throw IllegalArgumentException("bad endpoint")
  val bytes = payload.toByteArray(Charsets.UTF_8)
  DatagramSocket().use { socket ->
    socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), port))
  }
  bytes.size
}
