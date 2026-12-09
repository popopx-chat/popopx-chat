package chat.popopx.desktop

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import chat.popopx.common.acquireSingleInstance
import chat.popopx.common.installOpenUriHandler
import chat.popopx.common.linkFromArgs
import chat.popopx.common.PopopxDesktopHost
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.model.size
import chat.popopx.common.onDesktopWindowCreated
import chat.popopx.common.platform.*
import chat.popopx.common.platform.DesktopPlatform
import chat.popopx.common.showApp
import chat.popopx.common.singleInstanceLock
import chat.popopx.common.startShowFileWatcher
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.desktop.ble.BleHelperLocator
import chat.popopx.desktop.calendar.DesktopCalendar
import chat.popopx.desktop.localai.PopopxLocalAiManager
import chat.popopx.desktop.pairing.DesktopSyncListener
import chat.popopx.desktop.native.MacAppIcon
import chat.popopx.desktop.native.MacVibrancy
import chat.popopx.desktop.native.UiProbe
import chat.popopx.desktop.pairing.DesktopGatePolicy
import chat.popopx.desktop.pairing.DesktopLinkSync
import chat.popopx.desktop.pairing.DesktopPairingStore
import chat.popopx.desktop.pairing.PopopxDesktopPairingGate
import chat.popopx.desktop.shell.DesktopShellState
import chat.popopx.desktop.shell.PopopxDesktopWorkbench
import kotlinx.coroutines.*
import java.awt.Dimension
import java.io.File

fun main(args: Array<String>) {
  installCrashGuard()
  try {
    val link = linkFromArgs(args)
    if (!acquireSingleInstance(link)) {
      logDesktopEvent("main: another instance holds the single-instance lock; forwarding and exiting")
      return
    }
    link?.let { chatModel.appOpenUrl.value = null to it }
    // started after the launch link is stored, so a link it forwards later is not overwritten
    if (singleInstanceLock) startShowFileWatcher()
    // Clean shared temp dirs only in the owning instance (not in a Files.desktop val
    // initializer, which a transient second instance would also run). Early: before settings writes.
    preferencesTmpDir.deleteRecursively()
    // Disable hardware acceleration
    //System.setProperty("skiko.renderApi", "SOFTWARE")
    initHaskell()
    // Before any screen can mount the Cabin engine: the common factory reads this property and has no
    // discovery of its own, which is what keeps desktopTest from ever starting a radio.
    BleHelperLocator.install()
    // EventKit behind the same process boundary; installs the copilot glue and the schedule bridge.
    DesktopCalendar.install()
    // The post-link sync channel: binds the persisted UDP port so a linked phone can reach this Mac
    // across app restarts without re-pairing.
    DesktopSyncListener.ensureStarted()
    // Phase two of the sync boundary: the phone's devices-QR session ("Use from desktop") is the
    // only event that releases the roster frames held since the initial scan.
    DesktopLinkSync.installSessionObserver()
    runMigrations()
    setupUpdateChecker()
    // Decide the scan gate BEFORE initApp launches the async core init: the core reads
    // onboardingStage to choose between the gate branch and starting the messaging session, and a
    // stage written after that decision let the session start behind the gate and got overwritten
    // back to OnboardingComplete when startChat() finished (observed 2026-12-09: cold boot with an
    // unconfirmed link stayed on the workbench with no QR).
    normalizeDesktopFontScale()
    enforceDesktopPairingGate()
    initApp()
    installDesktopHost()
    migrateLegacySecretsToKeychain()
    registerLinkSchemes()
    tmpDir.deleteRecursively()
    tmpDir.mkdir()
    // Only the owning instance cleans tmpDir on exit (see preferencesTmpDir above).
    tmpDir.deleteOnExit()
    // installOpenUriHandler and showApp stay inside the try: whichever touches AWT first makes the process's
    // first AWT init, a known startup failure cause (#4146); later crashes go to showApp's WindowExceptionHandler.
    if (desktopPlatform.isMac()) installOpenUriHandler()
    return showApp()
  } catch (e: Throwable) {
    showStartupError(e) // the jpackage launcher otherwise hides the error behind "Failed to launch JVM" (#4146)
    throw e
  }
}

@OptIn(ExperimentalComposeUiApi::class)
@Suppress("UnsafeDynamicallyLoadedCode")
private fun initHaskell() {  val resourcesDir = File(System.getProperty("compose.application.resources.dir"))
  val vlcDir = File(resourcesDir.absolutePath + File.separator + "vlc")
  if (desktopPlatform == DesktopPlatform.WINDOWS_X86_64) {
    windowsLoadRequiredLibs(resourcesDir, vlcDir)
  } else {
    System.load(File(resourcesDir, "libapp-lib.${desktopPlatform.libExtension}").absolutePath)
  }
  // No picture without preloading it, only sound. However, with libs from AppImage it works without preloading
  //val libXcb = "libvlc_xcb_events.so.0.0.0"
  //System.load(File(File(vlcDir, "vlc"), libXcb).absolutePath)
  System.setProperty("jna.library.path", vlcDir.absolutePath)
  //discoverVlcLibs(File(File(vlcDir, "vlc"), "plugins").absolutePath)
  initHS()

  platform = object: PlatformInterface {
    @Composable
    override fun desktopShowAppUpdateNotice() {
      fun showNoticeIfNeeded() {
        if (
          !chatModel.controller.appPrefs.appUpdateNoticeShown.get()
          && chatModel.controller.appPrefs.onboardingStage.get() == OnboardingStage.OnboardingComplete
          && chatModel.chats.size > 3
          && chatModel.activeCallInvitation.value == null
        ) {
          appPrefs.appUpdateNoticeShown.set(true)
          showAppUpdateNotice()
        }
      }
      // Will show notice if chats were loaded before that moment and number of chats > 3
      LaunchedEffect(Unit) {
        showNoticeIfNeeded()
      }
      // Will show notice if chats were loaded later (a lot of chats/slow query) and number of chats > 3
      KeyChangeEffect(chatModel.chats.size) { oldSize ->
        if (oldSize == 0) {
          showNoticeIfNeeded()
        }
      }
    }
  }
}

