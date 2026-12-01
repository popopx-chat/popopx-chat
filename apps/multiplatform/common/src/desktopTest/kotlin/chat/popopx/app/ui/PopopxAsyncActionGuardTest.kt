package chat.popopx.app.ui

import chat.popopx.common.ui.components.PopopxAsyncActionGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The guard behind every network button. The two boundary behaviours are the defects it
// exists for: a double tap must not start a second request, and a failed or stuck request
// must not leave the button disabled forever.

class PopopxAsyncActionGuardTest {
  @Test
  fun beginIsExclusive() = runBlocking {
    val guard = PopopxAsyncActionGuard(this)
    assertTrue(guard.begin())
    assertFalse(guard.begin(), "a second tap while the first is in flight takes no lock")
    assertTrue(guard.isRunning)
    guard.finish()
    assertFalse(guard.isRunning)
    assertTrue(guard.begin(), "after the release the next tap must run")
  }

  @Test
  fun concurrentTapsOnlyTheFirstRuns() = runBlocking {
    val guard = PopopxAsyncActionGuard(this)
    var runs = 0
    val release = CompletableDeferred<Unit>()
    guard.launch {
      runs++
      release.await()
    }
    yield()
    assertTrue(guard.isRunning)
    guard.launch { runs++ }
    yield()
    assertEquals(1, runs, "the concurrent tap must not execute the action twice")
    release.complete(Unit)
    yield()
    assertFalse(guard.isRunning, "the guard releases when the action returns")
  }

  @Test
  fun aThrownActionReleasesTheGuard() = runBlocking {
    val guard = PopopxAsyncActionGuard(this)
    var runs = 0
    guard.launch {
      runs++
      error("boom")
    }
    yield()
    assertEquals(1, runs)
    assertFalse(guard.isRunning, "a thrown error must not strand the button")
    guard.launch { runs++ }
    yield()
    assertEquals(2, runs, "the next tap after a failure must still run")
    assertFalse(guard.isRunning)
  }

  @Test
  fun aStalledActionIsReleasedByTheTimeout() = runBlocking {
    val guard = PopopxAsyncActionGuard(this, timeoutMs = 50)
    guard.launch { delay(10_000) }
    delay(200)
    assertFalse(guard.isRunning, "the 15 s fallback (shortened here) must unlock the button")
  }
}
