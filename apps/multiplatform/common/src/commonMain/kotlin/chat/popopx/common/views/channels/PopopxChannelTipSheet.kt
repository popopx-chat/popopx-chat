package chat.popopx.common.views.channels

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import boofcv.alg.fiducial.qrcode.QrCode
import chat.popopx.common.channels.PopopxChannelVideo
import chat.popopx.common.channels.popopxChannelLocalizedTitle
import chat.popopx.common.discover.PopopxSubscriptionEngine
import chat.popopx.common.platform.showToast
import chat.popopx.common.tips.PopopxComputeTipBlocker
import chat.popopx.common.tips.PopopxComputeTipDecision
import chat.popopx.common.tips.PopopxComputeTipGate
import chat.popopx.common.tips.PopopxTipScheme
import chat.popopx.common.tips.PopopxTipSender
import chat.popopx.common.tips.PopopxTipsCatalog
import chat.popopx.common.tips.PopopxTipsWire
import chat.popopx.common.tips.popopxComputeTipDecision
import chat.popopx.common.tips.popopxComputeTipDeviceStatus
import chat.popopx.common.tips.popopxRelaySizeText
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.newchat.qrCodeBitmap
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import java.util.Locale

// The dual-track tip sheet. Currency track: the routes come from the creator's verified `manifest.json`,
// never re-quoted; the payer sees one reference id next to the address and the "I have paid" button sends
// that id in a canonical receipt frame over the existing E2E DM — a declaration, which the note under the
// button says in so many words.
//
// Compute track: the gate is the user's rule (Wi-Fi AND charging, or Wi-Fi + above-half battery after an
// explicit confirmation) evaluated from device facts read once when the sheet opens. The switch persists;
// the relay data plane itself ships with P2P mirroring, so the "on" state says exactly that and claims
// nothing more.

fun showPopopxChannelTipSheet(video: PopopxChannelVideo) {
  ModalManager.start.showCustomModal { close ->
    PopopxChannelTipSheet(video, close)
  }
}

private val TIP_PRESETS = listOf(1_000L, 5_000L, 10_000L)

