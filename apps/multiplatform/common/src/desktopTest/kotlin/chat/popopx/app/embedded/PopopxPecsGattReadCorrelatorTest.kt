package chat.popopx.app.embedded

import chat.popopx.common.embedded.PopopxPecsGattReadCorrelator
import chat.popopx.common.embedded.PopopxPecsGattReadCorrelator.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The pure gate behind `readValue`: exactly one ACCEPT per outstanding read, duplicates and
// foreign-characteristic replies classified instead of consumed, no callback accepted with no
// request, no second concurrent read, and two links can never borrow each other's replies.

private const val OFFER = "00005ec5-0000-1000-8000-00805f9b34fb"
private const val AUTH = "00005ec6-0000-1000-8000-00805f9b34fb"
private const val OTHER_LINK_OFFER = "ffffffff-0000-1000-8000-00805f9b34fb"

class PopopxPecsGattReadCorrelatorTest {
  @Test
  fun theAwaitedReplyIsAcceptedExactlyOnce() {
    val gate = PopopxPecsGattReadCorrelator()
    assertTrue(gate.begin(OFFER))
    assertTrue(gate.isBusy())
    assertEquals(Verdict.ACCEPT, gate.classify(OFFER))
    assertEquals(Verdict.DUPLICATE, gate.classify(OFFER), "the platform owed exactly one callback")
    assertEquals(Verdict.DUPLICATE, gate.classify(OFFER))
    gate.finish()
    assertFalse(gate.isBusy())
    assertEquals(Verdict.IDLE, gate.classify(OFFER), "after completion a stray callback has no request")
  }

  @Test
  fun aSiblingCharacteristicIsForeignWhileAReadIsOutstanding() {
    val gate = PopopxPecsGattReadCorrelator()
    assertTrue(gate.begin(OFFER))
    assertEquals(Verdict.FOREIGN, gate.classify(AUTH))
    // The foreign reply must not consume the slot for the real one.
    assertEquals(Verdict.ACCEPT, gate.classify(OFFER))
    gate.finish()
    assertEquals(Verdict.IDLE, gate.classify(AUTH))
  }

  @Test
  fun noCallbackIsAcceptedWithoutAnOutstandingRequest() {
    val gate = PopopxPecsGattReadCorrelator()
    assertEquals(Verdict.IDLE, gate.classify(OFFER), "pre-issue callback")
    assertTrue(gate.begin(OFFER))
    gate.finish()
    assertEquals(Verdict.IDLE, gate.classify(OFFER), "post-completion callback")
  }

  @Test
  fun aSecondConcurrentReadIsRefusedUntilFinish() {
    val gate = PopopxPecsGattReadCorrelator()
    assertTrue(gate.begin(OFFER))
    assertFalse(gate.begin(AUTH), "no two reads may be in flight together")
    assertFalse(gate.begin(OFFER))
    // The refusal must not have disturbed the outstanding request.
    assertEquals(Verdict.ACCEPT, gate.classify(OFFER))
    gate.finish()
    assertTrue(gate.begin(AUTH), "the gate reopens after finish")
    assertEquals(Verdict.ACCEPT, gate.classify(AUTH))
    gate.finish()
  }

  @Test
  fun finishIsSafeWhenIdleAndResetsTheDeliveredFlag() {
    val gate = PopopxPecsGattReadCorrelator()
    gate.finish()
    gate.finish()
    assertFalse(gate.isBusy())
    assertTrue(gate.begin(OFFER))
    assertEquals(Verdict.ACCEPT, gate.classify(OFFER))
    gate.finish()
    assertTrue(gate.begin(OFFER), "a new read on the same characteristic reopens the gate")
    assertEquals(Verdict.ACCEPT, gate.classify(OFFER), "acceptance is per-begin, not per-characteristic-forever")
    gate.finish()
  }

  @Test
  fun twoLinksCannotBorrowEachOthersReplies() {
    val first = PopopxPecsGattReadCorrelator()
    val second = PopopxPecsGattReadCorrelator()
    assertTrue(first.begin(OFFER))
    assertTrue(second.begin(OFFER), "the same UUID on another link is another link's request")
    // A callback carrying the retired link's UUID is foreign on the live one, and vice versa.
    assertEquals(Verdict.FOREIGN, first.classify(OTHER_LINK_OFFER))
    assertEquals(Verdict.FOREIGN, second.classify(OTHER_LINK_OFFER))
    assertEquals(Verdict.ACCEPT, first.classify(OFFER))
    assertEquals(Verdict.ACCEPT, second.classify(OFFER))
    // Retiring one link does not reopen or close the other.
    first.finish()
    assertEquals(Verdict.IDLE, first.classify(OFFER))
    assertEquals(Verdict.DUPLICATE, second.classify(OFFER))
    second.finish()
  }
}
