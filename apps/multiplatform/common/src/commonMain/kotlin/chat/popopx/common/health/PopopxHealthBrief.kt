package chat.popopx.common.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

// The local health briefing: yesterday's steps / resting heart rate / sleep, produced through one
// of four user-initiated channels — a `popopx://health-brief` VIEW link (MacroDroid, Tasker, 华为
// 智慧场景), a system ACTION_SEND text share out of a health app, the paste field on the Discover
// page, or the single Health Connect read behind `popopx://health/sync` (the launcher shortcut, a
// scanned code, or an automation) that the Android lane implements in MainActivity. That last
// channel is the ONLY reader of a health store: it reads read-only metrics once, at the moment the
// user invokes it, and never runs on its own — no background permission, no periodic worker, no
// service pull. The numbers only exist here because a person (or the read they triggered) put them
// into one of those four inputs.
//
// Both parsers take attacker-controlled text (any installed app can send an ACTION_SEND, any
// browser can open a popopx: link), so the same discipline as PopopxPecs.kt applies: strict field
// allowlist, hard bounds on every number, null — never a throw — for anything malformed.

const val POPOPX_HEALTH_HOST = "health-brief"

/** Upper bounds of a believable day. A value outside its range rejects the whole link (with no
 *  guessing): a step count of 0 or 2,000,001 is a broken producer, not a quiet day. */
const val POPOPX_HEALTH_MAX_STEPS = 200_000
const val POPOPX_HEALTH_MIN_HR = 20
const val POPOPX_HEALTH_MAX_HR = 250
const val POPOPX_HEALTH_MAX_SLEEP_MINUTES = 1_440

/** The ledger keeps a month of mornings; the oldest entry falls off the end. */
const val POPOPX_HEALTH_MAX_ENTRIES = 30

const val POPOPX_HEALTH_SOURCE_LINK = "link"
const val POPOPX_HEALTH_SOURCE_SHARE = "share"
const val POPOPX_HEALTH_SOURCE_MANUAL = "manual"

/** The provenance of a row the on-device sync wrote after a user-triggered Health Connect read. */
const val POPOPX_HEALTH_SOURCE_CONNECT = "connect"

/** The on-demand sync route (launcher shortcut / scanned code); reads once, never in the background. */
const val POPOPX_HEALTH_SYNC_LINK = "popopx://health/sync"
const val POPOPX_HEALTH_SYNC_HOST = "health"
const val POPOPX_HEALTH_SYNC_PATH = "/sync"

const val POPOPX_HEALTH_SEAL_ALIAS = "popopx.health.brief"

/** The example URL the briefing page shows and copies for MacroDroid / Tasker / 华为智慧场景. */
const val POPOPX_HEALTH_LINK_TEMPLATE =
  "popopx://health-brief?v=1&steps=8432&hr=62&sleep_min=452&date=2026-12-05"

@Serializable
data class PopopxHealthBrief(
  val date: String,
  val steps: Int? = null,
  val restingHrBpm: Int? = null,
  val sleepMinutes: Int? = null,
  val source: String = POPOPX_HEALTH_SOURCE_MANUAL,
  /** When the row was stored; stamped by the store, carried in the sealed ledger only. */
  val importedAtMs: Long = 0L,
) {
  val hasMetric: Boolean
    get() = steps != null || restingHrBpm != null || sleepMinutes != null
}

/** What the share channel extracted, and whether it was specific enough to interrupt the user. */
class PopopxHealthExtraction(val brief: PopopxHealthBrief, val strong: Boolean)

/**
 * The bus between the three intake channels and the import sheet App() renders. Same pattern as
 * the link-device card: whichever surface parsed the briefing first, the confirmation is one sheet.
 */
object PopopxHealthBriefRequests {
  var pending by mutableStateOf<PopopxHealthBrief?>(null)
}

// MARK: - dates

private fun popopxHealthDateFormat(): SimpleDateFormat =
  SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }

