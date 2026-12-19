package chat.popopx.common.copilot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.autoreply.PopopxAutoReplyDraft
import chat.popopx.common.autoreply.PopopxAutoReplyInbox

/**
 * What a platform must hand over for the whisper bar to exist, and the seam that keeps the bar in
 * commonMain without dragging `CalendarContract` into shared code.
 *
 * This is deliberately an installed value rather than an `expect fun`: the `expect`/`actual` pair
 * this feature already uses ([popopxPlatformEngines]) covers the engines, and a calendar needs
 * context, permissions and a coroutine-friendly surface that would have to be duplicated as a
 * desktop stub for no other reason than to compile. A platform that installs nothing gets nothing —
 * which is the correct desktop behaviour, and the correct behaviour for an apk built without the
 * calendar permissions too.
 */
class PopopxEcoGlue(
  val calendar: PopopxEcoCalendarAccess,
  /**
   * Draws — and drives — the calendar-permission prompt for a session that lacks the permission.
   *
   * Composable because the only supported way to request a runtime permission on Android is through
   * an activity-result launcher, which has to be created in composition. Null means the platform has
   * nothing to ask with, and then the bar says so instead of offering a control that does nothing.
   */
  val permissionUi: (@Composable (PopopxEcoSession) -> Unit)? = null,
  /** Whether the OS has the calendar permissions right now; a plain read, safe off the main thread. */
  val permissionsGranted: () -> Boolean = { calendar.permissionsGranted() },
  sender: PopopxEcoMessageSender? = null,
) {
  /**
   * The send seam for a confirmed 「发给某人」 card. Built on first use so a surface that never stages
   * a message never touches the membership gate or `ChatModel` — the desktop trees and the
   * calendar-only tests included.
   */
  val messageSender: PopopxEcoMessageSender by lazy { sender ?: PopopxEcoMessageSender() }
}

/**
 * One assistant per surface, and the only place the assistant's state is held.
 *
 * The map is keyed by a caller-chosen string that names a *local* surface — a chat id, or the
 * discover tab — and nothing else. That key is not an address, a contact, or a session on the wire,
 * and it is the only identity the bar is given. The one path to a peer is the staged
 * 「发给某人」 card: the user names the recipient in words, sees exactly what will be sent, and the
 * message travels only after the 发送 tap — so no component can deliver anything by passing the
 * wrong argument, because no argument ever is a recipient.
 */
