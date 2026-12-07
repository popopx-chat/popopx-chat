package chat.popopx.common.localai

import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The morning-brief metrics as the phone records them (iOS `PopopxHealthBriefCore.swift`,
 * Android `PopopxHealthBrief`): a logical day plus up to three readings, all optional because a
 * Shortcut may only be able to read some of them.
 *
 * The ranges are deliberately generous human limits. A value outside its range is dropped on its
 * own — [normalized] keeps the rest — so one broken reading never costs the user the brief.
 */
data class PopopxHealthSnapshot(
  val day: String,
  val steps: Int? = null,
  val restingHeartRate: Int? = null,
  val sleepMinutes: Int? = null,
  val updatedAtMs: Long = 0L,
) {
  val hasMetric: Boolean get() = steps != null || restingHeartRate != null || sleepMinutes != null

  /** The storable shape, or null when nothing usable remains. The day survives even if empty. */
  fun normalized(): PopopxHealthSnapshot? {
    val clean = PopopxHealthSnapshot(
      day = day,
      steps = steps?.takeIf { it in STEPS_RANGE },
      restingHeartRate = restingHeartRate?.takeIf { it in HEART_RATE_RANGE },
      sleepMinutes = sleepMinutes?.takeIf { it in SLEEP_MINUTES_RANGE },
      updatedAtMs = updatedAtMs,
    )
    return clean.takeIf { it.hasMetric }
  }

  fun toJson(): String = buildJsonObject {
    put("day", JsonPrimitive(day))
    steps?.let { put("steps", JsonPrimitive(it)) }
    restingHeartRate?.let { put("restingHeartRate", JsonPrimitive(it)) }
    sleepMinutes?.let { put("sleepMinutes", JsonPrimitive(it)) }
    put("updatedAtMs", JsonPrimitive(updatedAtMs))
  }.toString()

  companion object {
    val STEPS_RANGE = 0..200_000
    val HEART_RATE_RANGE = 20..220
    val SLEEP_MINUTES_RANGE = 0..1_440

    private val json = Json { ignoreUnknownKeys = true }

    fun fromJson(text: String): PopopxHealthSnapshot? {
      val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
      val day = parseDay(obj["day"]?.let { (it as? JsonPrimitive)?.contentOrNull }) ?: return null
      val snapshot = PopopxHealthSnapshot(
        day = day,
        steps = obj["steps"]?.let { (it as? JsonPrimitive)?.intOrNull },
        restingHeartRate = obj["restingHeartRate"]?.let { (it as? JsonPrimitive)?.intOrNull },
        sleepMinutes = obj["sleepMinutes"]?.let { (it as? JsonPrimitive)?.intOrNull },
        updatedAtMs = obj["updatedAtMs"]?.let { (it as? JsonPrimitive)?.longOrNull } ?: 0L,
      )
      return snapshot.normalized()
    }

    /** `yyyy-MM-dd`, or a full ISO-8601 timestamp reduced to its UTC day; anything else is null. */
    fun parseDay(input: String?): String? {
      val trimmed = input?.trim().orEmpty()
      if (trimmed.isEmpty()) return null
      if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(trimmed)) return trimmed
      val instant = runCatching { Instant.parse(trimmed) }.getOrNull() ?: return null
      return instant.toLocalDateTime(TimeZone.UTC).date.toString()
    }
  }
}

/**
 * Deterministic morning-card copy — the same thresholds as `PopopxHealthBriefComposer` on iOS, so a
 * brief composed on the Mac reads the same as one composed on the phone. This is the floor the
 * local model refines; it is always complete without one.
 */
object PopopxHealthBriefComposer {
  fun compose(metrics: PopopxHealthSnapshot, chinese: Boolean): String {
    val lines = ArrayList<String>()
    lines.add(if (chinese) "早安。这是今天的本地健康简报。" else "Good morning. Here is today's local health brief.")
    metrics.steps?.let { steps ->
      val verdict = when {
        steps >= 10_000 -> if (chinese) "已达到活跃目标" else "you have met your activity goal"
        steps >= 6_000 -> if (chinese) "活动量接近日常" else "activity is close to your usual level"
        else -> if (chinese) "比平日略少" else "a little below your usual level"
      }
      lines.add(if (chinese) "步数 $steps，$verdict。" else "Steps: $steps — $verdict.")
    }
    metrics.restingHeartRate?.let { rate ->
      val verdict = when {
        rate <= 60 -> if (chinese) "恢复状态不错" else "recovery looks good"
        rate <= 75 -> if (chinese) "处于正常区间" else "within the normal range"
        else -> if (chinese) "略偏高，今天放慢节奏" else "a little high — take today slower"
      }
      lines.add(if (chinese) "静息心率 $rate bpm，$verdict。" else "Resting heart rate: $rate bpm — $verdict.")
    }
    metrics.sleepMinutes?.let { sleep ->
      val verdict = when {
        sleep >= 420 -> if (chinese) "睡眠充足" else "you slept enough"
        sleep >= 360 -> if (chinese) "稍显不足" else "slightly short"
        else -> if (chinese) "明显偏少" else "clearly too little"
      }
      lines.add(if (chinese) "睡眠 ${sleepText(sleep, true)}，$verdict。" else "Sleep: ${sleepText(sleep, false)} — $verdict.")
    }
    lines.add(advice(metrics, chinese))
    return lines.joinToString("\n")
  }

  fun sleepText(minutes: Int, chinese: Boolean): String {
    val hours = minutes / 60
    val rest = minutes % 60
    return if (chinese) {
      when {
        hours == 0 -> "$rest 分钟"
        rest == 0 -> "$hours 小时"
        else -> "$hours 小时 $rest 分"
      }
    } else {
      when {
        hours == 0 -> "$rest min"
        rest == 0 -> "$hours h"
        else -> "$hours h $rest min"
      }
    }
  }

  fun advice(metrics: PopopxHealthSnapshot, chinese: Boolean): String {
    val sleep = metrics.sleepMinutes
    val heartRate = metrics.restingHeartRate
    val steps = metrics.steps
    return when {
      sleep != null && sleep < 360 ->
        if (chinese) "今天优先补觉，午后小憩 20 分钟。" else "Prioritise sleep today; a 20-minute nap after lunch helps."
      heartRate != null && heartRate > 75 ->
        if (chinese) "以低强度活动为主，多喝水，留意恢复。" else "Keep activity light, drink water and watch your recovery."
      steps != null && steps >= 10_000 ->
        if (chinese) "保持这个节奏，晚上拉伸十分钟。" else "Keep this rhythm and stretch for ten minutes tonight."
      else ->
        if (chinese) "按自己的节奏来，留一点时间走动和放松。" else "Go at your own pace, and leave a little time to walk and unwind."
    }
  }
}
