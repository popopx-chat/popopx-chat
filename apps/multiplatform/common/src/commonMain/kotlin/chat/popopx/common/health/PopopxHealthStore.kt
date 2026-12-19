package chat.popopx.common.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.crypto.base64Decode
import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

const val POPOPX_HEALTH_SLOT_CT = "popopx.health.brief.ct"
const val POPOPX_HEALTH_SLOT_IV = "popopx.health.brief.iv"

/**
 * Two settings slots, both sealed: the ciphertext and its IV for the whole ledger as one JSON
 * array. A missing or unreadable pair reads as "no briefings" — a wiped key (or a settings file
 * that travelled between devices) must not surface an error, it must show the empty state.
 * Injectable [defaults] and [seal] so tests never touch the real keystore.
 */
class PopopxHealthVault(
  private val defaults: Settings,
  private val seal: PopopxHealthSeal = popopxHealthSeal(POPOPX_HEALTH_SEAL_ALIAS),
) {
  fun write(text: String): Boolean {
    val sealed = seal.encrypt(text) ?: return false
    defaults.putString(POPOPX_HEALTH_SLOT_CT, base64Encode(sealed.first))
    defaults.putString(POPOPX_HEALTH_SLOT_IV, base64Encode(sealed.second))
    return true
  }

  fun read(): String? = try {
    val cipherText = defaults.getStringOrNull(POPOPX_HEALTH_SLOT_CT) ?: return null
    val iv = defaults.getStringOrNull(POPOPX_HEALTH_SLOT_IV) ?: return null
    val cipherBytes = base64Decode(cipherText) ?: return null
    val ivBytes = base64Decode(iv) ?: return null
    seal.decrypt(cipherBytes, ivBytes)
  } catch (e: Exception) {
    null
  }

  fun clear() {
    seal.deleteKey()
    defaults.remove(POPOPX_HEALTH_SLOT_CT)
    defaults.remove(POPOPX_HEALTH_SLOT_IV)
  }
}

/**
 * The briefing ledger: one row per civil date (a re-push of the same date replaces it — yesterday
 * does not become two rows because the automation fired twice), newest first, at most
 * [POPOPX_HEALTH_MAX_ENTRIES] mornings. All state lives behind the vault; nothing is cached.
 */
class PopopxHealthBriefStore(
  private val vault: PopopxHealthVault,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
  fun readAll(): List<PopopxHealthBrief> = popopxHealthDecode(vault.read())

  fun save(brief: PopopxHealthBrief): List<PopopxHealthBrief> {
    if (!brief.hasMetric) return readAll()
    val stamped = if (brief.importedAtMs > 0L) brief else brief.copy(importedAtMs = nowMs())
    val next = (readAll().filterNot { it.date == stamped.date } + stamped)
      .sortedByDescending { it.date }
      .take(POPOPX_HEALTH_MAX_ENTRIES)
    return if (vault.write(popopxHealthEncode(next))) next else readAll()
  }

  fun clear() = vault.clear()
}

/** The app-wide instance the Discover page and the import sheet read. */
object PopopxHealthBriefs {
  private val store = PopopxHealthBriefStore(PopopxHealthVault(settings))

  var state by mutableStateOf(store.readAll())
    private set

  fun refresh() {
    state = store.readAll()
  }

  fun save(brief: PopopxHealthBrief) {
    state = store.save(brief)
  }

  fun clear() {
    store.clear()
    state = emptyList()
  }
}
