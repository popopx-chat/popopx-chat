package chat.popopx.common.mesh

import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

/**
 * Multi-hop routing limits for opaque mesh relay. `defaultHopTTL` is the protocol default written on
 * outbound packets, `maxHopTTL` the hard ceiling an externally constructed packet may claim. Anything
 * outside `1..maxHopTTL` is refused before it can enter the flood set, so a spoofed `ttl=255` frame
 * cannot turn the mesh into a broadcast amplifier.
 */
object PopopxMeshHopPolicy {
  const val minHopTTL: Int = 1
  const val maxHopTTL: Int = 7
  const val defaultHopTTL: Int = 5

  const val MIN_HOP_TTL: Int = minHopTTL
  const val MAX_HOP_TTL: Int = maxHopTTL
  const val DEFAULT_HOP_TTL: Int = defaultHopTTL

  fun clamped(value: Int): Int = value.coerceIn(minHopTTL, maxHopTTL)
  fun clamp(value: Int): Int = clamped(value)

  fun isValid(value: Int): Boolean = value in minHopTTL..maxHopTTL
  fun isAllowedInbound(ttl: Int): Boolean = isValid(ttl)
}

/** User-selectable advanced options; every read clamps so a corrupted store cannot lift the ceiling. */
class PopopxMeshAdvancedSettings(
  private val defaults: Settings = settings,
) {
  fun defaultHopTTL(): Int {
    val raw = runCatching { defaults.getIntOrNull(DEFAULT_HOP_TTL_KEY) }.getOrNull()
      ?: runCatching { defaults.getIntOrNull(PopopxMeshSecretStore.HOP_TTL_KEY) }.getOrNull()
      ?: return PopopxMeshHopPolicy.defaultHopTTL
    return PopopxMeshHopPolicy.clamped(raw)
  }

  fun setDefaultHopTTL(value: Int) {
    runCatching { defaults.putInt(DEFAULT_HOP_TTL_KEY, PopopxMeshHopPolicy.clamped(value)) }
  }

  fun allowAnonymousBridge(): Boolean =
    runCatching { defaults.getBooleanOrNull(ALLOW_ANONYMOUS_BRIDGE_KEY) }.getOrNull()
      ?: runCatching { defaults.getBooleanOrNull(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY) }.getOrNull()
      ?: false

  fun setAllowAnonymousBridge(enabled: Boolean) {
    runCatching { defaults.putBoolean(ALLOW_ANONYMOUS_BRIDGE_KEY, enabled) }
  }

  fun allowAnonymousBlindRelay(): Boolean =
    runCatching { defaults.getBooleanOrNull(ALLOW_ANONYMOUS_BLIND_RELAY_KEY) }.getOrNull() ?: true

  fun setAllowAnonymousBlindRelay(enabled: Boolean) {
    runCatching { defaults.putBoolean(ALLOW_ANONYMOUS_BLIND_RELAY_KEY, enabled) }
  }

  /**
   * Turning on Bluetooth mesh opts into anonymous blind relay and bridge by default. A switch the user
   * explicitly turned off is remembered and never overwritten here, so the settings row remains authoritative.
   */
  fun enableAnonymousBlindRelayForMesh() {
    val bridgeChoice = runCatching { defaults.getBooleanOrNull(ALLOW_ANONYMOUS_BRIDGE_KEY) }.getOrNull()
    val legacyBridgeChoice = if (bridgeChoice == null) {
      runCatching { defaults.getBooleanOrNull(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY) }.getOrNull()
    } else {
      null
    }
    val blindRelayChoice = runCatching { defaults.getBooleanOrNull(ALLOW_ANONYMOUS_BLIND_RELAY_KEY) }.getOrNull()
    if (bridgeChoice == false || legacyBridgeChoice == false || blindRelayChoice == false) return
    runCatching { defaults.putBoolean(ALLOW_ANONYMOUS_BRIDGE_KEY, true) }
    runCatching { defaults.putBoolean(ALLOW_ANONYMOUS_BLIND_RELAY_KEY, true) }
  }

  fun admitsReverseBeaconRegistrant(meshPublicKeyHex: String?): Boolean {
    val canonical = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(meshPublicKeyHex) ?: return false
    if (allowReverseBridgeForPeer(canonical)) return true
    return allowAnonymousBridge() && allowAnonymousBlindRelay()
  }

  fun localMeshOnly(contactId: Long): Boolean {
    val key = localMeshOnlyKey(contactId) ?: return false
    return runCatching { defaults.getBooleanOrNull(key) }.getOrNull() ?: false
  }

  fun setLocalMeshOnly(enabled: Boolean, contactId: Long) {
    val key = localMeshOnlyKey(contactId) ?: return
    runCatching {
      if (enabled) defaults.putBoolean(key, true) else defaults.remove(key)
    }
  }

  fun isTrustedReverseBridge(meshPublicKeyHex: String): Boolean {
    val key = reverseTrustKey(TRUSTED_REVERSE_BRIDGE_KEY_PREFIX, meshPublicKeyHex) ?: return false
    return runCatching { defaults.getBooleanOrNull(key) }.getOrNull() ?: false
  }

  fun setIsTrustedReverseBridge(meshPublicKeyHex: String, trusted: Boolean): Boolean {
    val key = reverseTrustKey(TRUSTED_REVERSE_BRIDGE_KEY_PREFIX, meshPublicKeyHex) ?: return false
    return runCatching {
      if (trusted) defaults.putBoolean(key, true) else defaults.remove(key)
      isTrustedReverseBridge(meshPublicKeyHex) == trusted
    }.getOrDefault(false)
  }

  fun allowReverseBridgeForPeer(meshPublicKeyHex: String): Boolean {
    val key = reverseTrustKey(ALLOW_REVERSE_BRIDGE_PEER_KEY_PREFIX, meshPublicKeyHex) ?: return false
    return runCatching { defaults.getBooleanOrNull(key) }.getOrNull() ?: false
  }

  fun setAllowReverseBridgeForPeer(meshPublicKeyHex: String, allowed: Boolean): Boolean {
    val key = reverseTrustKey(ALLOW_REVERSE_BRIDGE_PEER_KEY_PREFIX, meshPublicKeyHex) ?: return false
    return runCatching {
      if (allowed) defaults.putBoolean(key, true) else defaults.remove(key)
      allowReverseBridgeForPeer(meshPublicKeyHex) == allowed
    }.getOrDefault(false)
  }

  companion object {
    const val DEFAULT_HOP_TTL_KEY: String = "chat.popopx.mesh.advanced.defaultHopTTL"
    const val ALLOW_ANONYMOUS_BRIDGE_KEY: String = "chat.popopx.mesh.advanced.allowAnonymousBridge"
    const val ALLOW_ANONYMOUS_BLIND_RELAY_KEY: String = "chat.popopx.mesh.advanced.allowAnonymousBlindRelay"
    const val LOCAL_MESH_ONLY_KEY_PREFIX: String = "chat.popopx.mesh.advanced.localOnly.contact."
    const val TRUSTED_REVERSE_BRIDGE_KEY_PREFIX: String = "chat.popopx.mesh.advanced.reverse.trustedBridge."
    const val ALLOW_REVERSE_BRIDGE_PEER_KEY_PREFIX: String = "chat.popopx.mesh.advanced.reverse.allowPeer."

    internal fun normalizeReversePeer(meshPublicKeyHex: String?): String? {
      val normalized = meshPublicKeyHex?.trim()?.lowercase() ?: return null
      if (normalized.length != 64) return null
      if (!normalized.all { it in '0'..'9' || it in 'a'..'f' }) return null
      return normalized
    }

    private fun reverseTrustKey(prefix: String, meshPublicKeyHex: String?): String? =
      normalizeReversePeer(meshPublicKeyHex)?.let { "$prefix$it" }

    private fun localMeshOnlyKey(contactId: Long): String? =
      if (contactId > 0) "$LOCAL_MESH_ONLY_KEY_PREFIX$contactId" else null

    fun defaultHopTTL(defaults: Settings): Int = PopopxMeshAdvancedSettings(defaults).defaultHopTTL()
    fun setDefaultHopTTL(value: Int, defaults: Settings) = PopopxMeshAdvancedSettings(defaults).setDefaultHopTTL(value)
    fun allowAnonymousBridge(defaults: Settings): Boolean = PopopxMeshAdvancedSettings(defaults).allowAnonymousBridge()
    fun setAllowAnonymousBridge(enabled: Boolean, defaults: Settings) =
      PopopxMeshAdvancedSettings(defaults).setAllowAnonymousBridge(enabled)
    fun allowAnonymousBlindRelay(defaults: Settings): Boolean =
      PopopxMeshAdvancedSettings(defaults).allowAnonymousBlindRelay()
    fun setAllowAnonymousBlindRelay(enabled: Boolean, defaults: Settings) =
      PopopxMeshAdvancedSettings(defaults).setAllowAnonymousBlindRelay(enabled)
    fun enableAnonymousBlindRelayForMesh(defaults: Settings) =
      PopopxMeshAdvancedSettings(defaults).enableAnonymousBlindRelayForMesh()
    fun admitsReverseBeaconRegistrant(meshPublicKeyHex: String?, defaults: Settings): Boolean =
      PopopxMeshAdvancedSettings(defaults).admitsReverseBeaconRegistrant(meshPublicKeyHex)
    fun localMeshOnly(contactId: Long, defaults: Settings): Boolean =
      PopopxMeshAdvancedSettings(defaults).localMeshOnly(contactId)
    fun setLocalMeshOnly(enabled: Boolean, contactId: Long, defaults: Settings) =
      PopopxMeshAdvancedSettings(defaults).setLocalMeshOnly(enabled, contactId)
    fun isTrustedReverseBridge(meshPublicKeyHex: String, defaults: Settings): Boolean =
      PopopxMeshAdvancedSettings(defaults).isTrustedReverseBridge(meshPublicKeyHex)
    fun setIsTrustedReverseBridge(meshPublicKeyHex: String, trusted: Boolean, defaults: Settings): Boolean =
      PopopxMeshAdvancedSettings(defaults).setIsTrustedReverseBridge(meshPublicKeyHex, trusted)
    fun allowReverseBridgeForPeer(meshPublicKeyHex: String, defaults: Settings): Boolean =
      PopopxMeshAdvancedSettings(defaults).allowReverseBridgeForPeer(meshPublicKeyHex)
    fun setAllowReverseBridgeForPeer(meshPublicKeyHex: String, allowed: Boolean, defaults: Settings): Boolean =
      PopopxMeshAdvancedSettings(defaults).setAllowReverseBridgeForPeer(meshPublicKeyHex, allowed)
  }
}

