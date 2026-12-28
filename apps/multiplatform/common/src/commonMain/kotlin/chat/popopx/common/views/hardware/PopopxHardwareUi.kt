package chat.popopx.common.views.hardware

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import chat.popopx.common.hardware.PopopxHardwareCodec
import chat.popopx.common.hardware.PopopxHardwareFailureReason
import chat.popopx.common.hardware.PopopxHardwareFriendRecord
import chat.popopx.common.hardware.PopopxHardwareProvisionMapping
import chat.popopx.common.hardware.PopopxHardwareRelayKind
import chat.popopx.common.hardware.PopopxHardwareRuntime
import chat.popopx.common.mesh.PopopxRadioReadiness
import chat.popopx.common.meshtastic.rememberPopopxMeshtasticRadioGate
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.ui.glass.GlisseActionButton
import chat.popopx.common.ui.glass.GlissePillBadge
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassDialog
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassInput
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.showGuidance
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshLimits
import chat.popopx.meshtastic.hardware.PopopxPairLimits
import chat.popopx.meshtastic.hardware.PopopxPairProvision
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch

@Stable
data class PopopxHardwareUiChatState(
  val friend: PopopxHardwareFriendRecord?,
  val connected: Boolean,
  val isDirect: Boolean,
) {
  val active: Boolean get() = isDirect && friend != null

  val byteLimit: Int get() = PopopxHardwareMeshLimits.BRIDGE_MAX_PLAINTEXT
}

@Composable
fun rememberPopopxHardwareChatState(chatInfo: ChatInfo?): PopopxHardwareUiChatState {
  val runtime = PopopxHardwareRuntime.shared
  val friends by runtime.friends.collectAsState()
  val connectedIds by runtime.connectedNodeIds.collectAsState()
  val contactId = (chatInfo as? ChatInfo.Direct)?.contact?.contactId
  val friend = remember(friends, contactId) { contactId?.let { runtime.friendForContact(it) } }
  val isDirect = chatInfo is ChatInfo.Direct
  val connected = friend != null && (friend.nodeId in connectedIds || runtime.isConnected(friend.nodeId))
  return remember(friend, connected, isDirect) {
    PopopxHardwareUiChatState(friend = friend, connected = connected, isDirect = isDirect)
  }
}

