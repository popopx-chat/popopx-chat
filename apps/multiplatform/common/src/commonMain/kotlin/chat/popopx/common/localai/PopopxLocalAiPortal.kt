package chat.popopx.common.localai

import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.MR
import chat.popopx.res.desktop_ai_no_messages

/** Which engine answered a local-AI turn, and the model name when there was one. */
enum class PopopxLocalAiRouteKind { Ollama, Builtin, Extractive }

data class PopopxLocalAiRoute(val kind: PopopxLocalAiRouteKind, val label: String)

data class PopopxLocalAiResult(
  val text: String,
  val route: PopopxLocalAiRoute,
  /** True when the prompt window had to drop older messages before the model saw it. */
  val truncated: Boolean = false,
)

/**
 * What a platform hands over so shared screens can offer local-AI actions.
 *
 * Installed rather than `expect`ed, for the same reason [chat.popopx.common.copilot.PopopxEcoGlue]
 * is: the engine stack is JVM-only native code with a download ledger, and stubbing it into every
 * platform that does not have it would exist only to compile. A platform that installs nothing gets
 * no menu entry and no dialog — which is the correct behaviour on Android, where this router is
 * not part of this round.
 */
interface PopopxLocalAiGlue {
  /** Summarize one bounded window; the implementation picks Ollama, the built-in model or extraction. */
  suspend fun summarizeChat(window: PopopxDigestWindow, chinese: Boolean): PopopxLocalAiResult

  /** Deepen a health brief that arrived from the phone; falls back to the brief itself. */
  suspend fun analyzeHealth(brief: String, metrics: PopopxHealthSnapshot, chinese: Boolean): PopopxLocalAiResult
}

/** The registry shared screens call. Never throws: every failure falls back to local extraction. */
object PopopxLocalAiPortal {
  @Volatile private var glue: PopopxLocalAiGlue? = null

  fun install(value: PopopxLocalAiGlue) {
    glue = value
  }

  val available: Boolean get() = glue != null

  suspend fun summarizeChat(window: PopopxDigestWindow, chinese: Boolean): PopopxLocalAiResult {
    val installed = glue ?: return extractiveChat(window)
    return runCatching { installed.summarizeChat(window, chinese) }
      .getOrElse { extractiveChat(window) }
  }

  suspend fun analyzeHealth(brief: String, metrics: PopopxHealthSnapshot, chinese: Boolean): PopopxLocalAiResult {
    val installed = glue ?: return extractiveHealth(brief)
    return runCatching { installed.analyzeHealth(brief, metrics, chinese) }
      .getOrElse { extractiveHealth(brief) }
  }

  private fun extractiveChat(window: PopopxDigestWindow): PopopxLocalAiResult {
    val lines = window.messages.takeLast(EXTRACTIVE_LINES).map { message ->
      "• " + message.replace(Regex("\\s+"), " ").take(EXTRACTIVE_LINE_CHARS)
    }
    val text = if (lines.isEmpty()) {
      generalGetString(MR.strings.desktop_ai_no_messages)
    } else {
      lines.joinToString("\n")
    }
    return PopopxLocalAiResult(text, PopopxLocalAiRoute(PopopxLocalAiRouteKind.Extractive, "extractive"), window.truncated)
  }

  private fun extractiveHealth(brief: String): PopopxLocalAiResult =
    PopopxLocalAiResult(brief, PopopxLocalAiRoute(PopopxLocalAiRouteKind.Extractive, "extractive"))

  private const val EXTRACTIVE_LINES = 8
  private const val EXTRACTIVE_LINE_CHARS = 160
}
