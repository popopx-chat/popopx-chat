package chat.popopx.common.views.newchat

import SectionItemView
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.compose.stringResource
import chat.popopx.common.commerce.PopopxMembershipAction
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.invite.PopopxMeshFingerprint
import chat.popopx.common.invite.PopopxReceivedLink
import chat.popopx.common.invite.classifyReceivedLink
import chat.popopx.common.mesh.PopopxMeshBoundChatPolicy
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.model.*
import chat.popopx.common.platform.*
import chat.popopx.common.views.chat.subscriberCountStr
import chat.popopx.common.views.chatlist.*
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import kotlinx.coroutines.*

enum class ConnectionLinkType {
  INVITATION, CONTACT, GROUP
}

suspend fun planAndConnect(
  rhId: Long?,
  receivedLink: String,
  linkOwnerSig: LinkOwnerSig? = null,
  close: (() -> Unit)?,
  cleanup: (() -> Unit)? = null,
  filterKnownContact: ((Contact) -> Unit)? = null,
  filterKnownGroup: ((GroupInfo) -> Unit)? = null,
): CompletableDeferred<Boolean> {
  if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.CONNECT)) {
    cleanup?.invoke()
    return CompletableDeferred(false)
  }
  // A /i/v1/ share carries its connection address sealed inside the link, so the envelope is opened
  // before anything below looks at it: the classifier, the plan request and the core all speak the
  // plain address. Unwrapped here rather than at each entry point on purpose - pasted, scanned, tapped
  // and universal-link invites then behave identically, instead of one route working and another
  // reporting the same link as invalid. A share of that shape which will not open is a damaged
  // invitation and is reported as one right away: passing it through used to surface as a minutes-long
  // "loading profile" wait ending in a timeout (2026-12-13 cross-end defect D1).
  var meshFingerprint: String? = null
  val shortOrFullLink = when (val received = classifyReceivedLink(receivedLink)) {
    is PopopxReceivedLink.Unreadable -> {
      AlertManager.shared.showAlertMsg(
        generalGetString(MR.strings.invalid_connection_link),
        generalGetString(MR.strings.please_check_correct_link_and_maybe_ask_for_a_new_one)
      )
      cleanup?.invoke()
      return CompletableDeferred(false)
    }
    is PopopxReceivedLink.Opened -> {
      meshFingerprint = received.meshFingerprint
      received.opened
    }
    is PopopxReceivedLink.Plain -> received.uri
  }
  when (val target = strConnectTarget(shortOrFullLink)) {
    is ConnectTarget.Link -> {
      if (target.linkType == PopopxLinkType.relay) {
        AlertManager.privacySensitive.showAlertMsg(
          generalGetString(MR.strings.relay_address_alert_title),
          generalGetString(MR.strings.relay_address_alert_message),
        )
        cleanup?.invoke()
        return CompletableDeferred(false)
      }
    }
    // A PopopxName falls through to apiConnectPlan, which resolves it on the
    // core (the /_connect plan command accepts a name target, not only a link).
    is ConnectTarget.Name, null -> {}
  }
  connectProgressManager.cancelConnectProgress()
  val inProgress = mutableStateOf(true)
  connectProgressManager.startConnectProgress(generalGetString(MR.strings.loading_profile)) {
    inProgress.value = false
    cleanup?.invoke()
  }
  return planAndConnectTask(
    rhId, shortOrFullLink, linkOwnerSig, close, cleanup, filterKnownContact, filterKnownGroup, inProgress,
    meshFingerprint = meshFingerprint,
  )
}

