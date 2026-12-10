package chat.popopx.desktop.shell

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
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
import androidx.compose.ui.window.Dialog
import chat.popopx.common.AppLock
import chat.popopx.common.PopopxDesktopHost
import chat.popopx.common.cfgsec.PopopxOfficialConfigLinks
import chat.popopx.common.cfgsec.PopopxServerConfigSignalHandler
import chat.popopx.common.cfgsec.popopxServerConfigHiddenChat
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.popopxInstallCommerceLedger
import chat.popopx.common.eco.PopopxEcoSessionStore
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.MsgFilter
import chat.popopx.common.model.Profile
import chat.popopx.common.model.User
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.desktopOsDisplayName
import chat.popopx.common.platform.shortcutLabel
import chat.popopx.common.platform.shortcutRangeLabel
import chat.popopx.common.StartPartOfScreen
import chat.popopx.common.views.badges.BadgesRedeemCodeView
import chat.popopx.common.views.cabin.PopopxCabinView
import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshFusePhase
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.views.cabin.PopopxCabinStore
import chat.popopx.common.views.chat.ChatView
import chat.popopx.common.views.chatlist.PopopxLinkKind
import chat.popopx.common.views.chatlist.UserPicker
import chat.popopx.common.views.chatlist.connectIfOpenedViaUri
import chat.popopx.common.views.chatlist.openChat
import chat.popopx.common.views.chatlist.popopxLinkKind
import chat.popopx.common.views.contacts.ContactListNavLinkView
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.me.PopopxMeOverrides
import chat.popopx.common.views.mkValidName
import chat.popopx.common.views.me.PopopxMeView
import chat.popopx.common.views.newchat.ContactType
import chat.popopx.common.views.newchat.chatContactType
import chat.popopx.common.ui.components.PopopxPickerRow
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.LocalPopopxMacMessagesStyle
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.views.newchat.NewChatOption
import chat.popopx.common.views.newchat.NewChatView
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.common.views.remote.AddingMobileDevice
import chat.popopx.common.views.tabs.PopopxDiscoverTabView
import chat.popopx.common.views.tabs.PopopxTab
import chat.popopx.common.views.usersettings.showPopopxMyAddress
import chat.popopx.desktop.ble.BleHelperLocator
import chat.popopx.desktop.devices.PopopxEmbeddedDevicesPanel
import chat.popopx.desktop.health.PopopxHealthBriefPanel
import chat.popopx.desktop.health.PopopxHealthBriefStore
import chat.popopx.desktop.node.MacNodeProbe
import chat.popopx.desktop.pairing.DesktopLinkRecord
import chat.popopx.desktop.pairing.DesktopLinkSync
import chat.popopx.desktop.pairing.DesktopPairingStore
import chat.popopx.desktop.pairing.DesktopSignOut
import chat.popopx.desktop.pairing.PhaseTwoLog
import chat.popopx.desktop.pairing.DesktopSyncJournal
import chat.popopx.desktop.pairing.PopopxDeviceSync
import chat.popopx.desktop.pairing.PopopxLinkedDevicesPanel
import chat.popopx.desktop.pairing.PopopxLinkedRoster
import chat.popopx.desktop.pairing.PopopxLinkedRosterRow
import chat.popopx.desktop.pairing.kindLabel
import chat.popopx.desktop.settings.PopopxDesktopHelpView
import chat.popopx.desktop.settings.PopopxDesktopSettingsView
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow

// The Linked panel is single-top: every entry (rail capsule, Me row, the card's Manage button)
// increments one counter, and a re-click must never push a second copy onto the modal stack.
internal enum class LinkedPanelToggle { Open, Close, Keep }

