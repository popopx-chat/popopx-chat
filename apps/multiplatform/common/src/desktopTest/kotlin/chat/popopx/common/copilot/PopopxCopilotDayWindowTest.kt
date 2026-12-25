package chat.popopx.common.copilot

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 「今天有什么安排」「查日历」「我的日程」「what's on my calendar」 — the day-less queries that used to
 * answer "no window" — read the whole of today; a clock keeps its precise hour; and a booking verb with
 * a clock still books instead of being downgraded to a question.
 */
class PopopxDayWindowQueryTest {
  private val engine = PopopxDeterministicEngine()

  private fun window(input: String): Pair<String, String> {
    val envelope = engine.parse(input, FIXTURE_FACTS)
    val call = envelope.calls.singleOrNull() as? EcoGetAvailability
      ?: fail("expected one availability call from: $input, got ${envelope.calls} (failure=${envelope.failure}, reasoning=${envelope.reasoning})")
    return call.from to call.to
  }

  @Test
  fun daylessQuestionsReadTheWholeOfToday() {
    val today = "2026-11-26T00:00" to "2026-11-27T00:00"
    assertEquals(today, window("今天有什么安排"))
    assertEquals(today, window("查日历"))
    assertEquals(today, window("我的日程"))
    assertEquals(today, window("what's on my calendar"))
    assertEquals(today, window("今天有安排吗"))
    assertEquals(today, window("/查空闲"), "a bare /查空闲 reads today, never 'no window'")
  }

  @Test
  fun namedDaysKeepTheirWholeDayWindow() {
    val tomorrow = "2026-11-27T00:00" to "2026-11-28T00:00"
    assertEquals(tomorrow, window("明天有什么安排"))
    assertEquals(tomorrow, window("明天有安排吗"))
    assertEquals(tomorrow, window("/查空闲 明天"))
  }

  @Test
  fun clockedQuestionsKeepTheirPreciseWindow() {
    assertEquals("2026-11-26T15:00" to "2026-11-26T16:00", window("今天下午三点有什么安排"))
    assertEquals("2026-11-27T15:00" to "2026-11-27T16:00", window("what's on my calendar tomorrow at 3pm"))
  }

  @Test
  fun aBookingVerbWithAClockStillBooks() {
    // 「加个日程」「安排会议」 must not be read as availability questions — that is the hijack the
    // question branch's shape guards exist to prevent.
    listOf(
      "加个日程 明天下午3点",
      "安排一个会议明天下午3点",
      "schedule a meeting tomorrow at 10am",
    ).forEach { input ->
      val call = engine.parse(input, FIXTURE_FACTS).calls.singleOrNull()
      assertTrue(call is EcoProposeCreate, "$input must book, got $call")
    }
  }
}

/** The planner answers with the call's own window as data, and the bar localizes it from that data. */
class PopopxScheduleAnswerTest {
  private val thursday = EcoDate(2026, 11, 26)
  private val busy = listOf(
    PopopxEcoBusySlot(at(THURSDAY, 9), at(THURSDAY, 10)),
    PopopxEcoBusySlot(at(THURSDAY, 12), at(THURSDAY, 13)),
    // Outside a Thursday window: must be clipped away, so the answer describes the day asked about.
    PopopxEcoBusySlot(at(FRIDAY, 9), at(FRIDAY, 10)),
  )

  @Test
  fun theAnswerDescribesTheCallsOwnWindow() {
    val plan = PopopxEcoPlanner.plan(
      EcoGetAvailability("2026-11-26T00:00", "2026-11-27T00:00"),
      FIXTURE_FACTS,
      busy,
    ) as PopopxEcoPlan.Answer
    val schedule = assertNotNull(plan.schedule)
    assertEquals("2026-11-26T00:00", schedule.from.isoLocal())
    assertEquals("2026-11-27T00:00", schedule.to.isoLocal())
    assertEquals(2, schedule.busy.size, "the Friday slot is outside the window: ${schedule.busy}")
    assertTrue(plan.text.contains("2026-11-26T09:00"), plan.text)
  }

