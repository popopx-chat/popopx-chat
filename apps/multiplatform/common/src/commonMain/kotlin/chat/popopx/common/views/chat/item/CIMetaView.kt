package chat.popopx.common.views.chat.item

import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.ui.graphics.painter.Painter
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.mesh.PopopxBridgeRelaySource
import chat.popopx.common.mesh.PopopxDirectMeshBridgeAck
import chat.popopx.common.mesh.PopopxMeshRelaySentLedger
import chat.popopx.common.mesh.PopopxReverseMeshRuntime
import chat.popopx.common.meshtastic.PopopxCrossTransportReceipts
import chat.popopx.common.model.*
import chat.popopx.meshtastic.CrossTransportReceiptStage
import chat.popopx.meshtastic.CrossTransportReceiptTracker
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.appPreferences
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.helpers.AutoMirroredIcon
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*

@Composable
fun CIMetaView(
  chatItem: ChatItem,
  timedMessagesTTL: Int?,
  metaColor: Color = MaterialTheme.colors.secondary,
  paleMetaColor: Color = if (isInDarkTheme()) {
    metaColor.copy(
      red = metaColor.red * 0.67F,
      green = metaColor.green * 0.67F,
      blue = metaColor.red * 0.67F)
  } else {
    metaColor.copy(
      red = minOf(metaColor.red * 1.33F, 1F),
      green = minOf(metaColor.green * 1.33F, 1F),
      blue = minOf(metaColor.red * 1.33F, 1F))
  },
  showStatus: Boolean = true,
  showEdited: Boolean = true,
  showTimestamp: Boolean,
  showViaProxy: Boolean,
  lineHeightColor: Color = metaColor,
) {
  // iOS draws the bubble footer in `caption2 mono` (PopopxType, 11pt): the timestamp is a metric, so the
  // Android bubble uses the same size and a monospaced face while the desktop tree keeps its 12sp row.
  val metaTimeSize = if (appPlatform.isAndroid) 11.sp else 12.sp
  val timeStyle = LocalTextStyle.current.merge(chatTextStyle(metaTimeSize, lineHeightColor)).copy(
    fontFamily = if (appPlatform.isAndroid) FontFamily.Monospace else FontFamily.Default
  )
  Row(Modifier.padding(start = 3.dp), verticalAlignment = Alignment.CenterVertically) {
    if (chatItem.isDeletedContent) {
      Text(
        chatItem.timestampText,
        color = metaColor,
        fontSize = metaTimeSize,
        modifier = Modifier.padding(start = 3.dp),
        style = timeStyle
      )
    } else {
      CIMetaText(
        chatItem.meta,
        timedMessagesTTL,
        encrypted = chatItem.encryptedFile,
        metaColor,
        paleMetaColor,
        timeStyle,
        showStatus = showStatus,
        showEdited = showEdited,
        showViaProxy = showViaProxy,
        showTimestamp = showTimestamp,
        signedFileVerified = chatItem.file?.loaded
      )
    }
  }
}

