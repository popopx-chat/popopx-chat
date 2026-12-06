package chat.popopx.common.views.embedded

import SectionBottomSpacer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.embedded.PopopxEmbeddedDeviceRecord
import chat.popopx.common.embedded.PopopxEmbeddedDeviceStore
import chat.popopx.common.embedded.PopopxDevicePairRequests
import chat.popopx.common.embedded.PopopxPecsScopes
import chat.popopx.common.embedded.PopopxPecsValidity
import chat.popopx.common.embedded.popopxIssueEmbeddedGrant
import chat.popopx.common.embedded.popopxPecsKeySha256
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.components.PopopxEmptyCard
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxScanGate
import chat.popopx.common.ui.glass.PopopxGlassCard
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.newchat.QRCodeScanner
import chat.popopx.common.views.onboarding.PopopxOnboardingCheckSquare
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The localized label of each PECS scope, in the canonical order the grant carries. */
internal val popopxEmbeddedScopeOptions: List<Pair<String, StringResource>> = listOf(
  PopopxPecsScopes.SENSOR_READ to MR.strings.embedded_scope_sensor,
  PopopxPecsScopes.GPIO_CONTROL to MR.strings.embedded_scope_gpio,
  PopopxPecsScopes.D2D_RELAY to MR.strings.embedded_scope_relay,
  PopopxPecsScopes.OTA_VERIFY to MR.strings.embedded_scope_ota,
)

internal enum class PopopxEmbeddedDeviceStatus { ACTIVE, EXPIRED, REVOKED }

internal fun popopxEmbeddedStatusOf(device: PopopxEmbeddedDeviceRecord, nowMs: Long): PopopxEmbeddedDeviceStatus = when {
  device.isRevoked -> PopopxEmbeddedDeviceStatus.REVOKED
  device.isExpired(nowMs) -> PopopxEmbeddedDeviceStatus.EXPIRED
  else -> PopopxEmbeddedDeviceStatus.ACTIVE
}

/**
 * 「我 → 我的设备」: every PECS node this phone has authorized, each card carrying the name, chip,
 * device id, granted scopes and the live countdown. Both entry points (camera and clipboard) hand a
 * parsed [PopopxDevicePairOffer] to the global bus, so the authorization sheet never depends on
 * which surface produced the code.
 */
@Composable
fun PopopxEmbeddedDevicesView(close: () -> Unit) {
  val ledger = PopopxEmbeddedDeviceStore.state
  var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
  val scanner = remember { mutableStateOf(false) }
  val scanning by scanner
  val gate = remember { PopopxScanGate() }
  val clipboard = LocalClipboardManager.current
  val invalidMessage = stringResource(MR.strings.embedded_paste_invalid)

  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      nowMs = System.currentTimeMillis()
    }
  }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.embedded_title))
    Text(
      stringResource(MR.strings.embedded_subtitle),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      modifier = Modifier.padding(bottom = PopopxSpace.s),
    )
    if (ledger.devices.isEmpty()) {
      PopopxEmptyCard {
        Text(
          stringResource(MR.strings.embedded_empty_title),
          style = PopopxTypeScale.headline,
          modifier = Modifier.padding(bottom = PopopxSpace.xs),
        )
        Text(
          stringResource(MR.strings.embedded_empty_body),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
        )
      }
    } else {
      for (device in ledger.devices.sortedBy { it.deviceId }) {
        PopopxEmbeddedDeviceGlassCard(device, nowMs) {
          ModalManager.start.showModalCloseable(cardScreen = true) { closeDetail ->
            PopopxEmbeddedDeviceDetailSheet(device.deviceId, closeDetail)
          }
        }
        Spacer(Modifier.height(PopopxSpace.xs))
      }
    }
    Spacer(Modifier.height(PopopxSpace.s))
    if (!scanning) {
      // The camera sheet is an Android expect/actual; on desktop the paste field is the entry.
      if (appPlatform.isAndroid) {
        PopopxPrimaryButton(
          text = stringResource(MR.strings.embedded_scan),
          onClick = { if (!scanner.value) scanner.value = true },
        )
        Spacer(Modifier.height(PopopxSpace.xs))
      }
      PopopxGhostButton(
        text = stringResource(MR.strings.embedded_paste),
        onClick = {
          val text = clipboard.getText()?.text?.trim() ?: return@PopopxGhostButton
          val offer = PopopxDevicePairOffer.parse(text)
          if (offer != null) {
            PopopxDevicePairRequests.pending = offer
          } else {
            showToast(invalidMessage)
          }
        },
      )
    } else if (appPlatform.isAndroid) {
      QRCodeScanner(scanner) { text ->
        if (!gate.begin(text)) return@QRCodeScanner false
        val offer = PopopxDevicePairOffer.parse(text)
        if (offer != null) {
          gate.finish(true)
          scanner.value = false
          PopopxDevicePairRequests.pending = offer
          true
        } else {
          gate.finish(false)
          AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.invalid_qr_code),
            text = invalidMessage,
          )
          false
        }
      }
    }
    SectionBottomSpacer()
  }
}

