package chat.popopx.common.profile

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.model.CIDeleteMode
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.BackHandler
import chat.popopx.common.platform.VideoPlayerHolder
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.platform
import chat.popopx.common.secure.PopopxSecureSignal
import chat.popopx.common.secure.PopopxSecureSignals
import chat.popopx.common.secure.popopxSecureDuration
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.chat.item.LocalWindowWidth
import chat.popopx.common.views.chat.item.PlayerView
import chat.popopx.common.views.helpers.getBitmapFromUri
import chat.popopx.common.views.helpers.getBitmapFromVideo
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

// The receiving side's full-screen reader, ported from `ProfileReaderView.swift`.
//
//   reading   the body is readable and the privacy tier's countdown runs
//   burned    the plaintext is gone; the cover stays long enough to say why, then the window closes
//
// The clock: the deadline is the persisted wall clock (`firstOpenedAt + ttl`), never derived from the
// monotonic source — quitting and re-entering must not hand out a brand-new window. The monotonic source only
// measures the elapsed scale; a wall clock that disagrees with it by more than the tolerance means the clock
// was changed, and that is treated as already destroyed rather than trusting whichever side flatters the read.
//
// The burn has three parts and missing one is a lie: the originals (`removeAllMedia`), the read record
// (`forgetRead` — keeping it would grow the countdown again), and this device's chat row
// (`apiDeleteChatItems(mode = cidmInternal)`). The third can fail offline; when it does the cover says so,
// because within "this has been burned" it is the only part that might not have happened.
//
// The outbound tier is neither timed nor burned: a card with `incoming == false` was sent by the owner, its
// media directory is the owner's own archive, and every destruction below is gated on `privacyRead`.

private enum class PopopxProfileReaderPhase { READING, BURNED }

private sealed class PopopxProfileSlot {
  data object Pending : PopopxProfileSlot()
  data object Omitted : PopopxProfileSlot()
  class Loaded(val media: PopopxProfileMedia, val file: File) : PopopxProfileSlot()
  class Unavailable(val reason: String) : PopopxProfileSlot()
}

private const val POPOPX_PROFILE_CLOCK_TOLERANCE_MILLIS = 2_000L
private const val POPOPX_PROFILE_BURN_NOTICE_MILLIS = 1_600L

