package chat.popopx.common.views.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import chat.popopx.common.platform.base64ToBitmap
import chat.popopx.common.platform.resizeImageToStrSize
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.theme.PopopxGreen
import chat.popopx.common.ui.theme.PopopxOnSuccess
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassButton
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassTopBar
import chat.popopx.common.views.helpers.formatBytes
import chat.popopx.common.views.helpers.getBitmapFromUri
import chat.popopx.common.views.helpers.getBitmapFromVideo
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch
import java.net.URI

/**
 * Full-screen pre-send media preview. Picked gallery/camera media always pass through here before
 * the composer preview and send queue are touched; edits produce fresh temp files owned by this
 * flow and are deleted on cancel, removal, replacement or once the send has queued its bytes.
 */
@Composable
fun PopopxMediaPreviewDialog(
  initialItems: List<PopopxStagedMedia>,
  onCancel: (List<PopopxStagedMedia>) -> Unit,
  onSend: (List<PopopxStagedMedia>) -> Unit,
  channelPublish: Boolean = false,
) {
  var items by remember(initialItems) { mutableStateOf(initialItems) }
  var multiSelect by remember { mutableStateOf(false) }
  var selectedIds by remember { mutableStateOf(setOf<String>()) }
  var editingItem by remember { mutableStateOf<PopopxStagedMedia?>(null) }
  var editorBusy by remember { mutableStateOf(false) }
  var sending by remember { mutableStateOf(false) }
  var playingId by remember { mutableStateOf<String?>(null) }
  var muted by remember { mutableStateOf(false) }
  val pagerState = rememberPagerState(initialPage = 0, initialPageOffsetFraction = 0f) { items.size }
  val scope = rememberCoroutineScope()

  LaunchedEffect(items.size) {
    if (items.isEmpty()) {
      onCancel(emptyList())
    } else if (pagerState.currentPage >= items.size) {
      pagerState.scrollToPage(items.lastIndex)
    }
  }
  LaunchedEffect(pagerState.currentPage) {
    playingId = null
  }

  fun cancelAll() {
    popopxCleanupStagedMedia(items)
    onCancel(items)
  }

  Dialog(
    onDismissRequest = {
      if (!editorBusy && !sending) {
        if (editingItem != null) editingItem = null else cancelAll()
      }
    },
    properties = popopxFullScreenPreviewDialogProperties(),
  ) {
    Box(
      Modifier
        .fillMaxSize()
        .background(Color(0xFF07070B))
        .statusBarsPadding()
        .navigationBarsPadding()
    ) {
      val editing = editingItem
      if (editing != null) {
        val index = items.indexOfFirst { it.id == editing.id }
        val onEdited: (PopopxStagedMedia) -> Unit = { updated ->
          if (index >= 0 && index < items.size) {
            items = items.toMutableList().also { list -> list[index] = updated }
          }
          editingItem = null
          editorBusy = false
        }
        val onEditorCancel: () -> Unit = {
          editingItem = null
          editorBusy = false
        }
        if (editing.currentKind == PopopxStagedMediaKind.VIDEO) {
          PopopxVideoEditor(
            item = editing,
            onCancel = onEditorCancel,
            onDone = onEdited,
            onBusyChange = { editorBusy = it },
            channelPublish = channelPublish,
          )
        } else {
          PopopxImageEditor(
            item = editing,
            onCancel = onEditorCancel,
            onDone = onEdited,
            onBusyChange = { editorBusy = it },
          )
        }
      } else {
        Column(Modifier.fillMaxSize()) {
          val currentPage = pagerState.currentPage.coerceIn(0, (items.size - 1).coerceAtLeast(0))
          val currentItem = items.getOrNull(currentPage)
          val actionItems = if (multiSelect) items.filter { it.id in selectedIds } else items
          val allFullImage = actionItems.isNotEmpty() && actionItems.all { it.fullImage }
          val estimateBytes = actionItems.sumOf { if (allFullImage && !it.isEdited) it.originalBytes else it.currentBytes }

          LiquidGlassTopBar(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 12.dp, vertical = 8.dp),
            darkOverride = true,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
          ) {
            PreviewIconButton(
              icon = MR.images.ic_arrow_back_ios_new,
              contentDescription = stringResource(MR.strings.media_preview_back),
              onClick = {
                if (multiSelect) {
                  multiSelect = false
                  selectedIds = emptySet()
                } else {
                  cancelAll()
                }
              },
            )
            Text(
              text = "${currentPage + 1}/${items.size.coerceAtLeast(1)}",
              color = Color.White,
              fontWeight = FontWeight.SemiBold,
              fontSize = 16.sp,
              textAlign = TextAlign.Center,
              modifier = Modifier.weight(1f),
            )
            if (multiSelect) {
              PreviewTextButton(
                text = stringResource(
                  if (items.isNotEmpty() && items.all { it.id in selectedIds }) MR.strings.media_preview_deselect_all
                  else MR.strings.media_preview_select_all
                ),
                onClick = {
                  selectedIds = if (items.isNotEmpty() && items.all { it.id in selectedIds }) emptySet()
                  else items.map { it.id }.toSet()
                },
              )
            } else {
              PreviewTextButton(
                text = stringResource(MR.strings.media_preview_multi_select),
                onClick = { multiSelect = true; selectedIds = setOfNotNull(currentItem?.id) },
              )
            }
          }

          Box(
            Modifier
              .weight(1f)
              .fillMaxWidth(),
          ) {
            HorizontalPager(
              state = pagerState,
              modifier = Modifier.fillMaxSize(),
            ) { page ->
              val item = items.getOrNull(page) ?: return@HorizontalPager
              if (item.currentKind == PopopxStagedMediaKind.VIDEO) {
                Box(
                  Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                  contentAlignment = Alignment.Center,
                ) {
                  val isPlaying = playingId == item.id
                  PopopxInlineVideoPreview(
                    uri = item.currentUri.toString(),
                    modifier = Modifier.fillMaxSize(),
                    isPlaying = isPlaying,
                    muted = muted,
                    seekToMs = null,
                    onDurationMs = {},
                    onPlaybackEnded = { if (playingId == item.id) playingId = null },
                    onPlaybackState = {},
                    onError = { if (playingId == item.id) playingId = null },
                  )
                  Box(
                    Modifier
                      .fillMaxSize()
                      .clickable {
                        playingId = if (playingId == item.id) null else item.id
                      }
                  )
                  if (!isPlaying) {
                    Box(
                      Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { playingId = item.id },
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
                  Box(
                    Modifier
                      .align(Alignment.BottomEnd)
                      .padding(16.dp)
                      .size(44.dp)
                      .clip(CircleShape)
                      .background(Color.Black.copy(alpha = 0.45f))
                      .clickable { muted = !muted },
                    contentAlignment = Alignment.Center,
                  ) {
                    Icon(
                      painterResource(if (muted) MR.images.ic_volume_off else MR.images.ic_volume_up),
                      contentDescription = stringResource(if (muted) MR.strings.media_preview_unmute else MR.strings.media_preview_mute),
                      tint = Color.White,
                      modifier = Modifier.size(22.dp),
                    )
                  }
                }
              } else {
                ZoomableImagePreview(
                  base64 = item.currentPreview,
                  modifier = Modifier.fillMaxSize(),
                )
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
              LazyRow(
                modifier = Modifier
                  .fillMaxWidth()
                  .height(74.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                  val selected = if (multiSelect) item.id in selectedIds else index == currentPage
                  val bitmap = remember(item.currentPreview) { base64ToBitmap(item.currentPreview) }
                  Box(
                    Modifier
                      .size(64.dp)
                      .clip(RoundedCornerShape(12.dp))
                      .background(Color.White.copy(alpha = 0.08f))
                      .then(
                        if (selected) Modifier.border(2.dp, PopopxGreen, RoundedCornerShape(12.dp))
                        else Modifier
                      )
                      .clickable {
                        if (multiSelect) {
                          selectedIds = if (item.id in selectedIds) selectedIds - item.id else selectedIds + item.id
                        } else {
                          scope.launch { pagerState.animateScrollToPage(index) }
                        }
                      },
                  ) {
                    Image(
                      bitmap = bitmap,
                      contentDescription = null,
                      contentScale = ContentScale.Crop,
                      modifier = Modifier.fillMaxSize(),
                    )
                    if (item.currentKind == PopopxStagedMediaKind.VIDEO) {
                      Icon(
                        painterResource(MR.images.ic_videocam_filled),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier
                          .align(Alignment.Center)
                          .size(22.dp),
                      )
                    }
                    if (item.isEdited || item.fullImage) {
                      Text(
                        text = stringResource(if (item.isEdited) MR.strings.media_preview_edited else MR.strings.media_preview_original),
                        color = Color.White,
                        fontSize = 9.sp,
                        maxLines = 1,
                        modifier = Modifier
                          .align(Alignment.BottomStart)
                          .background(Color.Black.copy(alpha = 0.6f))
                          .padding(horizontal = 4.dp, vertical = 1.dp),
                      )
                    }
                    if (multiSelect) {
                      Box(
                        Modifier
                          .align(Alignment.TopEnd)
                          .padding(4.dp)
                          .size(22.dp)
                          .clip(CircleShape)
                          .background(if (selected) PopopxGreen else Color.Black.copy(alpha = 0.45f))
                          .border(1.dp, Color.White, CircleShape),
                        contentAlignment = Alignment.Center,
                      ) {
                        if (selected) {
                          Icon(
                            painterResource(MR.images.ic_check),
                            contentDescription = null,
                            tint = PopopxOnSuccess,
                            modifier = Modifier.size(14.dp),
                          )
                        }
                      }
                    }
                  }
                }
              }

              if (multiSelect) {
                Row(
                  Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = stringResource(MR.strings.media_preview_selected_count, selectedIds.size),
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                  )
                  PreviewTextButton(
                    text = stringResource(MR.strings.media_preview_delete),
                    color = Color(0xFFFF5A5F),
                    enabled = selectedIds.isNotEmpty(),
                    onClick = {
                      val removed = items.filter { it.id in selectedIds }
                      popopxCleanupStagedMedia(removed)
                      items = items.filterNot { it.id in selectedIds }
                      selectedIds = emptySet()
                    },
                  )
                }
              }

              Row(
                Modifier
                  .fillMaxWidth()
                  .padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                LiquidGlassButton(
                  text = stringResource(MR.strings.media_preview_edit),
                  icon = MR.images.ic_edit,
                  onClick = { if (currentItem != null) editingItem = currentItem },
                  enabled = currentItem != null && !sending,
                  tint = Color.White.copy(alpha = 0.14f),
                  contentColor = Color.White,
                  darkOverride = true,
                  modifier = Modifier.width(100.dp),
                )
                Column(
                  modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = actionItems.isNotEmpty() && !sending) {
                      val targetIds = actionItems.map { it.id }.toSet()
                      val newValue = !allFullImage
                      items = items.map { if (it.id in targetIds) it.withFullImage(newValue) else it }
                    }
                    .padding(vertical = 4.dp),
                  horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                  Row(verticalAlignment = Alignment.CenterVertically) {
                    CheckboxMark(checked = allFullImage)
                    Spacer(Modifier.width(6.dp))
                    Text(
                      text = stringResource(MR.strings.media_preview_full_image),
                      color = Color.White,
                      fontSize = 14.sp,
                      fontWeight = FontWeight.Medium,
                    )
                  }
                  Text(
                    text = stringResource(MR.strings.media_preview_estimated_size, formatBytes(estimateBytes)),
                    color = Color.White.copy(alpha = 0.68f),
                    fontSize = 11.sp,
                  )
                }
                val sendLabel = if (multiSelect && actionItems.size > 1) {
                  "${stringResource(MR.strings.media_preview_send)} (${actionItems.size})"
                } else stringResource(MR.strings.media_preview_send)
                PopopxMediaAccentButton(
                  text = sendLabel,
                  onClick = {
                    if (sending) return@PopopxMediaAccentButton
                    val chosen = if (multiSelect) items.filter { it.id in selectedIds } else items
                    if (chosen.isEmpty()) return@PopopxMediaAccentButton
                    sending = true
                    val chosenIds = chosen.map { it.id }.toSet()
                    popopxCleanupStagedMedia(items.filterNot { it.id in chosenIds })
                    items = chosen
                    onSend(chosen)
                  },
                  enabled = actionItems.isNotEmpty() && !sending,
                  loading = sending,
                  loadingText = stringResource(MR.strings.media_preview_sending),
                  modifier = Modifier.width(100.dp),
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
internal fun PreviewIconButton(
  icon: ImageResource,
  contentDescription: String,
  onClick: () -> Unit,
) {
  Box(
    Modifier
      .size(44.dp)
      .clip(CircleShape)
      .clickable(onClick = onClick),
    contentAlignment = Alignment.Center,
  ) {
    Icon(
      painterResource(icon),
      contentDescription = contentDescription,
      tint = Color.White,
      modifier = Modifier.size(22.dp),
    )
  }
}

@Composable
internal fun PreviewTextButton(
  text: String,
  onClick: () -> Unit,
  color: Color = Color.White,
  enabled: Boolean = true,
) {
  Text(
    text = text,
    color = if (enabled) color else color.copy(alpha = 0.4f),
    fontSize = 14.sp,
    fontWeight = FontWeight.SemiBold,
    modifier = Modifier
      .clip(RoundedCornerShape(12.dp))
      .clickable(enabled = enabled, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 8.dp),
  )
}

@Composable
internal fun PopopxEditorChip(
  text: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  Box(
    modifier
      .heightIn(min = 38.dp)
      .clip(RoundedCornerShape(12.dp))
      .background(if (selected) PopopxGreen.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.08f))
      .border(
        1.dp,
        if (selected) PopopxGreen else Color.White.copy(alpha = 0.18f),
        RoundedCornerShape(12.dp),
      )
      .clickable(enabled = enabled, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 8.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = text,
      color = if (enabled) Color.White else Color.White.copy(alpha = 0.4f),
      fontSize = 13.sp,
      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
      maxLines = 1,
    )
  }
}

@Composable
internal fun CheckboxMark(checked: Boolean, tint: Color = PopopxGreen) {
  Box(
    Modifier
      .size(20.dp)
      .clip(RoundedCornerShape(6.dp))
      .background(if (checked) tint else Color.Transparent)
      .border(1.5.dp, if (checked) tint else Color.White.copy(alpha = 0.7f), RoundedCornerShape(6.dp)),
    contentAlignment = Alignment.Center,
  ) {
    if (checked) {
      Icon(
        painterResource(MR.images.ic_check),
        contentDescription = null,
        tint = PopopxOnSuccess,
        modifier = Modifier.size(14.dp),
      )
    }
  }
}

/** Solid green media primary action for the always-dark preview/editor chrome. */
@Composable
internal fun PopopxMediaAccentButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  loading: Boolean = false,
  loadingText: String? = null,
) {
  val shape = RoundedCornerShape(18.dp)
  val ink = PopopxOnSuccess.copy(alpha = if (enabled) 1f else 0.7f)
  PopopxPressable(
    onClick = onClick,
    enabled = enabled && !loading,
    modifier = modifier,
    haptic = true,
  ) {
    Surface(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.button),
      shape = shape,
      color = PopopxGreen.copy(alpha = if (enabled) 1f else 0.55f),
      border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = PopopxSize.button)
          .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (loading) {
          CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            color = ink,
            strokeWidth = 2.dp,
          )
          if (loadingText != null) {
            Spacer(Modifier.width(8.dp))
            Text(
              text = loadingText,
              style = PopopxTypeScale.headline,
              color = ink,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        } else {
          Text(
            text = text,
            style = PopopxTypeScale.headline,
            fontWeight = FontWeight.SemiBold,
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Composable
private fun ZoomableImagePreview(base64: String, modifier: Modifier = Modifier) {
  val bitmap = remember(base64) { base64ToBitmap(base64) }
  val scaleState = remember(base64) { mutableStateOf(1f) }
  val translateX = remember(base64) { mutableStateOf(0f) }
  val translateY = remember(base64) { mutableStateOf(0f) }
  var containerSize by remember { mutableStateOf(IntSize.Zero) }
  Box(
    modifier = modifier
      .background(Color.Black)
      .onSizeChanged { containerSize = it }
      .pointerInput(base64) {
        awaitEachGesture {
          awaitFirstDown(requireUnconsumed = false)
          var anyPressed = true
          while (anyPressed) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            val pressed = event.changes.filter { it.pressed }
            if (pressed.size >= 2) {
              val zoom = event.calculateZoom()
              val pan = event.calculatePan()
              val newScale = (scaleState.value * zoom).coerceIn(1f, 5f)
              scaleState.value = newScale
              if (newScale <= 1f) {
                translateX.value = 0f
                translateY.value = 0f
              } else {
                val maxX = containerSize.width * (newScale - 1f) / 2f
                val maxY = containerSize.height * (newScale - 1f) / 2f
                translateX.value = (translateX.value + pan.x).coerceIn(-maxX, maxX)
                translateY.value = (translateY.value + pan.y).coerceIn(-maxY, maxY)
              }
              event.changes.forEach { if (it.positionChanged()) it.consume() }
            } else if (pressed.size == 1 && scaleState.value > 1f) {
              val pan = event.calculatePan()
              val scale = scaleState.value
              val maxX = containerSize.width * (scale - 1f) / 2f
              val maxY = containerSize.height * (scale - 1f) / 2f
              translateX.value = (translateX.value + pan.x).coerceIn(-maxX, maxX)
              translateY.value = (translateY.value + pan.y).coerceIn(-maxY, maxY)
              event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
            anyPressed = event.changes.any { it.pressed }
          }
        }
      },
    contentAlignment = Alignment.Center,
  ) {
    Image(
      bitmap = bitmap,
      contentDescription = null,
      contentScale = ContentScale.Fit,
      modifier = Modifier
        .fillMaxSize()
        .graphicsLayer {
          scaleX = scaleState.value
          scaleY = scaleState.value
          translationX = translateX.value
          translationY = translateY.value
        },
    )
  }
}

internal fun popopxPreviewForEditedImage(uri: URI): String? {
  val bitmap = runCatching { getBitmapFromUri(uri, withAlertOnException = false) }.getOrNull() ?: return null
  return runCatching { resizeImageToStrSize(bitmap, maxDataSize = 14000) }.getOrNull()
}

internal suspend fun popopxPreviewForEditedVideo(uri: URI): Pair<String?, Long> {
  val result = runCatching {
    getBitmapFromVideo(uri, timestamp = 0L, random = false, withAlertOnException = false)
  }.getOrNull() ?: return null to 0L
  val preview = result.preview?.let { image ->
    runCatching { resizeImageToStrSize(image, maxDataSize = 14000) }.getOrNull()
  }
  return preview to (result.duration ?: 0L)
}
