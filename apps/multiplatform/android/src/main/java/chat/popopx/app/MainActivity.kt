package com.popopxchat.popopx

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.*
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import com.popopxchat.popopx.health.POPOPX_HEALTH_CONNECT_PERMISSIONS
import com.popopxchat.popopx.health.popopxReadHealthConnectBrief
import com.popopxchat.popopx.model.NtfManager
import com.popopxchat.popopx.model.NtfManager.getUserIdFromIntent
import chat.popopx.common.*
import chat.popopx.common.antitheft.PopopxAntiTheftMotionGuard
import chat.popopx.common.antitheft.PopopxAppLockState
import chat.popopx.common.antitheft.PopopxBehaviorGuard
import chat.popopx.common.helpers.*
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_SHARE
import chat.popopx.common.health.PopopxHealthBriefs
import chat.popopx.common.health.PopopxHealthBriefRequests
import chat.popopx.common.health.popopxExtractHealthBrief
import chat.popopx.common.health.popopxHealthSyncFromLink
import chat.popopx.common.linking.PopopxPhoneSync
import chat.popopx.common.model.*
import chat.popopx.common.secure.PopopxSecureSignal
import chat.popopx.common.secure.PopopxSecureSignals
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.chatlist.*
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.onboarding.*
import chat.popopx.common.platform.*
import chat.popopx.res.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.math.sqrt

class MainActivity: FragmentActivity() {
  companion object {
    const val OLD_ANDROID_UI_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
  }

