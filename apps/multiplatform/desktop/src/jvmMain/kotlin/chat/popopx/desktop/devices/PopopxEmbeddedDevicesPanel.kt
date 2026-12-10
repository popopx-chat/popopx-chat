package chat.popopx.desktop.devices

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Checkbox
import androidx.compose.material.OutlinedButton
import androidx.compose.material.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boofcv.alg.fiducial.qrcode.QrCode
import chat.popopx.common.pecs.PecsLinkError
import chat.popopx.common.pecs.PecsValidity
import chat.popopx.common.pecs.PopopxPecs
import chat.popopx.common.pecs.parsePecsDeviceLink
import chat.popopx.common.platform.ColumnWithScrollBarNoAppBar
import chat.popopx.common.platform.rememberFileChooserLauncher
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.common.views.helpers.withLongRunningApi
import chat.popopx.common.views.newchat.qrCodeBitmap
import chat.popopx.desktop.pairing.DesktopDeviceIdentity
import chat.popopx.desktop.shell.DesktopIndigo
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import java.io.File
import java.net.URI

// The PECS v1.0 provisioning desk: paste (or scan from an image) the `popopx://pair` link a device
// shows, pick scopes and validity, and sign a `POPOPX_AUTHORIZATION` with this Mac's key. The signed
// credential ships as a QR, as copied JSON, or as one UDP datagram to a literal `IP:Port`; revoking
// re-signs the cumulative `POPOPX_CRL` envelope with epoch+1. Wire shapes live in
// `chat.popopx.common.pecs` and are pinned to popopx-embedded-web's executable demo.

private val PecsGreen = Color(0xFF34C759)
private val PecsOrange = Color(0xFFFF9F0A)
private val PecsRed = Color(0xFFFF453A)

private data class PecsPushOutcome(val success: Boolean, val bytes: Int, val target: String)

