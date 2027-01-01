package chat.popopx.common.transport

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.live.PopopxDeterministicSegmentTransport
import chat.popopx.common.live.PopopxLiveLocalIdentity
import chat.popopx.common.live.PopopxLiveFrameOrdering
import chat.popopx.common.live.PopopxLiveSendPriority
import chat.popopx.common.live.PopopxLiveSendPriorityPolicy
import chat.popopx.common.live.PopopxLiveP2PFetch
import chat.popopx.common.live.PopopxLivePeerTransport
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PopopxLiveP2PRequest(
  val requestId: String,
  val sessionId: String,
  val requesterPeerId: String,
  val targetPeerId: String = "",
  val speakerId: String = "",
  val seq: Int,
  val address: String,
  val sentAtMs: Long = 0L,
)

@Serializable
data class PopopxLiveP2PResponse(
  val requestId: String,
  val sessionId: String,
  val responderPeerId: String = "",
  val targetPeerId: String = "",
  val speakerId: String = "",
  val seq: Int,
  val address: String,
  val chunkIndex: Int = 0,
  val totalChunks: Int = 0,
  val data: String = "",
  val error: String = "",
)

@Serializable
private data class PopopxLiveFrameChunk(
  val transferId: String,
  val index: Int,
  val total: Int,
  val data: String,
)

/**
 * Testable production data plane: deterministic upload/download through XFTP plus request/response P2P ciphertext
 * serving over the existing end-to-end encrypted SMP carrier. A segment request carries only the HMAC-derived address
 * (never the ciphertext); responders stream chunked response frames addressed to the requester's peer id.
 */
