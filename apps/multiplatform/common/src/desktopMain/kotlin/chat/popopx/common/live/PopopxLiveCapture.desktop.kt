package chat.popopx.common.live

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import chat.popopx.common.media.pipeline.PopopxQualityPreset

@Composable
actual fun PopopxLiveCaptureSurface(
  frontCamera: Boolean,
  microphoneEnabled: Boolean,
  cameraEnabled: Boolean,
  qualityPreset: PopopxQualityPreset,
  targetVideoBitrateBps: Int,
  audioBitrateBps: Int,
  shortEdgeOverride: Int?,
  beautySettings: PopopxLiveBeautySettings,
  modifier: Modifier,
  onSegment: (ByteArray) -> Unit,
  onUplinkSample: (queueDelayMs: Long, packetLossRate: Double) -> Unit,
  onAudioEnergyDbfs: (Double) -> Unit,
) {
  Box(modifier.fillMaxSize().background(Color(0xFF101219)), contentAlignment = Alignment.Center) {
    Text("LIVE", color = Color.White.copy(alpha = 0.35f))
  }
}