@Composable
fun PopopxProfileReader(
  payload: PopopxProfilePayload,
  chat: Chat,
  ci: ChatItem,
  privacyRead: Boolean,
  firstOpenedAtSeconds: Double?,
  initialRemainingSeconds: Int,
  close: () -> Unit,
) {
  val manifest = payload.manifest
  val store = remember { PopopxProfileStore.shared }
  val scope = rememberCoroutineScope()
  val appPrefs = chatModel.controller.appPrefs
  val key = remember(chat.chatInfo.apiId, ci.id) { PopopxProfileReadKey(chat.chatInfo.apiId, ci.id) }
  val profileId = manifest.profileId

  var phase by remember { mutableStateOf(PopopxProfileReaderPhase.READING) }
  var remaining by remember { mutableIntStateOf(initialRemainingSeconds) }
  var burnedBy by remember { mutableStateOf<String?>(null) }
  var cleaning by remember { mutableStateOf(false) }
  var localRecordDeleted by remember { mutableStateOf<Boolean?>(null) }

  val anchorWallMs = remember { Clock.System.now().toEpochMilliseconds() }
  val anchorMark: TimeMark = remember { TimeSource.Monotonic.markNow() }
  val deadlineWallMs = remember(privacyRead, firstOpenedAtSeconds) {
    if (privacyRead && firstOpenedAtSeconds != null && firstOpenedAtSeconds.isFinite() && firstOpenedAtSeconds > 0) {
      (firstOpenedAtSeconds * 1_000.0).toLong() + manifest.ttlSeconds * 1_000L
    } else {
      null
    }
  }

  fun burn(reason: String?) {
    if (phase != PopopxProfileReaderPhase.READING) return
    phase = PopopxProfileReaderPhase.BURNED
    burnedBy = reason
    // The record is marked before cleanup: after `forgetRead` the card would otherwise revive "not opened".
    PopopxProfileBurnLedger.markBurned(chat.chatInfo.apiId, ci.id)
    scope.launch {
      cleaning = true
      withContext(Dispatchers.IO) {
        try {
          store.removeAllMedia(profileId)
        } catch (e: Exception) {
        }
        try {
          store.forgetRead(key)
        } catch (e: Exception) {
        }
      }
      val deleted = try {
        withContext(Dispatchers.Default) { deleteProfileRow(chat, ci) }
      } catch (e: Exception) {
        false
      }
      localRecordDeleted = deleted
      cleaning = false
      delay(POPOPX_PROFILE_BURN_NOTICE_MILLIS)
      close()
    }
  }

  fun requestClose() {
    if (phase != PopopxProfileReaderPhase.READING) return
    if (privacyRead) {
      burn(null)
    } else {
      close()
    }
  }

  LaunchedEffect(privacyRead, deadlineWallMs) {
    if (!privacyRead || deadlineWallMs == null) return@LaunchedEffect
    while (true) {
      val wallNowMs = Clock.System.now().toEpochMilliseconds()
      val monotonicEstimate = anchorWallMs + anchorMark.elapsedNow().inWholeMilliseconds
      if (abs(wallNowMs - monotonicEstimate) > POPOPX_PROFILE_CLOCK_TOLERANCE_MILLIS) {
        burn(generalGetString(MR.strings.profile_reader_burned_by_clock))
        break
      }
      val remainingMs = deadlineWallMs - wallNowMs
      if (remainingMs <= 0) {
        remaining = 0
        burn(null)
        break
      }
      // Rounding up: rounding down would hand out up to one extra second at every boundary.
      remaining = ceil(remainingMs / 1_000.0).toInt()
      delay(100)
    }
  }

  LaunchedEffect(privacyRead) {
    if (!privacyRead) return@LaunchedEffect
    PopopxSecureSignals.events.collect { signal ->
      when (signal) {
        PopopxSecureSignal.CAPTURE, PopopxSecureSignal.LEFT_FOREGROUND ->
          burn(generalGetString(MR.strings.profile_reader_burned_by_event))
      }
    }
  }

  // The window is a security surface while a privacy card is open: recents thumbnail and screenshot channel
  // must both be blank. The user's own preference comes back on dispose.
  DisposableEffect(Unit) {
    PopopxProfileReaderSession.isPresented = true
    val restore = if (privacyRead) appPrefs.privacyProtectScreen.get() else false
    if (privacyRead) platform.androidApplyScreenProtection(true)
    onDispose {
      if (privacyRead) platform.androidApplyScreenProtection(restore)
      PopopxProfileReaderSession.isPresented = false
    }
  }

  BackHandler {
    if (phase == PopopxProfileReaderPhase.READING) requestClose()
  }

  val slots = remember(payload) { mutableStateMapOf<Int, PopopxProfileSlot>() }
  LaunchedEffect(payload) {
    if (manifest.deliveryMode == PopopxProfileDelivery.MESH_TEXT_ONLY) {
      manifest.blocks.forEachIndexed { index, block ->
        if (block.mediaItem != null) slots[index] = PopopxProfileSlot.Omitted
      }
      return@LaunchedEffect
    }
    for ((index, block) in manifest.blocks.withIndex()) {
      val media = block.mediaItem ?: continue
      val state = withContext(Dispatchers.IO) {
        when (val loaded = store.loadMedia(profileId, media)) {
          is PopopxProfileMediaLoad.Loaded -> PopopxProfileSlot.Loaded(media, loaded.file)
          is PopopxProfileMediaLoad.Missing ->
            PopopxProfileSlot.Unavailable(generalGetString(MR.strings.profile_reader_media_missing))
          is PopopxProfileMediaLoad.Unreadable -> PopopxProfileSlot.Unavailable(loaded.reason)
        }
      }
      if (phase == PopopxProfileReaderPhase.READING) slots[index] = state
    }
  }

  val ink = if (privacyRead) Color(0xFFF4F4F6) else MaterialTheme.colors.onBackground
  val inkSecondary = if (privacyRead) Color(0xFFA6A6B0)
  else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
  val inkTertiary = if (privacyRead) Color(0xFF8A8A94)
  else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary * 0.8f)

  Box(
    Modifier
      .fillMaxSize()
      .background(if (privacyRead) Color.Black else MaterialTheme.colors.background),
  ) {
    if (phase == PopopxProfileReaderPhase.READING) {
      Column(Modifier.fillMaxSize().systemBarsPadding()) {
        ReaderHeader(
          title = popopxProfileOneLine(manifest.title),
          subtitle = manifest.subtitle?.trim()?.takeIf { it.isNotEmpty() },
          ink = ink,
          inkSecondary = inkSecondary,
          closeFill = if (privacyRead) Color.White.copy(alpha = 0.08f) else PopopxSeparator,
          onClose = ::requestClose,
        )
        if (manifest.deliveryMode == PopopxProfileDelivery.MESH_TEXT_ONLY) {
          MeshBanner(omitted = manifest.omittedMediaCount, ink = if (privacyRead) inkSecondary else inkSecondary)
        }
        if (privacyRead) {
          SafetyBanner(
            remaining = remaining,
            totalSeconds = manifest.ttlSeconds,
            note = generalGetString(MR.strings.profile_reader_antispy_off),
            ink = ink,
            inkSecondary = inkSecondary,
            inkTertiary = inkTertiary,
          )
        }
        Column(
          Modifier
            .weight(1f)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = PopopxSpace.gutter)
            .padding(top = PopopxSpace.s, bottom = PopopxSpace.xl),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
        ) {
          manifest.blocks.forEachIndexed { index, block ->
            when (block) {
              is PopopxProfileBlock.Text -> {
                val trimmed = block.text.trim()
                if (trimmed.isEmpty()) {
                  Text(
                    stringResource(MR.strings.profile_reader_empty_text_block),
                    style = PopopxTypeScale.caption,
                    color = inkTertiary,
                  )
                } else {
                  Text(trimmed, style = PopopxTypeScale.body, color = ink)
                }
              }
              is PopopxProfileBlock.Image -> MediaTile(
                caption = block.media.caption,
                meta = mediaMeta(block.media),
                slot = slots[index] ?: PopopxProfileSlot.Pending,
                filler = MR.images.ic_photo_library,
                inkSecondary = inkSecondary,
                inkTertiary = inkTertiary,
              )
              is PopopxProfileBlock.Video -> MediaTile(
                caption = block.media.caption,
                meta = mediaMeta(block.media),
                slot = slots[index] ?: PopopxProfileSlot.Pending,
                filler = MR.images.ic_play_arrow_filled,
                inkSecondary = inkSecondary,
                inkTertiary = inkTertiary,
              )
            }
          }
          if (manifest.blocks.isEmpty()) {
            Text(stringResource(MR.strings.profile_reader_empty_body), style = PopopxTypeScale.callout, color = inkSecondary)
          }
        }
      }
    } else {
      BurnCover(
        burnedBy = burnedBy,
        cleaning = cleaning,
        localRecordDeleted = localRecordDeleted,
        title = stringResource(MR.strings.profile_reader_burned_title),
        ink = Color(0xFFF4F4F6),
        inkSecondary = Color(0xFFA6A6B0),
        inkTertiary = Color(0xFF8A8A94),
      )
    }
  }
}

