package chat.popopx.common.mesh

import chat.popopx.common.invite.PopopxMeshFingerprint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One scanned contact's SMP identity bound to the mesh fingerprint advertised in its QR code. */
data class PopopxMeshContactLink(
  val contactId: Long,
  val meshFingerprint: String,
  val smpIdentity: String,
  val createdAtMillis: Long,
  val updatedAtMillis: Long,
  val meshPublicKeyHex: String? = null,
)

/**
 * Durable per-contact link table written on the first successful QR scan/connection. It keeps the
 * peer's SMP identity and `mesh_fp` beside the same contact id; the local chat window consults it to
 * decide whether an offline/relay-down direct chat can fall back to BLE mesh without asking again.
 */
class PopopxMeshContactLinkStore(
  private val secrets: PopopxMeshSecretStoring,
) {
  private val json = Json { ignoreUnknownKeys = true }
  private var loaded = false
  private var corrupt = false
  private val links = LinkedHashMap<String, PopopxMeshContactLink>()

  private fun key(contactId: Long, meshFingerprint: String): String = "$contactId|$meshFingerprint"

  private fun load(): Boolean {
    links.clear()
    corrupt = false
    loaded = true
    val data = secrets.data(
      PopopxMeshSecretStore.CONTACT_LINK_SERVICE,
      PopopxMeshSecretStore.CONTACT_LINK_ACCOUNT,
    ) ?: return true
    val root = runCatching { json.parseToJsonElement(data.decodeToString()).jsonObject }.getOrNull()
    if (root == null) {
      corrupt = true
      return false
    }
    val array = root["links"] as? JsonArray ?: run {
      corrupt = true
      return false
    }
    for (element in array) {
      val obj = element as? JsonObject ?: continue
      val contactId = obj["contactId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: continue
      val fingerprint = PopopxMeshFingerprint.normalize(obj["meshFingerprint"]?.jsonPrimitive?.contentOrNull) ?: continue
      val smpIdentity = obj["smpIdentity"]?.jsonPrimitive?.contentOrNull ?: ""
      val created = obj["createdAtMillis"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
      val updated = obj["updatedAtMillis"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: created
      val publicKey = validPublicKeyForFingerprint(
        obj["meshPublicKeyHex"]?.jsonPrimitive?.contentOrNull,
        fingerprint,
      )
      links[key(contactId, fingerprint)] = PopopxMeshContactLink(
        contactId = contactId,
        meshFingerprint = fingerprint,
        smpIdentity = smpIdentity,
        createdAtMillis = created,
        updatedAtMillis = updated,
        meshPublicKeyHex = publicKey,
      )
    }
    return true
  }

  private fun ensureLoaded(): Boolean {
    if (loaded) return !corrupt
    return load()
  }

  fun isCorrupt(): Boolean = synchronized(processLock) {
    ensureLoaded()
    corrupt
  }

  fun all(): List<PopopxMeshContactLink> = synchronized(processLock) {
    if (!ensureLoaded()) emptyList() else links.values.toList()
  }

  fun bind(
    contactId: Long,
    meshFingerprint: String?,
    smpIdentity: String?,
    nowMillis: Long = System.currentTimeMillis(),
    meshPublicKeyHex: String? = null,
  ): PopopxMeshContactLink? {
    if (contactId <= 0) return null
    val fingerprint = PopopxMeshFingerprint.normalize(meshFingerprint) ?: return null
    val identity = smpIdentity?.trim().orEmpty()
    if (identity.length > MAX_SMP_IDENTITY_LENGTH) return null
    val requestedPublicKey = meshPublicKeyHex?.trim()?.lowercase()
    val publicKey = when {
      requestedPublicKey.isNullOrEmpty() -> null
      else -> validPublicKeyForFingerprint(requestedPublicKey, fingerprint) ?: return null
    }
    return synchronized(processLock) {
      if (!load()) return null
      val previous = links[key(contactId, fingerprint)]
      val link = PopopxMeshContactLink(
        contactId = contactId,
        meshFingerprint = fingerprint,
        smpIdentity = identity,
        createdAtMillis = previous?.createdAtMillis ?: nowMillis,
        updatedAtMillis = nowMillis,
        meshPublicKeyHex = publicKey ?: previous?.meshPublicKeyHex,
      )
      links[key(contactId, fingerprint)] = link
      persist()
      link
    }
  }

  /**
   * Persists the authenticated static public key learned from an inbound bridge/mesh frame on an
   * already-bound contact link. The key must hash to that link's `mesh_fp`; no new link row is
   * created when the fingerprint is not bound yet.
   */
  fun bindPublicKey(
    contactId: Long,
    meshPublicKeyHex: String?,
    nowMillis: Long = System.currentTimeMillis(),
  ): PopopxMeshContactLink? {
    if (contactId <= 0) return null
    val publicKey = meshPublicKeyHex?.trim()?.lowercase() ?: return null
    val bytes = publicKey.meshHexToBytes() ?: return null
    if (bytes.size != PopopxMeshIdentity.KEY_BYTE_COUNT) return null
    val fingerprint = PopopxMeshFingerprint.normalize(PopopxMeshIdentity.fingerprintHex(bytes)) ?: return null
    return synchronized(processLock) {
      if (!load()) return null
      val id = key(contactId, fingerprint)
      val previous = links[id] ?: return null
      if (previous.meshPublicKeyHex == publicKey) return previous
      val link = previous.copy(meshPublicKeyHex = publicKey, updatedAtMillis = nowMillis)
      links[id] = link
      persist()
      link
    }
  }

  /**
   * Persists a full key announced for an already-bound fingerprint, verifying it hashes to that
   * fingerprint and, when supplied, equals the key authenticated by the transport. Existing rows
   * sharing the fingerprint all receive the key; the preferred (or newest) active friend row is
   * refreshed so a fingerprint fork rebinds to the newest live contact. Unknown fingerprints fail
   * closed.
   */
  fun adoptPublicKey(
    meshPublicKeyHex: String?,
    expectedFingerprint: String? = null,
    authenticatedPublicKeyHex: String? = null,
    preferredContactId: Long? = null,
    nowMillis: Long = System.currentTimeMillis(),
  ): PopopxMeshContactLink? {
    val publicKey = meshPublicKeyHex?.trim()?.lowercase()?.takeIf { it.isMeshPublicKey() } ?: return null
    val bytes = publicKey.meshHexToBytes() ?: return null
    if (bytes.size != PopopxMeshIdentity.KEY_BYTE_COUNT) return null
    val fingerprint = PopopxMeshFingerprint.normalize(PopopxMeshIdentity.fingerprintHex(bytes)) ?: return null
    val expected = expectedFingerprint?.let {
      PopopxMeshFingerprint.normalize(it) ?: return null
    }
    if (expected != null && expected != fingerprint) return null
    val authenticated = authenticatedPublicKeyHex?.trim()?.lowercase()
    if (authenticated != null && authenticated != publicKey) return null
    return synchronized(processLock) {
      if (!load()) return null
      val matching = links.values.filter { it.meshFingerprint == fingerprint }
      if (matching.isEmpty()) return null
      val preferred = preferredContactId?.takeIf { it > 0L }
      val target = matching.firstOrNull { preferred != null && it.contactId == preferred }
        ?: matching.maxByOrNull { it.updatedAtMillis }
        ?: return null
      for (link in matching) {
        val rebound = link.contactId == target.contactId
        val updatedKey = publicKey.takeIf { link.meshPublicKeyHex != publicKey }
        if (rebound || updatedKey != null) {
          links[key(link.contactId, link.meshFingerprint)] = link.copy(
            meshPublicKeyHex = publicKey,
            updatedAtMillis = if (rebound) maxOf(link.updatedAtMillis, nowMillis) else link.updatedAtMillis,
          )
        }
      }
      persist()
      links[key(target.contactId, target.meshFingerprint)]
    }
  }

  fun forContact(contactId: Long): List<PopopxMeshContactLink> = synchronized(processLock) {
    if (!ensureLoaded()) emptyList()
    else links.values.filter { it.contactId == contactId }.sortedByDescending { it.updatedAtMillis }
  }

  fun forFingerprint(meshFingerprint: String): List<PopopxMeshContactLink> = synchronized(processLock) {
    val normalized = PopopxMeshFingerprint.normalize(meshFingerprint) ?: return emptyList()
    if (!ensureLoaded()) return emptyList()
    links.values.filter { it.meshFingerprint == normalized }
  }

  fun removeContact(contactId: Long): Boolean = synchronized(processLock) {
    if (!load()) return false
    val removed = links.entries.removeAll { it.value.contactId == contactId }
    if (removed) persist()
    removed
  }

  fun clear(): Boolean = synchronized(processLock) {
    links.clear()
    loaded = true
    corrupt = false
    runCatching {
      secrets.remove(
        PopopxMeshSecretStore.CONTACT_LINK_SERVICE,
        PopopxMeshSecretStore.CONTACT_LINK_ACCOUNT,
      )
    }.getOrDefault(false)
  }

  private fun persist(): Boolean {
    val doc = buildJsonObject {
      put("version", 1)
      put("links", buildJsonArray {
        for (link in links.values) {
          add(buildJsonObject {
            put("contactId", link.contactId)
            put("meshFingerprint", link.meshFingerprint)
            put("smpIdentity", link.smpIdentity)
            put("createdAtMillis", link.createdAtMillis)
            put("updatedAtMillis", link.updatedAtMillis)
            link.meshPublicKeyHex?.let { put("meshPublicKeyHex", it) }
          })
        }
      })
    }
    return runCatching {
      secrets.set(
        doc.toString().encodeToByteArray(),
        PopopxMeshSecretStore.CONTACT_LINK_SERVICE,
        PopopxMeshSecretStore.CONTACT_LINK_ACCOUNT,
      )
    }.getOrDefault(false)
  }

  companion object {
    const val MAX_SMP_IDENTITY_LENGTH: Int = 2048

    private val processLock = Any()

    internal fun validPublicKeyForFingerprint(publicKeyHex: String?, fingerprint: String): String? {
      val key = publicKeyHex?.trim()?.lowercase() ?: return null
      val bytes = key.meshHexToBytes() ?: return null
      if (bytes.size != PopopxMeshIdentity.KEY_BYTE_COUNT) return null
      val actual = PopopxMeshFingerprint.normalize(PopopxMeshIdentity.fingerprintHex(bytes)) ?: return null
      return key.takeIf { actual == fingerprint }
    }
  }
}