private suspend fun planAndConnectTask(
  rhId: Long?,
  shortOrFullLink: String,
  linkOwnerSig: LinkOwnerSig? = null,
  close: (() -> Unit)?,
  cleanup: (() -> Unit)? = null,
  filterKnownContact: ((Contact) -> Unit)? = null,
  filterKnownGroup: ((GroupInfo) -> Unit)? = null,
  inProgress: MutableState<Boolean>,
  meshFingerprint: String? = null,
): CompletableDeferred<Boolean> {
  val completable = CompletableDeferred<Boolean>()
  val close: (() -> Unit) = {
    close?.invoke()
    // if close was called, it means the connection was created
    completable.complete(true)
  }
  val cleanup: (() -> Unit) = {
    cleanup?.invoke()
    completable.complete(!completable.isActive)
  }
  val result = chatModel.controller.apiConnectPlan(
    rhId,
    shortOrFullLink,
    linkOwnerSig = linkOwnerSig,
    inProgress = inProgress,
    silentFailover = true,
    onProgress = { index, total ->
      connectProgressManager.updateProgressText(
        String.format(generalGetString(MR.strings.smp_failover_progress_format), index, total)
      )
    },
  )
  connectProgressManager.stopConnectProgress()
  if (!inProgress.value) { return completable }
  if (result != null) {
    val (connectionLink, planPopopxName, otherPopopxName, connectionPlan) = result
    val target = strConnectTarget(shortOrFullLink.trim())
    val linkText = if (target is ConnectTarget.Link) "<br><br><u>${target.linkText}</u>" else ""
    // the name can also resolve to the other kind; its type picks the verb, its short form the label and target
    val connectOtherLink = otherPopopxName?.shortStr
    val connectOtherButton = otherPopopxName?.let {
      val label = if (it.nameType == PopopxNameType.publicGroup) MR.strings.connect_plan_join_name else MR.strings.connect_plan_connect_to_name
      generalGetString(label).format(it.shortStr)
    }
    when (connectionPlan) {
      is ConnectionPlan.InvitationLink -> when (connectionPlan.invitationLinkPlan) {
        is InvitationLinkPlan.Ok ->
          if (connectionPlan.invitationLinkPlan.contactSLinkData_ != null) {
            Log.d(TAG, "planAndConnect, .InvitationLink, .Ok, short link data present")
            showPrepareContactAlert(
              rhId,
              connectionLink,
              connectionPlan.invitationLinkPlan.contactSLinkData_,
              ownerVerification = connectionPlan.invitationLinkPlan.ownerVerification,
              close = close,
              cleanup = cleanup,
              meshFingerprint = meshFingerprint,
            )
          } else {
            Log.d(TAG, "planAndConnect, .InvitationLink, .Ok, no short link data")
            askCurrentOrIncognitoProfileAlert(
              chatModel, rhId, connectionLink, connectionPlan, close,
              title = generalGetString(MR.strings.connect_via_invitation_link),
              text = generalGetString(MR.strings.profile_will_be_sent_to_contact_sending_link) + linkText,
              connectDestructive = false,
              cleanup = cleanup,
              ownerVerification = connectionPlan.invitationLinkPlan.ownerVerification,
            )
          }
        InvitationLinkPlan.OwnLink -> {
          Log.d(TAG, "planAndConnect, .InvitationLink, .OwnLink")
          askCurrentOrIncognitoProfileAlert(
            chatModel, rhId, connectionLink, connectionPlan, close,
            title = generalGetString(MR.strings.connect_plan_connect_to_yourself),
            text = generalGetString(MR.strings.connect_plan_this_is_your_own_one_time_link) + linkText,
            connectDestructive = true,
            cleanup = cleanup,
          )
        }
        is InvitationLinkPlan.Connecting -> {
          Log.d(TAG, "planAndConnect, .InvitationLink, .Connecting")
          val contact = connectionPlan.invitationLinkPlan.contact_
          if (contact != null) {
            bindScannedMeshFingerprint(contact, meshFingerprint, connectionLink.connFullLink, connectionLink.connShortLink)
            if (filterKnownContact != null) {
              filterKnownContact(contact)
            } else {
              showOpenKnownContactAlert(chatModel, rhId, close, contact)
              cleanup()
            }
          } else {
            AlertManager.privacySensitive.showAlertMsg(
              generalGetString(MR.strings.connect_plan_already_connecting),
              generalGetString(MR.strings.connect_plan_you_are_already_connecting_via_this_one_time_link) + linkText,
              hostDevice = hostDevice(rhId),
            )
            cleanup()
          }
        }
        is InvitationLinkPlan.Known -> {
          Log.d(TAG, "planAndConnect, .InvitationLink, .Known")
          val contact = connectionPlan.invitationLinkPlan.contact
          bindScannedMeshFingerprint(contact, meshFingerprint, connectionLink.connFullLink, connectionLink.connShortLink)
          if (filterKnownContact != null) {
            filterKnownContact(contact)
          } else {
            showOpenKnownContactAlert(chatModel, rhId, close, contact)
            cleanup()
          }
        }
      }
      is ConnectionPlan.ContactAddress -> when (connectionPlan.contactAddressPlan) {
        is ContactAddressPlan.Ok ->
          if (connectionPlan.contactAddressPlan.contactSLinkData_ != null) {
            Log.d(TAG, "planAndConnect, .ContactAddress, .Ok, short link data present")
            showPrepareContactAlert(
              rhId,
              connectionLink,
              connectionPlan.contactAddressPlan.contactSLinkData_,
              ownerVerification = connectionPlan.contactAddressPlan.ownerVerification,
              planPopopxName = planPopopxName,
              connectOtherButton = connectOtherButton,
              connectOtherLink = connectOtherLink,
              close,
              cleanup,
              meshFingerprint = meshFingerprint,
            )
          } else {
            Log.d(TAG, "planAndConnect, .ContactAddress, .Ok, no short link data")
            askCurrentOrIncognitoProfileAlert(
              chatModel, rhId, connectionLink, connectionPlan, close,
              title = generalGetString(MR.strings.connect_via_contact_link),
              text = generalGetString(MR.strings.profile_will_be_sent_to_contact_sending_link) + linkText,
              connectDestructive = false,
              cleanup,
              ownerVerification = connectionPlan.contactAddressPlan.ownerVerification,
              connectOtherButton = connectOtherButton,
              connectOtherLink = connectOtherLink,
            )
          }
        ContactAddressPlan.OwnLink -> {
          Log.d(TAG, "planAndConnect, .ContactAddress, .OwnLink")
          askCurrentOrIncognitoProfileAlert(
            chatModel, rhId, connectionLink, connectionPlan, close,
            title = generalGetString(MR.strings.connect_plan_connect_to_yourself),
            text = generalGetString(MR.strings.connect_plan_this_is_your_own_popopx_address) + linkText,
            connectDestructive = true,
            cleanup = cleanup,
            connectOtherButton = connectOtherButton,
            connectOtherLink = connectOtherLink,
          )
        }
        ContactAddressPlan.ConnectingConfirmReconnect -> {
          Log.d(TAG, "planAndConnect, .ContactAddress, .ConnectingConfirmReconnect")
          askCurrentOrIncognitoProfileAlert(
            chatModel, rhId, connectionLink, connectionPlan, close,
            title = generalGetString(MR.strings.connect_plan_repeat_connection_request),
            text = generalGetString(MR.strings.connect_plan_you_have_already_requested_connection_via_this_address) + linkText,
            connectDestructive = true,
            cleanup = cleanup,
            connectOtherButton = connectOtherButton,
            connectOtherLink = connectOtherLink,
          )
        }
        is ContactAddressPlan.ConnectingProhibit -> {
          Log.d(TAG, "planAndConnect, .ContactAddress, .ConnectingProhibit")
          val contact = connectionPlan.contactAddressPlan.contact
          bindScannedMeshFingerprint(contact, meshFingerprint, connectionLink.connFullLink, connectionLink.connShortLink)
          if (filterKnownContact != null) {
            filterKnownContact(contact)
          } else {
            showOpenKnownContactAlert(chatModel, rhId, close, contact, planPopopxName = planPopopxName, connectOtherButton = connectOtherButton, connectOtherLink = connectOtherLink)
            cleanup()
          }
        }
        is ContactAddressPlan.Known -> {
          Log.d(TAG, "planAndConnect, .ContactAddress, .Known")
          val contact = connectionPlan.contactAddressPlan.contact
          bindScannedMeshFingerprint(contact, meshFingerprint, connectionLink.connFullLink, connectionLink.connShortLink)
          // A name-resolved contact is prepared in the store but not yet in the
          // chat list (link-prepared chats arrive via NewPreparedChat). Surface it
          // so it's visible and openable; no-op if already present.
          if (chatModel.getContactChat(contact.contactId) == null) {
            chatModel.chatsContext.addChat(Chat(remoteHostId = rhId, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList()))
          }
          if (filterKnownContact != null) {
            filterKnownContact(contact)
          } else {
            showOpenKnownContactAlert(chatModel, rhId, close, contact, planPopopxName = planPopopxName, connectOtherButton = connectOtherButton, connectOtherLink = connectOtherLink)
            cleanup()
          }
        }
        is ContactAddressPlan.ContactViaAddress -> {
          Log.d(TAG, "planAndConnect, .ContactAddress, .ContactViaAddress")
          val contact = connectionPlan.contactAddressPlan.contact
          bindScannedMeshFingerprint(contact, meshFingerprint, connectionLink.connFullLink, connectionLink.connShortLink)
          // the contact is already prepared in the store, so open the existing chat instead of sending a new
          // connection request; surface it in the chat list first if it is not there yet (as for Known above)
          if (chatModel.getContactChat(contact.contactId) == null) {
            chatModel.chatsContext.addChat(Chat(remoteHostId = rhId, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList()))
          }
          if (filterKnownContact != null) {
            filterKnownContact(contact)
          } else {
            showOpenKnownContactAlert(chatModel, rhId, close, contact, planPopopxName = planPopopxName, connectOtherButton = connectOtherButton, connectOtherLink = connectOtherLink)
            cleanup()
          }
        }
      }
      is ConnectionPlan.GroupLink -> when (connectionPlan.groupLinkPlan) {
        is GroupLinkPlan.Ok ->
          if (connectionPlan.groupLinkPlan.groupSLinkData_ != null) {
            Log.d(TAG, "planAndConnect, .GroupLink, .Ok, short link data present")
            showPrepareGroupAlert(
              rhId,
              connectionLink,
              connectionPlan.groupLinkPlan.groupSLinkInfo_,
              connectionPlan.groupLinkPlan.groupSLinkData_,
              ownerVerification = connectionPlan.groupLinkPlan.ownerVerification,
              planPopopxName = planPopopxName,
              connectOtherButton = connectOtherButton,
              connectOtherLink = connectOtherLink,
              close,
              cleanup
            )
          } else {
            Log.d(TAG, "planAndConnect, .GroupLink, .Ok, no short link data")
            askCurrentOrIncognitoProfileAlert(
              chatModel, rhId, connectionLink, connectionPlan, close,
              title = generalGetString(MR.strings.connect_via_group_link),
              text = generalGetString(MR.strings.you_will_join_group) + linkText,
              connectDestructive = false,
              cleanup = cleanup,
              ownerVerification = connectionPlan.groupLinkPlan.ownerVerification,
              connectOtherButton = connectOtherButton,
              connectOtherLink = connectOtherLink,
            )
          }
        is GroupLinkPlan.OwnLink -> {
          Log.d(TAG, "planAndConnect, .GroupLink, .OwnLink")
          val groupInfo = connectionPlan.groupLinkPlan.groupInfo
          if (filterKnownGroup != null) {
            filterKnownGroup(groupInfo)
          } else {
            ownGroupLinkConfirmConnect(chatModel, rhId, connectionLink, linkText, connectionPlan, groupInfo, close, cleanup, planPopopxName = planPopopxName, connectOtherButton = connectOtherButton, connectOtherLink = connectOtherLink)
          }
        }
        GroupLinkPlan.ConnectingConfirmReconnect -> {
          Log.d(TAG, "planAndConnect, .GroupLink, .ConnectingConfirmReconnect")
          askCurrentOrIncognitoProfileAlert(
            chatModel, rhId, connectionLink, connectionPlan, close,
            title = generalGetString(MR.strings.connect_plan_repeat_join_request),
            text = generalGetString(MR.strings.connect_plan_you_are_already_joining_the_group_via_this_link) + linkText,
            connectDestructive = true,
            cleanup = cleanup,
            connectOtherButton = connectOtherButton,
            connectOtherLink = connectOtherLink,
          )
        }
        is GroupLinkPlan.ConnectingProhibit -> {
          Log.d(TAG, "planAndConnect, .GroupLink, .ConnectingProhibit")
          val groupInfo = connectionPlan.groupLinkPlan.groupInfo_
          if (groupInfo != null) {
            if (groupInfo.businessChat == null) {
              AlertManager.privacySensitive.showAlertMsg(
                generalGetString(MR.strings.connect_plan_group_already_exists),
                String.format(generalGetString(MR.strings.connect_plan_you_are_already_joining_the_group_vName), groupInfo.displayName) + linkText
              )
            } else {
              AlertManager.privacySensitive.showAlertMsg(
                generalGetString(MR.strings.connect_plan_chat_already_exists),
                String.format(generalGetString(MR.strings.connect_plan_you_are_already_connecting_to_vName), groupInfo.displayName) + linkText
              )
            }
          } else {
            AlertManager.privacySensitive.showAlertMsg(
              generalGetString(MR.strings.connect_plan_already_joining_the_group),
              generalGetString(MR.strings.connect_plan_you_are_already_joining_the_group_via_this_link) + linkText,
              hostDevice = hostDevice(rhId),
            )
          }
          cleanup()
        }
        is GroupLinkPlan.Known -> {
          Log.d(TAG, "planAndConnect, .GroupLink, .Known")
          val groupInfo = connectionPlan.groupLinkPlan.groupInfo
          // Same as ContactAddress.Known: surface a name-resolved (prepared)
          // group in the chat list so it's visible and openable.
          if (chatModel.getGroupChat(groupInfo.groupId) == null) {
            chatModel.chatsContext.addChat(Chat(remoteHostId = rhId, chatInfo = ChatInfo.Group(groupInfo, groupChatScope = null), chatItems = emptyList()))
          }
          if (filterKnownGroup != null) {
            filterKnownGroup(groupInfo)
          } else {
            showOpenKnownGroupAlert(chatModel, rhId, close, groupInfo, planPopopxName = planPopopxName, connectOtherButton = connectOtherButton, connectOtherLink = connectOtherLink)
            cleanup()
          }
        }
        is GroupLinkPlan.NoRelays -> {
          Log.d(TAG, "planAndConnect, .GroupLink, .NoRelays")
          val groupSLinkData = connectionPlan.groupLinkPlan.groupSLinkData_
          if (groupSLinkData != null) {
            AlertManager.privacySensitive.showOpenChatAlert(
              profileName = groupSLinkData.groupProfile.displayName,
              profileFullName = groupSLinkData.groupProfile.fullName,
              profileImage = {
                ProfileImage(
                  size = alertProfileImageSize,
                  image = groupSLinkData.groupProfile.image,
                  icon = MR.images.ic_bigtop_updates_circle_filled
                )
              },
              subtitle = generalGetString(MR.strings.channel_no_active_relays_try_later),
              confirmText = null,
              dismissText = generalGetString(MR.strings.ok),
              onDismiss = { cleanup() }
            )
          } else {
            AlertManager.privacySensitive.showAlertMsg(
              generalGetString(MR.strings.channel_temporarily_unavailable),
              generalGetString(MR.strings.channel_no_active_relays_try_later)
            )
            cleanup()
          }
        }
        is GroupLinkPlan.UpdateRequired -> {
          Log.d(TAG, "planAndConnect, .GroupLink, .UpdateRequired")
          val groupSLinkData = connectionPlan.groupLinkPlan.groupSLinkData_
          if (groupSLinkData != null) {
            AlertManager.privacySensitive.showOpenChatAlert(
              profileName = groupSLinkData.groupProfile.displayName,
              profileFullName = groupSLinkData.groupProfile.fullName,
              profileImage = {
                ProfileImage(
                  size = alertProfileImageSize,
                  image = groupSLinkData.groupProfile.image,
                  icon = MR.images.ic_supervised_user_circle_filled
                )
              },
              subtitle = generalGetString(MR.strings.group_link_requires_newer_version),
              confirmText = null,
              dismissText = generalGetString(MR.strings.ok),
              onDismiss = { cleanup() }
            )
          } else {
            AlertManager.privacySensitive.showAlertMsg(
              generalGetString(MR.strings.app_update_required),
              generalGetString(MR.strings.group_link_requires_newer_version)
            )
            cleanup()
          }
        }
      }
      is ConnectionPlan.Error -> {
        Log.d(TAG, "planAndConnect, error ${connectionPlan.chatError}")
        askCurrentOrIncognitoProfileAlert(
          chatModel, rhId, connectionLink, connectionPlan = null, close,
          title = generalGetString(MR.strings.connect_plan_connect_via_link),
          connectDestructive = false,
          cleanup = cleanup,
        )
      }
    }
  } else {
    cleanup()
  }
  return completable
}

