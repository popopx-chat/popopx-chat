package chat.popopx.common.platform

import chat.popopx.common.AppLock
import chat.popopx.common.agent.PopopxAgentTaskWire
import chat.popopx.common.cfgsec.popopxServerConfigHiddenChatId
import chat.popopx.common.eco.popopxEcoSuppressesText
import chat.popopx.common.eco.popopxNodeUpdatesNotifications
import chat.popopx.common.model.*
import chat.popopx.common.schedule.PopopxBookingWire
import chat.popopx.common.schedule.PopopxScheduleWire
import chat.popopx.common.signal.popopxHidesSilentChat
import chat.popopx.common.views.call.RcvCallInvitation
import chat.popopx.common.views.chatlist.acceptContactRequest
import chat.popopx.common.views.chatlist.openChat
import chat.popopx.common.views.commerce.popopxCommerceSummary
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.common.views.schedule.PopopxBookingCopy
import chat.popopx.common.views.schedule.PopopxScheduleCopy
import chat.popopx.res.*
import kotlinx.coroutines.delay

enum class NotificationAction {
  ACCEPT_CONTACT_REQUEST
}

// Spec: spec/services/notifications.md#ntfManager
lateinit var ntfManager: NtfManager

abstract class NtfManager {
  fun notifyContactConnected(user: UserLike, contact: Contact) {
    // The one-time redemption leg's contact is not a person the user met: waking them with "new contact
    // connected" would announce the mechanism the whole leg exists to keep invisible.
    if (popopxHidesSilentChat(ChatInfo.Direct(contact))) return
    displayNotification(
      user = user,
      chatId = contact.id,
      displayName = contact.displayName,
      msgText = generalGetString(MR.strings.notification_contact_connected)
    )
  }

  fun notifyContactRequestReceived(user: UserLike, cInfo: ChatInfo.ContactRequest) {
    if (popopxHidesSilentChat(cInfo)) return
    displayNotification(
      user = user,
      chatId = cInfo.id,
      displayName = cInfo.displayName,
      msgText = generalGetString(MR.strings.notification_new_contact_request),
      image = cInfo.image,
      listOf(
        NotificationAction.ACCEPT_CONTACT_REQUEST to { acceptContactRequestAction(user.userId, incognito = false, cInfo.id) }
      )
    )
  }

  fun notifyMessageReceived(rhId: Long?, user: UserLike, cInfo: ChatInfo, cItem: ChatItem) {
    // The id gate: a conversation whose whole row is hidden from every list must not wake the user either.
    // The text gate below already covers the signed configuration frames themselves; this one also covers
    // anything else the channel may carry and the window between joining it and recording its id. The silent
    // redemption leg is hidden by the same rule for the same reason.
    if (popopxServerConfigHiddenChatId(user.userId, cInfo.chatType, cInfo.apiId) || popopxHidesSilentChat(cInfo)) return
    // The banner fires synchronously, before this device's row deletion, so it is the only moment a machine
    // line could ever reach the user's screen — and waking them for it would announce the ecosystem the line
    // is meant to be invisible to (NtfManager.swift:258).
    //
    // Two questions, asked together: the hidden machine lines, and the Mac Node's two deliveries. The upgrade
    // card is NOT hidden from the conversation — it is the one machine message the user must see — but it
    // must not wake them either, because the card itself is the reminder (deviation from a single combined
    // predicate, and the same choice iOS makes at NtfManager.swift:258).
    if (popopxEcoSuppressesText(cItem.content.msgContent?.text) || popopxNodeUpdatesNotifications(cInfo, cItem)) return
    if (
      cItem.showNotification &&
      cInfo.ntfsEnabled(cItem) &&
      (
          allowedToShowNotification() ||
              chatModel.chatId.value != cInfo.id ||
              chatModel.remoteHostId() != rhId)
    ) {
      displayNotification(user = user, chatId = cInfo.id, displayName = cInfo.displayName, msgText = hideMachineFrames(cItem, cInfo.isChannel))
    }
  }

  fun acceptContactRequestAction(userId: Long?, incognito: Boolean, chatId: ChatId) {
    val apiId = chatId.replace("<@", "").toLongOrNull() ?: return
    withLongRunningApi {
      awaitChatStartedIfNeeded(chatModel)
      // switching to the user the request was sent to, so that accepted contact is shown
      if (userId != null && userId != chatModel.currentUser.value?.userId && chatModel.currentUser.value != null) {
        chatModel.controller.showProgressIfNeeded {
          chatModel.controller.changeActiveUser(null, userId, null)
        }
        chatModel.clearOverlays.value = true
      }
      val isCurrentUser = chatModel.currentUser.value?.userId == userId
      acceptContactRequest(null, incognito, apiId, isCurrentUser, chatModel)
      cancelNotificationsForChat(chatId)
    }
  }

