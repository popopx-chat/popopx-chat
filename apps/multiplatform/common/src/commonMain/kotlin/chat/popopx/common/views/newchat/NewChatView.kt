package chat.popopx.common.views.newchat

import SectionBottomSpacer
import SectionItemView
import SectionTextFooter
import SectionView
import SectionViewWithButton
import TextIconSpaced
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.unit.sp
import chat.popopx.common.business.PopopxBusinessConnectSheet
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.embedded.PopopxDevicePairRequests
import chat.popopx.common.linking.PopopxLinkDeviceRequests
import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.model.*
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.model.ChatModel.controller
import chat.popopx.common.platform.*
import chat.popopx.common.ui.components.POPOPX_ASYNC_ACTION_TIMEOUT_MS
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.chat.item.CIFileViewScope
import chat.popopx.common.views.chat.topPaddingToContent
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.remote.ConnectDesktopView
import chat.popopx.common.views.usersettings.*
import chat.popopx.common.BuildConfigCommon
import chat.popopx.common.invite.PopopxInviteShareForm
import chat.popopx.common.invite.looksLikePopopxInviteLink
import chat.popopx.common.invite.popopxInviteLinkURI
import chat.popopx.res.*
import kotlinx.coroutines.*

enum class NewChatOption {
  INVITE, CONNECT
}

@Composable
fun ModalData.NewChatView(rh: RemoteHostInfo?, selection: NewChatOption, showQRCodeScanner: Boolean = false, onboarding: Boolean = false, close: () -> Unit, initialScanText: String? = null) {
  val selection = remember { stateGetOrPut("selection") { selection } }
  val showQRCodeScanner = remember { stateGetOrPut("showQRCodeScanner") { showQRCodeScanner } }
  val contactConnection: MutableState<PendingContactConnection?> = rememberSaveable(stateSaver = serializableSaver()) { mutableStateOf(chatModel.showingInvitation.value?.conn) }
  val connLinkInvitation by remember { derivedStateOf { chatModel.showingInvitation.value?.connLink ?: CreatedConnLink("", null) } }
  val creatingConnReq = rememberSaveable { mutableStateOf(false) }
  // The live attempt counter the silent SMP failover reports while the link is being created,
  // and the job that owns the poll so leaving the screen can abort it.
  val creatingProgress = remember { mutableStateOf<Pair<Int, Int>?>(null) }
  val createJob = remember { mutableStateOf<Job?>(null) }
  val pastedLink = rememberSaveable { mutableStateOf("") }
  // Handoff from another entry ("Use from desktop" closing itself and reopening this page): the text is
  // routed once, exactly as if it had been scanned here.
  LaunchedEffect(Unit) {
    val initial = initialScanText?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
    routePopopxText(rh?.remoteHostId, initial, showQRCodeScanner, pastedLink, close) {
      AlertManager.shared.showAlertMsg(
        title = generalGetString(MR.strings.invalid_qr_code),
        text = generalGetString(MR.strings.code_you_scanned_is_not_popopx_link_qr_code)
      )
    }
  }
  LaunchedEffect(selection.value) {
    if (
      selection.value == NewChatOption.INVITE
      && connLinkInvitation.connFullLink.isEmpty()
      && contactConnection.value == null
      && !creatingConnReq.value
    ) {
      createInvitation(rh?.remoteHostId, creatingConnReq, connLinkInvitation, contactConnection, creatingProgress, createJob)
    }
  }
  DisposableEffect(Unit) {
    onDispose {
      // Backing out of the screen is a cancellation: the poll aborts between attempts and the
      // progress state is cleared, so no dialog can fire after the user left.
      createJob.value?.cancel()
      createJob.value = null
      creatingConnReq.value = false
      creatingProgress.value = null
      /** When [AddContactLearnMore] is open, we don't need to drop [ChatModel.showingInvitation].
       * Otherwise, it will be called here AFTER [AddContactLearnMore] is launched and will clear the value too soon.
       * It will be dropped automatically when connection established or when user goes away from this screen.
       **/
      if (chatModel.showingInvitation.value != null && ModalManager.start.openModalCount() <= 1) {
        val conn = contactConnection.value
        if (chatModel.showingInvitation.value?.connChatUsed == false && conn != null) {
          AlertManager.shared.showAlertDialog(
            title = generalGetString(MR.strings.keep_unused_invitation_question),
            text = generalGetString(MR.strings.you_can_view_invitation_link_again),
            confirmText = generalGetString(MR.strings.delete_verb),
            dismissText = generalGetString(MR.strings.keep_invitation_link),
            destructive = true,
            onConfirm = {
              withBGApi {
                val chatInfo = ChatInfo.ContactConnection(conn)
                controller.deleteChat(Chat(remoteHostId = rh?.remoteHostId, chatInfo = chatInfo, chatItems = listOf()))
                if (chatModel.chatId.value == chatInfo.id) {
                  chatModel.chatId.value = null
                  ModalManager.start.closeModals()
                }
              }
            }
          )
        }
        chatModel.showingInvitation.value = null
      }
    }
  }
  val tabTitles = NewChatOption.values().map {
    when(it) {
      NewChatOption.INVITE ->
        stringResource(MR.strings.one_time_link_short)
      NewChatOption.CONNECT ->
        stringResource(MR.strings.connect_via_link)
    }
  }

  if (onboarding) {
    ColumnWithScrollBar {
      Spacer(Modifier.height(DEFAULT_PADDING))
      when (selection.value) {
        NewChatOption.INVITE -> PrepareAndInviteView(rh?.remoteHostId, contactConnection, connLinkInvitation, creatingConnReq, creatingProgress, createJob, onboarding = true)
        NewChatOption.CONNECT -> ConnectView(rh?.remoteHostId, showQRCodeScanner, pastedLink, close, onboarding = true)
      }
      SectionBottomSpacer()
    }
  } else {
    BoxWithConstraints {
      ColumnWithScrollBar {
        AppBarTitle(stringResource(MR.strings.new_chat), hostDevice(rh?.remoteHostId), bottomPadding = DEFAULT_PADDING)
        val scope = rememberCoroutineScope()
        val pagerState = rememberPagerState(
          initialPage = selection.value.ordinal,
          initialPageOffsetFraction = 0f
        ) { NewChatOption.values().size }
        KeyChangeEffect(pagerState.currentPage) {
          selection.value = NewChatOption.values()[pagerState.currentPage]
        }
        TabRow(
          selectedTabIndex = pagerState.currentPage,
          backgroundColor = Color.Transparent,
          contentColor = MaterialTheme.colors.primary,
        ) {
          tabTitles.forEachIndexed { index, it ->
            LeadingIconTab(
              selected = pagerState.currentPage == index,
              onClick = {
                scope.launch {
                  pagerState.animateScrollToPage(index)
                }
              },
              text = { Text(it, fontSize = 13.sp) },
              icon = {
                Icon(
                  if (NewChatOption.INVITE.ordinal == index) painterResource(MR.images.ic_repeat_one) else painterResource(MR.images.ic_qr_code),
                  it
                )
              },
              selectedContentColor = MaterialTheme.colors.primary,
              unselectedContentColor = MaterialTheme.colors.secondary,
            )
          }
        }

        HorizontalPager(state = pagerState, Modifier, pageNestedScrollConnection = LocalAppBarHandler.current!!.connection, verticalAlignment = Alignment.Top, userScrollEnabled = appPlatform.isAndroid) { index ->
          Column(
            Modifier
              .fillMaxWidth()
              .heightIn(min = this@BoxWithConstraints.maxHeight - 150.dp),
            verticalArrangement = if (index == NewChatOption.INVITE.ordinal && connLinkInvitation.connFullLink.isEmpty()) Arrangement.Center else Arrangement.Top
          ) {
            Spacer(Modifier.height(DEFAULT_PADDING))
            when (index) {
              NewChatOption.INVITE.ordinal -> {
                PrepareAndInviteView(rh?.remoteHostId, contactConnection, connLinkInvitation, creatingConnReq, creatingProgress, createJob)
              }
              NewChatOption.CONNECT.ordinal -> {
                ConnectView(rh?.remoteHostId, showQRCodeScanner, pastedLink, close)
              }
            }
            SectionBottomSpacer()
          }
        }
      }
    }
  }
}

