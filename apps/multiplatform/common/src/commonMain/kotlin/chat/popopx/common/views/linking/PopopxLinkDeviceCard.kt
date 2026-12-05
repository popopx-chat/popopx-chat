package chat.popopx.common.views.linking

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.AlertDialog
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
import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.linking.PopopxPhoneSync
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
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
 * Authorizing hands the offer to [PopopxPhoneSync], which sends PPX-LINK from the socket it keeps
 * listening on, then pushes the roster and (by default) the sealed history snapshot to the Mac's
 * `sync=` port. States stay coarse: Authorize → "Authorizing…" → "Authorization sent." — UDP has
 * no delivery proof, so there is no "verified" state.
 */
@Composable
fun PopopxLinkDeviceCard(
  offer: PopopxLinkOffer,
  phoneDisplayName: String?,
  onDismiss: () -> Unit,
) {
  var sending by remember { mutableStateOf(false) }
  var sent by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  var syncHistory by remember { mutableStateOf(true) }
  var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
  val live = offer.isLive(nowMs)

  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      nowMs = System.currentTimeMillis()
    }
  }
  LaunchedEffect(sent) {
    if (sent) {
      delay(1200)
      onDismiss()
    }
  }

  val send: () -> Unit = {
    sending = true
    failed = false
  }
  // The coroutine lives outside the click lambda so the dialog can be dismissed while it runs
  // without cancelling the handshake mid-flight: the card state is the only thing tied to this
  // composition, the sync loops belong to the singleton.
  LaunchedEffect(sending) {
    if (sending && !sent) {
      val ok = try {
        withTimeout(6_000) { PopopxPhoneSync.authorize(offer, phoneDisplayName, syncHistory) }
      } catch (e: Exception) {
        false
      }
      sending = false
      if (ok) sent = true else failed = true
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
            onCheckedChange = { if (!sending && !sent) syncHistory = it },
            enabled = !sending && !sent,
          )
        }
        when {
          !live -> Text(
            stringResource(MR.strings.link_device_expired),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          sent -> Text(stringResource(MR.strings.link_device_sent), style = PopopxTypeScale.subheadline)
          failed -> Text(
            stringResource(MR.strings.link_device_failed),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = send,
        enabled = live && !sending && !sent,
      ) {
        Text(
          if (sending) stringResource(MR.strings.link_device_sending)
          else stringResource(MR.strings.link_device_authorize),
          color = if (live && !sending && !sent) MaterialTheme.colors.primary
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
