package chat.popopx.common.views.chatlist

import LocalCardScreen
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import chat.popopx.common.AppLock
import chat.popopx.common.BuildConfigCommon
import chat.popopx.common.cfgsec.popopxHiddenChat
import chat.popopx.common.business.PopopxBusinessConnectSheet
import chat.popopx.common.business.PopopxBusinessLink
import chat.popopx.common.eco.popopxEcoOpenLink
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.embedded.PopopxDevicePairRequests
import chat.popopx.common.health.PopopxHealthBriefRequests
import chat.popopx.common.health.popopxHealthBriefFromLink
import chat.popopx.common.health.popopxHealthSyncFromLink
import chat.popopx.common.linking.PopopxLinkDeviceRequests
import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.mesh.PopopxChatListLedger
import chat.popopx.common.mesh.PopopxChatListLedgerSnapshot
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxSyntheticInboxStore
import chat.popopx.common.model.*
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.model.ChatController.stopRemoteHostAndReloadHosts
import chat.popopx.common.ui.glass.LocalPopopxTabBarReserve
import chat.popopx.common.commerce.popopxExpiredHomeBadgeVisible
import chat.popopx.common.ui.theme.*
import SectionItemView
import chat.popopx.common.views.agent.PopopxActiveAgentBar
import chat.popopx.common.views.agent.PopopxAgentTaskStore
import chat.popopx.common.views.commerce.PopopxMembershipExpiredBanner
import chat.popopx.common.views.commerce.PopopxTrialWelcomeTrigger
import chat.popopx.common.views.commerce.rememberPopopxMembershipPhase
import chat.popopx.common.views.commerce.showPopopxBadgePanel
import chat.popopx.common.views.commerce.showPopopxBadgePaywall
import chat.popopx.common.views.contacts.showPopopxArchivedContacts
import chat.popopx.common.views.helpers.*
import chat.popopx.common.platform.*
import chat.popopx.common.views.call.Call
import chat.popopx.common.views.localauth.PopopxPanicWipeConfirm
import chat.popopx.common.views.localauth.PopopxPanicWipeUiState
import chat.popopx.common.views.chat.item.*
import chat.popopx.common.views.chat.topPaddingToContent
import chat.popopx.common.views.badges.*
import chat.popopx.common.views.newchat.*
import chat.popopx.common.views.remote.ConnectDesktopView
import chat.popopx.common.views.onboarding.*
import chat.popopx.common.views.usersettings.*
import chat.popopx.common.views.usersettings.networkAndServers.UsageConditionsView
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds

enum class PresetTagKind { GROUP_REPORTS, FAVORITES, CONTACTS, GROUPS, CHANNELS, BUSINESS, NOTES }

sealed class ActiveFilter {
  data class PresetTag(val tag: PresetTagKind) : ActiveFilter()
  data class UserTag(val tag: ChatTag) : ActiveFilter()
  data object Unread: ActiveFilter()
}

private fun renewalPrice(): String? {
  val badgeState = BadgeModel.badgeState.value ?: return null
  val subscription = badgeState.subscription ?: return null
  return BadgeStore.subscriptionPrice(badgeState.badgeType, subscription.planMonths)
}

private fun renewalFailure(): String {
  val issueError = BadgeModel.badgeState.value?.issueError ?: return generalGetString(MR.strings.badges_renewal_failed_unknown)
  return issueError.reason.text
}

@Composable
private fun BadgeAlertBanner(title: String, subtitle: String, warning: Boolean = false) {
  SupportPOPOPXBanner(
    title = title,
    subtitle = subtitle,
    warning = warning,
    onTap = { showPopopxBadgePanel() },
    onDismiss = { showBadgeAlertDismissAlert(title) }
  )
}

private fun showBadgeAlertDismissAlert(title: String) {
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = title,
    buttons = {
      Column {
        SectionItemView({
          AlertManager.shared.hideAlert()
          withBGApi { chatModel.controller.ackBadgeAlert(snooze = true) }
        }) {
          Text(stringResource(MR.strings.badges_remind_me_later), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
          withBGApi { chatModel.controller.ackBadgeAlert(snooze = false) }
        }) {
          Text(stringResource(MR.strings.badges_dismiss), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
        }) {
          Text(stringResource(MR.strings.cancel_verb), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
      }
    }
  )
}

private fun showSupportPOPOPXDismissAlert() {
  AlertManager.shared.showAlertMsg(
    title = generalGetString(MR.strings.badges_banner_title),
    text = generalGetString(MR.strings.badges_banner_dismiss_message),
    onConfirm = { appPrefs.supporterBannerShown.set(true) }
  )
}

private fun showNewChatSheet(oneHandUI: State<Boolean>) {
  connectProgressManager.cancelConnectProgress()
  ModalManager.start.closeModals()
  ModalManager.end.closeModals()
  chatModel.newChatSheetVisible.value = true
  ModalManager.start.showCustomModal { close ->
    val close = {
      // It will set it faster than in onDispose. It's important to catch the actual state before
      // closing modal for reacting with status bar changes in [App]
      chatModel.newChatSheetVisible.value = false
      close()
    }
    ModalView(close, showAppBar = !oneHandUI.value || appPlatform.isAndroid) {
      if (appPlatform.isAndroid) {
        BackHandler {
          close()
        }
      }
      NewChatSheet(rh = chatModel.currentRemoteHost.value, close)
      DisposableEffect(Unit) {
        onDispose {
          chatModel.newChatSheetVisible.value = false
        }
      }
    }
  }
}

@Composable
fun ToggleChatListCard() {
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val onClose = {
    appPrefs.oneHandUICardShown.set(true)
    AlertManager.shared.showAlertMsg(
      title = generalGetString(MR.strings.one_hand_ui),
      text = generalGetString(MR.strings.one_hand_ui_change_instruction),
    )
  }
  val activeBg = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.97f)
    .copy(alpha = appPrefs.inAppBarsAlpha.get())
  val selectedBg = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.92f)
  Row(
    Modifier
      .padding(horizontal = 16.dp, vertical = 12.dp)
      .fillMaxWidth()
      .height(IntrinsicSize.Min)
      .clip(RoundedCornerShape(percent = 50)),
    horizontalArrangement = Arrangement.spacedBy(2.dp)
  ) {
    ToolbarSegment(
      icon = MR.images.ic_mobile_3,
      text = stringResource(MR.strings.one_hand_ui_bottom_bar),
      isSelected = oneHandUI.value,
      selectedBg = selectedBg,
      activeBg = activeBg,
      modifier = Modifier.weight(1f)
    ) { appPrefs.oneHandUI.set(true) }
    Box(Modifier.weight(1f).fillMaxHeight()) {
      ToolbarSegment(
        icon = MR.images.ic_mobile_4,
        text = stringResource(MR.strings.one_hand_ui_top_bar),
        isSelected = !oneHandUI.value,
        selectedBg = selectedBg,
        activeBg = activeBg,
        modifier = Modifier.fillMaxSize()
      ) { appPrefs.oneHandUI.set(false) }
      Box(
        Modifier
          .align(Alignment.CenterEnd)
          .padding(end = 4.dp)
          .size(48.dp)
          .clip(CircleShape)
          .clickable(onClick = onClose),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painterResource(MR.images.ic_close), null,
          Modifier.size(16.dp),
          tint = MaterialTheme.colors.secondary
        )
      }
    }
  }
}

@Composable
private fun ToolbarSegment(
  icon: ImageResource,
  text: String,
  isSelected: Boolean,
  selectedBg: Color,
  activeBg: Color,
  modifier: Modifier = Modifier,
  onClick: () -> Unit
) {
  Row(
    modifier
      .fillMaxHeight()
      .background(if (isSelected) selectedBg else activeBg)
      .then(if (!isSelected) Modifier.clickable(onClick = onClick) else Modifier)
      .padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(
      painterResource(icon), null, Modifier.size(20.dp),
      tint = if (isSelected) MaterialTheme.colors.secondary else MaterialTheme.colors.primary
    )
    Spacer(Modifier.width(8.dp))
    Text(
      text,
      color = if (isSelected) MaterialTheme.colors.secondary else MaterialTheme.colors.onBackground,
      style = MaterialTheme.typography.body1
    )
  }
}

// Spec: spec/client/chat-list.md#ChatListView
@Composable
fun ChatListView(chatModel: ChatModel, userPickerState: MutableStateFlow<AnimatedViewState>, setPerformLA: (Boolean) -> Unit, stopped: Boolean, chatsTabClickSignal: Int = 0) {
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  // The header's brand mark is iOS's second entry point into the panic wipe; the confirmation sheet it
  // arms is mounted below, over the list, because the Me page's copy is not on screen here.
  val panicWipe = remember { PopopxPanicWipeUiState() }

  LaunchedEffect(Unit) {
    if (noticesShown) return@LaunchedEffect
    val showWhatsNew = shouldShowWhatsNew(chatModel)
    val showUpdatedConditions = chatModel.conditions.value.conditionsAction is UsageConditionsAction.Review
    if (showWhatsNew || showUpdatedConditions) {
      // Requested here, so that the country is known by the time the modal opens
      platform.androidLoadPlayStoreCountry()
      delay(1000L)
      noticesShown = true
      if (showWhatsNew) {
        ModalManager.center.showCustomModal { close -> WhatsNewView(close = close, updatedConditions = showUpdatedConditions) }
      } else {
        ModalManager.center.showModalCloseable { close -> UsageConditionsView(mutableStateOf(emptyList()), mutableStateOf(emptyList()), close, chatModel.remoteHostId()) }
        if (chatModel.conditions.value.conditionsAction?.shouldShowNotice == true) {
          try { chatModel.controller.setConditionsNotified(rh = chatModel.remoteHostId(), conditionsId = chatModel.conditions.value.currentConditions.conditionsId) } catch (e: Exception) { Log.d(TAG, "ChatListView setConditionsNotified error: ${e.message}") }
        }
      }
    }
  }

  if (appPlatform.isDesktop) {
    KeyChangeEffect(chatModel.chatId.value) {
      if (chatModel.chatId.value != null && !ModalManager.end.isLastModalOpen(ModalViewId.SECONDARY_CHAT)) {
        ModalManager.end.closeModalsExceptFirst()
      }
      AudioPlayer.stop()
      VideoPlayerHolder.stopAll()
    }
  }
  val searchText = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
  val listState = rememberLazyListState(lazyListState.first, lazyListState.second)
  // The messages header is a top bar on Android, as on iOS, whatever the one-hand preference says; the FAB
  // was the old way into "new chat" and is replaced by the header's plus, so it stays desktop-only.
  val topBarLayout = appPlatform.isAndroid || !oneHandUI.value
  Box(Modifier.fillMaxSize()) {
    if (!topBarLayout) {
      ChatListWithLoadingScreen(searchText, listState, chatsTabClickSignal)
      Column(Modifier.align(Alignment.BottomCenter)) {
        ChatListToolbar(
          userPickerState,
          listState,
          stopped,
          setPerformLA,
          panicWipe,
        )
      }
    } else {
      ChatListWithLoadingScreen(searchText, listState, chatsTabClickSignal)
      Column {
        ChatListToolbar(
          userPickerState,
          listState,
          stopped,
          setPerformLA,
          panicWipe,
        )
      }
      if (!appPlatform.isAndroid && searchText.value.text.isEmpty() && !chatModel.desktopNoUserNoRemote && chatModel.chatRunning.value == true) {
        NewChatSheetFloatingButton(oneHandUI, stopped)
      }
    }
    if (appPlatform.isAndroid) {
      PopopxPanicWipeConfirm(panicWipe)
    }
  }

  if (searchText.value.text.isEmpty()) {
    if (appPlatform.isDesktop && !oneHandUI.value) {
      val call = remember { chatModel.activeCall }.value
      if (call != null) {
        ActiveCallInteractiveArea(call)
      }
    }
  }
  if (appPlatform.isAndroid) {
    val wasAllowedToSetupNotifications = rememberSaveable { mutableStateOf(false) }
    val canEnableNotifications = remember { derivedStateOf { chatModel.chatRunning.value == true } }
    if (wasAllowedToSetupNotifications.value || canEnableNotifications.value) {
      SetNotificationsModeAdditions()
      LaunchedEffect(Unit) { wasAllowedToSetupNotifications.value = true }
    }
    tryOrShowError("UserPicker", error = {}) {
      UserPicker(
        chatModel = chatModel,
        userPickerState = userPickerState,
        setPerformLA = AppLock::setPerformLA
      )
    }
    // First-launch-only pioneer trial notice (`ChatsListView.swift:816-824`): asked once per
    // install, only while the trial is still claimable — after the onboarding claim this no-ops.
    PopopxTrialWelcomeTrigger()
  }
}

