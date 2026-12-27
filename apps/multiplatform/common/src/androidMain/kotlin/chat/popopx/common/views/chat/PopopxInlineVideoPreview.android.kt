package chat.popopx.common.views.chat

import android.graphics.Color as AndroidColor
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import chat.popopx.common.platform.androidAppContext
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.ui.AspectRatioFrameLayout
import com.google.android.exoplayer2.ui.StyledPlayerView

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
  val context = LocalContext.current
  val latestDuration by rememberUpdatedState(onDurationMs)
  val latestEnded by rememberUpdatedState(onPlaybackEnded)
  val latestState by rememberUpdatedState(onPlaybackState)
  val latestError by rememberUpdatedState(onError)
  val player = remember(uri) {
    ExoPlayer.Builder(context).build().apply {
      setAudioAttributes(
        AudioAttributes.Builder()
          .setContentType(com.google.android.exoplayer2.C.CONTENT_TYPE_MUSIC)
          .setUsage(com.google.android.exoplayer2.C.USAGE_MEDIA)
          .build(),
        false,
      )
      setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
      prepare()
    }
  }
  var lastSeek by remember(player) { mutableStateOf(-1L) }
  DisposableEffect(player) {
    val listener = object : Player.Listener {
      override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
          Player.STATE_READY -> {
            if (player.duration > 0L) latestDuration(player.duration)
            if (player.playWhenReady) latestState(true)
          }
          Player.STATE_ENDED -> {
            latestState(false)
            latestEnded()
          }
        }
      }
      override fun onIsPlayingChanged(playing: Boolean) {
        latestState(playing)
      }
      override fun onPlayerError(error: PlaybackException) {
        latestState(false)
        latestError()
      }
    }
    player.addListener(listener)
    onDispose {
      player.removeListener(listener)
      player.release()
    }
  }
  LaunchedEffect(player, isPlaying) {
    if (isPlaying) {
      if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
      player.play()
    } else {
      player.pause()
    }
  }
  LaunchedEffect(player, muted) {
    player.volume = if (muted) 0f else 1f
  }
  LaunchedEffect(player, seekToMs) {
    if (seekToMs != null && seekToMs >= 0L && seekToMs != lastSeek) {
      lastSeek = seekToMs
      player.seekTo(seekToMs)
    }
  }
  AndroidView(
    factory = { ctx ->
      StyledPlayerView(ctx).apply {
        setUseController(false)
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        setShutterBackgroundColor(AndroidColor.TRANSPARENT)
        this.player = player
      }
    },
    update = { view ->
      if (view.player !== player) view.player = player
    },
    modifier = modifier,
  )
}