internal fun linkedPanelToggle(topIsLinked: Boolean, linkedOpen: Boolean): LinkedPanelToggle = when {
  topIsLinked -> LinkedPanelToggle.Close
  linkedOpen -> LinkedPanelToggle.Keep
  else -> LinkedPanelToggle.Open
}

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
  if (DesktopPairingStore.lockedByPrimary) {
    // "Primary device revoked access" must never leave the user in a half panel: hand the window
    // back to the full-screen pairing gate (MainScreen renders it for OnboardingStage.LinkAMobile).
    LaunchedEffect(Unit) {
      ModalManager.start.closeModals()
      DesktopShellState.searchVisible = false
      chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
    }
    return
  }
  val tab = PopopxTab.fromOrdinal(DesktopShellState.selectedTabOrdinal)
  val pendingSettings = DesktopShellState.settingsRequest
  val pendingNewConnection = DesktopShellState.newConnectionRequest
  val pendingVoucher = DesktopShellState.voucherRequest
  val pendingLinkedDevices = DesktopShellState.linkedDevicesRequest
  val pendingEmbeddedDevices = DesktopShellState.embeddedDevicesRequest
  val pendingUserSwitcher = DesktopShellState.userSwitcherRequest
  var userSwitcherOpen by remember { mutableStateOf(false) }

  LaunchedEffect(pendingSettings) {
    if (pendingSettings > 0) {
      // Consume the intent: a remount of the workbench (e.g. the stage flip back from the scan
      // gate) must never replay a stale request over the freshly presented phase-two QR. While
      // the phase-two gate is up the intent is consumed and dropped: the QR allows only Sign out.
      DesktopShellState.settingsRequest = 0
      if (phaseTwoGateActive()) return@LaunchedEffect
      ModalManager.start.showModalCloseable(cardScreen = true) { _ ->
        PopopxDesktopSettingsView()
      }
    }
  }
  LaunchedEffect(pendingNewConnection) {
    if (pendingNewConnection > 0) {
      DesktopShellState.newConnectionRequest = 0
      if (phaseTwoGateActive()) return@LaunchedEffect
      ModalManager.start.showModalCloseable { close ->
        NewChatView(chatModel.currentRemoteHost.value, NewChatOption.CONNECT, close = close)
      }
    }
  }
  LaunchedEffect(pendingVoucher) {
    if (pendingVoucher > 0) {
      DesktopShellState.voucherRequest = 0
      if (phaseTwoGateActive()) return@LaunchedEffect
      val depth = ModalManager.start.openModalCount()
      ModalManager.start.showModal(id = ModalViewId.BADGE_REDEEM_CODE) {
        BadgesRedeemCodeView(ModalManager.start, depth)
      }
    }
  }
  LaunchedEffect(pendingLinkedDevices) {
    if (pendingLinkedDevices > 0) {
      DesktopShellState.linkedDevicesRequest = 0
      if (phaseTwoGateActive()) return@LaunchedEffect
      val start = ModalManager.start
      when (linkedPanelToggle(start.isTopModalOpen(ModalViewId.LINKED_DEVICES), start.hasModalOpen(ModalViewId.LINKED_DEVICES))) {
        LinkedPanelToggle.Open -> start.showModalCloseable(cardScreen = true, id = ModalViewId.LINKED_DEVICES) { close ->
          PopopxLinkedDevicesPanel(close)
        }
        LinkedPanelToggle.Close -> start.closeModal()
        LinkedPanelToggle.Keep -> Unit
      }
    }
  }
  LaunchedEffect(pendingEmbeddedDevices) {
    if (pendingEmbeddedDevices > 0) {
      DesktopShellState.embeddedDevicesRequest = 0
      if (phaseTwoGateActive()) return@LaunchedEffect
      ModalManager.start.showModalCloseable(cardScreen = true) { close ->
        PopopxEmbeddedDevicesPanel(close)
      }
    }
  }
  LaunchedEffect(pendingUserSwitcher) {
    if (pendingUserSwitcher > 0) {
      DesktopShellState.userSwitcherRequest = 0
      if (phaseTwoGateActive()) return@LaunchedEffect
      userSwitcherOpen = true
    }
  }

  // The internal configuration channel is joined silently once the chat list exists — the same
  // delayed seeding iOS performs, and the reason the desktop can receive operator cluster frames at
  // all. Nothing tells the user it happened; the two official chats stay hidden by the shared filter.
  LaunchedEffect(Unit) {
    delay(PopopxOfficialConfigLinks.SEEDING_DELAY_MILLIS)
    withBGApi { PopopxServerConfigSignalHandler.shared.seedOfficialSubscriptions() }
  }

  // The badge's desktop legs start here: the commerce ledger mount (eco credits, Discover renewals, channel
  // rotation), the pioneer trial's single claim, and the 30-second heartbeat every countdown listens to.
  // Without this block the pill could only ever render its dormant state.
  LaunchedEffect(Unit) {
    popopxInstallCommerceLedger()
    val badgeManager = PopopxBadgeManager.shared
    badgeManager.loadIfNeeded()
    badgeManager.issuePioneerTrialIfNeeded()
    while (true) {
      badgeManager.recompute()
      delay(30_000)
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
      // The switcher sits above the panes but below the phase-two overlay, so the security surface
      // can never be covered by a user-change panel.
      if (userSwitcherOpen) UserSwitcherOverlay(onClose = { userSwitcherOpen = false })
      // Phase two keeps the window shut until the phone confirms: any real link the phone has not
      // authorized yet ("Use from desktop") covers the whole workbench with the devices QR — rail,
      // tabs and panes included. Rendered above the start-column modal host on purpose: the host
      // only covers the middle pane, so a modal there left the rail clickable and one click that
      // pushed a second modal disposed the QR (observed 2026-12-09).
      PhaseTwoScanOverlay()
    }
  }
}

/** True while the blocking phase-two surface owns the window: a real link exists unconfirmed. */
private fun phaseTwoGateActive(): Boolean {
  val record = DesktopPairingStore.record ?: return false
  return !record.simulated && !record.sessionConfirmed
}

/**
 * The blocking phase-two surface. It is derived from the link record, not from a consume-once
 * event: whenever a real link exists unconfirmed, this overlay is up, so no other click target
 * exists and no close path can strand the user in an unconfirmed workbench. Sign out is the only
 * action; the QR needs a running core, so until [ChatModel.chatRunning] turns true the surface
 * shows a spinner instead of the code.
 */
