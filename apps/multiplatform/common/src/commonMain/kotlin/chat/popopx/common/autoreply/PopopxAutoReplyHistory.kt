package chat.popopx.common.autoreply

/** One real conversational turn read from the local session store, oldest-first when batched. */
data class PopopxAutoReplyHistoryLine(
  val text: String,
  /** True when the owner (this device) sent the line: rendered as 我：, else 对方：. */
  val fromOwner: Boolean,
  val atMs: Long,
)

/**
 * The adaptive recent-conversation window the drafter reads per model tier.
 *
 * The light tier (MNN-Pocket-0.3B) drowns in context: it gets at most [POCKET_MAX_LINES] turns,
 * and cross-day stale turns (older than [STALE_AFTER_HOURS]) are capped at [STALE_KEEP_MAX] so a
 * 0.3B model never tries to answer this morning's topic with yesterday's. Bigger on-device models
 * (Qwen3 1.7B/4B, a local Ollama) get up to [LARGE_MAX_LINES] with no decay. Within a tier the
 * window prefers the newest turns first — a fresh 6-hour conversation naturally fills it.
 *
 * History pollution is cleaned before anything is selected: the 「本机助理」 badge is stripped off
 * past auto-sent replies, and a past auto-reply that still reads as machine boilerplate is dropped
 * entirely — the model must not learn the template-speak from its own older drafts.
 */
object PopopxAutoReplyHistory {
  const val POCKET_MAX_LINES = 8
  const val LARGE_MAX_LINES = 16
  const val STALE_AFTER_HOURS = 12
  const val STALE_KEEP_MAX = 2
  const val RECENT_HOURS = 6

  private const val HOUR_MS = 3_600_000L
  private val STALE_AFTER_MS = STALE_AFTER_HOURS * HOUR_MS

  /** Trailing badges past auto-sent replies may carry; the shipped marker is [PopopxAutoReplyText.MARKER]. */
  private val TRAILING_BADGES = listOf(
    "[本机助理·自动应答]",
    "[本机助理]",
    "[本機助理·自動應答]",
    PopopxAutoReplyText.MARKER,
  )

  /** True when [text] ends with an auto-reply badge (i.e. this line was machine-sent). */
  fun hadAutoReplyBadge(text: String): Boolean =
    TRAILING_BADGES.any { text.trimEnd().endsWith(it) }

  /** Strips every trailing auto-reply badge/marker; returns the human-readable text. */
  fun clean(text: String): String {
    var t = text.trim()
    var changed = true
    while (changed) {
      changed = false
      for (badge in TRAILING_BADGES) {
        if (t.endsWith(badge)) {
          t = t.dropLast(badge.length).trimEnd()
          changed = true
        }
      }
    }
    return t
  }

  /**
   * Cleans, filters and windows [lines] for the drafter: chronological order out, at most
   * [POCKET_MAX_LINES] (light) or [LARGE_MAX_LINES] newest turns, and for the light tier at most
   * [STALE_KEEP_MAX] turns older than [STALE_AFTER_HOURS].
   */
  fun prepare(lines: List<PopopxAutoReplyHistoryLine>, light: Boolean, nowMs: Long): List<PopopxAutoReplyHistoryLine> {
    val cleaned = lines.mapNotNull { line ->
      val wasAuto = hadAutoReplyBadge(line.text)
      val text = clean(line.text)
      when {
        text.isEmpty() -> null
        // A machine line that still reads as boilerplate never becomes context again.
        wasAuto && PopopxParrotGuard.isBoilerplate(text) -> null
        else -> line.copy(text = text)
      }
    }.sortedBy { it.atMs }

    val max = if (light) POCKET_MAX_LINES else LARGE_MAX_LINES
    val pickedNewestFirst = ArrayList<PopopxAutoReplyHistoryLine>(max)
    var staleKept = 0
    for (line in cleaned.asReversed()) {
      if (pickedNewestFirst.size >= max) break
      if (light && nowMs - line.atMs > STALE_AFTER_MS) {
        if (staleKept >= STALE_KEEP_MAX) break
        staleKept++
      }
      pickedNewestFirst.add(line)
    }
    return pickedNewestFirst.asReversed()
  }

  /** The `我：` / `对方：` labelled lines the prompt's [近期对话] block carries, oldest first. */
  fun render(lines: List<PopopxAutoReplyHistoryLine>): List<String> =
    lines.map { line -> if (line.fromOwner) "我：${line.text}" else "对方：${line.text}" }
}
