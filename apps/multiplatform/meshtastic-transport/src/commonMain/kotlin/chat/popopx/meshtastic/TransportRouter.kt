package chat.popopx.meshtastic

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.locks.ReentrantLock

enum class TransportChannel {
  INTERNET,
  CABIN_BLE,
  MESHTASTIC,
}

enum class TransportSelectionMode {
  AUTO,
  MANUAL,
}

data class TransportRouterState(
  val activeChannel: TransportChannel = TransportChannel.INTERNET,
  val mode: TransportSelectionMode = TransportSelectionMode.AUTO,
  val networkRawOnline: Boolean = false,
  val onlineStable: Boolean = false,
  val cabinBleAvailable: Boolean = false,
  val cabinBleFailed: Boolean = false,
  val meshtasticConnected: Boolean = false,
  val pending: Boolean = false,
  val showMeshtasticPrompt: Boolean = false,
  val meshtasticGuideRequired: Boolean = false,
  val keepMeshtasticConnectionOpen: Boolean = false,
  val pendingMessageCount: Int = 0,
)

data class TransportRecovery(
  val messageIds: List<String>,
  val targetChannel: TransportChannel = TransportChannel.INTERNET,
  val keepMeshtasticConnectionOpen: Boolean = false,
)

class TransportRouter(
  private val onlineDebounceMs: Long = MeshtasticLimits.ONLINE_STABILITY_MS,
) {
  private val lock = ReentrantLock()
  private val _state = MutableStateFlow(TransportRouterState())
  val state: StateFlow<TransportRouterState> = _state.asStateFlow()

  private var onlineSinceMs: Long? = null
  private var effectiveOnline = false
  private var cabinBleAvailable = false
  private var cabinBleFailed = false
  private var meshtasticConnected = false
  private var manualChannel: TransportChannel? = null
  private var guideRequired = false
  private val pendingMessages = LinkedHashMap<String, Long>()
  private val recoveringMessages = LinkedHashMap<String, Long>()
  private var pendingRecovery: TransportRecovery? = null

  fun snapshot(): TransportRouterState = _state.value

  fun onNetworkSample(online: Boolean, nowMs: Long): TransportRouterState = locked {
    val wasRawOnline = onlineSinceMs != null
    if (online) {
      if (!wasRawOnline) onlineSinceMs = nowMs
    } else {
      onlineSinceMs = null
    }
    recompute(nowMs)
  }

  fun tick(nowMs: Long): TransportRouterState = locked { recompute(nowMs) }

  fun onCabinBleAvailability(available: Boolean, nowMs: Long): TransportRouterState = locked {
    cabinBleAvailable = available
    if (available) cabinBleFailed = false
    recompute(nowMs)
  }

  fun onCabinBleFailed(failed: Boolean, nowMs: Long): TransportRouterState = locked {
    cabinBleFailed = failed
    recompute(nowMs)
  }

  fun onMeshtasticConnection(connected: Boolean, nowMs: Long): TransportRouterState = locked {
    meshtasticConnected = connected
    if (connected) guideRequired = false
    if (!connected && manualChannel == TransportChannel.MESHTASTIC) {
      manualChannel = null
    }
    recompute(nowMs)
  }

  fun selectManualChannel(channel: TransportChannel, nowMs: Long): TransportRouterState = locked {
    if (channel == TransportChannel.MESHTASTIC && !meshtasticConnected) {
      guideRequired = true
      recompute(nowMs, keepGuide = true)
      return@locked _state.value
    }
    guideRequired = false
    manualChannel = channel
    recompute(nowMs)
  }

  fun clearManualChannel(nowMs: Long): TransportRouterState = locked {
    manualChannel = null
    guideRequired = false
    recompute(nowMs)
  }

  fun dismissMeshtasticGuide(nowMs: Long): TransportRouterState = locked {
    guideRequired = false
    recompute(nowMs)
  }

  fun recordPendingMessage(messageId: String, channel: TransportChannel, nowMs: Long): Boolean = locked {
    if (messageId.isBlank()) return@locked false
    if (pendingMessages.containsKey(messageId) || recoveringMessages.containsKey(messageId)) return@locked false
    pendingMessages[messageId] = nowMs
    recompute(nowMs)
    true
  }

  fun acknowledgeMessage(messageId: String): Boolean = locked {
    val removedPending = pendingMessages.remove(messageId) != null
    val removedRecovering = recoveringMessages.remove(messageId) != null
    _state.value = _state.value.copy(pendingMessageCount = pendingMessages.size)
    removedPending || removedRecovering
  }

  fun requeueRecovery(messageIds: List<String>): Boolean = locked {
    val moved = ArrayList<String>()
    for (id in messageIds) {
      val timestamp = recoveringMessages.remove(id) ?: continue
      if (!pendingMessages.containsKey(id)) pendingMessages[id] = timestamp
      moved.add(id)
    }
    if (moved.isEmpty()) return@locked false
    pendingRecovery = TransportRecovery(
      messageIds = moved,
      targetChannel = TransportChannel.INTERNET,
      keepMeshtasticConnectionOpen = meshtasticConnected,
    )
    _state.value = _state.value.copy(pendingMessageCount = pendingMessages.size)
    true
  }

  fun takeRecovery(): TransportRecovery? = locked {
    val recovery = pendingRecovery
    pendingRecovery = null
    recovery
  }

  fun pendingMessageIds(): List<String> = locked { pendingMessages.keys.toList() }

  fun recoveringMessageIds(): List<String> = locked { recoveringMessages.keys.toList() }

  fun resetForTest() = locked {
    onlineSinceMs = null
    effectiveOnline = false
    cabinBleAvailable = false
    cabinBleFailed = false
    meshtasticConnected = false
    manualChannel = null
    guideRequired = false
    pendingMessages.clear()
    recoveringMessages.clear()
    pendingRecovery = null
    _state.value = TransportRouterState()
  }

  fun forceOnlineForTest(online: Boolean) = locked {
    effectiveOnline = online
    onlineSinceMs = if (online) -onlineDebounceMs else null
    _state.value = _state.value.copy(networkRawOnline = online, onlineStable = online)
  }

  private fun recompute(nowMs: Long, keepGuide: Boolean = false): TransportRouterState {
    val stable = onlineSinceMs?.let { onlineSinceMs != null && nowMs - it >= onlineDebounceMs } ?: false
    if (stable && !effectiveOnline) {
      effectiveOnline = true
      onEffectiveOnlineRestored()
    } else if (!stable && effectiveOnline) {
      effectiveOnline = false
      cabinBleFailed = false
    }

    var active = _state.value.activeChannel
    var pending = false
    var prompt = false
    var guide = keepGuide || guideRequired

    when (manualChannel) {
      TransportChannel.INTERNET -> {
        active = TransportChannel.INTERNET
        pending = !effectiveOnline
        prompt = !effectiveOnline
      }
      TransportChannel.CABIN_BLE -> {
        active = TransportChannel.CABIN_BLE
        val usable = cabinBleAvailable && !cabinBleFailed
        pending = !usable
        prompt = !usable
      }
      TransportChannel.MESHTASTIC -> {
        if (meshtasticConnected) {
          active = TransportChannel.MESHTASTIC
          pending = false
        } else {
          manualChannel = null
          val fallback = autoChannel(active)
          active = fallback.first
          pending = fallback.second
          prompt = fallback.third
        }
      }
      null -> {
        val found = autoChannel(active)
        active = found.first
        pending = found.second
        prompt = found.third
      }
    }

    _state.value = TransportRouterState(
      activeChannel = active,
      mode = if (manualChannel == null) TransportSelectionMode.AUTO else TransportSelectionMode.MANUAL,
      networkRawOnline = onlineSinceMs != null,
      onlineStable = effectiveOnline,
      cabinBleAvailable = cabinBleAvailable,
      cabinBleFailed = cabinBleFailed,
      meshtasticConnected = meshtasticConnected,
      pending = pending,
      showMeshtasticPrompt = prompt,
      meshtasticGuideRequired = guide,
      keepMeshtasticConnectionOpen = meshtasticConnected,
      pendingMessageCount = pendingMessages.size,
    )
    return _state.value
  }

  private fun autoChannel(previousActive: TransportChannel): Triple<TransportChannel, Boolean, Boolean> {
    return when {
      effectiveOnline -> Triple(TransportChannel.INTERNET, false, false)
      cabinBleAvailable && !cabinBleFailed -> Triple(TransportChannel.CABIN_BLE, false, false)
      else -> {
        val fallback = if (previousActive == TransportChannel.MESHTASTIC) TransportChannel.INTERNET else previousActive
        Triple(fallback, true, true)
      }
    }
  }

  private fun onEffectiveOnlineRestored() {
    manualChannel = null
    guideRequired = false
    cabinBleFailed = false
    val ids = ArrayList<String>()
    for (id in pendingMessages.keys) {
      if (!recoveringMessages.containsKey(id)) {
        recoveringMessages[id] = pendingMessages[id] ?: 0L
        ids.add(id)
      }
    }
    pendingMessages.clear()
    if (ids.isNotEmpty()) {
      pendingRecovery = TransportRecovery(
        messageIds = ids,
        targetChannel = TransportChannel.INTERNET,
        keepMeshtasticConnectionOpen = meshtasticConnected,
      )
    }
  }

  private inline fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}
