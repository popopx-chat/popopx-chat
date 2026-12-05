package chat.popopx.common

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.ui.unit.dp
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
import java.awt.Frame
import java.awt.Point
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.io.File
import kotlin.math.roundToInt
import kotlin.system.exitProcess

val popopxWindowState = PopopxWindowState()

/**
 * Set by the :desktop module before showApp(): lets it apply the native window backdrop without
 * shared code depending on macOS classes.
 */
var onDesktopWindowCreated: ((ComposeWindow) -> Unit)? = null

fun showApp() {
  // Probe SystemTray off the EDT — the lazy's first read would otherwise block the
  // EDT during composition; JDK-8322750's GNOME detection forks a subprocess.
  trayIsAvailable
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
  // Reload all strings in all @Composable's after language change at runtime
  if (remember { ChatController.appPrefs.appLanguage.state }.value != "") {
    // macOS runs undecorated with its own traffic-light cluster (PopopxWindowChrome) but NOT
    // transparent: on macOS 27/JDK 21 the Metal layer of the AWT view composites under any native
    // subview (measured with lldb: an NSVisualEffectView added at NSWindowOrderingModeBelow still
    // covers the whole Compose surface), so translucency can only ever paint a blank pane. An
    // opaque window with the shell-drawn wash is the deterministic rendering path.
    Window(state = windowState, visible = popopxWindowState.windowVisible.value, icon = painterResource(MR.images.ic_popopx), undecorated = desktopPlatform.isMac(), transparent = false, onCloseRequest = { handleCloseRequest(closedByError) }, onKeyEvent = {
      if (it.key == Key.Escape && it.type == KeyEventType.KeyUp) {
        popopxWindowState.backstack.lastOrNull()?.invoke() != null
      } else {
        false
      }
    }, title = "POPOPX") {
      popopxWindowState.window = window
      LaunchedEffect(Unit) { onDesktopWindowCreated?.invoke(window) }
      MenuBar {
        Menu("POPOPX") {
          Item("Settings…", onClick = { PopopxDesktopHost.intents?.openSettings() }, shortcut = KeyShortcut(Key.Comma, meta = true))
          Separator()
          Item("Quit POPOPX", onClick = { exitApplication() }, shortcut = KeyShortcut(Key.Q, meta = true))
        }
        Menu("File") {
          Item("New Connection", onClick = { PopopxDesktopHost.intents?.newConnection() }, shortcut = KeyShortcut(Key.N, meta = true))
          Item("Search…", onClick = { PopopxDesktopHost.intents?.openSearch() }, shortcut = KeyShortcut(Key.K, meta = true))
        }
        Menu("View") {
          Item("Messages", onClick = { PopopxDesktopHost.intents?.selectTab(0) }, shortcut = KeyShortcut(Key.One, meta = true))
          Item("Contacts", onClick = { PopopxDesktopHost.intents?.selectTab(1) }, shortcut = KeyShortcut(Key.Two, meta = true))
          Item("Cabin", onClick = { PopopxDesktopHost.intents?.selectTab(2) }, shortcut = KeyShortcut(Key.Three, meta = true))
          Item("Discover", onClick = { PopopxDesktopHost.intents?.selectTab(3) }, shortcut = KeyShortcut(Key.Four, meta = true))
          Item("Me", onClick = { PopopxDesktopHost.intents?.selectTab(4) }, shortcut = KeyShortcut(Key.Five, meta = true))
        }
      }
      AppScreen()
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

// Not invoked for macOS Cmd+Q — that goes through AWT's default QuitHandler and
// exits the process directly. Intentional: Cmd+Q is canonical "always quit" on macOS.
private fun ApplicationScope.handleCloseRequest(closedByError: MutableState<Boolean>) {
  // Crash dispatch — bypass user-facing policy and exit; outer loop will restart.
  if (closedByError.value) {
    exitApplication()
    return
  }
  val pref = ChatController.appPrefs.closeBehavior
  when (pref.get()) {
    CloseBehavior.Quit -> exitApplication()
    CloseBehavior.MinimizeToTray -> if (trayIsAvailable && singleInstanceLock) {
      popopxWindowState.windowVisible.value = false
    } else exitApplication()
    CloseBehavior.Ask -> if (trayIsAvailable && singleInstanceLock) {
      requestCloseBehavior()
    } else {
      // Tray unavailable — Minimize is not a real option; remember Quit and exit.
      pref.set(CloseBehavior.Quit)
      exitApplication()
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
 * workbench all keep window controls; the strip is narrow (92 dp) so it never shadows controls in
 * the list or chat columns.
 */
@Composable
private fun PopopxWindowChrome(window: ComposeWindow) {
  val density = LocalDensity.current.density
  Box(Modifier.size(width = 76.dp, height = 28.dp)) {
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
      Modifier.padding(start = 14.dp, top = 9.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      TrafficLight(0xFFFF5F57) {
        window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING))
      }
      TrafficLight(0xFFFEBC2E) {
        window.extendedState = window.extendedState or Frame.ICONIFIED
      }
      TrafficLight(0xFF28C840) { toggleZoom(window) }
    }
  }
}

@Composable
private fun TrafficLight(color: Long, onClick: () -> Unit) {
  Box(
    Modifier
      .size(12.dp)
      .clip(CircleShape)
      .background(androidx.compose.ui.graphics.Color(color))
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onClick,
      )
  )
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
