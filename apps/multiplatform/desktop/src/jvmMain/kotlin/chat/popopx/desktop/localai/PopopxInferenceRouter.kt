package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxDigestWindow
import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.localai.PopopxLocalAiGlue
import chat.popopx.common.localai.PopopxLocalAiPrompts
import chat.popopx.common.localai.PopopxLocalAiResult
import chat.popopx.common.localai.PopopxLocalAiRoute
import chat.popopx.common.localai.PopopxLocalAiRouteKind
import chat.popopx.common.localai.PopopxLocalAiSanitizer
import chat.popopx.common.localai.PopopxLocalModelCatalog
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.MR
import chat.popopx.res.desktop_ai_no_messages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections

/** What the settings page shows about engines, without loading any weights. */
data class PopopxLocalAiStatus(
  val ollama: PopopxOllamaProbe.Status,
  val mnnLibraryError: String?,
  val installedModels: List<String>,
)

/**
 * The routing rule, in one place: external Ollama when it answers, the smallest installed built-in
 * model next, and deterministic extraction last. The route is carried back to the UI, which names
 * the engine that actually answered — the user is never told a model ran when one did not.
 *
 * Mac Node deliberately has no seat here: its console has no documented text-generation API, and a
 * probe that reported "available" would be a promise this router could not keep. Its status is
 * displayed by the Discover card that already exists.
 */
class PopopxInferenceRouter(
  private val installer: PopopxModelInstaller,
  private val ollama: PopopxOllamaProbe = PopopxOllamaProbe(),
  private val mnn: PopopxMnnEngine = PopopxMnnEngine(),
) : PopopxLocalAiGlue {
  private val verifiedThisSession: MutableSet<String> = Collections.synchronizedSet(HashSet())

  override suspend fun summarizeChat(window: PopopxDigestWindow, chinese: Boolean): PopopxLocalAiResult =
    withContext(Dispatchers.IO) {
      val prompt = PopopxLocalAiPrompts.chatDigest(window, chinese)
      route(prompt, window.truncated) { extractiveChat(window) }
    }

  override suspend fun analyzeHealth(brief: String, metrics: PopopxHealthSnapshot, chinese: Boolean): PopopxLocalAiResult =
    withContext(Dispatchers.IO) {
      val prompt = PopopxLocalAiPrompts.healthDeepAnalysis(brief, metrics, chinese)
      route(prompt, false) {
        PopopxLocalAiResult(brief, PopopxLocalAiRoute(PopopxLocalAiRouteKind.Extractive, "extractive"))
      }
    }

  fun status(): PopopxLocalAiStatus = PopopxLocalAiStatus(
    ollama = ollama.probe(),
    mnnLibraryError = PopopxMnnJni.error,
    installedModels = PopopxLocalModelCatalog.all.filter { installer.isInstalled(it) }.map { it.id },
  )

  /**
   * One bounded completion for the on-device auto-reply drafter: both tiers are the user's own
   * machine (loopback Ollama, then installed MNN weights), and a blank answer from either counts
   * as "no model spoke" so the drafter uses its templates. Blocking by contract — the host calls
   * this from its IO worker.
   *
   * The Qwen3 guard wraps every attempt: the request carries `/no_think` and a response that
   * cleans down to nothing (a pure thinking block) is the same as no answer at all.
   */
  fun complete(prompt: String, maxTokens: Int = 320): String? {
    if (prompt.isBlank()) return null
    val request = PopopxLocalAiSanitizer.noThinkPrompt(prompt)
    val external = ollama.probe()
    if (external.running && external.models.isNotEmpty()) {
      val model = chooseOllamaModel(external.models)
      val text = PopopxLocalAiSanitizer.usableAnswer(
        runCatching { kotlinx.coroutines.runBlocking { ollama.generate(model, request, maxTokens) } }.getOrNull(),
      )
      if (text != null) return text
    }
    for (model in PopopxLocalModelCatalog.all) {
      if (!installer.isInstalled(model)) continue
      if (model.id !in verifiedThisSession) {
        if (!installer.verify(model)) continue
        verifiedThisSession.add(model.id)
      }
      if (!mnn.load(model.id, installer.dir(model))) continue
      val text = PopopxLocalAiSanitizer.usableAnswer(mnn.generate(request, maxTokens))
      if (text != null) return text
    }
    return null
  }

  private fun route(
    prompt: String,
    truncated: Boolean,
    fallback: () -> PopopxLocalAiResult,
  ): PopopxLocalAiResult {
    val request = PopopxLocalAiSanitizer.noThinkPrompt(prompt)
    val external = ollama.probe()
    if (external.running && external.models.isNotEmpty()) {
      val model = chooseOllamaModel(external.models)
      val text = PopopxLocalAiSanitizer.usableAnswer(
        runCatching { kotlinx.coroutines.runBlocking { ollama.generate(model, request) } }.getOrNull(),
      )
      if (text != null) {
        return PopopxLocalAiResult(text, PopopxLocalAiRoute(PopopxLocalAiRouteKind.Ollama, model), truncated)
      }
    }
    for (model in PopopxLocalModelCatalog.all) {
      if (!installer.isInstalled(model)) continue
      if (model.id !in verifiedThisSession) {
        if (!installer.verify(model)) continue
        verifiedThisSession.add(model.id)
      }
      if (!mnn.load(model.id, installer.dir(model))) continue
      val text = PopopxLocalAiSanitizer.usableAnswer(mnn.generate(request))
      if (text != null) {
        return PopopxLocalAiResult(text, PopopxLocalAiRoute(PopopxLocalAiRouteKind.Builtin, model.displayName), truncated)
      }
    }
    return fallback()
  }

  /** Prefer the model whose name looks smallest when several are installed; otherwise the first. */
  private fun chooseOllamaModel(models: List<String>): String =
    models.firstOrNull { it.contains("qwen", ignoreCase = true) } ?: models.first()

  private fun extractiveChat(window: PopopxDigestWindow): PopopxLocalAiResult {
    val lines = window.messages.takeLast(8).map { "• " + it.replace(Regex("\\s+"), " ").take(160) }
    val text = if (lines.isEmpty()) {
      generalGetString(MR.strings.desktop_ai_no_messages)
    } else {
      lines.joinToString("\n")
    }
    return PopopxLocalAiResult(text, PopopxLocalAiRoute(PopopxLocalAiRouteKind.Extractive, "extractive"), window.truncated)
  }
}