@Composable
private fun PhaseTwoScanOverlay() {
  val record = DesktopPairingStore.record
  if (record == null || record.simulated || record.sessionConfirmed) return
  DisposableEffect(Unit) {
    PhaseTwoLog.write("phase-two overlay composed")
    onDispose { PhaseTwoLog.write("phase-two overlay disposed; sessionConfirmed=${DesktopPairingStore.record?.sessionConfirmed}") }
  }
  // A full-size pointer-input node puts this subtree at the top of hit-testing: the panes drawn
  // below the overlay (rail included) receive no clicks, while the QR card and the Sign out button
  // inside this subtree stay live.
  Box(Modifier.fillMaxSize().pointerInput(Unit) {}.background(desktopCanvasBrush())) {
    Box(
      Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 24.dp),
      contentAlignment = Alignment.Center,
    ) {
      if (chatModel.chatRunning.value == true) {
        Column(Modifier.widthIn(max = 420.dp), horizontalAlignment = Alignment.CenterHorizontally) {
          AddingMobileDevice(
            showTitle = true,
            staleQrCode = remember { mutableStateOf(false) },
            connecting = remember { mutableStateOf(false) },
            // The card's internal close paths (a foreign session, a cleared pairing) are ignored
            // here: only the phone's confirmation (the record flip) or Sign out may lift the gate.
            close = {},
          )
          TextButton(onClick = { DesktopSignOut.requestSignOut() }) {
            Text(generalGetString(MR.strings.shell_sign_out))
          }
        }
      } else {
        CircularProgressIndicator()
      }
    }
  }
}

/**
 * The home-side user switcher. Rows list the core's accounts ([ChatModel.users] refreshed from
 * `listUsers`) plus a "new account" row; picking one makes it the active user and immediately
 * shows its "Use from desktop" devices QR, so the phone can connect and sync that account — the
 * same per-user wire the gate's step three uses. The overlay closes through [AddingMobileDevice]'s
 * own close path when the session lands, or the ✕ button.
 */
@Composable
private fun UserSwitcherOverlay(onClose: () -> Unit) {
  var users by remember { mutableStateOf<List<User>?>(null) }
  var selected by remember { mutableStateOf<User?>(null) }
  var busy by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  LaunchedEffect(Unit) {
    users = withContext(Dispatchers.IO) {
      runCatching { chatModel.controller.listUsers(null).map { it.user } }.getOrDefault(emptyList())
    }
  }

  fun activate(pick: suspend () -> User?) {
    if (busy) return
    busy = true
    failed = false
    scope.launch {
      val user = runCatching { pick() }.getOrNull()
      if (user != null) selected = user else failed = true
      busy = false
    }
  }

  Box(
    Modifier.fillMaxSize().pointerInput(Unit) {}.background(Color(0x66000000)),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      Modifier
        .widthIn(max = 440.dp)
        .padding(24.dp)
        .glassPanel(desktopGlassTint(), 22.dp)
        .padding(18.dp),
    ) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(MR.strings.shell_switch_user_title), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onClose) { Text("✕", fontSize = 14.sp, color = desktopSecondaryInk()) }
      }
      Spacer(Modifier.height(6.dp))
      val current = selected
      if (current == null) {
        val list = users
        if (list == null) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = DesktopIndigo, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(MR.strings.shell_gate_starting), fontSize = 12.sp, color = desktopSecondaryInk())
          }
        } else {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            list.forEach { user ->
              SwitcherUserRow(
                user = user,
                current = user.userId == chatModel.currentUser.value?.userId,
                enabled = !busy,
              ) {
                activate {
                  if (!user.activeUser) {
                    withContext(Dispatchers.IO) { chatModel.controller.changeActiveUser_(null, user.userId, null) }
                  }
                  ChatModel.currentUser.value
                }
              }
            }
            SwitcherNewUserRow(enabled = !busy) {
              activate {
                withContext(Dispatchers.IO) {
                  val base = DesktopLinkSync.planLinkCompletion(DesktopPairingStore.record?.phoneName ?: "", null).displayName
                  val name = runCatching { mkValidName(base) }.getOrDefault(base)
                    .takeIf { it.isNotBlank() } ?: DesktopLinkSync.FALLBACK_DISPLAY_NAME
                  chatModel.controller.apiCreateActiveUser(null, Profile(name, "", null, null))?.also {
                    ChatModel.currentUser.value = it
                    ChatModel.localUserCreated.value = true
                  }
                }
              }
            }
          }
        }
        if (failed) {
          Spacer(Modifier.height(8.dp))
          Text(stringResource(MR.strings.shell_gate_user_failed), fontSize = 12.sp, color = Color(0xFFFF453A))
        }
      } else {
        Text(stringResource(MR.strings.shell_switch_user_qr_hint), fontSize = 12.sp, color = desktopSecondaryInk())
        Spacer(Modifier.height(10.dp))
        if (chatModel.chatRunning.value == true) {
          Box(Modifier.fillMaxWidth().heightIn(min = 380.dp, max = 560.dp)) {
            AddingMobileDevice(
              showTitle = false,
              staleQrCode = remember(current.userId) { mutableStateOf(false) },
              connecting = remember(current.userId) { mutableStateOf(false) },
              close = onClose,
            )
          }
        } else {
          Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = DesktopIndigo, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(MR.strings.shell_gate_starting), fontSize = 12.sp, color = desktopSecondaryInk())
          }
        }
        TextButton(onClick = { selected = null }) {
          Text(stringResource(MR.strings.shell_gate_back_to_users), fontSize = 12.sp)
        }
      }
    }
  }
}

