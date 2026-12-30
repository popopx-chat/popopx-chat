package chat.popopx.common

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import chat.popopx.common.embedded.PopopxDevicePairRequests
import chat.popopx.common.hardware.PopopxHardwarePairRequests
import chat.popopx.common.hardware.PopopxHardwareRuntime
import chat.popopx.common.hardware.rememberPopopxHardwareBle
import chat.popopx.common.views.hardware.PopopxHardwarePairingDialog
import chat.popopx.common.health.PopopxHealthBriefRequests
import chat.popopx.common.linking.PopopxLinkDeviceRequests
import chat.popopx.common.linking.PopopxPhoneSync
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxMeshBridgeProduction
import chat.popopx.common.mesh.PopopxMessageRouter
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxReverseMeshRuntime
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.views.antitheft.PopopxAppLockOverlayHost
import chat.popopx.common.views.embedded.PopopxDevicePairSheet
import chat.popopx.common.views.health.PopopxHealthImportSheet
import chat.popopx.common.views.usersettings.SetDeliveryReceiptsView
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxStoreEntitlements
import chat.popopx.common.commerce.popopxHwTestSeedCreditsIfNeeded
import chat.popopx.common.commerce.popopxInstallCommerceLedger
import chat.popopx.common.views.commerce.PopopxBadgePaywallHost
import chat.popopx.common.model.*
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.platform.*
import chat.popopx.common.ui.components.LocalPopopxToast
import chat.popopx.common.ui.components.PopopxToastController
import chat.popopx.common.ui.components.PopopxToastHost
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.CreateFirstProfile
import chat.popopx.common.views.helpers.SimpleButton
import chat.popopx.common.views.SplashView
import chat.popopx.common.views.call.*
import chat.popopx.common.views.chat.ChatView
import chat.popopx.common.views.chatlist.*
import chat.popopx.common.views.linking.PopopxLinkDeviceCard
import chat.popopx.common.views.database.DatabaseErrorView
import chat.popopx.common.views.eco.PopopxEcoHosts
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.helpers.ModalManager.Companion.fromEndToStartTransition
import chat.popopx.common.views.tabs.PopopxTabScaffold
import chat.popopx.common.views.helpers.ModalManager.Companion.fromStartToEndTransition
import chat.popopx.common.views.localauth.VerticalDivider
import chat.popopx.common.views.newchat.*
import chat.popopx.common.views.remote.DesktopSessionLockOverlay
import chat.popopx.common.views.remote.PopopxDesktopSessionLock
import chat.popopx.common.views.onboarding.*
import chat.popopx.common.views.usersettings.*
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

