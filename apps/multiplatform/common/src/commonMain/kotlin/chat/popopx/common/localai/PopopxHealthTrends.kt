package chat.popopx.common.localai

import chat.popopx.common.health.PopopxHealthBrief
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The trends card's deterministic half: what CAN be said about the sealed health ledger without a
 * model. The rules tier is feature-owned on purpose (see [PopopxLocalAIRouter]) — this object
 * produces numbers, the UI localizes them, and the MNN tier only ever gets to polish the prose.
 *
 * The windowing mirrors the iOS card: at least [MIN_DAYS] distinct days inside a [WINDOW_DAYS]-day
 * window anchored on the newest row (NOT on today — a ledger that went quiet for two weeks must
 * still describe itself instead of showing an empty "recent" window), with deltas against the
 * equally-sized window before it when that window has enough days to mean something.
 */
data class PopopxHealthTrendFacts(
  val windowDays: Int,
  val previousDays: Int,
  val previousSampledDays: Int,
  val sampledDays: Int,
  val avgSteps: Int?,
  val stepsDeltaPct: Int?,
  val avgSleepMinutes: Int?,
  val sleepDeltaPct: Int?,
  val avgRestingHrBpm: Int?,
  val hrDeltaPct: Int?,
  val latestDate: String,
)

object PopopxHealthTrends {
  const val MIN_DAYS = 2
  const val WINDOW_DAYS = 7

  fun facts(briefs: List<PopopxHealthBrief>): PopopxHealthTrendFacts? {
    val dated = briefs.mapNotNull { brief ->
      popopxHealthEpochDay(brief.date)?.let { it to brief }
    }
    if (dated.isEmpty()) return null
    // One row per day: the store already enforces that, but a ledger written by an older build
    // may not have; the newest import wins for the day.
    val byDay = dated.groupBy { it.first }.mapValues { (_, rows) ->
      rows.maxByOrNull { it.second.importedAtMs }!!.second
    }
    val anchor = byDay.keys.max()
    val currentDays = (anchor - WINDOW_DAYS + 1..anchor).filter { byDay.containsKey(it) }
    if (currentDays.size < MIN_DAYS) return null
    val previousDays = (anchor - 2L * WINDOW_DAYS + 1..anchor - WINDOW_DAYS).filter { byDay.containsKey(it) }
    val current = currentDays.map { byDay.getValue(it) }
    val previous = previousDays.map { byDay.getValue(it) }

    val avgSteps = average(current) { it.steps }
    val prevSteps = average(previous) { it.steps }
    val avgSleep = average(current) { it.sleepMinutes }
    val prevSleep = average(previous) { it.sleepMinutes }
    val avgHr = average(current) { it.restingHrBpm }
    val prevHr = average(previous) { it.restingHrBpm }
    // Deltas only against a window that is itself representative — two lonely days are a hint,
    // not a baseline.
    val prevUsable = previousDays.size >= MIN_DAYS

    return PopopxHealthTrendFacts(
      windowDays = WINDOW_DAYS,
      previousDays = WINDOW_DAYS,
      previousSampledDays = previousDays.size,
      sampledDays = currentDays.size,
      avgSteps = avgSteps,
      stepsDeltaPct = if (prevUsable) deltaPct(avgSteps, prevSteps) else null,
      avgSleepMinutes = avgSleep,
      sleepDeltaPct = if (prevUsable) deltaPct(avgSleep, prevSleep) else null,
      avgRestingHrBpm = avgHr,
      hrDeltaPct = if (prevUsable) deltaPct(avgHr, prevHr) else null,
      latestDate = byDay.getValue(anchor).date,
    )
  }

  private fun average(rows: List<PopopxHealthBrief>, metric: (PopopxHealthBrief) -> Int?): Int? {
    val values = rows.mapNotNull(metric)
    if (values.isEmpty()) return null
    return (values.sum().toDouble() / values.size.toDouble()).toInt()
  }

  private fun deltaPct(current: Int?, previous: Int?): Int? {
    if (current == null || previous == null || previous <= 0) return null
    return ((current - previous) * 100.0 / previous).toInt()
  }
}

private val popopxTrendDateFormat: SimpleDateFormat
  get() = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }

/** Local civil date → epoch day. Null for anything that is not a real `yyyy-MM-dd` day. */
fun popopxHealthEpochDay(date: String): Long? = try {
  val parsed: Date = popopxTrendDateFormat.parse(date) ?: return null
  Math.floorDiv(parsed.time + 12L * 3_600_000L, 86_400_000L)
} catch (e: Exception) {
  null
}
