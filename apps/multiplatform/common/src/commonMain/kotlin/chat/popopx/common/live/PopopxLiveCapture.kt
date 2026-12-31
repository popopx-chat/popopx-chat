package chat.popopx.common.live

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import chat.popopx.common.media.pipeline.PopopxQualityPreset

/**
 * Camera + microphone capture surface for the host. Segments are handed to the caller as raw bytes and
 * immediately sealed/uploaded through [PopopxLiveRoomHub.publishHostSegment]; this interface never sees
 * keys or network addresses. Desktop has no capture hardware, so its actual is a placeholder.
 */
@Composable
expect fun PopopxLiveCaptureSurface(
  frontCamera: Boolean,
  microphoneEnabled: Boolean,
  cameraEnabled: Boolean = true,
  qualityPreset: PopopxQualityPreset,
  targetVideoBitrateBps: Int,
  audioBitrateBps: Int = 64_000,
  shortEdgeOverride: Int? = null,
  beautySettings: PopopxLiveBeautySettings = PopopxLiveBeautySettings.OFF,
  modifier: Modifier,
  onSegment: (ByteArray) -> Unit,
  onUplinkSample: (queueDelayMs: Long, packetLossRate: Double) -> Unit,
  onAudioEnergyDbfs: (Double) -> Unit = {},
)
