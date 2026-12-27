package chat.popopx.common.views.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
expect fun PopopxInlineVideoPreview(
  uri: String,
  modifier: Modifier = Modifier,
  isPlaying: Boolean,
  muted: Boolean,
  seekToMs: Long?,
  onDurationMs: (Long) -> Unit,
  onPlaybackEnded: () -> Unit,
  onPlaybackState: (Boolean) -> Unit,
  onError: () -> Unit,
)