@Composable
private fun PopopxChannelTipSheet(video: PopopxChannelVideo, close: () -> Unit) {
  val snapshot = PopopxTipsCatalog.snapshot
  val manifest = snapshot?.manifest
  val engine = PopopxSubscriptionEngine.shared
  val clipboard = LocalClipboardManager.current
  val uriHandler = LocalUriHandler.current
  val scope = rememberCoroutineScope()

  var scheme by remember(manifest) { mutableStateOf(manifest?.routes?.firstOrNull()) }
  var amountSats by remember { mutableStateOf(TIP_PRESETS.first()) }
  var reference by remember { mutableStateOf(PopopxTipsWire.newReceiptReference()) }
  var sending by remember { mutableStateOf(false) }
  var sent by remember { mutableStateOf(false) }
  var walletMissing by remember { mutableStateOf(false) }

  var computeStatus by remember { mutableStateOf(popopxComputeTipDeviceStatus()) }
  var computeConfirmed by remember { mutableStateOf(false) }
  var computeEnabled by remember { mutableStateOf(engine.computeTipEnabled) }
  val gate = popopxComputeTipDecision(computeStatus, computeConfirmed)

  val copiedText = stringResource(MR.strings.copied)
  val sentText = stringResource(MR.strings.tips_sent_toast)
  val failedText = stringResource(MR.strings.tips_send_failed)
  val qrSide = PopopxSpace.xxl * 4 + PopopxSpace.m
  val localeTag = Locale.getDefault().toLanguageTag()
  val localizedTitle = popopxChannelLocalizedTitle(video.id, video.title, localeTag)

  ModalView(close = close, cardScreen = true) {
    Column(
      Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = PopopxSpace.m)
        .padding(bottom = PopopxSpace.l),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
    ) {
      AppBarTitle(stringResource(MR.strings.tips_sheet_title), withPadding = false, bottomPadding = PopopxSpace.xs)
      Text(localizedTitle, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground, maxLines = 2)
      Text(video.creator, style = PopopxTypeScale.caption, color = PopopxLabelHint)

      if (manifest == null) {
        Text(
          stringResource(MR.strings.tips_no_manifest),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        )
      } else {
        // Route tabs, only the routes the manifest actually carries.
        val routes = manifest.routes
        if (routes.size > 1) {
          RouteTabs(routes, scheme) { scheme = it; walletMissing = false }
        }
        val active = scheme ?: routes.first()
        val link = when (active) {
          PopopxTipScheme.BTC -> "bitcoin:${manifest.btc}?amount=${PopopxTipsWire.bip21AmountText(amountSats)}"
          PopopxTipScheme.LIGHTNING -> "lightning:${manifest.lightning}"
          PopopxTipScheme.BTCPAY -> manifest.btcpay
        }

        // Amount presets: the receipt and the BIP21 link both read this one selection.
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          TIP_PRESETS.forEach { preset ->
            AmountChip(
              selected = amountSats == preset,
              text = stringResource(MR.strings.commerce_bot_pay_sats, preset.toString()),
              modifier = Modifier.weight(1f),
            ) {
              amountSats = preset
            }
          }
        }

        TipQrPlate(link, qrSide)
        if (active == PopopxTipScheme.LIGHTNING) {
          Text(
            stringResource(MR.strings.tips_lightning_hint),
            style = PopopxTypeScale.caption,
            color = PopopxLabelHint,
          )
        }
        Text(
          "${stringResource(MR.strings.tips_reference)} · $reference",
          style = PopopxTypeScale.micro,
          color = PopopxLabelHint,
        )

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          PopopxSecondaryButton(
            text = stringResource(MR.strings.commerce_bot_pay_copy_address),
            icon = MR.images.ic_content_copy,
            onClick = {
              clipboard.setText(AnnotatedString(manifest.addressFor(active)))
              showToast(copiedText)
            },
            modifier = Modifier.weight(1f),
          )
          PopopxSecondaryButton(
            text = stringResource(MR.strings.commerce_bot_pay_open_wallet),
            icon = MR.images.ic_arrow_outward,
            onClick = { runCatching { uriHandler.openUri(link) }.onFailure { walletMissing = true } },
            modifier = Modifier.weight(1f),
          )
        }
        if (walletMissing) {
          Text(
            stringResource(MR.strings.commerce_bot_pay_no_wallet),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          )
        }

        if (sent) {
          Row(
            Modifier
              .fillMaxWidth()
              .background(PopopxSuccessInk.copy(alpha = 0.12f), RoundedCornerShape(PopopxRadiusControl))
              .padding(PopopxSpace.s),
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(painterResource(MR.images.ic_check_circle_filled), null, Modifier.size(PopopxSize.iconM), tint = PopopxSuccessInk)
            Text(sentText, style = PopopxTypeScale.callout, fontWeight = FontWeight.SemiBold, color = PopopxSuccessInk)
          }
        } else {
          val contactId = engine.nodeContactId
          PopopxSecondaryButton(
            text = stringResource(MR.strings.tips_paid_button),
            icon = MR.images.ic_heart,
            enabled = contactId != null && !sending,
            loading = sending,
            onClick = {
              val target = contactId ?: return@PopopxSecondaryButton
              sending = true
              val receipt = PopopxTipsWire.receipt(
                reference = reference,
                scheme = active,
                amountSats = amountSats,
                videoId = video.id,
                claimedAtMs = Clock.System.now().toEpochMilliseconds(),
              )
              val text = PopopxTipsWire.canonicalReceiptBody(receipt).decodeToString()
              scope.launch {
                val ok = withContext(Dispatchers.Default) { PopopxTipSender.deliver(target, text) }
                sending = false
                if (ok) {
                  sent = true
                  reference = PopopxTipsWire.newReceiptReference()
                }
                showToast(if (ok) sentText else failedText)
              }
            },
            modifier = Modifier.fillMaxWidth(),
          )
          Text(
            stringResource(MR.strings.tips_receipt_note),
            style = PopopxTypeScale.caption,
            color = PopopxLabelHint,
          )
        }
      }

      Divider(thickness = 0.5.dp, color = PopopxSeparator)
      ComputeTipSection(
        gate = gate,
        blocker = gate.blocker,
        enabled = computeEnabled,
        confirmed = computeConfirmed,
        relayedBytes = engine.relayedBytesTotal,
        onEnable = { computeEnabled = true; engine.computeTipEnabled = true },
        onConfirm = { computeConfirmed = true },
        onDisable = { computeEnabled = false; engine.computeTipEnabled = false },
        onRefreshStatus = { computeStatus = popopxComputeTipDeviceStatus() },
      )

      PopopxGhostButton(text = stringResource(MR.strings.commerce_bot_pay_close), onClick = close)
    }
  }
}

