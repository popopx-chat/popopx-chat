package chat.popopx.common.cfgsec

import chat.popopx.common.model.AgentErrorType
import chat.popopx.common.model.CC
import chat.popopx.common.model.CIDeleteMode
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatError
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatSettings
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.ConnectionPlan
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactAddressPlan
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.CR
import chat.popopx.common.model.GroupLinkPlan
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgFilter
import chat.popopx.common.model.SMPProxyMode
import chat.popopx.common.model.SMPServerSummary
import chat.popopx.common.model.ServerAddress.Companion.parseServerAddress
import chat.popopx.common.model.PlanResolveMode
import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.model.API
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.ntfManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

// The FFI half of the signed cluster configuration, written against the same host calls the eco sender and the
// silent signalling router use, for the same reason: every step here has to be able to fail without speaking.
//
// The app-layer wrappers are unusable, and the reason is the requirement rather than taste:
// `setUserServers` raises a "failed to save servers" alert (PopopxAPI.kt:1453), and `resetAgentServersStats`,
// `apiDeleteChatItems` and `apiSendMessages` route through `apiErrorAlert` on failure; the whole `apiConnect*`
// family either shows a retry dialog (`sendCmdWithRetry`, PopopxAPI.kt:928-937) or an error alert
// (`apiPrepareContact` :1850, `apiPrepareGroup` :1859) — those two are alert-free on iOS and are not here, so
// iOS's call list cannot be copied verbatim. `sendCmd` is the one transport that returns instead of talking, so
// every write below goes through it with `log = false`, which also keeps machine traffic out of the terminal.
//
// Reads that are already silent (`getUserServers`, `validateServers`, `getAgentServersSummary`,
// `testProtoServer`, `apiSetSettings`) are called as they are; rewriting them would duplicate a wire request
// for no gain. Every model mutation hops to `Dispatchers.Main`, which is the discipline the chat-list flows
// keep for the same state.

object PopopxServerConfigHostTransport : PopopxServerConfigTransport {
  private const val TAG = "popopx-server-config"
  // Measured window: on the Huawei device the agent's SMP host connections became usable ~14 s after launch
  // (a connect issued at 10.5 s answered `error agent`, the same call at ~14.8 s started). The channel is tried
  // first and its early attempts land inside that window, so the budget has to reach past it with margin:
  // eight spaced attempts put the last one ~19 s in, and a pass that fails throughout costs ~35 s of silence.
  private const val JOIN_ATTEMPTS = 8
  private const val JOIN_RETRY_MILLIS: Long = 2_000L

  override suspend fun signedInUserId(): Long? = ChatModel.currentUser.value?.userId

  override suspend fun serverTable(): List<UserOperatorServers>? = runCatching {
    ChatModel.controller.getUserServers(ChatModel.remoteHostId())
  }.getOrNull()

  override suspend fun replaceTable(servers: List<UserOperatorServers>): Boolean {
    val userId = ChatModel.currentUser.value?.userId ?: return false
    return runCatching {
      val response = ChatModel.controller.sendCmd(
        ChatModel.remoteHostId(),
        CC.ApiSetUserServers(userId, servers),
        log = false,
      )
      if (!response.ok) Log.d(TAG, "set user servers refused: ${response.responseType}")
      response.ok
    }.getOrDefault(false)
  }

  /** Errors only, and -1 when the core could not be asked: an unanswered question is not a refusal. */
  override suspend fun validationErrorCount(servers: List<UserOperatorServers>): Int = runCatching {
    ChatModel.controller.validateServers(ChatModel.remoteHostId(), servers)?.first?.size ?: -1
  }.getOrDefault(-1)

  override suspend fun resetSessionStats(): Boolean = runCatching {
    ChatModel.controller.sendCmd(ChatModel.remoteHostId(), CC.ResetAgentServersStats(), log = false).ok
  }.getOrDefault(false)

  override suspend fun serverRows(): List<SMPServerSummary> = runCatching {
    val summary = ChatModel.controller.getAgentServersSummary(ChatModel.remoteHostId()) ?: return emptyList()
    val smp = summary.currentUserSMP
    smp.currentlyUsedSMPServers + smp.previouslyUsedSMPServers + smp.onlyProxiedSMPServers
  }.getOrDefault(emptyList())