  /**
   * The Android half of iOS's screenshot detection (`PopopxCaptureMonitor`'s
   * `userDidTakeScreenshotNotification`). The FLAG_SECURE block below is the stronger defense — with
   * screen protection on, Android refuses the capture altogether — so this callback matters when the
   * user has turned screen protection off, and it warns without claiming anything was destroyed.
   * API 34+ only; older systems have no such signal and behave as before.
   */
  private val screenCaptureCallback: Activity.ScreenCaptureCallback? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      Activity.ScreenCaptureCallback {
        Log.w(TAG, "onScreenCaptured: screenshot detected")
        // The secure window treats this as a destructive fact in place (`PopopxCaptureMonitor` on iOS): a
        // top-secret message on screen at capture time must not survive it. Outside the window the signal is
        // informational only, so the toast stays.
        PopopxSecureSignals.publish(PopopxSecureSignal.CAPTURE)
        showToast(generalGetString(MR.strings.popopx_security_screenshot_detected))
      }
    } else null

  /**
   * The Health Connect consent dialog. Registered unconditionally at construction (the registry
   * requires it before STARTED), and the contract is read-only: the three metrics in
   * POPOPX_HEALTH_CONNECT_PERMISSIONS. The result path reads data only after a grant; a denied or
   * empty answer reads nothing and says so.
   */
  private val popopxHealthPermissionLauncher = registerForActivityResult(
    PermissionController.createRequestPermissionResultContract()
  ) { granted ->
    if (granted.isNotEmpty()) {
      startPopopxHealthConnectRead(granted)
    } else {
      showToast(generalGetString(MR.strings.health_sync_denied))
    }
  }

  /**
   * The ONE entry point into Health Connect, and the only reader of a health store in this app.
   * Callers: the `popopx://health/sync` VIEW intent (launcher shortcut or an automation),
   * PopopxScanRouter's HealthSync route, and nothing else — never a worker, an alarm, a service or
   * a boot receiver. Assumes a user is looking at the screen and asked for this tap.
   *
   * Returns false (after saying why) when this device has no Health Connect provider.
   */
  fun requestPopopxHealthSync(): Boolean {
    if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
      showToast(generalGetString(MR.strings.health_sync_unavailable))
      return false
    }
    lifecycleScope.launch {
      val granted = try {
        HealthConnectClient.getOrCreate(this@MainActivity).permissionController.getGrantedPermissions()
      } catch (e: Exception) {
        Log.w(TAG, "requestPopopxHealthSync: granted-permission probe failed (${e.javaClass.simpleName})")
        emptySet()
      }
      val usable = granted.intersect(POPOPX_HEALTH_CONNECT_PERMISSIONS)
      if (usable.isEmpty()) {
        popopxHealthPermissionLauncher.launch(POPOPX_HEALTH_CONNECT_PERMISSIONS)
      } else {
        startPopopxHealthConnectRead(usable)
      }
    }
    return true
  }

  /** One read, then one sealed-ledger write; the UI only hears the outcome (a toast). */
  private fun startPopopxHealthConnectRead(granted: Set<String>) {
    lifecycleScope.launch(Dispatchers.IO) {
      val brief = try {
        popopxReadHealthConnectBrief(this@MainActivity, granted)
      } catch (e: Exception) {
        Log.w(TAG, "startPopopxHealthConnectRead: read failed (${e.javaClass.simpleName})")
        null
      }
      val saved = if (brief == null) null else try {
        PopopxHealthBriefs.save(brief)
        true
      } catch (e: Exception) {
        Log.w(TAG, "startPopopxHealthConnectRead: save failed (${e.javaClass.simpleName})")
        false
      }
      withContext(Dispatchers.Main) {
        when (saved) {
          true -> showToast(generalGetString(MR.strings.health_saved))
          false -> showToast(generalGetString(MR.strings.health_save_failed))
          null -> showToast(generalGetString(MR.strings.health_sync_no_data))
        }
      }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    mainActivity = WeakReference(this)
    platform.androidSetNightModeIfSupported()
    val c = CurrentColors.value.colors
    platform.androidSetStatusAndNavigationBarAppearance(c.isLight, c.isLight)
    applyAppLocale(ChatModel.controller.appPrefs.appLanguage)
    // This flag makes status bar and navigation bar fully transparent. But on API level < 30 it breaks insets entirely
    // https://issuetracker.google.com/issues/236862874
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      window.setFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
    }
    super.onCreate(savedInstanceState)
    // testJson()
    // When call ended and orientation changes, it re-process old intent, it's unneeded.
    // Only needed to be processed on first creation of activity
    if (savedInstanceState == null) {
      processNotificationIntent(intent)
      processIntent(intent)
      processExternalIntent(intent)
    }
    if (ChatController.appPrefs.privacyProtectScreen.get()) {
      // Stricter than iOS's redaction: with FLAG_SECURE set, screenshots and the recents preview
      // are blocked outright. The screenshot-detected callback above only fires when this is off.
      Log.d(TAG, "onCreate: set FLAG_SECURE")
      window.setFlags(
        WindowManager.LayoutParams.FLAG_SECURE,
        WindowManager.LayoutParams.FLAG_SECURE
      )
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      screenCaptureCallback?.let { registerScreenCaptureCallback(mainExecutor, it) }
    }
    enableEdgeToEdge()
    setContent {
      AppScreen()
    }
    PopopxApp.context.schedulePeriodicServiceRestartWorker()
    PopopxApp.context.schedulePeriodicWakeUp()
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    val pref = ChatModel.controller.appPrefs.appLanguage
    if (pref.get() == null) return
    // In-place uiMode changes keep this Activity, and the framework rewrites its resources with the
    // system locale. Once that pass lands, restore the saved language and dispatch the corrected
    // configuration to the view tree so Compose's LocalConfiguration/LocalContext resolve it too.
    window.decorView.post {
      applyAppLocale(pref)
      window.decorView.dispatchConfigurationChanged(Configuration(resources.configuration))
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    // Keep getIntent() in step with what was just delivered; without this a later getIntent() read
    // (e.g. re-processing after recreation) sees the launch intent instead of this deep link.
    setIntent(intent)
    processIntent(intent)
    processExternalIntent(intent)
  }

  override fun onResume() {
    super.onResume()
    AppLock.recheckAuthState()
    // The foreground half of the anti-theft lifecycle: module 1 may turn a pending background lock into a
    // real one here and resume sampling; module 2 flips its sampling gate back on. Both are no-ops while
    // the corresponding switch is off.
    PopopxAntiTheftMotionGuard.shared.handleDidBecomeActive()
    PopopxBehaviorGuard.shared.handleDidBecomeActive()
    // The linked desktop may have missed entitlement changes while this app was away; one sealed
    // snapshot per foreground entry keeps it current (no-op when nothing is linked).
    PopopxPhoneSync.catchUpEntitlement()
  }

  override fun onPause() {
    super.onPause()
    /**
     * When new activity is created after a click on notification, the old one receives onPause before
     * recreation but receives onStop after recreation. So using both (onPause and onStop) to prevent
     * unwanted multiple auth dialogs from [runAuthenticate]
     * */
    AppLock.appWasHidden()
    // Zero background drain for the anti-theft sensors; with instant lock on, module 1 also arms the
    // pending lock that the next onResume turns into the real overlay.
    PopopxAntiTheftMotionGuard.shared.handleDidEnterBackground()
    PopopxBehaviorGuard.shared.handleDidEnterBackground()
  }

  override fun onStop() {
    super.onStop()
    // The `didEnterBackground` analogue for the secure window: the app is no longer visible (home, recents,
    // another app), so a top-secret message on screen burns in place. A configuration change is excluded —
    // rotation recreates the activity without the user having left.
    if (!isChangingConfigurations) {
      PopopxSecureSignals.publish(PopopxSecureSignal.LEFT_FOREGROUND)
    }
    VideoPlayerHolder.stopAll()
    AppLock.appWasHidden()
    PopopxAntiTheftMotionGuard.shared.handleDidEnterBackground()
    PopopxBehaviorGuard.shared.handleDidEnterBackground()
  }

  /**
   * The `PopopxTouchBeat` role: every touch-down feeds the behavior guard's touch-dynamics and the
   * inactivity clock. `getTouchMajor` is the contact patch's major axis in pixels; the guard's criteria are
   * in density-independent points (iOS receives points from `UITouch.majorRadius`), so divide by density.
   * A zero radius (fling-generated or synthetic events) is passed as 0.0 — the guard then judges only the
   * edge criterion, and missing data may loosen the criteria, never tighten them.
   */
  override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
    if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
      val radiusPx = ev.getTouchMajor(0)
      val density = resources.displayMetrics.density
      val majorRadius = if (radiusPx > 0f && density > 0f) (radiusPx / density).toDouble() else 0.0
      PopopxBehaviorGuard.shared.noteTouch(majorRadius, isEdgeTouch(ev))
      PopopxAppLockState.noteInteraction()
    }
    return super.dispatchTouchEvent(ev)
  }

  /** Normalised distance from the screen centre ≥ 0.90, the guard's own edge definition, in one place. */
  private fun isEdgeTouch(ev: MotionEvent): Boolean {
    val width = window.decorView.width
    val height = window.decorView.height
    if (width <= 0 || height <= 0) return false
    val dx = (ev.x - width / 2f) / (width / 2f)
    val dy = (ev.y - height / 2f) / (height / 2f)
    return sqrt(dx * dx + dy * dy) >= 0.90f
  }

  override fun onDestroy() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      screenCaptureCallback?.let { unregisterScreenCaptureCallback(it) }
    }
    super.onDestroy()
  }

  override fun onBackPressed() {
    val canFinishActivity = (
        onBackPressedDispatcher.hasEnabledCallbacks() // Has something to do in a backstack
            || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R // Android 11 or above
            || isTaskRoot // there are still other tasks after we reach the main (home) activity
        ) && PopopxApp.context.chatModel.sharedContent.value !is SharedContent.Forward
    if (canFinishActivity) {
      // https://medium.com/mobile-app-development-publication/the-risk-of-android-strandhogg-security-issue-and-how-it-can-be-mitigated-80d2ddb4af06
      super.onBackPressed()
    }

    if (!onBackPressedDispatcher.hasEnabledCallbacks() && ChatController.appPrefs.performLA.get()) {
      // When pressed Back and there is no one wants to process the back event, clear auth state to force re-auth on launch
      AppLock.clearAuthState()
      AppLock.laFailed.value = true
    }
    if (!onBackPressedDispatcher.hasEnabledCallbacks()) {
      val sharedContent = chatModel.sharedContent.value
      // Drop shared content
      chatModel.sharedContent.value = null
      if (sharedContent is SharedContent.Forward) {
        chatModel.chatId.value = sharedContent.fromChatInfo.id
      }
      if (canFinishActivity) {
        finish()
      }
    }
  }
}