@Composable
private fun PopopxEmbeddedDeviceGlassCard(device: PopopxEmbeddedDeviceRecord, nowMs: Long, onClick: () -> Unit) {
  val status = popopxEmbeddedStatusOf(device, nowMs)
  PopopxGlassCard(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(16.dp))
      .clickable(onClick = onClick)
  ) {
    Column(Modifier.fillMaxWidth().padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            device.displayName ?: device.deviceId,
            style = PopopxTypeScale.body,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            device.chip ?: "—",
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
        }
        EmbeddedStatusPill(status)
      }
      Text(
        device.deviceId,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (device.scopes.isNotEmpty()) {
        Text(device.scopes.joinToString(" · "), style = PopopxTypeScale.caption, color = PopopxBrand)
      }
      val remaining = popopxEmbeddedRemaining(device, nowMs)
      if (remaining != null) {
        Text(remaining, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f))
      }
    }
  }
}

@Composable
internal fun EmbeddedStatusPill(status: PopopxEmbeddedDeviceStatus) {
  val label = when (status) {
    PopopxEmbeddedDeviceStatus.ACTIVE -> MR.strings.embedded_status_active
    PopopxEmbeddedDeviceStatus.EXPIRED -> MR.strings.embedded_status_expired
    PopopxEmbeddedDeviceStatus.REVOKED -> MR.strings.embedded_status_revoked
  }
  val color = when (status) {
    PopopxEmbeddedDeviceStatus.ACTIVE -> PopopxSuccess
    PopopxEmbeddedDeviceStatus.EXPIRED -> MaterialTheme.colors.onSurface.copy(alpha = 0.55f)
    PopopxEmbeddedDeviceStatus.REVOKED -> MaterialTheme.colors.error
  }
  Box(
    Modifier
      .clip(RoundedCornerShape(50))
      .background(color.copy(alpha = 0.14f))
      .padding(horizontal = PopopxSpace.s, vertical = 2.dp)
  ) {
    Text(stringResource(label), style = PopopxTypeScale.caption, color = color, fontWeight = FontWeight.Medium)
  }
}

/** "Expires in 6 d 23 h" style countdown; null once revoked or past the deadline. */
@Composable
internal fun popopxEmbeddedRemaining(device: PopopxEmbeddedDeviceRecord, nowMs: Long): String? {
  if (device.isRevoked) return null
  val remainingMs = device.expiresAtMs - nowMs
  if (remainingMs <= 0) return null
  val days = remainingMs / 86_400_000
  val hours = remainingMs % 86_400_000 / 3_600_000
  val minutes = remainingMs % 3_600_000 / 60_000
  val body = if (days > 0) {
    "$days ${stringResource(MR.strings.embedded_unit_days)} $hours ${stringResource(MR.strings.embedded_unit_hours)}"
  } else {
    "$hours ${stringResource(MR.strings.embedded_unit_hours)} $minutes ${stringResource(MR.strings.embedded_unit_minutes)}"
  }
  return String.format(stringResource(MR.strings.embedded_expires_in_format), body)
}

// MARK: - authorization sheet (bus-rendered from App(), like the link-device card)

/**
 * The pairing confirmation for a `popopx://device-pair` code. Shows exactly what will be signed
 * (device, chip, key fingerprint), lets the owner narrow the requested scopes and pick validity,
 * then mints the grant with the phone's owner key. The busy flag is set synchronously in the click
 * handler before the coroutine starts, so a double tap cannot sign twice.
 */