data class PopopxMeshSecurityRiskSnapshot(
  val hopTTLOverflowPackets: Int = 0,
  val hopTTLOverflowEnvelopes: Int = 0,
  val zeroTTLPackets: Int = 0,
  val duplicatePackets: Int = 0,
  val bridgeRejected: Int = 0,
  val bridgeAccepted: Int = 0,
  val bridgeSizeRejected: Int = 0,
  val bridgeRateRejected: Int = 0,
)

/** Flooding an overflow counter is cheap, so one shared lock guards every increment and snapshot copy. */
class PopopxMeshSecurityRiskCounters {
  private val lock = Any()
  private var hopTTLOverflowPackets = 0
  private var hopTTLOverflowEnvelopes = 0
  private var zeroTTLPackets = 0
  private var duplicatePackets = 0
  private var bridgeRejected = 0
  private var bridgeAccepted = 0
  private var bridgeSizeRejected = 0
  private var bridgeRateRejected = 0

  fun recordHopTTLOverflowPacket() { synchronized(lock) { hopTTLOverflowPackets += 1 } }
  fun recordHopTTLOverflowEnvelope() { synchronized(lock) { hopTTLOverflowEnvelopes += 1 } }
  fun recordZeroTTLPacket() { synchronized(lock) { zeroTTLPackets += 1 } }
  fun recordDuplicatePacket() { synchronized(lock) { duplicatePackets += 1 } }
  fun recordBridgeAccepted() { synchronized(lock) { bridgeAccepted += 1 } }
  fun recordBridgeRejected() { synchronized(lock) { bridgeRejected += 1 } }
  fun recordBridgeSizeRejected() { synchronized(lock) { bridgeSizeRejected += 1 } }
  fun recordBridgeRateRejected() { synchronized(lock) { bridgeRateRejected += 1 } }