@Composable
private fun ReaderHeader(
  title: String,
  subtitle: String?,
  ink: Color,
  inkSecondary: Color,
  closeFill: Color,
  onClose: () -> Unit,
) {
  Row(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = PopopxSpace.gutter)
      .padding(top = PopopxSpace.s, bottom = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      Text(title, style = PopopxTypeScale.title2, color = ink)
      subtitle?.let { Text(it, style = PopopxTypeScale.callout, color = inkSecondary) }
    }
    Box(
      Modifier
        .size(40.dp)
        .clip(CircleShape)
        .background(closeFill)
        .clickable(onClick = onClose),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(MR.images.ic_close), stringResource(MR.strings.profile_reader_close), Modifier.size(16.dp), tint = ink)
    }
  }
}

@Composable
private fun MeshBanner(omitted: Int, ink: Color) {
  Row(
    Modifier
      .padding(horizontal = PopopxSpace.gutter)
      .padding(bottom = PopopxSpace.xs)
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxBrand.copy(alpha = 0.18f))
      .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
  ) {
    Icon(painterResource(MR.images.ic_radiowaves_up_forward_4_bar), null, Modifier.size(14.dp), tint = ink)
    Text(
      String.format(generalGetString(MR.strings.profile_reader_mesh_banner), omitted),
      style = PopopxTypeScale.caption,
      color = ink,
    )
  }
}

