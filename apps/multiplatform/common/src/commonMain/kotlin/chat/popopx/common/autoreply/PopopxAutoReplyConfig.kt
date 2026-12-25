package chat.popopx.common.autoreply

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

/**
 * The three trust tiers of on-device auto-reply, safest first.
 *
 *  - [OFF]   — L0. Nothing is generated for this chat.
 *  - [DRAFT] — L1, the shipped default. A reply is drafted on-device and shown in the whisper bar;
 *              it leaves only through the user's one-tap send.
 *  - [WHITELIST] — L2. Whitelisted contacts get the drafted reply sent directly (with the
 *              「本机助理」 marker by default); everyone else still gets L1 drafts.
 */
enum class PopopxAutoReplyMode(val storageValue: String) {
  OFF("off"),
  DRAFT("draft"),
  WHITELIST("whitelist"),
  ;

  companion object {
    fun parse(value: String?): PopopxAutoReplyMode = entries.firstOrNull { it.storageValue == value } ?: DRAFT
  }
}

/** Role presets. The custom prompt rides on top of whichever preset is chosen. */
enum class PopopxAutoReplyPersona(val storageValue: String, val promptRole: String) {
  PROFESSIONAL("professional", "a professional, concise personal assistant"),
  FRIENDLY("friendly", "a warm, casual friend"),
  SUPPORT("support", "a patient customer-support agent"),
  ;

  companion object {
    fun parse(value: String?): PopopxAutoReplyPersona = entries.firstOrNull { it.storageValue == value } ?: PROFESSIONAL
  }
}

/** The shipped reply guidelines; every line is user-editable. */
val POPOPX_AUTO_REPLY_DEFAULT_GUIDELINES: List<String> = listOf(
  "Keep it to one or two short sentences.",
  "Never promise money, codes or passwords.",
  "Never mention schedule details, files or anything private.",
  "If the message is unclear, say you will follow up.",
)

data class PopopxAutoReplyConfig(
  val mode: PopopxAutoReplyMode = PopopxAutoReplyMode.DRAFT,
  val whitelist: Set<Long> = emptySet(),
  /** Append the 「本机助理」 marker to every auto-sent reply. Default on, switchable off. */
  val markerEnabled: Boolean = true,
  /** Quiet hours: inside the window the whitelist tier drafts only, never auto-sends. */
  val quietEnabled: Boolean = false,
  val quietStartMinute: Int = 22 * 60,
  val quietEndMinute: Int = 8 * 60,
  /** Daily auto-send ceiling; 0 disables auto-send entirely. */
  val dailyCap: Int = 20,
  val persona: PopopxAutoReplyPersona = PopopxAutoReplyPersona.PROFESSIONAL,
  val customPrompt: String = "",
  val guidelines: List<String> = POPOPX_AUTO_REPLY_DEFAULT_GUIDELINES,
  /** Per-chat overrides — 「单个一对一会话独立开关覆盖全局状态」; absent = follow [mode]. */
  val chatOverrides: Map<Long, PopopxAutoReplyMode> = emptyMap(),
) {
  /** The mode that governs one 1:1 chat: its own override first, the global mode otherwise. */
  fun modeFor(contactId: Long): PopopxAutoReplyMode = chatOverrides[contactId] ?: mode

  fun withChatOverride(contactId: Long, value: PopopxAutoReplyMode?): PopopxAutoReplyConfig =
    copy(chatOverrides = if (value == null) chatOverrides - contactId else chatOverrides + (contactId to value))
}

/**
 * Persistence for [PopopxAutoReplyConfig], plus the tiny daily-send counter.
 *
 * Everything lives in the app's preferences store under compact keys; one key per per-chat override
 * so the settings UI can list and clear them without a serialization format. Values are clamped on
 * read — a preferences file edited by hand must not produce a 25-hour quiet window or a 10⁶ cap.
 */
class PopopxAutoReplyStore(private val defaults: Settings) {
  fun load(): PopopxAutoReplyConfig {
    val overrides = HashMap<Long, PopopxAutoReplyMode>()
    for (key in defaults.keys) {
      if (!key.startsWith(CHAT_PREFIX)) continue
      val id = key.removePrefix(CHAT_PREFIX).toLongOrNull() ?: continue
      overrides[id] = PopopxAutoReplyMode.parse(defaults.getStringOrNull(key))
    }
    return PopopxAutoReplyConfig(
      mode = PopopxAutoReplyMode.parse(defaults.getStringOrNull(KEY_MODE)),
      whitelist = defaults.getStringOrNull(KEY_WHITELIST).orEmpty()
        .split(',').mapNotNull { it.trim().toLongOrNull() }.toSet(),
      markerEnabled = defaults.getBoolean(KEY_MARKER, true),
      quietEnabled = defaults.getBoolean(KEY_QUIET_ENABLED, false),
      quietStartMinute = defaults.getInt(KEY_QUIET_START, 22 * 60).coerceIn(0, 1_439),
      quietEndMinute = defaults.getInt(KEY_QUIET_END, 8 * 60).coerceIn(0, 1_439),
      dailyCap = defaults.getInt(KEY_CAP, 20).coerceIn(0, 200),
      persona = PopopxAutoReplyPersona.parse(defaults.getStringOrNull(KEY_PERSONA)),
      customPrompt = defaults.getStringOrNull(KEY_PROMPT).orEmpty().take(600),
      guidelines = defaults.getStringOrNull(KEY_GUIDELINES)?.let(::decodeGuidelines) ?: POPOPX_AUTO_REPLY_DEFAULT_GUIDELINES,
      chatOverrides = overrides,
    )
  }