@Composable
private fun SwitcherUserRow(user: User, current: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val interaction = remember { MutableInteractionSource() }
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(14.dp))
      .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    ProfileImage(size = 38.dp, image = user.image)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      Text(user.displayName, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
      val sub = user.fullName.ifBlank { user.localDisplayName }
      if (sub.isNotBlank() && sub != user.displayName) {
        Text(sub, fontSize = 11.sp, color = desktopSecondaryInk(), maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    if (current) {
      Text(stringResource(MR.strings.shell_switch_user_current), fontSize = 10.sp, color = DesktopIndigoLight)
      Spacer(Modifier.width(6.dp))
    }
    Text("›", fontSize = 16.sp, color = desktopSecondaryInk())
  }
}

@Composable
private fun SwitcherNewUserRow(enabled: Boolean, onClick: () -> Unit) {
  val interaction = remember { MutableInteractionSource() }
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(14.dp))
      .background(DesktopIndigo.copy(alpha = 0.10f))
      .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(38.dp).clip(CircleShape).background(desktopRaisedTint()), contentAlignment = Alignment.Center) {
      Icon(painterResource(MR.images.ic_manage_accounts), contentDescription = null, modifier = Modifier.size(19.dp), tint = DesktopIndigoLight)
    }
    Spacer(Modifier.width(12.dp))
    Text(stringResource(MR.strings.shell_gate_new_user), fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
    Text("+", fontSize = 16.sp, color = DesktopIndigoLight)
  }
}

private fun openConversation(chat: Chat) {
  ChatModel.chatId.value = chat.id
  DesktopShellState.selectedTabOrdinal = PopopxTab.CHATS.ordinal
  // The pane switches on the tap itself; the message load runs after it, so a slow or failing
  // core round-trip can never leave a contact-row click without a visible response.
  withBGApi { openChat(secondaryChatsCtx = null, chat.remoteHostId, chat.chatInfo) }
}

/**
 * Context menu for conversation rows (context-menus.md: only commands that relate to the item,
 * unavailable items hidden instead of dimmed, and every item also reachable from the main
 * interface — a row click opens the chat exactly like the first item). Anchored to the row, the
 * closest stable anchor Compose offers without a native NSMenu.
 *
 * With [preOpenOnPrimary] the row also opens on the left press itself, anywhere on the row,
 * before any child gesture chain runs: [onOpen] is idempotent, and not consuming the press keeps
 * the child clicks (hover buttons, the row's own handler) and the right-click menu working.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DesktopChatRow(chat: Chat, onOpen: () -> Unit, preOpenOnPrimary: Boolean = false, content: @Composable () -> Unit) {
  var menuOpen by remember { mutableStateOf(false) }
  Box(
    Modifier.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
      if (event.buttons.isSecondaryPressed) {
        event.changes.forEach { it.consume() }
        menuOpen = true
      } else if (preOpenOnPrimary && event.buttons.isPrimaryPressed) {
        onOpen()
      }
    }
  ) {
    content()
    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
      DropdownMenuItem(onClick = {
        menuOpen = false
        onOpen()
      }) { Text(stringResource(MR.strings.open_chat), fontSize = 13.sp) }
      val unread = chat.chatStats.unreadCount > 0 || chat.chatStats.unreadMentions > 0
      if (unread) {
        DropdownMenuItem(onClick = {
          menuOpen = false
          withBGApi { chatModel.controller.apiChatRead(chat.remoteHostId, chat.chatInfo.chatType, chat.chatInfo.apiId) }
        }) { Text(stringResource(MR.strings.mark_read), fontSize = 13.sp) }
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
    // The brand PNG is composed with the macOS superellipse body, transparent margin and its own
    // soft shadow (scripts/make-macos-icns.sh), so the image is drawn unclipped; an extra clip or
    // rim here would cut the margin and double the edge.
    Image(
      painter = androidx.compose.ui.res.painterResource("brand/popopx_appicon.png"),
      contentDescription = "POPOPX",
      modifier = Modifier.size(44.dp),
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
    RailIconButton(MR.images.ic_search, stringResource(MR.strings.shell_search_tooltip)) {
      DesktopShellState.searchVisible = true
    }
    RailIconButton(MR.images.ic_settings, stringResource(MR.strings.shell_settings_tooltip)) {
      DesktopShellState.openSettings()
    }
    // Switch user sits with the bottom functional group: it opens the account list and then that
    // account's "Use from desktop" QR, mirroring the gate's steps two and three from the home side.
    RailIconButton(MR.images.ic_manage_accounts, stringResource(MR.strings.shell_switch_user_tooltip)) {
      DesktopShellState.openUserSwitcher()
    }
    Spacer(Modifier.height(8.dp))
    RailStatusCapsule(linked, locked, mock) { DesktopShellState.openLinkedDevices() }
    Spacer(Modifier.height(4.dp))
    Text(
      stringResource(
        when {
          locked -> MR.strings.shell_status_locked
          linked != null && linked.simulated -> MR.strings.shell_status_mock_link
          linked != null -> MR.strings.shell_status_linked
          mock -> MR.strings.shell_status_mock
          else -> MR.strings.shell_status_unlinked
        }
      ),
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
      .pressSpring(interaction)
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
  val interaction = remember { MutableInteractionSource() }
  IconButton(
    onClick = onClick,
    interactionSource = interaction,
    modifier = Modifier.size(38.dp).pressSpring(interaction).clip(RoundedCornerShape(11.dp)),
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
  val interaction = remember { MutableInteractionSource() }
  Box(
    Modifier
      .size(38.dp)
      .pressSpring(interaction)
      .shadow(10.dp, RoundedCornerShape(11.dp), ambientColor = color.copy(alpha = 0.25f), spotColor = color.copy(alpha = 0.35f))
      .clip(RoundedCornerShape(11.dp))
      .background(Brush.verticalGradient(listOf(color.copy(alpha = 0.26f), color.copy(alpha = 0.14f))))
      .specularRim(11.dp, color.copy(alpha = 0.55f), 1.dp)
      .clickable(
        interactionSource = interaction,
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
        CompositionLocalProvider(LocalPopopxMacMessagesStyle provides true) {
          Box(Modifier.fillMaxSize()) {
            StartPartOfScreen(userPickerState)
            tryOrShowError("UserPicker", error = {}) {
              UserPicker(chatModel, userPickerState, setPerformLA = AppLock::setPerformLA)
            }
          }
        }
      }
      PopopxTab.CONTACTS -> WithAppBar { ContactsPane() }
      PopopxTab.CABIN -> {
        // The helper card lives in the layout flow beneath the room instead of floating over it:
        // while the fuse is off the room shows the #MESH header and the turn-on section, and a
        // floating card (whatever its height) painted over exactly those two controls. Giving the
        // card its own row makes overlap impossible by construction; with the fuse on the row is
        // absent and the room — footer and composer included — takes the full height as before.
        val meshOn by PopopxMeshKillSwitch.shared.isEnabled.collectAsState()
        Column(Modifier.fillMaxSize()) {
          Box(Modifier.weight(1f)) {
            WithAppBar { PopopxCabinView(onBack = { DesktopShellState.selectTab(PopopxTab.CHATS.ordinal) }) }
          }
          if (!meshOn) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)) { BleHelperCard() }
          }
        }
      }
      PopopxTab.DISCOVER -> {
        // The Mac Node card owns a row beneath the scrolling page instead of floating over it:
        // as a full-size overlay its glass sat on the last list rows and double-printed both
        // layers through the translucency. In the layout flow overlap is impossible by construction.
        Column(Modifier.fillMaxSize()) {
          Box(Modifier.weight(1f)) { WithAppBar { PopopxDiscoverTabView() } }
          Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)) { MacNodeCard() }
        }
      }
      PopopxTab.ME -> {
        // Same contract as Discover: the Linked device card gets its own row under the page.
        Column(Modifier.fillMaxSize()) {
          Box(Modifier.weight(1f)) {
            WithAppBar {
              PopopxMeView(
                PopopxMeOverrides(
                  creditsEnabled = true,
                  linkedDevicesCard = { MeLinkedDevicesCard() },
                  embeddedDevicesCard = { MeEmbeddedDevicesCard() },
                  localAiCard = { MeLocalAiHealthCard() },
                  openSettings = { DesktopShellState.openSettings() },
                  openHelp = {
                    ModalManager.start.showModalCloseable(cardScreen = true) { _ ->
                      PopopxDesktopHelpView()
                    }
                  },
                )
              )
            }
          }
          Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)) { LinkedDeviceCard() }
        }
      }
    }
  }
}

/** The Me page's Linked Devices entry — a desktop-only card that opens the same panel the menu bar does. */
@Composable
private fun MeLinkedDevicesCard() {
  PopopxSection {
    PopopxPickerRow(
      label = stringResource(MR.strings.shell_mb_linked_devices),
      value = null,
      icon = MR.images.ic_smartphone,
      tint = PopopxBrand,
      onClick = { DesktopShellState.openLinkedDevices() }
    )
  }
}