  fun openChatAction(userId: Long?, chatId: ChatId) {
    withLongRunningApi {
      awaitChatStartedIfNeeded(chatModel)
      if (userId != null && userId != chatModel.currentUser.value?.userId && chatModel.currentUser.value != null) {
        chatModel.controller.showProgressIfNeeded {
          chatModel.controller.changeActiveUser(null, userId, null)
        }
      }
      val cInfo = chatModel.getChat(chatId)?.chatInfo
      chatModel.clearOverlays.value = true
      if (cInfo != null && (cInfo is ChatInfo.Direct || cInfo is ChatInfo.Group)) openChat(secondaryChatsCtx = null, rhId = null, cInfo)
    }
  }

  fun showChatsAction(userId: Long?) {
    withLongRunningApi {
      awaitChatStartedIfNeeded(chatModel)
      if (userId != null && userId != chatModel.currentUser.value?.userId && chatModel.currentUser.value != null) {
        chatModel.controller.showProgressIfNeeded {
          chatModel.controller.changeActiveUser(null, userId, null)
        }
      }
      chatModel.chatId.value = null
      chatModel.clearOverlays.value = true
    }
  }

  fun acceptCallAction(chatId: ChatId) {
    AppLock.recheckAuthState()
    chatModel.clearOverlays.value = true
    val invitation = chatModel.callInvitations[chatId]
    if (invitation == null) {
      AlertManager.shared.showAlertMsg(generalGetString(MR.strings.call_already_ended))
    } else {
      chatModel.callManager.acceptIncomingCall(invitation = invitation)
    }
  }

  abstract fun notifyCallInvitation(invitation: RcvCallInvitation): Boolean
  abstract fun hasNotificationsForChat(chatId: String): Boolean
  abstract fun cancelNotificationsForChat(chatId: String)
  abstract fun cancelNotificationsForUser(userId: Long)
  abstract fun displayNotification(user: UserLike, chatId: String, displayName: String, msgText: String, image: String? = null, actions: List<Pair<NotificationAction, () -> Unit>> = emptyList())
  abstract fun cancelCallNotification()
  abstract fun cancelAllNotifications()
  abstract fun showMessage(title: String, text: String)
  // Android only
  abstract fun androidCreateNtfChannelsMaybeShowAlert()

  private suspend fun awaitChatStartedIfNeeded(chatModel: ChatModel, timeout: Long = 30_000) {
    // Still decrypting database
    if (chatModel.chatRunning.value == null) {
      val step = 50L
      for (i in 0..(timeout / step)) {
        if (chatModel.chatRunning.value == true || chatModel.controller.appPrefs.onboardingStage.get() == OnboardingStage.Step1_POPOPXInfo) {
          break
        }
        delay(step)
      }
    }
  }

  /**
   * The banner's text: a machine card describes itself, everything else is the ordinary preview.
   *
   * The chat row replaces these frames with the same summaries (ChatPreviewView.kt:260-276), but the
   * banner fires before the row is drawn and was reading the raw marker — `::POPOPX_SCHEDULE::v1::{…}`
   * in a notification. The parse functions are marker-gated, so ordinary text falls through untouched.
   */
  private fun hideMachineFrames(cItem: ChatItem, isChannel: Boolean): String {
    val text = (cItem.content.msgContent as? MsgContent.MCText)?.text
    if (text != null) {
      PopopxAgentTaskWire.parseVisibleCard(text)?.let { return it.title }
      PopopxScheduleWire.parseVisibleCard(text)?.let { return PopopxScheduleCopy.spoken(it) }
      PopopxBookingWire.parseVisibleCard(text)?.let {
        return "${PopopxBookingCopy.spokenPrefix()} · ${PopopxBookingCopy.state(it.state)}"
      }
    }
    popopxCommerceSummary(cItem.content.msgContent?.text)?.let { return it }
    return hideSecrets(cItem, isChannel)
  }

  private fun hideSecrets(cItem: ChatItem, isChannel: Boolean = false): String {
    val md = cItem.formattedText
    return if (md != null) {
      var res = ""
      for (ft in md) {
        res += when (ft.format) {
          is Format.Secret -> "..."
          is Format.Markup -> ft.format.token.previewText
          is Format.Escape -> ""
          else -> ft.text
        }
      }
      if (cItem.content.msgContent is MsgContent.MCReport) generalGetString(MR.strings.notification_group_report).format(res) else res
    } else {
      val mc = cItem.content.msgContent
      if (mc is MsgContent.MCReport) {
        generalGetString(MR.strings.notification_group_report).format(cItem.text(isChannel).ifEmpty { mc.reason.text })
      } else {
        cItem.text(isChannel)
      }
    }
  }
}
