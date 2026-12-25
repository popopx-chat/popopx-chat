package chat.popopx.common.views.chatlist

import SectionItemView
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.mesh.PopopxChatListLedgerSnapshot
import chat.popopx.common.model.*
import chat.popopx.common.model.ChatModel.controller
import chat.popopx.common.platform.*
import chat.popopx.common.ui.components.POPOPX_ASYNC_ACTION_TIMEOUT_MS
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.chat.*
import chat.popopx.common.views.chat.group.*
import chat.popopx.common.views.chat.item.ItemAction
import chat.popopx.common.views.chat.item.previewDate
import chat.popopx.common.views.contacts.onRequestAccepted
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.newchat.*
import chat.popopx.res.*
import kotlinx.coroutines.*

// Spec: spec/client/chat-list.md#ChatListNavLinkView
@Composable
fun ChatListNavLinkView(
  chat: Chat,
  nextChatSelected: State<Boolean>,
  ledgerSnapshot: PopopxChatListLedgerSnapshot = PopopxChatListLedgerSnapshot.Empty,
) {
  val showMenu = remember { mutableStateOf(false) }
  val showMarkRead = remember(chat.chatStats.unreadCount, chat.chatStats.unreadChat) {
    chat.chatStats.unreadCount > 0 || chat.chatStats.unreadChat
  }
  val disabled = chatModel.chatRunning.value == false || chatModel.deletedChats.value.contains(chat.remoteHostId to chat.chatInfo.id)
  val linkMode by remember { chatModel.controller.appPrefs.popopxLinkMode.state }
  LaunchedEffect(chat.id) {
    showMenu.value = false
    delay(500L)
  }
  val selectedChat = remember(chat.id) { derivedStateOf { chat.id == chatModel.chatId.value } }
  val showChatPreviews = chatModel.showChatPreviews.value
  val inProgress = remember { mutableStateOf(false) }
  var progressByTimeout by rememberSaveable { mutableStateOf(false) }

  if (inProgress.value || progressByTimeout) {
    LaunchedEffect(inProgress.value) {
      if (inProgress.value) {
        delay(1000)
        progressByTimeout = inProgress.value
      } else {
        progressByTimeout = false
      }
    }
  }

  val scope = rememberCoroutineScope()

  when (chat.chatInfo) {
    is ChatInfo.Direct -> {
      val contact = chat.chatInfo.contact
      val defaultClickAction = { if (chatModel.chatId.value != chat.id) scope.launch { directChatAction(chat.remoteHostId, chat.chatInfo.contact, chatModel) } }
      // iOS `directRow` (`ChatsListView.swift:1497`): read/pin/mute only once the request gate is
      // passed; a pending outgoing connection has nothing to read or mute, so its only action is Delete.
      val leadingActions = if (contact.nextAcceptContactRequest || contact.activeConn == null) emptyList() else listOf(
        swipeReadAction(chat, showMarkRead),
        swipeFavoriteAction(chat, chat.chatInfo.chatSettings?.favorite == true),
        swipeNtfsAction(chat, contact.chatSettings.enableNtfs.nextMode(false)),
      )
      val requestId = contact.contactRequestId
      val groupDirectInv = contact.groupDirectInv
      val trailingActions = if (contact.nextAcceptContactRequest) {
        when {
          requestId != null -> listOfNotNull(
            swipeAcceptRequestAction(chat.remoteHostId, requestId, incognito = false, close = null),
            if (chatModel.addressShortLinkDataSet()) null else swipeAcceptRequestAction(chat.remoteHostId, requestId, incognito = true, close = null),
            swipeRejectRequestAction(chat.remoteHostId, requestId),
          )
          groupDirectInv != null && !groupDirectInv.memberRemoved -> listOf(
            swipeAcceptMemberAction(chat.remoteHostId, contact, close = null),
            swipeRejectMemberAction(chat.remoteHostId, contact),
          )
          else -> listOf(swipeDeleteContactAction(chat))
        }
      } else if (contact.activeConn != null) {
        listOfNotNull(
          swipeTagAction(chat),
          if (chat.chatItems.isEmpty()) null else swipeClearAction(chat),
          swipeDeleteContactAction(chat),
        )
      } else {
        listOf(swipeDeleteContactAction(chat))
      }
      ChatListNavLinkLayout(
        chatLinkPreview = {
          tryOrShowError("${chat.id}ChatListNavLink", error = { ErrorChatListItem() }) {
            ChatPreviewView(chat, showChatPreviews, chatModel.draft.value, chatModel.draftChatId.value, chatModel.currentUser.value?.profile?.displayName, disabled, linkMode, inProgress = false, progressByTimeout = false, defaultClickAction, ledgerSnapshot)
          }
        },
        click = defaultClickAction,
        dropdownMenuItems = {
          tryOrShowError("${chat.id}ChatListNavLinkDropdown", error = {}) {
            ContactMenuItems(chat, chat.chatInfo.contact, chatModel, showMenu, showMarkRead)
          }
        },
        showMenu,
        disabled,
        selectedChat,
        nextChatSelected,
        leadingActions = leadingActions,
        trailingActions = trailingActions,
      )
    }
    is ChatInfo.Group -> {
      val groupInfo = chat.chatInfo.groupInfo
      val defaultClickAction = { if (!inProgress.value && chatModel.chatId.value != chat.id) scope.launch { groupChatAction(chat.remoteHostId, chat.chatInfo.groupInfo, chatModel, inProgress) } }
      // iOS `groupRow` (`ChatsListView.swift:1553`): an invitation has no read/pin/mute; the joined
      // group has all three.
      val leadingActions = if (groupInfo.membership.memberStatus == GroupMemberStatus.MemInvited || groupInfo.membership.memberStatus == GroupMemberStatus.MemAccepted) emptyList() else listOf(
        swipeReadAction(chat, showMarkRead),
        swipeFavoriteAction(chat, chat.chatInfo.chatSettings?.favorite == true),
        swipeNtfsAction(chat, groupInfo.chatSettings.enableNtfs.nextMode(true)),
      )
      val trailingActions = when (groupInfo.membership.memberStatus) {
        GroupMemberStatus.MemInvited -> listOfNotNull(
          if (inProgress.value) null else swipeJoinAction(chat, groupInfo, inProgress),
          if (groupInfo.canDelete) swipeDeleteGroupAction(chat, groupInfo) else null,
        )
        GroupMemberStatus.MemAccepted -> listOfNotNull(
          swipeTagAction(chat),
          if (groupInfo.membership.memberCurrentOrPending && !(groupInfo.useRelays && groupInfo.isOwner)) swipeLeaveAction(chat, groupInfo) else null,
          if (groupInfo.canDelete) swipeDeleteGroupAction(chat, groupInfo) else null,
        )
        else -> listOfNotNull(
          swipeTagAction(chat),
          if (chat.chatStats.reportsCount > 0 && groupInfo.membership.memberRole >= GroupMemberRole.Moderator) swipeArchiveReportsAction(chat) else null,
          if (chat.chatItems.isEmpty()) null else swipeClearAction(chat),
          if (groupInfo.membership.memberCurrentOrPending && !(groupInfo.useRelays && groupInfo.isOwner)) swipeLeaveAction(chat, groupInfo) else null,
          if (groupInfo.canDelete) swipeDeleteGroupAction(chat, groupInfo) else null,
        )
      }
      ChatListNavLinkLayout(
        chatLinkPreview = {
          tryOrShowError("${chat.id}ChatListNavLink", error = { ErrorChatListItem() }) {
            ChatPreviewView(chat, showChatPreviews, chatModel.draft.value, chatModel.draftChatId.value, chatModel.currentUser.value?.profile?.displayName, disabled, linkMode, inProgress.value, progressByTimeout, defaultClickAction, ledgerSnapshot)
          }
        },
        click = defaultClickAction,
        dropdownMenuItems = {
          tryOrShowError("${chat.id}ChatListNavLinkDropdown", error = {}) {
            GroupMenuItems(chat, chat.chatInfo.groupInfo, chatModel, showMenu, inProgress, showMarkRead)
          }
        },
        showMenu,
        disabled,
        selectedChat,
        nextChatSelected,
        leadingActions = leadingActions,
        trailingActions = trailingActions,
      )
    }
    is ChatInfo.Local -> {
      val defaultClickAction = { if (chatModel.chatId.value != chat.id) scope.launch { noteFolderChatAction(chat.remoteHostId, chat.chatInfo.noteFolder) } }
      ChatListNavLinkLayout(
        chatLinkPreview = {
          tryOrShowError("${chat.id}ChatListNavLink", error = { ErrorChatListItem() }) {
            ChatPreviewView(chat, showChatPreviews, chatModel.draft.value, chatModel.draftChatId.value, chatModel.currentUser.value?.profile?.displayName, disabled, linkMode, inProgress = false, progressByTimeout = false, defaultClickAction, ledgerSnapshot)
          }
        },
        click = defaultClickAction,
        dropdownMenuItems = {
          tryOrShowError("${chat.id}ChatListNavLinkDropdown", error = {}) {
            NoteFolderMenuItems(chat, showMenu, showMarkRead)
          }
        },
        showMenu,
        disabled,
        selectedChat,
        nextChatSelected,
        // iOS `noteFolderRow` (`ChatsListView.swift:1627`): only Read/Unread on the left and Clear
        // on the right; pin and mute mean nothing for a feed only you read.
        leadingActions = listOf(swipeReadAction(chat, showMarkRead)),
        trailingActions = if (chat.chatItems.isEmpty()) emptyList() else listOf(swipeClearNotesAction(chat)),
      )
    }
    is ChatInfo.ContactRequest ->
      ChatListNavLinkLayout(
        chatLinkPreview = {
          tryOrShowError("${chat.id}ChatListNavLink", error = { ErrorChatListItem() }) {
            ContactRequestView(chat.chatInfo)
          }
        },
        click = { contactRequestAlertDialog(chat.remoteHostId, chat.chatInfo, chatModel) { onRequestAccepted(it) } },
        dropdownMenuItems = {
          tryOrShowError("${chat.id}ChatListNavLinkDropdown", error = {}) {
            ContactRequestMenuItems(chat.remoteHostId, contactRequestId = chat.chatInfo.apiId, chatModel, showMenu)
          }
        },
        showMenu,
        disabled,
        selectedChat,
        nextChatSelected,
        // iOS `contactRequestRow` (`ChatsListView.swift:1635`): accept / accept incognito / reject.
        trailingActions = listOfNotNull(
          swipeAcceptRequestAction(chat.remoteHostId, chat.chatInfo.apiId, incognito = false, close = { onRequestAccepted(it) }),
          if (chatModel.addressShortLinkDataSet()) null else swipeAcceptRequestAction(chat.remoteHostId, chat.chatInfo.apiId, incognito = true, close = { onRequestAccepted(it) }),
          swipeRejectRequestAction(chat.remoteHostId, chat.chatInfo.apiId),
        ),
      )
    is ChatInfo.ContactConnection ->
      ChatListNavLinkLayout(
        chatLinkPreview = {
          tryOrShowError("${chat.id}ChatListNavLink", error = { ErrorChatListItem() }) {
            ContactConnectionView(chat.chatInfo.contactConnection)
          }
        },
        click = {
          chatModel.chatId.value = chat.id
        },
        dropdownMenuItems = {
          tryOrShowError("${chat.id}ChatListNavLinkDropdown", error = {}) {
            ContactConnectionMenuItems(chat.remoteHostId, chat.chatInfo, chatModel, showMenu)
          }
        },
        showMenu,
        disabled,
        selectedChat,
        nextChatSelected,
        // iOS `contactConnectionRow` (`ChatsListView.swift:1645`): Delete, then Name.
        trailingActions = listOf(
          swipeDeleteConnectionAction(chat.remoteHostId, chat.chatInfo),
          swipeNameConnectionAction(chat.remoteHostId, chat.chatInfo),
        ),
      )
    is ChatInfo.InvalidJSON ->
      ChatListNavLinkLayout(
        chatLinkPreview = {
          tryOrShowError("${chat.id}ChatListNavLink", error = { ErrorChatListItem() }) {
            InvalidDataView()
          }
        },
        click = {
          chatModel.chatId.value = chat.id
        },
        dropdownMenuItems = null,
        showMenu,
        disabled,
        selectedChat,
        nextChatSelected,
      )
  }
}

