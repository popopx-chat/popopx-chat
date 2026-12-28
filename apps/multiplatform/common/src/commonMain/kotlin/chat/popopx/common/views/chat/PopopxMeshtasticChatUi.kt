package chat.popopx.common.views.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxRadioReadiness
import chat.popopx.common.hardware.PopopxHardwareRuntime
import chat.popopx.common.meshtastic.PopopxCrossTransportState
import chat.popopx.common.meshtastic.PopopxMeshtasticBinding
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.meshtastic.rememberPopopxMeshtasticRadioGate
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.glass.GlisseActionButton
import chat.popopx.common.ui.glass.GlissePillBadge
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassDialog
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.showGuidance
import chat.popopx.common.views.usersettings.showPopopxMeshtasticSettings
import chat.popopx.meshtastic.BridgeRelayState
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.meshtastic.MeshtasticNearbyNode
import chat.popopx.meshtastic.MeshtasticRadioState
import chat.popopx.meshtastic.MeshtasticRadioStatus
import chat.popopx.meshtastic.MeshtasticScanState
import chat.popopx.meshtastic.TransportChannel
import chat.popopx.meshtastic.TransportRouterState
import chat.popopx.meshtastic.TransportSelectionMode
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch

@Stable
data class PopopxMeshtasticChatState(
  val router: TransportRouterState,
  val radio: MeshtasticRadioStatus,
  val scan: MeshtasticScanState,
  val bridge: BridgeRelayState,
  val binding: PopopxMeshtasticBinding?,
  val isDirect: Boolean,
  val cross: PopopxCrossTransportState = PopopxCrossTransportState(),
) {
  val active: Boolean
    get() = isDirect && (router.activeChannel == TransportChannel.MESHTASTIC || cross.directOfflineBridgeActive)

  val connected: Boolean
    get() = radio.state == MeshtasticRadioState.CONNECTED

  val crossBridgeActive: Boolean
    get() = isDirect && cross.directOfflineBridgeActive

  val byteLimit: Int
    get() = if (crossBridgeActive) cross.byteLimit else MeshtasticLimits.MAX_TEXT_UTF8_BYTES
}

@Composable
fun rememberPopopxMeshtasticChatState(chatInfo: ChatInfo?): PopopxMeshtasticChatState {
  val runtime = PopopxMeshtasticRuntime.shared
  val router by runtime.routerState.collectAsState()
  val radio by runtime.radioStatus.collectAsState()
  val scan by runtime.scanState.collectAsState()
  val bridge by runtime.bridgeState.collectAsState()
  val bindings by runtime.bindingState.collectAsState()
  val cross by runtime.crossTransportState.collectAsState()
  val contactId = (chatInfo as? ChatInfo.Direct)?.contact?.contactId
  val binding = contactId?.let { bindings[it] }
  val isDirect = chatInfo is ChatInfo.Direct
  return remember(router, radio, scan, bridge, binding, isDirect, cross) {
    PopopxMeshtasticChatState(router, radio, scan, bridge, binding, isDirect, cross)
  }
}

@Composable
fun popopxMeshtasticChannelLabel(channel: TransportChannel): String = when (channel) {
  TransportChannel.INTERNET -> stringResource(MR.strings.popopx_meshtastic_channel_internet)
  TransportChannel.CABIN_BLE -> stringResource(MR.strings.popopx_meshtastic_channel_cabin)
  TransportChannel.MESHTASTIC -> stringResource(MR.strings.popopx_meshtastic_channel_meshtastic)
}

@Composable
internal fun popopxMeshtasticRadioSummary(status: MeshtasticRadioStatus): String {
  val battery = status.batteryPercent?.let { stringResource(MR.strings.popopx_meshtastic_radio_battery, it) }
  val snr = status.snrDb?.let {
    val rounded = (kotlin.math.round(it * 10f) / 10f).toString()
    stringResource(MR.strings.popopx_meshtastic_radio_snr, rounded)
  }
  return listOfNotNull(battery, snr).joinToString(" · ")
}

internal fun popopxMeshtasticNodeHex(nodeId: Long): String = nodeId.toString(16).uppercase()

