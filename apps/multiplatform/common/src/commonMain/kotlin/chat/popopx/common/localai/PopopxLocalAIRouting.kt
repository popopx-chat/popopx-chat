package chat.popopx.common.localai

/**
 * The three tiers this build routes between, and the one parity rule that shapes the enum:
 * iOS has a fourth tier (Apple FoundationModels) at rank 1. Android has no equivalent, so rank 1
 * is deliberately VACANT rather than renumbering — the policy strings, the stored
 * `preferred:<tier>` values and the engines page all keep the same numbers on both platforms,
 * which means a policy synced or compared across builds cannot silently mean a different tier.
 *
 * [MacNode] is a DISPATCH lane, not an in-process text engine: a request is forwarded over the
 * paired node's encrypted queue and the answer arrives later as a conversation item. Synchronous
 * completions (health polish, chat digests) therefore start at [MnnOnDevice]; the Mac tier only
 * participates through [PopopxLocalAIRouter.reports] and explicit dispatch buttons.
 */
enum class PopopxLocalAITier(val rank: Int, val storageValue: String) {
  MacNode(0, "mac_node"),
  MnnOnDevice(2, "mnn_on_device"),
  RulesFallback(3, "rules_fallback"),
  ;

  companion object {
    fun fromStorageValue(value: String): PopopxLocalAITier? = entries.firstOrNull { it.storageValue == value }
  }
}

/**
 * The user's choice on the engines page (`popopx.localai.policy` — same settings key as iOS, so
 * the two pages describe the same promise).
 *
 * [Auto] tries every model tier in rank order; [Preferred] raises the floor: a pinned tier and
 * everything below it. Pinning MNN does NOT fall back to the Mac lane — the Mac lane is a
 * dispatch the user triggers explicitly, and a silent forward of text the user only asked to run
 * on-device would be a privacy surprise, not a graceful degradation (iOS pins the identical rule
 * for its Apple tier: `pinned mnn never falls back`).
 */
sealed interface PopopxLocalAIPolicy {
  data object Auto : PopopxLocalAIPolicy
  data class Preferred(val tier: PopopxLocalAITier) : PopopxLocalAIPolicy

  val storageValue: String
    get() = when (this) {
      Auto -> "auto"
      is Preferred -> "preferred:${tier.storageValue}"
    }

  /** The lowest rank a completion may use. Apple's vacant rank 1 collapses onto MNN for both auto and a Mac preference. */
  val startRank: Int
    get() = when (this) {
      Auto -> PopopxLocalAITier.MnnOnDevice.rank
      is Preferred -> when (tier) {
        PopopxLocalAITier.MacNode -> PopopxLocalAITier.MnnOnDevice.rank
        else -> tier.rank
      }
    }

  companion object {
    fun parse(value: String?): PopopxLocalAIPolicy {
      val trimmed = value?.trim().orEmpty()
      if (trimmed == "auto") return Auto
      if (trimmed.startsWith("preferred:")) {
        PopopxLocalAITier.fromStorageValue(trimmed.removePrefix("preferred:"))?.let { return Preferred(it) }
      }
      return Auto
    }
  }
}

/** Typed reasons, mapped to localized copy by the engines page; never shown raw. */
enum class PopopxLocalAIUnavailableReason {
  /** The native bridge is not compiled into this APK. */
  DORMANT_BRIDGE,

  /** The bridge is present but no signed-and-verified model is installed. */
  NO_MODEL,

  /** This device's RAM cannot carry the installed weights (the OOM circuit breaker). */
  LOW_MEMORY,

  /** The decrypted working copy failed to load into the runtime. */
  LOAD_FAILED,
}

sealed interface PopopxLocalAIEngineState {
  data class Ready(val note: String? = null) : PopopxLocalAIEngineState
  data class Unavailable(val reason: PopopxLocalAIUnavailableReason) : PopopxLocalAIEngineState
}

