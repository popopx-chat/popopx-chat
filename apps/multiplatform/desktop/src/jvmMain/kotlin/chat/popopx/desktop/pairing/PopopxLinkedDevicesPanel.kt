package chat.popopx.desktop.pairing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.desktop.shell.DesktopIndigo
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The device-management half of the pairing gate: what this Mac is linked to, the persisted Mock
 * switch, and the lock/revoke path. It is mounted from the Me tab and from the linked card so the
 * same state is reachable before and after onboarding.
 */
@Composable
fun PopopxLinkedDevicesPanel(close: () -> Unit) {
  val record = DesktopPairingStore.record
  val mock = DesktopPairingStore.mockEnabled
  val locked = DesktopPairingStore.lockedByPrimary
  val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

  // The panel outgrows a laptop window (record card + journal + roster + self-test + Mock + actions),
  // and the cardScreen modal gives content a bounded height with no scroll of its own: without this
  // the Mock switch and the lock note were clipped by the window edge with no way to reach them.
  // fillMaxSize claims the whole modal viewport so the scroll range is the visible remainder, and the
  // 32.dp bottom padding sits INSIDE the scroll content so the last row clears the window edge.
  Column(
    Modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(2.dp)
      .padding(bottom = 32.dp)
  ) {
    Text(stringResource(MR.strings.shell_ld_title), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
    Spacer(Modifier.height(6.dp))
    when {
      locked -> StatusPill(stringResource(MR.strings.shell_card_revoked), Color(0xFFFF453A))
      record == null -> StatusPill(stringResource(MR.strings.shell_dot_unlinked), Color(0xFFFF9F0A))
      else -> StatusPill(stringResource(if (record.simulated) MR.strings.shell_status_mock_link else MR.strings.shell_status_linked), Color(0xFF34C759))
    }
    Spacer(Modifier.height(16.dp))
    if (record != null) {
      Column(
        Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)
      ) {
        InfoRow(stringResource(MR.strings.shell_ld_phone), record.displayName)
        InfoRow(stringResource(MR.strings.shell_ld_device_id), record.deviceId)
        InfoRow(stringResource(MR.strings.shell_ld_linked_at), if (record.linkedAtMs > 0) formatter.format(Date(record.linkedAtMs)) else stringResource(MR.strings.shell_ld_unknown))
        InfoRow(stringResource(MR.strings.shell_ld_source), stringResource(if (record.simulated) MR.strings.shell_mock_record else MR.strings.shell_ld_source_scan))
      }
      Spacer(Modifier.height(16.dp))
    }
    Text(stringResource(MR.strings.shell_ld_sync_channel), fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Text(
      if (DesktopSyncListener.running) {
        stringResource(MR.strings.shell_ld_channel_listening, DesktopSyncListener.port)
      } else {
        stringResource(MR.strings.shell_ld_channel_offline)
      },
      fontSize = 11.sp,
      color = desktopSecondaryInk(),
    )
    Spacer(Modifier.height(8.dp))
    Column(
      Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)
    ) {
      InfoRow(stringResource(MR.strings.shell_ld_journal_envelopes), "${DesktopSyncJournal.envelopes}")
      InfoRow(stringResource(MR.strings.shell_ld_journal_roster), stringResource(MR.strings.shell_ld_roster_rows, DesktopSyncJournal.rosterRows, DesktopSyncJournal.missingRosterRows))
      InfoRow(stringResource(MR.strings.shell_ld_journal_messages), stringResource(MR.strings.shell_ld_messages_rows, DesktopSyncJournal.appliedMessages, DesktopSyncJournal.appliedReceipts, DesktopSyncJournal.appliedRecalls))
      InfoRow(stringResource(MR.strings.shell_ld_journal_history), "${DesktopSyncJournal.historyMessages}")
      InfoRow(stringResource(MR.strings.shell_ld_journal_health), "${DesktopSyncJournal.healthBriefs}")
      InfoRow(
        stringResource(MR.strings.shell_ld_journal_recent),
        if (DesktopSyncJournal.lastEnvelopeAtMs > 0) formatter.format(Date(DesktopSyncJournal.lastEnvelopeAtMs)) else stringResource(MR.strings.shell_ld_none),
      )
    }
    Spacer(Modifier.height(6.dp))
    Text(DesktopSyncJournal.lastNote.ifEmpty { stringResource(MR.strings.shell_ld_journal_empty) }, fontSize = 10.sp, color = desktopSecondaryInk())
    val rosterRows = PopopxLinkedRoster.rows
    if (rosterRows.isNotEmpty()) {
      Spacer(Modifier.height(16.dp))
      Text(stringResource(MR.strings.shell_ld_linked_roster), fontWeight = FontWeight.Medium, fontSize = 13.sp)
      Text(stringResource(MR.strings.shell_ld_linked_roster_note), fontSize = 11.sp, color = desktopSecondaryInk())
      Spacer(Modifier.height(6.dp))
      Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
        val ordered = rosterRows.sortedByDescending { it.updatedAtMs }
        ordered.take(8).forEach { row -> LinkedRosterLine(row) }
        val extra = ordered.size - 8
        if (extra > 0) {
          Text(stringResource(MR.strings.shell_ld_roster_more, extra), fontSize = 11.sp, color = desktopSecondaryInk())
        }
      }
    }
    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = { DesktopSyncListener.runSelfTest() }) {
      Text(stringResource(MR.strings.shell_ld_self_test), fontSize = 12.sp)
    }
    Spacer(Modifier.height(16.dp))
    Text(stringResource(MR.strings.shell_mock_title), fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Text(
      stringResource(MR.strings.shell_ld_mock_desc),
      fontSize = 11.sp,
      color = desktopSecondaryInk(),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
      Switch(
        checked = mock,
        onCheckedChange = { DesktopPairingStore.setMock(it) },
        colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = DesktopIndigo),
      )
      Spacer(Modifier.width(8.dp))
      Text(stringResource(if (mock) MR.strings.shell_on else MR.strings.shell_off), fontSize = 12.sp, color = desktopSecondaryInk())
    }
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      if (record != null || locked) {
        OutlinedButton(
          onClick = {
            DesktopPairingStore.clear(locked = false)
            chatModel.chatId.value = null
            chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
            close()
          }
        ) { Text(stringResource(MR.strings.shell_ld_repair_qr), fontSize = 12.sp) }
      }
      Button(
        onClick = {
          DesktopPairingStore.clear(locked = true)
          chatModel.chatId.value = null
          chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
          close()
        },
        colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFD70015), contentColor = Color.White),
      ) { Text(stringResource(MR.strings.shell_ld_unlink_lock), fontSize = 12.sp) }
    }
    Spacer(Modifier.height(10.dp))
    Text(
      stringResource(MR.strings.shell_ld_lock_note),
      fontSize = 10.sp,
      color = desktopSecondaryInk(),
    )
  }
}