@Composable
fun ErrorChatListItem() {
  Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
    Text(stringResource(MR.strings.error_showing_content), color = MaterialTheme.colors.error, fontStyle = FontStyle.Italic)
  }
}

suspend fun directChatAction(rhId: Long?, contact: Contact, chatModel: ChatModel) {
  when {
    contact.isContactCard -> askCurrentOrIncognitoProfileConnectContactViaAddress(chatModel, rhId, contact, close = null, openChat = true)
    else -> openDirectChat(rhId, contact.contactId)
  }
}

suspend fun groupChatAction(rhId: Long?, groupInfo: GroupInfo, chatModel: ChatModel, inProgress: MutableState<Boolean>? = null) {
  when (groupInfo.membership.memberStatus) {
    GroupMemberStatus.MemInvited -> acceptGroupInvitationAlertDialog(rhId, groupInfo, chatModel, inProgress)
    GroupMemberStatus.MemAccepted -> groupInvitationAcceptedAlert(rhId)
    else -> openGroupChat(rhId, groupInfo.groupId)
  }
}

suspend fun noteFolderChatAction(rhId: Long?, noteFolder: NoteFolder) = openChat(secondaryChatsCtx = null, rhId, ChatInfo.Local(noteFolder))

suspend fun openDirectChat(rhId: Long?, contactId: Long) = openChat(secondaryChatsCtx = null, rhId, ChatType.Direct, contactId)

suspend fun openGroupChat(rhId: Long?, groupId: Long) = openChat(secondaryChatsCtx = null, rhId, ChatType.Group, groupId)

suspend fun openChat(secondaryChatsCtx: ChatModel.ChatsContext?, rhId: Long?, chatInfo: ChatInfo) = openChat(secondaryChatsCtx, rhId, chatInfo.chatType, chatInfo.apiId)

