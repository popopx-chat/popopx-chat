package chat.popopx.common.views.remote

import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.popopx.common.model.RemoteCtrlSession
import chat.popopx.common.model.UIRemoteCtrlSessionState
import chat.popopx.common.platform.BackHandler
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

// Two devices writing one end-to-end session fork the message ratchet, so a connected desktop
// takes the phone's UI away entirely: no swipe, no back, no modals — only disconnect remains.
object PopopxDesktopSessionLock {
  fun isLocked(session: RemoteCtrlSession?): Boolean = session?.active == true

  // Locale-independent elapsed clock: mm:ss, and h:mm:ss once an hour has passed.
  fun durationText(totalSeconds: Long): String {
    val s = if (totalSeconds < 0) 0L else totalSeconds
    val h = s / 3600
    val m = s % 3600 / 60
    val sec = s % 60
    return if (h > 0) "$h:${pad(m)}:${pad(sec)}" else "${pad(m)}:${pad(sec)}"
  }

  private fun pad(v: Long) = if (v < 10) "0$v" else "$v"
}

@Composable
fun DesktopSessionLockOverlay(session: RemoteCtrlSession, endpoint: String?) {
  val state = session.sessionState as? UIRemoteCtrlSessionState.Connected ?: return
  // Back is swallowed: leaving this screen while the desktop drives would reopen the second
  // writer this page exists to prevent.
  BackHandler(enabled = true) {}
  val started = remember(session) { TimeSource.Monotonic.markNow() }
  var elapsed by remember(session) { mutableStateOf(0L) }
  LaunchedEffect(session) {
    while (true) {
      elapsed = started.elapsedNow().inWholeSeconds
      delay(1000)
    }
  }
  Surface(Modifier.fillMaxSize(), color = MaterialTheme.colors.background) {
    Column(
      Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 48.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Spacer(Modifier.weight(1f))
      Icon(
        painterResource(MR.images.ic_lock),
        contentDescription = null,
        tint = MaterialTheme.colors.primary,
        modifier = Modifier.size(56.dp)
      )
      Spacer(Modifier.height(16.dp))
      Text(stringResource(MR.strings.desktop_session_lock_title), style = MaterialTheme.typography.h2)
      Spacer(Modifier.height(12.dp))
      Text(state.remoteCtrl.deviceViewName, style = MaterialTheme.typography.body1)
      if (!endpoint.isNullOrEmpty()) {
        Text(endpoint, style = MaterialTheme.typography.body1, color = MaterialTheme.colors.secondary)
      }
      Spacer(Modifier.height(8.dp))
      Text(
        generalGetString(MR.strings.desktop_session_lock_connected_for).format(PopopxDesktopSessionLock.durationText(elapsed)),
        style = MaterialTheme.typography.body1,
        color = MaterialTheme.colors.secondary
      )
      Spacer(Modifier.height(28.dp))
      Text(
        stringResource(MR.strings.desktop_session_lock_hint),
        style = MaterialTheme.typography.body1,
        textAlign = TextAlign.Center
      )
      Spacer(Modifier.weight(1f))
      Button(
        onClick = { showDisconnectDesktopAlert { ModalManager.closeAllModalsEverywhere() } },
        modifier = Modifier.fillMaxWidth().height(48.dp),
        colors = ButtonDefaults.buttonColors(backgroundColor = MaterialTheme.colors.primary)
      ) {
        Text(stringResource(MR.strings.disconnect_remote_host), color = MaterialTheme.colors.onPrimary)
      }
    }
  }
}