/** The Me page's embedded-devices entry — the PECS v1.0 provisioning desk. */
@Composable
private fun MeEmbeddedDevicesCard() {
  PopopxSection {
    PopopxPickerRow(
      label = stringResource(MR.strings.pecs_title),
      value = null,
      icon = MR.images.ic_usb,
      tint = PopopxBrand,
      onClick = { DesktopShellState.openEmbeddedDevices() }
    )
  }
}

/** The Me page's local-AI entry — the phone's health brief and the on-device deep analysis. */
@Composable
private fun MeLocalAiHealthCard() {
  val latest = PopopxHealthBriefStore.latest
  PopopxSection {
    PopopxPickerRow(
      label = stringResource(MR.strings.local_ai_card_title),
      value = latest?.day ?: stringResource(MR.strings.local_ai_card_no_brief),
      icon = MR.images.ic_bolt,
      tint = PopopxBrand,
      onClick = {
        ModalManager.start.showModalCloseable(cardScreen = true) { close ->
          PopopxHealthBriefPanel(close)
        }
      }
    )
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
  var rosterInfo by remember { mutableStateOf<PopopxLinkedRosterRow?>(null) }
  val archivedCount = remember { derivedStateOf { contactCategoryChats(ContactsCategory.ARCHIVED).size } }
  val chats = remember(category) { derivedStateOf { contactCategoryChats(category) } }
  val linkedRoster = remember(category) { derivedStateOf { linkedRosterFor(category) } }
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
    if (chats.value.isEmpty() && linkedRoster.value.isEmpty()) {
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
        if (linkedRoster.value.isNotEmpty()) {
          item(key = "linked-roster-header") { LinkedRosterHeader() }
          linkedRoster.value.forEach { row ->
            item(key = "linked-roster:${row.kind.name}:${row.id}") {
              LinkedRosterContactRow(row) {
                val match = linkedRosterChatFor(row, chatModel.chats.value)
                if (match != null) openConversation(match) else rosterInfo = row
              }
            }
          }
          item(key = "linked-roster-gap") { Spacer(Modifier.height(8.dp)) }
        }
        itemsIndexed(chats.value, key = { _, chat -> chat.remoteHostId to chat.id }) { index, chat ->
          val nextChatSelected = remember(chat.id, chats.value) {
            derivedStateOf {
              chatModel.chatId.value != null && chats.value.getOrNull(index + 1)?.id == chatModel.chatId.value
            }
          }
          // Every contact whose own click opens the chat opens on the press already; rows whose
          // click means something else (a connection dialog, nothing) keep their own semantics.
          val disabled = chatModel.chatRunning.value == false || chatModel.deletedChats.value.contains(chat.remoteHostId to chat.chatInfo.id)
          val opensOnClick = !disabled && when (chatContactType(chat)) {
            ContactType.RECENT, ContactType.CONTACT_WITH_REQUEST, ContactType.CHAT_DELETED -> true
            else -> false
          }
          DesktopChatRow(chat, onOpen = { openConversation(chat) }, preOpenOnPrimary = opensOnClick) {
            ContactListNavLinkView(chat, nextChatSelected, showDeletedChatIcon = category != ContactsCategory.ARCHIVED)
          }
        }
        item { Spacer(Modifier.height(72.dp)) }
      }
    }
  }
  rosterInfo?.let { row ->
    LinkedRosterRowInfoDialog(row = row, onDismiss = { rosterInfo = null })
  }
}

