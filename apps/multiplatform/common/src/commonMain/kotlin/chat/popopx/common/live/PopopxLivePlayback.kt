package chat.popopx.common.live

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Viewer-side surface for decrypted live PXL1 segments. Android renders through MediaCodec on a persistent
 * TextureView; a null [segment] keeps the last rendered frame (Last-Frame Hold) without recreating the decoder.
 */
@Composable
expect fun PopopxLivePlaybackSurface(
  segment: ByteArray?,
  segmentKey: Int,
  modifier: Modifier,
)
