package chat.popopx.app.remote

import chat.popopx.common.model.RemoteCtrlInfo
import chat.popopx.common.model.RemoteCtrlSession
import chat.popopx.common.model.UIRemoteCtrlSessionState
import chat.popopx.common.views.remote.PopopxDesktopSessionLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The desktop-takeover lock: the phone must be unusable exactly while a desktop drives the same
// end-to-end session, and return to normal the moment the session is torn down — by the phone or
// by the desktop. The predicate is what App.kt mounts the full-screen page on, so these cases are
// the closed loop the field test exercises: connected -> locked -> disconnect -> normal.

class PopopxDesktopSessionLockTest {
  private val mac = RemoteCtrlInfo(remoteCtrlId = 1, ctrlDeviceName = "Elliot's Mac", sessionState = null)

  private fun session(state: UIRemoteCtrlSessionState) =
    RemoteCtrlSession(ctrlAppInfo = null, appVersion = "2.3.0", sessionState = state)

  private fun connected() = session(UIRemoteCtrlSessionState.Connected(remoteCtrl = mac, sessionCode = "A1B2-C3D4"))

  @Test
  fun lockEngagesOnlyWhileConnected() {
    assertTrue(PopopxDesktopSessionLock.isLocked(connected()))
    for (state in listOf(
      UIRemoteCtrlSessionState.Starting,
      UIRemoteCtrlSessionState.Searching,
      UIRemoteCtrlSessionState.Found(remoteCtrl = mac, compatible = true),
      UIRemoteCtrlSessionState.Connecting(remoteCtrl_ = mac),
      UIRemoteCtrlSessionState.PendingConfirmation(remoteCtrl_ = mac, sessionCode = "A1B2-C3D4"),
    )) {
      assertFalse(PopopxDesktopSessionLock.isLocked(session(state)), state.toString())
    }
    assertFalse(PopopxDesktopSessionLock.isLocked(null))
  }

  @Test
  fun connectedLockDisconnectResumeLoop() {
    // Connected -> locked: the overlay is up and every normal screen is inaccessible.
    var current: RemoteCtrlSession? = connected()
    assertTrue(PopopxDesktopSessionLock.isLocked(current))
    // Tap disconnect (confirmed): disconnectDesktop()/the stopped event clear the session before
    // the root recomposes, and the overlay leaves with it.
    current = null
    assertFalse(PopopxDesktopSessionLock.isLocked(current))
    // A desktop-side quit takes the same path — the session is nulled by the event handler, the
    // lock lifts, and only the 「desktop has disconnected」 toast remains.
    current = connected()
    assertTrue(PopopxDesktopSessionLock.isLocked(current))
    current = null
    assertFalse(PopopxDesktopSessionLock.isLocked(current))
  }

  @Test
  fun durationTextFormatsAcrossBoundaries() {
    assertEquals("00:00", PopopxDesktopSessionLock.durationText(0))
    assertEquals("00:59", PopopxDesktopSessionLock.durationText(59))
    assertEquals("01:00", PopopxDesktopSessionLock.durationText(60))
    assertEquals("59:59", PopopxDesktopSessionLock.durationText(3599))
    assertEquals("1:00:00", PopopxDesktopSessionLock.durationText(3600))
    assertEquals("1:02:03", PopopxDesktopSessionLock.durationText(3723))
    // A negative sample only exists if the clock misbehaves; the display still must not show "-0:05".
    assertEquals("00:00", PopopxDesktopSessionLock.durationText(-5))
  }
}
