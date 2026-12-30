package chat.popopx.common.live

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Viewer-side surface for decrypted 2-second PXL1 segments. Android renders through MediaCodec; desktop is a placeholder. */
@Composable
expect fun PopopxLivePlaybackSurface(
  segment: ByteArray,
  segmentKey: Int,
  modifier: Modifier,
)
