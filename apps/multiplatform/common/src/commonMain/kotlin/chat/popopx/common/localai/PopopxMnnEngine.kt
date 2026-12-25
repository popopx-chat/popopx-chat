package chat.popopx.common.localai

/**
 * The native half of the MNN tier: one small interface over the JNI shim in
 * `common/src/commonMain/cpp/android/mnn/popopx_mnn_jni.cpp` (Android) or a dormant stub
 * (desktop), so every routing/memory/UI decision above it is testable without a device.
 *
 * [available] is the *shipped* fact — whether this APK carries `libpopopx-mnn.so` at all. The
 * library is gitignored and built by `scripts/android/build-mnn-android.sh`; an APK built without
 * running that script is a rules-only build and says so through [PopopxLocalAIUnavailableReason.DORMANT_BRIDGE]
 * instead of failing to start (the Needle/cactus precedent).
 */
interface PopopxMnnNativeBridge {
  val available: Boolean

  /** Loads the LLM from [modelDirectory] (MNN 3.6.2 LlmConfig: trailing slash + tokenizer merge). False on any native refusal. */
  fun load(modelDirectory: String): Boolean

  /** One completion; null on generation failure. Must not throw. */
  fun generate(prompt: String, maxTokens: Int): String?

  /** Drops the KV cache between turns; the weights stay mapped. */
  fun reset()

  /** Frees the runtime and unmaps the weights. */
  fun release()
}

expect fun popopxMnnNativeBridge(): PopopxMnnNativeBridge

/**
 * The on-device tier as the router sees it. Two deliberate behavioural choices:
 *
 *  1. **state() is cheap and honest about what it checked.** It reports [PopopxLocalAIEngineState.Ready]
 *     when a verified model is installed and the memory circuit breaker allows it — i.e. "this
 *     tier can serve" — without decrypting gigabytes from a UI read. The actual load happens on
 *     the first [complete], under a single-flight lock; a load that failed makes state() report
 *     [PopopxLocalAIUnavailableReason.LOAD_FAILED] until the model is reinstalled, so the page
 *     stops promising a tier that already proved broken (no retry-forever loop).
 *  2. **Load failures degrade, never throw.** Every caller already holds a deterministic draft
 *     (health rules, extractive digest); a null from here is the router's signal to keep it.
 *
 * The working directory discipline mirrors iOS: exactly one decrypted copy exists while a model
 * is loaded, [release] erases it, and the runtime's 30-second background timer calls [release].
 */
class PopopxMnnEngine(
  private val manager: PopopxMnnModelManager = PopopxMnnModels.manager,
  private val bridge: PopopxMnnNativeBridge = popopxMnnNativeBridge(),
  private val memory: () -> PopopxMemorySnapshot = ::popopxMemorySnapshot,
  /** 1.7B first: it is the default recommendation; a user who installed only 4B still gets 4B. */
  private val preferredModelIds: List<String> = listOf("qwen3-1.7b-4bit", "qwen3-4b-4bit"),
) : PopopxLocalTextEngine {
  override val tier: PopopxLocalAITier = PopopxLocalAITier.MnnOnDevice

  private val lock = Any()
  private var loadedModelId: String? = null
  private var failedFor: Pair<String, Long>? = null

  private fun selectedModel(): PopopxMnnInstalledModel? {
    val installed = manager.installed()
    for (id in preferredModelIds) installed[id]?.let { return it }
    return installed.values.firstOrNull()
  }

  /** The installed model [complete] would load right now — same preference order, same fallback.
   *  The auto-reply drafter reads this to know whether the light tier is the one generating. */
  fun activeModelId(): String? = selectedModel()?.id

  override fun state(): PopopxLocalAIEngineState {
    if (!bridge.available) {
      return PopopxLocalAIEngineState.Unavailable(PopopxLocalAIUnavailableReason.DORMANT_BRIDGE)
    }
    val model = selectedModel()
      ?: return PopopxLocalAIEngineState.Unavailable(PopopxLocalAIUnavailableReason.NO_MODEL)
    if (failedFor == (model.id to model.sealedAtMs)) {
      return PopopxLocalAIEngineState.Unavailable(PopopxLocalAIUnavailableReason.LOAD_FAILED)
    }
    if (!PopopxMnnMemory.allowsLoad(model.totalBytes, memory())) {
      return PopopxLocalAIEngineState.Unavailable(PopopxLocalAIUnavailableReason.LOW_MEMORY)
    }
    return PopopxLocalAIEngineState.Ready(loadedModelId?.takeIf { it == model.id })
  }

  override fun complete(prompt: String, maxTokens: Int): String? {
    if (prompt.isBlank()) return null
    if (!bridge.available) return null
    val model = selectedModel() ?: return null
    if (failedFor == (model.id to model.sealedAtMs)) return null
    if (!PopopxMnnMemory.allowsLoad(model.totalBytes, memory())) return null
    synchronized(lock) {
      if (loadedModelId != model.id) {
        releaseLocked()
        val loaded = try {
          val work = manager.prepareWorkingDirectory(model.id)
          bridge.load(work.absolutePath)
        } catch (e: Exception) {
          false
        }
        if (!loaded) {
          bridge.release()
          manager.releaseWorkingDirectory()
          failedFor = model.id to model.sealedAtMs
          return null
        }
        loadedModelId = model.id
      }
      val answer = bridge.generate(prompt, maxTokens)?.trim()
      if (!answer.isNullOrEmpty()) return answer
      // A failed generation may still leave a poisoned KV cache; clear it before the next call.
      bridge.reset()
      return null
    }
  }

  /** Between turns: keep weights, drop the KV cache. */
  fun resetConversation() {
    synchronized(lock) { if (loadedModelId != null) bridge.reset() }
  }

  /** The 30-second background timer and the memory reclaimers call this. Idempotent. */
  fun release() {
    synchronized(lock) { releaseLocked() }
  }

  private fun releaseLocked() {
    if (loadedModelId == null && !manager.hasWorkingDirectory) return
    bridge.release()
    manager.releaseWorkingDirectory()
    loadedModelId = null
  }
}
