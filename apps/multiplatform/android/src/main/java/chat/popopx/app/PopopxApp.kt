package com.popopxchat.popopx

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.ComponentCallbacks2
import chat.popopx.common.platform.Log
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.content.pm.ActivityInfo
import android.os.*
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.ViewCompat
import androidx.lifecycle.*
import androidx.work.*
import com.popopxchat.popopx.MainActivity.Companion.OLD_ANDROID_UI_FLAGS
import com.popopxchat.popopx.model.NtfManager
import com.popopxchat.popopx.model.NtfManager.AcceptCallAction
import com.popopxchat.popopx.views.call.CallActivity
import chat.popopx.common.helpers.*
import chat.popopx.common.cfgsec.PopopxServerConfigForeground
import chat.popopx.common.cfgsec.PopopxServerConfigSignalHandler
import chat.popopx.common.media.PopopxIncomingFileUnpacker
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.mesh.PopopxBlePowerMode
import chat.popopx.meshtastic.installMeshtasticAndroidContext
import chat.popopx.common.memory.PopopxBackgroundMemoryManager
import chat.popopx.common.memory.PopopxInactiveUiCacheRegistry
import chat.popopx.common.views.helpers.WallpaperType
import chat.popopx.common.commerce.popopxInstallCommerceLedger
import chat.popopx.common.antitheft.PopopxAntiTheftEngines
import chat.popopx.common.secure.PopopxCameraGuardAndroid
import chat.popopx.common.copilot.installPopopxEcoCopilot
import chat.popopx.common.copilot.popopxEcoEnteredBackground
import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.model.*
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.platform.*
import chat.popopx.common.ui.theme.*
import chat.popopx.common.commerce.PopopxBillingChannel
import chat.popopx.common.commerce.PopopxBillingProduct
import chat.popopx.common.commerce.PopopxBillingRestoreResult
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.views.badges.BadgeProduct
import chat.popopx.common.views.badges.BadgePurchaseOutcome
import chat.popopx.common.views.badges.BadgeStore
import chat.popopx.common.views.badges.BadgeStoreProductId
import chat.popopx.common.views.badges.BadgeStoreReceipt
import chat.popopx.common.views.call.*
import chat.popopx.common.views.schedule.installPopopxScheduleCalendar
import chat.popopx.common.views.database.deleteOldChatArchive
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.onboarding.OnboardingStage
import com.jakewharton.processphoenix.ProcessPhoenix
import kotlinx.coroutines.*
import java.io.*
import java.util.*
import java.util.concurrent.TimeUnit

const val TAG = "POPOPX"

class PopopxApp: Application(), LifecycleEventObserver {
  val chatModel: ChatModel
    get() = chatController.chatModel

  val chatController: ChatController = ChatController