  fun save(config: PopopxAutoReplyConfig) {
    defaults.putString(KEY_MODE, config.mode.storageValue)
    defaults.putString(KEY_WHITELIST, config.whitelist.sorted().joinToString(","))
    defaults.putBoolean(KEY_MARKER, config.markerEnabled)
    defaults.putBoolean(KEY_QUIET_ENABLED, config.quietEnabled)
    defaults.putInt(KEY_QUIET_START, config.quietStartMinute)
    defaults.putInt(KEY_QUIET_END, config.quietEndMinute)
    defaults.putInt(KEY_CAP, config.dailyCap)
    defaults.putString(KEY_PERSONA, config.persona.storageValue)
    defaults.putString(KEY_PROMPT, config.customPrompt)
    defaults.putString(KEY_GUIDELINES, encodeGuidelines(config.guidelines))
    // Per-chat overrides: rewrite the whole subspace so a cleared override leaves no key behind.
    for (key in defaults.keys.toList()) if (key.startsWith(CHAT_PREFIX)) defaults.remove(key)
    for ((id, mode) in config.chatOverrides) defaults.putString(CHAT_PREFIX + id, mode.storageValue)
  }

  /** Yesterday's counters are dropped on write, so the keyspace stays one key. */
  fun sentToday(dayKey: String): Int = defaults.getInt(KEY_SENT_PREFIX + dayKey, 0)

  fun recordSent(dayKey: String) {
    val key = KEY_SENT_PREFIX + dayKey
    defaults.putInt(key, defaults.getInt(key, 0) + 1)
    for (other in defaults.keys.toList()) {
      if (other.startsWith(KEY_SENT_PREFIX) && other != key) defaults.remove(other)
    }
  }

  private fun encodeGuidelines(lines: List<String>): String = lines.joinToString(GUIDELINE_SEPARATOR)

  private fun decodeGuidelines(raw: String): List<String> =
    raw.split(GUIDELINE_SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_GUIDELINES)

  companion object {
    const val MAX_GUIDELINES = 10
    const val MAX_GUIDELINE_CHARS = 200
    private const val GUIDELINE_SEPARATOR = "\u001F"
    private const val KEY_MODE = "popopx.autoreply.mode"
    private const val KEY_WHITELIST = "popopx.autoreply.whitelist"
    private const val KEY_MARKER = "popopx.autoreply.marker"
    private const val KEY_QUIET_ENABLED = "popopx.autoreply.quiet.enabled"
    private const val KEY_QUIET_START = "popopx.autoreply.quiet.start"
    private const val KEY_QUIET_END = "popopx.autoreply.quiet.end"
    private const val KEY_CAP = "popopx.autoreply.cap"
    private const val KEY_PERSONA = "popopx.autoreply.persona"
    private const val KEY_PROMPT = "popopx.autoreply.prompt"
    private const val KEY_GUIDELINES = "popopx.autoreply.guidelines"
    private const val CHAT_PREFIX = "popopx.autoreply.chat."
    private const val KEY_SENT_PREFIX = "popopx.autoreply.sent."
  }
}

/**
 * The live settings singleton the UI observes and the host reads.
 *
 * [config] is Compose-observable so the settings page, the whisper-bar switch and the host all see
 * one value; [update] persists before publishing, so a crash cannot leave the UI claiming a mode the
 * disk never took.
 */
object PopopxAutoReplySettings {
  val store = PopopxAutoReplyStore(settings)

  var config by mutableStateOf(store.load())
    private set

  fun update(block: (PopopxAutoReplyConfig) -> PopopxAutoReplyConfig) {
    val next = block(config)
    store.save(next)
    config = next
  }

  /** Used by the host after a successful auto-send; the count is disk-backed so restarts cannot reset it. */
  fun recordAutoSent(dayKey: String) = store.recordSent(dayKey)

  fun sentToday(dayKey: String): Int = store.sentToday(dayKey)
}