@Composable
// changing this function requires updating reserveSpaceForMeta
private fun CIMetaText(
  meta: CIMeta,
  chatTTL: Int?,
  encrypted: Boolean?,
  color: Color,
  paleColor: Color,
  timeStyle: TextStyle,
  showStatus: Boolean = true,
  showEdited: Boolean = true,
  showTimestamp: Boolean,
  showViaProxy: Boolean,
  signedFileVerified: Boolean?,
) {
  val showSignature = appPreferences.privacyShowSignature.state.value
  val showEncryption = appPreferences.privacyShowEncryption.state.value
  val bridgedIds = PopopxDirectMeshBridgeAck.state.collectAsState().value
  val relayedIds = PopopxBridgeRelaySource.state.collectAsState().value
  val reverseDeliveredIds = PopopxReverseMeshRuntime.shared.delivered.collectAsState().value
  val reverseDeliveryId = meta.itemSharedMsgId?.takeIf { it.isNotBlank() } ?: meta.msgUuid
  val bridged = popopxIsBridged(meta, bridgedIds)
  val relayed = popopxIsRelayed(meta, relayedIds)
  val crossReceipts = PopopxCrossTransportReceipts.tracker.state.collectAsState().value
  val crossStage = popopxCrossReceiptStage(meta, crossReceipts)
  val displayStatus = popopxEffectiveStatus(meta, relayed)
  if (showEdited && meta.itemEdited) {
    StatusIconText(painterResource(MR.images.ic_edit), color)
  }
  if (meta.disappearing) {
    StatusIconText(painterResource(MR.images.ic_timer), color)
    val ttl = meta.itemTimed?.ttl
    if (ttl != chatTTL) {
      Text(shortTimeText(ttl), color = color, fontSize = 12.sp, style = timeStyle)
    }
  } else if (meta.ttlNotStarted) {
    // Received and not opened yet: the countdown has not begun, so promising a duration here would
    // be a countdown that never runs. The words say when it will start instead.
    StatusIconText(painterResource(MR.images.ic_timer), color)
    Text(generalGetString(MR.strings.ttl_starts_on_open), color = color, fontSize = 12.sp, style = timeStyle)
  }
  if (showViaProxy && meta.sentViaProxy == true) {
    Spacer(Modifier.width(4.dp))
    AutoMirroredIcon(painterResource(MR.images.ic_arrow_forward), null, Modifier.height(17.dp), tint = MaterialTheme.colors.secondary)
  }
  if (showStatus) {
    Spacer(Modifier.width(4.dp))
    val statusIcon = displayStatus.statusIcon(MaterialTheme.colors.primary, color, paleColor)
    if (statusIcon != null) {
      val (icon, statusColor) = statusIcon
      if (displayStatus.isTallStatusIcon) {
        Icon(painterResource(icon), null, Modifier.height(17.dp), tint = statusColor)
      } else {
        StatusIconText(painterResource(icon), statusColor)
      }
    } else if (!meta.disappearing) {
      StatusIconText(painterResource(MR.images.ic_circle_filled), Color.Transparent)
    }
  }
  if (displayStatus is CIStatus.SndQueued) {
    Spacer(Modifier.width(4.dp))
    Text(
      stringResource(MR.strings.cabin_delivery_sending_offline),
      color = color,
      fontSize = if (appPlatform.isAndroid) 11.sp else 12.sp,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      style = timeStyle
    )
  }
  if (encrypted != null && showEncryption) {
    Spacer(Modifier.width(4.dp))
    StatusIconText(painterResource(if (encrypted) MR.images.ic_lock else MR.images.ic_lock_open_right), color)
  }
  if (showSignature && meta.msgVerified?.verified == true && signedFileVerified != false) {
    Spacer(Modifier.width(4.dp))
    StatusIconText(painterResource(MR.images.ic_verified), color)
  } else if (meta.msgVerified is MsgVerified.SigMissing) {
    Spacer(Modifier.width(4.dp))
    StatusIconText(painterResource(MR.images.ic_verified_missing), Color.Red)
  }
  if (bridged) {
    Spacer(Modifier.width(4.dp))
    Text(
      stringResource(MR.strings.cabin_delivery_bridged),
      color = color,
      fontSize = if (appPlatform.isAndroid) 11.sp else 12.sp,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      style = timeStyle
    )
  }
  if (reverseDeliveryId != null && reverseDeliveryId in reverseDeliveredIds) {
    Spacer(Modifier.width(4.dp))
    Text(
      stringResource(MR.strings.cabin_delivery_reverse_delivered),
      color = color,
      fontSize = if (appPlatform.isAndroid) 11.sp else 12.sp,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      style = timeStyle
    )
  }
  if (relayed) {
    Spacer(Modifier.width(4.dp))
    Text(
      stringResource(MR.strings.cabin_delivery_bridge_relayed),
      color = color,
      fontSize = if (appPlatform.isAndroid) 11.sp else 12.sp,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      style = timeStyle
    )
  }
  if (crossStage != null) {
    Spacer(Modifier.width(4.dp))
    Text(
      popopxCrossReceiptLabel(crossStage),
      color = color,
      fontSize = if (appPlatform.isAndroid) 11.sp else 12.sp,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      style = timeStyle
    )
  }

  if (showTimestamp) {
    Spacer(Modifier.width(4.dp))
    Text(
      meta.timestampText,
      color = color,
      fontSize = if (appPlatform.isAndroid) 11.sp else 12.sp,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      style = timeStyle
    )
  }
}

fun reserveSpaceForMeta(
  meta: CIMeta,
  chatTTL: Int?,
  encrypted: Boolean?,
  secondaryColor: Color,
  showStatus: Boolean = true,
  showEdited: Boolean = true,
  showViaProxy: Boolean = false,
  showTimestamp: Boolean,
  signedFileVerified: Boolean? = null
): String = buildString {
  reserveSpaceForMeta(meta, chatTTL, encrypted, secondaryColor, showStatus, showEdited, showViaProxy, showTimestamp, signedFileVerified, tallIconSpace = "", spaces = { append(it) }, text = { append(it) })
}