// Spec: spec/client/navigation.md#AppScreen
@Composable
fun AppScreen() {
  AppBarHandler.appBarMaxHeightPx = with(LocalDensity.current) { AppBarHeight.roundToPx() }
  POPOPXTheme {
    val toast = remember { PopopxToastController() }
    CompositionLocalProvider(LocalPopopxToast provides toast) {
    Surface(color = MaterialTheme.colors.background, contentColor = LocalContentColor.current) {
      // This padding applies to landscape view only taking care of navigation bar and holes in screen in status bar area
      // (because nav bar and holes located on vertical sides of screen in landscape view)
      val direction = LocalLayoutDirection.current
      val safePadding = WindowInsets.safeDrawing.asPaddingValues()
      val cutout = WindowInsets.displayCutout.asPaddingValues()
      val waterfall = WindowInsets.waterfall.asPaddingValues()
      val gestures = WindowInsets.mandatorySystemGestures.asPaddingValues()
      // Android also merges the curved-edge (waterfall) band and the system back-gesture edge into
      // the shell's horizontal padding, with a 12dp floor, so no page draws a bubble, timestamp,
      // delivery check or card border against the physical curve or inside the swipe zone. Desktop
      // passes zeroes for those bands and no floor, which is the pre-existing arithmetic verbatim.
      val horizontal = popopxSafeHorizontalInsets(
        safeStart = safePadding.calculateStartPadding(direction),
        safeEnd = safePadding.calculateEndPadding(direction),
        cutoutStart = cutout.calculateStartPadding(direction),
        cutoutEnd = cutout.calculateEndPadding(direction),
        waterfallStart = if (appPlatform.isAndroid) waterfall.calculateStartPadding(direction) else 0.dp,
        waterfallEnd = if (appPlatform.isAndroid) waterfall.calculateEndPadding(direction) else 0.dp,
        gestureStart = if (appPlatform.isAndroid) gestures.calculateStartPadding(direction) else 0.dp,
        gestureEnd = if (appPlatform.isAndroid) gestures.calculateEndPadding(direction) else 0.dp,
        floor = if (appPlatform.isAndroid) PopopxHorizontalSafetyFloor else 0.dp,
      )
      // Android consumed the merged total so pages never inset those bands a second time; desktop
      // consumes only the safe drawing amount, as it always has.
      val consumedStart = if (appPlatform.isAndroid) horizontal.start else safePadding.calculateStartPadding(direction)
      val consumedEnd = if (appPlatform.isAndroid) horizontal.end else safePadding.calculateEndPadding(direction)
      // Such a strange layout is needed because the main content should be covered by solid color in order to hide overflow
      // of some elements that may have negative offset (so, can't use Row {}).
      // To check: go to developer settings of Android, choose Display cutout -> Punch hole, and rotate the phone to landscape, open any chat
      Box {
        val fullscreenGallery = remember { chatModel.fullscreenGalleryVisible }
        Box(Modifier.padding(start = horizontal.start, end = horizontal.end).consumeWindowInsets(PaddingValues(start = consumedStart, end = consumedEnd))) {
          Box(Modifier.drawBehind {
            if (fullscreenGallery.value) {
              drawRect(Color.Black,  topLeft = Offset(-horizontal.start.toPx(), 0f), Size(size.width + horizontal.start.toPx() + horizontal.end.toPx(), size.height))
            }
          }) {
            MainScreen()
          }
        }
        PopopxToastHost(
          modifier = Modifier
            .align(Alignment.TopCenter)
            .statusBarsPadding()
            .padding(top = PopopxSpace.xs)
        )
        // Root layer order: pages/tabs and their modal stack live inside MainScreen, the anti-theft
        // shield covers all of that (and the toast), and the desktop session lock is the topmost,
        // mutually exclusive surface above both.
        if (appPlatform.isAndroid) {
          PopopxAppLockOverlayHost()
        }
        val desktopSession = chatModel.remoteCtrlSession.value
        if (desktopSession != null && PopopxDesktopSessionLock.isLocked(desktopSession)) {
          DesktopSessionLockOverlay(desktopSession, chatModel.remoteCtrlAttemptedEndpoint.value)
        }
      }
    }
    }
  }
}

