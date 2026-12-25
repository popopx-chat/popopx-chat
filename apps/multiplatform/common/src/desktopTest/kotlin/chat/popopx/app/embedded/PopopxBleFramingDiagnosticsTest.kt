package chat.popopx.app.embedded

import chat.popopx.common.embedded.PopopxPecsBleEvent
import chat.popopx.common.embedded.PopopxPecsBleEventKind
import chat.popopx.common.embedded.PopopxPecsBleFraming
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// The TX reassembler's observable resynchronisation (the profile reader "resynchronises on the next
// length prefix") and the fixed diagnostics catalogue: one kind per observable transport step, no
// free-form codes, and every event carries a generation so a late callback is visibly older.

private fun frame(bytes: Int, seed: Int = 1): ByteArray = ByteArray(bytes) { (seed + it).toByte() }

class PopopxBleFramingDiagnosticsTest {
  @Test
  fun aBadLengthPrefixIsCountedAndTheNextPrefixResynchronises() {
    val reassembler = PopopxPecsBleFraming.Reassembler()
    assertEquals(0, reassembler.invalidPrefixResets)
    assertTrue(reassembler.offer(byteArrayOf(0xFF.toByte(), 0xFF.toByte())).isEmpty())
    assertEquals(1, reassembler.invalidPrefixResets, "an out-of-window length word discards the buffer")
    assertFalse(reassembler.hasPartialUnit(), "nothing is left partial after a reset")

    val unit = assertNotNull(PopopxPecsBleFraming.encode(frame(40)))
    val frames = reassembler.offer(unit)
    assertEquals(1, frames.size, "the reader resynchronises on the next length prefix")
    assertEquals(1, reassembler.invalidPrefixResets, "a good unit is not a reset")
  }

  @Test
  fun aPartialUnitIsVisibleUntilItCompletes() {
    val reassembler = PopopxPecsBleFraming.Reassembler()
    val unit = assertNotNull(PopopxPecsBleFraming.encode(frame(100)))
    val chunks = assertNotNull(PopopxPecsBleFraming.split(unit, 20))
    assertTrue(chunks.size > 2)
    assertEquals(emptyList<ByteArray>(), reassembler.offer(chunks[0]))
    assertTrue(reassembler.hasPartialUnit(), "a headless fragment must be visible to the disconnect path")
    assertEquals(100, reassembler.expectedFrameBytes)
    for (chunk in chunks.drop(1).dropLast(1)) reassembler.offer(chunk)
    val frames = reassembler.offer(chunks.last())
    assertEquals(1, frames.size)
    assertFalse(reassembler.hasPartialUnit())
    assertEquals(-1, reassembler.expectedFrameBytes)
  }

  @Test
  fun theEventCatalogueIsTheFixedTransportSet() {
    assertEquals(
      listOf(
        PopopxPecsBleEventKind.TX_QUEUED,
        PopopxPecsBleEventKind.TX_COMPLETED,
        PopopxPecsBleEventKind.TX_QUEUE_FULL,
        PopopxPecsBleEventKind.TX_SUBMIT_FAILED,
        PopopxPecsBleEventKind.TX_TIMEOUT,
        PopopxPecsBleEventKind.READ_TIMEOUT,
        PopopxPecsBleEventKind.RX_FRAGMENT_RECEIVED,
        PopopxPecsBleEventKind.RX_REASSEMBLY_COMPLETED,
        PopopxPecsBleEventKind.RX_REASSEMBLY_FAILED,
        PopopxPecsBleEventKind.RECONNECT_STARTED,
        PopopxPecsBleEventKind.RECONNECT_COMPLETED,
        PopopxPecsBleEventKind.STALE_CALLBACK_IGNORED,
        PopopxPecsBleEventKind.AUTH_POLL_TIMEOUT,
      ),
      PopopxPecsBleEventKind.entries,
    )
    val event = PopopxPecsBleEvent(PopopxPecsBleEventKind.TX_COMPLETED, 7, "5ec50002 20B")
    assertEquals("ble#7 TX_COMPLETED 5ec50002 20B", event.toString())
    assertEquals("ble#7 RX_REASSEMBLY_FAILED", PopopxPecsBleEvent(PopopxPecsBleEventKind.RX_REASSEMBLY_FAILED, 7).toString())
  }
}
