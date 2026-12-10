package chat.popopx.common

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.*
import chat.popopx.common.model.*
import chat.popopx.common.platform.*
import chat.popopx.common.ui.theme.DEFAULT_START_MODAL_WIDTH
import chat.popopx.common.ui.theme.POPOPXTheme
import chat.popopx.common.views.TerminalView
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.*
import java.awt.Desktop
import java.awt.Frame
import java.awt.Point
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.io.File
import kotlin.math.roundToInt
import kotlin.system.exitProcess

val popopxWindowState = PopopxWindowState()

// The Compose-scoped quit action, installed while the application composes. Every user-facing exit
// — the app menu item, ⌘Q through AWT's QuitHandler, the tray and the Settings button — calls
// quitPopopx(), which ends the Compose application so composition teardown runs; showApp() then
// calls exitProcess(0) and the OS releases the single-instance file lock, the sync socket and every
// core thread with the process. Only a quit before composition exists exits the VM directly.
private var popopxQuitAction: (() -> Unit)? = null

fun quitPopopx() {
  (popopxQuitAction ?: { exitProcess(0) })()
}

/**
 * Set by the :desktop module before showApp(): lets it apply the native window backdrop without
 * shared code depending on macOS classes.
 */
var onDesktopWindowCreated: ((ComposeWindow) -> Unit)? = null

fun showApp() {
  // Probe SystemTray off the EDT — the lazy's first read would otherwise block the
  // EDT during composition; JDK-8322750's GNOME detection forks a subprocess.
  trayIsAvailable
  installQuitHandler()
  while (true) {
    val closedByError = mutableStateOf(false)
    application(exitProcessOnExit = false) {
      CompositionLocalProvider(
        LocalWindowExceptionHandlerFactory provides WindowExceptionHandlerFactory { window ->
          WindowExceptionHandler { e ->
            AlertManager.shared.showAlertMsg(
              title = generalGetString(MR.strings.app_was_crashed),
              text = e.stackTraceToString(),
              shareText = true
            )
            Log.e(TAG, "App crashed, thread name: " + Thread.currentThread().name + ", exception: " + e.stackTraceToString())
            // Must precede dispatchEvent — handleCloseRequest reads this flag.
            closedByError.value = true
            window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING))
            includeMoreFailedComposables()
            // If the left side of screen has open modal, it's probably caused the crash
            if (ModalManager.start.hasModalsOpen()) {
              ModalManager.start.closeModal()
            } else if (ModalManager.center.hasModalsOpen() || ModalManager.end.hasModalsOpen()) {
              ModalManager.center.closeModal()
              ModalManager.end.closeModal()
              // Better to not close fullscreen since it can contain passcode
            } else {
              // The last possible cause that can be closed
              withApi {
                withContext(Dispatchers.Main) {
                  chatModel.chatId.value = null
                  chatModel.chatsContext.chatItems.clearAndNotify()
                }
                withContext(Dispatchers.Main) {
                  chatModel.secondaryChatsContext.value = null
                }
              }
            }
            chatModel.activeCall.value?.let {
              withBGApi {
                chatModel.callManager.endCall(it)
              }
            }
          }
        }
      ) {
        PopopxTray()
        AppWindow(closedByError)
      }
    }
    if (!closedByError.value) break
  }
  exitProcess(0)
}

