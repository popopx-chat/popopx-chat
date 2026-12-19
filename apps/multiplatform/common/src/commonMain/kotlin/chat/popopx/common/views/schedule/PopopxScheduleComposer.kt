package chat.popopx.common.views.schedule

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.copilot.PopopxEcoBusySlot
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.schedule.PopopxScheduleProposal
import chat.popopx.common.schedule.PopopxScheduleSlot
import chat.popopx.common.schedule.PopopxScheduleWire
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.theme.DEFAULT_PADDING
import chat.popopx.common.ui.theme.DEFAULT_PADDING_HALF
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxHairlineInner
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalData
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.util.UUID

// The Android half of the schedule composer, ported from `PopopxScheduleComposerSheet`
// (apps/ios/Shared/Features/ChatRoom/PopopxInputBar.swift).
//
// The sheet only ever holds times: a proposal is built from what is on screen at the moment of the
// send, seeds from the incoming card on a counter, and reaches "suggest free times" through the same
// numbers-only calendar bridge the card uses — no title or detail exists below that seam.

/** The composer's sentences; same one-table rule as the card copy. */
object PopopxScheduleComposerCopy {
  fun title(isCounter: Boolean): String =
    generalGetString(if (isCounter) MR.strings.schedule_composer_title_counter else MR.strings.schedule_composer_title)
  fun hint(): String = generalGetString(MR.strings.schedule_composer_hint)
  fun addTime(): String = generalGetString(MR.strings.schedule_add_time)
  fun suggestFree(): String = generalGetString(MR.strings.schedule_suggest_free)
  fun suggestEmpty(): String = generalGetString(MR.strings.schedule_suggest_empty)
  fun suggestDenied(): String = generalGetString(MR.strings.schedule_suggest_denied)
  fun send(count: Int): String = String.format(generalGetString(MR.strings.schedule_send_format), count)
  fun pickDay(): String = generalGetString(MR.strings.schedule_pick_day)
  fun pickTime(): String = generalGetString(MR.strings.schedule_pick_time)
}

private const val MAX_DRAFT_SLOTS = 4

private data class ScheduleDraft(val localMinutes: Long, val minutes: Int)

private fun nowLocalMinutes(): Long =
  PopopxScheduleTime.localMinutesOfUtcSeconds(System.currentTimeMillis() / 1000L)

private fun seedDrafts(): List<ScheduleDraft> {
  // Next full hour, then +2h and +1 day: the iOS sheet's seed, so both entry points start alike.
  val nextHour = (Math.floorDiv(nowLocalMinutes(), 60L) + 1L) * 60L
  return listOf(
    ScheduleDraft(nextHour + 120L, 30),
    ScheduleDraft(nextHour + 24L * 60L, 30),
  )
}

private fun snapUp(minutes: Long, step: Long): Long = Math.floorDiv(minutes + step - 1L, step) * step

/**
 * Free windows → at most four candidates, each snapped to :30 and lasting 45/30/15 minutes depending
 * on the room. Only intervals leave [PopopxScheduleCalendarBridge.freeWindows]; nothing here can see
 * what the calendar rows were called.
 */
private fun pickCandidates(free: List<PopopxEcoBusySlot>, nowLocal: Long): List<ScheduleDraft> {
  val earliest = snapUp(nowLocal + 60L, 30L)
  val out = ArrayList<ScheduleDraft>()
  for (slot in free) {
    if (out.size >= MAX_DRAFT_SLOTS) break
    val start = snapUp(maxOf(slot.startEpochMinutes, earliest), 30L)
    if (start >= slot.endEpochMinutes) continue
    val available = slot.endEpochMinutes - start
    val minutes = when {
      available >= 45L -> 45
      available >= 30L -> 30
      available >= 15L -> 15
      else -> continue
    }
    out.add(ScheduleDraft(start, minutes))
  }
  return out
}

