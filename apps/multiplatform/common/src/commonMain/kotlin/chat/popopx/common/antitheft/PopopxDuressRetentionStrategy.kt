package chat.popopx.common.antitheft

import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What kind of account is handed over after the wipe (port of `PopopxDuressRetentionStrategy`,
 * `PopopxDuressAuthManager.swift:80-170`).
 *
 * The owner picks it on the settings page with the segmented control, persisted as JSON (it carries
 * associated values, so a raw string is not enough); **the duress flow reads it exactly once** (step A of
 * the manager's `submit`), and from then on only that in-memory copy is used, because the wipe clears this
 * key along with every trace of the whole module.
 *
 * Default [EmptyProfile]: a freshly installed empty app explains itself without any fabricated content,
 * while three contacts that appeared out of nothing are something that **needs to be explained**. The other
 * two take effect only if the owner explicitly chose them.
 *
 * The copy attached to each case on iOS stays out of this type: like the setup-error kinds, the UI maps
 * cases to moko strings, so the sealed class stays pure and desktop-testable.
 */
sealed class PopopxDuressRetentionStrategy {
  /**
   * Keep one chosen existing anonymous identity: physically delete every other identity and Cabin mapping,
   * switch to [profileId] (`User.userId`, Int64). [displayName] is only a snapshot for people to read — the
   * real criterion is always the id.
   */
  data class RetainExistingProfile(val profileId: Long, val displayName: String) :
    PopopxDuressRetentionStrategy()

  /**
   * Simulated smokescreen account: a random lifelike nickname + 2–3 fake contacts + harmless conversation
   * inside the past 24 hours. Absent on Android (no generator is ported); selecting it falls back to a
   * documented, honestly-labelled behaviour in the wipe, never a pretend one.
   */
  object SimulatedDecoy : PopopxDuressRetentionStrategy()

  /** Brand-new blank account: one new profile only, zero contacts, zero messages, like a fresh install. */
  object EmptyProfile : PopopxDuressRetentionStrategy()

  companion object {
    /** The index order of the segmented control is the definition of `segmentIndex`. */
    const val SEGMENT_COUNT: Int = 3

    val defaultValue: PopopxDuressRetentionStrategy = EmptyProfile

    /**
     * The index the segmented control taps back. **Out of range always falls back to the default**, no crash
     * and no guessing: picking the wrong segment means handing over an account that does not look like the
     * owner's after the data was wiped.
     */
    fun fromSegmentIndex(index: Int): PopopxDuressRetentionStrategy = when (index) {
      0 -> RetainExistingProfile(profileId = 0L, displayName = "")
      1 -> SimulatedDecoy
      else -> EmptyProfile
    }

    /**
     * Reads the owner's preset back. **If it cannot be decoded, fall back to the default**: this data only
     * affects "what account is handed over after the wipe", and rebuilding with a guessed strategy is worse
     * than using the default; the default (blank account) happens to be the one least likely to produce
     * anything extra.
     */
    fun load(defaults: Settings = settings): PopopxDuressRetentionStrategy {
      val raw = PopopxAntiTheftState.retentionStrategyRaw(defaults) ?: return defaultValue
      return try {
        json.decodeFromString(RetentionDto.serializer(), raw).toStrategy()
      } catch (_: Exception) {
        defaultValue
      }
    }

    private val json = Json { encodeDefaults = true }
  }

  val segmentIndex: Int
    get() = when (this) {
      is RetainExistingProfile -> 0
      SimulatedDecoy -> 1
      EmptyProfile -> 2
    }

  val isRetainExisting: Boolean
    get() = this is RetainExistingProfile

  /** The identity id to be picked in the keep strategy; the other two have no such concept. */
  val retainedProfileId: Long?
    get() = (this as? RetainExistingProfile)?.profileId

  /**
   * Writes to disk. On encoding failure the **key is deleted** rather than keeping the old value: keeping it
   * means the interface shows A while the wipe runs B. Once deleted, [load] returns to the default, which
   * matches the interface's "never chosen" behaviour.
   */
  fun store(defaults: Settings = settings) {
    val encoded = try {
      json.encodeToString(RetentionDto.serializer(), toDto())
    } catch (_: Exception) {
      null
    }
    if (encoded == null) {
      defaults.remove(PopopxAntiTheftState.KEY_RETENTION_STRATEGY)
    } else {
      PopopxAntiTheftState.setRetentionStrategyRaw(encoded, defaults)
    }
  }

  // The wire shape is this module's own (the iOS Codable enum's shape is Swift-synthesised and not a
  // contract two platforms share — the key is, the JSON layout is not).

  @Serializable
  private data class RetentionDto(
    val mode: String,
    val profileId: Long? = null,
    val displayName: String? = null,
  ) {
    fun toStrategy(): PopopxDuressRetentionStrategy = when (mode) {
      "retain" -> RetainExistingProfile(profileId = profileId ?: 0L, displayName = displayName ?: "")
      "decoy" -> SimulatedDecoy
      else -> EmptyProfile
    }
  }

  private fun toDto(): RetentionDto = when (this) {
    is RetainExistingProfile -> RetentionDto(mode = "retain", profileId = profileId, displayName = displayName)
    SimulatedDecoy -> RetentionDto(mode = "decoy")
    EmptyProfile -> RetentionDto(mode = "empty")
  }
}