// the conditions in this function should match CIMetaText
private fun reserveSpaceForMeta(
  meta: CIMeta,
  chatTTL: Int?,
  encrypted: Boolean?,
  secondaryColor: Color,
  showStatus: Boolean,
  showEdited: Boolean,
  showViaProxy: Boolean,
  showTimestamp: Boolean,
  signedFileVerified: Boolean?,
  tallIconSpace: String,
  spaces: (String) -> Unit,
  text: (String) -> Unit
) {
  val showSignature = appPreferences.privacyShowSignature.state.value
  val showEncryption = appPreferences.privacyShowEncryption.state.value
  val iconSpace = " \u00A0\u00A0\u00A0"
  val whiteSpace = "\u00A0"
  val bridged = popopxIsBridged(meta)
  val relayed = popopxIsRelayed(meta)
  val crossStage = popopxCrossReceiptStage(meta)
  val displayStatus = popopxEffectiveStatus(meta, relayed)
  if (!showTimestamp) spaces(iconSpace)
  var space: String? = null

  fun appendSpace() {
    space?.let(spaces)
    space = null
  }

  if (showEdited && meta.itemEdited) {
    spaces(iconSpace)
  }
  if (meta.itemTimed != null) {
    spaces(iconSpace)
    val ttl = meta.itemTimed.ttl
    if (meta.ttlNotStarted) {
      text(generalGetString(MR.strings.ttl_starts_on_open))
    } else if (ttl != chatTTL) {
      text(shortTimeText(ttl))
    }
    space = whiteSpace
  }
  if (showViaProxy && meta.sentViaProxy == true) {
    appendSpace()
    spaces(iconSpace + tallIconSpace)
  }
  if (showStatus) {
    appendSpace()
    if (displayStatus.statusIcon(secondaryColor) != null) {
      spaces(if (displayStatus.isTallStatusIcon) iconSpace + tallIconSpace else iconSpace)
    } else if (!meta.disappearing) {
      spaces(iconSpace)
    }
    space = whiteSpace
  }
  if (displayStatus is CIStatus.SndQueued) {
    appendSpace()
    text(generalGetString(MR.strings.cabin_delivery_sending_offline))
    space = whiteSpace
  }

  if (encrypted != null && showEncryption) {
    appendSpace()
    spaces(iconSpace)
    space = whiteSpace
  }
  if ((showSignature && meta.msgVerified?.verified == true && signedFileVerified != false) || meta.msgVerified is MsgVerified.SigMissing) {
    appendSpace()
    spaces(iconSpace)
    space = whiteSpace
  }
  if (bridged) {
    appendSpace()
    text(generalGetString(MR.strings.cabin_delivery_bridged))
    space = whiteSpace
  }
  if (PopopxReverseMeshRuntime.shared.isAckDelivered(
    meta.itemSharedMsgId?.takeIf { it.isNotBlank() } ?: meta.msgUuid.orEmpty()
  )) {
    appendSpace()
    text(generalGetString(MR.strings.cabin_delivery_reverse_delivered))
    space = whiteSpace
  }
  if (relayed) {
    appendSpace()
    text(generalGetString(MR.strings.cabin_delivery_bridge_relayed))
    space = whiteSpace
  }
  if (crossStage != null) {
    appendSpace()
    text(popopxCrossReceiptReserveLabel(crossStage))
    space = whiteSpace
  }
  if (showTimestamp) {
    appendSpace()
    text(meta.timestampText)
  }
}

@Composable
fun metaReserveCopy(
  meta: CIMeta,
  chatTTL: Int?,
  encrypted: Boolean?,
  signedFileVerified: Boolean?,
  secondaryColor: Color,
  showStatus: Boolean = true,
  showEdited: Boolean = true,
  showViaProxy: Boolean,
  showTimestamp: Boolean,
  breakBefore: Boolean = false
): AnnotatedString =
  metaReserveCopy(
    meta, chatTTL, encrypted, signedFileVerified, secondaryColor, showStatus, showEdited, showViaProxy, showTimestamp,
    density = LocalDensity.current,
    bodyFontSize = MaterialTheme.typography.body1.fontSize,
    direction = LocalLayoutDirection.current,
    breakBefore = breakBefore
  )

fun metaReserveCopy(
  meta: CIMeta,
  chatTTL: Int?,
  encrypted: Boolean?,
  signedFileVerified: Boolean?,
  secondaryColor: Color,
  showStatus: Boolean,
  showEdited: Boolean,
  showViaProxy: Boolean,
  showTimestamp: Boolean,
  density: Density,
  bodyFontSize: TextUnit,
  direction: LayoutDirection,
  breakBefore: Boolean = false
): AnnotatedString {
  val spaceStyle = SpanStyle(fontSize = with(density) { bodyFontSize.value.dp.toSp() }, fontWeight = FontWeight.Normal)
  val textStyle = SpanStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal)
  return buildAnnotatedString {
    append((if (breakBefore) " " else "\u2060") + if (direction == LayoutDirection.Ltr) "\u200E" else "\u200F")
    reserveSpaceForMeta(
      meta, chatTTL, encrypted, secondaryColor, showStatus, showEdited, showViaProxy, showTimestamp, signedFileVerified, tallIconSpace = "\u00A0",
      spaces = { withStyle(spaceStyle) { append(it.replace(' ', '\u00A0')) } },
      text = { withStyle(textStyle) { append(it.replace(' ', '\u00A0')) } }
    )
  }
}