@Stable
class PopopxEcoSession internal constructor(
  val key: String,
  private val glue: PopopxEcoGlue,
) {
  /** The observer mode, the loaded engine and the release-on-background rule. */
  val state = PopopxEcoAssistantState()

  /** The turn machine: calendar read, sanitizer, planner, confirm gate. */
  private val assistant = PopopxEcoAssistant(state, glue.calendar)

  var reply by mutableStateOf<PopopxEcoReply?>(null)
    private set

  /** Proposals waiting for the tap. Re-read from the gate so a confirm removes its own card. */
  var cards by mutableStateOf<List<PopopxEcoConfirmGate.Pending>>(emptyList())
    private set

  /** A sentence about the last turn that produced nothing the user could act on. */
  var notice by mutableStateOf<String?>(null)
    private set

  var working by mutableStateOf(false)
    private set

  /** True while the green indicator line must be shown: the per-session assist is on. */
  val liveIndicator: Boolean get() = state.showsLiveIndicator

  /** The permission state as the UI last observed it, so a grant retires the prompt on its own. */
  var permissionsGranted by mutableStateOf(false)
    private set

  /**
   * Bumped when a turn needed the calendar without the permission: the platform slot observes it and
   * opens the system dialog directly — the brief's 「直接发起系统日历权限请求」 — instead of the bar
   * answering 「没有安排」 over a calendar it could not read.
   */
  var permissionRequestTick by mutableStateOf(0)
    private set

  /**
   * A parsed 「发给某人」 request waiting on its confirm card — the brief's 暂存确认卡. Staged by
   * [ask] from the intent grammar, immutable afterwards: what the card showed is what sends.
   */
  var stagedMessage by mutableStateOf<PopopxEcoMessageIntent?>(null)
    private set

  /** Why the last staged send failed, as a typed reason; the bar localizes it. */
  var messageFailure by mutableStateOf<PopopxEcoMessageFailure?>(null)
    private set

  /** The recipient of the last successful staged send, for the localized 「已发送给…」 line. */
  var messageSentTo by mutableStateOf<String?>(null)
    private set

  /** The bar's own text, always processed, with no authorisation needed for it. */
  suspend fun ask(text: String, history: List<String> = emptyList()) {
    if (text.isBlank() || working) return
    // A message-to-contact request stages a confirm card instead of a model turn: nothing leaves
    // the phone until the user taps 发送, and the engine is never asked to "answer" a delivery
    // command. `working` was not taken, so the card's buttons stay live.
    PopopxEcoMessageIntents.parse(text)?.let {
      stagedMessage = it
      messageFailure = null
      messageSentTo = null
      reply = null
      notice = null
      return
    }
    messageSentTo = null
    working = true
    notice = null
    refreshPermissions()
    val outcome = runCatching { assistant.onMessage(text, history.filter { it.isNotBlank() }) }
    working = false
    outcome.fold(
      onSuccess = {
        reply = it
        notice = null
        refreshCards()
        if (it.permissionsNeeded) {
          refreshPermissions()
          if (!permissionsGranted) permissionRequestTick++
        }
      },
      onFailure = { reply = null; notice = FALLBACK_NOTICE },
    )
  }

  /** The only tap that can reach a calendar write, and it reaches it through the gate. */
  suspend fun confirm(id: Int): Boolean {
    val applied = runCatching { assistant.confirm(id) }.getOrDefault(false)
    refreshCards()
    notice = if (applied) null else CONFIRM_FAILED_NOTICE
    return applied
  }

  fun dismiss(id: Int) {
    assistant.dismiss(id)
    refreshCards()
  }

  /**
   * 「本机助理实时协助中」 — the per-session switch. Off when it was already on for this key, so one
   * tap is enough to leave, which is what the brief asks for.
   */
  fun toggleRealtime() {
    assistant.observe(key, PopopxEcoObserverMode.REALTIME_SESSION)
    refreshCards()
  }

  /** One tap back to zero listening: mode off, engine released, cards dropped. */
  fun turnOff() {
    assistant.observe(key, PopopxEcoObserverMode.OFF)
    assistant.enteredBackground()
    reply = null
    notice = null
    stagedMessage = null
    messageFailure = null
    messageSentTo = null
    refreshCards()
  }

  /** The summon from the normal input: authorises five preceding messages, for this turn only. */
  fun summon() {
    assistant.observe(key, PopopxEcoObserverMode.SUMMON_LAST_MESSAGES)
  }

  fun enteredBackground() {
    assistant.enteredBackground()
    reply = null
    notice = null
    stagedMessage = null
    messageFailure = null
    messageSentTo = null
    refreshCards()
  }

  /** Re-reads the OS and publishes the answer, so a grant retires the prompt without a poll. */
  fun refreshPermissions(): Boolean {
    val granted = glue.permissionsGranted()
    permissionsGranted = granted
    return granted
  }

  /** Called by the platform slot with the outcome of the system dialog. */
  fun onPermissionResult(granted: Boolean) {
    permissionsGranted = granted
    if (!granted) notice = PERMISSION_DENIED_NOTICE
  }

  /**
   * The only path from the staged card to the wire — reached by the card's 发送 tap and nothing else.
   *
   * It runs the same checks the composer runs (the chat's own send switch, the bot `sndReady` rule,
   * the membership gate) and pushes the returned row into the model exactly like the composer does.
   * [working] locks the bar for the whole attempt, so a second tap cannot send twice; a failure keeps
   * the card and names its reason instead of clearing it.
   */
  suspend fun sendStagedMessage() {
    val intent = stagedMessage ?: return
    if (working) return
    working = true
    messageFailure = null
    val outcome = runCatching { glue.messageSender.send(intent) }
    working = false
    outcome.fold(
      onSuccess = {
        when (it) {
          PopopxEcoMessageOutcome.Sent -> {
            stagedMessage = null
            messageFailure = null
            messageSentTo = intent.recipient
          }
          is PopopxEcoMessageOutcome.Failed -> messageFailure = it.failure
        }
      },
      onFailure = { messageFailure = PopopxEcoMessageFailure.SEND_REFUSED },
    )
  }

  /** 取消 on the staged card: the request is dropped and nothing was ever sent. */
  fun dismissStagedMessage() {
    stagedMessage = null
    messageFailure = null
  }

  /** The auto-reply draft waiting in this chat, if any — a background turn put it there. */
  val autoReplyDraft: PopopxAutoReplyDraft?
    get() = PopopxAutoReplyInbox.drafts[key]

  /** Why the last auto-reply draft send failed, as a typed reason; the bar localizes it. */
  var autoReplyFailure by mutableStateOf<PopopxEcoMessageFailure?>(null)
    private set

  /**
   * 发送 on the auto-reply draft card: the same ladder as the staged message (send switch, bot
   * sndReady, membership, the composer's own delivery), under the same [working] lock.
   */
  suspend fun sendAutoReplyDraft() {
    val draft = autoReplyDraft ?: return
    if (working) return
    working = true
    autoReplyFailure = null
    val outcome = runCatching { glue.messageSender.sendTo(draft.contactId, draft.text) }
    working = false
    outcome.fold(
      onSuccess = {
        when (it) {
          PopopxEcoMessageOutcome.Sent -> {
            PopopxAutoReplyInbox.clear(key)
            autoReplyFailure = null
          }
          is PopopxEcoMessageOutcome.Failed -> autoReplyFailure = it.failure
        }
      },
      onFailure = { autoReplyFailure = PopopxEcoMessageFailure.SEND_REFUSED },
    )
  }

  /** 忽略 on the auto-reply draft card: the draft is dropped; nothing was sent. */
  fun dismissAutoReplyDraft() {
    PopopxAutoReplyInbox.clear(key)
    autoReplyFailure = null
  }

  /**
   * The permission affordance for this session, drawn by the platform that owns the launcher.
   *
   * A slot rather than a call because requesting a runtime permission on Android has to be built in
   * composition (`rememberLauncherForActivityResult`), and because a platform with nothing to ask —
   * permissions already granted, or no calendar at all — draws nothing. This keeps `CalendarContract`
   * and the permission API out of shared code without turning the prompt into a silent no-op.
   */
  @Composable
  fun PermissionAffordance() {
    val slot = glue.permissionUi
    if (!permissionsGranted && slot != null) slot(this)
  }

  private fun refreshCards() {
    cards = assistant.pendingProposals
  }

  companion object {
    /** Shown when a turn could not be completed; no detail, because the detail would be calendar content. */
    const val FALLBACK_NOTICE = "the assistant could not read this turn"
    const val CONFIRM_FAILED_NOTICE = "the calendar was not written"
    const val PERMISSION_DENIED_NOTICE = "calendar access was not granted"
  }
}

/**
 * The registry: installs the platform glue once, and hands out one session per local surface.
 *
 * Sessions are kept rather than rebuilt because [PopopxEcoAssistantState] is the thing the user
 * toggled — dropping it on recomposition would silently turn the assist off while the indicator
 * still claims it is on, which is the exact failure this feature cannot have.
 */
object PopopxEcoAssistantHost {
  private var glue: PopopxEcoGlue? = null
  private val sessions = LinkedHashMap<String, PopopxEcoSession>()

  /** Installed by the platform layer. An app built without calendar access never calls this. */
  fun install(glue: PopopxEcoGlue) {
    this.glue = glue
    sessions.clear()
  }

  val available: Boolean get() = glue != null

  /** The session for a local surface, or null when this platform has no assistant at all. */
  fun session(key: String): PopopxEcoSession? {
    val installed = glue ?: return null
    return sessions.getOrPut(key) { PopopxEcoSession(key, installed) }
  }

  /**
   * Called when the process leaves the foreground. Releases the weights and expires the outstanding
   * cards for every surface, because a card that survived backgrounding could be confirmed against a
   * calendar the user changed elsewhere.
   */
  fun enteredBackground() {
    sessions.values.toList().forEach { it.enteredBackground() }
  }
}