  /** `testProtoServer` answers null for success and throws when the test never ran, so the two stay distinct. */
  override suspend fun directTest(uri: String): Boolean? = runCatching {
    ChatModel.controller.testProtoServer(ChatModel.remoteHostId(), uri) == null
  }.getOrNull()

  override fun acceptsServerUri(uri: String): Boolean = parseServerAddress(uri) != null

  override suspend fun sendText(chatType: ChatType, chatApiId: Long, text: String): Boolean {
    val chat = chatFor(chatType, chatApiId) ?: return false
    val cInfo = chat.chatInfo
    return runCatching {
      val response = ChatModel.controller.sendCmd(
        chat.remoteHostId,
        CC.ApiSendMessages(
          type = cInfo.chatType,
          id = cInfo.apiId,
          scope = cInfo.groupChatScope(),
          sendAsGroup = cInfo.sendAsGroup,
          // The receipt is not a live message and must not be signed or expire: it names a generation, and a
          // ttl would let it arrive after the operator has moved past it.
          live = false,
          ttl = null,
          sign = false,
          composedMessages = listOf(
            ComposedMessage(
              fileSource = null,
              quotedItemId = null,
              msgContent = MsgContent.MCText(text),
              mentions = emptyMap(),
            )
          ),
        ),
        log = false,
      )
      val items = (response.result as? CR.NewChatItems)?.chatItems ?: return@runCatching false
      if (items.isEmpty()) return@runCatching false
      // A row that exists on the server and in the database but not in the open conversation is the bug the
      // router's own send documents, so the sent items go into the model here.
      withContext(Dispatchers.Main) {
        for (item in items) ChatModel.chatsContext.addChatItem(chat.remoteHostId, item.chatInfo, item.chatItem)
      }
      true
    }.getOrDefault(false)
  }

  /**
   * Removes this device's row for a handled frame.
   *
   * `cidmInternal`, for the reason the signalling router records for the same choice: a broadcast deletion
   * would tell the sender that a configuration frame arrived, which is a fact this feature does not disclose.
   * Suppression only stops a row from rendering, so the model is updated as well.
   */
  override suspend fun deleteRow(chatType: ChatType, chatApiId: Long, itemId: Long): Boolean {
    val chat = chatFor(chatType, chatApiId) ?: return false
    val cInfo = chat.chatInfo
    return runCatching {
      val response = ChatModel.controller.sendCmd(
        chat.remoteHostId,
        CC.ApiDeleteChatItem(
          type = cInfo.chatType,
          id = cInfo.apiId,
          scope = cInfo.groupChatScope(),
          itemIds = listOf(itemId),
          mode = CIDeleteMode.cidmInternal,
        ),
        log = false,
      )
      val deletions = (response.result as? CR.ChatItemsDeleted)?.chatItemDeletions ?: return@runCatching false
      withContext(Dispatchers.Main) {
        for (deletion in deletions) {
          val toChatItem = deletion.toChatItem
          if (toChatItem != null) {
            ChatModel.chatsContext.upsertChatItem(chat.remoteHostId, toChatItem.chatInfo, toChatItem.chatItem)
          } else {
            ChatModel.chatsContext.removeChatItem(chat.remoteHostId, deletion.deletedChatItem.chatInfo, deletion.deletedChatItem.chatItem)
          }
          ChatModel.chatsContext.updateChatInfo(chat.remoteHostId, deletion.deletedChatItem.chatInfo)
        }
      }
      true
    }.getOrDefault(false)
  }

