package chat.popopx.common.mesh

import androidx.compose.runtime.mutableStateOf
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactAddressPlan
import chat.popopx.common.model.ConnectionPlan
import chat.popopx.common.model.CreatedConnLink
import chat.popopx.common.model.InvitationLinkPlan
import chat.popopx.common.model.PendingContactConnection
import chat.popopx.common.model.PlanResolveMode
import chat.popopx.common.model.popopxChatLink
import chat.popopx.common.platform.Log
import chat.popopx.common.signal.PopopxSilentChatMask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class PopopxBlindRelayInvitation(
  val fullInvitationLink: String,
  val shortInvitationLink: String?,
  val connectionId: Long,
)

data class PopopxBlindRelayMintedQueue(
  val beaconId: String,
  val fullInvitationLink: String,
  val deliveryHeader: PopopxMeshSMPDeliveryHeader,
  val expiresAtMillis: Long,
  val reused: Boolean = false,
  val shortInvitationLink: String? = null,
)

interface PopopxBlindRelayHostBackend {
  suspend fun createInvitation(): PopopxBlindRelayInvitation?

  suspend fun connect(fullInvitationLink: String): Long?

  suspend fun publishPendingConnection(connectionId: Long)

  suspend fun awaitTemporaryContact(
    connectionId: Long,
    fullInvitationLink: String,
    timeoutMillis: Long,
  ): Long?

  suspend fun sendText(contactId: Long, text: String): List<Long>

  suspend fun deleteInternalItems(contactId: Long, itemIds: List<Long>): Boolean

  suspend fun deleteContact(contactId: Long): Boolean

  suspend fun deleteConnection(connectionId: Long): Boolean

  suspend fun cleanupTemporaryLeg(
    fullInvitationLink: String,
    shortInvitationLink: String?,
    connectionId: Long?,
    contactId: Long?,
  ): Boolean
}

internal fun popopxBlindRelayRouteTokens(
  fullLink: String?,
  shortLink: String?,
  header: PopopxMeshSMPDeliveryHeader? = null,
): Set<String> {
  val tokens = LinkedHashSet<String>()
  fun addLink(link: String?) {
    val trimmed = link?.trim()?.takeIf { it.isNotEmpty() } ?: return
    tokens += trimmed
    val chatLink = popopxChatLink(trimmed)
    if (chatLink.isNotEmpty()) tokens += chatLink
  }
  addLink(fullLink)
  addLink(shortLink)
  val resolved = header ?: fullLink?.trim()?.takeIf { it.isNotEmpty() }?.let {
    PopopxMeshBridgeHeaderBuilder.header(it)
  }
  if (resolved != null && resolved.isValid) {
    val relay = resolved.relayAddress.trim()
    val hasQueue = resolved.queueID?.trim()?.isNotEmpty() == true ||
      PopopxMeshBridgeHeaderBuilder.queueID(relay) != null
    if (hasQueue) tokens += relay
    PopopxMeshBlindRelayBridge.resolveQueueId(resolved)?.let { tokens += it }
  }
  return tokens
}

internal fun popopxLinkMatchesRouteTokens(link: String?, tokens: Set<String>): Boolean {
  if (tokens.isEmpty()) return false
  val trimmed = link?.trim()?.takeIf { it.isNotEmpty() } ?: return false
  if (trimmed in tokens) return true
  val chatLink = popopxChatLink(trimmed)
  if (chatLink in tokens) return true
  val separator = trimmed.indexOf('#')
  if (separator > 0 && trimmed.substring(0, separator) in tokens) return true
  return false
}