suspend fun openChat(
  secondaryChatsCtx: ChatModel.ChatsContext?,
  rhId: Long?,
  chatType: ChatType,
  apiId: Long,
  openAroundItemId: Long? = null
) {
  if (secondaryChatsCtx != null) {
    chatModel.secondaryChatsContext.value = secondaryChatsCtx
  }
  apiLoadMessages(
    chatsCtx = secondaryChatsCtx ?: chatModel.chatsContext,
    rhId,
    chatType,
    apiId,
    if (openAroundItemId != null) {
      ChatPagination.Around(openAroundItemId, ChatPagination.INITIAL_COUNT)
    } else {
      ChatPagination.Initial(ChatPagination.INITIAL_COUNT)
    },
    contentTag = null,
    "",
    openAroundItemId
  )
}

suspend fun openLoadedChat(chat: Chat) {
  withContext(Dispatchers.Main) {
    chatModel.chatsContext.chatItems.replaceAll(chat.chatItems)
    chatModel.chatId.value = chat.chatInfo.id
    chatModel.chatsContext.chatState.clear()
  }
}

suspend fun apiFindMessages(chatsCtx: ChatModel.ChatsContext, ch: Chat, contentTag: MsgContentTag?, search: String) {
  withContext(Dispatchers.Main) {
    chatsCtx.chatItems.clearAndNotify()
  }
  val pagination = if (search.isNotEmpty() || contentTag != null) ChatPagination.Last(ChatPagination.INITIAL_COUNT) else ChatPagination.Initial(ChatPagination.INITIAL_COUNT)
  apiLoadMessages(chatsCtx, ch.remoteHostId, ch.chatInfo.chatType, ch.chatInfo.apiId, pagination, contentTag, search)
}

suspend fun setGroupMembers(rhId: Long?, groupInfo: GroupInfo, chatModel: ChatModel) = coroutineScope {
  // groupMembers loading can take a long time and if the user already closed the screen, coroutine may be canceled
  val groupMembers = chatModel.controller.apiListMembers(rhId, groupInfo.groupId)
  val currentMembersById = chatModel.groupMembers.value.associateBy { it.id }
  val newMembers = groupMembers.map { newMember ->
    val currentMember = currentMembersById[newMember.id]
    val currentMemberStats = currentMember?.activeConn?.connectionStats
    val newMemberConn = newMember.activeConn
    if (currentMemberStats != null && newMemberConn != null && newMemberConn.connectionStats == null) {
      newMember.copy(activeConn = newMemberConn.copy(connectionStats = currentMemberStats))
    } else {
      newMember
    }
  }
  withContext(Dispatchers.Main) {
    if (chatModel.chatId.value != groupInfo.id) return@withContext
    chatModel.groupMembersIndexes.value = emptyMap()
    chatModel.groupMembers.value = newMembers
    chatModel.membersLoaded.value = true
    chatModel.populateGroupMembersIndexes()
  }
}

@Composable
fun ContactMenuItems(chat: Chat, contact: Contact, chatModel: ChatModel, showMenu: MutableState<Boolean>, showMarkRead: Boolean) {
  if (contact.nextAcceptContactRequest) {
    if (contact.contactRequestId != null) {
      ContactRequestMenuItems(chat.remoteHostId, contactRequestId = contact.contactRequestId, chatModel, showMenu)
    } else if (contact.groupDirectInv != null && !contact.groupDirectInv.memberRemoved) {
      MemberContactRequestMenuItems(chat.remoteHostId, contact, showMenu)
    } else {
      DeleteContactAction(chat, chatModel, showMenu)
    }
  } else {
    if (contact.activeConn != null) {
      if (showMarkRead) {
        MarkReadChatAction(chat, showMenu)
      } else {
        MarkUnreadChatAction(chat, chatModel, showMenu)
      }
      ToggleFavoritesChatAction(chat, chatModel, chat.chatInfo.chatSettings?.favorite == true, showMenu)
      ToggleNotificationsChatAction(chat, chatModel, contact.chatSettings.enableNtfs.nextMode(false), showMenu)
      TagListAction(chat, showMenu)
      ClearChatAction(chat, showMenu)
    }
    DeleteContactAction(chat, chatModel, showMenu)
  }
}

@Composable
fun GroupMenuItems(
  chat: Chat,
  groupInfo: GroupInfo,
  chatModel: ChatModel,
  showMenu: MutableState<Boolean>,
  inProgress: MutableState<Boolean>,
  showMarkRead: Boolean
) {
  when (groupInfo.membership.memberStatus) {
    GroupMemberStatus.MemInvited -> {
      if (!inProgress.value) {
        JoinGroupAction(chat, groupInfo, chatModel, showMenu, inProgress)
      }
      if (groupInfo.canDelete) {
        DeleteGroupAction(chat, groupInfo, chatModel, showMenu)
      }
    }
    GroupMemberStatus.MemAccepted -> {
      if (groupInfo.membership.memberCurrentOrPending && !(groupInfo.useRelays && groupInfo.isOwner)) {
        LeaveGroupAction(chat.remoteHostId, groupInfo, chatModel, showMenu)
      }
      if (groupInfo.canDelete) {
        DeleteGroupAction(chat, groupInfo, chatModel, showMenu)
      }
    }
    else -> {
      if (showMarkRead) {
        MarkReadChatAction(chat, showMenu)
      } else {
        MarkUnreadChatAction(chat, chatModel, showMenu)
      }
      ToggleFavoritesChatAction(chat, chatModel, chat.chatInfo.chatSettings?.favorite == true, showMenu)
      ToggleNotificationsChatAction(chat, chatModel, groupInfo.chatSettings.enableNtfs.nextMode(true), showMenu)
      TagListAction(chat, showMenu)
      if (chat.chatStats.reportsCount > 0 && groupInfo.membership.memberRole >= GroupMemberRole.Moderator) {
        ArchiveAllReportsItemAction(showMenu) {
          archiveAllReportsForMe(chat.remoteHostId, chat.chatInfo.apiId)
        }
      }
      ClearChatAction(chat, showMenu)
      if (groupInfo.membership.memberCurrentOrPending && !(groupInfo.useRelays && groupInfo.isOwner)) {
        LeaveGroupAction(chat.remoteHostId, groupInfo, chatModel, showMenu)
      }
      if (groupInfo.canDelete) {
        DeleteGroupAction(chat, groupInfo, chatModel, showMenu)
      }
    }
  }
}

@Composable
fun NoteFolderMenuItems(chat: Chat, showMenu: MutableState<Boolean>, showMarkRead: Boolean) {
  if (showMarkRead) {
    MarkReadChatAction(chat, showMenu)
  } else {
    MarkUnreadChatAction(chat, chatModel, showMenu)
  }
  ClearNoteFolderAction(chat, showMenu)
}

@Composable
fun MarkReadChatAction(chat: Chat, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.mark_read),
    painterResource(MR.images.ic_check),
    onClick = {
      markChatRead(chat)
      ntfManager.cancelNotificationsForChat(chat.id)
      showMenu.value = false
    }
  )
}

@Composable
fun MarkUnreadChatAction(chat: Chat, chatModel: ChatModel, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.mark_unread),
    painterResource(MR.images.ic_mark_chat_unread),
    onClick = {
      markChatUnread(chat, chatModel)
      showMenu.value = false
    }
  )
}