/** The civil date of yesterday, local time; the default for a briefing that omits `date`. */
fun popopxHealthYesterday(nowMs: Long): String =
  popopxHealthDateFormat().format(Date(nowMs - 86_400_000L))

/** The civil date of today, local time; the day an on-demand Health Connect read files its row under. */
fun popopxHealthToday(nowMs: Long): String =
  popopxHealthDateFormat().format(Date(nowMs))

/** True only for a real calendar day written exactly as yyyy-MM-dd (2026-02-30 is not a day). */
fun popopxHealthIsStrictDate(raw: String): Boolean {
  if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(raw)) return false
  val parsed = try {
    popopxHealthDateFormat().parse(raw)
  } catch (e: Exception) {
    return false
  } ?: return false
  return popopxHealthDateFormat().format(parsed) == raw
}

/**
 * A date a NEW briefing may carry: a real day, no more than a day into the future (phone clocks
 * disagree) and no older than a year. Anything else is refused rather than clamped — a briefing
 * filed under the wrong day is worse than one not filed at all.
 */
fun popopxHealthDate(raw: String?, nowMs: Long): String? {
  val text = raw?.trim() ?: return null
  if (!popopxHealthIsStrictDate(text)) return null
  val parsed = popopxHealthDateFormat().parse(text) ?: return null
  val span = parsed.time - nowMs
  if (span > 86_400_000L) return null
  if (span < -366L * 86_400_000L) return null
  return text
}

// MARK: - channel A: the macro deep link

private fun popopxHealthTrimmed(text: String): String =
  text.trim { it.isWhitespace() || it == '\uFEFF' || it == '\u200B' || it == '\u200C' || it == '\u200D' }

/**
 * `popopx://health-brief?v=1&steps=8432&hr=62&sleep_min=452&date=2026-12-05`
 *
 * `v` must be exactly `1`; at least one metric must be present; every present field must be a
 * positive number inside its believable range; `date` must be a real recent day (default: local
 * yesterday). Unknown query keys are skipped so a producer may add its own `&from=mackdroid`,
 * malformed escapes reject the whole link, and nothing here can throw on hostile input.
 */
fun popopxHealthBriefFromLink(text: String, nowMs: Long = System.currentTimeMillis()): PopopxHealthBrief? {
  val cleaned = popopxHealthTrimmed(text)
  if (!cleaned.startsWith("popopx://")) return null
  val uri = try {
    URI(cleaned)
  } catch (e: Exception) {
    return null
  }
  if (uri.scheme != "popopx" || uri.host != POPOPX_HEALTH_HOST) return null
  val rawQuery = uri.rawQuery ?: return null

  var version: String? = null
  var rawSteps: String? = null
  var rawHr: String? = null
  var rawSleep: String? = null
  var rawDate: String? = null
  for (pair in rawQuery.split("&")) {
    if (pair.isEmpty()) continue
    val eq = pair.indexOf('=')
    val key = if (eq < 0) pair else pair.substring(0, eq)
    val value = if (eq < 0) "" else pair.substring(eq + 1)
    val decoded = try {
      URLDecoder.decode(value, "UTF-8")
    } catch (e: Exception) {
      return null
    }
    when (key) {
      "v" -> version = decoded
      "steps" -> rawSteps = decoded
      "hr" -> rawHr = decoded
      "sleep_min" -> rawSleep = decoded
      "date" -> rawDate = decoded
      else -> {}
    }
  }
  if (version != "1") return null

  val steps = rawSteps?.let { it.toIntOrNull()?.takeIf { n -> n in 1..POPOPX_HEALTH_MAX_STEPS } }
  if (rawSteps != null && steps == null) return null
  val hr = rawHr?.let { it.toIntOrNull()?.takeIf { n -> n in POPOPX_HEALTH_MIN_HR..POPOPX_HEALTH_MAX_HR } }
  if (rawHr != null && hr == null) return null
  val sleep = rawSleep?.let { it.toIntOrNull()?.takeIf { n -> n in 1..POPOPX_HEALTH_MAX_SLEEP_MINUTES } }
  if (rawSleep != null && sleep == null) return null
  if (steps == null && hr == null && sleep == null) return null

  val date = if (rawDate == null) popopxHealthYesterday(nowMs) else (popopxHealthDate(rawDate, nowMs) ?: return null)
  return PopopxHealthBrief(
    date = date,
    steps = steps,
    restingHrBpm = hr,
    sleepMinutes = sleep,
    source = POPOPX_HEALTH_SOURCE_LINK,
    importedAtMs = nowMs,
  )
}