@Composable
private fun ChatListCard(
  close: () -> Unit,
  onCardClick: (() -> Unit)? = null,
  content: @Composable BoxScope.() -> Unit
) {
  Column(
    modifier = Modifier.clip(RoundedCornerShape(18.dp))
  ) {
    Box(
      modifier = Modifier
        .background(MaterialTheme.appColors.sentMessage)
        .clickable {
          onCardClick?.invoke()
        }
    ) {
      Box(
        modifier = Modifier.fillMaxWidth().matchParentSize().padding(5.dp),
        contentAlignment = Alignment.TopEnd
      ) {
        IconButton(
          onClick = {
            close()
          }
        ) {
          Icon(
            painterResource(MR.images.ic_close), stringResource(MR.strings.back), tint = MaterialTheme.colors.secondary
          )
        }
      }
      content()
    }
  }
}

private const val BANNER_IMAGE_RATIO = 800f / 505f

@Composable
private fun BannerGradientBox(isDark: Boolean, content: @Composable () -> Unit) {
  val stops = if (isDark) darkStops else lightStops
  val scale = if (isDark) 1.5f else 1.2f
  val gp = gradientPoints(1f / BANNER_IMAGE_RATIO, scale)
  var size by remember { mutableStateOf(IntSize.Zero) }
  val brush = remember(size, isDark) {
    if (size.width > 0 && size.height > 0) {
      Brush.linearGradient(
        colorStops = stops,
        start = Offset(gp.startX * size.width, gp.startY * size.height),
        end = Offset(gp.endX * size.width, gp.endY * size.height)
      )
    } else {
      Brush.linearGradient(colorStops = stops)
    }
  }
  Box(
    Modifier.fillMaxWidth().aspectRatio(BANNER_IMAGE_RATIO).background(brush).onSizeChanged { size = it },
    contentAlignment = Alignment.Center
  ) { content() }
}

@Composable
private fun ConnectBannerCard() {
  val isDark = isInDarkTheme()
  val labelBg = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.97f)
    .copy(alpha = appPrefs.inAppBarsAlpha.get())
  val buttonSize = 30.dp * fontSizeSqrtMultiplier
  val gap = 3.dp * fontSizeSqrtMultiplier

  Column(horizontalAlignment = Alignment.End) {
    IconButton(
      onClick = { appPrefs.addressCreationCardShown.set(true) },
      modifier = Modifier.size(buttonSize)
    ) {
      Icon(
        painterResource(MR.images.ic_close),
        contentDescription = stringResource(MR.strings.icon_descr_close_button),
        modifier = Modifier
          .size(buttonSize)
          .background(MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.92f), CircleShape)
          .padding(buttonSize * 0.15f),
        tint = MaterialTheme.colors.secondary
      )
    }
    Spacer(Modifier.height(gap))
    Row(
      Modifier
        .fillMaxWidth()
        .height(IntrinsicSize.Min)
        .clip(RoundedCornerShape(18.dp))
    ) {
      Column(
        Modifier.weight(1f).clickable {
          ModalManager.start.showModalCloseable { close ->
            NewChatView(chatModel.currentRemoteHost.value, NewChatOption.INVITE, close = close)
          }
        }
      ) {
        if (BuildConfigCommon.POPOPX_ASSETS) {
          Image(
            painterResource(if (isDark) MR.images.banner_create_link_light else MR.images.banner_create_link),
            contentDescription = null,
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth().aspectRatio(BANNER_IMAGE_RATIO)
          )
        } else {
          BannerGradientBox(isDark) {
            Icon(painterResource(MR.images.ic_add_link), contentDescription = null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colors.primary)
          }
        }
        Box(Modifier.fillMaxWidth().background(labelBg).padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
          if (BuildConfigCommon.POPOPX_ASSETS) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Icon(painterResource(MR.images.ic_add_link), contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colors.primary)
              Text(stringResource(MR.strings.new_1_time_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
            }
          } else {
            Text(stringResource(MR.strings.new_1_time_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
          }
        }
      }
      Spacer(Modifier.width(2.dp).fillMaxHeight().background(MaterialTheme.colors.background))
      Column(
        Modifier.weight(1f).clickable {
          ModalManager.start.showModalCloseable { close ->
            NewChatView(chatModel.currentRemoteHost.value, NewChatOption.CONNECT, showQRCodeScanner = appPlatform.isAndroid, close = close)
          }
        }
      ) {
        if (BuildConfigCommon.POPOPX_ASSETS) {
          Image(
            painterResource(if (isDark) MR.images.banner_paste_link_light else MR.images.banner_paste_link),
            contentDescription = null,
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth().aspectRatio(BANNER_IMAGE_RATIO)
          )
        } else {
          BannerGradientBox(isDark) {
            Icon(painterResource(MR.images.ic_qr_code_scanner), contentDescription = null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colors.primary)
          }
        }
        Box(Modifier.fillMaxWidth().background(labelBg).padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
          if (BuildConfigCommon.POPOPX_ASSETS) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Icon(painterResource(MR.images.ic_qr_code_scanner), contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colors.primary)
              Text(stringResource(if (appPlatform.isAndroid) MR.strings.scan_paste_link else MR.strings.paste_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
            }
          } else {
            Text(stringResource(if (appPlatform.isAndroid) MR.strings.scan_paste_link else MR.strings.paste_link), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onBackground)
          }
        }
      }
    }
  }
}

@Composable
private fun BoxScope.ChatListWithLoadingScreen(searchText: MutableState<TextFieldValue>, listState: LazyListState, chatsTabClickSignal: Int = 0) {
  if (chatModel.chatRunning.value == null) {
    Text(stringResource(MR.strings.loading_chats), Modifier.align(Alignment.Center), color = MaterialTheme.colors.secondary)
  } else {
    if (!chatModel.desktopNoUserNoRemote) {
      ChatList(searchText = searchText, listState = listState, chatsTabClickSignal = chatsTabClickSignal)
    }
    if (chatModel.chats.value.isEmpty() && !chatModel.switchingUsersAndHosts.value && !chatModel.desktopNoUserNoRemote) {
      if (!appPlatform.isAndroid) {
        Text(stringResource(MR.strings.you_have_no_chats), Modifier.align(Alignment.Center), color = MaterialTheme.colors.secondary)
      }
    }
  }
}

@Composable
private fun BoxScope.NewChatSheetFloatingButton(oneHandUI: State<Boolean>, stopped: Boolean) {
  FloatingActionButton(
    onClick = {
      if (!stopped) {
        showNewChatSheet(oneHandUI)
      }
    },
    Modifier
      .navigationBarsPadding()
      .padding(end = DEFAULT_PADDING, bottom = DEFAULT_PADDING)
      .align(Alignment.BottomEnd)
      .size(AppBarHeight * fontSizeSqrtMultiplier),
    elevation = FloatingActionButtonDefaults.elevation(
      defaultElevation = 0.dp,
      pressedElevation = 0.dp,
      hoveredElevation = 0.dp,
      focusedElevation = 0.dp,
    ),
    backgroundColor = if (!stopped) MaterialTheme.colors.primary else MaterialTheme.colors.secondary,
    contentColor = Color.White
  ) {
    Icon(painterResource(MR.images.ic_edit_filled), stringResource(MR.strings.add_contact_or_create_group), Modifier.size(22.dp * fontSizeSqrtMultiplier))
  }
}

@Composable
private fun ConnectButton(text: String, onClick: () -> Unit) {
  Button(
    onClick,
    shape = RoundedCornerShape(21.dp),
    colors = ButtonDefaults.textButtonColors(
      backgroundColor = MaterialTheme.colors.primaryVariant
    ),
    elevation = null,
    contentPadding = PaddingValues(horizontal = DEFAULT_PADDING, vertical = DEFAULT_PADDING_HALF),
    modifier = Modifier.height(42.dp)
  ) {
    Text(text, color = Color.White)
  }
}

