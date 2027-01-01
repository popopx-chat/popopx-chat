package chat.popopx.common.live

import chat.popopx.common.commerce.PopopxTipLeaderboardEntry
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.media.pipeline.PopopxSegmentIndex
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

interface PopopxLiveTransport {
  fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String = "", targetId: String = "")
  suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String?
  suspend fun downloadSegment(locator: String): ByteArray?
}

@Serializable
data class PopopxLiveTransportFrame(
  val op: String,
  val sessionId: String,
  val origin: String = "",
  val payload: String = "",
  val frameId: String = "",
  val sentAtMs: Long = 0L,
  val seq: Long = 0L,
  val timestampMs: Long = 0L,
  val target: String = "",
)

@Serializable
data class PopopxLiveXftpNodeRef(
  val id: String = "",
  val address: String = "",
)

@Serializable
data class PopopxLiveAnnouncement(
  val version: Int = 1,
  val config: PopopxLiveSessionConfig,
  val contentKey: String,
  val signingPublicKey: String,
  val createdAtMs: Long = 0L,
  val liveId: String = "",
  val epochStartMs: Long = 0L,
  val segmentRootKey: String = "",
  val signature: String = "",
  val xftpNodeId: String = "",
  val xftpNodeAddress: String = "",
  val xftpFallbackNodes: List<PopopxLiveXftpNodeRef> = emptyList(),
) {
  val deterministic: Boolean
    get() = liveId.isNotBlank() && epochStartMs > 0L && segmentRootKey.isNotBlank()

  val hasXftpNode: Boolean
    get() = xftpNodeId.isNotBlank() && xftpNodeAddress.isNotBlank() && isSafeXftpField(xftpNodeId) && isSafeXftpField(xftpNodeAddress)

  private fun hasDeterministicFields(): Boolean =
    liveId.isNotBlank() || epochStartMs > 0L || segmentRootKey.isNotBlank()

  private fun hasXftpFields(): Boolean =
    xftpNodeId.isNotBlank() || xftpNodeAddress.isNotBlank() || xftpFallbackNodes.isNotEmpty()

  private fun safeFallbacks(): List<PopopxLiveXftpNodeRef> =
    xftpFallbackNodes.take(MAX_ANNOUNCEMENT_FALLBACK_NODES)
      .filter { it.id.isNotBlank() && it.address.isNotBlank() && isSafeXftpField(it.id) && isSafeXftpField(it.address) }

  fun canonical(): ByteArray = buildString {
    append("popopx.live.announcement.v1|")
    append(version).append('|')
    append(PopopxLiveTransportWire.json.encodeToString(PopopxLiveSessionConfig.serializer(), config)).append('|')
    append(contentKey).append('|')
    append(signingPublicKey)
    if (hasDeterministicFields()) {
      append('|').append(liveId).append('|').append(epochStartMs).append('|').append(segmentRootKey)
    }
    if (hasXftpFields()) {
      append("|xftp|").append(xftpNodeId).append('|').append(xftpNodeAddress)
      for (fallback in xftpFallbackNodes) {
        append('|').append(fallback.id).append('|').append(fallback.address)
      }
    }
  }.encodeToByteArray()

  fun validate(): Boolean {
    val deterministicShape = !hasDeterministicFields() ||
      (liveId.isNotBlank() && epochStartMs > 0L && base64UrlDecode(segmentRootKey)?.size == 32)
    val xftpShape = !hasXftpFields() || (
      hasXftpNode &&
        xftpNodeAddress.startsWith("xftp://") &&
        xftpFallbackNodes.size <= MAX_ANNOUNCEMENT_FALLBACK_NODES &&
        safeFallbacks().size == xftpFallbackNodes.size &&
        xftpFallbackNodes.all { it.address.startsWith("xftp://") }
      )
    return version == 1 &&
      config.validate().isEmpty() &&
      base64UrlDecode(contentKey)?.size == 32 &&
      base64UrlDecode(signingPublicKey)?.size == 32 &&
      signature.isNotBlank() &&
      deterministicShape &&
      xftpShape
  }

  companion object {
    const val MAX_ANNOUNCEMENT_FALLBACK_NODES = 4
    private fun isSafeXftpField(value: String): Boolean =
      value.isNotBlank() && value.length <= 512 && value.none { it == '|' || it == '\n' || it == '\r' || it.isWhitespace() }
  }
}

@Serializable
data class PopopxDeterministicLocatorHint(
  val address: String,
  val locator: String,
  val atMs: Long = 0L,
  val trackId: String = "",
)

@Serializable
data class PopopxLiveHintBatch(
  val hints: List<PopopxDeterministicLocatorHint> = emptyList(),
)

