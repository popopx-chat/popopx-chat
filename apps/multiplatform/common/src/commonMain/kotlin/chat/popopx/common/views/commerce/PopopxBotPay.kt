package chat.popopx.common.views.commerce

import androidx.compose.runtime.mutableStateOf
import chat.popopx.common.commerce.PopopxBotOrderToken
import chat.popopx.common.commerce.PopopxBotOrders
import chat.popopx.common.commerce.PopopxBotSku
import chat.popopx.common.model.AChatItem
import chat.popopx.common.model.AgentErrorType
import chat.popopx.common.model.API
import chat.popopx.common.model.ChatError
import chat.popopx.common.model.ChatErrorType
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.CC
import chat.popopx.common.model.CR
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatDeleteMode
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.ConnectionPlan
import chat.popopx.common.model.ContactAddressPlan
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactShortLinkData
import chat.popopx.common.model.CreatedConnLink
import chat.popopx.common.model.InvitationLinkPlan
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.PopopxDomain
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.badges.fossPaymentContactURI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

/** The settled answer of "open the payment bot and send one order". */
sealed class PopopxBotOrderResult {
  data class Sent(val contactId: Long) : PopopxBotOrderResult()
  data object NoBotAddress : PopopxBotOrderResult()
  data object ConnectFailed : PopopxBotOrderResult()
  data object BotUnreachable : PopopxBotOrderResult()
  data object LedgerUnavailable : PopopxBotOrderResult()
  data object SendFailed : PopopxBotOrderResult()
}

/**
 * The purchase loop's first half: join the official `popopx-chat-BTCPay` chat and send it one structured order.
 *
 * ### Why this is not `planAndConnect`
 * That funnel is built for a person: for a link whose contact is not known yet it ALWAYS shows the
 * "open new chat" confirmation (and the incognito choice), because connecting means handing a profile to a
 * stranger. Here the stranger is the payment bot this build itself points at, and the purchase sheet already IS
 * the confirmation — so the flow resolves the plan and prepares the contact directly, with no dialog, and only
 * the visible outcome (the bot chat with the order in it) is left for the user to see.
 *
 * ### Why the connection is not membership-gated
 * `PopopxMembershipGate` blocks `CONNECT` for a dormant badge, but the people reading the purchase page are
 * exactly the ones whose badge is dormant. Gating the path that restores membership would make the paywall
 * demand a purchase it then refuses to let anyone make; the gate stays on ordinary chats, not on this lane.
 *
 * ### What is sent, and what is not
 * One text message, and it is the order token alone: `popopx://btcpay?kind=order&v=1&sku=…&q=…&n=…&t=…`.
 * The nonce was minted and the order row written BEFORE this call sends anything, so a receipt that answers
 * this order can always be matched; a send that fails leaves an open row that simply ages out of the ledger
 * and can never activate anything, because no receipt will ever name its nonce.
 *
 * ### Why a failed first prepare is retried instead of reported
 * A fresh contact's receive queue is hosted on a server the core picks uniformly at random from every enabled
 * SMP row — and this build's core ships, alongside the real seeded servers, a sanitized preset roster whose
 * hostnames end in `.example.invalid` (`PopopxServerConfigSignalHandler.ensureBootstrapDial` exists for the
 * same reason on the proxy path). A draw onto one of those rows fails in milliseconds with a name-resolution
 * error, and the pick is made anew for every prepare — so the honest response to a failed send-on-new-contact
 * is to drop that never-connected chat and draw again, not to tell the payer the bot is down. The failure is
 * instant, so a handful of draws costs a few seconds at worst; a connect that STARTS but stays unsendable is a
 * different shape (the queue exists) and only the redraw of a KNOWN empty chat handles the case where the
 * queue it was given never comes back.
 */
object PopopxBotPay {
  /**
   * The bot contact is identified by the address its chat was created from — the same rule support uses: a
   * canonical `/contact#/` address is one opaque string, a short link keeps its `?c=` certificate parameter
   * stripped so a re-encoded parameter still matches.
   */
  private fun botLinkPrefix(): String? = fossPaymentContactURI()?.let {
    if (it.contains("/contact#/")) it else it.substringBefore("?")
  }