@Composable
private fun ApplicationScope.AppWindow(closedByError: MutableState<Boolean>) {
  // Creates file if not exists; comes with proper defaults
  val state = getStoredWindowState()
  val windowState: WindowState = rememberWindowState(
    placement = WindowPlacement.Floating,
    width = state.width.dp,
    height = state.height.dp,
    position = WindowPosition(state.x.dp, state.y.dp)
  )

  val storingJob: MutableState<Job> = remember { mutableStateOf(Job()) }
  LaunchedEffect(
    windowState.position.x.value,
    windowState.position.y.value,
    windowState.size.width.value,
    windowState.size.height.value
  ) {
    storingJob.value.cancel()
    storingJob.value = launch {
      delay(1000L)
      storeWindowState(
        WindowPositionSize(
          x = windowState.position.x.value.toInt(),
          y = windowState.position.y.value.toInt(),
          width = windowState.size.width.value.toInt(),
          height = windowState.size.height.value.toInt()
        )
      )
    }
  }

  popopxWindowState.windowState = windowState
  // moko resolves every string from Locale.getDefault() at composition time, and Compose skips
  // subtrees whose inputs did not change, so a language switch only lands when the composition
  // is rebuilt: the window content is keyed on the language tag below.
  val languageTag = rememberDesktopLanguageTag()
  if (remember { ChatController.appPrefs.appLanguage.state }.value != "") {
    // macOS runs undecorated with its own traffic-light cluster (PopopxWindowChrome) and
    // transparent: the native Liquid Glass backdrop (MacVibrancy) is an NSVisualEffectView in the
    // theme frame below the AWT view, and it can only show through per-pixel alpha. An effect view
    // inside the content view composites above the Metal layer and blanks the UI, so the content
    // view must stay a plain sibling above it. If the backdrop is not installed the shell keeps
    // painting its opaque wash, which is the proven white-screen-free fallback.
    Window(state = windowState, visible = popopxWindowState.windowVisible.value, icon = painterResource(MR.images.ic_popopx), undecorated = desktopPlatform.isMac(), transparent = desktopPlatform.isMac(), onCloseRequest = { handleCloseRequest(closedByError) }, onKeyEvent = {
      if (it.key == Key.Escape && it.type == KeyEventType.KeyUp) {
        popopxWindowState.backstack.lastOrNull()?.invoke() != null
      } else if (it.key == Key.W && it.type == KeyEventType.KeyDown && (it.isMetaPressed || it.isCtrlPressed)) {
        // The OS shortcut sheet advertises Ctrl+W / ⌘W; closing goes through the same handler as
        // the native close button so the close-behavior preference still applies.
        handleCloseRequest(closedByError)
        true
      } else {
        false
      }
    }, title = "POPOPX") {
      popopxWindowState.window = window
      LaunchedEffect(Unit) { onDesktopWindowCreated?.invoke(window) }
      DisposableEffect(Unit) {
        popopxQuitAction = { exitApplication() }
        onDispose { popopxQuitAction = null }
      }
      // Rebuilt from scratch when the language changes (see languageTag above), so the menu bar
      // and every screen re-resolve their moko strings against the new Locale in one pass.
      key(languageTag) {
        MenuBar {
          Menu("POPOPX") {
            Item(stringResource(MR.strings.shell_mb_settings), onClick = { PopopxDesktopHost.intents?.openSettings() }, shortcut = primaryShortcut(Key.Comma))
            Item(stringResource(MR.strings.shell_mb_linked_devices), onClick = { PopopxDesktopHost.intents?.openLinkedDevices() })
            Separator()
            Item(stringResource(MR.strings.shell_mb_quit, "POPOPX"), onClick = { quitPopopx() }, shortcut = primaryShortcut(Key.Q))
          }
          Menu(stringResource(MR.strings.shell_mb_file)) {
            Item(stringResource(MR.strings.shell_mb_new_connection), onClick = { PopopxDesktopHost.intents?.newConnection() }, shortcut = primaryShortcut(Key.N))
            Item(stringResource(MR.strings.shell_mb_search), onClick = { PopopxDesktopHost.intents?.openSearch() }, shortcut = primaryShortcut(Key.K))
          }
          Menu(stringResource(MR.strings.shell_mb_view)) {
            Item(stringResource(MR.strings.main_tab_messages), onClick = { PopopxDesktopHost.intents?.selectTab(0) }, shortcut = primaryShortcut(Key.One))
            Item(stringResource(MR.strings.main_tab_contacts), onClick = { PopopxDesktopHost.intents?.selectTab(1) }, shortcut = primaryShortcut(Key.Two))
            Item(stringResource(MR.strings.cabin_title), onClick = { PopopxDesktopHost.intents?.selectTab(2) }, shortcut = primaryShortcut(Key.Three))
            Item(stringResource(MR.strings.main_tab_discover), onClick = { PopopxDesktopHost.intents?.selectTab(3) }, shortcut = primaryShortcut(Key.Four))
            Item(stringResource(MR.strings.main_tab_me), onClick = { PopopxDesktopHost.intents?.selectTab(4) }, shortcut = primaryShortcut(Key.Five))
            Separator()
            Item(
              stringResource(if (PopopxDesktopHost.sidebarVisible) MR.strings.shell_mb_hide_sidebar else MR.strings.shell_mb_show_sidebar),
              onClick = { PopopxDesktopHost.intents?.toggleSidebar() },
              shortcut = primaryShortcut(Key.S, alt = true),
            )
          }
        }
        AppScreen()
      }
      if (popopxWindowState.openDialog.isAwaiting) {
        FileDialogChooser(
          title = "POPOPX",
          isLoad = true,
          params = popopxWindowState.openDialog.params,
          onResult = {
            popopxWindowState.openDialog.onResult(it.firstOrNull())
          }
        )
      }

      if (popopxWindowState.openMultipleDialog.isAwaiting) {
        FileDialogChooser(
          title = "POPOPX",
          isLoad = true,
          params = popopxWindowState.openMultipleDialog.params,
          onResult = {
            popopxWindowState.openMultipleDialog.onResult(it)
          }
        )
      }

      if (popopxWindowState.saveDialog.isAwaiting) {
        FileDialogChooser(
          title = "POPOPX",
          isLoad = false,
          params = popopxWindowState.saveDialog.params,
          onResult = { popopxWindowState.saveDialog.onResult(it.firstOrNull()) }
        )
      }
      val toasts = remember { popopxWindowState.toasts }
      val toast = toasts.firstOrNull()
      if (toast != null) {
        POPOPXTheme {
          Box(Modifier.fillMaxSize().padding(bottom = 20.dp), contentAlignment = Alignment.BottomCenter) {
            Text(
              escapedHtmlToAnnotatedString(toast.first, LocalDensity.current),
              Modifier.background(MaterialTheme.colors.primary, RoundedCornerShape(100)).padding(vertical = 5.dp, horizontal = 10.dp),
              color = MaterialTheme.colors.onPrimary,
              style = MaterialTheme.typography.body1
            )
          }
        }
        // Shows toast in insertion order with preferred delay per toast. New one will be shown once previous one expires
        LaunchedEffect(toast, toasts.size) {
          delay(toast.second)
          popopxWindowState.toasts.removeFirstOrNull()
        }
      }
      var windowFocused by remember { popopxWindowState.windowFocused }
      val showCallView = ChatModel.showCallView.value
      LaunchedEffect(windowFocused, showCallView) {
        val delay = ChatController.appPrefs.laLockDelay.get()
        if (!windowFocused && !showCallView && ChatModel.showAuthScreen.value && delay > 0) {
          delay(delay * 1000L)
          // Trigger auth state check when delay ends (and if it ends)
          AppLock.recheckAuthState()
        }
      }
      LaunchedEffect(Unit) {
        window.addWindowFocusListener(object: WindowFocusListener {
          override fun windowGainedFocus(p0: WindowEvent?) {
            windowFocused = true
            AppLock.recheckAuthState()
          }

          override fun windowLostFocus(p0: WindowEvent?) {
            windowFocused = false
            AppLock.appWasHidden()
            // The copilot's release-on-background rule: no weights held, no confirm card survives
            // against a calendar the user changed while this window was not in front.
            chat.popopx.common.copilot.PopopxEcoAssistantHost.enteredBackground()
          }
        })
      }
      // Last sibling so it overlays every screen, including onboarding and full-screen modals.
      if (desktopPlatform.isMac()) PopopxWindowChrome(window)
    }
  }
  // Reload all strings in all @Composable's after language change at runtime
  if (remember { ChatController.appPrefs.developerTools.state }.value && remember { ChatController.appPrefs.terminalAlwaysVisible.state }.value && remember { ChatController.appPrefs.appLanguage.state }.value != "") {
    var hiddenUntilRestart by remember { mutableStateOf(false) }
    if (!hiddenUntilRestart) {
      val cWindowState = rememberWindowState(placement = WindowPlacement.Floating, width = DEFAULT_START_MODAL_WIDTH * fontSizeSqrtMultiplier, height =
      768.dp)
      Window(state = cWindowState, onCloseRequest = { hiddenUntilRestart = true }, title = stringResource(MR.strings.chat_console)) {
        val data = remember { ModalData() }
        POPOPXTheme {
          CompositionLocalProvider(LocalAppBarHandler provides data.appBarHandler) {
            ModalView({ hiddenUntilRestart = true }) {
              TerminalView(true)
            }
            ModalManager.floatingTerminal.showInView()
            DisposableEffect(Unit) {
              onDispose {
                ModalManager.floatingTerminal.closeModals()
              }
            }
          }
        }
      }
    }
  }
}

