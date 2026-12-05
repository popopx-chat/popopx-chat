package chat.popopx.desktop.calendar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.copilot.PopopxCalendarPrivacy
import chat.popopx.common.copilot.PopopxCalendarWrite
import chat.popopx.common.copilot.PopopxEcoAssistantHost
import chat.popopx.common.copilot.PopopxEcoBusySlot
import chat.popopx.common.copilot.PopopxEcoCalendarAccess
import chat.popopx.common.copilot.PopopxEcoGlue
import chat.popopx.common.copilot.PopopxEcoSession
import chat.popopx.common.copilot.PopopxRawCalendarEvent
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.views.schedule.PopopxCalendarInsert
import chat.popopx.common.views.schedule.PopopxScheduleCalendarBridge
import chat.popopx.common.views.schedule.PopopxScheduleCalendarHost
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * EventKit behind the Swift `CalendarHelper` process, implementing both calendar seams the shared
 * code reads: the copilot's [PopopxEcoCalendarAccess] and the schedule feature's
 * [PopopxScheduleCalendarBridge].
 *
 * One store, one helper process, one time base — the same local-epoch-minute arithmetic iOS uses, now
 * answered by `desktop/src/macos/CalendarHelper/main.swift`. Raw rows carry titles, locations and
 * notes only as far as this class; the planner receives numbers by way of
 * [PopopxCalendarPrivacy.freeSlots], and a write is only ever built by the confirm gate.
 */