@Composable
fun ModalData.PopopxScheduleComposerView(
  close: () -> Unit,
  counterOf: PopopxScheduleProposal?,
  onSend: (PopopxScheduleProposal) -> Unit,
) {
  val scope = rememberCoroutineScope()
  val isCounter = counterOf != null
  val bridge = PopopxScheduleCalendarHost.bridge

  var drafts by remember(counterOf?.threadId, counterOf?.round) {
    mutableStateOf(
      counterOf?.slots?.map {
        ScheduleDraft(PopopxScheduleTime.localMinutesOfUtcSeconds(it.start), it.minutes)
      } ?: seedDrafts()
    )
  }
  var suggesting by remember { mutableStateOf(false) }
  var suggestEmpty by remember { mutableStateOf(false) }
  var suggestDenied by remember { mutableStateOf(false) }
  var sending by remember { mutableStateOf(false) }

  fun suggest() {
    val calendar = bridge ?: return
    if (!calendar.permissionsGranted()) {
      suggestDenied = true
      return
    }
    // The claim is synchronous: a second tap before the coroutine runs must not start an
    // overlapping calendar scan, and the flag is the button's loading state.
    if (suggesting) return
    suggesting = true
    scope.launch {
      try {
        suggestDenied = false
        suggestEmpty = false
        val now = nowLocalMinutes()
        val free = calendar.freeWindows(now, now + 3L * 24L * 60L)
        val picked = pickCandidates(free, now)
        if (picked.isEmpty()) {
          suggestEmpty = true
        } else {
          drafts = picked
        }
      } finally {
        suggesting = false
      }
    }
  }

  fun send() {
    if (drafts.isEmpty() || sending) return
    val slots = drafts.take(MAX_DRAFT_SLOTS).mapIndexed { index, draft ->
      PopopxScheduleSlot(
        id = "${if (isCounter) "c" else "s"}${index + 1}",
        start = PopopxScheduleTime.utcSecondsOfLocalMinutes(draft.localMinutes),
        minutes = draft.minutes,
      )
    }
    val proposal = PopopxScheduleProposal(
      threadId = counterOf?.threadId ?: "sched-" + UUID.randomUUID().toString().replace("-", "").take(8),
      round = (counterOf?.round ?: 0) + 1,
      state = if (isCounter) PopopxScheduleProposal.State.COUNTER else PopopxScheduleProposal.State.PROPOSE,
      slots = slots,
      updatedAt = Instant.fromEpochSeconds(Clock.System.now().epochSeconds).toString(),
      retentionZero = true,
    )
    // Claimed synchronously right before handing over: the callers dismiss this sheet on
    // `onSend`, and a second tap landing during the dismissal must not hand it over twice.
    // The claim sits after wire validation so an invalid draft cannot strand the button.
    if (PopopxScheduleWire.isValid(proposal)) {
      sending = true
      onSend(proposal)
    }
  }

  fun replaceDraft(index: Int, updated: ScheduleDraft) {
    drafts = drafts.toMutableList().also { it[index] = updated }
  }

  ModalView(close = close, cardScreen = true) {
    ColumnWithScrollBar(
      Modifier.padding(horizontal = DEFAULT_PADDING),
      verticalArrangement = Arrangement.spacedBy(DEFAULT_PADDING_HALF)
    ) {
      AppBarTitle(PopopxScheduleComposerCopy.title(isCounter), withPadding = false, bottomPadding = DEFAULT_PADDING_HALF)
      Text(PopopxScheduleComposerCopy.hint(), fontSize = 13.sp, color = MaterialTheme.colors.secondary)

      drafts.forEachIndexed { index, draft ->
        draftRow(
          index = index,
          draft = draft,
          canRemove = drafts.size > 1,
          onPickDay = {
            showDayPicker(draft.localMinutes) { newDay ->
              replaceDraft(index, draft.copy(localMinutes = newDay * 1440L + Math.floorMod(draft.localMinutes, 1440L)))
            }
          },
          onPickTime = {
            showTimePicker(draft.localMinutes) { minuteOfDay ->
              val day = Math.floorDiv(draft.localMinutes, 1440L)
              replaceDraft(index, draft.copy(localMinutes = day * 1440L + minuteOfDay))
            }
          },
          onRemove = {
            drafts = drafts.toMutableList().also { it.removeAt(index) }
          },
        )
      }

      if (drafts.size < MAX_DRAFT_SLOTS) {
        PopopxSecondaryButton(PopopxScheduleComposerCopy.addTime(), onClick = {
          val last = drafts.lastOrNull()?.localMinutes ?: nowLocalMinutes()
          drafts = drafts + ScheduleDraft(last + 120L, drafts.lastOrNull()?.minutes ?: 30)
        }, icon = MR.images.ic_add)
      }

      if (bridge != null && drafts.size < MAX_DRAFT_SLOTS) {
        PopopxSecondaryButton(
          PopopxScheduleComposerCopy.suggestFree(),
          onClick = { suggest() },
          icon = MR.images.ic_calendar,
          loading = suggesting,
          loadingText = PopopxScheduleComposerCopy.suggestFree(),
        )
        if (suggestEmpty) {
          Text(PopopxScheduleComposerCopy.suggestEmpty(), fontSize = 12.sp, color = PopopxLabelHint)
        }
        if (!bridge.permissionsGranted()) {
          PopopxSchedulePermissionRow { suggest() }
          if (suggestDenied) {
            Text(PopopxScheduleComposerCopy.suggestDenied(), fontSize = 12.sp, color = PopopxLabelHint)
          }
        }
      }

      Spacer(Modifier.height(DEFAULT_PADDING_HALF))
      PopopxPrimaryButton(
        text = PopopxScheduleComposerCopy.send(drafts.size),
        onClick = { send() },
        enabled = drafts.isNotEmpty() && !sending,
        loading = sending,
        loadingText = PopopxScheduleComposerCopy.send(drafts.size),
        icon = MR.images.ic_schedule,
      )
      Spacer(Modifier.height(DEFAULT_PADDING_HALF))
    }
  }
}

