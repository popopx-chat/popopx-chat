package chat.popopx.common.views.schedule

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.copilot.PopopxEcoBusySlot
import chat.popopx.common.eco.PopopxEcoSecrets
import chat.popopx.common.schedule.PopopxBookingReceipt
import chat.popopx.common.schedule.PopopxScheduleProposal
import chat.popopx.common.schedule.PopopxScheduleReceipt
import chat.popopx.common.schedule.PopopxScheduleReceiptWire
import chat.popopx.common.schedule.PopopxScheduleSlot
import chat.popopx.common.schedule.PopopxScheduleWire
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.ui.components.POPOPX_ASYNC_ACTION_TIMEOUT_MS
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxHairlineInner
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

// The Android half of the `popopx.schedule.negotiate.v1` family, ported from
// apps/ios/Shared/Features/ServiceAccount/ServiceCardBubbleView.swift (`PopopxScheduleCard`).
//
// Same three rules as the agent card family:
// - the receipt bytes are minted here and handed to the router verbatim;
// - an agreement is journalled only AFTER a successful send, and read back on every appearance;
// - the reply goes to the card's own conversation contact; with none the card renders read-only.
//
// The wire carries numbers only: a slot id, UTC epoch seconds and a duration. Every string a person
// reads is derived here, in the reader's time zone, from that one number — and the calendar write
// happens behind the same numbers-only bridge the copilot uses, with a locally generated title.

/** Display formatting for a wire slot. Input is always UTC epoch seconds. */
object PopopxScheduleTime {
  private fun dayFormat() = SimpleDateFormat("EEE, MMM d", Locale.getDefault())
  private fun timeFormat() = SimpleDateFormat("HH:mm", Locale.getDefault())

  fun dayText(startUtc: Long): String = dayFormat().format(Date(startUtc * 1000))

  fun timeText(instantUtc: Long): String = timeFormat().format(Date(instantUtc * 1000))

  fun rangeText(startUtc: Long, minutes: Int): String =
    "${timeText(startUtc)}–${timeText(startUtc + minutes * 60L)}"

  fun durationText(minutes: Int): String =
    String.format(generalGetString(MR.strings.schedule_duration_format), minutes)

  /** UTC epoch seconds → minutes since the epoch in the user's local wall clock. */
  fun localMinutesOfUtcSeconds(seconds: Long): Long {
    val millis = seconds * 1000L
    return Math.floorDiv(millis + TimeZone.getDefault().getOffset(millis), 60_000L)
  }

  /** Local wall-clock minutes → the UTC epoch seconds the wire carries. */
  fun utcSecondsOfLocalMinutes(minutes: Long): Long {
    val zone = TimeZone.getDefault()
    val naive = minutes * 60_000L
    // Two passes converge for every offset a real zone uses, including a DST boundary inside the day.
    var utc = naive - zone.rawOffset
    repeat(2) { utc = naive - zone.getOffset(utc) }
    return Math.floorDiv(utc, 1000L)
  }
}

/** The card, pill and composer sentences, one table so the surfaces cannot disagree. */
object PopopxScheduleCopy {
  fun spokenPrefix(): String = generalGetString(MR.strings.schedule_card_title)
  fun counterBadge(): String = generalGetString(MR.strings.schedule_card_counter)
  fun privacyLine(): String = generalGetString(MR.strings.schedule_privacy_line)
  fun round(round: Int): String = String.format(generalGetString(MR.strings.schedule_round_format), round)
  fun agree(): String = generalGetString(MR.strings.schedule_agree)
  fun counter(): String = generalGetString(MR.strings.schedule_counter_action)
  fun sending(): String = generalGetString(MR.strings.schedule_sending)
  fun sendFailed(): String = generalGetString(MR.strings.schedule_send_failed)
  fun counterFailed(): String = generalGetString(MR.strings.schedule_counter_failed)
  fun mineOnly(): String = generalGetString(MR.strings.schedule_mine_only)
  fun peerOnly(): String = generalGetString(MR.strings.schedule_peer_only)
  fun bothAgreed(): String = generalGetString(MR.strings.schedule_both_agreed)
  fun peerDifferent(range: String): String =
    String.format(generalGetString(MR.strings.schedule_peer_different_format), range)
  fun addedToCalendar(): String = generalGetString(MR.strings.schedule_added_calendar)
  fun calendarDenied(): String = generalGetString(MR.strings.schedule_calendar_denied)
  fun calendarUnavailable(): String = generalGetString(MR.strings.schedule_calendar_no_calendar)
  fun calendarFailed(): String = generalGetString(MR.strings.schedule_calendar_failed)
  fun youChip(): String = generalGetString(MR.strings.schedule_chip_you)
  fun peerChip(): String = generalGetString(MR.strings.schedule_chip_peer)