fun processNotificationIntent(intent: Intent?) {
  val userId = getUserIdFromIntent(intent)
  when (intent?.action) {
    NtfManager.OpenChatAction -> {
      val chatId = intent.getStringExtra("chatId")
      Log.d(TAG, "processNotificationIntent: OpenChatAction $chatId")
      if (chatId != null) {
        ntfManager.openChatAction(userId, chatId)
      }
    }
    NtfManager.ShowChatsAction -> {
      Log.d(TAG, "processNotificationIntent: ShowChatsAction")
      ntfManager.showChatsAction(userId)
    }
    NtfManager.AcceptCallAction -> {
      val chatId = intent.getStringExtra("chatId")
      if (chatId == null || chatId == "") return
      Log.d(TAG, "processNotificationIntent: AcceptCallAction $chatId")
      ntfManager.acceptCallAction(chatId)
    }
  }
}

fun processIntent(intent: Intent?) {
  when (intent?.action) {
    "android.intent.action.VIEW" -> {
      val uri = intent.data
      if (uri != null) {
        // `popopx://health/sync` is the user asking for ONE on-device Health Connect read (launcher
        // shortcut or an automation). It never enters the chat deep-link bus: the outcome is a
        // sealed briefing row plus a toast, not a connection flow.
        if (popopxHealthSyncFromLink(uri.toString())) {
          (mainActivity.get() as? MainActivity)?.requestPopopxHealthSync()
        } else {
          chatModel.appOpenUrl.value = null to uri.toString()
        }
      } else {
        AlertManager.shared.showAlertMsg(generalGetString(MR.strings.error_parsing_uri_title), generalGetString(MR.strings.error_parsing_uri_desc))
      }
    }
  }
}