// Spec: spec/client/navigation.md#MainScreen
@Composable
fun MainScreen() {
  val chatModel = ChatModel
  val hardwareBleHost = rememberPopopxHardwareBle()
  DisposableEffect(hardwareBleHost) {
    PopopxHardwareRuntime.shared.attachHost(hardwareBleHost)
    onDispose { PopopxHardwareRuntime.shared.attachHost(null) }
  }
  var showChatDatabaseError by rememberSaveable {
    mutableStateOf(chatModel.chatDbStatus.value != DBMigrationResult.OK && chatModel.chatDbStatus.value != null)
  }
  LaunchedEffect(chatModel.chatDbStatus.value) {
    showChatDatabaseError = chatModel.chatDbStatus.value != DBMigrationResult.OK && chatModel.chatDbStatus.value != null
  }
  var showAdvertiseLAAlert by remember { mutableStateOf(false) }
  LaunchedEffect(showAdvertiseLAAlert) {
    if (
      !chatModel.controller.appPrefs.laNoticeShown.get()
      && !appPrefs.performLA.get()
      && showAdvertiseLAAlert
      && chatModel.controller.appPrefs.onboardingStage.get() == OnboardingStage.OnboardingComplete
      && chatModel.chats.size > 3
      && chatModel.activeCallInvitation.value == null
    ) {
      AppLock.showLANotice(ChatModel.controller.appPrefs.laNoticeShown) }
  }
  LaunchedEffect(chatModel.showAdvertiseLAUnavailableAlert.value) {
    if (chatModel.showAdvertiseLAUnavailableAlert.value) {
      laUnavailableInstructionAlert()
    }
  }
  platform.desktopShowAppUpdateNotice()
  LaunchedEffect(Unit) { platform.androidStartupAppUpdateCheck() }
  LaunchedEffect(chatModel.clearOverlays.value) {
    if (chatModel.clearOverlays.value) {
      ModalManager.closeAllModalsEverywhere()
      chatModel.clearOverlays.value = false
    }
  }
  LaunchedEffect(Unit) {
    PopopxSharedMessageDeduplicator.shared.preload()
    PopopxMeshBridgeProduction.installProduction()
    PopopxDirectMeshIngress.shared.start()
    PopopxReverseMeshRuntime.shared.startTicker()
    runCatching { PopopxMeshKillSwitch.shared.restore() }
    PopopxMeshtasticRuntime.shared.start()
    PopopxHardwareRuntime.shared.start()
    launch {
      runCatching { PopopxHardwareRuntime.shared.restoreFriendContacts() }
    }
    launch {
      snapshotFlow {
        PopopxDirectMeshChat.networkOnline(ChatModel.networkInfo.value)
      }.distinctUntilChanged().collectLatest { online ->
        PopopxMeshtasticRuntime.shared.onNetworkSample(online)
        if (online) {
          try {
            withContext(Dispatchers.IO) {
              PopopxMessageRouter.shared.flushPendingMessagesOnNetworkRestore()
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "offline_queue_flush_failed reason=${e::class.simpleName}")
          }
        }
      }
    }
  }

  @Composable
  fun AuthView() {
    Surface(color = MaterialTheme.colors.background.copy(1f), contentColor = LocalContentColor.current) {
      Box(
        Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
      ) {
        SimpleButton(
          stringResource(MR.strings.auth_unlock),
          icon = painterResource(MR.images.ic_lock),
          click = {
            AppLock.laFailed.value = false
            AppLock.runAuthenticate()
          }
        )
      }
    }
  }

  Box {
    val unauthorized = remember { derivedStateOf { AppLock.userAuthorized.value != true } }
    val onboarding by remember { chatModel.controller.appPrefs.onboardingStage.state }
    val localUserCreated = chatModel.localUserCreated.value
    var showInitializationView by remember { mutableStateOf(false) }
    when {
      onboarding == OnboardingStage.Step1_POPOPXInfo && chatModel.migrationState.value != null -> {
        // In migration process. Nothing should interrupt it, that's why it's the first branch in when()
        if (appPlatform.isDesktop) DesktopOnboarding(onboarding, chatModel)
        else POPOPXInfo(chatModel, onboarding = true)
      }
      chatModel.dbMigrationInProgress.value -> DefaultProgressView(stringResource(MR.strings.database_migration_in_progress))
      chatModel.chatDbStatus.value == null && showInitializationView -> DefaultProgressView(stringResource(MR.strings.opening_database))
      showChatDatabaseError -> {
        // Prevent showing keyboard on Android when: passcode enabled and database password not saved
        if (!unauthorized.value && chatModel.chatDbStatus.value != null) {
          DatabaseErrorView(chatModel.chatDbStatus, chatModel.controller.appPrefs)
        }
      }
      remember { chatModel.chatDbEncrypted }.value == null || localUserCreated == null -> SplashView()
      onboarding == OnboardingStage.OnboardingComplete -> {
        Box {
          showAdvertiseLAAlert = true
          val userPickerState by rememberSaveable(stateSaver = AnimatedViewState.saver()) { mutableStateOf(MutableStateFlow(if (chatModel.desktopNoUserNoRemote()) AnimatedViewState.VISIBLE else AnimatedViewState.GONE)) }
          KeyChangeEffect(chatModel.desktopNoUserNoRemote) {
            if (chatModel.desktopNoUserNoRemote() && !ModalManager.start.hasModalsOpen()) {
              userPickerState.value = AnimatedViewState.VISIBLE
            }
          }
          if (appPlatform.isAndroid) {
            AndroidWrapInCallLayout {
              AndroidScreen(userPickerState)
            }
          } else {
            DesktopScreen(userPickerState)
          }
        }
      }
      else -> {
        if (appPlatform.isDesktop) {
          DesktopOnboarding(onboarding, chatModel)
        } else {
          AnimatedContent(targetState = onboarding,
            transitionSpec = {
              if (targetState > initialState) {
                fromEndToStartTransition()
              } else {
                fromStartToEndTransition()
              }.using(SizeTransform(clip = false))
            }
          ) { state ->
            when (state) {
              OnboardingStage.OnboardingComplete -> {}
              OnboardingStage.Step1_POPOPXInfo -> PopopxOnboardingWelcome(chatModel)
              OnboardingStage.Step2_CreateProfile -> PopopxOnboardingCreateProfile(chatModel) {}
              // D-B: the four-stage flow has no "link a mobile" step — a persisted LinkAMobile
              // stage (legacy install) resumes at the network step like any other in-progress flow.
              OnboardingStage.Step2_5_SetupDatabasePassphrase -> SetupDatabasePassphrase(chatModel)
              OnboardingStage.LinkAMobile,
              OnboardingStage.Step3_ChooseServerOperators,
              OnboardingStage.Step3_CreatePOPOPXAddress,
              OnboardingStage.Step4_SetNotificationsMode -> PopopxOnboardingNetwork(chatModel)
              OnboardingStage.Step4_NetworkCommitments -> PopopxOnboardingCommitments(chatModel)
            }
          }
        }
      }
    }
    if (appPlatform.isAndroid) {
      AndroidWrapInCallLayout {
        ModalManager.fullscreen.showInView()
      }
      SwitchingUsersView()
      // One host for every 72-hour-gate paywall request; it draws nothing until a blocked action
      // raises `PopopxMembershipGate.paywallRequested`.
      PopopxBadgePaywallHost()
    }

    if (unauthorized.value) {
      LaunchedEffect(Unit) {
        // With these constrains when user presses back button while on ChatList, activity destroys and shows auth request
        // while the screen moves to a launcher. Detect it and prevent showing the auth
        if (!(androidIsFinishingMainActivity() && chatModel.controller.appPrefs.laMode.get() == LAMode.SYSTEM)) {
          AppLock.runAuthenticate()
        }
      }
      if (chatModel.controller.appPrefs.performLA.get() && AppLock.laFailed.value) {
        AuthView()
      } else {
        SplashView(true)
        ModalManager.fullscreen.showPasscodeInView()
      }
    }
    if (!unauthorized.value || chatModel.activeCallViewIsVisible.value) {
      if (chatModel.showCallView.value) {
        if (appPlatform.isAndroid) {
          LaunchedEffect(Unit) {
            // This if prevents running the activity in the following condition:
            // - the activity already started before and was destroyed by collapsing active call (start audio call, press back button, go to a launcher)
            if (!chatModel.activeCallViewIsCollapsed.value) {
              platform.androidStartCallActivity(false)
            }
          }
        } else {
          ActiveCallView()
        }
      }
    }
    if (!unauthorized.value) {
      ModalManager.fullscreen.showOneTimePasscodeInView()
      AlertManager.privacySensitive.showInView()
      if (onboarding == OnboardingStage.OnboardingComplete) {
        LaunchedEffect(chatModel.chatRunning.value, chatModel.currentUser.value, chatModel.appOpenUrl.value) {
          val (rhId, url) = chatModel.appOpenUrl.value ?: (null to null)
          if (url != null && chatModel.chatRunning.value == true) {
            chatModel.appOpenUrl.value = null
            connectIfOpenedViaUri(rhId, url, chatModel)
          }
        }
      }
    }
    val invitation = chatModel.activeCallInvitation.value
    if (invitation != null) IncomingCallAlertView(invitation, chatModel)
    AlertManager.shared.showInView()

    // The scanner, the paste path and `popopx://link-device` VIEW intents all land on this bus;
    // one card here means a deep link opens the same authorization gate from anywhere in the app.
    PopopxLinkDeviceRequests.pending?.let { offer ->
      PopopxLinkDeviceCard(
        offer = offer,
        phoneDisplayName = chatModel.currentUser.value?.displayName,
        onDismiss = { PopopxLinkDeviceRequests.pending = null },
      )
    }
    // The PECS pairing code (`popopx://device-pair`) lands on its own bus, from the camera, the
    // clipboard or a VIEW intent alike; the authorization sheet is the only place a grant is signed.
    PopopxDevicePairRequests.pending?.let { offer ->
      PopopxDevicePairSheet(
        offer = offer,
        onDismiss = { PopopxDevicePairRequests.pending = null },
      )
    }
    // A locally-pushed health briefing (VIEW link or a health-app share) lands on the import
    // sheet; nothing is stored until the owner taps save.
    PopopxHealthBriefRequests.pending?.let { brief ->
      PopopxHealthImportSheet(
        brief = brief,
        onDismiss = { PopopxHealthBriefRequests.pending = null },
      )
    }
    PopopxHardwarePairRequests.pending?.let { uri ->
      PopopxHardwarePairingDialog(
        uri = uri,
        onDismiss = { PopopxHardwarePairRequests.pending = null },
      )
    }
    if (appPlatform.isAndroid) {
      LaunchedEffect(Unit) {
        // Reattaches the PPXSYNC1 listener for an already-linked phone; a no-op when unlinked.
        PopopxPhoneSync.resume()
        // Step 3 of the Mac's three-step gate: the held payload is released only when the
        // `Use from desktop` session connects, never at bind time.
        PopopxPhoneSync.installSessionObserver()
      }
    }

    LaunchedEffect(Unit) {
      delay(1000)
      if (chatModel.chatDbStatus.value == null) {
        showInitializationView = true
      }
    }
  }

  DisposableEffectOnRotate {
    // When using lock delay = 0 and screen rotates, the app will be locked which is not useful.
    // Let's prolong the unlocked period to 3 sec for screen rotation to take place
    if (chatModel.controller.appPrefs.laLockDelay.get() == 0) {
      AppLock.enteredBackground.value = AppLock.elapsedRealtime() + 3000
    }
  }
}