  fun spoken(proposal: PopopxScheduleProposal): String {
    val pieces = ArrayList<String>()
    pieces.add(if (proposal.state == PopopxScheduleProposal.State.COUNTER) counterBadge() else spokenPrefix())
    pieces.add(round(proposal.round))
    proposal.slots.forEach {
      pieces.add("${PopopxScheduleTime.dayText(it.start)} ${PopopxScheduleTime.rangeText(it.start, it.minutes)}")
    }
    if (proposal.retentionZero) pieces.add(privacyLine())
    return pieces.joinToString("，")
  }
}

/** The booking card's sentences. */
object PopopxBookingCopy {
  fun spokenPrefix(): String = generalGetString(MR.strings.booking_card_title)
  fun state(state: PopopxBookingReceipt.State): String = when (state) {
    PopopxBookingReceipt.State.CONFIRMED -> generalGetString(MR.strings.booking_confirmed)
    PopopxBookingReceipt.State.PENDING -> generalGetString(MR.strings.booking_pending)
    PopopxBookingReceipt.State.CANCELLED -> generalGetString(MR.strings.booking_cancelled)
  }
  fun addToCalendar(): String = generalGetString(MR.strings.booking_add_calendar)
  fun addedToCalendar(): String = generalGetString(MR.strings.booking_added_calendar)
  fun calendarDenied(): String = generalGetString(MR.strings.booking_calendar_denied)
  fun calendarUnavailable(): String = generalGetString(MR.strings.booking_calendar_no_calendar)
  fun calendarFailed(): String = generalGetString(MR.strings.booking_calendar_failed)
}

/**
 * Mints one `popopx.schedule.receipt.v1` envelope. The seed is the same device receipt key the
 * agent cards use — one identity, one wipe — and a slot that cannot be persisted yields no receipt
 * at all: a key that changes every launch would make this device unable to vouch for its own
 * agreement.
 */
internal object PopopxScheduleReceiptSigner {
  // The agent cards' account, deliberately: both families sign as the same device.
  private const val ACCOUNT = "agent.receipt.key"
  private const val SEED_BYTES = 32

  fun make(threadId: String, round: Int, slot: PopopxScheduleSlot): PopopxScheduleReceipt? {
    val seed = seed() ?: return null
    val at = Instant.fromEpochSeconds(Clock.System.now().epochSeconds).toString()
    return PopopxScheduleReceiptWire.make(threadId, round, slot, at, seed)
  }

  private fun seed(): ByteArray? {
    PopopxEcoSecrets.read(ACCOUNT)?.takeIf { it.size == SEED_BYTES }?.let { return it }
    val fresh = Random.nextBytes(SEED_BYTES)
    return if (PopopxEcoSecrets.write(fresh, ACCOUNT)) fresh else null
  }
}

/** One negotiation round's two signed halves, as the card needs them. */
data class PopopxScheduleReceiptPair(val mine: PopopxScheduleReceipt?, val peer: PopopxScheduleReceipt?)

/**
 * The two signed receipts of one negotiation round, keyed by `thread#round` and persisted so a
 * card re-read from history still shows the double-signed state. Only **verified** receipts are
 * ever stored; an incoming frame is absorbed before the row that carried it is hidden.
 *
 * [revision] is the observation seam: it is bumped after every store, and the card reads it in
 * composition, so a peer receipt absorbed from the inbound mount recomposes a card that is already
 * on screen without either side touching the chat model.
 */