@Composable
private fun ChatListToolbar(userPickerState: MutableStateFlow<AnimatedViewState>, listState: LazyListState, stopped: Boolean, setPerformLA: (Boolean) -> Unit, panicWipe: PopopxPanicWipeUiState) {
  val serversSummary: MutableState<PresentedServersSummary?> = remember { mutableStateOf(null) }
  val barButtons = arrayListOf<@Composable RowScope.() -> Unit>()
  val updatingProgress = remember { chatModel.updatingProgress }.value
  val oneHandUI = remember { appPrefs.oneHandUI.state }

  if (updatingProgress != null) {
    barButtons.add {
      val interactionSource = remember { MutableInteractionSource() }
      val hovered = interactionSource.collectIsHoveredAsState().value
      IconButton(onClick = {
        chatModel.updatingRequest?.close()
      }, Modifier.hoverable(interactionSource)) {
        if (hovered) {
          Icon(painterResource(MR.images.ic_close), null, tint = WarningOrange)
        } else if (updatingProgress == -1f) {
          CIFileViewScope.progressIndicator()
        } else {
          CIFileViewScope.progressCircle((updatingProgress * 100).toLong(), 100)
        }
      }
    }
  }

  if (stopped) {
    barButtons.add {
      IconButton(onClick = {
        AlertManager.shared.showAlertMsg(
          generalGetString(MR.strings.chat_is_stopped_indication),
          generalGetString(MR.strings.you_can_start_chat_via_setting_or_by_restarting_the_app)
        )
      }) {
        Icon(
          painterResource(MR.images.ic_report_filled),
          generalGetString(MR.strings.chat_is_stopped_indication),
          tint = Color.Red,
        )
      }
    }
  } else {
    if (connectProgressManager.showConnectProgress != null) {
      barButtons.add {
        Box(Modifier.padding(horizontal = DEFAULT_PADDING_HALF)) {
          CIFileViewScope.progressIndicator()
        }
      }
    }

    if (oneHandUI.value && !appPlatform.isAndroid) {
      val sp16 = with(LocalDensity.current) { 16.sp.toDp() }

      if (appPlatform.isDesktop && oneHandUI.value) {
        val call = remember { chatModel.activeCall }
        if (call.value != null) {
          barButtons.add {
            val c = call.value
            if (c != null) {
              ActiveCallInteractiveArea(c)
              Spacer(Modifier.width(5.dp))
            }
          }
        }
      }

      barButtons.add {
        IconButton(
          onClick = {
            showNewChatSheet(oneHandUI)
          },
        ) {
          Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
              .background(MaterialTheme.colors.primary, shape = CircleShape)
              .size(33.dp * fontSizeSqrtMultiplier)
          ) {
            Icon(
              painterResource(MR.images.ic_edit_filled),
              stringResource(MR.strings.add_contact_or_create_group),
              Modifier.size(sp16),
              tint = Color.White
            )
          }
        }
      }
    }
  }

  val clipboard = LocalClipboardManager.current
  val scope = rememberCoroutineScope()
  val canScrollToZero = remember { derivedStateOf { listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0 } }
  val navigationButton: @Composable RowScope.() -> Unit = {
    if (chatModel.users.isEmpty() && !chatModel.desktopNoUserNoRemote) {
      NavigationButtonMenu {
        ModalManager.start.showModalCloseable(cardScreen = true) { close ->
          SettingsView(chatModel, setPerformLA, close)
        }
      }
    } else {
      val users by remember { derivedStateOf { chatModel.users.filter { u -> u.user.activeUser || !u.user.hidden } } }
      val allRead = users
        .filter { u -> !u.user.activeUser && !u.user.hidden }
        .all { u -> u.unreadCount == 0 }
      UserProfileButton(chatModel.currentUser.value?.profile?.image, allRead) {
          userPickerState.value = AnimatedViewState.VISIBLE
      }
    }
  }
  val showServersSummary = {
    ModalManager.start.closeModals()
    val summary = serversSummary.value
    ModalManager.start.showModalCloseable(
      endButtons = {
        if (summary != null) {
          ShareButton {
            val json = Json {
              prettyPrint = true
            }
            val text = json.encodeToString(PresentedServersSummary.serializer(), summary)
            clipboard.shareText(text)
          }
        }
      }
    ) { ServersSummaryView(chatModel.currentRemoteHost.value, serversSummary) }
  }
  if (appPlatform.isAndroid) {
    val androidIdentity: @Composable RowScope.() -> Unit = {
      if (chatModel.users.isEmpty() && !chatModel.desktopNoUserNoRemote) {
        NavigationButtonMenu {
          ModalManager.start.showModalCloseable(cardScreen = true) { close ->
            SettingsView(chatModel, setPerformLA, close)
          }
        }
      } else {
        // iOS `PopopxIdentitySwitcher` takes `chatModel.users.map(\.user)` and its own menu is the
        // picker; the capsule switches identities in place instead of raising the legacy overlay.
        PopopxIdentityCapsule(chatModel.users.map { it.user })
      }
    }
    val openNewChat = { option: NewChatOption, scanner: Boolean ->
      {
        ModalManager.start.showModalCloseable { _ ->
          NewChatView(
            chatModel.currentRemoteHost.value,
            option,
            showQRCodeScanner = scanner,
            close = { ModalManager.start.closeModals() }
          )
        }
      }
    }
    PopopxMessagesHeader(
      identity = androidIdentity,
      panicWipe = panicWipe,
      buttons = barButtons,
      showNewChat = !stopped,
      onAddFriend = openNewChat(NewChatOption.CONNECT, false),
      onStartGroupChat = {
        ModalManager.start.showCustomModal { close ->
          AddGroupView(chatModel, chatModel.currentRemoteHost.value, close) { ModalManager.start.closeModals() }
        }
      },
      onCreateChannel = {
        ModalManager.start.showCustomModal { close ->
          AddChannelView(chatModel, chatModel.currentRemoteHost.value, close) { ModalManager.start.closeModals() }
        }
      },
      onScan = openNewChat(NewChatOption.CONNECT, true),
      onMyQR = { showPopopxMyAddress(chatModel) },
      onMintLink = openNewChat(NewChatOption.INVITE, false),
      // `ChatModel.hasArchivedContacts` (iOS ChatModel.swift:1591): archived contacts are Direct
      // chats whose contact carries chatDeleted. Absent row when there is nothing to open.
      onArchivedContacts = if (chatModel.chats.value.any { val c = it.chatInfo; c is ChatInfo.Direct && c.chatDeleted }) {
        { showPopopxArchivedContacts() }
      } else null,
    )
  } else {
    DefaultAppBar(
      navigationButton = navigationButton,
      title = {
        if (!shouldShowOnboarding()) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DEFAULT_SPACE_AFTER_ICON)) {
            Text(
              stringResource(MR.strings.your_chats),
              color = MaterialTheme.colors.onBackground,
              fontWeight = FontWeight.SemiBold,
            )
            SubscriptionStatusIndicator(click = showServersSummary)
          }
        }
      },
      onTitleClick = if (canScrollToZero.value) { { scrollToBottom(scope, listState) } } else null,
      onTop = !oneHandUI.value,
      onSearchValueChanged = {},
      buttons = { barButtons.forEach { it() } }
    )
  }
}

@Composable
fun SubscriptionStatusIndicator(click: (() -> Unit)) {
  var subs by remember { mutableStateOf(SMPServerSubs.newSMPServerSubs) }
  var hasSess by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  suspend fun setSubsTotal() {
    if (chatModel.currentUser.value != null && chatModel.controller.hasChatCtrl() && chatModel.chatRunning.value == true) {
      val r = chatModel.controller.getAgentSubsTotal(chatModel.remoteHostId())
      if (r != null) {
        subs = r.first
        hasSess = r.second
      }
    }
  }

  LaunchedEffect(Unit) {
    setSubsTotal()
    scope.launch {
      while (isActive) {
        delay(1.seconds)
        if ((appPlatform.isDesktop || chatModel.chatId.value == null) && !ModalManager.start.hasModalsOpen() && !ModalManager.fullscreen.hasModalsOpen() && isAppVisibleAndFocused()) {
          setSubsTotal()
        }
      }
    }
  }

  SimpleButtonFrame(
    click = click,
    disabled = chatModel.chatRunning.value != true
  ) {
    SubscriptionStatusIndicatorView(subs = subs, hasSess = hasSess)
  }
}

@Composable
fun UserProfileButton(image: String?, allRead: Boolean, onButtonClicked: () -> Unit) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    IconButton(onClick = onButtonClicked) {
      Box {
        ProfileImage(
          image = image,
          size = 37.dp * fontSizeSqrtMultiplier,
          color = MaterialTheme.colors.secondaryVariant.mixWith(MaterialTheme.colors.onBackground, 0.97f)
        )
        if (!allRead) {
          unreadBadge()
        }
      }
    }
    if (appPlatform.isDesktop) {
      val h by remember { chatModel.currentRemoteHost }
      if (h != null) {
        Spacer(Modifier.width(12.dp))
        HostDisconnectButton {
          stopRemoteHostAndReloadHosts(h!!, true)
        }
      }
    }
  }
}


@Composable
private fun BoxScope.unreadBadge(text: String? = "") {
  Text(
    text ?: "",
    color = MaterialTheme.colors.onPrimary,
    fontSize = 6.sp,
    modifier = Modifier
      .background(MaterialTheme.colors.primary, shape = CircleShape)
      .badgeLayout()
      .padding(horizontal = 3.dp)
      .padding(vertical = 1.dp)
      .align(Alignment.TopEnd)
  )
}

@Composable
private fun ToggleFilterEnabledButton() {
  val showUnread = remember { chatModel.activeChatTagFilter }.value == ActiveFilter.Unread

  IconButton(onClick = {
    if (showUnread) {
      chatModel.activeChatTagFilter.value = null
    } else {
      chatModel.activeChatTagFilter.value = ActiveFilter.Unread
    }
  }) {
    val sp16 = with(LocalDensity.current) { 16.sp.toDp() }
    Icon(
      painterResource(MR.images.ic_filter_list),
      null,
      tint = if (showUnread) MaterialTheme.colors.background else MaterialTheme.colors.secondary,
      modifier = Modifier
        .padding(3.dp)
        .background(color = if (showUnread) MaterialTheme.colors.primary else Color.Unspecified, shape = RoundedCornerShape(50))
        .border(width = 1.dp, color = if (showUnread) MaterialTheme.colors.primary else Color.Unspecified, shape = RoundedCornerShape(50))
        .padding(3.dp)
        .size(sp16)
    )
  }
}

@Composable
expect fun ActiveCallInteractiveArea(call: Call)

/**
 * Hands a tapped link to its destination. A connection link goes to the planner, and the returned
 * handle completes when that flow does - confirmed, cancelled or failed - so the surface that took
 * the tap can stay locked while the dialogs are open (Discover's official shelf). Every other link
 * shape routes elsewhere and returns null: there is no flow to wait for.
 */
