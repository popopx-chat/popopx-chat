package chat.popopx.common.hardware

import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMeshSecretStoring
import chat.popopx.common.platform.Log
import chat.popopx.meshtastic.hardware.PopopxPairIdentity
import chat.popopx.meshtastic.hardware.PopopxPairLimits
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairQr
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PopopxHardwareFriendRecord(
  @SerialName("node_id") val nodeId: String,
  @SerialName("x25519_public") val x25519Public: String,
  @SerialName("ed25519_public") val ed25519Public: String,
  @SerialName("caps") val caps: Int,
  @SerialName("paired_at_ms") val pairedAtMs: Long,
  @SerialName("display_name") val displayName: String = "",
  @SerialName("peripheral_address") val peripheralAddress: String? = null,
  @SerialName("relay_configured_at_ms") val relayConfiguredAtMs: Long? = null,
) {
  val x25519PublicBytes: ByteArray
    get() = PopopxHardwareCodec.base64DecodeOrNull(x25519Public, PopopxHardwareCodec.KEY_BYTES)
      ?: ByteArray(0)

  val ed25519PublicBytes: ByteArray
    get() = PopopxHardwareCodec.base64DecodeOrNull(ed25519Public, PopopxHardwareCodec.KEY_BYTES)
      ?: ByteArray(0)

  val x25519PublicHex: String
    get() = x25519PublicBytes.takeIf { it.size == PopopxHardwareCodec.KEY_BYTES }
      ?.let { PopopxHardwareCodec.hex(it) } ?: ""

  val capsList: List<String>
    get() = buildList {
      if (caps and PopopxPairLimits.CAP_BLE != 0) add("BLE")
      if (caps and PopopxPairLimits.CAP_SMP != 0) add("SMP")
      if (caps and PopopxPairLimits.CAP_LORA != 0) add("LoRa")
    }

  fun isValid(): Boolean =
    PopopxPairProtocol.isValidId(nodeId) &&
      x25519PublicBytes.size == PopopxHardwareCodec.KEY_BYTES &&
      !PopopxHardwareCodec.isZero(x25519PublicBytes) &&
      ed25519PublicBytes.size == PopopxHardwareCodec.KEY_BYTES &&
      !PopopxHardwareCodec.isZero(ed25519PublicBytes) &&
      caps in 1..PopopxPairLimits.CAP_ALL &&
      pairedAtMs > 0L

  fun shortNodeId(): String = if (nodeId.length <= 12) nodeId else nodeId.take(12)

  companion object {
    fun fromQr(
      qr: PopopxPairQr,
      pairedAtMs: Long,
      peripheralAddress: String?,
      displayName: String = qr.nodeId,
    ): PopopxHardwareFriendRecord = PopopxHardwareFriendRecord(
      nodeId = qr.nodeId,
      x25519Public = PopopxHardwareCodec.base64(qr.nodeX25519),
      ed25519Public = PopopxHardwareCodec.base64(qr.nodeEd25519),
      caps = qr.caps,
      pairedAtMs = pairedAtMs,
      displayName = displayName.trim().ifEmpty { qr.nodeId },
      peripheralAddress = peripheralAddress?.trim()?.takeIf { it.isNotEmpty() },
    )
  }
}

@Serializable
private data class PopopxHardwareSnapshot(
  @SerialName("schema") val schema: Int = 1,
  @SerialName("phone_id") val phoneId: String? = null,
  @SerialName("x25519_private") val x25519Private: String? = null,
  @SerialName("friends") val friends: List<PopopxHardwareFriendRecord> = emptyList(),
)

/**
 * Durable ESP32 hardware friend table kept in the mesh secret store under its own service.
 * Only friend identities and the phone's pairing identity live here; provisioned SMP/XFTP
 * credentials are never persisted on the phone.
 */