internal object PopopxScheduleReceiptJournal {
  private const val ACCOUNT = "schedule.receipt.journal"
  private const val LIMIT = 200
  // The secret store's own cap is 4096 bytes including the hex wrapping; stay under it by construction.
  private const val BYTE_BUDGET = 3800
  private val lock = Any()

  var revision by mutableStateOf(0L)
    private set

  private var cache: LinkedHashMap<String, Pair<String?, String?>>? = null
  private val absorbed = HashSet<String>()

  fun pair(threadId: String, round: Int): PopopxScheduleReceiptPair = synchronized(lock) {
    val entry = map()[key(threadId, round)]
    PopopxScheduleReceiptPair(verified(entry?.first), verified(entry?.second))
  }

  fun recordMine(receipt: PopopxScheduleReceipt) = synchronized(lock) {
    store(PopopxScheduleReceiptWire.wireText(receipt), side = 0, receipt)
    revision++
  }

  /**
   * Called from the one inbound mount that reads machine lines: a schedule receipt is unreadable to
   * the user but is the half that turns "you agreed" into "both sides confirmed".
   */
  fun absorbPeer(text: String) = synchronized(lock) {
    val trimmed = text.trim { it.isWhitespace() }
    if (!PopopxScheduleReceiptWire.isReceiptText(trimmed) || absorbed.contains(trimmed)) return@synchronized
    val receipt = PopopxScheduleReceiptWire.parseReceipt(trimmed) ?: return@synchronized
    if (!PopopxScheduleReceiptWire.verify(receipt)) return@synchronized
    absorbed.add(trimmed)
    store(trimmed, side = 1, receipt)
    revision++
  }

  private fun store(wire: String, side: Int, receipt: PopopxScheduleReceipt) {
    val all = LinkedHashMap(map())
    val entryKey = key(receipt.threadId, receipt.round)
    val entry = all[entryKey] ?: (null to null)
    val updated = if (side == 0) (wire to entry.second) else (entry.first to wire)
    if (entry == updated) return
    all.remove(entryKey)
    all[entryKey] = updated
    while (all.size > LIMIT) {
      all.remove(all.keys.first())
    }
    // The secret store refuses anything over 4 KB, and it refuses by returning false: a journal that
    // outgrew the cap would stop persisting without a single error, and every card re-read from
    // history would lose its receipts. Trim from the oldest entry so the write always lands.
    var text = render(all)
    while (text.encodeToByteArray().size > BYTE_BUDGET && all.size > 1) {
      all.remove(all.keys.first())
      text = render(all)
    }
    cache = all
    PopopxEcoSecrets.write(text.encodeToByteArray(), ACCOUNT)
  }

  private fun render(all: LinkedHashMap<String, Pair<String?, String?>>): String =
    all.entries.joinToString("\n") { (k, v) -> "$k\t${v.first.orEmpty()}\t${v.second.orEmpty()}" }

  private fun map(): LinkedHashMap<String, Pair<String?, String?>> {
    cache?.let { return it }
    val text = PopopxEcoSecrets.read(ACCOUNT)?.decodeToString().orEmpty()
    val result = LinkedHashMap<String, Pair<String?, String?>>()
    for (line in text.lineSequence()) {
      val parts = line.split('\t')
      if (parts.size != 3 || parts[0].isEmpty()) continue
      result[parts[0]] = parts[1].ifEmpty { null } to parts[2].ifEmpty { null }
    }
    cache = result
    return result
  }

  private fun verified(wire: String?): PopopxScheduleReceipt? {
    if (wire == null) return null
    val receipt = PopopxScheduleReceiptWire.parseReceipt(wire) ?: return null
    return receipt.takeIf { PopopxScheduleReceiptWire.verify(it) }
  }

  private fun key(threadId: String, round: Int): String = "$threadId#$round"
}

