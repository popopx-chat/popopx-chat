package chat.popopx.desktop.shell

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.AppLock
import chat.popopx.common.PopopxDesktopHost
import chat.popopx.common.cfgsec.popopxServerConfigHiddenChat
import chat.popopx.common.eco.PopopxEcoSessionStore
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.MsgFilter
import chat.popopx.common.platform.chatModel
import chat.popopx.common.StartPartOfScreen
import chat.popopx.common.views.badges.BadgesRedeemCodeView
import chat.popopx.common.views.cabin.PopopxCabinView
import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshFusePhase
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.views.cabin.PopopxCabinStore
import chat.popopx.common.views.chat.ChatView
import chat.popopx.common.views.chatlist.UserPicker
import chat.popopx.common.views.contacts.ContactListNavLinkView
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.me.PopopxMeView
import chat.popopx.common.views.newchat.NewChatOption
import chat.popopx.common.views.newchat.NewChatView
import chat.popopx.common.views.tabs.PopopxDiscoverTabView
import chat.popopx.common.views.tabs.PopopxTab
import chat.popopx.common.views.usersettings.SettingsView
import chat.popopx.common.views.usersettings.showPopopxMyAddress
import chat.popopx.desktop.ble.BleHelperLocator
import chat.popopx.desktop.node.MacNodeProbe
import chat.popopx.desktop.pairing.DesktopLinkRecord
import chat.popopx.desktop.pairing.DesktopPairingStore
import chat.popopx.desktop.pairing.DesktopSyncJournal
import chat.popopx.desktop.pairing.PopopxLinkedDevicesPanel
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The native three-column workbench: a 76 pt rail, a 388 pt list pane and the conversation pane.
 * Below 1060 pt the rail collapses to two columns and the open conversation takes the full width.
 *
 * The workbench deliberately reuses the shared pages (chat list, Cabin, Discover, Me, ChatView) so
 * the macOS shell is a sibling of the phone UI rather than a fork of it. Everything desktop-only —
 * pairing gate, Mac Node probe, BLE helper, glass styling — lives under chat.popopx.desktop.
 */
@Composable
fun PopopxDesktopWorkbench(userPickerState: MutableStateFlow<AnimatedViewState>) {
  val tab = PopopxTab.fromOrdinal(DesktopShellState.selectedTabOrdinal)
  val pendingSettings = DesktopShellState.settingsRequest
  val pendingNewConnection = DesktopShellState.newConnectionRequest
  val pendingVoucher = DesktopShellState.voucherRequest
  val pendingLinkedDevices = DesktopShellState.linkedDevicesRequest

  LaunchedEffect(pendingSettings) {
    if (pendingSettings > 0) {
      ModalManager.start.showModalCloseable(cardScreen = true) { close ->
        SettingsView(chatModel, AppLock::setPerformLA, close)
      }
    }
  }
  LaunchedEffect(pendingNewConnection) {
    if (pendingNewConnection > 0) {
      ModalManager.start.showModalCloseable { close ->
        NewChatView(chatModel.currentRemoteHost.value, NewChatOption.CONNECT, close = close)
      }
    }
  }
  LaunchedEffect(pendingVoucher) {
    if (pendingVoucher > 0) {
      val depth = ModalManager.start.openModalCount()
      ModalManager.start.showModal(id = ModalViewId.BADGE_REDEEM_CODE) {
        BadgesRedeemCodeView(ModalManager.start, depth)
      }
    }
  }
  LaunchedEffect(pendingLinkedDevices) {
    if (pendingLinkedDevices > 0) {
      ModalManager.start.showModalCloseable(cardScreen = true) { close ->
        PopopxLinkedDevicesPanel(close)
      }
    }
  }

  BoxWithConstraints(Modifier.fillMaxSize().background(desktopCanvasBrush())) {
    val sidebarVisible = PopopxDesktopHost.sidebarVisible
    val wide = maxWidth >= 1060.dp
    val railWidth = if (sidebarVisible) 77.dp else 0.dp
    val middleHostWidth = if (wide) 388.dp else (maxWidth - railWidth)
    val chatOpen = ChatModel.chatId.value != null
    Box(Modifier.fillMaxSize()) {
      Row(Modifier.fillMaxSize()) {
        if (sidebarVisible) {
          DesktopRail(tab) { DesktopShellState.selectTab(it.ordinal) }
          Box(Modifier.fillMaxHeight().width(1.dp).background(desktopHairline()))
        }
        if (wide) {
          Box(Modifier.width(388.dp).fillMaxHeight()) { MiddleColumn(tab, userPickerState) }
          Box(Modifier.fillMaxHeight().width(1.dp).background(desktopHairline()))
          Box(Modifier.weight(1f).fillMaxHeight()) { ChatPane(compact = false) }
        } else {
          Box(Modifier.weight(1f).fillMaxHeight()) {
            if (chatOpen) ChatPane(compact = true) else MiddleColumn(tab, userPickerState)
          }
        }
      }
      // Start-column modals (settings, new connection, voucher) render above the list pane
      // regardless of the selected tab. The host draws nothing while no modal is open.
      Box(
        Modifier
          .fillMaxHeight()
          .padding(start = railWidth)
          .width(middleHostWidth)
      ) {
        ModalManager.start.showInView()
      }
      if (DesktopShellState.searchVisible) SearchOverlay()
    }
  }
}

