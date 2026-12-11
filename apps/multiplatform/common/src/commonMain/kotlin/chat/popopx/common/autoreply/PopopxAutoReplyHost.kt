package chat.popopx.common.autoreply

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.copilot.PopopxEcoDirectChatState
import chat.popopx.common.copilot.popopxEcoDeliverDirect
import chat.popopx.common.copilot.popopxEcoDirectChatState
import chat.popopx.common.copilot.popopxNowMinutesPastMidnight
import chat.popopx.common.copilot.popopxToday
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.MsgContent
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.views.helpers.withBGApi
import kotlinx.datetime.Clock

/** A drafted reply waiting in one chat's whisper bar; the user sends or dismisses it. */
data class PopopxAutoReplyDraft(
  val chatKey: String,
  val contactId: Long,
  val text: String,
  val createdAtMs: Long,
)

/**
 * Pending drafts by chat key — Compose-observable, one per chat (a newer draft replaces an older).
 * Only the whisper bar reads it; only the host writes it; dismissing is the bar's 忽略.
 */
object PopopxAutoReplyInbox {
  var drafts by mutableStateOf<Map<String, PopopxAutoReplyDraft>>(emptyMap())
    private set

  fun put(draft: PopopxAutoReplyDraft) {
    drafts = drafts + (draft.chatKey to draft)
  }

  fun clear(chatKey: String) {
    if (drafts.containsKey(chatKey)) drafts = drafts - chatKey
  }

  fun clearAll() {
    if (drafts.isNotEmpty()) drafts = emptyMap()
  }
}

/**
 * The inbound mount's worker: decide → draft → deliver, one incoming text at a time.
 *
 * Every seam is settable so the desktop tests drive the whole chain — decision, drafting, delivery,
 * ledger and quota — without a model, a network or a `ChatModel`; production defaults are wired to
 * the live gate, the live chat state and the composer's own send call.
 */
object PopopxAutoReplyHost {
  internal var ledger = PopopxAutoReplyLedger()
  internal var drafter = PopopxAutoReplyDrafter()
  internal var deliverTo: suspend (Long, String) -> Boolean = { contactId, body -> popopxEcoDeliverDirect(contactId, body) }
  internal var memberAllowed: () -> Boolean = { PopopxMembershipGate.shared.isMember() }
  internal var chatSendState: (Long) -> PopopxEcoDirectChatState = { id -> popopxEcoDirectChatState(id) }
  internal var clock: () -> Long = { Clock.System.now().toEpochMilliseconds() }
  internal var minuteOfDay: () -> Int = { popopxNowMinutesPastMidnight() }
  internal var sentToday: (String) -> Int = { dayKey -> PopopxAutoReplySettings.sentToday(dayKey) }
  internal var recordAutoSent: (String) -> Unit = { dayKey -> PopopxAutoReplySettings.recordAutoSent(dayKey) }

  suspend fun observeIncoming(
    input: PopopxAutoReplyIncoming,
    config: PopopxAutoReplyConfig = PopopxAutoReplySettings.config,
    history: List<PopopxAutoReplyHistoryLine> = emptyList(),
  ) {
    val now = clock()
    val dayKey = popopxToday().iso()
    val decision = PopopxAutoReplyDecider.decide(
      input = input,
      config = config,
      ledger = ledger,
      nowMs = now,
      minuteOfDay = minuteOfDay(),
      sentToday = sentToday(dayKey),
      memberAllowed = memberAllowed(),
    )
    when (decision.action) {
      PopopxAutoReplyAction.IGNORE -> Unit
      PopopxAutoReplyAction.DRAFT -> {
        val text = drafter.draft(input, config, history)
        PopopxAutoReplyInbox.put(PopopxAutoReplyDraft(input.chatKey, input.contactId, text, now))
      }
      PopopxAutoReplyAction.AUTO_SEND -> {
        // A chat whose send switch is off cannot deliver; drafting into it would only offer a
        // button that fails, so this case is a quiet drop.
        if (chatSendState(input.contactId) != PopopxEcoDirectChatState.SEND_ENABLED) return
        val body = PopopxAutoReplyText.withMarker(drafter.draft(input, config, history), config.markerEnabled)
        if (deliverTo(input.contactId, body)) {
          ledger.record(input.chatKey, now)
          recordAutoSent(dayKey)
        }
      }
    }
  }
}

/**
 * Mount point beside the machine-line observers in `PopopxAPI.processNewChatItems`, on the two
 * platforms that receive peer traffic directly (Android and the macOS desktop client); received
 * 1:1 text only. The contact/chat checks inside the decider are what make 「群聊/陌生人/未开启会话
 * 默认关闭」 structural rather than a convention.
 *
 * [recentItems] is the chat's item list as the caller sees it; the received item itself and
 * tombstoned/feature lines are excluded, and only real text turns survive into the drafter's
 * recent-conversation window.
 */
fun popopxAutoReplyObserveIncoming(rhId: Long?, cInfo: ChatInfo?, cItem: ChatItem, recentItems: List<ChatItem> = emptyList()) {
  if (!appPlatform.isAndroid && !appPlatform.isDesktop) return
  if (!cItem.isRcvNew) return
  val direct = cInfo as? ChatInfo.Direct ?: return
  val text = (cItem.content.msgContent as? MsgContent.MCText)?.text ?: return
  if (text.isEmpty()) return
  val input = PopopxAutoReplyIncoming(
    chatKey = if (rhId == null) cInfo.id.toString() else "$rhId:${cInfo.id}",
    contactId = direct.contact.contactId,
    isDirect = true,
    contactActive = direct.contact.active,
    isBot = direct.contact.isBot,
    text = text,
  )
  val history = popopxAutoReplyHistoryFrom(recentItems, excludeItemId = cItem.id)
  withBGApi { PopopxAutoReplyHost.observeIncoming(input, history = history) }
}

/** Real text turns of a session, oldest first: system/feature items, tombstones, live dummies and
 *  the just-received item itself never enter the drafter's window. */
internal fun popopxAutoReplyHistoryFrom(items: List<ChatItem>, excludeItemId: Long?): List<PopopxAutoReplyHistoryLine> =
  items.mapNotNull { item ->
    if (excludeItemId != null && item.id == excludeItemId) return@mapNotNull null
    if (item.meta.itemDeleted != null || item.isDeletedContent || item.meta.isLive) return@mapNotNull null
    val text = (item.content.msgContent as? MsgContent.MCText)?.text ?: return@mapNotNull null
    if (text.isBlank()) return@mapNotNull null
    PopopxAutoReplyHistoryLine(
      text = text,
      fromOwner = item.chatDir.sent,
      atMs = item.meta.itemTs.toEpochMilliseconds(),
    )
  }.sortedBy { it.atMs }
