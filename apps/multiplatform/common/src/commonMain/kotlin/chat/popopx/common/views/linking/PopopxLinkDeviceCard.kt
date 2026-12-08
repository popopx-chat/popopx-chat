package chat.popopx.common.views.linking

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.AlertDialog
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Switch
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.linking.PopopxAuthorizeResult
import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.linking.PopopxPhoneSync
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/**
 * The native confirmation card shown when the scanner, the gallery picker, a paste or a
 * `popopx://link-device` deep link yields an offer. This card IS the security gate of v1: the QR
 * is the only out-of-band channel, so what left the Mac (name, device id, the exact `lan:port`
 * datagram destination and the 5-minute expiry) is put on screen before anything is sent, and
 * the button is the only way bytes leave the phone.
 *
 * Authorizing hands the offer to [PopopxPhoneSync], which sends the PPX-LINK handshake from the
 * socket it keeps listening on and then waits (bounded) for the Mac's `PPX-LINK-ACK` on that same
 * socket. One authorize runs at a time: the button locks on tap and the engine refuses a second
 * submit while the first is in flight. States stay honest: Authorize → "Authorizing…" (progress
 * running) → success toast + the card closes itself, only when the ACK arrived and the contacts
 * snapshot plus the sealed entitlement left the phone; a silent network shows the target `IP:Port`
 * and the timeout instead of a fake success and re-enables the button.
 */
@Composable
fun PopopxLinkDeviceCard(
  offer: PopopxLinkOffer,
  phoneDisplayName: String?,
  onDismiss: () -> Unit,
) {
  var sending by remember { mutableStateOf(false) }
  var outcome by remember { mutableStateOf<PopopxAuthorizeResult?>(null) }
  var syncHistory by remember { mutableStateOf(true) }
  var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
  val live = offer.isLive(nowMs)

  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      nowMs = System.currentTimeMillis()
    }
  }
  LaunchedEffect(outcome) {
    if (outcome is PopopxAuthorizeResult.Linked) {
      // Success receipt: the Mac's PPX-LINK-ACK arrived and PopopxPhoneSync already pushed the
      // contacts snapshot and the sealed entitlement — confirm it and close the page by itself.
      showToast(generalGetString(MR.strings.link_device_linked_toast))
      delay(900)
      onDismiss()
    }
  }

  val send: () -> Unit = send@{
    // Re-entry guard on top of the disabled button: a tap that lands before the disable
    // recomposes must not start a second handshake burst.
    if (sending || outcome is PopopxAuthorizeResult.Linked) return@send
    sending = true
    outcome = null
  }
  // The coroutine lives outside the click lambda so the dialog can be dismissed while it runs
  // without cancelling the handshake mid-flight: the card state is the only thing tied to this
  // composition, the sync loops belong to the singleton.
  LaunchedEffect(sending) {
    if (sending) {
      val result = try {
        withTimeout(8_000) { PopopxPhoneSync.authorize(offer, phoneDisplayName, syncHistory) }
      } catch (e: Exception) {
        PopopxAuthorizeResult.SendFailed
      }
      sending = false
      outcome = result
    }
  }

  val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

  AlertDialog(
    onDismissRequest = { if (!sending) onDismiss() },
    title = {
      Text(stringResource(MR.strings.link_device_card_title), style = PopopxTypeScale.headline)
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
        Text(stringResource(MR.strings.link_device_card_body), style = PopopxTypeScale.body)
        PopopxLinkDetailRow(stringResource(MR.strings.link_device_device), offer.deviceId ?: offer.macName ?: "—")
        PopopxLinkDetailRow(stringResource(MR.strings.link_device_address), offer.endpoint)
        if (offer.syncPort != null) {
          PopopxLinkDetailRow(stringResource(MR.strings.link_device_sync_port), offer.syncPort.toString())
        }
        PopopxLinkDetailRow(
          stringResource(MR.strings.link_device_expires),
          clock.format(Date(offer.expiresAtMs)),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Column(Modifier.weight(1f)) {
            Text(stringResource(MR.strings.link_device_sync_history), style = PopopxTypeScale.body)
            Text(
              stringResource(MR.strings.link_device_sync_history_note),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
            )
          }
          Switch(
            checked = syncHistory,
            onCheckedChange = { if (!sending && outcome !is PopopxAuthorizeResult.Linked) syncHistory = it },
            enabled = !sending && outcome !is PopopxAuthorizeResult.Linked,
          )
        }
        if (sending) {
          LinearProgressIndicator(Modifier.fillMaxWidth())
          Text(
            stringResource(MR.strings.link_device_sending),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
        }
        when {
          !live -> Text(
            stringResource(MR.strings.link_device_expired),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          outcome is PopopxAuthorizeResult.Linked -> Text(
            stringResource(MR.strings.link_device_linked),
            style = PopopxTypeScale.subheadline,
          )
          outcome is PopopxAuthorizeResult.Busy -> Text(
            stringResource(MR.strings.link_device_sending),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
          outcome is PopopxAuthorizeResult.NoAck -> Text(
            String.format(stringResource(MR.strings.link_device_no_ack), offer.endpoint),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          outcome is PopopxAuthorizeResult.SendFailed -> Text(
            String.format(stringResource(MR.strings.link_device_send_failed), offer.endpoint),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = send,
        enabled = live && !sending && outcome !is PopopxAuthorizeResult.Linked,
      ) {
        Text(
          if (sending) stringResource(MR.strings.link_device_sending)
          else stringResource(MR.strings.link_device_authorize),
          color = if (live && !sending && outcome !is PopopxAuthorizeResult.Linked) MaterialTheme.colors.primary
          else MaterialTheme.colors.primary.copy(alpha = 0.4f),
        )
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !sending) {
        Text(stringResource(MR.strings.cancel_verb))
      }
    },
  )
}

@Composable
private fun PopopxLinkDetailRow(label: String, value: String) {
  Row(Modifier.fillMaxWidth()) {
    Text(
      label,
      style = PopopxTypeScale.caption,
      fontWeight = FontWeight.Medium,
      modifier = Modifier.padding(end = PopopxSpace.xs),
    )
    Text(value, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f))
  }
}
