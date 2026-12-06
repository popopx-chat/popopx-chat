package chat.popopx.app.health

import chat.popopx.app.cfgsec.cfgSettings
import chat.popopx.common.health.POPOPX_HEALTH_LINK_TEMPLATE
import chat.popopx.common.health.POPOPX_HEALTH_MAX_ENTRIES
import chat.popopx.common.health.POPOPX_HEALTH_SLOT_CT
import chat.popopx.common.health.POPOPX_HEALTH_SLOT_IV
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_LINK
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_MANUAL
import chat.popopx.common.health.POPOPX_HEALTH_SOURCE_SHARE
import chat.popopx.common.health.PopopxHealthAdvice
import chat.popopx.common.health.PopopxHealthBrief
import chat.popopx.common.health.PopopxHealthBriefStore
import chat.popopx.common.health.PopopxHealthVault
import chat.popopx.common.health.popopxExtractHealthBrief
import chat.popopx.common.health.popopxHealthAdviceFor
import chat.popopx.common.health.popopxHealthBriefFromLink
import chat.popopx.common.health.popopxHealthDecode
import chat.popopx.common.health.popopxHealthYesterday
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The three user-driven intake channels of the local health briefing share one contract: hostile
// input (any installed app can ACTION_SEND, any browser can open a popopx: link) must come back as
// null, never as a throw; a machine link with one wrong field is refused whole; a noisy shared
// text loses only the offending metric. The ledger half runs against an in-process settings bag —
// the desktop seal is a passthrough by design, the AES-256-GCM claim is the phone build's and is
// verified on the device, while these tests pin the vault/store mechanics around that seam.

class PopopxHealthTest {
  // 2026-12-06T12:00:00Z — the fixture clock every relative date below is measured against.
  private val now = 1_796_558_400_000L

  private val validQuery = "v=1&steps=8432&hr=62&sleep_min=452&date=2026-12-05"

  private fun link(query: String) = "popopx://health-brief?$query"

  // MARK: - channel A: the macro deep link

  @Test
  fun theRealLinkShapesParse() {
    val full = assertNotNull(popopxHealthBriefFromLink(link(validQuery), now))
    assertEquals("2026-12-05", full.date)
    assertEquals(8432, full.steps)
    assertEquals(62, full.restingHrBpm)
    assertEquals(452, full.sleepMinutes)
    assertEquals(POPOPX_HEALTH_SOURCE_LINK, full.source)
    assertEquals(now, full.importedAtMs)

    assertEquals(5210, assertNotNull(popopxHealthBriefFromLink(link("v=1&steps=5210"), now)).steps)
    assertEquals(58, assertNotNull(popopxHealthBriefFromLink(link("v=1&hr=58"), now)).restingHrBpm)
    assertEquals(455, assertNotNull(popopxHealthBriefFromLink(link("v=1&sleep_min=455"), now)).sleepMinutes)

    // Omitted date means "yesterday", computed in local time from the same clock.
    assertEquals(popopxHealthYesterday(now), assertNotNull(popopxHealthBriefFromLink(link("v=1&steps=1"), now)).date)

    // A producer may add its own keys; they are skipped, not fatal.
    assertEquals(8432, assertNotNull(popopxHealthBriefFromLink(link("$validQuery&from=tasker"), now)).steps)

    // Leading BOM / zero-width characters from a copy-paste survive.
    assertNotNull(popopxHealthBriefFromLink("\uFEFF\u200B" + link(validQuery), now))

    // The template the briefing page copies must stay a parseable link.
    val template = assertNotNull(popopxHealthBriefFromLink(POPOPX_HEALTH_LINK_TEMPLATE, now))
    assertEquals(8432, template.steps)
    assertEquals("2026-12-05", template.date)
  }

