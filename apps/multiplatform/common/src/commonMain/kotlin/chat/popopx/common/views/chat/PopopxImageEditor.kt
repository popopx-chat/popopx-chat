package chat.popopx.common.views.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.media.edit.*
import chat.popopx.common.platform.base64ToBitmap
import chat.popopx.common.ui.theme.PopopxGreen
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassTopBar
import chat.popopx.common.views.helpers.formatBytes
import chat.popopx.common.views.helpers.getFileSize
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class PopopxImageTool { DOODLE, TEXT, CROP, MOSAIC, REMOVE_AI }

private data class ImageEditorGeometry(
  val orientedWidth: Int,
  val orientedHeight: Int,
  val viewport: PopopxCropRect,
  val scale: Float,
  val viewLeft: Float,
  val viewTop: Float,
  val viewWidth: Float,
  val viewHeight: Float,
  val fullLeft: Float,
  val fullTop: Float,
  val fullWidth: Float,
  val fullHeight: Float,
) {
  fun screenFromNormalized(x: Float, y: Float): Offset = Offset(
    viewLeft + (x - viewport.left) * orientedWidth * scale,
    viewTop + (y - viewport.top) * orientedHeight * scale,
  )

  fun orientedFromScreen(position: Offset): PopopxEditPoint {
    val safeScale = scale.coerceAtLeast(0.0001f)
    return PopopxEditPoint(
      viewport.left + (position.x - viewLeft) / safeScale / orientedWidth.coerceAtLeast(1),
      viewport.top + (position.y - viewTop) / safeScale / orientedHeight.coerceAtLeast(1),
    )
  }

  fun clampToViewport(point: PopopxEditPoint): PopopxEditPoint = PopopxEditPoint(
    point.x.coerceIn(viewport.left, viewport.right),
    point.y.coerceIn(viewport.top, viewport.bottom),
  )
}

private fun computeImageGeometry(
  canvasSize: IntSize,
  baseWidth: Int,
  baseHeight: Int,
  turns: Int,
  viewport: PopopxCropRect,
): ImageEditorGeometry {
  val orientedWidth = if (turns % 2 == 0) baseWidth else baseHeight
  val orientedHeight = if (turns % 2 == 0) baseHeight else baseWidth
  if (canvasSize.width <= 0 || canvasSize.height <= 0 || orientedWidth <= 0 || orientedHeight <= 0) {
    return ImageEditorGeometry(
      orientedWidth = orientedWidth.coerceAtLeast(1),
      orientedHeight = orientedHeight.coerceAtLeast(1),
      viewport = viewport,
      scale = 0f,
      viewLeft = 0f,
      viewTop = 0f,
      viewWidth = 0f,
      viewHeight = 0f,
      fullLeft = 0f,
      fullTop = 0f,
      fullWidth = 0f,
      fullHeight = 0f,
    )
  }
  val safeViewport = viewport.normalized()
  val viewportPixelWidth = (safeViewport.width * orientedWidth).coerceAtLeast(1f)
  val viewportPixelHeight = (safeViewport.height * orientedHeight).coerceAtLeast(1f)
  val scale = min(canvasSize.width / viewportPixelWidth, canvasSize.height / viewportPixelHeight)
  val viewWidth = viewportPixelWidth * scale
  val viewHeight = viewportPixelHeight * scale
  val viewLeft = (canvasSize.width - viewWidth) / 2f
  val viewTop = (canvasSize.height - viewHeight) / 2f
  return ImageEditorGeometry(
    orientedWidth = orientedWidth,
    orientedHeight = orientedHeight,
    viewport = safeViewport,
    scale = scale,
    viewLeft = viewLeft,
    viewTop = viewTop,
    viewWidth = viewWidth,
    viewHeight = viewHeight,
    fullLeft = viewLeft - safeViewport.left * orientedWidth * scale,
    fullTop = viewTop - safeViewport.top * orientedHeight * scale,
    fullWidth = orientedWidth * scale,
    fullHeight = orientedHeight * scale,
  )
}

private fun normalizeDegrees(value: Float): Float = ((value % 360f) + 360f) % 360f

private fun buildSmoothPath(points: List<Offset>): Path {
  val path = Path()
  if (points.isEmpty()) return path
  path.moveTo(points[0].x, points[0].y)
  if (points.size == 2) {
    path.lineTo(points[1].x, points[1].y)
  } else if (points.size > 2) {
    var index = 1
    while (index < points.size - 1) {
      val control = points[index]
      val next = points[index + 1]
      val end = if (index == points.size - 2) next else Offset(
        (control.x + next.x) / 2f,
        (control.y + next.y) / 2f,
      )
      path.quadraticBezierTo(control.x, control.y, end.x, end.y)
      index += 1
    }
  }
  return path
}

private fun DrawScope.drawDoodlePreview(stroke: PopopxDoodleStroke, geometry: ImageEditorGeometry, shortEdge: Float) {
  if (stroke.points.isEmpty() || geometry.scale <= 0f) return
  val screenPoints = stroke.points.map { geometry.screenFromNormalized(it.x, it.y) }
  val strokeWidth = max(1f, stroke.width * shortEdge * geometry.scale)
  val color = Color(stroke.colorArgb)
  if (screenPoints.size == 1) {
    drawCircle(color, radius = strokeWidth / 2f, center = screenPoints[0])
    return
  }
  drawPath(
    path = buildSmoothPath(screenPoints),
    color = color,
    style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
  )
}

