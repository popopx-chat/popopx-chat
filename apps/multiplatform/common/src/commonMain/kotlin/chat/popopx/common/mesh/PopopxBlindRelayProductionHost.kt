package chat.popopx.common.mesh

import androidx.compose.runtime.mutableStateOf
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ConnStatus
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactAddressPlan
import chat.popopx.common.model.ContactShortLinkData
import chat.popopx.common.model.ConnectionPlan
import chat.popopx.common.model.CreatedConnLink
import chat.popopx.common.model.InvitationLinkPlan
import chat.popopx.common.model.PendingContactConnection
import chat.popopx.common.model.PlanResolveMode
import chat.popopx.common.model.PopopxDomain
import chat.popopx.common.model.popopxChatLink
import chat.popopx.common.platform.Log
import chat.popopx.common.signal.PopopxSilentChatMask
import chat.popopx.common.signal.PopopxSilentSignalingRouter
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

sealed class PopopxBlindRelayDeliveryRoute {
  data class Temporary(
    val contactId: Long,
    val connectionId: Long? = null,
  ) : PopopxBlindRelayDeliveryRoute()

  data class DirectSent(
    val contactId: Long,
    val itemIds: List<Long>,
  ) : PopopxBlindRelayDeliveryRoute()

  data class Failed(val reason: String) : PopopxBlindRelayDeliveryRoute()
}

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

  suspend fun rejectContactRequests(requestIds: Set<Long>): Boolean = true

  /**
   * Resolves the recipient link into a prepared temporary contact or an existing direct contact.
   * Returning null keeps the legacy pending-connection leg (used by older fakes).
   */
  suspend fun prepareDelivery(
    recipientLink: String,
    text: String,
  ): PopopxBlindRelayDeliveryRoute? = null

  suspend fun awaitPreparedContact(contactId: Long, timeoutMillis: Long): Long? =
    contactId.takeIf { it > 0L }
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

internal fun popopxIsStaleAnonymousRelayTarget(
  contactId: Long,
  activeAnonymousLeg: Boolean,
  hiddenContact: Boolean,
  premaskedRelay: Boolean,
  relayContact: Boolean,
): Boolean {
  if (contactId <= 0L || activeAnonymousLeg) return false
  return hiddenContact || premaskedRelay || relayContact
}

private fun popopxIsTransientRelayReplanFailure(route: PopopxBlindRelayDeliveryRoute): Boolean =
  route is PopopxBlindRelayDeliveryRoute.Failed &&
    (route.reason == "unresolved" || route.reason == "plan_error")

internal suspend fun popopxRouteKnownRelayTarget(
  contact: Contact?,
  branch: String,
  allowRetry: Boolean,
  isStaleTarget: (Long) -> Boolean,
  cleanupStaleTarget: suspend (Contact) -> Boolean,
  replan: suspend () -> PopopxBlindRelayDeliveryRoute,
  sendDirect: suspend (Contact) -> PopopxBlindRelayDeliveryRoute,
  replanAttempts: Int = 3,
  replanDelayMillis: Long = 2_000L,
  replanSleep: suspend (Long) -> Unit = { delay(it) },
): PopopxBlindRelayDeliveryRoute {
  val target = contact ?: return PopopxBlindRelayDeliveryRoute.Failed("missing_contact")
  if (!isStaleTarget(target.contactId)) return sendDirect(target)
  Log.w(
    "POPOPX_MESH",
    "bridge_anonymous_known_stale branch=$branch contact=${target.contactId}",
  )
  if (!allowRetry) {
    Log.w(
      "POPOPX_MESH",
      "bridge_anonymous_direct_rejected branch=$branch contact=${target.contactId} reason=stale_relay",
    )
    return PopopxBlindRelayDeliveryRoute.Failed("stale_relay_contact")
  }
  val cleaned = try {
    cleanupStaleTarget(target)
  } catch (e: CancellationException) {
    throw e
  } catch (e: Throwable) {
    Log.w(
      "POPOPX_MESH",
      "bridge_anonymous_stale_cleanup_failed branch=$branch contact=${target.contactId} " +
        "reason=${e::class.simpleName}",
    )
    false
  }
  Log.i(
    "POPOPX_MESH",
    "bridge_anonymous_stale_cleanup branch=$branch contact=${target.contactId} " +
      "cleaned=${if (cleaned) 1 else 0}",
  )
  val attempts = replanAttempts.coerceAtLeast(1)
  var route: PopopxBlindRelayDeliveryRoute =
    PopopxBlindRelayDeliveryRoute.Failed("unresolved")
  for (attempt in 1..attempts) {
    route = replan()
    if (!popopxIsTransientRelayReplanFailure(route)) return route
    if (attempt == attempts) break
    val waitMillis = replanDelayMillis.coerceAtLeast(0L) * attempt
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_stale_replan_retry branch=$branch attempt=$attempt/$attempts " +
        "reason=${(route as PopopxBlindRelayDeliveryRoute.Failed).reason.take(32)} " +
        "wait_ms=$waitMillis",
    )
    if (waitMillis > 0L) replanSleep(waitMillis)
  }
  return route
}

