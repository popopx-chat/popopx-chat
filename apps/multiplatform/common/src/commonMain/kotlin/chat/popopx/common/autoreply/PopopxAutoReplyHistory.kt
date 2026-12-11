package chat.popopx.common.autoreply

import chat.popopx.common.localai.PopopxMnnCatalog
import chat.popopx.common.model.ChatPagination
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.MsgContent
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.chatModel

/** One real chat turn read from the local DB for the prompt's [近期对话] block. Direction is
 *  reduced to whose voice it is; the timestamp stays so the windowing can decay stale turns. */
data class PopopxAutoReplyHistoryTurn(
  val text: String,
  val fromOwner: Boolean,
  val timestampMs: Long,
  /** True when the stored text carries the auto-reply badge — machine speech, not the owner's. */
  val autoReply: Boolean = false,
)

/**
 * The controlled history window: how much of the real conversation the prompt may carry, sized by
 * the generating model's capacity, and what must never be carried.
 *
 * The 2026-12-11 iOS device report: MNN-Pocket-0.3B, answering two turns after the peer proposed a
 * plan, lost the appointment — it had never seen the earlier turns. The window below is the
 * capacity-adaptive fix; [PopopxParrotGuard] and the prompt bans are the speech half.
 *
 * Rules, applied in this order:
 *  1. Real text only, sanitized ([sanitizeText]), time-ascending. A turn that merely re-arrives as
 *     the message being answered ([forPrompt]'s `newestPeerText`) is dropped — it rides in its own
 *     `[最新消息]` block, never twice under `[近期对话]`.
 *  2. A stored auto-reply that already contains assistant boilerplate is skipped entirely: a small
 *     model imitates its own old errors more readily than it imitates the peer.
 *  3. Window size: pocket reads the last [POCKET_MAX_TURNS] turns, every other model the last
 *     [LARGE_MAX_TURNS]. The brief's 「最近 6 小时内的连续对话优先」 needs no separate cut — taking
 *     the newest turns already keeps the 6-hour band; the one decay applied is rule 4.
 *  4. Pocket time decay: of the window, turns older than [STALE_AFTER_MS] keep only the newest
 *     [STALE_KEEP] — a cross-day thread is at most a hint, never the topic.
 */
object PopopxAutoReplyHistory {
  const val POCKET_MAX_TURNS = 8
  const val LARGE_MAX_TURNS = 16
  const val STALE_AFTER_MS = 12L * 60 * 60 * 1000
  const val STALE_KEEP = 2

  private val TRAILING_BADGES = listOf(
    "[本机助理·自动应答]",
    "【本机助理·自动应答】",
    PopopxAutoReplyText.MARKER, // 「——本机助理」, what the app itself appends
  )

  fun windowFor(activeModelId: String?): Int =
    if (activeModelId == PopopxMnnCatalog.POCKET_MODEL_ID) POCKET_MAX_TURNS else LARGE_MAX_TURNS

  /** Strips trailing assistant badge(s), repeatedly (an old reply may have been re-marked);
   *  everything else is the user's own words and stays verbatim. */
  fun sanitizeText(raw: String): String {
    var text = raw.trim()
    var stripped = true
    while (stripped) {
      stripped = false
      for (badge in TRAILING_BADGES) {
        if (text.endsWith(badge)) {
          text = text.removeSuffix(badge).trimEnd()
          stripped = true
        }
      }
    }
    return text
  }

  /** The turns the prompt may carry, newest last. [raw] may arrive in any order. */
  fun forPrompt(
    raw: List<PopopxAutoReplyHistoryTurn>,
    activeModelId: String?,
    nowMs: Long,
    newestPeerText: String? = null,
  ): List<PopopxAutoReplyHistoryTurn> {
    val cleaned = raw.mapNotNull { turn ->
      val text = sanitizeText(turn.text)
      if (text.isEmpty()) return@mapNotNull null
      if (turn.autoReply && PopopxParrotGuard.isBoilerplate(text)) return@mapNotNull null
      turn.copy(text = text)
    }.sortedBy { it.timestampMs }
    val deduped = cleaned.lastOrNull()?.let { last ->
      if (newestPeerText != null && !last.fromOwner && last.text == newestPeerText.trim()) cleaned.dropLast(1) else cleaned
    } ?: cleaned
    val window = deduped.takeLast(windowFor(activeModelId))
    if (activeModelId != PopopxMnnCatalog.POCKET_MODEL_ID) return window
    val cutoff = nowMs - STALE_AFTER_MS
    val fresh = window.filter { it.timestampMs >= cutoff }
    val stale = window.filter { it.timestampMs < cutoff }.takeLast(STALE_KEEP)
    return (fresh + stale).sortedBy { it.timestampMs }
  }
}

/**
 * Production history seam: the newest real text turns of the direct chat, read through the
 * in-process controller from the local database only — nothing leaves the device and nothing is
 * decrypted anywhere else. Any read failure degrades to "no history": a draft must still be
 * produced without it, history is an enhancement, not a precondition.
 */
suspend fun popopxAutoReplyLoadHistory(input: PopopxAutoReplyIncoming): List<PopopxAutoReplyHistoryTurn> {
  // chatKey is "rhId:chatId" when the item arrives on an app-level rh lane, plain chatId otherwise.
  val rhId = if (':' in input.chatKey) input.chatKey.substringBefore(':').toLongOrNull() else null
  return try {
    val (chat, _) = chatModel.controller.apiGetChat(
      rhId,
      ChatType.Direct,
      input.contactId,
      null,
      null,
      ChatPagination.Last(PopopxAutoReplyHistory.LARGE_MAX_TURNS),
      "",
    ) ?: return emptyList()
    chat.chatItems.mapNotNull { item ->
      val fromOwner = when (item.chatDir) {
        is CIDirection.DirectSnd -> true
        is CIDirection.DirectRcv -> false
        else -> return@mapNotNull null // group/channel/local turns never ride the direct frame
      }
      if (item.meta.itemDeleted != null) return@mapNotNull null
      val text = (item.content.msgContent as? MsgContent.MCText)?.text ?: return@mapNotNull null
      if (text.isBlank()) return@mapNotNull null
      PopopxAutoReplyHistoryTurn(
        text = text,
        fromOwner = fromOwner,
        timestampMs = item.meta.itemTs.toEpochMilliseconds(),
        autoReply = PopopxAutoReplyText.hasMarker(text),
      )
    }
  } catch (e: Exception) {
    Log.e(TAG, "auto-reply history read failed: ${e.message}")
    emptyList()
  }
}