  /**
   * Stops a conversation this device joined by itself from making noise.
   *
   * `apiSetSettings` is already alert-free, so it is called as it is. The core does not update the model and an
   * already-scheduled notification survives the setting, so both are done here exactly as the chat-list toggle
   * does them (`ChatListNavLinkView.kt:963-993`), including rebuilding the chat info per subtype because
   * `ChatInfo` has no `copy` that carries a settings change.
   */
  override suspend fun silenceChat(chatType: ChatType, chatApiId: Long): Boolean {
    val chat = chatFor(chatType, chatApiId) ?: return false
    val cInfo = chat.chatInfo
    val updated = when (cInfo) {
      is ChatInfo.Direct ->
        ChatInfo.Direct(cInfo.contact.copy(chatSettings = (cInfo.chatSettings ?: ChatSettings.defaults).copy(enableNtfs = MsgFilter.None)))
      is ChatInfo.Group ->
        ChatInfo.Group(cInfo.groupInfo.copy(chatSettings = (cInfo.chatSettings ?: ChatSettings.defaults).copy(enableNtfs = MsgFilter.None)), groupChatScope = null)
      else -> null
    } ?: return false
    val applied = runCatching {
      ChatModel.controller.apiSetSettings(chat.remoteHostId, cInfo.chatType, cInfo.apiId, updated.chatSettings ?: ChatSettings.defaults)
    }.getOrDefault(false)
    if (!applied) return false
    withContext(Dispatchers.Main) { ChatModel.chatsContext.updateChatInfo(chat.remoteHostId, updated) }
    // The manager is a `lateinit` global that a headless test never initialises; a notification that was
    // already scheduled is a nuisance, not a safety property, so its absence must not fail the silence.
    runCatching { ntfManager.cancelNotificationsForChat(cInfo.id) }
    return true
  }

  /**
   * Plans one official address and joins it, with no dialog, no sheet, and no change to the open chat.
   *
   * The plan's own answers are kept apart rather than collapsed into "worked / did not": a plan that reports the
   * conversation already here ([ContactAddressPlan.Known], [ContactAddressPlan.ContactViaAddress],
   * [GroupLinkPlan.Known]) is a success the seeding marker may rest on once the conversation is confirmed to be
   * more than prepared ([resumePreparedContact]/[resumePreparedGroup]) — a prepared chat the core never started
   * connecting is resumed, not blessed — while a plan with no silent recipe — link data the server did not give,
   * a group whose relay list needs a decision, a connection waiting on a human — is a failure a later launch may
   * try again, because nothing was created or half-made. A half-made
   * conversation in the chat list would be worse than a missing one, so none is attempted here.
   *
   * `incognito` is false on both prepared connects, verbatim from
   * `PopopxServerConfigSignalHandler.swift:856` and `:874`: the configuration chats belong to the profile the
   * user is already in, and an incognito identity would put the receipts somewhere the operator never looks.
   */
  override suspend fun joinOfficial(uri: String): PopopxOfficialJoin {
    // A `.example.invalid` host can never resolve (RFC 6761 reserves the suffix), so no attempt can ever join:
    // the cycle would only occupy the agent for ~80 s after every launch and starve whatever the user is doing
    // — on the measured Huawei device a purchase tapped inside that window lost five of its six plan calls to
    // `error agent`. The seed marker is left unset either way, so a later launch behaves exactly as before.
    if (placeholderHost(uri)) {
      Log.d(TAG, "the official join skipped a placeholder address without dialling")
      return PopopxOfficialJoin.Failed
    }
    repeat(JOIN_ATTEMPTS) { attempt ->
      when (val outcome = joinOfficialOnce(uri)) {
        is JoinOutcome.Final -> return outcome.join
        JoinOutcome.Retry ->
          if (attempt < JOIN_ATTEMPTS - 1) {
            Log.d(TAG, "the official join will be tried again (attempt ${attempt + 2} of $JOIN_ATTEMPTS)")
            delay(JOIN_RETRY_MILLIS)
          }
      }
    }
    return PopopxOfficialJoin.Failed
  }

