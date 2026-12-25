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
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.glass.GlisseGlassCard
import chat.popopx.common.ui.glass.GlissePillBadge
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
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
  var confirming by remember { mutableStateOf(false) }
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
      Modifier
        .fillMaxSize()
        .statusBarsPadding()
        .navigationBarsPadding()
        .padding(horizontal = 24.dp, vertical = PopopxSpace.l),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Spacer(Modifier.weight(1f))
      GlisseGlassCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 18.dp),
      ) {
        Column(
          Modifier.fillMaxWidth(),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.s),
        ) {
          Icon(
            painterResource(MR.images.ic_lock),
            contentDescription = null,
            tint = PopopxBrand,
            modifier = Modifier.size(56.dp)
          )
          Text(stringResource(MR.strings.desktop_session_lock_title), style = PopopxTypeScale.title2, textAlign = TextAlign.Center)
          GlissePillBadge(state.remoteCtrl.deviceViewName)
          if (!endpoint.isNullOrEmpty()) {
            Text(
              endpoint,
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
              textAlign = TextAlign.Center,
            )
          }
          Text(
            generalGetString(MR.strings.desktop_session_lock_connected_for).format(PopopxDesktopSessionLock.durationText(elapsed)),
            style = PopopxTypeScale.metric,
            color = MaterialTheme.colors.onSurface,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            stringResource(MR.strings.desktop_session_lock_hint),
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            textAlign = TextAlign.Center
          )
        }
      }
      Spacer(Modifier.weight(1f))
      PopopxPrimaryButton(
        text = stringResource(MR.strings.disconnect_remote_host),
        onClick = { confirming = true },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
      )
    }
  }
  // Local confirmation inside the lock layer: AlertManager lives under this root surface and would
  // be covered by the lock.
  if (confirming) {
    AlertDialog(
      onDismissRequest = { confirming = false },
      title = { Text(stringResource(MR.strings.disconnect_desktop_question)) },
      text = { Text(stringResource(MR.strings.only_one_device_can_work_at_the_same_time)) },
      confirmButton = {
        PopopxPrimaryButton(
          text = stringResource(MR.strings.disconnect_remote_host),
          onClick = {
            confirming = false
            disconnectDesktop { ModalManager.closeAllModalsEverywhere() }
          },
        )
      },
      dismissButton = {
        PopopxSecondaryButton(
          text = stringResource(MR.strings.cancel_verb),
          onClick = { confirming = false },
        )
      },
    )
  }
}