suspend fun connectViaUri(
  chatModel: ChatModel,
  rhId: Long?,
  connLink: CreatedConnLink,
  incognito: Boolean,
  connectionPlan: ConnectionPlan?,
  close: (() -> Unit)?,
  cleanup: (() -> Unit)?,
): Boolean {
  val pcc = chatModel.controller.apiConnect(rhId, incognito, connLink, silentFailover = true)
  val connLinkType = if (connectionPlan != null) planToConnectionLinkType(connectionPlan) ?: ConnectionLinkType.INVITATION else ConnectionLinkType.INVITATION
  if (pcc != null) {
    withContext(Dispatchers.Main) {
      chatModel.chatsContext.updateContactConnection(rhId, pcc)
    }
    close?.invoke()
    AlertManager.privacySensitive.showAlertMsg(
      title = generalGetString(MR.strings.connection_request_sent),
      text =
      when (connLinkType) {
        ConnectionLinkType.CONTACT -> generalGetString(MR.strings.you_will_be_connected_when_your_connection_request_is_accepted)
        ConnectionLinkType.INVITATION -> generalGetString(MR.strings.you_will_be_connected_when_your_contacts_device_is_online)
        ConnectionLinkType.GROUP -> generalGetString(MR.strings.you_will_be_connected_when_group_host_device_is_online)
      },
      hostDevice = hostDevice(rhId),
    )
  }
  cleanup?.invoke()
  return pcc != null
}