  /**
   * One plan-and-join pass.
   *
   * Answers that only a later moment can change come back [JoinOutcome.Retry] rather than as a failure: the
   * plan for a known conversation is answered from the core's database without a dial, so it succeeds during
   * the first seconds of a launch — but the connect commands behind it need the agent's SMP host connection,
   * which arrives seconds later (measured on the Huawei device: a resume issued 3.5 s into launch answered
   * `error agent`, the same transient the plan re-ask above documents). A decision a human owes — a relay
   * choice, a link the server did not describe — is final; time does not answer it.
   */
  private suspend fun joinOfficialOnce(uri: String): JoinOutcome {
    val userId = ChatModel.currentUser.value?.userId
      ?: return JoinOutcome.Final(PopopxOfficialJoin.Failed.also { Log.d(TAG, "the official join found no active profile") })
    val rhId = ChatModel.remoteHostId()
    val controller = ChatModel.controller
    return runCatching {
      val planApi = planOfficial(controller, rhId, userId, uri)
      val planned = planApi.result as? CR.CRConnectionPlan
        ?: return@runCatching JoinOutcome.Retry.also {
          Log.d(TAG, "the official plan call returned ${planApi.responseType} (${errorShape(planApi)}), not a connection plan")
        }
      val connLink = planned.connLink
      when (val plan = planned.connectionPlan) {
        is ConnectionPlan.ContactAddress -> when (val contactPlan = plan.contactAddressPlan) {
          is ContactAddressPlan.Known -> resumePreparedContact(controller, rhId, contactPlan.contact, userId)
          is ContactAddressPlan.ContactViaAddress -> resumePreparedContact(controller, rhId, contactPlan.contact, userId)
          is ContactAddressPlan.Ok -> {
            val data = contactPlan.contactSLinkData_
              ?: return@runCatching JoinOutcome.Final(PopopxOfficialJoin.Failed.also {
                Log.d(TAG, "the official service account plan carries no link data")
              })
            val preparedApi = controller.sendCmd(rhId, CC.APIPrepareContact(userId, connLink, data), log = false)
            val prepared = preparedApi.result as? CR.NewPreparedChat
              ?: return@runCatching JoinOutcome.Retry.also {
                Log.d(TAG, "preparing the official service account returned ${agentErrorKind(preparedApi)}")
              }
            val startedApi = controller.sendCmd(rhId, CC.APIConnectPreparedContact(prepared.chat.chatInfo.apiId, false, null), log = false)
            if (startedApi.result !is CR.StartedConnectionToContact) {
              notePreparedCarrier(ChatType.Direct, prepared.chat.chatInfo.apiId, userId)
              JoinOutcome.Retry.also {
                Log.d(TAG, "connecting the official service account returned ${agentErrorKind(startedApi)}")
              }
            } else JoinOutcome.Final(PopopxOfficialJoin.Joined(ChatType.Direct, prepared.chat.chatInfo.apiId))
          }
          else -> JoinOutcome.Final(PopopxOfficialJoin.Failed.also {
            Log.d(TAG, "the official service account needs a decision; left for a later launch")
          })
        }
        is ConnectionPlan.GroupLink -> when (val groupPlan = plan.groupLinkPlan) {
          is GroupLinkPlan.Known -> resumePreparedGroup(controller, rhId, groupPlan.groupInfo, userId)
          is GroupLinkPlan.Ok -> {
            val data = groupPlan.groupSLinkData_
              ?: return@runCatching JoinOutcome.Final(PopopxOfficialJoin.Failed.also {
                Log.d(TAG, "the official channel plan carries no link data")
              })
            val preparedApi = controller.sendCmd(rhId, CC.APIPrepareGroup(userId, connLink, groupPlan.groupSLinkInfo_?.direct ?: true, data), log = false)
            val prepared = preparedApi.result as? CR.NewPreparedChat
              ?: return@runCatching JoinOutcome.Retry.also {
                Log.d(TAG, "preparing the official channel returned ${agentErrorKind(preparedApi)}")
              }
            val startedApi = controller.sendCmd(rhId, CC.APIConnectPreparedGroup(prepared.chat.chatInfo.apiId, false, null), log = false)
            if (startedApi.result !is CR.StartedConnectionToGroup) {
              notePreparedCarrier(ChatType.Group, prepared.chat.chatInfo.apiId, userId)
              JoinOutcome.Retry.also {
                Log.d(TAG, "connecting the official channel returned ${agentErrorKind(startedApi)}")
              }
            } else JoinOutcome.Final(PopopxOfficialJoin.Joined(ChatType.Group, prepared.chat.chatInfo.apiId))
          }
          else -> JoinOutcome.Final(PopopxOfficialJoin.Failed.also {
            Log.d(TAG, "the official channel needs a relay decision; left for a later launch")
          })
        }
        else -> {
          Log.d(TAG, "an official address did not plan as a channel or a service account")
          JoinOutcome.Final(PopopxOfficialJoin.Failed)
        }
      }
    }.getOrElse { e ->
      Log.d(TAG, "an exception ended the official join attempt (${e::class.simpleName})")
      JoinOutcome.Retry
    }
  }