@Composable
fun PopopxHardwareChatStrip(chatInfo: ChatInfo) {
  if (chatInfo !is ChatInfo.Direct) return
  val state = rememberPopopxHardwareChatState(chatInfo)
  if (!state.active) return
  Row(
    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    GlissePillBadge(
      text = stringResource(MR.strings.popopx_hardware_chip_node),
      tint = PopopxBrand,
    )
    Spacer(Modifier.width(8.dp))
    Text(
      stringResource(
        if (state.connected) MR.strings.popopx_hardware_status_connected
        else MR.strings.popopx_hardware_status_disconnected
      ),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

@Composable
private fun popopxHardwareErrorText(reason: PopopxHardwareFailureReason?): String =
  stringResource(
    when (reason) {
      PopopxHardwareFailureReason.INVALID_QR,
      PopopxHardwareFailureReason.QR_EXPIRED,
      PopopxHardwareFailureReason.UNSUPPORTED -> MR.strings.popopx_hardware_error_invalid_qr
      PopopxHardwareFailureReason.INVALID_CODE -> MR.strings.popopx_hardware_error_invalid_code
      PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE,
      PopopxHardwareFailureReason.DEVICE_NOT_FOUND -> MR.strings.popopx_hardware_error_bluetooth
      PopopxHardwareFailureReason.TIMEOUT,
      PopopxHardwareFailureReason.DISCONNECTED -> MR.strings.popopx_hardware_error_timeout
      PopopxHardwareFailureReason.HANDSHAKE_REJECTED,
      PopopxHardwareFailureReason.PROVISION_REJECTED -> MR.strings.popopx_hardware_error_rejected
      PopopxHardwareFailureReason.FRIEND_LIMIT -> MR.strings.popopx_hardware_error_limit
      PopopxHardwareFailureReason.STORAGE,
      PopopxHardwareFailureReason.CRYPTO -> MR.strings.popopx_hardware_error_storage
      PopopxHardwareFailureReason.NOT_PAIRED -> MR.strings.popopx_hardware_error_not_paired
      PopopxHardwareFailureReason.PROVISION_INVALID,
      PopopxHardwareFailureReason.MESSAGE_INVALID -> MR.strings.popopx_hardware_error_provision_invalid
      null -> MR.strings.popopx_hardware_error_generic
    }
  )

@Composable
fun PopopxHardwarePairingDialog(uri: String, onDismiss: () -> Unit) {
  val runtime = PopopxHardwareRuntime.shared
  val gate = rememberPopopxMeshtasticRadioGate()
  val scope = rememberCoroutineScope()
  val validation = remember(uri) { runtime.validatePairingQr(uri) }
  val qr = remember(uri, validation) {
    if (validation == null) runCatching { PopopxPairProtocol.qrParse(uri.trim()) }.getOrNull() else null
  }
  var code by remember(uri) { mutableStateOf("") }
  var busy by remember(uri) { mutableStateOf(false) }
  var error by remember(uri) { mutableStateOf<PopopxHardwareFailureReason?>(validation) }
  var pairedFriend by remember(uri) { mutableStateOf<PopopxHardwareFriendRecord?>(null) }
  val scroll = rememberScrollState()
  val codeValid = code.length == PopopxPairLimits.CODE_LEN && code.all { it in '0'..'9' }

  LiquidGlassDialog(onDismissRequest = { if (!busy) onDismiss() }) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(scroll),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        stringResource(MR.strings.popopx_hardware_pair_title),
        style = PopopxTypeScale.title2,
        fontWeight = FontWeight.SemiBold,
      )
      val completed = pairedFriend
      if (completed != null) {
        Text(
          stringResource(MR.strings.popopx_hardware_pair_success),
          style = PopopxTypeScale.headline,
          color = PopopxBrand,
        )
        Text(
          stringResource(MR.strings.popopx_hardware_pair_success_desc, completed.displayName),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        GlisseActionButton(
          text = stringResource(MR.strings.popopx_hardware_pair_done),
          onClick = onDismiss,
          primary = true,
        )
      } else if (validation != null) {
        Text(
          popopxHardwareErrorText(validation),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.error,
        )
        GlisseActionButton(
          text = stringResource(MR.strings.back),
          onClick = onDismiss,
          primary = false,
        )
      } else {
        Text(
          stringResource(MR.strings.popopx_hardware_pair_desc),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        qr?.let {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.05f),
            border = BorderStroke(1.dp, MaterialTheme.colors.onSurface.copy(alpha = 0.12f)),
          ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
              Text(
                stringResource(MR.strings.popopx_hardware_pair_node, it.nodeId),
                style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold),
              )
              val caps = buildList {
                if (it.caps and PopopxPairLimits.CAP_BLE != 0) add("BLE")
                if (it.caps and PopopxPairLimits.CAP_SMP != 0) add("SMP")
                if (it.caps and PopopxPairLimits.CAP_LORA != 0) add("LoRa")
              }
              if (caps.isNotEmpty()) {
                Text(
                  caps.joinToString(" · "),
                  style = PopopxTypeScale.caption,
                  color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
                )
              }
            }
          }
        }
        Text(
          stringResource(MR.strings.popopx_hardware_pair_code_label),
          style = PopopxTypeScale.caption.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        LiquidGlassInput(
          modifier = Modifier.fillMaxWidth(),
          cornerRadius = 18.dp,
        ) {
          BasicTextField(
            value = code,
            onValueChange = { raw ->
              val digits = raw.filter { it in '0'..'9' }.take(PopopxPairLimits.CODE_LEN)
              code = digits
              if (error != null) error = null
            },
            enabled = !busy,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            visualTransformation = PasswordVisualTransformation(),
            textStyle = PopopxTypeScale.title2.copy(
              color = MaterialTheme.colors.onSurface,
              fontWeight = FontWeight.SemiBold,
            ),
            cursorBrush = SolidColor(PopopxBrand),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
            decorationBox = { inner ->
              Box {
                if (code.isEmpty()) {
                  Text(
                    stringResource(MR.strings.popopx_hardware_pair_code_hint),
                    style = PopopxTypeScale.title2,
                    color = MaterialTheme.colors.onSurface.copy(alpha = 0.35f),
                  )
                }
                inner()
              }
            },
          )
        }
        if (error != null) {
          Text(
            popopxHardwareErrorText(error),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.error,
          )
        }
        GlisseActionButton(
          text = stringResource(
            if (busy) MR.strings.popopx_hardware_pair_busy else MR.strings.popopx_hardware_pair_action
          ),
          onClick = {
            if (busy || !codeValid) return@GlisseActionButton
            busy = true
            error = null
            scope.launch {
              val readiness = gate.ensureReady()
              when (readiness) {
                PopopxRadioReadiness.READY -> Unit
                PopopxRadioReadiness.PERMISSIONS_MISSING -> {
                  busy = false
                  showGuidance(PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED)
                  return@launch
                }
                PopopxRadioReadiness.LOCATION_SERVICES_OFF -> {
                  busy = false
                  showGuidance(PopopxGuidanceKind.LOCATION_SERVICES_OFF, onConfirm = { gate.openLocationServices() })
                  return@launch
                }
                PopopxRadioReadiness.BLUETOOTH_OFF -> {
                  busy = false
                  showGuidance(PopopxGuidanceKind.BLUETOOTH_OFF, onConfirm = { gate.openBluetoothSwitch() })
                  return@launch
                }
              }
              val result = runCatching { runtime.pair(uri, code) }.getOrNull()
              busy = false
              code = ""
              if (result?.isSuccess == true && result.friend != null) {
                pairedFriend = result.friend
              } else {
                error = result?.failure ?: PopopxHardwareFailureReason.INVALID_QR
              }
            }
          },
          enabled = codeValid && !busy,
          loading = busy,
          loadingText = stringResource(MR.strings.popopx_hardware_pair_busy),
          primary = true,
        )
        GlisseActionButton(
          text = stringResource(MR.strings.back),
          onClick = onDismiss,
          enabled = !busy,
          primary = false,
        )
      }
    }
  }
}