/** Signs and sends one envelope through the single outbound gate. */
object PopopxScheduleReceiptResponder {
  suspend fun send(receipt: PopopxScheduleReceipt, contactId: Long): Boolean =
    PopopxSilentSignalingRouter.shared.sendScheduleReceipt(PopopxScheduleReceiptWire.wireText(receipt), contactId)

  suspend fun sendProposal(proposal: PopopxScheduleProposal, contactId: Long): Boolean =
    PopopxSilentSignalingRouter.shared.sendScheduleProposal(PopopxScheduleWire.wireText(proposal), contactId)
}

// MARK: - Calendar bridge

/**
 * Why an agreed-slot write did or did not land. The card names the cause, because "calendar access
 * is off" is false when the grant exists but the device has no writable calendar — a fresh emulator
 * and a fresh iPhone with no added account are exactly that case.
 */
enum class PopopxCalendarInsert { ADDED, PERMISSION_DENIED, NO_WRITABLE_CALENDAR, FAILED }

/**
 * What the platform hands over for the schedule feature's two calendar touches: the free/busy
 * suggestion and the one agreed-slot write. Numbers cross this seam in both directions; the title
 * is generated locally and never comes from the negotiation.
 *
 * Installed by the Android app next to the copilot glue. A platform that installs nothing — desktop
 * — gets the "calendar access is off" answers instead of a silent no-op.
 */
interface PopopxScheduleCalendarBridge {
  fun permissionsGranted(): Boolean
  suspend fun freeWindows(windowStartMinutes: Long, windowEndMinutes: Long): List<PopopxEcoBusySlot>
  suspend fun insert(startEpochMinutes: Long, endEpochMinutes: Long, title: String): PopopxCalendarInsert

  /** The runtime-permission affordance; drawn only while [permissionsGranted] is false. */
  @Composable
  fun PermissionRow(onResult: (Boolean) -> Unit)
}

object PopopxScheduleCalendarHost {
  var bridge: PopopxScheduleCalendarBridge? = null
}

/** The one calendar write behind the existing privacy seam, exactly as on iOS. */
object PopopxScheduleCalendarWriter {
  fun eventTitle(): String = generalGetString(MR.strings.schedule_event_title)

  suspend fun insert(startUtc: Long, minutes: Int, title: String): PopopxCalendarInsert {
    val bridge = PopopxScheduleCalendarHost.bridge ?: return PopopxCalendarInsert.PERMISSION_DENIED
    if (!bridge.permissionsGranted()) return PopopxCalendarInsert.PERMISSION_DENIED
    val start = PopopxScheduleTime.localMinutesOfUtcSeconds(startUtc)
    return bridge.insert(start, start + minutes.coerceAtLeast(1).toLong(), title)
  }
}

/** The runtime-grant row, when the platform installed a bridge and the grant is still missing. */
@Composable
fun PopopxSchedulePermissionRow(onResult: () -> Unit) {
  val bridge = PopopxScheduleCalendarHost.bridge ?: return
  if (bridge.permissionsGranted()) return
  Box(Modifier.fillMaxWidth()) {
    bridge.PermissionRow { granted -> if (granted) onResult() }
  }
}

// MARK: - Cards

private fun calendarNoteText(outcome: PopopxCalendarInsert): String = when (outcome) {
  PopopxCalendarInsert.ADDED -> PopopxScheduleCopy.addedToCalendar()
  PopopxCalendarInsert.PERMISSION_DENIED -> PopopxScheduleCopy.calendarDenied()
  PopopxCalendarInsert.NO_WRITABLE_CALENDAR -> PopopxScheduleCopy.calendarUnavailable()
  PopopxCalendarInsert.FAILED -> PopopxScheduleCopy.calendarFailed()
}