  private val screenReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      when (intent?.action) {
        Intent.ACTION_SCREEN_OFF -> PopopxBlePowerMode.setScreenOffMode(true)
        Intent.ACTION_SCREEN_ON -> PopopxBlePowerMode.setScreenOffMode(false)
      }
    }
  }

  override fun onCreate() {
    super.onCreate()
    AppContextProvider.initialize(this)
    if (ProcessPhoenix.isPhoenixProcess(this)) {
      return
    } else {
      registerGlobalErrorHandler()
      Handler(Looper.getMainLooper()).post {
        while (true) {
          try {
            Looper.loop()
          } catch (e: Throwable) {
            if (e is UnsatisfiedLinkError || e.message?.startsWith("Unable to start activity") == true) {
              Process.killProcess(Process.myPid())
              break
            } else {
              // Send it to our exception handled because it will not get the exception otherwise
              Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(Looper.getMainLooper().thread, e)
            }
          }
        }
      }
    }
    context = this
    installMeshtasticAndroidContext(this)
    initHaskell(packageName)
    initMultiplatform()
    reconfigureBroadcastReceivers()
    runMigrations()
    tmpDir.deleteRecursively()
    tmpDir.mkdir()
    // Load the durable cross-channel ledger before the SMP receiver or mesh ingress can start.
    PopopxSharedMessageDeduplicator.shared.preload()
    deleteOldChatArchive()

    // Present screen for continue migration if it wasn't finished yet
    if (chatModel.migrationState.value != null) {
      // It's important, otherwise, user may be locked in undefined state
      appPrefs.onboardingStage.set(OnboardingStage.Step1_POPOPXInfo)
    } else if (DatabaseUtils.ksAppPassword.get() == null || DatabaseUtils.ksSelfDestructPassword.get() == null) {
      initChatControllerOnStart()
    }
    // The on-device copilot reaches CalendarContract through the same kind of install seam the commerce
    // ledger uses: commonMain holds the UI and the turn machine, and this is where the Android calendar
    // and its runtime-permission prompt are handed to it. See PopopxEcoGlue.android.kt.
    installPopopxEcoCopilot(this)
    // The schedule cards and the composer reach the same calendar through their own seam; installed
    // beside the copilot so a permission grant observed here is the grant those surfaces use.
    installPopopxScheduleCalendar(this)
    // Sensors + warning haptic for the anti-theft guards, installed before any UI exists so a feature
    // switched on in an earlier session resumes listening from the first frame (the call re-applies the
    // persisted switches; without it a lock-enabled install would stay inert until the settings page runs).
    PopopxAntiTheftEngines.install(this)
    // The front-camera watch behind the secure viewer's interrupt overlay (second face / viewer left /
    // lens glare). The seam is installed here and started only by an open security window.
    PopopxCameraGuardAndroid.install(this)
    PopopxInactiveUiCacheRegistry.register { WallpaperType.cachedImages.clear() }
    val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
    PopopxBlePowerMode.setScreenOffMode(powerManager?.isInteractive == false)
    ContextCompat.registerReceiver(
      this,
      screenReceiver,
      IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_SCREEN_ON)
      },
      ContextCompat.RECEIVER_NOT_EXPORTED,
    )
    ProcessLifecycleOwner.get().lifecycle.addObserver(this@PopopxApp)
    PopopxMeshKeepAliveService.onAppStart(this)
  }

  override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
    Log.d(TAG, "onStateChanged: $event")
    withLongRunningApi {
      when (event) {
        Lifecycle.Event.ON_START -> {
          isAppOnForeground = true
          PopopxBlePowerMode.setBackgroundMode(false)
          PopopxBackgroundMemoryManager.onEnterForeground()
          // A model released during the background grace window reloads on the next completion;
          // this cancels the pending 30-second timer so a quick switch away and back stays warm.
          PopopxAIRuntime.onAppForegrounded()
          // The cluster handler's own copy of the same fact: a probe window that expires while the app is not
          // visible leaves the staged frame alone rather than judging it, and that test has to read this process.
          PopopxServerConfigForeground.active = true
          if (chatModel.chatRunning.value == true) {
            withContext(Dispatchers.Main) {
              kotlin.runCatching {
                val currentUserId = chatModel.currentUser.value?.userId
                val chats = ArrayList(chatController.apiGetChats(chatModel.remoteHostId()))
                /** Active user can be changed in background while [ChatController.apiGetChats] is executing */
                if (chatModel.currentUser.value?.userId == currentUserId) {
                  val currentChatId = chatModel.chatId.value
                  val oldStats = if (currentChatId != null) chatModel.getChat(currentChatId)?.chatStats else null
                  if (oldStats != null) {
                    val indexOfCurrentChat = chats.indexOfFirst { it.id == currentChatId }
                    /** Pass old chatStats because unreadCounter can be changed already while [ChatController.apiGetChats] is executing */
                    if (indexOfCurrentChat >= 0) chats[indexOfCurrentChat] = chats[indexOfCurrentChat].copy(chatStats = oldStats)
                  }
                  chatModel.chatsContext.updateChats(chats)
                }
              }.onFailure { Log.e(TAG, it.stackTraceToString()) }
            }
            BadgeStore.presentUnfinished()
          }
        }
        Lifecycle.Event.ON_RESUME -> {
          isAppOnForeground = true
          PopopxBlePowerMode.setBackgroundMode(false)
          PopopxBackgroundMemoryManager.onEnterForeground()
          PopopxServerConfigForeground.active = true
          // iOS promotes from `onChange(of: scenePhase) == .active` (MainTabView.swift:233-239): a frame that
          // arrived while the app was backgrounded waited out its install window, and coming back to the
          // foreground is the first moment it can be applied *and* watched. The call returns immediately when
          // nothing is staged, so this is a no-op for the ordinary resume.
          if (chatModel.currentUser.value != null) PopopxServerConfigSignalHandler.shared.promoteStagedIfNeeded()
          if (chatModel.controller.appPrefs.onboardingStage.get() == OnboardingStage.OnboardingComplete && chatModel.currentUser.value != null) {
            PopopxService.showBackgroundServiceNoticeIfNeeded()
          }
          /**
           * We're starting service here instead of in [Lifecycle.Event.ON_START] because
           * after calling [ChatController.showBackgroundServiceNoticeIfNeeded] notification mode in prefs can be changed.
           * It can happen when app was started and a user enables battery optimization while app in background
           * */
          if (chatModel.chatRunning.value != false &&
            chatModel.controller.appPrefs.onboardingStage.get() == OnboardingStage.OnboardingComplete &&
            appPrefs.notificationsMode.get() == NotificationsMode.SERVICE &&
            // New installation passes all checks above and tries to start the service which is not needed at all
            // because preferred notification type is not yet chosen. So, check that the user has initialized db already
            appPrefs.newDatabaseInitialized.get()
          ) {
            PopopxService.start()
          }
        }
        Lifecycle.Event.ON_STOP -> {
          isAppOnForeground = false
          PopopxBlePowerMode.setBackgroundMode(true)
          PopopxBackgroundMemoryManager.onEnterBackground()
          PopopxServerConfigForeground.active = false
          // iOS purges on `didEnterBackgroundNotification`; ON_STOP is the same moment here, and it lands inside
          // [withLongRunningApi] so deleting scratch never runs on the main thread. The engine rebuilds both
          // directories on the next send.
          PopopxIncomingFileUnpacker.purgeTemporaryDirectories()
          // 「离开会话或退到后台即释放模型」: the copilot drops its loaded weights and expires every
          // outstanding confirm card, so coming back cannot write against a calendar changed elsewhere.
          popopxEcoEnteredBackground()
          // The local AI tier keeps its weights for a 30-second grace window, then releases them —
          // iOS `PopopxMNNEngine.Reclaimer` semantics; a quick return to the app cancels the timer.
          PopopxAIRuntime.onAppBackgrounded()
        }
        else -> {
          isAppOnForeground = false
          PopopxServerConfigForeground.active = false
        }
      }
    }
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    PopopxBackgroundMemoryManager.onTrimMemory(level)
    // The OS is under pressure NOW: the local AI tier's gigabytes are the largest allocatable
    // object this process holds, so they go before the system decides to kill the process for us.
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
      PopopxAIRuntime.onTrimMemory()
    }
  }

  fun allowToStartServiceAfterAppExit() = with(chatModel.controller) {
    appPrefs.notificationsMode.get() == NotificationsMode.SERVICE &&
        (!NotificationsMode.SERVICE.requiresIgnoringBattery || PopopxService.isBackgroundAllowed())
  }

  private fun allowToStartPeriodically() = with(chatModel.controller) {
    appPrefs.notificationsMode.get() == NotificationsMode.PERIODIC &&
        (!NotificationsMode.PERIODIC.requiresIgnoringBattery || PopopxService.isBackgroundAllowed())
  }

  /*
  * It takes 1-10 milliseconds to process this function. Better to do it in a background thread
  * */
  fun schedulePeriodicServiceRestartWorker() = CoroutineScope(Dispatchers.Default).launch {
    if (!allowToStartServiceAfterAppExit()) {
      getWorkManagerInstance().cancelUniqueWork(PopopxService.SERVICE_START_WORKER_WORK_NAME_PERIODIC)
      return@launch
    }
    val workerVersion = chatController.appPrefs.autoRestartWorkerVersion.get()
    val workPolicy = if (workerVersion == PopopxService.SERVICE_START_WORKER_VERSION) {
      Log.d(TAG, "ServiceStartWorker version matches: choosing KEEP as existing work policy")
      ExistingPeriodicWorkPolicy.KEEP
    } else {
      Log.d(TAG, "ServiceStartWorker version DOES NOT MATCH: choosing REPLACE as existing work policy")
      chatController.appPrefs.autoRestartWorkerVersion.set(PopopxService.SERVICE_START_WORKER_VERSION)
      ExistingPeriodicWorkPolicy.REPLACE
    }
    val work = PeriodicWorkRequestBuilder<PopopxService.ServiceStartWorker>(PopopxService.SERVICE_START_WORKER_INTERVAL_MINUTES, TimeUnit.MINUTES)
      .addTag(PopopxService.TAG)
      .addTag(PopopxService.SERVICE_START_WORKER_WORK_NAME_PERIODIC)
      .build()
    Log.d(TAG, "ServiceStartWorker: Scheduling period work every ${PopopxService.SERVICE_START_WORKER_INTERVAL_MINUTES} minutes")
    getWorkManagerInstance().enqueueUniquePeriodicWork(PopopxService.SERVICE_START_WORKER_WORK_NAME_PERIODIC, workPolicy, work)
  }

  fun schedulePeriodicWakeUp() = CoroutineScope(Dispatchers.Default).launch {
    if (!allowToStartPeriodically()) {
      MessagesFetcherWorker.cancelAll(withLog = false)
      return@launch
    }
    MessagesFetcherWorker.scheduleWork()
  }

  companion object {
    lateinit var context: PopopxApp private set
  }

  private fun initMultiplatform() {
    androidAppContext = this
    APPLICATION_ID = BuildConfig.APPLICATION_ID
    ntfManager = object : chat.popopx.common.platform.NtfManager() {
      override fun notifyCallInvitation(invitation: RcvCallInvitation): Boolean = NtfManager.notifyCallInvitation(invitation)
      override fun hasNotificationsForChat(chatId: String): Boolean = NtfManager.hasNotificationsForChat(chatId)
      override fun cancelNotificationsForChat(chatId: String) = NtfManager.cancelNotificationsForChat(chatId)
      override fun cancelNotificationsForUser(userId: Long) = NtfManager.cancelNotificationsForUser(userId)
      override fun displayNotification(user: UserLike, chatId: String, displayName: String, msgText: String, image: String?, actions: List<Pair<NotificationAction, () -> Unit>>) = NtfManager.displayNotification(user, chatId, displayName, msgText, image, actions.map { it.first })
      override fun androidCreateNtfChannelsMaybeShowAlert() = NtfManager.createNtfChannelsMaybeShowAlert()
      override fun cancelCallNotification() = NtfManager.cancelCallNotification()
      override fun cancelAllNotifications() = NtfManager.cancelAllNotifications()
      override fun showMessage(title: String, text: String) = NtfManager.showMessage(title, text)
    }
    platform = object : PlatformInterface {
      override suspend fun androidServiceStart() {
        PopopxService.start()
      }

      override fun androidServiceSafeStop() {
        PopopxService.safeStopService()
      }

      override fun androidCallServiceSafeStop() {
        CallService.stopService()
      }

      override fun androidNotificationsModeChanged(mode: NotificationsMode) {
        if (mode.requiresIgnoringBattery && !PopopxService.isBackgroundAllowed()) {
          appPrefs.backgroundServiceNoticeShown.set(false)
        }
        PopopxService.StartReceiver.toggleReceiver(mode == NotificationsMode.SERVICE)
        PopopxService.AppUpdateReceiver.toggleReceiver(mode == NotificationsMode.SERVICE)
        CoroutineScope(Dispatchers.Default).launch {
          if (mode == NotificationsMode.SERVICE) {
            PopopxService.start()
            // Sometimes, when we change modes fast from one to another, system destroys the service after start.
            // We can wait a little and restart the service, and it will work in 100% of cases
            delay(2000)
            if (!PopopxService.isServiceStarted && appPrefs.notificationsMode.get() == NotificationsMode.SERVICE) {
              Log.i(TAG, "Service tried to start but destroyed by system, repeating once more")
              PopopxService.start()
            }
          } else {
            PopopxService.safeStopService()
          }
        }
        if (mode != NotificationsMode.SERVICE) {
          getWorkManagerInstance().cancelUniqueWork(PopopxService.SERVICE_START_WORKER_WORK_NAME_PERIODIC)
        }
        if (mode != NotificationsMode.PERIODIC) {
          MessagesFetcherWorker.cancelAll()
        }
        PopopxService.showBackgroundServiceNoticeIfNeeded(showOffAlert = false)
      }

      override fun androidChatStartedAfterBeingOff() {
        PopopxService.cancelPassphraseNotification()
        when (appPrefs.notificationsMode.get()) {
          NotificationsMode.SERVICE -> CoroutineScope(Dispatchers.Default).launch { platform.androidServiceStart() }
          NotificationsMode.PERIODIC -> PopopxApp.context.schedulePeriodicWakeUp()
          NotificationsMode.OFF -> {}
        }
      }

      override fun androidChatStopped() {
        getWorkManagerInstance().cancelUniqueWork(PopopxService.SERVICE_START_WORKER_WORK_NAME_PERIODIC)
        PopopxService.safeStopService()
        MessagesFetcherWorker.cancelAll()
      }

      override fun androidOpenAppSettings() {
        PopopxApp.context.openAppSettingsInSystem()
      }

      override fun androidChatInitializedAndStarted() {
        // Prevents from showing "Enable notifications" alert when onboarding wasn't complete yet
        if (chatModel.controller.appPrefs.onboardingStage.get() == OnboardingStage.OnboardingComplete) {
          PopopxService.showBackgroundServiceNoticeIfNeeded()
          if (appPrefs.notificationsMode.get() == NotificationsMode.SERVICE)
            withBGApi {
              platform.androidServiceStart()
            }
        }
      }

      override fun androidIsBackgroundCallAllowed(): Boolean = !PopopxService.isBackgroundRestricted()

      override fun androidSetNightModeIfSupported() {
        if (Build.VERSION.SDK_INT < 31) return
        val light = if (CurrentColors.value.name == DefaultTheme.SYSTEM_THEME_NAME) {
          null
        } else {
          CurrentColors.value.colors.isLight
        }
        val mode = when (light) {
          null -> UiModeManager.MODE_NIGHT_AUTO
          true -> UiModeManager.MODE_NIGHT_NO
          false -> UiModeManager.MODE_NIGHT_YES
        }
        val uiModeManager = androidAppContext.getSystemService(UI_MODE_SERVICE) as UiModeManager
        uiModeManager.setApplicationNightMode(mode)
      }

      override fun androidApplyScreenProtection(on: Boolean) {
        val window = mainActivity.get()?.window ?: return
        if (on) window.setFlags(
          WindowManager.LayoutParams.FLAG_SECURE,
          WindowManager.LayoutParams.FLAG_SECURE
        )
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
      }

      override fun androidApplyAppLanguage(languageCode: String?) {
        mainActivity.get()?.saveAppLocale(appPrefs.appLanguage, languageCode)
      }

      override fun androidSetStatusAndNavigationBarAppearance(isLightStatusBar: Boolean, isLightNavBar: Boolean, blackNavBar: Boolean, themeBackgroundColor: Color) {
        val window = mainActivity.get()?.window ?: return
        @Suppress("DEPRECATION")
        val statusLight = isLightStatusBar && chatModel.activeCall.value == null
        val navBarLight = isLightNavBar || windowOrientation() == WindowOrientation.LANDSCAPE
        val windowInsetController = ViewCompat.getWindowInsetsController(window.decorView)
        if (windowInsetController?.isAppearanceLightStatusBars != statusLight) {
          windowInsetController?.isAppearanceLightStatusBars = statusLight
        }
        window.navigationBarColor = Color.Transparent.toArgb()
        if (windowInsetController?.isAppearanceLightNavigationBars != navBarLight) {
          windowInsetController?.isAppearanceLightNavigationBars = navBarLight
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
          window.decorView.systemUiVisibility = if (statusLight && navBarLight) {
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR or OLD_ANDROID_UI_FLAGS
          } else if (statusLight) {
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or OLD_ANDROID_UI_FLAGS
          } else if (navBarLight) {
            View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR or OLD_ANDROID_UI_FLAGS
          } else {
            OLD_ANDROID_UI_FLAGS
          }
          window.navigationBarColor = if (blackNavBar) Color.Black.toArgb() else themeBackgroundColor.toArgb()
        } else {
          window.navigationBarColor = Color.Transparent.toArgb()
        }
      }

      override fun androidStartCallActivity(acceptCall: Boolean, remoteHostId: Long?, chatId: ChatId?) {
        val context = mainActivity.get() ?: return
        val intent = Intent(context, CallActivity::class.java)
          .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        if (acceptCall) {
          intent.setAction(AcceptCallAction)
            .putExtra("remoteHostId", remoteHostId)
            .putExtra("chatId", chatId)
        }
        intent.flags += Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT
        context.startActivity(intent)
      }

      override fun androidPictureInPictureAllowed(): Boolean {
        val appOps = androidAppContext.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        return appOps.checkOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, Process.myUid(), packageName) == AppOpsManager.MODE_ALLOWED
      }

      override fun androidCallEnded() {
        activeCallDestroyWebView()
      }

      override fun androidRestartNetworkObserver() {
        NetworkObserver.shared.restartNetworkObserver()
      }

      override fun androidIsXiaomiDevice(): Boolean = setOf("xiaomi", "redmi", "poco").contains(Build.BRAND.lowercase())

      override fun androidLoadPlayStoreCountry() = loadPlayStoreCountry()

      override val androidHasPlatformStore: Boolean get() = hasPlatformStore

      override suspend fun androidLoadBadgeProducts(oneTimeIds: List<BadgeStoreProductId>, subscriptionIds: List<BadgeStoreProductId>): List<BadgeProduct> = loadBadgeProducts(oneTimeIds, subscriptionIds)

      override suspend fun androidPurchaseBadge(id: BadgeStoreProductId, invoiceId: String): BadgePurchaseOutcome = purchaseBadge(id, invoiceId)

      override suspend fun androidAcknowledgeBadgePurchase(receipt: BadgeStoreReceipt) = acknowledgeBadgePurchase(receipt)

      override suspend fun androidFinishBadgePurchase(receipt: BadgeStoreReceipt) = finishBadgePurchase(receipt)

      override suspend fun androidUnfinishedBadgePurchases(): List<BadgePurchaseOutcome> = unfinishedBadgePurchases()

      override fun androidManageBadgeSubscription(productId: String) = manageBadgeSubscription(productId)

      override val androidPopopxBillingChannel: PopopxBillingChannel get() = popopxBillingChannel()
      override fun androidPopopxBillingReady(): Boolean = popopxBillingReady()
      override suspend fun androidPopopxProbeStoreReadiness(): Boolean = popopxProbeBillingReadiness()
      override suspend fun androidPopopxLoadCatalog(): List<PopopxBillingProduct> = loadPopopxBillingCatalog()
      override suspend fun androidPopopxPurchase(sku: PopopxBillingSku): PopopxBillingResult = purchasePopopxBillingSku(sku)
      override suspend fun androidPopopxFinishPurchase(purchase: PopopxBillingResult.Purchased) = finishPopopxBillingPurchase(purchase)
      override suspend fun androidPopopxUnfinishedPurchases(): List<PopopxBillingResult.Purchased> = unfinishedPopopxBillingPurchases()
      override suspend fun androidPopopxRestorePurchases(): PopopxBillingRestoreResult = restorePopopxBillingPurchases()

      // The scan router's HealthSync route lands here; the activity owns the permission dialog and
      // the single read. No other caller exists — nothing may read health data without this tap.
      override fun androidPopopxRequestHealthSync(): Boolean =
        (mainActivity.get() as? MainActivity)?.requestPopopxHealthSync() ?: false

      @SuppressLint("SourceLockedOrientationActivity")
      @Composable
      override fun androidLockPortraitOrientation() {
        val context = LocalContext.current
        DisposableEffect(Unit) {
          val activity = context as? Activity ?: return@DisposableEffect onDispose {}
          // Lock orientation to portrait in order to have good experience with calls
          activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
          onDispose {
            // Unlock orientation
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
          }
        }
      }

      override suspend fun androidAskToAllowBackgroundCalls(): Boolean {
        if (PopopxService.isBackgroundRestricted()) {
          val userChoice: CompletableDeferred<Boolean> = CompletableDeferred()
          PopopxService.showBGRestrictedInCall {
            userChoice.complete(it)
          }
          return userChoice.await()
        }
        return true
      }

      override fun androidCreateActiveCallState(): Closeable = ActiveCallState()

      override val androidApiLevel: Int get() = Build.VERSION.SDK_INT

      override val androidIsPlayStoreBuild: Boolean get() = BuildConfig.PLAY_STORE

      override fun androidStartupAppUpdateCheck() {
        PopopxAppUpdater.startupCheck()
      }

      override fun androidCheckForAppUpdate(manual: Boolean) {
        PopopxAppUpdater.checkForUpdate(manual)
      }

      override fun androidMeshKeepAliveEnabled(): Boolean =
        PopopxMeshKeepAliveService.isEnabled(androidAppContext)

      override fun androidSetMeshKeepAliveEnabled(enabled: Boolean) {
        PopopxMeshKeepAliveService.setEnabled(androidAppContext, enabled)
      }

      override fun androidIsIgnoringBatteryOptimizations(): Boolean =
        PopopxMeshKeepAliveService.isIgnoringBatteryOptimizations(androidAppContext)

      override fun androidRequestIgnoreBatteryOptimizations() {
        PopopxMeshKeepAliveService.requestIgnoreBatteryOptimizations(androidAppContext)
      }

      override fun androidNetworkRestored() {
        PopopxMeshKeepAliveService.onNetworkRestored(androidAppContext)
      }
    }
    // eco, discover and the channel rotation each ask for a wallet through their own seam and all of them default to
    // "there is none"; this is where the single ledger is handed to all three. See PopopxCommerceMount.kt.
    popopxInstallCommerceLedger()
  }

  // Make sure that receivers enabled state is in actual state (same as in prefs)
  private fun reconfigureBroadcastReceivers() {
    val mode = appPrefs.notificationsMode.get()
    PopopxService.StartReceiver.toggleReceiver(mode == NotificationsMode.SERVICE)
    PopopxService.AppUpdateReceiver.toggleReceiver(mode == NotificationsMode.SERVICE)}
}
