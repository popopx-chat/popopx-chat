package chat.popopx.common.memory

import kotlinx.coroutines.flow.MutableStateFlow

enum class PopopxMemoryRelease {
  IMAGE_CACHE,
  INACTIVE_UI,
  HEAVY_AI,
}

const val POPOPX_TRIM_RUNNING_LOW = 10
const val POPOPX_TRIM_RUNNING_CRITICAL = 15

/**
 * Pure background-memory policy: backgrounding releases only view-level caches, while SMP and the
 * mesh/relay state machines are deliberately retained. System trim levels add the same releases
 * and, at low/critical pressure, also ask the heavy AI runtime to release its weights.
 */
fun popopxMemoryReleases(
  previousInBackground: Boolean,
  nextInBackground: Boolean,
  trimLevel: Int,
): Set<PopopxMemoryRelease> {
  val releases = mutableSetOf<PopopxMemoryRelease>()
  if (!previousInBackground && nextInBackground) {
    releases += PopopxMemoryRelease.IMAGE_CACHE
    releases += PopopxMemoryRelease.INACTIVE_UI
  }
  if (trimLevel >= POPOPX_TRIM_RUNNING_LOW) {
    releases += PopopxMemoryRelease.IMAGE_CACHE
    releases += PopopxMemoryRelease.INACTIVE_UI
    releases += PopopxMemoryRelease.HEAVY_AI
  }
  if (trimLevel >= POPOPX_TRIM_RUNNING_CRITICAL) {
    releases += PopopxMemoryRelease.HEAVY_AI
  }
  return releases
}

object PopopxImageMemoryCacheRegistry {
  private val cleaners = mutableListOf<() -> Unit>()

  fun register(cleaner: () -> Unit) {
    synchronized(cleaners) { cleaners.add(cleaner) }
  }

  fun clearAll() {
    val snapshot = synchronized(cleaners) { cleaners.toList() }
    snapshot.forEach { runCatching { it() } }
  }
}

object PopopxInactiveUiCacheRegistry {
  private val cleaners = mutableListOf<() -> Unit>()

  fun register(cleaner: () -> Unit) {
    synchronized(cleaners) { cleaners.add(cleaner) }
  }

  fun clearAll() {
    val snapshot = synchronized(cleaners) { cleaners.toList() }
    snapshot.forEach { runCatching { it() } }
  }
}

object PopopxBackgroundMemoryManager {
  private val backgroundState = MutableStateFlow(false)
  val inBackground: Boolean get() = backgroundState.value

  fun onEnterBackground() {
    val previous = backgroundState.value
    backgroundState.value = true
    applyReleases(popopxMemoryReleases(previous, true, 0))
  }

  fun onEnterForeground() {
    backgroundState.value = false
  }

  fun onTrimMemory(level: Int) {
    applyReleases(popopxMemoryReleases(backgroundState.value, backgroundState.value, level))
  }

  private fun applyReleases(releases: Set<PopopxMemoryRelease>) {
    if (PopopxMemoryRelease.IMAGE_CACHE in releases) PopopxImageMemoryCacheRegistry.clearAll()
    if (PopopxMemoryRelease.INACTIVE_UI in releases) PopopxInactiveUiCacheRegistry.clearAll()
  }
}