@Composable
private fun DesktopOnboarding(onboarding: OnboardingStage, chatModel: ChatModel) {
  if (onboarding == OnboardingStage.LinkAMobile) {
    LinkAMobile()
    ModalManager.fullscreen.showInView()
  } else {
    DesktopOnboardingShell(onboarding) {
      when (onboarding) {
        OnboardingStage.Step1_POPOPXInfo -> POPOPXInfo(chatModel, onboarding = true)
        OnboardingStage.Step2_CreateProfile -> CreateFirstProfile(chatModel) {}
        OnboardingStage.Step2_5_SetupDatabasePassphrase -> SetupDatabasePassphrase(chatModel)
        OnboardingStage.Step3_ChooseServerOperators,
        OnboardingStage.Step3_CreatePOPOPXAddress,
        OnboardingStage.Step4_SetNotificationsMode -> YourNetworkView(chatModel)
        OnboardingStage.Step4_NetworkCommitments -> OnboardingConditionsView(chatModel)
        else -> {}
      }
    }
  }
}

val ANDROID_CALL_TOP_PADDING = 40.dp

@Composable
fun AndroidWrapInCallLayout(content: @Composable () -> Unit) {
  val call = remember { chatModel.activeCall}.value
  val showCallArea = call != null && call.callState != CallState.WaitCapabilities && call.callState != CallState.InvitationAccepted
  Box {
    Box(Modifier.padding(top = if (showCallArea) ANDROID_CALL_TOP_PADDING else 0.dp)) {
      content()
    }
    if (call != null && showCallArea) {
      ActiveCallInteractiveArea(call)
    }
  }
}

