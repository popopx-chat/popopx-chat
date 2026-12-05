package chat.popopx.common.views.linking

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import SectionBottomSpacer
import chat.popopx.common.linking.PopopxLinkedDeviceStore
import chat.popopx.common.linking.PopopxPhoneSync
import chat.popopx.common.linking.PopopxSyncJournal
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import java.text.DateFormat
import java.util.Date

/**
 * 「我 → 已关联设备」: the one desktop this phone is linked to, what the PPXSYNC1 loop has moved so
 * far, and a two-step revoke that sends `PPX-REVOKE 1 <token>` to the Mac before forgetting the
 * link locally. Copy never promises delivery — UDP has no receipt, and the Mac only learns of the
 * revoke when the datagram arrives.
 */
@Composable
fun PopopxLinkedDevicesSheet(close: () -> Unit) {
  val record = PopopxLinkedDeviceStore.record
  var confirmingRevoke by remember { mutableStateOf(false) }
  val revokedMessage = stringResource(MR.strings.linked_devices_revoked)

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.me_linked_devices))
    if (record == null) {
      PopopxSection {
        Text(
          stringResource(MR.strings.linked_devices_empty),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
        )
      }
    } else {
      PopopxSection(title = record.displayName) {
        PopopxLinkedRow(stringResource(MR.strings.link_device_device), record.deviceId ?: "—")
        PopopxLinkedRow(stringResource(MR.strings.linked_devices_address), record.endpoint)
        PopopxLinkedRow(
          stringResource(MR.strings.linked_devices_linked_at),
          remember(record.linkedAtMs) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
              .format(Date(record.linkedAtMs))
          },
        )
        PopopxLinkedRow(
          stringResource(MR.strings.link_device_sync_history),
          stringResource(if (record.syncHistory) MR.strings.linked_devices_on else MR.strings.linked_devices_off),
        )
      }
      PopopxSection(title = stringResource(MR.strings.linked_devices_stats)) {
        PopopxLinkedRow(stringResource(MR.strings.linked_devices_stat_sent), PopopxSyncJournal.envelopesOut.toString())
        PopopxLinkedRow(stringResource(MR.strings.linked_devices_stat_received), PopopxSyncJournal.envelopesIn.toString())
        PopopxLinkedRow(stringResource(MR.strings.linked_devices_stat_roster), PopopxSyncJournal.rosterRowsOut.toString())
        PopopxLinkedRow(stringResource(MR.strings.linked_devices_stat_messages), PopopxSyncJournal.messagesOut.toString())
        PopopxLinkedRow(stringResource(MR.strings.linked_devices_stat_history), PopopxSyncJournal.historyMessagesOut.toString())
      }
      PopopxSection(footnote = stringResource(MR.strings.linked_devices_revoke_note)) {
        if (confirmingRevoke) {
          Text(
            stringResource(MR.strings.linked_devices_revoke_confirm),
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.error,
          )
          Row(
            Modifier.fillMaxWidth().padding(top = PopopxSpace.s),
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            PopopxGhostButton(
              text = stringResource(MR.strings.cancel_verb),
              modifier = Modifier.weight(1f),
              onClick = { confirmingRevoke = false },
            )
            PopopxPrimaryButton(
              text = stringResource(MR.strings.linked_devices_revoke),
              modifier = Modifier.weight(1f),
              onClick = {
                PopopxPhoneSync.revoke()
                confirmingRevoke = false
                showToast(revokedMessage)
                close()
              },
            )
          }
        } else {
          PopopxGhostButton(
            text = stringResource(MR.strings.linked_devices_revoke),
            modifier = Modifier.fillMaxWidth(),
            onClick = { confirmingRevoke = true },
          )
        }
      }
    }
    SectionBottomSpacer()
  }
}

@Composable
private fun PopopxLinkedRow(label: String, value: String) {
  Row(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xs)) {
    Text(
      label,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      modifier = Modifier.weight(1f),
    )
    Text(value, style = PopopxTypeScale.caption)
  }
}
