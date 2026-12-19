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

  private fun ensureLoaded(): Boolean {
    if (loaded) return !corrupt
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
      links[key(contactId, fingerprint)] = PopopxMeshContactLink(contactId, fingerprint, smpIdentity, created, updated)
    }
    return true
  }

  fun isCorrupt(): Boolean {
    ensureLoaded()
    return corrupt
  }

  fun all(): List<PopopxMeshContactLink> {
    if (!ensureLoaded()) return emptyList()
    return links.values.toList()
  }

  fun bind(
    contactId: Long,
    meshFingerprint: String?,
    smpIdentity: String?,
    nowMillis: Long = System.currentTimeMillis(),
  ): PopopxMeshContactLink? {
    if (contactId <= 0) return null
    val fingerprint = PopopxMeshFingerprint.normalize(meshFingerprint) ?: return null
    val identity = smpIdentity?.trim().orEmpty()
    if (identity.length > MAX_SMP_IDENTITY_LENGTH) return null
    if (!ensureLoaded()) return null
    val previous = links[key(contactId, fingerprint)]
    val link = PopopxMeshContactLink(
      contactId = contactId,
      meshFingerprint = fingerprint,
      smpIdentity = identity,
      createdAtMillis = previous?.createdAtMillis ?: nowMillis,
      updatedAtMillis = nowMillis,
    )
    links[key(contactId, fingerprint)] = link
    persist()
    return link
  }

  fun forContact(contactId: Long): List<PopopxMeshContactLink> {
    if (!ensureLoaded()) return emptyList()
    return links.values.filter { it.contactId == contactId }.sortedByDescending { it.updatedAtMillis }
  }

  fun forFingerprint(meshFingerprint: String): List<PopopxMeshContactLink> {
    val normalized = PopopxMeshFingerprint.normalize(meshFingerprint) ?: return emptyList()
    if (!ensureLoaded()) return emptyList()
    return links.values.filter { it.meshFingerprint == normalized }
  }

  fun removeContact(contactId: Long): Boolean {
    if (!ensureLoaded()) return false
    val removed = links.entries.removeAll { it.value.contactId == contactId }
    if (removed) persist()
    return removed
  }

  fun clear(): Boolean {
    links.clear()
    loaded = true
    corrupt = false
    return runCatching {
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
  }
}
