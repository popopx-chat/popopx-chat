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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import chat.popopx.common.embedded.PopopxEmbeddedIssueFailure
import chat.popopx.common.embedded.PopopxEmbeddedIssueResult
import chat.popopx.common.embedded.PopopxDevicePairRequests
import chat.popopx.common.embedded.PopopxPecsBleLink
import chat.popopx.common.embedded.PopopxPecsNearbyPeripheral
import chat.popopx.common.embedded.PopopxPecsOfferInputLayer
import chat.popopx.common.embedded.PopopxPecsOfferResult
import chat.popopx.common.embedded.PopopxPecsScopes
import chat.popopx.common.embedded.PopopxPecsValidity
import chat.popopx.common.embedded.popopxAttachEmbeddedBleAddress
import chat.popopx.common.embedded.popopxIssueEmbeddedGrantChecked
import chat.popopx.common.embedded.popopxPecsKeySha256
import chat.popopx.common.embedded.popopxPecsOfferValidate
import chat.popopx.common.embedded.rememberPopopxPecsBle
import chat.popopx.common.mesh.PopopxRadioReadiness
import chat.popopx.common.mesh.rememberPopopxMeshRadioGate
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.components.PopopxEmptyCard
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxScanGate
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.glass.PopopxGlassCard
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.showGuidance
import chat.popopx.common.views.newchat.QRCodeScanner
import chat.popopx.common.views.onboarding.PopopxOnboardingCheckSquare
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * device id, granted scopes, transports and the live countdown. Three entry points feed the one
 * authorization gate — the camera, the clipboard, and the native BLE radar (scan → connect → read
 * the Offer characteristic); the first two hand a parsed [PopopxDevicePairOffer] to the global bus,
 * while the radar keeps its GATT link local so the signed credential can be written straight back
 * to the device it belongs to.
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

  val ble = rememberPopopxPecsBle()
  val radioGate = rememberPopopxMeshRadioGate()
  val bleScope = rememberCoroutineScope()
  var bleScanning by remember { mutableStateOf(false) }
  var bleNearby by remember { mutableStateOf<List<PopopxPecsNearbyPeripheral>>(emptyList()) }
  var bleScanned by remember { mutableStateOf(false) }
  var bleScanFailed by remember { mutableStateOf(false) }
  var bleConnecting by remember { mutableStateOf<String?>(null) }
  var bleConnectFailed by remember { mutableStateOf(false) }
  var blePairing by remember { mutableStateOf<Pair<PopopxDevicePairOffer, PopopxPecsBleLink>?>(null) }

  // Same pre-flight as every other radio entry: a denial, an off Location switch or an off adapter
  // ends in the one guidance dialog that can fix it; only READY reaches the scan.
  val ensureRadioReady: suspend () -> Boolean = remember(radioGate) {
    {
      when (radioGate.ensureReady()) {
        PopopxRadioReadiness.READY -> true
        PopopxRadioReadiness.PERMISSIONS_MISSING -> {
          showGuidance(PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED)
          false
        }
        PopopxRadioReadiness.LOCATION_SERVICES_OFF -> {
          showGuidance(PopopxGuidanceKind.LOCATION_SERVICES_OFF, onConfirm = { radioGate.openLocationServices() })
          false
        }
        PopopxRadioReadiness.BLUETOOTH_OFF -> {
          showGuidance(PopopxGuidanceKind.BLUETOOTH_OFF, onConfirm = { radioGate.openBluetoothSwitch() })
          false
        }
      }
    }
  }

  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      nowMs = System.currentTimeMillis()
    }
  }
  // Leaving the screen must never leak an armed GATT link or an open pairing dialog.
  DisposableEffect(Unit) {
    onDispose {
      blePairing?.second?.close()
      blePairing = null
    }
  }

  fun startBleScan() {
    val host = ble ?: return
    if (bleScanning || bleConnecting != null) return
    bleScanning = true
    bleScanFailed = false
    bleScanned = false
    bleNearby = emptyList()
    bleScope.launch {
      try {
        if (!ensureRadioReady()) return@launch
        val results = try {
          host.scan(8_000)
        } catch (e: Exception) {
          bleScanFailed = true
          return@launch
        }
        bleNearby = results
        bleScanned = true
      } finally {
        bleScanning = false
      }
    }
  }

  fun connectPeripheral(peripheral: PopopxPecsNearbyPeripheral) {
    val host = ble ?: return
    if (bleConnecting != null || bleScanning) return
    bleConnecting = peripheral.address
    bleConnectFailed = false
    bleScope.launch {
      var link: PopopxPecsBleLink? = null
      try {
        if (!ensureRadioReady()) return@launch
        link = host.connect(peripheral.address)
        val value = link.readOfferValue()
        // A device this phone already knows is pinned to its recorded key; a first pairing has no
        // known key yet and relies on the signed offer itself.
        val trustedKey = ledger.devices.firstOrNull { it.bleAddress == peripheral.address }?.devicePublicKeyBytes
        val nowSeconds = System.currentTimeMillis() / 1000L
        val result = popopxPecsOfferValidate(
          value = value,
          layer = PopopxPecsOfferInputLayer.GATT_CHARACTERISTIC_BYTES,
          nowSeconds = nowSeconds,
          expectedDeviceKey = trustedKey,
        )
        when (result) {
          is PopopxPecsOfferResult.Valid -> {
            blePairing = PopopxDevicePairOffer.fromBinary(result.offer) to link
            // Ownership moved to the sheet; the finally block must not close it.
            link = null
          }

          is PopopxPecsOfferResult.Rejected -> {
            // Category and byte count only — never the value, key or binding material.
            Log.w(TAG, "pecs: offer rejected at ${result.stage} (${result.error}, ${value.size}B)")
            bleConnectFailed = true
          }
        }
      } catch (e: Exception) {
        bleConnectFailed = true
      } finally {
        link?.close()
        bleConnecting = null
      }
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
    if (ble != null) {
      PopopxSection(title = stringResource(MR.strings.embedded_ble_title)) {
        PopopxPrimaryButton(
          text = stringResource(MR.strings.embedded_ble_scan),
          enabled = !bleScanning && bleConnecting == null,
          loading = bleScanning,
          loadingText = stringResource(MR.strings.embedded_ble_scanning),
          onClick = { startBleScan() },
        )
        if (bleNearby.isNotEmpty()) {
          Text(
            stringResource(MR.strings.embedded_ble_hint),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
          for (peripheral in bleNearby) {
            Row(
              Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = !bleScanning && bleConnecting == null) { connectPeripheral(peripheral) }
                .padding(vertical = PopopxSpace.xs),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  peripheral.name ?: peripheral.address,
                  style = PopopxTypeScale.body,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  "${peripheral.address} · ${peripheral.rssi} dBm",
                  style = PopopxTypeScale.caption,
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
                )
              }
              Spacer(Modifier.width(PopopxSpace.s))
              Text(
                stringResource(
                  if (bleConnecting == peripheral.address) MR.strings.embedded_ble_connecting
                  else MR.strings.embedded_ble_connect,
                ),
                style = PopopxTypeScale.caption,
                color = PopopxBrand,
                fontWeight = FontWeight.Medium,
              )
            }
          }
        }
        if (bleScanned && bleNearby.isEmpty()) {
          Text(
            stringResource(MR.strings.embedded_ble_empty),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
        }
        if (bleScanFailed) {
          Text(
            stringResource(MR.strings.embedded_ble_scan_failed),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.error,
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
        }
        if (bleConnectFailed) {
          Text(
            stringResource(MR.strings.embedded_ble_connect_failed),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.error,
            modifier = Modifier.padding(top = PopopxSpace.xs),
          )
        }
      }
      Spacer(Modifier.height(PopopxSpace.s))
    }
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
      QRCodeScanner(scanner, showFailureAlert = false) { text ->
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

  blePairing?.let { (offer, link) ->
    PopopxDevicePairSheet(
      offer = offer,
      bleLink = link,
      onDismiss = {
        link.close()
        blePairing = null
      },
    )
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
      PopopxEmbeddedTransportBadges(device)
      val remaining = popopxEmbeddedRemaining(device, nowMs)
      if (remaining != null) {
        Text(remaining, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f))
      }
    }
  }
}

