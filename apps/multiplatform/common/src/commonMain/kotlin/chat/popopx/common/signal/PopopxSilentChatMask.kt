package chat.popopx.common.signal

import chat.popopx.common.model.ChatInfo
import kotlinx.coroutines.flow.MutableStateFlow

// The visibility half of the one-time redemption leg (2026-12-08 defect: pasting a redemption code
// left a visible "contact" conversation in the main chat list, plus a "new contact connected"
// notification). iOS never shows that leg because its gate sits on user-action choke points; the
// Kotlin binding reaches the model through the same host calls an ordinary contact uses, so the
// rows exist and must be hidden where the lists are rendered.
//
// This is the SAME shape the server-configuration chat already has (`popopxServerConfigHiddenChat`,
// cfgsec): the row stays in the model because routing, ACK delivery and deletion need it, but every
// list surface filters it out and the unread/notification paths skip it. The rows are then deleted
// for real when the leg ends (settle, send failure, or timeout), so nothing accumulates.
//
// The mask itself carries no persistence: a process killed mid-leg keeps the pending table
// (`PopopxSignalKeys.PENDING_REDEEMS`), and `loadIfNeeded` re-masks the connection ids it restores.
// A contact id is only known once `contactConnected` fires; a process killed between the temp
// contact's creation and that event can leave one visible contact — the same leftover iOS has, and
// the 180 s connect timeout's cleanup when the app is running.
//
// Thread-safety: MutableStateFlow so the router (background coroutines) and recomposition (main)
// never race on a plain set; `.value` in-place mutation is replaced by immutable copies.

object PopopxSilentChatMask {
  private val connections = MutableStateFlow<Set<Long>>(emptySet())
  private val contacts = MutableStateFlow<Set<Long>>(emptySet())

  fun maskConnection(connId: Long) {
    connections.value = connections.value + connId
  }

  fun unmaskConnection(connId: Long) {
    connections.value = connections.value - connId
  }

  /** The active connection id of the temp contact is masked too: the Direct branch checks both. */
  fun maskContact(contactId: Long) {
    contacts.value = contacts.value + contactId
  }

  fun unmaskContact(contactId: Long) {
    contacts.value = contacts.value - contactId
  }

  fun hidesConnection(connId: Long): Boolean = connId in connections.value

  fun hidesContact(contactId: Long): Boolean = contactId in contacts.value

  /** Test/`PanicWipe`-style reset; production legs always unmask their own ids on terminal paths. */
  fun clear() {
    connections.value = emptySet()
    contacts.value = emptySet()
  }
}

/**
 * Whether this chat row must be invisible. The [ChatInfo.ContactConnection] row of the accepted
 * one-time link is keyed by its `pccConnId`; the [ChatInfo.Direct] row of the temp contact is keyed
 * by its contact id, with the active connection id as the second chance on both branches (the row
 * can arrive before the contact is).
 */
fun popopxHidesSilentChat(cInfo: ChatInfo): Boolean = when (cInfo) {
  is ChatInfo.ContactConnection -> PopopxSilentChatMask.hidesConnection(cInfo.contactConnection.pccConnId)
  is ChatInfo.Direct ->
    PopopxSilentChatMask.hidesContact(cInfo.contact.contactId) ||
      cInfo.contact.activeConn?.connId?.let { PopopxSilentChatMask.hidesConnection(it) } == true
  else -> false
}