fun connectIfOpenedViaUri(rhId: Long?, uri: String, chatModel: ChatModel): CompletableDeferred<Boolean>? {
  Log.d(TAG, "connectIfOpenedViaUri: opened via link")
  // A `popopx://link-device` offer is a device pairing, not a contact link: it goes to the
  // authorization-card bus that App() renders, and never into the connection planner.
  val linkOffer = PopopxLinkOffer.parse(uri)
  // A `popopx://device-pair` code is a PECS embedded-node pairing: same bus pattern, and it must
  // never reach the planner either (the grant is signed from the sheet, nowhere else).
  val pairOffer = PopopxDevicePairOffer.parse(uri)
  // A `popopx://health-brief` link is a locally-pushed morning briefing (MacroDroid / Tasker /
  // 华为智慧场景): it opens the import sheet and never the connection planner.
  val healthOffer = popopxHealthBriefFromLink(uri)
  // A `popopx://health/sync` link asks for ONE on-device Health Connect read; like the briefing it
  // must never reach the connection planner, and on a host without the Android lane it is a no-op.
  val healthSync = popopxHealthSyncFromLink(uri)
  // A `popopx://service/<id>?fp=…&channel=…` merchant join link opens the verification sheet and
  // must never reach the connection planner. `claims` (not `parse`) decides: a claimed-but-invalid
  // code is still this sheet's honest "invalid service code", not a chat-link misroute.
  val hardwarePairing = PopopxScanRouter.isHardwarePairingLink(uri)
  val businessClaimed = PopopxBusinessLink.claims(uri)
  val businessLink = if (businessClaimed) PopopxBusinessLink.parse(uri) else null
  if (chatModel.currentUser.value == null) {
    chatModel.appOpenUrl.value = rhId to uri
  } else if (PopopxScanRouter.isDesktopPairingInvitation(uri)) {
    // A Mac desktop pairing invitation (`xrcp:/<id>@host:port#/?v=…`): the same page the scan
    // flow reaches. Codes the desktop page does not own are handed straight back into this router —
    // the page must never try to open them as a desktop address.
    ModalManager.start.showCustomModal { closeDesktop ->
      ConnectDesktopView(
        close = closeDesktop,
        initialAddress = uri,
        onScannedNonDesktopPayload = { p ->
          closeDesktop()
          connectIfOpenedViaUri(rhId, p.text, chatModel)
        }
      )
    }
  } else if (hardwarePairing) {
    chat.popopx.common.hardware.PopopxHardwarePairRequests.pending = uri.trim()
  } else if (healthSync) {
    platform.androidPopopxRequestHealthSync()
  } else if (businessClaimed) {
    ModalManager.start.showModalCloseable(cardScreen = true) { closeBusiness ->
      PopopxBusinessConnectSheet(businessLink, closeBusiness)
    }
  } else if (healthOffer != null) {
    PopopxHealthBriefRequests.pending = healthOffer
  } else if (pairOffer != null) {
    PopopxDevicePairRequests.pending = pairOffer
  } else if (linkOffer != null) {
    PopopxLinkDeviceRequests.pending = linkOffer
  } else if (isAppLink(uri)) {
    // branched on the scheme before the connection dispatch, which an app link must never reach
    // an app link must not tear down a redemption in flight
    if (!isBadgeLinkIssuing()) openAppLink(rhId, uri)
  } else if (popopxEcoOpenLink(rhId, uri)) {
    // an eco link carries a payload beside its address, so it owns its own connection:
    // the generic branch below would plan the address and silently lose the payload
  } else {
    val finished = CompletableDeferred<Boolean>()
    chatModel.appOpenUrlConnecting.value = true
    withBGApi {
      try {
        finished.complete(
          planAndConnect(rhId, uri, close = { ModalManager.closeAllModalsEverywhere() }, cleanup = { chatModel.appOpenUrlConnecting.value = false }).await()
        )
      } finally {
        finished.cancel()
      }
    }
    return finished
  }
  return null
}

// the app's own scheme, for every link that is not a connection link, which stays on popopx:
internal const val appLinkScheme = "popopxchat"
// a link issued before the scheme moved still arrives with this spelling, and is still an app link:
// iOS and desktop still register it, Android unregistered it on 2026-11-25, and the desktop argument
// path is tested for it (AppLinksTest.acceptsTheLinkSpelledWithTheInheritedScheme), so it stays recognised
internal const val legacyAppLinkScheme = "simplexchat"
internal const val connectionLinkScheme = "popopx"
private const val badgeLinkPath = "/badge/code/"

// the prefix of the raw text, not a parsed URI: a link that does not parse is still an app link
fun isAppLink(uri: String): Boolean =
  uri.startsWith("$appLinkScheme:", ignoreCase = true) || uri.startsWith("$legacyAppLinkScheme:", ignoreCase = true)

fun isConnectionLink(uri: String): Boolean =
  uri.startsWith("$connectionLinkScheme:", ignoreCase = true)

// a link type added in a later version reaches this build too, so an unknown path asks for an update
private fun openAppLink(rhId: Long?, uri: String) {
  // a link that does not parse is dropped, as iOS never receives one; one that parses without
  // a path, such as popopxchat:badge/code/X, is an unknown link on both platforms
  val parsed = uriCreateOrNull(uri) ?: return
  val path = parsed.path ?: ""
  if (path.startsWith(badgeLinkPath)) {
    openBadgeLink(rhId, path.removePrefix(badgeLinkPath))
  } else {
    AlertManager.shared.showAlertMsg(title = generalGetString(MR.strings.app_link_not_supported))
  }
}

@Composable
private fun ChatListSearchBar(listState: LazyListState, searchText: MutableState<TextFieldValue>, searchShowingPopopxLink: MutableState<Boolean>, searchChatFilteredByPopopxLink: MutableState<Set<String>>, connectNameCandidate: MutableState<String?>, onClose: (() -> Unit)? = null) {
  Box {
    // `PopopxChatSearchRow` (ChatsListView.swift:1159-1215): a card on the page, radius 12, minimum 44 high,
    // 16pt outer margins and 12pt inner padding, and the brand "Close search" on its trailing edge. On
    // Android the row is collapsible (opened by the filter bar's pinned magnifier), so `onClose` is
    // non-null there; desktop keeps its full-bleed always-mounted row so the snapshot baseline and the
    // window layout are unchanged.
    val androidCard = appPlatform.isAndroid
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier
        .fillMaxWidth()
        .then(
          if (androidCard) Modifier
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colors.surface)
            .heightIn(min = 44.dp)
            .padding(horizontal = 12.dp)
          else Modifier
        )
    ) {
      val focusRequester = remember { FocusRequester() }
      var focused by remember { mutableStateOf(false) }
      // `PopopxChatSearchRow.onAppear { focused = true }`: expanding focuses the field, so "open
      // search" and "start typing" are one operation. Desktop keeps its old focus behaviour.
      LaunchedEffect(Unit) {
        if (onClose != null) focusRequester.requestFocus()
      }
      Icon(
        painterResource(MR.images.ic_search),
        contentDescription = null,
        Modifier.padding(start = if (androidCard) 0.dp else DEFAULT_PADDING, end = DEFAULT_PADDING_HALF).size(if (androidCard) 16.dp else 22.dp * fontSizeSqrtMultiplier),
        tint = MaterialTheme.colors.secondary
      )
      SearchTextField(
        Modifier.weight(1f).onFocusChanged { focused = it.hasFocus }.focusRequester(focusRequester),
        placeholder = stringResource(MR.strings.search_or_paste_popopx_link),
        alwaysVisible = true,
        searchText = searchText,
        enabled = !remember { searchShowingPopopxLink }.value,
        trailingContent = null,
        // the clear button must line up with the filter icon it replaces, so no reduction here
        reducedCloseButtonPadding = 0.dp,
      ) {
        searchText.value = searchText.value.copy(it)
      }
      val hasText = remember { derivedStateOf { searchText.value.text.isNotEmpty() } }
      if (onClose != null) {
        // `Copy.searchClose` (`ChatsListView.swift:1201-1211`): the brand-text collapse entry on the
        // row's trailing edge; closing hands the keyboard back with the row.
        val closeSearch: () -> Unit = {
          searchText.value = TextFieldValue()
          onClose()
        }
        BackHandler(onBack = closeSearch)
        KeyChangeEffect(chatModel.currentRemoteHost.value) {
          searchText.value = TextFieldValue()
        }
        Text(
          stringResource(MR.strings.search_close),
          style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.Medium),
          color = PopopxBrand,
          maxLines = 1,
          modifier = Modifier
            .heightIn(min = 48.dp)
            .clickable(
              interactionSource = remember { MutableInteractionSource() },
              indication = LocalIndication.current,
              onClickLabel = stringResource(MR.strings.search_close),
              onClick = closeSearch
            )
            .padding(horizontal = 4.dp)
            .wrapContentHeight(Alignment.CenterVertically)
        )
      } else if (hasText.value) {
        val hideSearchOnBack: () -> Unit = { searchText.value = TextFieldValue() }
        BackHandler(onBack = hideSearchOnBack)
        KeyChangeEffect(chatModel.currentRemoteHost.value) {
          hideSearchOnBack()
        }
      } else {
        val padding = if (appPlatform.isDesktop) 0.dp else 7.dp
        if (chatModel.chats.value.isNotEmpty()) {
          ToggleFilterEnabledButton()
        }
        Spacer(Modifier.width(padding))
      }
      val focusManager = LocalFocusManager.current
      val keyboardState = getKeyboardState()
      LaunchedEffect(keyboardState.value) {
        if (keyboardState.value == KeyboardState.Closed && focused) {
          focusManager.clearFocus()
        }
      }
      val view = LocalMultiplatformView()
      LaunchedEffect(Unit) {
        snapshotFlow { searchText.value.text }
          .distinctUntilChanged()
          .collectLatest {
            val target = strConnectTarget(it.trim())
            if (target is ConnectTarget.Link) {
              hideKeyboard(view)
              searchText.value = searchText.value.copy(target.linkText, selection = TextRange.Zero)
              searchShowingPopopxLink.value = true
              searchChatFilteredByPopopxLink.value = emptySet()
              connectNameCandidate.value = null
              connect(target.text, searchChatFilteredByPopopxLink) { searchText.value = TextFieldValue() }
            } else {
              val candidate = nameSearchCandidate(it.trim())
              connectNameCandidate.value = candidate
              if (candidate != null) {
                // clear the previous match immediately so the list falls back to text search during the debounce,
                // instead of showing a stale filtered chat while the new search runs
                searchChatFilteredByPopopxLink.value = emptySet()
                // resolve the name locally on each keystroke, debounced; collectLatest cancels the in-flight
                // search when the next keystroke arrives. A bare name can be a contact or a channel, so search
                // both and filter every known chat found; drop the row only when both types are already known.
                delay(NAME_SEARCH_DEBOUNCE_MS)
                val rhId = chatModel.remoteHostId()
                val inProgress = mutableStateOf(false) // background search: no spinner, no error alerts
                val targets = if (candidate.startsWith("@") || candidate.startsWith("#")) listOf(candidate) else listOf("@$candidate", "#$candidate")
                val ids = targets.mapNotNull { name ->
                  knownChatId(rhId, chatModel.controller.apiConnectPlan(rhId, name, PlanResolveMode.PRMNever, inProgress = inProgress))
                }
                searchChatFilteredByPopopxLink.value = ids.toSet()
                if (ids.size == targets.size) connectNameCandidate.value = null
              } else if (!searchShowingPopopxLink.value || it.isEmpty()) {
                if (it.isNotEmpty()) {
                  focusRequester.requestFocus()
                } else {
                  if (!chatModel.appOpenUrlConnecting.value) {
                    connectProgressManager.cancelConnectProgress()
                  }
                  if (listState.layoutInfo.totalItemsCount > 0) {
                    listState.scrollToItem(0)
                  }
                }
                searchShowingPopopxLink.value = false
                searchChatFilteredByPopopxLink.value = emptySet()
              }
            }
          }
      }
    }
    val oneHandUI = remember { appPrefs.oneHandUI.state }
    Divider(Modifier.align(if (!oneHandUI.value || appPlatform.isAndroid) Alignment.BottomStart else Alignment.TopStart))
  }
}

private fun connect(link: String, searchChatFilteredByPopopxLink: MutableState<Set<String>>, cleanup: (() -> Unit)?) {
  // A pasted eco link is this module's, not the connection flow's: the same reason as in connectIfOpenedViaUri,
  // reached here because the search bar is the other way a `popopx://service?…` address enters the app. The
  // view still owns its own search field, so the caller's cleanup runs whatever happens to the link.
  if (popopxEcoOpenLink(chatModel.remoteHostId(), link)) {
    cleanup?.invoke()
    return
  }
  withBGApi {
    planAndConnect(
      chatModel.remoteHostId(),
      link,
      filterKnownContact = { searchChatFilteredByPopopxLink.value = setOf(it.id) },
      filterKnownGroup = { searchChatFilteredByPopopxLink.value = setOf(it.id) },
      close = null,
      cleanup = cleanup,
    )
  }
}

