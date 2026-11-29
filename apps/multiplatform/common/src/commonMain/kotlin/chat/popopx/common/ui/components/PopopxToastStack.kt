package chat.popopx.common.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxTypeScale
import kotlinx.coroutines.delay

enum class PopopxToastTone { Info, Success, Warning }

data class PopopxToastMessage(
  val id: Long,
  val text: String,
  val tone: PopopxToastTone,
  val durationMillis: Long,
)

/** Holds at most two cards; a third arrival evicts the oldest instead of stacking up. */
class PopopxToastController {
  private var nextId = 0L
  var visible by mutableStateOf<List<PopopxToastMessage>>(emptyList())
    private set

  fun show(
    text: String,
    tone: PopopxToastTone = PopopxToastTone.Info,
    durationMillis: Long = 2600L,
  ) {
    val message = PopopxToastMessage(++nextId, text, tone, durationMillis)
    val next = visible + message
    visible = if (next.size > MAX_VISIBLE) next.takeLast(MAX_VISIBLE) else next
  }

  fun dismiss(id: Long) {
    visible = visible.filterNot { it.id == id }
  }

  fun interrupt() {
    visible = emptyList()
  }

  companion object {
    const val MAX_VISIBLE = 2
  }
}

val LocalPopopxToast = compositionLocalOf { PopopxToastController() }

/** Top overlay host. Mount once per screen root; cards are transient and never block the app. */
@Composable
fun PopopxToastHost(
  controller: PopopxToastController = LocalPopopxToast.current,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier
      .fillMaxWidth()
      .padding(horizontal = PopopxSpace.l),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    controller.visible.forEach { message ->
      key(message.id) {
        PopopxToastCard(message = message, onDismiss = { controller.dismiss(message.id) })
      }
    }
  }
}

@Composable
private fun PopopxToastCard(message: PopopxToastMessage, onDismiss: () -> Unit) {
  var appeared by remember { mutableStateOf(false) }
  var leaving by remember { mutableStateOf(false) }
  LaunchedEffect(message.id) {
    appeared = true
    delay(message.durationMillis)
    leaving = true
  }
  LaunchedEffect(leaving) {
    if (leaving) {
      delay(160)
      onDismiss()
    }
  }
  val accent = when (message.tone) {
    PopopxToastTone.Info -> PopopxBrand
    PopopxToastTone.Success -> PopopxSuccess
    PopopxToastTone.Warning -> PopopxDangerFill
  }
  AnimatedVisibility(
    visible = appeared && !leaving,
    enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { -it / 2 },
    exit = fadeOut(tween(150)) + slideOutVertically(tween(150)) { -it / 2 },
  ) {
    Surface(
      shape = RoundedCornerShape(PopopxRadiusChip),
      color = MaterialTheme.colors.surface,
      elevation = 6.dp,
      border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
      modifier = Modifier
        .widthIn(max = 420.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }
        .pointerInput(message.id) {
          var dy = 0f
          val threshold = 24.dp.toPx()
          detectVerticalDragGestures(
            onDragStart = { dy = 0f },
            onVerticalDrag = { change, dragAmount ->
              change.consume()
              dy += dragAmount
            },
            onDragEnd = { if (dy < -threshold) leaving = true },
            onDragCancel = { dy = 0f },
          )
        },
    ) {
      Row(
        Modifier.padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
        Spacer(Modifier.width(PopopxSpace.xs))
        Text(
          message.text,
          style = PopopxTypeScale.subheadline,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colors.onSurface,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}