@Composable
fun PopopxEmbeddedDevicesPanel(close: (() -> Unit)? = null) {
  val clipboard = LocalClipboardManager.current
  val identity = remember { DesktopDeviceIdentity.load() }

  var snapshot by remember { mutableStateOf(PopopxEmbeddedDevicesStore.load()) }
  var linkText by remember { mutableStateOf("") }
  var selectedScopes by remember { mutableStateOf(setOf<String>()) }
  var validity by remember { mutableStateOf(PecsValidity.DAYS_7) }
  var signFailed by remember { mutableStateOf(false) }
  var lastIssuedId by remember { mutableStateOf<String?>(null) }
  var qrOpenId by remember { mutableStateOf<String?>(null) }
  var copiedKey by remember { mutableStateOf<String?>(null) }
  var pushTarget by remember { mutableStateOf("") }
  var pushOutcome by remember { mutableStateOf<PecsPushOutcome?>(null) }
  var qrScanFailed by remember { mutableStateOf(false) }
  var revokeOutcome by remember { mutableStateOf<Pair<Int, String>?>(null) }

  LaunchedEffect(copiedKey) {
    if (copiedKey != null) {
      delay(2000)
      copiedKey = null
    }
  }

  val parsed = remember(linkText) { if (linkText.isBlank()) null else parsePecsDeviceLink(linkText) }
  val link = parsed?.link
  val linkError = parsed?.error
  val nowMs = System.currentTimeMillis()

  val qrPicker = rememberFileChooserLauncher(true) { picked: URI? ->
    if (picked != null) {
      withBGApi {
        val content = runCatching { PecsQrImage.decode(File(picked)) }.getOrNull()
        if (content == null) {
          qrScanFailed = true
        } else {
          qrScanFailed = false
          linkText = content
          signFailed = false
        }
      }
    }
  }

  fun copyToClipboard(key: String, text: String) {
    clipboard.setText(AnnotatedString(text))
    copiedKey = key
  }

  fun pushPayload(target: String, payload: String) {
    pushOutcome = null
    withBGApi {
      val result = pushPecsUdp(target, payload)
      pushOutcome = result.fold(
        onSuccess = { PecsPushOutcome(true, it, target.trim()) },
        onFailure = { PecsPushOutcome(false, 0, target.trim()) },
      )
    }
  }

  ColumnWithScrollBarNoAppBar(Modifier.fillMaxSize().padding(2.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(stringResource(MR.strings.pecs_title), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
      Spacer(Modifier.weight(1f))
      if (close != null) {
        TextButton(onClick = close) { Text(stringResource(MR.strings.pecs_close), fontSize = 12.sp) }
      }
    }
    Text(stringResource(MR.strings.pecs_subtitle), fontSize = 11.sp, color = desktopSecondaryInk())
    Spacer(Modifier.height(6.dp))
    Text(
      stringResource(MR.strings.pecs_owner_line, identity.publicKeyBase64URL.take(16) + "…", snapshot.crlEpoch),
      fontSize = 10.sp,
      color = desktopSecondaryInk(),
    )
    identity.storageNote?.let {
      Text(it, fontSize = 10.sp, color = PecsOrange)
    }
    Spacer(Modifier.height(16.dp))

    // 1 · pairing link
    PecsSectionLabel(stringResource(MR.strings.pecs_link_label))
    OutlinedTextField(
      value = linkText,
      onValueChange = {
        linkText = it
        signFailed = false
        qrScanFailed = false
      },
      placeholder = { Text(stringResource(MR.strings.pecs_link_placeholder), fontSize = 11.sp) },
      singleLine = true,
      textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp),
      modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      OutlinedButton(onClick = { withLongRunningApi { qrPicker.launch("image/*") } }) {
        Text(stringResource(MR.strings.pecs_upload_qr), fontSize = 12.sp)
      }
    }
    if (qrScanFailed) {
      Text(stringResource(MR.strings.pecs_scan_none), fontSize = 11.sp, color = PecsRed)
    }
    Text(stringResource(MR.strings.pecs_link_hint), fontSize = 10.sp, color = desktopSecondaryInk())
    when {
      link != null -> {
        Text(
          if (link.caps.isEmpty()) {
            stringResource(MR.strings.pecs_parsed_no_caps, link.id)
          } else {
            stringResource(MR.strings.pecs_parsed, link.id, link.caps.joinToString(", "))
          },
          fontSize = 11.sp,
          color = PecsGreen,
          modifier = Modifier.padding(top = 4.dp),
        )
      }
      linkError != null -> {
        Text(pecsErrorText(linkError), fontSize = 11.sp, color = PecsRed, modifier = Modifier.padding(top = 4.dp))
      }
    }
    Spacer(Modifier.height(16.dp))

    // 2 · scopes
    PecsSectionLabel(stringResource(MR.strings.pecs_scopes_label))
    PopopxPecs.SCOPES.forEach { scope ->
      val checked = scope in selectedScopes
      Row(
        Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(8.dp))
          .clickable(role = Role.Checkbox) {
            selectedScopes = if (checked) selectedScopes - scope else selectedScopes + scope
            signFailed = false
          }
          .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Checkbox(
          checked = checked,
          onCheckedChange = { on ->
            selectedScopes = if (on) selectedScopes + scope else selectedScopes - scope
            signFailed = false
          },
          colors = androidx.compose.material.CheckboxDefaults.colors(checkedColor = DesktopIndigo),
        )
        Column {
          Text(scopeLabel(scope), fontSize = 12.sp)
          Text(scope, fontSize = 10.sp, color = desktopSecondaryInk())
        }
      }
    }
    Spacer(Modifier.height(16.dp))

    // 3 · validity
    PecsSectionLabel(stringResource(MR.strings.pecs_validity_label))
    Row(
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(8.dp))
        .background(androidx.compose.material.MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
        .padding(2.dp)
    ) {
      PecsValidity.entries.forEach { option ->
        val active = validity == option
        Box(
          Modifier
            .weight(1f)
            .clip(RoundedCornerShape(7.dp))
            .background(if (active) androidx.compose.material.MaterialTheme.colors.surface else Color.Transparent)
            .clickable(role = Role.Button) { validity = option },
          contentAlignment = Alignment.Center,
        ) {
          Text(
            stringResource(validityLabel(option)),
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) androidx.compose.material.MaterialTheme.colors.onSurface else desktopSecondaryInk(),
            modifier = Modifier.padding(vertical = 7.dp),
            maxLines = 1,
          )
        }
      }
    }
    Spacer(Modifier.height(16.dp))

    Button(
      onClick = {
        if (link != null) {
          val issued = PopopxEmbeddedDevicesStore.recordIssue(
            snapshot = snapshot,
            link = link,
            scopes = PopopxPecs.SCOPES.filter { it in selectedScopes },
            validity = validity,
            identity = identity,
            nowMs = System.currentTimeMillis(),
          )
          if (issued == null) {
            signFailed = true
          } else {
            snapshot = issued.first
            lastIssuedId = issued.second.id
            qrOpenId = issued.second.id
            signFailed = false
            revokeOutcome = null
          }
        }
      },
      enabled = link != null && selectedScopes.isNotEmpty(),
      colors = ButtonDefaults.buttonColors(backgroundColor = DesktopIndigo, contentColor = Color.White),
    ) { Text(stringResource(MR.strings.pecs_sign), fontSize = 12.sp) }
    if (signFailed) {
      Text(stringResource(MR.strings.pecs_sign_fail), fontSize = 11.sp, color = PecsRed, modifier = Modifier.padding(top = 4.dp))
    }

    // 4 · the credential that was just signed
    val issued = snapshot.grants.firstOrNull { it.id == lastIssuedId }
    if (issued != null) {
      Spacer(Modifier.height(16.dp))
      Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text(stringResource(MR.strings.pecs_credential_title), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
          Spacer(Modifier.weight(1f))
          PecsStatusPill(stringResource(MR.strings.pecs_status_valid), PecsGreen)
        }
        Spacer(Modifier.height(4.dp))
        Text(stringResource(MR.strings.pecs_sign_ok), fontSize = 11.sp, color = desktopSecondaryInk())
        Spacer(Modifier.height(6.dp))
        Text(issued.id, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(issued.scopes.joinToString(", "), fontSize = 10.sp, color = desktopSecondaryInk())
        Text(
          issued.expiresAtIso?.let { stringResource(MR.strings.pecs_expires, it) } ?: stringResource(MR.strings.pecs_never_expires),
          fontSize = 10.sp,
          color = desktopSecondaryInk(),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedButton(onClick = { qrOpenId = if (qrOpenId == issued.id) null else issued.id }) {
            Text(stringResource(MR.strings.pecs_show_qr), fontSize = 12.sp)
          }
          OutlinedButton(onClick = { copyToClipboard("cred:${issued.id}", issued.credentialJson) }) {
            Text(
              if (copiedKey == "cred:${issued.id}") stringResource(MR.strings.pecs_copied) else stringResource(MR.strings.pecs_copy_credential),
              fontSize = 12.sp,
            )
          }
        }
        if (qrOpenId == issued.id) {
          PecsQrImageBox(issued.credentialJson)
        }
        Spacer(Modifier.height(8.dp))
        PecsPushRow(
          pushTarget = pushTarget,
          onTargetChange = { pushTarget = it },
          onPush = { pushPayload(pushTarget, issued.credentialJson) },
        )
        pushOutcome?.let { PecsPushOutcomeText(it) }
      }
    }

    // 5 · issued ledger
    Spacer(Modifier.height(16.dp))
    PecsSectionLabel(stringResource(MR.strings.pecs_issued_title))
    if (snapshot.grants.isEmpty()) {
      Text(stringResource(MR.strings.pecs_issued_empty), fontSize = 11.sp, color = desktopSecondaryInk())
    }
    snapshot.grants.reversed().forEach { grant ->
      val revoked = grant.revoked
      val expired = !revoked && grant.expiresAtMs != null && grant.expiresAtMs < nowMs
      val stateColor = when {
        revoked -> PecsRed
        expired -> PecsOrange
        else -> PecsGreen
      }
      val stateText = stringResource(
        when {
          revoked -> MR.strings.pecs_status_revoked
          expired -> MR.strings.pecs_status_expired
          else -> MR.strings.pecs_status_valid
        }
      )
      Column(
        Modifier
          .fillMaxWidth()
          .padding(bottom = 8.dp)
          .glassPanel(desktopRaisedTint(), 12.dp)
          .padding(12.dp)
      ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text(grant.id, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
          Spacer(Modifier.weight(1f))
          PecsStatusPill(stateText, stateColor)
        }
        Text(grant.scopes.joinToString(", "), fontSize = 10.sp, color = desktopSecondaryInk())
        Text(
          grant.expiresAtIso?.let { stringResource(MR.strings.pecs_expires, it) } ?: stringResource(MR.strings.pecs_never_expires),
          fontSize = 10.sp,
          color = desktopSecondaryInk(),
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          OutlinedButton(onClick = { qrOpenId = if (qrOpenId == grant.id) null else grant.id }) {
            Text(stringResource(MR.strings.pecs_show_qr), fontSize = 11.sp)
          }
          OutlinedButton(onClick = { copyToClipboard("grant:${grant.id}", grant.credentialJson) }) {
            Text(
              if (copiedKey == "grant:${grant.id}") stringResource(MR.strings.pecs_copied) else stringResource(MR.strings.pecs_copy),
              fontSize = 11.sp,
            )
          }
          if (!grant.revoked) {
            OutlinedButton(
              onClick = {
                val next = PopopxEmbeddedDevicesStore.recordRevoke(snapshot, grant.id, identity, System.currentTimeMillis())
                if (next != null) {
                  snapshot = next
                  revokeOutcome = next.crlEpoch to grant.id
                  if (qrOpenId == grant.id) qrOpenId = null
                }
              },
              colors = ButtonDefaults.outlinedButtonColors(contentColor = PecsRed),
            ) { Text(stringResource(MR.strings.pecs_revoke), fontSize = 11.sp) }
          }
        }
        if (qrOpenId == grant.id) {
          PecsQrImageBox(grant.credentialJson)
        }
        if (grant.revoked && grant.revokedAtIso != null) {
          Text(grant.revokedAtIso, fontSize = 10.sp, color = PecsRed)
        }
      }
    }
    revokeOutcome?.let { (epoch, id) ->
      Text(stringResource(MR.strings.pecs_revoke_ok, epoch, id), fontSize = 11.sp, color = PecsRed)
    }

    // 6 · CRL
    Spacer(Modifier.height(16.dp))
    PecsSectionLabel(stringResource(MR.strings.pecs_crl_title))
    val crlJson = snapshot.crlJson
    if (crlJson == null) {
      Text(stringResource(MR.strings.pecs_crl_none), fontSize = 11.sp, color = desktopSecondaryInk())
    } else {
      Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 12.dp).padding(12.dp)) {
        Text(
          stringResource(MR.strings.pecs_crl_summary, snapshot.crlEpoch, snapshot.grants.count { it.revoked }),
          fontSize = 11.sp,
          fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedButton(onClick = { copyToClipboard("crl", crlJson) }) {
            Text(
              if (copiedKey == "crl") stringResource(MR.strings.pecs_copied) else stringResource(MR.strings.pecs_copy_crl),
              fontSize = 12.sp,
            )
          }
        }
        Spacer(Modifier.height(8.dp))
        PecsPushRow(
          pushTarget = pushTarget,
          onTargetChange = { pushTarget = it },
          onPush = { pushPayload(pushTarget, crlJson) },
        )
        pushOutcome?.let { PecsPushOutcomeText(it) }
      }
    }

    Spacer(Modifier.height(12.dp))
    Text(stringResource(MR.strings.pecs_footnote), fontSize = 10.sp, color = desktopSecondaryInk())
    if (close != null) {
      Spacer(Modifier.height(12.dp))
      OutlinedButton(onClick = close) { Text(stringResource(MR.strings.pecs_close), fontSize = 12.sp) }
    }
  }
}

