package chat.popopx.common.live

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxComputeTarget
import chat.popopx.common.commerce.PopopxTipLeaderboardEntry
import chat.popopx.common.commerce.PopopxTipResult
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.media.pipeline.PopopxAbrController
import chat.popopx.common.media.pipeline.PopopxAbrState
import chat.popopx.common.media.pipeline.PopopxEncryptedSegmentPublisher
import chat.popopx.common.media.pipeline.PopopxEncryptedSegmentStorage
import chat.popopx.common.media.pipeline.PopopxEncryptedSegmentSubscriber
import chat.popopx.common.media.pipeline.PopopxInteractionAggregator
import chat.popopx.common.media.pipeline.PopopxMemorySegmentStorage
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.media.pipeline.PopopxSegmentIndex
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import chat.popopx.common.media.pipeline.PopopxSegmentPublication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class PopopxLiveRoomSnapshot(
  val config: PopopxLiveSessionConfig,
  val active: Boolean = true,
  val viewerCount: Int = 0,
  val onlineViewerIds: Set<String> = emptySet(),
  val messages: List<PopopxLiveChatMessage> = emptyList(),
  val segments: List<PopopxSegmentIndex> = emptyList(),
  val likesInWindow: Int = 0,
  val totalLikes: Long = 0L,
  val totalTips: Int = 0,
  val leaderboard: List<PopopxTipLeaderboardEntry> = emptyList(),
  val cues: List<PopopxActionCueSnapshot> = emptyList(),
  val activeCue: PopopxActionCueSnapshot? = null,
  val latestActionTip: PopopxLiveActionTipPayload? = null,
  val latestLikeFrame: PopopxLiveLikeFrame? = null,
  val abrState: PopopxAbrState? = null,
  val endedAtMs: Long? = null,
)

data class PopopxLiveViewerHandle(
  val sessionId: String,
  val viewerId: String,
  val viewerName: String,
  val gate: PopopxLivePaywallGate,
  val chatGate: PopopxLiveChatGate,
)

data class PopopxLiveChatOutcome(
  val result: PopopxLiveChatGateResult,
  val message: PopopxLiveChatMessage? = null,
  val encoded: String? = null,
)

data class PopopxLiveTipOutcome(
  val result: PopopxTipResult,
  val payload: PopopxLiveActionTipPayload? = null,
  val encoded: String? = null,
  val cue: PopopxActionCueSnapshot? = null,
  val cueEncoded: String? = null,
)

data class PopopxLiveCueOutcome(
  val cue: PopopxActionCueSnapshot? = null,
  val encoded: String? = null,
)

/**
 * In-process live room coordinator shared by host and viewers. It owns the session content key and
 * signing key, publishes 2-second encrypted media segments through a single object upload (viewers
 * only ever receive the signed index), aggregates likes/presence over the 1.5 second window, and
 * keeps the compute-point paywall, encrypted chat, tips and host action cue queue in sync.
 *
 * It intentionally uses only offline stores: [PopopxMemorySegmentStorage] by default and the local
 * [ComputePointLedger]. No external endpoint is referenced anywhere in this module.
 */
