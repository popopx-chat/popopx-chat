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
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.embedded.POPOPX_PECS_AUTH_PREFIX
import chat.popopx.common.embedded.POPOPX_PECS_BLE_SESSION_TIMEOUT_MS
import chat.popopx.common.embedded.POPOPX_PECS_CRL_MAX_SIZE
import chat.popopx.common.embedded.POPOPX_PECS_CRL_PREFIX
import chat.popopx.common.embedded.PopopxEmbeddedDeviceStore
import chat.popopx.common.embedded.PopopxPecsAuthLine
import chat.popopx.common.embedded.PopopxPecsAuthPollOutcome
import chat.popopx.common.embedded.PopopxPecsAuthPolling
import chat.popopx.common.embedded.PopopxPecsBleLink
import chat.popopx.common.embedded.PopopxPecsBleSession
import chat.popopx.common.embedded.PopopxPecsOwnerKey
import chat.popopx.common.embedded.PopopxPecsSessionHandle
import chat.popopx.common.embedded.line
import chat.popopx.common.embedded.popopxEmbeddedSessionOffer
import chat.popopx.common.embedded.popopxMintEmbeddedBinaryCrl
import chat.popopx.common.embedded.popopxMintEmbeddedBinaryCredential
import chat.popopx.common.embedded.popopxPecsDatagram
import chat.popopx.common.embedded.popopxPecsPushDatagram
import chat.popopx.common.embedded.popopxRevokeEmbeddedDevice
import chat.popopx.common.embedded.rememberPopopxPecsBle
import chat.popopx.common.mesh.PopopxRadioReadiness
import chat.popopx.common.model.popopxSanitizeUserFacingText
import chat.popopx.common.mesh.rememberPopopxMeshRadioGate
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.showGuidance
import chat.popopx.common.views.newchat.QRCode
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PopopxBleLinkPhase { IDLE, CONNECTING, ACTIVE, FAILED }

private fun PopopxPecsAuthLine.labelResource() = when (this) {
  PopopxPecsAuthLine.IDLE -> MR.strings.embedded_ble_auth_state_idle
  PopopxPecsAuthLine.RECEIVING -> MR.strings.embedded_ble_auth_state_receiving
  PopopxPecsAuthLine.VERIFYING -> MR.strings.embedded_ble_auth_state_verifying
  PopopxPecsAuthLine.COMMITTING -> MR.strings.embedded_ble_auth_state_committing
  PopopxPecsAuthLine.APPLIED -> MR.strings.embedded_ble_auth_state_applied
  PopopxPecsAuthLine.FAILED -> MR.strings.embedded_ble_auth_state_failed
  PopopxPecsAuthLine.UNKNOWN -> MR.strings.embedded_ble_auth_state_unknown
}