@Composable
fun TagListAction(
  chat: Chat,
  showMenu: MutableState<Boolean>
) {
  val userTags = remember { chatModel.userTags }
  ItemAction(
    stringResource(if (chat.chatInfo.chatTags.isNullOrEmpty()) MR.strings.add_to_list else MR.strings.change_list),
    painterResource(MR.images.ic_label),
    onClick = {
      ModalManager.start.showModalCloseable { close ->
        if (userTags.value.isEmpty()) {
          TagListEditor(rhId = chat.remoteHostId, chat = chat, close = close)
        } else {
          TagListView(rhId = chat.remoteHostId, chat = chat, close = close, reorderMode = false)
        }
      }
      showMenu.value = false
    }
  )
}

@Composable
fun ToggleFavoritesChatAction(chat: Chat, chatModel: ChatModel, favorite: Boolean, showMenu: MutableState<Boolean>) {
  ItemAction(
    if (favorite) stringResource(MR.strings.unfavorite_chat) else stringResource(MR.strings.favorite_chat),
    if (favorite) painterResource(MR.images.ic_star_off) else painterResource(MR.images.ic_star),
    onClick = {
      toggleChatFavorite(chat.remoteHostId, chat.chatInfo, !favorite, chatModel)
      showMenu.value = false
    }
  )
}

@Composable
fun ToggleNotificationsChatAction(chat: Chat, chatModel: ChatModel, nextMsgFilter: MsgFilter, showMenu: MutableState<Boolean>) {
  ItemAction(
    generalGetString(nextMsgFilter.text(chat.chatInfo.hasMentions)),
    painterResource(nextMsgFilter.icon),
    onClick = {
      toggleNotifications(chat.remoteHostId, chat.chatInfo, nextMsgFilter, chatModel)
      showMenu.value = false
    }
  )
}

@Composable
fun ClearChatAction(chat: Chat, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.clear_chat_menu_action),
    painterResource(MR.images.ic_settings_backup_restore),
    onClick = {
      clearChatDialog(chat)
      showMenu.value = false
    },
    color = WarningOrange
  )
}

@Composable
fun ClearNoteFolderAction(chat: Chat, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.clear_chat_menu_action),
    painterResource(MR.images.ic_settings_backup_restore),
    onClick = {
      clearNoteFolderDialog(chat)
      showMenu.value = false
    },
    color = WarningOrange
  )
}

@Composable
fun DeleteContactAction(chat: Chat, chatModel: ChatModel, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.delete_contact_menu_action),
    painterResource(MR.images.ic_delete),
    onClick = {
      deleteContactDialog(chat, chatModel)
      showMenu.value = false
    },
    color = Color.Red
  )
}

@Composable
fun DeleteGroupAction(chat: Chat, groupInfo: GroupInfo, chatModel: ChatModel, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.delete_group_menu_action),
    painterResource(MR.images.ic_delete),
    onClick = {
      deleteGroupDialog(chat, groupInfo, chatModel)
      showMenu.value = false
    },
    color = Color.Red
  )
}

@Composable
fun JoinGroupAction(
  chat: Chat,
  groupInfo: GroupInfo,
  chatModel: ChatModel,
  showMenu: MutableState<Boolean>,
  inProgress: MutableState<Boolean>
) {
  val joinGroup: () -> Unit = {
    withBGApi {
      inProgress.value = true
      chatModel.controller.apiJoinGroup(chat.remoteHostId, groupInfo.groupId)
      inProgress.value = false
    }
  }
  ItemAction(
    if (chat.chatInfo.incognito) stringResource(MR.strings.join_group_incognito_button) else stringResource(MR.strings.join_group_button),
    if (chat.chatInfo.incognito) painterResource(MR.images.ic_theater_comedy_filled) else painterResource(MR.images.ic_login),
    color = if (chat.chatInfo.incognito) Indigo else MaterialTheme.colors.onBackground,
    onClick = {
      joinGroup()
      showMenu.value = false
    }
  )
}

@Composable
fun LeaveGroupAction(rhId: Long?, groupInfo: GroupInfo, chatModel: ChatModel, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.leave_group_button),
    painterResource(MR.images.ic_logout),
    onClick = {
      leaveGroupDialog(rhId, groupInfo, chatModel)
      showMenu.value = false
    },
    color = Color.Red
  )
}

@Composable
fun ContactRequestMenuItems(rhId: Long?, contactRequestId: Long, chatModel: ChatModel, showMenu: MutableState<Boolean>, onSuccess: ((chat: Chat) -> Unit)? = null) {
  ItemAction(
    stringResource(MR.strings.accept_contact_button),
    painterResource(MR.images.ic_check),
    color = MaterialTheme.colors.onBackground,
    onClick = {
      acceptContactRequest(rhId, incognito = false, contactRequestId, true, chatModel, onSuccess)
      showMenu.value = false
    }
  )
  if (!chatModel.addressShortLinkDataSet()) {
    ItemAction(
      stringResource(MR.strings.accept_contact_incognito_button),
      painterResource(MR.images.ic_theater_comedy),
      color = MaterialTheme.colors.onBackground,
      onClick = {
        acceptContactRequest(rhId, incognito = true, contactRequestId, true, chatModel, onSuccess)
        showMenu.value = false
      }
    )
  }
  ItemAction(
    stringResource(MR.strings.reject_contact_button),
    painterResource(MR.images.ic_close),
    onClick = {
      rejectContactRequest(rhId, contactRequestId, chatModel)
      showMenu.value = false
    },
    color = Color.Red
  )
}

@Composable
fun MemberContactRequestMenuItems(rhId: Long?, contact: Contact, showMenu: MutableState<Boolean>, onSuccess: ((chat: Chat) -> Unit)? = null) {
  ItemAction(
    stringResource(MR.strings.accept_contact_button),
    painterResource(MR.images.ic_check),
    color = MaterialTheme.colors.onBackground,
    onClick = {
      acceptMemberContact(rhId, contact.contactId, onSuccess)
      showMenu.value = false
    }
  )
  ItemAction(
    stringResource(MR.strings.reject_contact_button),
    painterResource(MR.images.ic_close),
    onClick = {
      showRejectMemberContactRequestAlert(rhId, contact)
      showMenu.value = false
    },
    color = Color.Red
  )
}

@Composable
fun ContactConnectionMenuItems(rhId: Long?, chatInfo: ChatInfo.ContactConnection, chatModel: ChatModel, showMenu: MutableState<Boolean>) {
  ItemAction(
    stringResource(MR.strings.set_contact_name),
    painterResource(MR.images.ic_edit),
    onClick = {
      ModalManager.center.closeModals()
      ModalManager.end.closeModals()
      ModalManager.center.showModalCloseable(settings = true, cardScreen = true) { close ->
        ContactConnectionInfoView(chatModel, rhId, chatInfo.contactConnection.connLinkInv, chatInfo.contactConnection, true, close)
      }
      showMenu.value = false
    },
  )
  ItemAction(
    stringResource(MR.strings.delete_verb),
    painterResource(MR.images.ic_delete),
    onClick = {
      deleteContactConnectionAlert(rhId, chatInfo.contactConnection, chatModel) {
        chatModel.dismissConnReqView(chatInfo.contactConnection.id)
      }
      showMenu.value = false
    },
    color = Color.Red
  )
}

