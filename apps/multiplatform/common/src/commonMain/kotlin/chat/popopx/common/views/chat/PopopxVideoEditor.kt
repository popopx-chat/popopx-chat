package chat.popopx.common.views.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.media.edit.PopopxEditGeometry
import chat.popopx.common.media.edit.PopopxVideoEditPlan
import chat.popopx.common.media.edit.popopxDeleteMediaEditTemp
import chat.popopx.common.media.edit.popopxExportEditedVideo
import chat.popopx.common.media.edit.popopxPrepareChannelVideoForPublish
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.TextFieldDefaults
import chat.popopx.common.ui.theme.PopopxGreen
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassTopBar
import chat.popopx.common.views.helpers.formatBytes
import chat.popopx.common.views.helpers.getFileSize
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private data class PopopxEditedVideoResult(
  val uri: java.net.URI,
  val preview: String,
  val bytes: Long,
  val durationMs: Long,
)

private fun formatTrimTime(ms: Long): String {
  val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
  val minutes = totalSeconds / 60L
  val seconds = totalSeconds % 60L
  return "${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
}

@Composable
fun PopopxVideoEditor(
  item: PopopxStagedMedia,
  onCancel: () -> Unit,
  onDone: (PopopxStagedMedia) -> Unit,
  onBusyChange: (Boolean) -> Unit,
  channelPublish: Boolean = false,
) {
  var plan by remember(item.id) { mutableStateOf((item.videoPlan ?: PopopxVideoEditPlan()).normalized()) }
  val history = remember(item.id) { mutableStateListOf<PopopxVideoEditPlan>() }
  var durationMs by remember(item.id) { mutableStateOf(item.originalDurationMs) }
  var isPlaying by remember { mutableStateOf(false) }
  var seekToMs by remember { mutableStateOf<Long?>(null) }
  var fullImage by remember(item.id) { mutableStateOf(item.fullImage) }
  var looping by remember(item.id) { mutableStateOf(item.videoLooping) }
  var paidUnlock by remember(item.id) { mutableStateOf(item.videoRequiredPoints > 0) }
  var requiredPointsText by remember(item.id) { mutableStateOf(item.videoRequiredPoints.coerceAtLeast(0).toString()) }
  var qualityPreset by remember(item.id) { mutableStateOf(PopopxQualityPreset.fromWire(item.videoQualityPreset) ?: PopopxQualityPreset.default) }
  var exporting by remember { mutableStateOf(false) }
  var errorMessage by remember { mutableStateOf<String?>(null) }
  val scope = rememberCoroutineScope()
  val exportFailedText = stringResource(MR.strings.media_edit_export_failed)
  val processingText = stringResource(MR.strings.media_preview_processing)

  val resolvedDuration = if (durationMs > 0L) durationMs else item.originalDurationMs
  val turns = PopopxEditGeometry.normalizeQuarterTurns(plan.rotationQuarterTurns)

  fun pushPlan(next: PopopxVideoEditPlan) {
    history.add(plan)
    plan = next.normalized()
  }

  fun undo() {
    if (history.isEmpty()) return
    val previous = history.removeAt(history.lastIndex).normalized()
    plan = previous
  }

  fun togglePlay() {
    if (isPlaying) {
      isPlaying = false
      return
    }
    if (resolvedDuration > 0L) {
      val start = plan.trimStartMs(resolvedDuration)
      val end = plan.trimEndMs(resolvedDuration)
      val current = seekToMs
      if (current == null || current < start || current >= end) seekToMs = start
    }
    isPlaying = true
  }

  fun finish() {
    if (exporting) return
    val normalized = plan.normalized()
    val points = requiredPointsText.toIntOrNull()?.coerceIn(0, 100_000) ?: 0
    if (!channelPublish && normalized.isEmpty) {
      onDone(item.withRevertedEdit().withFullImage(fullImage))
      return
    }
    exporting = true
    onBusyChange(true)
    errorMessage = null
    isPlaying = false
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        val base = if (normalized.isEmpty) {
          null
        } else {
          runCatching { popopxExportEditedVideo(item.originalUri, normalized, resolvedDuration) }.getOrNull()
            ?: return@withContext null
        }
        val sourceUri = (base ?: item.originalUri)
        var exported = base
        if (channelPublish) {
          val prepared = runCatching {
            popopxPrepareChannelVideoForPublish(sourceUri, qualityPreset, preferHevc = false)
          }.getOrNull()
          if (prepared != null) {
            if (base != null && prepared.toURI() != base) popopxDeleteMediaEditTemp(base)
            exported = prepared.toURI()
          } else if (base == null) {
            return@withContext null
          }
        }
        val finalUri = exported ?: return@withContext null
        val previewAndDuration = runCatching { popopxPreviewForEditedVideo(finalUri) }.getOrNull()
        val preview = previewAndDuration?.first
        val probedDuration = previewAndDuration?.second ?: 0L
        val bytes = runCatching { getFileSize(finalUri) }.getOrNull() ?: 0L
        if (bytes <= 0L) {
          popopxDeleteMediaEditTemp(finalUri)
          return@withContext null
        }
        PopopxEditedVideoResult(
          uri = finalUri,
          preview = preview ?: item.originalPreview,
          bytes = bytes,
          durationMs = probedDuration.takeIf { it > 0L } ?: normalized.trimDurationMs(resolvedDuration),
        )
      }
      exporting = false
      onBusyChange(false)
      if (result == null) {
        errorMessage = exportFailedText
      } else {
        var updated = if (normalized.isEmpty) {
          item.withRevertedEdit().withEditedVideo(result.uri, result.preview, result.bytes, result.durationMs, PopopxVideoEditPlan())
        } else {
          item.withEditedVideo(result.uri, result.preview, result.bytes, result.durationMs, normalized)
        }
        updated = updated.withFullImage(fullImage).withVideoPublishSettings(
          looping = looping,
          requiredPoints = if (paidUnlock) points.coerceAtLeast(1) else 0,
          qualityPreset = qualityPreset.wireValue,
        )
        onDone(updated)
      }
    }
  }

  Box(
    Modifier
      .fillMaxSize()
      .background(Color(0xFF07070B))
  ) {
    Column(Modifier.fillMaxSize()) {
      LiquidGlassTopBar(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 12.dp, vertical = 8.dp),
        darkOverride = true,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
      ) {
        PreviewTextButton(
          text = stringResource(MR.strings.media_edit_cancel),
          enabled = !exporting,
          onClick = { if (!exporting) onCancel() },
        )
        Spacer(Modifier.weight(1f))
        PreviewTextButton(
          text = stringResource(MR.strings.media_edit_undo),
          color = Color.White,
          enabled = history.isNotEmpty() && !exporting,
          onClick = { undo() },
        )
      }

      BoxWithConstraints(
        Modifier
          .weight(1f)
          .fillMaxWidth()
          .background(Color.Black),
        contentAlignment = Alignment.Center,
      ) {
        val rotatedPreviewModifier = if (turns % 2 == 0) {
          Modifier.fillMaxSize()
        } else {
          Modifier.size(width = maxHeight, height = maxWidth)
        }
        PopopxInlineVideoPreview(
          uri = item.originalUri.toString(),
          modifier = rotatedPreviewModifier
            .graphicsLayer { rotationZ = turns * 90f },
          isPlaying = isPlaying,
          muted = plan.muted,
          seekToMs = seekToMs,
          onDurationMs = { reported ->
            if (reported > 0L && (durationMs <= 0L || !item.isEdited)) durationMs = reported
          },
          onPlaybackEnded = { isPlaying = false },
          onPlaybackState = { playing -> isPlaying = playing },
          onError = { isPlaying = false },
        )
        Box(
          Modifier
            .fillMaxSize()
            .clickable(enabled = !exporting) { togglePlay() }
        )
        if (!isPlaying && !exporting) {
          Box(
            Modifier
              .size(64.dp)
              .clip(CircleShape)
              .background(Color.Black.copy(alpha = 0.45f))
              .clickable { togglePlay() },
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              painterResource(MR.images.ic_play_arrow_filled),
              contentDescription = stringResource(MR.strings.media_preview_play),
              tint = Color.White,
              modifier = Modifier.size(32.dp),
            )
          }
        }
        if (exporting) {
          Box(
            Modifier
              .fillMaxSize()
              .background(Color.Black.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center,
          ) {
            LiquidGlassSurface(
              cornerRadius = 20.dp,
              darkOverride = true,
              contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            ) {
              Text(processingText, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
          }
        }
      }

      LiquidGlassSurface(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 12.dp, vertical = 8.dp),
        cornerRadius = 24.dp,
        darkOverride = true,
        contentPadding = PaddingValues(12.dp),
      ) {
        Column(Modifier.fillMaxWidth()) {
          Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = stringResource(
                MR.strings.media_edit_video_trim_start,
                formatTrimTime(plan.trimStartMs(resolvedDuration)),
              ),
              color = Color.White.copy(alpha = 0.82f),
              fontSize = 12.sp,
            )
            Text(
              text = stringResource(MR.strings.media_edit_video_trim),
              color = Color.White.copy(alpha = 0.6f),
              fontSize = 12.sp,
            )
            Text(
              text = stringResource(
                MR.strings.media_edit_video_trim_end,
                formatTrimTime(plan.trimEndMs(resolvedDuration)),
              ),
              color = Color.White.copy(alpha = 0.82f),
              fontSize = 12.sp,
            )
          }
          Spacer(Modifier.height(4.dp))
          var sliderSize by remember { mutableStateOf(IntSize.Zero) }
          Canvas(
            Modifier
              .fillMaxWidth()
              .height(52.dp)
              .onSizeChanged { sliderSize = it }
              .pointerInput(Unit) {
                awaitEachGesture {
                  val down = awaitFirstDown(requireUnconsumed = false)
                  if (sliderSize.width <= 0) return@awaitEachGesture
                  val inset = 14.dp.toPx()
                  val trackLeft = inset
                  val trackRight = (sliderSize.width - inset).coerceAtLeast(trackLeft + 1f)
                  val trackWidth = (trackRight - trackLeft).coerceAtLeast(1f)
                  val startX = trackLeft + plan.normalized().trimStartFraction * trackWidth
                  val endX = trackLeft + plan.normalized().trimEndFraction * trackWidth
                  val draggingStart = abs(down.position.x - startX) <= abs(down.position.x - endX)
                  val before = plan
                  down.consume()
                  var pressed = true
                  while (pressed) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || !change.pressed) {
                      pressed = false
                    } else {
                      val fraction = ((change.position.x - trackLeft) / trackWidth).coerceIn(0f, 1f)
                      val current = plan.normalized()
                      val currentDuration = if (durationMs > 0L) durationMs else item.originalDurationMs
                      val minFraction = PopopxVideoEditPlan.minimumTrimFraction(currentDuration)
                      if (draggingStart) {
                        val newStart = fraction.coerceIn(0f, (current.trimEndFraction - minFraction).coerceAtLeast(0f))
                        if (newStart != current.trimStartFraction) {
                          plan = current.copy(trimStartFraction = newStart).normalizedForDuration(currentDuration)
                          seekToMs = plan.trimStartMs(currentDuration)
                        }
                      } else {
                        val newEnd = fraction.coerceIn(
                          (current.trimStartFraction + minFraction).coerceAtMost(1f),
                          1f,
                        )
                        if (newEnd != current.trimEndFraction) {
                          plan = current.copy(trimEndFraction = newEnd).normalizedForDuration(currentDuration)
                          seekToMs = plan.trimEndMs(currentDuration)
                        }
                      }
                      change.consume()
                    }
                  }
                  if (plan.normalized() != before.normalized()) {
                    history.add(before.normalized())
                  }
                }
              }
          ) {
            val inset = 14.dp.toPx()
            val trackLeft = inset
            val trackRight = (size.width - inset).coerceAtLeast(trackLeft + 1f)
            val trackWidth = (trackRight - trackLeft).coerceAtLeast(1f)
            val centerY = size.height / 2f
            val trackHeight = 6.dp.toPx()
            val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)
            drawRoundRect(
              color = Color.White.copy(alpha = 0.24f),
              topLeft = Offset(trackLeft, centerY - trackHeight / 2f),
              size = Size(trackWidth, trackHeight),
              cornerRadius = corner,
            )
            val startX = trackLeft + plan.trimStartFraction.coerceIn(0f, 1f) * trackWidth
            val endX = trackLeft + plan.trimEndFraction.coerceIn(0f, 1f) * trackWidth
            drawRoundRect(
              color = PopopxGreen,
              topLeft = Offset(startX, centerY - trackHeight / 2f),
              size = Size((endX - startX).coerceAtLeast(0f), trackHeight),
              cornerRadius = corner,
            )
            val handleWidth = 6.dp.toPx()
            val handleHeight = 34.dp.toPx()
            listOf(startX, endX).forEach { handleX ->
              drawRoundRect(
                color = Color.White,
                topLeft = Offset(handleX - handleWidth / 2f, centerY - handleHeight / 2f),
                size = Size(handleWidth, handleHeight),
                cornerRadius = CornerRadius(handleWidth / 2f, handleWidth / 2f),
              )
              drawRoundRect(
                color = PopopxGreen,
                topLeft = Offset(handleX - handleWidth / 2f, centerY - handleHeight / 2f),
                size = Size(handleWidth, handleHeight),
                cornerRadius = CornerRadius(handleWidth / 2f, handleWidth / 2f),
                style = Stroke(width = 1.5.dp.toPx()),
              )
            }
          }

          Spacer(Modifier.height(6.dp))
          Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            PopopxEditorChip(
              text = stringResource(MR.strings.media_edit_rotate),
              selected = turns != 0,
              enabled = !exporting,
              onClick = {
                pushPlan(plan.copy(rotationQuarterTurns = PopopxEditGeometry.normalizeQuarterTurns(turns + 1)))
                seekToMs = plan.trimStartMs(resolvedDuration)
              },
            )
            PopopxEditorChip(
              text = stringResource(if (plan.muted) MR.strings.media_preview_unmute else MR.strings.media_preview_mute),
              selected = plan.muted,
              enabled = !exporting,
              onClick = { pushPlan(plan.copy(muted = !plan.muted)) },
            )
            Spacer(Modifier.weight(1f))
            Text(
              text = formatTrimTime(plan.trimDurationMs(resolvedDuration)),
              color = Color.White.copy(alpha = 0.82f),
              fontSize = 13.sp,
              fontWeight = FontWeight.Medium,
            )
          }

          if (channelPublish) {
            Spacer(Modifier.height(8.dp))
            Text(
              stringResource(MR.strings.popopx_channel_publish_quality_title),
              color = Color.White.copy(alpha = 0.82f),
              fontSize = 12.sp,
            )
            Spacer(Modifier.height(4.dp))
            Row(
              Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              PopopxQualityPreset.entries.forEach { preset ->
                PopopxEditorChip(
                  text = when (preset) {
                    PopopxQualityPreset.SMOOTH_480P -> stringResource(MR.strings.popopx_live_quality_smooth)
                    PopopxQualityPreset.HD_720P -> stringResource(MR.strings.popopx_live_quality_hd)
                    PopopxQualityPreset.ULTRA_1080P -> stringResource(MR.strings.popopx_live_quality_ultra)
                  },
                  selected = qualityPreset == preset,
                  enabled = !exporting,
                  onClick = { qualityPreset = preset },
                )
              }
            }
            Spacer(Modifier.height(6.dp))
            Row(
              Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Row(
                Modifier
                  .weight(1f)
                  .clip(RoundedCornerShape(12.dp))
                  .clickable(enabled = !exporting) { looping = !looping }
                  .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                CheckboxMark(checked = looping)
                Spacer(Modifier.width(6.dp))
                Text(
                  stringResource(MR.strings.popopx_channel_loop_playback),
                  color = Color.White,
                  fontSize = 13.sp,
                  fontWeight = FontWeight.Medium,
                )
              }
              Row(
                Modifier
                  .clip(RoundedCornerShape(12.dp))
                  .clickable(enabled = !exporting) { paidUnlock = !paidUnlock }
                  .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                CheckboxMark(checked = paidUnlock)
                Spacer(Modifier.width(6.dp))
                Text(
                  stringResource(MR.strings.popopx_channel_paid_unlock),
                  color = Color.White,
                  fontSize = 13.sp,
                  fontWeight = FontWeight.Medium,
                )
              }
            }
            if (paidUnlock) {
              Spacer(Modifier.height(4.dp))
              OutlinedTextField(
                value = requiredPointsText,
                onValueChange = { value -> requiredPointsText = value.filter { it.isDigit() }.take(6) },
                enabled = !exporting,
                singleLine = true,
                label = { Text(stringResource(MR.strings.popopx_channel_required_points), color = Color.White.copy(alpha = 0.65f)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = TextFieldDefaults.outlinedTextFieldColors(
                  textColor = Color.White,
                  cursorColor = PopopxGreen,
                  focusedBorderColor = PopopxGreen,
                  unfocusedBorderColor = Color.White.copy(alpha = 0.3f),
                ),
                modifier = Modifier.fillMaxWidth(),
              )
            }
          }

          Spacer(Modifier.height(8.dp))
          Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              Modifier
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = !exporting) { fullImage = !fullImage }
                .padding(vertical = 4.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              CheckboxMark(checked = fullImage)
              Spacer(Modifier.width(6.dp))
              Column {
                Text(
                  stringResource(MR.strings.media_preview_full_image),
                  color = Color.White,
                  fontSize = 14.sp,
                  fontWeight = FontWeight.Medium,
                )
                Text(
                  stringResource(MR.strings.media_preview_estimated_size, formatBytes(if (item.isEdited) item.currentBytes else item.originalBytes)),
                  color = Color.White.copy(alpha = 0.68f),
                  fontSize = 11.sp,
                )
              }
            }
            PopopxMediaAccentButton(
              text = stringResource(MR.strings.media_edit_done),
              onClick = { finish() },
              enabled = !exporting && !(channelPublish && paidUnlock && (requiredPointsText.toIntOrNull() ?: 0) <= 0),
              loading = exporting,
              loadingText = processingText,
              modifier = Modifier.width(100.dp),
            )
          }
        }
      }
    }

    if (errorMessage != null) {
      Box(
        Modifier
          .fillMaxSize()
          .background(Color.Black.copy(alpha = 0.7f)),
        contentAlignment = Alignment.Center,
      ) {
        LiquidGlassSurface(
          modifier = Modifier.padding(horizontal = 28.dp),
          cornerRadius = 22.dp,
          darkOverride = true,
          contentPadding = PaddingValues(20.dp),
        ) {
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
              errorMessage ?: "",
              color = Color.White,
              fontSize = 15.sp,
              textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(14.dp))
            PopopxMediaAccentButton(
              text = stringResource(MR.strings.ok),
              modifier = Modifier.width(100.dp),
              onClick = { errorMessage = null },
            )
          }
        }
      }
    }
  }
}
