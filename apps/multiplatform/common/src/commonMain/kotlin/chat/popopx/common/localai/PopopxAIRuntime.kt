package chat.popopx.common.localai

import chat.popopx.common.discover.PopopxNodeCommand
import chat.popopx.common.discover.PopopxNodeServiceId
import chat.popopx.common.discover.PopopxSubscriptionEngine
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.settings
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The one facade the app talks to — the Android counterpart of iOS `PopopxAIRuntime`.
 *
 * It owns the router (MNN engine + Mac lane + the policy the engines page writes), the two
 * business entry points (health trends, chat digest) and the OOM lifecycle: a 30-second
 * background timer releases the model, `onTrimMemory` releases it immediately, and panic wipe
 * erases the weights and burns the key.
 *
 * The Mac lane is a DISPATCH, never a return value: [dispatchHealthTrends] forwards one
 * `shadow_cos::briefing` command on the paired node's queue, and the Mac answers later with a
 * conversation card (`deep analysis`). The synchronous completions used by the health card and
 * the digest sheet therefore only ever consult the MNN tier and fall through to the feature's
 * deterministic draft — exactly the iOS split.
 */
object PopopxAIRuntime {
  const val POLICY_KEY = "popopx.localai.policy"

  private const val BACKGROUND_RELEASE_DELAY_MS = 30_000L
  private const val HEALTH_POLISH_MAX_TOKENS = 220
  private const val CHAT_DIGEST_MAX_TOKENS = 320

  val engine: PopopxMnnEngine by lazy { PopopxMnnEngine() }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private var backgroundRelease: Job? = null

  val macNodeLane: PopopxMacNodeLane = object : PopopxMacNodeLane {
    override fun isLive(): Boolean {
      val contactId = PopopxSubscriptionEngine.shared.nodeContactId ?: return false
      val chat = ChatModel.chatsContext.getChat(contactId.toString()) ?: return false
      val direct = chat.chatInfo as? ChatInfo.Direct ?: return false
      return direct.contact.sndReady
    }

    override suspend fun dispatch(payload: String): Boolean {
      val contactId = PopopxSubscriptionEngine.shared.nodeContactId ?: return false
      return PopopxSilentSignalingRouter.shared.sendNodeCommand(payload, contactId)
    }
  }

  val router: PopopxLocalAIRouter by lazy {
    PopopxLocalAIRouter(engines = { listOf(engine) }, macNode = macNodeLane, policy = ::policy)
  }

  // MARK: Policy

  fun policy(): PopopxLocalAIPolicy =
    PopopxLocalAIPolicy.parse(settings.getStringOrNull(POLICY_KEY))

  fun setPolicy(value: PopopxLocalAIPolicy) {
    settings.putString(POLICY_KEY, value.storageValue)
  }

  fun reports(): List<PopopxLocalAIRouteReport> = router.reports()

  // MARK: Synchronous completions (MNN tier only; null → the feature's rules draft stays)

  fun healthTrendsPolish(facts: PopopxHealthTrendFacts, localeTag: String): String? =
    router.complete(PopopxLocalAIPrompts.healthTrends(facts, localeTag), HEALTH_POLISH_MAX_TOKENS)

  fun chatDigest(transcript: String, localeTag: String): String? =
    router.complete(PopopxLocalAIPrompts.chatDigest(transcript, localeTag), CHAT_DIGEST_MAX_TOKENS)

  // MARK: Mac dispatch (the deep-analysis button; answer arrives as a conversation card)

  /**
   * Forwards the deterministic facts to the paired Mac as a `shadow_cos::briefing` command.
   * Returns false — and sends nothing — when no node is paired/sendable or the command would not
   * fit the wire budget. The payload is the facts, not the ledger: the Mac never sees raw days.
   */
  suspend fun dispatchHealthTrends(facts: PopopxHealthTrendFacts): Boolean {
    if (!macNodeLane.isLive()) return false
    val payload = healthTrendsPayload(facts)
    val command = PopopxNodeCommand(PopopxNodeServiceId.ShadowCos, "briefing", payload)
    if (!command.isAcceptedByNode) return false
    return macNodeLane.dispatch(command.signalPayload)
  }

  fun healthTrendsPayload(facts: PopopxHealthTrendFacts): String {
    val json: JsonObject = buildJsonObject {
      put("kind", "health_trends")
      put("windowDays", facts.windowDays)
      put("sampledDays", facts.sampledDays)
      facts.avgSteps?.let { put("avgSteps", it) }
      facts.stepsDeltaPct?.let { put("stepsDeltaPct", it) }
      facts.avgSleepMinutes?.let { put("avgSleepMinutes", it) }
      facts.sleepDeltaPct?.let { put("sleepDeltaPct", it) }
      facts.avgRestingHrBpm?.let { put("avgRestingHrBpm", it) }
      facts.hrDeltaPct?.let { put("hrDeltaPct", it) }
      put("latestDate", facts.latestDate)
    }
    return json.toString()
  }

  // MARK: OOM lifecycle

  /** Called from the app-level ON_STOP: the weights stay warm for 30 s, then go. */
  fun onAppBackgrounded() {
    backgroundRelease?.cancel()
    backgroundRelease = scope.launch {
      delay(BACKGROUND_RELEASE_DELAY_MS)
      engine.release()
    }
  }

  fun onAppForegrounded() {
    backgroundRelease?.cancel()
    backgroundRelease = null
  }

  /** `Application.onTrimMemory` — the OS is under pressure now, not in 30 seconds. */
  fun onTrimMemory() {
    backgroundRelease?.cancel()
    backgroundRelease = null
    engine.release()
  }

  /** The panic wipe: erase sealed weights, working copy, manifest — and burn the key. */
  fun purge() {
    engine.release()
    PopopxMnnModels.purge()
  }
}
