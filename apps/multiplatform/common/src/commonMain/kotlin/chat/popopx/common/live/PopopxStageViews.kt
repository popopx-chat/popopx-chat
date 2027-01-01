package chat.popopx.common.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

private val StageAccent = Color(0xFF7C8CFF)
private val StageGold = Color(0xFFFFD166)
private val StageGreen = Color(0xFF63D68B)
private val StagePink = Color(0xFFFF5C8A)

@Composable
private fun StageChip(text: String, selected: Boolean, onClick: () -> Unit, enabled: Boolean = true) {
  val shape = RoundedCornerShape(12.dp)
  Box(
    Modifier
      .clip(shape)
      .background(if (selected) PopopxBrand else Color.White.copy(alpha = 0.1f), shape)
      .border(1.dp, if (selected) PopopxBrand else Color.White.copy(alpha = 0.2f), shape)
      .clickable(enabled = enabled, onClick = onClick)
      .padding(horizontal = 9.dp, vertical = 5.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = text,
      color = if (selected) PopopxOnBrand else Color.White.copy(alpha = if (enabled) 0.92f else 0.38f),
      fontSize = 11.sp,
      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun StageAvatar(name: String, size: Int = 36) {
  val initial = name.trim().take(1).uppercase().ifEmpty { "?" }
  Box(
    Modifier.size(size.dp).clip(CircleShape).background(StageAccent.copy(alpha = 0.32f)),
    contentAlignment = Alignment.Center,
  ) {
    Text(initial, color = Color.White, fontSize = (size / 2).coerceAtLeast(11).sp, fontWeight = FontWeight.Bold)
  }
}

@Composable
fun PopopxStageGrid(
  snapshot: PopopxStageSnapshot,
  playbackSegments: Map<String, ByteArray>,
  playbackSeq: Map<String, Int>,
  canPlay: Boolean,
  modifier: Modifier = Modifier,
  localSpeakerId: String = "",
  onFocus: (String) -> Unit,
) {
  val seats = PopopxStageGridLayout.orderedSeats(snapshot)
  val frameHold = remember { PopopxLiveSeatFrameHold() }
  frameHold.retainSeats(seats.map { it.speakerId }.toSet())
  if (seats.isEmpty()) {
    Box(modifier, contentAlignment = Alignment.Center) {
      Text(
        stringResource(MR.strings.popopx_live_stream_placeholder),
        color = Color.White.copy(alpha = 0.6f),
        style = PopopxTypeScale.callout,
      )
    }
    return
  }
  when (PopopxStageGridLayout.modeFor(seats.size)) {
    PopopxStageGridMode.FULL -> key(seats.first().speakerId) {
      StageSeatTile(
        seat = seats.first(),
        snapshot = snapshot,
        playback = playbackSegments[seats.first().speakerId],
        seq = playbackSeq[seats.first().speakerId] ?: -1,
        canPlay = canPlay,
        frameHold = frameHold,
        onFocus = onFocus,
        modifier = modifier,
      )
    }
    PopopxStageGridMode.SPLIT -> Row(
      modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      seats.take(2).forEach { seat ->
        key(seat.speakerId) {
          StageSeatTile(
            seat = seat,
            snapshot = snapshot,
            playback = playbackSegments[seat.speakerId],
            seq = playbackSeq[seat.speakerId] ?: -1,
            canPlay = canPlay,
            frameHold = frameHold,
            onFocus = onFocus,
            modifier = Modifier.weight(1f).fillMaxHeight(),
          )
        }
      }
    }
    PopopxStageGridMode.QUAD -> Column(
      modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      seats.chunked(2).forEach { rowSeats ->
        Row(
          Modifier.weight(1f).fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          rowSeats.forEach { seat ->
            key(seat.speakerId) {
              StageSeatTile(
                seat = seat,
                snapshot = snapshot,
                playback = playbackSegments[seat.speakerId],
                seq = playbackSeq[seat.speakerId] ?: -1,
                canPlay = canPlay,
                frameHold = frameHold,
                onFocus = onFocus,
                modifier = Modifier.weight(1f).fillMaxHeight(),
              )
            }
          }
          if (rowSeats.size == 1) Spacer(Modifier.weight(1f))
        }
      }
    }
    PopopxStageGridMode.MAIN_STRIP -> Column(
      modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      key(seats.first().speakerId) {
        StageSeatTile(
          seat = seats.first(),
          snapshot = snapshot,
          playback = playbackSegments[seats.first().speakerId],
          seq = playbackSeq[seats.first().speakerId] ?: -1,
          canPlay = canPlay,
          frameHold = frameHold,
          onFocus = onFocus,
          modifier = Modifier.weight(1f).fillMaxWidth(),
        )
      }
      Row(
        Modifier.fillMaxWidth().height(56.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        seats.drop(1).forEach { seat ->
          key(seat.speakerId) {
            StageSeatTile(
              seat = seat,
              snapshot = snapshot,
              playback = playbackSegments[seat.speakerId],
              seq = playbackSeq[seat.speakerId] ?: -1,
              canPlay = canPlay,
              frameHold = frameHold,
              onFocus = onFocus,
              modifier = Modifier.width(88.dp).fillMaxHeight(),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun StageSeatTile(
  seat: PopopxStageSeat,
  snapshot: PopopxStageSnapshot,
  playback: ByteArray?,
  seq: Int,
  canPlay: Boolean,
  frameHold: PopopxLiveSeatFrameHold,
  onFocus: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val focused = (snapshot.focusedSpeakerId.ifBlank { snapshot.activeSpeakerId }) == seat.speakerId
  val speaking = seat.speaking && !seat.micMuted
  val profile = seat.effectiveProfile
  val profileLabel = if (profile.cameraEnabled) {
    stringResource(MR.strings.popopx_stage_profile_video, profile.width, profile.videoBitrateBps / 1000)
  } else {
    stringResource(MR.strings.popopx_stage_profile_audio, profile.audioBitrateBps / 1000)
  }
  val held = frameHold.update(seat.speakerId, seq, playback)
  val videoSeat = profile.cameraEnabled
  val surfaceSegment = if (canPlay && videoSeat) held?.second else null
  val surfaceSeq = held?.first ?: -1
  Box(
    modifier
      .clip(RoundedCornerShape(14.dp))
      .background(
        Brush.linearGradient(
          if (speaking) listOf(Color(0xFF28345E), Color(0xFF141B33), Color(0xFF231A35))
          else listOf(Color(0xFF1D2238), Color(0xFF111421)),
        ),
      )
      .border(
        width = if (focused) 1.5.dp else 1.dp,
        color = when {
          speaking -> StageGreen
          focused -> StageAccent
          else -> Color.White.copy(alpha = 0.12f)
        },
        shape = RoundedCornerShape(14.dp),
      )
      .clickable { onFocus(seat.speakerId) },
  ) {
    if (canPlay && videoSeat) {
      PopopxLivePlaybackSurface(
        segment = surfaceSegment,
        segmentKey = surfaceSeq,
        modifier = Modifier.fillMaxSize(),
      )
    }
    if (surfaceSegment == null) {
      Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        StageAvatar(seat.displayName.ifBlank { seat.speakerId }, 34)
        if (!profile.cameraEnabled) {
          Text(
            stringResource(MR.strings.popopx_stage_camera_off),
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 9.sp,
            maxLines = 1,
          )
        }
      }
    }
    Row(
      Modifier.align(Alignment.TopStart).padding(5.dp),
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      if (speaking) {
        Text(
          "LIVE",
          color = StageGreen,
          fontSize = 8.sp,
          fontWeight = FontWeight.Bold,
          modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(horizontal = 4.dp, vertical = 1.dp),
        )
      }
    }
    Row(
      Modifier.align(Alignment.TopEnd).padding(5.dp),
      horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      Icon(
        painterResource(if (seat.micMuted) MR.images.ic_mic_off else MR.images.ic_mic),
        null,
        Modifier.size(13.dp),
        tint = if (seat.micMuted) StagePink else Color.White.copy(alpha = 0.85f),
      )
      Icon(
        painterResource(if (seat.cameraEnabled) MR.images.ic_videocam else MR.images.ic_videocam_off),
        null,
        Modifier.size(13.dp),
        tint = if (seat.cameraEnabled) Color.White.copy(alpha = 0.85f) else StagePink,
      )
    }
    Column(
      Modifier
        .align(Alignment.BottomStart)
        .fillMaxWidth()
        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.68f))))
        .padding(horizontal = 5.dp, vertical = 4.dp),
    ) {
      Text(
        seat.displayName.ifBlank { seat.speakerId },
        color = Color.White,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        profileLabel,
        color = if (profile.ultraSaver) StageGold else Color.White.copy(alpha = 0.72f),
        fontSize = 8.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun StageSideDanmaku(messages: List<PopopxLiveChatMessage>, modifier: Modifier = Modifier) {
  val recent = messages.takeLast(7)
  Column(
    modifier
      .clip(RoundedCornerShape(14.dp))
      .background(Color.Black.copy(alpha = 0.28f))
      .padding(horizontal = 6.dp, vertical = 5.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Text(
      stringResource(MR.strings.popopx_live_title),
      color = StageAccent,
      fontSize = 9.sp,
      fontWeight = FontWeight.SemiBold,
      maxLines = 1,
    )
    if (recent.isEmpty()) {
      Text(
        stringResource(MR.strings.popopx_live_empty_chat),
        color = Color.White.copy(alpha = 0.45f),
        fontSize = 9.sp,
      )
    }
    recent.forEach { message ->
      Text(
        "${message.senderName}: ${message.text}",
        color = if (message.tipHighlight) StageGold else Color.White.copy(alpha = 0.88f),
        fontSize = 9.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun StageActionText(
  label: String,
  color: Color = Color.White,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier
      .heightIn(min = 28.dp)
      .clip(RoundedCornerShape(9.dp))
      .background(Color.White.copy(alpha = 0.14f))
      .clickable(onClick = onClick)
      .padding(horizontal = 7.dp, vertical = 4.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      label,
      color = color,
      fontSize = 10.sp,
      fontWeight = FontWeight.SemiBold,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      textAlign = TextAlign.Center,
    )
  }
}

@Composable
fun PopopxStagePanel(
  sessionId: String,
  snapshot: PopopxStageSnapshot,
  isHost: Boolean,
  localSpeakerId: String,
  localDisplayName: String,
  messages: List<PopopxLiveChatMessage>,
  playbackSegments: Map<String, ByteArray>,
  playbackSeq: Map<String, Int>,
  canPlay: Boolean,
  onlineViewerIds: Set<String> = emptySet(),
  beautySettings: PopopxLiveBeautySettings = PopopxLiveBeautySettings.OFF,
  beautyPreset: PopopxLiveBeautyPreset? = PopopxLiveBeautyPreset.forSettings(beautySettings),
  onBeautyChange: (PopopxLiveBeautySettings, PopopxLiveBeautyPreset?) -> Unit = { _, _ -> },
  modifier: Modifier = Modifier,
) {
  val hub = PopopxLiveRoomHub.shared
  var beautyExpanded by remember { mutableStateOf(false) }
  val localSeat = snapshot.seats.firstOrNull { it.speakerId == localSpeakerId }
  val waiting = snapshot.raisedHands.any { it.viewerId == localSpeakerId }
  val focusedSeat = snapshot.seats.firstOrNull { it.speakerId == (snapshot.focusedSpeakerId.ifBlank { snapshot.activeSpeakerId }) }
  val now = commerceNowMs()
  LiquidGlassSurface(
    modifier = modifier.fillMaxWidth(),
    cornerRadius = 18.dp,
    darkOverride = true,
    contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        StageChip(
          stringResource(if (snapshot.resolvedMode == PopopxStageMode.MEETING) MR.strings.popopx_stage_mode_meeting else MR.strings.popopx_stage_mode_multi_live),
          selected = true,
          onClick = {
            if (isHost) {
              hub.setStageMode(
                sessionId,
                if (snapshot.resolvedMode == PopopxStageMode.MEETING) PopopxStageMode.MULTI_SPEAKER_LIVE else PopopxStageMode.MEETING,
                now,
              )
            }
          },
          enabled = isHost,
        )
        Text(
          stringResource(MR.strings.popopx_stage_focus_hint),
          color = Color.White.copy(alpha = 0.55f),
          fontSize = 9.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        if (isHost) {
          StageChip(
            stringResource(MR.strings.popopx_stage_mode_title),
            selected = false,
            onClick = {
              hub.setStageMode(
                sessionId,
                if (snapshot.resolvedMode == PopopxStageMode.MEETING) PopopxStageMode.MULTI_SPEAKER_LIVE else PopopxStageMode.MEETING,
                now,
              )
            },
          )
        }
      }
      Row(
        Modifier.fillMaxWidth().height(176.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
      ) {
        PopopxStageGrid(
          snapshot = snapshot,
          playbackSegments = playbackSegments,
          playbackSeq = playbackSeq,
          canPlay = canPlay,
          localSpeakerId = localSpeakerId,
          onFocus = { sid -> hub.focusStageSpeaker(sessionId, sid) },
          modifier = Modifier.weight(1f).fillMaxHeight(),
        )
        StageSideDanmaku(messages, Modifier.width(104.dp).fillMaxHeight())
      }
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
      ) {
        if (localSeat != null) {
          StageChip(
            stringResource(if (localSeat.micMuted) MR.strings.popopx_live_mic_off else MR.strings.popopx_live_mic_on),
            selected = !localSeat.micMuted,
            onClick = { hub.toggleStageMic(sessionId, localSpeakerId, now) },
          )
          StageChip(
            stringResource(if (localSeat.cameraEnabled) MR.strings.popopx_stage_camera_on else MR.strings.popopx_stage_camera_off),
            selected = localSeat.cameraEnabled,
            onClick = { hub.toggleStageCamera(sessionId, localSpeakerId, now) },
          )
          StageChip(
            stringResource(MR.strings.popopx_stage_leave_seat),
            selected = false,
            onClick = { hub.leaveStageSeat(sessionId, localSpeakerId, now) },
          )
          LiveBeautyButton(
            settings = beautySettings,
            expanded = beautyExpanded,
            onClick = { beautyExpanded = !beautyExpanded },
            compact = true,
          )
        } else {
          StageChip(
            stringResource(if (waiting) MR.strings.popopx_stage_waiting_approval else MR.strings.popopx_stage_raise_hand),
            selected = waiting,
            enabled = !waiting,
            onClick = { hub.requestStage(sessionId, localSpeakerId, localDisplayName, now) },
          )
        }
      }
      if (beautyExpanded && localSeat != null) {
        LiveBeautyPanel(
          settings = beautySettings,
          preset = beautyPreset,
          onChange = onBeautyChange,
          onClose = { beautyExpanded = false },
          compact = true,
        )
      }
      if (isHost && focusedSeat != null && focusedSeat.speakerId != localSpeakerId) {
        Row(
          Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          StageActionText(
            stringResource(if (focusedSeat.micMuted) MR.strings.popopx_live_mic_on else MR.strings.popopx_live_mic_off),
            onClick = { hub.toggleStageMic(sessionId, focusedSeat.speakerId, now) },
            modifier = Modifier.weight(1f),
          )
          StageActionText(
            stringResource(if (focusedSeat.cameraEnabled) MR.strings.popopx_stage_camera_off else MR.strings.popopx_stage_camera_on),
            onClick = { hub.toggleStageCamera(sessionId, focusedSeat.speakerId, now) },
            modifier = Modifier.weight(1f),
          )
          StageActionText(
            stringResource(MR.strings.popopx_stage_remove),
            color = StagePink,
            onClick = { hub.removeStageSpeaker(sessionId, focusedSeat.speakerId, now) },
            modifier = Modifier.weight(1f),
          )
        }
      }
      if (isHost && snapshot.raisedHands.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            stringResource(MR.strings.popopx_stage_raised_hands),
            color = StageGold,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
          )
          snapshot.raisedHands.take(4).forEach { hand ->
            Row(
              Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
              Icon(painterResource(MR.images.ic_waving_hand), null, Modifier.size(14.dp), tint = StageGold)
              Text(
                hand.displayName.ifBlank { hand.viewerId },
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
              )
              StageActionText(stringResource(MR.strings.popopx_stage_approve), color = StageGreen, onClick = {
                hub.approveStageRequest(sessionId, hand.viewerId, now)
              })
              StageActionText(stringResource(MR.strings.popopx_stage_decline), color = Color.White.copy(alpha = 0.75f), onClick = {
                hub.declineStageRequest(sessionId, hand.viewerId, now)
              })
            }
          }
        }
      }
      if (isHost) {
        val invitedIds = onlineViewerIds.filter { id ->
          id.isNotBlank() && snapshot.seats.none { it.speakerId == id } && snapshot.raisedHands.none { it.viewerId == id }
        }.take(6)
        if (invitedIds.isNotEmpty()) {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
              stringResource(MR.strings.popopx_stage_online_members),
              color = Color.White.copy(alpha = 0.75f),
              fontSize = 10.sp,
              fontWeight = FontWeight.SemiBold,
            )
            Row(
              Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
              horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
              invitedIds.forEach { viewerId ->
                StageActionText(
                  stringResource(MR.strings.popopx_stage_invite) + " " + viewerId.removePrefix("viewer.").take(10),
                  onClick = {
                    hub.inviteStageSpeaker(sessionId, viewerId, viewerId.removePrefix("viewer.").take(16), now)
                  },
                )
              }
            }
          }
        }
      }
    }
  }
}
