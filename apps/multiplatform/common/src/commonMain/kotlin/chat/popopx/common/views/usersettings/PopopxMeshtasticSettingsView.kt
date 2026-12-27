package chat.popopx.common.views.usersettings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxRadioReadiness
import chat.popopx.common.mesh.PopopxRadioReadiness.READY
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.meshtastic.rememberPopopxMeshtasticRadioGate
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.chatModel
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxSwitch
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassDialog
import chat.popopx.common.views.chat.PopopxMeshtasticScanPanel
import chat.popopx.common.views.chat.popopxMeshtasticNodeHex
import chat.popopx.common.views.chat.popopxMeshtasticRadioSummary
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.showGuidance
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.meshtastic.MeshtasticNearbyNode
import chat.popopx.meshtastic.MeshtasticRadioState
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch

fun showPopopxMeshtasticSettings() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxMeshtasticSettingsView(close)
  }
}

@Composable
private fun PopopxMeshtasticSettingsView(close: () -> Unit) {
  val runtime = PopopxMeshtasticRuntime.shared
  val gate = rememberPopopxMeshtasticRadioGate()
  val scope = rememberCoroutineScope()
  val router by runtime.routerState.collectAsState()
  val radio by runtime.radioStatus.collectAsState()
  val scan by runtime.scanState.collectAsState()
  val bridge by runtime.bridgeState.collectAsState()
  val cross by runtime.crossTransportState.collectAsState()
  val bindings by runtime.bindingState.collectAsState()
  val chats by chatModel.chats
  var gatewayOn by remember { mutableStateOf(runtime.gatewayEnabled()) }
  var crossBridgeOn by remember { mutableStateOf(runtime.crossBridgeEnabled()) }
  var bindingTarget by remember { mutableStateOf<Pair<Long, String>?>(null) }
  var scanRequested by remember { mutableStateOf(false) }
  var bindError by remember { mutableStateOf<String?>(null) }

  DisposableEffect(Unit) {
    onDispose { runtime.stopScan() }
  }

  val runScan: () -> Unit = {
    scope.launch {
      when (gate.ensureReady()) {
        READY -> {
          scanRequested = true
          runtime.scanNearbyRadio(MeshtasticLimits.SCAN_TIMEOUT_MS)
        }
        PopopxRadioReadiness.PERMISSIONS_MISSING ->
          showGuidance(PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED)
        PopopxRadioReadiness.LOCATION_SERVICES_OFF ->
          showGuidance(PopopxGuidanceKind.LOCATION_SERVICES_OFF, onConfirm = { gate.openLocationServices() })
        PopopxRadioReadiness.BLUETOOTH_OFF ->
          showGuidance(PopopxGuidanceKind.BLUETOOTH_OFF, onConfirm = { gate.openBluetoothSwitch() })
      }
    }
  }

  val radioSummary = popopxMeshtasticRadioSummary(radio)
  val radioStateLabel = when (radio.state) {
    MeshtasticRadioState.CONNECTED -> stringResource(MR.strings.popopx_meshtastic_connected)
    MeshtasticRadioState.SCANNING, MeshtasticRadioState.CONNECTING, MeshtasticRadioState.RECONNECTING ->
      stringResource(MR.strings.popopx_meshtastic_connecting)
    MeshtasticRadioState.UNSUPPORTED -> stringResource(MR.strings.popopx_meshtastic_unsupported)
    else -> stringResource(MR.strings.popopx_meshtastic_radio_disconnected)
  }
  val gatewayStateLabel = when {
    !gatewayOn -> stringResource(MR.strings.popopx_meshtastic_gateway_inactive)
    bridge.lowBatteryPaused -> stringResource(MR.strings.popopx_meshtastic_gateway_low_battery)
    bridge.active -> stringResource(MR.strings.popopx_meshtastic_gateway_active)
    else -> stringResource(MR.strings.popopx_meshtastic_gateway_inactive)
  }
  val crossBridgeStateLabel = when {
    !crossBridgeOn -> stringResource(MR.strings.popopx_meshtastic_cross_bridge_inactive)
    cross.bleBridge.lowBatteryPaused -> stringResource(MR.strings.popopx_meshtastic_cross_bridge_low_battery)
    cross.bleBridge.active -> stringResource(MR.strings.popopx_meshtastic_cross_bridge_active)
    else -> stringResource(MR.strings.popopx_meshtastic_cross_bridge_inactive)
  }
  val directContacts = chats
    .mapNotNull { (it.chatInfo as? ChatInfo.Direct)?.contact }
    .filter { it.contactId > 0L }
    .sortedBy { it.displayName.lowercase() }

  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    AppBarTitle(stringResource(MR.strings.popopx_meshtastic_settings_title))
    Column(
      Modifier
        .padding(horizontal = 16.dp)
        .padding(top = 8.dp, bottom = 48.dp),
      verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
      PopopxSection(title = stringResource(MR.strings.popopx_meshtastic_settings_radio_section)) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
          Text(radioStateLabel, style = PopopxTypeScale.headline)
          if (radioSummary.isNotEmpty()) {
            Spacer(Modifier.width(4.dp))
            Text(
              radioSummary,
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
          if (radio.myNodeId > 0L) {
            Text(
              stringResource(MR.strings.popopx_meshtastic_my_node, "0x${popopxMeshtasticNodeHex(radio.myNodeId)}"),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
        }
        PopopxDivider()
        if (!scanRequested && scan.nodes.isEmpty()) {
          SettingsActionRow(
            text = stringResource(MR.strings.popopx_meshtastic_scan_action),
            onClick = runScan,
            primary = true,
          )
        } else {
          PopopxMeshtasticScanPanel(
            scan = scan,
            radio = radio,
            onScan = runScan,
            onConnect = { node -> node.deviceAddress?.takeIf { it.isNotBlank() }?.let { runtime.connectRadio(it) } },
          )
        }
        if (radio.state == MeshtasticRadioState.CONNECTED ||
          radio.state == MeshtasticRadioState.RECONNECTING ||
          radio.state == MeshtasticRadioState.CONNECTING
        ) {
          PopopxDivider()
          SettingsActionRow(
            text = stringResource(MR.strings.smp_server_test_disconnect),
            onClick = {
              runtime.disconnectRadio()
              scanRequested = false
            },
            primary = false,
          )
        }
      }

      PopopxSection(
        title = stringResource(MR.strings.popopx_meshtastic_settings_bindings_section),
        footnote = stringResource(MR.strings.popopx_meshtastic_binding_footnote),
      ) {
        if (directContacts.isEmpty()) {
          Text(
            stringResource(MR.strings.popopx_meshtastic_binding_none),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            modifier = Modifier.padding(vertical = 8.dp),
          )
        }
        directContacts.forEachIndexed { index, contact ->
          val binding = bindings[contact.contactId]
          Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(
              contact.displayName,
              style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colors.onSurface,
            )
            val bindingLine = if (binding != null) {
              stringResource(
                MR.strings.popopx_meshtastic_binding_node,
                binding.nodeAlias.ifEmpty { "Meshtastic" },
                "0x${popopxMeshtasticNodeHex(binding.nodeId)}",
              )
            } else {
              stringResource(MR.strings.popopx_meshtastic_binding_unbound)
            }
            Text(
              bindingLine,
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
            Spacer(Modifier.heightIn(min = 4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              SettingsInlineAction(
                text = if (binding != null) {
                  stringResource(MR.strings.popopx_meshtastic_rebind_action)
                } else {
                  stringResource(MR.strings.popopx_meshtastic_bind_action)
                },
                primary = true,
                onClick = {
                  bindError = null
                  bindingTarget = contact.contactId to contact.displayName
                },
              )
              if (binding != null) {
                SettingsInlineAction(
                  text = stringResource(MR.strings.popopx_meshtastic_unbind_action),
                  primary = false,
                  onClick = { scope.launch { runtime.unbindContact(contact.contactId) } },
                )
              }
            }
          }
          if (index < directContacts.size - 1) PopopxDivider()
        }
      }

      PopopxSection(title = stringResource(MR.strings.popopx_meshtastic_settings_gateway_section)) {
        Row(
          Modifier.fillMaxWidth().heightIn(min = PopopxSize.control).padding(vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(Modifier.weight(1f)) {
            Text(stringResource(MR.strings.popopx_meshtastic_gateway_title), style = PopopxTypeScale.headline)
            Spacer(Modifier.width(2.dp))
            Text(
              stringResource(MR.strings.popopx_meshtastic_gateway_desc),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
          Spacer(Modifier.width(12.dp))
          PopopxSwitch(
            checked = gatewayOn,
            onCheckedChange = { next ->
              gatewayOn = runtime.setGatewayEnabled(next)
            },
          )
        }
        PopopxDivider()
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
          Text(
            gatewayStateLabel,
            style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
            color = if (bridge.active) PopopxBrand else MaterialTheme.colors.onSurface,
          )
          Text(
            stringResource(MR.strings.popopx_meshtastic_gateway_scope),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
          Spacer(Modifier.heightIn(min = 6.dp))
          Text(
            stringResource(MR.strings.popopx_meshtastic_gateway_uplink, bridge.uplinkCount) + " · " +
              stringResource(MR.strings.popopx_meshtastic_gateway_downlink, bridge.downlinkCount),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
          Text(
            stringResource(MR.strings.popopx_meshtastic_gateway_ack, bridge.ackSentCount) + " · " +
              stringResource(MR.strings.popopx_meshtastic_gateway_duplicates, bridge.duplicateCount) + " · " +
              stringResource(MR.strings.popopx_meshtastic_gateway_rejected, bridge.rejectedCount),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
          if (!router.onlineStable || !bridge.radioConnected) {
            Spacer(Modifier.heightIn(min = 4.dp))
            Text(
              stringResource(MR.strings.popopx_meshtastic_gateway_requirements),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
        }
      }

      PopopxSection(title = stringResource(MR.strings.popopx_meshtastic_cross_bridge_section)) {
        Row(
          Modifier.fillMaxWidth().heightIn(min = PopopxSize.control).padding(vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(Modifier.weight(1f)) {
            Text(stringResource(MR.strings.popopx_meshtastic_cross_bridge_title), style = PopopxTypeScale.headline)
            Spacer(Modifier.width(2.dp))
            Text(
              stringResource(MR.strings.popopx_meshtastic_cross_bridge_desc),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
          Spacer(Modifier.width(12.dp))
          PopopxSwitch(
            checked = crossBridgeOn,
            onCheckedChange = { next ->
              crossBridgeOn = runtime.setCrossBridgeEnabled(next)
            },
          )
        }
        PopopxDivider()
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
          Text(
            crossBridgeStateLabel,
            style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
            color = if (cross.bleBridge.active) PopopxBrand else MaterialTheme.colors.onSurface,
          )
          Spacer(Modifier.heightIn(min = 6.dp))
          Text(
            stringResource(MR.strings.popopx_meshtastic_gateway_uplink, cross.bleBridge.uplinkCount) + " · " +
              stringResource(MR.strings.popopx_meshtastic_gateway_downlink, cross.bleBridge.downlinkCount),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
          Text(
            stringResource(MR.strings.popopx_meshtastic_gateway_duplicates, cross.bleBridge.duplicateCount) + " · " +
              stringResource(MR.strings.popopx_meshtastic_gateway_rejected, cross.bleBridge.rejectedCount),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
          if (!cross.bleBridge.active) {
            Spacer(Modifier.heightIn(min = 4.dp))
            Text(
              stringResource(MR.strings.popopx_meshtastic_cross_bridge_requirements),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
        }
      }

      SettingsActionRow(
        text = stringResource(MR.strings.back),
        onClick = close,
        primary = false,
      )
    }
  }

  val target = bindingTarget
  if (target != null) {
    PopopxMeshtasticBindDialog(
      contactId = target.first,
      contactName = target.second,
      runtime = runtime,
      gate = gate,
      onDismiss = { bindingTarget = null },
      onBound = { bindingTarget = null },
      error = bindError,
      onError = { bindError = it },
    )
  }
}

@Composable
private fun PopopxMeshtasticBindDialog(
  contactId: Long,
  contactName: String,
  runtime: PopopxMeshtasticRuntime,
  gate: chat.popopx.common.meshtastic.PopopxMeshtasticRadioGate,
  onDismiss: () -> Unit,
  onBound: () -> Unit,
  error: String?,
  onError: (String?) -> Unit,
) {
  val scan by runtime.scanState.collectAsState()
  val radio by runtime.radioStatus.collectAsState()
  val radioNodes by runtime.radioNodes.collectAsState()
  val scope = rememberCoroutineScope()
  var scanRequested by remember { mutableStateOf(false) }

  val runScan: () -> Unit = {
    scope.launch {
      when (gate.ensureReady()) {
        READY -> {
          scanRequested = true
          runtime.scanNearbyRadio(MeshtasticLimits.SCAN_TIMEOUT_MS)
        }
        PopopxRadioReadiness.PERMISSIONS_MISSING ->
          showGuidance(PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED)
        PopopxRadioReadiness.LOCATION_SERVICES_OFF ->
          showGuidance(PopopxGuidanceKind.LOCATION_SERVICES_OFF, onConfirm = { gate.openLocationServices() })
        PopopxRadioReadiness.BLUETOOTH_OFF ->
          showGuidance(PopopxGuidanceKind.BLUETOOTH_OFF, onConfirm = { gate.openBluetoothSwitch() })
      }
    }
  }
  LaunchedEffect(contactId) { runScan() }
  DisposableEffect(Unit) { onDispose { runtime.stopScan() } }

  val candidates = remember(scan.nodes, radioNodes) {
    (scan.nodes + radioNodes)
      .filter { it.nodeId > 0L && !it.publicKeyHex.isNullOrBlank() }
      .distinctBy { it.nodeId }
  }
  val bindFailed = stringResource(MR.strings.popopx_meshtastic_bind_failed)
  LiquidGlassDialog(onDismissRequest = onDismiss) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        stringResource(MR.strings.popopx_meshtastic_bind_title, contactName),
        style = PopopxTypeScale.title2.copy(fontWeight = FontWeight.SemiBold),
      )
      Text(
        stringResource(MR.strings.popopx_meshtastic_bind_desc),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      if (candidates.isNotEmpty()) {
        candidates.take(8).forEach { node ->
          BindCandidateRow(
            node = node,
            onClick = {
              scope.launch {
                val binding = runtime.bindContact(contactId, node)
                if (binding != null) onBound() else onError(bindFailed)
              }
            },
          )
        }
      } else if (!scanRequested || scan.scanning || !scan.completed) {
        Text(
          stringResource(MR.strings.popopx_meshtastic_scan_running),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      } else {
        Text(
          stringResource(MR.strings.popopx_meshtastic_bind_no_nodes),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
      if (error != null) {
        Text(error, style = PopopxTypeScale.caption, color = MaterialTheme.colors.error)
      }
      SettingsActionRow(
        text = stringResource(MR.strings.popopx_meshtastic_rescan),
        onClick = runScan,
        primary = candidates.isEmpty(),
      )
      SettingsActionRow(
        text = stringResource(MR.strings.back),
        onClick = onDismiss,
        primary = false,
      )
    }
  }
}

@Composable
private fun BindCandidateRow(node: MeshtasticNearbyNode, onClick: () -> Unit) {
  val shape = RoundedCornerShape(12.dp)
  PopopxPressable(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = shape,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.05f),
      border = BorderStroke(1.dp, MaterialTheme.colors.onSurface.copy(alpha = 0.12f)),
    ) {
      Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(
          node.displayName,
          style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
          color = MaterialTheme.colors.onSurface,
        )
        Text(
          "0x${popopxMeshtasticNodeHex(node.nodeId)}",
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    }
  }
}

@Composable
private fun SettingsActionRow(text: String, onClick: () -> Unit, primary: Boolean) {
  val shape = RoundedCornerShape(12.dp)
  PopopxPressable(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = shape,
      color = if (primary) PopopxBrand else Color.Transparent,
      border = if (primary) null else BorderStroke(1.dp, MaterialTheme.colors.onSurface.copy(alpha = 0.18f)),
    ) {
      Text(
        text,
        style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
        color = if (primary) Color.White else MaterialTheme.colors.onSurface,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
      )
    }
  }
}

@Composable
private fun SettingsInlineAction(text: String, primary: Boolean, onClick: () -> Unit) {
  PopopxPressable(onClick = onClick) {
    Surface(
      shape = RoundedCornerShape(10.dp),
      color = if (primary) PopopxBrand else MaterialTheme.colors.onSurface.copy(alpha = 0.06f),
    ) {
      Text(
        text,
        style = PopopxTypeScale.caption.copy(fontWeight = FontWeight.SemiBold),
        color = if (primary) Color.White else PopopxBrand,
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
      )
    }
  }
}