@Serializable
data class PopopxLiveStateSync(
  val active: Boolean,
  val viewerCount: Int,
  val onlineViewerIds: Set<String> = emptySet(),
  val messages: List<PopopxLiveChatMessage> = emptyList(),
  val segments: List<PopopxSegmentIndex> = emptyList(),
  val totalLikes: Long = 0L,
  val totalTips: Int = 0,
  val leaderboard: List<PopopxTipLeaderboardEntry> = emptyList(),
  val cues: List<PopopxActionCueSnapshot> = emptyList(),
  val activeCue: PopopxActionCueSnapshot? = null,
  val latestActionTip: PopopxLiveActionTipPayload? = null,
  val endedAtMs: Long? = null,
  val effectiveQualityWire: String = "",
  val stage: PopopxStageSnapshot? = null,
  /** Tiny address->opaque XFTP locator bindings piggybacked on heartbeats (never per-segment index frames). */
  val locatorHints: List<PopopxDeterministicLocatorHint> = emptyList(),
)

@Serializable
data class PopopxLivePresenceFrame(
  val viewerId: String,
  val viewerName: String = "",
  val sessionId: String = "",
  val seq: Long = 0L,
  val timestampMs: Long = 0L,
)

@Serializable
data class PopopxLiveSyncRequest(
  val sessionId: String,
  val viewerId: String,
  val viewerName: String = "",
  val requestId: String = "",
  val sentAtMs: Long = 0L,
  val clientLatestSeq: Int = -1,
)

@Serializable
data class PopopxLiveSyncResponse(
  val sessionId: String,
  val viewerId: String = "",
  val requestId: String = "",
  val epochStartMs: Long = 0L,
  val fileIndex: Int = -1,
  val latestSeq: Int = -1,
  val stateSeq: Long = 0L,
  val locatorHints: List<PopopxDeterministicLocatorHint> = emptyList(),
  val segments: List<PopopxSegmentIndex> = emptyList(),
  val atMs: Long = 0L,
)

object PopopxLiveTransportWire {
  const val PREFIX = "PPXLV1:"
  const val BATCH_PREFIX = "PPXLV1B:"
  private const val SEAL_AAD_PREFIX = "popopx.live.transport.v1"
  internal val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun isCarrier(text: String): Boolean {
    val trimmed = text.trim()
    return trimmed.startsWith(PREFIX) || trimmed.startsWith(BATCH_PREFIX)
  }

  fun encodeFrame(frame: PopopxLiveTransportFrame): String =
    PREFIX + json.encodeToString(frame)

  fun encodeFrameBatch(frames: List<PopopxLiveTransportFrame>): String =
    BATCH_PREFIX + json.encodeToString(ListSerializer(PopopxLiveTransportFrame.serializer()), frames)

  fun decodeFrames(text: String): List<PopopxLiveTransportFrame> {
    val trimmed = text.trim()
    return when {
      trimmed.startsWith(BATCH_PREFIX) -> {
        val body = trimmed.removePrefix(BATCH_PREFIX)
        runCatching {
          json.decodeFromString(ListSerializer(PopopxLiveTransportFrame.serializer()), body)
        }.getOrNull()?.filter { it.op.isNotBlank() && it.sessionId.isNotBlank() } ?: emptyList()
      }
      trimmed.startsWith(PREFIX) -> {
        val frame = decodeFrameBody(trimmed.removePrefix(PREFIX))
        if (frame != null) listOf(frame) else emptyList()
      }
      else -> emptyList()
    }
  }

  fun decodeFrame(text: String): PopopxLiveTransportFrame? = decodeFrames(text).singleOrNull()

  private fun decodeFrameBody(body: String): PopopxLiveTransportFrame? {
    val trimmed = body.trim()
    val frame = if (trimmed.startsWith("{")) {
      runCatching {
        json.decodeFromString(PopopxLiveTransportFrame.serializer(), trimmed)
      }.getOrNull()
    } else {
      val raw = base64UrlDecode(trimmed) ?: return null
      runCatching {
        json.decodeFromString(PopopxLiveTransportFrame.serializer(), raw.decodeToString())
      }.getOrNull()
    }
    return frame?.takeIf { it.op.isNotBlank() && it.sessionId.isNotBlank() }
  }

  fun sealPayload(contentKey: ByteArray, sessionId: String, op: String, plaintext: ByteArray): String? =
    PopopxLiveWire.sealJson(contentKey, "$SEAL_AAD_PREFIX|$sessionId|$op", plaintext)

  fun openPayload(contentKey: ByteArray, sessionId: String, op: String, encoded: String): ByteArray? =
    PopopxLiveWire.openJson(contentKey, "$SEAL_AAD_PREFIX|$sessionId|$op", encoded)