@Composable
private fun InvalidDataView() {
  Row {
    ProfileImage(72.dp, null, MR.images.ic_account_circle_filled, MaterialTheme.colors.secondary)
    Column(
      modifier = Modifier
        .padding(horizontal = 8.dp)
        .weight(1F)
    ) {
      Text(
        stringResource(MR.strings.invalid_data),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.h3,
        fontWeight = FontWeight.Bold,
        color = Color.Red
      )
      val height = with(LocalDensity.current) { 46.sp.toDp() }
      Spacer(Modifier.height(height))
    }
  }
}

@Composable
private fun ArchiveAllReportsItemAction(showMenu: MutableState<Boolean>, archiveReports: () -> Unit) {
  ItemAction(
    stringResource(MR.strings.archive_reports),
    painterResource(MR.images.ic_inventory_2),
    onClick = {
      showArchiveAllReportsForMeAlert(archiveReports)
      showMenu.value = false
    }
  )
}

fun markChatRead(c: Chat) {
  var chat = c
  withApi {
    if (chat.chatStats.unreadCount > 0) {
      // A chat-level read starts the countdown of every timed item on the server, destroying the
      // ones never opened. When the previews show such an item, clear the other previewed unread
      // items one by one and leave the timed ones until their chat is opened.
      val timedAwareIds = unreadIdsExcludingTimed(chat.chatItems)
      if (timedAwareIds != null) {
        withContext(Dispatchers.Main) {
          chatModel.chatsContext.markChatItemsRead(chat.remoteHostId, chat.chatInfo.id, timedAwareIds)
        }
        if (timedAwareIds.isNotEmpty()) {
          val updatedChatInfo = chatModel.controller.apiChatItemsRead(
            chat.remoteHostId,
            chat.chatInfo.chatType,
            chat.chatInfo.apiId,
            chat.chatInfo.groupChatScope(),
            timedAwareIds
          )
          if (updatedChatInfo != null) {
            withContext(Dispatchers.Main) {
              chatModel.chatsContext.updateChatInfo(chat.remoteHostId, updatedChatInfo)
            }
          }
        }
      } else {
        withContext(Dispatchers.Main) {
          chatModel.chatsContext.markChatItemsRead(chat.remoteHostId, chat.chatInfo.id)
        }
        chatModel.controller.apiChatRead(
          chat.remoteHostId,
          chat.chatInfo.chatType,
          chat.chatInfo.apiId
        )
      }
      withContext(Dispatchers.Main) {
        chatModel.secondaryChatsContext.value?.markChatItemsRead(chat.remoteHostId, chat.chatInfo.id)
      }
      chat = chatModel.getChat(chat.id) ?: return@withApi
    }
    if (chat.chatStats.unreadChat) {
      val success = chatModel.controller.apiChatUnread(
        chat.remoteHostId,
        chat.chatInfo.chatType,
        chat.chatInfo.apiId,
        false
      )
      if (success) {
        withContext(Dispatchers.Main) {
          chatModel.chatsContext.replaceChat(chat.remoteHostId, chat.id, chat.copy(chatStats = chat.chatStats.copy(unreadChat = false)))
          chatModel.chatsContext.markChatTagRead(chat)
        }
      }
    }
  }
}

fun markChatUnread(chat: Chat, chatModel: ChatModel) {
  // Just to be sure
  if (chat.chatStats.unreadChat) return

  withApi {
    val wasUnread = chat.unreadTag
    val success = chatModel.controller.apiChatUnread(
      chat.remoteHostId,
      chat.chatInfo.chatType,
      chat.chatInfo.apiId,
      true
    )
    if (success) {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.replaceChat(chat.remoteHostId, chat.id, chat.copy(chatStats = chat.chatStats.copy(unreadChat = true)))
        chatModel.chatsContext.updateChatTagReadInPrimaryContext(chat, wasUnread)
      }
    }
  }
}

fun contactRequestAlertDialog(rhId: Long?, contactRequest: ChatInfo.ContactRequest, chatModel: ChatModel, onSucess: ((chat: Chat) -> Unit)? = null) {
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = generalGetString(MR.strings.accept_connection_request__question),
    text = AnnotatedString(generalGetString(MR.strings.if_you_choose_to_reject_the_sender_will_not_be_notified)),
    buttons = {
      Column {
        SectionItemView({
          AlertManager.shared.hideAlert()
          acceptContactRequest(rhId, incognito = false, contactRequest.apiId, true, chatModel, onSucess)
        }) {
          Text(generalGetString(MR.strings.accept_contact_button), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
        if (!chatModel.addressShortLinkDataSet()) {
          SectionItemView({
            AlertManager.shared.hideAlert()
            acceptContactRequest(rhId, incognito = true, contactRequest.apiId, true, chatModel, onSucess)
          }) {
            Text(generalGetString(MR.strings.accept_contact_incognito_button), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
          }
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
          rejectContactRequest(rhId, contactRequest.apiId, chatModel)
        }) {
          Text(generalGetString(MR.strings.reject_contact_button), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = Color.Red)
        }
      }
    },
    hostDevice = hostDevice(rhId),
  )
}

/** One accept/reject per request id at a time, across every surface (menu, banner, alert). */
private object ContactRequestClaims {
  private val lock = Any()
  private val inflight = mutableSetOf<Long>()

  fun claim(id: Long): Boolean = synchronized(lock) { inflight.add(id) }
  fun release(id: Long) = synchronized(lock) { inflight.remove(id) }
}

fun acceptContactRequest(
  rhId: Long?,
  incognito: Boolean,
  contactRequestId: Long,
  isCurrentUser: Boolean,
  chatModel: ChatModel,
  close: ((chat: Chat) -> Unit)? = null,
  inProgress: MutableState<Boolean>? = null
) {
  // The claim is synchronous, so a second tap - on the same menu or another surface - cannot
  // start a second request before the coroutine body runs. The finally releases it on every
  // exit, and the 15 s ceiling is the same as the iOS `PopopxAsyncActionGate`.
  if (!ContactRequestClaims.claim(contactRequestId)) return
  inProgress?.value = true
  withBGApi {
    try {
      val contact = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
        chatModel.controller.apiAcceptContactRequest(rhId, incognito, contactRequestId)
      }
      if (contact != null && isCurrentUser) {
        val chat = Chat(remoteHostId = rhId, ChatInfo.Direct(contact), listOf())
        withContext(Dispatchers.Main) {
          if (contact.contactRequestId != null) { // means contact request was initially created with contact, so we don't need to replace it
            chatModel.chatsContext.updateContact(rhId, contact)
          } else {
            chatModel.chatsContext.replaceChat(rhId, contactRequestChatId(contactRequestId), chat)
          }
        }
        close?.invoke(chat)
      }
    } finally {
      ContactRequestClaims.release(contactRequestId)
      inProgress?.value = false
    }
  }
}

