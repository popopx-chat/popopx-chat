package chat.popopx.common.views.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
actual fun PopopxInlineVideoPreview(
  uri: String,
  modifier: Modifier,
  isPlaying: Boolean,
  muted: Boolean,
  seekToMs: Long?,
  onDurationMs: (Long) -> Unit,
  onPlaybackEnded: () -> Unit,
  onPlaybackState: (Boolean) -> Unit,
  onError: () -> Unit,
) {
  LaunchedEffect(uri) {
    onPlaybackState(false)
  }
  Box(modifier.background(Color.Black))
}