@Composable
private fun PecsSectionLabel(text: String) {
  Text(text, fontWeight = FontWeight.Medium, fontSize = 13.sp)
  Spacer(Modifier.height(4.dp))
}

@Composable
private fun PecsStatusPill(text: String, color: Color) {
  Row(
    Modifier.clip(RoundedCornerShape(9.dp)).background(color.copy(alpha = 0.16f)).padding(horizontal = 10.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(7.dp).clip(CircleShape).background(color))
    Spacer(Modifier.width(7.dp))
    Text(text, fontSize = 11.sp, color = color, fontWeight = FontWeight.Medium)
  }
}

@Composable
private fun PecsQrImageBox(content: String) {
  Spacer(Modifier.height(8.dp))
  val bitmap = remember(content) { qrCodeBitmap(content, 720, QrCode.ErrorLevel.M) }
  Box(
    Modifier.background(Color.White, RoundedCornerShape(8.dp)).padding(8.dp),
    contentAlignment = Alignment.Center,
  ) {
    if (bitmap != null) {
      Image(bitmap, contentDescription = null, modifier = Modifier.size(200.dp))
    } else {
      Text(
        stringResource(MR.strings.qr_content_too_long),
        fontSize = 11.sp,
        color = Color(0xFF3A3A3A),
        textAlign = TextAlign.Center,
        modifier = Modifier.size(200.dp).padding(16.dp),
      )
    }
  }
}