// macOS delivers ⌘Q and the native app-menu Quit as an AWT quit request, not as a window close, so
// without this handler the VM exited directly and skipped the single quit path the menu item, the
// tray and the Settings button share. The handler deliberately does not answer with performQuit():
// quitPopopx() ends the application and showApp() exits the VM only after composition teardown.
private fun installQuitHandler() {
  if (!desktopPlatform.isMac()) return
  if (!Desktop.isDesktopSupported()) return
  val desktop = Desktop.getDesktop()
  if (!desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) return
  desktop.setQuitHandler { _, _ -> quitPopopx() }
}

// Window-close policy (red dot, ⌘W). macOS ⌘Q is not routed here — it arrives at the QuitHandler
// installed in showApp() and exits through quitPopopx() like every other user-facing quit.
private fun ApplicationScope.handleCloseRequest(closedByError: MutableState<Boolean>) {
  // Crash dispatch — bypass user-facing policy and exit; outer loop will restart.
  if (closedByError.value) {
    quitPopopx()
    return
  }
  val pref = ChatController.appPrefs.closeBehavior
  when (pref.get()) {
    CloseBehavior.Quit -> quitPopopx()
    CloseBehavior.MinimizeToTray -> if (trayIsAvailable && singleInstanceLock) {
      popopxWindowState.windowVisible.value = false
    } else quitPopopx()
    CloseBehavior.Ask -> if (trayIsAvailable && singleInstanceLock) {
      requestCloseBehavior()
    } else {
      // Tray unavailable — Minimize is not a real option; remember Quit and exit.
      pref.set(CloseBehavior.Quit)
      quitPopopx()
    }
  }
}