fun rejectContactRequest(rhId: Long?, contactRequestId: Long, chatModel: ChatModel, dismissToChatList: Boolean = false) {
  if (!ContactRequestClaims.claim(contactRequestId)) return
  withBGApi {
    try {
      var completed = false
      val contact_ = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
        chatModel.controller.apiRejectContactRequest(rhId, contactRequestId).also { completed = true }
      }
      // A timed-out call has no verdict, so the row is left alone rather than claiming a reject.
      if (completed) withContext(Dispatchers.Main) {
        if (contact_ != null) { // means contact request was initially created with contact, so we need to remove contact chat
          chatModel.chatsContext.removeChat(rhId, contact_.id)
        } else {
          chatModel.chatsContext.removeChat(rhId, contactRequestChatId(contactRequestId))
        }
        if (dismissToChatList) {
          chatModel.chatId.value = null
        }
      }
    } finally {
      ContactRequestClaims.release(contactRequestId)
    }
  }
}

fun deleteContactConnectionAlert(rhId: Long?, connection: PendingContactConnection, chatModel: ChatModel, onSuccess: () -> Unit) {
  AlertManager.shared.showAlertDialog(
    title = generalGetString(MR.strings.delete_pending_connection__question),
    text = "${connection.displayName}\n\n" + generalGetString(
      if (connection.initiated) MR.strings.contact_you_shared_link_with_wont_be_able_to_connect
      else MR.strings.connection_you_accepted_will_be_cancelled
    ),
    parseHtml = false,
    confirmText = generalGetString(MR.strings.delete_verb),
    onConfirm = {
      withBGApi {
        AlertManager.shared.hideAlert()
        if (chatModel.controller.apiDeleteChat(rhId, ChatType.ContactConnection, connection.apiId)) {
          withContext(Dispatchers.Main) {
            chatModel.chatsContext.removeChat(rhId, connection.id)
          }
          onSuccess()
        }
      }
    },
    destructive = true,
  )
}

fun pendingContactAlertDialog(rhId: Long?, chatInfo: ChatInfo, chatModel: ChatModel) {
  AlertManager.shared.showAlertDialog(
    title = generalGetString(MR.strings.alert_title_contact_connection_pending),
    text = generalGetString(MR.strings.alert_text_connection_pending_they_need_to_be_online_can_delete_and_retry),
    confirmText = generalGetString(MR.strings.button_delete_contact),
    onConfirm = {
      withBGApi {
        val r = chatModel.controller.apiDeleteChat(rhId, chatInfo.chatType, chatInfo.apiId)
        if (r) {
          withContext(Dispatchers.Main) {
            chatModel.chatsContext.removeChat(rhId, chatInfo.id)
          }
          if (chatModel.chatId.value == chatInfo.id) {
            chatModel.chatId.value = null
            ModalManager.end.closeModals()
          }
        }
      }
    },
    destructive = true,
    dismissText = generalGetString(MR.strings.cancel_verb),
  )
}