  /**
   * A plan-known official contact is only "joined" when its connection is not stuck in the prepared state.
   *
   * `apiConnectPlan` answers `Known` for a prepared chat exactly like it does for a live one, so the answer
   * alone cannot tell the two apart — and the first launch after an install is exactly where a prepared chat
   * is left behind when its connect call meets a server that is not up yet (measured on the Huawei device).
   * The model's own [contact.nextConnectPrepared] is the app's predicate for that state, and the same
   * re-connect call the chat screen's compose view issues is what clears it, so resuming here is the connect
   * the user's next tap would have sent anyway.
   */
  private suspend fun resumePreparedContact(controller: ChatController, rhId: Long?, contact: Contact, userId: Long): JoinOutcome {
    if (!contact.nextConnectPrepared) {
      // The ids travel with the answer: an already-joined conversation is a row this device really has, and
      // the caller silences and records exactly that row. Omitting them here is what left every pre-record
      // install's service account visible in the lists.
      return JoinOutcome.Final(PopopxOfficialJoin.AlreadyJoined(ChatType.Direct, contact.contactId))
    }
    val startedApi = controller.sendCmd(rhId, CC.APIConnectPreparedContact(contact.contactId, false, null), log = false)
    return if (startedApi.result is CR.StartedConnectionToContact) {
      Log.d(TAG, "resumed the official service account connection")
      JoinOutcome.Final(PopopxOfficialJoin.Joined(ChatType.Direct, contact.contactId))
    } else {
      notePreparedCarrier(ChatType.Direct, contact.contactId, userId)
      JoinOutcome.Retry.also {
        Log.d(TAG, "resuming the official service account returned ${agentErrorKind(startedApi)}")
      }
    }
  }

  /** The group half of [resumePreparedContact], against the same model predicate (`GroupInfo.nextConnectPrepared`). */
  private suspend fun resumePreparedGroup(controller: ChatController, rhId: Long?, groupInfo: GroupInfo, userId: Long): JoinOutcome {
    if (!groupInfo.nextConnectPrepared) return JoinOutcome.Final(PopopxOfficialJoin.AlreadyJoined(ChatType.Group, groupInfo.groupId))
    val startedApi = controller.sendCmd(rhId, CC.APIConnectPreparedGroup(groupInfo.groupId, false, null), log = false)
    return if (startedApi.result is CR.StartedConnectionToGroup) {
      Log.d(TAG, "resumed the official channel connection")
      JoinOutcome.Final(PopopxOfficialJoin.Joined(ChatType.Group, groupInfo.groupId))
    } else {
      notePreparedCarrier(ChatType.Group, groupInfo.groupId, userId)
      JoinOutcome.Retry.also {
        Log.d(TAG, "resuming the official channel returned ${agentErrorKind(startedApi)}")
      }
    }
  }

  /**
   * Keeps a prepared official chat out of every list while its connect keeps failing.
   *
   * [joinAndSilence] records a chat id only once that chat is silenced, and a chat can only be silenced after a
   * successful join — so a chat whose connect never landed (the first launch after an install on an unreachable
   * server) would stay visible in Messages as an "open to join" row for as long as the network stays down, which
   * on the Huawei device is every launch. Recording it here does not trade that rule away: a prepared chat has no
   * connection, so it cannot notify in the first place. The same id lands again through [joinAndSilence] if the
   * connect succeeds later; the store ignores duplicates.
   */
  private fun notePreparedCarrier(chatType: ChatType, chatApiId: Long, userId: Long) {
    PopopxServerConfigStore.shared.addSystemConfigChatId(chatType, chatApiId, userId)
  }

  /** [Retry] is "this answer can change with time"; [Final] is an answer time cannot change. */
  private sealed class JoinOutcome {
    class Final(val join: PopopxOfficialJoin) : JoinOutcome()
    object Retry : JoinOutcome()
  }

  /**
   * The user's configured proxy mode, read from the same pref the settings screen writes, or null when the
   * core could not be asked. Reading does not write the pref: the bootstrap override below is session-only.
   */
  override suspend fun smpProxyMode(): SMPProxyMode? = runCatching {
    ChatModel.controller.getNetCfg().smpProxyMode
  }.getOrNull()

  /**
   * `getNetCfg()` reads every field from prefs, so the copy it returns is the user's whole configuration and
   * changing one field changes one field. `showAlertOnError = false`, for the alert rule at the top of this file.
   */
  override suspend fun applySMPProxyMode(mode: SMPProxyMode): Boolean = runCatching {
    val cfg = ChatModel.controller.getNetCfg().copy(smpProxyMode = mode)
    ChatModel.controller.apiSetNetworkConfig(cfg, showAlertOnError = false)
  }.getOrDefault(false)

