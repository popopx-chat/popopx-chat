package chat.popopx.app.newchat

import chat.popopx.common.model.ConnStatus
import chat.popopx.common.model.PendingContactConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The pending-connection flags that decide what the list row and the details page show, pinned as a
// table (ChatModel.kt:3479-3489 and :3435). `initiated` is the one that exposes the invitation link
// for re-sharing: on the details page it gates the QR / share / copy section, and on the list row it
// chooses the "you shared one-time link" waiting sentence from `description`.

class PopopxPendingConnectionStateTest {
  @Test
  fun theStatusInitiatedTable() {
    assertEquals(true, ConnStatus.New.initiated)
    assertEquals(false, ConnStatus.Prepared.initiated)
    assertEquals(false, ConnStatus.Joined.initiated)
    assertEquals(true, ConnStatus.Requested.initiated)
    assertEquals(true, ConnStatus.Accepted.initiated)
    // Terminal states answer nil: the row and the details page must not claim a direction anymore.
    assertNull(ConnStatus.SndReady.initiated)
    assertNull(ConnStatus.Ready.initiated)
    assertNull(ConnStatus.Deleted.initiated)
    assertNull(ConnStatus.Failed("boom").initiated)
  }

  @Test
  fun theConnectionIsInitiatedOnlyForItsOwnStatusAndNeverViaAContactUri() {
    assertTrue(PendingContactConnection.getSampleData(ConnStatus.New).initiated)
    assertTrue(PendingContactConnection.getSampleData(ConnStatus.Requested).initiated)
    assertFalse(PendingContactConnection.getSampleData(ConnStatus.Prepared).initiated)
    // A link opened against someone's contact address is never "our invitation", even when the
    // status alone would say so (`initiated && !viaContactUri`).
    assertTrue(PendingContactConnection.getSampleData(ConnStatus.Accepted, viaContactUri = true).viaContactUri)
    assertFalse(PendingContactConnection.getSampleData(ConnStatus.Accepted, viaContactUri = true).initiated)
    assertFalse(PendingContactConnection.getSampleData(ConnStatus.New, viaContactUri = true).initiated)
    // nil becomes false: nothing to share once the connection moved on.
    assertFalse(PendingContactConnection.getSampleData(ConnStatus.Ready).initiated)
    assertFalse(PendingContactConnection.getSampleData(ConnStatus.SndReady).initiated)
  }
}