@Composable
private fun ErrorSettingsView() {
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Text(generalGetString(MR.strings.error_showing_content), color = MaterialTheme.colors.error, fontStyle = FontStyle.Italic)
  }
}

private var lazyListState = 0 to 0
private var noticesShown = false

enum class ScrollDirection {
  Up, Down, Idle
}

@Composable
fun BoxScope.StatusBarBackground() {
  if (appPlatform.isAndroid) {
    val bg = if (LocalCardScreen.current) canvasColorForCurrentTheme() else PopopxCanvas
    Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(bg.copy(0.88f)))
  }
}

@Composable
fun BoxScope.NavigationBarBackground(appBarOnBottom: Boolean = false, mixedColor: Boolean, noAlpha: Boolean = false) {
  if (appPlatform.isAndroid) {
    val barPadding = WindowInsets.navigationBars.asPaddingValues()
    val paddingBottom = barPadding.calculateBottomPadding()
    val color = if (mixedColor) PopopxCanvas.mixWith(MaterialTheme.colors.onBackground, 0.97f) else PopopxCanvas
    val finalColor = color.copy(if (noAlpha) 1f else if (appBarOnBottom) remember { appPrefs.inAppBarsAlpha.state }.value else 0.6f)
    Box(Modifier.align(Alignment.BottomStart).height(paddingBottom).fillMaxWidth().background(finalColor))
  }
}

@Composable
fun BoxScope.NavigationBarBackground(modifier: Modifier, color: Color = PopopxCanvas) {
  val keyboardState = getKeyboardState()
  if (appPlatform.isAndroid && keyboardState.value == KeyboardState.Closed) {
    val barPadding = WindowInsets.navigationBars.asPaddingValues()
    val paddingBottom = barPadding.calculateBottomPadding()
    val finalColor = color.copy(0.6f)
    Box(modifier.align(Alignment.BottomStart).height(paddingBottom).fillMaxWidth().background(finalColor))
  }
}