  /**
   * The whole error document, because the type strings stop short of the part that decides the fix:
   * `BROKER NETWORK` drops the nested `NetworkError` (connect, TLS, unknown CA, timeout), which is
   * exactly the difference between a client-side refusal and a network path that is not there.
   */
  private fun errorShape(api: API): String = runCatching {
    val err = (api as? API.Error)?.err ?: return ""
    "error " + Json.encodeToString(ChatError.serializer(), err)
  }.getOrElse { (api as? API.Error)?.err?.string ?: "" }

  /**
   * The subtype chain of an `error agent` answer, by class name only.
   *
   * The rendered forms of the SMP, PROXY, BROKER and NOTICE variants embed server addresses, so [errorShape] is
   * not what a connect failure should log on every retry; the class names say whether the agent was not ready
   * (CONN/CMD), a host refused (SMP AUTH/BLOCKED) or no server was configured, without naming anything.
   */
  private fun agentErrorKind(api: API): String {
    val err = (api as? API.Error)?.err ?: return api.responseType
    val agent = err as? ChatError.ChatErrorAgent ?: return err.resultType
    return when (val a = agent.agentError) {
      is AgentErrorType.CMD -> "CMD:${a.cmdErr::class.simpleName}"
      is AgentErrorType.CONN -> "CONN:${a.connErr::class.simpleName}"
      is AgentErrorType.SMP -> "SMP:${a.smpErr::class.simpleName}"
      is AgentErrorType.XFTP -> "XFTP:${a.xftpErr::class.simpleName}"
      is AgentErrorType.PROXY -> "PROXY:${a.proxyErr::class.simpleName}"
      is AgentErrorType.RCP -> "RCP:${a.rcpErr::class.simpleName}"
      is AgentErrorType.BROKER -> "BROKER:${a.brokerErr::class.simpleName}"
      is AgentErrorType.AGENT -> "AGENT:${a.agentErr::class.simpleName}"
      is AgentErrorType.NOTICE -> "NOTICE"
      is AgentErrorType.INTERNAL -> "INTERNAL"
      is AgentErrorType.CRITICAL -> "CRITICAL"
      is AgentErrorType.INACTIVE -> "INACTIVE"
      is AgentErrorType.NO_NAME_SERVERS -> "NO_NAME_SERVERS"
    }
  }

  /**
   * The connection plan, asked again if the first answer is not a plan at all.
   *
   * A plan has no side effects — it is the call that answers "this connection already exists" before a
   * second one is made — so re-asking can create nothing. The first command after a cold start can come
   * back as an agent error while the core's clients are still coming up (measured on the Huawei device:
   * the plan failed 2.5 s into launch and the command right behind it succeeded), and the seeding path
   * has exactly one launch to get this right before the user is left unconfigured.
   */
  private suspend fun planOfficial(controller: ChatController, rhId: Long?, userId: Long, uri: String): API {
    var response = controller.sendCmd(rhId, CC.APIConnectPlan(userId, uri, PlanResolveMode.PRMUnknown, null), log = false)
    repeat(2) {
      if (response.result is CR.CRConnectionPlan) return response
      delay(1_500)
      response = controller.sendCmd(rhId, CC.APIConnectPlan(userId, uri, PlanResolveMode.PRMUnknown, null), log = false)
    }
    return response
  }

  /** Resolved by the type *and* the api id, because the two id spaces overlap by design. */
  private fun chatFor(chatType: ChatType, chatApiId: Long): Chat? =
    ChatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatApiId && it.chatInfo.chatType == chatType }

  /** Every conversation the model holds; read on Main like every other model read here, and copied by `map`. */
  override suspend fun localChatInfos(): List<ChatInfo> = withContext(Dispatchers.Main) {
    ChatModel.chats.value.map { it.chatInfo }
  }

  /** The host of an `https://host/path…` seed link; the suffix test mirrors `isPlaceholderServer` in the handler. */
  private fun placeholderHost(uri: String): Boolean =
    uri.substringAfter("://").substringBefore('/').substringBefore(':').substringBefore('@')
      .endsWith(".example.invalid")
}