@Composable
private fun RouteTabs(
  routes: List<PopopxTipScheme>,
  selected: PopopxTipScheme?,
  onSelect: (PopopxTipScheme) -> Unit,
) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 44.dp)
      .background(PopopxFieldSurface, shape)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .padding(2.dp),
    horizontalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    routes.forEach { candidate ->
      val isSelected = candidate == selected
      Box(
        Modifier
          .weight(1f)
          .heightIn(min = 40.dp)
          .clip(shape)
          .background(if (isSelected) PopopxBrand else Color.Transparent)
          .clickable { onSelect(candidate) },
        contentAlignment = Alignment.Center,
      ) {
        Text(
          stringResource(
            when (candidate) {
              PopopxTipScheme.BTC -> MR.strings.tips_route_btc
              PopopxTipScheme.LIGHTNING -> MR.strings.tips_route_lightning
              PopopxTipScheme.BTCPAY -> MR.strings.tips_route_btcpay
            }
          ),
          style = PopopxTypeScale.callout,
          fontWeight = FontWeight.SemiBold,
          color = if (isSelected) PopopxOnBrand else MaterialTheme.colors.onSurface,
        )
      }
    }
  }
}

@Composable
private fun AmountChip(selected: Boolean, text: String, modifier: Modifier = Modifier, onSelect: () -> Unit) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Box(
    modifier
      .heightIn(min = 40.dp)
      .background(if (selected) PopopxBrand else PopopxFieldSurface, shape)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .clip(shape)
      .clickable(onClick = onSelect),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text,
      style = PopopxTypeScale.callout,
      fontWeight = FontWeight.SemiBold,
      color = if (selected) PopopxOnBrand else MaterialTheme.colors.onSurface,
    )
  }
}

/** One bitmap from the link's own bytes, black on white; a failed encode shows the refusal sentence, not a fake. */
@Composable
private fun TipQrPlate(uri: String, side: androidx.compose.ui.unit.Dp) {
  val qr = remember(uri) {
    try {
      qrCodeBitmap(uri, 1024, QrCode.ErrorLevel.M)
    } catch (e: Exception) {
      null
    }
  }
  Column(
    Modifier
      .fillMaxWidth()
      .background(PopopxCanvas, RoundedCornerShape(PopopxRadiusCard))
      .padding(PopopxSpace.m),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
  ) {
    if (qr != null) {
      Image(
        bitmap = qr,
        contentDescription = null,
        modifier = Modifier.size(side),
        contentScale = ContentScale.Fit,
        filterQuality = FilterQuality.None,
      )
    } else {
      Text(
        stringResource(MR.strings.channels_tip_qr_unavailable),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
        textAlign = TextAlign.Center,
      )
    }
    Text(uri, style = PopopxTypeScale.micro, color = PopopxLabelHint, textAlign = TextAlign.Center, maxLines = 2)
  }
}

@Composable
private fun ComputeTipSection(
  gate: PopopxComputeTipGate,
  blocker: PopopxComputeTipBlocker?,
  enabled: Boolean,
  confirmed: Boolean,
  relayedBytes: Long,
  onEnable: () -> Unit,
  onConfirm: () -> Unit,
  onDisable: () -> Unit,
  onRefreshStatus: () -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
    Text(stringResource(MR.strings.tips_compute_title), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
    Text(
      stringResource(MR.strings.tips_compute_body),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
    )
    when {
      enabled -> {
        Text(
          stringResource(MR.strings.tips_compute_pending),
          style = PopopxTypeScale.caption,
          color = PopopxLabelHint,
        )
        PopopxGhostButton(text = stringResource(MR.strings.tips_compute_disable), onClick = onDisable)
      }
      gate.decision == PopopxComputeTipDecision.ELIGIBLE -> {
        PopopxSecondaryButton(text = stringResource(MR.strings.tips_compute_confirm_yes), onClick = onEnable)
      }
      gate.decision == PopopxComputeTipDecision.NEEDS_CONFIRMATION && !confirmed -> {
        Text(
          stringResource(MR.strings.tips_compute_confirm_body),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        )
        PopopxSecondaryButton(text = stringResource(MR.strings.tips_compute_confirm_yes), onClick = onConfirm)
      }
      else -> {
        val reason = when (blocker) {
          PopopxComputeTipBlocker.NOT_ON_WIFI -> MR.strings.tips_compute_wifi_off
          PopopxComputeTipBlocker.NOT_CHARGING, null -> MR.strings.tips_compute_charging_off
        }
        Row(
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(stringResource(reason), style = PopopxTypeScale.caption, color = PopopxLabelHint, modifier = Modifier.weight(1f))
          Text(
            stringResource(MR.strings.tips_compute_refresh),
            style = PopopxTypeScale.caption,
            color = PopopxBrand,
            modifier = Modifier.clickable(onClick = onRefreshStatus),
          )
        }
      }
    }
    if (relayedBytes > 0L) {
      Text(
        stringResource(MR.strings.tips_relayed_total, popopxRelaySizeText(relayedBytes)),
        style = PopopxTypeScale.micro,
        color = PopopxLabelHint,
      )
    }
  }
}