/** Persists the scanned peer's SMP identity and mesh_fp under one contact record. */
private fun bindScannedMeshFingerprint(
  contact: Contact,
  meshFingerprint: String?,
  fallbackSmpIdentity: String? = null,
  shortSmpIdentity: String? = null,
) {
  val fingerprint = PopopxMeshFingerprint.normalize(meshFingerprint)
  if (fingerprint == null) {
    Log.i("POPOPX_MESH", "mesh_link_bind_skip contact=${contact.contactId} reason=no_fingerprint")
    return
  }
  val secrets = PopopxMeshSecretStore()
  val liveLink = contact.contactLink?.trim().takeUnless { it.isNullOrEmpty() }
  val smpIdentity = PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(contact.contactLink, fallbackSmpIdentity, shortSmpIdentity)
  val stored = PopopxMeshContactLinkStore(secrets).bind(
    contactId = contact.contactId,
    meshFingerprint = fingerprint,
    smpIdentity = smpIdentity,
  )
  val readback = runCatching {
    PopopxMeshContactLinkStore(secrets).forFingerprint(fingerprint).any { it.contactId == contact.contactId }
  }.getOrDefault(false)
  val fallbackUsed = smpIdentity != null && smpIdentity != liveLink
  Log.i(
    "POPOPX_MESH",
    "mesh_link_bind contact=${contact.contactId} fp=${fingerprint.take(8)} stored=${stored != null} " +
      "readback=$readback smp_len=${smpIdentity?.length ?: 0} " +
      "smp_short=${if (smpIdentity != null && smpIdentity == shortSmpIdentity?.trim()) 1 else 0} " +
      "smp_fallback=${if (fallbackUsed) 1 else 0}",
  )
}