/** Production host backend reusing the existing high-level chat commands with their quiet variants. */
class PopopxChatBlindRelayHostBackend(
  private val remoteHostId: () -> Long? = { ChatModel.currentUser.value?.remoteHostId },
  private val pollIntervalMillis: Long = 100L,
  private val activeAnonymousLeg: (Long) -> Boolean = { contactId ->
    PopopxBlindRelayProductionHost.shared.isAnonymousRelayLeg(contactId)
  },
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

  override suspend fun prepareDelivery(
    recipientLink: String,
    text: String,
  ): PopopxBlindRelayDeliveryRoute {
    val link = recipientLink.trim()
    if (link.isEmpty()) {
      Log.w("POPOPX_MESH", "bridge_anonymous_prepare_failed reason=empty_link")
      return PopopxBlindRelayDeliveryRoute.Failed("empty_link")
    }
    return planDelivery(remoteHostId(), link, text, allowRetry = true)
  }

  private suspend fun planDelivery(
    rhId: Long?,
    link: String,
    text: String,
    allowRetry: Boolean,
  ): PopopxBlindRelayDeliveryRoute {
    val plan = try {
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
      return PopopxBlindRelayDeliveryRoute.Failed("plan_error")
    } ?: run {
      Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_failed reason=unresolved")
      return PopopxBlindRelayDeliveryRoute.Failed("unresolved")
    }
    return when (val connectionPlan = plan.connectionPlan) {
      is ConnectionPlan.InvitationLink -> when (val branch = connectionPlan.invitationLinkPlan) {
        is InvitationLinkPlan.Ok -> {
          val data = branch.contactSLinkData_
          if (data == null) {
            Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_rejected branch=invitation_no_data")
            PopopxBlindRelayDeliveryRoute.Failed("invitation_no_data")
          } else {
            prepareTemporary(rhId, plan.connLink, data, plan.planPopopxName?.nameDomain)
          }
        }
        is InvitationLinkPlan.Known -> routeKnownContact(
          rhId,
          branch.contact,
          text,
          "invitation_known",
          allowRetry,
          link,
        )
        else -> rejectAnonymousPlan("invitation", branch::class.simpleName ?: "unknown")
      }
      is ConnectionPlan.ContactAddress -> when (val branch = connectionPlan.contactAddressPlan) {
        is ContactAddressPlan.Ok -> {
          val data = branch.contactSLinkData_
          if (data == null) {
            Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_rejected branch=contact_no_data")
            PopopxBlindRelayDeliveryRoute.Failed("contact_no_data")
          } else {
            prepareTemporary(rhId, plan.connLink, data, plan.planPopopxName?.nameDomain)
          }
        }
        is ContactAddressPlan.Known -> routeKnownContact(
          rhId,
          branch.contact,
          text,
          "address_known",
          allowRetry,
          link,
        )
        is ContactAddressPlan.ContactViaAddress -> routeKnownContact(
          rhId,
          branch.contact,
          text,
          "address_via",
          allowRetry,
          link,
        )
        else -> rejectAnonymousPlan("contact", branch::class.simpleName ?: "unknown")
      }
      else -> rejectAnonymousPlan("other", connectionPlan::class.simpleName ?: "unknown")
    }
  }

  private suspend fun routeKnownContact(
    rhId: Long?,
    contact: Contact?,
    text: String,
    branch: String,
    allowRetry: Boolean,
    link: String,
  ): PopopxBlindRelayDeliveryRoute =
    popopxRouteKnownRelayTarget(
      contact = contact,
      branch = branch,
      allowRetry = allowRetry,
      isStaleTarget = ::isStaleAnonymousTarget,
      cleanupStaleTarget = ::cleanupStaleAnonymousTarget,
      replan = { planDelivery(rhId, link, text, allowRetry = false) },
      sendDirect = { target -> sendDirect(rhId, target, text, branch) },
    )

  private fun isStaleAnonymousTarget(contactId: Long): Boolean =
    popopxIsStaleAnonymousRelayTarget(
      contactId = contactId,
      activeAnonymousLeg = activeAnonymousLeg(contactId),
      hiddenContact = PopopxSilentChatMask.hidesContactWithoutPremask(contactId),
      premaskedRelay = PopopxSilentChatMask.isPremaskedRelayContact(contactId),
      relayContact = PopopxMeshRelayContactsStore.shared.isRelayContact(contactId),
    )

  private suspend fun cleanupStaleAnonymousTarget(contact: Contact): Boolean {
    val contactId = contact.contactId
    val connectionId = contact.activeConn?.connId?.takeIf { it > 0L }
    try {
      PopopxSilentSignalingRouter.shared.retireAnonymousRelayIds(contactId, connectionId)
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_stale_retire_failed contact=$contactId reason=${e::class.simpleName}",
      )
    }
    val contactDeleted = try {
      deleteContact(contactId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_stale_delete_contact_failed contact=$contactId reason=${e::class.simpleName}",
      )
      false
    }
    val connectionDeleted = if (connectionId != null) {
      try {
        deleteConnection(connectionId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_stale_delete_connection_failed contact=$contactId conn=$connectionId " +
            "reason=${e::class.simpleName}",
        )
        false
      }
    } else {
      true
    }
    val legCleaned = try {
      cleanupTemporaryLeg(contact.contactLink ?: "", null, connectionId, contactId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_stale_cleanup_leg_failed contact=$contactId reason=${e::class.simpleName}",
      )
      false
    }
    if (!contactDeleted || !connectionDeleted || !legCleaned) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_stale_cleanup_deferred contact=$contactId conn=${connectionId ?: 0L} " +
          "contact_deleted=${if (contactDeleted) 1 else 0} " +
          "conn_deleted=${if (connectionDeleted) 1 else 0} " +
          "leg_cleaned=${if (legCleaned) 1 else 0}",
      )
    }
    return contactDeleted && connectionDeleted && legCleaned
  }

  private fun rejectAnonymousPlan(kind: String, branch: String): PopopxBlindRelayDeliveryRoute {
    Log.w("POPOPX_MESH", "bridge_anonymous_connect_plan_rejected branch=$kind/$branch")
    return PopopxBlindRelayDeliveryRoute.Failed("$kind/${branch.take(32)}")
  }

  private suspend fun prepareTemporary(
    rhId: Long?,
    connLink: CreatedConnLink,
    data: ContactShortLinkData,
    verifiedDomain: PopopxDomain?,
  ): PopopxBlindRelayDeliveryRoute {
    val preparedChat = try {
      ChatModel.controller.apiPrepareContactQuiet(rhId, connLink, data, verifiedDomain)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_prepare_failed reason=${e::class.simpleName}")
      null
    } ?: run {
      Log.w("POPOPX_MESH", "bridge_anonymous_prepare_failed reason=prepare_unavailable")
      return PopopxBlindRelayDeliveryRoute.Failed("prepare_unavailable")
    }
    val preparedContact = (preparedChat.chatInfo as? ChatInfo.Direct)?.contact
    val contactId = preparedContact?.contactId ?: 0L
    if (preparedContact == null || contactId <= 0L) {
      Log.w("POPOPX_MESH", "bridge_anonymous_prepare_failed reason=invalid_prepared_chat")
      return PopopxBlindRelayDeliveryRoute.Failed("invalid_prepared_chat")
    }
    val preparedConn = preparedContact.activeConn?.connId?.takeIf { it > 0L }
    PopopxSilentChatMask.maskContact(contactId)
    preparedConn?.let {
      PopopxSilentChatMask.maskConnection(it)
      PopopxSilentChatMask.markConnectionContact(it, contactId, ready = preparedContact.sndReady)
    }
    PopopxSilentChatMask.markContactReady(contactId, ready = preparedContact.sndReady)
    try {
      withContext(Dispatchers.Main) {
        if (ChatModel.getContactChat(contactId) == null) {
          ChatModel.chatsContext.addChat(
            Chat(
              remoteHostId = rhId ?: preparedChat.remoteHostId,
              chatInfo = preparedChat.chatInfo,
              chatItems = emptyList(),
            ),
          )
        } else {
          ChatModel.chatsContext.updateChatInfo(rhId, preparedChat.chatInfo)
        }
      }
    } catch (e: CancellationException) {
      withContext(NonCancellable) { cleanupPreparedContact(rhId, contactId, preparedConn) }
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_prepare_failed reason=add_chat_failed contact=$contactId")
      withContext(NonCancellable) { cleanupPreparedContact(rhId, contactId, preparedConn) }
      return PopopxBlindRelayDeliveryRoute.Failed("add_chat_failed")
    }
    val started = try {
      ChatModel.controller.apiConnectPreparedContactQuiet(rhId, contactId, incognito = true, msg = null)
    } catch (e: CancellationException) {
      withContext(NonCancellable) { cleanupPreparedContact(rhId, contactId, preparedConn) }
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_connect_failed contact=$contactId reason=${e::class.simpleName}",
      )
      null
    }
    if (started == null) {
      Log.w("POPOPX_MESH", "bridge_anonymous_connect_failed contact=$contactId reason=start_unavailable")
      withContext(NonCancellable) { cleanupPreparedContact(rhId, contactId, preparedConn) }
      return PopopxBlindRelayDeliveryRoute.Failed("connect_prepared_unavailable")
    }
    val startedConn = started.activeConn ?: preparedContact.activeConn
    val connectionId = startedConn?.connId?.takeIf { it > 0L }
    val ready = started.sndReady ||
      startedConn?.connStatus == ConnStatus.SndReady ||
      startedConn?.connStatus == ConnStatus.Ready
    connectionId?.let {
      PopopxSilentChatMask.maskConnection(it)
      PopopxSilentChatMask.markConnectionContact(it, contactId, ready = ready)
    }
    PopopxSilentChatMask.maskContact(contactId)
    PopopxSilentChatMask.markContactReady(contactId, ready = ready)
    try {
      withContext(Dispatchers.Main) {
        ChatModel.chatsContext.updateContact(rhId, started)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_prepare_update_failed contact=$contactId reason=${e::class.simpleName}",
      )
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_prepared contact=$contactId conn=${connectionId ?: 0L} " +
        "ready=${if (ready) 1 else 0}",
    )
    return PopopxBlindRelayDeliveryRoute.Temporary(contactId, connectionId)
  }

  private suspend fun cleanupPreparedContact(
    rhId: Long?,
    contactId: Long,
    connectionId: Long? = null,
  ) {
    if (contactId <= 0L) return
    val chatInfoId = ChatModel.getContactChat(contactId)?.chatInfo?.id
    var ok = try {
      ChatModel.controller.apiDeleteContactQuiet(rhId, contactId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_prepare_cleanup_failed contact=$contactId reason=${e::class.simpleName}",
      )
      false
    }
    var connectionOk = true
    if (connectionId != null && connectionId > 0L && ok) {
      connectionOk = try {
        ChatModel.controller.apiDeleteConnectionQuiet(rhId, connectionId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_prepare_cleanup_connection_failed contact=$contactId conn=$connectionId " +
            "reason=${e::class.simpleName}",
        )
        false
      }
    }
    if (!ok && connectionId != null && connectionId > 0L) {
      try {
        connectionOk = ChatModel.controller.apiDeleteConnectionQuiet(rhId, connectionId)
        ok = ChatModel.controller.apiDeleteContactQuiet(rhId, contactId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_prepare_cleanup_retry_failed contact=$contactId conn=$connectionId " +
            "reason=${e::class.simpleName}",
        )
      }
    }
    ok = ok && connectionOk
    if (ok) {
      if (chatInfoId != null) {
        withContext(Dispatchers.Main) {
          ChatModel.chatsContext.removeChat(rhId, chatInfoId)
        }
      }
      connectionId?.let {
        PopopxSilentChatMask.clearConnectionContact(it)
        PopopxSilentChatMask.unmaskConnection(it)
      }
      PopopxSilentChatMask.clearContactReadiness(contactId)
      PopopxSilentChatMask.unmaskContact(contactId)
    } else {
      Log.w("POPOPX_MESH", "bridge_anonymous_prepare_cleanup_deferred contact=$contactId")
    }
  }

  private suspend fun sendDirect(
    rhId: Long?,
    contact: Contact,
    text: String,
    branch: String,
  ): PopopxBlindRelayDeliveryRoute {
    val contactId = contact.contactId
    if (contactId <= 0L) {
      Log.w("POPOPX_MESH", "bridge_anonymous_direct_rejected branch=$branch reason=invalid_contact")
      return PopopxBlindRelayDeliveryRoute.Failed("invalid_contact")
    }
    if (isStaleAnonymousTarget(contactId)) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_direct_rejected branch=$branch contact=$contactId reason=stale_relay",
      )
      return PopopxBlindRelayDeliveryRoute.Failed("stale_relay_contact")
    }
    if (ChatModel.getContactChat(contactId) == null) {
      try {
        withContext(Dispatchers.Main) {
          ChatModel.chatsContext.addChat(
            Chat(
              remoteHostId = rhId,
              chatInfo = ChatInfo.Direct(contact),
              chatItems = emptyList(),
            ),
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_direct_rejected branch=$branch contact=$contactId " +
            "reason=${e::class.simpleName}",
        )
        return PopopxBlindRelayDeliveryRoute.Failed("add_chat_failed")
      }
    }
    val itemIds = try {
      PopopxMeshBridgeProductionDelivery.sendTextToContact(contactId, text)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_direct_send_failed branch=$branch contact=$contactId reason=${e::class.simpleName}",
      )
      emptyList()
    }
    if (itemIds.isEmpty()) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_direct_send_failed branch=$branch contact=$contactId items=0",
      )
      return PopopxBlindRelayDeliveryRoute.Failed("direct_send_failed")
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_direct branch=$branch contact=$contactId items=${itemIds.size}",
    )
    return PopopxBlindRelayDeliveryRoute.DirectSent(contactId, itemIds)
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
    if (PopopxMeshBridgeHeaderBuilder.isInvitationShortLink(link)) return CreatedConnLink(link, null)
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
      val trackedContact = PopopxSilentChatMask.blindRelayReadyContactForConnection(connectionId)
      if (trackedContact != null && trackedContact > 0L) {
        Log.i(
          "POPOPX_MESH",
          "bridge_anonymous_contact_ready conn=$connectionId contact=$trackedContact source=tracker",
        )
        return trackedContact
      }
      val match = findTemporaryContact(connectionId, fullInvitationLink)
      val ready = match != null &&
        (match.sndReady || PopopxSilentChatMask.isContactReady(match.contactId))
      if (match != null && ready) {
        PopopxSilentChatMask.markConnectionContact(connectionId, match.contactId, ready = true)
        Log.i(
          "POPOPX_MESH",
          "bridge_anonymous_contact_ready conn=$connectionId contact=${match.contactId} source=model",
        )
        return match.contactId
      }
      if (System.currentTimeMillis() >= deadline) {
        val tracked = PopopxSilentChatMask.blindRelayContactForConnection(connectionId)
        val found = if (ready || tracked != null || match != null) 1 else 0
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_contact_timeout conn=$connectionId found=$found",
        )
        return null
      }
      delay(pollIntervalMillis.coerceAtLeast(1L))
    }
  }

  override suspend fun awaitPreparedContact(contactId: Long, timeoutMillis: Long): Long? {
    if (contactId <= 0L) return null
    val started = System.currentTimeMillis()
    val deadline = if (timeoutMillis <= 0L) {
      started
    } else if (started > Long.MAX_VALUE - timeoutMillis) {
      Long.MAX_VALUE
    } else {
      started + timeoutMillis
    }
    while (true) {
      if (PopopxSilentChatMask.isContactReady(contactId)) {
        Log.i("POPOPX_MESH", "bridge_anonymous_contact_ready contact=$contactId source=tracker")
        return contactId
      }
      val contact = (ChatModel.getContactChat(contactId)?.chatInfo as? ChatInfo.Direct)?.contact
      val status = contact?.activeConn?.connStatus
      val ready = contact != null && (
        contact.sndReady || contact.ready ||
          status == ConnStatus.SndReady || status == ConnStatus.Ready
        )
      if (ready) {
        val connId = contact?.activeConn?.connId?.takeIf { it > 0L }
        connId?.let { PopopxSilentChatMask.markConnectionContact(it, contactId, ready = true) }
        PopopxSilentChatMask.markContactReady(contactId, ready = true)
        Log.i(
          "POPOPX_MESH",
          "bridge_anonymous_contact_ready contact=$contactId conn=${connId ?: 0L} " +
            "source=handle status=${status ?: "none"}",
        )
        return contactId
      }
      if (System.currentTimeMillis() >= deadline) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_contact_timeout contact=$contactId found=${if (contact != null) 1 else 0} " +
            "status=${status ?: "none"}",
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

  override suspend fun rejectContactRequests(requestIds: Set<Long>): Boolean {
    if (requestIds.isEmpty()) return true
    val rhId = remoteHostId()
    var allCleaned = true
    for (requestId in requestIds) {
      if (requestId <= 0L) continue
      val rowId = ChatModel.chats.value.firstOrNull { chat ->
        (chat.chatInfo as? ChatInfo.ContactRequest)?.contactRequest?.contactRequestId == requestId
      }?.chatInfo?.id
      val ok = try {
        ChatModel.controller.apiRejectContactRequestQuiet(rhId, requestId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_reject_request_failed request=$requestId reason=${e::class.simpleName}",
        )
        false
      }
      if (ok) {
        if (rowId != null) {
          withContext(Dispatchers.Main) {
            ChatModel.chatsContext.removeChat(rhId, rowId)
          }
        }
        PopopxSilentChatMask.unmaskRequest(requestId)
      } else {
        allCleaned = false
      }
    }
    return allCleaned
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
          val explicit = (contactId != null && contact.contactId == contactId) ||
            (connectionId != null && contact.activeConn?.connId == connectionId)
          val maskedRoute = PopopxSilentChatMask.hidesContact(contact.contactId) &&
            popopxLinkMatchesRouteTokens(contact.contactLink, tokens)
          if ((explicit || maskedRoute) && !deleteContact(contact.contactId)) unresolved = true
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
          if (!PopopxSilentChatMask.hidesRequest(request.contactRequestId) &&
            !popopxLinkMatchesRouteTokens(request.profile.contactLink, tokens)
          ) continue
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
            PopopxSilentChatMask.unmaskRequest(request.contactRequestId)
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
  deliveryTtlMillis: Long = 180_000L,
  // Slow SMP handshakes have been observed past 60 s; keep anonymous delivery from failing early.
  private val contactReadyTimeoutMillis: Long = 150_000L,
  private val scope: CoroutineScope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_MESH", "bridge_anonymous_scope_failed reason=${error::class.simpleName}")
    },
  ),
  private val onAnonymousRelayIds: (Long?, Long?) -> Unit = { _, _ -> },
  private val onAnonymousSent: (Long) -> Unit = {},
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
    var directTarget: Boolean = false,
    var releasing: Boolean = false,
    var active: Boolean = false,
    var awaitingAck: Boolean = false,
    var hiddenRouteRetained: Boolean = false,
    var replyRetention: Boolean = false,
    var retainedForBeaconId: String? = null,
    val requestIds: MutableSet<Long> = LinkedHashSet(),
  )

  private class InboundTempContact(
    val contactId: Long,
    var connectionId: Long? = null,
    val requestIds: MutableSet<Long> = LinkedHashSet(),
    var releasing: Boolean = false,
  )

  private class PremaskedInboundContact(
    val contactId: Long,
    var connectionId: Long? = null,
    val requestIds: MutableSet<Long> = LinkedHashSet(),
    var expiresAtMillis: Long,
  )

  private val deliveryTtlMillis: Long = deliveryTtlMillis.coerceAtLeast(1L)
  private val lock = Any()
  private val lifecycleMutex = Mutex()
  private var nextLeaseId = 1L
  private val deliveries = LinkedHashMap<Long, Lease>()
  private val replyQueues = LinkedHashMap<String, Lease>()
  private val inboundTemps = LinkedHashMap<Long, InboundTempContact>()
  private val premaskedInbound = LinkedHashMap<Long, PremaskedInboundContact>()
  private val anonymousHandler: PopopxAnonymousSMPDelivering = PopopxAnonymousSMPHandler { text, to ->
    deliverAnonymousText(text, to)
  }

  fun handler(): PopopxAnonymousSMPDelivering = anonymousHandler

  private fun retireAnonymousIds(contactId: Long? = null, connectionId: Long? = null) {
    val normalizedContact = contactId?.takeIf { it > 0L }
    val normalizedConnection = connectionId?.takeIf { it > 0L }
    if (normalizedContact == null && normalizedConnection == null) return
    try {
      onAnonymousRelayIds(normalizedContact, normalizedConnection)
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_retire_failed reason=${e::class.simpleName}")
    }
  }

  private fun notifyAnonymousSent(contactId: Long) {
    if (contactId <= 0L) return
    try {
      onAnonymousSent(contactId)
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_sent_wake_failed contact=$contactId reason=${e::class.simpleName}")
    }
  }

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
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_delivery_failed reason=timeout delivery_ttl_ms=$deliveryTtlMillis",
        )
        Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=${e::class.simpleName}")
      Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    } finally {
      withContext(NonCancellable) {
        if (lease.awaitingAck) {
          retainHiddenRoute(lease)
        } else {
          cleanupLease(lease, "delivery_complete")
        }
      }
    }
    return outcome
  }

  private fun settleSilentDeliveryCommitted(lease: Lease, contactId: Long) {
    synchronized(lock) { lease.awaitingAck = true }
    Log.i(
      "POPOPX_MESH",
      "PopopxBlindRelay: silent delivery acked route=${lease.id} contact=$contactId " +
        "connection=${lease.connectionId ?: 0L}",
    )
  }

  private fun retainHiddenRoute(lease: Lease) {
    val firstRetention = synchronized(lock) {
      lease.awaitingAck = true
      if (lease.kind == Kind.Delivery) lease.active = false
      val first = !lease.hiddenRouteRetained
      lease.hiddenRouteRetained = true
      syncRoutesLocked()
      first
    }
    if (firstRetention) {
      Log.i(
        "POPOPX_MESH",
        "PopopxBlindRelay: hidden route retained route=${lease.id} " +
          "contact=${lease.contactId ?: 0L} connection=${lease.connectionId ?: 0L} awaiting_ack=1",
      )
    }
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
    val prepared = try {
      backend.prepareDelivery(recipientLink, text)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_anonymous_prepare_failed reason=${e::class.simpleName}")
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    if (prepared != null) {
      return when (prepared) {
        is PopopxBlindRelayDeliveryRoute.DirectSent ->
          finishDirectDelivery(lease, prepared, textBytes)
        is PopopxBlindRelayDeliveryRoute.Temporary ->
          deliverPreparedTemporary(lease, prepared, text, textBytes)
        is PopopxBlindRelayDeliveryRoute.Failed -> {
          Log.w(
            "POPOPX_MESH",
            "bridge_anonymous_delivery_failed reason=route_failed detail=${prepared.reason.take(64)}",
          )
          Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
        }
      }
    }
    return executeLegacyDelivery(lease, recipientLink, text, textBytes)
  }

  private suspend fun finishDirectDelivery(
    lease: Lease,
    route: PopopxBlindRelayDeliveryRoute.DirectSent,
    textBytes: Int,
  ): Result<String> {
    val contactId = route.contactId
    if (contactId <= 0L || route.itemIds.isEmpty()) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=direct_send_failed contact=$contactId")
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    synchronized(lock) {
      lease.contactId = contactId
      lease.directTarget = true
      syncRoutesLocked()
    }
    val internalCleaned = try {
      backend.deleteInternalItems(contactId, route.itemIds)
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
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_internal_cleanup_deferred contact=$contactId items=${route.itemIds.size}",
      )
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_sent conn=0 contact=$contactId items=${route.itemIds.size} " +
        "bytes=$textBytes direct=1",
    )
    notifyAnonymousSent(contactId)
    return Result.success("smp-anon-$contactId-${route.itemIds.last()}")
  }

  private suspend fun deliverPreparedTemporary(
    lease: Lease,
    route: PopopxBlindRelayDeliveryRoute.Temporary,
    text: String,
    textBytes: Int,
  ): Result<String> {
    val contactId = route.contactId
    val connectionId = route.connectionId?.takeIf { it > 0L }
    if (contactId <= 0L) {
      Log.w("POPOPX_MESH", "bridge_anonymous_delivery_failed reason=prepare_missing_contact")
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    synchronized(lock) {
      lease.contactId = contactId
      if (connectionId != null) lease.connectionId = connectionId
    }
    retireAnonymousIds(contactId, connectionId)
    connectionId?.let { PopopxSilentChatMask.maskConnection(it) }
    PopopxSilentChatMask.maskContact(contactId)
    val readyContact = backend.awaitPreparedContact(contactId, contactReadyTimeoutMillis)
    if (readyContact == null || readyContact <= 0L) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_delivery_failed reason=contact_not_ready conn=${connectionId ?: 0L} " +
          "contact=$contactId ready_timeout_ms=$contactReadyTimeoutMillis",
      )
      return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    }
    val modelReady = ChatModel.getContactChat(contactId)?.let { chat ->
      (chat.chatInfo as? ChatInfo.Direct)?.contact?.sndReady == true
    } == true
    connectionId?.let {
      PopopxSilentChatMask.markConnectionContact(
        it,
        contactId,
        ready = modelReady || PopopxSilentChatMask.isContactReady(contactId),
      )
    }
    PopopxSilentChatMask.markContactReady(contactId, ready = true)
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
    settleSilentDeliveryCommitted(lease, contactId)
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
    retainHiddenRoute(lease)
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_sent conn=${connectionId ?: 0L} contact=$contactId items=${itemIds.size} " +
        "bytes=$textBytes direct=0",
    )
    notifyAnonymousSent(contactId)
    return Result.success("smp-anon-$contactId-${itemIds.last()}")
  }

  private suspend fun executeLegacyDelivery(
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
    retireAnonymousIds(connectionId = connectionId)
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
    retireAnonymousIds(contactId = contactId)
    val modelReady = ChatModel.getContactChat(contactId)?.let { chat ->
      (chat.chatInfo as? ChatInfo.Direct)?.contact?.sndReady == true
    } == true
    PopopxSilentChatMask.markConnectionContact(
      connectionId,
      contactId,
      ready = modelReady || PopopxSilentChatMask.isContactReady(contactId),
    )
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
    settleSilentDeliveryCommitted(lease, contactId)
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
    retainHiddenRoute(lease)
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_sent conn=$connectionId contact=$contactId items=${itemIds.size} " +
        "bytes=$textBytes direct=0",
    )
    notifyAnonymousSent(contactId)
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
          if (expiresAtMillis > existing.expiresAtMillis) {
            existing.expiresAtMillis = expiresAtMillis
            for (delivery in deliveries.values) {
              if (!delivery.replyRetention || delivery.releasing) continue
              if (delivery.retainedForBeaconId == id || delivery.retainedForBeaconId == null) {
                if (delivery.expiresAtMillis < expiresAtMillis) delivery.expiresAtMillis = expiresAtMillis
              }
            }
          }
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
      retireAnonymousIds(connectionId = invitation.connectionId)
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
    retireAnonymousIds(connectionId = connectionId)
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
      val retainedCleaned = cleanupRetainedDeliveries("reply_released")
      Log.i(
        "POPOPX_MESH",
        "bridge_anonymous_released beacon=$id cleaned=1 retained_cleaned=$retainedCleaned",
      )
    }
    cleaned
  }

  fun isInboundTemporaryRequest(contact: Contact): Boolean {
    if (contact.contactId <= 0L || !contact.active) return false
    if (PopopxBridgeIncomingChats.isBridgeIncoming(contact.contactId)) return false
    if (contact.nextAcceptContactRequest) return true
    if (contact.contactRequestId == null || contact.sndReady) return false
    val status = contact.activeConn?.connStatus ?: return true
    return status == ConnStatus.New || status == ConnStatus.Prepared
  }

  /**
   * Hides the accepted anonymous connection from the first frame, before the relay carrier proves
   * the contact is a relay row. The pre-mask never retires ids or creates inbound temp tracking:
   * the receiver keeps this contact for reverse replies and only hides it permanently once the
   * relay store marks it after carrier routing.
   */
  fun premaskInboundContact(contact: Contact): Boolean {
    val contactId = contact.contactId
    if (contactId <= 0L) return false
    if (!isInboundTemporaryRequest(contact)) return false
    if (PopopxMeshRelayContactsStore.shared.isRelayContact(contactId)) return false
    val connectionId = contact.activeConn?.connId?.takeIf { it > 0L }
    val requestId = contact.contactRequestId?.takeIf { it > 0L }
    val expiresAt = nowMillis() + PREMASK_INBOUND_TTL_MILLIS
    synchronized(lock) {
      val existing = premaskedInbound[contactId]
      if (existing != null) {
        if (existing.connectionId == null && connectionId != null) existing.connectionId = connectionId
        if (requestId != null) existing.requestIds.add(requestId)
        existing.expiresAtMillis = expiresAt
      } else {
        premaskedInbound[contactId] = PremaskedInboundContact(
          contactId = contactId,
          connectionId = connectionId,
          expiresAtMillis = expiresAt,
        ).also { entry -> if (requestId != null) entry.requestIds.add(requestId) }
      }
    }
    PopopxSilentChatMask.premaskRelayIds(contactId, connectionId, requestId)
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_inbound_premasked contact=$contactId conn=${connectionId ?: 0L} " +
        "request=${requestId ?: 0L}",
    )
    return true
  }

  fun isPremaskedInboundContact(contactId: Long): Boolean =
    contactId > 0L && synchronized(lock) { premaskedInbound.containsKey(contactId) }

  fun releasePremaskedInboundContact(contactId: Long, reason: String): Boolean {
    if (contactId <= 0L) return false
    val entry = synchronized(lock) { premaskedInbound.remove(contactId) } ?: return false
    PopopxSilentChatMask.clearPremaskedRelayIds(
      contactId = entry.contactId,
      connectionId = entry.connectionId,
      requestId = null,
    )
    for (requestId in entry.requestIds) {
      PopopxSilentChatMask.clearPremaskedRelayIds(requestId = requestId)
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_inbound_unpremasked contact=$contactId conn=${entry.connectionId ?: 0L} " +
        "reason=$reason",
    )
    return true
  }

  private fun takeAllPremaskedForClear(): List<PremaskedInboundContact> {
    val all = synchronized(lock) {
      premaskedInbound.values.toList().also { premaskedInbound.clear() }
    }
    for (entry in all) {
      PopopxSilentChatMask.clearPremaskedRelayIds(
        contactId = entry.contactId,
        connectionId = entry.connectionId,
        requestId = null,
      )
      for (requestId in entry.requestIds) {
        PopopxSilentChatMask.clearPremaskedRelayIds(requestId = requestId)
      }
    }
    return all
  }

  /**
   * Tracks an inbound anonymous bridge contact that has no local delivery/reply lease (for example
   * the recipient-side row created when a bridge connects to this node's address). It stays hidden
   * and is deleted after the carrier or acknowledgement has been routed.
   */
  fun markInboundTemporaryContact(contact: Contact): Boolean {
    val contactId = contact.contactId
    if (contactId <= 0L) return false
    if (PopopxBridgeIncomingChats.isBridgeIncoming(contactId)) return false
    val requestLike = isInboundTemporaryRequest(contact)
    val connectionId = contact.activeConn?.connId?.takeIf { it > 0L }
    val requestId = contact.contactRequestId?.takeIf { it > 0L }
    val premasked = synchronized(lock) {
      premaskedInbound[contactId]?.also { entry ->
        if (entry.connectionId == null && connectionId != null) entry.connectionId = connectionId
        if (requestId != null) entry.requestIds.add(requestId)
      }
    }
    if (premasked != null) {
      PopopxSilentChatMask.premaskRelayIds(contactId, connectionId, requestId)
      return false
    }
    var tracked = false
    var learnedConnectionId: Long? = connectionId
    val matched = synchronized(lock) {
      val lease = (deliveries.values + replyQueues.values).firstOrNull {
        !it.releasing && !it.directTarget &&
          ((it.contactId != null && it.contactId == contactId) ||
            (connectionId != null && it.connectionId == connectionId))
      }
      val existing = inboundTemps[contactId]
      if (existing == null && lease == null && !requestLike) return@synchronized false
      if (lease != null) {
        if (lease.connectionId == null && connectionId != null) lease.connectionId = connectionId
        if (lease.connectionId != null) learnedConnectionId = lease.connectionId
        if (lease.contactId == null) lease.contactId = contactId
        if (requestId != null) lease.requestIds.add(requestId)
      } else {
        if (existing != null) {
          if (existing.connectionId == null && connectionId != null) existing.connectionId = connectionId
          if (existing.connectionId != null) learnedConnectionId = existing.connectionId
          if (requestId != null) existing.requestIds.add(requestId)
        } else {
          inboundTemps[contactId] = InboundTempContact(contactId, connectionId).also { temp ->
            if (requestId != null) temp.requestIds.add(requestId)
          }
          tracked = true
        }
      }
      true
    }
    if (!matched) return false
    retireAnonymousIds(contactId, learnedConnectionId)
    connectionId?.let { PopopxSilentChatMask.maskConnection(it) }
    PopopxSilentChatMask.maskContact(contactId)
    requestId?.let { PopopxSilentChatMask.maskRequest(it) }
    if (tracked) {
      Log.i(
        "POPOPX_MESH",
        "bridge_anonymous_inbound_tracked contact=$contactId conn=${connectionId ?: 0L} " +
          "request=${requestId ?: 0L}",
      )
    }
    return true
  }

  fun unmarkInboundTemporaryContact(contactId: Long): Boolean {
    if (contactId <= 0L) return false
    val removed = synchronized(lock) { inboundTemps.remove(contactId) } ?: return false
    val stillLeased = synchronized(lock) {
      (deliveries.values + replyQueues.values).any { !it.releasing && it.contactId == contactId }
    }
    if (!stillLeased) {
      removed.connectionId?.let {
        PopopxSilentChatMask.clearConnectionContact(it)
        PopopxSilentChatMask.unmaskConnection(it)
      }
      PopopxSilentChatMask.clearContactReadiness(contactId)
      PopopxSilentChatMask.unmaskContact(contactId)
    }
    for (requestId in removed.requestIds) {
      val stillRequested = synchronized(lock) {
        (deliveries.values + replyQueues.values).any { requestId in it.requestIds } ||
          inboundTemps.values.any { requestId in it.requestIds }
      }
      if (!stillRequested) PopopxSilentChatMask.unmaskRequest(requestId)
    }
    Log.i("POPOPX_MESH", "bridge_anonymous_inbound_untracked contact=$contactId")
    return true
  }

  fun isInboundTemporaryContact(contactId: Long): Boolean =
    synchronized(lock) { inboundTemps.containsKey(contactId) }

  fun isActiveReplyContact(contactId: Long): Boolean =
    contactId > 0L && synchronized(lock) {
      replyQueues.values.any { !it.releasing && it.contactId == contactId }
    }

  /**
   * True only for anonymous relay transport legs tracked by this host. Established friend chats
   * relaying carriers for someone else must stay visible instead of being hidden as relay contacts.
   */
  fun isAnonymousRelayLeg(contactId: Long): Boolean {
    if (contactId <= 0L) return false
    return synchronized(lock) {
      premaskedInbound.containsKey(contactId) ||
        inboundTemps.containsKey(contactId) ||
        deliveries.values.any { !it.releasing && !it.directTarget && it.contactId == contactId } ||
        replyQueues.values.any { !it.releasing && it.contactId == contactId }
    }
  }

  suspend fun cleanupBridgeControlContact(contactId: Long, reason: String): Boolean =
    cleanupInboundContact(contactId, reason)

  private fun retainReplyChannelLocked(contactId: Long, now: Long): Boolean {
    val activeReplies = replyQueues.values.filter { !it.releasing && it.expiresAtMillis > now }
    if (activeReplies.isEmpty()) return false
    val boundReply = activeReplies.firstOrNull { it.contactId == contactId }
    val ownerBeacon = boundReply?.beaconId ?: activeReplies.singleOrNull()?.beaconId
    val activeExpiry = activeReplies.maxOf { it.expiresAtMillis }
    var keptDelivery = false
    for (delivery in deliveries.values) {
      if (delivery.directTarget || delivery.releasing || delivery.contactId != contactId) continue
      if (!delivery.replyRetention && !delivery.hiddenRouteRetained && !delivery.awaitingAck && !delivery.active) continue
      delivery.replyRetention = true
      if (ownerBeacon != null && delivery.retainedForBeaconId == null) {
        delivery.retainedForBeaconId = ownerBeacon
      }
      if (delivery.expiresAtMillis < activeExpiry) delivery.expiresAtMillis = activeExpiry
      keptDelivery = true
    }
    return boundReply != null || keptDelivery
  }

  private suspend fun cleanupRetainedDeliveries(reason: String): Int {
    val retainedTargets = synchronized(lock) {
      val remainingBeacons = replyQueues.values.mapNotNull { it.beaconId }.toSet()
      deliveries.values.filter { lease ->
        if (lease.releasing || lease.directTarget || lease.active || !lease.replyRetention) {
          return@filter false
        }
        val owner = lease.retainedForBeaconId
        if (owner != null) owner !in remainingBeacons else remainingBeacons.isEmpty()
      }.toList()
    }
    var cleaned = 0
    for (lease in retainedTargets) {
      if (cleanupLease(lease, reason)) {
        cleaned += 1
        Log.i(
          "POPOPX_MESH",
          "PopopxBlindRelay: swept retained route route=${lease.id} contact=${lease.contactId ?: 0L} " +
            "connection=${lease.connectionId ?: 0L} reason=$reason",
        )
      }
    }
    return cleaned
  }

  suspend fun cleanupInboundContact(contactId: Long, reason: String = "inbound"): Boolean {
    if (contactId <= 0L) return false
    return lifecycleMutex.withLock {
      if (reason == "bridge_ack_forwarded" || reason == "reverse_smp_bridge_ack") {
        val kept = synchronized(lock) { retainReplyChannelLocked(contactId, nowMillis()) }
        if (kept) {
          Log.i(
            "POPOPX_MESH",
            "bridge_anonymous_temp_cleanup_kept contact=$contactId reason=$reason reply_queue=1",
          )
          return@withLock false
        }
      }
      val lease = synchronized(lock) {
        (deliveries.values + replyQueues.values).firstOrNull {
          !it.releasing && !it.directTarget && it.contactId == contactId
        }
      }
      if (lease != null) {
        val cleaned = cleanupLease(lease, reason)
        if (cleaned) {
          if (lease.kind == Kind.Reply) cleanupRetainedDeliveries(reason)
          val temp = synchronized(lock) { inboundTemps.remove(contactId) }
          temp?.requestIds?.forEach { requestId ->
            val stillRequested = synchronized(lock) {
              (deliveries.values + replyQueues.values).any { requestId in it.requestIds } ||
                inboundTemps.values.any { requestId in it.requestIds }
            }
            if (!stillRequested) PopopxSilentChatMask.unmaskRequest(requestId)
          }
        }
        Log.i(
          "POPOPX_MESH",
          "bridge_anonymous_inbound_cleanup contact=$contactId reason=$reason matched=1 " +
            "cleaned=${if (cleaned) 1 else 0}",
        )
        return@withLock cleaned
      }
      val temp = synchronized(lock) { inboundTemps[contactId] }
      if (temp != null) {
        val cleaned = cleanupInboundTemp(temp, reason)
        Log.i(
          "POPOPX_MESH",
          "bridge_anonymous_inbound_cleanup contact=$contactId reason=$reason matched=1 " +
            "cleaned=${if (cleaned) 1 else 0} kind=inbound",
        )
        return@withLock cleaned
      }
      if (releasePremaskedInboundContact(contactId, reason)) {
        Log.i(
          "POPOPX_MESH",
          "bridge_anonymous_inbound_cleanup contact=$contactId reason=$reason matched=1 " +
            "cleaned=1 kind=premask",
        )
        return@withLock true
      }
      Log.i(
        "POPOPX_MESH",
        "bridge_anonymous_inbound_cleanup contact=$contactId reason=$reason matched=0",
      )
      false
    }
  }

  /**
   * Deletes a premasked auto-accepted inbound bridge contact whose carrier routed to another
   * contact (or failed). The premask alone only hides the row; without deleting it the accepted
   * temp contact surfaces as a ghost row once the premask is released.
   */
  suspend fun cleanupPremaskedInboundContact(
    contactId: Long,
    connectionId: Long? = null,
    requestId: Long? = null,
    reason: String = "premask_routed",
  ): Boolean {
    if (contactId <= 0L) return false
    var created = false
    val entry = synchronized(lock) {
      val premasked = premaskedInbound[contactId] ?: return@synchronized null
      if (premasked.connectionId == null && connectionId != null && connectionId > 0L) {
        premasked.connectionId = connectionId
      }
      if (requestId != null && requestId > 0L) premasked.requestIds.add(requestId)
      val existing = inboundTemps[contactId]
      if (existing != null) {
        if (existing.connectionId == null && premasked.connectionId != null) {
          existing.connectionId = premasked.connectionId
        }
        if (requestId != null && requestId > 0L) existing.requestIds.add(requestId)
        existing
      } else {
        created = true
        InboundTempContact(contactId, premasked.connectionId).also { temp ->
          premasked.requestIds.forEach { temp.requestIds.add(it) }
          inboundTemps[contactId] = temp
        }
      }
    } ?: return false
    if (created) {
      entry.connectionId?.let { PopopxSilentChatMask.maskConnection(it) }
      PopopxSilentChatMask.maskContact(contactId)
    }
    return lifecycleMutex.withLock {
      val cleaned = cleanupInboundTemp(entry, reason)
      if (created) {
        Log.i(
          "POPOPX_MESH",
          "bridge_anonymous_inbound_cleanup contact=$contactId reason=$reason matched=1 " +
            "cleaned=${if (cleaned) 1 else 0} kind=inbound",
        )
      }
      cleaned
    }
  }

  fun bindInboundReply(contactId: Long, beaconId: String) {
    val id = beaconId.trim()
    if (contactId <= 0L || id.isEmpty()) return
    var connectionId: Long? = null
    val matched = synchronized(lock) {
      val lease = replyQueues[id] ?: return
      if (lease.releasing) return
      lease.contactId = contactId
      val temp = inboundTemps.remove(contactId)
      temp?.let { entry ->
        if (lease.connectionId == null && entry.connectionId != null) lease.connectionId = entry.connectionId
        lease.requestIds.addAll(entry.requestIds)
      }
      for (delivery in deliveries.values) {
        if (delivery.releasing || delivery.directTarget || delivery.contactId != contactId) continue
        if (!delivery.replyRetention && !delivery.hiddenRouteRetained && !delivery.awaitingAck && !delivery.active) continue
        delivery.replyRetention = true
        delivery.retainedForBeaconId = id
        if (delivery.expiresAtMillis < lease.expiresAtMillis) delivery.expiresAtMillis = lease.expiresAtMillis
      }
      connectionId = lease.connectionId
      true
    }
    if (matched) {
      val learnedConnection = connectionId
      retireAnonymousIds(contactId, learnedConnection)
      learnedConnection?.let { PopopxSilentChatMask.maskConnection(it) }
      PopopxSilentChatMask.maskContact(contactId)
      val modelReady = ChatModel.getContactChat(contactId)?.let { chat ->
        (chat.chatInfo as? ChatInfo.Direct)?.contact?.sndReady == true
      } == true
      val ready = modelReady || PopopxSilentChatMask.isContactReady(contactId)
      connectionId?.let { PopopxSilentChatMask.markConnectionContact(it, contactId, ready) }
      PopopxSilentChatMask.markContactReady(contactId, ready)
      Log.i("POPOPX_MESH", "bridge_anonymous_inbound beacon=$id contact=$contactId")
    }
  }

  /**
   * A `PPXID1` frame proves only that the peer can send on its own direction; local readiness must
   * stay tied to this side's core contact state.
   */
  fun onInboundIdentity(contact: Contact): Boolean {
    if (contact.contactId <= 0L) return false
    return onInboundContact(
      contact.activeConn?.connId,
      contact.contactId,
      contact.contactLink,
      ready = contact.sndReady,
    )
  }

  fun onInboundContact(
    connectionId: Long?,
    contactId: Long,
    contactLink: String?,
    ready: Boolean = false,
    requestId: Long? = null,
  ): Boolean {
    var premaskMatched = false
    var premaskContactId: Long? = null
    var premaskConnectionId: Long? = null
    var premaskRequestId: Long? = null
    var matched = false
    var connectionToMask: Long? = null
    var contactToMask: Long? = null
    val requestIdsToMask = LinkedHashSet<Long>()
    synchronized(lock) {
      val premasked = (if (contactId > 0L) premaskedInbound[contactId] else null)
        ?: connectionId?.takeIf { it > 0L }?.let { conn -> premaskedInbound.values.firstOrNull { it.connectionId == conn } }
      if (premasked != null) {
        premaskMatched = true
        premaskContactId = premasked.contactId
        if (connectionId != null && connectionId > 0L) {
          premasked.connectionId = connectionId
        }
        if (requestId != null && requestId > 0L) premasked.requestIds.add(requestId)
        premaskConnectionId = premasked.connectionId
        premaskRequestId = requestId
      }
      if (!premaskMatched) {
        val all = deliveries.values + replyQueues.values
        for (lease in all) {
          if (lease.releasing || lease.directTarget) continue
          val matches = (connectionId != null && connectionId > 0L && lease.connectionId == connectionId) ||
            (contactId > 0L && lease.contactId == contactId) ||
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
          if (requestId != null && requestId > 0L) {
            lease.requestIds.add(requestId)
            requestIdsToMask.add(requestId)
          }
        }
        val temp = if (contactId > 0L) inboundTemps[contactId] else null
        if (temp != null) {
          matched = true
          if (connectionId != null && connectionId > 0L) {
            temp.connectionId = connectionId
            connectionToMask = connectionId
          }
          if (contactId > 0L) contactToMask = contactId
          if (requestId != null && requestId > 0L) {
            temp.requestIds.add(requestId)
            requestIdsToMask.add(requestId)
          }
        }
      }
    }
    if (premaskMatched) {
      PopopxSilentChatMask.premaskRelayIds(premaskContactId, premaskConnectionId, premaskRequestId)
      return true
    }
    if (matched) {
      retireAnonymousIds(contactToMask, connectionToMask)
      connectionToMask?.let { PopopxSilentChatMask.maskConnection(it) }
      contactToMask?.let { PopopxSilentChatMask.maskContact(it) }
      requestIdsToMask.forEach { PopopxSilentChatMask.maskRequest(it) }
      if (contactId > 0L) {
        if (connectionId != null && connectionId > 0L) {
          PopopxSilentChatMask.markConnectionContact(connectionId, contactId, ready)
        } else {
          PopopxSilentChatMask.markContactReady(contactId, ready)
        }
      }
    }
    return matched
  }

  suspend fun prune(nowMillis: Long = nowMillis()): Int = lifecycleMutex.withLock {
    var cleaned = 0
    val expiredReplies = synchronized(lock) {
      replyQueues.values.filter { it.releasing || it.expiresAtMillis <= nowMillis }.toList()
    }
    for (lease in expiredReplies) {
      val reason = if (lease.releasing) "retry" else "ttl_expired"
      if (cleanupLease(lease, reason)) {
        cleaned += 1
        cleaned += cleanupRetainedDeliveries(reason)
      }
    }
    cleaned += cleanupRetainedDeliveries("reply_retired")
    val expiredDeliveries = synchronized(lock) {
      deliveries.values.filter {
        !it.directTarget && !it.active && (it.releasing || it.expiresAtMillis <= nowMillis)
      }.toList()
    }
    for (lease in expiredDeliveries) {
      val reason = if (lease.releasing) "retry" else "ttl_expired"
      if (cleanupLease(lease, reason)) {
        cleaned += 1
        Log.i(
          "POPOPX_MESH",
          "PopopxBlindRelay: swept expired route route=${lease.id} contact=${lease.contactId ?: 0L} " +
            "connection=${lease.connectionId ?: 0L} reason=$reason",
        )
      }
    }
    val pendingInbound = synchronized(lock) {
      inboundTemps.values.filter { it.releasing }.toList()
    }
    for (temp in pendingInbound) {
      if (cleanupInboundTemp(temp, "retry")) cleaned += 1
    }
    val expiredPromasks = synchronized(lock) {
      premaskedInbound.values.filter { it.expiresAtMillis <= nowMillis }.map { it.contactId }
    }
    for (contactId in expiredPromasks) {
      if (releasePremaskedInboundContact(contactId, "ttl_expired")) cleaned += 1
    }
    cleaned
  }

  fun clear() {
    val all = takeAllForClear()
    val temps = takeAllInboundForClear()
    val promasks = takeAllPremaskedForClear()
    if (all.isEmpty() && temps.isEmpty() && promasks.isEmpty()) return
    scope.launch {
      withContext(NonCancellable) {
        cleanupCleared(all)
        cleanupInboundCleared(temps)
      }
    }
  }

  suspend fun clearAndCleanup() {
    val all = takeAllForClear()
    val temps = takeAllInboundForClear()
    val promasks = takeAllPremaskedForClear()
    if (all.isEmpty() && temps.isEmpty() && promasks.isEmpty()) return
    cleanupCleared(all)
    cleanupInboundCleared(temps)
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
        if (lease.directTarget) continue
        lease.connectionId?.let {
          PopopxSilentChatMask.clearConnectionContact(it)
          PopopxSilentChatMask.unmaskConnection(it)
        }
        lease.contactId?.let {
          PopopxSilentChatMask.clearContactReadiness(it)
          PopopxSilentChatMask.unmaskContact(it)
        }
        lease.requestIds.forEach { PopopxSilentChatMask.unmaskRequest(it) }
      }
      all
    }
  }

  private suspend fun cleanupCleared(all: List<Lease>) {
    for (lease in all) {
      if (lease.directTarget) continue
      try {
        val connectionId = lease.connectionId
        val contactId = lease.contactId
        val requestIds = lease.requestIds.toSet()
        if (requestIds.isNotEmpty()) {
          backend.rejectContactRequests(requestIds)
        }
        if (contactId != null && contactId > 0L) {
          var contactCleaned = backend.deleteContact(contactId)
          var connectionCleaned = true
          if (connectionId != null && connectionId > 0L) {
            connectionCleaned = backend.deleteConnection(connectionId)
          }
          if (!contactCleaned && connectionId != null && connectionId > 0L) {
            contactCleaned = backend.deleteContact(contactId)
          }
          if (!contactCleaned || !connectionCleaned) {
            Log.w(
              "POPOPX_MESH",
              "bridge_anonymous_clear_cleanup_deferred contact=$contactId conn=${connectionId ?: 0L}",
            )
          }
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

  private suspend fun cleanupInboundTemp(temp: InboundTempContact, reason: String): Boolean {
    val connectionId = temp.connectionId
    val contactId = temp.contactId
    val requestIds = temp.requestIds.toSet()
    synchronized(lock) { temp.releasing = true }
    var requestsCleaned = true
    if (requestIds.isNotEmpty()) {
      requestsCleaned = try {
        backend.rejectContactRequests(requestIds)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_inbound_reject_failed request=${requestIds.size} reason=${e::class.simpleName}",
        )
        false
      }
    }
    var coreCleaned = true
    try {
      var contactCleaned = true
      var connectionCleaned = true
      contactCleaned = backend.deleteContact(contactId)
      if (connectionId != null && connectionId > 0L) {
        connectionCleaned = backend.deleteConnection(connectionId)
      }
      if (!contactCleaned && connectionId != null && connectionId > 0L) {
        contactCleaned = backend.deleteContact(contactId)
      }
      coreCleaned = contactCleaned && connectionCleaned
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_inbound_delete_failed contact=$contactId reason=${e::class.simpleName}",
      )
      coreCleaned = false
    }
    val cleaned = coreCleaned && requestsCleaned
    if (!cleaned) {
      if (coreCleaned) releasePremaskedInboundContact(contactId, "inbound_temp_cleaned")
      requestIds.forEach { PopopxSilentChatMask.maskRequest(it) }
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_inbound_cleanup_deferred contact=$contactId reason=$reason " +
          "core=${if (coreCleaned) 1 else 0} requests=${if (requestsCleaned) 1 else 0}",
      )
      return false
    }
    synchronized(lock) {
      if (inboundTemps[contactId] === temp) inboundTemps.remove(contactId)
    }
    releasePremaskedInboundContact(contactId, "inbound_temp_cleaned")
    val stillLeased = synchronized(lock) {
      (deliveries.values + replyQueues.values).any { !it.releasing && it.contactId == contactId }
    }
    if (!stillLeased) {
      connectionId?.let {
        PopopxSilentChatMask.clearConnectionContact(it)
        PopopxSilentChatMask.unmaskConnection(it)
      }
      PopopxSilentChatMask.clearContactReadiness(contactId)
      PopopxSilentChatMask.unmaskContact(contactId)
    }
    for (id in requestIds) {
      val stillRequested = synchronized(lock) {
        (deliveries.values + replyQueues.values).any { id in it.requestIds } ||
          inboundTemps.values.any { id in it.requestIds }
      }
      if (!stillRequested) PopopxSilentChatMask.unmaskRequest(id)
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_anonymous_inbound_cleaned contact=$contactId reason=$reason " +
        "conn=${connectionId ?: 0L}",
    )
    return true
  }

  private fun takeAllInboundForClear(): List<InboundTempContact> {
    return synchronized(lock) {
      val all = inboundTemps.values.toList()
      inboundTemps.clear()
      for (temp in all) {
        temp.releasing = true
        temp.connectionId?.let {
          PopopxSilentChatMask.clearConnectionContact(it)
          PopopxSilentChatMask.unmaskConnection(it)
        }
        PopopxSilentChatMask.clearContactReadiness(temp.contactId)
        PopopxSilentChatMask.unmaskContact(temp.contactId)
        temp.requestIds.forEach { PopopxSilentChatMask.unmaskRequest(it) }
      }
      all
    }
  }

  private suspend fun cleanupInboundCleared(all: List<InboundTempContact>) {
    for (temp in all) {
      try {
        if (temp.requestIds.isNotEmpty()) backend.rejectContactRequests(temp.requestIds.toSet())
        var ok = backend.deleteContact(temp.contactId)
        val connectionId = temp.connectionId
        var connectionOk = true
        if (connectionId != null && connectionId > 0L) {
          connectionOk = backend.deleteConnection(connectionId)
        }
        if (!ok && connectionId != null && connectionId > 0L) {
          ok = backend.deleteContact(temp.contactId)
        }
        if (!ok || !connectionOk) {
          Log.w(
            "POPOPX_MESH",
            "bridge_anonymous_clear_inbound_deferred contact=${temp.contactId} conn=${connectionId ?: 0L}",
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "bridge_anonymous_clear_inbound_failed contact=${temp.contactId} reason=${e::class.simpleName}",
        )
      }
    }
    if (all.isNotEmpty()) {
      Log.i("POPOPX_MESH", "bridge_anonymous_clear_inbound count=${all.size}")
    }
  }

  private suspend fun cleanupLease(lease: Lease, reason: String): Boolean {
    var connectionId: Long? = null
    var contactId: Long? = null
    val requestIds: Set<Long>
    val wasDelivery = lease.kind == Kind.Delivery
    if (lease.directTarget) {
      synchronized(lock) {
        lease.releasing = true
        if (wasDelivery) lease.active = false
      }
      removeLease(lease)
      Log.i("POPOPX_MESH", "bridge_anonymous_cleanup kind=delivery reason=$reason cleaned=1 direct=1")
      return true
    }
    synchronized(lock) {
      lease.releasing = true
      if (wasDelivery) lease.active = false
      connectionId = lease.connectionId
      contactId = lease.contactId
      requestIds = lease.requestIds.toSet()
      syncRoutesLocked()
    }
    var requestsCleaned = true
    if (requestIds.isNotEmpty()) {
      requestsCleaned = try {
        backend.rejectContactRequests(requestIds)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "bridge_anonymous_reject_request_failed reason=${e::class.simpleName}")
        false
      }
    }
    var coreCleaned = true
    try {
      var contactCleaned = true
      var connectionCleaned = true
      if (contactId != null && contactId > 0L) {
        contactCleaned = backend.deleteContact(contactId)
      }
      if (connectionId != null && connectionId > 0L) {
        connectionCleaned = backend.deleteConnection(connectionId)
      }
      if (!contactCleaned && contactId != null && contactId > 0L &&
        connectionId != null && connectionId > 0L
      ) {
        contactCleaned = backend.deleteContact(contactId)
      }
      coreCleaned = contactCleaned && connectionCleaned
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
    val cleaned = coreCleaned && legCleaned && requestsCleaned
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
      if (lease.directTarget) {
        syncRoutesLocked()
        return
      }
      val connectionId = lease.connectionId
      val remaining = deliveries.values + replyQueues.values
      if (connectionId != null) {
        val stillUsed = remaining.any { it.connectionId == connectionId }
        if (!stillUsed) {
          PopopxSilentChatMask.clearConnectionContact(connectionId)
          PopopxSilentChatMask.unmaskConnection(connectionId)
        }
      }
      val contactId = lease.contactId
      if (contactId != null) {
        val stillUsed = remaining.any { it.contactId == contactId }
        if (!stillUsed) {
          PopopxSilentChatMask.clearContactReadiness(contactId)
          PopopxSilentChatMask.unmaskContact(contactId)
        }
      }
      for (requestId in lease.requestIds) {
        val stillRequested = (deliveries.values + replyQueues.values).any { requestId in it.requestIds }
        if (!stillRequested) PopopxSilentChatMask.unmaskRequest(requestId)
      }
      syncRoutesLocked()
    }
  }

  private fun syncRoutesLocked() {
    val routes = LinkedHashSet<String>()
    for (lease in deliveries.values) {
      if (!lease.directTarget) routes += lease.routeTokens
    }
    for (lease in replyQueues.values) {
      if (!lease.directTarget) routes += lease.routeTokens
    }
    PopopxSilentChatMask.replaceBlindRelayRoutes(routes)
  }

  fun activeDeliveryCount(): Int = synchronized(lock) { deliveries.size }

  fun awaitingAckDeliveryCount(): Int =
    synchronized(lock) { deliveries.values.count { it.awaitingAck && !it.releasing } }

  fun activeReplyQueueCount(): Int = synchronized(lock) { replyQueues.size }

  fun activeInboundTempCount(): Int = synchronized(lock) { inboundTemps.size }

  companion object {
    private const val PREMASK_INBOUND_TTL_MILLIS: Long = 600_000L

    val shared: PopopxBlindRelayProductionHost by lazy {
      PopopxBlindRelayProductionHost(
        backend = PopopxChatBlindRelayHostBackend(),
        onAnonymousRelayIds = { contactId, connectionId ->
          PopopxSilentSignalingRouter.shared.retireAnonymousRelayIds(contactId, connectionId)
        },
        onAnonymousSent = { contactId ->
          PopopxMessageRouter.shared.requestFlushForContact(contactId, "bridge_anonymous_sent")
        },
      )
    }
  }
}