@Composable
private fun PrepareAndInviteView(rhId: Long?, contactConnection: MutableState<PendingContactConnection?>, connLinkInvitation: CreatedConnLink, creatingConnReq: MutableState<Boolean>, creatingProgress: MutableState<Pair<Int, Int>?>, createJob: MutableState<Job?>, onboarding: Boolean = false) {
  if (connLinkInvitation.connFullLink.isNotEmpty()) {
    InviteView(
      rhId,
      connLinkInvitation = connLinkInvitation,
      contactConnection = contactConnection,
      onboarding = onboarding,
    )
  } else if (creatingConnReq.value) {
    CreatingLinkProgressView(creatingProgress.value)
  } else {
    RetryButton { createInvitation(rhId, creatingConnReq, connLinkInvitation, contactConnection, creatingProgress, createJob) }
  }
}

@Composable
private fun CreatingLinkProgressView(progress: Pair<Int, Int>?) {
  DefaultProgressView(
    stringResource(MR.strings.creating_link),
    detail = progress?.let { (index, total) -> stringResource(MR.strings.smp_failover_progress_format, index, total) },
  )
}

private fun updateShownConnection(conn: PendingContactConnection) {
  chatModel.showingInvitation.value = chatModel.showingInvitation.value?.copy(
    conn = conn,
    connId = conn.id,
    connLink = conn.connLinkInv ?: CreatedConnLink("", null),
    connChatUsed = true
  )
}

