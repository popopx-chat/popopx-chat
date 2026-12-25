package chat.popopx.common.mesh

import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** iOS `MeshPairingPolicy`: exactly two values, manual confirmation by default. */
enum class PopopxMeshPairingPolicy(val rawValue: String) {
  MANUAL_CONFIRM("manualConfirm"),
  AUTO_SILENT("autoSilent"),
  ;

  companion object {
    fun from(raw: String?): PopopxMeshPairingPolicy =
      entries.firstOrNull { it.rawValue == raw } ?: MANUAL_CONFIRM
  }
}

class PopopxMeshPairingPolicyStore(
  private val defaults: Settings = settings,
) {
  fun load(): PopopxMeshPairingPolicy {
    val raw = runCatching { defaults.getStringOrNull(PopopxMeshSecretStore.PAIRING_POLICY_KEY) }.getOrNull()
    return PopopxMeshPairingPolicy.from(raw)
  }

  fun save(policy: PopopxMeshPairingPolicy): Boolean = try {
    defaults.putString(PopopxMeshSecretStore.PAIRING_POLICY_KEY, policy.rawValue)
    load() == policy
  } catch (e: Throwable) {
    false
  }
}

/** One durable mesh-key to contact binding, mirroring iOS `IdentityMappingStore`. */
class PopopxMeshContactBinding(
  val meshPublicKeyHex: String,
  val nickname: String,
  val createdAtMillis: Long,
  val updatedAtMillis: Long,
  val lastSeenAtMillis: Long,
  val contactId: Long? = null,
  val tempConnId: Long? = null,
  val trustState: String = TRUST_VERIFIED,
) {
  val fingerprint: String get() = meshPublicKeyHex.take(12)

  fun copyWith(
    nickname: String = this.nickname,
    updatedAtMillis: Long = this.updatedAtMillis,
    lastSeenAtMillis: Long = this.lastSeenAtMillis,
    contactId: Long? = this.contactId,
    tempConnId: Long? = this.tempConnId,
    trustState: String = this.trustState,
  ): PopopxMeshContactBinding = PopopxMeshContactBinding(
    meshPublicKeyHex, nickname, createdAtMillis, updatedAtMillis, lastSeenAtMillis, contactId, tempConnId, trustState,
  )

  companion object {
    const val TRUST_VERIFIED: String = "verified"
    const val TRUST_PENDING: String = "pending"
  }
}

sealed class PopopxMeshPairingEvent {
  class PendingChanged(val requests: List<PopopxMeshPendingPairing>) : PopopxMeshPairingEvent()
  class BindingsChanged(val bindings: List<PopopxMeshContactBinding>) : PopopxMeshPairingEvent()
  class PolicyChanged(val policy: PopopxMeshPairingPolicy) : PopopxMeshPairingEvent()
}

class PopopxMeshPairingEventHub {
  private val lock = Any()
  private var nextID = 0L
  private val subscriptions = HashMap<Long, Channel<PopopxMeshPairingEvent>>()

  fun subscribe(): Channel<PopopxMeshPairingEvent> {
    val channel = Channel<PopopxMeshPairingEvent>(Channel.UNLIMITED)
    val id: Long
    synchronized(lock) {
      id = nextID++
      subscriptions[id] = channel
    }
    channel.invokeOnClose {
      val removed = synchronized(lock) { subscriptions.remove(id) }
      removed?.close()
    }
    return channel
  }

  fun publish(event: PopopxMeshPairingEvent) {
    for (channel in synchronized(lock) { subscriptions.values.toList() }) channel.trySend(event)
  }

  companion object {
    val shared: PopopxMeshPairingEventHub = PopopxMeshPairingEventHub()
  }
}

class PopopxMeshPendingPairing(
  val meshPublicKeyHex: String,
  val nickname: String,
  val inviteLink: String?,
  val receivedAtMillis: Long,
  /** "handshake" or "request". */
  val source: String,
) {
  val fingerprint: String get() = meshPublicKeyHex.take(12)
}

/**
 * Durable binding table stored as one encrypted JSON snapshot under
 * `chat.popopx.mesh.identity-map`. A corrupt snapshot is kept untouched and writes are refused until
 * an explicit wipe, the same failure contract as iOS.
 */
