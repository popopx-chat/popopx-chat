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
// Two kinds of hidden ids, and the difference is what a terminal leg does with them:
// * the LIVE masks — ids of a leg that is still running; a leg that ends clears its own entries;
// * the RETIRED tombstones (2026-12-08 P0) — ids of a leg that has ENDED. They are pushed in by
//   the router after the host was asked to delete the rows, persist in
//   `PopopxSignalKeys.TOMBSTONES`, and are loaded back by `loadIfNeeded` on the next launch. A row
//   or async event still naming one of them (a `Deleted`-status contact record the host re-sent,
//   a chat-list reload that read the pre-delete snapshot, an event racing the removal) stays
//   invisible forever. That durability is the point: the in-memory masks alone expire with the
//   process, which is exactly how the "deleted" ghost row reached the home list on a restart.
//
// Thread-safety: MutableStateFlow so the router (background coroutines) and recomposition (main)
// never race on a plain set; `.value` in-place mutation is replaced by immutable copies.

object PopopxSilentChatMask {
  private val connections = MutableStateFlow<Set<Long>>(emptySet())
  private val contacts = MutableStateFlow<Set<Long>>(emptySet())
  private val retiredConnections = MutableStateFlow<Set<Long>>(emptySet())
  private val retiredContacts = MutableStateFlow<Set<Long>>(emptySet())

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

  /**
   * Replaces the retired table wholesale — the router is its only writer, and a full replacement
   * keeps this object free of a second storage contract (the router already owns loading, capping
   * and saving it). Called on start-up and after every retirement.
   */
  fun setRetired(contactIds: Set<Long>, connectionIds: Set<Long>) {
    retiredContacts.value = contactIds
    retiredConnections.value = connectionIds
  }

  fun hidesConnection(connId: Long): Boolean =
    connId in connections.value || connId in retiredConnections.value

  fun hidesContact(contactId: Long): Boolean =
    contactId in contacts.value || contactId in retiredContacts.value

  /** Test/`PanicWipe`-style reset. Memory only: the persisted table is the router's to wipe. */
  fun clear() {
    connections.value = emptySet()
    contacts.value = emptySet()
    retiredConnections.value = emptySet()
    retiredContacts.value = emptySet()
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