fun showWindow() {
  popopxWindowState.windowVisible.value = true
  popopxWindowState.window?.apply {
    // During a crash restart this is the disposed window, and showing it would bring it back.
    if (!isDisplayable) return
    // Clear ICONIFIED so a minimized window un-minimizes; preserves MAXIMIZED_BOTH
    // when set. toFront() alone does not un-minimize on any AWT platform.
    extendedState = extendedState and Frame.ICONIFIED.inv()
    // The window is made visible before the activation below; the next recomposition would be too late.
    isVisible = true
    toFront()
    requestFocus()
    if (desktopPlatform.isLinux()) requestX11Activation(this)
  }
}

/**
 * macOS window chrome for the undecorated window: three traffic-light dots and a drag strip in the
 * rail's top-left corner. It sits at the Window root so the pairing gate, the legacy wizard and the
 * workbench all keep window controls; the strip tracks the rail's top inset (76 × 44 dp) so it never
 * shadows controls in the list or chat columns.
 *
 * Detail follows windows.md's window-state contract as far as a Compose-drawn frame can: the dots
 * turn gray when the window is not key and reveal their glyphs on hover, each keeps a 20 × 20 dp
 * hit target around the 12 dp visual (accessibility.md desktop minimum), and every dot carries a
 * screen-reader label because the glyph is decorative.
 */