/** Production host backend reusing the existing high-level chat commands with their quiet variants. */
class PopopxChatBlindRelayHostBackend(
  private val remoteHostId: () -> Long? = { ChatModel.currentUser.value?.remoteHostId },
  private val pollIntervalMillis: Long = 100L,
) : PopopxBlindRelayHostBackend {
  private val lock = Any()
  private val pendingConnections = HashMap<Long, PendingContactConnection>()

  override suspend fun createInvitation(): PopopxBlindRelayInvitation? {
    val rhId = remoteHostId()
    val created = try {
      ChatModel.controller.apiAddContactQuiet(rhId, incognito = true)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_invitation_failed reason=${e::class.simpleName}")
      null
    } ?: return null
    val link = created.first
    val connection = created.second
    val full = link.connFullLink.trim()
    if (full.isEmpty()) {
      Log.w("POPOPX_MESH", "bridge_anonymous_invitation_failed reason=empty_link conn=${connection.pccConnId}")
      deleteConnection(connection.pccConnId)
      return null
    }
    synchronized(lock) { pendingConnections[connection.pccConnId] = connection }
    val short = link.connShortLink?.trim()?.takeIf { it.isNotEmpty() }
    return PopopxBlindRelayInvitation(
      fullInvitationLink = full,
      shortInvitationLink = short,
      connectionId = connection.pccConnId,
    )
  }

  override suspend fun connect(fullInvitationLink: String): Long? {
    val rhId = remoteHostId()
    val link = resolveAnonymousConnectLink(rhId, fullInvitationLink) ?: return null
    val connection = try {
      ChatModel.controller.apiConnectQuiet(rhId, incognito = true, link)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_connect_failed reason=${e::class.simpleName}")
      null
    } ?: return null
    synchronized(lock) { pendingConnections[connection.pccConnId] = connection }
    return connection.pccConnId
  }

  private suspend fun resolveAnonymousConnectLink(
    rhId: Long?,
    recipientLink: String,
  ): CreatedConnLink? {
    val link = recipientLink.trim()
    if (link.isEmpty()) {
      Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_failed reason=empty_link")
      return null
    }
    if (PopopxMeshFullInvitationLink.looksLikeLink(link)) return CreatedConnLink(link, null)
    val plan = try {
      // inProgress=false suppresses retry/error dialogs: anonymous bridge delivery must stay silent.
      ChatModel.controller.apiConnectPlan(
        rhId,
        link,
        resolveMode = PlanResolveMode.PRMUnknown,
        inProgress = mutableStateOf(false),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_failed reason=${e::class.simpleName}")
      return null
    } ?: run {
      Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_failed reason=unresolved")
      return null
    }
    val resolved = when (val branch = plan.connectionPlan) {
      is ConnectionPlan.InvitationLink -> branch.invitationLinkPlan is InvitationLinkPlan.Ok
      is ConnectionPlan.ContactAddress -> branch.contactAddressPlan is ContactAddressPlan.Ok
      else -> false
    }
    if (!resolved) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_connect_plan_rejected branch=${plan.connectionPlan::class.simpleName}",
      )
      return null
    }
    return plan.connLink.takeIf { it.connFullLink.trim().isNotEmpty() } ?: run {
      Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_rejected branch=empty_conn_link")
      null
    }
  }

  override suspend fun publishPendingConnection(connectionId: Long) {
    val connection = synchronized(lock) { pendingConnections.remove(connectionId) } ?: return
    val rhId = remoteHostId()
    try {
      withContext(Dispatchers.Main) {
        ChatModel.chatsContext.updateContactConnection(rhId, connection)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_publish_failed conn=$connectionId reason=${e::class.simpleName}")
    }
  }

  override suspend fun awaitTemporaryContact(
    connectionId: Long,
    fullInvitationLink: String,
    timeoutMillis: Long,
  ): Long? {
    val started = System.currentTimeMillis()
    val deadline = if (timeoutMillis <= 0L) {
      started
    } else if (started > Long.MAX_VALUE - timeoutMillis) {
      Long.MAX_VALUE
    } else {
      started + timeoutMillis
    }
    while (true) {
      val match = findTemporaryContact(connectionId, fullInvitationLink)
      if (match != null && match.sndReady) return match.contactId
      if (System.currentTimeMillis() >= deadline) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_contact_timeout conn=$connectionId found=${if (match != null) 1 else 0}",
        )
        return null
      }
      delay(pollIntervalMillis.coerceAtLeast(1L))
    }
  }

  private fun findTemporaryContact(connectionId: Long, fullInvitationLink: String): Contact? {
    var linkMatch: Contact? = null
    for (chat in ChatModel.chats.value) {
      val direct = chat.chatInfo as? ChatInfo.Direct ?: continue
      val contact = direct.contact
      if (contact.activeConn?.connId == connectionId) return contact
      if (contact.contactId > 0L && popopxLinkMatchesRouteTokens(contact.contactLink, setOf(fullInvitationLink.trim()))) {
        if (contact.sndReady) return contact
        if (linkMatch == null) linkMatch = contact
      }
    }
    return linkMatch
  }

  override suspend fun sendText(contactId: Long, text: String): List<Long> =
    PopopxMeshBridgeProductionDelivery.sendTextToContact(contactId, text)

  override suspend fun deleteInternalItems(contactId: Long, itemIds: List<Long>): Boolean =
    PopopxMeshBridgeProductionDelivery.deleteInternalItems(contactId, itemIds)

  override suspend fun deleteContact(contactId: Long): Boolean {
    if (contactId <= 0L) return true
    val rhId = remoteHostId()
    val chatInfoId = ChatModel.getContactChat(contactId)?.chatInfo?.id
    val ok = try {
      ChatModel.controller.apiDeleteContactQuiet(rhId, contactId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delete_contact_failed contact=$contactId reason=${e::class.simpleName}")
      false
    }
    if (ok && chatInfoId != null) {
      withContext(Dispatchers.Main) {
        ChatModel.chatsContext.removeChat(rhId, chatInfoId)
      }
    }
    if (!ok && ChatModel.getContactChat(contactId) != null) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delete_contact_deferred contact=$contactId")
      return false
    }
    return true
  }

  override suspend fun deleteConnection(connectionId: Long): Boolean {
    if (connectionId <= 0L) return true
    val rhId = remoteHostId()
    val rowId = findConnectionRowId(connectionId)
    val ok = try {
      ChatModel.controller.apiDeleteConnectionQuiet(rhId, connectionId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_delete_connection_failed conn=$connectionId reason=${e::class.simpleName}",
      )
      false
    }
    if (ok && rowId != null) {
      withContext(Dispatchers.Main) {
        ChatModel.chatsContext.removeChat(rhId, rowId)
      }
    }
    if (!ok && findConnectionRowId(connectionId) != null) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delete_connection_deferred conn=$connectionId")
      return false
    }
    return true
  }

  private fun findConnectionRowId(connectionId: Long): String? =
    ChatModel.chats.value.firstOrNull { chat ->
      val info = chat.chatInfo as? ChatInfo.ContactConnection ?: return@firstOrNull false
      info.contactConnection.pccConnId == connectionId
    }?.chatInfo?.id

  override suspend fun cleanupTemporaryLeg(
    fullInvitationLink: String,
    shortInvitationLink: String?,
    connectionId: Long?,
    contactId: Long?,
  ): Boolean {
    val tokens = popopxBlindRelayRouteTokens(fullInvitationLink, shortInvitationLink)
    val rhId = remoteHostId()
    var unresolved = false
    val chats = ChatModel.chats.value.toList()
    for (chat in chats) {
      when (val info = chat.chatInfo) {
        is ChatInfo.Direct -> {
          val contact = info.contact
          val matches = (contactId != null && contact.contactId == contactId) ||
            (connectionId != null && contact.activeConn?.connId == connectionId) ||
            popopxLinkMatchesRouteTokens(contact.contactLink, tokens)
          if (matches && !deleteContact(contact.contactId)) unresolved = true
        }
        is ChatInfo.ContactConnection -> {
          val connection = info.contactConnection
          val link = connection.connLinkInv
          val matches = (connectionId != null && connection.pccConnId == connectionId) ||
            popopxLinkMatchesRouteTokens(link?.connFullLink, tokens) ||
            popopxLinkMatchesRouteTokens(link?.connShortLink, tokens)
          if (matches && !deleteConnection(connection.pccConnId)) unresolved = true
        }
        is ChatInfo.ContactRequest -> {
          val request = info.contactRequest
          if (!popopxLinkMatchesRouteTokens(request.profile.contactLink, tokens)) continue
          val ok = try {
            ChatModel.controller.apiRejectContactRequestQuiet(rhId, request.contactRequestId)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w(
              "POPOPX_MESH",
              "bridge_anonymous_reject_request_failed request=${request.contactRequestId} reason=${e::class.simpleName}",
            )
            false
          }
          if (ok) {
            withContext(Dispatchers.Main) {
              ChatModel.chatsContext.removeChat(rhId, request.id)
            }
          } else {
            unresolved = true
          }
        }
        else -> Unit
      }
    }
    return !unresolved
  }
}