// MARK: - channel D: the on-demand on-device sync

/**
 * `popopx://health/sync` — the user's own tap (launcher shortcut, scanned code, automation) asking
 * the Android lane to read Health Connect ONCE and save what it finds. Matched here so every entry
 * that classifies attacker-controlled text (PopopxScanRouter) recognises the route instead of
 * calling it invalid, while the read itself stays on the Android side behind the platform seam.
 * Strict on scheme/host/path and tolerant of an extra query, like the health-brief parser: nothing
 * in this route can throw on hostile input.
 */
fun popopxHealthSyncFromLink(text: String): Boolean {
  val cleaned = popopxHealthTrimmed(text)
  if (!cleaned.startsWith("popopx://")) return false
  val uri = try {
    URI(cleaned)
  } catch (e: Exception) {
    return false
  }
  return uri.scheme == "popopx" && uri.host == POPOPX_HEALTH_SYNC_HOST && uri.path == POPOPX_HEALTH_SYNC_PATH
}

// MARK: - channels B/C: shared or pasted summaries

private class PopopxRawMetrics {
  var steps: Int? = null
  var restingHrBpm: Int? = null
  var sleepMinutes: Int? = null
  var date: String? = null
}

private val popopxHealthJson = Json { ignoreUnknownKeys = true }

private val stepsKeys = listOf("steps", "stepCount", "step_count", "totalSteps", "步数", "步數")
private val hrKeys =
  listOf("restingHeartRate", "restingHeartRateBpm", "resting_hr", "restingHr", "heartRate", "heart_rate", "avgHeartRate", "hr", "静息心率", "心率")
private val sleepKeys =
  listOf("sleepMinutes", "sleep_minutes", "sleepDurationMinutes", "sleepDuration", "sleep_min", "睡眠分钟", "睡眠时长分钟")
private val dateKeys = listOf("date", "day", "日期")

private fun JsonObject.popopxMetricInt(keys: List<String>): Int? {
  for (key in keys) {
    val primitive = this[key] as? JsonPrimitive ?: continue
    if (primitive.isString) {
      val number = primitive.content.replace(",", "").replace("，", "").trim().toIntOrNull() ?: continue
      return number
    }
    primitive.intOrNull?.let { return it }
  }
  return null
}

private fun popopxNumberGroup(group: String?): Int? = group?.replace(",", "")?.replace("，", "")?.trim()?.toIntOrNull()