@Composable
private fun SafetyBanner(
  remaining: Int,
  totalSeconds: Int,
  note: String,
  ink: Color,
  inkSecondary: Color,
  inkTertiary: Color,
) {
  val countdownInk = if (remaining <= 5) Color(0xFFFF453A) else ink
  val elapsed = if (totalSeconds > 0) 1f - remaining.coerceIn(0, totalSeconds).toFloat() / totalSeconds else 1f
  Column(
    Modifier
      .padding(horizontal = PopopxSpace.gutter)
      .padding(bottom = PopopxSpace.xs)
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(Color(0xFF1A1030))
      .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Icon(painterResource(MR.images.ic_timer), null, Modifier.size(14.dp), tint = countdownInk)
      Spacer(Modifier.width(PopopxSpace.xs))
      Text(
        String.format(generalGetString(MR.strings.profile_reader_countdown), remaining),
        style = PopopxTypeScale.headline,
        color = countdownInk,
      )
      Spacer(Modifier.weight(1f))
      Text(
        String.format(generalGetString(MR.strings.profile_reader_countdown_total), popopxSecureDuration(totalSeconds)),
        style = PopopxTypeScale.caption,
        color = inkTertiary,
      )
    }
    Box(
      Modifier
        .fillMaxWidth()
        .height(4.dp)
        .clip(RoundedCornerShape(2.dp))
        .background(Color.White.copy(alpha = 0.14f)),
    ) {
      Box(Modifier.fillMaxWidth(elapsed.coerceIn(0f, 1f)).height(4.dp).background(countdownInk))
    }
    Text(note, style = PopopxTypeScale.caption, color = inkSecondary)
  }
}

@Composable
private fun MediaTile(
  caption: String?,
  meta: String,
  slot: PopopxProfileSlot,
  filler: dev.icerock.moko.resources.ImageResource,
  inkSecondary: Color,
  inkTertiary: Color,
) {
  Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs), modifier = Modifier.fillMaxWidth()) {
    when (slot) {
      PopopxProfileSlot.Pending -> MediaPlaceholder(
        icon = filler,
        note = stringResource(MR.strings.profile_reader_loading_media),
        inkTertiary = inkTertiary,
      )
      PopopxProfileSlot.Omitted -> MediaPlaceholder(
        icon = MR.images.ic_photo_library,
        note = stringResource(MR.strings.profile_reader_media_missing),
        inkTertiary = inkTertiary,
      )
      is PopopxProfileSlot.Unavailable -> MediaPlaceholder(
        icon = MR.images.ic_warning_filled,
        note = slot.reason,
        inkTertiary = inkTertiary,
      )
      is PopopxProfileSlot.Loaded -> when (slot.media.kind) {
        PopopxProfileMediaKind.IMAGE -> ProfileImage(slot.file, inkTertiary)
        PopopxProfileMediaKind.VIDEO -> ProfileVideo(slot.file, slot.media, inkTertiary)
      }
    }
    caption?.trim()?.takeIf { it.isNotEmpty() }?.let {
      Text(it, style = PopopxTypeScale.caption, color = inkSecondary)
    }
    if (meta.isNotEmpty()) {
      Text(meta, style = PopopxTypeScale.caption, color = inkTertiary)
    }
  }
}