fun planToConnectionLinkType(connectionPlan: ConnectionPlan): ConnectionLinkType? {
  return when(connectionPlan) {
    is ConnectionPlan.InvitationLink -> ConnectionLinkType.INVITATION
    is ConnectionPlan.ContactAddress -> ConnectionLinkType.CONTACT
    is ConnectionPlan.GroupLink -> ConnectionLinkType.GROUP
    is ConnectionPlan.Error -> null
  }
}

fun askCurrentOrIncognitoProfileAlert(
  chatModel: ChatModel,
  rhId: Long?,
  connectionLink: CreatedConnLink,
  connectionPlan: ConnectionPlan?,
  close: (() -> Unit)?,
  title: String,
  text: String? = null,
  connectDestructive: Boolean,
  cleanup: (() -> Unit)?,
  ownerVerification: OwnerVerification? = null,
  connectOtherButton: String? = null,
  connectOtherLink: String? = null,
) {
  val fullText = listOfNotNull(text, ownerVerificationMessage(ownerVerification)).joinToString("\n\n").ifEmpty { null }
  AlertManager.privacySensitive.showAlertDialogButtonsColumn(
    title = title,
    text = fullText,
    buttons = {
      Column {
        val connectColor = if (connectDestructive) MaterialTheme.colors.error else MaterialTheme.colors.primary
        SectionItemView({
          AlertManager.privacySensitive.hideAlert()
          withBGApi {
            connectViaUri(chatModel, rhId, connectionLink, incognito = false, connectionPlan, close, cleanup)
          }
        }) {
          Text(generalGetString(MR.strings.connect_use_current_profile), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = connectColor)
        }
        SectionItemView({
          AlertManager.privacySensitive.hideAlert()
          withBGApi {
            connectViaUri(chatModel, rhId, connectionLink, incognito = true, connectionPlan, close, cleanup)
          }
        }) {
          Text(generalGetString(MR.strings.connect_use_new_incognito_profile), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = connectColor)
        }
        if (connectOtherButton != null && connectOtherLink != null) {
          SectionItemView({
            AlertManager.privacySensitive.hideAlert()
            withBGApi { planAndConnect(rhId, connectOtherLink, close = close, cleanup = cleanup) }
          }) {
            Text(connectOtherButton, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
          }
        }
        SectionItemView({
          AlertManager.privacySensitive.hideAlert()
          cleanup?.invoke()
        }) {
          Text(stringResource(MR.strings.cancel_verb), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
      }
    },
    onDismissRequest = cleanup,
    hostDevice = hostDevice(rhId),
  )
}

fun openChat_(chatModel: ChatModel, rhId: Long?, close: (() -> Unit)?, chat: Chat) {
  withBGApi {
    close?.invoke()
    openChat(secondaryChatsCtx = null, rhId, chat.chatInfo)
  }
}

val alertProfileImageSize = 138.dp

// For alerts that show the name inline (not as a profile with an avatar): "Alice" -> "Alice (@alice.testing)".
private fun nameWithDomain(name: String, planPopopxName: PopopxNameInfo?): String =
  name + (planPopopxName?.let { " (${it.shortStr})" } ?: "")

private fun showOpenKnownContactAlert(chatModel: ChatModel, rhId: Long?, close: (() -> Unit)?, contact: Contact, planPopopxName: PopopxNameInfo? = null, connectOtherButton: String? = null, connectOtherLink: String? = null) {
  AlertManager.privacySensitive.showOpenChatAlert(
    profileName = contact.profile.displayName,
    profileFullName = contact.profile.fullName,
    profileImage = {
      ProfileImage(
        size = alertProfileImageSize,
        image = contact.profile.image,
        icon = contact.chatIconName
      )
    },
    // the alert shows the badge inline, so it skips the long-expired (ExpiredOld) badge here too
    profileBadge = if (contact.active && contact.profile.localBadge?.status != BadgeStatus.ExpiredOld) contact.profile.localBadge else null,
    nameCaption = planPopopxName?.shortStr,
    confirmText = generalGetString(if (contact.nextConnectPrepared) MR.strings.connect_plan_open_new_chat else MR.strings.connect_plan_open_chat),
    onConfirm = {
      openKnownContact(chatModel, rhId, close, contact)
    },
    connectOtherButton = connectOtherButton,
    onConnectOther = connectOtherLink?.let { link -> { withBGApi { planAndConnect(rhId, link, close = close) } } },
    onDismiss = null
  )
}

fun openKnownContact(chatModel: ChatModel, rhId: Long?, close: (() -> Unit)?, contact: Contact) {
  withBGApi {
    val c = chatModel.getContactChat(contact.contactId)
    if (c != null) {
      close?.invoke()
      openDirectChat(rhId, contact.contactId)
    }
  }
}

fun ownGroupLinkConfirmConnect(
  chatModel: ChatModel,
  rhId: Long?,
  connectionLink: CreatedConnLink,
  linkText: String,
  connectionPlan: ConnectionPlan?,
  groupInfo: GroupInfo,
  close: (() -> Unit)?,
  cleanup: (() -> Unit)?,
  planPopopxName: PopopxNameInfo? = null,
  connectOtherButton: String? = null,
  connectOtherLink: String? = null,
) {
  if (groupInfo.useRelays) {
    AlertManager.privacySensitive.showAlertDialogButtonsColumn(
      title = generalGetString(MR.strings.connect_plan_this_is_your_link_for_channel),
      text = String.format(generalGetString(MR.strings.connect_plan_this_is_your_link_for_channel_vName), nameWithDomain(groupInfo.displayName, planPopopxName)),
      buttons = {
        Column {
          SectionItemView({
            AlertManager.privacySensitive.hideAlert()
            openKnownGroup(chatModel, rhId, close, groupInfo)
            cleanup?.invoke()
          }) {
            Text(generalGetString(MR.strings.connect_plan_open_channel), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
          }
          if (connectOtherButton != null && connectOtherLink != null) {
            SectionItemView({
              AlertManager.privacySensitive.hideAlert()
              withBGApi { planAndConnect(rhId, connectOtherLink, close = close, cleanup = cleanup) }
            }) {
              Text(connectOtherButton, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
            }
          }
          SectionItemView({
            AlertManager.privacySensitive.hideAlert()
            cleanup?.invoke()
          }) {
            Text(stringResource(MR.strings.cancel_verb), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
          }
        }
      },
      onDismissRequest = cleanup,
      hostDevice = hostDevice(rhId),
    )
  } else {
    AlertManager.privacySensitive.showAlertDialogButtonsColumn(
      title = generalGetString(MR.strings.connect_plan_join_your_group),
      text = String.format(generalGetString(MR.strings.connect_plan_this_is_your_link_for_group_vName), groupInfo.displayName) + linkText,
      buttons = {
        Column {
          // Open group
          SectionItemView({
            AlertManager.privacySensitive.hideAlert()
            openKnownGroup(chatModel, rhId, close, groupInfo)
            cleanup?.invoke()
          }) {
            Text(generalGetString(MR.strings.connect_plan_open_group), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
          }
          // Use current profile
          SectionItemView({
            AlertManager.privacySensitive.hideAlert()
            withBGApi {
              connectViaUri(chatModel, rhId, connectionLink, incognito = false, connectionPlan, close, cleanup)
            }
          }) {
            Text(generalGetString(MR.strings.connect_use_current_profile), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.error)
          }
          // Use new incognito profile
          SectionItemView({
            AlertManager.privacySensitive.hideAlert()
            withBGApi {
              connectViaUri(chatModel, rhId, connectionLink, incognito = true, connectionPlan, close, cleanup)
            }
          }) {
            Text(generalGetString(MR.strings.connect_use_new_incognito_profile), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.error)
          }
          // Cancel
          SectionItemView({
            AlertManager.privacySensitive.hideAlert()
            cleanup?.invoke()
          }) {
            Text(stringResource(MR.strings.cancel_verb), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
          }
        }
      },
      onDismissRequest = cleanup,
      hostDevice = hostDevice(rhId),
    )
  }
}

private fun showOpenKnownGroupAlert(chatModel: ChatModel, rhId: Long?, close: (() -> Unit)?, groupInfo: GroupInfo, planPopopxName: PopopxNameInfo? = null, connectOtherButton: String? = null, connectOtherLink: String? = null) {
  val subscriberCount = if (groupInfo.useRelays) groupInfo.groupSummary.publicMemberCount?.let { subscriberCountStr(it) } else null
  AlertManager.privacySensitive.showOpenChatAlert(
    profileName = groupInfo.groupProfile.displayName,
    profileFullName = groupInfo.groupProfile.fullName,
    profileImage = {
      ProfileImage(
        size = alertProfileImageSize,
        image = groupInfo.groupProfile.image,
        icon = groupInfo.chatIconName
      )
    },
    nameCaption = planPopopxName?.shortStr,
    subtitle = subscriberCount,
    information = if (groupInfo.nextConnectPrepared || groupInfo.businessChat != null) {
      null
    } else {
      val isChannel = groupInfo.useRelays
      generalGetString(when (groupInfo.membership.memberRole) {
        GroupMemberRole.Observer -> if (isChannel) MR.strings.connect_plan_you_are_subscriber else MR.strings.connect_plan_you_are_observer
        GroupMemberRole.Moderator -> MR.strings.connect_plan_you_are_moderator
        GroupMemberRole.Admin -> MR.strings.connect_plan_you_are_admin
        GroupMemberRole.Owner -> MR.strings.connect_plan_you_are_owner
        else -> if (isChannel) MR.strings.connect_plan_you_are_contributor else MR.strings.connect_plan_you_are_member
      })
    },
    secondaryInformation = true,
    confirmText = generalGetString(
      if (groupInfo.useRelays) {
        MR.strings.connect_plan_open_channel
      } else if (groupInfo.businessChat == null) {
        MR.strings.connect_plan_open_group
      } else {
        if (groupInfo.nextConnectPrepared) MR.strings.connect_plan_open_new_chat else MR.strings.connect_plan_open_chat
      }
    ),
    onConfirm = {
      openKnownGroup(chatModel, rhId, close, groupInfo)
    },
    connectOtherButton = connectOtherButton,
    onConnectOther = connectOtherLink?.let { link -> { withBGApi { planAndConnect(rhId, link, close = close) } } },
    onDismiss = null
  )
}

fun openKnownGroup(chatModel: ChatModel, rhId: Long?, close: (() -> Unit)?, groupInfo: GroupInfo) {
  withBGApi {
    val g = chatModel.getGroupChat(groupInfo.groupId)
    if (g != null) {
      close?.invoke()
      openGroupChat(rhId, groupInfo.groupId)
    }
  }
}

fun showPrepareContactAlert(
  rhId: Long?,
  connectionLink: CreatedConnLink,
  contactShortLinkData: ContactShortLinkData,
  ownerVerification: OwnerVerification? = null,
  planPopopxName: PopopxNameInfo? = null,
  connectOtherButton: String? = null,
  connectOtherLink: String? = null,
  close: (() -> Unit)?,
  cleanup: (() -> Unit)?,
  meshFingerprint: String? = null,
) {
  AlertManager.privacySensitive.showOpenChatAlert(
    profileName = contactShortLinkData.profile.displayName,
    profileFullName = contactShortLinkData.profile.fullName,
    profileImage = {
      ProfileImage(
        size = alertProfileImageSize,
        image = contactShortLinkData.profile.image,
        icon =
          if (contactShortLinkData.business) MR.images.ic_work_filled_padded
          else peerTypeIcon(contactShortLinkData.profile.peerType)
      )
    },
    profileBadge = if (contactShortLinkData.localBadge?.status == BadgeStatus.ExpiredOld) null else contactShortLinkData.localBadge,
    nameCaption = planPopopxName?.shortStr,
    information = ownerVerificationMessage(ownerVerification),
    confirmText = generalGetString(MR.strings.connect_plan_open_new_chat),
    onConfirm = {
      AlertManager.privacySensitive.hidePinnedAlert()
      ModalManager.closeAllModalsEverywhere()
      withBGApi {
        val chat = chatModel.controller.apiPrepareContact(rhId, connectionLink, contactShortLinkData, planPopopxName?.nameDomain)
        if (chat != null) {
          (chat.chatInfo as? ChatInfo.Direct)?.contact?.let { contact ->
            bindScannedMeshFingerprint(contact, meshFingerprint, connectionLink.connFullLink, connectionLink.connShortLink)
          }
          withContext(Dispatchers.Main) {
            ChatController.chatModel.chatsContext.addChat(chat)
            openChat_(chatModel, rhId, close, chat)
          }
        }
        cleanup?.invoke()
      }
    },
    connectOtherButton = connectOtherButton,
    onConnectOther = connectOtherLink?.let { link -> { withBGApi { planAndConnect(rhId, link, close = close, cleanup = cleanup) } } },
    onDismiss = {
      cleanup?.invoke()
    }
  )
}

fun showPrepareGroupAlert(
  rhId: Long?,
  connectionLink: CreatedConnLink,
  groupShortLinkInfo: GroupShortLinkInfo?,
  groupShortLinkData: GroupShortLinkData,
  ownerVerification: OwnerVerification? = null,
  planPopopxName: PopopxNameInfo? = null,
  connectOtherButton: String? = null,
  connectOtherLink: String? = null,
  close: (() -> Unit)?,
  cleanup: (() -> Unit)?
) {
  val isChannel = !(groupShortLinkInfo?.direct ?: true)
  val subscriberCount = if (isChannel) groupShortLinkData.publicGroupData?.publicMemberCount?.let { subscriberCountStr(it) } else null
  AlertManager.privacySensitive.showOpenChatAlert(
    profileName = groupShortLinkData.groupProfile.displayName,
    profileFullName = groupShortLinkData.groupProfile.fullName,
    profileImage = {
      ProfileImage(
        size = alertProfileImageSize,
        image = groupShortLinkData.groupProfile.image,
        icon = if (isChannel) MR.images.ic_bigtop_updates_circle_filled else MR.images.ic_supervised_user_circle_filled
      )
    },
    nameCaption = planPopopxName?.shortStr,
    subtitle = subscriberCount,
    information = ownerVerificationMessage(ownerVerification),
    confirmText = generalGetString(if (isChannel) MR.strings.connect_plan_open_channel else MR.strings.connect_plan_open_group),
    onConfirm = {
      AlertManager.privacySensitive.hidePinnedAlert()
      withBGApi {
        val directLink = groupShortLinkInfo?.direct ?: true
        val chat = chatModel.controller.apiPrepareGroup(rhId, connectionLink, directLink = directLink, groupShortLinkData, planPopopxName?.nameDomain)
        if (chat != null) {
          withContext(Dispatchers.Main) {
            val relays = groupShortLinkInfo?.groupRelays
            if (!relays.isNullOrEmpty()) {
              val chatInfo = chat.chatInfo
              if (chatInfo is ChatInfo.Group) {
                chatModel.channelRelayHostnames[chatInfo.groupInfo.groupId] = relays
              }
            }
            ChatController.chatModel.chatsContext.addChat(chat)
            openChat_(chatModel, rhId, close, chat)
          }
        }
        cleanup?.invoke()
      }
    },
    connectOtherButton = connectOtherButton,
    onConnectOther = connectOtherLink?.let { link -> { withBGApi { planAndConnect(rhId, link, close = close, cleanup = cleanup) } } },
    onDismiss = {
      cleanup?.invoke()
    }
  )
}

fun ownerVerificationMessage(ov: OwnerVerification?): String? = when (ov) {
  is OwnerVerification.Verified -> generalGetString(MR.strings.owner_verification_passed)
  is OwnerVerification.Failed -> String.format(generalGetString(MR.strings.owner_verification_failed), ov.reason)
  null -> null
}
