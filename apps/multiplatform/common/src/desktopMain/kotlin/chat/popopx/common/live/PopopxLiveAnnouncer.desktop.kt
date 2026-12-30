package chat.popopx.common.live

import androidx.compose.runtime.Composable

private val DesktopNoOpLiveAnnouncer = object : PopopxLiveAnnouncer {
  override fun announce(text: String) = Unit
  override fun stop() = Unit
  override fun release() = Unit
}

@Composable
actual fun rememberPopopxLiveAnnouncer(): PopopxLiveAnnouncer = DesktopNoOpLiveAnnouncer
