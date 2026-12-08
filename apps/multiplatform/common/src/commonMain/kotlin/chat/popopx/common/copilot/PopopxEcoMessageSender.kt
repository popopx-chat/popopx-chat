package chat.popopx.common.copilot

import chat.popopx.common.commerce.PopopxMembershipAction
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent

/** A 1:1 recipient as the name matcher sees it, decoupled from `Contact` so the rules are testable. */
data class PopopxEcoRecipient(
  val contactId: Long,
  val displayName: String,
  val localAlias: String = "",
  val active: Boolean,
  val isBot: Boolean = false,
  val sndReady: Boolean = false,
)

enum class PopopxEcoRecipientMatch { NONE, AMBIGUOUS, UNIQUE }

data class PopopxEcoRecipientChoice(val match: PopopxEcoRecipientMatch, val recipient: PopopxEcoRecipient? = null)

/**
 * Exact name (display name or local alias, case-insensitive) beats a loose one; a loose hit that
 * matches more than one contact is AMBIGUOUS and sends nothing — a message to the wrong person is
 * worse than a refusal. Inactive contacts never match: there is no open conversation to send in.
 */
fun popopxEcoMatchRecipient(name: String, candidates: List<PopopxEcoRecipient>): PopopxEcoRecipientChoice {
  val query = name.trim().lowercase()
  if (query.isEmpty()) return PopopxEcoRecipientChoice(PopopxEcoRecipientMatch.NONE)
  val active = candidates.filter { it.active }
  val exact = active.filter { it.displayName.trim().lowercase() == query || it.localAlias.trim().lowercase() == query }
  if (exact.size == 1) return PopopxEcoRecipientChoice(PopopxEcoRecipientMatch.UNIQUE, exact.single())
  if (exact.size > 1) return PopopxEcoRecipientChoice(PopopxEcoRecipientMatch.AMBIGUOUS)
  val loose = active.filter {
    it.displayName.trim().lowercase().contains(query) || it.localAlias.trim().lowercase().contains(query)
  }.distinctBy { it.contactId }
  return when (loose.size) {
    0 -> PopopxEcoRecipientChoice(PopopxEcoRecipientMatch.NONE)
    1 -> PopopxEcoRecipientChoice(PopopxEcoRecipientMatch.UNIQUE, loose.single())
    else -> PopopxEcoRecipientChoice(PopopxEcoRecipientMatch.AMBIGUOUS)
  }
}

/** Whether the open 1:1 chat can send right now, without touching the model. */
enum class PopopxEcoDirectChatState { NO_CHAT, SEND_ENABLED, SEND_DISABLED }

enum class PopopxEcoMessageFailure {
  RECIPIENT_NOT_FOUND,
  AMBIGUOUS_RECIPIENT,
  NO_ACTIVE_CHAT,
  SEND_DISABLED,
  MEMBER_REQUIRED,
  SEND_REFUSED,
}

sealed interface PopopxEcoMessageOutcome {
  object Sent : PopopxEcoMessageOutcome
  data class Failed(val failure: PopopxEcoMessageFailure) : PopopxEcoMessageOutcome
}

/**
 * Delivers a confirmed message through the same pipeline as the composer: the membership gate, the
 * chat's own send switch, the bot `sndReady` rule, then `apiSendMessages` plus a manual
 * `addChatItem` — the silent sender's spelling, because a returned row that is not pushed into the
 * model never appears in the open conversation. A gate refusal surfaces as MEMBER_REQUIRED; the
 * composer's blocked alert is shown by the UI layer, not by this wire path.
 *
 * Every seam is injectable so the whole decision chain is exercised on the desktop JVM without a
 * model or a network.
 */