@Composable
private fun PecsPushRow(pushTarget: String, onTargetChange: (String) -> Unit, onPush: () -> Unit) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    OutlinedTextField(
      value = pushTarget,
      onValueChange = onTargetChange,
      label = { Text(stringResource(MR.strings.pecs_push_label), fontSize = 10.sp) },
      singleLine = true,
      textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp),
      modifier = Modifier.weight(1f),
    )
    Spacer(Modifier.width(8.dp))
    Button(
      onClick = onPush,
      enabled = parsePecsUdpTarget(pushTarget) != null,
      colors = ButtonDefaults.buttonColors(backgroundColor = DesktopIndigo, contentColor = Color.White),
    ) { Text(stringResource(MR.strings.pecs_push), fontSize = 12.sp) }
  }
}

@Composable
private fun PecsPushOutcomeText(outcome: PecsPushOutcome) {
  Text(
    if (outcome.success) {
      stringResource(MR.strings.pecs_push_ok, outcome.bytes, outcome.target)
    } else {
      if (parsePecsUdpTarget(outcome.target) == null) {
        stringResource(MR.strings.pecs_err_endpoint)
      } else {
        stringResource(MR.strings.pecs_push_fail)
      }
    },
    fontSize = 11.sp,
    color = if (outcome.success) PecsGreen else PecsRed,
    modifier = Modifier.padding(top = 4.dp),
  )
}