class PopopxHardwareStore(
  private val secrets: PopopxMeshSecretStoring = PopopxMeshSecretStore(),
  private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
  private val random: PopopxPairRandom = PopopxPairRandom(),
) {
  companion object {
    const val SERVICE: String = "chat.popopx.hardware"
    const val ACCOUNT: String = "state.v1"
    const val SCHEMA_VERSION: Int = 1
    const val MAX_FRIENDS: Int = PopopxPairLimits.MAX_FRIENDS
  }

  private val lock = Any()
  private var loaded = false
  private var corrupt = false
  private var phoneId: String? = null
  private var x25519Private: ByteArray? = null
  private val friendMap = LinkedHashMap<String, PopopxHardwareFriendRecord>()
  private val _revision = MutableStateFlow(0L)
  val revision: StateFlow<Long> = _revision.asStateFlow()

  fun isCorrupt(): Boolean = synchronized(lock) {
    ensureLoadedLocked()
    corrupt
  }

  fun friends(): List<PopopxHardwareFriendRecord> = synchronized(lock) {
    ensureLoadedLocked()
    if (corrupt) return@synchronized emptyList()
    friendMap.values.toList()
  }

  fun friend(nodeId: String): PopopxHardwareFriendRecord? = synchronized(lock) {
    ensureLoadedLocked()
    if (corrupt) return@synchronized null
    friendMap[nodeId.trim()]
  }

  fun friendByX25519Public(hexOrBytes: String): PopopxHardwareFriendRecord? = synchronized(lock) {
    ensureLoadedLocked()
    if (corrupt) return@synchronized null
    val key = PopopxHardwareCodec.hexToBytesOrNull(hexOrBytes, PopopxHardwareCodec.KEY_BYTES) ?: return@synchronized null
    friendMap.values.firstOrNull { it.x25519PublicBytes.contentEquals(key) }
  }

  fun identity(): PopopxPairIdentity? = synchronized(lock) {
    ensureLoadedLocked()
    if (corrupt) return@synchronized null
    val storedPrivate = x25519Private
    val storedId = phoneId
    if (storedPrivate != null && storedId != null) {
      return@synchronized try {
        PopopxPairProtocol.identityInit(storedId, storedPrivate, random).takeIf { it.isValid() }
      } catch (_: Exception) {
        corrupt = true
        null
      }
    }
    val id = "popopx-android-" + PopopxHardwareCodec.hex(random.nextBytes(4))
    if (!PopopxPairProtocol.isValidId(id)) {
      corrupt = true
      return@synchronized null
    }
    val generated = try {
      PopopxPairProtocol.identityGenerate(id, random)
    } catch (_: Exception) {
      corrupt = true
      return@synchronized null
    }
    val previousId = phoneId
    val previousKey = x25519Private
    phoneId = id
    x25519Private = generated.x25519Private.copyOf()
    if (!persistLocked()) {
      phoneId = previousId
      x25519Private = previousKey
      return@synchronized null
    }
    generated
  }

  fun upsertFriend(friend: PopopxHardwareFriendRecord): Boolean = synchronized(lock) {
    ensureLoadedLocked()
    if (corrupt) return@synchronized false
    if (!friend.isValid()) return@synchronized false
    val existing = friendMap[friend.nodeId]
    if (existing == null && friendMap.size >= MAX_FRIENDS) return@synchronized false
    friendMap[friend.nodeId] = friend
    if (!persistLocked()) {
      if (existing == null) friendMap.remove(friend.nodeId) else friendMap[friend.nodeId] = existing
      return@synchronized false
    }
    _revision.value = _revision.value + 1L
    true
  }

  fun removeFriend(nodeId: String): Boolean = synchronized(lock) {
    ensureLoadedLocked()
    if (corrupt) return@synchronized false
    val removed = friendMap.remove(nodeId.trim()) ?: return@synchronized true
    if (!persistLocked()) {
      friendMap[removed.nodeId] = removed
      return@synchronized false
    }
    _revision.value = _revision.value + 1L
    true
  }

  fun clear(): Boolean = synchronized(lock) {
    loaded = true
    corrupt = false
    phoneId = null
    x25519Private = null
    friendMap.clear()
    val removed = secrets.remove(SERVICE, ACCOUNT)
    _revision.value = _revision.value + 1L
    removed || secrets.data(SERVICE, ACCOUNT) == null
  }

  fun reload() = synchronized(lock) {
    loaded = false
    corrupt = false
    phoneId = null
    x25519Private = null
    friendMap.clear()
    ensureLoadedLocked()
    _revision.value = _revision.value + 1L
  }

  private fun ensureLoadedLocked() {
    if (loaded) return
    loaded = true
    val raw = secrets.data(SERVICE, ACCOUNT)
    if (raw == null || raw.isEmpty()) return
    val snapshot = try {
      json.decodeFromString<PopopxHardwareSnapshot>(raw.decodeToString())
    } catch (_: Exception) {
      corrupt = true
      Log.w("POPOPX_HARDWARE", "hardware_store_corrupt")
      return
    }
    if (snapshot.schema != SCHEMA_VERSION) {
      corrupt = true
      Log.w("POPOPX_HARDWARE", "hardware_store_schema")
      return
    }
    val priv = snapshot.x25519Private?.let { PopopxHardwareCodec.base64DecodeOrNull(it, PopopxHardwareCodec.KEY_BYTES) }
    val id = snapshot.phoneId
    if ((priv != null && id == null) || (priv == null && id != null)) {
      corrupt = true
      Log.w("POPOPX_HARDWARE", "hardware_store_identity_corrupt")
      return
    }
    if (id != null && !PopopxPairProtocol.isValidId(id)) {
      corrupt = true
      Log.w("POPOPX_HARDWARE", "hardware_store_identity_invalid")
      return
    }
    if (snapshot.friends.size > MAX_FRIENDS) {
      corrupt = true
      Log.w("POPOPX_HARDWARE", "hardware_store_friends_overflow")
      return
    }
    val seen = HashSet<String>()
    for (friend in snapshot.friends) {
      if (!friend.isValid() || !seen.add(friend.nodeId)) {
        corrupt = true
        Log.w("POPOPX_HARDWARE", "hardware_store_friend_invalid")
        return
      }
      friendMap[friend.nodeId] = friend
    }
    phoneId = id
    x25519Private = priv
  }

  private fun persistLocked(): Boolean {
    if (corrupt) return false
    val snapshot = PopopxHardwareSnapshot(
      schema = SCHEMA_VERSION,
      phoneId = phoneId,
      x25519Private = x25519Private?.let { PopopxHardwareCodec.base64(it) },
      friends = friendMap.values.toList(),
    )
    return try {
      val payload = json.encodeToString(snapshot).encodeToByteArray()
      secrets.set(payload, SERVICE, ACCOUNT)
    } catch (_: Exception) {
      false
    }
  }
}