class PopopxLiveRoomHub(
  private val ledger: ComputePointLedger = ComputePointLedger.shared,
  private val storage: PopopxEncryptedSegmentStorage = PopopxMemorySegmentStorage(),
  private val nowMs: () -> Long = { commerceNowMs() },
  private val previewDurationMs: Long = PopopxLivePaywallGate.DEFAULT_PREVIEW_MS,
) {
  private class HostRoom(
    var config: PopopxLiveSessionConfig,
    val contentKey: ByteArray,
    val signingPublicKey: ByteArray,
    val publisher: PopopxEncryptedSegmentPublisher,
    val interactions: PopopxInteractionAggregator,
    val cues: PopopxActionCueQueue,
    val abr: PopopxAbrController,
    val state: MutableStateFlow<PopopxLiveRoomSnapshot>,
  ) {
    val messages = ArrayList<PopopxLiveChatMessage>()
    val segments = ArrayList<PopopxSegmentIndex>()
    var online = LinkedHashSet<String>()
    var totalLikes = 0L
    var latestLikeFrame: PopopxLiveLikeFrame? = null
    var latestActionTip: PopopxLiveActionTipPayload? = null
    var endedAtMs: Long? = null
    var active: Boolean = true
  }

  private class ViewerEntry(
    val handle: PopopxLiveViewerHandle,
    val subscriber: PopopxEncryptedSegmentSubscriber,
  )

  private val rooms = LinkedHashMap<String, HostRoom>()
  private val viewers = LinkedHashMap<String, ViewerEntry>()

  @Synchronized
  fun startLive(
    config: PopopxLiveSessionConfig,
    contentKey: ByteArray = randomBytes(32),
  ): PopopxLiveRoomSnapshot? {
    if (config.validate().isNotEmpty()) return null
    if (contentKey.size != 32) return null
    if (rooms.containsKey(config.sessionId)) return null
    val now = nowMs()
    val timestamped = config.copy(createdAtMs = if (config.createdAtMs > 0L) config.createdAtMs else now)
    val (privateKey, publicKey) = ed25519KeyPair()
    val publisher = PopopxEncryptedSegmentPublisher(
      sessionId = timestamped.sessionId,
      contentKey = contentKey,
      storage = storage,
      signingPrivateKey = privateKey,
      signingPublicKey = publicKey,
      nowMs = nowMs,
    )
    val preset = timestamped.resolvedQuality
    val abr = PopopxAbrController(
      initialVideoBitrateBps = preset.targetBitrateBps,
      minVideoBitrateBps = MIN_ABR_VIDEO_BITRATE_BPS,
      maxVideoBitrateBps = preset.targetBitrateBps,
      frameRate = preset.frameRate,
    )
    val initial = PopopxLiveRoomSnapshot(
      config = timestamped,
      abrState = abr.state,
    )
    val room = HostRoom(
      config = timestamped,
      contentKey = contentKey,
      signingPublicKey = publicKey,
      publisher = publisher,
      interactions = PopopxInteractionAggregator(),
      cues = PopopxActionCueQueue(),
      abr = abr,
      state = MutableStateFlow(initial),
    )
    rooms[timestamped.sessionId] = room
    return initial
  }

  @Synchronized
  fun endLive(sessionId: String, endAtMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    room.active = false
    room.endedAtMs = endAtMs
    room.online.clear()
    viewers.entries.removeIf { it.key.startsWith("$sessionId|") }
    publishState(room)
    return room.state.value
  }

  @Synchronized
  fun roomState(sessionId: String): StateFlow<PopopxLiveRoomSnapshot>? = rooms[sessionId]?.state

  @Synchronized
  fun roomSnapshot(sessionId: String): PopopxLiveRoomSnapshot? = rooms[sessionId]?.state?.value

  @Synchronized
  fun activeRooms(): List<PopopxLiveRoomSnapshot> =
    rooms.values.filter { it.active }.map { it.state.value }

  @Synchronized
  fun joinLive(
    sessionId: String,
    viewerId: String,
    viewerName: String,
    joinAtMs: Long = nowMs(),
  ): PopopxLiveViewerHandle? {
    val room = rooms[sessionId] ?: return null
    if (!room.active || viewerId.isBlank()) return null
    val key = "$sessionId|$viewerId"
    viewers[key]?.let { existing ->
      room.online.add(viewerId)
      room.interactions.recordPresence(viewerId, joinAtMs)
      publishState(room)
      return existing.handle
    }
    val required = room.config.entranceCost
    val gate = PopopxLivePaywallGate(required, previewDurationMs = previewDurationMs)
    gate.start(joinAtMs, ledger, sessionId)
    val cleanName = viewerName.trim().take(32).ifEmpty { "Guest" }
    val handle = PopopxLiveViewerHandle(
      sessionId = sessionId,
      viewerId = viewerId,
      viewerName = cleanName,
      gate = gate,
      chatGate = PopopxLiveChatGate(),
    )
    val subscriber = PopopxEncryptedSegmentSubscriber(
      sessionId = sessionId,
      contentKey = room.contentKey,
      storage = storage,
      signingPublicKey = room.signingPublicKey,
    )
    viewers[key] = ViewerEntry(handle, subscriber)
    room.online.add(viewerId)
    room.interactions.recordPresence(viewerId, joinAtMs)
    publishState(room)
    return handle
  }

  @Synchronized
  fun leaveLive(sessionId: String, viewerId: String, leaveAtMs: Long = nowMs()): Boolean {
    val room = rooms[sessionId] ?: return false
    val removed = viewers.remove("$sessionId|$viewerId") != null
    if (removed) {
      room.online.remove(viewerId)
      publishState(room)
    }
    return removed
  }

  @Synchronized
  fun viewerHandle(sessionId: String, viewerId: String): PopopxLiveViewerHandle? =
    viewers["$sessionId|$viewerId"]?.handle

  /** Advances the 15-second preview countdown and the host's action-cue timeouts. */
  @Synchronized
  fun tick(sessionId: String, nowMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    for (entry in viewers.values) {
      if (entry.handle.sessionId == sessionId) entry.handle.gate.tick(nowMs)
    }
    val expired = room.cues.expireOverdue(nowMs)
    if (expired.isNotEmpty()) publishState(room)
    return room.state.value
  }

  @Synchronized
  fun unlockViewer(
    sessionId: String,
    viewerId: String,
    amountOverride: Int? = null,
  ): PopopxUnlockResult {
    val room = rooms[sessionId] ?: return PopopxUnlockResult.Rejected("live room not found")
    val entry = viewers["$sessionId|$viewerId"]?.handle
      ?: return PopopxUnlockResult.Rejected("viewer not joined")
    if (!entry.gate.isPaid) return PopopxUnlockResult.Rejected("live is free")
    entry.gate.beginUnlock()
    val amount = amountOverride ?: room.config.entranceCost
    val result = ledger.unlockLive(sessionId, amount)
    entry.gate.completeUnlock(result)
    publishState(room)
    return result
  }

  @Synchronized
  fun viewerGateState(sessionId: String, viewerId: String): PopopxLiveGateState? =
    viewers["$sessionId|$viewerId"]?.handle?.gate?.state

  @Synchronized
  fun viewerHasPaidAccess(sessionId: String, viewerId: String): Boolean {
    val handle = viewers["$sessionId|$viewerId"]?.handle
    return handle?.gate?.state is PopopxLiveGateState.Unlocked || ledger.hasUnlockedLive(sessionId)
  }

  @Synchronized
  fun sendHostChat(
    sessionId: String,
    text: String,
    atMs: Long = nowMs(),
  ): PopopxLiveChatOutcome {
    val room = rooms[sessionId] ?: return PopopxLiveChatOutcome(PopopxLiveChatGateResult.Empty)
    val gate = PopopxLiveChatGate()
    return dispatchChat(room, room.config.hostId, room.config.hostName, text, gate, true, atMs)
  }

  @Synchronized
  fun sendViewerChat(
    sessionId: String,
    viewerId: String,
    text: String,
    atMs: Long = nowMs(),
  ): PopopxLiveChatOutcome {
    val room = rooms[sessionId] ?: return PopopxLiveChatOutcome(PopopxLiveChatGateResult.Empty)
    val entry = viewers["$sessionId|$viewerId"]?.handle
      ?: return PopopxLiveChatOutcome(PopopxLiveChatGateResult.PaidOnly)
    val hasPaid = entry.gate.state is PopopxLiveGateState.Unlocked || ledger.hasUnlockedLive(sessionId)
    return dispatchChat(room, entry.viewerId, entry.viewerName, text, entry.chatGate, false, atMs, hasPaid)
  }

  private fun dispatchChat(
    room: HostRoom,
    senderId: String,
    senderName: String,
    text: String,
    gate: PopopxLiveChatGate,
    isHost: Boolean,
    atMs: Long,
    hasPaidAccess: Boolean = true,
  ): PopopxLiveChatOutcome {
    if (!room.active) return PopopxLiveChatOutcome(PopopxLiveChatGateResult.Empty)
    val result = gate.submit(text, room.config.resolvedChatPolicy, hasPaidAccess, atMs, isHost)
    if (result !is PopopxLiveChatGateResult.Allowed) return PopopxLiveChatOutcome(result)
    val message = PopopxLiveChatMessage(
      messageId = popopxLiveNewId("msg"),
      sessionId = room.config.sessionId,
      senderId = senderId,
      senderName = senderName,
      text = result.text,
      createdAtMs = atMs,
    )
    val encoded = PopopxLiveWire.encodeChatMessage(message, room.contentKey)
    room.messages.add(message)
    while (room.messages.size > MAX_MESSAGES) room.messages.removeAt(0)
    publishState(room)
    return PopopxLiveChatOutcome(result, message, encoded)
  }

  @Synchronized
  fun changeChatPolicy(sessionId: String, policy: String): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    val normalized = if (policy == PopopxLiveChatPolicy.PAID_ONLY) PopopxLiveChatPolicy.PAID_ONLY
    else PopopxLiveChatPolicy.EVERYONE
    room.config = room.config.copy(chatPolicy = normalized)
    publishState(room)
    return room.state.value
  }

  @Synchronized
  fun updateActions(sessionId: String, actions: List<PopopxLiveAction>): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (actions.size !in 3..4) return room.state.value
    val normalized = PopopxLiveActionCatalog.normalize(actions)
    if (PopopxLiveActionCatalog.validate(normalized).isNotEmpty()) return room.state.value
    room.config = room.config.copy(actions = normalized)
    publishState(room)
    return room.state.value
  }

  @Synchronized
  fun publishHostSegment(
    sessionId: String,
    plaintext: ByteArray,
    timestampMs: Long = nowMs(),
  ): PopopxSegmentPublication? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return null
    val publication = room.publisher.publish(plaintext, timestampMs)
    room.segments.add(publication.index)
    while (room.segments.size > MAX_SEGMENTS) room.segments.removeAt(0)
    publishState(room)
    return publication
  }

  @Synchronized
  fun openViewerSegment(
    sessionId: String,
    viewerId: String,
    segmentIndex: Int,
  ): PopopxSegmentOpenResult {
    val room = rooms[sessionId] ?: return PopopxSegmentOpenResult.Refused("live room not found")
    val entry = viewers["$sessionId|$viewerId"]
      ?: return PopopxSegmentOpenResult.Refused("viewer not joined")
    if (room.config.paidEntrance) {
      entry.handle.gate.tick(nowMs())
      if (!entry.handle.gate.canPlay) return PopopxSegmentOpenResult.Refused("paywall locked")
    }
    val index = room.segments.firstOrNull { it.segmentIndex == segmentIndex }
      ?: return PopopxSegmentOpenResult.Refused("segment unknown")
    return entry.subscriber.open(index)
  }

  @Synchronized
  fun reportUplinkSample(
    sessionId: String,
    queueDelayMs: Long,
    packetLossRate: Double,
    atMs: Long = nowMs(),
  ): PopopxAbrState? {
    val room = rooms[sessionId] ?: return null
    val state = room.abr.observe(chat.popopx.common.media.pipeline.PopopxAbrSample(atMs, queueDelayMs, packetLossRate))
    publishState(room)
    return state
  }

  @Synchronized
  fun recordLike(
    sessionId: String,
    viewerId: String,
    count: Int = 1,
    atMs: Long = nowMs(),
  ): Long {
    val room = rooms[sessionId] ?: return 0L
    if (!room.active || count <= 0) return room.totalLikes
    val cleanCount = count.coerceIn(1, 50)
    room.interactions.recordLike(viewerId, cleanCount, atMs)
    room.totalLikes += cleanCount
    publishState(room)
    return room.totalLikes
  }

  @Synchronized
  fun recordPresence(
    sessionId: String,
    viewerId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveLikeFrame? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return null
    room.online.add(viewerId)
    room.interactions.recordPresence(viewerId, atMs)
    publishState(room)
    return snapshot(room, atMs).toLikeFrame(room)
  }

  /** Drains the 1.5 second sliding window into one small control frame. */
  @Synchronized
  fun flushInteractions(
    sessionId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveLikeFrame? {
    val room = rooms[sessionId] ?: return null
    val aggregate = room.interactions.drain(atMs)
    val frame = PopopxLiveLikeFrame(
      sessionId = sessionId,
      windowStartMs = aggregate.windowStartMs,
      windowEndMs = aggregate.windowEndMs,
      totalLikes = aggregate.totalLikes,
      likesByViewer = aggregate.likesByViewer,
      onlineViewerIds = aggregate.onlineViewerIds + room.online,
    )
    room.latestLikeFrame = frame
    publishState(room)
    return frame
  }

  @Synchronized
  fun sendTip(
    sessionId: String,
    viewerId: String,
    viewerName: String,
    amount: Int,
    actionId: String? = null,
    message: String? = null,
    tipId: String? = null,
    atMs: Long = nowMs(),
  ): PopopxLiveTipOutcome {
    val room = rooms[sessionId] ?: return PopopxLiveTipOutcome(PopopxTipResult.Rejected("live room not found"))
    val action = actionId?.let { id -> room.config.resolvedActions.firstOrNull { it.id == id } }
    if (actionId != null && action == null) {
      return PopopxLiveTipOutcome(PopopxTipResult.Rejected("unknown action"))
    }
    val result = ledger.tipLive(
      sessionId = sessionId,
      senderId = viewerId,
      senderName = viewerName,
      amount = amount,
      actionId = action?.id,
      actionTitle = action?.title,
      message = message,
      tipId = tipId,
    )
    val record = when (result) {
      is PopopxTipResult.Sent -> result.record
      is PopopxTipResult.Duplicate -> result.record
      is PopopxTipResult.Insufficient, is PopopxTipResult.Rejected -> {
        publishStats(room)
        return PopopxLiveTipOutcome(result)
      }
    }
    val payload = PopopxLiveWire.actionTipFromRecord(record)
    val encoded = PopopxLiveWire.encodeActionTip(payload, room.contentKey)
    room.latestActionTip = payload
    var cue: PopopxActionCueSnapshot? = null
    var cueEncoded: String? = null
    if (action != null && result is PopopxTipResult.Sent) {
      val now = if (atMs > 0) atMs else nowMs()
      val snapshot = PopopxActionCueSnapshot(
        cueId = popopxLiveNewId("cue"),
        tipId = record.tipId,
        sessionId = sessionId,
        viewerId = record.senderId,
        viewerName = record.senderName,
        actionId = action.id,
        actionTitle = action.title,
        amount = record.amount,
        createdAtMs = record.createdAtMs,
        durationSeconds = action.durationSeconds,
      )
      when (val added = room.cues.enqueue(snapshot)) {
        is PopopxActionQueueResult.Added -> {
          val active = room.cues.activateNext(now) ?: added.cue
          cue = active
          cueEncoded = PopopxLiveWire.encodeCue(active.toBroadcast(), room.contentKey)
        }
        is PopopxActionQueueResult.Duplicate -> cue = added.cue
        else -> Unit
      }
      val chat = PopopxLiveChatMessage(
        messageId = "tip.${record.tipId}",
        sessionId = sessionId,
        senderId = record.senderId,
        senderName = record.senderName,
        text = buildString {
          append(action.title)
          if (!record.message.isBlank()) append(" · ").append(record.message)
        },
        createdAtMs = record.createdAtMs,
        tipHighlight = true,
        tipAmount = record.amount,
      )
      room.messages.add(chat)
      while (room.messages.size > MAX_MESSAGES) room.messages.removeAt(0)
    }
    publishStats(room)
    return PopopxLiveTipOutcome(result, payload, encoded, cue, cueEncoded)
  }

  @Synchronized
  fun completeCue(
    sessionId: String,
    cueId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveCueOutcome {
    val room = rooms[sessionId] ?: return PopopxLiveCueOutcome()
    val result = room.cues.complete(cueId, atMs)
    if (result !is PopopxActionQueueResult.Transitioned) return PopopxLiveCueOutcome()
    publishState(room)
    return PopopxLiveCueOutcome(
      cue = result.cue,
      encoded = PopopxLiveWire.encodeCue(result.cue.toBroadcast(), room.contentKey),
    )
  }

  @Synchronized
  fun activateNextCue(
    sessionId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveCueOutcome {
    val room = rooms[sessionId] ?: return PopopxLiveCueOutcome()
    val active = room.cues.activateNext(atMs) ?: return PopopxLiveCueOutcome()
    publishState(room)
    return PopopxLiveCueOutcome(
      cue = active,
      encoded = PopopxLiveWire.encodeCue(active.toBroadcast(), room.contentKey),
    )
  }

  @Synchronized
  fun expireCues(sessionId: String, atMs: Long = nowMs()): List<PopopxLiveCueOutcome> {
    val room = rooms[sessionId] ?: return emptyList()
    val expired = room.cues.expireOverdue(atMs)
    if (expired.isNotEmpty()) publishState(room)
    return expired.map { cue ->
      PopopxLiveCueOutcome(cue, PopopxLiveWire.encodeCue(cue.toBroadcast(), room.contentKey))
    }
  }

  @Synchronized
  fun decodeChatForSession(sessionId: String, encoded: String): PopopxLiveChatMessage? {
    val room = rooms[sessionId] ?: return null
    return PopopxLiveWire.decodeChatMessage(encoded, room.contentKey, sessionId)
  }

  @Synchronized
  fun decodeActionTipForSession(sessionId: String, encoded: String): PopopxLiveActionTipPayload? {
    val room = rooms[sessionId] ?: return null
    return PopopxLiveWire.decodeActionTip(encoded, room.contentKey, sessionId)
  }

  @Synchronized
  fun decodeCueForSession(sessionId: String, encoded: String): PopopxLiveCueBroadcast? {
    val room = rooms[sessionId] ?: return null
    return PopopxLiveWire.decodeCue(encoded, room.contentKey, sessionId)
  }

  @Synchronized
  fun ledgerStats(sessionId: String) = ledger.tipStats(sessionId)

  private fun publishStats(room: HostRoom) {
    publishState(room)
  }

  private fun snapshot(room: HostRoom, atMs: Long): PopopxLiveRoomSnapshot {
    val stats = ledger.tipStats(room.config.sessionId)
    val aggregate = room.interactions.snapshot(atMs)
    val activeCue = room.cues.active()
    return PopopxLiveRoomSnapshot(
      config = room.config,
      active = room.active,
      viewerCount = room.online.size,
      onlineViewerIds = room.online.toSet(),
      messages = room.messages.toList(),
      segments = room.segments.toList(),
      likesInWindow = aggregate.totalLikes,
      totalLikes = room.totalLikes,
      totalTips = stats.totalAmount,
      leaderboard = stats.leaderboard,
      cues = room.cues.snapshots(),
      activeCue = activeCue,
      latestActionTip = room.latestActionTip,
      latestLikeFrame = room.latestLikeFrame,
      abrState = room.abr.state,
      endedAtMs = room.endedAtMs,
    )
  }

  private fun publishState(room: HostRoom) {
    room.state.value = snapshot(room, nowMs())
  }

  private fun PopopxLiveRoomSnapshot.toLikeFrame(room: HostRoom): PopopxLiveLikeFrame =
    room.latestLikeFrame ?: PopopxLiveLikeFrame(
      sessionId = config.sessionId,
      windowStartMs = (nowMs() - PopopxInteractionAggregator.DEFAULT_WINDOW_MS).coerceAtLeast(0L),
      windowEndMs = nowMs(),
      totalLikes = likesInWindow,
      likesByViewer = emptyMap(),
      onlineViewerIds = room.online.toSet(),
    )

  companion object {
    const val MIN_ABR_VIDEO_BITRATE_BPS = 200_000
    const val MAX_MESSAGES = 300
    const val MAX_SEGMENTS = 300
    const val WINDOW_MS = PopopxInteractionAggregator.DEFAULT_WINDOW_MS
    const val MAX_ENTRANCE_POINTS = 100_000

    fun defaultEntranceChoices(): List<Int> = listOf(0, 10, 50)
    fun qualityChoices(): List<PopopxQualityPreset> = PopopxQualityPreset.entries

    val shared: PopopxLiveRoomHub by lazy { PopopxLiveRoomHub() }
  }
}