@Composable
private fun BoxScope.ChatList(searchText: MutableState<TextFieldValue>, listState: LazyListState, chatsTabClickSignal: Int = 0) {
  var scrollDirection by remember { mutableStateOf(ScrollDirection.Idle) }
  var previousIndex by remember { mutableStateOf(0) }
  var previousScrollOffset by remember { mutableStateOf(0) }
  val keyboardState by getKeyboardState()
  val oneHandUI = remember { appPrefs.oneHandUI.state }
  val oneHandUICardShown = remember { appPrefs.oneHandUICardShown.state }
  val addressCreationCardShown = remember { appPrefs.addressCreationCardShown.state }
  val supporterBannerShown = remember { appPrefs.supporterBannerShown.state }
  val supporterBannerTapped = remember { appPrefs.supporterBannerTapped.state }
  val activeFilter = remember { chatModel.activeChatTagFilter }

  LaunchedEffect(listState) {
    val threshold = 25
    snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
      .collect { (currentIndex, currentScrollOffset) ->
        scrollDirection = when {
          currentIndex > previousIndex -> ScrollDirection.Down
          currentIndex < previousIndex -> ScrollDirection.Up
          currentScrollOffset > previousScrollOffset + threshold -> ScrollDirection.Down
          currentScrollOffset < previousScrollOffset - threshold -> ScrollDirection.Up
          currentScrollOffset == previousScrollOffset -> ScrollDirection.Idle
          else -> scrollDirection
        }
        previousIndex = currentIndex
        previousScrollOffset = currentScrollOffset
      }
  }

  DisposableEffect(Unit) {
    onDispose { lazyListState = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
  }
  val allChats = remember { chatModel.chats }
  // In some not always reproducible situations this code produce IndexOutOfBoundsException on Compose's side
  // which is related to [derivedStateOf]. Using safe alternative instead
  // val chats by remember(search, showUnreadAndFavorites) { derivedStateOf { filteredChats(showUnreadAndFavorites, search, allChats.toList()) } }
  val searchShowingPopopxLink = remember { mutableStateOf(false) }
  val searchChatFilteredByPopopxLink = remember { mutableStateOf<Set<String>>(emptySet()) }
  val connectNameCandidate = remember { mutableStateOf<String?>(null) }
  // `PopopxChatSearchRow` is collapsible: the filter bar's pinned magnifier opens it, "Close search"
  // collapses it (and clears the text with it), the way the iOS top bar round 2 ruled.
  val showsSearchRow = rememberSaveable { mutableStateOf(false) }
  // `entries` is the search-scoped list before either filter axis — iOS `searchedEntries()`. The route
  // capsules and the list axis are orthogonal, and each axis' counts use the other axis' denominator
  // (ChatsListView.swift:543-548). Desktop keeps its original call untouched.
  val entries = filteredChats(searchShowingPopopxLink, searchChatFilteredByPopopxLink, searchText.value.text, allChats.value.toList(), null)
  val routeFilter = remember { mutableStateOf(PopopxChatFilter.ALL) }
  val ledgerSnapshot by if (appPlatform.isAndroid) {
    val syntheticRevision by PopopxSyntheticInboxStore.shared.revision.collectAsState()
    val offlineRevision by PopopxOfflineQueue.shared.revision.collectAsState()
    produceState(
      PopopxChatListLedgerSnapshot.Empty,
      syntheticRevision,
      offlineRevision,
    ) {
      value = PopopxChatListLedgerSnapshot.loadAsync()
    }
  } else {
    remember { mutableStateOf(PopopxChatListLedgerSnapshot.Empty) }
  }
  val chats = if (appPlatform.isAndroid) {
    PopopxChatListLedger.sortByEffectiveTimestamp(
      entries.filter { popopxChatFilterMatches(routeFilter.value, it) && filtered(it, activeFilter.value) },
      ledgerSnapshot,
    )
  } else {
    filteredChats(searchShowingPopopxLink, searchChatFilteredByPopopxLink, searchText.value.text, allChats.value.toList(), activeFilter.value)
  }
  val entriesForChannelCounts = if (activeFilter.value == null) entries else entries.filter { filtered(it, activeFilter.value) }
  val channelCounts = mapOf(
    PopopxChatFilter.ALL to entriesForChannelCounts.size,
    PopopxChatFilter.ONLINE to entriesForChannelCounts.count { popopxChatFilterMatches(PopopxChatFilter.ONLINE, it) },
    PopopxChatFilter.MESH_OFFLINE to entriesForChannelCounts.count { popopxChatFilterMatches(PopopxChatFilter.MESH_OFFLINE, it) },
    PopopxChatFilter.CHANNEL to entriesForChannelCounts.count { popopxChatFilterMatches(PopopxChatFilter.CHANNEL, it) },
  )
  val listOptions = if (appPlatform.isAndroid) {
    val entriesForListCounts = if (routeFilter.value == PopopxChatFilter.ALL) entries else entries.filter { popopxChatFilterMatches(routeFilter.value, it) }
    listOf(
      PopopxListOption(null, stringResource(MR.strings.chat_list_all), null, entriesForListCounts.size),
      PopopxListOption(ActiveFilter.Unread, stringResource(MR.strings.chats_filter_unread), null, entriesForListCounts.count { it.unreadTag })
    ) + chatModel.userTags.value.map { tag ->
      PopopxListOption(ActiveFilter.UserTag(tag), tag.chatTagText, tag.chatTagEmoji, entriesForListCounts.count { it.chatInfo.chatTags?.contains(tag.chatTagId) == true })
    }
  } else emptyList()
  val topBarLayout = appPlatform.isAndroid || !oneHandUI.value
  // On Android the Messages chrome is always drawn (PopopxMessagesHeader = status bar + AppBarHeight),
  // so the list's leading spacer must match exactly that height. The one-hand preference never moves
  // the Android top bar; the old formula added a second AppBarHeight when it was off, which left a
  // ~56dp hole between the header and the filter capsules.
  val topPaddingToContent = if (appPlatform.isAndroid) {
    WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + AppBarHeight * fontSizeSqrtMultiplier
  } else {
    topPaddingToContent(false)
  }
  val blankSpaceSize = if (!topBarLayout) WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + AppBarHeight * fontSizeSqrtMultiplier else topPaddingToContent
  // Read outside the LazyColumn DSL: the phase needs Compose state, the list lambda is not @Composable.
  val membershipPhase = rememberPopopxMembershipPhase()
  val membershipExpiredBannerVisible = popopxExpiredHomeBadgeVisible(membershipPhase)
  val agentIndex = PopopxAgentTaskStore.index(chats)
  val searchingNow = searchText.value.text.isNotBlank()
  val hasConversationChats = popopxHasConversationChats(entries)
  val icebreakerDismissed = appPrefs.popopxIcebreakerDismissedProfiles.state
  val showsIcebreaker = popopxShowsIcebreaker(
    isAndroid = appPlatform.isAndroid,
    searching = searchingNow,
    hasConversationChats = hasConversationChats,
    filtered = activeFilter.value != null,
    dismissed = popopxIcebreakerDismissedFor(icebreakerDismissed.value, chatModel.currentUser.value?.userId),
  )
  var lastUnreadTargetChatId by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(chatsTabClickSignal) {
    if (chatsTabClickSignal <= 0) return@LaunchedEffect
    val unreadIndex = popopxNextUnreadChatIndex(chats, lastUnreadTargetChatId)
    if (unreadIndex == null) {
      lastUnreadTargetChatId = null
      try {
        listState.animateScrollToItem(0)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "chats tab scroll to top failed: ${e.message}")
      }
    } else {
      lastUnreadTargetChatId = chats[unreadIndex].id
      val target = popopxChatRowLazyIndex(
        chatIndex = unreadIndex,
        membershipExpiredBannerVisible = membershipExpiredBannerVisible,
        hasAgentBar = !agentIndex.isEmpty,
        showsIcebreaker = showsIcebreaker,
      )
      try {
        listState.animateScrollToItem(target)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "chats tab scroll to unread failed: ${e.message}")
      }
    }
  }
  LazyColumnWithScrollBar(
    if (topBarLayout) Modifier.imePadding() else Modifier,
    listState,
    reverseLayout = !topBarLayout
  ) {
    item { Spacer(Modifier.height(blankSpaceSize)) }
    stickyHeader {
      Column(
        Modifier
          .zIndex(1f)
          .offset {
            val offsetMultiplier = if (!topBarLayout) 1 else -1
            val y = if (searchText.value.text.isNotEmpty() || (appPlatform.isAndroid && showsSearchRow.value) || (appPlatform.isAndroid && keyboardState == KeyboardState.Opened) || scrollDirection == ScrollDirection.Up) {
              if (listState.firstVisibleItemIndex == 0) -offsetMultiplier * listState.firstVisibleItemScrollOffset
              else -offsetMultiplier * blankSpaceSize.roundToPx()
            } else {
              when (listState.firstVisibleItemIndex) {
                0 -> 0
                1 -> offsetMultiplier * listState.firstVisibleItemScrollOffset
                else -> offsetMultiplier * 1000
              }
            }
            IntOffset(0, y)
          }
          .background(if (appPlatform.isAndroid) PopopxCanvas else MaterialTheme.colors.background)
        ) {
        if (!topBarLayout) {
          Column(Modifier.consumeWindowInsets(WindowInsets.navigationBars).consumeWindowInsets(PaddingValues(bottom = AppBarHeight))) {
            Divider()
            // bottom toolbar: search bar below, so on desktop the connect row goes below the tags
            TagsOrConnectByName(searchText, connectNameCandidate) { candidate ->
              TagsView(searchText)
              Divider()
              ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
            }
            ChatListSearchBar(listState, searchText, searchShowingPopopxLink, searchChatFilteredByPopopxLink, connectNameCandidate)
            Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime))
          }
        } else {
          // top toolbar. Android runs the iOS chrome: the collapsible search row sits in the filter
          // bar's place once its pinned magnifier opens it; the name-connect row takes the bar's
          // place while a candidate is pending, exactly like the desktop branch above. Desktop keeps
          // its original tree byte-identical.
          if (appPlatform.isAndroid) {
            val candidate = connectNameCandidate.value
            if (showsSearchRow.value) {
              ChatListSearchBar(listState, searchText, searchShowingPopopxLink, searchChatFilteredByPopopxLink, connectNameCandidate,
                onClose = { showsSearchRow.value = false })
              if (candidate != null) {
                ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
              }
            } else if (candidate != null) {
              ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
            } else {
              PopopxChatFilterBar(
                selection = routeFilter.value,
                onSelect = { routeFilter.value = it },
                channelCounts = channelCounts,
                lists = listOptions,
                listSelection = activeFilter.value,
                onSelectList = { activeFilter.value = it },
                onCreateList = {
                  ModalManager.start.showModalCloseable { close ->
                    TagListEditor(rhId = chatModel.remoteHostId(), close = close)
                  }
                },
                rhId = chatModel.remoteHostId(),
                hasUserLists = chatModel.userTags.value.isNotEmpty(),
                onSearch = { showsSearchRow.value = true },
              )
            }
          } else {
            ChatListSearchBar(listState, searchText, searchShowingPopopxLink, searchChatFilteredByPopopxLink, connectNameCandidate)
            TagsOrConnectByName(searchText, connectNameCandidate) { candidate ->
              ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
              Divider()
              TagsView(searchText)
            }
          }
          Divider()
          // The iOS home chrome's status row: relay capsule, Cabin pill, device-network pill and the
          // membership capsule in one 4dp-gapped line, gutter-padded. Desktop keeps its plain-words strip.
          if (appPlatform.isAndroid) {
            PopopxHomeStatusRow(onBadgeClick = { showPopopxBadgePanel() })
          } else {
            PopopxChatConnectivityStrip()
          }
        }
      }
    }
    // iOS has no one-hand control and Android now always uses the top bar, so the card would be a
    // switch that cannot change anything. Desktop keeps it.
    if (!oneHandUICardShown.value && !appPlatform.isAndroid) {
      item {
        ToggleChatListCard()
      }
    }
    // iOS has no list-top support banner, so Android shows none (ruling ①); desktop keeps the slot it
    // has always rendered. One slot: an alert about a badge the user paid for outranks the pitch to get one.
    if (!appPlatform.isAndroid) {
      val alert = bannerBadgeAlert()
      if (alert != null) {
        item {
          SideEffect { chatModel.chatListBanner = ChatListBanner.BadgeAlert }
          Box(Modifier.zIndex(1f).padding(16.dp)) {
            when (alert.kind) {
              is BadgeAlertKind.SupportEnded ->
                BadgeAlertBanner(stringResource(MR.strings.badges_support_ended), String.format(stringResource(MR.strings.badges_support_ended_on), alert.dateText))
              is BadgeAlertKind.IssueFailed ->
                BadgeAlertBanner(stringResource(MR.strings.badges_renewal_failed), renewalFailure(), warning = true)
              is BadgeAlertKind.SubscriptionEnded ->
                BadgeAlertBanner(stringResource(MR.strings.badges_subscription_ended_title), String.format(stringResource(MR.strings.badges_subscription_ended_on), alert.dateText))
              is BadgeAlertKind.PaymentIssue ->
                BadgeAlertBanner(stringResource(MR.strings.badges_payment_problem_title), stringResource(MR.strings.badges_payment_problem_subtitle), warning = true)
              is BadgeAlertKind.SubscriptionCancelled ->
                BadgeAlertBanner(stringResource(MR.strings.badges_subscription_cancelled_title), String.format(stringResource(MR.strings.badges_stays_until), alert.dateText))
              is BadgeAlertKind.RenewalApproaching -> {
                val price = renewalPrice()
                if (price != null) {
                  BadgeAlertBanner(stringResource(MR.strings.badges_renews_soon), String.format(stringResource(MR.strings.badges_renews_on_for), alert.dateText, price))
                } else {
                  BadgeAlertBanner(stringResource(MR.strings.badges_renews_soon), String.format(stringResource(MR.strings.badges_renews_on), alert.dateText))
                }
              }
              is BadgeAlertKind.PrepaidEnding, is BadgeAlertKind.Unknown -> {}
            }
          }
        }
      } else if (chatModel.bannerSlotFree(ChatListBanner.BadgePitch) && !supporterBannerShown.value && noShownBadge() && chatModel.chats.value.size > 3) {
        item {
          SideEffect { chatModel.chatListBanner = ChatListBanner.BadgePitch }
          Box(Modifier.zIndex(1f).padding(16.dp)) {
            SupportPOPOPXBanner(
              showDismiss = supporterBannerTapped.value,
              onTap = {
                appPrefs.supporterBannerTapped.set(true)
                showPopopxBadgePanel()
              },
              onDismiss = ::showSupportPOPOPXDismissAlert
            )
          }
        }
      }
    }
    // The expired-membership warning: Android renders no other list banner (ruling ①), so this slot is
    // this round's own. It scrolls with the list while the status row's expired capsule stays pinned
    // in the sticky header above. The words are the phase's (trial vs subscription).
    if (membershipExpiredBannerVisible) {
      item(key = "popopxMembershipExpiredBanner") {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 3.dp)) {
          PopopxMembershipExpiredBanner(membershipPhase, onActivate = { showPopopxBadgePaywall(notice = true) })
        }
      }
    }
    // The active agent bar, in the slot the golden image gives it: above the conversations, below the
    // banners. Its index covers every running, awaiting and completed task — the bar is the task centre
    // now, so completed receipts keep the entry mounted; only a fully settled index hides it. Tapping a
    // row opens that conversation, where the card holds the buttons.
    if (!agentIndex.isEmpty) {
      item(key = "popopxActiveAgentBar") {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 3.dp)) {
          PopopxActiveAgentBar(agentIndex) { chat -> chatModel.chatId.value = chat.id }
        }
      }
    }
    // The iOS empty state is content of the list (below the chrome), not a centred banner, so on Android it
    // scrolls in place here. A fresh, dismissed-never install sees the icebreaker card in the same slot
    // (PopopxIcebreakerCard, `ChatsListView.swift:1966-2032`); once dismissed, or on any search, the plain
    // wording takes over. Filter-only empties keep their existing wording through `NoChatsView`.
    //
    // "Empty" means no real conversation among the visible rows: the core seeds the local "Private notes"
    // folder, a demo contact with no messages, and hidden service chats, and none of them counts —
    // counting any of them would leave the card unreachable forever.
    //
    // The dismissal is per profile: a stale device-global boolean from an earlier install used to hide
    // the guide for every account on the device, new profiles included. The pre-upgrade flag is
    // deliberately not read — it cannot be attributed to a profile, and honouring it would keep the
    // reported state (no guide, ever) for exactly the installs that hit it.
    if (showsIcebreaker) {
      item(key = "popopxIcebreaker") {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
          PopopxIcebreakerCard(
            onGuide = { connectIfOpenedViaUri(null, popopxTeamUri, chatModel) },
            onTools = { showPopopxPrivateToolsSheet() },
            onMyQR = { showPopopxMyAddress(chatModel) },
            onDismiss = {
              appPrefs.popopxIcebreakerDismissedProfiles.set(
                popopxDismissIcebreaker(icebreakerDismissed.value, chatModel.currentUser.value?.userId)
              )
            },
          )
        }
      }
    }
    // The iOS empty state is content of the list, not a centred banner, and it answers "why is it
    // empty" for three states: no search hit, no chats at all, no chats under the current route or
    // list axis. `listScoped` runs on the opposite (list) axis so a stocked list is never described
    // as an empty one — the same distinction iOS draws (ChatsListView.swift:2081-2145).
    if (appPlatform.isAndroid && !showsIcebreaker && chats.isEmpty()) {
      item {
        val fuseOn by remember { PopopxMeshKillSwitch.shared.isEnabled }.collectAsState()
        val radioUsable = rememberPopopxMessagesStatus().radio.isUsable
        Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
          PopopxChatsEmptyState(
            searching = searchingNow,
            query = searchText.value.text.trim(),
            hasAnyChat = allChats.value.isNotEmpty(),
            filter = routeFilter.value,
            listScoped = if (activeFilter.value == null) null else entries.count { filtered(it, activeFilter.value) },
            fuseOn = fuseOn,
            radioUsable = radioUsable,
          )
        }
      }
    }
    itemsIndexed(chats, key = { _, chat -> chat.remoteHostId to chat.id }, contentType = { _, _ -> "chatRow" }) { index, chat ->
      val nextChatSelected = remember(chat.id, chats) { derivedStateOf {
        chatModel.chatId.value != null && chats.getOrNull(index + 1)?.id == chatModel.chatId.value
      } }
      ChatListNavLinkView(chat, nextChatSelected, ledgerSnapshot)
    }
    // The legacy two-tile "create link / connect" card is not on iOS; Android drops it too (the actions
    // live in the new-chat flow there). Desktop keeps it.
    if (!addressCreationCardShown.value && !appPlatform.isAndroid) {
      item {
        ChatListFeatureCards()
      }
    }
    if (appPlatform.isAndroid) {
      // The floating glass tab bar covers the window bottom now, so the list's trailing band is the
      // bar reserve (already navigation-inset inclusive) instead of the bare navigation inset.
      item { Spacer(if (!topBarLayout) Modifier.windowInsetsTopHeight(WindowInsets.statusBars) else Modifier.height(LocalPopopxTabBarReserve.current)) }
    }
  }
  // Android draws emptiness as the in-list card above; the centred banner survives for desktop only.
  if (!appPlatform.isAndroid && chats.isEmpty() && chatModel.chats.value.isNotEmpty() && !(appPlatform.isAndroid && searchText.value.text.isNotBlank())) {
    Box(Modifier.fillMaxSize().imePadding().padding(horizontal = DEFAULT_PADDING), contentAlignment = Alignment.Center) {
      NoChatsView(searchText = searchText)
    }
  }
  if (!topBarLayout) {
    StatusBarBackground()
  } else {
    NavigationBarBackground(!topBarLayout, true)
  }
  if (!oneHandUICardShown.value) {
    LaunchedEffect(chats.size) {
      if (chats.size >= 3) {
        appPrefs.oneHandUICardShown.set(true)
      }
    }
  }

  LaunchedEffect(activeFilter.value) {
    searchText.value = TextFieldValue("")
  }
}