private fun DrawScope.drawMosaicPreview(stroke: PopopxMosaicStroke, geometry: ImageEditorGeometry, shortEdge: Float) {
  if (stroke.points.isEmpty() || geometry.scale <= 0f) return
  val radius = max(2f, stroke.size * shortEdge * geometry.scale / 2f)
  val flattened = PopopxEditGeometry.flattenStroke(stroke.points, stepsPerSegment = 8)
  val screenPoints = flattened.map { geometry.screenFromNormalized(it.x, it.y) }
  if (screenPoints.isEmpty()) return
  if (screenPoints.size == 1) {
    val center = screenPoints[0]
    drawCircle(
      if (stroke.mode == PopopxMosaicMode.BLUR) Color(0xFFBDBDBD).copy(alpha = 0.50f) else Color(0xFF8E8E8E).copy(alpha = 0.68f),
      radius = radius,
      center = center,
    )
    drawCircle(Color.White.copy(alpha = 0.18f), radius = radius * 0.5f, center = center)
    return
  }
  val path = Path().apply {
    moveTo(screenPoints[0].x, screenPoints[0].y)
    for (index in 1 until screenPoints.size) {
      lineTo(screenPoints[index].x, screenPoints[index].y)
    }
  }
  if (stroke.mode == PopopxMosaicMode.BLUR) {
    drawPath(path, Color(0xFFBDBDBD).copy(alpha = 0.32f), style = Stroke(width = radius * 2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawPath(path, Color(0xFFD6D6D6).copy(alpha = 0.24f), style = Stroke(width = radius * 1.25f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    return
  }
  val minX = screenPoints.minOf { it.x } - radius
  val maxX = screenPoints.maxOf { it.x } + radius
  val minY = screenPoints.minOf { it.y } - radius
  val maxY = screenPoints.maxOf { it.y } + radius
  val cell = max(3f, radius * 0.62f)
  clipPath(path) {
    var row = 0
    var y = floor(minY / cell) * cell
    while (y <= maxY) {
      var column = 0
      var x = floor(minX / cell) * cell
      while (x <= maxX) {
        val light = (row + column) % 2 == 0
        drawRect(
          color = if (light) Color(0xFFD8D8D8).copy(alpha = 0.74f) else Color(0xFF8D8D8D).copy(alpha = 0.74f),
          topLeft = Offset(x, y),
          size = Size(cell + 0.5f, cell + 0.5f),
        )
        column += 1
        x += cell
      }
      row += 1
      y += cell
    }
  }
}

private fun DrawScope.drawErasePreview(stroke: PopopxEraseStroke, geometry: ImageEditorGeometry, shortEdge: Float) {
  if (stroke.points.isEmpty() || geometry.scale <= 0f) return
  val radius = max(2f, stroke.size * shortEdge * geometry.scale / 2f)
  val flattened = PopopxEditGeometry.flattenStroke(stroke.points, stepsPerSegment = 8)
  val screenPoints = flattened.map { geometry.screenFromNormalized(it.x, it.y) }
  if (screenPoints.isEmpty()) return
  if (screenPoints.size == 1) {
    drawCircle(Color(0xFF64D2FF).copy(alpha = 0.34f), radius = radius, center = screenPoints[0])
    drawCircle(Color.White.copy(alpha = 0.22f), radius = radius * 0.55f, center = screenPoints[0])
    return
  }
  val path = Path().apply {
    moveTo(screenPoints[0].x, screenPoints[0].y)
    for (index in 1 until screenPoints.size) {
      lineTo(screenPoints[index].x, screenPoints[index].y)
    }
  }
  drawPath(
    path,
    Color(0xFF64D2FF).copy(alpha = 0.22f),
    style = Stroke(width = radius * 2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
  )
  drawPath(
    path,
    Color.White.copy(alpha = 0.16f),
    style = Stroke(width = radius * 0.9f, cap = StrokeCap.Round, join = StrokeJoin.Round),
  )
}

private fun DrawScope.drawCropPreview(crop: PopopxCropRect, geometry: ImageEditorGeometry) {
  if (geometry.scale <= 0f) return
  val safe = crop.normalized()
  val topLeft = geometry.screenFromNormalized(safe.left, safe.top)
  val bottomRight = geometry.screenFromNormalized(safe.right, safe.bottom)
  val left = topLeft.x.coerceIn(0f, size.width)
  val top = topLeft.y.coerceIn(0f, size.height)
  val right = bottomRight.x.coerceIn(0f, size.width)
  val bottom = bottomRight.y.coerceIn(0f, size.height)
  val dim = Color.Black.copy(alpha = 0.56f)
  if (top > 0f) drawRect(dim, topLeft = Offset(0f, 0f), size = Size(size.width, top))
  if (bottom < size.height) drawRect(dim, topLeft = Offset(0f, bottom), size = Size(size.width, size.height - bottom))
  if (left > 0f) drawRect(dim, topLeft = Offset(0f, top), size = Size(left, (bottom - top).coerceAtLeast(0f)))
  if (right < size.width) drawRect(dim, topLeft = Offset(right, top), size = Size(size.width - right, (bottom - top).coerceAtLeast(0f)))
  val rectWidth = (right - left).coerceAtLeast(0f)
  val rectHeight = (bottom - top).coerceAtLeast(0f)
  val borderColor = Color.White
  drawRect(borderColor, topLeft = Offset(left, top), size = Size(rectWidth, rectHeight), style = Stroke(width = 2.dp.toPx()))
  val gridColor = Color.White.copy(alpha = 0.34f)
  val gridStroke = 1.dp.toPx()
  for (index in 1..2) {
    val fx = left + rectWidth * index / 3f
    drawLine(gridColor, Offset(fx, top), Offset(fx, bottom), strokeWidth = gridStroke)
    val fy = top + rectHeight * index / 3f
    drawLine(gridColor, Offset(left, fy), Offset(right, fy), strokeWidth = gridStroke)
  }
  val handleRadius = 7.dp.toPx()
  listOf(Offset(left, top), Offset(right, top), Offset(left, bottom), Offset(right, bottom)).forEach { point ->
    drawCircle(PopopxGreen, radius = handleRadius, center = point)
    drawCircle(Color.White, radius = handleRadius, center = point, style = Stroke(width = 2.dp.toPx()))
  }
}

@Composable
fun PopopxImageEditor(
  item: PopopxStagedMedia,
  onCancel: () -> Unit,
  onDone: (PopopxStagedMedia) -> Unit,
  onBusyChange: (Boolean) -> Unit,
) {
  val baseBitmap = remember(item.originalPreview) { base64ToBitmap(item.originalPreview) }
  var plan by remember(item.id) { mutableStateOf(item.imagePlan ?: PopopxImageEditPlan()) }
  val history = remember(item.id) { mutableStateListOf<PopopxImageEditPlan>() }
  var activeTool by remember(item.id) { mutableStateOf(PopopxImageTool.DOODLE) }
  var selectedTextId by remember(item.id) { mutableStateOf<String?>(null) }
  var canvasSize by remember { mutableStateOf(IntSize.Zero) }
  var activePoints by remember { mutableStateOf<List<PopopxEditPoint>>(emptyList()) }
  var doodleColor by remember { mutableStateOf(0xFFFF3B30.toInt()) }
  var doodleWidth by remember { mutableStateOf(0.012f) }
  var mosaicMode by remember { mutableStateOf(PopopxMosaicMode.PIXELATE) }
  var mosaicSize by remember { mutableStateOf(0.10f) }
  var eraseSize by remember { mutableStateOf(0.10f) }
  var textFg by remember { mutableStateOf(0xFFFFFFFF.toInt()) }
  var textBg by remember { mutableStateOf<Int?>(0x99000000.toInt()) }
  var textDraft by remember { mutableStateOf("") }
  var showTextDialog by remember { mutableStateOf(false) }
  var fullImage by remember(item.id) { mutableStateOf(item.fullImage) }
  var exporting by remember { mutableStateOf(false) }
  var errorMessage by remember { mutableStateOf<String?>(null) }
  val scope = rememberCoroutineScope()
  val density = LocalDensity.current
  val exportFailedText = stringResource(MR.strings.media_edit_export_failed)
  val processingText = stringResource(MR.strings.media_preview_processing)
  val handleRadiusPx = with(density) { 32.dp.toPx() }

  val turns = PopopxEditGeometry.normalizeQuarterTurns(plan.rotationQuarterTurns)
  val baseWidth = baseBitmap.width
  val baseHeight = baseBitmap.height
  val orientedWidth = (if (turns % 2 == 0) baseWidth else baseHeight).coerceAtLeast(1)
  val orientedHeight = (if (turns % 2 == 0) baseHeight else baseWidth).coerceAtLeast(1)
  val geometryViewport = if (activeTool == PopopxImageTool.CROP) PopopxCropRect.FULL else plan.crop.normalized()
  val geometry = remember(canvasSize, baseWidth, baseHeight, turns, geometryViewport) {
    computeImageGeometry(canvasSize, baseWidth, baseHeight, turns, geometryViewport)
  }
  val cropShortEdge = max(
    1f,
    min(plan.crop.normalized().width * orientedWidth, plan.crop.normalized().height * orientedHeight),
  )

  fun pushPlan(next: PopopxImageEditPlan) {
    history.add(plan)
    plan = next
  }

  fun undo() {
    if (history.isEmpty()) return
    val previous = history.removeAt(history.lastIndex)
    plan = previous
    activePoints = emptyList()
    selectedTextId = selectedTextId?.takeIf { id -> previous.texts.any { it.id == id } }
  }

  fun applyRatio(ratio: PopopxCropRatio) {
    val current = plan.crop.normalized()
    val nextCrop = if (ratio.aspect == null) current else {
      val fillFraction = max(current.width, current.height).coerceIn(0.05f, 1f)
      PopopxEditGeometry.cropForRatio(
        imageWidth = orientedWidth,
        imageHeight = orientedHeight,
        ratio = ratio,
        centerX = current.centerX,
        centerY = current.centerY,
        fillFraction = fillFraction,
      )
    }
    pushPlan(plan.copy(cropRatio = ratio, crop = nextCrop))
  }

  fun finish() {
    if (exporting) return
    val normalizedPlan = plan.copy(
      rotationQuarterTurns = PopopxEditGeometry.normalizeQuarterTurns(plan.rotationQuarterTurns),
      crop = plan.crop.normalized(),
    )
    if (normalizedPlan.isEmpty) {
      onDone(item.withRevertedEdit().withFullImage(fullImage))
      return
    }
    exporting = true
    onBusyChange(true)
    errorMessage = null
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        val exported = runCatching {
          popopxExportEditedImage(item.originalUri, normalizedPlan, maxDimension = 2048)
        }.getOrNull() ?: return@withContext null
        val preview = popopxPreviewForEditedImage(exported)
        if (preview == null) {
          popopxDeleteMediaEditTemp(exported)
          return@withContext null
        }
        val bytes = runCatching { getFileSize(exported) }.getOrNull() ?: 0L
        Triple(exported, preview, bytes)
      }
      exporting = false
      onBusyChange(false)
      if (result == null) {
        errorMessage = exportFailedText
      } else {
        val updated = item
          .withEditedImage(result.first, result.second, result.third, normalizedPlan)
          .withFullImage(fullImage)
        onDone(updated)
      }
    }
  }

  val selectedText = plan.texts.firstOrNull { it.id == selectedTextId }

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

      Box(
        Modifier
          .weight(1f)
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = 4.dp)
      ) {
        val gestureModifier = Modifier
          .fillMaxSize()
          .onSizeChanged { canvasSize = it }
          .pointerInput(
            activeTool,
            geometry,
            plan.cropRatio,
            doodleColor,
            doodleWidth,
            mosaicMode,
            mosaicSize,
            handleRadiusPx,
          ) {
            if (baseWidth <= 0 || baseHeight <= 0) return@pointerInput
            if (activeTool == PopopxImageTool.CROP) {
              awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val startCrop = plan.crop.normalized()
                val startNormalized = geometry.orientedFromScreen(down.position).let {
                  PopopxEditPoint(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f))
                }
                val tl = geometry.screenFromNormalized(startCrop.left, startCrop.top)
                val tr = geometry.screenFromNormalized(startCrop.right, startCrop.top)
                val bl = geometry.screenFromNormalized(startCrop.left, startCrop.bottom)
                val br = geometry.screenFromNormalized(startCrop.right, startCrop.bottom)
                val corners = listOf(tl, tr, bl, br)
                val nearestCorner = corners.withIndex().minByOrNull { (_, point) -> (point - down.position).getDistanceSquared() }
                val dragMode = when {
                  nearestCorner != null && (nearestCorner.value - down.position).getDistance() <= handleRadiusPx -> nearestCorner.index
                  down.position.x in tl.x..br.x && down.position.y in tl.y..br.y -> 4
                  else -> 5
                }
                down.consume()
                var pressed = true
                while (pressed) {
                  val event = awaitPointerEvent()
                  val change = event.changes.firstOrNull { it.id == down.id }
                  if (change == null) {
                    pressed = false
                  } else if (!change.pressed) {
                    pressed = false
                  } else {
                    val pointer = geometry.orientedFromScreen(change.position).let {
                      PopopxEditPoint(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f))
                    }
                    val ratio = plan.cropRatio
                    val nextCrop = when (dragMode) {
                      4 -> {
                        val dx = pointer.x - startNormalized.x
                        val dy = pointer.y - startNormalized.y
                        val newLeft = (startCrop.left + dx).coerceIn(0f, (1f - startCrop.width).coerceAtLeast(0f))
                        val newTop = (startCrop.top + dy).coerceIn(0f, (1f - startCrop.height).coerceAtLeast(0f))
                        PopopxCropRect(newLeft, newTop, newLeft + startCrop.width, newTop + startCrop.height).normalized()
                      }
                      in 0..3, 5 -> {
                        val anchor = when {
                          dragMode == 0 -> PopopxEditPoint(startCrop.right, startCrop.bottom)
                          dragMode == 1 -> PopopxEditPoint(startCrop.left, startCrop.bottom)
                          dragMode == 2 -> PopopxEditPoint(startCrop.right, startCrop.top)
                          dragMode == 3 -> PopopxEditPoint(startCrop.left, startCrop.top)
                          else -> startNormalized
                        }
                        if (ratio.aspect == null) {
                          if (dragMode == 5) {
                            PopopxCropRect(
                              min(anchor.x, pointer.x),
                              min(anchor.y, pointer.y),
                              max(anchor.x, pointer.x),
                              max(anchor.y, pointer.y),
                            ).normalized()
                          } else {
                            val left = if (dragMode == 0 || dragMode == 2) pointer.x.elastMin(anchor.x) else anchor.x
                            val right = if (dragMode == 1 || dragMode == 3) pointer.x.elastMax(anchor.x) else anchor.x
                            val top = if (dragMode == 0 || dragMode == 1) pointer.y.elastMin(anchor.y) else anchor.y
                            val bottom = if (dragMode == 2 || dragMode == 3) pointer.y.elastMax(anchor.y) else anchor.y
                            PopopxCropRect(left, top, right, bottom).normalized()
                          }
                        } else {
                          val aspect = ratio.aspect ?: 1f
                          val normalizedRatio = aspect * orientedHeight.toFloat() / orientedWidth.toFloat()
                          val signX = if (pointer.x >= anchor.x) 1f else -1f
                          val signY = if (pointer.y >= anchor.y) 1f else -1f
                          var widthNorm = abs(pointer.x - anchor.x)
                          var heightNorm = abs(pointer.y - anchor.y)
                          if (widthNorm >= heightNorm * normalizedRatio) heightNorm = widthNorm / normalizedRatio else widthNorm = heightNorm * normalizedRatio
                          val maxWidth = if (signX > 0f) 1f - anchor.x else anchor.x
                          val maxHeight = if (signY > 0f) 1f - anchor.y else anchor.y
                          val fit = min(1f, min(maxWidth / widthNorm.coerceAtLeast(1e-4f), maxHeight / heightNorm.coerceAtLeast(1e-4f)))
                          widthNorm = (widthNorm * fit).coerceAtLeast(PopopxCropRect.MIN_EXTENT)
                          heightNorm = (widthNorm / normalizedRatio).coerceAtLeast(1e-4f)
                          val endX = (anchor.x + signX * widthNorm).coerceIn(0f, 1f)
                          val endY = (anchor.y + signY * heightNorm).coerceIn(0f, 1f)
                          PopopxCropRect(
                            min(anchor.x, endX),
                            min(anchor.y, endY),
                            max(anchor.x, endX),
                            max(anchor.y, endY),
                          ).normalized()
                        }
                      }
                      else -> startCrop
                    }
                    if (nextCrop != plan.crop) plan = plan.copy(crop = nextCrop)
                    change.consume()
                  }
                }
                val finalCrop = plan.crop.normalized()
                if (finalCrop != startCrop) {
                  history.add(plan.copy(crop = startCrop))
                }
              }
            } else if (activeTool == PopopxImageTool.DOODLE || activeTool == PopopxImageTool.MOSAIC || activeTool == PopopxImageTool.REMOVE_AI) {
              awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val startPoint = geometry.clampToViewport(geometry.orientedFromScreen(down.position))
                activePoints = listOf(startPoint)
                down.consume()
                var pressed = true
                while (pressed) {
                  val event = awaitPointerEvent()
                  val change = event.changes.firstOrNull { it.id == down.id }
                  if (change == null) {
                    pressed = false
                    activePoints = emptyList()
                  } else if (!change.pressed) {
                    pressed = false
                    val points = activePoints
                    if (points.isNotEmpty()) {
                      when (activeTool) {
                        PopopxImageTool.DOODLE -> pushPlan(plan.copy(doodles = plan.doodles + PopopxDoodleStroke(points, doodleColor, doodleWidth)))
                        PopopxImageTool.MOSAIC -> pushPlan(plan.copy(mosaics = plan.mosaics + PopopxMosaicStroke(points, mosaicMode, mosaicSize)))
                        PopopxImageTool.REMOVE_AI -> pushPlan(plan.copy(erasures = plan.erasures + PopopxEraseStroke(points, eraseSize)))
                        else -> Unit
                      }
                    }
                    activePoints = emptyList()
                  } else {
                    val point = geometry.clampToViewport(geometry.orientedFromScreen(change.position))
                    val last = activePoints.lastOrNull()
                    if (last == null || abs(last.x - point.x) > 0.0005f || abs(last.y - point.y) > 0.0005f) {
                      activePoints = activePoints + point
                    }
                    change.consume()
                  }
                }
              }
            }
          }

        Box(Modifier.fillMaxSize()) {
          Canvas(modifier = if (activeTool == PopopxImageTool.TEXT) Modifier.fillMaxSize().onSizeChanged { canvasSize = it } else gestureModifier) {
            drawRect(Color.Black)
            if (geometry.scale > 0f && baseWidth > 0 && baseHeight > 0) {
              val centerX = geometry.fullLeft + geometry.fullWidth / 2f
              val centerY = geometry.fullTop + geometry.fullHeight / 2f
              clipRect(
                left = geometry.viewLeft,
                top = geometry.viewTop,
                right = geometry.viewLeft + geometry.viewWidth,
                bottom = geometry.viewTop + geometry.viewHeight,
              ) {
                rotate(degrees = turns * 90f, pivot = Offset(centerX, centerY)) {
                  val dstWidth = (baseWidth * geometry.scale).roundToInt().coerceAtLeast(1)
                  val dstHeight = (baseHeight * geometry.scale).roundToInt().coerceAtLeast(1)
                  drawImage(
                    image = baseBitmap,
                    dstOffset = IntOffset(
                      (centerX - dstWidth / 2f).roundToInt(),
                      (centerY - dstHeight / 2f).roundToInt(),
                    ),
                    dstSize = IntSize(dstWidth, dstHeight),
                    filterQuality = FilterQuality.Medium,
                  )
                }
                plan.erasures.forEach { drawErasePreview(it, geometry, cropShortEdge) }
                if (activeTool == PopopxImageTool.REMOVE_AI && activePoints.isNotEmpty()) {
                  drawErasePreview(PopopxEraseStroke(activePoints, eraseSize), geometry, cropShortEdge)
                }
                plan.mosaics.forEach { drawMosaicPreview(it, geometry, cropShortEdge) }
                if (activeTool == PopopxImageTool.MOSAIC && activePoints.isNotEmpty()) {
                  drawMosaicPreview(PopopxMosaicStroke(activePoints, mosaicMode, mosaicSize), geometry, cropShortEdge)
                }
                plan.doodles.forEach { drawDoodlePreview(it, geometry, cropShortEdge) }
                if (activeTool == PopopxImageTool.DOODLE && activePoints.isNotEmpty()) {
                  drawDoodlePreview(PopopxDoodleStroke(activePoints, doodleColor, doodleWidth), geometry, cropShortEdge)
                }
              }
              if (activeTool == PopopxImageTool.CROP) {
                drawCropPreview(plan.crop.normalized(), geometry)
              }
            }
          }

          if (activeTool == PopopxImageTool.TEXT) {
            plan.texts.forEach { annotation ->
              val position = geometry.screenFromNormalized(annotation.x, annotation.y)
              val fontSizePx = annotation.textSize * annotation.scale * cropShortEdge * geometry.scale
              val fontSizeSp = max(9f, with(density) { fontSizePx.toSp().value }).sp
              var textBoxSize by remember(annotation.id) { mutableStateOf(IntSize.Zero) }
              val selected = selectedTextId == annotation.id
              val backgroundColor = annotation.backgroundArgb?.let { Color(it) } ?: Color.Transparent
              Box(
                modifier = Modifier
                  .offset {
                    IntOffset(
                      (position.x - textBoxSize.width / 2f).roundToInt(),
                      (position.y - textBoxSize.height / 2f).roundToInt(),
                    )
                  }
                  .onSizeChanged { textBoxSize = it }
                  .graphicsLayer { rotationZ = annotation.rotationDegrees }
                  .then(
                    if (selected) Modifier.border(1.5.dp, PopopxGreen, RoundedCornerShape(8.dp))
                    else Modifier
                  )
                  .background(
                    color = backgroundColor,
                    shape = RoundedCornerShape(6.dp),
                  )
                  .padding(horizontal = 8.dp, vertical = 4.dp)
                  .pointerInput(annotation.id, activeTool, geometry) {
                    awaitEachGesture {
                      val down = awaitFirstDown(requireUnconsumed = false)
                      selectedTextId = annotation.id
                      down.consume()
                      var started = false
                      var pressed = true
                      while (pressed) {
                        val event = awaitPointerEvent()
                        val pressedChanges = event.changes.filter { it.pressed }
                        if (pressedChanges.isEmpty()) {
                          pressed = false
                        } else {
                          val pan = event.calculatePan()
                          val zoom = event.calculateZoom()
                          val rotation = event.calculateRotation()
                          if (pan != Offset.Zero || zoom != 1f || rotation != 0f) {
                            if (!started) {
                              history.add(plan)
                              started = true
                            }
                            val currentPlan = plan
                            val dx = pan.x / (geometry.orientedWidth * geometry.scale).coerceAtLeast(1f)
                            val dy = pan.y / (geometry.orientedHeight * geometry.scale).coerceAtLeast(1f)
                            plan = currentPlan.copy(
                              texts = currentPlan.texts.map { text ->
                                if (text.id != annotation.id) text else text.copy(
                                  x = (text.x + dx).coerceIn(0f, 1f),
                                  y = (text.y + dy).coerceIn(0f, 1f),
                                  scale = (text.scale * zoom).coerceIn(0.1f, 8f),
                                  rotationDegrees = normalizeDegrees(text.rotationDegrees + rotation),
                                )
                              }
                            )
                          }
                          event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                      }
                    }
                  },
                contentAlignment = Alignment.Center,
              ) {
                Text(
                  text = annotation.text,
                  color = Color(annotation.foregroundArgb),
                  fontSize = fontSizeSp,
                  fontWeight = FontWeight.Bold,
                  textAlign = TextAlign.Center,
                )
              }
            }
          }
        }

        if (showTextDialog) {
          Box(
            Modifier
              .fillMaxSize()
              .background(Color.Black.copy(alpha = 0.72f))
              .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { showTextDialog = false },
              ),
            contentAlignment = Alignment.Center,
          ) {
            LiquidGlassSurface(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .clickable(
                  interactionSource = remember { MutableInteractionSource() },
                  indication = null,
                  onClick = { showTextDialog = true },
                ),
              cornerRadius = 24.dp,
              darkOverride = true,
              contentPadding = PaddingValues(16.dp),
            ) {
              Column(Modifier.fillMaxWidth()) {
                Text(
                  stringResource(MR.strings.media_edit_text_hint),
                  color = Color.White,
                  fontSize = 16.sp,
                  fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(10.dp))
                BasicTextField(
                  value = textDraft,
                  onValueChange = { textDraft = it },
                  textStyle = TextStyle(color = Color.White, fontSize = 18.sp),
                  cursorBrush = SolidColor(PopopxGreen),
                  modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .padding(12.dp),
                )
                Spacer(Modifier.height(12.dp))
                Row(
                  Modifier.fillMaxWidth(),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.End,
                ) {
                  PreviewTextButton(
                    text = stringResource(MR.strings.media_edit_cancel),
                    onClick = { showTextDialog = false },
                  )
                  Spacer(Modifier.width(8.dp))
                  PopopxMediaAccentButton(
                    text = stringResource(MR.strings.media_edit_text_add),
                    enabled = textDraft.isNotBlank(),
                    modifier = Modifier.width(100.dp),
                    onClick = {
                      val id = UUID.randomUUID().toString()
                      val center = plan.crop.normalized()
                      val annotation = PopopxTextAnnotation(
                        id = id,
                        text = textDraft.trim(),
                        x = center.centerX,
                        y = center.centerY,
                        foregroundArgb = textFg,
                        backgroundArgb = textBg,
                      )
                      pushPlan(plan.copy(texts = plan.texts + annotation))
                      selectedTextId = id
                      textDraft = ""
                      showTextDialog = false
                    },
                  )
                }
              }
            }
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
          if (activeTool == PopopxImageTool.DOODLE) {
            Row(
              Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              PopopxEditColorPalette.selectableColors.forEach { argb ->
                ColorDot(
                  argb = argb,
                  selected = doodleColor == argb,
                  onClick = { doodleColor = argb },
                )
              }
              Spacer(Modifier.width(4.dp))
              Text(
                stringResource(MR.strings.media_edit_brush_size),
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp,
              )
              listOf(0.006f, 0.012f, 0.022f).forEach { width ->
                BrushSizeDot(selected = doodleWidth == width, sizeFraction = width, onClick = { doodleWidth = width })
              }
            }
          } else if (activeTool == PopopxImageTool.MOSAIC) {
            Row(
              Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              PopopxEditorChip(
                text = stringResource(MR.strings.media_edit_mosaic_pixelate),
                selected = mosaicMode == PopopxMosaicMode.PIXELATE,
                onClick = { mosaicMode = PopopxMosaicMode.PIXELATE },
              )
              PopopxEditorChip(
                text = stringResource(MR.strings.media_edit_mosaic_blur),
                selected = mosaicMode == PopopxMosaicMode.BLUR,
                onClick = { mosaicMode = PopopxMosaicMode.BLUR },
              )
              Text(
                stringResource(MR.strings.media_edit_brush_size),
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp,
              )
              listOf(0.06f, 0.10f, 0.16f).forEach { size ->
                BrushSizeDot(selected = mosaicSize == size, sizeFraction = size, onClick = { mosaicSize = size })
              }
            }
          } else if (activeTool == PopopxImageTool.REMOVE_AI) {
            Row(
              Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                stringResource(MR.strings.media_edit_remove_ai_hint),
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp,
                maxLines = 1,
              )
              Spacer(Modifier.width(4.dp))
              Text(
                stringResource(MR.strings.media_edit_brush_size),
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp,
              )
              listOf(0.06f, 0.10f, 0.16f).forEach { size ->
                BrushSizeDot(selected = eraseSize == size, sizeFraction = size, onClick = { eraseSize = size })
              }
            }
          } else if (activeTool == PopopxImageTool.CROP) {
            Row(
              Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              PopopxCropRatio.values().forEach { ratio ->
                val label = when (ratio) {
                  PopopxCropRatio.FREE -> MR.strings.media_edit_crop_free
                  PopopxCropRatio.SQUARE -> MR.strings.media_edit_crop_square
                  PopopxCropRatio.FOUR_THREE -> MR.strings.media_edit_crop_4_3
                  PopopxCropRatio.SIXTEEN_NINE -> MR.strings.media_edit_crop_16_9
                }
                PopopxEditorChip(
                  text = stringResource(label),
                  selected = plan.cropRatio == ratio,
                  onClick = { applyRatio(ratio) },
                )
              }
              PopopxEditorChip(
                text = stringResource(MR.strings.media_edit_rotate),
                selected = false,
                onClick = {
                  pushPlan(plan.rotatedClockwise())
                  activePoints = emptyList()
                },
              )
            }
          } else {
            Column(Modifier.fillMaxWidth()) {
              Row(
                Modifier
                  .fillMaxWidth()
                  .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                PopopxEditorChip(
                  text = stringResource(MR.strings.media_edit_text_add),
                  selected = false,
                  onClick = { showTextDialog = true },
                )
                if (selectedText != null) {
                  PopopxEditorChip(
                    text = stringResource(MR.strings.media_preview_remove),
                    selected = false,
                    onClick = {
                      val id = selectedText.id
                      pushPlan(plan.copy(texts = plan.texts.filterNot { it.id == id }))
                      selectedTextId = null
                    },
                  )
                }
                Text(
                  stringResource(MR.strings.media_edit_text_foreground),
                  color = Color.White.copy(alpha = 0.7f),
                  fontSize = 12.sp,
                )
                PopopxEditColorPalette.selectableColors.forEach { argb ->
                  ColorDot(
                    argb = argb,
                    selected = (selectedText?.foregroundArgb ?: textFg) == argb,
                    onClick = {
                      if (selectedText != null) {
                        pushPlan(plan.copy(texts = plan.texts.map { if (it.id == selectedText.id) it.copy(foregroundArgb = argb) else it }))
                      } else {
                        textFg = argb
                      }
                    },
                  )
                }
              }
              Spacer(Modifier.height(6.dp))
              Row(
                Modifier
                  .fillMaxWidth()
                  .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                val backgroundEnabled = (selectedText?.backgroundArgb ?: textBg) != null
                Row(
                  Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                      if (selectedText != null) {
                        val nextBg = if (selectedText.backgroundArgb != null) null else PopopxEditColorPalette.backgroundColors.first()
                        pushPlan(plan.copy(texts = plan.texts.map { if (it.id == selectedText.id) it.copy(backgroundArgb = nextBg) else it }))
                      } else {
                        textBg = if (textBg != null) null else PopopxEditColorPalette.backgroundColors.first()
                      }
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  CheckboxMark(checked = backgroundEnabled)
                  Spacer(Modifier.width(6.dp))
                  Text(
                    stringResource(MR.strings.media_edit_text_background),
                    color = Color.White,
                    fontSize = 12.sp,
                  )
                }
                PopopxEditColorPalette.backgroundColors.forEach { argb ->
                  ColorDot(
                    argb = argb,
                    selected = (selectedText?.backgroundArgb ?: textBg) == argb,
                    onClick = {
                      if (selectedText != null) {
                        pushPlan(plan.copy(texts = plan.texts.map { if (it.id == selectedText.id) it.copy(backgroundArgb = argb) else it }))
                      } else {
                        textBg = argb
                      }
                    },
                  )
                }
              }
            }
          }

          Spacer(Modifier.height(8.dp))
          Row(
            Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            PopopxEditorChip(
              text = stringResource(MR.strings.media_edit_tool_doodle),
              selected = activeTool == PopopxImageTool.DOODLE,
              enabled = !exporting,
              onClick = { activeTool = PopopxImageTool.DOODLE },
            )
            PopopxEditorChip(
              text = stringResource(MR.strings.media_edit_tool_text),
              selected = activeTool == PopopxImageTool.TEXT,
              enabled = !exporting,
              onClick = { activeTool = PopopxImageTool.TEXT },
            )
            PopopxEditorChip(
              text = stringResource(MR.strings.media_edit_tool_crop),
              selected = activeTool == PopopxImageTool.CROP,
              enabled = !exporting,
              onClick = { activeTool = PopopxImageTool.CROP },
            )
            PopopxEditorChip(
              text = stringResource(MR.strings.media_edit_tool_mosaic),
              selected = activeTool == PopopxImageTool.MOSAIC,
              enabled = !exporting,
              onClick = { activeTool = PopopxImageTool.MOSAIC },
            )
            PopopxEditorChip(
              text = stringResource(MR.strings.media_edit_tool_remove_ai),
              selected = activeTool == PopopxImageTool.REMOVE_AI,
              enabled = !exporting,
              onClick = { activeTool = PopopxImageTool.REMOVE_AI },
            )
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
              enabled = !exporting,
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

private fun Float.elastMin(anchor: Float): Float = min(this.coerceAtMost(1f), anchor - PopopxCropRect.MIN_EXTENT).coerceAtLeast(0f)
private fun Float.elastMax(anchor: Float): Float = max(this.coerceAtLeast(0f), anchor + PopopxCropRect.MIN_EXTENT).coerceAtMost(1f)

private object PopopxEditColorPalette {
  val selectableColors = listOf(
    0xFFFFFFFF.toInt(),
    0xFF000000.toInt(),
    0xFFFF3B30.toInt(),
    0xFFFFCC00.toInt(),
    0xFF34C759.toInt(),
    0xFF0A84FF.toInt(),
    0xFFAF52DE.toInt(),
  )
  val backgroundColors = listOf(
    0x99000000.toInt(),
    0x99FFFFFF.toInt(),
    0x99FF3B30.toInt(),
    0x99FFCC00.toInt(),
    0x9934C759.toInt(),
    0x990A84FF.toInt(),
  )
}

@Composable
private fun ColorDot(argb: Int, selected: Boolean, onClick: () -> Unit) {
  Box(
    Modifier
      .size(28.dp)
      .clip(CircleShape)
      .background(Color(argb))
      .border(if (selected) 2.dp else 1.dp, if (selected) PopopxGreen else Color.White.copy(alpha = 0.45f), CircleShape)
      .clickable(onClick = onClick)
  )
}

@Composable
private fun BrushSizeDot(selected: Boolean, sizeFraction: Float, onClick: () -> Unit) {
  val dotSize = (8f + sizeFraction * 80f).dp.coerceAtMost(24.dp)
  Box(
    Modifier
      .size(32.dp)
      .clip(CircleShape)
      .border(if (selected) 2.dp else 1.dp, if (selected) PopopxGreen else Color.White.copy(alpha = 0.25f), CircleShape)
      .clickable(onClick = onClick),
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier
        .size(dotSize)
        .clip(CircleShape)
        .background(Color.White)
    )
  }
}