@Composable
private fun MediaPlaceholder(
  icon: dev.icerock.moko.resources.ImageResource,
  note: String,
  inkTertiary: Color,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .height(120.dp)
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(Color.White.copy(alpha = 0.06f))
      .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(PopopxRadiusControl)),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs, Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Icon(painterResource(icon), null, Modifier.size(22.dp), tint = inkTertiary)
    Text(
      note,
      style = PopopxTypeScale.caption,
      color = inkTertiary,
      modifier = Modifier.padding(horizontal = PopopxSpace.m),
    )
  }
}

private sealed class PopopxProfileDecode {
  data object Loading : PopopxProfileDecode()
  data object Failed : PopopxProfileDecode()
  class Ready(val bitmap: ImageBitmap) : PopopxProfileDecode()
}

@Composable
private fun ProfileImage(file: File, inkTertiary: Color) {
  val uri = remember(file) { file.toURI() }
  val decoded by produceState<PopopxProfileDecode>(PopopxProfileDecode.Loading, uri) {
    val bitmap = withContext(Dispatchers.IO) {
      try {
        getBitmapFromUri(uri, withAlertOnException = false)
      } catch (e: Exception) {
        null
      }
    }
    value = if (bitmap != null) PopopxProfileDecode.Ready(bitmap) else PopopxProfileDecode.Failed
  }
  when (val state = decoded) {
    PopopxProfileDecode.Loading -> MediaPlaceholder(
      icon = MR.images.ic_photo_library,
      note = stringResource(MR.strings.profile_reader_loading_media),
      inkTertiary = inkTertiary,
    )
    PopopxProfileDecode.Failed -> MediaPlaceholder(
      icon = MR.images.ic_photo_library,
      note = stringResource(MR.strings.profile_reader_media_unreadable),
      inkTertiary = inkTertiary,
    )
    is PopopxProfileDecode.Ready -> Image(
      state.bitmap,
      null,
      Modifier
        .fillMaxWidth()
        .heightIn(max = 420.dp)
        .clip(RoundedCornerShape(PopopxRadiusControl)),
      contentScale = ContentScale.Fit,
    )
  }
}

private sealed class PopopxProfileVideoProbe {
  data object Loading : PopopxProfileVideoProbe()
  data object Failed : PopopxProfileVideoProbe()
  class Ready(val preview: ImageBitmap, val durationMs: Long) : PopopxProfileVideoProbe()
}