/**
 * The roster rows the phone pushed, filtered to the open category. Names and statuses only — the
 * wire rows carry no SMP addresses, so these cannot be Chat rows and live beside them instead.
 */
private fun linkedRosterFor(category: ContactsCategory): List<PopopxLinkedRosterRow> {
  if (DesktopPairingStore.record == null) return emptyList()
  val kinds = when (category) {
    ContactsCategory.ALL -> setOf(
      PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
      PopopxDeviceSync.Kind.GROUPS_SNAPSHOT,
      PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT,
    )
    ContactsCategory.GROUPS -> setOf(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT)
    ContactsCategory.CHANNELS -> setOf(PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT)
    ContactsCategory.SERVICE_ACCOUNTS -> setOf(PopopxDeviceSync.Kind.SERVICE_ACCOUNTS_SNAPSHOT)
    ContactsCategory.NEW_CONNECTIONS, ContactsCategory.ARCHIVED -> emptySet()
  }
  return PopopxLinkedRoster.rowsOf(kinds).sortedByDescending { it.updatedAtMs }
}

@Composable
private fun LinkedRosterHeader() {
  Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
    Text(stringResource(MR.strings.shell_ld_linked_roster), fontSize = 12.sp, fontWeight = FontWeight.Medium)
    Text(stringResource(MR.strings.shell_ld_linked_roster_note), fontSize = 10.sp, color = desktopSecondaryInk())
  }
}

/**
 * The secondary line under a roster row's name: the phone id disambiguates rows that share a
 * display name (three "QA-Droid" cards are the phone's three different contacts); a full name
 * leads when it says something the name does not.
 */
internal fun linkedRosterIdentity(row: PopopxLinkedRosterRow): String =
  listOfNotNull(row.fullName?.takeIf { it != row.name }, "#${row.id}").joinToString(" · ")

/**
 * The chat a phone-roster row points at, or null. A bound row (auto-linked to the chat this Mac
 * created or joined from the phone's address) resolves by that binding first — after linking, the
 * phone's database ids and this Mac's ids are two different namespaces. Unbound rows keep the
 * family-scoped same-apiId match: a contacts row may open a Direct chat, a groups or channels row
 * only the Group chat of the matching channel-ness.
 */
internal fun linkedRosterChatFor(row: PopopxLinkedRosterRow, chats: List<Chat>): Chat? {
  row.localChatId?.let { bound ->
    chats.firstOrNull { it.chatInfo.apiId == bound }?.let { return it }
  }
  val remoteId = row.id.toLongOrNull() ?: return null
  val wantsChannel = when (row.kind) {
    PopopxDeviceSync.Kind.GROUPS_SNAPSHOT -> false
    PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT -> true
    else -> null
  }
  return chats.firstOrNull { chat ->
    chat.chatInfo.apiId == remoteId && when (val info = chat.chatInfo) {
      is ChatInfo.Direct -> wantsChannel == null && !info.contact.isContactCard
      is ChatInfo.Group -> wantsChannel != null && info.groupInfo.isChannel == wantsChannel
      else -> false
    }
  }
}