/** One `popopx.schedule.negotiate.v1` card, rendered in place of the text line that carried it. */
@Composable
fun PopopxScheduleCardView(proposal: PopopxScheduleProposal, contactId: Long?) {
  val scope = rememberCoroutineScope()
  val target = contactId ?: 0L
  // Subscribe before the read: an absorbed peer receipt bumps this and recomposes the card.
  val revision = PopopxScheduleReceiptJournal.revision
  val pair = remember(proposal.threadId, proposal.round, revision) {
    PopopxScheduleReceiptJournal.pair(proposal.threadId, proposal.round)
  }
  var selectedSlotId by remember(proposal.threadId, proposal.round) { mutableStateOf<String?>(null) }
  var sending by remember(proposal.threadId, proposal.round) { mutableStateOf(false) }
  var counterSending by remember(proposal.threadId, proposal.round) { mutableStateOf(false) }
  var sendFailed by remember(proposal.threadId, proposal.round) { mutableStateOf(false) }
  var counterFailed by remember(proposal.threadId, proposal.round) { mutableStateOf(false) }
  var calendarNote by remember(proposal.threadId, proposal.round) { mutableStateOf<PopopxCalendarInsert?>(null) }
  var calendarGranted by remember { mutableStateOf(PopopxScheduleCalendarHost.bridge?.permissionsGranted() ?: false) }

  val mine = pair.mine
  val peer = pair.peer
  if (selectedSlotId == null && mine != null && proposal.slots.any { it.id == mine.slotId }) {
    selectedSlotId = mine.slotId
  }
  // Answering needs the row's own contact (a group row carries none) and a not-yet-signed round.
  val offersAgreement = target > 0 && mine == null

  fun agree() {
    val slot = proposal.slots.firstOrNull { it.id == selectedSlotId } ?: return
    if (!offersAgreement || sending) return
    // The claim happens at the tap, so a second tap cannot sign and send a second receipt;
    // the finally releases every exit. A timed-out send has no verdict: no receipt is
    // recorded, no calendar write happens, and no failure is claimed.
    sendFailed = false
    sending = true
    scope.launch {
      try {
        val receipt = PopopxScheduleReceiptSigner.make(proposal.threadId, proposal.round, slot)
        if (receipt == null) {
          sendFailed = true
          return@launch
        }
        val delivered = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
          PopopxScheduleReceiptResponder.send(receipt, target)
        }
        when (delivered) {
          true -> {
            PopopxScheduleReceiptJournal.recordMine(receipt)
            calendarNote = PopopxScheduleCalendarWriter.insert(slot.start, slot.minutes, PopopxScheduleCalendarWriter.eventTitle())
            calendarGranted = PopopxScheduleCalendarHost.bridge?.permissionsGranted() ?: false
          }
          false -> sendFailed = true
          null -> Unit
        }
      } finally {
        sending = false
      }
    }
  }

  fun suggestCounter() {
    if (target <= 0 || counterSending) return
    chat.popopx.common.views.helpers.ModalManager.center.showCustomModal { close ->
      PopopxScheduleComposerView(close = close, counterOf = proposal) { counter ->
        close()
        if (!counterSending) {
          counterSending = true
          scope.launch {
            try {
              counterFailed = false
              val delivered = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
                PopopxScheduleReceiptResponder.sendProposal(counter, target)
              }
              if (delivered == false) counterFailed = true
            } finally {
              counterSending = false
            }
          }
        }
      }
    }
  }

  val shape = RoundedCornerShape(PopopxRadiusCard)
  Surface(
    Modifier.fillMaxWidth(),
    shape = shape,
    color = PopopxSurface,
    border = BorderStroke(0.5.dp, PopopxHairlineInner),
    elevation = if (isInDarkTheme()) 0.dp else 1.dp,
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      scheduleHeader(proposal, mine, peer)
      if (proposal.retentionZero) privacyLine()
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        proposal.slots.forEach { slot ->
          slotRow(
            slot = slot,
            isMine = mine?.slotId == slot.id,
            isPeer = peer?.slotId == slot.id,
            selected = selectedSlotId == slot.id || mine?.slotId == slot.id,
            actionable = offersAgreement,
            select = {
              if (offersAgreement) selectedSlotId = slot.id
            },
          )
        }
      }
      scheduleStatusLine(sending, sendFailed, counterFailed, mine, peer, calendarNote)?.let { status ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          Icon(painterResource(status.icon), null, Modifier.size(13.dp), tint = status.ink)
          Text(status.text, fontSize = 13.sp, color = status.ink)
        }
      }
      if (offersAgreement && !calendarGranted) {
        PopopxSchedulePermissionRow { calendarGranted = true }
      }
      if (offersAgreement) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          ScheduleActionButton(
            PopopxScheduleCopy.agree(),
            filled = true,
            enabled = selectedSlotId != null && !sending,
            loading = sending,
            loadingTitle = PopopxScheduleCopy.sending(),
            modifier = Modifier.weight(1f)
          ) { agree() }
          ScheduleActionButton(
            PopopxScheduleCopy.counter(),
            filled = false,
            enabled = !sending && !counterSending,
            loading = counterSending,
            loadingTitle = PopopxScheduleCopy.sending(),
            modifier = Modifier.weight(1f)
          ) { suggestCounter() }
        }
      }
    }
  }
}