private fun windowsLoadRequiredLibs(libsTmpDir: File, vlcDir: File) {
  val mainLibs = arrayOf(
    "libcrypto-3-x64.dll",
    "libpopopx.dll",
    "libapp-lib.dll"
  )
  mainLibs.forEach {
    System.load(File(libsTmpDir, it).absolutePath)
  }
  val vlcLibs = arrayOf(
    "libvlccore.dll",
    "libvlc.dll",
    "axvlc.dll",
    "npvlc.dll"
  )
  vlcLibs.forEach {
    System.load(File(vlcDir, it).absolutePath)
  }
}

private fun installDesktopHost() {
  PopopxLocalAiManager.installPortal()
  PopopxDesktopHost.workbench = { userPickerState -> PopopxDesktopWorkbench(userPickerState) }
  PopopxDesktopHost.onboarding = { stage -> PopopxDesktopPairingGate(stage) }
  PopopxDesktopHost.intents = DesktopShellState
  onDesktopWindowCreated = { window ->
    // windows.md: windows resize fluidly but must never collapse below a usable size; the
    // two-pane layout (rail + list) needs 560 × 480.
    window.minimumSize = Dimension(560, 480)
    MacAppIcon.install()
    MacVibrancy.attach(window)
    UiProbe.maybeAttach(window)
  }
}

/**
 * A completed profile is only a completed link when the phone confirmed it: this client is
 * phone-first. A missing record re-enters the scan gate, and so does a record that the phone never
 * confirmed with its "Use from desktop" session (the app quit between the scan and phase two) —
 * that one is dropped so the authorization QR is scanned again. The Mock switch stays the only way
 * past the gate without a phone; the gate itself offers that switch only under Developer tools.
 */
private fun enforceDesktopPairingGate() {
  val stage = chatModel.controller.appPrefs.onboardingStage.get()
  if (!DesktopGatePolicy.mustRegate(stage, DesktopPairingStore.record, DesktopPairingStore.mockEnabled)) return
  if (DesktopPairingStore.record != null) {
    // clear(locked = false) keeps the Ed25519 device key, so the phone recognizes this Mac on the
    // next scan; it also drops the unconfirmed roster and re-locks the sync gate.
    DesktopPairingStore.clear(locked = false)
    logDesktopEvent("main: link record without a confirmed session; re-entering the scan gate")
  }
  chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
}

/**
 * The desktop Appearance page has no font-size control (`Appearance.desktop.kt` owns the zoom
 * slider only), so a stale mobile-scale FontScale — e.g. 1.5 — inflates the whole desktop ladder
 * with no UI to undo it. Desktop text sizing lives in the theme's desktop scale; the pref is pinned
 * back to its neutral value once at launch.
 */
private fun normalizeDesktopFontScale() {
  if (chatModel.controller.appPrefs.fontScale.get() != 1f) {
    chatModel.controller.appPrefs.fontScale.set(1f)
    logDesktopEvent("main: reset stale FontScale to 1.0")
  }
}

/** Re-encrypts rows written by the old plaintext cryptor stub with a Keychain-custodied AES key. */
private fun migrateLegacySecretsToKeychain() {
  listOf(DatabaseUtils.ksDatabasePassword, DatabaseUtils.ksAppPassword, DatabaseUtils.ksSelfDestructPassword).forEach { item ->
    runCatching {
      val value = item.get() ?: return@runCatching
      if (item.storage() == null) item.set(value)
    }.onFailure { Log.e(TAG, "keychain migration: ${it.message}") }
  }
}

// Startup-time diagnostics that must not depend on appPrefs or the logging pipeline being ready:
// stderr plus a durable append-only log, so a crash after packaging leaves a readable cause even
// when the process was started from Finder (where stderr goes nowhere).
private const val CRASH_LOG_NAME = "desktop-crash.log"

private fun crashLogFile(): File =
  File(File(System.getProperty("user.home"), ".local/share/popopx"), CRASH_LOG_NAME)

private fun logDesktopEvent(message: String) {
  System.err.println("POPOPX: $message")
  runCatching {
    crashLogFile().parentFile?.mkdirs()
    crashLogFile().appendText("[${java.time.OffsetDateTime.now()}] $message\n")
  }
}

/**
 * Last-resort handler for anything that escapes Compose's WindowExceptionHandler: a thrown error on
 * the EDT or on a coroutine thread would otherwise kill the process with no trace (the packaged app
 * has no terminal). Recording first, then letting the default termination proceed.
 */
private fun installCrashGuard() {
  Thread.setDefaultUncaughtExceptionHandler { thread, error ->
    logDesktopEvent(
      "uncaught exception on thread '${thread.name}':\n${error.stackTraceToString()}"
    )
  }
}