@Composable
private fun pecsErrorText(error: PecsLinkError): String = stringResource(
  when (error) {
    PecsLinkError.LENGTH -> MR.strings.pecs_err_length
    PecsLinkError.SCHEME -> MR.strings.pecs_err_scheme
    PecsLinkError.VERSION -> MR.strings.pecs_err_version
    PecsLinkError.DEVICE_ID -> MR.strings.pecs_err_device_id
    PecsLinkError.PUBLIC_KEY -> MR.strings.pecs_err_public_key
    PecsLinkError.NOISE_KEY -> MR.strings.pecs_err_noise_key
    PecsLinkError.NONCE -> MR.strings.pecs_err_nonce
    PecsLinkError.CAPS -> MR.strings.pecs_err_caps
    PecsLinkError.DUPLICATE_PARAM -> MR.strings.pecs_err_duplicate
  }
)

@Composable
private fun scopeLabel(scope: String): String = stringResource(
  when (scope) {
    PopopxPecs.SCOPE_SENSOR_READ -> MR.strings.pecs_scope_sensor_read
    PopopxPecs.SCOPE_GPIO_CONTROL -> MR.strings.pecs_scope_gpio_control
    PopopxPecs.SCOPE_D2D_RELAY -> MR.strings.pecs_scope_d2d_relay
    else -> MR.strings.pecs_scope_ota_verify
  }
)

private fun validityLabel(validity: PecsValidity): StringResource = when (validity) {
  PecsValidity.DAYS_7 -> MR.strings.pecs_validity_7d
  PecsValidity.DAYS_30 -> MR.strings.pecs_validity_30d
  PecsValidity.YEAR_1 -> MR.strings.pecs_validity_1y
  PecsValidity.PERMANENT -> MR.strings.pecs_validity_permanent
}