@Composable
private fun scheduleHeader(
  proposal: PopopxScheduleProposal,
  mine: PopopxScheduleReceipt?,
  peer: PopopxScheduleReceipt?
) {
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Box(
      Modifier.size(32.dp).clip(RoundedCornerShape(PopopxRadiusChip)).background(PopopxBrand.copy(alpha = 0.12f)),
      contentAlignment = Alignment.Center
    ) {
      Icon(painterResource(MR.images.ic_calendar), null, Modifier.size(17.dp), tint = PopopxBrand)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        if (proposal.state == PopopxScheduleProposal.State.COUNTER) PopopxScheduleCopy.counterBadge()
        else PopopxScheduleCopy.spokenPrefix(),
        fontSize = 12.sp,
        color = MaterialTheme.colors.secondary
      )
      // The confirmation chip rides beside the round title, not at the row's trailing edge: the
      // content column is narrower than title + chip side by side, and a trailing chip squeezed
      // the title instead.
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          PopopxScheduleCopy.round(proposal.round),
          fontSize = 17.sp,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.onBackground,
          // One line in every locale: the chip is fixed-size, and a wrapped "Round / 1" reads as
          // broken rather than compact. A long translation ellipsizes instead of re-flowing.
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        if (mine != null && peer != null && mine.slotId == peer.slotId && mine.start == peer.start && mine.minutes == peer.minutes) {
          Chip(PopopxScheduleCopy.bothAgreed(), filled = true)
        }
      }
    }
  }
}

@Composable
private fun privacyLine() {
  Row(
    Modifier
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(PopopxMesh.copy(alpha = 0.12f))
      .padding(horizontal = 8.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(4.dp)
  ) {
    Icon(painterResource(MR.images.ic_lock_filled), null, Modifier.size(12.dp), tint = PopopxMeshInk)
    Text(PopopxScheduleCopy.privacyLine(), fontSize = 12.sp, color = PopopxMeshInk)
  }
}

@Composable
private fun slotRow(
  slot: PopopxScheduleSlot,
  isMine: Boolean,
  isPeer: Boolean,
  selected: Boolean,
  actionable: Boolean,
  select: () -> Unit
) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Surface(
    shape = shape,
    color = if (selected) PopopxBrand.copy(alpha = 0.08f) else PopopxCanvas,
    border = BorderStroke(
      1.dp,
      if (selected) PopopxBrand.copy(alpha = 0.7f) else PopopxHairlineInner,
    ),
    modifier = Modifier
      .fillMaxWidth()
      .heightIn(min = 44.dp)
      .clickable(enabled = actionable, onClick = select)
  ) {
    Row(
      Modifier.padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Icon(
        painterResource(if (selected) MR.images.ic_check_circle_filled else MR.images.ic_circle),
        null,
        Modifier.size(16.dp),
        tint = if (selected) PopopxBrand else PopopxLabelHint
      )
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          PopopxScheduleTime.dayText(slot.start),
          fontSize = 15.sp,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.onBackground
        )
        Text(
          "${PopopxScheduleTime.rangeText(slot.start, slot.minutes)} · ${PopopxScheduleTime.durationText(slot.minutes)}",
          fontSize = 12.sp,
          color = MaterialTheme.colors.secondary
        )
      }
      if (isMine) Chip(PopopxScheduleCopy.youChip(), filled = true)
      if (isPeer) Chip(PopopxScheduleCopy.peerChip(), filled = false)
    }
  }
}