@Composable
private fun ProfileVideo(file: File, media: PopopxProfileMedia, inkTertiary: Color) {
  val uri = remember(file) { file.toURI() }
  val probe by produceState<PopopxProfileVideoProbe>(PopopxProfileVideoProbe.Loading, uri) {
    val result = withContext(Dispatchers.IO) {
      try {
        getBitmapFromVideo(uri, withAlertOnException = false)
      } catch (e: Exception) {
        null
      }
    }
    val preview = result?.preview
    value = if (preview != null) {
      PopopxProfileVideoProbe.Ready(preview, result?.duration ?: ((media.durationSeconds ?: 1) * 1_000L))
    } else {
      PopopxProfileVideoProbe.Failed
    }
  }
  when (val state = probe) {
    PopopxProfileVideoProbe.Loading -> MediaPlaceholder(
      icon = MR.images.ic_play_arrow_filled,
      note = stringResource(MR.strings.profile_reader_loading_media),
      inkTertiary = inkTertiary,
    )
    PopopxProfileVideoProbe.Failed -> MediaPlaceholder(
      icon = MR.images.ic_play_arrow_filled,
      note = stringResource(MR.strings.profile_reader_media_unreadable),
      inkTertiary = inkTertiary,
    )
    is PopopxProfileVideoProbe.Ready -> {
      val player = remember(uri, state) {
        VideoPlayerHolder.getOrCreate(uri, false, state.preview, state.durationMs, true)
      }
      val videoPlaying = remember(uri) { player.videoPlaying }
      val preview by player.preview
      val play = {
        player.enableSound(true)
        player.play(true)
      }
      val stop = {
        player.enableSound(false)
        player.stop()
      }
      DisposableEffect(uri) {
        onDispose { stop() }
      }
      val width = (LocalWindowWidth() - PopopxSpace.gutter * 2).coerceAtLeast(160.dp)
      Box(
        Modifier
          .fillMaxWidth()
          .aspectRatio(4f / 3f)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(Color.Black),
        contentAlignment = Alignment.Center,
      ) {
        PlayerView(player, width, onClick = play, onLongClick = {}, stop = stop)
        if (!videoPlaying.value) {
          Image(preview, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
          Box(
            Modifier
              .size(48.dp)
              .clip(CircleShape)
              .background(Color.Black.copy(alpha = 0.30f))
              .clickable { play() },
            contentAlignment = Alignment.Center,
          ) {
            Icon(painterResource(MR.images.ic_play_arrow_filled), null, Modifier.size(28.dp), tint = Color.White)
          }
        }
      }
    }
  }
}

@Composable
private fun BurnCover(
  burnedBy: String?,
  cleaning: Boolean,
  localRecordDeleted: Boolean?,
  title: String,
  ink: Color,
  inkSecondary: Color,
  inkTertiary: Color,
) {
  Box(
    Modifier
      .fillMaxSize()
      .background(Color.Black)
      .systemBarsPadding()
      .padding(PopopxSpace.m),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(20.dp))
        .background(Color(0xFF1A1030))
        .padding(PopopxSpace.xl),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m),
    ) {
      Icon(painterResource(MR.images.ic_secure_shield_lock), null, Modifier.size(36.dp), tint = PopopxBrand)
      Text(title, style = PopopxTypeScale.title2, color = ink)
      burnedBy?.let { Text(it, style = PopopxTypeScale.callout, color = inkSecondary) }
      if (cleaning) {
        Text(stringResource(MR.strings.profile_reader_cleaning), style = PopopxTypeScale.caption, color = inkTertiary)
      } else if (localRecordDeleted == false) {
        Text(
          stringResource(MR.strings.profile_reader_burned_without_deletion),
          style = PopopxTypeScale.caption,
          color = Color(0xFFFF453A),
        )
      }
    }
  }
}

private fun mediaMeta(media: PopopxProfileMedia): String {
  val parts = mutableListOf<String>()
  if (media.bytes > 0) parts.add("${max(1, media.bytes / 1_024)} KB")
  media.durationSeconds?.let { parts.add(popopxSecureDuration(it)) }
  return parts.joinToString(" · ")
}

private suspend fun deleteProfileRow(chat: Chat, ci: ChatItem): Boolean {
  val info = chat.chatInfo
  val deletions = ChatModel.controller.apiDeleteChatItems(
    rh = chat.remoteHostId,
    type = info.chatType,
    id = info.apiId,
    scope = info.groupChatScope(),
    itemIds = listOf(ci.id),
    mode = CIDeleteMode.cidmInternal,
  ) ?: return false
  for (deletion in deletions) {
    val toChatItem = deletion.toChatItem
    if (toChatItem != null) {
      ChatModel.chatsContext.upsertChatItem(chat.remoteHostId, toChatItem.chatInfo, toChatItem.chatItem)
    } else {
      ChatModel.chatsContext.removeChatItem(
        chat.remoteHostId, deletion.deletedChatItem.chatInfo, deletion.deletedChatItem.chatItem,
      )
    }
  }
  return true
}
