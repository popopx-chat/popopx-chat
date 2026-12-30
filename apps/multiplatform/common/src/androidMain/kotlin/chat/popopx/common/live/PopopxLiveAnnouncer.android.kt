package chat.popopx.common.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

private class AndroidLiveAnnouncer(context: Context) : PopopxLiveAnnouncer {
  private var tts: TextToSpeech? = null
  private var ready = false
  private var pendingText: String? = null
  private val appContext = context.applicationContext

  private fun ensureEngine() {
    if (tts != null) return
    tts = TextToSpeech(appContext) { status ->
      if (status == TextToSpeech.SUCCESS) {
        ready = true
        tts?.language = Locale.getDefault()
        pendingText?.let { text ->
          pendingText = null
          tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "popopx-live-cue")
        }
      }
    }
  }

  override fun announce(text: String) {
    val clean = text.trim().take(120)
    if (clean.isEmpty()) return
    ensureEngine()
    if (ready) {
      tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "popopx-live-cue")
    } else {
      pendingText = clean
    }
  }

  override fun stop() {
    pendingText = null
    if (ready) tts?.stop()
  }

  override fun release() {
    pendingText = null
    tts?.stop()
    tts?.shutdown()
    tts = null
    ready = false
  }
}

private val NoOpLiveAnnouncer = object : PopopxLiveAnnouncer {
  override fun announce(text: String) = Unit
  override fun stop() = Unit
  override fun release() = Unit
}

@Composable
actual fun rememberPopopxLiveAnnouncer(): PopopxLiveAnnouncer {
  val context = LocalContext.current
  val announcer = remember(context) { AndroidLiveAnnouncer(context) }
  DisposableEffect(announcer) {
    onDispose { announcer.release() }
  }
  return announcer
}