@Composable
fun PopopxMeshtasticChatStrip(chatInfo: ChatInfo) {
  if (chatInfo !is ChatInfo.Direct) return
  val hardwareRuntime = PopopxHardwareRuntime.shared
  val hardwareFriends by hardwareRuntime.friends.collectAsState()
  val isHardwareFriend = remember(hardwareFriends, chatInfo.contact.contactId) {
    hardwareRuntime.friendForContact(chatInfo.contact.contactId) != null
  }
  if (isHardwareFriend) return
  val state = rememberPopopxMeshtasticChatState(chatInfo)
  val runtime = PopopxMeshtasticRuntime.shared
  var showChannelDialog by rememberSaveable { mutableStateOf(false) }
  val displayMeshtastic = state.router.activeChannel == TransportChannel.MESHTASTIC || state.cross.directOfflineBridgeActive
  val activeLabel = stringResource(
    when {
      displayMeshtastic -> MR.strings.popopx_meshtastic_channel_meshtastic
      state.router.activeChannel == TransportChannel.INTERNET -> MR.strings.popopx_meshtastic_channel_internet
      state.router.activeChannel == TransportChannel.CABIN_BLE -> MR.strings.popopx_meshtastic_channel_cabin
      else -> MR.strings.popopx_meshtastic_channel_meshtastic
    }
  )
  val radioSummary = popopxMeshtasticRadioSummary(state.radio)
  val bridgeHint = when {
    state.cross.directOfflineBridgeActive -> stringResource(MR.strings.popopx_meshtastic_cross_bridge_hint)
    state.cross.bleBridge.active -> stringResource(MR.strings.popopx_meshtastic_cross_bridge_active)
    else -> null
  }

  Column(Modifier.fillMaxWidth()) {
    Row(
      Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      PopopxPressable(
        onClick = { showChannelDialog = true },
        modifier = Modifier.align(Alignment.CenterVertically),
        onClickLabel = stringResource(MR.strings.popopx_meshtastic_switch_title),
      ) {
        GlissePillBadge(
          text = "$activeLabel ▾",
          tint = if (displayMeshtastic) PopopxBrand else MaterialTheme.colors.onSurface,
        )
      }
      Spacer(Modifier.width(8.dp))
      if (state.active && radioSummary.isNotEmpty()) {
        Text(
          radioSummary,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
      Spacer(Modifier.weight(1f))
      if (state.router.pendingMessageCount > 0) {
        Text(
          state.router.pendingMessageCount.toString(),
          style = PopopxTypeScale.metricSmall,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    }
    if (bridgeHint != null) {
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        GlissePillBadge(
          text = bridgeHint,
          tint = PopopxBrand,
        )
      }
    }
    if (state.active && state.connected && state.binding == null) {
      Text(
        stringResource(MR.strings.popopx_meshtastic_bind_required),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
      )
    }
    if (state.router.pending && !state.router.meshtasticGuideRequired && !state.active) {
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          stringResource(MR.strings.popopx_meshtastic_offline_pending),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        PopopxPressable(
          onClick = { showChannelDialog = true },
          onClickLabel = stringResource(MR.strings.popopx_meshtastic_switch_title),
        ) {
          Text(
            stringResource(MR.strings.popopx_meshtastic_channel_meshtastic),
            style = PopopxTypeScale.caption.copy(fontWeight = FontWeight.SemiBold),
            color = PopopxBrand,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
          )
        }
      }
    }
  }

  if (showChannelDialog) {
    PopopxMeshtasticChannelDialog(
      state = state,
      onDismiss = { showChannelDialog = false },
      onSelectAuto = {
        showChannelDialog = false
        runtime.resetChannelToAuto()
      },
      onSelectChannel = { channel ->
        showChannelDialog = false
        runtime.selectChannel(channel)
      },
      onOpenSettings = {
        showChannelDialog = false
        showPopopxMeshtasticSettings()
      },
    )
  }
  if (state.router.meshtasticGuideRequired) {
    PopopxMeshtasticGuideDialog(
      state = state,
      onDismiss = { runtime.dismissMeshtasticGuide() },
    )
  }
}

@Composable
fun PopopxMeshtasticChannelDialog(
  state: PopopxMeshtasticChatState,
  onDismiss: () -> Unit,
  onSelectAuto: () -> Unit,
  onSelectChannel: (TransportChannel) -> Unit,
  onOpenSettings: () -> Unit,
) {
  val activeLabel = popopxMeshtasticChannelLabel(state.router.activeChannel)
  val scroll = rememberScrollState()
  LiquidGlassDialog(onDismissRequest = onDismiss) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(scroll),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        stringResource(MR.strings.popopx_meshtastic_switch_title),
        style = PopopxTypeScale.title2,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        stringResource(MR.strings.popopx_meshtastic_switch_desc),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      Text(
        stringResource(MR.strings.popopx_meshtastic_switch_active, activeLabel),
        style = PopopxTypeScale.caption,
        color = PopopxBrand,
      )
      MeshtasticChoiceRow(
        title = stringResource(MR.strings.popopx_meshtastic_channel_auto),
        description = stringResource(MR.strings.popopx_meshtastic_switch_auto_desc),
        selected = state.router.mode == TransportSelectionMode.AUTO,
        onClick = onSelectAuto,
      )
      MeshtasticChoiceRow(
        title = stringResource(MR.strings.popopx_meshtastic_channel_internet),
        description = stringResource(MR.strings.popopx_meshtastic_switch_internet_desc),
        selected = state.router.mode == TransportSelectionMode.MANUAL && state.router.activeChannel == TransportChannel.INTERNET,
        onClick = { onSelectChannel(TransportChannel.INTERNET) },
      )
      MeshtasticChoiceRow(
        title = stringResource(MR.strings.popopx_meshtastic_channel_cabin),
        description = stringResource(MR.strings.popopx_meshtastic_switch_cabin_desc),
        selected = state.router.mode == TransportSelectionMode.MANUAL && state.router.activeChannel == TransportChannel.CABIN_BLE,
        onClick = { onSelectChannel(TransportChannel.CABIN_BLE) },
      )
      MeshtasticChoiceRow(
        title = stringResource(MR.strings.popopx_meshtastic_channel_meshtastic),
        description = stringResource(MR.strings.popopx_meshtastic_switch_meshtastic_desc),
        selected = state.router.mode == TransportSelectionMode.MANUAL && state.router.activeChannel == TransportChannel.MESHTASTIC,
        onClick = { onSelectChannel(TransportChannel.MESHTASTIC) },
      )
      GlisseActionButton(
        text = stringResource(MR.strings.popopx_meshtastic_settings_button),
        onClick = onOpenSettings,
        primary = false,
      )
      GlisseActionButton(
        text = stringResource(MR.strings.back),
        onClick = onDismiss,
        primary = false,
      )
    }
  }
}