@Composable
private fun RetryButton(onClick: () -> Unit) {
  Column(
    Modifier.fillMaxSize(),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center
  ) {
    IconButton(onClick, Modifier.size(30.dp)) {
      Icon(painterResource(MR.images.ic_refresh), null)
    }
    Spacer(Modifier.height(DEFAULT_PADDING))
    Text(stringResource(MR.strings.retry_verb))
  }
}

@Composable
private fun ProfilePickerOption(
  title: String,
  selected: Boolean,
  disabled: Boolean,
  onSelected: () -> Unit,
  image: @Composable () -> Unit,
  onInfo: (() -> Unit)? = null,
  badge: LocalBadge? = null
) {
  Row(
    Modifier
      .fillMaxWidth()
      .sizeIn(minHeight = DEFAULT_MIN_SECTION_ITEM_HEIGHT + 8.dp)
      .clickable(enabled = !disabled, onClick = onSelected)
      .padding(horizontal = DEFAULT_PADDING, vertical = 4.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically
  ) {
    image()
    TextIconSpaced(false)
    NameWithBadge(title, badge, Modifier.align(Alignment.CenterVertically))
    if (onInfo != null) {
      Spacer(Modifier.padding(6.dp))
      Column(Modifier
        .size(48.dp)
        .clip(CircleShape)
        .clickable(
          enabled = !disabled,
          onClick = { ModalManager.start.showModal { IncognitoView() } }
        ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
      ) {
        Icon(
          painterResource(MR.images.ic_info),
          stringResource(MR.strings.incognito),
          tint = MaterialTheme.colors.primary
        )
      }
    }
    Spacer(Modifier.weight(1f))
    if (selected) {
      Icon(
        painterResource(
          MR.images.ic_check
        ),
        title,
        Modifier.size(20.dp),
        tint = MaterialTheme.colors.primary,
      )
    }
  }
  Divider(
    Modifier.padding(
      start = DEFAULT_PADDING_HALF,
      end = DEFAULT_PADDING_HALF,
    )
  )
}

@Composable
fun ActiveProfilePicker(
  search: MutableState<String>,
  contactConnection: PendingContactConnection?,
  close: () -> Unit,
  rhId: Long?,
  showIncognito: Boolean = true
) {
  val switchingProfile = remember { mutableStateOf(false) }
  val incognito = remember {
    chatModel.showingInvitation.value?.conn?.incognito ?: controller.appPrefs.incognito.get()
  }
  val selectedProfile by remember { chatModel.currentUser }
  val searchTextOrPassword = rememberSaveable { search }
  // Intentionally don't use derivedStateOf in order to NOT change an order after user was selected
  val filteredProfiles = remember(searchTextOrPassword.value) {
    filteredProfiles(chatModel.users.map { it.user }.sortedBy { !it.activeUser }, searchTextOrPassword.value)
  }

  var progressByTimeout by rememberSaveable { mutableStateOf(false) }

  LaunchedEffect(switchingProfile.value) {
    progressByTimeout = if (switchingProfile.value) {
      delay(500)
      switchingProfile.value
    } else {
      false
    }
  }

  @Composable
  fun ProfilePickerUserOption(user: User) {
    val selected = selectedProfile?.userId == user.userId && !incognito

    ProfilePickerOption(
      title = user.chatViewName,
      disabled = switchingProfile.value || selected,
      selected = selected,
      onSelected = {
        switchingProfile.value = true
        withApi {
          try {
            appPreferences.incognito.set(false)
            var updatedConn: PendingContactConnection? = null;

            if (contactConnection != null) {
              updatedConn = controller.apiChangeConnectionUser(rhId, contactConnection.pccConnId, user.userId)
              if (updatedConn != null) {
                withContext(Dispatchers.Main) {
                  chatModel.chatsContext.updateContactConnection(rhId, updatedConn)
                  updateShownConnection(updatedConn)
                }
              }
            }

            if ((contactConnection != null && updatedConn != null) || contactConnection == null) {
              controller.changeActiveUser_(
                rhId = user.remoteHostId,
                toUserId = user.userId,
                viewPwd = if (user.hidden) searchTextOrPassword.value else null
              )

              if (chatModel.currentUser.value?.userId != user.userId) {
                AlertManager.shared.showAlertMsg(generalGetString(
                  MR.strings.switching_profile_error_title),
                  String.format(generalGetString(MR.strings.switching_profile_error_message), user.chatViewName)
                )
              }
            }

            if (updatedConn != null) {
              withContext(Dispatchers.Main) {
                chatModel.chatsContext.updateContactConnection(user.remoteHostId, updatedConn)
              }
            }

            close()
          } finally {
            switchingProfile.value = false
          }
        }
      },
        image = { ProfileImage(size = 42.dp, image = user.image) },
        badge = user.profile.localBadge
    )
  }

  @Composable
  fun IncognitoUserOption() {
    ProfilePickerOption(
      disabled = switchingProfile.value,
      title = stringResource(MR.strings.incognito),
      selected = incognito,
      onSelected = {
        if (incognito || switchingProfile.value || contactConnection == null) return@ProfilePickerOption

        switchingProfile.value = true
        withApi {
          try {
            appPreferences.incognito.set(true)
            val conn = controller.apiSetConnectionIncognito(rhId, contactConnection.pccConnId, true)
            if (conn != null) {
              withContext(Dispatchers.Main) {
                chatModel.chatsContext.updateContactConnection(rhId, conn)
                updateShownConnection(conn)
              }
              close()
            }
          } finally {
            switchingProfile.value = false
          }
        }
      },
      image = {
        IncognitoOptionImage()
      },
      onInfo = { ModalManager.start.showModal { IncognitoView() } },
    )
  }

  BoxWithConstraints {
    Column(
      Modifier
        .fillMaxSize()
        .alpha(if (progressByTimeout) 0.6f else 1f)
    ) {
      LazyColumnWithScrollBar(Modifier.padding(top = topPaddingToContent(false)), userScrollEnabled = !switchingProfile.value) {
        item {
          val oneHandUI = remember { appPrefs.oneHandUI.state }
          if (oneHandUI.value) {
            Spacer(Modifier.padding(top = DEFAULT_PADDING + 5.dp))
          }
          AppBarTitle(stringResource(MR.strings.select_chat_profile), hostDevice(rhId), bottomPadding = DEFAULT_PADDING)
        }
        val activeProfile = filteredProfiles.firstOrNull { it.activeUser }

        if (activeProfile != null) {
          val otherProfiles =
            filteredProfiles
              .filter { it.userId != activeProfile.userId }
              .sortedByDescending { it.activeOrder }
          item {
            when {
              !showIncognito ->
                ProfilePickerUserOption(activeProfile)
              incognito -> {
                IncognitoUserOption()
                ProfilePickerUserOption(activeProfile)
              }
              else -> {
                ProfilePickerUserOption(activeProfile)
                IncognitoUserOption()
              }
            }
          }

          itemsIndexed(otherProfiles) { _, p ->
            ProfilePickerUserOption(p)
          }
        } else {
          if (showIncognito) {
            item {
              IncognitoUserOption()
            }
          }
          itemsIndexed(filteredProfiles) { _, p ->
            ProfilePickerUserOption(p)
          }
        }
        item {
          Spacer(Modifier.imePadding().padding(bottom = DEFAULT_BOTTOM_PADDING))
        }
      }
    }
    if (progressByTimeout) {
      DefaultProgressView("")
    }
  }
}

@Composable
private fun InviteView(rhId: Long?, connLinkInvitation: CreatedConnLink, contactConnection: MutableState<PendingContactConnection?>, onboarding: Boolean = false) {
  val showShortLink = remember { mutableStateOf(true) }
  // The single form this screen prints, encodes as a QR and shares. Computed per composition and cheap
  // to compute: the seal behind it is memoised by address, so text, code and share sheet carry one link.
  val shareForm = PopopxInviteShareForm.make(connLinkInvitation, showShortLink.value)

  if (BuildConfigCommon.POPOPX_ASSETS) {
    Image(
      painterResource(if (isInDarkTheme()) {
        if (onboarding) MR.images.one_time_link_light else MR.images.one_time_link_small_light
      } else {
        if (onboarding) MR.images.one_time_link else MR.images.one_time_link_small
      }),
      contentDescription = null,
      contentScale = ContentScale.Fit,
      modifier = Modifier.fillMaxWidth()
    )
  } else {
    Spacer(Modifier.height(10.dp))
  }

  if (onboarding) {
    Text(
      stringResource(MR.strings.onboarding_send_1_time_link),
      Modifier.fillMaxWidth().padding(horizontal = DEFAULT_PADDING, vertical = DEFAULT_PADDING_HALF),
      style = MaterialTheme.typography.body1
    )
    LinkTextView(shareForm.display, true)
    PopopxOriginalLinkFold(shareForm)
    Text(
      stringResource(MR.strings.onboarding_or_show_qr_code),
      Modifier.fillMaxWidth().padding(horizontal = DEFAULT_PADDING, vertical = DEFAULT_PADDING_HALF),
      style = MaterialTheme.typography.body1
    )
    POPOPXCreatedLinkQRCode(connLinkInvitation, short = showShortLink.value, encodedURI = shareForm.display, onShare = { chatModel.markShowingInvitationUsed() })
  } else {
    SectionView(stringResource(MR.strings.share_this_1_time_link), headerBottomPadding = 5.dp) {
      LinkTextView(shareForm.display, true)
      PopopxOriginalLinkFold(shareForm)
    }

    Spacer(Modifier.height(DEFAULT_PADDING))

    SectionViewWithButton(
      stringResource(MR.strings.or_show_this_qr_code).uppercase(),
      titleButton = if (connLinkInvitation.connShortLink != null) {{ ToggleShortLinkButton(showShortLink) }} else null
    ) {
      // The link row above already carries the copy/share pair, so the plate prints the link and the
      // code only; showing the two actions a second time inside the same screen would be noise.
      PopopxQRPlate(shareForm.display, withActions = false)
      // The same invitation as the full-screen pass card iOS shows from its add-friend page
      // (PopopxQRCardSheet). The inline plate stays: it is the quick view, the card is the surface you
      // hold up to a camera.
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        SimpleButton(
          stringResource(MR.strings.qr_card_show_action),
          icon = painterResource(MR.images.ic_qr_code),
          click = {
            showPopopxQRCardSheet(
              shareForm.display,
              chatModel.currentUser.value?.displayName?.takeIf { it.isNotBlank() }
                ?: generalGetString(MR.strings.profile_qr_identity_fallback),
              shareForm.original.takeIf { shareForm.isSealed }
            )
          }
        )
      }
    }
  }

  if (!onboarding) {
  Spacer(Modifier.height(DEFAULT_PADDING))
  val incognito by remember(chatModel.showingInvitation.value?.conn?.incognito, controller.appPrefs.incognito.get()) {
    derivedStateOf {
      chatModel.showingInvitation.value?.conn?.incognito ?: controller.appPrefs.incognito.get()
    }
  }
  val currentUser = remember { chatModel.currentUser }.value

  if (currentUser != null) {
    SectionView(stringResource(MR.strings.new_chat_share_profile), headerBottomPadding = 5.dp) {
      SectionItemView(
        padding = PaddingValues(
          top = 0.dp,
          bottom = 0.dp,
          start = 16.dp,
          end = 16.dp
        ),
        click = {
          ModalManager.start.showCustomModal(keyboardCoversBar = false) { close ->
            val search = rememberSaveable { mutableStateOf("") }
            ModalView(
              { close() },
              showSearch = true,
              searchAlwaysVisible = true,
              onSearchValueChanged = { search.value = it },
              content = {
                ActiveProfilePicker(
                  search = search,
                  close = close,
                  rhId = rhId,
                  contactConnection = contactConnection.value
                )
              })
          }
        }
      ) {
        if (incognito) {
          Spacer(Modifier.width(8.dp))
          Icon(
            painterResource(MR.images.ic_theater_comedy_filled),
            contentDescription = stringResource(MR.strings.incognito),
            tint = Indigo,
            modifier = Modifier.size(32.dp)
          )
          Spacer(Modifier.width(2.dp))
        } else {
          ProfileImage(size = 42.dp, image = currentUser.image)
        }
        TextIconSpaced(false)
        Text(
          text = if (incognito) stringResource(MR.strings.incognito) else currentUser.chatViewName,
          color = MaterialTheme.colors.onBackground
        )
        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
          AutoMirroredIcon(
            painter = painterResource(MR.images.ic_arrow_forward_ios),
            contentDescription = stringResource(MR.strings.new_chat_share_profile),
            tint = MaterialTheme.colors.secondary,
          )
        }
      }
    }
    if (incognito) {
      SectionTextFooter(generalGetString(MR.strings.connect__a_new_random_profile_will_be_shared))
    }
  }
  }
}