@Composable
private fun draftRow(
  index: Int,
  draft: ScheduleDraft,
  canRemove: Boolean,
  onPickDay: () -> Unit,
  onPickTime: () -> Unit,
  onRemove: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(PopopxRadiusControl),
    color = PopopxCanvas,
    border = BorderStroke(1.dp, PopopxHairlineInner),
    modifier = Modifier.fillMaxWidth()
  ) {
    Row(
      Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Text(
        "${index + 1}",
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = PopopxLabelHint,
        modifier = Modifier.size(16.dp)
      )
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
          PickerChip(PopopxScheduleTime.dayText(PopopxScheduleTime.utcSecondsOfLocalMinutes(draft.localMinutes)), onPickDay)
          PickerChip(PopopxScheduleTime.timeText(PopopxScheduleTime.utcSecondsOfLocalMinutes(draft.localMinutes)), onPickTime)
        }
        Text(
          PopopxScheduleTime.durationText(draft.minutes),
          fontSize = 12.sp,
          color = MaterialTheme.colors.secondary
        )
      }
      if (canRemove) {
        Box(
          Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(PopopxRadiusControl))
            .clickable(onClick = onRemove),
          contentAlignment = Alignment.Center
        ) {
          Icon(painterResource(MR.images.ic_close), null, Modifier.size(16.dp), tint = PopopxLabelHint)
        }
      }
    }
  }
}

@Composable
private fun PickerChip(text: String, click: () -> Unit) {
  Row(
    Modifier
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .clickable(onClick = click)
      .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
      .padding(horizontal = 8.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(2.dp)
  ) {
    Text(text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colors.onBackground)
    Icon(painterResource(MR.images.ic_arrow_drop_down), null, Modifier.size(14.dp), tint = PopopxLabelHint)
  }
}

private const val DAY_PICKER_DAYS = 14L
private const val TIME_PICKER_FIRST_MINUTE = 9 * 60
private const val TIME_PICKER_LAST_MINUTE = 20 * 60

/** The day list: today plus 13 days; the caller keeps the draft's time-of-day. */
private fun showDayPicker(currentLocalMinutes: Long, pick: (Long) -> Unit) {
  val today = Math.floorDiv(nowLocalMinutes(), 1440L)
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = PopopxScheduleComposerCopy.pickDay(),
    belowTextContent = {
      Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
        for (offset in 0L until DAY_PICKER_DAYS) {
          val day = today + offset
          val label = PopopxScheduleTime.dayText(PopopxScheduleTime.utcSecondsOfLocalMinutes(day * 1440L))
          val selected = Math.floorDiv(currentLocalMinutes, 1440L) == day
          PickerDialogRow(label, selected = selected) {
            AlertManager.shared.hideAlert()
            pick(day)
          }
        }
      }
    }
  ) {
    TextButton(onClick = { AlertManager.shared.hideAlert() }) {
      Text(generalGetString(MR.strings.cancel_verb), color = MaterialTheme.colors.primary)
    }
  }
}

/** The time list: 09:00–20:00 on :30 boundaries — the grid free-slot suggestions also land on. */
private fun showTimePicker(currentLocalMinutes: Long, pick: (Long) -> Unit) {
  val hour = Math.floorDiv(Math.floorMod(currentLocalMinutes, 1440L), 60L).toInt()
  val minute = Math.floorMod(currentLocalMinutes, 60L).toInt()
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = PopopxScheduleComposerCopy.pickTime(),
    belowTextContent = {
      Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
        for (minuteOfDay in TIME_PICKER_FIRST_MINUTE..TIME_PICKER_LAST_MINUTE step 30) {
          val label = String.format("%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)
          PickerDialogRow(label, selected = minuteOfDay == hour * 60 + minute) {
            AlertManager.shared.hideAlert()
            pick(minuteOfDay.toLong())
          }
        }
      }
    }
  ) {
    TextButton(onClick = { AlertManager.shared.hideAlert() }) {
      Text(generalGetString(MR.strings.cancel_verb), color = MaterialTheme.colors.primary)
    }
  }
}

@Composable
private fun PickerDialogRow(text: String, selected: Boolean = false, click: () -> Unit) {
  Text(
    text,
    fontSize = 16.sp,
    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
    color = if (selected) MaterialTheme.colors.primary else MaterialTheme.colors.onBackground,
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(8.dp))
      .clickable(onClick = click)
      .padding(horizontal = 12.dp, vertical = 10.dp)
  )
}