@Composable
private fun LinkedRosterLine(row: PopopxLinkedRosterRow) {
  val ink = if (row.listed) MaterialTheme.colors.onBackground else desktopSecondaryInk()
  Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(
      Modifier.size(6.dp).clip(CircleShape)
        .background(if (row.listed) Color(0xFF34C759) else desktopSecondaryInk().copy(alpha = 0.5f))
    )
    Spacer(Modifier.width(8.dp))
    Text(row.name, fontSize = 11.sp, color = ink, maxLines = 1, modifier = Modifier.weight(1f))
    Text(row.kindLabel(), fontSize = 10.sp, color = desktopSecondaryInk(), maxLines = 1)
  }
}

@Composable
private fun StatusPill(text: String, color: Color) {
  Row(
    Modifier.clip(RoundedCornerShape(9.dp)).background(color.copy(alpha = 0.16f)).padding(horizontal = 10.dp, vertical = 5.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(7.dp).clip(CircleShape).background(color))
    Spacer(Modifier.width(7.dp))
    Text(text, fontSize = 12.sp, color = color, fontWeight = FontWeight.Medium)
  }
}

@Composable
private fun InfoRow(label: String, value: String) {
  Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
    Text(label, fontSize = 11.sp, color = desktopSecondaryInk(), modifier = Modifier.width(72.dp))
    Text(value, fontSize = 11.sp, maxLines = 2)
  }
}