private data class ScheduleStatus(val text: String, val icon: ImageResource, val ink: Color)

@Composable
private fun scheduleStatusLine(
  sending: Boolean,
  sendFailed: Boolean,
  counterFailed: Boolean,
  mine: PopopxScheduleReceipt?,
  peer: PopopxScheduleReceipt?,
  calendarNote: PopopxCalendarInsert?
): ScheduleStatus? {
  val note = calendarNote?.let { " · ${calendarNoteText(it)}" } ?: ""
  val noteFailed = calendarNote != null && calendarNote != PopopxCalendarInsert.ADDED
  if (sending) return ScheduleStatus(PopopxScheduleCopy.sending(), MR.images.ic_arrow_upward, MaterialTheme.colors.secondary)
  if (sendFailed) return ScheduleStatus(PopopxScheduleCopy.sendFailed(), MR.images.ic_warning, MaterialTheme.colors.error)
  if (counterFailed) return ScheduleStatus(PopopxScheduleCopy.counterFailed(), MR.images.ic_warning, MaterialTheme.colors.error)
  if (mine != null && peer != null) {
    if (mine.slotId == peer.slotId && mine.start == peer.start && mine.minutes == peer.minutes) {
      return ScheduleStatus(
        PopopxScheduleCopy.bothAgreed() + note,
        MR.images.ic_check_circle_filled,
        if (noteFailed) MaterialTheme.colors.secondary else PopopxSuccessInk
      )
    }
    return ScheduleStatus(
      PopopxScheduleCopy.peerDifferent(PopopxScheduleTime.rangeText(peer.start, peer.minutes)),
      MR.images.ic_info,
      PopopxBrand
    )
  }
  if (mine != null) {
    return ScheduleStatus(
      PopopxScheduleCopy.mineOnly() + note,
      if (noteFailed) MR.images.ic_info else MR.images.ic_schedule,
      if (noteFailed) MaterialTheme.colors.secondary else PopopxBrand
    )
  }
  if (peer != null) {
    return ScheduleStatus(PopopxScheduleCopy.peerOnly(), MR.images.ic_check_circle_filled, PopopxBrand)
  }
  return null
}

@Composable
private fun Chip(text: String, filled: Boolean) {
  Text(
    text,
    fontSize = 11.sp,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
    color = if (filled) PopopxBrand else MaterialTheme.colors.secondary,
    modifier = Modifier
      .clip(CircleShape)
      .background(if (filled) PopopxBrand.copy(alpha = 0.14f) else PopopxSeparator)
      .padding(horizontal = 8.dp, vertical = 2.dp)
  )
}