class PopopxLivePlatformTransportCore(
  private val sender: suspend (text: String, targetKind: String, targetId: String, attempts: Int) -> Boolean,
  private val localPeerId: () -> String = { PopopxLiveLocalIdentity.origin() },
  private val uploader: suspend (address: String, ciphertext: ByteArray) -> String? = { address, bytes ->
    PopopxXftpTransferRuntime.uploadBytesAt(address, bytes, "seg")
  },
  private val downloader: suspend (address: String) -> ByteArray? = { address ->
    PopopxXftpTransferRuntime.downloadBytesAt(address)
  },
  private val legacyUploader: suspend (segmentId: String, ciphertext: ByteArray) -> String? = { _, bytes ->
    PopopxXftpTransferRuntime.uploadBytes(
      bytes,
      "seg",
      PopopxXftpTransferRuntime.LIVE_UPLOAD_TIMEOUT_MS,
    ).first
  },
  private val legacyDownloader: suspend (locator: String) -> ByteArray? = { locator ->
    PopopxXftpTransferRuntime.downloadBytes(locator, PopopxXftpTransferRuntime.LIVE_DOWNLOAD_TIMEOUT_MS)
  },
  private val segmentSource: (sessionId: String, speakerId: String, seq: Int, address: String) -> ByteArray? =
    { sessionId, speakerId, seq, address ->
      PopopxLiveRoomHub.shared.segmentForPeerAddress(sessionId, seq, address, speakerId)
    },
  // SMP group carrier round-trip is ~17-19 s under live media load; keep the fetch window
  // above that while staying inside PopopxLiveP2PFetch.PEER_TIMEOUT_MS (65 s).
  private val requestTimeoutMs: Long = 30_000L,
  private val chunkProgressTimeoutMs: Long = 10_000L,
  private val maxFetchTimeoutMs: Long = 55_000L,
  // Two raw-JSON chunks (~3.8 KB ciphertext each) pack into one carrier batch under MAX_INLINE_FRAME_CHARS.
  private val chunkBytes: Int = 3_800,
  private val batchP2pResponses: Boolean = false,
  private val frameDispatcher: (PopopxLiveTransportFrame) -> Unit = { frame ->
    PopopxLiveRoomHub.shared.onTransportFrame(frame)
  },
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
  private val highPriorityScope: CoroutineScope = scope,
  // Minimum gap between sends per conflatable slot; while waiting, newer frames replace the pending one.
  private val conflatedGapMs: (String) -> Long = { 0L },
) : PopopxLiveTransport, PopopxDeterministicSegmentTransport, PopopxLivePeerTransport, chat.popopx.common.live.PopopxDeterministicLocatorSink {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }
  private val routes = HashMap<String, Pair<String, String>>()
  private val pendingLock = Any()
  private val pending = HashMap<String, PendingRequest>()
  private val chunkLock = Any()
  private val chunkAssemblies = HashMap<String, ChunkAssembly>()
  private val p2pResponseLock = Any()
  private var activeP2pResponses = 0
  private val inFlightP2pResponseKeys = HashSet<String>()
  private val lastP2pResponseDoneAt = HashMap<String, Long>()
  private val stateLock = Any()
  private val stateSlots = HashMap<String, StateSlot>()

  private class StateSlot {
    var latest: PendingStateFrame? = null
    var workerRunning: Boolean = false
    var nextAllowedAtMs: Long = 0L
    var gapMs: Long = 0L
  }

  private val monoOrigin = TimeSource.Monotonic.markNow()

  private fun monoMs(): Long = monoOrigin.elapsedNow().inWholeMilliseconds

  private class PendingStateFrame(
    val frame: PopopxLiveTransportFrame,
    val targetKind: String,
    val targetId: String,
  )

  private class PendingRequest(val deferred: CompletableDeferred<ByteArray?>) {
    val chunks = HashMap<Int, ByteArray>()
    var totalChunks: Int = 0
  }

  private class ChunkAssembly(
    val sessionId: String,
    val origin: String,
    val total: Int,
    startMs: Long,
  ) {
    val parts = arrayOfNulls<String>(total)
    var totalChars: Int = 0
    var updatedAtMs: Long = startMs
  }

  private fun recordRoute(sessionId: String, targetKind: String, targetId: String) {
    if (sessionId.isBlank()) return
    if (targetKind.isBlank() && targetId.isBlank()) return
    synchronized(routes) {
      val existing = routes[sessionId]
      val newScoped = targetKind == "group" || targetKind == "channel"
      if (existing == null || newScoped) {
        routes[sessionId] = targetKind to targetId
      }
    }
  }

  fun routeFor(sessionId: String): Pair<String, String>? = synchronized(routes) { routes[sessionId] }

  private fun routeForPeer(sessionId: String, peerId: String): Pair<String, String> {
    val existing = routeFor(sessionId)
    if (existing != null && (existing.first == "group" || existing.first == "channel")) return existing
    val peer = peerId.trim()
    if (peer.isNotBlank()) return "direct" to peer
    return existing ?: ("" to "")
  }

  private fun stateSlotKey(sessionId: String, op: String, targetKind: String, targetId: String): String {
    val bucket = if (op == "hint") "hint" else "state"
    return "$sessionId|$bucket|$targetKind|$targetId"
  }

  override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
    recordRoute(frame.sessionId, targetKind, targetId)
    if (PopopxLiveFrameOrdering.isConflatable(frame.op)) {
      enqueueConflatedState(frame, targetKind, targetId)
      return
    }
    when (PopopxLiveSendPriorityPolicy.priorityFor(frame.op)) {
      PopopxLiveSendPriority.HIGH -> highPriorityScope.launch {
        sendFrameNow(frame, targetKind, targetId, registerRoute = false)
      }
      PopopxLiveSendPriority.NORMAL -> scope.launch {
        sendFrameNow(frame, targetKind, targetId, registerRoute = false)
      }
    }
  }

  private fun enqueueConflatedState(
    frame: PopopxLiveTransportFrame,
    targetKind: String,
    targetId: String,
  ) {
    val slotKey = stateSlotKey(frame.sessionId, frame.op, targetKind, targetId)
    var startWorker = false
    synchronized(stateLock) {
      val slot = stateSlots.getOrPut(slotKey) { StateSlot() }
      val existing = slot.latest
      if (existing != null) {
        val comparison = PopopxLiveFrameOrdering.compareFreshness(frame, existing.frame)
        if (comparison <= 0) {
          chat.popopx.common.platform.Log.i(
            "POPOPX_LIVE",
            "live_state_conflated_tx op=${frame.op} session=${frame.sessionId} kept_seq=${existing.frame.seq} " +
              "dropped_seq=${frame.seq} kept_ts=${PopopxLiveFrameOrdering.timestampOf(existing.frame)} " +
              "dropped_ts=${PopopxLiveFrameOrdering.timestampOf(frame)}",
          )
          return@synchronized
        }
        chat.popopx.common.platform.Log.i(
          "POPOPX_LIVE",
          "live_state_conflated_tx op=${frame.op} session=${frame.sessionId} kept_seq=${frame.seq} " +
            "dropped_seq=${existing.frame.seq} kept_ts=${PopopxLiveFrameOrdering.timestampOf(frame)} " +
            "dropped_ts=${PopopxLiveFrameOrdering.timestampOf(existing.frame)}",
        )
      }
      slot.latest = PendingStateFrame(frame, targetKind, targetId)
      if (!slot.workerRunning) {
        slot.workerRunning = true
        startWorker = true
      }
    }
    if (startWorker) {
      scope.launch { drainStateSlot(slotKey) }
    }
  }

  private suspend fun drainStateSlot(slotKey: String) {
    while (true) {
      var next: PendingStateFrame? = null
      var waitMs = 0L
      synchronized(stateLock) {
        val slot = stateSlots[slotKey] ?: return
        val now = monoMs()
        val remaining = slot.nextAllowedAtMs - now
        if (remaining > 0L) {
          waitMs = remaining
        } else {
          val pending = slot.latest
          if (pending == null) {
            slot.workerRunning = false
            stateSlots.remove(slotKey)
            return
          }
          slot.latest = null
          slot.gapMs = conflatedGapMs(pending.frame.op).coerceAtLeast(0L)
          slot.nextAllowedAtMs = now + slot.gapMs
          next = pending
        }
      }
      if (next != null) {
        sendFrameNow(next.frame, next.targetKind, next.targetId, registerRoute = false)
        continue
      }
      if (waitMs > 0L) delay(waitMs)
    }
  }

  private fun normalizeOutgoing(frame: PopopxLiveTransportFrame): PopopxLiveTransportFrame =
    frame.copy(
      origin = localPeerId().ifBlank { frame.origin },
      frameId = frame.frameId.ifBlank { chat.popopx.common.live.popopxLiveNewId("f") },
    )

  private suspend fun sendFrameNow(
    frame: PopopxLiveTransportFrame,
    targetKind: String,
    targetId: String,
    registerRoute: Boolean,
  ) {
    if (registerRoute) recordRoute(frame.sessionId, targetKind, targetId)
    val outgoing = normalizeOutgoing(frame)
    val text = PopopxLiveTransportWire.encodeFrame(outgoing)
    val attempts = when (frame.op) {
      "announce", "state", "hint" -> 2
      "p2p_req", "p2p_resp" -> 2
      else -> 6
    }
    try {
      if (text.length <= MAX_INLINE_FRAME_CHARS) {
        val sent = sender(text, targetKind, targetId, attempts)
        if (!sent) {
          chat.popopx.common.platform.Log.w(
            "POPOPX_LIVE",
            "live_frame_send_failed op=${frame.op} session=${frame.sessionId} bytes=${text.length}",
          )
        } else {
          chat.popopx.common.platform.Log.i(
            "POPOPX_LIVE",
            "live_frame_sent op=${frame.op} session=${frame.sessionId} bytes=${text.length} frame=${outgoing.frameId} " +
              "prio=${PopopxLiveSendPriorityPolicy.priorityFor(frame.op).wire} " +
              "lane=${PopopxLiveSendPriorityPolicy.laneFor(frame.op)} seq=${outgoing.seq}",
          )
        }
      } else {
        chat.popopx.common.platform.Log.w(
          "POPOPX_LIVE",
          "live_frame_rechunked op=${outgoing.op} session=${outgoing.sessionId} bytes=${text.length}",
        )
        val transferId = "chunk.${outgoing.frameId}.${outgoing.sentAtMs}"
        val parts = text.chunked(CHUNK_CHARS)
        var failedChunks = 0
        for ((index, part) in parts.withIndex()) {
          val chunkFrame = PopopxLiveTransportFrame(
            op = "chunk",
            sessionId = outgoing.sessionId,
            origin = outgoing.origin,
            payload = json.encodeToString(
              PopopxLiveFrameChunk.serializer(),
              PopopxLiveFrameChunk(transferId = transferId, index = index, total = parts.size, data = part),
            ),
            frameId = "$transferId.$index",
            sentAtMs = outgoing.sentAtMs,
          )
          val chunkText = PopopxLiveTransportWire.encodeFrame(chunkFrame)
          val sent = sender(chunkText, targetKind, targetId, attempts.coerceAtLeast(3))
          if (!sent) failedChunks += 1
        }
        if (failedChunks > 0) {
          chat.popopx.common.platform.Log.w(
            "POPOPX_LIVE",
            "live_frame_send_failed op=${frame.op} session=${frame.sessionId} bytes=${text.length} " +
              "chunks=${parts.size} failed_chunks=$failedChunks",
          )
        } else {
          chat.popopx.common.platform.Log.i(
            "POPOPX_LIVE",
            "live_frame_chunked op=${frame.op} session=${frame.sessionId} bytes=${text.length} chunks=${parts.size}",
          )
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      chat.popopx.common.platform.Log.w("POPOPX_LIVE", "live_frame_send_error op=${frame.op} reason=${e::class.simpleName}")
    }
  }

  override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? =
    legacyUploader(segmentId, ciphertext)

  override suspend fun downloadSegment(locator: String): ByteArray? = legacyDownloader(locator)

  override suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String? {
    if (address.isBlank() || ciphertext.isEmpty()) return null
    val locator = uploader(address, ciphertext) ?: return null
    registerDeterministicLocator(address, locator)
    return locator
  }

  override suspend fun downloadSegmentAt(address: String): ByteArray? {
    if (address.isBlank()) return null
    return downloader(address)
  }

  override fun hasSegmentAt(address: String): Boolean {
    if (address.length != 64) return false
    return PopopxXftpTransferRuntime.deterministicLocator(address) != null
  }

  override fun registerDeterministicLocator(address: String, locator: String) {
    if (address.length != 64 || locator.isBlank()) return
    PopopxXftpTransferRuntime.registerDeterministicLocator(address, locator)
  }

  override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? =
    fetchSegmentInternal(peerId, sessionId, "", seq, address)

  override suspend fun fetchStageSegment(
    peerId: String,
    sessionId: String,
    speakerId: String,
    seq: Int,
    address: String,
  ): ByteArray? = fetchSegmentInternal(peerId, sessionId, speakerId, seq, address)

  @OptIn(ExperimentalCoroutinesApi::class)
  private suspend fun fetchSegmentInternal(
    peerId: String,
    sessionId: String,
    speakerId: String,
    seq: Int,
    address: String,
  ): ByteArray? {
    if (peerId.isBlank() || sessionId.isBlank() || seq < 0 || address.isBlank()) return null
    val self = localPeerId()
    if (self.isNotBlank() && peerId == self) return null
    val requestId = chat.popopx.common.live.popopxLiveNewId("p2p")
    val deferred = CompletableDeferred<ByteArray?>()
    synchronized(pendingLock) { pending[requestId] = PendingRequest(deferred) }
    val request = PopopxLiveP2PRequest(
      requestId = requestId,
      sessionId = sessionId,
      requesterPeerId = self,
      targetPeerId = peerId,
      speakerId = speakerId,
      seq = seq,
      address = address,
      sentAtMs = System.currentTimeMillis(),
    )
    val route = routeForPeer(sessionId, peerId)
    sendFrame(
      PopopxLiveTransportFrame(
        op = "p2p_req",
        sessionId = sessionId,
        payload = json.encodeToString(request),
        frameId = requestId,
        sentAtMs = request.sentAtMs,
      ),
      route.first,
      route.second,
    )
    val startedAtMs = System.currentTimeMillis()
    var result: ByteArray? = null
    try {
      var lastChunkCount = 0
      var windowMs = requestTimeoutMs
      while (result == null) {
        val elapsedMs = System.currentTimeMillis() - startedAtMs
        if (elapsedMs >= maxFetchTimeoutMs) break
        val waitMs = minOf(windowMs, maxFetchTimeoutMs - elapsedMs)
        try {
          result = withTimeoutOrNull(waitMs) { deferred.await() }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Throwable) {
          result = null
        }
        if (deferred.isCompleted) {
          result = deferred.getCompleted()
          break
        }
        val chunkCount = synchronized(pendingLock) { pending[requestId]?.chunks?.size ?: 0 }
        if (chunkCount <= lastChunkCount) break
        lastChunkCount = chunkCount
        windowMs = chunkProgressTimeoutMs
      }
    } finally {
      synchronized(pendingLock) { pending.remove(requestId) }
    }
    val elapsedMs = System.currentTimeMillis() - startedAtMs
    val speaker = speakerId.ifBlank { "main" }
    if (result == null) {
      chat.popopx.common.platform.Log.i(
        "POPOPX_LIVE",
        "p2p_fetch_miss session=$sessionId peer=$peerId speaker=$speaker seq=$seq elapsed_ms=$elapsedMs",
      )
    } else {
      chat.popopx.common.platform.Log.i(
        "POPOPX_LIVE",
        "p2p_fetch_ok session=$sessionId peer=$peerId speaker=$speaker seq=$seq bytes=${result.size} elapsed_ms=$elapsedMs",
      )
    }
    return result
  }

  suspend fun handlePeerFrame(frame: PopopxLiveTransportFrame): Boolean = when (frame.op) {
    "p2p_req" -> {
      handleRequest(frame)
      true
    }
    "p2p_resp" -> {
      handleResponse(frame)
      true
    }
    "chunk" -> {
      handleChunk(frame)
      true
    }
    else -> false
  }

  private suspend fun handleChunk(frame: PopopxLiveTransportFrame) {
    val chunk = runCatching {
      json.decodeFromString(PopopxLiveFrameChunk.serializer(), frame.payload)
    }.getOrNull() ?: return
    if (chunk.transferId.isBlank() || chunk.total <= 0 || chunk.total > MAX_CHUNKS_PER_FRAME) return
    if (chunk.index < 0 || chunk.index >= chunk.total) return
    if (chunk.data.isEmpty() || chunk.data.length > MAX_CHUNK_CHARS) return
    val now = System.currentTimeMillis()
    val assembled = synchronized(chunkLock) {
      val expired = chunkAssemblies.entries.filter { now - it.value.updatedAtMs > CHUNK_TTL_MS }
      expired.forEach { chunkAssemblies.remove(it.key) }
      val existing = chunkAssemblies[chunk.transferId]
      val assembly = if (existing != null) {
        if (existing.sessionId != frame.sessionId || existing.origin != frame.origin || existing.total != chunk.total) {
          return@synchronized null
        }
        existing
      } else {
        if (chunkAssemblies.size >= MAX_PENDING_CHUNK_TRANSFERS) return@synchronized null
        ChunkAssembly(frame.sessionId, frame.origin, chunk.total, now).also {
          chunkAssemblies[chunk.transferId] = it
        }
      }
      if (assembly.parts[chunk.index] == null) {
        if (assembly.totalChars + chunk.data.length > MAX_ASSEMBLED_CHARS) {
          chunkAssemblies.remove(chunk.transferId)
          return@synchronized null
        }
        assembly.parts[chunk.index] = chunk.data
        assembly.totalChars += chunk.data.length
      }
      assembly.updatedAtMs = now
      if (assembly.parts.any { it == null }) return@synchronized null
      chunkAssemblies.remove(chunk.transferId)
      buildString(assembly.totalChars) {
        for (index in 0 until assembly.total) append(assembly.parts[index])
      }
    } ?: return
    val decoded = PopopxLiveTransportWire.decodeFrame(assembled) ?: return
    if (decoded.sessionId != frame.sessionId) return
    if (decoded.op == "chunk") return
    if (handlePeerFrame(decoded)) return
    frameDispatcher(decoded)
  }

  private suspend fun handleRequest(frame: PopopxLiveTransportFrame) {
    val request = runCatching { json.decodeFromString(PopopxLiveP2PRequest.serializer(), frame.payload) }.getOrNull()
      ?: return
    if (request.sessionId != frame.sessionId || request.requestId.isBlank()) return
    if (request.seq < 0 || request.address.length != 64) return
    val self = localPeerId()
    if (request.targetPeerId.isNotBlank() && request.targetPeerId != self) return
    val requestSpeaker = request.speakerId.ifBlank { "main" }
    val receivedAt = System.currentTimeMillis()
    if (request.sentAtMs > 0L && receivedAt - request.sentAtMs > P2P_REQUEST_STALE_MS) {
      chat.popopx.common.platform.Log.i(
        "POPOPX_LIVE",
        "p2p_req_skipped session=${request.sessionId} speaker=$requestSpeaker seq=${request.seq} " +
          "reason=stale age_ms=${receivedAt - request.sentAtMs}",
      )
      return
    }
    val bytes = try {
      segmentSource(request.sessionId, request.speakerId, request.seq, request.address)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      null
    }
    val route = routeForPeer(request.sessionId, request.requesterPeerId)
    if (bytes == null || bytes.isEmpty()) {
      val responseKey = "${request.sessionId}|${request.requesterPeerId}|${request.speakerId}|${request.seq}|${request.address}"
      val now = System.currentTimeMillis()
      val admitted = synchronized(p2pResponseLock) {
        val lastDone = lastP2pResponseDoneAt[responseKey] ?: 0L
        if (now - lastDone < P2P_RESPONSE_COOLDOWN_MS) {
          false
        } else {
          lastP2pResponseDoneAt[responseKey] = now
          true
        }
      }
      if (!admitted) {
        chat.popopx.common.platform.Log.i(
          "POPOPX_LIVE",
          "p2p_req_skipped session=${request.sessionId} speaker=$requestSpeaker seq=${request.seq} reason=cooldown",
        )
        return
      }
      chat.popopx.common.platform.Log.i(
        "POPOPX_LIVE",
        "p2p_req_answered session=${request.sessionId} speaker=$requestSpeaker seq=${request.seq} result=missing",
      )
      sendResponse(
        PopopxLiveP2PResponse(
          requestId = request.requestId,
          sessionId = request.sessionId,
          responderPeerId = self,
          targetPeerId = request.requesterPeerId,
          speakerId = request.speakerId,
          seq = request.seq,
          address = request.address,
          error = "missing",
        ),
        route,
      )
      return
    }
    val size = chunkBytes.coerceAtLeast(1024)
    val total = (bytes.size + size - 1) / size
    if (total <= 0 || total > 4096 || bytes.size > MAX_SMP_RESPONSE_BYTES) {
      chat.popopx.common.platform.Log.i(
        "POPOPX_LIVE",
        "p2p_req_answered session=${request.sessionId} speaker=$requestSpeaker seq=${request.seq} " +
          "result=too_large bytes=${bytes.size} limit=$MAX_SMP_RESPONSE_BYTES",
      )
      sendResponse(
        PopopxLiveP2PResponse(
          requestId = request.requestId,
          sessionId = request.sessionId,
          responderPeerId = self,
          targetPeerId = request.requesterPeerId,
          speakerId = request.speakerId,
          seq = request.seq,
          address = request.address,
          error = "too large",
        ),
        route,
      )
      return
    }
    val responseKey = "${request.sessionId}|${request.requesterPeerId}|${request.speakerId}|${request.seq}|${request.address}"
    val now = System.currentTimeMillis()
    val admitted = synchronized(p2pResponseLock) {
      val lastDone = lastP2pResponseDoneAt[responseKey] ?: 0L
      when {
        responseKey in inFlightP2pResponseKeys -> false
        now - lastDone < P2P_RESPONSE_COOLDOWN_MS -> false
        activeP2pResponses >= MAX_CONCURRENT_P2P_RESPONSES -> false
        else -> {
          activeP2pResponses += 1
          inFlightP2pResponseKeys.add(responseKey)
          true
        }
      }
    }
    if (!admitted) {
      chat.popopx.common.platform.Log.i(
        "POPOPX_LIVE",
        "p2p_req_skipped session=${request.sessionId} speaker=$requestSpeaker seq=${request.seq} reason=busy",
      )
      return
    }
    chat.popopx.common.platform.Log.i(
      "POPOPX_LIVE",
      "p2p_req_answered session=${request.sessionId} speaker=$requestSpeaker seq=${request.seq} result=hit chunks=$total bytes=${bytes.size}",
    )
    val responseRoute = route
    val responseKind = responseRoute?.first.orEmpty()
    val responseId = responseRoute?.second.orEmpty()
    scope.launch {
      try {
        if (batchP2pResponses) {
          val frames = (0 until total).map { index ->
            val start = index * size
            val end = minOf(bytes.size, start + size)
            val chunk = bytes.copyOfRange(start, end)
            normalizeOutgoing(
              PopopxLiveTransportFrame(
                op = "p2p_resp",
                sessionId = request.sessionId,
                payload = json.encodeToString(
                  PopopxLiveP2PResponse.serializer(),
                  PopopxLiveP2PResponse(
                    requestId = request.requestId,
                    sessionId = request.sessionId,
                    responderPeerId = self,
                    targetPeerId = request.requesterPeerId,
                    speakerId = request.speakerId,
                    seq = request.seq,
                    address = request.address,
                    chunkIndex = index,
                    totalChunks = total,
                    data = base64UrlEncode(chunk),
                  ),
                ),
                frameId = "${request.requestId}.$index",
                sentAtMs = System.currentTimeMillis(),
              ),
            )
          }
          for (group in packFrameBatches(frames)) {
            val text = if (group.size == 1) {
              PopopxLiveTransportWire.encodeFrame(group.single())
            } else {
              PopopxLiveTransportWire.encodeFrameBatch(group)
            }
            val batchSent = if (text.length <= MAX_INLINE_FRAME_CHARS) {
              try {
                sender(text, responseKind, responseId, 2)
              } catch (e: CancellationException) {
                throw e
              } catch (_: Throwable) {
                false
              }
            } else {
              false
            }
            if (batchSent) {
              chat.popopx.common.platform.Log.i(
                "POPOPX_LIVE",
                "live_frame_batch_sent op=p2p_resp session=${request.sessionId} frames=${group.size} bytes=${text.length}",
              )
              for (outgoing in group) {
                chat.popopx.common.platform.Log.i(
                  "POPOPX_LIVE",
                  "live_frame_sent op=p2p_resp session=${request.sessionId} bytes=${text.length} frame=${outgoing.frameId}",
                )
              }
            } else {
              for (outgoing in group) {
                sendFrameNow(outgoing, responseKind, responseId, registerRoute = false)
              }
            }
          }
        } else {
          kotlinx.coroutines.coroutineScope {
            for (index in 0 until total) {
              launch {
                val start = index * size
                val end = minOf(bytes.size, start + size)
                val chunk = bytes.copyOfRange(start, end)
                sendFrameNow(
                  PopopxLiveTransportFrame(
                    op = "p2p_resp",
                    sessionId = request.sessionId,
                    payload = json.encodeToString(
                      PopopxLiveP2PResponse.serializer(),
                      PopopxLiveP2PResponse(
                        requestId = request.requestId,
                        sessionId = request.sessionId,
                        responderPeerId = self,
                        targetPeerId = request.requesterPeerId,
                        speakerId = request.speakerId,
                        seq = request.seq,
                        address = request.address,
                        chunkIndex = index,
                        totalChunks = total,
                        data = base64UrlEncode(chunk),
                      ),
                    ),
                    frameId = "${request.requestId}.$index",
                    sentAtMs = System.currentTimeMillis(),
                  ),
                  responseKind,
                  responseId,
                  registerRoute = false,
                )
              }
            }
          }
        }
      } finally {
        synchronized(p2pResponseLock) {
          activeP2pResponses = (activeP2pResponses - 1).coerceAtLeast(0)
          inFlightP2pResponseKeys.remove(responseKey)
          val doneAt = System.currentTimeMillis()
          lastP2pResponseDoneAt[responseKey] = doneAt
          if (lastP2pResponseDoneAt.size > P2P_RESPONSE_CACHE_LIMIT) {
            val cutoff = doneAt - P2P_RESPONSE_COOLDOWN_MS * 4
            lastP2pResponseDoneAt.entries.removeAll { it.value < cutoff }
          }
        }
      }
    }
  }

  private fun sendResponse(response: PopopxLiveP2PResponse, route: Pair<String, String>?) {
    sendFrame(
      PopopxLiveTransportFrame(
        op = "p2p_resp",
        sessionId = response.sessionId,
        payload = json.encodeToString(response),
        frameId = "${response.requestId}.${response.chunkIndex}",
        sentAtMs = System.currentTimeMillis(),
      ),
      route?.first.orEmpty(),
      route?.second.orEmpty(),
    )
  }

  private fun handleResponse(frame: PopopxLiveTransportFrame) {
    val response = runCatching { json.decodeFromString(PopopxLiveP2PResponse.serializer(), frame.payload) }.getOrNull()
      ?: return
    if (response.sessionId != frame.sessionId || response.requestId.isBlank()) return
    val self = localPeerId()
    if (response.targetPeerId.isNotBlank() && self.isNotBlank() && response.targetPeerId != self) return
    val request = synchronized(pendingLock) { pending[response.requestId] } ?: return
    if (response.error.isNotBlank()) {
      synchronized(pendingLock) { pending.remove(response.requestId) }
      request.deferred.complete(null)
      return
    }
    if (response.totalChunks <= 0 || response.totalChunks > 4096) return
    if (response.chunkIndex < 0 || response.chunkIndex >= response.totalChunks) return
    val chunk = base64UrlDecode(response.data) ?: return
    val assembled: ByteArray? = synchronized(pendingLock) {
      request.totalChunks = response.totalChunks
      request.chunks[response.chunkIndex] = chunk
      if (request.chunks.size == request.totalChunks) {
        var size = 0
        for (i in 0 until request.totalChunks) size += request.chunks[i]?.size ?: return@synchronized null
        val out = ByteArray(size)
        var offset = 0
        for (i in 0 until request.totalChunks) {
          val part = request.chunks[i] ?: return@synchronized null
          part.copyInto(out, offset)
          offset += part.size
        }
        pending.remove(response.requestId)
        out
      } else null
    }
    if (assembled != null) request.deferred.complete(assembled)
  }

  private fun packFrameBatches(frames: List<PopopxLiveTransportFrame>): List<List<PopopxLiveTransportFrame>> {
    val batches = ArrayList<List<PopopxLiveTransportFrame>>()
    var current = ArrayList<PopopxLiveTransportFrame>()
    for (frame in frames) {
      if (current.isEmpty()) {
        current.add(frame)
        continue
      }
      val candidate = ArrayList<PopopxLiveTransportFrame>(current.size + 1).apply {
        addAll(current)
        add(frame)
      }
      if (PopopxLiveTransportWire.encodeFrameBatch(candidate).length <= MAX_INLINE_FRAME_CHARS) {
        current = candidate
      } else {
        batches.add(current)
        current = ArrayList<PopopxLiveTransportFrame>().apply { add(frame) }
      }
    }
    if (current.isNotEmpty()) batches.add(current)
    return batches
  }

  companion object {
    // Encoded frames stay inline in one group message; keep the JSON body under the Haskell PQ limit (13,380 bytes).
    internal const val MAX_INLINE_FRAME_CHARS = 12_000
    internal const val CHUNK_CHARS = 2_400
    private const val MAX_CHUNK_CHARS = 2_600
    private const val MAX_CHUNKS_PER_FRAME = 64
    private const val MAX_PENDING_CHUNK_TRANSFERS = 16
    private const val MAX_ASSEMBLED_CHARS = 200_000
    private const val CHUNK_TTL_MS = 30_000L
    private const val P2P_RESPONSE_COOLDOWN_MS = 4_000L
    internal const val P2P_REQUEST_STALE_MS = 15_000L
    private const val P2P_RESPONSE_CACHE_LIMIT = 64
    private const val MAX_CONCURRENT_P2P_RESPONSES = 3
    internal const val MAX_SMP_RESPONSE_BYTES = PopopxLiveP2PFetch.MAX_SMP_RESPONSE_BYTES.toInt()
  }
}