class PopopxDesktopCalendar(private val helperPath: String) :
  PopopxEcoCalendarAccess, PopopxScheduleCalendarBridge {

  private val json = Json { ignoreUnknownKeys = true }
  private val nextRequestId = AtomicLong(1)
  private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
  private val writerLock = Any()
  private val lifecycle = Any()

  @Volatile private var granted = false
  @Volatile private var process: Process? = null
  @Volatile private var readerThread: Thread? = null

  fun start() {
    synchronized(lifecycle) {
      if (process != null) return
      if (!File(helperPath).canExecute()) {
        Log.e(TAG, "PopopxDesktopCalendar: helper not executable at $helperPath")
        return
      }
      val started = runCatching {
        ProcessBuilder(helperPath).redirectErrorStream(false).start()
      }.getOrElse {
        Log.e(TAG, "PopopxDesktopCalendar: cannot launch helper: ${it.message}")
        return
      }
      process = started
      Thread({
        runCatching {
          BufferedReader(started.errorStream.reader()).useLines { lines ->
            lines.forEach { Log.d(TAG, "CalendarHelper: $it") }
          }
        }
      }, "popopx-calendar-err").apply { isDaemon = true; start() }
      readerThread = Thread({ readLoop(started) }, "popopx-calendar").apply {
        isDaemon = true
        start()
      }
    }
  }

  private fun readLoop(running: Process) {
    val reader = BufferedReader(running.inputStream.reader())
    try {
      while (true) {
        val line = reader.readLine() ?: break
        if (line.isBlank()) continue
        runCatching { handleEvent(line) }
          .onFailure { Log.e(TAG, "PopopxDesktopCalendar: bad reply: ${it.message}") }
      }
    } catch (e: Exception) {
      // Stop() closed the stream.
    } finally {
      synchronized(lifecycle) {
        if (process === running) {
          process = null
          readerThread = null
        }
      }
    }
  }

  private fun handleEvent(line: String) {
    val event = json.parseToJsonElement(line).jsonObject
    when (event["ev"]?.jsonPrimitive?.contentOrNull) {
      "status" -> granted = event["granted"]?.jsonPrimitive?.contentOrNull.toBoolean()
      "reply" -> {
        val id = event["id"]?.jsonPrimitive?.longOrNull ?: return
        pending.remove(id)?.complete(event)
      }
      "error" -> {
        val id = event["id"]?.jsonPrimitive?.longOrNull ?: return
        pending.remove(id)?.complete(event)
      }
    }
  }

  private suspend fun request(command: JsonObject, timeoutMillis: Long = 8_000): JsonObject? {
    start()
    val running = process ?: return null
    val id = nextRequestId.getAndIncrement()
    val answer = CompletableDeferred<JsonObject>()
    pending[id] = answer
    val line = buildJsonObject {
      command.forEach { (key, value) -> put(key, value) }
      put("id", id)
    }
    val written = synchronized(writerLock) {
      runCatching {
        running.outputStream.write((line.toString() + "\n").toByteArray())
        running.outputStream.flush()
        true
      }.getOrDefault(false)
    }
    if (!written) {
      pending.remove(id)
      return null
    }
    return withTimeoutOrNull(timeoutMillis) { answer.await() }.also { pending.remove(id) }
  }

  // MARK: - PopopxEcoCalendarAccess

  override fun permissionsGranted(): Boolean {
    start()
    return granted
  }

  /** Drives the one TCC dialog the helper can show; persisted grant comes back through the reply. */
  suspend fun requestPermission(): Boolean {
    val reply = request(buildJsonObject { put("cmd", "request") }, timeoutMillis = 120_000) ?: return false
    val answer = reply["granted"]?.jsonPrimitive?.contentOrNull.toBoolean()
    if (answer) granted = true
    return answer
  }

  override suspend fun rawEvents(
    windowStartEpochMinutes: Long,
    windowEndEpochMinutes: Long,
  ): List<PopopxRawCalendarEvent> = listRows(windowStartEpochMinutes, windowEndEpochMinutes).map { row ->
    PopopxRawCalendarEvent(
      startEpochMinutes = row.start,
      endEpochMinutes = row.end,
      title = row.title,
      location = row.location,
      attendees = emptyList(),
      notes = row.notes,
    )
  }

  override suspend fun resolveEventId(
    words: String,
    windowStartEpochMinutes: Long,
    windowEndEpochMinutes: Long,
  ): String? {
    val needle = words.trim().lowercase()
    if (needle.isEmpty()) return null
    // Title only, and the title is dropped again on the way out: the caller keeps an id, never a word.
    return listRows(windowStartEpochMinutes, windowEndEpochMinutes)
      .firstOrNull { it.title.lowercase().contains(needle) && it.id.isNotEmpty() }
      ?.id
  }

  override suspend fun apply(write: PopopxCalendarWrite): Boolean {
    val reply = when (write) {
      is PopopxCalendarWrite.Insert -> request(buildJsonObject {
        put("cmd", "insert")
        put("title", write.title)
        put("start", write.startEpochMinutes)
        put("end", write.endEpochMinutes)
      })
      is PopopxCalendarWrite.Update -> request(buildJsonObject {
        put("cmd", "update")
        put("event", write.eventId)
        put("start", write.newStartEpochMinutes)
        put("duration", write.durationMinutes)
      })
      is PopopxCalendarWrite.Delete -> request(buildJsonObject {
        put("cmd", "delete")
        put("event", write.eventId)
      })
    } ?: return false
    val ok = reply["ok"]?.jsonPrimitive?.contentOrNull.toBoolean()
    if (ok) granted = true
    return ok
  }

  // MARK: - PopopxScheduleCalendarBridge

  override suspend fun freeWindows(windowStartMinutes: Long, windowEndMinutes: Long): List<PopopxEcoBusySlot> {
    val events = rawEvents(windowStartMinutes, windowEndMinutes)
    return PopopxCalendarPrivacy.freeSlots(events, windowStartMinutes, windowEndMinutes)
  }

  override suspend fun insert(startEpochMinutes: Long, endEpochMinutes: Long, title: String): PopopxCalendarInsert {
    val reply = request(buildJsonObject {
      put("cmd", "insert")
      put("title", title)
      put("start", startEpochMinutes)
      put("end", endEpochMinutes)
    }) ?: return PopopxCalendarInsert.FAILED
    return when (reply["outcome"]?.jsonPrimitive?.contentOrNull) {
      "added" -> {
        granted = true
        PopopxCalendarInsert.ADDED
      }
      "permissionDenied" -> PopopxCalendarInsert.PERMISSION_DENIED
      "noWritableCalendar" -> PopopxCalendarInsert.NO_WRITABLE_CALENDAR
      else -> PopopxCalendarInsert.FAILED
    }
  }

  @Composable
  override fun PermissionRow(onResult: (Boolean) -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    Row(
      Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(Modifier.weight(1f)) {
        Text(stringResource(MR.strings.copilot_permission_title), fontSize = 12.sp, color = MaterialTheme.colors.secondary)
        Text(
          stringResource(MR.strings.copilot_permission_body),
          fontSize = 11.sp,
          color = MaterialTheme.colors.secondary,
          modifier = Modifier.padding(top = 2.dp),
        )
      }
      Spacer(Modifier.width(8.dp))
      Text(
        stringResource(MR.strings.copilot_permission_action),
        fontSize = 13.sp,
        color = MaterialTheme.colors.primary,
        modifier = Modifier
          .clip(RoundedCornerShape(8.dp))
          .clickable {
            scope.launch {
              onResult(requestPermission())
            }
          }
          .padding(horizontal = 8.dp, vertical = 6.dp),
      )
    }
  }

  // MARK: - Rows

  private class Row(
    val id: String,
    val start: Long,
    val end: Long,
    val title: String,
    val location: String,
    val notes: String,
  )

  private suspend fun listRows(windowStart: Long, windowEnd: Long): List<Row> {
    val reply = request(buildJsonObject {
      put("cmd", "list")
      put("start", windowStart)
      put("end", windowEnd)
    }) ?: return emptyList()
    val array = reply["events"]?.jsonArray ?: return emptyList()
    return array.mapNotNull { element ->
      runCatching {
        val obj = element.jsonObject
        Row(
          id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
          start = obj["start"]?.jsonPrimitive?.longOrNull ?: return@runCatching null,
          end = obj["end"]?.jsonPrimitive?.longOrNull ?: return@runCatching null,
          title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
          location = obj["location"]?.jsonPrimitive?.contentOrNull.orEmpty(),
          notes = obj["notes"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
      }.getOrNull()
    }
  }
}

/** Installs the copilot glue and the schedule bridge, once, from the desktop launcher. */
object DesktopCalendar {
  fun install() {
    val helper = CalendarHelperLocator.helperPath ?: run {
      Log.d(TAG, "DesktopCalendar: no CalendarHelper packaged; calendar features stay off")
      return
    }
    val calendar = PopopxDesktopCalendar(helper.absolutePath)
    calendar.start()
    PopopxEcoAssistantHost.install(
      PopopxEcoGlue(
        calendar = calendar,
        permissionUi = { session -> PopopxEcoCalendarPermissionRow(session) },
        permissionsGranted = { calendar.permissionsGranted() },
      )
    )
    PopopxScheduleCalendarHost.bridge = calendar
  }
}

@Composable
private fun PopopxEcoCalendarPermissionRow(session: PopopxEcoSession) {
  val calendar = PopopxScheduleCalendarHost.bridge as? PopopxDesktopCalendar ?: return
  val scope = androidx.compose.runtime.rememberCoroutineScope()
  Row(
    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Text(stringResource(MR.strings.copilot_permission_title), fontSize = 12.sp, color = MaterialTheme.colors.secondary)
      Text(
        stringResource(MR.strings.copilot_permission_body),
        fontSize = 11.sp,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 2.dp),
      )
    }
    Spacer(Modifier.width(8.dp))
    Text(
      stringResource(MR.strings.copilot_permission_action),
      fontSize = 13.sp,
      color = MaterialTheme.colors.primary,
      modifier = Modifier
        .clip(RoundedCornerShape(8.dp))
        .clickable {
          scope.launch {
            session.onPermissionResult(calendar.requestPermission())
          }
        }
        .padding(horizontal = 8.dp, vertical = 6.dp),
    )
  }
}
