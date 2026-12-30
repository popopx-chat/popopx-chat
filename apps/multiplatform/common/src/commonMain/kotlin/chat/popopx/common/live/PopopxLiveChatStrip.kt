package chat.popopx.common.live

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay

/** Live-room card shown in the chat/group/channel where the broadcast was started (and for Discover rooms). */
@Composable
fun PopopxLiveChatStrip(chatInfo: ChatInfo) {
  val hub = PopopxLiveRoomHub.shared
  var tick by remember { mutableStateOf(0) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      tick++
    }
  }
  val rooms = remember(tick) {
    val targetIds = setOf(chatInfo.id, chatInfo.apiId.toString())
    hub.activeRooms().filter { room ->
      val cfg = room.config
      when (cfg.targetKind) {
        "discover" -> false
        else -> cfg.targetId in targetIds
      }
    }
  }
  if (rooms.isEmpty()) return
  Column(
    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    rooms.forEach { room ->
      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        darkOverride = true,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
      ) {
        Row(
          Modifier.fillMaxWidth().clickable {
            ModalManager.fullscreen.showCustomModal { close ->
              LiveViewerSheet(sessionId = room.config.sessionId, close = close)
            }
          },
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Box(
            Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF7C8CFF).copy(alpha = 0.25f)),
            contentAlignment = Alignment.Center,
          ) {
            Icon(painterResource(MR.images.ic_videocam_filled), null, Modifier.size(18.dp), tint = Color(0xFF7C8CFF))
          }
          Column(Modifier.weight(1f)) {
            Text(
              room.config.title,
              color = Color.White,
              fontSize = 13.sp,
              fontWeight = FontWeight.SemiBold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              room.config.hostName + " · " + stringResource(MR.strings.popopx_live_viewers, room.viewerCount),
              color = Color.White.copy(alpha = 0.62f),
              fontSize = 11.sp,
            )
          }
          Text(
            stringResource(MR.strings.popopx_live_title),
            color = Color(0xFFFF5C8A),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
          )
        }
      }
    }
  }
}