@Composable
fun PopopxHardwareProvisionDialog(friend: PopopxHardwareFriendRecord, onDismiss: () -> Unit) {
  val runtime = PopopxHardwareRuntime.shared
  val gate = rememberPopopxMeshtasticRadioGate()
  val scope = rememberCoroutineScope()
  var smp by remember(friend.nodeId) { mutableStateOf("") }
  var xftp by remember(friend.nodeId) { mutableStateOf("") }
  var key by remember(friend.nodeId) { mutableStateOf("") }
  var busy by remember(friend.nodeId) { mutableStateOf(false) }
  var error by remember(friend.nodeId) { mutableStateOf<PopopxHardwareFailureReason?>(null) }
  var validationFailed by remember(friend.nodeId) { mutableStateOf(false) }
  var succeeded by remember(friend.nodeId) { mutableStateOf(false) }
  val scroll = rememberScrollState()

  fun clearSensitive() {
    smp = ""
    xftp = ""
    key = ""
  }

  fun buildProvision(): PopopxPairProvision? {
    val recipientKey = PopopxHardwareCodec.parseKey(key) ?: return null
    val smpText = smp.trim()
    val xftpText = xftp.trim()
    val smpConfig = if (smpText.isNotEmpty()) {
      val endpoint = PopopxHardwareProvisionMapping.parseEndpoint(smpText, PopopxHardwareRelayKind.SMP) ?: return null
      runCatching { PopopxHardwareProvisionMapping.smpConfig(endpoint, recipientKey) }.getOrNull() ?: return null
    } else {
      null
    }
    val xftpConfig = if (xftpText.isNotEmpty()) {
      val endpoint = PopopxHardwareProvisionMapping.parseEndpoint(xftpText, PopopxHardwareRelayKind.XFTP) ?: return null
      runCatching { PopopxHardwareProvisionMapping.xftpConfig(endpoint, recipientKey) }.getOrNull() ?: return null
    } else {
      null
    }
    if (smpConfig == null && xftpConfig == null) return null
    return runCatching { PopopxHardwareProvisionMapping.buildProvision(smpConfig, xftpConfig) }.getOrNull()
  }

  LiquidGlassDialog(onDismissRequest = { if (!busy) onDismiss() }) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(scroll),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        stringResource(MR.strings.popopx_hardware_provision_title, friend.displayName),
        style = PopopxTypeScale.title2,
        fontWeight = FontWeight.SemiBold,
      )
      if (succeeded) {
        Text(
          stringResource(MR.strings.popopx_hardware_provision_success),
          style = PopopxTypeScale.callout,
          color = PopopxBrand,
        )
        GlisseActionButton(
          text = stringResource(MR.strings.popopx_hardware_pair_done),
          onClick = onDismiss,
          primary = true,
        )
      } else {
        Text(
          stringResource(MR.strings.popopx_hardware_provision_desc),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        HardwareSecretField(
          label = stringResource(MR.strings.popopx_hardware_provision_smp_address),
          value = smp,
          hint = stringResource(MR.strings.popopx_hardware_provision_address_hint),
          enabled = !busy,
          onChange = { smp = it; validationFailed = false; error = null },
        )
        HardwareSecretField(
          label = stringResource(MR.strings.popopx_hardware_provision_xftp_address),
          value = xftp,
          hint = stringResource(MR.strings.popopx_hardware_provision_address_hint),
          enabled = !busy,
          onChange = { xftp = it; validationFailed = false; error = null },
        )
        HardwareSecretField(
          label = stringResource(MR.strings.popopx_hardware_provision_recipient_key),
          value = key,
          hint = stringResource(MR.strings.popopx_hardware_provision_key_hint),
          enabled = !busy,
          onChange = { key = it; validationFailed = false; error = null },
        )
        if (validationFailed) {
          Text(
            stringResource(MR.strings.popopx_hardware_provision_invalid),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.error,
          )
        }
        if (error != null) {
          Text(
            stringResource(MR.strings.popopx_hardware_provision_failed),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.error,
          )
          Text(
            popopxHardwareErrorText(error),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
        GlisseActionButton(
          text = stringResource(
            if (busy) MR.strings.popopx_hardware_provision_busy
            else MR.strings.popopx_hardware_provision_action
          ),
          onClick = {
            if (busy) return@GlisseActionButton
            val provision = buildProvision()
            if (provision == null) {
              validationFailed = true
              clearSensitive()
              return@GlisseActionButton
            }
            busy = true
            error = null
            validationFailed = false
            clearSensitive()
            scope.launch {
              val readiness = gate.ensureReady()
              when (readiness) {
                PopopxRadioReadiness.READY -> Unit
                PopopxRadioReadiness.PERMISSIONS_MISSING -> {
                  busy = false
                  showGuidance(PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED)
                  return@launch
                }
                PopopxRadioReadiness.LOCATION_SERVICES_OFF -> {
                  busy = false
                  showGuidance(PopopxGuidanceKind.LOCATION_SERVICES_OFF, onConfirm = { gate.openLocationServices() })
                  return@launch
                }
                PopopxRadioReadiness.BLUETOOTH_OFF -> {
                  busy = false
                  showGuidance(PopopxGuidanceKind.BLUETOOTH_OFF, onConfirm = { gate.openBluetoothSwitch() })
                  return@launch
                }
              }
              val result = runCatching { runtime.provision(friend.nodeId, provision) }.getOrNull()
              busy = false
              if (result?.success == true) {
                succeeded = true
              } else {
                error = result?.failure ?: PopopxHardwareFailureReason.PROVISION_INVALID
              }
            }
          },
          enabled = !busy,
          loading = busy,
          loadingText = stringResource(MR.strings.popopx_hardware_provision_busy),
          primary = true,
        )
        GlisseActionButton(
          text = stringResource(MR.strings.back),
          onClick = {
            clearSensitive()
            onDismiss()
          },
          enabled = !busy,
          primary = false,
        )
      }
    }
  }
}

@Composable
private fun HardwareSecretField(
  label: String,
  value: String,
  hint: String,
  enabled: Boolean,
  onChange: (String) -> Unit,
) {
  Text(
    label,
    style = PopopxTypeScale.caption.copy(fontWeight = FontWeight.SemiBold),
    color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
  )
  LiquidGlassInput(
    modifier = Modifier.fillMaxWidth(),
    cornerRadius = 18.dp,
  ) {
    BasicTextField(
      value = value,
      onValueChange = onChange,
      enabled = enabled,
      singleLine = true,
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
      visualTransformation = PasswordVisualTransformation(),
      textStyle = PopopxTypeScale.subheadline.copy(color = MaterialTheme.colors.onSurface),
      cursorBrush = SolidColor(PopopxBrand),
      modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
      decorationBox = { inner ->
        Box {
          if (value.isEmpty()) {
            Text(
              hint,
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = 0.4f),
            )
          }
          inner()
        }
      },
    )
  }
}