class PopopxMeshBindingStore(
  private val secrets: PopopxMeshSecretStoring,
) {
  private val json = Json { ignoreUnknownKeys = true }
  private var loaded = false
  private var corrupt = false
  private val mappings = LinkedHashMap<String, PopopxMeshContactBinding>()

  private fun ensureLoaded(): Boolean {
    if (loaded) return !corrupt
    loaded = true
    val data = secrets.data(PopopxMeshSecretStore.IDENTITY_MAP_SERVICE, PopopxMeshSecretStore.IDENTITY_MAP_ACCOUNT)
      ?: return true
    val root = runCatching { json.parseToJsonElement(data.decodeToString()).jsonObject }.getOrNull()
    if (root == null) {
      corrupt = true
      return false
    }
    val array = root["mappings"] as? JsonArray ?: run {
      corrupt = true
      return false
    }
    for (element in array) {
      val obj = element as? JsonObject ?: continue
      val key = obj["meshPublicKeyHex"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: continue
      if (!key.isMeshPublicKey()) continue
      val nickname = obj["nickname"]?.jsonPrimitive?.contentOrNull ?: ""
      val createdAt = obj["createdAtMillis"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
      val updatedAt = obj["updatedAtMillis"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: createdAt
      val lastSeen = obj["lastSeenAtMillis"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: updatedAt
      val contactId = obj["contactId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
      val tempConnId = obj["tempConnId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
      val trust = obj["trustState"]?.jsonPrimitive?.contentOrNull ?: PopopxMeshContactBinding.TRUST_VERIFIED
      mappings[key] = PopopxMeshContactBinding(
        key, nickname.take(120), createdAt, updatedAt, lastSeen, contactId, tempConnId, trust,
      )
    }
    return true
  }

  fun isCorrupt(): Boolean {
    ensureLoaded()
    return corrupt
  }

  fun all(): List<PopopxMeshContactBinding> {
    if (!ensureLoaded()) return emptyList()
    return mappings.values.sortedBy { it.nickname.lowercase() }
  }

  fun get(meshPublicKeyHex: String): PopopxMeshContactBinding? {
    if (!ensureLoaded()) return null
    return mappings[meshPublicKeyHex.lowercase()]
  }

  fun bind(
    meshPublicKeyHex: String,
    nickname: String,
    now: Long,
    contactId: Long? = null,
    tempConnId: Long? = null,
    trustState: String = PopopxMeshContactBinding.TRUST_VERIFIED,
  ): PopopxMeshContactBinding? {
    if (!ensureLoaded()) return null
    val key = meshPublicKeyHex.lowercase()
    if (!key.isMeshPublicKey()) return null
    val existing = mappings[key]
    val cleanNick = nickname.trim().take(120).ifEmpty { existing?.nickname ?: key.take(8) }
    val binding = if (existing != null) {
      existing.copyWith(
        nickname = cleanNick,
        updatedAtMillis = now,
        lastSeenAtMillis = maxOf(existing.lastSeenAtMillis, now),
        contactId = contactId ?: existing.contactId,
        tempConnId = tempConnId ?: existing.tempConnId,
        trustState = trustState,
      )
    } else {
      PopopxMeshContactBinding(
        key, cleanNick, now, now, now, contactId, tempConnId, trustState,
      )
    }
    mappings[key] = binding
    if (!persist()) {
      if (existing == null) mappings.remove(key) else mappings[key] = existing
      return null
    }
    return binding
  }

  fun rename(meshPublicKeyHex: String, nickname: String, now: Long): Boolean {
    if (!ensureLoaded()) return false
    val key = meshPublicKeyHex.lowercase()
    val existing = mappings[key] ?: return false
    val clean = nickname.trim().take(120)
    if (clean.isEmpty()) return false
    val previous = mappings[key]!!
    mappings[key] = existing.copyWith(nickname = clean, updatedAtMillis = now)
    if (!persist()) {
      mappings[key] = previous
      return false
    }
    return true
  }

  fun noteSeen(meshPublicKeyHex: String, nickname: String?, now: Long): Boolean {
    if (!ensureLoaded()) return false
    val key = meshPublicKeyHex.lowercase()
    val existing = mappings[key] ?: return false
    val clean = nickname?.trim()?.take(120)?.takeIf { it.isNotEmpty() } ?: existing.nickname
    if (existing.lastSeenAtMillis >= now && existing.nickname == clean) return true
    mappings[key] = existing.copyWith(nickname = clean, updatedAtMillis = now, lastSeenAtMillis = maxOf(existing.lastSeenAtMillis, now))
    if (!persist()) {
      mappings[key] = existing
      return false
    }
    return true
  }

  fun remove(meshPublicKeyHex: String): Boolean {
    if (!ensureLoaded()) return false
    val key = meshPublicKeyHex.lowercase()
    val existing = mappings.remove(key) ?: return true
    if (!persist()) {
      mappings[key] = existing
      return false
    }
    return true
  }

  fun removeAll(): Boolean {
    loaded = true
    corrupt = false
    mappings.clear()
    return secrets.remove(PopopxMeshSecretStore.IDENTITY_MAP_SERVICE, PopopxMeshSecretStore.IDENTITY_MAP_ACCOUNT) ||
      secrets.data(PopopxMeshSecretStore.IDENTITY_MAP_SERVICE, PopopxMeshSecretStore.IDENTITY_MAP_ACCOUNT) == null
  }

  private fun persist(): Boolean {
    if (corrupt) return false
    val root = buildJsonObject {
      put("schema", 1)
      put(
        "mappings",
        buildJsonArray {
          for (binding in mappings.values.sortedBy { it.meshPublicKeyHex }) {
            add(
              buildJsonObject {
                put("meshPublicKeyHex", binding.meshPublicKeyHex)
                put("nickname", binding.nickname)
                put("createdAtMillis", binding.createdAtMillis.toString())
                put("updatedAtMillis", binding.updatedAtMillis.toString())
                put("lastSeenAtMillis", binding.lastSeenAtMillis.toString())
                binding.contactId?.let { put("contactId", it.toString()) }
                binding.tempConnId?.let { put("tempConnId", it.toString()) }
                put("trustState", binding.trustState)
              }
            )
          }
        },
      )
    }
    return secrets.set(root.toString().encodeToByteArray(), PopopxMeshSecretStore.IDENTITY_MAP_SERVICE, PopopxMeshSecretStore.IDENTITY_MAP_ACCOUNT)
  }
}

/**
 * Pairing admission and pending confirmation state. The engine hands every completed Noise handshake
 * and every `PairingRequest` control frame here, so the persisted policy is a real gate: under
 * `manualConfirm` no binding is created until the user accepts, and a declined peer is refused new
 * sessions for the cooldown window; under `autoSilent` a proved handshake is bound immediately.
 */
class PopopxMeshPairingCoordinator(
  val bindings: PopopxMeshBindingStore,
  private val policyStore: PopopxMeshPairingPolicyStore,
  private val hub: PopopxMeshPairingEventHub,
  private val nowMillis: () -> Long,
  private val localMeshPublicKeyHex: () -> String,
) {
  private var policyValue = policyStore.load()
  private val pending = LinkedHashMap<String, PopopxMeshPendingPairing>()
  private val declinedUntil = LinkedHashMap<String, Long>()

  val policy: PopopxMeshPairingPolicy get() = policyValue

  fun setPolicy(policy: PopopxMeshPairingPolicy): Boolean {
    if (!policyStore.save(policy)) return false
    policyValue = policy
    hub.publish(PopopxMeshPairingEvent.PolicyChanged(policy))
    return true
  }

  fun pendingRequests(): List<PopopxMeshPendingPairing> =
    pending.values.sortedBy { it.receivedAtMillis }

  private fun publishPending() = hub.publish(PopopxMeshPairingEvent.PendingChanged(pendingRequests()))

  private fun publishBindings() = hub.publish(PopopxMeshPairingEvent.BindingsChanged(bindings.all()))

  fun isDeclined(meshPublicKeyHex: String): Boolean {
    val key = meshPublicKeyHex.lowercase()
    val until = declinedUntil[key] ?: return false
    if (nowMillis() >= until) {
      declinedUntil.remove(key)
      return false
    }
    return true
  }

  sealed class HandshakeAdmission {
    object Admitted : HandshakeAdmission()
    object PendingConfirmation : HandshakeAdmission()
    object Denied : HandshakeAdmission()
  }

  fun onHandshakeCompleted(meshPublicKeyHex: String, nickname: String?): HandshakeAdmission {
    val key = meshPublicKeyHex.lowercase()
    if (isDeclined(key)) return HandshakeAdmission.Denied
    val now = nowMillis()
    val existing = bindings.get(key)
    if (existing != null) {
      if (bindings.noteSeen(key, nickname, now)) publishBindings()
      return HandshakeAdmission.Admitted
    }
    val display = nickname?.trim()?.takeIf { it.isNotEmpty() } ?: key.take(8)
    return when (policyValue) {
      PopopxMeshPairingPolicy.AUTO_SILENT -> {
        val binding = bindings.bind(key, display, now, trustState = PopopxMeshContactBinding.TRUST_VERIFIED)
        if (binding == null) HandshakeAdmission.Denied else {
          publishBindings()
          HandshakeAdmission.Admitted
        }
      }
      PopopxMeshPairingPolicy.MANUAL_CONFIRM -> {
        pending.getOrPut(key) {
          PopopxMeshPendingPairing(key, display, null, now, "handshake")
        }
        publishPending()
        HandshakeAdmission.PendingConfirmation
      }
    }
  }

  /** Returns true when the engine should send a PairingAck back immediately. */
  fun onPairingRequest(meshPublicKeyHex: String, nickname: String?, inviteLink: String): Boolean {
    val key = meshPublicKeyHex.lowercase()
    if (!key.isMeshPublicKey() || isDeclined(key)) return false
    val now = nowMillis()
    val display = nickname?.trim()?.takeIf { it.isNotEmpty() } ?: key.take(8)
    if (bindings.get(key) != null) {
      bindings.noteSeen(key, display, now)
      publishBindings()
      return true
    }
    return when (policyValue) {
      PopopxMeshPairingPolicy.AUTO_SILENT -> {
        val bound = bindings.bind(key, display, now, trustState = PopopxMeshContactBinding.TRUST_VERIFIED)
        if (bound == null) false else {
          pending.remove(key)
          publishBindings()
          publishPending()
          true
        }
      }
      PopopxMeshPairingPolicy.MANUAL_CONFIRM -> {
        pending.getOrPut(key) {
          PopopxMeshPendingPairing(key, display, inviteLink, now, "request")
        }
        publishPending()
        false
      }
    }
  }

  fun onPairingAck(meshPublicKeyHex: String, ackMeshPublicKeyHex: String, nickname: String?): Boolean {
    val key = meshPublicKeyHex.lowercase()
    if (ackMeshPublicKeyHex.lowercase() != localMeshPublicKeyHex().lowercase()) return false
    val now = nowMillis()
    val display = nickname?.trim()?.takeIf { it.isNotEmpty() } ?: key.take(8)
    val bound = bindings.bind(key, display, now, trustState = PopopxMeshContactBinding.TRUST_VERIFIED) ?: return false
    pending.remove(key)
    publishBindings()
    publishPending()
    return true
  }

  fun approve(meshPublicKeyHex: String, nickname: String? = null): PopopxMeshContactBinding? {
    val key = meshPublicKeyHex.lowercase()
    if (!key.isMeshPublicKey()) return null
    val request = pending.remove(key)
    declinedUntil.remove(key)
    val now = nowMillis()
    val display = nickname?.trim()?.takeIf { it.isNotEmpty() }
      ?: request?.nickname
      ?: bindings.get(key)?.nickname
      ?: key.take(8)
    val bound = bindings.bind(key, display, now, trustState = PopopxMeshContactBinding.TRUST_VERIFIED) ?: return null
    publishPending()
    publishBindings()
    return bound
  }

  fun decline(meshPublicKeyHex: String): Boolean {
    val key = meshPublicKeyHex.lowercase()
    val removed = pending.remove(key)
    declinedUntil[key] = nowMillis() + DECLINE_COOLDOWN_MILLIS
    publishPending()
    return removed != null
  }

  fun rename(meshPublicKeyHex: String, nickname: String): Boolean {
    val ok = bindings.rename(meshPublicKeyHex, nickname, nowMillis())
    if (ok) publishBindings()
    return ok
  }

  fun unbind(meshPublicKeyHex: String): Boolean {
    val key = meshPublicKeyHex.lowercase()
    pending.remove(key)
    val ok = bindings.remove(key)
    publishPending()
    publishBindings()
    return ok
  }

  fun wipe() {
    bindings.removeAll()
    pending.clear()
    declinedUntil.clear()
    publishPending()
    publishBindings()
  }

  fun refreshBindings() = publishBindings()

  companion object {
    const val DECLINE_COOLDOWN_MILLIS: Long = 60_000L
  }
}
