package chat.popopx.common.live

import androidx.compose.runtime.Composable

/** Optional host action announcement. Android uses the local system TextToSpeech engine only. */
interface PopopxLiveAnnouncer {
  fun announce(text: String)
  fun stop()
  fun release()
}

@Composable
expect fun rememberPopopxLiveAnnouncer(): PopopxLiveAnnouncer
