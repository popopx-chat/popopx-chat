package chat.popopx.common.copilot

/**
 * The localized sentence for an availability answer.
 *
 * The templates arrive as plain strings from the composable that owns moko (`stringResource`), so
 * this function stays a pure commonMain value transform: the headless desktop tests can pin the
 * shape of 「今天有 2 项安排：09:00–10:00、14:00–15:00」 without a resource system or a locale.
 */
class PopopxEcoScheduleLabels(
  val today: String,
  val tomorrow: String,
  /** `%1$s` is the day label, e.g. 「今天」. */
  val free: String,
  /** `%1$s` day label, `%2$d` appointment count, `%3$s` joined ranges. */
  val busy: String,
  /** Between two ranges; 「、」 in Chinese, 「، 」 in Arabic, `", "` elsewhere. */
  val joiner: String,
)

fun popopxEcoScheduleSummary(
  schedule: PopopxEcoSchedule,
  labels: PopopxEcoScheduleLabels,
  today: EcoDate = popopxToday(),
): String {
  val day = when (schedule.from.date) {
    today -> labels.today
    today.plusDays(1) -> labels.tomorrow
    // Any other day keeps its ISO date: a neutral number beats a word this build cannot decline.
    else -> schedule.from.date.iso()
  }
  val wholeDay = schedule.from.minuteOfDay == 0 &&
    schedule.to.minuteOfDay == 0 &&
    schedule.to.date == schedule.from.date.plusDays(1)
  val scope = if (wholeDay) day else "$day ${clockOf(schedule.from.epochMinutes)}–${clockOf(schedule.to.epochMinutes)}"
  if (schedule.busy.isEmpty()) return fill(labels.free, scope)
  val ranges = schedule.busy.joinToString(labels.joiner) {
    "${clockOf(it.startEpochMinutes)}–${clockOf(it.endEpochMinutes)}"
  }
  return fill(labels.busy, scope, schedule.busy.size.toString(), ranges)
}

private fun clockOf(epochMinutes: Long): String =
  EcoDateTime.fromEpochMinutes(epochMinutes).isoLocal().substring(11, 16)

/** `String.format` is JVM-only, and the templates only ever carry numbered slots (`%1$s`, `%2$d`). */
private fun fill(template: String, vararg values: String): String {
  var out = template
  values.forEachIndexed { index, value ->
    val n = index + 1
    out = out.replace("%${n}\$s", value).replace("%${n}\$d", value)
  }
  return out
}