@Composable
fun ToggleShortLinkButton(short: MutableState<Boolean>) {
  if (appPrefs.developerTools.state.value) {
    Text(
      stringResource(if (short.value) MR.strings.full_link_button_text else MR.strings.short_link_button_text),
      modifier = Modifier.clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null
      ) { short.value = !short.value },
      style = MaterialTheme.typography.body2, fontSize = 14.sp, color = MaterialTheme.colors.primary
    )
  }
}

@Composable
fun IncognitoOptionImage() {
  Spacer(Modifier.width(8.dp))
  Icon(
    painterResource(MR.images.ic_theater_comedy_filled),
    contentDescription = stringResource(MR.strings.incognito),
    Modifier.size(32.dp),
    tint = Indigo,
  )
  Spacer(Modifier.width(2.dp))
}

@Composable
fun AddContactLearnMoreButton() {
  IconButton(
    {
      ModalManager.start.showModalCloseable { close ->
        AddContactLearnMore(close)
      }
    }
  ) {
    Icon(
      painterResource(MR.images.ic_info),
      stringResource(MR.strings.learn_more),
      tint = MaterialTheme.colors.primary
    )
  }
}

@Composable
private fun ConnectView(rhId: Long?, showQRCodeScanner: MutableState<Boolean>, pastedLink: MutableState<String>, close: () -> Unit, onboarding: Boolean = false) {
  DisposableEffect(Unit) {
    onDispose {
      connectProgressManager.cancelConnectProgress()
    }
  }
  // The scan row, the paste row and an initial text handed over by another entry share one router
  // call: the classifier decides the route, this function executes it. A `popopx://link-device` or
  // PECS code lands on its global confirmation bus (rendered from App()), `xrcp:/…` opens the desktop
  // pairing page, and only a chat link or a direct contact name is handed to the connection funnel.

  if (BuildConfigCommon.POPOPX_ASSETS) {
    Image(
      painterResource(if (isInDarkTheme()) {
        if (onboarding) MR.images.connect_via_link_light else MR.images.connect_via_link_small_light
      } else {
        if (onboarding) MR.images.connect_via_link else MR.images.connect_via_link_small
      }),
      contentDescription = null,
      contentScale = ContentScale.Fit,
      modifier = Modifier.fillMaxWidth()
    )
  }

  SectionView(stringResource(MR.strings.paste_the_link_you_received), headerBottomPadding = 5.dp) {
    PasteLinkView(rhId, pastedLink, showQRCodeScanner, close)
  }

  if (appPlatform.isAndroid) {
    Spacer(Modifier.height(10.dp))

    SectionView(stringResource(MR.strings.or_scan_qr_code), headerBottomPadding = 5.dp) {
      QRCodeScanner(showQRCodeScanner) { text ->
        routePopopxText(rhId, text, showQRCodeScanner, pastedLink, close) {
          AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.invalid_qr_code),
            text = generalGetString(MR.strings.code_you_scanned_is_not_popopx_link_qr_code)
          )
        }
      }
    }
  }
}

