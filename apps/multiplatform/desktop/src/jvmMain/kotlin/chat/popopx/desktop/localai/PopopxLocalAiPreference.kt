package chat.popopx.desktop.localai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

/**
 * The user's preferred inference tier, persisted in the app's preferences store.
 *
 *  - [AUTO]          — the shipped order: Ollama when it answers, then installed built-in models,
 *                      then extraction.
 *  - [BUILTIN_FIRST] — the on-device MNN model before Ollama, for users who keep the machine offline.
 *  - [RULES_ONLY]    — extraction only; no engine is probed and no model is loaded.
 *
 * Anything else fails back to [AUTO] on read, so a hand-edited preferences file cannot wedge the app.
 */
enum class PopopxLocalAiPreference(val storageValue: String) {
  AUTO("auto"),
  BUILTIN_FIRST("builtin"),
  RULES_ONLY("rules"),
  ;

  companion object {
    fun parse(value: String?): PopopxLocalAiPreference =
      entries.firstOrNull { it.storageValue == value } ?: AUTO
  }
}

class PopopxLocalAiPreferenceStore(private val defaults: Settings) {
  fun load(): PopopxLocalAiPreference = PopopxLocalAiPreference.parse(defaults.getStringOrNull(KEY))

  fun save(value: PopopxLocalAiPreference) = defaults.putString(KEY, value.storageValue)

  companion object {
    const val KEY = "popopx.localai.preference"
  }
}

/** Compose-observable singleton the panel writes and the router reads. Persists before publishing. */
object PopopxLocalAiSettings {
  val store = PopopxLocalAiPreferenceStore(settings)

  var preference by mutableStateOf(store.load())
    private set

  fun update(value: PopopxLocalAiPreference) {
    store.save(value)
    preference = value
  }
}
