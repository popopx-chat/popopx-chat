package chat.popopx.common.mesh

import chat.popopx.common.invite.PopopxMeshFingerprint
import chat.popopx.common.model.ChatInfo

data class PopopxMeshBoundChatState(
  val meshBound: Boolean,
  val composerVisible: Boolean,
  val composerEnabled: Boolean,
  val preferMeshTransport: Boolean,
  val showBleStatus: Boolean,
  val suppressConnectPrompt: Boolean,
)

/**
 * Decides how a Direct chat behaves when the contact already owns a durable mesh binding and the
 * mesh master switch is on. A missing or deleted SMP connection must not hide the composer or turn
 * a plain-text send into an API error: the bound chat can type and send over the nearby/cross-bridge
 * mesh path while the SMP link recovers.
 */
object PopopxMeshBoundChatPolicy {
  fun newestValidLink(links: List<PopopxMeshContactLink>): PopopxMeshContactLink? =
    links
      .filter { PopopxMeshFingerprint.normalize(it.meshFingerprint) != null }
      .maxByOrNull { it.updatedAtMillis }

  fun newestValidLink(contactId: Long, links: List<PopopxMeshContactLink>): PopopxMeshContactLink? {
    if (contactId <= 0L) return null
    return newestValidLink(links.filter { it.contactId == contactId })
  }

  fun isMeshBound(meshEnabled: Boolean, contactId: Long, links: List<PopopxMeshContactLink>): Boolean =
    meshEnabled && newestValidLink(contactId, links) != null

  /**
   * Picks the SMP identity stored beside a scanned mesh fingerprint. A contact prepared from a contact
   * address link can arrive with a blank `contactLink`; the plan's full connection link still carries
   * the SMP header, so whichever candidate parses wins.
   */
  fun meshLinkSmpIdentity(contactLink: String?, fallbackLink: String?): String? {
    val candidates = listOfNotNull(contactLink, fallbackLink)
      .map { it.trim() }
      .filter { it.isNotEmpty() }
    return candidates.firstOrNull { PopopxMeshBridgeHeaderBuilder.header(it) != null }
      ?: candidates.firstOrNull()
  }

  fun smpSendable(chatInfo: ChatInfo?): Boolean {
    val contact = (chatInfo as? ChatInfo.Direct)?.contact ?: return false
    return contact.active &&
      contact.sndReady &&
      !contact.sendMsgToConnect &&
      !contact.nextAcceptContactRequest &&
      contact.activeConn?.connDisabled != true &&
      contact.activeConn?.connectionStats?.ratchetSyncSendProhibited != true
  }

  fun stateFor(
    chatInfo: ChatInfo?,
    meshEnabled: Boolean,
    links: List<PopopxMeshContactLink>,
    route: PopopxChatTransport = PopopxChatTransport.OFFLINE,
    peerInRange: Boolean = false,
  ): PopopxMeshBoundChatState {
    val contact = (chatInfo as? ChatInfo.Direct)?.contact
    if (contact == null) {
      return PopopxMeshBoundChatState(
        meshBound = false,
        composerVisible = true,
        composerEnabled = chatInfo != null,
        preferMeshTransport = false,
        showBleStatus = false,
        suppressConnectPrompt = false,
      )
    }
    val bound = isMeshBound(meshEnabled, contact.contactId, links)
    val smpSendable = smpSendable(chatInfo)
    val preferMesh = bound && (!smpSendable || route != PopopxChatTransport.ONLINE || peerInRange)
    val replacedByConnectFlow =
      (contact.nextConnectPrepared && contact.preparedContact != null) || contact.nextAcceptContactRequest
    return PopopxMeshBoundChatState(
      meshBound = bound,
      composerVisible = bound || !replacedByConnectFlow,
      composerEnabled = bound || smpSendable,
      preferMeshTransport = preferMesh,
      showBleStatus = bound && preferMesh,
      suppressConnectPrompt = bound,
    )
  }
}