@Composable
private fun PasteLinkView(rhId: Long?, pastedLink: MutableState<String>, showQRCodeScanner: MutableState<Boolean>, close: () -> Unit) {
  if (pastedLink.value.isEmpty()) {
    val clipboard = LocalClipboardManager.current
    SectionItemView({
      val str = clipboard.getText()?.text ?: return@SectionItemView
      routePopopxText(rhId, str, showQRCodeScanner, pastedLink, close) {
        AlertManager.shared.showAlertMsg(
          title = generalGetString(MR.strings.invalid_contact_link),
          text = generalGetString(MR.strings.the_text_you_pasted_is_not_a_link)
        )
      }
    }) {
      Box(Modifier.weight(1f)) {
        Text(stringResource(MR.strings.tap_to_paste_link), color = MaterialTheme.colors.primary)
      }
      if (connectProgressManager.showConnectProgress != null) {
        CIFileViewScope.progressIndicator(sizeMultiplier = 0.6f)
      }
    }
  } else {
    Row(
      Modifier.padding(end = DEFAULT_PADDING),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Box(Modifier.weight(1f)) {
        LinkTextView(pastedLink.value, false)
      }
      if (connectProgressManager.showConnectProgress != null) {
        CIFileViewScope.progressIndicator(sizeMultiplier = 0.6f)
      }
    }
  }
}