/**
 * One authorized PECS node: the exact grant envelope it holds (QR + copy + LAN push), the native
 * BLE lane (encrypted session, credential rewrite, binary CRL push when the record carries a GATT
 * address), the two-step revoke that signs a CRL before anything is persisted, and — once revoked —
 * the CRL envelope to hand over. Every action carries a synchronous busy latch, so a fast double
 * tap can neither sign twice nor race two pushes.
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

  val ble = rememberPopopxPecsBle()
  val radioGate = rememberPopopxMeshRadioGate()
  val bleScope = rememberCoroutineScope()
  var blePhase by remember { mutableStateOf(PopopxBleLinkPhase.IDLE) }
  var bleSession by remember { mutableStateOf<PopopxPecsSessionHandle?>(null) }
  var bleSessionLink by remember { mutableStateOf<PopopxPecsBleLink?>(null) }
  var bleLastTopic by remember { mutableStateOf<String?>(null) }
  var bleLastPayload by remember { mutableStateOf("") }
  var bleSending by remember { mutableStateOf(false) }
  var bleRewriting by remember { mutableStateOf(false) }
  var bleRewriteOk by remember { mutableStateOf<Boolean?>(null) }
  var bleAuthOutcome by remember { mutableStateOf<PopopxPecsAuthPollOutcome?>(null) }
  var blePushingCrl by remember { mutableStateOf(false) }
  var bleCrlOk by remember { mutableStateOf<Boolean?>(null) }
  var bleCrlTooLarge by remember { mutableStateOf(false) }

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
  DisposableEffect(Unit) {
    onDispose {
      bleSession?.close()
      bleSessionLink?.close()
    }
  }

  fun closeBleSession() {
    bleSession?.close()
    bleSession = null
    bleSessionLink?.close()
    bleSessionLink = null
    blePhase = PopopxBleLinkPhase.IDLE
  }

  fun startBleSession() {
    val host = ble ?: return
    val target = record ?: return
    val address = target.bleAddress ?: return
    if (blePhase == PopopxBleLinkPhase.CONNECTING || blePhase == PopopxBleLinkPhase.ACTIVE) return
    if (bleRewriting || blePushingCrl) return
    blePhase = PopopxBleLinkPhase.CONNECTING
    bleLastTopic = null
    bleLastPayload = ""
    bleScope.launch {
      var link: PopopxPecsBleLink? = null
      try {
        if (!ensureRadioReady()) {
          blePhase = PopopxBleLinkPhase.IDLE
          return@launch
        }
        val seed = PopopxPecsOwnerKey.seed() ?: error("owner key unavailable")
        val ownerPublic = ed25519PublicKey(seed) ?: error("owner key unavailable")
        val offer = popopxEmbeddedSessionOffer(target) ?: error("record cannot arm a session")
        val session = PopopxPecsBleSession.create(seed, ownerPublic, offer)
          ?: error("session key derivation failed")
        link = host.connect(address)
        bleSessionLink = link
        val open = link
        link = null
        // Session state belongs to the pump; these callbacks only mirror it into the sheet.
        bleSession = open.openSession(
          bleScope,
          session,
          POPOPX_PECS_BLE_SESSION_TIMEOUT_MS,
          onActive = { blePhase = PopopxBleLinkPhase.ACTIVE },
          onMessage = { message ->
            bleLastTopic = message.topic
            bleLastPayload = message.payload.decodeToString().take(96)
          },
          onEnded = { error ->
            blePhase = if (error == null) PopopxBleLinkPhase.IDLE else PopopxBleLinkPhase.FAILED
            bleSession = null
            bleSessionLink?.close()
            bleSessionLink = null
          },
        )
      } catch (e: Exception) {
        blePhase = PopopxBleLinkPhase.FAILED
        bleSessionLink?.close()
        bleSessionLink = null
        link?.close()
      }
    }
  }

  fun sendTelemetryRequest() {
    val handle = bleSession ?: return
    if (bleSending || blePhase != PopopxBleLinkPhase.ACTIVE) return
    bleSending = true
    bleScope.launch {
      try {
        // The Mobile Profile leaves topics to the device's application profile; `telemetry` is
        // the one this client requests, sealed like any other DATA frame.
        handle.send("telemetry", ByteArray(0))
      } catch (e: Exception) {
        closeBleSession()
      } finally {
        bleSending = false
      }
    }
  }

  fun rewriteAuthorization() {
    val host = ble ?: return
    val target = record ?: return
    val address = target.bleAddress ?: return
    if (bleRewriting || blePushingCrl || blePhase == PopopxBleLinkPhase.CONNECTING || blePhase == PopopxBleLinkPhase.ACTIVE) return
    bleRewriting = true
    bleRewriteOk = null
    bleAuthOutcome = null
    bleScope.launch {
      try {
        if (!ensureRadioReady()) return@launch
        val credential = popopxMintEmbeddedBinaryCredential(target) ?: error("credential could not be minted")
        val link = host.connect(address)
        try {
          link.writeAuthorization(credential)
          // The write only queues the push. Success is the device's own APPLIED verdict; a window
          // that ends without a terminal state is neutral, not a rejection and not a success.
          val outcome = PopopxPecsAuthPolling.awaitSettled(link)
          bleAuthOutcome = outcome
          when (outcome) {
            is PopopxPecsAuthPollOutcome.Settled ->
              bleRewriteOk = outcome.status.line() == PopopxPecsAuthLine.APPLIED
            is PopopxPecsAuthPollOutcome.TimedOut ->
              Log.i(TAG, "ble: auth poll timeout last=${outcome.last?.stateByte ?: -1}")
            is PopopxPecsAuthPollOutcome.ReadFailed ->
              Log.i(TAG, "ble: auth status unreadable (${outcome.cause.message})")
          }
        } finally {
          link.close()
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Exception) {
        bleRewriteOk = false
      } finally {
        bleRewriting = false
      }
    }
  }

  fun pushBinaryCrl() {
    val host = ble ?: return
    val target = record ?: return
    val address = target.bleAddress ?: return
    if (blePushingCrl || bleRewriting || blePhase == PopopxBleLinkPhase.CONNECTING || blePhase == PopopxBleLinkPhase.ACTIVE) return
    blePushingCrl = true
    bleCrlOk = null
    bleCrlTooLarge = false
    bleScope.launch {
      try {
        if (!ensureRadioReady()) return@launch
        val list = popopxMintEmbeddedBinaryCrl() ?: error("no revocation list")
        if (list.encoded.size > POPOPX_PECS_CRL_MAX_SIZE) {
          bleCrlTooLarge = true
          return@launch
        }
        val link = host.connect(address)
        try {
          link.writeRevocationList(list)
        } finally {
          link.close()
        }
        bleCrlOk = true
      } catch (e: Exception) {
        bleCrlOk = false
      } finally {
        blePushingCrl = false
      }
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
        PopopxEmbeddedTransportBadges(record)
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

      if (record.bleAddress != null && !record.isRevoked) {
        PopopxSection(
          title = stringResource(MR.strings.embedded_ble_section_title),
          footnote = record.bleAddress,
        ) {
          when (blePhase) {
            PopopxBleLinkPhase.ACTIVE -> {
              Text(
                stringResource(MR.strings.embedded_ble_session_active),
                style = PopopxTypeScale.body,
                color = PopopxSuccess,
                fontWeight = FontWeight.Medium,
              )
              if (bleLastTopic != null) {
                Text(
                  String.format(stringResource(MR.strings.embedded_ble_last_message), "$bleLastTopic · $bleLastPayload"),
                  style = PopopxTypeScale.caption,
                  color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
                )
              }
              Row(
                Modifier.fillMaxWidth().padding(top = PopopxSpace.s),
                horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                PopopxPrimaryButton(
                  text = stringResource(MR.strings.embedded_ble_send_telemetry),
                  modifier = Modifier.weight(1f),
                  enabled = !bleSending,
                  loading = bleSending,
                  loadingText = stringResource(MR.strings.embedded_pushing),
                  onClick = { sendTelemetryRequest() },
                )
                PopopxGhostButton(
                  text = stringResource(MR.strings.embedded_ble_disconnect),
                  modifier = Modifier.weight(1f),
                  onClick = { closeBleSession() },
                )
              }
            }

            PopopxBleLinkPhase.CONNECTING -> {
              LinearProgressIndicator(Modifier.fillMaxWidth())
              Text(
                stringResource(MR.strings.embedded_ble_session_connecting),
                style = PopopxTypeScale.caption,
                color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
                modifier = Modifier.padding(top = PopopxSpace.xs),
              )
            }

            PopopxBleLinkPhase.FAILED, PopopxBleLinkPhase.IDLE -> {
              if (blePhase == PopopxBleLinkPhase.FAILED) {
                Text(
                  stringResource(MR.strings.embedded_ble_session_failed),
                  style = PopopxTypeScale.caption,
                  color = MaterialTheme.colors.error,
                  modifier = Modifier.padding(bottom = PopopxSpace.xs),
                )
              }
              PopopxGhostButton(
                text = stringResource(MR.strings.embedded_ble_session_probe),
                modifier = Modifier.fillMaxWidth(),
                onClick = { startBleSession() },
              )
              PopopxGhostButton(
                text = stringResource(
                  if (bleRewriting) MR.strings.embedded_ble_rewriting else MR.strings.embedded_ble_rewrite,
                ),
                modifier = Modifier.fillMaxWidth(),
                onClick = { rewriteAuthorization() },
              )
              when (bleRewriteOk) {
                true -> Text(
                  stringResource(MR.strings.embedded_ble_rewrite_ok),
                  style = PopopxTypeScale.caption,
                  modifier = Modifier.padding(top = PopopxSpace.xs),
                )
                false -> Text(
                  stringResource(MR.strings.embedded_ble_rewrite_failed),
                  style = PopopxTypeScale.caption,
                  color = MaterialTheme.colors.error,
                  modifier = Modifier.padding(top = PopopxSpace.xs),
                )
                null -> {}
              }
              // The device's own verdict (v0.3 `state | reason | text`). Only APPLIED is success; a
              // window that ends without a terminal state says exactly that, and an unreadable
              // characteristic is a transport fact — neither is a rejection, neither is success.
              bleAuthOutcome?.let { outcome ->
                when (outcome) {
                  is PopopxPecsAuthPollOutcome.Settled -> {
                    val statusLine = outcome.status.line()
                    val label = stringResource(statusLine.labelResource())
                    Text(
                      if (outcome.status.text.isBlank()) label else "$label — ${outcome.status.text}",
                      style = PopopxTypeScale.caption,
                      color = when (statusLine) {
                        PopopxPecsAuthLine.APPLIED -> PopopxSuccess
                        PopopxPecsAuthLine.FAILED -> MaterialTheme.colors.error
                        else -> MaterialTheme.colors.onSurface.copy(alpha = 0.7f)
                      },
                      modifier = Modifier.padding(top = PopopxSpace.xs),
                    )
                  }
                  is PopopxPecsAuthPollOutcome.TimedOut -> {
                    val lastLine = outcome.last?.line() ?: PopopxPecsAuthLine.UNKNOWN
                    Text(
                      stringResource(
                        MR.strings.embedded_ble_auth_timeout,
                        stringResource(lastLine.labelResource()),
                      ),
                      style = PopopxTypeScale.caption,
                      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
                      modifier = Modifier.padding(top = PopopxSpace.xs),
                    )
                  }
                  is PopopxPecsAuthPollOutcome.ReadFailed -> Text(
                    stringResource(MR.strings.embedded_ble_auth_unreadable),
                    style = PopopxTypeScale.caption,
                    color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
                    modifier = Modifier.padding(top = PopopxSpace.xs),
                  )
                }
              }
            }
          }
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
            String.format(stringResource(MR.strings.embedded_push_failed), popopxSanitizeUserFacingText("${record.lanAddress}:${record.port}")),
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
          if (record.bleAddress != null) {
            PopopxPrimaryButton(
              text = stringResource(MR.strings.embedded_ble_push_crl),
              modifier = Modifier.fillMaxWidth().padding(top = PopopxSpace.xs),
              enabled = !blePushingCrl,
              loading = blePushingCrl,
              loadingText = stringResource(MR.strings.embedded_pushing),
              onClick = { pushBinaryCrl() },
            )
          }
          when (crlPushOk) {
            true -> Text(
              stringResource(MR.strings.embedded_push_ok),
              style = PopopxTypeScale.caption,
              modifier = Modifier.padding(top = PopopxSpace.xs),
            )
            false -> Text(
              String.format(stringResource(MR.strings.embedded_push_failed), popopxSanitizeUserFacingText("${record.lanAddress}:${record.port}")),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.error,
              modifier = Modifier.padding(top = PopopxSpace.xs),
            )
            null -> {}
          }
          if (bleCrlTooLarge) {
            Text(
              stringResource(MR.strings.embedded_ble_crl_too_large),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.error,
              modifier = Modifier.padding(top = PopopxSpace.xs),
            )
          }
          when (bleCrlOk) {
            true -> Text(
              stringResource(MR.strings.embedded_ble_crl_pushed),
              style = PopopxTypeScale.caption,
              modifier = Modifier.padding(top = PopopxSpace.xs),
            )
            false -> Text(
              stringResource(MR.strings.embedded_ble_push_failed),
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