// Spec: spec/client/navigation.md#AndroidScreen
@Composable
fun AndroidScreen(userPickerState: MutableStateFlow<AnimatedViewState>) {
  BoxWithConstraints {
    val currentChatId = remember { mutableStateOf(chatModel.chatId.value) }
    val offset = remember { Animatable(if (chatModel.chatId.value == null) 0f else maxWidth.value) }
    val cutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal).asPaddingValues()
    val direction = LocalLayoutDirection.current
    val hasCutout = cutout.calculateStartPadding(direction) + cutout.calculateEndPadding(direction) > 0.dp
    Box(
      Modifier
        // clipping only for devices with cutout currently visible on sides. It prevents showing chat list with open chat view
        // In order cases it's not needed to use clip
        .then(if (hasCutout) Modifier.clip(RectangleShape) else Modifier)
        .graphicsLayer {
          // minOf thing is needed for devices with holes in screen while the user on ChatView rotates his phone from portrait to landscape
          // because in this case (at least in emulator) maxWidth changes in two steps: big first, smaller on next frame.
          // But offset is remembered already, so this is a better way than dropping a value of offset
          translationX = -minOf(offset.value.dp, maxWidth).toPx()
        }
    ) {
      PopopxTabScaffold(userPickerState)
    }
    val scope = rememberCoroutineScope()
    val onComposed: suspend (chatId: String?) -> Unit = { chatId ->
      // coroutine, scope and join() because:
      // - it should be run from coroutine to wait until this function finishes
      // - without using scope.launch it throws CancellationException when changing user
      // - join allows to wait until completion
      scope.launch {
        offset.animateTo(
          if (chatId == null) 0f else maxWidth.value,
          chatListAnimationSpec()
        )
      }.join()
    }
    LaunchedEffect(Unit) {
      launch {
        snapshotFlow { chatModel.chatId.value }
          .distinctUntilChanged()
          .collect {
            if (it == null) onComposed(null)
            currentChatId.value = it
          }
      }
    }
    Box(Modifier
      .then(if (hasCutout) Modifier.clip(RectangleShape) else Modifier)
      .graphicsLayer { translationX = maxWidth.toPx() - minOf(offset.value.dp, maxWidth).toPx() }
    ) Box2@{
      currentChatId.value?.let {
        ChatView(chatsCtx = chatModel.chatsContext, currentChatId, onComposed = onComposed)
      }
    }
    // The wallet is owned by the commerce layer, which neither eco nor discover may import, so the seam is
    // collapsed here at the entry rather than at the site that asks for money. Without this call every
    // `pay_credits` button on Android answers LEDGER.
    LaunchedEffect(Unit) {
      popopxInstallCommerceLedger()
      popopxHwTestSeedCreditsIfNeeded()
      // The 72-hour anchor is write-once per install; a purchase the store settled while the app was
      // not running is applied here and its store transaction finished (iOS `finishOnboarding` maps
      // the same two steps onto `PopopxMembershipGate` and `recoverUnfinishedReceipts`).
      PopopxMembershipGate.shared.loadOrRecordFirstEnabledAt()
      PopopxStoreEntitlements.shared.recoverUnfinished()
      // The Play answer is cached in a volatile flag that a process restart clears; the subscription entitlement
      // row is the durable half, so seed the flag from it before the first gated action reads the gate.
      PopopxMembershipGate.shared.refreshSubscription(PopopxBadgeManager.shared.activeSubscription() != null)
    }
    // Draws nothing itself: it turns the two one-shot requests the eco module raises — a signed service page
    // and a channel-key page — into screens. See views/eco/PopopxEcoHosts.kt for why the shell owns them.
    PopopxEcoHosts()
  }
}