@Composable
private fun LinkedRosterContactRow(row: PopopxLinkedRosterRow, onClick: () -> Unit) {
  val interaction = remember { MutableInteractionSource() }
  val hovered by interaction.collectIsHoveredAsState()
  Row(
    Modifier
      .fillMaxWidth()
      .background(if (hovered) desktopGlassTint() else Color.Transparent)
      .clickable(interactionSource = interaction, indication = null) { onClick() }
      .padding(horizontal = 16.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier.size(30.dp).clip(CircleShape).background(DesktopIndigo.copy(alpha = if (row.listed) 0.20f else 0.08f)),
      contentAlignment = Alignment.Center,
    ) {
      Text(
        row.name.take(1).uppercase(),
        fontSize = 13.sp,
        color = if (row.listed) DesktopIndigoLight else desktopSecondaryInk(),
      )
    }
    Spacer(Modifier.width(10.dp))
    Column(Modifier.weight(1f)) {
      Text(
        row.name,
        fontSize = 14.sp,
        color = if (row.listed) MaterialTheme.colors.onBackground else desktopSecondaryInk(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      // The phone id disambiguates rows that share a display name (three "QA-Droid" cards are the
      // phone's three different contacts); a full name leads when it says something the name does not.
      val identity = linkedRosterIdentity(row)
      Text(
        identity,
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    Text(row.kindLabel(), fontSize = 11.sp, color = desktopSecondaryInk(), maxLines = 1)
  }
}

/**
 * Click answer for a roster row with no local chat behind it: the row is a real, tappable entry,
 * and the click opens the contact's detail page instead of doing nothing. The page says who the
 * row is, that it arrived as a name card from the phone, and carries the one action that can
 * actually start a conversation on this Mac — the shared add-contact route (a connection link the
 * contact sent out of band connects straight from the clipboard, else the connect panel opens).
 */
@Composable
private fun LinkedRosterRowInfoDialog(row: PopopxLinkedRosterRow, onDismiss: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  Dialog(onDismissRequest = onDismiss) {
    Column(
      Modifier.width(380.dp).glassPanel(desktopRaisedTint(), 20.dp, glow = 24.dp).padding(22.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
          Modifier.size(36.dp).clip(CircleShape).background(DesktopIndigo.copy(alpha = if (row.listed) 0.20f else 0.08f)),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            row.name.take(1).uppercase(),
            fontSize = 15.sp,
            color = if (row.listed) DesktopIndigoLight else desktopSecondaryInk(),
          )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
          Text(row.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
          val fullName = row.fullName
          if (fullName != null && fullName != row.name) {
            Text(fullName, fontSize = 11.sp, color = desktopSecondaryInk(), maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
      }
      Spacer(Modifier.height(10.dp))
      Text(
        row.kindLabel() + " · " + stringResource(MR.strings.shell_ld_linked_roster),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
      Spacer(Modifier.height(12.dp))
      Text(stringResource(MR.strings.shell_ld_linked_roster_note), fontSize = 12.sp, color = MaterialTheme.colors.onBackground)
      Spacer(Modifier.height(16.dp))
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onDismiss) {
          Text(stringResource(MR.strings.ok), fontSize = 12.sp)
        }
        Spacer(Modifier.width(4.dp))
        TextButton(onClick = {
          onDismiss()
          val text = runCatching { clipboard.getText()?.text }.getOrNull()?.trim().orEmpty()
          if (popopxLinkKind(text) != PopopxLinkKind.Other) {
            connectIfOpenedViaUri(chatModel.remoteHostId(), text, chatModel)
          } else {
            ModalManager.start.showModalCloseable { close ->
              NewChatView(chatModel.currentRemoteHost.value, NewChatOption.CONNECT, close = close)
            }
          }
        }) {
          Text(
            stringResource(MR.strings.add_contact_tab),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = DesktopIndigoLight,
          )
        }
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
  CompositionLocalProvider(LocalPopopxMacMessagesStyle provides true) {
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
        modifier = Modifier.size(66.dp),
      )
      Spacer(Modifier.height(16.dp))
      Text(stringResource(MR.strings.desktop_hero_title, desktopOsDisplayName), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
      Text(
        stringResource(MR.strings.shell_hero_tagline),
        fontSize = 12.sp,
        color = desktopSecondaryInk(),
      )
      Spacer(Modifier.height(18.dp))
      listOf(
        shortcutLabel("K") to stringResource(MR.strings.shell_shortcut_search),
        shortcutLabel("N") to stringResource(MR.strings.shell_shortcut_connect),
        shortcutRangeLabel("1", "5") to stringResource(MR.strings.shell_shortcut_tabs),
        shortcutLabel(",") to stringResource(MR.strings.shell_shortcut_settings),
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
            locked -> stringResource(MR.strings.shell_dot_locked) to Color(0xFFFF453A)
            linked != null -> (if (linked.simulated) stringResource(MR.strings.shell_status_mock_link) else stringResource(MR.strings.shell_dot_linked, linked.displayName)) to Color(0xFF34C759)
            mock -> stringResource(MR.strings.shell_dot_mock) to Color(0xFFFF9F0A)
            else -> stringResource(MR.strings.shell_dot_unlinked) to Color(0xFFFF9F0A)
          }
        )
        TextButton(onClick = { DesktopShellState.openLinkedDevices() }) {
          Text(stringResource(MR.strings.shell_manage_linked), fontSize = 11.sp)
        }
      }
      Text(
        stringResource(MR.strings.shell_hero_prompt),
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
    // The label is bounded and ellipsised on purpose. In a Row the unconstrained Text measured at
    // its full intrinsic width first and starved the sibling `Column(weight(1f))` — in the wide
    // layout's 388dp middle column the detail text then collapsed to a word-per-line tower tall
    // enough to cover the #MESH header behind the card.
    Text(
      pair.first,
      fontSize = 10.sp,
      color = pair.second,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.widthIn(max = 132.dp),
    )
  }
}

@Composable
private fun LinkedDeviceCard() {
  val linked = DesktopPairingStore.record
  val locked = DesktopPairingStore.lockedByPrimary
  val mock = DesktopPairingStore.mockEnabled
  // Two rows: the pill and title share the first, the detail and the two actions the second. In a
  // single Row the pill (up to ~154dp) plus both buttons left the weight(1f) title column a few
  // points wide, so its two-line text stacked one character per line.
  Column(
    Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 16.dp).padding(horizontal = 14.dp, vertical = 10.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      StatusDot(
        when {
          locked -> stringResource(MR.strings.shell_card_revoked) to Color(0xFFFF453A)
          linked != null -> (if (linked.simulated) stringResource(MR.strings.shell_status_mock_link) else stringResource(MR.strings.shell_status_linked)) to Color(0xFF34C759)
          mock -> stringResource(MR.strings.shell_status_mock) to Color(0xFFFF9F0A)
          else -> stringResource(MR.strings.shell_status_unlinked) to Color(0xFFFF9F0A)
        }
      )
      Spacer(Modifier.width(10.dp))
      Text(
        stringResource(MR.strings.shell_card_device_auth),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
    }
    Spacer(Modifier.height(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        linked?.let { stringResource(MR.strings.shell_card_synced, it.displayName, DesktopSyncJournal.envelopes) } ?: stringResource(MR.strings.shell_card_link_hint),
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      TextButton(
        onClick = { DesktopShellState.openVoucher() },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
      ) { Text(stringResource(MR.strings.shell_voucher), fontSize = 11.sp, maxLines = 1) }
      TextButton(
        onClick = { DesktopShellState.openLinkedDevices() },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
      ) { Text(stringResource(MR.strings.shell_manage), fontSize = 11.sp, maxLines = 1) }
    }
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
        !available -> stringResource(MR.strings.shell_ble_missing) to Color(0xFFFF9F0A)
        !enabled -> stringResource(MR.strings.shell_ble_off) to desktopSecondaryInk()
        phase == PopopxMeshFusePhase.ON && radio == PopopxBluetoothState.POWERED_ON ->
          stringResource(MR.strings.shell_ble_running) to Color(0xFF34C759)
        phase == PopopxMeshFusePhase.ON -> stringResource(MR.strings.shell_ble_waiting) to Color(0xFFFF9F0A)
        else -> stringResource(MR.strings.shell_ble_switching) to desktopSecondaryInk()
      }
    )
    Spacer(Modifier.width(10.dp))
    Column(Modifier.weight(1f)) {
      Text(
        stringResource(MR.strings.shell_ble_dataplane),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        if (!available) {
          stringResource(MR.strings.shell_ble_dev_hint)
        } else {
          stringResource(MR.strings.shell_ble_service, "D3A6F5A1", peers.size)
        },
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
    TextButton(
      onClick = { DesktopShellState.selectTab(2) },
      contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) { Text(stringResource(MR.strings.shell_open_cabin), fontSize = 11.sp, maxLines = 1) }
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
  // Two rows, same reason as LinkedDeviceCard above: the pill and the two buttons must never
  // squeeze the title/detail column down to one character per line.
  Column(
    Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 16.dp).padding(horizontal = 14.dp, vertical = 10.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      StatusDot(
        when (current?.state) {
          MacNodeProbe.State.Running -> stringResource(MR.strings.shell_node_running) to Color(0xFF34C759)
          MacNodeProbe.State.Unauthorized -> stringResource(MR.strings.shell_node_denied) to Color(0xFFFF453A)
          MacNodeProbe.State.Unreachable -> stringResource(MR.strings.shell_node_unreachable) to Color(0xFFFF9F0A)
          MacNodeProbe.State.NotRunning -> stringResource(MR.strings.shell_node_not_running) to desktopSecondaryInk()
          null -> if (probing) stringResource(MR.strings.shell_node_probing) to desktopSecondaryInk() else stringResource(MR.strings.shell_node_idle) to desktopSecondaryInk()
        }
      )
      Spacer(Modifier.width(10.dp))
      Text(
        stringResource(MR.strings.shell_node_title),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
    }
    Spacer(Modifier.height(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        current?.detail ?: stringResource(MR.strings.shell_node_footnote),
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      TextButton(
        onClick = { probeNow() },
        enabled = !probing,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
      ) { Text(stringResource(MR.strings.shell_node_probe), fontSize = 11.sp, maxLines = 1) }
      TextButton(
        onClick = { MacNodeProbe.openConsole(current?.offer ?: MacNodeProbe.loadOffer()) },
        enabled = current?.state == MacNodeProbe.State.Running || current?.state == MacNodeProbe.State.Unauthorized,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
      ) { Text(stringResource(MR.strings.shell_node_console), fontSize = 11.sp, maxLines = 1) }
    }
  }
}

@Composable
private fun SearchOverlay() {
  val focusRequester = remember { FocusRequester() }
  var query by remember { mutableStateOf("") }
  val close = { DesktopShellState.searchVisible = false }
  val results = chatModel.chats.value
    .filter { chat ->
      // Infrastructure conversations stay out of global search, exactly like the list and the badges.
      if (popopxServerConfigHiddenChat(chat)) return@filter false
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
              if (query.isEmpty()) Text(stringResource(MR.strings.shell_search_placeholder), color = desktopSecondaryInk(), fontSize = 16.sp)
              inner()
            }
          },
        )
        Text("ESC", fontSize = 10.sp, color = desktopSecondaryInk())
      }
      Divider(Modifier.padding(vertical = 10.dp), color = desktopHairline())
      if (results.isEmpty()) {
        Text(
          stringResource(MR.strings.shell_search_empty),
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
        stringResource(MR.strings.shell_search_footer),
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        modifier = Modifier.padding(top = 8.dp),
      )
    }
  }
}