  @Test
  fun theLocalizedSummarySpeaksTheDayAndTheRanges() {
    val zh = PopopxEcoScheduleLabels(
      today = "今天",
      tomorrow = "明天",
      free = "%1\$s没有安排",
      busy = "%1\$s有 %2\$d 项安排：%3\$s",
      joiner = "、",
    )
    val day = PopopxEcoPlanner.plan(EcoGetAvailability("2026-11-26T00:00", "2026-11-27T00:00"), FIXTURE_FACTS, busy) as PopopxEcoPlan.Answer
    assertEquals(
      "今天有 2 项安排：09:00–10:00、12:00–13:00",
      popopxEcoScheduleSummary(assertNotNull(day.schedule), zh, today = thursday),
    )

    val free = PopopxEcoPlanner.plan(EcoGetAvailability("2026-11-27T00:00", "2026-11-28T00:00"), FIXTURE_FACTS) as PopopxEcoPlan.Answer
    assertEquals("明天没有安排", popopxEcoScheduleSummary(assertNotNull(free.schedule), zh, today = thursday))

    // A clock-scoped window keeps its hour in the label; an ISO day stands in for days the labels lack words for.
    val clocked = PopopxEcoPlanner.plan(EcoGetAvailability("2026-11-26T15:00", "2026-11-26T16:00"), FIXTURE_FACTS) as PopopxEcoPlan.Answer
    assertEquals("今天 15:00–16:00没有安排", popopxEcoScheduleSummary(assertNotNull(clocked.schedule), zh, today = thursday))
    val later = PopopxEcoPlanner.plan(EcoGetAvailability("2026-11-30T00:00", "2026-12-01T00:00"), FIXTURE_FACTS) as PopopxEcoPlan.Answer
    assertEquals("2026-11-30没有安排", popopxEcoScheduleSummary(assertNotNull(later.schedule), zh, today = thursday))
  }
}

/**
 * The two onMessage repairs: the availability turn reads THE WINDOW THE QUESTION NAMED (today's
 * whole day, not now..+24h), and a calendar turn without the OS permission asks for it instead of
 * answering over a calendar it could not read.
 */
class PopopxAssistantWindowAndPermissionTest {
  private class FakeCalendar(
    var granted: Boolean,
    private val events: List<PopopxRawCalendarEvent> = emptyList(),
  ) : PopopxEcoCalendarAccess {
    val windows = ArrayList<Pair<Long, Long>>()

    override suspend fun rawEvents(windowStartEpochMinutes: Long, windowEndEpochMinutes: Long): List<PopopxRawCalendarEvent> {
      windows.add(windowStartEpochMinutes to windowEndEpochMinutes)
      return events
    }

    override suspend fun resolveEventId(words: String, windowStartEpochMinutes: Long, windowEndEpochMinutes: Long): String? = null
    override suspend fun apply(write: PopopxCalendarWrite): Boolean = true
    override fun permissionsGranted(): Boolean = granted
  }

  private fun assistant(calendar: PopopxEcoCalendarAccess) =
    PopopxEcoAssistant(PopopxEcoAssistantState(), calendar)

  @Test
  fun withoutPermissionTheTurnAsksForItInsteadOfAnsweringNothingScheduled() = runBlocking {
    val calendar = FakeCalendar(granted = false)
    val reply = assistant(calendar).onMessage("今天有什么安排", emptyList())
    assertTrue(reply.permissionsNeeded, "the platform must open the system dialog")
    assertNull(reply.schedule)
    assertNull(reply.text)
    assertTrue(reply.proposals.isEmpty())
    assertTrue(calendar.windows.isEmpty(), "the calendar must not be read blind: ${calendar.windows}")
  }

  @Test
  fun aGrantedTurnReadsTheWholeOfTodayNotTheNextTwentyFourHours() = runBlocking {
    val startOfToday = popopxToday().ordinal * 1_440L
    val calendar = FakeCalendar(
      granted = true,
      events = listOf(PopopxRawCalendarEvent(startOfToday + 600, startOfToday + 660, "standup", "", emptyList(), "")),
    )
    val reply = assistant(calendar).onMessage("今天有什么安排", emptyList())
    assertFalse(reply.permissionsNeeded)
    assertEquals(
      listOf(startOfToday to startOfToday + 1_440L),
      calendar.windows,
      "the question names today, so the calendar read is today 00:00–24:00",
    )
    val schedule = assertNotNull(reply.schedule)
    assertEquals(listOf(PopopxEcoBusySlot(startOfToday + 600, startOfToday + 660)), schedule.busy)
    assertTrue(schedule.busy.none { it.startEpochMinutes == 600L }, "busy slots are epoch minutes, not offsets")
  }
}