@Composable
fun StartPartOfScreen(userPickerState: MutableStateFlow<AnimatedViewState>, chatsTabClickSignal: Int = 0) {
  if (chatModel.setDeliveryReceipts.value) {
    CompositionLocalProvider(LocalAppBarHandler provides rememberAppBarHandler()) {
      SetDeliveryReceiptsView(chatModel)
    }
  } else {
    val stopped = chatModel.chatRunning.value == false
    if (chatModel.sharedContent.value == null) {
      CompositionLocalProvider(LocalAppBarHandler provides rememberAppBarHandler()) {
        ChatListView(chatModel, userPickerState, AppLock::setPerformLA, stopped, chatsTabClickSignal)
      }
    } else {
      // LALAL initial load of view doesn't show blur. Focusing text field shows it
      CompositionLocalProvider(LocalAppBarHandler provides rememberAppBarHandler(keyboardCoversBar = false)) {
        ShareListView(chatModel, stopped)
      }
    }
  }
}

@Composable
fun CenterPartOfScreen() {
  val currentChatId = remember { ChatModel.chatId }
  LaunchedEffect(Unit) {
    snapshotFlow { currentChatId.value }
      .distinctUntilChanged()
      .collect {
        if (it != null) {
          ModalManager.center.closeModals()
        }
      }
  }
  when (currentChatId.value) {
    null -> {
      if (rememberUpdatedState(ModalManager.center.hasModalsOpen()).value) {
        ModalManager.center.showInView()
      } else if (shouldShowOnboarding()) {
        ConnectOnboardingView()
      } else {
        Box(
          Modifier
            .fillMaxSize()
            .background(MaterialTheme.colors.background),
          contentAlignment = Alignment.Center
        ) {
          Text(stringResource(if (chatModel.desktopNoUserNoRemote) MR.strings.no_connected_mobile else MR.strings.no_selected_chat))
        }
      }
    }
    else -> {
      ChatView(chatsCtx = chatModel.chatsContext, currentChatId) {}
      ModalManager.center.showInView()
    }
  }
}

