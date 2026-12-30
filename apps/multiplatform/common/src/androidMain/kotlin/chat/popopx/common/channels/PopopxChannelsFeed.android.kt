package chat.popopx.common.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.media.pipeline.PopopxEncryptedVideoCache
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxOnBrand
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import chat.popopx.common.platform.AudioPlayer
import chat.popopx.common.platform.VideoPlayerHolder
import chat.popopx.common.platform.androidAppContext
import chat.popopx.common.secure.popopxSecureDuration
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.channels.showPopopxChannelTipSheet
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import com.google.android.exoplayer2.C as ExoC
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.source.ConcatenatingMediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.ui.AspectRatioFrameLayout
import com.google.android.exoplayer2.ui.StyledPlayerView
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.util.Locale

/**
 * The full-screen Channels feed: one video per page, vertical swipe, playback fed by
 * [PopopxShardDataSource] (fetch → sha256 → descriptor Ed25519 → AES-GCM, all in the common pipeline).
 * A page is only PLAYED while it is the current page and the pager is at rest; leaving a page pauses it,
 * disposing releases its player outright — two pages never sound at once.
 *
 * Locked (paid) videos still appear, as a black page naming the state; this round ships the open-channel
 * playback loop, and unlock/tips are the deferred phase documented with the wire.
 */
@Composable
actual fun PopopxChannelsFeedView(close: () -> Unit) {
  val videos = PopopxChannelsCatalog.videos
  if (videos.isEmpty()) {
    EmptyChannelsPage(close)
    return
  }
  val localeTag = Locale.getDefault().toLanguageTag()
  val pagerState = rememberPagerState(pageCount = { videos.size })
  var muted by remember { mutableStateOf(false) }
  val loopOverrides = remember { mutableStateMapOf<String, Boolean>() }
  var accessTick by remember { mutableStateOf(0) }
  val ledger = ComputePointLedger.shared

  // The feed owns the device's playback while open, the same etiquette the inline player keeps.
  DisposableEffect(Unit) {
    AudioPlayer.stop()
    VideoPlayerHolder.stopAll()
    onDispose { }
  }

  Box(Modifier.fillMaxSize().background(Color.Black)) {
    VerticalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
      val video = videos[page]
      val paid = PopopxChannelVideoAccess.isPaid(video)
      val unlocked = !paid || ledger.hasUnlockedChannelVideo(video.id)
      val keyReady = PopopxChannelVideoAccess.resolveContentKey(video, ledger) != null
      @Suppress("UNUSED_EXPRESSION") accessTick
      if ((paid && !unlocked) || (!paid && video.locked) || !keyReady) {
        LockedChannelPage(
          video = video,
          title = popopxChannelLocalizedTitle(video.id, video.title, localeTag),
          ledger = ledger,
          onUnlocked = { accessTick++ },
        )
      } else {
        val active = pagerState.currentPage == page && !pagerState.isScrollInProgress
        val looping = loopOverrides[video.id] ?: video.isLooping
        ChannelVideoPage(video, active = active, muted = muted, looping = looping)
      }
    }

    Row(
      Modifier
        .fillMaxWidth()
        .statusBarsPadding()
        .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        stringResource(MR.strings.cabin_channels_title),
        style = PopopxTypeScale.headline,
        color = Color.White,
      )
      Box(
        Modifier
          .size(48.dp)
          .clickable(onClick = close),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          painterResource(MR.images.ic_close),
          null,
          Modifier.size(28.dp),
          tint = Color.White,
        )
      }
    }

    val current = videos.getOrNull(pagerState.currentPage)
    val currentPaid = current != null && PopopxChannelVideoAccess.isPaid(current)
    val currentPlayable = current != null && PopopxChannelVideoAccess.resolveContentKey(current, ledger) != null &&
      ((!currentPaid && !current.locked) || (currentPaid && ledger.hasUnlockedChannelVideo(current.id)))
    if (current != null) {
      Column(
        Modifier
          .align(Alignment.BottomStart)
          .fillMaxWidth()
          .background(
            Brush.verticalGradient(
              listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f)),
            ),
          )
          .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.l),
      ) {
        Text(
          popopxChannelLocalizedTitle(current.id, current.title, localeTag),
          style = PopopxTypeScale.title2,
          color = Color.White,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(PopopxSpace.xxs))
        Text(
          current.creator + " · " + popopxSecureDuration(current.durationSeconds),
          style = PopopxTypeScale.caption,
          color = Color.White.copy(alpha = 0.72f),
        )
      }
      Column(
        Modifier
          .align(Alignment.BottomEnd)
          .padding(end = PopopxSpace.m, bottom = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.m),
      ) {
        Box(
          Modifier
            .size(48.dp)
            .clickable { showPopopxChannelTipSheet(current) },
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            painterResource(MR.images.ic_heart),
            null,
            Modifier.size(28.dp),
            tint = Color.White,
          )
        }
        if (currentPlayable) {
          val loopingNow = loopOverrides[current.id] ?: current.isLooping
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
              Modifier
                .size(48.dp)
                .clickable { loopOverrides[current.id] = !loopingNow },
              contentAlignment = Alignment.Center,
            ) {
              Icon(
                painterResource(MR.images.ic_repeat_one),
                stringResource(MR.strings.popopx_channel_loop_playback),
                Modifier.size(28.dp),
                tint = if (loopingNow) PopopxBrand else Color.White.copy(alpha = 0.65f),
              )
            }
            Text(
              stringResource(if (loopingNow) MR.strings.popopx_channel_loop_single else MR.strings.popopx_channel_loop_off),
              style = PopopxTypeScale.caption,
              color = Color.White.copy(alpha = 0.8f),
            )
          }
        }
        Box(
          Modifier
            .size(48.dp)
            .clickable { muted = !muted },
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            painterResource(if (muted) MR.images.ic_volume_off else MR.images.ic_volume_up),
            null,
            Modifier.size(28.dp),
            tint = Color.White,
          )
        }
      }
    }
  }
}