private val CIStatus.isTallStatusIcon: Boolean get() =
  this is CIStatus.SndSent || this is CIStatus.SndRcvd

internal fun popopxMessageKeys(meta: CIMeta): List<String> =
  listOfNotNull(meta.msgUuid, meta.itemSharedMsgId)
    .mapNotNull { it.trim().takeIf { value -> value.isNotEmpty() } }
    .distinct()

internal fun popopxIsBridged(
  meta: CIMeta,
  bridgedIds: Set<String> = PopopxDirectMeshBridgeAck.state.value,
): Boolean = popopxMessageKeys(meta).any { it in bridgedIds }

internal fun popopxIsRelayed(
  meta: CIMeta,
  relayedIds: Set<String> = PopopxBridgeRelaySource.state.value,
  ledger: PopopxMeshRelaySentLedger = PopopxMeshRelaySentLedger.shared,
): Boolean = popopxMessageKeys(meta).any { it in relayedIds || ledger.contains(it) }

internal fun popopxEffectiveStatus(meta: CIMeta, relayed: Boolean): CIStatus {
  val status = meta.itemStatus
  return if (relayed && (status is CIStatus.CISSndError || status is CIStatus.SndErrorAuth)) {
    CIStatus.SndSent(SndCIStatusProgress.Complete)
  } else {
    status
  }
}

internal fun popopxCrossReceiptStage(
  meta: CIMeta,
  receipts: Map<String, CrossTransportReceiptStage> = PopopxCrossTransportReceipts.tracker.snapshot(),
): CrossTransportReceiptStage? =
  popopxMessageKeys(meta)
    .mapNotNull { key -> receipts[CrossTransportReceiptTracker.normalizeKey(key)] }
    .maxByOrNull { it.progress }

@Composable
private fun popopxCrossReceiptLabel(stage: CrossTransportReceiptStage): String {
  val ble = stringResource(MR.strings.popopx_meshtastic_cross_stage_ble_forwarded)
  val lora = stringResource(MR.strings.popopx_meshtastic_cross_stage_lora_relayed)
  val delivered = stringResource(MR.strings.popopx_meshtastic_cross_stage_public_delivered)
  return when (stage) {
    CrossTransportReceiptStage.BLE_FORWARDED -> ble
    CrossTransportReceiptStage.LORA_RELAYED -> "$ble → $lora"
    CrossTransportReceiptStage.PUBLIC_DELIVERED -> "$ble → $lora → $delivered"
  }
}

private fun popopxCrossReceiptReserveLabel(stage: CrossTransportReceiptStage): String {
  val ble = generalGetString(MR.strings.popopx_meshtastic_cross_stage_ble_forwarded)
  val lora = generalGetString(MR.strings.popopx_meshtastic_cross_stage_lora_relayed)
  val delivered = generalGetString(MR.strings.popopx_meshtastic_cross_stage_public_delivered)
  return when (stage) {
    CrossTransportReceiptStage.BLE_FORWARDED -> ble
    CrossTransportReceiptStage.LORA_RELAYED -> "$ble → $lora"
    CrossTransportReceiptStage.PUBLIC_DELIVERED -> "$ble → $lora → $delivered"
  }
}

@Composable
private fun StatusIconText(icon: Painter, color: Color) {
  Icon(icon, null, Modifier.height(12.dp), tint = color)
}

@Preview
@Composable
fun PreviewCIMetaView() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectSnd(), previewDate, "hello"
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewUnread() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectSnd(), previewDate, "hello",
      status = CIStatus.RcvNew()
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewSendFailed() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectSnd(), previewDate, "hello",
      status = CIStatus.CISSndError(SndError.Other("CMD SYNTAX"))
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewSendNoAuth() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectSnd(), previewDate, "hello", status = CIStatus.SndErrorAuth()
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewSendSent() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectSnd(), previewDate, "hello", status = CIStatus.SndSent(SndCIStatusProgress.Complete)
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewEdited() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectSnd(), previewDate, "hello",
      itemEdited = true
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewEditedUnread() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectRcv(), previewDate, "hello",
      itemEdited = true,
      status= CIStatus.RcvNew()
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewEditedSent() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getSampleData(
      1, CIDirection.DirectSnd(), previewDate, "hello",
      itemEdited = true,
      status= CIStatus.SndSent(SndCIStatusProgress.Complete)
    ),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}

@Preview
@Composable
fun PreviewCIMetaViewDeletedContent() = BubblePreview {
  CIMetaView(
    chatItem = ChatItem.getDeletedContentSampleData(ts = previewDate),
    null,
    showViaProxy = false,
    showTimestamp = true
  )
}
