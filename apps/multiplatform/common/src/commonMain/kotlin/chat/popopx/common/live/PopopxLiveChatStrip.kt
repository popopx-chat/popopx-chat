package chat.popopx.common.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay

/** Pure model for the pinned live/stage card so its transitions can be unit-tested without Compose. */
data class PopopxLivePinnedCard(
  val sessionId: String,
  val title: String,
  val hostName: String,
  val hostInitial: String,
  val speakerInitials: List<String>,
  val seatCount: Int,
  val viewerCount: Int,
  val entrancePoints: Int,
  val stageMode: PopopxStageMode,
  val active: Boolean,
)

object PopopxLivePinnedCardModel {
  fun initialOf(name: String): String =
    name.trim().take(1).uppercase().ifEmpty { "?" }

  fun matches(
    config: PopopxLiveSessionConfig,
    targetIds: Set<String>,
    groupId: Long = 0L,
  ): Boolean {
    if (config.targetKind == "discover") return false
    if (groupId > 0L) return config.groupId == groupId || config.targetId in targetIds
    return config.targetId in targetIds
  }

  fun from(room: PopopxLiveRoomSnapshot): PopopxLivePinnedCard? {
    if (!room.active || room.endedAtMs != null) return null
    val cfg = room.config
    val stage = room.stage
    val seats = stage?.seats.orEmpty()
    val hostSeat = seats.firstOrNull { it.isHost }
    val hostName = hostSeat?.displayName?.takeIf { it.isNotBlank() } ?: cfg.hostName
    val coSpeakerInitials = seats
      .filterNot { it.isHost || it.speakerId == cfg.hostId }
      .take(3)
      .map { initialOf(it.displayName.ifBlank { it.speakerId }) }
    return PopopxLivePinnedCard(
      sessionId = cfg.sessionId,
      title = cfg.title,
      hostName = hostName,
      hostInitial = initialOf(hostName),
      speakerInitials = coSpeakerInitials,
      seatCount = seats.size.coerceAtLeast(1),
      viewerCount = room.viewerCount,
      entrancePoints = cfg.entranceCost,
      stageMode = stage?.resolvedMode ?: cfg.resolvedStageMode,
      active = true,
    )
  }

  fun cardsFor(
    rooms: List<PopopxLiveRoomSnapshot>,
    targetIds: Set<String>,
    groupId: Long = 0L,
    sessionIds: Set<String> = emptySet(),
  ): List<PopopxLivePinnedCard> = rooms
    .filter { it.config.sessionId in sessionIds || matches(it.config, targetIds, groupId) }
    .mapNotNull { from(it) }
}

@Composable
private fun PinnedAvatar(initial: String, tint: Color, modifier: Modifier = Modifier) {
  Box(
    modifier
      .size(26.dp)
      .clip(CircleShape)
      .background(tint.copy(alpha = 0.28f))
      .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape),
    contentAlignment = Alignment.Center,
  ) {
    Text(initial, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
  }
}

/** Pinned dynamic live/stage card shown at the top of the group/chat/channel message stream. */
@Composable
fun PopopxLiveChatStrip(chatInfo: ChatInfo) {
  val hub = PopopxLiveRoomHub.shared
  val groupId = (chatInfo as? ChatInfo.Group)?.groupInfo?.groupId ?: 0L
  var tick by remember { mutableStateOf(0) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      tick++
    }
  }
  val cards = remember(tick, chatInfo) {
    val targetIds = setOf(chatInfo.id, chatInfo.apiId.toString(), "#$groupId")
    val sessionIds = hub.sessionIdsForChat(chatInfo.id)
    PopopxLivePinnedCardModel.cardsFor(hub.activeRooms(), targetIds, groupId, sessionIds)
  }
  if (cards.isEmpty()) return
  Column(
    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    cards.forEach { card ->
      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        darkOverride = true,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
      ) {
        Row(
          Modifier.fillMaxWidth().clickable {
            ModalManager.fullscreen.showCustomModal { close ->
              LiveViewerSheet(sessionId = card.sessionId, close = close)
            }
          },
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
            PinnedAvatar(card.hostInitial, Color(0xFFFF5C8A))
            card.speakerInitials.forEach { initial ->
              PinnedAvatar(initial, Color(0xFF7C8CFF))
            }
          }
          Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
              Icon(
                painterResource(
                  if (card.stageMode == PopopxStageMode.MEETING) MR.images.ic_group_filled else MR.images.ic_videocam_filled,
                ),
                null,
                Modifier.size(13.dp),
                tint = Color(0xFF7C8CFF),
              )
              Text(
                card.title,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
              )
            }
            Text(
              card.hostName + " · " + stringResource(MR.strings.popopx_live_viewers, card.viewerCount) +
                " · " + stringResource(if (card.stageMode == PopopxStageMode.MEETING) MR.strings.popopx_stage_mode_meeting else MR.strings.popopx_stage_mode_multi_live),
              color = Color.White.copy(alpha = 0.62f),
              fontSize = 11.sp,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            if (card.entrancePoints > 0) {
              Text(
                stringResource(MR.strings.popopx_stage_pinned_entrance, card.entrancePoints),
                color = Color(0xFFFFD166),
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
              )
            }
          }
          Box(
            Modifier
              .clip(RoundedCornerShape(12.dp))
              .background(PopopxBrand)
              .padding(horizontal = 9.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              stringResource(MR.strings.popopx_stage_join),
              color = PopopxOnBrand,
              fontSize = 11.sp,
              fontWeight = FontWeight.SemiBold,
            )
          }
        }
      }
    }
  }
}
