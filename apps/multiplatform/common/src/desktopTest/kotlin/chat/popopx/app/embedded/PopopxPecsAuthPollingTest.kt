package chat.popopx.app.embedded

import chat.popopx.common.embedded.PopopxPecsAuthLine
import chat.popopx.common.embedded.PopopxPecsAuthPollOutcome
import chat.popopx.common.embedded.PopopxPecsAuthPolling
import chat.popopx.common.embedded.PopopxPecsAuthState
import chat.popopx.common.embedded.PopopxPecsAuthStatus
import chat.popopx.common.embedded.PopopxPecsBleEvent
import chat.popopx.common.embedded.PopopxPecsBleEventKind
import chat.popopx.common.embedded.PopopxPecsBleEventSink
import chat.popopx.common.embedded.PopopxPecsBleLink
import chat.popopx.common.embedded.PopopxPecsBleSession
import chat.popopx.common.embedded.PopopxPecsCredential
import chat.popopx.common.embedded.PopopxPecsMessage
import chat.popopx.common.embedded.PopopxPecsPairOffer
import chat.popopx.common.embedded.PopopxPecsRevocationList
import chat.popopx.common.embedded.PopopxPecsSessionHandle
import chat.popopx.common.embedded.line
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

// The v0.3 auth status contract as the UI consumes it: the six wire bytes map to the six presented
// labels (RECEIVED/STORED on the wire are the brief's RECEIVING/COMMITTING), an unknown future
// state is never APPLIED, and the 500 ms / 20 s poll reports settlement, a neutral timeout, or an
// unreadable characteristic — never a fabricated verdict. Cancelling the caller stops the poll.

private fun status(state: PopopxPecsAuthState?, letter: Int = 0, text: String = ""): PopopxPecsAuthStatus =
  PopopxPecsAuthStatus(state, state?.wire ?: 9, letter, text)

private class FakeLink(private val read: suspend (Int) -> PopopxPecsAuthStatus) : PopopxPecsBleLink {
  var reads = 0
  override val address = "fake"
  override suspend fun readOffer(): PopopxPecsPairOffer = error("unused")
  override suspend fun writeAuthorization(credential: PopopxPecsCredential) = error("unused")
  override suspend fun readAuthorizationStatus(): PopopxPecsAuthStatus = read(reads++)
  override suspend fun writeRevocationList(list: PopopxPecsRevocationList) = error("unused")
  override fun openSession(
    scope: CoroutineScope,
    session: PopopxPecsBleSession,
    timeoutMs: Long,
    onActive: () -> Unit,
    onMessage: (PopopxPecsMessage) -> Unit,
    onEnded: (Throwable?) -> Unit,
  ): PopopxPecsSessionHandle = error("unused")
  override fun close() {}
}

class PopopxPecsAuthPollingTest {
  @Test
  fun everyWireStateHasItsPresentedLabelAndUnknownIsNeverApplied() {
    assertEquals(PopopxPecsAuthLine.IDLE, status(PopopxPecsAuthState.IDLE).line())
    assertEquals(PopopxPecsAuthLine.RECEIVING, status(PopopxPecsAuthState.RECEIVED).line())
    assertEquals(PopopxPecsAuthLine.VERIFYING, status(PopopxPecsAuthState.VERIFYING).line())
    assertEquals(PopopxPecsAuthLine.COMMITTING, status(PopopxPecsAuthState.STORED).line())
    assertEquals(PopopxPecsAuthLine.APPLIED, status(PopopxPecsAuthState.APPLIED).line())
    assertEquals(PopopxPecsAuthLine.FAILED, status(PopopxPecsAuthState.FAILED).line())
    val unknown = status(null)
    assertEquals(PopopxPecsAuthLine.UNKNOWN, unknown.line())
    assertFalse(unknown.isTerminal, "an unknown state is not terminal, so polling keeps its window")
    assertFalse(PopopxPecsAuthLine.UNKNOWN == PopopxPecsAuthLine.APPLIED, "unknown must never present as success")
    assertTrue(status(PopopxPecsAuthState.APPLIED).isTerminal)
    assertTrue(status(PopopxPecsAuthState.FAILED).isTerminal)
  }