@Composable
private fun ChannelVideoPage(video: PopopxChannelVideo, active: Boolean, muted: Boolean, looping: Boolean = true) {
  val needsFetch = remember(video.id) { PopopxChannelVideoFetcher.needsPrefetch(video) }
  var prefetched by remember(video.id) { mutableStateOf(!needsFetch) }
  var prefetchFailed by remember(video.id) { mutableStateOf(false) }
  LaunchedEffect(video.id, prefetched) {
    if (!prefetched) {
      prefetchFailed = false
      val ok = runCatching { PopopxChannelVideoFetcher.prefetch(video, ComputePointLedger.shared) }.getOrDefault(false)
      if (ok) prefetched = true else prefetchFailed = true
    }
  }
  if (!prefetched) {
    Box(
      Modifier
        .fillMaxSize()
        .background(Brush.verticalGradient(listOf(Color(0xFF181B26), Color(0xFF0A0B10), Color(0xFF15131E)))),
      contentAlignment = Alignment.Center,
    ) {
      Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
        androidx.compose.material.CircularProgressIndicator(color = PopopxBrand)
        Text(
          if (prefetchFailed) stringResource(MR.strings.popopx_channel_unlock_failed) else stringResource(MR.strings.popopx_live_streaming),
          style = PopopxTypeScale.caption,
          color = Color.White.copy(alpha = 0.72f),
          textAlign = TextAlign.Center,
        )
      }
    }
    return
  }
  ChannelVideoPageContent(video, active, muted, looping)
}

@Suppress("DEPRECATION") // 2.19's playlist API has no source-level equivalent; concatenation is the shard seam.
@Composable
private fun ChannelVideoPageContent(video: PopopxChannelVideo, active: Boolean, muted: Boolean, looping: Boolean = true) {
  val player = remember(video.id) {
    ExoPlayer.Builder(androidAppContext).build().apply {
      repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
      volume = if (muted) 0f else 1f
      setAudioAttributes(
        AudioAttributes.Builder()
          .setContentType(ExoC.CONTENT_TYPE_MOVIE)
          .setUsage(ExoC.USAGE_MEDIA)
          .build(),
        true,
      )
      val sources = video.shards.map { shard ->
        ProgressiveMediaSource.Factory(PopopxChannelsDataSourceFactory())
          .createMediaSource(MediaItem.fromUri(PopopxShardDataSource.uriFor(video.id, shard.index)))
      }
      setMediaSource(ConcatenatingMediaSource(*sources.toTypedArray()), 0L)
      prepare()
    }
  }
  DisposableEffect(video.id) {
    onDispose { player.release() }
  }
  LaunchedEffect(active) {
    if (active) player.play() else player.pause()
  }
  LaunchedEffect(muted) {
    player.volume = if (muted) 0f else 1f
  }
  LaunchedEffect(looping, video.id) {
    player.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
  }
  AndroidView(
    factory = { context ->
      StyledPlayerView(context).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        this.player = player
      }
    },
    modifier = Modifier.fillMaxSize(),
  )
}

