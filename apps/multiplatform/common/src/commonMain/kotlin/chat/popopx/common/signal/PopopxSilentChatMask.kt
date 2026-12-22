package chat.popopx.common.signal

import chat.popopx.common.mesh.PopopxMeshRelayContactsStore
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
  private data class ConnectionContact(val contactId: Long, val ready: Boolean)

  private val lock = Any()
  private val connections = MutableStateFlow<Set<Long>>(emptySet())
  private val contacts = MutableStateFlow<Set<Long>>(emptySet())
  private val requests = MutableStateFlow<Set<Long>>(emptySet())
  private val retiredConnections = MutableStateFlow<Set<Long>>(emptySet())
  private val retiredContacts = MutableStateFlow<Set<Long>>(emptySet())
  private val blindRelayRoutes = MutableStateFlow<Set<String>>(emptySet())
  private val connectionContacts = MutableStateFlow<Map<Long, ConnectionContact>>(emptyMap())
  private val readyContacts = MutableStateFlow<Set<Long>>(emptySet())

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

  fun maskRequest(contactRequestId: Long) {
    if (contactRequestId <= 0L) return
    synchronized(lock) { requests.value = requests.value + contactRequestId }
  }

  fun unmaskRequest(contactRequestId: Long) {
    if (contactRequestId <= 0L) return
    synchronized(lock) { requests.value = requests.value - contactRequestId }
  }

  fun hidesRequest(contactRequestId: Long): Boolean =
    contactRequestId > 0L && contactRequestId in requests.value

  /**
   * Readiness observed on the raw contact stream for a temporary blind-relay connection. The
   * temporary Direct row is intentionally absent from ChatModel (or arrives late), so the host must
   * not depend on scanning `ChatModel.chats` to learn that the anonymous leg is send-ready.
   */
  fun markConnectionContact(connectionId: Long, contactId: Long, ready: Boolean) {
    if (connectionId <= 0L || contactId <= 0L) return
    synchronized(lock) {
      val previous = connectionContacts.value[connectionId]
      val alreadyReady = previous?.contactId == contactId &&
        (previous.ready || contactId in readyContacts.value)
      val effectiveReady = ready || alreadyReady
      val updated = connectionContacts.value + (connectionId to ConnectionContact(contactId, effectiveReady))
      connectionContacts.value = updated
      if (effectiveReady) readyContacts.value = readyContacts.value + contactId
    }
  }

  fun markContactReady(contactId: Long, ready: Boolean = true) {
    if (contactId <= 0L) return
    synchronized(lock) {
      val effectiveReady = ready || contactId in readyContacts.value
      if (effectiveReady) readyContacts.value = readyContacts.value + contactId
      val updated = connectionContacts.value.mapValues { (_, entry) ->
        if (entry.contactId == contactId && entry.ready != effectiveReady) {
          entry.copy(ready = effectiveReady)
        } else {
          entry
        }
      }
      connectionContacts.value = updated
    }
  }

  fun blindRelayContactForConnection(connectionId: Long): Long? {
    if (connectionId <= 0L) return null
    return connectionContacts.value[connectionId]?.contactId
  }

  fun blindRelayReadyContactForConnection(connectionId: Long): Long? {
    if (connectionId <= 0L) return null
    val entry = connectionContacts.value[connectionId] ?: return null
    return entry.contactId.takeIf { entry.ready || it in readyContacts.value }
  }

  fun isContactReady(contactId: Long): Boolean =
    contactId > 0L && contactId in readyContacts.value

  fun isBlindRelayContact(contactId: Long): Boolean =
    contactId > 0L && (
      contactId in readyContacts.value ||
        connectionContacts.value.values.any { it.contactId == contactId }
      )

  fun clearConnectionContact(connectionId: Long?) {
    if (connectionId == null || connectionId <= 0L) return
    synchronized(lock) {
      val entry = connectionContacts.value[connectionId] ?: return
      val remaining = connectionContacts.value - connectionId
      connectionContacts.value = remaining
      if (remaining.values.none { it.contactId == entry.contactId }) {
        readyContacts.value = readyContacts.value - entry.contactId
      }
    }
  }

  fun clearContactReadiness(contactId: Long?) {
    if (contactId == null || contactId <= 0L) return
    synchronized(lock) {
      readyContacts.value = readyContacts.value - contactId
      val updated = connectionContacts.value.mapValues { (_, entry) ->
        if (entry.contactId == contactId) entry.copy(ready = false) else entry
      }
      connectionContacts.value = updated
    }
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

  /**
   * Route tokens (full link, short link, queue id, or a relay address that carries a queue) of a
   * blind relay connection. Never add a bare host-only short-link relay address: that would hide
   * unrelated rows sharing the same host. Memory-only live masks; the owner replaces the union
   * while leases are active so two concurrent legs cannot unmask each other.
   */
  fun addBlindRelayRoutes(routes: Iterable<String?>) {
    val normalized = routes.mapNotNull { normalizeBlindRelayRoute(it) }.toSet()
    if (normalized.isEmpty()) return
    blindRelayRoutes.value = blindRelayRoutes.value + normalized
  }

  fun replaceBlindRelayRoutes(routes: Iterable<String?>) {
    blindRelayRoutes.value = routes.mapNotNull { normalizeBlindRelayRoute(it) }.toSet()
  }

  fun addBlindRelayRoute(route: String?) {
    val normalized = normalizeBlindRelayRoute(route) ?: return
    blindRelayRoutes.value = blindRelayRoutes.value + normalized
  }

  fun removeBlindRelayRoutes(routes: Iterable<String?>) {
    val normalized = routes.mapNotNull { normalizeBlindRelayRoute(it) }.toSet()
    if (normalized.isEmpty()) return
    blindRelayRoutes.value = blindRelayRoutes.value - normalized
  }

  fun removeBlindRelayRoute(route: String?) {
    val normalized = normalizeBlindRelayRoute(route) ?: return
    blindRelayRoutes.value = blindRelayRoutes.value - normalized
  }

  fun clearBlindRelayRoutes() {
    blindRelayRoutes.value = emptySet()
  }

  fun hidesBlindRelayRoute(route: String?): Boolean {
    val normalized = normalizeBlindRelayRoute(route) ?: return false
    return normalized in blindRelayRoutes.value
  }

  /** Test/`PanicWipe`-style reset. Memory only: the persisted table is the router's to wipe. */
  fun clear() {
    synchronized(lock) {
      connections.value = emptySet()
      contacts.value = emptySet()
      requests.value = emptySet()
      retiredConnections.value = emptySet()
      retiredContacts.value = emptySet()
      blindRelayRoutes.value = emptySet()
      connectionContacts.value = emptyMap()
      readyContacts.value = emptySet()
    }
  }

  private fun normalizeBlindRelayRoute(route: String?): String? =
    route?.trim()?.takeIf { it.isNotEmpty() }
}