  @Test
  fun hostileLinksAreRefusedNotCrashed() {
    assertNull(popopxHealthBriefFromLink(link(validQuery.replace("v=1", "v=2")), now))
    assertNull(popopxHealthBriefFromLink(link(validQuery.replace("v=1&", "")), now))
    assertNull(popopxHealthBriefFromLink("POPOPX://health-brief?$validQuery", now))
    assertNull(popopxHealthBriefFromLink("https://popopx.chat/health-brief?$validQuery", now))
    assertNull(popopxHealthBriefFromLink("popopx://device-pair?$validQuery", now))
    assertNull(popopxHealthBriefFromLink("popopx://health-briefevil?$validQuery", now))
    assertNull(popopxHealthBriefFromLink("popopx://health-brief@evil.example/?$validQuery", now))
    assertNull(popopxHealthBriefFromLink("popopx://health-brief", now))
    assertNull(popopxHealthBriefFromLink("\u0000" + link(validQuery), now))

    assertNull(popopxHealthBriefFromLink(link("v=1&steps=0"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&steps=-3"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&steps=abc"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&steps=200001"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&hr=19"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&hr=251"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&hr=x"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&sleep_min=0"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&sleep_min=1441"), now))
    // No metric at all is not a briefing.
    assertNull(popopxHealthBriefFromLink(link("v=1&date=2026-12-05"), now))
    // A broken number beside a good one refuses the whole link.
    assertNull(popopxHealthBriefFromLink(link("v=1&steps=8432&hr=999"), now))

    assertNull(popopxHealthBriefFromLink(link("v=1&steps=8432&date=2026-02-30"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&steps=8432&date=2999-01-01"), now))
    assertNull(popopxHealthBriefFromLink(link("v=1&steps=8432&date=2024-01-01"), now))
    // A bare trailing escape is illegal URI syntax; URLDecoder'd fields too.
    assertNull(popopxHealthBriefFromLink(link("v=1&steps=8432%"), now))
  }

  // MARK: - channels B/C: shared or pasted summaries

  @Test
  fun healthAppSummariesExtractInAllThreeShapes() {
    val cn = assertNotNull(
      popopxExtractHealthBrief("今日步数：8432 步\n静息心率：62 次/分\n睡眠：7小时32分", POPOPX_HEALTH_SOURCE_SHARE, now)
    )
    assertTrue(cn.strong)
    assertEquals(8432, cn.brief.steps)
    assertEquals(62, cn.brief.restingHrBpm)
    assertEquals(452, cn.brief.sleepMinutes)
    assertEquals(POPOPX_HEALTH_SOURCE_SHARE, cn.brief.source)

    val en = assertNotNull(
      popopxExtractHealthBrief("Steps: 8,432\nResting heart rate: 62 bpm\nSleep: 7 h 32 m", POPOPX_HEALTH_SOURCE_SHARE, now)
    )
    assertTrue(en.strong)
    assertEquals(8432, en.brief.steps)
    assertEquals(62, en.brief.restingHrBpm)
    assertEquals(452, en.brief.sleepMinutes)

    val json = assertNotNull(
      popopxExtractHealthBrief(
        """{"steps":8432,"restingHeartRate":62,"sleepMinutes":452,"date":"2026-12-05"}""",
        POPOPX_HEALTH_SOURCE_SHARE,
        now,
      )
    )
    assertTrue(json.strong)
    assertEquals(8432, json.brief.steps)
    assertEquals("2026-12-05", json.brief.date)

    val jsonStrings = assertNotNull(
      popopxExtractHealthBrief("""{"steps":"8432","hr":"62"}""", POPOPX_HEALTH_SOURCE_SHARE, now)
    )
    assertTrue(jsonStrings.strong)
    assertEquals(8432, jsonStrings.brief.steps)

    // One metric is a sentence, not a summary — extractable on the paste path, not strong enough
    // for the share channel to keep the text out of the composer.
    val weak = assertNotNull(popopxExtractHealthBrief("Steps: 5432 today", POPOPX_HEALTH_SOURCE_MANUAL, now))
    assertFalse(weak.strong)
    assertEquals(5432, weak.brief.steps)

    // Minutes-only Chinese sleep is read as minutes.
    val minutes = assertNotNull(popopxExtractHealthBrief("睡眠：452分钟", POPOPX_HEALTH_SOURCE_MANUAL, now))
    assertEquals(452, minutes.brief.sleepMinutes)

    assertNull(popopxExtractHealthBrief("Let's meet at 19:30 and walk to the station", POPOPX_HEALTH_SOURCE_SHARE, now))
    assertNull(popopxExtractHealthBrief("   ", POPOPX_HEALTH_SOURCE_SHARE, now))
  }

  @Test
  fun noisySharedTextLosesOnlyTheOffendingMetric() {
    val extraction = assertNotNull(
      popopxExtractHealthBrief("steps 999999999, heart rate 62", POPOPX_HEALTH_SOURCE_SHARE, now)
    )
    assertNull(extraction.brief.steps)
    assertEquals(62, extraction.brief.restingHrBpm)
    assertFalse(extraction.strong)

    // An impossible date falls back to yesterday instead of failing the extraction.
    val badDate = assertNotNull(popopxExtractHealthBrief("date 2026-13-40 steps 5000 hr 60", POPOPX_HEALTH_SOURCE_SHARE, now))
    assertEquals(popopxHealthYesterday(now), badDate.brief.date)
  }

  // MARK: - on-device advice

  @Test
  fun adviceFollowsTheDocumentedThresholds() {
    fun steps(n: Int) = popopxHealthAdviceFor(PopopxHealthBrief(date = "2026-12-05", steps = n))
    assertEquals(listOf(PopopxHealthAdvice.STEPS_LOW), steps(3999))
    assertEquals(listOf(PopopxHealthAdvice.STEPS_STEADY), steps(4000))
    assertEquals(listOf(PopopxHealthAdvice.STEPS_STEADY), steps(7999))
    assertEquals(listOf(PopopxHealthAdvice.STEPS_GREAT), steps(8000))

    fun sleep(n: Int) = popopxHealthAdviceFor(PopopxHealthBrief(date = "2026-12-05", sleepMinutes = n))
    assertEquals(listOf(PopopxHealthAdvice.SLEEP_SHORT), sleep(359))
    assertEquals(listOf(PopopxHealthAdvice.SLEEP_OK), sleep(360))
    assertEquals(listOf(PopopxHealthAdvice.SLEEP_OK), sleep(539))
    assertEquals(listOf(PopopxHealthAdvice.SLEEP_LONG), sleep(540))

    fun hr(n: Int) = popopxHealthAdviceFor(PopopxHealthBrief(date = "2026-12-05", restingHrBpm = n))
    assertEquals(emptyList<PopopxHealthAdvice>(), hr(100))
    assertEquals(listOf(PopopxHealthAdvice.HR_ELEVATED), hr(101))
  }

  // MARK: - the sealed ledger

  private fun freshStore(settings: com.russhwolf.settings.Settings = cfgSettings()) =
    PopopxHealthBriefStore(PopopxHealthVault(settings), nowMs = { now }) to settings

  @Test
  fun theVaultRoundTripsAndReplacesTheSameDate() {
    val (store, settings) = freshStore()
    val saved = store.save(PopopxHealthBrief(date = "2026-12-05", steps = 8432, restingHrBpm = 62, sleepMinutes = 452))
    assertEquals(1, saved.size)
    // The store stamps the import time and both slots exist (opaque or not depends on the seal).
    assertEquals(now, saved.first().importedAtMs)
    assertNotNull(settings.getStringOrNull(POPOPX_HEALTH_SLOT_CT))
    assertNotNull(settings.getStringOrNull(POPOPX_HEALTH_SLOT_IV))

    // A re-push of the same date replaces the row — the automation firing twice is one morning.
    val replaced = store.save(PopopxHealthBrief(date = "2026-12-05", steps = 9001))
    assertEquals(1, replaced.size)
    assertEquals(9001, store.readAll().first().steps)
  }

  @Test
  fun theLedgerKeepsAMonthAndDropsTheOldest() {
    val (store, _) = freshStore()
    val dates = (1..31).map { "2026-01-%02d".format(it) } + listOf("2025-12-31")
    for (date in dates) {
      store.save(PopopxHealthBrief(date = date, steps = 1000))
    }
    val all = store.readAll()
    assertEquals(POPOPX_HEALTH_MAX_ENTRIES, all.size)
    // Newest first by civil date; the oldest two fell off.
    assertEquals("2026-01-31", all.first().date)
    assertEquals("2026-01-02", all.last().date)
    assertFalse(all.any { it.date == "2026-01-01" })
  }

  @Test
  fun clearRemovesTheSlotsAndUnreadableStateReadsAsEmpty() {
    val (store, settings) = freshStore()
    store.save(PopopxHealthBrief(date = "2026-12-05", steps = 8432))
    store.clear()
    assertNull(settings.getStringOrNull(POPOPX_HEALTH_SLOT_CT))
    assertNull(settings.getStringOrNull(POPOPX_HEALTH_SLOT_IV))
    assertEquals(emptyList(), store.readAll())

    // A ciphertext that is not what this device wrote reads as "no briefings", never an error.
    settings.putString(POPOPX_HEALTH_SLOT_CT, "%%%not-base64%%%")
    settings.putString(POPOPX_HEALTH_SLOT_IV, "AAAA")
    assertEquals(emptyList(), store.readAll())

    settings.putString(POPOPX_HEALTH_SLOT_CT, base64("not a ledger"))
    assertEquals(emptyList(), store.readAll())
  }

  @Test
  fun ledgerDecodeSkipsBrokenRowsInsteadOfLosingTheRest() {
    val good = """{"date":"2026-12-05","steps":8432,"source":"link"}"""
    val badDate = """{"date":"2026-13-40","steps":8432}"""
    val noMetric = """{"date":"2026-12-04"}"""
    val outOfBounds = """{"date":"2026-12-03","steps":999999999,"restingHrBpm":62}"""
    val decoded = popopxHealthDecode("[$good,$badDate,$noMetric,$outOfBounds]")
    assertEquals(2, decoded.size)
    assertEquals("2026-12-05", decoded[0].date)
    // The out-of-range metric is dropped, the believable one survives.
    assertNull(decoded[1].steps)
    assertEquals(62, decoded[1].restingHrBpm)
  }

  private fun base64(text: String): String =
    java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
}