@Composable
private fun LockedChannelPage(
  video: PopopxChannelVideo,
  title: String,
  ledger: ComputePointLedger,
  onUnlocked: () -> Unit,
) {
  val paid = PopopxChannelVideoAccess.isPaid(video)
  val required = PopopxChannelVideoAccess.requiredPoints(video)
  var balance by remember(video.id) { mutableStateOf(ledger.balance()) }
  var message by remember(video.id) { mutableStateOf<String?>(null) }
  var unlocking by remember(video.id) { mutableStateOf(false) }
  Box(
    Modifier
      .fillMaxSize()
      .background(
        Brush.verticalGradient(
          listOf(Color(0xFF181B26), Color(0xFF0A0B10), Color(0xFF15131E)),
        ),
      ),
  ) {
    Column(
      Modifier.fillMaxSize().padding(horizontal = PopopxSpace.l),
      verticalArrangement = Arrangement.Center,
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Box(
        Modifier
          .size(84.dp)
          .background(Color.White.copy(alpha = 0.08f), RoundedCornerShape(24.dp)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(painterResource(MR.images.ic_lock_filled), null, Modifier.size(36.dp), tint = Color.White.copy(alpha = 0.88f))
      }
      Spacer(Modifier.height(PopopxSpace.m))
      Text(
        title,
        style = PopopxTypeScale.title2,
        color = Color.White,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(Modifier.height(PopopxSpace.xs))
      Text(
        if (paid) {
          stringResource(MR.strings.popopx_channel_unlock_offer, required)
        } else {
          stringResource(MR.strings.channels_locked_body)
        },
        style = PopopxTypeScale.callout,
        color = Color.White.copy(alpha = 0.74f),
        textAlign = TextAlign.Center,
      )
      if (paid) {
        Spacer(Modifier.height(PopopxSpace.s))
        Text(
          stringResource(MR.strings.popopx_channel_balance_line, balance, required),
          style = PopopxTypeScale.caption,
          color = Color.White.copy(alpha = 0.65f),
        )
        Spacer(Modifier.height(PopopxSpace.l))
        PopopxPressable(
          onClick = {
            if (unlocking) return@PopopxPressable
            unlocking = true
            message = null
            val result = ledger.unlockChannelVideo(video.id, required)
            balance = ledger.balance()
            unlocking = false
            when (result) {
              is PopopxUnlockResult.Unlocked, is PopopxUnlockResult.AlreadyUnlocked -> onUnlocked()
              is PopopxUnlockResult.Insufficient -> message = generalGetString(MR.strings.popopx_channel_insufficient_points)
              is PopopxUnlockResult.Rejected -> message = generalGetString(MR.strings.popopx_channel_unlock_failed)
            }
          },
          enabled = !unlocking,
          modifier = Modifier.fillMaxWidth(0.78f),
        ) {
          Box(
            Modifier
              .fillMaxWidth()
              .background(PopopxBrand, RoundedCornerShape(22.dp))
              .padding(vertical = 14.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              stringResource(MR.strings.popopx_channel_pay_unlock, required),
              color = PopopxOnBrand,
              style = PopopxTypeScale.headline,
              textAlign = TextAlign.Center,
            )
          }
        }
        if (message != null) {
          Spacer(Modifier.height(PopopxSpace.s))
          Text(
            message ?: "",
            style = PopopxTypeScale.caption,
            color = Color(0xFFFFB4AB),
            textAlign = TextAlign.Center,
          )
        }
      }
    }
  }
}

@Composable
private fun EmptyChannelsPage(close: () -> Unit) {
  Column(
    Modifier
      .fillMaxSize()
      .background(Color.Black)
      .statusBarsPadding()
      .padding(horizontal = PopopxSpace.l),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Icon(painterResource(MR.images.ic_videocam_filled), null, Modifier.size(40.dp), tint = Color.White.copy(alpha = 0.8f))
    Spacer(Modifier.height(PopopxSpace.m))
    Text(
      stringResource(MR.strings.channels_empty),
      style = PopopxTypeScale.callout,
      color = Color.White.copy(alpha = 0.8f),
      textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(PopopxSpace.l))
    Text(
      generalGetString(MR.strings.cancel_verb),
      style = PopopxTypeScale.callout,
      color = Color.White,
      modifier = Modifier.clickable(onClick = close),
    )
  }
}