  /**
   * Only a contact whose connection is actually working counts as "the bot is already in the list": an
   * invited-but-never-connected chat keeps its compose gate open (`sendMsgEnabled` is true while the agent
   * answers `contactNotReady` forever), so reusing it would burn the tap on a dead channel and — because a
   * minted order's failed send is terminal — starve the fresh-invite rounds entirely. Measured 16:14: a stale
   * chat reported sendable=true yet never became sndReady.
   */
  fun botContact(): Contact? {
    val prefix = botLinkPrefix() ?: return null
    return selectReadyContact(chatModel.chats.value, prefix)
  }

  /**
   * The payment bot's conversation shows no assistant surface. The whisper bar — with its `@助理`
   * summon, live indicator and per-chat auto-reply controls — exists to draft words for a person;
   * this chat's other side is a checkout counter that only parses order and settlement lines, so
   * the bar would offer a conversation the bot cannot have. Identity follows the order lane's rule
   * ([botLinkPrefix]); the explicit [prefix] lets the desktop tests pin it without the sealed address.
   */
  internal fun hidesAssistant(contactLink: String?, prefix: String? = botLinkPrefix()): Boolean =
    prefix != null && contactLink != null && contactLink.startsWith(prefix)

  /**
   * The reuse rule, pure so the desktop tests can pin it without a core: the first direct chat whose
   * contact link starts with [prefix] and whose CONTACT (not the chat-level compose gate) reports a
   * working sender queue.
   */
  internal fun selectReadyContact(chats: List<Chat>, prefix: String): Contact? =
    chats.firstNotNullOfOrNull { chat ->
      val direct = chat.chatInfo as? ChatInfo.Direct ?: return@firstNotNullOfOrNull null
      val link = direct.contact.profile.contactLink
      if (link != null && link.startsWith(prefix) && direct.contact.sndReady) direct.contact else null
    }

  /**
   * One order at a time: a second tap that lands while the first is still drawing or waiting queues
   * behind it instead of racing it, so two concurrent calls can never prepare two fresh contacts for
   * the same bot. The gate is released on every path, including cancellation and exceptions.
   */
  private val orderGate = Mutex()

  internal suspend fun <T> serializeOrders(block: suspend () -> T): T = orderGate.withLock { block() }

  suspend fun placeOrder(sku: PopopxBotSku, quantity: Int): PopopxBotOrderResult =
    serializeOrders { placeOrderLocked(sku, quantity) }

  internal suspend fun placeOrderLocked(sku: PopopxBotSku, quantity: Int): PopopxBotOrderResult {
    if (botLinkPrefix() == null) return PopopxBotOrderResult.NoBotAddress
    val rh = chatModel.remoteHostId()
    var result: PopopxBotOrderResult = PopopxBotOrderResult.ConnectFailed
    var unreachable = 0
    repeat(BOT_PREPARE_ATTEMPTS) { attempt ->
      // A channel that already reached sndReady is always the best one this tap can send on, so every round
      // asks for it first — including rounds after the first, because an invite prepared by an earlier round
      // may have been accepted while that round was waiting (a fresh contact appears in the chat list with
      // sndReady true and qualifies here). Only when none exists does the round draw a new invitation.
      // A fresh contact can be just as dead as a bad draw: the accept travels to the receive queue this
      // phone was given at prepare time, and a draw onto a dead server strands the contact at "invited"
      // forever (measured: the bot auto-accepted within a second, the phone never became sendable). An
      // unsendable known contact is left in place — its chat already holds the one-time-link item, and
      // deleting live chats to unblock a tap would trade user data for convenience — and it simply stops
      // qualifying (botContact requires sndReady), so later rounds prepare a fresh invitation alongside it.
      val known = botContact()
      if (known != null) Log.i(TAG, "botpay: reusing ready contact=${known.contactId} attempt=${attempt + 1}/$BOT_PREPARE_ATTEMPTS")
      val contact = known ?: prepareBotContact(rh)
      if (contact == null) {
        Log.i(TAG, "botpay: prepare ${attempt + 1}/$BOT_PREPARE_ATTEMPTS could not resolve the bot address; retrying")
        return@repeat
      }
      result = orderOn(rh, contact, sku, quantity)
      if (result !is PopopxBotOrderResult.ConnectFailed && result !is PopopxBotOrderResult.BotUnreachable) return result
      Log.i(TAG, "botpay: attempt ${attempt + 1}/$BOT_PREPARE_ATTEMPTS ${result::class.simpleName}; drawing again")
      // Only a chat this attempt created itself is safe to delete; a stuck known chat stays.
      if (known == null) {
        chatModel.getContactChat(contact.contactId)?.let {
          chatModel.controller.deleteChat(it, ChatDeleteMode.Full(notify = false))
        }
      }
      // A dead draw fails in milliseconds, but an unsendable channel costs the full settle wait each round —
      // cap how many of those the payer's spinner is allowed to sit through.
      if (result is PopopxBotOrderResult.BotUnreachable && ++unreachable >= BOT_UNREACHABLE_ATTEMPTS) return result
    }
    return result
  }

