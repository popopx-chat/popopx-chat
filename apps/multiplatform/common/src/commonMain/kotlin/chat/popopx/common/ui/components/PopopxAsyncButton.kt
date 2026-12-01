package chat.popopx.common.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.MR
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The same ceiling as the iOS `PopopxAsyncActionGate`: a stalled request releases the UI. */
const val POPOPX_ASYNC_ACTION_TIMEOUT_MS = 15_000L

/**
 * The non-visual half of `PopopxAsyncButton`: one network action at a time, with a hard
 * release. Every exit path - return, thrown error, cancellation or the 15 s fallback -
 * runs `finish` in a `finally`, so a stalled request cannot strand the button. The guard
 * is synchronous at the tap (`begin()` before any coroutine starts), which is what stops
 * a double tap from launching two requests.
 */
class PopopxAsyncActionGuard(
  private val scope: CoroutineScope,
  private val timeoutMs: Long = POPOPX_ASYNC_ACTION_TIMEOUT_MS,
) {
  var isRunning by mutableStateOf(false)
    private set

  /** Takes the lock synchronously. False means another tap is already in flight. */
  fun begin(): Boolean {
    if (isRunning) return false
    isRunning = true
    return true
  }

  fun finish() {
    isRunning = false
  }

  /** Fire-and-forget form for composables: the tap takes the lock before launching. */
  fun launch(action: suspend () -> Unit) {
    if (!begin()) return
    scope.launch {
      try {
        withTimeoutOrNull(timeoutMs) { action() }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Throwable) {
        // A failed action releases the button; the screen owns its own error report.
      } finally {
        finish()
      }
    }
  }

  /** Suspending form for tests and callers that already own a coroutine. */
  suspend fun run(action: suspend () -> Unit) {
    if (!begin()) return
    try {
      withTimeoutOrNull(timeoutMs) { action() }
    } finally {
      finish()
    }
  }
}

@Composable
fun rememberAsyncActionGuard(): PopopxAsyncActionGuard {
  val scope = rememberCoroutineScope()
  return remember(scope) { PopopxAsyncActionGuard(scope) }
}

/**
 * A primary/secondary action that cannot be double-fired and shows its own wait.
 *
 * While running, the label is replaced in place by a 16dp spinner and the in-progress
 * phrase; the row keeps its size, so nothing under the finger jumps. Callers that draw
 * their own surface can keep using [rememberAsyncActionGuard] directly and read
 * `guard.isRunning` / call `guard.launch { }`.
 */
@Composable
fun PopopxAsyncButton(
  text: String,
  onClick: suspend () -> Unit,
  modifier: Modifier = Modifier,
  guard: PopopxAsyncActionGuard = rememberAsyncActionGuard(),
  enabled: Boolean = true,
  primary: Boolean = true,
  icon: ImageResource? = null,
  loadingText: String? = generalGetString(MR.strings.in_progress),
) {
  val running = guard.isRunning
  PopopxPressable(
    onClick = { guard.launch(onClick) },
    enabled = enabled && !running,
    modifier = modifier,
    haptic = true,
  ) {
    Surface(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.control),
      shape = RoundedCornerShape(PopopxRadiusControl),
      color = if (primary) PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled) else PopopxSurface,
      border = if (primary) null else BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
    ) {
      Row(
        Modifier
          .fillMaxWidth()
          .heightIn(min = PopopxSize.control)
          .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.s),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
      ) {
        val ink = if (primary) PopopxOnBrand else PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled)
        if (running) {
          CircularProgressIndicator(Modifier.size(16.dp), color = ink, strokeWidth = 2.dp)
          if (loadingText != null) {
            Text(
              loadingText,
              style = PopopxTypeScale.calloutSmall.copy(fontWeight = FontWeight.SemiBold),
              color = ink,
              maxLines = 1
            )
          }
        } else {
          if (icon != null) {
            Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconM), tint = ink)
          }
          Text(
            text,
            style = PopopxTypeScale.calloutSmall.copy(fontWeight = FontWeight.SemiBold),
            color = ink,
            maxLines = 1
          )
        }
      }
    }
  }
}