@Composable
fun LinkTextView(link: String, share: Boolean) {
  val clipboard = LocalClipboardManager.current
  Row(Modifier.fillMaxWidth().heightIn(min = DEFAULT_MIN_SECTION_ITEM_HEIGHT).padding(horizontal = DEFAULT_PADDING), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.weight(1f).clickable {
      chatModel.markShowingInvitationUsed()
      clipboard.shareText(popopxInviteShareText(link))
    }) {
      BasicTextField(
        value = link,
        onValueChange = {  },
        enabled = false,
        textStyle = TextStyle(fontSize = 16.sp, color = MaterialTheme.colors.onBackground, textDirection = TextDirection.Ltr),
        singleLine = true,
        decorationBox = @Composable { innerTextField ->
          TextFieldDefaults.TextFieldDecorationBox(
            value = link,
            innerTextField = innerTextField,
            contentPadding = PaddingValues(),
            label = null,
            visualTransformation = VisualTransformation.None,
            leadingIcon = null,
            trailingIcon = null,
            singleLine = true,
            enabled = false,
            isError = false,
            interactionSource = remember { MutableInteractionSource() },
            colors = TextFieldDefaults.textFieldColors(backgroundColor = Color.Unspecified)
          )
        })
    }
    // Element Text() can add ellipsis (...) in random place of the string, sometimes even after half of width of a screen.
    // So using BasicTextField + manual ...
    Text("…", fontSize = 16.sp)
    if (share) {
      Spacer(Modifier.width(DEFAULT_PADDING))
      IconButton({
        chatModel.markShowingInvitationUsed()
        clipboard.setText(AnnotatedString(link))
      }, Modifier.size(20.dp)) {
        Icon(painterResource(MR.images.ic_content_copy), null, tint = MaterialTheme.colors.primary)
      }
      Spacer(Modifier.width(DEFAULT_PADDING))
      IconButton({
        chatModel.markShowingInvitationUsed()
        clipboard.shareText(popopxInviteShareText(link))
      }, Modifier.size(20.dp)) {
        Icon(painterResource(MR.images.ic_share_filled), null, tint = MaterialTheme.colors.primary)
      }
    }
  }
}