private fun contactLinkMatchesBlindRoute(link: String?): Boolean {
  if (link.isNullOrBlank()) return false
  if (PopopxSilentChatMask.hidesBlindRelayRoute(link)) return true
  val normalized = link.trim()
  val separator = normalized.indexOf('#')
  if (separator > 0 && PopopxSilentChatMask.hidesBlindRelayRoute(normalized.substring(0, separator))) return true
  return false
}

/**
 * Whether this chat row must be invisible. The [ChatInfo.ContactConnection] row of the accepted
 * one-time link is keyed by its `pccConnId`; the [ChatInfo.Direct] row of the temp contact is keyed
 * by its contact id, with the active connection id as the second chance on both branches (the row
 * can arrive before the contact is). Blind-relay temp legs additionally hide by route token because
 * their contact/connection rows can arrive under ids the host has not observed yet.
 */
fun popopxHidesSilentChat(cInfo: ChatInfo): Boolean = when (cInfo) {
  is ChatInfo.ContactConnection ->
    PopopxSilentChatMask.hidesConnection(cInfo.contactConnection.pccConnId) ||
      contactLinkMatchesBlindRoute(cInfo.contactConnection.connLinkInv?.connFullLink) ||
      contactLinkMatchesBlindRoute(cInfo.contactConnection.connLinkInv?.connShortLink)
  is ChatInfo.Direct ->
    PopopxSilentChatMask.hidesContact(cInfo.contact.contactId) ||
      PopopxMeshRelayContactsStore.shared.isRelayContact(cInfo.contact.contactId) ||
      cInfo.contact.activeConn?.connId?.let { PopopxSilentChatMask.hidesConnection(it) } == true ||
      contactLinkMatchesBlindRoute(cInfo.contact.contactLink)
  is ChatInfo.ContactRequest ->
    PopopxSilentChatMask.hidesRequest(cInfo.contactRequest.contactRequestId) ||
      contactLinkMatchesBlindRoute(cInfo.contactRequest.profile.contactLink)
  else -> false
}