internal fun popopxChatHasUnread(chat: Chat): Boolean =
  chat.chatStats.unreadCount > 0 || chat.unreadTag

internal fun popopxNextUnreadChatIndex(chats: List<Chat>, lastScrolledChatId: String?): Int? {
  val unreadIndices = chats.indices.filter { popopxChatHasUnread(chats[it]) }
  if (unreadIndices.isEmpty()) return null
  if (lastScrolledChatId == null) return unreadIndices.first()
  val previous = unreadIndices.indexOfFirst { chats[it].id == lastScrolledChatId }
  if (previous < 0) return unreadIndices.first()
  return unreadIndices[(previous + 1) % unreadIndices.size]
}

internal fun popopxChatRowLazyIndex(
  chatIndex: Int,
  membershipExpiredBannerVisible: Boolean,
  hasAgentBar: Boolean,
  showsIcebreaker: Boolean,
): Int = chatIndex + 2 +
  (if (membershipExpiredBannerVisible) 1 else 0) +
  (if (hasAgentBar) 1 else 0) +
  (if (showsIcebreaker) 1 else 0)

// Default top-level part used to complete a bare name typed in the search field (search field only;
// the message parser and the wire format are unchanged).
private const val DEFAULT_NAME_TLD = "testing"
// Shortest name that offers the button, so it is discoverable but does not flash on short prefixes.
private const val MIN_NAME_LENGTH = 5
// Wait this long after the last keystroke before the local name search runs.
internal const val NAME_SEARCH_DEBOUNCE_MS = 300L

private val nameLabelRegex = Regex("[a-zA-Z0-9]+(-[a-zA-Z0-9]+)*")
private fun isNameLabel(s: String): Boolean = s.length in 1..63 && nameLabelRegex.matches(s)

// On-device candidate for connecting by POPOPX name: the string sent to the core to resolve it.
// Mirrors the domain grammar (nameLabelP/mkDomain in Names.hs): an optional @/# prefix, then
// dot-separated ASCII labels; a dotless word is completed with the default top-level part. Returns
// the string to send (keeping @/# so the type is preserved), or null when the text is not a name.
internal fun nameSearchCandidate(str: String): String? {
  val text = str.trim()
  val prefix = text.firstOrNull()?.takeIf { it == '@' || it == '#' }
  val core = if (prefix != null) text.substring(1) else text
  val labels = core.split(".")
  if (core.isEmpty() || labels.any { !isNameLabel(it) }) return null
  return when {
    labels.size > 1 -> text                                            // already has a top-level part
    core.length >= MIN_NAME_LENGTH -> "${prefix ?: ""}$core.$DEFAULT_NAME_TLD"
    else -> null
  }
}

// The chat id a local (PRMNever) search resolved to — a contact, a business, or a channel — or null on a miss.
// The core returns the correct type for @ vs # (getContactToConnect / type-filtered getGroupToConnect), so no
// client-side type check is needed.
internal suspend fun knownChatId(rhId: Long?, result: ConnectionPlanResult?): String? = when (val plan = result?.connectionPlan) {
  is ConnectionPlan.ContactAddress -> (plan.contactAddressPlan as? ContactAddressPlan.Known)?.contact?.let { contact ->
    // a name-resolved chat may be prepared in the store but not yet listed, so add it (as the tap path does)
    if (chatModel.getContactChat(contact.contactId) == null) {
      chatModel.chatsContext.addChat(Chat(remoteHostId = rhId, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList()))
    }
    contact.id
  }
  is ConnectionPlan.GroupLink -> (when (val g = plan.groupLinkPlan) {
    is GroupLinkPlan.Known -> g.groupInfo
    is GroupLinkPlan.OwnLink -> g.groupInfo
    else -> null
  })?.let { gInfo ->
    if (chatModel.getGroupChat(gInfo.groupId) == null) {
      chatModel.chatsContext.addChat(Chat(remoteHostId = rhId, chatInfo = ChatInfo.Group(gInfo, groupChatScope = null), chatItems = emptyList()))
    }
    gInfo.id
  }
  else -> null
}

// The list tags and the connect-by-name row share one slot. When there is no name, the tags show; on
// mobile the row replaces the tags while shown. On desktop both show, arranged by the caller (which
// knows whether the search bar is above or below), passed as desktopView.
@Composable
private fun TagsOrConnectByName(
  searchText: MutableState<TextFieldValue>,
  connectNameCandidate: MutableState<String?>,
  desktopView: @Composable (candidate: String) -> Unit,
) {
  val candidate = connectNameCandidate.value
  when {
    candidate == null -> TagsView(searchText)
    !appPlatform.isDesktop -> ConnectByNameRow(candidate, searchText, connectNameCandidate, close = null)
    else -> desktopView(candidate)
  }
}

@Composable
internal fun ConnectByNameRow(name: String, searchText: MutableState<TextFieldValue>, connectNameCandidate: MutableState<String?>, close: (() -> Unit)?) {
  val view = LocalMultiplatformView()
  Row(
    Modifier
      .fillMaxWidth()
      .clickable {
        hideKeyboard(view)
        withBGApi {
          planAndConnect(
            chatModel.remoteHostId(),
            name,
            close = close,
            cleanup = {
              searchText.value = TextFieldValue()
              connectNameCandidate.value = null
            },
          )
        }
      }
      .padding(vertical = DEFAULT_PADDING_HALF),
    verticalAlignment = Alignment.CenterVertically
  ) {
    // icon and text aligned with the search bar's icon and text (same paddings and icon size)
    val icon = if (name.startsWith("@")) MR.images.ic_at else MR.images.ic_tag
    Icon(painterResource(icon), null, Modifier.padding(start = DEFAULT_PADDING, end = DEFAULT_PADDING_HALF).size(22.dp * fontSizeSqrtMultiplier), tint = MaterialTheme.colors.primary)
    Text(String.format(generalGetString(MR.strings.connect_plan_connect_to_name), name), color = MaterialTheme.colors.primary)
  }
}

