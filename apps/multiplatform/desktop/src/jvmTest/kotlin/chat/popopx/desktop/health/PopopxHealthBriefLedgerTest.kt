package chat.popopx.desktop.health

import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.localai.PopopxLocalAiResult
import chat.popopx.common.localai.PopopxLocalAiRoute
import chat.popopx.common.localai.PopopxLocalAiRouteKind
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxHealthBriefLedgerTest {
  private val roots = ArrayList<File>()

  @AfterTest
  fun tearDown() {
    roots.forEach { it.deleteRecursively() }
  }

  private fun ledger(): PopopxHealthBriefLedger {
    val dir = kotlin.io.path.createTempDirectory("popopx-health-ledger").toFile()
    roots.add(dir)
    return PopopxHealthBriefLedger(File(dir, "desktop-health.json"))
  }

  private fun snapshot(day: String, updatedAtMs: Long, steps: Int? = 8_000) =
    PopopxHealthSnapshot(day = day, steps = steps, restingHeartRate = 58, sleepMinutes = 420, updatedAtMs = updatedAtMs)

  @Test
  fun acceptsNewerReadingsAndRejectsReplays() {
    val ledger = ledger()
    assertTrue(ledger.accept(snapshot("2026-12-07", 100)))
    assertFalse(ledger.accept(snapshot("2026-12-07", 100)), "an exact replay is a no-op")
    assertFalse(ledger.accept(snapshot("2026-12-07", 99)), "an older update loses")
    assertTrue(ledger.accept(snapshot("2026-12-07", 101)))
    assertEquals(101, ledger.latest?.updatedAtMs)
    assertEquals(1, ledger.snapshots.size)
  }

  @Test
  fun keepsOnlyFourteenDaysNewestFirst() {
    val ledger = ledger()
    for (day in 1..20) {
      assertTrue(ledger.accept(snapshot("2026-11-%02d".format(day), day.toLong())))
    }
    assertEquals(14, ledger.snapshots.size)
    assertEquals("2026-11-20", ledger.latest?.day)
    assertEquals(ledger.snapshots.sortedByDescending { it.day }, ledger.snapshots)
  }

  @Test
  fun dropsValuesOutsideTheirRangeButKeepsTheRest() {
    val ledger = ledger()
    val broken = PopopxHealthSnapshot(day = "2026-12-07", steps = 900_000, restingHeartRate = 55, updatedAtMs = 1)
    assertTrue(ledger.accept(broken))
    val stored = ledger.latest!!
    assertNull(stored.steps, "an impossible step count is dropped alone")
    assertEquals(55, stored.restingHeartRate)
    assertFalse(ledger.accept(PopopxHealthSnapshot(day = "2026-12-08", updatedAtMs = 2)), "nothing usable means nothing stored")
  }

  @Test
  fun aNewReadingInvalidatesThatDaysAnalysis() {
    val ledger = ledger()
    ledger.accept(snapshot("2026-12-07", 100))
    ledger.recordAnalysis("2026-12-07", PopopxLocalAiResult(
      "deep", PopopxLocalAiRoute(PopopxLocalAiRouteKind.Builtin, "Qwen3 1.7B (INT4)")
    ))
    assertNotNull(ledger.analysisFor("2026-12-07"))

    ledger.accept(snapshot("2026-12-07", 101, steps = 9_000))

    assertNull(ledger.analysisFor("2026-12-07"), "the analysis was written over old numbers")
  }

  @Test
  fun roundTripsThroughDiskAndClears() {
    val dir = kotlin.io.path.createTempDirectory("popopx-health-disk").toFile()
    roots.add(dir)
    val file = File(dir, "desktop-health.json")
    val first = PopopxHealthBriefLedger(file)
    first.accept(snapshot("2026-12-07", 100))
    first.recordAnalysis("2026-12-07", PopopxLocalAiResult(
      "分析文本", PopopxLocalAiRoute(PopopxLocalAiRouteKind.Extractive, "extractive")
    ))

    val second = PopopxHealthBriefLedger(file)
    assertEquals(1, second.snapshots.size)
    assertEquals(8_000, second.latest?.steps)
    assertEquals("分析文本", second.analysisFor("2026-12-07")?.text)
    assertEquals("Extractive", second.analysisFor("2026-12-07")?.routeKind)

    second.clear()
    val third = PopopxHealthBriefLedger(file)
    assertEquals(0, third.snapshots.size)
    assertEquals(0, third.analyses.size)
  }
}