/**
 * Host side of the two production blind-relay legs:
 * - anonymous delivery: connect a temporary incognito SMP leg, hide it by route/id masks, send the
 *   sealed carrier, and delete the temporary leg afterwards;
 * - dynamic reply queues: mint one incognito invitation queue per registered beacon and release it
 *   after the delivery ACK or TTL expiry.
 */
class PopopxBlindRelayProductionHost(
  private val backend: PopopxBlindRelayHostBackend,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  deliveryTtlMillis: Long = 60_000L,
  private val contactReadyTimeoutMillis: Long = 30_000L,
  private val scope: CoroutineScope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_MESH", "bridge_anonymous_scope_failed reason=${error::class.simpleName}")
    },
  ),
) {
  private enum class Kind { Delivery, Reply }

  private class Lease(
    val id: Long,
    val kind: Kind,
    val beaconId: String?,
    val fullLink: String,
    val shortLink: String?,
    val deliveryHeader: PopopxMeshSMPDeliveryHeader,
    val routeTokens: Set<String>,
    var expiresAtMillis: Long,
    var connectionId: Long? = null,
    var contactId: Long? = null,
    var releasing: Boolean = false,
    var active: Boolean = false,
  )

  private val deliveryTtlMillis: Long = deliveryTtlMillis.coerceAtLeast(1L)
  private val lock = Any()
  private val lifecycleMutex = Mutex()
  private var nextLeaseId = 1L
  private val deliveries = LinkedHashMap<Long, Lease>()
  private val replyQueues = LinkedHashMap<String, Lease>()
  private val anonymousHandler: PopopxAnonymousSMPDelivering = PopopxAnonymousSMPHandler { text, to ->
    deliverAnonymousText(text, to)
  }

  fun handler(): PopopxAnonymousSMPDelivering = anonymousHandler

  suspend fun deliverAnonymousText(
    text: String,
    to: PopopxMeshSMPDeliveryHeader,
  ): Result<String> {
    if (!to.isValid) return Result.failure(PopopxMeshBridgeError.InvalidDeliveryHeader)
    val trimmed = text.trim()
    if (trimmed.isEmpty() ||
      trimmed.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_CARRIER_TEXT_BYTES
    ) return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    val recipientLink = to.recipientKey.trim()
    val recipientHeader = resolveRecipientHeader(to, recipientLink)
    if (recipientHeader == null) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_delivery_failed reason=no_connectable_link bytes=${trimmed.encodeToByteArray().size}",
      )
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    val lease = synchronized(lock) {
      Lease(
        id = nextLeaseId++,
        kind = Kind.Delivery,
        beaconId = null,
        fullLink = recipientLink,
        shortLink = null,
        deliveryHeader = recipientHeader,
        routeTokens = popopxBlindRelayRouteTokens(recipientLink, null, recipientHeader),
        expiresAtMillis = nowMillis() + deliveryTtlMillis,
        active = true,
      ).also {
        deliveries[it.id] = it
        syncRoutesLocked()
      }
    }
    val outcome = try {
      val delivered = withTimeoutOrNull(deliveryTtlMillis) {
        executeDelivery(lease, recipientLink, text, trimmed.encodeToByteArray().size)
      }
      delivered ?: run {
        Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=timeout")
        Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=${e::class.simpleName}")
      Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    } finally {
      withContext(NonCancellable) {
        cleanupLease(lease, "delivery_complete")
      }
    }
    return outcome
  }

  private fun resolveRecipientHeader(
    to: PopopxMeshSMPDeliveryHeader,
    recipientLink: String,
  ): PopopxMeshSMPDeliveryHeader? {
    if (recipientLink.isEmpty() ||
      recipientLink.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_FULL_LINK_BYTES
    ) return null
    val header = PopopxMeshBridgeHeaderBuilder.header(recipientLink) ?: return null
    if (!header.isValid) return null
    val relay = header.relayAddress.trim()
    val hasQueue = header.queueID?.trim()?.isNotEmpty() == true ||
      PopopxMeshBridgeHeaderBuilder.queueID(relay) != null
    // Short links carry a connectable one-time queue; host-only placeholder relays without one stay invalid.
    if (!hasQueue && PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(recipientLink) == null) return null
    val queueId = PopopxMeshBlindRelayBridge.resolveQueueId(header) ?: return null
    if (!PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(recipientLink, relay, queueId)) return null
    if (relay != to.relayAddress.trim()) return null
    if (PopopxMeshBlindRelayBridge.resolveQueueId(to) != queueId) return null
    return header
  }

  private suspend fun executeDelivery(
    lease: Lease,
    recipientLink: String,
    text: String,
    textBytes: Int,
  ): Result<String> {
    val connectionId = backend.connect(recipientLink)
    if (connectionId == null || connectionId <= 0L) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=connect_failed")
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    synchronized(lock) { lease.connectionId = connectionId }
    PopopxSilentChatMask.maskConnection(connectionId)
    try {
      backend.publishPendingConnection(connectionId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_delivery_failed reason=publish_failed conn=$connectionId",
      )
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    val contactId = backend.awaitTemporaryContact(
      connectionId,
      recipientLink,
      contactReadyTimeoutMillis,
    )
    if (contactId == null || contactId <= 0L) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=contact_not_ready conn=$connectionId")
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    synchronized(lock) { lease.contactId = contactId }
    PopopxSilentChatMask.maskContact(contactId)
    val itemIds = try {
      backend.sendText(contactId, text)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_delivery_failed reason=send_error contact=$contactId error=${e::class.simpleName}",
      )
      emptyList()
    }
    if (itemIds.isEmpty()) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=send_failed contact=$contactId")
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    val internalCleaned = try {
      backend.deleteInternalItems(contactId, itemIds)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_internal_cleanup_failed contact=$contactId reason=${e::class.simpleName}",
      )
      false
    }
    if (!internalCleaned) {
      Log.w("POPOPX_MESH", "bridge_anonymous_internal_cleanup_deferred contact=$contactId items=${itemIds.size}")
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_sent conn=$connectionId contact=$contactId items=${itemIds.size} bytes=$textBytes",
    )
    return Result.success("smp-anon-$contactId-${itemIds.last()}")
  }

  suspend fun mintReplyQueue(beaconId: String, expiresAtMillis: Long): PopopxBlindRelayMintedQueue? =
    lifecycleMutex.withLock {
      val id = beaconId.trim()
      val now = nowMillis()
      if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(id) || expiresAtMillis <= now) return@withLock null
      val existing = synchronized(lock) { replyQueues[id] }
      if (existing != null && !existing.releasing && existing.expiresAtMillis > now) {
        synchronized(lock) {
          if (expiresAtMillis > existing.expiresAtMillis) existing.expiresAtMillis = expiresAtMillis
        }
        return@withLock PopopxBlindRelayMintedQueue(
          beaconId = id,
          fullInvitationLink = existing.fullLink,
          deliveryHeader = existing.deliveryHeader,
          expiresAtMillis = existing.expiresAtMillis,
          reused = true,
          shortInvitationLink = existing.shortLink,
        )
      }
      if (existing != null) {
        if (!cleanupLease(existing, "expired_before_mint")) return@withLock null
      }
      val invitation = try {
        backend.createInvitation()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "bridge_anonymous_mint_failed reason=${e::class.simpleName}")
        null
      } ?: run {
        Log.w("POPOPX_MESH", "bridge_anonymous_mint_failed reason=invitation_unavailable beacon=$id")
        return@withLock null
      }
      val fullLink = invitation.fullInvitationLink.trim()
      val shortLink = invitation.shortInvitationLink?.trim()?.takeIf { it.isNotEmpty() }
      val header = resolveMintedHeader(fullLink)
      if (header == null) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_mint_failed reason=invalid_invitation_link beacon=$id conn=${invitation.connectionId}",
        )
        withContext(NonCancellable) {
          cleanupMintFailure(fullLink, shortLink, invitation.connectionId)
        }
        return@withLock null
      }
      val lease = Lease(
        id = synchronized(lock) { nextLeaseId++ },
        kind = Kind.Reply,
        beaconId = id,
        fullLink = fullLink,
        shortLink = shortLink,
        deliveryHeader = header,
        routeTokens = popopxBlindRelayRouteTokens(fullLink, shortLink, header),
        expiresAtMillis = expiresAtMillis,
        connectionId = invitation.connectionId,
      )
      synchronized(lock) {
        replyQueues[id] = lease
        syncRoutesLocked()
      }
      PopopxSilentChatMask.maskConnection(invitation.connectionId)
      val published = try {
        backend.publishPendingConnection(invitation.connectionId)
        true
      } catch (e: CancellationException) {
        withContext(NonCancellable) { cleanupLease(lease, "mint_cancelled") }
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_mint_failed reason=publish_failed beacon=$id conn=${invitation.connectionId}",
        )
        withContext(NonCancellable) { cleanupLease(lease, "publish_failed") }
        false
      }
      if (!published) return@withLock null
      Log.i(
        "POPOPX_MESH",
        "bridge_anonymous_minted beacon=$id conn=${invitation.connectionId} reused=0 expires_at=$expiresAtMillis",
      )
      PopopxBlindRelayMintedQueue(
        beaconId = id,
        fullInvitationLink = fullLink,
        deliveryHeader = header,
        expiresAtMillis = expiresAtMillis,
        reused = false,
        shortInvitationLink = shortLink,
      )
    }

  private fun resolveMintedHeader(fullLink: String): PopopxMeshSMPDeliveryHeader? {
    if (fullLink.isEmpty() ||
      fullLink.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_FULL_LINK_BYTES
    ) return null
    val header = PopopxMeshBridgeHeaderBuilder.header(fullLink) ?: return null
    if (!header.isValid) return null
    val relay = header.relayAddress.trim()
    val hasQueue = header.queueID?.trim()?.isNotEmpty() == true ||
      PopopxMeshBridgeHeaderBuilder.queueID(relay) != null
    if (!hasQueue) return null
    val queueId = PopopxMeshBlindRelayBridge.resolveQueueId(header) ?: return null
    if (!PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(fullLink, relay, queueId)) return null
    return header
  }

  private suspend fun cleanupMintFailure(
    fullLink: String,
    shortLink: String?,
    connectionId: Long,
  ) {
    val deleted = try {
      backend.deleteConnection(connectionId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_mint_cleanup_failed reason=${e::class.simpleName}")
      false
    }
    val leg = try {
      backend.cleanupTemporaryLeg(fullLink, shortLink, connectionId, null)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_mint_cleanup_failed reason=${e::class.simpleName}")
      false
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_cleanup kind=reply reason=mint_failed cleaned=${if (deleted && leg) 1 else 0}",
    )
  }

  suspend fun releaseReplyQueue(beaconId: String): Boolean = lifecycleMutex.withLock {
    val id = beaconId.trim()
    val lease = synchronized(lock) { replyQueues[id] } ?: return@withLock false
    val cleaned = cleanupLease(lease, "released")
    if (cleaned) {
      Log.i("POPOPX_MESH", "bridge_anonymous_released beacon=$id cleaned=1")
    }
    cleaned
  }

  fun bindInboundReply(contactId: Long, beaconId: String) {
    val id = beaconId.trim()
    if (contactId <= 0L || id.isEmpty()) return
    var connectionId: Long? = null
    val matched = synchronized(lock) {
      val lease = replyQueues[id] ?: return
      if (lease.releasing) return
      lease.contactId = contactId
      connectionId = lease.connectionId
      true
    }
    if (matched) {
      connectionId?.let { PopopxSilentChatMask.maskConnection(it) }
      PopopxSilentChatMask.maskContact(contactId)
      Log.i("POPOPX_MESH", "bridge_anonymous_inbound beacon=$id contact=$contactId")
    }
  }

  fun onInboundContact(connectionId: Long?, contactId: Long, contactLink: String?): Boolean {
    var matched = false
    var connectionToMask: Long? = null
    var contactToMask: Long? = null
    synchronized(lock) {
      val all = deliveries.values + replyQueues.values
      for (lease in all) {
        if (lease.releasing) continue
        val matches = (connectionId != null && lease.connectionId == connectionId) ||
          popopxLinkMatchesRouteTokens(contactLink, lease.routeTokens)
        if (!matches) continue
        matched = true
        if (connectionId != null && connectionId > 0L) {
          lease.connectionId = connectionId
          connectionToMask = connectionId
        }
        if (contactId > 0L) {
          lease.contactId = contactId
          contactToMask = contactId
        }
      }
    }
    connectionToMask?.let { PopopxSilentChatMask.maskConnection(it) }
    contactToMask?.let { PopopxSilentChatMask.maskContact(it) }
    return matched
  }

  suspend fun prune(nowMillis: Long = nowMillis()): Int = lifecycleMutex.withLock {
    var cleaned = 0
    val expiredReplies = synchronized(lock) {
      replyQueues.values.filter { it.releasing || it.expiresAtMillis <= nowMillis }.toList()
    }
    for (lease in expiredReplies) {
      if (cleanupLease(lease, if (lease.releasing) "retry" else "ttl_expired")) cleaned += 1
    }
    val expiredDeliveries = synchronized(lock) {
      deliveries.values.filter {
        !it.active && (it.releasing || it.expiresAtMillis <= nowMillis)
      }.toList()
    }
    for (lease in expiredDeliveries) {
      if (cleanupLease(lease, if (lease.releasing) "retry" else "ttl_expired")) cleaned += 1
    }
    cleaned
  }

  fun clear() {
    val all = takeAllForClear()
    if (all.isEmpty()) return
    scope.launch {
      withContext(NonCancellable) { cleanupCleared(all) }
    }
  }

  suspend fun clearAndCleanup() {
    val all = takeAllForClear()
    if (all.isEmpty()) return
    cleanupCleared(all)
  }

  private fun takeAllForClear(): List<Lease> {
    return synchronized(lock) {
      val all = (deliveries.values + replyQueues.values).toList()
      deliveries.clear()
      replyQueues.clear()
      for (lease in all) {
        lease.releasing = true
        lease.active = false
      }
      syncRoutesLocked()
      for (lease in all) {
        lease.connectionId?.let { PopopxSilentChatMask.unmaskConnection(it) }
        lease.contactId?.let { PopopxSilentChatMask.unmaskContact(it) }
      }
      all
    }
  }

  private suspend fun cleanupCleared(all: List<Lease>) {
    for (lease in all) {
      try {
        val connectionId = lease.connectionId
        val contactId = lease.contactId
        if (contactId != null && contactId > 0L) {
          backend.deleteContact(contactId)
        } else if (connectionId != null && connectionId > 0L) {
          backend.deleteConnection(connectionId)
        }
        backend.cleanupTemporaryLeg(lease.fullLink, lease.shortLink, connectionId, contactId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "bridge_anonymous_clear_cleanup_failed reason=${e::class.simpleName}")
      }
    }
    Log.i("POPOPX_MESH", "bridge_anonymous_clear count=${all.size}")
  }

  private suspend fun cleanupLease(lease: Lease, reason: String): Boolean {
    var connectionId: Long? = null
    var contactId: Long? = null
    val wasDelivery = lease.kind == Kind.Delivery
    synchronized(lock) {
      lease.releasing = true
      if (wasDelivery) lease.active = false
      connectionId = lease.connectionId
      contactId = lease.contactId
      syncRoutesLocked()
    }
    var coreCleaned = true
    try {
      if (contactId != null && contactId > 0L) {
        coreCleaned = backend.deleteContact(contactId)
      } else if (connectionId != null && connectionId > 0L) {
        coreCleaned = backend.deleteConnection(connectionId)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_cleanup_delete_failed reason=${e::class.simpleName}")
      coreCleaned = false
    }
    val legCleaned = try {
      backend.cleanupTemporaryLeg(lease.fullLink, lease.shortLink, connectionId, contactId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_cleanup_leg_failed reason=${e::class.simpleName}")
      false
    }
    val cleaned = coreCleaned && legCleaned
    val kindLabel = if (wasDelivery) "delivery" else "reply"
    if (cleaned) {
      removeLease(lease)
      Log.i(
        "POPOPX_MESH",
        "bridge_anonymous_cleanup kind=$kindLabel reason=$reason cleaned=1 " +
          "conn=${connectionId ?: 0L} contact=${contactId ?: 0L}",
      )
    } else {
      synchronized(lock) {
        lease.releasing = true
        syncRoutesLocked()
      }
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_cleanup kind=$kindLabel reason=$reason cleaned=0 deferred=1 " +
          "conn=${connectionId ?: 0L} contact=${contactId ?: 0L}",
      )
    }
    return cleaned
  }

  private fun removeLease(lease: Lease) {
    synchronized(lock) {
      when (lease.kind) {
        Kind.Delivery -> deliveries.remove(lease.id)
        Kind.Reply -> if (lease.beaconId != null && replyQueues[lease.beaconId] === lease) {
          replyQueues.remove(lease.beaconId)
        }
      }
      val connectionId = lease.connectionId
      if (connectionId != null) {
        val stillUsed = (deliveries.values + replyQueues.values).any { it.connectionId == connectionId }
        if (!stillUsed) PopopxSilentChatMask.unmaskConnection(connectionId)
      }
      val contactId = lease.contactId
      if (contactId != null) {
        val stillUsed = (deliveries.values + replyQueues.values).any { it.contactId == contactId }
        if (!stillUsed) PopopxSilentChatMask.unmaskContact(contactId)
      }
      syncRoutesLocked()
    }
  }

  private fun syncRoutesLocked() {
    val routes = LinkedHashSet<String>()
    for (lease in deliveries.values) routes += lease.routeTokens
    for (lease in replyQueues.values) routes += lease.routeTokens
    PopopxSilentChatMask.replaceBlindRelayRoutes(routes)
  }

  fun activeDeliveryCount(): Int = synchronized(lock) { deliveries.size }

  fun activeReplyQueueCount(): Int = synchronized(lock) { replyQueues.size }

  companion object {
    val shared: PopopxBlindRelayProductionHost by lazy {
      PopopxBlindRelayProductionHost(PopopxChatBlindRelayHostBackend())
    }
  }
}
