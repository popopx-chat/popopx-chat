package chat.popopx.common.views.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import chat.popopx.common.invite.PopopxMeshFingerprint
import chat.popopx.common.mesh.PopopxBridgeIncomingChats
import chat.popopx.common.mesh.PopopxBridgeIncomingStatus
import chat.popopx.common.mesh.PopopxChatTransport
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxMeshBoundChatPolicy
import chat.popopx.common.mesh.PopopxMeshBoundChatState
import chat.popopx.common.mesh.PopopxMeshContactLink
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxReverseMeshRuntime
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

data class PopopxMeshChatBinding(
  val meshEnabled: Boolean = false,
  val links: List<PopopxMeshContactLink> = emptyList(),
  val route: PopopxChatTransport = PopopxChatTransport.ONLINE,
  val peerInRange: Boolean = false,
) {
  fun stateFor(chatInfo: ChatInfo?): PopopxMeshBoundChatState =
    PopopxMeshBoundChatPolicy.stateFor(chatInfo, meshEnabled, links, route, peerInRange)
}

@Composable
fun rememberPopopxMeshChatBinding(chatInfo: ChatInfo?, chatModel: ChatModel): PopopxMeshChatBinding {
  val meshEnabled by PopopxMeshKillSwitch.shared.isEnabled.collectAsState()
  val contactId = (chatInfo as? ChatInfo.Direct)?.contact?.contactId
  var links by remember { mutableStateOf<List<PopopxMeshContactLink>>(emptyList()) }
  var route by remember { mutableStateOf(PopopxChatTransport.ONLINE) }
  var peerInRange by remember { mutableStateOf(false) }
  LaunchedEffect(chatInfo?.id, contactId, meshEnabled) {
    if (contactId == null || !meshEnabled) {
      links = emptyList()
      route = PopopxChatTransport.ONLINE
      peerInRange = false
      return@LaunchedEffect
    }
    while (isActive) {
      try {
        val freshLinks = PopopxMeshContactLinkStore(PopopxMeshSecretStore()).forContact(contactId)
        val online = PopopxDirectMeshChat.networkOnline(chatModel.networkInfo.value)
        val engine = PopopxMeshKillSwitch.shared.engine()
        val bridgeUplinkAvailable = !online &&
          (runCatching { PopopxReverseMeshRuntime.shared.hasActiveReverseBridge() }.getOrDefault(false) ||
            runCatching { engine?.hasMeshNeighbour() == true }.getOrDefault(false))
        val routeValue = PopopxDirectMeshChat.routeForContact(
          online,
          online,
          freshLinks,
          bridgeUplinkAvailable = bridgeUplinkAvailable,
        ) { fingerprint ->
          engine?.isFingerprintInRange(fingerprint) == true
        }
        val fingerprint =
          PopopxMeshBoundChatPolicy.newestValidLink(contactId, freshLinks)?.meshFingerprint?.let {
            PopopxMeshFingerprint.normalize(it)
          }
        val inRange = fingerprint != null && engine?.isFingerprintInRange(fingerprint) == true
        links = freshLinks
        route = routeValue
        peerInRange = inRange
      } catch (e: Throwable) {
        links = emptyList()
        route = PopopxChatTransport.ONLINE
        peerInRange = false
      }
      delay(1_500)
    }
  }
  return PopopxMeshChatBinding(meshEnabled, links, route, peerInRange)
}

/** Reactive status of a synthetic bridge chat; deliberately returns null for ordinary contacts. */
@Composable
fun rememberPopopxBridgeIncomingStatus(contactId: Long?): PopopxBridgeIncomingStatus? {
  val id = contactId?.takeIf { it > 0L } ?: return null
  if (!PopopxBridgeIncomingChats.isBridgeIncoming(id)) return null
  val expiresAt = PopopxBridgeIncomingChats.replyBeaconExpiresAt(id)
  var status by remember(id) {
    mutableStateOf(PopopxBridgeIncomingChats.status(id, System.currentTimeMillis()))
  }
  LaunchedEffect(id, expiresAt) {
    val now = System.currentTimeMillis()
    status = PopopxBridgeIncomingChats.status(id, now)
    if (expiresAt != null && expiresAt > now) {
      delay(expiresAt - now)
      status = PopopxBridgeIncomingChats.status(id, System.currentTimeMillis())
    }
  }
  return status
}