private fun popopxRegexMetrics(body: String): PopopxRawMetrics {
  val metrics = PopopxRawMetrics()

  val stepsPatterns = listOf(
    Regex("(?:今日步数|总步数|步数|步數)\\s*[:：]?\\s*([\\d,，]+)"),
    Regex("(?i)\\bsteps?\\b\\s*[:：]?\\s*([\\d,]+)"),
    Regex("(?:走了|步行|行走)\\s*([\\d,，]+)\\s*步"),
    Regex("(?i)([\\d,]+)\\s*steps?\\b"),
    Regex("([\\d,，]{2,})\\s*步"),
  )
  for (pattern in stepsPatterns) {
    val n = popopxNumberGroup(pattern.find(body)?.groupValues?.get(1))
    if (n != null) {
      metrics.steps = n
      break
    }
  }

  val hrPatterns = listOf(
    Regex("(?:静息心率|平均心率|心率)\\s*[:：]?\\s*(\\d{1,3})"),
    Regex("(?i)(?:resting\\s+)?heart\\s*rate\\s*[:：]?\\s*(\\d{1,3})"),
    Regex("(?i)\\bhr\\s*[:：]?\\s*(\\d{1,3})\\b"),
  )
  for (pattern in hrPatterns) {
    val n = popopxNumberGroup(pattern.find(body)?.groupValues?.get(1))
    if (n != null) {
      metrics.restingHrBpm = n
      break
    }
  }

  val sleepHourPatterns = listOf(
    Regex("(?:睡眠时长|睡眠|睡了|睡)\\s*[:：]?\\s*(\\d{1,2})\\s*(?:小时|小時)\\s*(?:(\\d{1,2})\\s*分)?"),
    Regex("(?i)\\bsleep\\s*[:：]?\\s*(\\d{1,2})\\s*h(?:\\s*(\\d{1,2})\\s*m)?"),
  )
  for (pattern in sleepHourPatterns) {
    val match = pattern.find(body) ?: continue
    val hours = popopxNumberGroup(match.groupValues[1]) ?: continue
    val minutes = popopxNumberGroup(match.groupValues.getOrNull(2))
    metrics.sleepMinutes = hours * 60 + (minutes ?: 0)
    break
  }
  if (metrics.sleepMinutes == null) {
    val sleepMinutePatterns = listOf(
      Regex("(?:睡眠|睡了)\\s*[:：]?\\s*(\\d{1,3})\\s*分钟"),
      Regex("(?i)\\bsleep\\s*[:：]?\\s*(\\d{1,3})\\s*(?:min|minutes)\\b"),
    )
    for (pattern in sleepMinutePatterns) {
      val n = popopxNumberGroup(pattern.find(body)?.groupValues?.get(1))
      if (n != null) {
        metrics.sleepMinutes = n
        break
      }
    }
  }

  metrics.date = Regex("(\\d{4}-\\d{2}-\\d{2})").find(body)?.groupValues?.get(1)
  return metrics
}

/**
 * Reads a health-app summary in three shapes, in order: a JSON object with a known key alias, a
 * Chinese/English sentence, or a bare `yyyy-mm-dd` date beside numeric metrics. Values outside the
 * believable range are DROPPED (not fatal here — shared prose is noisy, unlike a machine link), a
 * missing/invalid date falls back to yesterday, and text with no metric at all returns null.
 * `strong` (≥2 metric classes) is what lets the ACTION_SEND channel keep the text out of the chat
 * composer without guessing: one loose number is a sentence, two is a health summary.
 */
fun popopxExtractHealthBrief(
  text: String,
  source: String,
  nowMs: Long = System.currentTimeMillis(),
): PopopxHealthExtraction? {
  val body = popopxHealthTrimmed(text)
  if (body.isEmpty()) return null

  var metrics: PopopxRawMetrics? = null
  if (body.startsWith("{")) {
    metrics = try {
      val obj = popopxHealthJson.parseToJsonElement(body) as? JsonObject
      obj?.let { json ->
        PopopxRawMetrics().apply {
          steps = json.popopxMetricInt(stepsKeys)
          restingHrBpm = json.popopxMetricInt(hrKeys)
          sleepMinutes = json.popopxMetricInt(sleepKeys)
          date = dateKeys.firstNotNullOfOrNull { key -> (json[key] as? JsonPrimitive)?.content }
        }
      }
    } catch (e: Exception) {
      null
    }
  }
  if (metrics == null) metrics = popopxRegexMetrics(body)

  val steps = metrics.steps?.takeIf { it in 1..POPOPX_HEALTH_MAX_STEPS }
  val hr = metrics.restingHrBpm?.takeIf { it in POPOPX_HEALTH_MIN_HR..POPOPX_HEALTH_MAX_HR }
  val sleep = metrics.sleepMinutes?.takeIf { it in 1..POPOPX_HEALTH_MAX_SLEEP_MINUTES }
  if (steps == null && hr == null && sleep == null) return null

  val date = popopxHealthDate(metrics.date, nowMs) ?: popopxHealthYesterday(nowMs)
  val brief = PopopxHealthBrief(
    date = date,
    steps = steps,
    restingHrBpm = hr,
    sleepMinutes = sleep,
    source = source,
    importedAtMs = nowMs,
  )
  val classes = listOf(steps, hr, sleep).count { it != null }
  return PopopxHealthExtraction(brief, strong = classes >= 2)
}