@Composable
private fun PopopxWindowChrome(window: ComposeWindow) {
  val density = LocalDensity.current.density
  val windowKey by popopxWindowState.windowFocused
  // With the sidebar hidden there is no empty rail header to host the strip, so it shrinks to the
  // dots cluster and floats over the list column like a unified title bar would.
  val hasRail = PopopxDesktopHost.sidebarVisible
  Box(Modifier.size(width = if (hasRail) 76.dp else 64.dp, height = if (hasRail) 44.dp else 28.dp)) {
    // Drag surface doubles as the title bar; double-click zooms like a native title bar.
    Box(
      Modifier
        .fillMaxSize()
        .pointerInput(window) {
          detectDragGestures { change, drag ->
            change.consume()
            val loc = window.location
            window.location = Point(
              loc.x + (drag.x / density).roundToInt(),
              loc.y + (drag.y / density).roundToInt(),
            )
          }
        }
        .pointerInput(window) {
          detectTapGestures(onDoubleTap = { toggleZoom(window) })
        }
    )
    Row(
      Modifier.padding(start = 10.dp, top = 6.dp),
      horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
      TrafficLight(0xFFFF5F57, windowKey, "×", stringResource(MR.strings.desktop_window_close)) {
        window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING))
      }
      TrafficLight(0xFFFEBC2E, windowKey, "−", stringResource(MR.strings.desktop_window_minimize)) {
        window.extendedState = window.extendedState or Frame.ICONIFIED
      }
      TrafficLight(0xFF28C840, windowKey, "+", stringResource(MR.strings.desktop_window_zoom)) { toggleZoom(window) }
    }
  }
}

@Composable
private fun TrafficLight(color: Long, active: Boolean, glyph: String, label: String, onClick: () -> Unit) {
  val interaction = remember { MutableInteractionSource() }
  val hovered by interaction.collectIsHoveredAsState()
  Box(
    Modifier
      .size(20.dp)
      .hoverable(interaction)
      .clip(RoundedCornerShape(4.dp))
      .clickable(
        interactionSource = interaction,
        indication = null,
        onClick = onClick,
      )
      .semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier
        .size(12.dp)
        .clip(CircleShape)
        .background(if (active) androidx.compose.ui.graphics.Color(color) else androidx.compose.ui.graphics.Color(0xFF4C4C55)),
      contentAlignment = Alignment.Center,
    ) {
      if (hovered) {
        Text(
          glyph,
          fontSize = 8.sp,
          lineHeight = 8.sp,
          fontWeight = FontWeight.Bold,
          color = androidx.compose.ui.graphics.Color(0x66000000),
        )
      }
    }
  }
}

private fun toggleZoom(window: ComposeWindow) {
  window.extendedState = if (window.extendedState and Frame.MAXIMIZED_BOTH != 0) Frame.NORMAL else Frame.MAXIMIZED_BOTH
}

class PopopxWindowState {
  lateinit var windowState: WindowState
  val backstack = mutableStateListOf<() -> Unit>()
  val openDialog = DialogState<File?>()
  val openMultipleDialog = DialogState<List<File>>()
  val saveDialog = DialogState<File?>()
  val toasts = mutableStateListOf<Pair<String, Long>>()
  var windowFocused = mutableStateOf(true)
  val windowVisible = mutableStateOf(true)
  var window: ComposeWindow? = null
}

data class DialogParams(
  val filename: String? = null,
  val allowMultiple: Boolean = false,
  val fileFilter: ((File?) -> Boolean)? = null,
  val fileFilterDescription: String = "",
)

class DialogState<T> {
  private var onResult: CompletableDeferred<T>? by mutableStateOf(null)
  var params = DialogParams()
  val isAwaiting get() = onResult != null

  suspend fun awaitResult(params: DialogParams = DialogParams()): T {
    onResult = CompletableDeferred()
    this.params = params
    val result = onResult!!.await()
    onResult = null
    return result
  }

  fun onResult(result: T) = onResult!!.complete(result)
}
