package chat.popopx.common.ui.glass

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.popopxReducedMotion

/**
 * Glisse's press physics (`src/internal/press.ts`, `0kzh/glisse`): a pressed element grows by
 * [Grow] dp, driven by two springs -
 *
 *   press    stiffness 515, damping 27.3  (damping ratio 27.3 / 2*sqrt(515) ~= 0.60)
 *   release  stiffness 250, damping 11.8  (damping ratio 11.8 / 2*sqrt(250) ~= 0.37)
 *
 * The release ratio is deliberately under 1: the element settles back through a small squash,
 * which is the fabric-like flick Glisse is going for, not an overshoot to be smoothed away.
 */
object PopopxSpringPress {
  val Press = spring<Float>(dampingRatio = 0.60f, stiffness = 515f)
  val Release = spring<Float>(dampingRatio = 0.37f, stiffness = 250f)
  val Grow: Dp = 15.dp
  val GrowPointer: Dp = 6.dp
}

/**
 * Grows the composable under the pointer while [interactionSource] reports a press, using the
 * springs above. The growth is a graphicsLayer scale (`1 + grow / measured extent`), so it never
 * moves layout; the size is measured here to convert dp-of-growth into a per-axis scale.
 *
 * Reduced motion snaps the scale back to 1 - the press still highlights through the caller's
 * indication, it just does not move. Attach the modifier outside any clip so the grown edge is
 * not cut off.
 */
@Composable
fun Modifier.popopxSpringPress(
  interactionSource: MutableInteractionSource,
  grow: Dp = PopopxSpringPress.Grow,
): Modifier {
  val pressed by interactionSource.collectIsPressedAsState()
  val reduced = popopxReducedMotion()
  var size by remember { mutableStateOf(IntSize.Zero) }
  val growPx = with(LocalDensity.current) { grow.toPx() }
  val live = pressed && !reduced
  val targetX = if (live && size.width > 0) 1f + growPx / size.width else 1f
  val targetY = if (live && size.height > 0) 1f + growPx / size.height else 1f
  val spec = if (reduced) snap() else if (pressed) PopopxSpringPress.Press else PopopxSpringPress.Release
  val scaleX by animateFloatAsState(targetX, spec, label = "popopx-press-x")
  val scaleY by animateFloatAsState(targetY, spec, label = "popopx-press-y")
  return this
    .onSizeChanged { size = it }
    .graphicsLayer {
      this.scaleX = scaleX
      this.scaleY = scaleY
    }
}