  fun encodeAnnouncement(
    config: PopopxLiveSessionConfig,
    contentKey: ByteArray,
    signingPrivateKey: ByteArray,
    signingPublicKey: ByteArray,
    createdAtMs: Long,
    liveId: String = config.sessionId,
    epochStartMs: Long = createdAtMs,
    segmentRootKey: ByteArray = contentKey,
    xftpNode: PopopxXftpNode? = null,
    xftpFallbackNodes: List<PopopxXftpNode> = emptyList(),
  ): PopopxLiveTransportFrame? {
    val primaryRef = xftpNode?.takeIf { it.id.isNotBlank() && it.address.isNotBlank() && it.address.startsWith("xftp://") }
    val fallbackRefs = if (primaryRef == null) emptyList() else xftpFallbackNodes
      .filter { it.id != primaryRef.id && it.id.isNotBlank() && it.address.isNotBlank() && it.address.startsWith("xftp://") }
      .take(PopopxLiveAnnouncement.MAX_ANNOUNCEMENT_FALLBACK_NODES)
      .map { PopopxLiveXftpNodeRef(it.id, it.address) }
    val unsigned = PopopxLiveAnnouncement(
      config = config,
      contentKey = base64UrlEncode(contentKey),
      signingPublicKey = base64UrlEncode(signingPublicKey),
      createdAtMs = createdAtMs,
      liveId = liveId,
      epochStartMs = epochStartMs,
      segmentRootKey = base64UrlEncode(segmentRootKey),
      xftpNodeId = primaryRef?.id.orEmpty(),
      xftpNodeAddress = primaryRef?.address.orEmpty(),
      xftpFallbackNodes = fallbackRefs,
    )
    val signature = ed25519Sign(signingPrivateKey, unsigned.canonical()) ?: return null
    val signed = unsigned.copy(signature = base64UrlEncode(signature))
    val payload = base64UrlEncode(json.encodeToString(signed).encodeToByteArray())
    return PopopxLiveTransportFrame(
      op = "announce",
      sessionId = config.sessionId,
      payload = payload,
      frameId = popopxLiveNewId("ann"),
      sentAtMs = createdAtMs,
    )
  }

  fun decodeAnnouncement(frame: PopopxLiveTransportFrame): PopopxLiveAnnouncement? {
    if (frame.op != "announce") return null
    val raw = base64UrlDecode(frame.payload) ?: return null
    val announcement = runCatching {
      json.decodeFromString(PopopxLiveAnnouncement.serializer(), raw.decodeToString())
    }.getOrNull() ?: return null
    if (!announcement.validate() || announcement.config.sessionId != frame.sessionId) return null
    val publicKey = base64UrlDecode(announcement.signingPublicKey) ?: return null
    val signature = base64UrlDecode(announcement.signature) ?: return null
    if (!ed25519Verify(publicKey, announcement.canonical(), signature)) return null
    return announcement
  }

  fun sealState(contentKey: ByteArray, sessionId: String, state: PopopxLiveStateSync): String? =
    sealPayload(contentKey, sessionId, "state", json.encodeToString(PopopxLiveStateSync.serializer(), state).encodeToByteArray())