// MARK: - on-device advice (pure rules, no model, no network)

enum class PopopxHealthAdvice {
  STEPS_LOW,
  STEPS_STEADY,
  STEPS_GREAT,
  SLEEP_SHORT,
  SLEEP_OK,
  SLEEP_LONG,
  HR_ELEVATED,
}

/**
 * The same thresholds the briefing card documents: under 4k steps is a quiet day, 4–8k steady,
 * 8k+ great; under 6 h of sleep is short, 6–9 h healthy, 9 h+ long; a resting rate above 100 bpm
 * is worth a note. Each rule only fires when its metric exists.
 */
fun popopxHealthAdviceFor(brief: PopopxHealthBrief): List<PopopxHealthAdvice> = buildList {
  brief.steps?.let { add(if (it < 4_000) PopopxHealthAdvice.STEPS_LOW else if (it < 8_000) PopopxHealthAdvice.STEPS_STEADY else PopopxHealthAdvice.STEPS_GREAT) }
  brief.sleepMinutes?.let { add(if (it < 360) PopopxHealthAdvice.SLEEP_SHORT else if (it < 540) PopopxHealthAdvice.SLEEP_OK else PopopxHealthAdvice.SLEEP_LONG) }
  brief.restingHrBpm?.let { if (it > 100) add(PopopxHealthAdvice.HR_ELEVATED) }
}

// MARK: - the sealed ledger payload

internal fun popopxHealthEncode(briefs: List<PopopxHealthBrief>): String =
  popopxHealthJson.encodeToString(ListSerializer(PopopxHealthBrief.serializer()), briefs)

/**
 * Decodes the ledger this app wrote; anything unreadable is skipped instead of failing the whole
 * file (one corrupt row must not cost the user their other mornings), and a row that lost every
 * metric is not a briefing at all.
 */
internal fun popopxHealthDecode(text: String?): List<PopopxHealthBrief> {
  if (text == null) return emptyList()
  return try {
    popopxHealthJson.decodeFromString(ListSerializer(PopopxHealthBrief.serializer()), text).mapNotNull { row ->
      if (!popopxHealthIsStrictDate(row.date)) return@mapNotNull null
      val steps = row.steps?.takeIf { it in 1..POPOPX_HEALTH_MAX_STEPS }
      val hr = row.restingHrBpm?.takeIf { it in POPOPX_HEALTH_MIN_HR..POPOPX_HEALTH_MAX_HR }
      val sleep = row.sleepMinutes?.takeIf { it in 1..POPOPX_HEALTH_MAX_SLEEP_MINUTES }
      if (steps == null && hr == null && sleep == null) return@mapNotNull null
      val source = row.source.takeIf {
        it == POPOPX_HEALTH_SOURCE_LINK || it == POPOPX_HEALTH_SOURCE_SHARE ||
          it == POPOPX_HEALTH_SOURCE_MANUAL || it == POPOPX_HEALTH_SOURCE_CONNECT
      } ?: POPOPX_HEALTH_SOURCE_MANUAL
      row.copy(steps = steps, restingHrBpm = hr, sleepMinutes = sleep, source = source)
    }
  } catch (e: Exception) {
    emptyList()
  }
}