/** The "show the original server link" fold: the plain address, host included, behind an opt-in.
 *
 * It renders only for a link that was actually sealed, so an address the codec refuses leaves the
 * screen exactly as it was; every form a core hands out - full and short alike - is sealed, so both
 * get the fold. Revealing the original is opt-in because some users
 * verify a link by its host, and because a recipient on a build without this codec needs the plain form.
 * The copy names it an "original server link" and never an encrypted one: v1 hides the host from
 * previews, screenshots and forwards, it does not protect the invitation from someone who reads it.
 */
@Composable
fun PopopxOriginalLinkFold(form: PopopxInviteShareForm) {
  if (!form.isSealed) return
  val showingOriginal = remember { mutableStateOf(false) }
  Column(Modifier.fillMaxWidth()) {
    Row(
      Modifier
        .fillMaxWidth()
        .clickable { showingOriginal.value = !showingOriginal.value }
        .padding(horizontal = DEFAULT_PADDING, vertical = DEFAULT_PADDING_HALF),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(
        stringResource(if (showingOriginal.value) MR.strings.invite_hide_original_link else MR.strings.invite_show_original_link),
        style = MaterialTheme.typography.body2,
        fontSize = 14.sp,
        color = MaterialTheme.colors.secondary
      )
      Spacer(Modifier.width(4.dp))
      Icon(
        painterResource(if (showingOriginal.value) MR.images.ic_chevron_up else MR.images.ic_chevron_down),
        null,
        tint = MaterialTheme.colors.secondary,
        modifier = Modifier.size(16.dp)
      )
    }
    if (showingOriginal.value) {
      LinkTextView(form.original, true)
      Text(
        stringResource(MR.strings.invite_original_link_note),
        Modifier
          .fillMaxWidth()
          .padding(horizontal = DEFAULT_PADDING, vertical = DEFAULT_PADDING_HALF),
        style = MaterialTheme.typography.body2,
        fontSize = 12.sp,
        color = MaterialTheme.colors.secondary
      )
    }
  }
}

private fun filteredProfiles(users: List<User>, searchTextOrPassword: String): List<User> {
  val s = searchTextOrPassword.trim()
  val lower = s.lowercase()
  return users.filter { u ->
    if ((u.activeUser || !u.hidden) && (s == "" || u.anyNameContains(lower))) {
      true
    } else {
      correctPassword(u, s)
    }
  }
}

private fun routePopopxText(
  rhId: Long?,
  raw: String,
  showQRCodeScanner: MutableState<Boolean>,
  pastedLink: MutableState<String>,
  close: () -> Unit,
  showInvalidAlert: () -> Unit,
): Boolean =
  when (val payload = PopopxScanRouter.classify(raw)) {
    is PopopxScannedPayload.RemoteCtrl -> {
      // A desktop pairing invitation: the desktop page verifies it and owns its error dialogs.
      showQRCodeScanner.value = false
      ModalManager.start.showCustomModal { closeDesktop ->
        ConnectDesktopView(
          close = closeDesktop,
          initialAddress = payload.text,
          onScannedNonDesktopPayload = { p ->
            // Reverse fusion, the UserPicker pattern: the desktop page hands every code it does
            // not own back here. Close it and this scan page first, then route the payload as if
            // it had been scanned on the generic page — never as a desktop address.
            closeDesktop()
            close()
            routePopopxText(rhId, p.text, showQRCodeScanner, pastedLink, close, showInvalidAlert)
          }
        )
      }
      true
    }
    is PopopxScannedPayload.DeviceLink -> {
      showQRCodeScanner.value = false
      PopopxLinkDeviceRequests.pending = payload.offer
      true
    }
    is PopopxScannedPayload.PecsPairing -> {
      showQRCodeScanner.value = false
      PopopxDevicePairRequests.pending = payload.offer
      true
    }
    is PopopxScannedPayload.HealthSync -> {
      // A hand-scanned sync code is the same user-triggered read as the launcher shortcut; the
      // platform answers false (and says why) when this host has no Health Connect.
      showQRCodeScanner.value = false
      platform.androidPopopxRequestHealthSync()
      true
    }
    is PopopxScannedPayload.BusinessLink -> {
      // A merchant join link opens the verification sheet; nothing touches the network until the
      // user presses Connect, and nothing persists until they confirm the signed identity card.
      showQRCodeScanner.value = false
      ModalManager.start.showCustomModal { closeBusiness ->
        PopopxBusinessConnectSheet(payload.link, closeBusiness)
      }
      true
    }
    is PopopxScannedPayload.ChatLink, is PopopxScannedPayload.ContactName -> {
      pastedLink.value = payload.text
      showQRCodeScanner.value = false
      withBGApi { connect(rhId, payload.text, close) { pastedLink.value = "" } }
      true
    }
    PopopxScannedPayload.Invalid -> {
      showInvalidAlert()
      false
    }
  }