@Composable
fun EndPartOfScreen() {
  ModalManager.end.showInView()
}

// Spec: spec/client/navigation.md#DesktopScreen
@Composable
fun DesktopScreen(userPickerState: MutableStateFlow<AnimatedViewState>) {
  Box(Modifier.width(DEFAULT_START_MODAL_WIDTH * fontSizeSqrtMultiplier)) {
    StartPartOfScreen(userPickerState)
    tryOrShowError("UserPicker", error = {}) {
      UserPicker(chatModel, userPickerState, setPerformLA = AppLock::setPerformLA)
    }
  }
  Box(Modifier.widthIn(max = DEFAULT_START_MODAL_WIDTH * fontSizeSqrtMultiplier)) {
    ModalManager.start.showInView()
    SwitchingUsersView()
  }
  Row(Modifier.padding(start = DEFAULT_START_MODAL_WIDTH * fontSizeSqrtMultiplier).clipToBounds()) {
    Box(Modifier.widthIn(min = DEFAULT_MIN_CENTER_MODAL_WIDTH).weight(1f)) {
      CenterPartOfScreen()
    }
    if (ModalManager.end.hasModalsOpen()) {
      VerticalDivider()
    }
    Box(Modifier.widthIn(max = DEFAULT_END_MODAL_WIDTH * fontSizeSqrtMultiplier).clipToBounds()) {
      EndPartOfScreen()
    }
  }
  if (userPickerState.collectAsState().value.isVisible() || (ModalManager.start.hasModalsOpen && !ModalManager.center.hasModalsOpen)) {
    Box(
      Modifier
        .fillMaxSize()
        .padding(start = DEFAULT_START_MODAL_WIDTH * fontSizeSqrtMultiplier)
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {
          if (chatModel.centerPanelBackgroundClickHandler == null || chatModel.centerPanelBackgroundClickHandler?.invoke() == false) {
            ModalManager.start.closeModals()
            userPickerState.value = AnimatedViewState.HIDING
          }
        })
    )
  }
  VerticalDivider(Modifier.padding(start = DEFAULT_START_MODAL_WIDTH * fontSizeSqrtMultiplier))
  ModalManager.fullscreen.showInView()
}

private val popopxSwitchingUsersBarrierClick: () -> Unit = {}

@Composable
private fun SwitchingUsersView() {
  if (remember { chatModel.switchingUsersAndHosts }.value) {
    Box(
      Modifier.fillMaxSize().clickable(enabled = false, onClick = popopxSwitchingUsersBarrierClick),
      contentAlignment = Alignment.Center
    ) {
      ProgressIndicator()
    }
  }
}

@Composable
private fun ProgressIndicator() {
  CircularProgressIndicator(
    Modifier
      .padding(horizontal = 2.dp)
      .size(30.dp),
    color = MaterialTheme.colors.secondary,
    strokeWidth = 2.5.dp
  )
}