fun processExternalIntent(intent: Intent?) {
  when (intent?.action) {
    Intent.ACTION_SEND -> {
      // Close active chat and show a list of chats
      chatModel.chatId.value = null
      chatModel.clearOverlays.value = true
      when {
        intent.type == "text/plain" -> {
          val text = intent.getStringExtra(Intent.EXTRA_TEXT)
          val uri = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
          if (uri != null) {
            if (uri.scheme != "content") return showWrongUriAlert()
            // Shared file that contains plain text, like `*.log` file
            chatModel.sharedContent.value = SharedContent.File(text ?: "", uri.toURI())
          } else if (text != null) {
            // A health-app summary shared into POPOPX becomes a local briefing instead of a chat
            // draft — but only when the text names at least two metric classes, so an ordinary
            // sentence that merely mentions "steps" still lands in the composer.
            val extraction = popopxExtractHealthBrief(text, POPOPX_HEALTH_SOURCE_SHARE)
            if (extraction != null && extraction.strong) {
              PopopxHealthBriefRequests.pending = extraction.brief
            } else {
              // Shared just a text
              chatModel.sharedContent.value = SharedContent.Text(text)
            }
          }
        }
        isMediaIntent(intent) -> {
          val uri = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
          if (uri != null) {
            if (uri.scheme != "content") return showWrongUriAlert()
            chatModel.sharedContent.value = SharedContent.Media(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "", listOf(uri.toURI()))
          } // All other mime types
        }
        else -> {
          val uri = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
          if (uri != null) {
            if (uri.scheme != "content") return showWrongUriAlert()
            chatModel.sharedContent.value = SharedContent.File(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "", uri.toURI())
          }
        }
      }
    }
    Intent.ACTION_SEND_MULTIPLE -> {
      // Close active chat and show a list of chats
      chatModel.chatId.value = null
      chatModel.clearOverlays.value = true
      Log.e(TAG, "ACTION_SEND_MULTIPLE ${intent.type}")
      when {
        isMediaIntent(intent) -> {
          val uris = intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM) as? List<Uri>
          if (uris != null) {
            if (uris.any { it.scheme != "content" }) return showWrongUriAlert()
            chatModel.sharedContent.value = SharedContent.Media(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "", uris.map { it.toURI() })
          } // All other mime types
        }
        else -> {}
      }
    }
  }
}

fun isMediaIntent(intent: Intent): Boolean =
  intent.type?.startsWith("image/") == true || intent.type?.startsWith("video/") == true

//fun testJson() {
//  val str: String = """
//  """.trimIndent()
//
//  println(json.decodeFromString<APIResult>(str))
//}