@Composable
private fun MeshtasticChoiceRow(
  title: String,
  description: String,
  selected: Boolean,
  onClick: () -> Unit,
) {
  val shape = RoundedCornerShape(14.dp)
  PopopxPressable(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = shape,
      color = if (selected) PopopxBrand.copy(alpha = 0.12f) else MaterialTheme.colors.onSurface.copy(alpha = 0.05f),
      border = BorderStroke(
        1.dp,
        if (selected) PopopxBrand.copy(alpha = 0.55f) else MaterialTheme.colors.onSurface.copy(alpha = 0.12f),
      ),
    ) {
      Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(
          title,
          style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
          color = if (selected) PopopxBrand else MaterialTheme.colors.onSurface,
        )
        Text(
          description,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    }
  }
}

@Composable
fun PopopxMeshtasticGuideDialog(
  state: PopopxMeshtasticChatState,
  onDismiss: () -> Unit,
) {
  val runtime = PopopxMeshtasticRuntime.shared
  val gate = rememberPopopxMeshtasticRadioGate()
  val scope = rememberCoroutineScope()
  var scanRequested by rememberSaveable { mutableStateOf(false) }
  DisposableEffect(Unit) {
    onDispose { runtime.stopScan() }
  }
  val startScan: () -> Unit = {
    scope.launch {
      val readiness = gate.ensureReady()
      when (readiness) {
        PopopxRadioReadiness.READY -> {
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
  val scroll = rememberScrollState()
  LiquidGlassDialog(onDismissRequest = onDismiss) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(scroll),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        stringResource(MR.strings.popopx_meshtastic_guide_title),
        style = PopopxTypeScale.title2,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        stringResource(MR.strings.popopx_meshtastic_guide_body),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      if (!scanRequested) {
        GlisseActionButton(
          text = stringResource(MR.strings.popopx_meshtastic_scan_now),
          onClick = startScan,
        )
        GlisseActionButton(
          text = stringResource(MR.strings.popopx_meshtastic_back_to_previous),
          onClick = onDismiss,
          primary = false,
        )
      } else {
        PopopxMeshtasticScanPanel(
          scan = state.scan,
          radio = state.radio,
          onScan = startScan,
          onConnect = { node -> node.deviceAddress?.takeIf { it.isNotBlank() }?.let { runtime.connectRadio(it) } },
          onBack = onDismiss,
          backLabel = stringResource(MR.strings.popopx_meshtastic_back_to_previous),
        )
      }
    }
  }
}

@Composable
internal fun PopopxMeshtasticScanPanel(
  scan: MeshtasticScanState,
  radio: MeshtasticRadioStatus,
  onScan: () -> Unit,
  onConnect: (MeshtasticNearbyNode) -> Unit,
  onBack: (() -> Unit)? = null,
  backLabel: String? = null,
) {
  val connectable = remember(scan.nodes) { scan.nodes.filter { !it.deviceAddress.isNullOrBlank() } }
  val connecting = radio.state == MeshtasticRadioState.CONNECTING ||
    radio.state == MeshtasticRadioState.RECONNECTING ||
    radio.state == MeshtasticRadioState.CONNECTED
  if (scan.scanning || !scan.completed) {
    Column(
      Modifier.fillMaxWidth().padding(vertical = 12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      CircularProgressIndicator(
        strokeWidth = 2.dp,
        color = PopopxBrand,
        modifier = Modifier.size(28.dp),
      )
      Text(
        stringResource(MR.strings.popopx_meshtastic_scan_running),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }
    return
  }
  if (connectable.isNotEmpty()) {
    Text(
      stringResource(MR.strings.popopx_meshtastic_nodes_found),
      style = PopopxTypeScale.headline,
      fontWeight = FontWeight.SemiBold,
    )
    Column(
      Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      connectable.take(8).forEach { node ->
        MeshtasticNodeRow(node = node, enabled = !connecting, onConnect = { onConnect(node) })
      }
    }
    if (connecting) {
      Text(
        stringResource(MR.strings.popopx_meshtastic_connecting),
        style = PopopxTypeScale.caption,
        color = PopopxBrand,
      )
    }
    GlisseActionButton(
      text = stringResource(MR.strings.popopx_meshtastic_rescan),
      onClick = onScan,
      primary = false,
    )
    if (onBack != null) {
      GlisseActionButton(
        text = backLabel ?: stringResource(MR.strings.back),
        onClick = onBack,
        primary = false,
      )
    }
    return
  }
  Text(
    stringResource(MR.strings.popopx_meshtastic_scan_empty_title),
    style = PopopxTypeScale.headline,
    fontWeight = FontWeight.SemiBold,
  )
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(
      stringResource(MR.strings.popopx_meshtastic_scan_hint_1),
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Text(
      stringResource(MR.strings.popopx_meshtastic_scan_hint_2),
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Text(
      stringResource(MR.strings.popopx_meshtastic_scan_hint_3),
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
  if (scan.permissionDenied || scan.bluetoothOff) {
    Text(
      stringResource(MR.strings.popopx_meshtastic_scan_permission_denied),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
  GlisseActionButton(
    text = stringResource(MR.strings.popopx_meshtastic_rescan),
    onClick = onScan,
  )
  if (onBack != null) {
    GlisseActionButton(
      text = backLabel ?: stringResource(MR.strings.back),
      onClick = onBack,
      primary = false,
    )
  }
}

@Composable
private fun MeshtasticNodeRow(
  node: MeshtasticNearbyNode,
  enabled: Boolean,
  onConnect: () -> Unit,
) {
  val shape = RoundedCornerShape(12.dp)
  PopopxPressable(onClick = onConnect, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = shape,
      color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 0.05f else 0.03f),
      border = BorderStroke(1.dp, MaterialTheme.colors.onSurface.copy(alpha = 0.12f)),
    ) {
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(Modifier.weight(1f)) {
          Text(
            node.displayName,
            style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary),
          )
          val nodeLabel = if (node.nodeId > 0L) "0x${popopxMeshtasticNodeHex(node.nodeId)}" else node.deviceAddress.orEmpty()
          if (nodeLabel.isNotEmpty()) {
            Text(
              nodeLabel,
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
        }
        Text(
          stringResource(MR.strings.smp_server_test_connect),
          style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
          color = if (enabled) PopopxBrand else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.hint),
          modifier = Modifier.padding(horizontal = 8.dp),
        )
      }
    }
  }
}
