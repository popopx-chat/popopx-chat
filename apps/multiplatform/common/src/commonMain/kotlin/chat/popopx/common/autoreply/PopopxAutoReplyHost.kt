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
import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.MsgContent
import chat.popopx.common.platform.appPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import java.util.concurrent.Executors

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
 * The inbound mount's worker: decide → draft → deliver, dispatched onto a private inference
 * lane where the newest message of each chat supersedes an older turn still thinking.
 *
 * Every seam is settable so the desktop tests drive the whole chain — decision, drafting, delivery,
 * ledger and quota — without a model, a network or a `ChatModel`; production defaults are wired to
 * the live gate, the live chat state and the composer's own send call.
 */
object PopopxAutoReplyHost {
  internal var ledger = PopopxAutoReplyLedger()
  // The drafter's model seam is wired here, at the one production construction point: the light
  // tier (MNN-Pocket-0.3B) must get the compact template, and only the live engine knows which
  // model a turn would actually load. The constructor default stays null so tests stay hermetic.
  // The history seam reads the chat's real turns from the local DB through the controller — the
  // adaptive window and all filtering live in PopopxAutoReplyHistory, this lambda stays one line.
  internal var drafter = PopopxAutoReplyDrafter(
    activeModelId = { PopopxAIRuntime.engine.activeModelId() },
    historyFor = { input -> popopxAutoReplyLoadHistory(input) },
  )
  internal var deliverTo: suspend (Long, String) -> Boolean = { contactId, body -> popopxEcoDeliverDirect(contactId, body) }
  internal var memberAllowed: () -> Boolean = { PopopxMembershipGate.shared.isMember() }
  internal var chatSendState: (Long) -> PopopxEcoDirectChatState = { id -> popopxEcoDirectChatState(id) }
  internal var clock: () -> Long = { Clock.System.now().toEpochMilliseconds() }
  internal var minuteOfDay: () -> Int = { popopxNowMinutesPastMidnight() }
  internal var sentToday: (String) -> Int = { dayKey -> PopopxAutoReplySettings.sentToday(dayKey) }
  internal var recordAutoSent: (String) -> Unit = { dayKey -> PopopxAutoReplySettings.recordAutoSent(dayKey) }

  /**
   * The model lane. Deliberately its own single thread rather than the shared `withBGApi`
   * dispatcher: that executor also runs the chat-event handlers (`CR.NewChatItems` among them),
   * and a generation takes seconds inside a blocking native call — anything queued behind it,
   * the next message's on-screen update included, would stall with it (the 2026-12-10 iOS
   * report of reasoning blocking message state and read receipts, same shape). One thread is
   * also the honest shape of the hardware: the MNN engine serializes generations behind its
   * own lock, so a wider lane would only park extra threads on that lock.
   */
  private val inferenceDispatcher = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "popopx-autoreply-inference").also { it.isDaemon = true }
  }.asCoroutineDispatcher()
  private val inferenceScope = CoroutineScope(SupervisorJob() + inferenceDispatcher)
  private val inFlightLock = Any()
  private val inFlight = HashMap<String, Job>()

  /**
   * Fire-and-forget entry for the chat-event mount: the decision and the model call run on the
   * inference lane, never on the caller's dispatcher, and a newer message in the same chat
   * cancels the older turn (latest message wins; a stale draft never lands, a stale auto-send
   * never reaches the wire). Cancellation is cooperative — a generation already inside the
   * native engine cannot be interrupted — so the lane checks its job right before the side
   * effect ([observeIncoming]'s checkpoints), which is the moment that decides whether it fires.
   */
  fun dispatch(input: PopopxAutoReplyIncoming, config: PopopxAutoReplyConfig = PopopxAutoReplySettings.config) {
    synchronized(inFlightLock) {
      inFlight[input.chatKey]?.cancel()
      val job = inferenceScope.launch {
        val self = coroutineContext[Job]
        try {
          observeIncoming(input, config)
        } finally {
          synchronized(inFlightLock) { if (inFlight[input.chatKey] === self) inFlight.remove(input.chatKey) }
        }
      }
      inFlight[input.chatKey] = job
    }
  }

  suspend fun observeIncoming(input: PopopxAutoReplyIncoming, config: PopopxAutoReplyConfig = PopopxAutoReplySettings.config) {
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
        val text = drafter.draft(input, config)
        // A newer message may have superseded this turn while the model ran; its draft must not
        // flash into the whisper bar after the newer one's.
        currentCoroutineContext().ensureActive()
        PopopxAutoReplyInbox.put(PopopxAutoReplyDraft(input.chatKey, input.contactId, text, now))
      }
      PopopxAutoReplyAction.AUTO_SEND -> {
        // A chat whose send switch is off cannot deliver; drafting into it would only offer a
        // button that fails, so this case is a quiet drop.
        if (chatSendState(input.contactId) != PopopxEcoDirectChatState.SEND_ENABLED) return
        val body = PopopxAutoReplyText.withMarker(drafter.draft(input, config), config.markerEnabled)
        // The one checkpoint that matters for the wire: a superseded turn must not be sent.
        currentCoroutineContext().ensureActive()
        if (deliverTo(input.contactId, body)) {
          ledger.record(input.chatKey, now)
          recordAutoSent(dayKey)
        }
      }
    }
  }
}

/**
 * Mount point beside the machine-line observers in `PopopxAPI.processNewChatItems`: Android only
 * (desktop never ran this surface), received 1:1 text only. The contact/chat checks inside the
 * decider are what make 「群聊/陌生人/未开启会话默认关闭」 structural rather than a convention.
 *
 * The hop lands on the host's own inference lane ([PopopxAutoReplyHost.dispatch]), never on this
 * event handler's dispatcher — the handler shares `withBGApi`'s single thread with every other
 * chat event, and a seconds-long generation parked on it would hold the next message's UI update
 * and the events behind it (the 2026-12-10 iOS stall, prevented here by construction).
 */
fun popopxAutoReplyObserveIncoming(rhId: Long?, cInfo: ChatInfo?, cItem: ChatItem) {
  if (!appPlatform.isAndroid) return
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
  PopopxAutoReplyHost.dispatch(input)
}