@Composable
fun PopopxDevicePairSheet(offer: PopopxDevicePairOffer, onDismiss: () -> Unit) {
  var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
  var selected by remember(offer) { mutableStateOf(offer.scopes.toSet()) }
  var validity by remember(offer) { mutableStateOf(PopopxPecsValidity.DAYS_7) }
  var issuing by remember(offer) { mutableStateOf(false) }
  var issued by remember(offer) { mutableStateOf(false) }
  var failed by remember(offer) { mutableStateOf(false) }
  var scopeMissing by remember(offer) { mutableStateOf(false) }
  val live = offer.isLive(nowMs)
  val fingerprint = remember(offer.devicePublicKey) {
    popopxPecsKeySha256(offer.devicePublicKey).take(16).chunked(4).joinToString(" ")
  }

  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      nowMs = System.currentTimeMillis()
    }
  }
  LaunchedEffect(issuing) {
    if (!issuing) return@LaunchedEffect
    val record = withContext(Dispatchers.IO) { popopxIssueEmbeddedGrant(offer, selected.toList(), validity) }
    issuing = false
    if (record != null) issued = true else failed = true
  }
  LaunchedEffect(issued) {
    if (issued) {
      delay(1200)
      onDismiss()
    }
  }

  AlertDialog(
    onDismissRequest = { if (!issuing) onDismiss() },
    title = { Text(stringResource(MR.strings.embedded_pair_title), style = PopopxTypeScale.headline) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
        PopopxEmbeddedDetailRow(stringResource(MR.strings.embedded_pair_device), offer.displayName ?: offer.deviceId)
        Row {
          Text(
            offer.deviceId,
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
        }
        if (offer.chip != null) {
          PopopxEmbeddedDetailRow(stringResource(MR.strings.embedded_pair_chip), offer.chip)
        }
        PopopxEmbeddedDetailRow(stringResource(MR.strings.embedded_pair_fingerprint), fingerprint)

        Text(stringResource(MR.strings.embedded_pair_scopes_title), style = PopopxTypeScale.body, fontWeight = FontWeight.Medium)
        for ((scope, label) in popopxEmbeddedScopeOptions) {
          Row(
            Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(8.dp))
              .clickable(enabled = !issuing && !issued) {
                selected = if (scope in selected) selected - scope else selected + scope
                scopeMissing = false
              }
              .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            PopopxOnboardingCheckSquare(scope in selected)
            Spacer(Modifier.width(PopopxSpace.s))
            Text(stringResource(label), style = PopopxTypeScale.body)
          }
        }
        if (scopeMissing) {
          Text(stringResource(MR.strings.embedded_pair_scope_required), style = PopopxTypeScale.caption, color = MaterialTheme.colors.error)
        }

        Text(stringResource(MR.strings.embedded_pair_validity_title), style = PopopxTypeScale.body, fontWeight = FontWeight.Medium)
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          PopopxChip(
            text = stringResource(MR.strings.embedded_validity_24h),
            selected = validity == PopopxPecsValidity.HOURS_24,
            onClick = { if (!issuing && !issued) validity = PopopxPecsValidity.HOURS_24 },
          )
          PopopxChip(
            text = stringResource(MR.strings.embedded_validity_7d),
            selected = validity == PopopxPecsValidity.DAYS_7,
            onClick = { if (!issuing && !issued) validity = PopopxPecsValidity.DAYS_7 },
          )
          PopopxChip(
            text = stringResource(MR.strings.embedded_validity_30d),
            selected = validity == PopopxPecsValidity.DAYS_30,
            onClick = { if (!issuing && !issued) validity = PopopxPecsValidity.DAYS_30 },
          )
        }

        if (issuing) {
          LinearProgressIndicator(Modifier.fillMaxWidth())
          Text(
            stringResource(MR.strings.embedded_pair_issuing),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
          )
        }
        when {
          !live -> Text(
            stringResource(MR.strings.embedded_pair_expired),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          failed -> Text(
            stringResource(MR.strings.embedded_pair_failed),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          issued -> Text(stringResource(MR.strings.embedded_push_ok), style = PopopxTypeScale.subheadline)
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = {
          if (issuing || issued) return@TextButton
          if (selected.isEmpty()) {
            scopeMissing = true
            return@TextButton
          }
          failed = false
          issuing = true
        },
        enabled = live && !issuing && !issued,
      ) {
        Text(
          if (issuing) stringResource(MR.strings.embedded_pair_issuing) else stringResource(MR.strings.embedded_pair_issue),
          color = if (live && !issuing && !issued) MaterialTheme.colors.primary
          else MaterialTheme.colors.primary.copy(alpha = 0.4f),
        )
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !issuing) {
        Text(stringResource(MR.strings.cancel_verb))
      }
    },
  )
}

@Composable
internal fun PopopxEmbeddedDetailRow(label: String, value: String) {
  Row(Modifier.fillMaxWidth()) {
    Text(
      label,
      style = PopopxTypeScale.caption,
      fontWeight = FontWeight.Medium,
      modifier = Modifier.padding(end = PopopxSpace.xs),
    )
    Text(
      value,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