private suspend fun connect(rhId: Long?, link: String, close: () -> Unit, cleanup: (() -> Unit)? = null): Boolean =
  planAndConnect(
    rhId,
    link,
    close = close,
    cleanup = cleanup
  ).await()

private fun createInvitation(
  rhId: Long?,
  creatingConnReq: MutableState<Boolean>,
  connLinkInvitation: CreatedConnLink,
  contactConnection: MutableState<PendingContactConnection?>,
  creatingProgress: MutableState<Pair<Int, Int>?>,
  createJob: MutableState<Job?>,
) {
  if (connLinkInvitation.connFullLink.isNotEmpty() || contactConnection.value != null || creatingConnReq.value) return
  creatingConnReq.value = true
  creatingProgress.value = null
  createJob.value = withBGApi {
    try {
      // The 15 s ceiling releases the create button even when the request never answers,
      // the same fallback as the iOS `PopopxAsyncActionGate`. The silent failover reports each
      // attempt as it starts; the counter is cleared the moment the call answers, and the
      // screen's dispose cancels the job so leaving is a cancellation, not a background poll.
      val outcome = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
        controller.apiAddContact(
          rhId,
          incognito = controller.appPrefs.incognito.get(),
          onProgress = { index, total -> creatingProgress.value = index to total },
        )
      }
      creatingProgress.value = null
      if (outcome == null) {
        creatingConnReq.value = false
        return@withBGApi
      }
      val (r, alert) = outcome
      if (r != null) {
        withContext(Dispatchers.Main) {
          chatModel.chatsContext.updateContactConnection(rhId, r.second)
          chatModel.showingInvitation.value = ShowingInvitation(connId = r.second.id, connLink = r.first, connChatUsed = false, conn = r.second)
          contactConnection.value = r.second
        }
      } else {
        creatingConnReq.value = false
        if (alert != null) {
          alert()
        }
      }
    } catch (e: Throwable) {
      creatingConnReq.value = false
      throw e
    } finally {
      creatingProgress.value = null
      createJob.value = null
    }
  }
}

sealed class ConnectTarget {
  class Link(val text: String, val linkType: PopopxLinkType, val linkText: String) : ConnectTarget()
  class Name(val text: String, val nameInfo: PopopxNameInfo) : ConnectTarget()
}

fun strConnectTarget(str: String): ConnectTarget? {
  // Classified from the address the envelope carries, but handed back as the string the user received:
  // a screen that shows what was pasted keeps showing the sealed form, and planAndConnect opens the
  // envelope again at the single funnel, which is where pasted, scanned and tapped links meet.
  if (!looksLikePopopxInviteLink(str)) return markdownConnectTarget(str)
  val opened = popopxInviteLinkURI(str) ?: return null
  val target = markdownConnectTarget(opened) as? ConnectTarget.Link ?: return null
  return ConnectTarget.Link(str, target.linkType, target.linkText)
}

private fun markdownConnectTarget(str: String): ConnectTarget? {
  val parsedMd = parseToMarkdown(str) ?: return null
  val links = parsedMd.filter { it.format?.isPopopxLink ?: false }
  if (links.size == 1) {
    val fmt = links[0].format as Format.PopopxLink
    val text = if (fmt.showText != null) fmt.popopxUri else links[0].text
    return ConnectTarget.Link(text, fmt.linkType, fmt.popopxLinkText)
  }
  if (links.isEmpty()) {
    val nameFt = parsedMd.firstOrNull { it.format is Format.PopopxName }
    val nameInfo = (nameFt?.format as? Format.PopopxName)?.nameInfo
    if (nameFt != null && nameInfo != null) return ConnectTarget.Name(nameFt.text, nameInfo)
  }
  return null
}

@Composable
fun IncognitoToggle(
  incognitoPref: SharedPreference<Boolean>,
  incognito: MutableState<Boolean>,
  onClickInfo: () -> Unit
) {
  SettingsActionItemWithContent(
    icon = if (incognito.value) painterResource(MR.images.ic_theater_comedy_filled) else painterResource(MR.images.ic_theater_comedy),
    text = null,
    click = onClickInfo,
    iconColor = if (incognito.value) Indigo else MaterialTheme.colors.secondary,
    extraPadding = false
  ) {
    SharedPreferenceToggleWithIcon(
      stringResource(MR.strings.incognito),
      painterResource(MR.images.ic_info),
      stopped = false,
      onClickInfo = onClickInfo,
      preference = incognitoPref,
      preferenceState = incognito
    )
  }
}

fun sharedProfileInfo(
  chatModel: ChatModel,
  incognito: Boolean
): String {
  val name = chatModel.currentUser.value?.displayName ?: ""
  return if (incognito) {
    generalGetString(MR.strings.connect__a_new_random_profile_will_be_shared)
  } else {
    String.format(generalGetString(MR.strings.connect__your_profile_will_be_shared), name)
  }
}
