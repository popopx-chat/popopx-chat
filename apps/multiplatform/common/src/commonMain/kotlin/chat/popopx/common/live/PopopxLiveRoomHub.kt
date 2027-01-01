package chat.popopx.common.live

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxBandwidthRebateResult
import chat.popopx.common.commerce.PopopxBandwidthRebateSummary
import chat.popopx.common.commerce.PopopxComputeTarget
import chat.popopx.common.commerce.PopopxTipLeaderboardEntry
import chat.popopx.common.commerce.PopopxTipResult
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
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
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.tips.PopopxComputeTipDeviceStatus
import chat.popopx.common.tips.popopxComputeTipDeviceStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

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
  val interactionWindowMs: Long = PopopxInteractionAggregator.DEFAULT_WINDOW_MS,
  val effectiveQualityPreset: PopopxQualityPreset = PopopxQualityPreset.default,
  val liveId: String = "",
  val epochStartMs: Long = 0L,
  val deterministicSegments: Boolean = false,
  val p2pHits: Int = 0,
  val p2pMisses: Int = 0,
  val p2pSavedXftpBytes: Long = 0L,
  val p2pServedBytes: Long = 0L,
  val bandwidthRebatePoints: Int = 0,
  val seedQuota: Int = 100,
  val seedQuotaAction: PopopxSeedQuotaAction = PopopxSeedQuotaAction.UNCHANGED,
  val selectedSeedPeerIds: List<String> = emptyList(),
  val p2pSharingEnabled: Boolean = true,
  val p2pGuard: PopopxLiveP2PGuard? = null,
  val stage: PopopxStageSnapshot? = null,
  val stateSeq: Long = 0L,
  val syncRevision: Int = 0,
  val syncFileIndex: Int = -1,
  val syncEpochStartMs: Long = 0L,
  val xftpNodeId: String = "",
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
 * Live room coordinator shared by host and viewers. Hosts seal 2-second media segments with the session content key;
 * transports implementing [PopopxDeterministicSegmentTransport] receive ciphertext at HMAC-derived addresses so viewers
 * pull by clock with no per-segment index broadcast, while other transports keep the legacy signed-index path. Viewers
 * prefer validated peer ciphertext when [peerTransport] is installed and fall back to XFTP. Encrypted chat, likes,
 * action tips and cue states travel over the SMP carrier. When no transport is installed (desktop/tests), the same
 * methods keep the original in-process memory-storage behaviour.
 */
