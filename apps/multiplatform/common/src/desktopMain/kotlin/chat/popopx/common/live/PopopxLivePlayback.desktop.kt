package chat.popopx.common.live

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
actual fun PopopxLivePlaybackSurface(segment: ByteArray?, segmentKey: Int, modifier: Modifier) {
  Box(modifier.fillMaxSize().background(Color(0xFF101219)), contentAlignment = Alignment.Center) {
    Text(if (segment != null) "LIVE ${segment.size}B" else "LIVE WAIT", color = Color.White.copy(alpha = 0.5f))
  }
}