private fun openConversation(chat: Chat) {
  ChatModel.chatId.value = chat.id
  DesktopShellState.selectedTabOrdinal = PopopxTab.CHATS.ordinal
}

/**
 * Context menu for conversation rows (context-menus.md: only commands that relate to the item,
 * unavailable items hidden instead of dimmed, and every item also reachable from the main
 * interface — a row click opens the chat exactly like the first item). Anchored to the row, the
 * closest stable anchor Compose offers without a native NSMenu.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DesktopChatRow(chat: Chat, onOpen: () -> Unit, content: @Composable () -> Unit) {
  var menuOpen by remember { mutableStateOf(false) }
  Box(
    Modifier.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
      if (event.buttons.isSecondaryPressed) {
        event.changes.forEach { it.consume() }
        menuOpen = true
      }
    }
  ) {
    content()
    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
      DropdownMenuItem(onClick = {
        menuOpen = false
        onOpen()
      }) { Text("打开会话", fontSize = 13.sp) }
      val unread = chat.chatStats.unreadCount > 0 || chat.chatStats.unreadMentions > 0
      if (unread) {
        DropdownMenuItem(onClick = {
          menuOpen = false
          withBGApi { chatModel.controller.apiChatRead(chat.remoteHostId, chat.chatInfo.chatType, chat.chatInfo.apiId) }
        }) { Text("标记为已读", fontSize = 13.sp) }
      }
    }
  }
}

@Composable
private fun DesktopRail(tab: PopopxTab, onSelect: (PopopxTab) -> Unit) {
  val linked = DesktopPairingStore.record
  val locked = DesktopPairingStore.lockedByPrimary
  val mock = DesktopPairingStore.mockEnabled
  val unread = popopxUnreadBadge()
  Column(
    Modifier
      .fillMaxHeight()
      .width(76.dp)
      .background(desktopGlassTint())
      .padding(top = 44.dp, bottom = 14.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Image(
      painter = androidx.compose.ui.res.painterResource("brand/popopx_appicon.png"),
      contentDescription = "POPOPX",
      modifier = Modifier
        .size(40.dp)
        .clip(RoundedCornerShape(12.dp))
        .specularRim(12.dp, Color.White.copy(alpha = 0.55f), 1.dp),
    )
    Spacer(Modifier.height(18.dp))
    PopopxTab.entries.forEach { entry ->
      RailTabItem(
        tab = entry,
        selected = entry == tab,
        badge = if (entry == PopopxTab.CHATS) unread else 0,
        onClick = { onSelect(entry) },
      )
      Spacer(Modifier.height(4.dp))
    }
    Spacer(Modifier.weight(1f))
    RailIconButton(MR.images.ic_search, "搜索（⌘K）") {
      DesktopShellState.searchVisible = true
    }
    RailIconButton(MR.images.ic_settings, "设置（⌘,）") {
      DesktopShellState.openSettings()
    }
    Spacer(Modifier.height(8.dp))
    RailStatusCapsule(linked, locked, mock) { DesktopShellState.openLinkedDevices() }
    Spacer(Modifier.height(4.dp))
    Text(
      when {
        locked -> "已锁定"
        linked != null && linked.simulated -> "本机模拟"
        linked != null -> "已关联"
        mock -> "本机预览"
        else -> "未关联"
      },
      fontSize = 10.sp,
      color = desktopSecondaryInk(),
      maxLines = 1,
    )
  }
}

@Composable
private fun RailTabItem(tab: PopopxTab, selected: Boolean, badge: Int, onClick: () -> Unit) {
  val interaction = remember { MutableInteractionSource() }
  val focused by interaction.collectIsFocusedAsState()
  Column(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = 10.dp)
      .clip(RoundedCornerShape(13.dp))
      .background(if (selected) DesktopIndigo.copy(alpha = 0.22f) else Color.Transparent)
      .then(if (focused) Modifier.border(1.5.dp, DesktopIndigoLight, RoundedCornerShape(13.dp)) else Modifier)
      .clickable(
        interactionSource = interaction,
        indication = null,
        onClick = onClick,
      )
      .semantics {
        role = Role.Tab
        this.selected = selected
      }
      .padding(vertical = 7.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Box {
      Icon(
        painterResource(tab.icon),
        contentDescription = stringResource(tab.title),
        modifier = Modifier.size(21.dp),
        tint = if (selected) DesktopIndigoLight else desktopSecondaryInk(),
      )
      if (badge > 0) {
        Box(
          Modifier
            .offset(x = 12.dp, y = (-6).dp)
            .clip(CircleShape)
            .background(Color(0xFFFF453A))
            .padding(horizontal = 4.dp, vertical = 1.dp),
        ) {
          Text(if (badge > 99) "99+" else "$badge", color = Color.White, fontSize = 10.sp)
        }
      }
    }
    Spacer(Modifier.height(3.dp))
    Text(
      stringResource(tab.title),
      fontSize = 10.sp,
      color = if (selected) DesktopIndigoLight else desktopSecondaryInk(),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun RailIconButton(icon: dev.icerock.moko.resources.ImageResource, label: String, onClick: () -> Unit) {
  IconButton(
    onClick = onClick,
    modifier = Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)),
  ) {
    Icon(
      painterResource(icon),
      contentDescription = label,
      modifier = Modifier.size(19.dp),
      tint = desktopSecondaryInk(),
    )
  }
}

@Composable
private fun RailStatusCapsule(
  linked: DesktopLinkRecord?,
  locked: Boolean,
  mock: Boolean,
  onClick: () -> Unit,
) {
  val color = when {
    locked -> Color(0xFFFF453A)
    linked != null -> Color(0xFF34C759)
    mock -> Color(0xFFFF9F0A)
    else -> Color(0xFFFF9F0A)
  }
  Box(
    Modifier
      .size(38.dp)
      .shadow(10.dp, RoundedCornerShape(11.dp), ambientColor = color.copy(alpha = 0.25f), spotColor = color.copy(alpha = 0.35f))
      .clip(RoundedCornerShape(11.dp))
      .background(Brush.verticalGradient(listOf(color.copy(alpha = 0.26f), color.copy(alpha = 0.14f))))
      .specularRim(11.dp, color.copy(alpha = 0.55f), 1.dp)
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onClick,
      ),
    contentAlignment = Alignment.Center,
  ) {
    Box(Modifier.size(9.dp).clip(CircleShape).background(color))
  }
}

@Composable
private fun MiddleColumn(tab: PopopxTab, userPickerState: MutableStateFlow<AnimatedViewState>) {
  Box(Modifier.fillMaxSize().background(desktopPaneTint())) {
    when (tab) {
      PopopxTab.CHATS -> {
        Box(Modifier.fillMaxSize()) {
          StartPartOfScreen(userPickerState)
          tryOrShowError("UserPicker", error = {}) {
            UserPicker(chatModel, userPickerState, setPerformLA = AppLock::setPerformLA)
          }
        }
      }
      PopopxTab.CONTACTS -> WithAppBar { ContactsPane() }
      PopopxTab.CABIN -> {
        WithAppBar { PopopxCabinView(onBack = { DesktopShellState.selectTab(PopopxTab.CHATS.ordinal) }) }
        BottomOverlay { BleHelperCard() }
      }
      PopopxTab.DISCOVER -> {
        WithAppBar { PopopxDiscoverTabView() }
        BottomOverlay { MacNodeCard() }
      }
      PopopxTab.ME -> {
        WithAppBar { PopopxMeView() }
        BottomOverlay { LinkedDeviceCard() }
      }
    }
  }
}

@Composable
private fun BottomOverlay(content: @Composable () -> Unit) {
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
    Box(Modifier.padding(10.dp)) { content() }
  }
}

@Composable
private fun WithAppBar(content: @Composable () -> Unit) {
  CompositionLocalProvider(LocalAppBarHandler provides rememberAppBarHandler()) {
    content()
  }
}

// The desktop Contacts page mirrors the iOS address book's category entries: the same four
// destination pages (new connections / groups / channels / service accounts) are expressed here as
// filter chips over the one list, plus the archive row iOS shows while `hasArchivedContacts` is true.
// Predicates are copied from PopopxContactsView.swift (:538 groups, :1156 new connections) so a chat
// files under exactly one category on both clients.
private enum class ContactsCategory(val label: dev.icerock.moko.resources.StringResource) {
  ALL(MR.strings.main_tab_contacts),
  NEW_CONNECTIONS(MR.strings.contacts_category_new_connections),
  GROUPS(MR.strings.chat_list_groups),
  CHANNELS(MR.strings.chat_list_channels),
  SERVICE_ACCOUNTS(MR.strings.contacts_category_service_accounts),
  ARCHIVED(MR.strings.contacts_category_archived),
}

private fun contactCategoryChats(category: ContactsCategory): List<Chat> =
  chatModel.chats.value.filter { chat ->
    val info = chat.chatInfo
    if (popopxServerConfigHiddenChat(chat) || info.contactCard) return@filter false
    when (category) {
      ContactsCategory.ALL -> popopxContactChat(chat)
      ContactsCategory.NEW_CONNECTIONS -> when (info) {
        is ChatInfo.ContactRequest -> !info.chatDeleted
        is ChatInfo.ContactConnection -> true
        else -> false
      }
      ContactsCategory.GROUPS -> info is ChatInfo.Group && info.groupInfo.businessChat == null && !info.groupInfo.isChannel && !info.chatDeleted
      ContactsCategory.CHANNELS -> info is ChatInfo.Group && info.groupInfo.isChannel && !info.chatDeleted
      ContactsCategory.SERVICE_ACCOUNTS -> info is ChatInfo.Direct &&
        !info.contact.isContactCard && PopopxEcoSessionStore.hasSession(info.contact.contactId)
      ContactsCategory.ARCHIVED -> info is ChatInfo.Direct && info.contact.chatDeleted
    }
  }

@Composable
private fun ContactsPane() {
  var category by remember { mutableStateOf(ContactsCategory.ALL) }
  val archivedCount = remember { derivedStateOf { contactCategoryChats(ContactsCategory.ARCHIVED).size } }
  val chats = remember(category) { derivedStateOf { contactCategoryChats(category) } }
  Column(Modifier.fillMaxSize()) {
    Row(
      Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(52.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(stringResource(MR.strings.main_tab_contacts), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
      IconButton(onClick = { showPopopxMyAddress(chatModel) }) {
        Icon(
          painterResource(MR.images.ic_qr_code),
          contentDescription = stringResource(MR.strings.my_qr_code),
          modifier = Modifier.size(20.dp),
          tint = MaterialTheme.colors.onBackground,
        )
      }
    }
    Row(
      Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      ContactsCategory.entries.forEach { entry ->
        if (entry == ContactsCategory.ARCHIVED && archivedCount.value == 0) return@forEach
        val selected = entry == category
        Box(
          Modifier
            .clip(RoundedCornerShape(100))
            .background(if (selected) DesktopIndigo.copy(alpha = 0.20f) else Color.Transparent)
            .clickable(
              interactionSource = remember { MutableInteractionSource() },
              indication = null,
            ) { category = entry }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
          Text(
            stringResource(entry.label) + if (entry == ContactsCategory.ARCHIVED) " · ${archivedCount.value}" else "",
            fontSize = 12.sp,
            color = if (selected) DesktopIndigoLight else desktopSecondaryInk(),
            maxLines = 1,
          )
        }
      }
    }
    Spacer(Modifier.height(6.dp))
    if (chats.value.isEmpty()) {
      Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(
          stringResource(if (category == ContactsCategory.ALL) MR.strings.contacts_tab_empty else MR.strings.contacts_category_empty),
          textAlign = TextAlign.Center,
          fontWeight = FontWeight.Medium,
        )
        if (category == ContactsCategory.ALL) {
          Spacer(Modifier.height(8.dp))
          Text(
            stringResource(MR.strings.contacts_tab_empty_note),
            fontSize = 12.sp,
            color = desktopSecondaryInk(),
            textAlign = TextAlign.Center,
          )
        }
      }
    } else {
      LazyColumn(Modifier.fillMaxSize()) {
        itemsIndexed(chats.value, key = { _, chat -> chat.remoteHostId to chat.id }) { index, chat ->
          val nextChatSelected = remember(chat.id, chats.value) {
            derivedStateOf {
              chatModel.chatId.value != null && chats.value.getOrNull(index + 1)?.id == chatModel.chatId.value
            }
          }
          DesktopChatRow(chat, onOpen = { openConversation(chat) }) {
            ContactListNavLinkView(chat, nextChatSelected, showDeletedChatIcon = category != ContactsCategory.ARCHIVED)
          }
        }
        item { Spacer(Modifier.height(72.dp)) }
      }
    }
  }
}

private fun popopxContactChat(chat: Chat): Boolean {
  val info = chat.chatInfo
  if (info.chatDeleted || info.contactCard || popopxServerConfigHiddenChat(chat)) return false
  return when (info) {
    is ChatInfo.Direct -> info.contact.active
      && !info.contact.isContactCard
      && !PopopxEcoSessionStore.hasSession(info.contact.contactId)
    is ChatInfo.Group -> info.groupInfo.businessChat == null && !info.groupInfo.isChannel
    else -> false
  }
}

private fun popopxUnreadBadge(): Int {
  var unread = 0
  chatModel.chats.value.forEach { chat ->
    if (popopxServerConfigHiddenChat(chat)) return@forEach
    when (chat.chatInfo.chatSettings?.enableNtfs) {
      MsgFilter.All -> unread += chat.chatStats.unreadCount
      MsgFilter.Mentions -> unread += chat.chatStats.unreadMentions
      else -> {}
    }
  }
  chatModel.users.forEach { if (!it.user.activeUser) unread += it.unreadCount }
  return unread
}

@Composable
private fun ChatPane(compact: Boolean) {
  Box(Modifier.fillMaxSize()) {
    if (ChatModel.chatId.value != null) {
      ChatView(
        chatsCtx = chatModel.chatsContext,
        staleChatId = ChatModel.chatId,
        onComposed = {},
      )
      ModalManager.center.showInView()
      if (compact) {
        Box(
          Modifier
            .padding(start = 10.dp, top = 10.dp)
            .size(34.dp)
            .clip(CircleShape)
            .background(desktopGlassTint())
            .clickable(
              interactionSource = remember { MutableInteractionSource() },
              indication = null,
            ) { ChatModel.chatId.value = null },
          contentAlignment = Alignment.Center,
        ) {
          Text("‹", fontSize = 22.sp, color = MaterialTheme.colors.onBackground)
        }
      }
    } else {
      EmptyChatHero()
    }
  }
}

@Composable
private fun EmptyChatHero() {
  val linked = DesktopPairingStore.record
  val locked = DesktopPairingStore.lockedByPrimary
  val mock = DesktopPairingStore.mockEnabled
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(
      Modifier.width(430.dp).glassPanel(desktopRaisedTint(), 24.dp, glow = 28.dp).padding(28.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Image(
        painter = androidx.compose.ui.res.painterResource("brand/popopx_appicon.png"),
        contentDescription = null,
        modifier = Modifier
          .size(58.dp)
          .clip(RoundedCornerShape(17.dp))
          .specularRim(17.dp, Color.White.copy(alpha = 0.55f), 1.dp),
      )
      Spacer(Modifier.height(16.dp))
      Text("POPOPX for Mac", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
      Text(
        "端到端加密 · 无中心服务器 · 本机数据库由钥匙串托管",
        fontSize = 12.sp,
        color = desktopSecondaryInk(),
      )
      Spacer(Modifier.height(18.dp))
      listOf(
        "⌘K" to "搜索联系人与会话",
        "⌘N" to "新建一次性连接",
        "⌘1 – ⌘5" to "切换消息 / 联系人 / Cabin / Discover / 我",
        "⌘," to "打开设置",
      ).forEach { (key, note) ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
          Box(
            Modifier
              .clip(RoundedCornerShape(6.dp))
              .background(
                Brush.verticalGradient(
                  listOf(DesktopIndigoLight.copy(alpha = 0.32f), DesktopIndigo.copy(alpha = 0.20f))
                )
              )
              .specularRim(6.dp, Color.White.copy(alpha = 0.60f), 1.dp)
              .padding(horizontal = 7.dp, vertical = 3.dp)
          ) {
            Text(key, fontSize = 10.sp, color = DesktopIndigoLight)
          }
          Spacer(Modifier.width(10.dp))
          Text(note, fontSize = 11.sp, color = desktopSecondaryInk())
        }
      }
      Spacer(Modifier.height(18.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        StatusDot(
          when {
            locked -> "主设备已锁定" to Color(0xFFFF453A)
            linked != null -> (if (linked.simulated) "本机模拟关联" else "已关联 ${linked.displayName}") to Color(0xFF34C759)
            mock -> "本机预览（Mock）" to Color(0xFFFF9F0A)
            else -> "尚未关联主设备" to Color(0xFFFF9F0A)
          }
        )
        TextButton(onClick = { DesktopShellState.openLinkedDevices() }) {
          Text("管理关联设备", fontSize = 11.sp)
        }
      }
      Text(
        "选择一个会话开始；所有消息仍在同一加密数据库内。",
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
    }
  }
}

@Composable
private fun StatusDot(pair: Pair<String, Color>) {
  Row(
    Modifier.clip(RoundedCornerShape(8.dp)).background(pair.second.copy(alpha = 0.14f)).padding(horizontal = 8.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(6.dp).clip(CircleShape).background(pair.second))
    Spacer(Modifier.width(6.dp))
    Text(pair.first, fontSize = 10.sp, color = pair.second)
  }
}

@Composable
private fun LinkedDeviceCard() {
  val linked = DesktopPairingStore.record
  val locked = DesktopPairingStore.lockedByPrimary
  val mock = DesktopPairingStore.mockEnabled
  Row(
    Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 16.dp).padding(horizontal = 14.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    StatusDot(
      when {
        locked -> "主设备已撤销授权" to Color(0xFFFF453A)
        linked != null -> (if (linked.simulated) "本机模拟关联" else "已关联") to Color(0xFF34C759)
        mock -> "本机预览" to Color(0xFFFF9F0A)
        else -> "尚未关联" to Color(0xFFFF9F0A)
      }
    )
    Spacer(Modifier.width(10.dp))
    Column(Modifier.weight(1f)) {
      Text("这台 Mac 的设备授权", fontSize = 12.sp, fontWeight = FontWeight.Medium)
      Text(
        linked?.let { "${it.displayName} · 已同步 ${DesktopSyncJournal.envelopes} 个信封" } ?: "扫码授权后可同步会员、联系人与消息",
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    TextButton(onClick = { DesktopShellState.openVoucher() }) { Text("兑换码", fontSize = 11.sp) }
    TextButton(onClick = { DesktopShellState.openLinkedDevices() }) { Text("管理", fontSize = 11.sp) }
  }
}

@Composable
private fun BleHelperCard() {
  val available = remember { BleHelperLocator.helperPath != null }
  val fuse = remember { PopopxMeshKillSwitch.shared }
  val enabled by fuse.isEnabled.collectAsState()
  val phase by fuse.phase.collectAsState()
  val radio by PopopxCabinStore.shared.radioState.collectAsState()
  val peers by PopopxCabinStore.shared.peers.collectAsState()
  Row(
    Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 16.dp).padding(horizontal = 14.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    StatusDot(
      when {
        !available -> "蓝牙助手未打包" to Color(0xFFFF9F0A)
        !enabled -> "Cabin 蓝牙网格已关闭" to desktopSecondaryInk()
        phase == PopopxMeshFusePhase.ON && radio == PopopxBluetoothState.POWERED_ON ->
          "Cabin 蓝牙网格运行中" to Color(0xFF34C759)
        phase == PopopxMeshFusePhase.ON -> "Cabin 蓝牙网格等待无线电" to Color(0xFFFF9F0A)
        else -> "Cabin 蓝牙网格切换中" to desktopSecondaryInk()
      }
    )
    Spacer(Modifier.width(10.dp))
    Column(Modifier.weight(1f)) {
      Text("Swift CoreBluetooth 数据面", fontSize = 12.sp, fontWeight = FontWeight.Medium)
      Text(
        if (!available) {
          "开发构建：先运行 :desktop:buildBleHelper；打包后位于应用内的 Helpers 目录。"
        } else {
          "服务 D3A6F5A1 · 附近 ${peers.size} 台 · 随 Cabin 网格引擎启停，不另开进程"
        },
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
    TextButton(onClick = { DesktopShellState.selectTab(2) }) { Text("打开 Cabin", fontSize = 11.sp) }
  }
}

@Composable
private fun MacNodeCard() {
  var status by remember { mutableStateOf<MacNodeProbe.Status?>(null) }
  var probing by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  fun probeNow() {
    if (probing) return
    probing = true
    scope.launch {
      status = withContext(Dispatchers.IO) { MacNodeProbe.probe() }
      probing = false
    }
  }

  LaunchedEffect(Unit) {
    while (true) {
      status = withContext(Dispatchers.IO) { MacNodeProbe.probe() }
      delay(15_000)
    }
  }

  val current = status
  Row(
    Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 16.dp).padding(horizontal = 14.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    StatusDot(
      when (current?.state) {
        MacNodeProbe.State.Running -> "本机 Mac Node 运行中" to Color(0xFF34C759)
        MacNodeProbe.State.Unauthorized -> "Mac Node 拒绝了 token" to Color(0xFFFF453A)
        MacNodeProbe.State.Unreachable -> "Mac Node 不可达" to Color(0xFFFF9F0A)
        MacNodeProbe.State.NotRunning -> "Mac Node 未运行" to desktopSecondaryInk()
        null -> if (probing) "正在探测 127.0.0.1:18920" to desktopSecondaryInk() else "等待探测" to desktopSecondaryInk()
      }
    )
    Spacer(Modifier.width(10.dp))
    Column(Modifier.weight(1f)) {
      Text("本机 Mac Node", fontSize = 12.sp, fontWeight = FontWeight.Medium)
      Text(
        current?.detail ?: "探测只发生在这台 Mac 上（手机端不会连接 127.0.0.1）。",
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
    TextButton(onClick = { probeNow() }, enabled = !probing) { Text("探测", fontSize = 11.sp) }
    TextButton(
      onClick = { MacNodeProbe.openConsole(current?.offer ?: MacNodeProbe.loadOffer()) },
      enabled = current?.state == MacNodeProbe.State.Running || current?.state == MacNodeProbe.State.Unauthorized,
    ) { Text("打开控制台", fontSize = 11.sp) }
  }
}

@Composable
private fun SearchOverlay() {
  val focusRequester = remember { FocusRequester() }
  var query by remember { mutableStateOf("") }
  val close = { DesktopShellState.searchVisible = false }
  val results = chatModel.chats.value
    .filter { chat ->
      val needle = query.trim()
      needle.isEmpty() || chat.chatInfo.chatViewName.contains(needle, ignoreCase = true)
    }
    .take(8)

  fun open(chat: Chat) {
    ChatModel.chatId.value = chat.id
    DesktopShellState.selectedTabOrdinal = PopopxTab.CHATS.ordinal
    close()
  }

  LaunchedEffect(Unit) { focusRequester.requestFocus() }

  Box(
    Modifier
      .fillMaxSize()
      .background(Color(0x70000000))
      .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = close),
  ) {
    Column(
      Modifier
        .align(Alignment.TopCenter)
        .padding(top = 84.dp)
        .width(560.dp)
        .glassPanel(desktopRaisedTint(), 20.dp)
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
        .padding(14.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
          painterResource(MR.images.ic_search),
          contentDescription = null,
          modifier = Modifier.size(18.dp),
          tint = desktopSecondaryInk(),
        )
        Spacer(Modifier.width(10.dp))
        BasicTextField(
          value = query,
          onValueChange = { query = it },
          singleLine = true,
          textStyle = TextStyle(color = MaterialTheme.colors.onBackground, fontSize = 16.sp),
          cursorBrush = SolidColor(DesktopIndigoLight),
          modifier = Modifier
            .weight(1f)
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { event ->
              if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
              when (event.key) {
                Key.Escape -> { close(); true }
                Key.Enter -> {
                  results.firstOrNull()?.let { open(it) }
                  true
                }
                else -> false
              }
            },
          decorationBox = { inner ->
            Box {
              if (query.isEmpty()) Text("搜索会话…", color = desktopSecondaryInk(), fontSize = 16.sp)
              inner()
            }
          },
        )
        Text("ESC", fontSize = 10.sp, color = desktopSecondaryInk())
      }
      Divider(Modifier.padding(vertical = 10.dp), color = desktopHairline())
      if (results.isEmpty()) {
        Text(
          "没有匹配的会话",
          fontSize = 12.sp,
          color = desktopSecondaryInk(),
          modifier = Modifier.padding(vertical = 12.dp),
        )
      } else {
        results.forEach { chat ->
          DesktopChatRow(chat, onOpen = { open(chat) }) {
            Row(
              Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { open(chat) }
                .padding(horizontal = 8.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              ProfileImage(28.dp, chat.chatInfo.image)
              Spacer(Modifier.width(10.dp))
              Text(chat.chatInfo.chatViewName, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
          }
        }
      }
      Text(
        "Enter 打开第一个结果 · 只检索本机已同步的会话",
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        modifier = Modifier.padding(top = 8.dp),
      )
    }
  }
}