@Composable
private fun ScheduleActionButton(
  title: String,
  filled: Boolean,
  enabled: Boolean,
  loading: Boolean,
  loadingTitle: String,
  modifier: Modifier = Modifier,
  click: () -> Unit
) {
  Surface(
    shape = RoundedCornerShape(PopopxRadiusControl),
    color = if (filled) PopopxBrand else PopopxSurface,
    border = if (filled) null else BorderStroke(1.dp, PopopxLabelHint),
    modifier = modifier
      .heightIn(min = 44.dp)
      .clickable(enabled = enabled, onClick = click)
  ) {
    Row(
      Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      if (loading) {
        CircularProgressIndicator(
          modifier = Modifier.size(14.dp),
          strokeWidth = 2.dp,
          color = if (filled) PopopxOnBrand else PopopxBrand
        )
      }
      Text(
        if (loading) loadingTitle else title,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (filled) PopopxOnBrand else MaterialTheme.colors.onBackground,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

// MARK: - Booking receipt (popopx.booking.receipt.v1)

/** A booking service's confirmation, rendered from numbers only; its one action is a local write. */
@Composable
fun PopopxBookingCardView(receipt: PopopxBookingReceipt) {
  val scope = rememberCoroutineScope()
  var busy by remember(receipt.bookingId) { mutableStateOf(false) }
  var note by remember(receipt.bookingId) { mutableStateOf<PopopxCalendarInsert?>(null) }
  val added = note == PopopxCalendarInsert.ADDED
  var calendarGranted by remember { mutableStateOf(PopopxScheduleCalendarHost.bridge?.permissionsGranted() ?: false) }

  val shape = RoundedCornerShape(PopopxRadiusCard)
  Surface(
    Modifier.fillMaxWidth(),
    shape = shape,
    color = PopopxSurface,
    border = BorderStroke(0.5.dp, PopopxHairlineInner),
    elevation = if (isInDarkTheme()) 0.dp else 1.dp,
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
          Modifier.size(32.dp).clip(RoundedCornerShape(PopopxRadiusChip)).background(PopopxBrand.copy(alpha = 0.12f)),
          contentAlignment = Alignment.Center
        ) {
          Icon(painterResource(MR.images.ic_calendar), null, Modifier.size(17.dp), tint = PopopxBrand)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(PopopxBookingCopy.spokenPrefix(), fontSize = 12.sp, color = MaterialTheme.colors.secondary)
          Text(
            receipt.service,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
          )
        }
        BookingStatePill(receipt.state)
      }
      Text(
        "${PopopxScheduleTime.dayText(receipt.start)} · ${PopopxScheduleTime.rangeText(receipt.start, receipt.minutes)} · ${PopopxScheduleTime.durationText(receipt.minutes)}",
        fontSize = 15.sp,
        color = MaterialTheme.colors.onBackground
      )
      if (receipt.state != PopopxBookingReceipt.State.CANCELLED) {
        if (!calendarGranted) PopularPermissionRowBooking { calendarGranted = true }
        ScheduleActionButton(
          if (added) PopopxBookingCopy.addedToCalendar() else PopopxBookingCopy.addToCalendar(),
          filled = true,
          enabled = !busy && !added,
          loading = busy,
          loadingTitle = PopopxBookingCopy.addToCalendar()
        ) {
          scope.launch {
            busy = true
            note = null
            // The service name is already on this card, so it adds no detail the row did not show.
            note = PopopxScheduleCalendarWriter.insert(receipt.start, receipt.minutes, receipt.service)
            busy = false
            calendarGranted = PopopxScheduleCalendarHost.bridge?.permissionsGranted() ?: false
          }
        }
        val failure = note?.takeIf { it != PopopxCalendarInsert.ADDED }
        if (failure != null) {
          val copy = when (failure) {
            PopopxCalendarInsert.PERMISSION_DENIED -> PopopxBookingCopy.calendarDenied()
            PopopxCalendarInsert.NO_WRITABLE_CALENDAR -> PopopxBookingCopy.calendarUnavailable()
            else -> PopopxBookingCopy.calendarFailed()
          }
          Text(copy, fontSize = 12.sp, color = MaterialTheme.colors.secondary)
        }
      }
    }
  }
}

@Composable
private fun PopularPermissionRowBooking(onResult: () -> Unit) {
  PopopxSchedulePermissionRow(onResult)
}

@Composable
private fun BookingStatePill(state: PopopxBookingReceipt.State) {
  val (fill, ink) = when (state) {
    PopopxBookingReceipt.State.CONFIRMED -> PopopxSuccess.copy(alpha = 0.14f) to PopopxSuccessInk
    PopopxBookingReceipt.State.PENDING -> PopopxBrand.copy(alpha = 0.12f) to PopopxBrand
    PopopxBookingReceipt.State.CANCELLED -> PopopxSeparator to MaterialTheme.colors.secondary
  }
  Text(
    PopopxBookingCopy.state(state),
    fontSize = 12.sp,
    color = ink,
    maxLines = 1,
    modifier = Modifier
      .clip(CircleShape)
      .background(fill)
      .padding(horizontal = 8.dp, vertical = 2.dp)
  )
}
