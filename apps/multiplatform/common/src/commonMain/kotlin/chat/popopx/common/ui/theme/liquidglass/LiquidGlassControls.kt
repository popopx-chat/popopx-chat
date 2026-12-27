package chat.popopx.common.ui.theme.liquidglass

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.ui.components.PopopxBadge
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSnappySpring
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.ui.theme.popopxFiniteSpec
import chat.popopx.common.ui.theme.popopxReducedMotion
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import kotlin.math.roundToInt

/** Primary Liquid Glass action button: spring-inflating press, haptic commit and a loading lock. */
@Composable
fun LiquidGlassButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageResource? = null,
  enabled: Boolean = true,
  loading: Boolean = false,
  loadingText: String? = null,
  haptic: Boolean = true,
  material: LiquidGlassMaterial = LiquidGlassMaterial.Frosted,
  tint: Color? = null,
  contentColor: Color = PopopxOnBrand,
  darkOverride: Boolean? = null,
) {
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()
  val haptics = LocalHapticFeedback.current
  val reduced = popopxReducedMotion()
  val live = pressed && enabled && !loading && !reduced
  val scale by animateFloatAsState(
    targetValue = if (live) 1.035f else 1f,
    animationSpec = popopxFiniteSpec(reduced, PopopxSnappySpring),
    label = "liquid-glass-button-press",
  )
  LaunchedEffect(pressed, enabled, loading) {
    if (pressed && enabled && !loading && haptic) {
      haptics.performHapticFeedback(HapticFeedbackType.Confirm)
    }
  }
  val shape = remember { RoundedCornerShape(18.dp) }
  Box(
    modifier
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
        alpha = if (enabled) 1f else 0.55f
      }
      .clip(shape)
      .clickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        enabled = enabled && !loading,
        role = Role.Button,
        onClick = onClick,
      ),
    contentAlignment = Alignment.Center,
  ) {
    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth(),
      material = material,
      cornerRadius = 18.dp,
      tint = tint ?: PopopxBrand,
      darkOverride = darkOverride,
      contentPadding = PaddingValues(horizontal = 18.dp),
    ) {
      Row(
        Modifier
          .fillMaxWidth()
          .heightIn(min = PopopxSize.button)
          .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (loading) {
          CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            color = contentColor,
            strokeWidth = 2.dp,
          )
          if (loadingText != null) {
            Spacer(Modifier.width(8.dp))
            Text(loadingText, style = PopopxTypeScale.headline, color = contentColor, maxLines = 1)
          }
        } else {
          if (icon != null) {
            Icon(
              painterResource(icon),
              contentDescription = null,
              tint = contentColor,
              modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
          }
          Text(
            text,
            style = PopopxTypeScale.headline,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Immutable
data class LiquidGlassTabItem(
  val label: String,
  val icon: ImageResource,
  val badge: String? = null,
)

private val LiquidGlassLensDarkBrush = Brush.verticalGradient(
  0f to Color.White.copy(alpha = 0.46f),
  0.55f to Color.White.copy(alpha = 0.18f),
  1f to Color.White.copy(alpha = 0.10f),
)

/**
 * Floating capsule tab bar. The selected lens slides between slots on a spring and rubber-bands
 * past the edges while the user drags horizontally; releasing snaps to the nearest tab.
 */
@Composable
fun LiquidGlassTabBar(
  items: List<LiquidGlassTabItem>,
  selectedIndex: Int,
  onSelect: (Int) -> Unit,
  modifier: Modifier = Modifier,
  backdrop: LiquidGlassBackdrop? = null,
) {
  if (items.isEmpty()) return
  val lastIndex = items.lastIndex
  val safeSelected = selectedIndex.coerceIn(0, lastIndex)
  val haptics = LocalHapticFeedback.current
  val density = LocalDensity.current
  val currentOnSelect by rememberUpdatedState(onSelect)
  val currentSelected by rememberUpdatedState(safeSelected)
  var rowWidthPx by remember { mutableStateOf(0) }
  var dragPosition by remember { mutableStateOf<Float?>(null) }
  val slotWidthPx = if (rowWidthPx > 0) rowWidthPx.toFloat() / items.size else 0f
  val lensPosition by animateFloatAsState(
    targetValue = dragPosition ?: safeSelected.toFloat(),
    animationSpec = if (dragPosition != null) snap() else spring(dampingRatio = 0.68f, stiffness = 380f),
    label = "liquid-glass-tab-lens",
  )
  val overscroll = when {
    lensPosition < 0f -> -lensPosition
    lensPosition > lastIndex.toFloat() -> lensPosition - lastIndex.toFloat()
    else -> 0f
  }
  val stretch = 1f + (overscroll / 0.16f).coerceIn(0f, 1f) * 0.30f
  val lensOffsetX = when {
    lensPosition < 0f -> lensPosition * slotWidthPx - overscroll * slotWidthPx * 0.28f
    lensPosition > lastIndex.toFloat() -> lensPosition * slotWidthPx + overscroll * slotWidthPx * 0.28f
    else -> lensPosition * slotWidthPx
  }
  val highlightedIndex = dragPosition?.roundToInt()?.coerceIn(0, lastIndex) ?: safeSelected
  val dark = isInDarkTheme()
  val brand = PopopxBrand
  val lensBrush = if (dark) LiquidGlassLensDarkBrush else remember(brand) {
    Brush.verticalGradient(
      0f to brand.copy(alpha = 0.20f),
      0.55f to brand.copy(alpha = 0.11f),
      1f to Color.White.copy(alpha = 0.72f),
    )
  }
  val lensBorder = if (dark) Color.White.copy(alpha = 0.50f) else brand.copy(alpha = 0.32f)
  val lensWidth = with(density) { slotWidthPx.toDp() }
  Box(modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp)) {
    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth().height(66.dp),
      material = LiquidGlassMaterial.Frosted,
      cornerRadius = 32.dp,
      backdrop = backdrop,
      contentPadding = PaddingValues(6.dp),
    ) {
      if (rowWidthPx > 0 && slotWidthPx > 0f) {
        Box(
          Modifier
            .offset { IntOffset(lensOffsetX.roundToInt(), 0) }
            .width(lensWidth)
            .fillMaxHeight()
            .graphicsLayer {
              scaleX = stretch
              scaleY = 1f + (stretch - 1f) * 0.35f
            }
            .clip(RoundedCornerShape(26.dp))
            .background(lensBrush)
            .border(1.dp, lensBorder, RoundedCornerShape(26.dp)),
        )
      }
      Row(
        Modifier
          .fillMaxSize()
          .onSizeChanged { rowWidthPx = it.width }
          .selectableGroup()
          .pointerInput(items.size, rowWidthPx) {
            detectHorizontalDragGestures(
              onDragStart = { offset ->
                if (slotWidthPx > 0f) {
                  dragPosition = (offset.x / slotWidthPx).coerceIn(-0.16f, lastIndex + 0.16f)
                  haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                }
              },
              onHorizontalDrag = { change, dragAmount ->
                change.consume()
                if (slotWidthPx > 0f) {
                  val current = dragPosition ?: currentSelected.toFloat()
                  dragPosition = (current + dragAmount / slotWidthPx).coerceIn(-0.16f, lastIndex + 0.16f)
                }
              },
              onDragEnd = {
                val position = dragPosition
                if (position != null) {
                  val target = position.roundToInt().coerceIn(0, lastIndex)
                  dragPosition = null
                  if (target != currentSelected) {
                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                    currentOnSelect(target)
                  }
                }
              },
              onDragCancel = { dragPosition = null },
            )
          },
        verticalAlignment = Alignment.CenterVertically,
      ) {
        items.forEachIndexed { index, item ->
          LiquidGlassTabItemView(
            item = item,
            selected = index == highlightedIndex,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            onClick = {
              if (index != safeSelected) {
                haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
              }
              currentOnSelect(index)
            },
          )
        }
      }
    }
  }
}

@Composable
private fun LiquidGlassTabItemView(
  item: LiquidGlassTabItem,
  selected: Boolean,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  val tint = if (selected) PopopxBrand else PopopxLabelHint
  val interactionSource = remember { MutableInteractionSource() }
  Column(
    modifier
      .selectable(
        selected = selected,
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        role = Role.Tab,
        onClick = onClick,
      ),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Box(contentAlignment = Alignment.TopEnd) {
      Icon(
        painterResource(item.icon),
        contentDescription = null,
        modifier = Modifier.size(22.dp),
        tint = tint,
      )
      if (!item.badge.isNullOrEmpty()) {
        val offset = with(LocalDensity.current) { 4.sp.toDp() }
        PopopxBadge(item.badge, Modifier.offset(x = offset, y = -offset))
      }
    }
    Spacer(Modifier.height(2.dp))
    Text(
      item.label,
      style = PopopxTypeScale.micro,
      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
      color = tint,
      textAlign = TextAlign.Center,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