/** The three ways this record can move: live GATT nearby, LAN datagram, or the offline QR artifact. */
@Composable
internal fun PopopxEmbeddedTransportBadges(device: PopopxEmbeddedDeviceRecord) {
  val labels = buildList {
    if (device.bleAddress != null || "ble" in device.transports) add(MR.strings.embedded_transport_ble)
    if (device.lanAddress != null || "wifi" in device.transports) add(MR.strings.embedded_transport_lan)
    add(MR.strings.embedded_transport_qr)
  }
  val text = labels.map { stringResource(it) }.joinToString(" · ")
  Text(
    text,
    style = PopopxTypeScale.caption,
    color = PopopxBrand,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
  )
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
 * The pairing confirmation for a `popopx://device-pair` code — or for an offer read straight off a
 * device over GATT ([bleLink] non-null). Shows exactly what will be signed (device, chip, key
 * fingerprint), lets the owner narrow the requested scopes and pick validity, then mints the grant
 * with the phone's owner key. With a GATT link the freshly minted binary credential is written to
 * the device's Authorization characteristic before the sheet reports success, so "authorized" and
 * "delivered" are two separate, honest states. The busy flags are set synchronously in the click
 * handler, so a double tap can neither sign twice nor race two writes.
 */
@Composable
fun PopopxDevicePairSheet(
  offer: PopopxDevicePairOffer,
  onDismiss: () -> Unit,
  bleLink: PopopxPecsBleLink? = null,
) {
  var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
  var selected by remember(offer) {
    // A binary offer names no scopes; a radar pairing defaults to the full canonical set (the
    // owner can still narrow it below). QR codes keep exactly what the code requested.
    mutableStateOf(if (offer.scopes.isEmpty()) PopopxPecsScopes.ALL.toSet() else offer.scopes.toSet())
  }
  var validity by remember(offer) { mutableStateOf(PopopxPecsValidity.DAYS_7) }
  var issuing by remember(offer) { mutableStateOf(false) }
  var writing by remember(offer) { mutableStateOf(false) }
  var issued by remember(offer) { mutableStateOf(false) }
  var delivered by remember(offer) { mutableStateOf<Boolean?>(null) }
  var issueFailure by remember(offer) { mutableStateOf<PopopxEmbeddedIssueFailure?>(null) }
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
    val result = withContext(Dispatchers.IO) {
      popopxIssueEmbeddedGrantChecked(offer, selected.toList(), validity)
    }
    when (result) {
      is PopopxEmbeddedIssueResult.Failed -> issueFailure = result.reason
      is PopopxEmbeddedIssueResult.Issued -> {
        val credential = result.binaryCredential
        if (bleLink != null) {
          writing = true
          val ok = credential != null && runCatching {
            withContext(Dispatchers.IO) { bleLink.writeAuthorization(credential) }
          }.isSuccess
          writing = false
          popopxAttachEmbeddedBleAddress(result.record.deviceId, bleLink.address)
          delivered = ok
        }
        issued = true
      }
    }
    issuing = false
  }
  LaunchedEffect(issued, delivered) {
    // A partial success (signed, but the GATT write failed) stays on screen so the failure is read.
    if (issued && (bleLink == null || delivered == true)) {
      delay(1200)
      onDismiss()
    }
  }

  AlertDialog(
    onDismissRequest = { if (!issuing && !writing) onDismiss() },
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
              .clickable(enabled = !issuing && !writing && !issued) {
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
            onClick = { if (!issuing && !writing && !issued) validity = PopopxPecsValidity.HOURS_24 },
          )
          PopopxChip(
            text = stringResource(MR.strings.embedded_validity_7d),
            selected = validity == PopopxPecsValidity.DAYS_7,
            onClick = { if (!issuing && !writing && !issued) validity = PopopxPecsValidity.DAYS_7 },
          )
          PopopxChip(
            text = stringResource(MR.strings.embedded_validity_30d),
            selected = validity == PopopxPecsValidity.DAYS_30,
            onClick = { if (!issuing && !writing && !issued) validity = PopopxPecsValidity.DAYS_30 },
          )
        }

        if (issuing || writing) {
          LinearProgressIndicator(Modifier.fillMaxWidth())
          Text(
            stringResource(if (writing) MR.strings.embedded_pair_writing else MR.strings.embedded_pair_issuing),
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
          issueFailure == PopopxEmbeddedIssueFailure.EXPIRED -> Text(
            stringResource(MR.strings.embedded_pair_expired),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          issueFailure == PopopxEmbeddedIssueFailure.REPLAY -> Text(
            stringResource(MR.strings.embedded_pair_replayed),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          issueFailure == PopopxEmbeddedIssueFailure.UNAVAILABLE -> Text(
            stringResource(MR.strings.embedded_pair_failed),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          issued && delivered == false -> Text(
            stringResource(MR.strings.embedded_pair_write_failed),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
          )
          issued && delivered == true -> Text(
            stringResource(MR.strings.embedded_pair_delivered),
            style = PopopxTypeScale.subheadline,
          )
          issued -> Text(stringResource(MR.strings.embedded_pair_issued), style = PopopxTypeScale.subheadline)
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = {
          if (issuing || writing || issued) return@TextButton
          if (selected.isEmpty()) {
            scopeMissing = true
            return@TextButton
          }
          issueFailure = null
          issuing = true
        },
        enabled = live && !issuing && !writing && !issued,
      ) {
        Text(
          if (issuing || writing) stringResource(MR.strings.embedded_pair_issuing) else stringResource(MR.strings.embedded_pair_issue),
          color = if (live && !issuing && !writing && !issued) MaterialTheme.colors.primary
          else MaterialTheme.colors.primary.copy(alpha = 0.4f),
        )
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !issuing && !writing) {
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