fun askCurrentOrIncognitoProfileConnectContactViaAddress(
  chatModel: ChatModel,
  rhId: Long?,
  contact: Contact,
  close: (() -> Unit)?,
  openChat: Boolean
) {
  @Composable
  fun UseCurrentProfileButton() {
    SectionItemView({
      AlertManager.privacySensitive.hideAlert()
      withBGApi {
        val ok = connectContactViaAddress(chatModel, rhId, contact.contactId, incognito = false)
        if (ok && openChat) {
          close?.invoke()
          openDirectChat(rhId, contact.contactId)
        }
      }
    }) {
      Text(generalGetString(MR.strings.connect_use_current_profile), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
    }
  }

  @Composable
  fun UseIncognitoProfileButton(text: String) {
    SectionItemView({
      AlertManager.privacySensitive.hideAlert()
      withBGApi {
        val ok = connectContactViaAddress(chatModel, rhId, contact.contactId, incognito = true)
        if (ok && openChat) {
          close?.invoke()
          openDirectChat(rhId, contact.contactId)
        }
      }
    }) {
      Text(text, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
    }
  }

  AlertManager.privacySensitive.showAlertDialogButtonsColumn(
    title = String.format(generalGetString(MR.strings.connect_with_contact_name_question), contact.chatViewName),
    buttons = {
      Column {
        if (!contact.profileChangeProhibited) {
          UseCurrentProfileButton()
          UseIncognitoProfileButton(generalGetString(MR.strings.connect_use_new_incognito_profile))
        } else if (!contact.contactConnIncognito) {
          UseCurrentProfileButton()
        } else {
          UseIncognitoProfileButton(generalGetString(MR.strings.connect_use_incognito_profile))
        }
        SectionItemView({
          AlertManager.privacySensitive.hideAlert()
        }) {
          Text(stringResource(MR.strings.cancel_verb), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
      }
    },
    hostDevice = hostDevice(rhId),
  )
}

suspend fun connectContactViaAddress(chatModel: ChatModel, rhId: Long?, contactId: Long, incognito: Boolean): Boolean {
  val contact = chatModel.controller.apiConnectContactViaAddress(rhId, incognito, contactId)
  if (contact != null) {
    withContext(Dispatchers.Main) {
      chatModel.chatsContext.updateContact(rhId, contact)
    }
    AlertManager.privacySensitive.showAlertMsg(
      title = generalGetString(MR.strings.connection_request_sent),
      text = generalGetString(MR.strings.you_will_be_connected_when_your_connection_request_is_accepted),
      hostDevice = hostDevice(rhId),
    )
    return true
  }
  return false
}

fun acceptGroupInvitationAlertDialog(rhId: Long?, groupInfo: GroupInfo, chatModel: ChatModel, inProgress: MutableState<Boolean>? = null) {
  AlertManager.shared.showAlertDialog(
    title = generalGetString(MR.strings.join_group_question),
    text = generalGetString(MR.strings.you_are_invited_to_group_join_to_connect_with_group_members),
    confirmText = if (groupInfo.membership.memberIncognito) generalGetString(MR.strings.join_group_incognito_button) else generalGetString(MR.strings.join_group_button),
    onConfirm = {
      withBGApi {
        inProgress?.value = true
        chatModel.controller.apiJoinGroup(rhId, groupInfo.groupId)
        inProgress?.value = false
      }
    },
    dismissText = generalGetString(MR.strings.delete_verb),
    onDismiss = { deleteGroup(rhId, groupInfo, chatModel) },
    hostDevice = hostDevice(rhId),
  )
}

fun cantInviteIncognitoAlert() {
  AlertManager.shared.showAlertMsg(
    title = generalGetString(MR.strings.alert_title_cant_invite_contacts),
    text = generalGetString(MR.strings.alert_title_cant_invite_contacts_descr),
    confirmText = generalGetString(MR.strings.ok),
  )
}

fun deleteGroup(rhId: Long?, groupInfo: GroupInfo, chatModel: ChatModel) {
  withBGApi {
    val r = chatModel.controller.apiDeleteChat(rhId, ChatType.Group, groupInfo.apiId)
    if (r) {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.removeChat(rhId, groupInfo.id)
      }
      if (chatModel.chatId.value == groupInfo.id) {
        chatModel.chatId.value = null
        ModalManager.end.closeModals()
      }
      ntfManager.cancelNotificationsForChat(groupInfo.id)
    }
  }
}

fun groupInvitationAcceptedAlert(rhId: Long?) {
  AlertManager.shared.showAlertMsg(
    generalGetString(MR.strings.joining_group),
    generalGetString(MR.strings.youve_accepted_group_invitation_connecting_to_inviting_group_member),
    hostDevice = hostDevice(rhId),
  )
}

fun toggleNotifications(remoteHostId: Long?, chatInfo: ChatInfo, filter: MsgFilter, chatModel: ChatModel) {
  val chatSettings = (chatInfo.chatSettings ?: ChatSettings.defaults).copy(enableNtfs = filter)
  updateChatSettings(remoteHostId, chatInfo, chatSettings, chatModel)
}

fun toggleChatFavorite(remoteHostId: Long?, chatInfo: ChatInfo, favorite: Boolean, chatModel: ChatModel) {
  val chatSettings = (chatInfo.chatSettings ?: ChatSettings.defaults).copy(favorite = favorite)
  updateChatSettings(remoteHostId, chatInfo, chatSettings, chatModel)
}

fun updateChatSettings(remoteHostId: Long?, chatInfo: ChatInfo, chatSettings: ChatSettings, chatModel: ChatModel) {
  val newChatInfo = when(chatInfo) {
    is ChatInfo.Direct -> with (chatInfo) {
      ChatInfo.Direct(contact.copy(chatSettings = chatSettings))
    }
    is ChatInfo.Group -> with(chatInfo) {
      ChatInfo.Group(groupInfo.copy(chatSettings = chatSettings), groupChatScope = null)
    }
    else -> null
  }
  withBGApi {
    val res = when (newChatInfo) {
      is ChatInfo.Direct -> with(newChatInfo) {
        chatModel.controller.apiSetSettings(remoteHostId, chatType, apiId, contact.chatSettings)
      }
      is ChatInfo.Group -> with(newChatInfo) {
        chatModel.controller.apiSetSettings(remoteHostId, chatType, apiId, groupInfo.chatSettings)
      }
      else -> false
    }
    if (res && newChatInfo != null) {
      val chat = chatModel.getChat(chatInfo.id)
      val wasUnread = chat?.unreadTag ?: false
      val wasFavorite = chatInfo.chatSettings?.favorite ?: false
      chatModel.updateChatFavorite(favorite = chatSettings.favorite, wasFavorite)
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.updateChatInfo(remoteHostId, newChatInfo)
      }
      if (chatSettings.enableNtfs == MsgFilter.None) {
        ntfManager.cancelNotificationsForChat(chatInfo.id)
      }
      val updatedChat = chatModel.getChat(chatInfo.id)
      if (updatedChat != null) {
        withContext(Dispatchers.Main) {
          chatModel.chatsContext.updateChatTagReadInPrimaryContext(updatedChat, wasUnread)
        }
      }
    }
  }
}

private fun showArchiveAllReportsForMeAlert(archiveReports: () -> Unit) {
  AlertManager.shared.showAlertDialog(
    title = generalGetString(MR.strings.report_archive_alert_title_all),
    text = generalGetString(MR.strings.report_archive_alert_desc_all),
    onConfirm = archiveReports,
    destructive = true,
    confirmText = generalGetString(MR.strings.archive_verb),
  )
}

private fun archiveAllReportsForMe(chatRh: Long?, apiId: Long) {
  withBGApi {
    val r = chatModel.controller.apiArchiveReceivedReports(chatRh, apiId)
    if (r != null) {
      controller.groupChatItemsDeleted(chatRh, r)
    }
  }
}

// MARK: Swipe actions — the Android port of iOS `PopopxChatRowSwipe`'s button table

@Composable
private fun swipeReadAction(chat: Chat, showMarkRead: Boolean): PopopxSwipeAction =
  if (showMarkRead) {
    PopopxSwipeAction(MR.images.ic_check, PopopxBrand, PopopxOnBrand, stringResource(MR.strings.mark_read)) {
      markChatRead(chat)
      ntfManager.cancelNotificationsForChat(chat.id)
    }
  } else {
    PopopxSwipeAction(MR.images.ic_mark_chat_unread, PopopxBrand, PopopxOnBrand, stringResource(MR.strings.mark_unread)) {
      markChatUnread(chat, chatModel)
    }
  }

@Composable
private fun swipeFavoriteAction(chat: Chat, favorite: Boolean): PopopxSwipeAction =
  PopopxSwipeAction(
    if (favorite) MR.images.ic_star_off else MR.images.ic_star,
    PopopxSuccess, PopopxOnSuccess,
    stringResource(if (favorite) MR.strings.unfavorite_chat else MR.strings.favorite_chat)
  ) {
    toggleChatFavorite(chat.remoteHostId, chat.chatInfo, !favorite, chatModel)
  }

@Composable
private fun swipeNtfsAction(chat: Chat, nextMsgFilter: MsgFilter): PopopxSwipeAction =
  PopopxSwipeAction(
    nextMsgFilter.icon, PopopxLabelHint, Color.White,
    stringResource(nextMsgFilter.text(chat.chatInfo.hasMentions))
  ) {
    toggleNotifications(chat.remoteHostId, chat.chatInfo, nextMsgFilter, chatModel)
  }

@Composable
private fun swipeTagAction(chat: Chat): PopopxSwipeAction =
  PopopxSwipeAction(
    MR.images.ic_label, PopopxLabelHint, Color.White,
    stringResource(if (chat.chatInfo.chatTags.isNullOrEmpty()) MR.strings.add_to_list else MR.strings.change_list)
  ) {
    ModalManager.start.showModalCloseable { close ->
      if (chatModel.userTags.value.isEmpty()) {
        TagListEditor(rhId = chat.remoteHostId, chat = chat, close = close)
      } else {
        TagListView(rhId = chat.remoteHostId, chat = chat, close = close, reorderMode = false)
      }
    }
  }

@Composable
private fun swipeClearAction(chat: Chat): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_settings_backup_restore, PopopxDangerFill, PopopxOnDanger, stringResource(MR.strings.clear_chat_menu_action)) {
    clearChatDialog(chat)
  }

@Composable
private fun swipeDeleteContactAction(chat: Chat): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_delete, PopopxDangerFill, PopopxOnDanger, stringResource(MR.strings.delete_contact_menu_action)) {
    deleteContactDialog(chat, chatModel)
  }

@Composable
private fun swipeDeleteGroupAction(chat: Chat, groupInfo: GroupInfo): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_delete, PopopxDangerFill, PopopxOnDanger, stringResource(MR.strings.delete_group_menu_action)) {
    deleteGroupDialog(chat, groupInfo, chatModel)
  }

@Composable
private fun swipeLeaveAction(chat: Chat, groupInfo: GroupInfo): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_logout, PopopxLabelHint, Color.White, stringResource(MR.strings.leave_group_button)) {
    leaveGroupDialog(chat.remoteHostId, groupInfo, chatModel)
  }

@Composable
private fun swipeJoinAction(chat: Chat, groupInfo: GroupInfo, inProgress: MutableState<Boolean>): PopopxSwipeAction =
  PopopxSwipeAction(
    if (chat.chatInfo.incognito) MR.images.ic_theater_comedy_filled else MR.images.ic_login,
    PopopxBrand, PopopxOnBrand,
    stringResource(if (chat.chatInfo.incognito) MR.strings.join_group_incognito_button else MR.strings.join_group_button)
  ) {
    withBGApi {
      inProgress.value = true
      chatModel.controller.apiJoinGroup(chat.remoteHostId, groupInfo.groupId)
      inProgress.value = false
    }
  }