/**
 * The in-process half of the ladder. Deliberately synchronous: every caller is already on a
 * worker coroutine (the download/health/summary lanes), and `null` is the single failure answer —
 * there is no exception path out of an engine, so a broken runtime degrades to the caller's
 * deterministic draft instead of an error dialog (the same fail-closed rule the copilot engines
 * follow with [chat.popopx.common.copilot.PopopxEcoEnvelope.EMPTY]).
 */
interface PopopxLocalTextEngine {
  val tier: PopopxLocalAITier
  fun state(): PopopxLocalAIEngineState
  fun complete(prompt: String, maxTokens: Int = 256): String?
}

/** One row of the engines page. `state` is re-read per call; nothing here caches readiness. */
data class PopopxLocalAIRouteReport(
  val tier: PopopxLocalAITier,
  val state: PopopxLocalAIEngineState,
  val selected: Boolean,
)

/**
 * The MAC tier's live facts. Instantiated by the runtime over [chat.popopx.common.signal]
 * + [chat.popopx.common.discover.PopopxSubscriptionEngine]; replaced by fakes in tests.
 */
interface PopopxMacNodeLane {
  /** True when a node contact is paired AND its send queue is actually working (`sndReady`). */
  fun isLive(): Boolean

  /** Fire-and-forward: the answer arrives later as a conversation item, never as a return value. */
  suspend fun dispatch(payload: String): Boolean
}

/**
 * Rank-ordered completion: the first engine whose rank is at or above the policy floor, is ready,
 * and returns a non-blank sentence wins. `null` means "no model tier answered" and every caller
 * falls back to its own deterministic draft — which is also the whole implementation of the
 * [PopopxLocalAITier.RulesFallback] tier: the rules are feature-owned (health thresholds, the
 * extractive digest), because a generic prompt has no deterministic answer while a health brief
 * does.
 */
class PopopxLocalAIRouter(
  private val engines: () -> List<PopopxLocalTextEngine>,
  private val macNode: PopopxMacNodeLane,
  private val policy: () -> PopopxLocalAIPolicy,
) {
  /**
   * Every answer crosses [PopopxThinkingStrip] first, so a rung whose visible body is only
   * reasoning (a leaked Qwen3 thinking block or a bare meta-analysis draft) degrades the walk
   * instead of handing its thoughts to a caller — and, through auto-reply, to a contact.
   */
  fun complete(prompt: String, maxTokens: Int = 256): String? {
    if (prompt.isBlank()) return null
    val floor = policy().startRank
    for (engine in engines().sortedBy { it.tier.rank }) {
      if (engine.tier.rank < floor) continue
      if (engine.state() !is PopopxLocalAIEngineState.Ready) continue
      val raw = engine.complete(prompt, maxTokens) ?: continue
      val answer = PopopxThinkingStrip.clean(raw) ?: continue
      return answer
    }
    return null
  }

  fun reports(): List<PopopxLocalAIRouteReport> {
    val selected = policy()
    val macState = if (macNode.isLive()) {
      PopopxLocalAIEngineState.Ready()
    } else {
      PopopxLocalAIEngineState.Unavailable(PopopxLocalAIUnavailableReason.NO_MODEL)
    }
    val rows = mutableListOf(
      PopopxLocalAIRouteReport(
        tier = PopopxLocalAITier.MacNode,
        state = macState,
        selected = selected == PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.MacNode),
      ),
    )
    for (engine in engines().sortedBy { it.tier.rank }) {
      rows += PopopxLocalAIRouteReport(
        tier = engine.tier,
        state = engine.state(),
        selected = selected == PopopxLocalAIPolicy.Preferred(engine.tier),
      )
    }
    // The rules tier always answers by construction — it has no state to fail.
    if (rows.none { it.tier == PopopxLocalAITier.RulesFallback }) {
      rows += PopopxLocalAIRouteReport(
        tier = PopopxLocalAITier.RulesFallback,
        state = PopopxLocalAIEngineState.Ready(),
        selected = selected == PopopxLocalAIPolicy.Preferred(PopopxLocalAITier.RulesFallback),
      )
    }
    return rows
  }
}