class PopopxLiveRoomHub(
  private val ledger: ComputePointLedger = ComputePointLedger.shared,
  private val storage: PopopxEncryptedSegmentStorage = PopopxMemorySegmentStorage(),
  private val nowMs: () -> Long = { commerceNowMs() },
  private val previewDurationMs: Long = PopopxLivePaywallGate.DEFAULT_PREVIEW_MS,
  private val transport: PopopxLiveTransport? = null,
  private val peerTransport: PopopxLivePeerTransport? = null,
  private val deviceStatus: () -> PopopxComputeTipDeviceStatus = {
    PopopxComputeTipDeviceStatus(onWifi = true, charging = false, batteryPercent = 100)
  },
  private val localPeerId: String = "",
  private val localNodeKind: String = "",
  private val p2pCarrierBudgetCheck: (videoBitrateBps: Int, audioBitrateBps: Int) -> Boolean =
    PopopxLiveP2PFetch::fitsSmpCarrier,
) {
  private class HostRoom(
    var config: PopopxLiveSessionConfig,
    val contentKey: ByteArray,
    val signingPrivateKey: ByteArray,
    val signingPublicKey: ByteArray,
    val publisher: PopopxEncryptedSegmentPublisher,
    val interactions: PopopxInteractionAggregator,
    val cues: PopopxActionCueQueue,
    val abr: PopopxAbrController,
    val state: MutableStateFlow<PopopxLiveRoomSnapshot>,
    val liveId: String,
    val epochStartMs: Long,
    val segmentRootKey: ByteArray,
    val quality: PopopxLiveQualityController,
    val stage: MultiStageController,
  ) {
    val messages = ArrayList<PopopxLiveChatMessage>()
    val locatorHints = ArrayDeque<PopopxDeterministicLocatorHint>()
    val segmentPool = PopopxLiveSegmentPool(maxEntries = MAIN_TRACK_POOL_ENTRIES, maxBytes = MAIN_TRACK_POOL_MAX_BYTES)
    val stageNextSeq = HashMap<String, Int>()
    val segments = ArrayList<PopopxSegmentIndex>()
    val online = LinkedHashSet<String>()
    val viewerLastSeenMs = HashMap<String, Long>()
    val remoteTips = LinkedHashMap<String, PopopxLiveActionTipPayload>()
    val seenLikeEvents = HashSet<String>()
    val peerAdverts = LinkedHashMap<String, PopopxLivePeerAdvert>()
    val seedQuota = PopopxSeedQuotaController()
    val p2pOutcomes = ArrayDeque<Boolean>()
    var seedCandidates: List<PopopxPeerCandidate> = emptyList()
    var totalLikes = 0L
    var latestLikeFrame: PopopxLiveLikeFrame? = null
    var latestActionTip: PopopxLiveActionTipPayload? = null
    var endedAtMs: Long? = null
    var active: Boolean = true
    var lastHeartbeatMs: Long = 0L
    var lastAnnounceMs: Long = 0L
    var nextSegmentSeq: Int = 0
    var p2pSharingEnabled: Boolean = true
    var p2pBackoffUntilMs: Long = 0L
    var lastQueueDelayMs: Long = 0L
    var lastPacketLossRate: Double = 0.0
    var lastHitRate: Double = 0.0
    var lastFallbackRate: Double = 0.0
    var stateSeq: Long = 0L
    var lastStateTimestampMs: Long = 0L
    var hintSeq: Long = 0L
    var lastHintTimestampMs: Long = 0L
    var latestUploadedSeq: Int = -1
    var xftpNodeId: String = ""
    var xftpNodeAddress: String = ""
    var xftpNodeFallbackNodes: List<PopopxLiveXftpNodeRef> = emptyList()
    var xftpNodeLock: PopopxXftpNodeLock? = null
  }

  private class RemoteRoom(
    var config: PopopxLiveSessionConfig,
    val contentKey: ByteArray,
    val signingPublicKey: ByteArray,
    val interactions: PopopxInteractionAggregator,
    val cues: PopopxActionCueQueue,
    val state: MutableStateFlow<PopopxLiveRoomSnapshot>,
    val liveId: String,
    var epochStartMs: Long,
    val segmentRootKey: ByteArray?,
    val stage: MultiStageController,
  ) {
    val messages = ArrayList<PopopxLiveChatMessage>()
    val segments = ArrayList<PopopxSegmentIndex>()
    val online = LinkedHashSet<String>()
    val remoteTips = LinkedHashMap<String, PopopxLiveActionTipPayload>()
    val seenLikeEvents = HashSet<String>()
    val plaintextCache = LinkedHashMap<Int, ByteArray>()
    val stagePlaintextCache = LinkedHashMap<String, ByteArray>()
    val segmentPool = PopopxLiveSegmentPool(maxEntries = MAIN_TRACK_POOL_ENTRIES, maxBytes = MAIN_TRACK_POOL_MAX_BYTES)
    val peerAdverts = LinkedHashMap<String, PopopxLivePeerAdvert>()
    val seedQuota = PopopxSeedQuotaController()
    val p2pOutcomes = ArrayDeque<Boolean>()
    var seedCandidates: List<PopopxPeerCandidate> = emptyList()
    var totalLikes = 0L
    var latestLikeFrame: PopopxLiveLikeFrame? = null
    var latestActionTip: PopopxLiveActionTipPayload? = null
    var endedAtMs: Long? = null
    var active: Boolean = true
    var lastSeenMs: Long = 0L
    var lastViewerPresenceMs: Long = 0L
    var lastPlaybackPresenceAtMs: Long = 0L
    var stateTotalTips: Int? = null
    var stateLeaderboard: List<PopopxTipLeaderboardEntry>? = null
    var stateViewerCount: Int = 0
    var effectiveQuality: PopopxQualityPreset = config.resolvedQuality
    var hostQuality: PopopxQualityPreset? = null
    var p2pHits: Int = 0
    var p2pMisses: Int = 0
    var p2pSavedXftpBytes: Long = 0L
    var p2pBackoffUntilMs: Long = 0L
    var p2pSharingEnabled: Boolean = true
    var lastHitRate: Double = 0.0
    var lastFallbackRate: Double = 0.0
    val stageNextSeq = HashMap<String, Int>()
    var lastStateSeq: Long = 0L
    var lastStateTimestampMs: Long = 0L
    var viewerPresenceSeq: Long = 0L
    var syncRevision: Int = 0
    var lastSyncFileIndex: Int = -1
    var lastSyncEpochStartMs: Long = 0L
    var lastSyncAtMs: Long = 0L
    var lastSyncRequestAtMs: Long = 0L
    var autoSyncRetries: Int = 0
    val pendingSyncRequests = LinkedHashMap<String, Long>()
    var xftpNodeId: String = ""
    var xftpNodeAddress: String = ""
    var xftpNodeFallbackNodes: List<PopopxLiveXftpNodeRef> = emptyList()
    var xftpNodeLock: PopopxXftpNodeLock? = null
  }

  private class ViewerEntry(
    val handle: PopopxLiveViewerHandle,
    val subscriber: PopopxEncryptedSegmentSubscriber,
  )

  private val rooms = LinkedHashMap<String, HostRoom>()
  private val remoteRooms = LinkedHashMap<String, RemoteRoom>()
  private val sessionChats = HashMap<String, String>()
  private val viewers = LinkedHashMap<String, ViewerEntry>()
  private val viewerMountTokens = HashMap<String, MutableSet<Any>>()
  private val stageSpeechSentAt = HashMap<String, Long>()
  private val stageSpeechActive = HashMap<String, Boolean>()
  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val uploadJobs = HashMap<String, MutableSet<Job>>()
  private val uploadWindowLock = Any()
  private val uploadWindow = PopopxLiveUploadWindow(MAX_CONCURRENT_UPLOADS, MAX_PENDING_UPLOADS)
  private val uploadBlocks = HashMap<String, suspend () -> Unit>()
  private val inFlightOpens = HashMap<String, CompletableDeferred<PopopxSegmentOpenResult>>()

  private fun trackUpload(sessionId: String, job: Job) {
    synchronized(this) {
      uploadJobs.getOrPut(sessionId) { LinkedHashSet() }.add(job)
      if (uploadJobs.size > 16) {
        uploadJobs.entries.removeIf { entry -> entry.value.none { it.isActive } }
      }
    }
    job.invokeOnCompletion {
      synchronized(this) {
        uploadJobs[sessionId]?.let { jobs ->
          jobs.remove(job)
          if (jobs.isEmpty()) uploadJobs.remove(sessionId)
        }
      }
    }
  }

  private fun cancelSessionJobsLocked(sessionId: String) {
    uploadJobs.remove(sessionId)?.forEach { it.cancel() }
    synchronized(uploadWindowLock) {
      val removed = uploadWindow.removeSession(sessionId)
      removed.forEach { uploadBlocks.remove(it) }
      uploadWindow.drainDropped()
    }
    inFlightOpens.keys.removeIf { it.contains("|$sessionId|") }
  }

  /**
   * Submits one live ciphertext upload into the shared 3-slot sliding window. Pending slices are newest-first per
   * lane, so one slow XFTP request can never head-of-line block newer slices from overtaking it.
   */
  private fun scheduleUpload(
    sessionId: String,
    lane: String,
    seq: Int,
    block: suspend () -> Unit,
  ) {
    val key = "$sessionId|$lane|$seq"
    var started: List<PopopxLiveUploadWindow.Task> = emptyList()
    synchronized(uploadWindowLock) {
      if (uploadBlocks.containsKey(key) || key in uploadWindow.activeKeys()) return
      uploadBlocks[key] = block
      started = uploadWindow.offer(
        PopopxLiveUploadWindow.Task(key = key, lane = "$sessionId|$lane", seq = seq, enqueuedAtMs = nowMs()),
      )
      val dropped = uploadWindow.drainDropped()
      dropped.forEach { uploadBlocks.remove(it) }
    }
    started.forEach { launchUploadTask(it) }
  }

  private fun launchUploadTask(task: PopopxLiveUploadWindow.Task) {
    val block = synchronized(uploadWindowLock) {
      uploadWindow.activeKeys()
      uploadBlocks.remove(task.key)
    } ?: return
    val sessionId = task.key.substringBefore('|')
    val job = ioScope.launch {
      try {
        block()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_LIVE", "live_upload_task_error session=$sessionId reason=${e::class.simpleName}")
      } finally {
        val promoted = synchronized(uploadWindowLock) {
          val next = uploadWindow.finish(task.key)
          val dropped = uploadWindow.drainDropped()
          dropped.forEach { uploadBlocks.remove(it) }
          next
        }
        promoted.forEach { launchUploadTask(it) }
      }
    }
    trackUpload(sessionId, job)
  }

  private fun refreshHostViewerPresenceLocked(room: HostRoom, atMs: Long, reason: String) {
    val cutoff = atMs - VIEWER_PRESENCE_TTL_MS
    var changed = false
    for ((viewerId, lastSeen) in room.viewerLastSeenMs) {
      if (lastSeen < cutoff) continue
      if (room.online.add(viewerId)) {
        changed = true
        Log.i(
          "POPOPX_LIVE",
          "host_viewer_refreshed session=${room.config.sessionId} viewer=$viewerId reason=$reason online=${room.online.size}",
        )
      }
    }
    if (changed) publishState(room, atMs)
  }

  /** Two consecutive XFTP failures on the locked node smoothly fail over to the next announced candidate. */
  private suspend fun recordXftpNodeOutcome(sessionId: String, hostSession: Boolean, success: Boolean) {
    var switched: PopopxXftpNode? = null
    synchronized(this) {
      val lock = if (hostSession) rooms[sessionId]?.xftpNodeLock else remoteRooms[sessionId]?.xftpNodeLock
      if (lock != null) {
        if (success) {
          lock.onSuccess()
        } else {
          val next = lock.onFailure()
          if (next != null) {
            switched = next
            if (hostSession) {
              rooms[sessionId]?.let { room ->
                room.xftpNodeId = next.id
                room.xftpNodeAddress = next.address
              }
            } else {
              remoteRooms[sessionId]?.let { remote ->
                remote.xftpNodeId = next.id
                remote.xftpNodeAddress = next.address
              }
            }
          }
        }
      }
    }
    val next = switched ?: return
    PopopxXftpNodeLocker.lockForSession(sessionId, next)
    synchronized(this) {
      if (hostSession) {
        rooms[sessionId]?.takeIf { it.active }?.let { room ->
          val at = nowMs()
          sendAnnouncement(room, at)
          publishState(room, at)
        }
      } else {
        remoteRooms[sessionId]?.takeIf { it.active }?.let { remote ->
          publishRemoteState(remote, nowMs())
        }
      }
    }
    Log.i(
      "POPOPX_LIVE",
      "xftp_node_failover session=$sessionId host=${if (hostSession) 1 else 0}",
    )
  }

  private val localOrigin: String get() = "local"

  private fun isScopedTarget(config: PopopxLiveSessionConfig): Boolean =
    config.groupScoped || config.targetKind == "channel"

  /** Host frame fanout: group/channel keeps group carrier, direct/discover unicasts to each active viewer. */
  private fun sendHostToViewers(room: HostRoom, frame: PopopxLiveTransportFrame): Boolean {
    val activeTransport = transport ?: return false
    val config = room.config
    if (isScopedTarget(config)) {
      activeTransport.sendFrame(frame, config.targetKind, config.targetId)
      return true
    }
    val targets = synchronized(this) {
      LinkedHashSet<String>().apply {
        addAll(room.online)
        addAll(room.viewerLastSeenMs.keys)
      }
    }
    targets.remove(config.hostId)
    targets.removeIf { it.isBlank() }
    if (targets.isEmpty()) {
      activeTransport.sendFrame(frame, config.targetKind, config.targetId)
      return true
    }
    for (viewerId in targets) {
      activeTransport.sendFrame(frame.copy(target = viewerId), "direct", viewerId)
    }
    return true
  }

  /** Host -> single viewer: group/channel stays on the group carrier, otherwise direct unicast. */
  private fun sendHostToViewer(room: HostRoom, viewerId: String, frame: PopopxLiveTransportFrame): Boolean {
    val activeTransport = transport ?: return false
    val config = room.config
    if (isScopedTarget(config)) {
      activeTransport.sendFrame(frame, config.targetKind, config.targetId)
      return true
    }
    if (viewerId.isBlank()) return false
    activeTransport.sendFrame(frame.copy(target = viewerId), "direct", viewerId)
    return true
  }

  /** Viewer -> host: group/channel keeps group carrier, otherwise direct unicast to the host. */
  private fun sendViewerToHost(remote: RemoteRoom, frame: PopopxLiveTransportFrame): Boolean {
    val activeTransport = transport ?: return false
    val config = remote.config
    if (isScopedTarget(config)) {
      activeTransport.sendFrame(frame, config.targetKind, config.targetId)
      return true
    }
    val hostId = config.hostId.trim()
    if (hostId.isBlank()) return false
    activeTransport.sendFrame(frame, "direct", hostId)
    return true
  }

  @Synchronized
  fun startLive(
    config: PopopxLiveSessionConfig,
    contentKey: ByteArray = randomBytes(32),
    xftpNode: PopopxXftpNode? = null,
    xftpFallbackNodes: List<PopopxXftpNode> = emptyList(),
  ): PopopxLiveRoomSnapshot? {
    if (config.validate().isNotEmpty()) return null
    if (contentKey.size != 32) return null
    if (rooms.containsKey(config.sessionId) || remoteRooms.containsKey(config.sessionId)) return null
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
    val liveId = popopxLiveNewId("live")
    val epochStartMs = timestamped.createdAtMs
    val segmentRootKey = randomBytes(32)
    val stage = MultiStageController(
      roomId = timestamped.sessionId,
      roomRootKey = segmentRootKey,
      hostId = timestamped.hostId,
      initialMode = timestamped.resolvedStageMode,
      initialPrefer720p = preset == PopopxQualityPreset.HD_720P,
    )
    stage.joinStage(timestamped.hostId, timestamped.hostName, isHost = true, atMs = now)
    val abr = PopopxAbrController(
      initialVideoBitrateBps = preset.targetBitrateBps,
      minVideoBitrateBps = MIN_ABR_VIDEO_BITRATE_BPS,
      maxVideoBitrateBps = preset.targetBitrateBps,
      frameRate = preset.frameRate,
    )
    val primaryNode = xftpNode?.takeIf { it.id.isNotBlank() && it.address.startsWith("xftp://") }
    val fallbackNodes = if (primaryNode == null) emptyList() else xftpFallbackNodes
      .filter { it.id.isNotBlank() && it.id != primaryNode.id && it.address.startsWith("xftp://") }
      .distinctBy { it.id }
      .take(PopopxLiveAnnouncement.MAX_ANNOUNCEMENT_FALLBACK_NODES)
    val nodeCandidates = if (primaryNode == null) emptyList() else listOf(primaryNode) + fallbackNodes
    val initial = PopopxLiveRoomSnapshot(
      config = timestamped,
      abrState = abr.state,
      interactionWindowMs = PopopxInteractionAggregator.DEFAULT_WINDOW_MS,
      effectiveQualityPreset = preset,
      liveId = liveId,
      epochStartMs = epochStartMs,
      deterministicSegments = transport is PopopxDeterministicSegmentTransport,
      seedQuota = 100,
      p2pSharingEnabled = true,
      p2pGuard = PopopxLiveP2PGuard(enabled = true, status = deviceStatus()),
      stage = stage.snapshot(now),
      xftpNodeId = primaryNode?.id.orEmpty(),
    )
    val room = HostRoom(
      config = timestamped,
      contentKey = contentKey,
      signingPrivateKey = privateKey,
      signingPublicKey = publicKey,
      publisher = publisher,
      interactions = PopopxInteractionAggregator(),
      cues = PopopxActionCueQueue(),
      abr = abr,
      state = MutableStateFlow(initial),
      liveId = liveId,
      epochStartMs = epochStartMs,
      segmentRootKey = segmentRootKey,
      quality = PopopxLiveQualityController(preferred = preset),
      stage = stage,
    )
    room.xftpNodeId = primaryNode?.id.orEmpty()
    room.xftpNodeAddress = primaryNode?.address.orEmpty()
    room.xftpNodeFallbackNodes = fallbackNodes.map { PopopxLiveXftpNodeRef(it.id, it.address) }
    room.xftpNodeLock = if (nodeCandidates.isNotEmpty()) {
      PopopxXftpNodeLock(nodeCandidates, initial = primaryNode)
    } else null
    rooms[timestamped.sessionId] = room
    if (primaryNode != null) {
      ioScope.launch { PopopxXftpNodeLocker.lockForSession(timestamped.sessionId, primaryNode) }
    }
    if (transport != null) {
      room.lastHeartbeatMs = now
      sendAnnouncement(room, now)
    }
    return initial
  }

  @Synchronized
  fun endLive(sessionId: String, endAtMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId]
    if (room != null) {
      if (!room.active) return room.state.value
      room.active = false
      room.endedAtMs = endAtMs
      room.online.clear()
      room.viewerLastSeenMs.clear()
      viewers.entries.removeIf { it.key.startsWith("$sessionId|") }
      cancelSessionJobsLocked(sessionId)
      publishState(room)
      if (room.xftpNodeId.isNotBlank()) {
        ioScope.launch { PopopxXftpNodeLocker.releaseSession(sessionId) }
      }
      if (transport != null) {
        val payload = PopopxLiveTransportWire.sealEnd(room.contentKey, sessionId, endAtMs)
        if (payload != null) {
          val frame = PopopxLiveTransportFrame(
            op = "end",
            sessionId = sessionId,
            payload = payload,
            frameId = "end.$endAtMs",
            sentAtMs = endAtMs,
          )
          if (!sendHostToViewers(room, frame)) {
            transport.sendFrame(frame, room.config.targetKind, room.config.targetId)
          }
        }
      }
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active) return remote.state.value
    remote.active = false
    remote.endedAtMs = endAtMs
    remote.online.clear()
    cancelSessionJobsLocked(sessionId)
    publishRemoteState(remote, endAtMs)
    if (remote.xftpNodeId.isNotBlank()) {
      ioScope.launch { PopopxXftpNodeLocker.releaseSession(sessionId) }
    }
    return remote.state.value
  }

  @Synchronized
  fun roomState(sessionId: String): StateFlow<PopopxLiveRoomSnapshot>? =
    rooms[sessionId]?.state ?: remoteRooms[sessionId]?.state

  @Synchronized
  fun roomSnapshot(sessionId: String): PopopxLiveRoomSnapshot? =
    rooms[sessionId]?.state?.value ?: remoteRooms[sessionId]?.state?.value

  @Synchronized
  fun activeRooms(): List<PopopxLiveRoomSnapshot> {
    val now = nowMs()
    val hostRooms = rooms.values.filter { it.active }.map { it.state.value }
    val remote = remoteRooms.values.filter { it.active && now - it.lastSeenMs <= REMOTE_ROOM_STALE_MS }.map { it.state.value }
    return hostRooms + remote
  }

  /** Binds an inbound session to the local chat that carried it; local chat ids differ per device. */
  @Synchronized
  fun noteSessionChat(sessionId: String, chatId: String) {
    if (sessionId.isBlank() || chatId.isBlank()) return
    sessionChats[sessionId] = chatId
    if (sessionChats.size > 256) {
      sessionChats.keys.retainAll { it in rooms || it in remoteRooms }
    }
  }

  @Synchronized
  fun sessionIdsForChat(chatId: String): Set<String> {
    if (chatId.isBlank()) return emptySet()
    return sessionChats.filterValues { it == chatId }.keys.toSet()
  }

  @Synchronized
  fun activeHostSession(targetKind: String, targetId: String, hostId: String): String? =
    rooms.values.firstOrNull {
      it.active && it.config.hostId == hostId && it.config.targetKind == targetKind && it.config.targetId == targetId
    }?.config?.sessionId

  @Synchronized
  fun joinLive(
    sessionId: String,
    viewerId: String,
    viewerName: String,
    joinAtMs: Long = nowMs(),
  ): PopopxLiveViewerHandle? {
    rooms[sessionId]?.let { room ->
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
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active || viewerId.isBlank()) return null
    if (remote.lastSeenMs > 0L && joinAtMs - remote.lastSeenMs > REMOTE_ROOM_STALE_MS) return null
    val key = "$sessionId|$viewerId"
    viewers[key]?.let { existing ->
      remote.online.add(viewerId)
      remote.lastSeenMs = joinAtMs
      remote.lastViewerPresenceMs = joinAtMs
      publishRemoteState(remote, joinAtMs)
      sendViewerPresence(remote, "join", viewerId, existing.handle.viewerName, joinAtMs)
      remote.autoSyncRetries = 0
      requestLiveSyncLocked(remote, viewerId, existing.handle.viewerName, remote.lastStateSeq.toInt(), joinAtMs)
      sendPeerAdvert(remote, viewerId, joinAtMs)
      remote.xftpNodeLock?.current()?.let { node ->
        ioScope.launch { PopopxXftpNodeLocker.lockForSession(sessionId, node) }
      }
      return existing.handle
    }
    val required = remote.config.entranceCost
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
      contentKey = remote.contentKey,
      storage = storage,
      signingPublicKey = remote.signingPublicKey,
    )
    viewers[key] = ViewerEntry(handle, subscriber)
    remote.online.add(viewerId)
    remote.interactions.recordPresence(viewerId, joinAtMs)
    remote.lastSeenMs = joinAtMs
    remote.lastViewerPresenceMs = joinAtMs
    publishRemoteState(remote, joinAtMs)
    sendViewerPresence(remote, "join", viewerId, cleanName, joinAtMs)
    remote.autoSyncRetries = 0
    requestLiveSyncLocked(remote, viewerId, cleanName, remote.lastStateSeq.toInt(), joinAtMs)
    sendPeerAdvert(remote, viewerId, joinAtMs)
    remote.xftpNodeLock?.current()?.let { node ->
      ioScope.launch { PopopxXftpNodeLocker.lockForSession(sessionId, node) }
    }
    return handle
  }

  /** Sends a lightweight high-priority LIVE_SYNC_REQ immediately on viewer enter/re-enter. */
  @Synchronized
  fun requestLiveSync(
    sessionId: String,
    viewerId: String,
    viewerName: String = "",
    requestAtMs: Long = nowMs(),
  ): Boolean {
    val remote = remoteRooms[sessionId] ?: return false
    if (!remote.active || viewerId.isBlank()) return false
    val name = viewerName.ifBlank {
      viewers["$sessionId|$viewerId"]?.handle?.viewerName.orEmpty()
    }
    remote.autoSyncRetries = 0
    requestLiveSyncLocked(remote, viewerId, name, remote.lastStateSeq.toInt(), requestAtMs)
    return true
  }

  private fun requestLiveSyncLocked(
    remote: RemoteRoom,
    viewerId: String,
    viewerName: String,
    clientLatestSeq: Int,
    atMs: Long,
  ) {
    if (transport == null) return
    val requestId = popopxLiveNewId("sync")
    val request = PopopxLiveSyncRequest(
      sessionId = remote.config.sessionId,
      viewerId = viewerId,
      viewerName = viewerName,
      requestId = requestId,
      sentAtMs = atMs,
      clientLatestSeq = clientLatestSeq,
    )
    val payload = PopopxLiveTransportWire.sealSyncRequest(
      remote.contentKey,
      remote.config.sessionId,
      request,
    ) ?: return
    remote.pendingSyncRequests.entries.removeAll { atMs - it.value > SYNC_REQUEST_TTL_MS }
    remote.pendingSyncRequests[requestId] = atMs
    while (remote.pendingSyncRequests.size > MAX_PENDING_SYNC_REQUESTS) {
      val oldest = remote.pendingSyncRequests.keys.firstOrNull() ?: break
      remote.pendingSyncRequests.remove(oldest)
    }
    remote.lastSyncRequestAtMs = atMs
    remote.viewerPresenceSeq += 1
    sendViewerToHost(
      remote,
      PopopxLiveTransportFrame(
        op = PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ,
        sessionId = remote.config.sessionId,
        payload = payload,
        frameId = requestId,
        sentAtMs = atMs,
        seq = remote.viewerPresenceSeq,
        timestampMs = atMs,
        target = remote.config.hostId,
      ),
    )
    Log.i(
      "POPOPX_LIVE",
      "live_sync_req_sent session=${remote.config.sessionId} viewer=$viewerId request=$requestId " +
        "client_seq=$clientLatestSeq immediate=1",
    )
  }

  /** Ref-counts composed viewer sheets so a transient dispose cannot remove a newer sheet's joined entry. */
  fun retainViewerSheet(sessionId: String, viewerId: String): Any {
    val token = Any()
    synchronized(viewerMountTokens) {
      viewerMountTokens.getOrPut("$sessionId|$viewerId") { LinkedHashSet() }.add(token)
    }
    return token
  }

  fun releaseViewerSheet(sessionId: String, viewerId: String, token: Any) {
    val shouldLeave = synchronized(viewerMountTokens) {
      val key = "$sessionId|$viewerId"
      val tokens = viewerMountTokens[key] ?: return@synchronized false
      tokens.remove(token)
      if (tokens.isEmpty()) {
        viewerMountTokens.remove(key)
        true
      } else false
    }
    if (shouldLeave) leaveLive(sessionId, viewerId)
  }

  @Synchronized
  fun leaveLive(sessionId: String, viewerId: String, leaveAtMs: Long = nowMs()): Boolean {
    rooms[sessionId]?.let { room ->
      val removed = viewers.remove("$sessionId|$viewerId") != null
      if (removed) {
        room.online.remove(viewerId)
        publishState(room)
      }
      return removed
    }
    val remote = remoteRooms[sessionId] ?: return false
    val leaving = viewers.remove("$sessionId|$viewerId")
    val removed = leaving != null
    if (removed) {
      remote.online.remove(viewerId)
      publishRemoteState(remote, leaveAtMs)
      sendViewerPresence(remote, "leave", viewerId, leaving?.handle?.viewerName ?: "", leaveAtMs)
      val anyViewerLeft = viewers.values.any { it.handle.sessionId == sessionId }
      if (!anyViewerLeft && remote.xftpNodeId.isNotBlank()) {
        ioScope.launch { PopopxXftpNodeLocker.releaseSession(sessionId) }
      }
    }
    return removed
  }

  @Synchronized
  fun viewerHandle(sessionId: String, viewerId: String): PopopxLiveViewerHandle? =
    viewers["$sessionId|$viewerId"]?.handle

  /** Advances the 15-second preview countdown, action-cue timeouts and the host heartbeat. */
  @Synchronized
  fun tick(sessionId: String, nowMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    rooms[sessionId]?.let { room ->
      for (entry in viewers.values) {
        if (entry.handle.sessionId == sessionId) entry.handle.gate.tick(nowMs)
      }
      val expired = room.cues.expireOverdue(nowMs)
      if (expired.isNotEmpty()) publishState(room)
      if (transport != null && room.active) {
        val staleViewers = room.viewerLastSeenMs.filterValues { nowMs - it > VIEWER_PRESENCE_TTL_MS }.keys
        if (staleViewers.isNotEmpty()) {
          var changed = false
          for (viewerId in staleViewers) {
            room.viewerLastSeenMs.remove(viewerId)
            if (room.online.remove(viewerId)) changed = true
          }
          if (changed) publishState(room)
        }
        val hasViewers = room.online.isNotEmpty() || room.viewerLastSeenMs.isNotEmpty()
        if (hasViewers && nowMs - room.lastHeartbeatMs >= HEARTBEAT_INTERVAL_MS) {
          room.lastHeartbeatMs = nowMs
          if (nowMs - room.lastAnnounceMs >= ANNOUNCE_INTERVAL_MS) {
            sendAnnouncement(room, nowMs)
          }
          sendStateSync(room, nowMs)
        } else if (!hasViewers && nowMs - room.lastAnnounceMs >= ANNOUNCE_INTERVAL_MS) {
          sendAnnouncement(room, nowMs)
        }
      }
      val refreshed = snapshot(room, nowMs)
      if (refreshed != room.state.value) room.state.value = refreshed
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (remote.active && remote.lastSeenMs > 0L && nowMs - remote.lastSeenMs > REMOTE_ROOM_STALE_MS) {
      remote.active = false
      remote.endedAtMs = nowMs
      publishRemoteState(remote, nowMs)
    }
    for (entry in viewers.values) {
      if (entry.handle.sessionId == sessionId) entry.handle.gate.tick(nowMs)
    }
    if (remote.active && transport != null) {
      val localViewer = viewers.values.firstOrNull { it.handle.sessionId == sessionId }?.handle
      if (localViewer != null && nowMs - remote.lastViewerPresenceMs >= VIEWER_PRESENCE_HEARTBEAT_MS) {
        remote.lastViewerPresenceMs = nowMs
        sendViewerPresence(remote, "sync", localViewer.viewerId, localViewer.viewerName, nowMs)
      }
      if (localViewer != null) {
        remote.pendingSyncRequests.entries.removeAll { nowMs - it.value > SYNC_REQUEST_TTL_MS }
        val awaitingSync = remote.lastSyncAtMs <= 0L || remote.lastSyncAtMs < remote.lastSyncRequestAtMs
        val retryDelayMs = minOf(
          MAX_SYNC_RETRY_DELAY_MS,
          LIVE_SYNC_RETRY_MS shl remote.autoSyncRetries.coerceIn(0, 3),
        )
        if (
          awaitingSync &&
          remote.autoSyncRetries < MAX_AUTO_SYNC_RETRIES &&
          nowMs - remote.lastSyncRequestAtMs >= retryDelayMs
        ) {
          remote.autoSyncRetries += 1
          requestLiveSyncLocked(remote, localViewer.viewerId, localViewer.viewerName, remote.lastStateSeq.toInt(), nowMs)
        }
      }
    }
    val expired = remote.cues.expireOverdue(nowMs)
    if (expired.isNotEmpty()) publishRemoteState(remote, nowMs)
    val refreshedRemote = snapshotRemote(remote, nowMs)
    if (refreshedRemote != remote.state.value) remote.state.value = refreshedRemote
    return remote.state.value
  }

  @Synchronized
  fun unlockViewer(
    sessionId: String,
    viewerId: String,
    amountOverride: Int? = null,
  ): PopopxUnlockResult {
    val host = rooms[sessionId]
    val remote = remoteRooms[sessionId]
    val config = host?.config ?: remote?.config ?: return PopopxUnlockResult.Rejected("live room not found")
    val entry = viewers["$sessionId|$viewerId"]?.handle
      ?: return PopopxUnlockResult.Rejected("viewer not joined")
    if (!entry.gate.isPaid) return PopopxUnlockResult.Rejected("live is free")
    entry.gate.beginUnlock()
    val amount = amountOverride ?: config.entranceCost
    val result = ledger.unlockLive(sessionId, amount)
    entry.gate.completeUnlock(result)
    if (host != null) publishState(host) else remote?.let { publishRemoteState(it, nowMs()) }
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
    rooms[sessionId]?.let { room ->
      val entry = viewers["$sessionId|$viewerId"]?.handle
        ?: return PopopxLiveChatOutcome(PopopxLiveChatGateResult.PaidOnly)
      val hasPaid = entry.gate.state is PopopxLiveGateState.Unlocked || ledger.hasUnlockedLive(sessionId)
      return dispatchChat(room, entry.viewerId, entry.viewerName, text, entry.chatGate, false, atMs, hasPaid)
    }
    val remote = remoteRooms[sessionId] ?: return PopopxLiveChatOutcome(PopopxLiveChatGateResult.Empty)
    if (!remote.active) return PopopxLiveChatOutcome(PopopxLiveChatGateResult.Empty)
    val entry = viewers["$sessionId|$viewerId"]?.handle
      ?: return PopopxLiveChatOutcome(PopopxLiveChatGateResult.PaidOnly)
    val hasPaid = entry.gate.state is PopopxLiveGateState.Unlocked || ledger.hasUnlockedLive(sessionId)
    val result = entry.chatGate.submit(text, remote.config.resolvedChatPolicy, hasPaid, atMs, isHost = false)
    if (result !is PopopxLiveChatGateResult.Allowed) return PopopxLiveChatOutcome(result)
    val message = PopopxLiveChatMessage(
      messageId = popopxLiveNewId("msg"),
      sessionId = sessionId,
      senderId = entry.viewerId,
      senderName = entry.viewerName,
      text = result.text,
      createdAtMs = atMs,
    )
    val encoded = PopopxLiveWire.encodeChatMessage(message, remote.contentKey) ?: return PopopxLiveChatOutcome(PopopxLiveChatGateResult.Empty)
    appendMessage(remote.messages, message)
    publishRemoteState(remote, atMs)
    sendViewerToHost(
      remote,
      PopopxLiveTransportFrame(op = "chat", sessionId = sessionId, payload = encoded, frameId = message.messageId, sentAtMs = atMs),
    )
    return PopopxLiveChatOutcome(result, message, encoded)
  }

  private fun appendMessage(list: ArrayList<PopopxLiveChatMessage>, message: PopopxLiveChatMessage) {
    if (list.any { it.messageId == message.messageId }) return
    list.add(message)
    while (list.size > MAX_MESSAGES) list.removeAt(0)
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
    appendMessage(room.messages, message)
    publishState(room)
    if (encoded != null && transport != null) {
      sendHostToViewers(
        room,
        PopopxLiveTransportFrame(
          op = "chat",
          sessionId = room.config.sessionId,
          payload = encoded,
          frameId = message.messageId,
          sentAtMs = atMs,
        ),
      )
    }
    return PopopxLiveChatOutcome(result, message, encoded)
  }

  @Synchronized
  fun changeChatPolicy(sessionId: String, policy: String): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    val normalized = if (policy == PopopxLiveChatPolicy.PAID_ONLY) PopopxLiveChatPolicy.PAID_ONLY
    else PopopxLiveChatPolicy.EVERYONE
    room.config = room.config.copy(chatPolicy = normalized)
    publishState(room)
    broadcastConfig(room)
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
    broadcastConfig(room)
    return room.state.value
  }

  @Synchronized
  fun changeCamera(sessionId: String, frontCamera: Boolean): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    if (room.config.cameraFront == frontCamera) return room.state.value
    room.config = room.config.copy(cameraFront = frontCamera)
    Log.i("POPOPX_LIVE", "camera_switch session=$sessionId lens=${if (frontCamera) "front" else "back"}")
    publishState(room)
    broadcastConfig(room)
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
    if (transport == null) {
      val publication = room.publisher.publish(plaintext, timestampMs)
      room.segments.add(publication.index)
      while (room.segments.size > MAX_SEGMENTS) room.segments.removeAt(0)
      room.latestUploadedSeq = maxOf(room.latestUploadedSeq, publication.index.segmentIndex)
      publishState(room)
      return publication
    }
    val deterministicTransport = transport as? PopopxDeterministicSegmentTransport
    if (deterministicTransport != null) {
      val clockSeq = if (room.epochStartMs > 0L) {
        PopopxLiveSegmentClock.latestSeq(room.epochStartMs, timestampMs)
      } else 0
      val seq = maxOf(room.nextSegmentSeq, clockSeq)
      val address = PopopxLiveSegmentCrypto.deriveSegmentAddress(room.segmentRootKey, room.liveId, seq) ?: return null
      val rootKey = room.segmentRootKey
      val liveId = room.liveId
      room.nextSegmentSeq = seq + 1
      scheduleUpload(sessionId, "main", seq) {
        if (!isHostSessionActive(sessionId)) return@scheduleUpload
        val stale = synchronized(this@PopopxLiveRoomHub) {
          val current = rooms[sessionId]
          current == null || !current.active || (current.nextSegmentSeq - 1) - seq > MAX_STALE_UPLOAD_LAG_SEGMENTS
        }
        if (stale) {
          Log.i("POPOPX_LIVE", "segment_upload_skipped session=$sessionId seq=$seq reason=stale")
          return@scheduleUpload
        }
        val envelope = PopopxLiveSegmentCrypto.seal(rootKey, liveId, seq, plaintext) ?: run {
          Log.w("POPOPX_LIVE", "segment_seal_failed session=$sessionId seq=$seq")
          return@scheduleUpload
        }
        synchronized(this@PopopxLiveRoomHub) {
          rooms[sessionId]?.takeIf { it.active }?.segmentPool?.put(seq, envelope)
        }
        val locator = try {
          deterministicTransport.uploadSegmentAt(address, envelope)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_LIVE", "segment_upload_error session=$sessionId seq=$seq reason=${e::class.simpleName}")
          null
        }
        if (locator == null) {
          Log.w("POPOPX_LIVE", "segment_upload_failed session=$sessionId seq=$seq")
          recordXftpNodeOutcome(sessionId, hostSession = true, success = false)
          return@scheduleUpload
        }
        recordXftpNodeOutcome(sessionId, hostSession = true, success = true)
        Log.i("POPOPX_LIVE", "segment_uploaded session=$sessionId seq=$seq bytes=${envelope.size} deterministic=1")
        synchronized(this@PopopxLiveRoomHub) {
          rooms[sessionId]?.let { activeRoom ->
            val hintAt = nowMs()
            activeRoom.latestUploadedSeq = maxOf(activeRoom.latestUploadedSeq, seq)
            val addedHint = locator != address && locator.isNotBlank() &&
              addLocatorHintLocked(activeRoom, address, locator, hintAt, "main")
            if (activeRoom.active) {
              refreshHostViewerPresenceLocked(activeRoom, hintAt, "upload")
              publishState(activeRoom, hintAt)
            }
            if (addedHint && activeRoom.active) sendHintBatchLocked(activeRoom, hintAt)
          }
        }
      }
      return null
    }
    val sealed = room.publisher.seal(plaintext, timestampMs)
    val activeTransport = transport
    scheduleUpload(sessionId, "main", sealed.segmentIndex) {
      if (!isHostSessionActive(sessionId)) return@scheduleUpload
      val locator = try {
        activeTransport.uploadSegment(sealed.segmentId, sealed.ciphertext)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_LIVE", "segment_upload_error session=$sessionId index=${sealed.segmentIndex} reason=${e::class.simpleName}")
        null
      }
      if (locator == null) {
        Log.w("POPOPX_LIVE", "segment_upload_failed session=$sessionId index=${sealed.segmentIndex}")
        recordXftpNodeOutcome(sessionId, hostSession = true, success = false)
        return@scheduleUpload
      }
      recordXftpNodeOutcome(sessionId, hostSession = true, success = true)
      val publication = room.publisher.complete(sealed, locator)
      synchronized(this@PopopxLiveRoomHub) {
        if (!room.segments.any { it.segmentIndex == publication.index.segmentIndex }) {
          room.segments.add(publication.index)
          while (room.segments.size > MAX_SEGMENTS) room.segments.removeAt(0)
          room.latestUploadedSeq = maxOf(room.latestUploadedSeq, publication.index.segmentIndex)
          refreshHostViewerPresenceLocked(room, nowMs(), "upload")
          publishState(room)
        }
      }
      sendIndexFrame(room, publication.index)
      Log.i("POPOPX_LIVE", "segment_uploaded session=$sessionId index=${publication.index.segmentIndex} bytes=${publication.index.bytes}")
    }
    return null
  }

  @Synchronized
  fun openViewerSegment(
    sessionId: String,
    viewerId: String,
    segmentIndex: Int,
  ): PopopxSegmentOpenResult {
    rooms[sessionId]?.let { room ->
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
    val remote = remoteRooms[sessionId] ?: return PopopxSegmentOpenResult.Refused("live room not found")
    val entry = viewers["$sessionId|$viewerId"]
      ?: return PopopxSegmentOpenResult.Refused("viewer not joined")
    if (remote.config.paidEntrance) {
      entry.handle.gate.tick(nowMs())
      if (!entry.handle.gate.canPlay) return PopopxSegmentOpenResult.Refused("paywall locked")
    }
    val cached = remote.plaintextCache[segmentIndex]
    if (cached != null) return PopopxSegmentOpenResult.Opened(sessionId, segmentIndex, cached)
    return PopopxSegmentOpenResult.Refused("download required")
  }

  /**
   * Suspend variant used by the viewer UI: P2P peers first, then deterministic XFTP / legacy index fallback.
   * [lowLatencyXftp] is used by the background prefetch pipeline: when the deterministic locator hint is already
   * known it downloads XFTP directly instead of blocking on a slow SMP P2P round trip.
   */
  suspend fun openViewerSegmentSuspend(
    sessionId: String,
    viewerId: String,
    segmentIndex: Int,
    lowLatencyXftp: Boolean = false,
  ): PopopxSegmentOpenResult {
    if (segmentIndex < 0) return PopopxSegmentOpenResult.Refused("segment unknown")
    val key = "main|$sessionId|$viewerId|$segmentIndex"
    var existing: CompletableDeferred<PopopxSegmentOpenResult>? = null
    var owned: CompletableDeferred<PopopxSegmentOpenResult>? = null
    synchronized(this) {
      val current = inFlightOpens[key]
      if (current != null && !current.isCompleted) {
        existing = current
      } else {
        val created = CompletableDeferred<PopopxSegmentOpenResult>()
        inFlightOpens[key] = created
        owned = created
      }
    }
    existing?.let { return it.await() }
    val deferred = owned ?: return PopopxSegmentOpenResult.Refused("open cancelled")
    try {
      val result = openViewerSegmentSuspendInternal(sessionId, viewerId, segmentIndex, lowLatencyXftp)
      deferred.complete(result)
      return result
    } catch (e: CancellationException) {
      deferred.complete(PopopxSegmentOpenResult.Refused("open cancelled"))
      throw e
    } catch (e: Throwable) {
      val refused = PopopxSegmentOpenResult.Refused("open error")
      deferred.complete(refused)
      return refused
    } finally {
      synchronized(this) {
        if (inFlightOpens[key] === deferred) inFlightOpens.remove(key)
      }
    }
  }

  private suspend fun openViewerSegmentSuspendInternal(
    sessionId: String,
    viewerId: String,
    segmentIndex: Int,
    lowLatencyXftp: Boolean,
  ): PopopxSegmentOpenResult {
    var refusal: String? = null
    var info: Triple<PopopxSegmentIndex, ByteArray, ByteArray>? = null
    var deterministicInfo: Pair<String, ByteArray>? = null
    var cached: ByteArray? = null
    val isLocal = synchronized(this) {
      if (rooms.containsKey(sessionId)) {
        true
      } else {
        val remote = remoteRooms[sessionId]
        if (remote == null) {
          refusal = "live room not found"
          true
        } else {
          val entry = viewers["$sessionId|$viewerId"]
          if (entry == null) {
            refusal = "viewer not joined"
            true
          } else {
            if (remote.config.paidEntrance) {
              entry.handle.gate.tick(nowMs())
              if (!entry.handle.gate.canPlay) refusal = "paywall locked"
            }
            if (refusal == null) {
              remote.plaintextCache[segmentIndex]?.let { plain ->
                cached = plain
              }
              if (cached == null) {
                val root = remote.segmentRootKey
                val liveId = remote.liveId
                if (root != null && root.size == 32 && liveId.isNotBlank() && remote.epochStartMs > 0L) {
                  deterministicInfo = liveId to root
                } else {
                  val index = remote.segments.firstOrNull { it.segmentIndex == segmentIndex }
                  if (index == null) {
                    refusal = "segment unknown"
                  } else {
                    val expectedKey = base64UrlEncode(remote.signingPublicKey)
                    if (index.signingPublicKey != expectedKey) {
                      refusal = "signing key mismatch"
                    } else {
                      val signature = base64UrlDecode(index.signature)
                      if (signature == null) {
                        refusal = "missing signature"
                      } else if (!ed25519Verify(remote.signingPublicKey, index.canonical(), signature)) {
                        refusal = "bad signature"
                      } else if (remote.contentKey.size != 32) {
                        refusal = "bad key"
                      } else {
                        info = Triple(index, remote.contentKey, remote.signingPublicKey)
                      }
                    }
                  }
                }
              }
            }
            false
          }
        }
      }
    }
    if (isLocal) return synchronized(this) { openViewerSegment(sessionId, viewerId, segmentIndex) }
    refusal?.let { return PopopxSegmentOpenResult.Refused(it) }
    cached?.let { return PopopxSegmentOpenResult.Opened(sessionId, segmentIndex, it) }
    deterministicInfo?.let { (liveId, root) ->
      val address = PopopxLiveSegmentCrypto.deriveSegmentAddress(root, liveId, segmentIndex)
        ?: return PopopxSegmentOpenResult.Refused("bad key")
      val pooled: ByteArray? = synchronized(this) {
        remoteRooms[sessionId]?.segmentPool?.get(segmentIndex)
      }
      var fromPeer = false
      val selfPeerId = localPeerId.ifBlank { viewerId }
      var peers: List<PopopxPeerCandidate> = emptyList()
      var p2pAllowed = true
      var p2pBudgetOk = true
      synchronized(this) {
        remoteRooms[sessionId]?.let { remote ->
          peers = remotePeerCandidatesLocked(remote, selfPeerId)
          p2pAllowed = remote.p2pBackoffUntilMs <= nowMs()
          p2pBudgetOk = p2pCarrierBudgetCheck(
            remote.effectiveQuality.targetBitrateBps,
            MAIN_TRACK_AUDIO_BITRATE_BPS,
          )
        }
      }
      val activeDeterministic = transport as? PopopxDeterministicSegmentTransport
      val locatorReady = lowLatencyXftp && activeDeterministic?.hasSegmentAt(address) == true
      var fetched: ByteArray? = pooled
      if (fetched == null && !locatorReady && peerTransport != null && peers.isNotEmpty() && p2pAllowed && p2pBudgetOk) {
        val activePeerTransport = peerTransport
        fetched = PopopxLiveP2PFetch.fetchFirstValid(
          peerTransport = activePeerTransport,
          peers = peers,
          sessionId = sessionId,
          seq = segmentIndex,
          address = address,
          timeoutMs = if (lowLatencyXftp) LOW_LATENCY_PEER_TIMEOUT_MS else PopopxLiveP2PFetch.PEER_TIMEOUT_MS,
          validate = { candidate -> PopopxLiveSegmentCrypto.verifyIntegrity(root, liveId, segmentIndex, candidate) },
        )
        fromPeer = fetched != null
        if (fetched == null) {
          val at = nowMs()
          synchronized(this) {
            remoteRooms[sessionId]?.let { remote ->
              remote.p2pMisses += 1
              recordP2PWindowLocked(remote, hit = false)
              remote.p2pBackoffUntilMs = at + P2P_MISS_BACKOFF_MS
              publishRemoteState(remote, at)
            }
          }
        }
      }
      val resolvedEnvelope: ByteArray = if (fetched != null) {
        fetched
      } else {
        val deterministicTransport = activeDeterministic
          ?: return PopopxSegmentOpenResult.Refused("transport unavailable")
        val downloaded = try {
          deterministicTransport.downloadSegmentAt(address)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          null
        }
        if (downloaded == null) {
          recordXftpNodeOutcome(sessionId, hostSession = false, success = false)
          return PopopxSegmentOpenResult.Refused("missing object")
        }
        if (!PopopxLiveSegmentCrypto.verifyIntegrity(root, liveId, segmentIndex, downloaded)) {
          recordXftpNodeOutcome(sessionId, hostSession = false, success = false)
          return PopopxSegmentOpenResult.Refused("digest mismatch")
        }
        recordXftpNodeOutcome(sessionId, hostSession = false, success = true)
        downloaded
      }
      val plaintext = PopopxLiveSegmentCrypto.open(root, liveId, segmentIndex, resolvedEnvelope)
        ?: return PopopxSegmentOpenResult.Refused("decrypt failed")
      val at = nowMs()
      synchronized(this) {
        remoteRooms[sessionId]?.let { remote ->
          remote.segmentPool.put(segmentIndex, resolvedEnvelope)
          if (fromPeer) {
            remote.p2pHits += 1
            remote.p2pSavedXftpBytes += resolvedEnvelope.size
            recordP2PWindowLocked(remote, hit = true)
            remote.p2pBackoffUntilMs = 0L
          }
          remote.plaintextCache[segmentIndex] = plaintext
          while (remote.plaintextCache.size > MAX_CACHED_SEGMENTS) {
            val oldest = remote.plaintextCache.keys.firstOrNull() ?: break
            remote.plaintextCache.remove(oldest)
          }
          publishRemoteState(remote, at)
        }
      }
      noteViewerSegmentPulled(sessionId, viewerId, at)
      return PopopxSegmentOpenResult.Opened(sessionId, segmentIndex, plaintext)
    }
    val (index, contentKey, _) = info ?: return PopopxSegmentOpenResult.Refused("segment unknown")
    val activeTransport = transport ?: return PopopxSegmentOpenResult.Refused("transport unavailable")
    val ciphertext = try {
      activeTransport.downloadSegment(index.locator)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      null
    }
    if (ciphertext == null) {
      recordXftpNodeOutcome(sessionId, hostSession = false, success = false)
      return PopopxSegmentOpenResult.Refused("missing object")
    }
    if (ciphertext.size.toLong() != index.bytes) {
      recordXftpNodeOutcome(sessionId, hostSession = false, success = false)
      return PopopxSegmentOpenResult.Refused("size mismatch")
    }
    if (sha256Hex(ciphertext) != index.sha256) {
      recordXftpNodeOutcome(sessionId, hostSession = false, success = false)
      return PopopxSegmentOpenResult.Refused("digest mismatch")
    }
    recordXftpNodeOutcome(sessionId, hostSession = false, success = true)
    val nonce = base64UrlDecode(index.iv)
    if (nonce == null || nonce.size != AEAD_NONCE_BYTES) return PopopxSegmentOpenResult.Refused("bad nonce")
    val aad = "${index.sessionId}|${index.segmentIndex}|${index.timestampMs}".encodeToByteArray()
    val plaintext = aesGcmOpen(contentKey, nonce, ciphertext, aad)
      ?: return PopopxSegmentOpenResult.Refused("decrypt failed")
    synchronized(this) {
      remoteRooms[sessionId]?.let { remote ->
        remote.plaintextCache[segmentIndex] = plaintext
        while (remote.plaintextCache.size > MAX_CACHED_SEGMENTS) {
          val oldest = remote.plaintextCache.keys.firstOrNull() ?: break
          remote.plaintextCache.remove(oldest)
        }
      }
    }
    return PopopxSegmentOpenResult.Opened(sessionId, segmentIndex, plaintext)
  }

  private fun remotePeerCandidatesLocked(remote: RemoteRoom, selfPeerId: String): List<PopopxPeerCandidate> =
    mergePeerCandidates(remote.seedCandidates, remote.peerAdverts.values, selfPeerId)

  private fun mergePeerCandidates(
    seedCandidates: Collection<PopopxPeerCandidate>,
    adverts: Collection<PopopxLivePeerAdvert>,
    excludePeerId: String,
  ): List<PopopxPeerCandidate> {
    val combined = LinkedHashMap<String, PopopxPeerCandidate>()
    for (candidate in seedCandidates) combined[candidate.peerId] = candidate
    for (advert in adverts) {
      val kind = PopopxPeerNodeKind.fromWire(advert.nodeKind) ?: PopopxPeerNodeKind.WIFI
      combined[advert.peerId] = PopopxPeerCandidate(
        peerId = advert.peerId,
        nodeKind = kind,
        sameGroupFriend = advert.sameGroupFriend,
        canServe = advert.canServe,
        lastSeenMs = advert.updatedAtMs,
      )
    }
    return PopopxPeerRanking.seedOrder(combined.values.filter { it.peerId != excludePeerId })
  }

  private fun recordP2PWindowLocked(remote: RemoteRoom, hit: Boolean) {
    val (hitRate, fallbackRate) = updateP2PWindowLocked(remote.p2pOutcomes, remote.seedQuota, hit)
    remote.lastHitRate = hitRate
    remote.lastFallbackRate = fallbackRate
  }

  private fun updateP2PWindowLocked(
    outcomes: ArrayDeque<Boolean>,
    quota: PopopxSeedQuotaController,
    hit: Boolean,
  ): Pair<Double, Double> {
    outcomes.addLast(hit)
    while (outcomes.size > P2P_WINDOW_SAMPLES) outcomes.removeFirst()
    val total = outcomes.size
    val hits = outcomes.count { it }
    val hitRate = if (total == 0) 0.0 else hits.toDouble() / total.toDouble()
    val fallbackRate = 1.0 - hitRate
    quota.observe(hitRate = hitRate, fallbackRate = fallbackRate, stalls = 0)
    return hitRate to fallbackRate
  }

  @Synchronized
  fun reportUplinkSample(
    sessionId: String,
    queueDelayMs: Long,
    packetLossRate: Double,
    atMs: Long = nowMs(),
  ): PopopxAbrState? {
    val room = rooms[sessionId] ?: return null
    room.lastQueueDelayMs = queueDelayMs
    room.lastPacketLossRate = packetLossRate
    room.quality.observe(
      viewerCount = room.online.size,
      queueDelayMs = queueDelayMs,
      packetLossRate = packetLossRate,
      fallbackRate = room.seedQuota.lastFallbackRate,
      atMs = atMs,
    )
    val state = room.abr.observe(chat.popopx.common.media.pipeline.PopopxAbrSample(atMs, queueDelayMs, packetLossRate))
    publishState(room, atMs)
    return state
  }

  @Synchronized
  fun recordLike(
    sessionId: String,
    viewerId: String,
    count: Int = 1,
    atMs: Long = nowMs(),
  ): Long {
    rooms[sessionId]?.let { room ->
      if (!room.active || count <= 0) return room.totalLikes
      val cleanCount = count.coerceIn(1, 50)
      room.interactions.recordLike(viewerId, cleanCount, atMs)
      room.totalLikes += cleanCount
      publishState(room)
      return room.totalLikes
    }
    val remote = remoteRooms[sessionId] ?: return 0L
    if (!remote.active || count <= 0) return remote.totalLikes
    val cleanCount = count.coerceIn(1, 50)
    remote.interactions.recordLike(viewerId, cleanCount, atMs)
    remote.totalLikes += cleanCount
    publishRemoteState(remote, atMs)
    return remote.totalLikes
  }

  @Synchronized
  fun recordPresence(
    sessionId: String,
    viewerId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveLikeFrame? {
    rooms[sessionId]?.let { room ->
      if (!room.active) return null
      room.online.add(viewerId)
      room.interactions.recordPresence(viewerId, atMs)
      publishState(room)
      return snapshot(room, atMs).toLikeFrame(room)
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active) return null
    remote.online.add(viewerId)
    remote.interactions.recordPresence(viewerId, atMs)
    remote.lastSeenMs = atMs
    publishRemoteState(remote, atMs)
    return remote.latestLikeFrame ?: PopopxLiveLikeFrame(
      sessionId = sessionId,
      windowStartMs = (atMs - remote.interactions.windowMs).coerceAtLeast(0L),
      windowEndMs = atMs,
      totalLikes = 0,
      likesByViewer = emptyMap(),
      onlineViewerIds = remote.online.toSet(),
    )
  }

  /** Drains the 1.5 second sliding window into one small control frame. */
  @Synchronized
  fun flushInteractions(
    sessionId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveLikeFrame? {
    rooms[sessionId]?.let { room ->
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
    val remote = remoteRooms[sessionId] ?: return null
    val aggregate = remote.interactions.drain(atMs)
    val frame = PopopxLiveLikeFrame(
      sessionId = sessionId,
      windowStartMs = aggregate.windowStartMs,
      windowEndMs = aggregate.windowEndMs,
      totalLikes = aggregate.totalLikes,
      likesByViewer = aggregate.likesByViewer,
      onlineViewerIds = aggregate.onlineViewerIds + remote.online,
    )
    remote.latestLikeFrame = frame
    publishRemoteState(remote, atMs)
    if (transport != null && frame.totalLikes > 0) {
      val payload = PopopxLiveTransportWire.sealLike(remote.contentKey, sessionId, frame)
      if (payload != null) {
        sendViewerToHost(
          remote,
          PopopxLiveTransportFrame(
            op = "like",
            sessionId = sessionId,
            payload = payload,
            frameId = "like.${frame.windowEndMs}.${frame.totalLikes}",
            sentAtMs = atMs,
          ),
        )
      }
    }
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
    targetSpeakerId: String = "",
  ): PopopxLiveTipOutcome {
    val host = rooms[sessionId]
    val remote = remoteRooms[sessionId]
    val config = host?.config ?: remote?.config ?: return PopopxLiveTipOutcome(PopopxTipResult.Rejected("live room not found"))
    val action = actionId?.let { id -> config.resolvedActions.firstOrNull { it.id == id } }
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
        if (host != null) publishStats(host) else remote?.let { publishRemoteState(it, atMs) }
        return PopopxLiveTipOutcome(result)
      }
    }
    val contentKey = host?.contentKey ?: remote!!.contentKey
    val payload = PopopxLiveWire.actionTipFromRecord(record).copy(targetSpeakerId = targetSpeakerId.trim().take(64))
    val encoded = PopopxLiveWire.encodeActionTip(payload, contentKey)
    var cue: PopopxActionCueSnapshot? = null
    var cueEncoded: String? = null
    val messages = host?.messages ?: remote!!.messages
    if (host != null) host.latestActionTip = payload else remote?.latestActionTip = payload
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
      val cuesQueue = host?.cues ?: remote!!.cues
      when (val added = cuesQueue.enqueue(snapshot)) {
        is PopopxActionQueueResult.Added -> {
          val active = cuesQueue.activateNext(now) ?: added.cue
          cue = active
          cueEncoded = PopopxLiveWire.encodeCue(active.toBroadcast(), contentKey)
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
      appendMessage(messages, chat)
    }
    if (host != null) {
      publishStats(host)
      if (transport != null && encoded != null) {
        val bundle = PopopxLiveTransportWire.sealTipBundle(host.contentKey, sessionId, encoded, cueEncoded)
        if (bundle != null) {
          sendHostToViewers(
            host,
            PopopxLiveTransportFrame(
              op = "tip",
              sessionId = sessionId,
              payload = bundle,
              frameId = "tip.${record.tipId}",
              sentAtMs = atMs,
            ),
          )
        }
      }
    } else if (remote != null) {
      remote.stateTotalTips = null
      remote.stateLeaderboard = null
      publishRemoteState(remote, atMs)
      if (transport != null && encoded != null) {
        val bundle = PopopxLiveTransportWire.sealTipBundle(remote.contentKey, sessionId, encoded, cueEncoded)
        if (bundle != null) {
          sendViewerToHost(
            remote,
            PopopxLiveTransportFrame(
              op = "tip",
              sessionId = sessionId,
              payload = bundle,
              frameId = "tip.${record.tipId}",
              sentAtMs = atMs,
            ),
          )
        }
      }
    }
    return PopopxLiveTipOutcome(result, payload, encoded, cue, cueEncoded)
  }

  @Synchronized
  fun completeCue(
    sessionId: String,
    cueId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveCueOutcome {
    val host = rooms[sessionId]
    if (host != null) {
      val result = host.cues.complete(cueId, atMs)
      if (result !is PopopxActionQueueResult.Transitioned) return PopopxLiveCueOutcome()
      publishState(host)
      val encoded = PopopxLiveWire.encodeCue(result.cue.toBroadcast(), host.contentKey)
      sendCueFrame(host, sessionId, encoded, atMs)
      return PopopxLiveCueOutcome(result.cue, encoded)
    }
    val remote = remoteRooms[sessionId] ?: return PopopxLiveCueOutcome()
    val result = remote.cues.complete(cueId, atMs)
    if (result !is PopopxActionQueueResult.Transitioned) return PopopxLiveCueOutcome()
    publishRemoteState(remote, atMs)
    return PopopxLiveCueOutcome(result.cue, PopopxLiveWire.encodeCue(result.cue.toBroadcast(), remote.contentKey))
  }

  @Synchronized
  fun activateNextCue(
    sessionId: String,
    atMs: Long = nowMs(),
  ): PopopxLiveCueOutcome {
    val host = rooms[sessionId]
    if (host != null) {
      val active = host.cues.activateNext(atMs) ?: return PopopxLiveCueOutcome()
      publishState(host)
      val encoded = PopopxLiveWire.encodeCue(active.toBroadcast(), host.contentKey)
      sendCueFrame(host, sessionId, encoded, atMs)
      return PopopxLiveCueOutcome(active, encoded)
    }
    val remote = remoteRooms[sessionId] ?: return PopopxLiveCueOutcome()
    val active = remote.cues.activateNext(atMs) ?: return PopopxLiveCueOutcome()
    publishRemoteState(remote, atMs)
    return PopopxLiveCueOutcome(active, PopopxLiveWire.encodeCue(active.toBroadcast(), remote.contentKey))
  }

  @Synchronized
  fun expireCues(sessionId: String, atMs: Long = nowMs()): List<PopopxLiveCueOutcome> {
    val host = rooms[sessionId]
    if (host != null) {
      val expired = host.cues.expireOverdue(atMs)
      if (expired.isNotEmpty()) publishState(host)
      return expired.map { cue ->
        val encoded = PopopxLiveWire.encodeCue(cue.toBroadcast(), host.contentKey)
        sendCueFrame(host, sessionId, encoded, atMs)
        PopopxLiveCueOutcome(cue, encoded)
      }
    }
    val remote = remoteRooms[sessionId] ?: return emptyList()
    val expired = remote.cues.expireOverdue(atMs)
    if (expired.isNotEmpty()) publishRemoteState(remote, atMs)
    return expired.map { cue -> PopopxLiveCueOutcome(cue, PopopxLiveWire.encodeCue(cue.toBroadcast(), remote.contentKey)) }
  }

  @Synchronized
  fun decodeChatForSession(sessionId: String, encoded: String): PopopxLiveChatMessage? {
    val key = rooms[sessionId]?.contentKey ?: remoteRooms[sessionId]?.contentKey ?: return null
    return PopopxLiveWire.decodeChatMessage(encoded, key, sessionId)
  }

  @Synchronized
  fun decodeActionTipForSession(sessionId: String, encoded: String): PopopxLiveActionTipPayload? {
    val key = rooms[sessionId]?.contentKey ?: remoteRooms[sessionId]?.contentKey ?: return null
    return PopopxLiveWire.decodeActionTip(encoded, key, sessionId)
  }

  @Synchronized
  fun decodeCueForSession(sessionId: String, encoded: String): PopopxLiveCueBroadcast? {
    val key = rooms[sessionId]?.contentKey ?: remoteRooms[sessionId]?.contentKey ?: return null
    return PopopxLiveWire.decodeCue(encoded, key, sessionId)
  }

  @Synchronized
  fun ledgerStats(sessionId: String) = ledger.tipStats(sessionId)

  private fun mergedStats(sessionId: String, extraTips: Collection<PopopxLiveActionTipPayload>): Pair<Int, List<PopopxTipLeaderboardEntry>> {
    val ledgerStats = ledger.tipStats(sessionId)
    val ledgerTipIds = ledger.tipsForSession(sessionId).map { it.tipId }.toSet()
    var total = ledgerStats.totalAmount
    val rows = LinkedHashMap<String, Triple<String, Int, Int>>()
    ledgerStats.leaderboard.forEach { entry ->
      rows[entry.senderId] = Triple(entry.senderName, entry.totalAmount, entry.tipCount)
    }
    for (tip in extraTips) {
      if (tip.tipId in ledgerTipIds) continue
      total += tip.amount
      val current = rows[tip.senderId]
      rows[tip.senderId] = if (current == null) Triple(tip.senderName, tip.amount, 1)
      else Triple(current.first, current.second + tip.amount, current.third + 1)
    }
    val leaderboard = rows.map { (senderId, values) ->
      PopopxTipLeaderboardEntry(senderId, values.first, values.second, values.third)
    }.sortedWith(compareByDescending<PopopxTipLeaderboardEntry> { it.totalAmount }.thenBy { it.senderId })
    return total to leaderboard
  }

  @Synchronized
  fun interactionWindowMs(sessionId: String): Long =
    rooms[sessionId]?.interactions?.windowMs
      ?: remoteRooms[sessionId]?.interactions?.windowMs
      ?: PopopxInteractionAggregator.DEFAULT_WINDOW_MS

  @Synchronized
  fun hasSegmentLocator(sessionId: String, seq: Int): Boolean {
    if (seq < 0) return false
    val deterministicTransport = transport as? PopopxDeterministicSegmentTransport ?: return false
    val remote = remoteRooms[sessionId] ?: return false
    val root = remote.segmentRootKey ?: return false
    if (root.size != 32 || remote.liveId.isBlank()) return false
    val address = PopopxLiveSegmentCrypto.deriveSegmentAddress(root, remote.liveId, seq) ?: return false
    return deterministicTransport.hasSegmentAt(address)
  }

  @Synchronized
  fun readySegmentSeq(
    sessionId: String,
    latest: Int,
    minExclusive: Int,
    lookback: Int = 64,
  ): Int? {
    if (latest < 0) return null
    val floor = maxOf(0, latest - lookback.coerceAtLeast(1) + 1, minExclusive + 1)
    if (floor > latest) return null
    for (seq in latest downTo floor) {
      if (hasSegmentLocator(sessionId, seq)) return seq
    }
    return null
  }

  @Synchronized
  fun hasStageSegmentLocator(sessionId: String, speakerId: String, seq: Int): Boolean {
    if (speakerId.isBlank() || seq < 0) return false
    val deterministicTransport = transport as? PopopxDeterministicSegmentTransport ?: return false
    rooms[sessionId]?.let { room ->
      if (!room.active || room.stage.seat(speakerId) == null || room.segmentRootKey.size != 32) return false
      val address = room.stage.trackAddress(speakerId, seq) ?: return false
      if (room.stage.getTrackSegment(speakerId, seq) != null) return true
      return deterministicTransport.hasSegmentAt(address)
    }
    val remote = remoteRooms[sessionId] ?: return false
    if (remote.segmentRootKey?.size != 32) return false
    val address = remote.stage.trackAddress(speakerId, seq) ?: return false
    if (remote.stage.getTrackSegment(speakerId, seq) != null) return true
    return deterministicTransport.hasSegmentAt(address)
  }

  @Synchronized
  fun readyStageSegmentSeq(
    sessionId: String,
    speakerId: String,
    latest: Int,
    minExclusive: Int,
    lookback: Int = 64,
  ): Int? {
    if (speakerId.isBlank() || latest < 0) return null
    val floor = maxOf(0, latest - lookback.coerceAtLeast(1) + 1, minExclusive + 1)
    if (floor > latest) return null
    for (seq in latest downTo floor) {
      if (hasStageSegmentLocator(sessionId, speakerId, seq)) return seq
    }
    return null
  }

  /**
   * True when this device may request a freshly published stage track sequence from a known peer even before any
   * XFTP locator hint arrives: peer transport installed, room active, peer candidates present, and the P2P miss
   * backoff window elapsed.
   */
  @Synchronized
  fun canStageP2P(sessionId: String, viewerId: String): Boolean {
    if (peerTransport == null) return false
    val now = nowMs()
    rooms[sessionId]?.let { room ->
      if (!room.active || room.p2pBackoffUntilMs > now) return false
      val self = localPeerId.ifBlank { viewerId }
      return mergePeerCandidates(room.seedCandidates, room.peerAdverts.values, self).isNotEmpty()
    }
    val remote = remoteRooms[sessionId] ?: return false
    if (!remote.active || remote.p2pBackoffUntilMs > now) return false
    val self = resolveSelfPeerId(sessionId, viewerId)
    return remotePeerCandidatesLocked(remote, self).isNotEmpty()
  }

  @Synchronized
  fun deterministicSegmentsEnabled(sessionId: String): Boolean {
    if (rooms.containsKey(sessionId)) return transport is PopopxDeterministicSegmentTransport
    val remote = remoteRooms[sessionId] ?: return false
    return remote.segmentRootKey?.size == 32 && remote.liveId.isNotBlank() && remote.epochStartMs > 0L
  }

  @Synchronized
  fun expectedSegmentSeq(sessionId: String, atMs: Long = nowMs()): Int {
    rooms[sessionId]?.let { room ->
      return if (transport is PopopxDeterministicSegmentTransport) {
        PopopxLiveSegmentClock.latestSeq(room.epochStartMs, atMs)
      } else {
        room.segments.lastOrNull()?.segmentIndex ?: -1
      }
    }
    remoteRooms[sessionId]?.let { remote ->
      val deterministic = remote.segmentRootKey?.size == 32 && remote.liveId.isNotBlank() && remote.epochStartMs > 0L
      return if (deterministic) {
        PopopxLiveSegmentClock.latestSeq(remote.epochStartMs, atMs)
      } else {
        remote.segments.lastOrNull()?.segmentIndex ?: -1
      }
    }
    return -1
  }

  @Synchronized
  fun nextSegmentTargetSeq(sessionId: String, nextSequentialSeq: Int, atMs: Long = nowMs()): Int {
    val deterministic = deterministicSegmentsEnabled(sessionId)
    if (!deterministic) return expectedSegmentSeq(sessionId, atMs)
    return PopopxLiveSegmentClock.nextTargetSeq(nextSequentialSeq, expectedSegmentSeq(sessionId, atMs))
  }

  @Synchronized
  fun reconnectSegmentSeq(sessionId: String, atMs: Long = nowMs()): Int {
    val latest = expectedSegmentSeq(sessionId, atMs)
    if (!deterministicSegmentsEnabled(sessionId)) return latest
    val epoch = rooms[sessionId]?.epochStartMs ?: remoteRooms[sessionId]?.epochStartMs ?: return latest
    return PopopxLiveSegmentClock.reconnectTargetSeq(epoch, atMs)
  }

  @Synchronized
  fun setBandwidthSharingEnabled(sessionId: String, enabled: Boolean): PopopxLiveRoomSnapshot? {
    rooms[sessionId]?.let { room ->
      room.p2pSharingEnabled = enabled
      publishState(room)
      sendHostPeerAdvert(room, nowMs())
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    remote.p2pSharingEnabled = enabled
    publishRemoteState(remote, nowMs())
    val viewerId = localViewerIdForLocked(sessionId)
    if (viewerId.isNotBlank()) sendPeerAdvert(remote, viewerId, nowMs())
    return remote.state.value
  }

  @Synchronized
  fun announcePeer(
    sessionId: String,
    viewerId: String,
    nodeKind: String = "",
    sameGroupFriend: Boolean = false,
    atMs: Long = nowMs(),
  ): PopopxLiveRoomSnapshot? {
    val remote = remoteRooms[sessionId] ?: return rooms[sessionId]?.state?.value
    sendPeerAdvert(remote, viewerId, atMs, nodeKind, sameGroupFriend)
    remote.lastSeenMs = atMs
    publishRemoteState(remote, atMs)
    return remote.state.value
  }

  @Synchronized
  fun registerPeerCandidate(sessionId: String, candidate: PopopxPeerCandidate): PopopxLiveRoomSnapshot? {
    if (candidate.peerId.isBlank()) return roomSnapshot(sessionId)
    rooms[sessionId]?.let { room ->
      room.seedCandidates = room.seedCandidates.filter { it.peerId != candidate.peerId } + candidate
      publishState(room)
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    remote.seedCandidates = remote.seedCandidates.filter { it.peerId != candidate.peerId } + candidate
    publishRemoteState(remote, nowMs())
    return remote.state.value
  }

  @Synchronized
  fun updatePeerCandidates(sessionId: String, candidates: List<PopopxPeerCandidate>): PopopxLiveRoomSnapshot? {
    val clean = candidates.filter { it.peerId.isNotBlank() }
    rooms[sessionId]?.let { room ->
      room.seedCandidates = clean
      publishState(room)
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    remote.seedCandidates = clean
    publishRemoteState(remote, nowMs())
    return remote.state.value
  }

  @Synchronized
  fun reportP2POutcome(sessionId: String, hit: Boolean, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    rooms[sessionId]?.let { room ->
      val (hitRate, fallbackRate) = updateP2PWindowLocked(room.p2pOutcomes, room.seedQuota, hit)
      room.lastHitRate = hitRate
      room.lastFallbackRate = fallbackRate
      publishState(room, atMs)
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    recordP2PWindowLocked(remote, hit)
    publishRemoteState(remote, atMs)
    return remote.state.value
  }

  /** Returns cached ciphertext for another viewer only when the mobile data/battery guard allows uploads. */
  @Synchronized
  fun segmentForPeer(sessionId: String, seq: Int): ByteArray? {
    val enabled = rooms[sessionId]?.p2pSharingEnabled ?: remoteRooms[sessionId]?.p2pSharingEnabled ?: return null
    val guard = PopopxLiveP2PGuard(enabled = enabled, status = deviceStatus())
    if (!guard.serveAllowed) return null
    val remote = remoteRooms[sessionId] ?: return null
    return remote.segmentPool.get(seq)?.copyOf()
  }
  /**
   * Ciphertext-only P2P data-plane responder used by the production transport core. Validates that [address] actually
   * derives from the room root for either the main live lane or [speakerId]'s stage track before returning ciphertext.
   */
  @Synchronized
  fun segmentForPeerAddress(sessionId: String, seq: Int, address: String, speakerId: String = ""): ByteArray? {
    fun miss(reason: String): ByteArray? {
      Log.i("POPOPX_LIVE", "p2p_serve_miss session=$sessionId speaker=${speakerId.ifBlank { "main" }} seq=$seq reason=$reason")
      return null
    }
    if (seq < 0 || address.length != 64) return miss("bad_request")
    val host = rooms[sessionId]
    val remote = remoteRooms[sessionId]
    val enabled = host?.p2pSharingEnabled ?: remote?.p2pSharingEnabled ?: return miss("no_room")
    val guard = PopopxLiveP2PGuard(enabled = enabled, status = deviceStatus())
    if (!guard.serveAllowed) return miss("guard")
    if (speakerId.isNotBlank()) {
      val stage = host?.stage ?: remote?.stage ?: return miss("no_stage")
      val expected = stage.trackAddress(speakerId, seq) ?: return miss("no_key")
      if (expected != address) return miss("address_mismatch")
      return stage.seatSegmentForPeer(speakerId, seq)?.copyOf() ?: miss("pool_miss")
    }
    val roomRootKey = host?.segmentRootKey ?: remote?.segmentRootKey ?: return miss("no_key")
    val liveId = host?.liveId ?: remote?.liveId ?: return miss("no_key")
    val expected = PopopxLiveSegmentCrypto.deriveSegmentAddress(roomRootKey, liveId, seq) ?: return miss("no_key")
    if (expected != address) return miss("address_mismatch")
    val pool = host?.segmentPool ?: remote?.segmentPool ?: return miss("pool_miss")
    return pool.get(seq)?.copyOf() ?: miss("pool_miss")
  }

  @Synchronized
  fun stageSnapshot(sessionId: String): PopopxStageSnapshot? =
    rooms[sessionId]?.stage?.snapshot(nowMs()) ?: remoteRooms[sessionId]?.stage?.snapshot(nowMs())

  @Synchronized
  fun setStageMode(sessionId: String, mode: PopopxStageMode, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    if (!room.stage.switchMode(mode, atMs)) return room.state.value
    Log.i("POPOPX_LIVE", "stage_mode session=$sessionId mode=${mode.wireValue}")
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun setStagePrefer720p(sessionId: String, enabled: Boolean, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    room.stage.setPrefer720p(enabled)
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun requestStage(
    sessionId: String,
    viewerId: String,
    displayName: String = "",
    atMs: Long = nowMs(),
  ): PopopxStageResult {
    rooms[sessionId]?.let { room ->
      if (!room.active) return PopopxStageResult.Rejected("live ended")
      val auto = room.stage.mode == PopopxStageMode.MEETING && !room.stage.isFull
      val result = room.stage.requestStage(viewerId, displayName, atMs, autoAdmit = auto)
      if (result !is PopopxStageResult.Rejected) {
        publishState(room, atMs)
        sendStateSync(room, atMs)
      }
      return result
    }
    val remote = remoteRooms[sessionId] ?: return PopopxStageResult.Rejected("live room not found")
    val result = remote.stage.raiseHand(viewerId, displayName, atMs)
    if (result is PopopxStageResult.Raised) {
      sendStageActionFrame(
        remote,
        PopopxStageAction(
          action = "raise_hand",
          actorId = viewerId,
          actorName = displayName,
          atMs = atMs,
        ),
        atMs,
      )
      publishRemoteState(remote, atMs)
    }
    return result
  }

  @Synchronized
  fun approveStageRequest(sessionId: String, viewerId: String, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    val result = room.stage.approveRaisedHand(viewerId, atMs)
    if (result is PopopxStageResult.Rejected) return null
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun declineStageRequest(sessionId: String, viewerId: String, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    if (!room.stage.declineRaisedHand(viewerId)) return null
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun inviteStageSpeaker(
    sessionId: String,
    speakerId: String,
    displayName: String = "",
    atMs: Long = nowMs(),
  ): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    val result = room.stage.inviteSpeaker(speakerId, displayName, atMs)
    if (result is PopopxStageResult.Rejected) return null
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun leaveStageSeat(sessionId: String, speakerId: String, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    rooms[sessionId]?.let { room ->
      if (!room.active) return room.state.value
      if (room.stage.leaveStage(speakerId, atMs) is PopopxStageResult.Rejected) return null
      publishState(room, atMs)
      sendStateSync(room, atMs)
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (remote.stage.leaveStage(speakerId, atMs) is PopopxStageResult.Rejected) return null
    sendStageActionFrame(
      remote,
      PopopxStageAction(action = "leave", actorId = speakerId, atMs = atMs),
      atMs,
    )
    publishRemoteState(remote, atMs)
    return remote.state.value
  }

  @Synchronized
  fun removeStageSpeaker(sessionId: String, speakerId: String, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    if (room.stage.removeSpeaker(speakerId, atMs) is PopopxStageResult.Rejected) return null
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun setStageMicMuted(
    sessionId: String,
    speakerId: String,
    muted: Boolean,
    atMs: Long = nowMs(),
  ): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    if (room.stage.setMicMuted(speakerId, muted, atMs) is PopopxStageResult.Rejected) return null
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun toggleStageMic(sessionId: String, speakerId: String, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    rooms[sessionId]?.let { room ->
      if (!room.active) return room.state.value
      if (room.stage.toggleMic(speakerId, atMs) is PopopxStageResult.Rejected) return null
      publishState(room, atMs)
      sendStateSync(room, atMs)
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (remote.stage.toggleMic(speakerId, atMs) is PopopxStageResult.Rejected) return null
    sendStageActionFrame(
      remote,
      PopopxStageAction(action = "toggle_mic", actorId = speakerId, atMs = atMs),
      atMs,
    )
    publishRemoteState(remote, atMs)
    return remote.state.value
  }

  @Synchronized
  fun setStageCameraEnabled(
    sessionId: String,
    speakerId: String,
    enabled: Boolean,
    atMs: Long = nowMs(),
  ): PopopxLiveRoomSnapshot? {
    val room = rooms[sessionId] ?: return null
    if (!room.active) return room.state.value
    if (room.stage.setCameraEnabled(speakerId, enabled, atMs) is PopopxStageResult.Rejected) return null
    publishState(room, atMs)
    sendStateSync(room, atMs)
    return room.state.value
  }

  @Synchronized
  fun toggleStageCamera(sessionId: String, speakerId: String, atMs: Long = nowMs()): PopopxLiveRoomSnapshot? {
    rooms[sessionId]?.let { room ->
      if (!room.active) return room.state.value
      if (room.stage.toggleCamera(speakerId, atMs) is PopopxStageResult.Rejected) return null
      publishState(room, atMs)
      sendStateSync(room, atMs)
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (remote.stage.toggleCamera(speakerId, atMs) is PopopxStageResult.Rejected) return null
    sendStageActionFrame(
      remote,
      PopopxStageAction(action = "toggle_camera", actorId = speakerId, atMs = atMs),
      atMs,
    )
    publishRemoteState(remote, atMs)
    return remote.state.value
  }

  /**
   * Feeds one PCM-derived energy sample (dBFS) from the capture side into the stage scheduler. Host rooms switch the
   * active speaker immediately and push a state sync; remote rooms report their own seat upward in sealed stage
   * action frames on speech transitions plus a throttled refresh while speaking.
   */
  @Synchronized
  fun observeStageAudioEnergy(
    sessionId: String,
    speakerId: String,
    energyDbfs: Double,
    atMs: Long = nowMs(),
  ): PopopxLiveRoomSnapshot? {
    if (speakerId.isBlank()) return null
    val clean = energyDbfs.coerceIn(PopopxVadSpeechDetector.MIN_DBFS, 0.0)
    rooms[sessionId]?.let { room ->
      if (!room.active || room.stage.seat(speakerId) == null) return null
      val previous = room.stage.activeSpeakerId
      val active = room.stage.observeSpeechEnergy(speakerId, clean, atMs)
      if (active != previous) {
        Log.i(
          "POPOPX_LIVE",
          "stage_speaker session=$sessionId speaker=$active previous=$previous energy=$clean",
        )
        publishState(room, atMs)
        sendStateSync(room, atMs)
      }
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active) return null
    val seat = remote.stage.seat(speakerId) ?: return null
    if (seat.micMuted) return null
    val speaking = clean >= PopopxStageQualityPolicy.SPEECH_THRESHOLD_DBFS
    val key = "$sessionId|$speakerId"
    val sentSpeaking = stageSpeechActive[key] ?: false
    val lastSentAt = stageSpeechSentAt[key] ?: 0L
    val intervalElapsed = lastSentAt == 0L || atMs - lastSentAt >= STAGE_SPEECH_REFRESH_MS
    val transition = sentSpeaking != speaking
    val refresh = speaking
    if (intervalElapsed && (transition || refresh)) {
      stageSpeechActive[key] = speaking
      stageSpeechSentAt[key] = atMs
      if (stageSpeechSentAt.size > MAX_STAGE_SPEECH_ENTRIES) {
        val cutoff = atMs - STAGE_SPEECH_REFRESH_MS * 8
        stageSpeechSentAt.entries.removeAll { it.value < cutoff }
        stageSpeechActive.keys.retainAll(stageSpeechSentAt.keys)
      }
      sendStageActionFrame(
        remote,
        PopopxStageAction(action = "speech", actorId = speakerId, atMs = atMs, energyDbfs = clean),
        atMs,
      )
    }
    return remote.state.value
  }

  @Synchronized
  fun focusStageSpeaker(sessionId: String, speakerId: String): PopopxLiveRoomSnapshot? {
    rooms[sessionId]?.let { room ->
      if (!room.stage.focus(speakerId)) return null
      publishState(room)
      sendStateSync(room, nowMs())
      return room.state.value
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.stage.focus(speakerId)) return null
    publishRemoteState(remote, nowMs())
    return remote.state.value
  }

  /**
   * Seals one per-speaker stage track segment at HMAC(root, roomId || speakerId || seq) and queues deterministic
   * upload. Local ciphertext is cached immediately for peer serving and local playback.
   */
  fun publishStageSpeakerSegment(
    sessionId: String,
    speakerId: String,
    plaintext: ByteArray,
    timestampMs: Long = nowMs(),
  ): Boolean {
    if (speakerId.isBlank() || plaintext.isEmpty()) return false
    var pending: PendingStageUpload? = null
    val accepted = synchronized(this) {
      val host = rooms[sessionId]
      val remote = remoteRooms[sessionId]
      val stage = host?.stage ?: remote?.stage ?: return@synchronized false
      if (host?.active == false || (host == null && remote?.active == false)) return@synchronized false
      if (stage.seat(speakerId) == null) return@synchronized false
      val nextSeq = host?.stageNextSeq ?: remote?.stageNextSeq ?: return@synchronized false
      val epoch = host?.epochStartMs ?: remote?.epochStartMs ?: 0L
      val clockSeq = if (epoch > 0L) PopopxLiveSegmentClock.latestSeq(epoch, timestampMs) else 0
      val seq = maxOf(nextSeq[speakerId] ?: 0, clockSeq)
      val envelope = stage.sealTrackSegment(speakerId, seq, plaintext) ?: return@synchronized false
      val address = stage.trackAddress(speakerId, seq) ?: return@synchronized false
      nextSeq[speakerId] = seq + 1
      stage.putTrackSegment(speakerId, seq, envelope)
      val target = host?.config ?: remote?.config ?: return@synchronized false
      val key = host?.contentKey ?: remote?.contentKey ?: return@synchronized false
      if (transport is PopopxDeterministicSegmentTransport) {
        pending = PendingStageUpload(
          sessionId = sessionId,
          contentKey = key,
          targetKind = target.targetKind,
          targetId = target.targetId,
          speakerId = speakerId,
          seq = seq,
          address = address,
          envelope = envelope,
          hostSession = host != null,
          requestedAtMs = timestampMs,
        )
      }
      true
    }
    if (!accepted) return false
    pending?.let { scheduleStageUpload(it) }
    return true
  }

  @Synchronized
  fun reportStageP2POutcome(sessionId: String, speakerId: String, hit: Boolean, atMs: Long = nowMs()): Int {
    rooms[sessionId]?.let { room ->
      val quota = room.stage.recordSeatP2POutcome(speakerId, hit)
      publishState(room, atMs)
      return quota
    }
    remoteRooms[sessionId]?.let { remote ->
      val quota = remote.stage.recordSeatP2POutcome(speakerId, hit)
      publishRemoteState(remote, atMs)
      return quota
    }
    return PopopxSeedQuotaController.TIERS.first()
  }

  private data class PendingStageUpload(
    val sessionId: String,
    val contentKey: ByteArray,
    val targetKind: String,
    val targetId: String,
    val speakerId: String,
    val seq: Int,
    val address: String,
    val envelope: ByteArray,
    val hostSession: Boolean,
    val requestedAtMs: Long,
  )

  private fun isHostSessionActive(sessionId: String): Boolean = synchronized(this) {
    rooms[sessionId]?.active == true
  }

  private fun isUploadSessionActive(sessionId: String, hostSession: Boolean): Boolean = synchronized(this) {
    if (hostSession) rooms[sessionId]?.active == true else remoteRooms[sessionId]?.active == true
  }

  private fun scheduleStageUpload(pending: PendingStageUpload) {
    val activeTransport = transport as? PopopxDeterministicSegmentTransport ?: return
    scheduleUpload(pending.sessionId, "stage:${pending.speakerId}", pending.seq) {
      if (!isUploadSessionActive(pending.sessionId, pending.hostSession)) return@scheduleUpload
      val stale = synchronized(this@PopopxLiveRoomHub) {
        if (pending.hostSession) {
          val room = rooms[pending.sessionId]
          val latest = (room?.stageNextSeq?.get(pending.speakerId) ?: 0) - 1
          room == null || !room.active || latest - pending.seq > MAX_STALE_UPLOAD_LAG_SEGMENTS
        } else {
          val remote = remoteRooms[pending.sessionId]
          val latest = (remote?.stageNextSeq?.get(pending.speakerId) ?: 0) - 1
          remote == null || !remote.active || latest - pending.seq > MAX_STALE_UPLOAD_LAG_SEGMENTS
        }
      }
      if (stale) {
        Log.i(
          "POPOPX_LIVE",
          "stage_track_upload_skipped session=${pending.sessionId} speaker=${pending.speakerId} seq=${pending.seq} reason=stale",
        )
        return@scheduleUpload
      }
      val locator = try {
        activeTransport.uploadSegmentAt(pending.address, pending.envelope)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_LIVE", "stage_track_upload_error session=${pending.sessionId} seq=${pending.seq} reason=${e::class.simpleName}")
        null
      }
      if (locator == null) {
        Log.w("POPOPX_LIVE", "stage_track_upload_failed session=${pending.sessionId} seq=${pending.seq}")
        recordXftpNodeOutcome(pending.sessionId, hostSession = pending.hostSession, success = false)
        return@scheduleUpload
      }
      recordXftpNodeOutcome(pending.sessionId, hostSession = pending.hostSession, success = true)
      Log.i("POPOPX_LIVE", "stage_track_uploaded session=${pending.sessionId} speaker=${pending.speakerId} seq=${pending.seq} bytes=${pending.envelope.size}")
      if (!isUploadSessionActive(pending.sessionId, pending.hostSession)) return@scheduleUpload
      synchronized(this@PopopxLiveRoomHub) {
        if (pending.hostSession) {
          val room = rooms[pending.sessionId] ?: return@synchronized
          room.latestUploadedSeq = maxOf(room.latestUploadedSeq, pending.seq)
          val hintAt = nowMs()
          val addedHint = locator != pending.address && locator.isNotBlank() &&
            addLocatorHintLocked(room, pending.address, locator, hintAt, "stage:${pending.speakerId}")
          if (room.active) {
            refreshHostViewerPresenceLocked(room, hintAt, "stage_upload")
            publishState(room)
          }
          if (addedHint && room.active) sendHintBatchLocked(room, hintAt)
        } else {
          val remote = remoteRooms[pending.sessionId] ?: return@synchronized
          if (remote.active) publishRemoteState(remote, nowMs())
          if (locator.isNotBlank() && remote.active) {
            sendStageActionFrame(
              remote,
              PopopxStageAction(
                action = "locator",
                actorId = pending.speakerId,
                targetId = pending.speakerId,
                atMs = nowMs(),
                address = pending.address,
                locator = locator,
              ),
              nowMs(),
            )
          }
        }
      }
    }
  }

  private fun addLocatorHintLocked(room: HostRoom, address: String, locator: String, atMs: Long, trackId: String = ""): Boolean {
    if (address.length != 64 || locator.isBlank()) return false
    if (room.locatorHints.any { it.address == address && it.locator == locator }) return false
    room.locatorHints.addLast(PopopxDeterministicLocatorHint(address, locator, atMs, trackId))
    while (room.locatorHints.size > MAX_LOCATOR_HINTS) room.locatorHints.removeFirst()
    return true
  }

  private fun hintBatchHints(room: HostRoom): List<PopopxDeterministicLocatorHint> {
    if (room.locatorHints.isEmpty()) return emptyList()
    val main = ArrayList<PopopxDeterministicLocatorHint>()
    val other = ArrayList<PopopxDeterministicLocatorHint>()
    for (hint in room.locatorHints.asReversed()) {
      val track = hint.trackId.ifBlank { "main" }
      if (track == "main") {
        if (main.size < HINTS_PER_HINT_BATCH) main.add(hint)
      } else if (other.size < OTHER_HINTS_PER_HINT_BATCH) {
        other.add(hint)
      }
      if (main.size >= HINTS_PER_HINT_BATCH && other.size >= OTHER_HINTS_PER_HINT_BATCH) break
    }
    return main + other
  }

  /** Pushes a conflatable lightweight encrypted hint batch so viewers can fetch new segments without heartbeat delay. */
  private fun sendHintBatchLocked(room: HostRoom, atMs: Long) {
    if (transport == null) return
    var hints = hintBatchHints(room)
    if (hints.isEmpty()) return
    while (hints.isNotEmpty()) {
      val payload = PopopxLiveTransportWire.sealHints(
        room.contentKey,
        room.config.sessionId,
        PopopxLiveHintBatch(hints),
      ) ?: return
      val nextSeq = room.hintSeq + 1
      val ts = maxOf(atMs, room.lastHintTimestampMs + 1L)
      val frame = PopopxLiveTransportFrame(
        op = "hint",
        sessionId = room.config.sessionId,
        payload = payload,
        frameId = "hint.$ts.$nextSeq",
        sentAtMs = ts,
        seq = nextSeq,
        timestampMs = ts,
      )
      val encoded = PopopxLiveTransportWire.encodeFrame(frame)
      if (encoded.length <= HINT_FRAME_CHAR_BUDGET || hints.size <= 1) {
        if (hints.isEmpty()) return
        room.hintSeq = nextSeq
        room.lastHintTimestampMs = ts
        sendHostToViewers(room, frame)
        Log.i(
          "POPOPX_LIVE",
          "live_hints_sent session=${room.config.sessionId} seq=$nextSeq hints=${hints.size} " +
            "bytes=${encoded.length} targets=${room.online.size}",
        )
        return
      }
      hints = hints.dropLast(1)
    }
  }

  suspend fun openStageSpeakerSegmentSuspend(
    sessionId: String,
    viewerId: String,
    speakerId: String,
    seq: Int,
    lowLatencyXftp: Boolean = false,
  ): PopopxSegmentOpenResult {
    if (speakerId.isBlank() || seq < 0) return PopopxSegmentOpenResult.Refused("speaker unknown")
    val key = "stage|$sessionId|$viewerId|$speakerId|$seq"
    var existing: CompletableDeferred<PopopxSegmentOpenResult>? = null
    var owned: CompletableDeferred<PopopxSegmentOpenResult>? = null
    synchronized(this) {
      val current = inFlightOpens[key]
      if (current != null && !current.isCompleted) {
        existing = current
      } else {
        val created = CompletableDeferred<PopopxSegmentOpenResult>()
        inFlightOpens[key] = created
        owned = created
      }
    }
    existing?.let { return it.await() }
    val deferred = owned ?: return PopopxSegmentOpenResult.Refused("open cancelled")
    try {
      val result = openStageSpeakerSegmentSuspendInternal(sessionId, viewerId, speakerId, seq, lowLatencyXftp)
      deferred.complete(result)
      return result
    } catch (e: CancellationException) {
      deferred.complete(PopopxSegmentOpenResult.Refused("open cancelled"))
      throw e
    } catch (e: Throwable) {
      val refused = PopopxSegmentOpenResult.Refused("open error")
      deferred.complete(refused)
      return refused
    } finally {
      synchronized(this) {
        if (inFlightOpens[key] === deferred) inFlightOpens.remove(key)
      }
    }
  }

  private suspend fun openStageSpeakerSegmentSuspendInternal(
    sessionId: String,
    viewerId: String,
    speakerId: String,
    seq: Int,
    lowLatencyXftp: Boolean,
  ): PopopxSegmentOpenResult {
    var refusal: String? = null
    var root: ByteArray? = null
    var address: String? = null
    var pooled: ByteArray? = null
    var peers: List<PopopxPeerCandidate> = emptyList()
    var hostSession = false
    var p2pAllowed = true
    var stageProfile: PopopxStageMediaProfile? = null
    var localOpened: ByteArray? = null
    var cachedPlaintext: ByteArray? = null
    val selfPeerId = localPeerId.ifBlank { viewerId }
    synchronized(this) {
      rooms[sessionId]?.let { room ->
        if (!room.active) {
          refusal = "live ended"
          return@synchronized
        }
        if (room.stage.seat(speakerId) == null) {
          refusal = "speaker not on stage"
          return@synchronized
        }
        if (room.segmentRootKey.size != 32) {
          refusal = "bad key"
          return@synchronized
        }
        val derived = room.stage.trackAddress(speakerId, seq)
        if (derived == null) {
          refusal = "bad key"
          return@synchronized
        }
        val cached = room.stage.getTrackSegment(speakerId, seq)
        if (cached != null) {
          localOpened = room.stage.openTrackSegment(speakerId, seq, cached)
          if (localOpened == null) refusal = "decrypt failed"
          return@synchronized
        }
        root = room.segmentRootKey
        address = derived
        hostSession = true
        peers = mergePeerCandidates(room.seedCandidates, room.peerAdverts.values, selfPeerId)
        p2pAllowed = room.p2pBackoffUntilMs <= nowMs()
        stageProfile = room.stage.profileFor(speakerId)
        return@synchronized
      }
      if (remoteRooms.containsKey(sessionId)) {
        val remote = remoteRooms[sessionId]
        val entry = viewers["$sessionId|$viewerId"]
        if (remote == null) {
          refusal = "live room not found"
          return@synchronized
        }
        if (entry == null) {
          refusal = "viewer not joined"
          return@synchronized
        }
        if (remote.config.paidEntrance) {
          entry.handle.gate.tick(nowMs())
          if (!entry.handle.gate.canPlay) {
            refusal = "paywall locked"
            return@synchronized
          }
        }
        if (remote.stage.seat(speakerId) == null) {
          refusal = "speaker not on stage"
          return@synchronized
        }
        remote.stagePlaintextCache["$speakerId|$seq"]?.let { plain ->
          cachedPlaintext = plain
          return@synchronized
        }
        val roomRoot = remote.segmentRootKey
        if (roomRoot == null || roomRoot.size != 32) {
          refusal = "bad key"
          return@synchronized
        }
        val derived = remote.stage.trackAddress(speakerId, seq)
        if (derived == null) {
          refusal = "bad key"
          return@synchronized
        }
        root = roomRoot
        address = derived
        pooled = remote.stage.getTrackSegment(speakerId, seq)
        peers = remotePeerCandidatesLocked(remote, selfPeerId)
        p2pAllowed = remote.p2pBackoffUntilMs <= nowMs()
        stageProfile = remote.stage.profileFor(speakerId)
      } else {
        refusal = "live room not found"
      }
    }
    localOpened?.let { return PopopxSegmentOpenResult.Opened(sessionId, seq, it) }
    cachedPlaintext?.let { return PopopxSegmentOpenResult.Opened(sessionId, seq, it) }
    refusal?.let { return PopopxSegmentOpenResult.Refused(it) }
    val roomRoot = root ?: return PopopxSegmentOpenResult.Refused("bad key")
    val trackAddress = address ?: return PopopxSegmentOpenResult.Refused("bad key")
    val stageBudgetOk = stageProfile?.let { p2pCarrierBudgetCheck(it.videoBitrateBps, it.audioBitrateBps) } ?: false
    val activeDeterministic = transport as? PopopxDeterministicSegmentTransport
    val locatorReady = lowLatencyXftp && activeDeterministic?.hasSegmentAt(trackAddress) == true
    var fetched: ByteArray? = pooled
    var p2pAttempted = false
    if (fetched == null && !locatorReady && peerTransport != null && peers.isNotEmpty() && p2pAllowed && stageBudgetOk) {
      p2pAttempted = true
      val activePeerTransport = peerTransport
      fetched = PopopxLiveP2PFetch.fetchFirstValidStage(
        peerTransport = activePeerTransport,
        peers = peers,
        sessionId = sessionId,
        speakerId = speakerId,
        seq = seq,
        address = trackAddress,
        timeoutMs = if (lowLatencyXftp) LOW_LATENCY_PEER_TIMEOUT_MS else PopopxLiveP2PFetch.PEER_TIMEOUT_MS,
        validate = { candidate -> PopopxStageTrackCrypto.verifyIntegrity(roomRoot, sessionId, speakerId, seq, candidate) },
      )
    }
    if (p2pAttempted) {
      val hit = fetched != null
      val at = nowMs()
      synchronized(this) {
        if (hostSession) {
          rooms[sessionId]?.let { room ->
            room.stage.recordSeatP2POutcome(speakerId, hit)
            room.p2pBackoffUntilMs = if (hit) 0L else at + P2P_MISS_BACKOFF_MS
            publishState(room, at)
          }
        } else {
          remoteRooms[sessionId]?.let { remote ->
            remote.stage.recordSeatP2POutcome(speakerId, hit)
            if (hit) {
              remote.p2pHits += 1
              remote.p2pSavedXftpBytes += (fetched?.size ?: 0).toLong()
              recordP2PWindowLocked(remote, hit = true)
              remote.p2pBackoffUntilMs = 0L
            } else {
              remote.p2pMisses += 1
              recordP2PWindowLocked(remote, hit = false)
              remote.p2pBackoffUntilMs = at + P2P_MISS_BACKOFF_MS
            }
            publishRemoteState(remote, at)
          }
        }
      }
    }
    val resolvedEnvelope: ByteArray = if (fetched != null) {
      fetched
    } else {
      val deterministicTransport = activeDeterministic
        ?: return PopopxSegmentOpenResult.Refused("transport unavailable")
      val downloaded = try {
        deterministicTransport.downloadSegmentAt(trackAddress)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        null
      }
      if (downloaded == null) {
        recordXftpNodeOutcome(sessionId, hostSession = hostSession, success = false)
        return PopopxSegmentOpenResult.Refused("missing object")
      }
      if (!PopopxStageTrackCrypto.verifyIntegrity(roomRoot, sessionId, speakerId, seq, downloaded)) {
        recordXftpNodeOutcome(sessionId, hostSession = hostSession, success = false)
        return PopopxSegmentOpenResult.Refused("digest mismatch")
      }
      recordXftpNodeOutcome(sessionId, hostSession = hostSession, success = true)
      downloaded
    }
    val plaintext = if (hostSession) {
      val room = synchronized(this) { rooms[sessionId] } ?: return PopopxSegmentOpenResult.Refused("live ended")
      room.stage.openTrackSegment(speakerId, seq, resolvedEnvelope)
    } else {
      PopopxStageTrackCrypto.open(roomRoot, sessionId, speakerId, seq, resolvedEnvelope)
    } ?: return PopopxSegmentOpenResult.Refused("decrypt failed")
    synchronized(this) {
      if (hostSession) {
        rooms[sessionId]?.let { room ->
          room.stage.putTrackSegment(speakerId, seq, resolvedEnvelope)
          publishState(room)
        }
      } else {
        remoteRooms[sessionId]?.let { remote ->
          remote.stage.putTrackSegment(speakerId, seq, resolvedEnvelope)
          remote.stagePlaintextCache["$speakerId|$seq"] = plaintext
          while (remote.stagePlaintextCache.size > MAX_CACHED_STAGE_SEGMENTS) {
            val oldest = remote.stagePlaintextCache.keys.firstOrNull() ?: break
            remote.stagePlaintextCache.remove(oldest)
          }
          publishRemoteState(remote, nowMs())
        }
      }
    }
    if (!hostSession) noteViewerSegmentPulled(sessionId, viewerId, nowMs())
    return PopopxSegmentOpenResult.Opened(sessionId, seq, plaintext)
  }

  /** Background prefetch APIs: decrypt ahead of the playback cursor and leave plaintext ready in the room cache. */
  suspend fun prefetchViewerSegment(
    sessionId: String,
    viewerId: String,
    seq: Int,
  ): PopopxSegmentOpenResult = openViewerSegmentSuspend(sessionId, viewerId, seq, lowLatencyXftp = true)

  suspend fun prefetchStageSpeakerSegment(
    sessionId: String,
    viewerId: String,
    speakerId: String,
    seq: Int,
  ): PopopxSegmentOpenResult = openStageSpeakerSegmentSuspend(sessionId, viewerId, speakerId, seq, lowLatencyXftp = true)

  @Synchronized
  fun cachedViewerSegment(sessionId: String, viewerId: String, seq: Int): ByteArray? {
    if (seq < 0) return null
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active) return null
    if (remote.config.paidEntrance) {
      val entry = viewers["$sessionId|$viewerId"] ?: return null
      entry.handle.gate.tick(nowMs())
      if (!entry.handle.gate.canPlay) return null
    }
    return remote.plaintextCache[seq]
  }

  @Synchronized
  fun cachedStageSpeakerSegment(sessionId: String, viewerId: String, speakerId: String, seq: Int): ByteArray? {
    if (speakerId.isBlank() || seq < 0) return null
    rooms[sessionId]?.let { room ->
      if (!room.active || room.stage.seat(speakerId) == null) return null
      val envelope = room.stage.getTrackSegment(speakerId, seq) ?: return null
      return room.stage.openTrackSegment(speakerId, seq, envelope)
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active) return null
    if (remote.config.paidEntrance) {
      val entry = viewers["$sessionId|$viewerId"] ?: return null
      entry.handle.gate.tick(nowMs())
      if (!entry.handle.gate.canPlay) return null
    }
    return remote.stagePlaintextCache["$speakerId|$seq"]
  }

  @Synchronized
  fun readyCachedStageSpeakerSegmentSeq(
    sessionId: String,
    viewerId: String,
    speakerId: String,
    latest: Int,
    minExclusive: Int,
    lookback: Int = 16,
  ): Int? {
    if (speakerId.isBlank() || latest < 0) return null
    val floor = maxOf(0, latest - lookback.coerceAtLeast(1) + 1, minExclusive + 1)
    if (floor > latest) return null
    rooms[sessionId]?.let { room ->
      if (!room.active || room.stage.seat(speakerId) == null) return null
      for (seq in latest downTo floor) {
        if (room.stage.getTrackSegment(speakerId, seq) != null) return seq
      }
      return null
    }
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active) return null
    if (remote.config.paidEntrance) {
      val entry = viewers["$sessionId|$viewerId"] ?: return null
      entry.handle.gate.tick(nowMs())
      if (!entry.handle.gate.canPlay) return null
    }
    for (seq in latest downTo floor) {
      if (remote.stagePlaintextCache.containsKey("$speakerId|$seq")) return seq
    }
    return null
  }

  @Synchronized
  fun readyCachedSegmentSeq(
    sessionId: String,
    viewerId: String,
    latest: Int,
    minExclusive: Int,
    lookback: Int = 16,
  ): Int? {
    if (latest < 0) return null
    val floor = maxOf(0, latest - lookback.coerceAtLeast(1) + 1, minExclusive + 1)
    if (floor > latest) return null
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active) return null
    if (remote.config.paidEntrance) {
      val entry = viewers["$sessionId|$viewerId"] ?: return null
      entry.handle.gate.tick(nowMs())
      if (!entry.handle.gate.canPlay) return null
    }
    for (seq in latest downTo floor) {
      if (remote.plaintextCache.containsKey(seq)) return seq
    }
    return null
  }

  @Synchronized
  fun recordPeerServeReceipt(sessionId: String, receipt: PopopxPeerServeReceipt): PopopxBandwidthRebateResult {
    if (receipt.sessionId != sessionId) {
      return PopopxBandwidthRebateResult.Rejected("session mismatch")
    }
    val result = ledger.creditBandwidthReceipt(receipt)
    rooms[sessionId]?.let { publishState(it) } ?: remoteRooms[sessionId]?.let { publishRemoteState(it, nowMs()) }
    return result
  }

  @Synchronized
  fun bandwidthRebateSummary(sessionId: String): PopopxBandwidthRebateSummary =
    ledger.bandwidthRebateSummary(sessionId)

  private fun snapshot(room: HostRoom, atMs: Long): PopopxLiveRoomSnapshot {
    val viewerCount = room.online.size
    room.interactions.updateWindowMs(adaptiveWindowMs(viewerCount))
    room.quality.observe(
      viewerCount = viewerCount,
      queueDelayMs = room.lastQueueDelayMs,
      packetLossRate = room.lastPacketLossRate,
      fallbackRate = room.seedQuota.lastFallbackRate,
      atMs = atMs,
    )
    val stats = mergedStats(room.config.sessionId, room.remoteTips.values)
    val aggregate = room.interactions.snapshot(atMs)
    val activeCue = room.cues.active()
    val selfPeerId = localPeerId.ifBlank { localViewerIdForLocked(room.config.sessionId) }
    val candidates = mergePeerCandidates(room.seedCandidates, room.peerAdverts.values, selfPeerId)
    val selectedSeeds = room.seedQuota.selectSeeds(candidates).map { it.peerId }
    val rebate = ledger.bandwidthRebateSummary(room.config.sessionId)
    return PopopxLiveRoomSnapshot(
      config = room.config,
      active = room.active,
      viewerCount = viewerCount,
      onlineViewerIds = room.online.toSet(),
      messages = room.messages.toList(),
      segments = room.segments.toList(),
      likesInWindow = aggregate.totalLikes,
      totalLikes = room.totalLikes,
      totalTips = stats.first,
      leaderboard = stats.second,
      cues = room.cues.snapshots(),
      activeCue = activeCue,
      latestActionTip = room.latestActionTip,
      latestLikeFrame = room.latestLikeFrame,
      abrState = room.abr.state,
      endedAtMs = room.endedAtMs,
      interactionWindowMs = room.interactions.windowMs,
      effectiveQualityPreset = room.quality.effective,
      liveId = room.liveId,
      epochStartMs = room.epochStartMs,
      deterministicSegments = transport is PopopxDeterministicSegmentTransport,
      p2pServedBytes = rebate.totalBytes,
      bandwidthRebatePoints = rebate.totalPoints,
      seedQuota = room.seedQuota.quota,
      seedQuotaAction = room.seedQuota.lastAction,
      selectedSeedPeerIds = selectedSeeds,
      p2pSharingEnabled = room.p2pSharingEnabled,
      p2pGuard = PopopxLiveP2PGuard(room.p2pSharingEnabled, deviceStatus()),
      stage = room.stage.snapshot(atMs),
      stateSeq = room.stateSeq,
      xftpNodeId = room.xftpNodeId,
    )
  }

  private fun publishState(room: HostRoom, atMs: Long = nowMs()) {
    room.state.value = snapshot(room, atMs)
  }

  private fun publishStats(room: HostRoom) {
    publishState(room)
  }

  private fun snapshotRemote(remote: RemoteRoom, atMs: Long): PopopxLiveRoomSnapshot {
    val viewerCount = maxOf(remote.online.size, remote.stateViewerCount)
    remote.interactions.updateWindowMs(adaptiveWindowMs(viewerCount))
    val pressure = viewerCount > PopopxLiveQualityController.HIGH_CONCURRENCY_VIEWER_THRESHOLD ||
      remote.seedQuota.lastFallbackRate >= PopopxLiveQualityController.HIGH_FALLBACK_RATE
    remote.effectiveQuality = if (pressure) {
      PopopxQualityPreset.SMOOTH_480P
    } else {
      remote.hostQuality ?: remote.config.resolvedQuality
    }
    val merged = mergedStats(remote.config.sessionId, remote.remoteTips.values)
    val overrideTotal = remote.stateTotalTips
    val resolvedTotal = if (overrideTotal != null && overrideTotal > merged.first) overrideTotal else merged.first
    val resolvedBoard = if (overrideTotal != null && overrideTotal > merged.first) {
      remote.stateLeaderboard ?: merged.second
    } else merged.second
    val aggregate = remote.interactions.snapshot(atMs)
    val selfPeerId = localPeerId.ifBlank { localViewerIdForLocked(remote.config.sessionId) }
    val candidates = mergePeerCandidates(remote.seedCandidates, remote.peerAdverts.values, selfPeerId)
    val selectedSeeds = remote.seedQuota.selectSeeds(candidates).map { it.peerId }
    val rebate = ledger.bandwidthRebateSummary(remote.config.sessionId)
    return PopopxLiveRoomSnapshot(
      config = remote.config,
      active = remote.active,
      viewerCount = viewerCount,
      onlineViewerIds = remote.online.toSet(),
      messages = remote.messages.toList(),
      segments = remote.segments.toList(),
      likesInWindow = aggregate.totalLikes,
      totalLikes = remote.totalLikes,
      totalTips = resolvedTotal,
      leaderboard = resolvedBoard,
      cues = remote.cues.snapshots(),
      activeCue = remote.cues.active(),
      latestActionTip = remote.latestActionTip,
      latestLikeFrame = remote.latestLikeFrame,
      abrState = null,
      endedAtMs = remote.endedAtMs,
      interactionWindowMs = remote.interactions.windowMs,
      effectiveQualityPreset = remote.effectiveQuality,
      liveId = remote.liveId,
      epochStartMs = remote.epochStartMs,
      deterministicSegments = remote.segmentRootKey?.size == 32 && remote.liveId.isNotBlank() && remote.epochStartMs > 0L,
      p2pHits = remote.p2pHits,
      p2pMisses = remote.p2pMisses,
      p2pSavedXftpBytes = remote.p2pSavedXftpBytes,
      p2pServedBytes = rebate.totalBytes,
      bandwidthRebatePoints = rebate.totalPoints,
      seedQuota = remote.seedQuota.quota,
      seedQuotaAction = remote.seedQuota.lastAction,
      selectedSeedPeerIds = selectedSeeds,
      p2pSharingEnabled = remote.p2pSharingEnabled,
      p2pGuard = PopopxLiveP2PGuard(remote.p2pSharingEnabled, deviceStatus()),
      stage = remote.stage.snapshot(atMs),
      stateSeq = remote.lastStateSeq,
      syncRevision = remote.syncRevision,
      syncFileIndex = remote.lastSyncFileIndex,
      syncEpochStartMs = remote.lastSyncEpochStartMs,
      xftpNodeId = remote.xftpNodeId,
    )
  }

  private fun publishRemoteState(remote: RemoteRoom, atMs: Long) {
    remote.state.value = snapshotRemote(remote, atMs)
  }

  private fun PopopxLiveRoomSnapshot.toLikeFrame(room: HostRoom): PopopxLiveLikeFrame =
    room.latestLikeFrame ?: PopopxLiveLikeFrame(
      sessionId = config.sessionId,
      windowStartMs = (nowMs() - room.interactions.windowMs).coerceAtLeast(0L),
      windowEndMs = nowMs(),
      totalLikes = likesInWindow,
      likesByViewer = emptyMap(),
      onlineViewerIds = room.online.toSet(),
    )

  private fun xftpFallbackNodesFromRoom(room: HostRoom): List<PopopxXftpNode> {
    val lock = room.xftpNodeLock
    if (lock != null) {
      val currentId = lock.current()?.id
      return lock.candidates().filter { it.id != currentId }
    }
    return room.xftpNodeFallbackNodes.mapNotNull { ref ->
      val parsed = PopopxXftpNodeSelector.parseServer(ref.address) ?: return@mapNotNull null
      parsed.copy(id = ref.id.ifBlank { parsed.id }, label = if (parsed.local) PopopxXftpNode.LOCAL_NODE_NAME else parsed.label)
    }
  }

  private fun xftpNodesFromAnnouncement(announcement: PopopxLiveAnnouncement): List<PopopxXftpNode> {
    if (!announcement.hasXftpNode) return emptyList()
    val refs = listOf(PopopxLiveXftpNodeRef(announcement.xftpNodeId, announcement.xftpNodeAddress)) +
      announcement.xftpFallbackNodes
    return refs.mapNotNull { ref ->
      val parsed = PopopxXftpNodeSelector.parseServer(ref.address) ?: return@mapNotNull null
      parsed.copy(id = ref.id.ifBlank { parsed.id }, label = if (parsed.local) PopopxXftpNode.LOCAL_NODE_NAME else parsed.label)
    }.distinctBy { it.id }
  }

  private fun sendAnnouncement(room: HostRoom, atMs: Long) {
    val activeTransport = transport ?: return
    val deterministic = activeTransport is PopopxDeterministicSegmentTransport
    val frame = PopopxLiveTransportWire.encodeAnnouncement(
      config = room.config,
      contentKey = room.contentKey,
      signingPrivateKey = room.signingPrivateKey,
      signingPublicKey = room.signingPublicKey,
      createdAtMs = atMs,
      liveId = if (deterministic) room.liveId else "",
      epochStartMs = if (deterministic) room.epochStartMs else 0L,
      segmentRootKey = if (deterministic) room.segmentRootKey else ByteArray(0),
      xftpNode = room.xftpNodeLock?.current() ?: room.xftpNodeId.takeIf { it.isNotBlank() && room.xftpNodeAddress.isNotBlank() }?.let { id ->
        PopopxXftpNode(id = id, label = id, host = "", address = room.xftpNodeAddress)
      },
      xftpFallbackNodes = xftpFallbackNodesFromRoom(room),
    ) ?: return
    activeTransport.sendFrame(frame, room.config.targetKind, room.config.targetId)
    room.lastAnnounceMs = atMs
  }

  private data class StateContentTier(
    val messages: Int,
    val leaderboard: Int,
    val cues: Int,
    val online: Int,
  )

  private fun prioritizedLocatorHints(room: HostRoom): List<PopopxDeterministicLocatorHint> {
    if (room.locatorHints.isEmpty()) return emptyList()
    val activeTrack = "stage:${room.stage.activeSpeakerId}"
    val perTrack = LinkedHashMap<String, ArrayList<PopopxDeterministicLocatorHint>>()
    for (hint in room.locatorHints.asReversed()) {
      val track = hint.trackId.ifBlank { "main" }
      val list = perTrack.getOrPut(track) { ArrayList() }
      if (list.size < HINTS_PER_TRACK_PER_STATE) list.add(hint)
    }
    val ordered = ArrayList<PopopxDeterministicLocatorHint>()
    perTrack.remove(activeTrack)?.let { ordered.addAll(it) }
    perTrack.remove("main")?.let { ordered.addAll(it) }
    for (list in perTrack.values) list.firstOrNull()?.let { ordered.add(it) }
    return ordered.take(MAX_HINTS_PER_STATE)
  }

  private fun sendStateSync(room: HostRoom, atMs: Long) {
    if (transport == null) return
    val nextSeq = room.stateSeq + 1
    val frameTimestampMs = maxOf(atMs, room.lastStateTimestampMs + 1L)
    val snap = snapshot(room, atMs)
    val stageSnap = room.stage.snapshot(atMs)
    val online = snap.onlineViewerIds.toList().sorted()
    val allHints = prioritizedLocatorHints(room)
    val tiers = listOf(
      StateContentTier(messages = 12, leaderboard = 8, cues = 4, online = 24),
      StateContentTier(messages = 8, leaderboard = 4, cues = 2, online = 16),
      StateContentTier(messages = 4, leaderboard = 2, cues = 1, online = 8),
      StateContentTier(messages = 0, leaderboard = 0, cues = 0, online = 0),
    )
    var frame: PopopxLiveTransportFrame? = null
    for (tier in tiers) {
      var hintCount = allHints.size
      while (hintCount >= 0) {
        val state = PopopxLiveStateSync(
          active = snap.active,
          viewerCount = snap.viewerCount,
          onlineViewerIds = if (tier.online == 0) emptySet() else online.take(tier.online).toSet(),
          messages = snap.messages.takeLast(tier.messages),
          segments = emptyList(),
          totalLikes = snap.totalLikes,
          totalTips = snap.totalTips,
          leaderboard = snap.leaderboard.take(tier.leaderboard),
          cues = snap.cues.takeLast(tier.cues),
          activeCue = if (tier.cues > 0) snap.activeCue else null,
          latestActionTip = if (tier.messages > 0) snap.latestActionTip else null,
          endedAtMs = snap.endedAtMs,
          effectiveQualityWire = snap.effectiveQualityPreset.wireValue,
          stage = stageSnap,
          locatorHints = if (hintCount == 0) emptyList() else allHints.take(hintCount),
        )
        val payload = PopopxLiveTransportWire.sealState(room.contentKey, room.config.sessionId, state) ?: return
        val candidate = PopopxLiveTransportFrame(
          op = "state",
          sessionId = room.config.sessionId,
          payload = payload,
          frameId = "state.$frameTimestampMs.$nextSeq",
          sentAtMs = frameTimestampMs,
          seq = nextSeq,
          timestampMs = frameTimestampMs,
        )
        if (PopopxLiveTransportWire.encodeFrame(candidate).length <= STATE_FRAME_CHAR_BUDGET) {
          frame = candidate
          break
        }
        if (hintCount == 0) break
        hintCount -= 1
      }
      if (frame != null) break
    }
    val chosen = frame ?: run {
      val trimmedStage = stageSnap.copy(
        seats = stageSnap.seats.take(6),
        raisedHands = stageSnap.raisedHands.take(6),
      )
      var hintCount = allHints.size
      var fallbackFrame: PopopxLiveTransportFrame? = null
      while (hintCount >= 0) {
        val fallback = PopopxLiveStateSync(
          active = snap.active,
          viewerCount = snap.viewerCount,
          onlineViewerIds = emptySet(),
          messages = emptyList(),
          segments = emptyList(),
          totalLikes = snap.totalLikes,
          totalTips = snap.totalTips,
          leaderboard = emptyList(),
          cues = emptyList(),
          activeCue = null,
          latestActionTip = null,
          endedAtMs = snap.endedAtMs,
          effectiveQualityWire = snap.effectiveQualityPreset.wireValue,
          stage = trimmedStage,
          locatorHints = if (hintCount == 0) emptyList() else allHints.take(hintCount),
        )
        val payload = PopopxLiveTransportWire.sealState(room.contentKey, room.config.sessionId, fallback) ?: return
        val candidate = PopopxLiveTransportFrame(
          op = "state",
          sessionId = room.config.sessionId,
          payload = payload,
          frameId = "state.$frameTimestampMs.$nextSeq",
          sentAtMs = frameTimestampMs,
          seq = nextSeq,
          timestampMs = frameTimestampMs,
        )
        if (PopopxLiveTransportWire.encodeFrame(candidate).length <= STATE_FRAME_CHAR_BUDGET || hintCount == 0) {
          fallbackFrame = candidate
          break
        }
        hintCount -= 1
      }
      fallbackFrame ?: return
    }
    room.stateSeq = nextSeq
    room.lastStateTimestampMs = frameTimestampMs
    sendHostToViewers(room, chosen)
  }

  private fun syncResponseHints(room: HostRoom, fileIndex: Int): List<PopopxDeterministicLocatorHint> {
    val ordered = ArrayList<PopopxDeterministicLocatorHint>()
    val seen = HashSet<String>()
    fun addHint(hint: PopopxDeterministicLocatorHint?) {
      if (hint == null || ordered.size >= MAX_HINTS_PER_SYNC_RESPONSE) return
      if (hint.address.length != 64 || hint.locator.isBlank()) return
      if (seen.add(hint.address)) ordered.add(hint)
    }
    if (fileIndex >= 0) {
      val address = PopopxLiveSegmentCrypto.deriveSegmentAddress(room.segmentRootKey, room.liveId, fileIndex)
      if (address != null) addHint(room.locatorHints.lastOrNull { it.address == address })
      for (seat in room.stage.seatList) {
        val stageAddress = room.stage.trackAddress(seat.speakerId, fileIndex)
        if (stageAddress != null) addHint(room.locatorHints.lastOrNull { it.address == stageAddress })
      }
    }
    val reversed = room.locatorHints.asReversed()
    for (hint in reversed) if (hint.trackId.ifBlank { "main" } == "main") addHint(hint)
    for (hint in reversed) if (hint.trackId.ifBlank { "main" } != "main") addHint(hint)
    return ordered
  }

  private fun sendLiveSyncResponse(room: HostRoom, request: PopopxLiveSyncRequest, atMs: Long) {
    val activeTransport = transport ?: return
    val started = kotlin.time.TimeSource.Monotonic.markNow()
    val deterministic = activeTransport is PopopxDeterministicSegmentTransport
    val fileIndex = maxOf(
      room.latestUploadedSeq,
      room.segments.lastOrNull()?.segmentIndex ?: -1,
    )
    val allHints = if (deterministic) syncResponseHints(room, fileIndex) else emptyList()
    val allSegments = if (deterministic) emptyList() else room.segments.takeLast(4)
    var hintLimit = allHints.size
    var segmentLimit = allSegments.size
    var chosenResponse: PopopxLiveSyncResponse? = null
    var chosenPayload = ""
    var chosenFrame: PopopxLiveTransportFrame? = null
    while (true) {
      val candidateResponse = PopopxLiveSyncResponse(
        sessionId = room.config.sessionId,
        viewerId = request.viewerId,
        requestId = request.requestId,
        epochStartMs = if (deterministic) room.epochStartMs else 0L,
        fileIndex = fileIndex,
        latestSeq = fileIndex,
        stateSeq = room.stateSeq,
        locatorHints = allHints.take(hintLimit),
        segments = allSegments.takeLast(segmentLimit),
        atMs = atMs,
      )
      val payload = PopopxLiveTransportWire.sealSyncResponse(
        room.contentKey,
        room.config.sessionId,
        candidateResponse,
      ) ?: return
      val candidateFrame = PopopxLiveTransportFrame(
        op = PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP,
        sessionId = room.config.sessionId,
        payload = payload,
        frameId = "syncresp.${request.requestId}",
        sentAtMs = atMs,
        seq = room.stateSeq,
        timestampMs = atMs,
        target = request.viewerId,
      )
      val fits = PopopxLiveTransportWire.encodeFrame(candidateFrame).length <= SYNC_RESPONSE_CHAR_BUDGET
      if (fits || (hintLimit == 0 && segmentLimit == 0)) {
        chosenResponse = candidateResponse
        chosenPayload = payload
        chosenFrame = candidateFrame
        break
      }
      if (hintLimit > 0) {
        hintLimit -= 1
      } else if (segmentLimit > 0) {
        segmentLimit -= 1
      } else {
        break
      }
    }
    val response = chosenResponse ?: return
    val frame = chosenFrame ?: return
    val scoped = isScopedTarget(room.config)
    val dispatched = sendHostToViewer(room, request.viewerId, frame)
    Log.i(
      "POPOPX_LIVE",
      "live_sync_resp_sent session=${room.config.sessionId} viewer=${request.viewerId} request=${request.requestId} " +
        "file_index=$fileIndex epoch_start_ms=${response.epochStartMs} state_seq=${response.stateSeq} " +
        "hints=${response.locatorHints.size} segments=${response.segments.size} bytes=${chosenPayload.length} " +
        "unicast=${if (scoped) 0 else 1} group=${if (scoped) 1 else 0} dispatched=${if (dispatched) 1 else 0} " +
        "handle_ms=${started.elapsedNow().inWholeMilliseconds}",
    )
  }

  private fun applyLiveSyncResponse(remote: RemoteRoom, response: PopopxLiveSyncResponse, now: Long) {
    if (!remote.active) return
    val localViewer = localViewerIdForLocked(remote.config.sessionId)
    val requestedAt = if (response.requestId.isBlank()) {
      null
    } else {
      remote.pendingSyncRequests.remove(response.requestId)
    }
    val fileIndex = maxOf(response.fileIndex, response.latestSeq)
    val groupScoped = remote.config.groupScoped
    val effectiveLocalIndex = if (remote.syncRevision <= 0) -2 else remote.lastSyncFileIndex
    val decision = PopopxLiveSyncAcceptance.decide(
      groupScoped = groupScoped,
      responseViewerId = response.viewerId,
      localViewerId = localViewer,
      sessionMatches = response.sessionId == remote.config.sessionId,
      fileIndex = fileIndex,
      localFileIndex = effectiveLocalIndex,
      requestPending = requestedAt != null,
      requestAgeMs = requestedAt?.let { now - it } ?: 0L,
      requestTtlMs = SYNC_REQUEST_TTL_MS,
    )
    if (decision != PopopxLiveSyncAcceptance.Decision.ACCEPT) {
      if (decision == PopopxLiveSyncAcceptance.Decision.IGNORE_STALE_GROUP) {
        remote.lastSeenMs = now
        Log.i(
          "POPOPX_LIVE",
          "live_sync_resp_stale session=${remote.config.sessionId} viewer=${response.viewerId} " +
            "request=${response.requestId} incoming_file_index=$fileIndex current_file_index=${remote.lastSyncFileIndex} " +
            "hints=0 sync_revision=${remote.syncRevision} group=1",
        )
      } else {
        val reason = when (decision) {
          PopopxLiveSyncAcceptance.Decision.REJECT_NO_VIEWER -> "no_local_viewer"
          PopopxLiveSyncAcceptance.Decision.REJECT_VIEWER -> "viewer_mismatch"
          PopopxLiveSyncAcceptance.Decision.REJECT_SESSION -> "session_mismatch"
          PopopxLiveSyncAcceptance.Decision.REJECT_UNSOLICITED -> "unsolicited"
          PopopxLiveSyncAcceptance.Decision.REJECT_EXPIRED -> "expired"
          else -> "rejected"
        }
        val extra = when (decision) {
          PopopxLiveSyncAcceptance.Decision.REJECT_NO_VIEWER -> ""
          PopopxLiveSyncAcceptance.Decision.REJECT_VIEWER ->
            " viewer=${response.viewerId} local_viewer=$localViewer"
          PopopxLiveSyncAcceptance.Decision.REJECT_EXPIRED ->
            " viewer=${response.viewerId} request=${response.requestId} age_ms=${requestedAt?.let { now - it } ?: 0L}"
          else -> " viewer=${response.viewerId} request=${response.requestId}"
        }
        Log.i(
          "POPOPX_LIVE",
          "live_sync_resp_rejected session=${remote.config.sessionId}$extra reason=$reason",
        )
        return
      }
    }
    if (decision == PopopxLiveSyncAcceptance.Decision.ACCEPT) {
      if (response.epochStartMs > 0L && remote.segmentRootKey?.size == 32) {
        remote.epochStartMs = response.epochStartMs
        remote.lastSyncEpochStartMs = response.epochStartMs
      }
      val sink = transport as? PopopxDeterministicLocatorSink
      var registeredHints = 0
      for (hint in response.locatorHints) {
        if (hint.address.length == 64 && hint.locator.isNotBlank()) {
          sink?.registerDeterministicLocator(hint.address, hint.locator)
          registeredHints += 1
        }
      }
      for (index in response.segments) {
        if (remote.segments.none { it.segmentIndex == index.segmentIndex }) remote.segments.add(index)
      }
      if (response.segments.isNotEmpty()) {
        remote.segments.sortBy { it.segmentIndex }
        while (remote.segments.size > MAX_SEGMENTS) remote.segments.removeAt(0)
      }
      if (!groupScoped && remote.lastSyncAtMs > 0L && fileIndex < remote.lastSyncFileIndex) {
        remote.lastSeenMs = now
        Log.i(
          "POPOPX_LIVE",
          "live_sync_resp_stale session=${remote.config.sessionId} viewer=${response.viewerId} " +
            "request=${response.requestId} incoming_file_index=$fileIndex current_file_index=${remote.lastSyncFileIndex} " +
            "hints=$registeredHints sync_revision=${remote.syncRevision}",
        )
        return
      }
      var pruned = 0
      if (fileIndex >= 0) {
        val staleKeys = remote.plaintextCache.keys.filter { it < fileIndex }
        staleKeys.forEach { remote.plaintextCache.remove(it) }
        pruned += staleKeys.size
        pruned += remote.segmentPool.pruneBefore(fileIndex)
      }
      remote.lastSyncFileIndex = fileIndex
      remote.lastSyncEpochStartMs = if (response.epochStartMs > 0L) response.epochStartMs else remote.lastSyncEpochStartMs
      remote.lastSyncAtMs = now
      remote.autoSyncRetries = 0
      remote.syncRevision += 1
      remote.lastSeenMs = now
      publishRemoteState(remote, now)
      Log.i(
        "POPOPX_LIVE",
        "live_sync_resp_applied session=${remote.config.sessionId} viewer=${response.viewerId} " +
          "request=${response.requestId} file_index=$fileIndex epoch_start_ms=${remote.epochStartMs} " +
          "hints=$registeredHints pruned=$pruned sync_revision=${remote.syncRevision} " +
          "group=${if (groupScoped) 1 else 0} shared=${if (groupScoped && requestedAt == null) 1 else 0} " +
          "age_ms=${if (response.atMs > 0L) now - response.atMs else 0L}",
      )
    }
  }

  /** Returns the freshly synced latest uploaded file index, or null when the sync window expired. */
  @Synchronized
  fun liveSyncTargetSeq(sessionId: String, atMs: Long = nowMs(), freshMs: Long = LIVE_SYNC_FRESH_MS): Int? {
    val remote = remoteRooms[sessionId] ?: return null
    if (!remote.active || remote.syncRevision <= 0 || remote.lastSyncAtMs <= 0L) return null
    if (atMs - remote.lastSyncAtMs > freshMs) return null
    return remote.lastSyncFileIndex.takeIf { it >= 0 }
  }

  /**
   * Viewer latest sequence anchored to the host-reported file index, so wall-clock skew (viewer clock ahead/behind)
   * cannot invent future segments or pin playback to stale ones. Falls back to the epoch clock before first sync.
   */
  @Synchronized
  fun liveLatestSeq(sessionId: String, atMs: Long = nowMs()): Int {
    rooms[sessionId]?.let { room ->
      return if (transport is PopopxDeterministicSegmentTransport) {
        PopopxLiveSegmentClock.latestSeq(room.epochStartMs, atMs)
      } else {
        maxOf(room.segments.lastOrNull()?.segmentIndex ?: -1, room.latestUploadedSeq)
      }
    }
    val remote = remoteRooms[sessionId] ?: return -1
    if (!remote.active) return -1
    val deterministic = remote.segmentRootKey?.size == 32 && remote.liveId.isNotBlank() && remote.epochStartMs > 0L
    if (!deterministic) {
      return maxOf(remote.segments.lastOrNull()?.segmentIndex ?: -1, remote.lastSyncFileIndex)
    }
    val base = if (remote.lastSyncFileIndex >= 0 && remote.lastSyncAtMs > 0L) {
      val elapsed = (atMs - remote.lastSyncAtMs).coerceAtLeast(0L)
      remote.lastSyncFileIndex + (elapsed / PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS).toInt()
    } else {
      PopopxLiveSegmentClock.latestSeq(remote.epochStartMs, atMs)
    }
    if (base < 0) return -1
    return PopopxLiveSegmentClock.effectiveLatestSeq(base) { probe ->
      hasSegmentLocator(sessionId, probe) || remote.plaintextCache.containsKey(probe)
    }
  }

  @Synchronized
  fun syncRevision(sessionId: String): Int = remoteRooms[sessionId]?.syncRevision ?: 0

  private fun sendIndexFrame(room: HostRoom, index: PopopxSegmentIndex) {
    val payload = PopopxLiveTransportWire.sealIndex(room.contentKey, room.config.sessionId, index) ?: return
    sendHostToViewers(
      room,
      PopopxLiveTransportFrame(
        op = "index",
        sessionId = room.config.sessionId,
        payload = payload,
        frameId = "seg.${index.segmentIndex}",
        sentAtMs = index.timestampMs,
      ),
    )
  }

  private fun sendCueFrame(room: HostRoom, sessionId: String, encoded: String?, atMs: Long) {
    if (transport == null) return
    if (encoded == null) return
    sendHostToViewers(
      room,
      PopopxLiveTransportFrame(op = "cue", sessionId = sessionId, payload = encoded, frameId = "cue.$atMs", sentAtMs = atMs),
    )
  }

  private fun broadcastConfig(room: HostRoom) {
    if (transport == null) return
    val payload = PopopxLiveTransportWire.sealConfig(room.contentKey, room.config.sessionId, room.config) ?: return
    sendHostToViewers(
      room,
      PopopxLiveTransportFrame(op = "config", sessionId = room.config.sessionId, payload = payload, frameId = "config.${nowMs()}"),
    )
  }

  private fun sendStageActionFrame(remote: RemoteRoom, action: PopopxStageAction, atMs: Long) {
    if (transport == null) return
    val payload = PopopxLiveTransportWire.sealStageAction(remote.contentKey, remote.config.sessionId, action) ?: return
    sendViewerToHost(
      remote,
      PopopxLiveTransportFrame(
        op = "stage",
        sessionId = remote.config.sessionId,
        payload = payload,
        frameId = "stage.${action.action}.${action.actorId}.$atMs",
        sentAtMs = atMs,
      ),
    )
  }

  private fun applyHostStageAction(room: HostRoom, action: PopopxStageAction, now: Long) {
    var changed = false
    when (action.action) {
      "raise_hand" -> {
        val auto = room.stage.mode == PopopxStageMode.MEETING && !room.stage.isFull
        val result = room.stage.requestStage(action.actorId, action.actorName, now, autoAdmit = auto)
        changed = result !is PopopxStageResult.Rejected
      }
      "leave" -> changed = room.stage.leaveStage(action.actorId, now) is PopopxStageResult.Removed
      "toggle_mic" -> changed = room.stage.toggleMic(action.actorId, now) is PopopxStageResult.Updated
      "toggle_camera" -> changed = room.stage.toggleCamera(action.actorId, now) is PopopxStageResult.Updated
      "speech" -> {
        val previous = room.stage.activeSpeakerId
        val active = room.stage.observeSpeechEnergy(
          action.actorId,
          action.energyDbfs.coerceIn(PopopxVadSpeechDetector.MIN_DBFS, 0.0),
          now,
        )
        changed = active != previous
        if (changed) {
          Log.i("POPOPX_LIVE", "stage_speaker session=${room.config.sessionId} speaker=$active")
        }
      }
      "locator" -> {
        if (action.address.length == 64 && action.locator.isNotBlank()) {
          val added = addLocatorHintLocked(room, action.address, action.locator, now, "stage:${action.actorId}")
          (transport as? PopopxDeterministicLocatorSink)?.registerDeterministicLocator(action.address, action.locator)
          changed = true
          if (added) sendHintBatchLocked(room, now)
        }
      }
      else -> Unit
    }
    if (changed) {
      publishState(room, now)
      if (action.action != "locator") sendStateSync(room, now)
    }
  }

  private fun noteViewerSegmentPulled(sessionId: String, viewerId: String, atMs: Long) {
    synchronized(this) {
      val remote = remoteRooms[sessionId] ?: return
      if (!remote.active) return
      val resolvedId = viewerId.ifBlank { localViewerIdForLocked(sessionId) }
      val handle = viewers["$sessionId|$resolvedId"]?.handle ?: return
      if (atMs - remote.lastPlaybackPresenceAtMs < VIEWER_PLAYBACK_PRESENCE_MS && remote.online.contains(resolvedId)) return
      remote.lastPlaybackPresenceAtMs = atMs
      remote.online.add(resolvedId)
      sendViewerPresence(remote, "sync", resolvedId, handle.viewerName, atMs)
    }
  }

  private fun sendViewerPresence(remote: RemoteRoom, op: String, viewerId: String, viewerName: String, atMs: Long) {
    if (transport == null) return
    remote.viewerPresenceSeq += 1
    val seq = remote.viewerPresenceSeq
    val payload = PopopxLiveTransportWire.sealPresence(
      remote.contentKey,
      remote.config.sessionId,
      op,
      PopopxLivePresenceFrame(
        viewerId = viewerId,
        viewerName = viewerName,
        sessionId = remote.config.sessionId,
        seq = seq,
        timestampMs = atMs,
      ),
    ) ?: return
    sendViewerToHost(
      remote,
      PopopxLiveTransportFrame(
        op = op,
        sessionId = remote.config.sessionId,
        payload = payload,
        frameId = "$op.$viewerId.$atMs.$seq",
        sentAtMs = atMs,
        seq = seq,
        timestampMs = atMs,
        target = remote.config.hostId,
      ),
    )
    Log.i(
      "POPOPX_LIVE",
      "viewer_presence_sent op=$op session=${remote.config.sessionId} viewer=$viewerId seq=$seq",
    )
  }

  private fun adaptiveWindowMs(viewerCount: Int): Long =
    if (viewerCount > PopopxInteractionAggregator.LARGE_ROOM_VIEWER_THRESHOLD) {
      PopopxInteractionAggregator.LARGE_ROOM_WINDOW_MS
    } else {
      PopopxInteractionAggregator.DEFAULT_WINDOW_MS
    }

  private fun localViewerIdForLocked(sessionId: String): String =
    viewers.entries.firstOrNull { it.value.handle.sessionId == sessionId }?.value?.handle?.viewerId ?: ""

  private fun resolveSelfPeerId(sessionId: String, viewerId: String): String =
    localPeerId.ifBlank { viewerId.ifBlank { localViewerIdForLocked(sessionId) } }

  private fun buildPeerAdvert(
    remote: RemoteRoom,
    viewerId: String,
    atMs: Long,
    nodeKindOverride: String = "",
    sameGroupFriend: Boolean = false,
  ): PopopxLivePeerAdvert {
    val status = deviceStatus()
    val guard = PopopxLiveP2PGuard(remote.p2pSharingEnabled, status)
    val derivedKind = when {
      !status.onWifi -> PopopxPeerNodeKind.CELLULAR.wireValue
      status.charging -> PopopxPeerNodeKind.WIFI_CHARGING.wireValue
      else -> PopopxPeerNodeKind.WIFI.wireValue
    }
    val kind = nodeKindOverride.ifBlank { localNodeKind.ifBlank { derivedKind } }
    return PopopxLivePeerAdvert(
      peerId = resolveSelfPeerId(remote.config.sessionId, viewerId),
      viewerId = viewerId,
      nodeKind = kind,
      sameGroupFriend = sameGroupFriend,
      canServe = guard.serveAllowed && kind != PopopxPeerNodeKind.CELLULAR.wireValue,
      updatedAtMs = atMs,
    )
  }

  private fun buildHostPeerAdvert(room: HostRoom, atMs: Long): PopopxLivePeerAdvert {
    val status = deviceStatus()
    val guard = PopopxLiveP2PGuard(room.p2pSharingEnabled, status)
    val derivedKind = when {
      !status.onWifi -> PopopxPeerNodeKind.CELLULAR.wireValue
      status.charging -> PopopxPeerNodeKind.WIFI_CHARGING.wireValue
      else -> PopopxPeerNodeKind.WIFI.wireValue
    }
    val kind = localNodeKind.ifBlank { derivedKind }
    return PopopxLivePeerAdvert(
      peerId = resolveSelfPeerId(room.config.sessionId, room.config.hostId),
      viewerId = room.config.hostId,
      nodeKind = kind,
      sameGroupFriend = true,
      canServe = guard.serveAllowed && kind != PopopxPeerNodeKind.CELLULAR.wireValue,
      updatedAtMs = atMs,
    )
  }

  private fun sendHostPeerAdvert(room: HostRoom, atMs: Long) {
    val advert = buildHostPeerAdvert(room, atMs)
    room.peerAdverts[advert.peerId] = advert
    if (transport == null) return
    val payload = PopopxLiveTransportWire.sealPeer(room.contentKey, room.config.sessionId, advert) ?: return
    sendHostToViewers(
      room,
      PopopxLiveTransportFrame(
        op = "peer",
        sessionId = room.config.sessionId,
        payload = payload,
        frameId = "peer.${advert.peerId}.$atMs",
        sentAtMs = atMs,
      ),
    )
  }

  private fun sendPeerAdvert(
    remote: RemoteRoom,
    viewerId: String,
    atMs: Long,
    nodeKindOverride: String = "",
    sameGroupFriend: Boolean = false,
  ) {
    val advert = buildPeerAdvert(remote, viewerId, atMs, nodeKindOverride, sameGroupFriend)
    remote.peerAdverts[advert.peerId] = advert
    if (transport == null) return
    val payload = PopopxLiveTransportWire.sealPeer(remote.contentKey, remote.config.sessionId, advert) ?: return
    sendViewerToHost(
      remote,
      PopopxLiveTransportFrame(
        op = "peer",
        sessionId = remote.config.sessionId,
        payload = payload,
        frameId = "peer.${advert.peerId}.$atMs",
        sentAtMs = atMs,
      ),
    )
  }

  private fun applyCueBroadcast(queue: PopopxActionCueQueue, broadcast: PopopxLiveCueBroadcast, now: Long) {
    val snapshot = PopopxActionCueSnapshot(
      cueId = broadcast.cueId,
      tipId = broadcast.tipId,
      sessionId = broadcast.sessionId,
      viewerId = broadcast.viewerId,
      viewerName = broadcast.viewerName,
      actionId = broadcast.actionId,
      actionTitle = broadcast.actionTitle,
      amount = broadcast.amount,
      createdAtMs = broadcast.createdAtMs,
      durationSeconds = broadcast.durationSeconds,
      status = when (broadcast.status.lowercase()) {
        "in_progress" -> PopopxActionCueStatus.IN_PROGRESS
        "completed" -> PopopxActionCueStatus.COMPLETED
        "expired" -> PopopxActionCueStatus.EXPIRED
        else -> PopopxActionCueStatus.PENDING
      },
      startedAtMs = broadcast.startedAtMs,
      completedAtMs = broadcast.completedAtMs,
    )
    if (queue.snapshots().none { it.cueId == snapshot.cueId }) {
      queue.enqueue(snapshot)
    }
    when (snapshot.status) {
      PopopxActionCueStatus.PENDING -> Unit
      PopopxActionCueStatus.IN_PROGRESS -> queue.begin(snapshot.cueId, snapshot.startedAtMs.takeIf { it > 0L } ?: now)
      PopopxActionCueStatus.COMPLETED -> {
        queue.begin(snapshot.cueId, snapshot.startedAtMs.takeIf { it > 0L } ?: snapshot.createdAtMs)
        queue.complete(snapshot.cueId, snapshot.completedAtMs.takeIf { it > 0L } ?: now)
      }
      PopopxActionCueStatus.EXPIRED -> {
        queue.begin(snapshot.cueId, snapshot.startedAtMs.takeIf { it > 0L } ?: snapshot.createdAtMs)
        queue.expireOverdue(now)
      }
    }
  }

  /**
   * Applies one authenticated SMP carrier frame. Called by the transport on the inbound message dispatcher.
   */
  @Synchronized
  fun onTransportFrame(frame: PopopxLiveTransportFrame) {
    val now = nowMs()
    val sessionId = frame.sessionId
    val hostRoom = rooms[sessionId]
    val host = hostRoom?.takeIf { it.active }
    when (frame.op) {
      "announce" -> {
        if (hostRoom != null) return
        val announcement = PopopxLiveTransportWire.decodeAnnouncement(frame) ?: return
        val contentKey = base64UrlDecode(announcement.contentKey) ?: return
        val signingKey = base64UrlDecode(announcement.signingPublicKey) ?: return
        if (contentKey.size != 32 || signingKey.size != 32) return
        val root = if (announcement.deterministic) {
          base64UrlDecode(announcement.segmentRootKey)?.takeIf { it.size == 32 }
        } else null
        val deterministic = announcement.deterministic && root != null
        val announcedNodes = xftpNodesFromAnnouncement(announcement)
        val announcedPrimary = announcedNodes.firstOrNull()
        val announcedFallbacks = if (announcedPrimary == null) emptyList() else announcement.xftpFallbackNodes
        val existing = remoteRooms[sessionId]
        if (existing != null) {
          if (existing.active) {
            existing.lastSeenMs = now
            var changed = false
            if (existing.config != announcement.config) {
              existing.config = announcement.config
              existing.effectiveQuality = announcement.config.resolvedQuality
              changed = true
            }
            if (existing.xftpNodeId != announcedPrimary?.id.orEmpty() ||
              existing.xftpNodeAddress != announcedPrimary?.address.orEmpty() ||
              existing.xftpNodeFallbackNodes != announcedFallbacks
            ) {
              existing.xftpNodeId = announcedPrimary?.id.orEmpty()
              existing.xftpNodeAddress = announcedPrimary?.address.orEmpty()
              existing.xftpNodeFallbackNodes = announcedFallbacks
              existing.xftpNodeLock = if (announcedNodes.isNotEmpty()) {
                PopopxXftpNodeLock(announcedNodes, initial = announcedPrimary)
              } else null
              changed = true
              if (announcedPrimary != null) {
                ioScope.launch { PopopxXftpNodeLocker.lockForSession(sessionId, announcedPrimary) }
              }
              Log.i(
                "POPOPX_LIVE",
                "remote_room_node_locked session=$sessionId has_node=${if (announcedPrimary != null) 1 else 0} fallbacks=${announcedFallbacks.size}",
              )
            }
            if (changed) publishRemoteState(existing, now)
          }
          return
        }
        val liveId = if (deterministic) announcement.liveId else ""
        val epochStartMs = if (deterministic) announcement.epochStartMs else 0L
        val remoteStage = MultiStageController(
          roomId = sessionId,
          roomRootKey = root ?: contentKey,
          hostId = announcement.config.hostId,
          initialMode = announcement.config.resolvedStageMode,
          initialPrefer720p = announcement.config.resolvedQuality == PopopxQualityPreset.HD_720P,
        )
        remoteStage.joinStage(announcement.config.hostId, announcement.config.hostName, isHost = true, atMs = now)
        val initial = PopopxLiveRoomSnapshot(
          config = announcement.config,
          active = true,
          effectiveQualityPreset = announcement.config.resolvedQuality,
          liveId = liveId,
          epochStartMs = epochStartMs,
          deterministicSegments = deterministic,
          p2pSharingEnabled = true,
          p2pGuard = PopopxLiveP2PGuard(enabled = true, status = deviceStatus()),
          stage = remoteStage.snapshot(now),
          xftpNodeId = announcedPrimary?.id.orEmpty(),
        )
        val remote = RemoteRoom(
          config = announcement.config,
          contentKey = contentKey,
          signingPublicKey = signingKey,
          interactions = PopopxInteractionAggregator(),
          cues = PopopxActionCueQueue(),
          state = MutableStateFlow(initial),
          liveId = liveId,
          epochStartMs = epochStartMs,
          segmentRootKey = root,
          stage = remoteStage,
        )
        remote.lastSeenMs = now
        remote.xftpNodeId = announcedPrimary?.id.orEmpty()
        remote.xftpNodeAddress = announcedPrimary?.address.orEmpty()
        remote.xftpNodeFallbackNodes = announcedFallbacks
        remote.xftpNodeLock = if (announcedNodes.isNotEmpty()) {
          PopopxXftpNodeLock(announcedNodes, initial = announcedPrimary)
        } else null
        remoteRooms[sessionId] = remote
        if (announcedPrimary != null) {
          ioScope.launch { PopopxXftpNodeLocker.lockForSession(sessionId, announcedPrimary) }
        }
        Log.i(
          "POPOPX_LIVE",
          "remote_room_announced session=$sessionId paid=${if (announcement.config.paidEntrance) 1 else 0} " +
            "deterministic=${if (deterministic) 1 else 0} has_node=${if (announcedPrimary != null) 1 else 0} fallbacks=${announcedFallbacks.size}",
        )
      }
      "index" -> {
        val room = remoteRooms[sessionId]
        if (room != null) {
          val index = PopopxLiveTransportWire.openIndex(room.contentKey, sessionId, frame.payload) ?: return
          if (index.signingPublicKey != base64UrlEncode(room.signingPublicKey)) return
          val sig = base64UrlDecode(index.signature) ?: return
          if (!ed25519Verify(room.signingPublicKey, index.canonical(), sig)) return
          if (room.segments.none { it.segmentIndex == index.segmentIndex }) {
            room.segments.add(index)
            room.segments.sortBy { it.segmentIndex }
            while (room.segments.size > MAX_SEGMENTS) room.segments.removeAt(0)
          }
          room.lastSeenMs = now
          publishRemoteState(room, now)
        }
      }
      "peer" -> {
        val key = host?.contentKey ?: remoteRooms[sessionId]?.contentKey ?: return
        val advert = PopopxLiveTransportWire.openPeer(key, sessionId, frame.payload) ?: return
        if (host != null) {
          host.peerAdverts[advert.peerId] = advert
          publishState(host, now)
        } else {
          val room = remoteRooms[sessionId] ?: return
          room.peerAdverts[advert.peerId] = advert
          room.lastSeenMs = now
          publishRemoteState(room, now)
        }
      }
      "state" -> {
        val room = remoteRooms[sessionId] ?: return
        if (!PopopxLiveFrameOrdering.shouldAcceptState(room.lastStateSeq, room.lastStateTimestampMs, frame)) {
          Log.i(
            "POPOPX_LIVE",
            "live_state_dropped_rx session=$sessionId frame_seq=${frame.seq} last_seq=${room.lastStateSeq} " +
              "frame_ts=${PopopxLiveFrameOrdering.timestampOf(frame)} last_ts=${room.lastStateTimestampMs}",
          )
          return
        }
        val state = PopopxLiveTransportWire.openState(room.contentKey, sessionId, frame.payload) ?: return
        val frameTs = PopopxLiveFrameOrdering.timestampOf(frame)
        if (frame.seq > 0L) room.lastStateSeq = frame.seq
        if (frameTs > room.lastStateTimestampMs) room.lastStateTimestampMs = frameTs
        Log.i(
          "POPOPX_LIVE",
          "live_state_applied_rx session=$sessionId seq=${room.lastStateSeq} ts=${room.lastStateTimestampMs} " +
            "viewer_count=${state.viewerCount} online=${state.onlineViewerIds.size}",
        )
        applyStateSync(room, state, now)
      }
      "hint" -> {
        val room = remoteRooms[sessionId] ?: return
        val batch = PopopxLiveTransportWire.openHints(room.contentKey, sessionId, frame.payload) ?: return
        val sink = transport as? PopopxDeterministicLocatorSink
        var registered = 0
        for (hint in batch.hints) {
          if (hint.address.length == 64 && hint.locator.isNotBlank()) {
            sink?.registerDeterministicLocator(hint.address, hint.locator)
            registered += 1
          }
        }
        room.lastSeenMs = now
        val localViewer = localViewerIdForLocked(sessionId)
        if (localViewer.isNotBlank() && (now - room.lastPlaybackPresenceAtMs >= VIEWER_PLAYBACK_PRESENCE_MS || !room.online.contains(localViewer))) {
          val handle = viewers["$sessionId|$localViewer"]?.handle
          room.lastPlaybackPresenceAtMs = now
          room.online.add(localViewer)
          sendViewerPresence(room, "sync", localViewer, handle?.viewerName.orEmpty(), now)
          publishRemoteState(room, now)
        }
        Log.i(
          "POPOPX_LIVE",
          "live_hints_rx session=$sessionId hints=${batch.hints.size} registered=$registered seq=${frame.seq}",
        )
      }
      "chat" -> {
        if (host != null) {
          val message = PopopxLiveWire.decodeChatMessage(frame.payload, host.contentKey, sessionId) ?: return
          appendMessage(host.messages, message)
          publishState(host)
        } else {
          val room = remoteRooms[sessionId] ?: return
          val message = PopopxLiveWire.decodeChatMessage(frame.payload, room.contentKey, sessionId) ?: return
          appendMessage(room.messages, message)
          room.lastSeenMs = now
          publishRemoteState(room, now)
        }
      }
      "like" -> {
        if (host != null) {
          val like = PopopxLiveTransportWire.openLike(host.contentKey, sessionId, frame.payload) ?: return
          val eventKey = "${frame.origin}|${like.windowStartMs}|${like.windowEndMs}|${like.totalLikes}"
          if (host.seenLikeEvents.add(eventKey)) {
            host.totalLikes += like.totalLikes
            host.online.addAll(like.onlineViewerIds)
            like.likesByViewer.forEach { (viewerId, count) ->
              if (count > 0) host.interactions.recordLike(viewerId, count, now)
            }
            host.latestLikeFrame = like
            publishState(host)
          }
        } else {
          val room = remoteRooms[sessionId] ?: return
          val like = PopopxLiveTransportWire.openLike(room.contentKey, sessionId, frame.payload) ?: return
          val eventKey = "${frame.origin}|${like.windowStartMs}|${like.windowEndMs}|${like.totalLikes}"
          if (room.seenLikeEvents.add(eventKey)) {
            room.totalLikes += like.totalLikes
            room.online.addAll(like.onlineViewerIds)
            room.latestLikeFrame = like
            room.lastSeenMs = now
            publishRemoteState(room, now)
          }
        }
      }
      "tip" -> {
        val roomKey = host?.contentKey ?: remoteRooms[sessionId]?.contentKey ?: return
        val bundle = PopopxLiveTransportWire.openTipBundle(roomKey, sessionId, frame.payload) ?: return
        val (tipEncoded, cueEncoded) = bundle
        val payload = PopopxLiveWire.decodeActionTip(tipEncoded, roomKey, sessionId) ?: return
        if (host != null) {
          val added = host.remoteTips.putIfAbsent(payload.tipId, payload) == null
          if (added) {
            host.latestActionTip = payload
            appendMessage(
              host.messages,
              PopopxLiveChatMessage(
                messageId = "tip.${payload.tipId}",
                sessionId = sessionId,
                senderId = payload.senderId,
                senderName = payload.senderName,
                text = buildString {
                  append(payload.actionTitle)
                  if (payload.message.isNotBlank()) append(" · ").append(payload.message)
                },
                createdAtMs = payload.createdAtMs,
                tipHighlight = true,
                tipAmount = payload.amount,
              ),
            )
          }
          if (cueEncoded != null) {
            val broadcast = PopopxLiveWire.decodeCue(cueEncoded, host.contentKey, sessionId)
            if (broadcast != null) {
              applyCueBroadcast(host.cues, broadcast, now)
              val active = host.cues.active()
              if (active != null) {
                host.latestActionTip = payload
                val activeEncoded = PopopxLiveWire.encodeCue(active.toBroadcast(), host.contentKey)
                if (activeEncoded != null) sendCueFrame(host, sessionId, activeEncoded, now)
              }
            }
          }
          publishState(host)
        } else {
          val remote = remoteRooms[sessionId] ?: return
          val added = remote.remoteTips.putIfAbsent(payload.tipId, payload) == null
          if (added) {
            remote.latestActionTip = payload
            appendMessage(
              remote.messages,
              PopopxLiveChatMessage(
                messageId = "tip.${payload.tipId}",
                sessionId = sessionId,
                senderId = payload.senderId,
                senderName = payload.senderName,
                text = buildString {
                  append(payload.actionTitle)
                  if (payload.message.isNotBlank()) append(" · ").append(payload.message)
                },
                createdAtMs = payload.createdAtMs,
                tipHighlight = true,
                tipAmount = payload.amount,
              ),
            )
          }
          if (cueEncoded != null) {
            val broadcast = PopopxLiveWire.decodeCue(cueEncoded, remote.contentKey, sessionId)
            if (broadcast != null) applyCueBroadcast(remote.cues, broadcast, now)
          }
          remote.lastSeenMs = now
          publishRemoteState(remote, now)
        }
      }
      "cue" -> {
        val broadcast = if (host != null) {
          PopopxLiveWire.decodeCue(frame.payload, host.contentKey, sessionId)?.also {
            applyCueBroadcast(host.cues, it, now)
            publishState(host)
          }
        } else {
          val room = remoteRooms[sessionId] ?: return
          PopopxLiveWire.decodeCue(frame.payload, room.contentKey, sessionId)?.also {
            applyCueBroadcast(room.cues, it, now)
            room.lastSeenMs = now
            publishRemoteState(room, now)
          }
        }
        if (broadcast == null) return
      }
      "stage" -> {
        val room = host ?: return
        val action = PopopxLiveTransportWire.openStageAction(room.contentKey, sessionId, frame.payload) ?: return
        if (action.actorId == room.config.hostId) return
        chat.popopx.common.platform.Log.i(
          "POPOPX_LIVE",
          "host_stage_seen session=$sessionId actor=${action.actorId} action=${action.action}",
        )
        applyHostStageAction(room, action, now)
      }
      "join", "sync" -> {
        if (host != null) {
          val presence = PopopxLiveTransportWire.openPresence(host.contentKey, sessionId, frame.op, frame.payload)
          if (presence != null) {
            if (presence.sessionId.isNotBlank() && presence.sessionId != sessionId) {
              Log.i(
                "POPOPX_LIVE",
                "host_presence_rejected session=$sessionId viewer=${presence.viewerId} reason=session_mismatch",
              )
              return
            }
            val wasKnown = host.viewerLastSeenMs[presence.viewerId] != null
            host.viewerLastSeenMs[presence.viewerId] = now
            host.online.add(presence.viewerId)
            host.interactions.recordPresence(presence.viewerId, now)
            Log.i(
              "POPOPX_LIVE",
              "host_presence_seen op=${frame.op} session=$sessionId viewer=${presence.viewerId} seq=${presence.seq} " +
                "session_match=1 online_count=${host.online.size} known=${if (wasKnown) 1 else 0}",
            )
            if (frame.op == "join" || !wasKnown) {
              chat.popopx.common.platform.Log.i(
                "POPOPX_LIVE",
                "host_join_seen session=$sessionId viewer=${presence.viewerId} op=${frame.op}",
              )
              publishState(host)
              sendStateSync(host, now)
              sendHostPeerAdvert(host, now)
              if (transport !is PopopxDeterministicSegmentTransport) {
                transport?.let { host.segments.takeLast(4).forEach { sendIndexFrame(host, it) } }
              }
            } else {
              publishState(host)
            }
          }
        }
      }
      PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ -> {
        val room = host ?: return
        val request = PopopxLiveTransportWire.openSyncRequest(room.contentKey, sessionId, frame.payload) ?: return
        if (request.sessionId != sessionId || request.viewerId.isBlank()) return
        val wasKnown = room.viewerLastSeenMs[request.viewerId] != null
        room.viewerLastSeenMs[request.viewerId] = now
        room.online.add(request.viewerId)
        room.interactions.recordPresence(request.viewerId, now)
        publishState(room, now)
        Log.i(
          "POPOPX_LIVE",
          "live_sync_req_seen session=$sessionId viewer=${request.viewerId} request=${request.requestId} " +
            "client_seq=${request.clientLatestSeq} session_match=1 known=${if (wasKnown) 1 else 0} " +
            "online_count=${room.online.size} age_ms=${now - request.sentAtMs}",
        )
        sendLiveSyncResponse(room, request, now)
      }
      PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP -> {
        val room = remoteRooms[sessionId] ?: return
        val response = PopopxLiveTransportWire.openSyncResponse(room.contentKey, sessionId, frame.payload) ?: return
        applyLiveSyncResponse(room, response, now)
      }
      "leave" -> {
        if (host != null) {
          PopopxLiveTransportWire.openPresence(host.contentKey, sessionId, "leave", frame.payload)?.let { presence ->
            host.online.remove(presence.viewerId)
            host.viewerLastSeenMs.remove(presence.viewerId)
            publishState(host)
          }
        }
      }
      "config" -> {
        val room = remoteRooms[sessionId] ?: return
        val config = PopopxLiveTransportWire.openConfig(room.contentKey, sessionId, frame.payload) ?: return
        room.config = config
        publishRemoteState(room, now)
      }
      "end" -> {
        if (hostRoom != null) return
        val room = remoteRooms[sessionId] ?: return
        val endedAt = PopopxLiveTransportWire.openEnd(room.contentKey, sessionId, frame.payload) ?: now
        room.active = false
        room.endedAtMs = endedAt
        room.online.clear()
        publishRemoteState(room, endedAt)
      }
    }
  }

  private fun applyStateSync(remote: RemoteRoom, state: PopopxLiveStateSync, now: Long) {
    if (remote.endedAtMs != null) return
    if (!state.active || state.endedAtMs != null) {
      remote.active = false
      remote.endedAtMs = state.endedAtMs ?: now
      remote.online.clear()
      publishRemoteState(remote, now)
      return
    }
    remote.active = true
    remote.endedAtMs = null
    remote.lastSeenMs = now
    remote.online.clear()
    remote.online.addAll(state.onlineViewerIds)
    for ((key, entry) in viewers) {
      if (entry.handle.sessionId == remote.config.sessionId) remote.online.add(entry.handle.viewerId)
    }
    remote.stateViewerCount = state.viewerCount
    if (state.effectiveQualityWire.isNotBlank()) {
      PopopxQualityPreset.fromWire(state.effectiveQualityWire)?.let { remote.hostQuality = it }
    }
    for (message in state.messages) appendMessage(remote.messages, message)
    for (index in state.segments) {
      if (remote.segments.none { it.segmentIndex == index.segmentIndex }) remote.segments.add(index)
    }
    remote.segments.sortBy { it.segmentIndex }
    while (remote.segments.size > MAX_SEGMENTS) remote.segments.removeAt(0)
    remote.totalLikes = maxOf(remote.totalLikes, state.totalLikes)
    remote.stateTotalTips = state.totalTips
    remote.stateLeaderboard = state.leaderboard
    for (cue in state.cues) {
      applyCueBroadcast(remote.cues, cue.toBroadcast(), now)
    }
    if (state.activeCue != null) applyCueBroadcast(remote.cues, state.activeCue.toBroadcast(), now)
    if (state.latestActionTip != null) remote.latestActionTip = state.latestActionTip
    for (hint in state.locatorHints) {
      if (hint.address.length == 64 && hint.locator.isNotBlank()) {
        (transport as? PopopxDeterministicLocatorSink)?.registerDeterministicLocator(hint.address, hint.locator)
      }
    }
    if (state.stage != null) remote.stage.applyRemoteSnapshot(state.stage)
    publishRemoteState(remote, now)
  }

  companion object {
    const val MIN_ABR_VIDEO_BITRATE_BPS = 200_000
    const val MAX_MESSAGES = 300
    const val MAX_SEGMENTS = 300
    const val WINDOW_MS = PopopxInteractionAggregator.DEFAULT_WINDOW_MS
    const val MAX_ENTRANCE_POINTS = 100_000
    const val HEARTBEAT_INTERVAL_MS = 2_800L
    const val ANNOUNCE_INTERVAL_MS = 30_000L
    const val VIEWER_PRESENCE_HEARTBEAT_MS = 30_000L
    const val VIEWER_PRESENCE_TTL_MS = 75_000L
    const val HINTS_PER_TRACK_PER_STATE = 4
    const val MAX_HINTS_PER_STATE = 8
    const val HINTS_PER_HINT_BATCH = 6
    const val OTHER_HINTS_PER_HINT_BATCH = 6
    const val HINT_FRAME_CHAR_BUDGET = 9_000
    const val MAIN_TRACK_POOL_ENTRIES = 48
    const val MAIN_TRACK_POOL_MAX_BYTES = 16L * 1024L * 1024L
    const val P2P_MISS_BACKOFF_MS = 6_000L
    const val STAGE_SPEECH_REFRESH_MS = 1_200L
    const val MAX_STAGE_SPEECH_ENTRIES = 128
    const val REMOTE_ROOM_STALE_MS = 45_000L
    const val MAX_CACHED_SEGMENTS = 8
    const val MAX_HINTS_PER_SYNC_RESPONSE = 3
    const val LIVE_SYNC_FRESH_MS = 2_500L
    const val LIVE_SYNC_RETRY_MS = 1_000L
    const val MAX_SYNC_RETRY_DELAY_MS = 8_000L
    const val MAX_AUTO_SYNC_RETRIES = 4
    const val SYNC_REQUEST_TTL_MS = 10_000L
    const val MAX_PENDING_SYNC_REQUESTS = 32
    const val SYNC_RESPONSE_CHAR_BUDGET = 6_000
    const val MAX_CACHED_STAGE_SEGMENTS = 24
    const val P2P_WINDOW_SAMPLES = 20
    const val MAX_LOCATOR_HINTS = 48
    const val STATE_FRAME_CHAR_BUDGET = 10_500
    const val MAX_CONCURRENT_UPLOADS = 3
    const val MAX_PENDING_UPLOADS = 6
    const val MAX_SEGMENT_UPLOAD_BACKLOG = 16
    const val MAX_STALE_UPLOAD_LAG_SEGMENTS = 12
    const val VIEWER_PLAYBACK_PRESENCE_MS = 2_000L
    const val LOW_LATENCY_PEER_TIMEOUT_MS = 1_500L
    private const val MAIN_TRACK_AUDIO_BITRATE_BPS = 64_000

    fun defaultEntranceChoices(): List<Int> = listOf(0, 10, 50)
    fun qualityChoices(): List<PopopxQualityPreset> = PopopxQualityPreset.entries

    val shared: PopopxLiveRoomHub by lazy {
      val platformTransport = if (appPlatform.isAndroid) chat.popopx.common.transport.PopopxLivePlatformTransport else null
      PopopxLiveRoomHub(
        transport = platformTransport,
        peerTransport = platformTransport,
        deviceStatus = { popopxComputeTipDeviceStatus() },
        localPeerId = if (appPlatform.isAndroid) PopopxLiveLocalIdentity.origin() else "",
      )
    }
  }
}