  fun current(): PopopxMeshSecurityRiskSnapshot = synchronized(lock) {
    PopopxMeshSecurityRiskSnapshot(
      hopTTLOverflowPackets = hopTTLOverflowPackets,
      hopTTLOverflowEnvelopes = hopTTLOverflowEnvelopes,
      zeroTTLPackets = zeroTTLPackets,
      duplicatePackets = duplicatePackets,
      bridgeRejected = bridgeRejected,
      bridgeAccepted = bridgeAccepted,
      bridgeSizeRejected = bridgeSizeRejected,
      bridgeRateRejected = bridgeRateRejected,
    )
  }

  fun reset() = synchronized(lock) {
    hopTTLOverflowPackets = 0
    hopTTLOverflowEnvelopes = 0
    zeroTTLPackets = 0
    duplicatePackets = 0
    bridgeRejected = 0
    bridgeAccepted = 0
    bridgeSizeRejected = 0
    bridgeRateRejected = 0
  }

  companion object {
    val shared: PopopxMeshSecurityRiskCounters = PopopxMeshSecurityRiskCounters()
  }
}

/** Persisted advanced choice for the default hop count, always clamped to `1..7`. */
class PopopxMeshHopSettings(
  private val defaults: Settings = settings,
) {
  private val advanced = PopopxMeshAdvancedSettings(defaults)

  fun defaultHopTtl(): Int = advanced.defaultHopTTL()

  fun save(value: Int): Boolean = try {
    if (!PopopxMeshHopPolicy.isValid(value)) {
      false
    } else {
      advanced.setDefaultHopTTL(value)
      advanced.defaultHopTTL() == value
    }
  } catch (e: Throwable) {
    false
  }
}

/** Privacy switch for forwarding a small mesh envelope to an SMP relay while this node is online. */
class PopopxMeshBridgeSettings(
  private val defaults: Settings = settings,
) {
  private val advanced = PopopxMeshAdvancedSettings(defaults)

  fun isEnabled(): Boolean = advanced.allowAnonymousBridge()

  fun save(enabled: Boolean): Boolean = try {
    advanced.setAllowAnonymousBridge(enabled)
    advanced.allowAnonymousBridge() == enabled
  } catch (e: Throwable) {
    false
  }
}