  @Test
  fun thePollSettlesOnTheDevicesAppliedVerdict() = runBlocking {
    val sequence = listOf(
      status(PopopxPecsAuthState.RECEIVED),
      status(PopopxPecsAuthState.VERIFYING),
      status(PopopxPecsAuthState.STORED),
      status(PopopxPecsAuthState.APPLIED, text = "credential stored"),
    )
    val link = FakeLink { i -> sequence[minOf(i, sequence.lastIndex)] }
    val outcome = PopopxPecsAuthPolling.awaitSettled(link, timeoutMs = 5_000, intervalMs = 1)
    val settled = assertIs<PopopxPecsAuthPollOutcome.Settled>(outcome)
    assertEquals(PopopxPecsAuthState.APPLIED, settled.status.state)
    assertEquals("credential stored", settled.status.text)
    assertEquals(4, link.reads, "the poll must stop reading at the terminal state")
  }

  @Test
  fun thePollSettlesOnFailedAsATerminalRejection() = runBlocking {
    val link = FakeLink { status(PopopxPecsAuthState.FAILED, letter = 3) }
    val settled = assertIs<PopopxPecsAuthPollOutcome.Settled>(
      PopopxPecsAuthPolling.awaitSettled(link, timeoutMs = 5_000, intervalMs = 1),
    )
    assertEquals(PopopxPecsAuthLine.FAILED, settled.status.line())
    assertEquals(1, link.reads)
  }

  @Test
  fun aWindowWithoutATerminalStateIsANeutralTimeoutNotARejection() = runBlocking {
    val events = ArrayList<PopopxPecsBleEvent>()
    val sink = PopopxPecsBleEventSink { events.add(it) }
    val link = FakeLink { status(PopopxPecsAuthState.STORED, letter = 1, text = "still committing") }
    val started = System.currentTimeMillis()
    val outcome = PopopxPecsAuthPolling.awaitSettled(link, timeoutMs = 150, intervalMs = 10, sink = sink, generation = 42)
    val elapsed = System.currentTimeMillis() - started
    val timedOut = assertIs<PopopxPecsAuthPollOutcome.TimedOut>(outcome)
    assertEquals(3, timedOut.last?.state?.wire, "the last observed state is carried")
    assertTrue(elapsed >= 150, "the full window must elapse before a timeout ($elapsed ms)")
    assertTrue(link.reads >= 2, "a timeout is a window, not a single read ($link.reads)")
    assertEquals(1, events.size, "one AUTH_POLL_TIMEOUT event")
    assertEquals(PopopxPecsBleEventKind.AUTH_POLL_TIMEOUT, events[0].kind)
    assertEquals(42, events[0].generation)
    assertTrue(events[0].detail == "last=3", "detail is the last wire byte only: ${events[0].detail}")
  }

  @Test
  fun anUnreadableCharacteristicEndsThePollAsReadFailedNotAsADeviceVerdict() = runBlocking {
    val link = FakeLink { i ->
      if (i == 0) status(PopopxPecsAuthState.VERIFYING) else throw IllegalStateException("link dropped")
    }
    val outcome = PopopxPecsAuthPolling.awaitSettled(link, timeoutMs = 5_000, intervalMs = 1)
    val failed = assertIs<PopopxPecsAuthPollOutcome.ReadFailed>(outcome)
    assertEquals(2, failed.last?.state?.wire, "the last readable state is kept for the UI")
    assertTrue(failed.cause is IllegalStateException)
  }

  @Test
  fun cancellingTheCallerStopsThePollInsteadOfPollingOn() = runBlocking {
    val link = FakeLink { status(PopopxPecsAuthState.RECEIVED) }
    val job = launch(Dispatchers.Default) {
      PopopxPecsAuthPolling.awaitSettled(link, timeoutMs = 60_000, intervalMs = 60_000)
    }
    delay(100)
    val started = System.currentTimeMillis()
    job.cancelAndJoin()
    val elapsed = System.currentTimeMillis() - started
    assertTrue(job.isCancelled)
    assertTrue(elapsed < 5_000, "cancelAndJoin must not wait out the 60 s poll delay ($elapsed ms)")
    assertTrue(link.reads <= 2, "no reads after cancellation ($link.reads)")
  }
}