  fun openState(contentKey: ByteArray, sessionId: String, payload: String): PopopxLiveStateSync? {
    val raw = openPayload(contentKey, sessionId, "state", payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLiveStateSync.serializer(), raw.decodeToString())
    }.getOrNull()
  }

  fun sealIndex(contentKey: ByteArray, sessionId: String, index: PopopxSegmentIndex): String? =
    sealPayload(contentKey, sessionId, "index", json.encodeToString(PopopxSegmentIndex.serializer(), index).encodeToByteArray())

  fun openIndex(contentKey: ByteArray, sessionId: String, payload: String): PopopxSegmentIndex? {
    val raw = openPayload(contentKey, sessionId, "index", payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxSegmentIndex.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.sessionId == sessionId }
  }

  fun sealHints(contentKey: ByteArray, sessionId: String, batch: PopopxLiveHintBatch): String? =
    sealPayload(contentKey, sessionId, "hint", json.encodeToString(PopopxLiveHintBatch.serializer(), batch).encodeToByteArray())

  fun openHints(contentKey: ByteArray, sessionId: String, payload: String): PopopxLiveHintBatch? {
    val raw = openPayload(contentKey, sessionId, "hint", payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLiveHintBatch.serializer(), raw.decodeToString())
    }.getOrNull()
  }

  fun sealPresence(contentKey: ByteArray, sessionId: String, op: String, presence: PopopxLivePresenceFrame): String? =
    sealPayload(contentKey, sessionId, op, json.encodeToString(PopopxLivePresenceFrame.serializer(), presence).encodeToByteArray())

  fun openPresence(contentKey: ByteArray, sessionId: String, op: String, payload: String): PopopxLivePresenceFrame? {
    val raw = openPayload(contentKey, sessionId, op, payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLivePresenceFrame.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.viewerId.isNotBlank() && (it.sessionId.isBlank() || it.sessionId == sessionId) }
  }

  fun sealSyncRequest(
    contentKey: ByteArray,
    sessionId: String,
    request: PopopxLiveSyncRequest,
  ): String? = sealPayload(
    contentKey,
    sessionId,
    PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ,
    json.encodeToString(PopopxLiveSyncRequest.serializer(), request).encodeToByteArray(),
  )

  fun openSyncRequest(
    contentKey: ByteArray,
    sessionId: String,
    payload: String,
  ): PopopxLiveSyncRequest? {
    val raw = openPayload(contentKey, sessionId, PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ, payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLiveSyncRequest.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.sessionId == sessionId && it.viewerId.isNotBlank() }
  }

  fun sealSyncResponse(
    contentKey: ByteArray,
    sessionId: String,
    response: PopopxLiveSyncResponse,
  ): String? = sealPayload(
    contentKey,
    sessionId,
    PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP,
    json.encodeToString(PopopxLiveSyncResponse.serializer(), response).encodeToByteArray(),
  )

  fun openSyncResponse(
    contentKey: ByteArray,
    sessionId: String,
    payload: String,
  ): PopopxLiveSyncResponse? {
    val raw = openPayload(contentKey, sessionId, PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP, payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLiveSyncResponse.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.sessionId == sessionId && it.fileIndex >= -1 }
  }

  fun sealLike(contentKey: ByteArray, sessionId: String, frame: PopopxLiveLikeFrame): String? =
    sealPayload(contentKey, sessionId, "like", constExpr(frame).encodeToByteArray())

  private fun constExpr(frame: PopopxLiveLikeFrame): String = json.encodeToString(PopopxLiveLikeFrame.serializer(), frame)

  fun openLike(contentKey: ByteArray, sessionId: String, payload: String): PopopxLiveLikeFrame? {
    val raw = openPayload(contentKey, sessionId, "like", payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLiveLikeFrame.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.sessionId == sessionId }
  }

  fun sealConfig(contentKey: ByteArray, sessionId: String, config: PopopxLiveSessionConfig): String? =
    sealPayload(contentKey, sessionId, "config", json.encodeToString(PopopxLiveSessionConfig.serializer(), config).encodeToByteArray())

  fun openConfig(contentKey: ByteArray, sessionId: String, payload: String): PopopxLiveSessionConfig? {
    val raw = openPayload(contentKey, sessionId, "config", payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLiveSessionConfig.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.sessionId == sessionId && it.validate().isEmpty() }
  }

  fun sealEnd(contentKey: ByteArray, sessionId: String, endedAtMs: Long): String? =
    sealPayload(contentKey, sessionId, "end", endedAtMs.toString().encodeToByteArray())

  fun openEnd(contentKey: ByteArray, sessionId: String, payload: String): Long? =
    openPayload(contentKey, sessionId, "end", payload)?.decodeToString()?.toLongOrNull()

  fun sealPeer(contentKey: ByteArray, sessionId: String, advert: PopopxLivePeerAdvert): String? =
    sealPayload(contentKey, sessionId, "peer", json.encodeToString(PopopxLivePeerAdvert.serializer(), advert).encodeToByteArray())

  fun openPeer(contentKey: ByteArray, sessionId: String, payload: String): PopopxLivePeerAdvert? {
    val raw = openPayload(contentKey, sessionId, "peer", payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxLivePeerAdvert.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.peerId.isNotBlank() }
  }

  fun sealStageAction(contentKey: ByteArray, sessionId: String, action: PopopxStageAction): String? =
    sealPayload(contentKey, sessionId, "stage", json.encodeToString(PopopxStageAction.serializer(), action).encodeToByteArray())

  fun openStageAction(contentKey: ByteArray, sessionId: String, payload: String): PopopxStageAction? {
    val raw = openPayload(contentKey, sessionId, "stage", payload) ?: return null
    return runCatching {
      json.decodeFromString(PopopxStageAction.serializer(), raw.decodeToString())
    }.getOrNull()?.takeIf { it.action.isNotBlank() && it.actorId.isNotBlank() }
  }

  fun sealTipBundle(contentKey: ByteArray, sessionId: String, tipEncoded: String, cueEncoded: String?): String? {
    val text = buildString {
      append(tipEncoded)
      if (!cueEncoded.isNullOrBlank()) {
        append('\n')
        append(cueEncoded)
      }
    }
    return sealPayload(contentKey, sessionId, "tip", text.encodeToByteArray())
  }

  fun openTipBundle(contentKey: ByteArray, sessionId: String, payload: String): Pair<String, String?>? {
    val raw = openPayload(contentKey, sessionId, "tip", payload)?.decodeToString() ?: return null
    val parts = raw.split('\n', limit = 2)
    if (parts.isEmpty() || parts[0].isBlank()) return null
    return parts[0] to parts.getOrNull(1)?.takeIf { it.isNotBlank() }
  }
}