class PopopxEcoMessageSender(
  private val gate: PopopxMembershipGate = PopopxMembershipGate.shared,
  private val directory: () -> List<PopopxEcoRecipient> = { popopxEcoRecipientDirectory() },
  private val chatState: (Long) -> PopopxEcoDirectChatState = { id -> popopxEcoDirectChatState(id) },
  private val deliver: suspend (PopopxEcoRecipient, String) -> Boolean = { recipient, body -> popopxEcoDeliverDirect(recipient.contactId, body) },
) {
  suspend fun send(intent: PopopxEcoMessageIntent): PopopxEcoMessageOutcome {
    val choice = popopxEcoMatchRecipient(intent.recipient, directory())
    val recipient = when (choice.match) {
      PopopxEcoRecipientMatch.NONE -> return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.RECIPIENT_NOT_FOUND)
      PopopxEcoRecipientMatch.AMBIGUOUS -> return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.AMBIGUOUS_RECIPIENT)
      PopopxEcoRecipientMatch.UNIQUE -> choice.recipient ?: return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.RECIPIENT_NOT_FOUND)
    }
    return deliverChecked(recipient, intent.body)
  }

  /** The same checks, for a card that already knows its contact id (the auto-reply draft). */
  suspend fun sendTo(contactId: Long, body: String): PopopxEcoMessageOutcome {
    val recipient = directory().firstOrNull { it.contactId == contactId }
      ?: return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.NO_ACTIVE_CHAT)
    return deliverChecked(recipient, body)
  }

  private suspend fun deliverChecked(recipient: PopopxEcoRecipient, body: String): PopopxEcoMessageOutcome {
    // The 2026-12-07 bot finding: the chat-level send switch is dead-channel-true for bots, so only
    // the contact's sndReady may gate a bot send.
    if (recipient.isBot && !recipient.sndReady) return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.SEND_DISABLED)
    when (chatState(recipient.contactId)) {
      PopopxEcoDirectChatState.NO_CHAT -> return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.NO_ACTIVE_CHAT)
      PopopxEcoDirectChatState.SEND_DISABLED -> return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.SEND_DISABLED)
      PopopxEcoDirectChatState.SEND_ENABLED -> Unit
    }
    if (!gate.allows(PopopxMembershipAction.SEND_MESSAGE)) {
      return PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.MEMBER_REQUIRED)
    }
    return if (deliver(recipient, body)) PopopxEcoMessageOutcome.Sent
    else PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.SEND_REFUSED)
  }
}

/** The live contact directory: every active 1:1 chat's contact, nothing else. */
fun popopxEcoRecipientDirectory(): List<PopopxEcoRecipient> =
  ChatModel.chats.value.mapNotNull { chat ->
    val direct = chat.chatInfo as? ChatInfo.Direct ?: return@mapNotNull null
    val contact = direct.contact
    PopopxEcoRecipient(
      contactId = contact.contactId,
      displayName = contact.displayName,
      localAlias = contact.localAlias,
      active = contact.active,
      isBot = contact.isBot,
      sndReady = contact.sndReady,
    )
  }

fun popopxEcoDirectChatState(contactId: Long): PopopxEcoDirectChatState {
  val chat = ChatModel.getContactChat(contactId) ?: return PopopxEcoDirectChatState.NO_CHAT
  return if (chat.chatInfo.sendMsgEnabled) PopopxEcoDirectChatState.SEND_ENABLED else PopopxEcoDirectChatState.SEND_DISABLED
}

/** The FFI send, spelled exactly like `PopopxEcoHostSender.sendUplink`. */
internal suspend fun popopxEcoDeliverDirect(contactId: Long, text: String): Boolean {
  val chat = ChatModel.getContactChat(contactId) ?: return false
  val cInfo = chat.chatInfo
  val rhId = chat.remoteHostId
  val items = ChatModel.controller.apiSendMessages(
    rh = rhId,
    type = cInfo.chatType,
    id = cInfo.apiId,
    scope = cInfo.groupChatScope(),
    sendAsGroup = cInfo.sendAsGroup,
    live = false,
    ttl = null,
    sign = false,
    composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(text), mapOf()))
  )
  if (items.isNullOrEmpty()) return false
  for (item in items) ChatModel.chatsContext.addChatItem(rhId, item.chatInfo, item.chatItem)
  return true
}