  private suspend fun orderOn(rh: Long?, contact: Contact, sku: PopopxBotSku, quantity: Int): PopopxBotOrderResult {
    Log.i(TAG, "botpay: contact=${contact.contactId} sndReady=${contact.sndReady} prepared=${contact.nextConnectPrepared} link=${contact.profile.contactLink != null}")
    if (!contact.sndReady) {
      // Two non-sendable shapes reach this point. A PREPARED contact (an invitation link) carries no address,
      // so its resume is the quiet prepared-connect command the chat's compose view issues. An ADDRESS-card
      // contact — what planning the bot's `/a#…?c=…` address yields — resumes through the address it holds,
      // the same rule the support lane uses (PopopxHelpReport.deliver). Anything else has no re-connect.
      if (contact.nextConnectPrepared) {
        val started = chatModel.controller.sendCmd(rh, CC.APIConnectPreparedContact(contact.contactId, false, null), log = false)
        Log.i(TAG, "botpay: prepared connect result=${started.result?.let { it::class.simpleName }}")
        if (started.result !is CR.StartedConnectionToContact) {
          Log.i(TAG, "botpay: connect failure ${connectFailureNote(started)}")
          return PopopxBotOrderResult.ConnectFailed
        }
      } else if (contact.profile.contactLink != null) {
        val invited = chatModel.controller.apiConnectContactViaAddress(rh, incognito = false, contactId = contact.contactId)
        Log.i(TAG, "botpay: address connect contact=${invited?.contactId}")
        if (invited == null) return PopopxBotOrderResult.ConnectFailed
      } else {
        // An invitation that was already sent (or a connection settling right after launch): there is nothing
        // to re-issue, only the sender queue to come up — awaitSendable below is the wait. Failing here instead
        // was measured to kill the lane when the tap landed before the agent had re-subscribed the queue.
        Log.i(TAG, "botpay: no reconnect path; waiting for the channel to settle")
      }
    }
    val sendable = awaitSendable(BOT_CONNECT_TIMEOUT_SECONDS * 1000L) { chatModel.getContactChat(contact.contactId) }
    Log.i(TAG, "botpay: sendable=$sendable")
    if (!sendable) {
      return PopopxBotOrderResult.BotUnreachable
    }
    val order = PopopxBotOrders.shared.beginOrder(sku, quantity, contact.contactId)
      ?: return PopopxBotOrderResult.LedgerUnavailable
    val token = PopopxBotOrderToken.make(sku, quantity, order.createdAtMs, order.nonce)
      ?: return PopopxBotOrderResult.LedgerUnavailable
    // The compose gate (`sendMsgEnabled`) turns true while the queue handshake is still running, and the agent
    // then answers `contactNotReady` — measured as the very first send failing 20 ms after the connect
    // started. Retry the SAME token silently until the handshake lands: minting a new order per attempt would
    // orphan the previous row, and apiSendMessages would raise a dialog on every try.
    val cmd = CC.ApiSendMessages(
      type = ChatType.Direct,
      id = contact.contactId,
      scope = null,
      sendAsGroup = false,
      live = false,
      ttl = null,
      sign = false,
      composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(token.wireString()), mapOf()))
    )
    val deadline = Clock.System.now().toEpochMilliseconds() + BOT_SEND_TIMEOUT_SECONDS * 1000L
    var items: List<AChatItem>? = null
    while (true) {
      val r = chatModel.controller.sendCmd(rh, cmd)
      if (r is API.Result && r.res is CR.NewChatItems) items = r.res.chatItems
      if (!items.isNullOrEmpty()) break
      val notReady = ((r as? API.Error)?.err as? ChatError.ChatErrorChat)?.errorType is ChatErrorType.ContactNotReady
      Log.i(TAG, "botpay: send attempt ${r.responseType} notReady=$notReady")
      if (!notReady || Clock.System.now().toEpochMilliseconds() >= deadline) break
      delay(700)
    }
    Log.i(TAG, "botpay: order sent items=${items?.size ?: -1}")
    if (items.isNullOrEmpty()) return PopopxBotOrderResult.SendFailed
    for (item in items) chatModel.chatsContext.addChatItem(rh, item.chatInfo, item.chatItem)
    return PopopxBotOrderResult.Sent(contact.contactId)
  }

  /**
   * Resolve the sealed bot address into a contact without any dialog: plan → prepare (Ok) or surface the
   * contact the plan already knows. Null means the link resolved to nothing usable on this run.
   */
  private suspend fun prepareBotContact(rh: Long?): Contact? {
    val address = fossPaymentContactURI() ?: return null
    // inProgress=false keeps apiConnectPlan from opening its retry modal: this lane answers a transient
    // network error by drawing again (see placeOrder), not by stopping the payer at a dialog.
    val plan = chatModel.controller.apiConnectPlan(rh, address, inProgress = mutableStateOf(false))
    if (plan == null) {
      Log.i(TAG, "botpay: plan=null")
      return null
    }
    val (connectionLink, planPopopxName, _, connectionPlan) = plan
    Log.i(TAG, "botpay: plan branch=${connectionPlan::class.simpleName}")
    return when (connectionPlan) {
      is ConnectionPlan.InvitationLink -> when (val invitation = connectionPlan.invitationLinkPlan) {
        is InvitationLinkPlan.Ok -> invitation.contactSLinkData_?.let { data ->
          prepare(rh, connectionLink, data, planPopopxName?.nameDomain)
        }
        is InvitationLinkPlan.Known -> surface(rh, invitation.contact)
        is InvitationLinkPlan.Connecting -> invitation.contact_?.let { surface(rh, it) }
        else -> null
      }
      is ConnectionPlan.ContactAddress -> {
        Log.i(TAG, "botpay: address branch=${connectionPlan.contactAddressPlan::class.simpleName}")
        when (val contactPlan = connectionPlan.contactAddressPlan) {
          is ContactAddressPlan.Ok -> contactPlan.contactSLinkData_?.let { data ->
            prepare(rh, connectionLink, data, planPopopxName?.nameDomain)
          }
          is ContactAddressPlan.Known -> surface(rh, contactPlan.contact)
          is ContactAddressPlan.ContactViaAddress -> surface(rh, contactPlan.contact)
          is ContactAddressPlan.ConnectingProhibit -> surface(rh, contactPlan.contact)
          else -> null
        }
      }
      else -> null
    }
  }

  private suspend fun prepare(
    rh: Long?,
    connectionLink: CreatedConnLink,
    shortLinkData: ContactShortLinkData,
    nameDomain: PopopxDomain?,
  ): Contact? {
    val chat = chatModel.controller.apiPrepareContact(rh, connectionLink, shortLinkData, nameDomain) ?: return null
    withContext(Dispatchers.Main) {
      chatModel.chatsContext.addChat(chat)
    }
    return (chat.chatInfo as? ChatInfo.Direct)?.contact
  }

  private suspend fun surface(rh: Long?, contact: Contact): Contact? {
    // A Known/Address contact only helps when its channel works; a stuck one would cost the full settle wait
    // every round without ever reaching Ok, so it is skipped and the plan re-drawn instead.
    if (!contact.sndReady) return null
    if (chatModel.getContactChat(contact.contactId) == null) {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.addChat(
          Chat(remoteHostId = rh, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList())
        )
      }
    }
    return contact
  }

  /**
   * Polls the live chat list until the CONTACT reports a working sender queue — the chat-level
   * `sendMsgEnabled` gate turns true at prepare time and stays true on a dead channel (measured: sends then
   * answer `contactNotReady` indefinitely), so only `sndReady` means the accept actually came back.
   * Internal with an explicit window so the deadline/cancellation behaviour is unit-testable; production
   * passes [BOT_CONNECT_TIMEOUT_SECONDS] × 1000.
   */
  internal suspend fun awaitSendable(
    timeoutMs: Long,
    pollIntervalMs: Long = 500L,
    find: () -> Chat?,
  ): Boolean {
    val deadline = Clock.System.now().toEpochMilliseconds() + timeoutMs
    while (Clock.System.now().toEpochMilliseconds() < deadline) {
      if ((find()?.chatInfo as? ChatInfo.Direct)?.contact?.sndReady == true) return true
      delay(pollIntervalMs)
    }
    return false
  }

  /**
   * Class names only; the rendered errors embed whole URIs with keys. BROKER keeps its host, because the host
   * is the one fact a failed new-contact connect is made of: it is the queue server the core drew for this chat.
   */
  private fun connectFailureNote(r: API): String {
    val err = (r as? API.Error)?.err ?: return r.responseType
    val agent = err as? ChatError.ChatErrorAgent ?: return err.resultType
    return when (val a = agent.agentError) {
      is AgentErrorType.CMD -> "CMD:${a.cmdErr::class.simpleName}"
      is AgentErrorType.BROKER -> "BROKER:${a.brokerErr::class.simpleName}:" +
        a.brokerAddress.substringAfter('@').substringBefore(',').substringBefore(':')
      is AgentErrorType.CONN -> "CONN:${a.connErr::class.simpleName}"
      is AgentErrorType.SMP -> "SMP:${a.smpErr::class.simpleName}"
      is AgentErrorType.XFTP -> "XFTP:${a.xftpErr::class.simpleName}"
      is AgentErrorType.PROXY -> "PROXY:${a.proxyErr::class.simpleName}"
      is AgentErrorType.RCP -> "RCP:${a.rcpErr::class.simpleName}"
      is AgentErrorType.AGENT -> "AGENT:${a.agentErr::class.simpleName}"
      is AgentErrorType.NOTICE -> "NOTICE"
      is AgentErrorType.INTERNAL -> "INTERNAL"
      is AgentErrorType.CRITICAL -> "CRITICAL"
      is AgentErrorType.INACTIVE -> "INACTIVE"
      is AgentErrorType.NO_NAME_SERVERS -> "NO_NAME_SERVERS"
    }
  }

  /**
   * The bot is a machine on the other side; its acceptance can take longer than a human-reading support flow.
   * Widened 30 → 60 s (ruled 2026-12-07): every measured accept-free round never produced an arrival event at
   * all, so this window is sized to rule out a merely-late accept, at the cost of up to 3 × 60 s of spinner
   * before a BotUnreachable verdict (BOT_UNREACHABLE_ATTEMPTS).
   */
  private const val BOT_CONNECT_TIMEOUT_SECONDS = 60

  /** How long one minted order token may keep retrying inside the queue-handshake window. */
  private const val BOT_SEND_TIMEOUT_SECONDS = 60

  /**
   * Twelve draws, measured against this build's sanitized roster: the enabled SMP pool is mostly `.example.invalid`
   * presets, and each prepare draws its queue server afresh (observed hosts rotate; ~four in five draws land
   * dead). With one live row in five the miss rate over twelve draws is 0.8^12 ≈ 7 %, and a dead draw costs only
   * a plan round-trip, so the worst case stays under a minute of spinner.
   */
  private const val BOT_PREPARE_ATTEMPTS = 12

  /** How many full-timeout unsendable rounds one tap sits through before it reports the bot unreachable. */
  private const val BOT_UNREACHABLE_ATTEMPTS = 3
}
