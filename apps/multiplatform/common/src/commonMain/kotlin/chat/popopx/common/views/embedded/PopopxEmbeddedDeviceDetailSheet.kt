package chat.popopx.common.views.embedded

import SectionBottomSpacer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.embedded.POPOPX_PECS_AUTH_PREFIX
import chat.popopx.common.embedded.POPOPX_PECS_CRL_PREFIX
import chat.popopx.common.embedded.PopopxEmbeddedDeviceStore
import chat.popopx.common.embedded.popopxPecsDatagram
import chat.popopx.common.embedded.popopxPecsPushDatagram
import chat.popopx.common.embedded.popopxRevokeEmbeddedDevice
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.newchat.QRCode
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * One authorized PECS node: the exact grant envelope it holds (QR + copy + LAN push), the two-step
 * revoke that signs a CRL before anything is persisted, and — once revoked — the CRL envelope to
 * hand over. Every action carries a synchronous busy latch, so a fast double tap can neither sign
 * twice nor race two pushes.
 */
@Composable
fun PopopxEmbeddedDeviceDetailSheet(deviceId: String, close: () -> Unit) {
  val ledger = PopopxEmbeddedDeviceStore.state
  val record = ledger.devices.firstOrNull { it.deviceId == deviceId }
  var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
  var pushingGrant by remember { mutableStateOf(false) }
  var grantPushOk by remember { mutableStateOf<Boolean?>(null) }
  var pushingCrl by remember { mutableStateOf(false) }
  var crlPushOk by remember { mutableStateOf<Boolean?>(null) }
  var confirmingRevoke by remember { mutableStateOf(false) }
  var revoking by remember { mutableStateOf(false) }
  var revokeFailed by remember { mutableStateOf(false) }
  val clipboard = LocalClipboardManager.current
  val copiedMessage = stringResource(MR.strings.embedded_copied)
  val copiedClipboardMessage = stringResource(MR.strings.copied)
  val revokedMessage = stringResource(MR.strings.embedded_revoked)

  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      nowMs = System.currentTimeMillis()
    }
  }
  LaunchedEffect(pushingGrant) {
    if (!pushingGrant) return@LaunchedEffect
    val lan = record?.lanAddress
    val port = record?.port
    val grant = record?.grantJson
    val ok = if (lan != null && port != null && grant != null) {
      withContext(Dispatchers.IO) {
        popopxPecsDatagram(POPOPX_PECS_AUTH_PREFIX, grant)?.let { popopxPecsPushDatagram(lan, port, it) } ?: false
      }
    } else {
      false
    }
    grantPushOk = ok
    pushingGrant = false
  }
  LaunchedEffect(pushingCrl) {
    if (!pushingCrl) return@LaunchedEffect
    val lan = record?.lanAddress
    val port = record?.port
    val crl = PopopxEmbeddedDeviceStore.state.crlJson
    val ok = if (lan != null && port != null && crl != null) {
      withContext(Dispatchers.IO) {
        popopxPecsDatagram(POPOPX_PECS_CRL_PREFIX, crl)?.let { popopxPecsPushDatagram(lan, port, it) } ?: false
      }
    } else {
      false
    }
    crlPushOk = ok
    pushingCrl = false
  }
  LaunchedEffect(revoking) {
    if (!revoking) return@LaunchedEffect
    val ok = withContext(Dispatchers.IO) { popopxRevokeEmbeddedDevice(deviceId) }
    revoking = false
    if (ok) {
      revokeFailed = false
      confirmingRevoke = false
      showToast(revokedMessage)
    } else {
      revokeFailed = true
    }
  }

  ColumnWithScrollBar {
    AppBarTitle(record?.displayName ?: stringResource(MR.strings.embedded_title))
    if (record != null) {
      val status = popopxEmbeddedStatusOf(record, nowMs)
      PopopxSection(title = record.deviceId) {
        Row(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xs), verticalAlignment = Alignment.CenterVertically) {
          EmbeddedStatusPill(status)
          Spacer(Modifier.width(PopopxSpace.s))
          val remaining = popopxEmbeddedRemaining(record, nowMs)
          Text(
            remaining ?: remember(record.expiresAtMs) {
              DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(record.expiresAtMs))
            },
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
        }
        if (record.chip != null) {
          PopopxEmbeddedDetailRow(stringResource(MR.strings.embedded_pair_chip), record.chip)
        }
        if (record.scopes.isNotEmpty()) {
          // stringResource is called in the composable body, not inside a lambda: the scope list is
          // short, so one loop is clearer than a remembered map.
          val labels = mutableListOf<String>()
          for ((scope, res) in popopxEmbeddedScopeOptions) {
            if (scope in record.scopes) labels += stringResource(res)
          }
          PopopxEmbeddedDetailRow(stringResource(MR.strings.embedded_pair_scopes_title), labels.joinToString(" · "))
        }
      }

      PopopxSection(title = stringResource(MR.strings.embedded_qr_title)) {
        QRCode(
          record.grantJson,
          withLogo = false,
          padding = PaddingValues(vertical = PopopxSpace.s),
        )
        Row(
          Modifier.fillMaxWidth().padding(top = PopopxSpace.s),
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          PopopxGhostButton(
            text = stringResource(MR.strings.embedded_copy_grant),
            modifier = Modifier.weight(1f),
            onClick = {
              clipboard.setText(AnnotatedString(record.grantJson))
              showToast(copiedMessage)
            },
          )
          if (record.lanAddress != null && record.port != null) {
            PopopxPrimaryButton(
              text = stringResource(MR.strings.embedded_push_lan),
              modifier = Modifier.weight(1f),
              enabled = !pushingGrant && status == PopopxEmbeddedDeviceStatus.ACTIVE,
              loading = pushingGrant,
              loadingText = stringResource(MR.strings.embedded_pushing),
              onClick = { if (!pushingGrant) pushingGrant = true },
            )
          }
        }
        if (record.lanAddress == null) {
          Text(
            stringResource(MR.strings.embedded_push_no_address),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
        }
        when (grantPushOk) {
          true -> Text(
            stringResource(MR.strings.embedded_push_ok),
            style = PopopxTypeScale.caption,
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
          false -> Text(
            String.format(stringResource(MR.strings.embedded_push_failed), "${record.lanAddress}:${record.port}"),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.error,
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
          null -> {}
        }
      }

      if (!record.isRevoked) {
        PopopxSection(footnote = if (revokeFailed) stringResource(MR.strings.embedded_revoke_failed) else null) {
          if (confirmingRevoke) {
            Text(
              stringResource(MR.strings.embedded_revoke_confirm),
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
                onClick = { if (!revoking) confirmingRevoke = false },
              )
              PopopxPrimaryButton(
                text = stringResource(MR.strings.embedded_revoke),
                modifier = Modifier.weight(1f),
                enabled = !revoking,
                loading = revoking,
                loadingText = stringResource(MR.strings.embedded_revoking),
                onClick = { if (!revoking) revoking = true },
              )
            }
          } else {
            PopopxGhostButton(
              text = stringResource(MR.strings.embedded_revoke),
              modifier = Modifier.fillMaxWidth(),
              onClick = { if (!revoking) confirmingRevoke = true },
            )
          }
        }
      }

      val crl = ledger.crlJson
      if (record.isRevoked && crl != null) {
        PopopxSection(title = stringResource(MR.strings.embedded_crl_title)) {
          Text(
            String.format(stringResource(MR.strings.embedded_crl_epoch_format), ledger.epoch.toInt()),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
          QRCode(
            crl,
            withLogo = false,
            padding = PaddingValues(vertical = PopopxSpace.s),
          )
          Row(
            Modifier.fillMaxWidth().padding(top = PopopxSpace.s),
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            PopopxGhostButton(
              text = stringResource(MR.strings.copy_verb),
              modifier = Modifier.weight(1f),
              onClick = {
                clipboard.setText(AnnotatedString(crl))
                showToast(copiedClipboardMessage)
              },
            )
            if (record.lanAddress != null && record.port != null) {
              PopopxPrimaryButton(
                text = stringResource(MR.strings.embedded_push_lan),
                modifier = Modifier.weight(1f),
                enabled = !pushingCrl,
                loading = pushingCrl,
                loadingText = stringResource(MR.strings.embedded_pushing),
                onClick = { if (!pushingCrl) pushingCrl = true },
              )
            }
          }
          when (crlPushOk) {
            true -> Text(
              stringResource(MR.strings.embedded_push_ok),
              style = PopopxTypeScale.caption,
              modifier = Modifier.padding(top = PopopxSpace.xs),
            )
            false -> Text(
              String.format(stringResource(MR.strings.embedded_push_failed), "${record.lanAddress}:${record.port}"),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.error,
              modifier = Modifier.padding(top = PopopxSpace.xs),
            )
            null -> {}
          }
        }
      }
    } else {
      PopopxSection {
        Text("—", style = PopopxTypeScale.body)
      }
    }
    Spacer(Modifier.height(PopopxSpace.s))
    SectionBottomSpacer()
  }
}
