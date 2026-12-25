package chat.popopx.common.mesh

import chat.popopx.common.invite.PopopxMeshFingerprint

/** Transport currently carrying one direct chat window. */
enum class PopopxChatTransport {
  ONLINE,
  MESH_NEARBY,
  OFFLINE,
  ;

  val isNearbyMesh: Boolean get() = this == MESH_NEARBY
}

data class PopopxChannelRouteInput(
  val networkOnline: Boolean,
  val relayReachable: Boolean,
  val boundMeshFingerprint: String?,
  val meshPeerInRange: Boolean,
  val meshBridgeUplink: Boolean = false,
)

/**
 * Zero-confirmation online-to-mesh fallback rule:
 * - online + SMP relay reachable -> always ONLINE (network recovery switches back automatically);
 * - offline or relay unreachable + contact has a valid scanned `mesh_fp` + (peer is in BLE range
 *   or another neighbour / live reverse bridge can carry a bridge uplink) -> MESH_NEARBY in the
 *   same chat window, with no prompt;
 * - otherwise OFFLINE.
 */
object PopopxChannelRoutingPolicy {
  fun route(input: PopopxChannelRouteInput): PopopxChatTransport {
    if (input.networkOnline && input.relayReachable) return PopopxChatTransport.ONLINE
    val fingerprint = PopopxMeshFingerprint.normalize(input.boundMeshFingerprint)
    return if (fingerprint != null && (input.meshPeerInRange || input.meshBridgeUplink)) {
      PopopxChatTransport.MESH_NEARBY
    } else {
      PopopxChatTransport.OFFLINE
    }
  }

  /** The input row reads the persisted contact-link table for the direct chat's contact. */
  fun routeForContact(
    networkOnline: Boolean,
    relayReachable: Boolean,
    links: List<PopopxMeshContactLink>,
    peerInRange: (String) -> Boolean,
  ): PopopxChatTransport {
    val fingerprint = links
      .sortedByDescending { it.updatedAtMillis }
      .firstNotNullOfOrNull { PopopxMeshFingerprint.normalize(it.meshFingerprint) }
    val inRange = fingerprint != null && peerInRange(fingerprint)
    return route(
      PopopxChannelRouteInput(
        networkOnline = networkOnline,
        relayReachable = relayReachable,
        boundMeshFingerprint = fingerprint,
        meshPeerInRange = inRange,
      ),
    )
  }
}