@Composable
private fun NoChatsView(searchText: MutableState<TextFieldValue>) {
  val activeFilter = remember { chatModel.activeChatTagFilter }.value

  if (searchText.value.text.isBlank()) {
    when (activeFilter) {
      is ActiveFilter.PresetTag -> Text(generalGetString(MR.strings.no_filtered_chats), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center) // this should not happen
      is ActiveFilter.UserTag -> Text(String.format(generalGetString(MR.strings.no_chats_in_list), activeFilter.tag.chatTagText), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
      is ActiveFilter.Unread -> {
          Row(
            Modifier.clip(shape = CircleShape).clickable { chatModel.activeChatTagFilter.value = null }.padding(DEFAULT_PADDING_HALF),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Icon(
              painterResource(MR.images.ic_filter_list),
              null,
              tint = MaterialTheme.colors.secondary
            )
            Text(generalGetString(MR.strings.no_unread_chats), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
          }
      }
      null -> {
        Text(generalGetString(MR.strings.no_chats), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
      }
    }
  } else {
    Text(generalGetString(MR.strings.no_chats_found), color = MaterialTheme.colors.secondary, textAlign = TextAlign.Center)
  }
}

@Composable
private fun ChatListFeatureCards() {
  val addressCreationCardShown = remember { appPrefs.addressCreationCardShown.state }

  if (!addressCreationCardShown.value && hasConversations(chatModel.chats.value)) {
    Column(modifier = Modifier.padding(16.dp)) {
      ConnectBannerCard()
    }
  }
}

private val TAG_MIN_HEIGHT = 35.dp

@Composable
private fun TagsView(searchText: MutableState<TextFieldValue>) {
  val userTags = remember { chatModel.userTags }
  val presetTags = remember { chatModel.presetTags }
  val collapsiblePresetTags = presetTags.filter { presetCanBeCollapsed(it.key) && it.value > 0 }
  val alwaysShownPresetTags = presetTags.filter { !presetCanBeCollapsed(it.key) && it.value > 0 }
  val activeFilter = remember { chatModel.activeChatTagFilter }
  val unreadTags = remember { chatModel.unreadTags }
  val rhId = chatModel.remoteHostId()

  val rowSizeModifier = Modifier.sizeIn(minHeight = TAG_MIN_HEIGHT * fontSizeSqrtMultiplier)

  TagsRow {
    if (collapsiblePresetTags.size > 1) {
      if (collapsiblePresetTags.size + alwaysShownPresetTags.size + userTags.value.size <= 3) {
        PresetTagKind.entries.filter { t -> (presetTags[t] ?: 0) > 0 }.forEach { tag ->
          ExpandedTagFilterView(tag)
        }
      } else {
        CollapsedTagsFilterView(searchText)
        alwaysShownPresetTags.forEach { tag ->
          ExpandedTagFilterView(tag.key)
        }
      }
    }

    userTags.value.forEach { tag ->
      val current = when (val af = activeFilter.value) {
        is ActiveFilter.UserTag -> af.tag == tag
        else -> false
      }
      val interactionSource = remember { MutableInteractionSource() }
      val showMenu = rememberSaveable { mutableStateOf(false) }
      val saving = remember { mutableStateOf(false) }
      Box {
        Row(
          rowSizeModifier
            .clip(shape = CircleShape)
            .combinedClickable(
              onClick = {
                if (chatModel.activeChatTagFilter.value == ActiveFilter.UserTag(tag)) {
                  chatModel.activeChatTagFilter.value = null
                } else {
                  chatModel.activeChatTagFilter.value = ActiveFilter.UserTag(tag)
                }
              },
              onLongClick = { showMenu.value = true },
              interactionSource = interactionSource,
              indication = LocalIndication.current,
              enabled = !saving.value
            )
            .onRightClick { showMenu.value = true }
            .padding(4.dp),
          horizontalArrangement = Arrangement.Center,
          verticalAlignment = Alignment.CenterVertically
        ) {
          if (tag.chatTagEmoji != null) {
            ReactionIcon(tag.chatTagEmoji, fontSize = 14.sp)
          } else {
            Icon(
              painterResource(if (current) MR.images.ic_label_filled else MR.images.ic_label),
              null,
              Modifier.size(18.sp.toDp()),
              tint = if (current) MaterialTheme.colors.primary else MaterialTheme.colors.onBackground
            )
          }
          Spacer(Modifier.width(4.dp))
          Box {
            val badgeText = if ((unreadTags[tag.chatTagId] ?: 0) > 0) " ●" else ""
            val invisibleText = buildAnnotatedString {
              append(tag.chatTagText)
              withStyle(SpanStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold)) {
                append(badgeText)
              }
            }
            Text(
              text = invisibleText,
              fontWeight = FontWeight.Medium,
              fontSize = 15.sp,
              color = Color.Transparent,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
            // Visible text with styles
            val visibleText = buildAnnotatedString {
              append(tag.chatTagText)
              withStyle(SpanStyle(fontSize = 12.5.sp, color = MaterialTheme.colors.primary)) {
                append(badgeText)
              }
            }
            Text(
              text = visibleText,
              fontWeight = if (current) FontWeight.Medium else FontWeight.Normal,
              fontSize = 15.sp,
              color = if (current) MaterialTheme.colors.primary else MaterialTheme.colors.secondary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
        TagsDropdownMenu(rhId, tag, showMenu, saving)
      }
    }
    val plusClickModifier = Modifier
      .clickable {
        ModalManager.start.showModalCloseable { close ->
          TagListEditor(rhId = rhId, close = close)
        }
      }

    if (userTags.value.isEmpty()) {
      Row(rowSizeModifier.clip(shape = CircleShape).then(plusClickModifier).padding(start = 2.dp, top = 4.dp, end = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(MR.images.ic_add), stringResource(MR.strings.chat_list_add_list), Modifier.size(18.sp.toDp()), tint = MaterialTheme.colors.secondary)
        Spacer(Modifier.width(2.dp))
        Text(stringResource(MR.strings.chat_list_add_list), color = MaterialTheme.colors.secondary, fontSize = 15.sp)
      }
    } else {
      Box(rowSizeModifier, contentAlignment = Alignment.Center) {
        Icon(
          painterResource(MR.images.ic_add), stringResource(MR.strings.chat_list_add_list), Modifier.clip(shape = CircleShape).then(plusClickModifier).padding(2.dp), tint = MaterialTheme.colors.secondary
        )
      }
    }
  }
}

@Composable
expect fun TagsRow(content: @Composable() (() -> Unit))

@Composable
private fun ExpandedTagFilterView(tag: PresetTagKind) {
  val activeFilter = remember { chatModel.activeChatTagFilter }
  val active = when (val af = activeFilter.value) {
    is ActiveFilter.PresetTag -> af.tag == tag
    else -> false
  }
  val (icon, menuIcon, text) = presetTagLabel(tag, active)
  val color = if (active) MaterialTheme.colors.primary else MaterialTheme.colors.secondary

  Row(
    modifier = Modifier
      .sizeIn(minHeight = TAG_MIN_HEIGHT * fontSizeSqrtMultiplier)
      .clip(shape = CircleShape)
      .clickable {
        if (activeFilter.value == ActiveFilter.PresetTag(tag)) {
          chatModel.activeChatTagFilter.value = null
        } else {
          chatModel.activeChatTagFilter.value = ActiveFilter.PresetTag(tag)
        }
      }
      .padding(horizontal = 5.dp, vertical = 4.dp)
    ,
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.Center
  ) {
    Icon(
      painterResource(menuIcon ?: icon),
      stringResource(text),
      Modifier.size(18.sp.toDp()),
      tint = color
    )
    Spacer(Modifier.width(4.dp))
    Box {
      Text(
        stringResource(text),
        color = if (active) MaterialTheme.colors.primary else MaterialTheme.colors.secondary,
        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
        fontSize = 15.sp
      )
      Text(
        stringResource(text),
        color = Color.Transparent,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp
      )
    }
  }
}


@Composable
private fun CollapsedTagsFilterView(searchText: MutableState<TextFieldValue>) {
  val activeFilter = remember { chatModel.activeChatTagFilter }
  val presetTags = remember { chatModel.presetTags }
  val showMenu = remember { mutableStateOf(false) }

  val selectedPresetTag = when (val af = activeFilter.value) {
    is ActiveFilter.PresetTag -> if (presetCanBeCollapsed(af.tag)) af.tag else null
    else -> null
  }

  Box(Modifier
    .clip(shape = CircleShape)
    .size(TAG_MIN_HEIGHT * fontSizeSqrtMultiplier)
    .clickable { showMenu.value = true },
    contentAlignment = Alignment.Center
  ) {
    if (selectedPresetTag != null) {
      val (icon, menuIcon, text) = presetTagLabel(selectedPresetTag, true)
      Icon(
        painterResource(menuIcon ?: icon),
        stringResource(text),
        Modifier.size(18.sp.toDp()),
        tint = MaterialTheme.colors.primary
      )
    } else {
      Icon(
        painterResource(MR.images.ic_menu),
        stringResource(MR.strings.chat_list_all),
        tint = MaterialTheme.colors.secondary
      )
    }

    val onCloseMenuAction = remember { mutableStateOf<(() -> Unit)>({}) }

    DefaultDropdownMenu(showMenu = showMenu, onClosed = onCloseMenuAction) {
      if (activeFilter.value != null || searchText.value.text.isNotBlank()) {
        ItemAction(
          stringResource(MR.strings.chat_list_all),
          painterResource(MR.images.ic_menu),
          onClick = {
            onCloseMenuAction.value = {
              searchText.value = TextFieldValue()
              chatModel.activeChatTagFilter.value = null
              onCloseMenuAction.value = {}
            }
            showMenu.value = false
          }
        )
      }
      PresetTagKind.entries.forEach { tag ->
        if ((presetTags[tag] ?: 0) > 0 && presetCanBeCollapsed(tag)) {
          ItemPresetFilterAction(tag, tag == selectedPresetTag, showMenu, onCloseMenuAction)
        }
      }
    }
  }
}

@Composable
fun ItemPresetFilterAction(
  presetTag: PresetTagKind,
  active: Boolean,
  showMenu: MutableState<Boolean>,
  onCloseMenuAction: MutableState<(() -> Unit)>
) {
  val (icon, _, text) = presetTagLabel(presetTag, active)
  ItemAction(
    stringResource(text),
    painterResource(icon),
    color = if (active) MaterialTheme.colors.primary else Color.Unspecified,
    onClick = {
      onCloseMenuAction.value = {
        chatModel.activeChatTagFilter.value = ActiveFilter.PresetTag(presetTag)
        onCloseMenuAction.value = {}
      }
      showMenu.value = false
    }
  )
}

fun filteredChats(
  searchShowingPopopxLink: State<Boolean>,
  searchChatFilteredByPopopxLink: State<Set<String>>,
  searchText: String,
  chats: List<Chat>,
  activeFilter: ActiveFilter? = null,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
): List<Chat> {
  // The official configuration conversations never enter this list, whichever branch builds it. iOS states the
  // exclusion once for the same reason: its Messages list and its search results are both produced by
  // `searchedEntries` (ChatsListView.swift:494-501), so a rule that lives in only one of the two branches would
  // leak the conversation through the other. The predicate answers false before it reads anything on desktop,
  // where no such conversation can exist. `hidden` is a parameter so the exclusion can be pinned by a test that
  // cannot mint a store-recorded id off Android.
  val visible = chats.filterNot(hidden)
  val linkChatIds = searchChatFilteredByPopopxLink.value
  return if (linkChatIds.isNotEmpty()) {
    visible.filter { it.id in linkChatIds }
  } else {
    val s = if (searchShowingPopopxLink.value) "" else searchText.trim().lowercase()
    if (s.isEmpty())
      visible.filter { chat -> chat.id == chatModel.chatId.value || (!chat.chatInfo.chatDeleted && !chat.chatInfo.contactCard && filtered(chat, activeFilter)) }
    else {
      visible.filter { chat ->
        chat.id == chatModel.chatId.value ||
          when (val cInfo = chat.chatInfo) {
            is ChatInfo.Direct -> !cInfo.contact.chatDeleted && !chat.chatInfo.contactCard && cInfo.anyNameContains(s)
            is ChatInfo.Group -> cInfo.anyNameContains(s)
            is ChatInfo.Local -> cInfo.anyNameContains(s)
            is ChatInfo.ContactRequest -> cInfo.anyNameContains(s)
            is ChatInfo.ContactConnection -> cInfo.contactConnection.localAlias.lowercase().contains(s)
            is ChatInfo.InvalidJSON -> false
          }
      }
    }
  }
}

private fun filtered(chat: Chat, activeFilter: ActiveFilter?): Boolean =
  when (activeFilter) {
    is ActiveFilter.PresetTag -> presetTagMatchesChat(activeFilter.tag, chat.chatInfo, chat.chatStats)
    is ActiveFilter.UserTag -> chat.chatInfo.chatTags?.contains(activeFilter.tag.chatTagId) ?: false
    is ActiveFilter.Unread -> chat.unreadTag
    else -> true
  }

fun presetTagMatchesChat(tag: PresetTagKind, chatInfo: ChatInfo, chatStats: Chat.ChatStats): Boolean =
  when (tag) {
    PresetTagKind.GROUP_REPORTS -> chatStats.reportsCount > 0
    PresetTagKind.FAVORITES -> chatInfo.chatSettings?.favorite == true
    PresetTagKind.CONTACTS -> when (chatInfo) {
      is ChatInfo.Direct -> !chatInfo.contact.isContactCard && !chatInfo.contact.chatDeleted
      is ChatInfo.ContactRequest -> true
      is ChatInfo.ContactConnection -> true
      is ChatInfo.Group -> chatInfo.groupInfo.businessChat?.chatType == BusinessChatType.Customer
      else -> false
    }
    PresetTagKind.GROUPS -> when (chatInfo) {
      is ChatInfo.Group -> chatInfo.groupInfo.businessChat == null && !chatInfo.groupInfo.isChannel
      else -> false
    }
    PresetTagKind.CHANNELS -> when (chatInfo) {
      is ChatInfo.Group -> chatInfo.groupInfo.isChannel
      else -> false
    }
    PresetTagKind.BUSINESS -> when (chatInfo) {
      is ChatInfo.Group -> chatInfo.groupInfo.businessChat?.chatType == BusinessChatType.Business
      else -> false
    }
    PresetTagKind.NOTES -> when (chatInfo) {
      is ChatInfo.Local -> !chatInfo.noteFolder.chatDeleted
      else -> false
    }
  }

private fun presetTagLabel(tag: PresetTagKind, active: Boolean): Triple<ImageResource, ImageResource?, StringResource> =
  when (tag) {
    PresetTagKind.GROUP_REPORTS -> Triple(if (active) MR.images.ic_flag_filled else MR.images.ic_flag, null, MR.strings.chat_list_group_reports)
    PresetTagKind.FAVORITES -> Triple(if (active) MR.images.ic_star_filled else MR.images.ic_star, null, MR.strings.chat_list_favorites)
    PresetTagKind.CONTACTS -> Triple(if (active) MR.images.ic_person_filled else MR.images.ic_person, null, MR.strings.chat_list_contacts)
    PresetTagKind.GROUPS -> Triple(if (active) MR.images.ic_group_filled else MR.images.ic_group, null, MR.strings.chat_list_groups)
    PresetTagKind.CHANNELS -> Triple(if (active) MR.images.ic_bigtop_updates_circle_filled else MR.images.ic_bigtop_updates, MR.images.ic_bigtop_updates, MR.strings.chat_list_channels)
    PresetTagKind.BUSINESS -> Triple(if (active) MR.images.ic_work_filled else MR.images.ic_work, null, MR.strings.chat_list_businesses)
    PresetTagKind.NOTES -> Triple(if (active) MR.images.ic_folder_closed_filled else MR.images.ic_folder_closed, null, MR.strings.chat_list_notes)
  }

private fun presetCanBeCollapsed(tag: PresetTagKind): Boolean = when (tag) {
  PresetTagKind.GROUP_REPORTS -> false
  else -> true
}

fun scrollToBottom(scope: CoroutineScope, listState: LazyListState) {
  scope.launch { try { listState.animateScrollToItem(0) } catch (e: Exception) { Log.e(TAG, e.stackTraceToString()) } }
}
