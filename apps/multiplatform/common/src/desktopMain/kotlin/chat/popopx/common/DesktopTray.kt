package chat.popopx.common

import SectionItemView
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.*
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.CloseBehavior
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.desktopPlatform
import chat.popopx.common.platform.rememberDesktopLanguageTag
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.awt.AWTException
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage

// Probed once at startup. False on stock GNOME ≥ JDK 21.0.3 per JDK-8322750, and
// also when SystemTray.add() fails despite isSupported() returning true (an older
// JDK pattern Compose-MP does not catch). When false: the Appearance toggle is
// hidden, the first-close dialog is skipped (Ask migrates silently to Quit), and
// the close handler treats MinimizeToTray as Quit.
val trayIsAvailable: Boolean by lazy {
  if (!SystemTray.isSupported()) return@lazy false
  try {
    val tray = SystemTray.getSystemTray()
    val probe = TrayIcon(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB))
    tray.add(probe)
    tray.remove(probe)
    true
  } catch (e: AWTException) {
    Log.w(TAG, "SystemTray probe failed: ${e.stackTraceToString()}")
    false
  } catch (e: SecurityException) {
    Log.w(TAG, "SystemTray probe denied: ${e.stackTraceToString()}")
    false
  }
}

@Composable
fun ApplicationScope.PopopxTray() {
  if (!trayIsAvailable) return
  // macOS always keeps the status item: it is the menu-bar entry point for search, new connection
  // and settings. Other desktops keep the historical minimize-to-tray-only behaviour.
  if (!desktopPlatform.isMac() && remember { appPrefs.closeBehavior.state }.value != CloseBehavior.MinimizeToTray) return
  // Sum of per-profile unread (UserInfo.unreadCount, the same field UserPicker renders
  // per row). Skip muted profiles unless they're the active one.
  val unread by remember {
    derivedStateOf {
      ChatModel.users.sumOf {
        if (!it.user.showNtfs && !it.user.activeUser) 0 else it.unreadCount
      }
    }
  }
  val iconRes = if (unread > 0) {
    if (isInDarkTheme()) MR.images.ic_popopx_tray_dot_light else MR.images.ic_popopx_tray_dot
  } else {
    if (isInDarkTheme()) MR.images.ic_popopx_tray_light else MR.images.ic_popopx
  }
  // Reading the tag re-renders the tooltip and menu when the language changes, the same way the
  // window content is keyed on it.
  rememberDesktopLanguageTag()
  val tooltip =
    if (unread > 0) stringResource(MR.strings.tray_tooltip_unread, unread)
    else stringResource(MR.strings.tray_tooltip)
  Tray(
    icon = painterResource(iconRes),
    tooltip = tooltip,
    onAction = ::showWindow,
    menu = {
      Item(stringResource(MR.strings.tray_show), onClick = ::showWindow)
      Separator()
      Item(stringResource(MR.strings.shell_mb_search), onClick = { PopopxDesktopHost.intents?.openSearch() })
      Item(stringResource(MR.strings.shell_mb_new_connection), onClick = { PopopxDesktopHost.intents?.newConnection() })
      Item(stringResource(MR.strings.shell_mb_settings), onClick = { PopopxDesktopHost.intents?.openSettings() })
      Separator()
      Item(stringResource(MR.strings.tray_quit), onClick = { exitApplication() })
    }
  )
}

// Renders in the main app window via AlertManager (same surface as e.g. the link
// previews confirmation). Lambdas close over the calling ApplicationScope; if the
// app crashes while the dialog is open, the crash handler's alert replaces it, so
// stale closures never get clicked.
fun ApplicationScope.requestCloseBehavior() {
  val pref = appPrefs.closeBehavior
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = generalGetString(MR.strings.close_behavior_dialog_title),
    text = AnnotatedString(generalGetString(MR.strings.close_behavior_dialog_text)),
    buttons = {
      Column {
        SectionItemView({
          AlertManager.shared.hideAlert()
          pref.set(CloseBehavior.Quit)
          exitApplication()
        }) {
          Text(
            stringResource(MR.strings.close_behavior_dialog_close),
            Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
            color = Color.Red
          )
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
          pref.set(CloseBehavior.MinimizeToTray)
          popopxWindowState.windowVisible.value = false
        }) {
          Text(
            stringResource(MR.strings.close_behavior_dialog_minimize),
            Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
            color = MaterialTheme.colors.primary
          )
        }
      }
    }
  )
}