@Composable
private fun swipeArchiveReportsAction(chat: Chat): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_inventory_2, PopopxLabelHint, Color.White, stringResource(MR.strings.archive_reports)) {
    showArchiveAllReportsForMeAlert { archiveAllReportsForMe(chat.remoteHostId, chat.chatInfo.apiId) }
  }

@Composable
private fun swipeAcceptRequestAction(rhId: Long?, contactRequestId: Long, incognito: Boolean, close: ((Chat) -> Unit)?): PopopxSwipeAction =
  PopopxSwipeAction(
    if (incognito) MR.images.ic_theater_comedy else MR.images.ic_check,
    PopopxBrand, PopopxOnBrand,
    stringResource(if (incognito) MR.strings.accept_contact_incognito_button else MR.strings.accept_contact_button)
  ) {
    acceptContactRequest(rhId, incognito, contactRequestId, true, chatModel, close)
  }

@Composable
private fun swipeRejectRequestAction(rhId: Long?, contactRequestId: Long): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_close, PopopxDangerFill, PopopxOnDanger, stringResource(MR.strings.reject_contact_button)) {
    rejectContactRequest(rhId, contactRequestId, chatModel)
  }

@Composable
private fun swipeAcceptMemberAction(rhId: Long?, contact: Contact, close: ((Chat) -> Unit)?): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_check, PopopxBrand, PopopxOnBrand, stringResource(MR.strings.accept_contact_button)) {
    acceptMemberContact(rhId, contact.contactId, close)
  }

@Composable
private fun swipeRejectMemberAction(rhId: Long?, contact: Contact): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_close, PopopxDangerFill, PopopxOnDanger, stringResource(MR.strings.reject_contact_button)) {
    showRejectMemberContactRequestAlert(rhId, contact)
  }

@Composable
private fun swipeDeleteConnectionAction(rhId: Long?, chatInfo: ChatInfo.ContactConnection): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_delete, PopopxDangerFill, PopopxOnDanger, stringResource(MR.strings.delete_verb)) {
    deleteContactConnectionAlert(rhId, chatInfo.contactConnection, chatModel) {
      chatModel.dismissConnReqView(chatInfo.contactConnection.id)
    }
  }

@Composable
private fun swipeNameConnectionAction(rhId: Long?, chatInfo: ChatInfo.ContactConnection): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_edit, PopopxLabelHint, Color.White, stringResource(MR.strings.set_contact_name)) {
    ModalManager.center.closeModals()
    ModalManager.end.closeModals()
    ModalManager.center.showModalCloseable(settings = true, cardScreen = true) { close ->
      ContactConnectionInfoView(chatModel, rhId, chatInfo.contactConnection.connLinkInv, chatInfo.contactConnection, true, close)
    }
  }

@Composable
private fun swipeClearNotesAction(chat: Chat): PopopxSwipeAction =
  PopopxSwipeAction(MR.images.ic_settings_backup_restore, PopopxDangerFill, PopopxOnDanger, stringResource(MR.strings.clear_chat_menu_action)) {
    clearNoteFolderDialog(chat)
  }

/**
 * One swipe-revealed row action — the Android port of a button in iOS `PopopxChatRowSwipe`
 * (`ChatsListView.swift:1423+`). The tint/ink pair mirrors the iOS `.tint(...)` table: brand for
 * read/favorite-connect actions, success for pin, neutral grey for List/mute/leave, danger for
 * delete/reject, and the irreversible amber for Clear.
 */
class PopopxSwipeAction(
  val icon: ImageResource,
  val tint: Color,
  val ink: Color,
  val label: String,
  val onClick: () -> Unit,
)

@Composable
expect fun ChatListNavLinkLayout(
  chatLinkPreview: @Composable () -> Unit,
  click: () -> Unit,
  dropdownMenuItems: (@Composable () -> Unit)?,
  showMenu: MutableState<Boolean>,
  disabled: Boolean,
  selectedChat: State<Boolean>,
  nextChatSelected: State<Boolean>,
  leadingActions: List<PopopxSwipeAction> = emptyList(),
  trailingActions: List<PopopxSwipeAction> = emptyList(),
)

@Preview/*(
  uiMode = Configuration.UI_MODE_NIGHT_YES,
  showBackground = true,
  name = "Dark Mode"
)*/
@Composable
fun PreviewChatListNavLinkDirect() {
  POPOPXTheme {
    ChatListNavLinkLayout(
      chatLinkPreview = {
        ChatPreviewView(
          chat = Chat(
            remoteHostId = null,
            chatInfo = ChatInfo.Direct.sampleData,
            chatItems = listOf(
              ChatItem.getSampleData(
                1,
                CIDirection.DirectSnd(),
                previewDate,
                "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris nisi ut aliquip ex ea commodo consequat."
              )
            ),
            chatStats = Chat.ChatStats()
          ),
          true,
          null,
          null,
          null,
          disabled = false,
          linkMode = PopopxLinkMode.DESCRIPTION,
          inProgress = false,
          progressByTimeout = false,
          {}
        )
      },
      click = {},
      dropdownMenuItems = null,
      showMenu = remember { mutableStateOf(false) },
      disabled = false,
      selectedChat = remember { mutableStateOf(false) },
      nextChatSelected = remember { mutableStateOf(false) },
    )
  }
}

@Preview/*(
  uiMode = Configuration.UI_MODE_NIGHT_YES,
  showBackground = true,
  name = "Dark Mode"
)*/
@Composable
fun PreviewChatListNavLinkGroup() {
  POPOPXTheme {
    ChatListNavLinkLayout(
      chatLinkPreview = {
        ChatPreviewView(
          Chat(
            remoteHostId = null,
            chatInfo = ChatInfo.Group.sampleData,
            chatItems = listOf(
              ChatItem.getSampleData(
                1,
                CIDirection.DirectSnd(),
                previewDate,
                "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris nisi ut aliquip ex ea commodo consequat."
              )
            ),
            chatStats = Chat.ChatStats()
          ),
          true,
          null,
          null,
          null,
          disabled = false,
          linkMode = PopopxLinkMode.DESCRIPTION,
          inProgress = false,
          progressByTimeout = false,
          {}
        )
      },
      click = {},
      dropdownMenuItems = null,
      showMenu = remember { mutableStateOf(false) },
      disabled = false,
      selectedChat = remember { mutableStateOf(false) },
      nextChatSelected = remember { mutableStateOf(false) },
    )
  }
}

@Preview/*(
  uiMode = Configuration.UI_MODE_NIGHT_YES,
  showBackground = true,
  name = "Dark Mode"
)*/
@Composable
fun PreviewChatListNavLinkContactRequest() {
  POPOPXTheme {
    ChatListNavLinkLayout(
      chatLinkPreview = {
        ContactRequestView(ChatInfo.ContactRequest(UserContactRequest.sampleData.run { UserContactRequest(contactRequestId, cReqChatVRange, localDisplayName, profile, createdAt = previewDate, updatedAt = previewDate) }))
      },
      click = {},
      dropdownMenuItems = null,
      showMenu = remember { mutableStateOf(false) },
      disabled = false,
      selectedChat = remember { mutableStateOf(false) },
      nextChatSelected = remember { mutableStateOf(false) },
    )
  }
}
