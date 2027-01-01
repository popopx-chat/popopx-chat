package chat.popopx.common.live

/** Latest-value conflation and freshness ordering for state/heartbeat frames. */
object PopopxLiveFrameOrdering {
  const val OP_LIVE_SYNC_REQ = "LIVE_SYNC_REQ"
  const val OP_LIVE_SYNC_RESP = "LIVE_SYNC_RESP"

  private val STATE_OR_HEARTBEAT_OPS = setOf("state", "heartbeat")

  fun isStateOrHeartbeat(op: String): Boolean = op in STATE_OR_HEARTBEAT_OPS

  fun isConflatable(op: String): Boolean = isStateOrHeartbeat(op) || op == "hint"

  fun isVersioned(frame: PopopxLiveTransportFrame): Boolean =
    frame.seq > 0L || frame.timestampMs > 0L || frame.sentAtMs > 0L

  fun timestampOf(frame: PopopxLiveTransportFrame): Long =
    if (frame.timestampMs > 0L) frame.timestampMs else frame.sentAtMs

  /**
   * Freshness comparison for two state/heartbeat frames of the same session.
   * Returns >0 when [a] is newer than [b], <0 when older, and 0 for a versioned duplicate.
   * Two completely unversioned frames are ordered by arrival: the later frame is newer.
   */
  fun compareFreshness(a: PopopxLiveTransportFrame, b: PopopxLiveTransportFrame): Int {
    val aSeq = a.seq
    val bSeq = b.seq
    val aTs = timestampOf(a)
    val bTs = timestampOf(b)
    if (aSeq > 0L && bSeq > 0L) {
      if (aSeq != bSeq) return aSeq.compareTo(bSeq)
      if (aTs != bTs) return aTs.compareTo(bTs)
      return 0
    }
    if (aSeq > 0L && bSeq <= 0L) {
      if (aTs > 0L && bTs > 0L && aTs < bTs) return -1
      return 1
    }
    if (aSeq <= 0L && bSeq > 0L) {
      if (aTs > 0L && bTs > 0L && aTs > bTs) return 1
      return -1
    }
    if (aTs > 0L && bTs > 0L) {
      if (aTs != bTs) return aTs.compareTo(bTs)
      return 1
    }
    if (aTs > 0L) return 1
    if (bTs > 0L) return -1
    return 1
  }

  /** Whether an inbound state/heartbeat frame is newer than the last applied seq/timestamp for this room. */
  fun shouldAcceptState(lastSeq: Long, lastTimestampMs: Long, frame: PopopxLiveTransportFrame): Boolean {
    if (lastSeq <= 0L && lastTimestampMs <= 0L) return true
    val frameSeq = frame.seq
    val frameTs = timestampOf(frame)
    if (frameSeq > 0L && lastSeq > 0L) {
      if (frameSeq != lastSeq) return frameSeq > lastSeq
      return frameTs > lastTimestampMs
    }
    if (frameSeq > 0L && lastSeq <= 0L) {
      if (frameTs > 0L && lastTimestampMs > 0L && frameTs < lastTimestampMs) return false
      return true
    }
    if (frameSeq <= 0L && lastSeq > 0L) {
      return frameTs > 0L && frameTs > lastTimestampMs
    }
    if (lastTimestampMs <= 0L) return true
    if (frameTs <= 0L) return false
    return frameTs > lastTimestampMs
  }

  /**
   * Latest-value conflation for an inbound frame batch: for each session only the newest
   * state/heartbeat frame survives, older queued ones are dropped. Other ops are untouched.
   */
  fun coalesceInbound(
    frames: List<PopopxLiveTransportFrame>,
    onDropped: (dropped: PopopxLiveTransportFrame, kept: PopopxLiveTransportFrame) -> Unit = { _, _ -> },
  ): List<PopopxLiveTransportFrame> {
    if (frames.size <= 1) return frames
    val droppedIndexes = HashSet<Int>()
    val bestBySession = HashMap<String, Pair<Int, PopopxLiveTransportFrame>>()
    for ((index, frame) in frames.withIndex()) {
      if (!isStateOrHeartbeat(frame.op)) continue
      val existing = bestBySession[frame.sessionId]
      if (existing == null) {
        bestBySession[frame.sessionId] = index to frame
        continue
      }
      val comparison = compareFreshness(frame, existing.second)
      if (comparison > 0) {
        droppedIndexes.add(existing.first)
        onDropped(existing.second, frame)
        bestBySession[frame.sessionId] = index to frame
      } else {
        droppedIndexes.add(index)
        onDropped(frame, existing.second)
      }
    }
    if (droppedIndexes.isEmpty()) return frames
    return frames.filterIndexed { index, _ -> index !in droppedIndexes }
  }
}

/** Send scheduler priorities: live control signaling preempts bulk/content lanes. */
enum class PopopxLiveSendPriority(val wire: String) {
  HIGH("HIGH"),
  NORMAL("NORMAL"),
}

object PopopxLiveSendPriorityPolicy {
  const val CONTROL_CHANNEL_PREFIX = "chat.popopx.live."
  const val CONTROL_LANE = "chat.popopx.live.control"
  const val BULK_LANE = "chat.popopx.live.bulk"
  const val STATE_LANE = "chat.popopx.live.state"

  private val HIGH_OPS = setOf(
    "announce",
    "join",
    "sync",
    "leave",
    "peer",
    "config",
    "end",
    "cue",
    "stage",
    "p2p_req",
    "p2p_resp",
    PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ,
    PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP,
  )

  fun priorityFor(op: String): PopopxLiveSendPriority =
    if (op in HIGH_OPS) PopopxLiveSendPriority.HIGH else PopopxLiveSendPriority.NORMAL

  fun laneFor(op: String): String = when {
    PopopxLiveFrameOrdering.isConflatable(op) -> STATE_LANE
    priorityFor(op) == PopopxLiveSendPriority.HIGH -> CONTROL_LANE
    else -> BULK_LANE
  }
}

/** Pure backpressure guard for the GPU beauty encoder input surface. */
object PopopxLiveBeautyBackpressurePolicy {
  const val MIN_ENCODE_INTERVAL_NS = 16_000_000L

  /**
   * Skip encoding this frame (preview still renders) when the previous encoded frame has not
   * been released yet and either frames arrive faster than 16 ms or the pending frame is stalled
   * past the 16 ms budget.
   */
  fun shouldSkipEncode(
    previousEncodeUnreleased: Boolean,
    frameIntervalNs: Long,
    pendingAgeNs: Long = 0L,
    pendingFrames: Int = 1,
    swapStalled: Boolean = false,
  ): Boolean {
    if (!previousEncodeUnreleased) return false
    if (frameIntervalNs in 1 until MIN_ENCODE_INTERVAL_NS) return true
    if (swapStalled) return true
    return pendingFrames >= 3 && pendingAgeNs >= MIN_ENCODE_INTERVAL_NS
  }
}

/** Playback/prefetch cursor policy for per-speaker stage tracks anchored to the host-reported latest sequence. */
object PopopxLiveStagePlaybackPolicy {
  const val PREFETCH_AHEAD = 3
  const val LOOKBACK = 12
  const val MAX_IN_FLIGHT = 3
  const val JUMP_THRESHOLD = PopopxLiveSegmentClock.RECONNECT_JUMP_THRESHOLD

  fun needsJump(previous: Int, latest: Int): Boolean =
    previous < 0 || latest - previous > JUMP_THRESHOLD

  /**
   * Picks the next sequence to render. Fresh/reconnected viewers align directly to the newest ready sequence,
   * while steady playback stays sequential and only skips ahead when the immediate successor is missing.
   */
  fun choosePlaybackTarget(
    previous: Int,
    latest: Int,
    cached: (Int) -> Boolean,
    locatorReady: (Int) -> Boolean,
  ): Int? {
    if (latest < 0 || previous >= latest) return null
    val next = previous + 1
    val floor = maxOf(next, latest - LOOKBACK + 1, 0)
    if (floor > latest) return null
    if (needsJump(previous, latest)) {
      for (seq in latest downTo floor) {
        if (cached(seq) || locatorReady(seq)) return seq
      }
      return null
    }
    if (cached(next) || locatorReady(next)) return next
    for (seq in latest downTo next + 1) {
      if (cached(seq) || locatorReady(seq)) return seq
    }
    return null
  }

  /**
   * Returns up to [capacity] missing sequences worth prefetching. Reconnect/first-start bursts prioritize newest
   * sequences first; steady playback prefetches ascending from the next sequence so downloads overlap.
   */
  fun prefetchCandidates(
    previous: Int,
    latest: Int,
    jump: Boolean,
    cached: (Int) -> Boolean,
    locatorReady: (Int) -> Boolean,
    inFlight: Set<Int>,
    capacity: Int,
  ): List<Int> {
    if (latest < 0 || capacity <= 0) return emptyList()
    val start = maxOf(previous + 1, latest - LOOKBACK + 1, 0)
    if (start > latest) return emptyList()
    val range = if (jump) (latest downTo start) else (start..latest)
    val out = ArrayList<Int>(capacity)
    for (seq in range) {
      if (out.size >= capacity) break
      if (seq in inFlight || cached(seq) || !locatorReady(seq)) continue
      out.add(seq)
    }
    return out
  }
}

/** Pure software-decode detection and IDR fast-forward policy. */
object PopopxLiveSoftwareDecodePolicy {
  const val DECODE_LATENCY_THRESHOLD_MS = 150L
  const val IDR_LAG_THRESHOLD_MS = 1_800L
  const val IDR_E2E_LAG_THRESHOLD_MS = 3_000L
  const val IDR_BACKLOG_PACKETS = 72
  private const val EMA_ALPHA = 0.25

  fun isSoftwareDecodeEnvironment(
    hardwareAccelerated: Boolean,
    qemu: Boolean,
    goldfish: Boolean,
  ): Boolean = !hardwareAccelerated || qemu || goldfish

  fun nextLatencyEmaMs(previousMs: Long, sampleMs: Long, hasPrevious: Boolean = previousMs > 0L): Long {
    if (sampleMs < 0L) return previousMs
    if (!hasPrevious) return sampleMs
    return (previousMs + ((sampleMs - previousMs) * EMA_ALPHA).toLong()).coerceAtLeast(0L)
  }

  fun isConstrained(softwareDecode: Boolean, decodeLatencyMs: Long): Boolean =
    softwareDecode || decodeLatencyMs > DECODE_LATENCY_THRESHOLD_MS

  fun shouldFastForwardToIdr(
    softwareDecode: Boolean,
    decodeLatencyMs: Long,
    lagMs: Long,
    queuedVideoPackets: Int,
    e2eLagMs: Long = 0L,
  ): Boolean {
    if (!isConstrained(softwareDecode, decodeLatencyMs)) return false
    return lagMs >= IDR_LAG_THRESHOLD_MS ||
      queuedVideoPackets >= IDR_BACKLOG_PACKETS ||
      e2eLagMs >= IDR_E2E_LAG_THRESHOLD_MS
  }
}

/**
 * Bounded origin -> chat route table learned from inbound carrier rows. Direct live frames carry
 * target ids derived from the peer's install tag, so a suffix lookup resolves them to the same
 * direct chat without broadcasting to every contact.
 */
object PopopxLivePeerRoutes {
  private const val MAX_ROUTES = 256
  private const val ORIGIN_PREFIX = "device."

  private val lock = Any()
  private val routes = LinkedHashMap<String, String>()

  fun noteOrigin(origin: String, chatId: String) {
    val key = normalizeOrigin(origin)
    val chat = chatId.trim()
    if (key.isBlank() || chat.isBlank()) return
    synchronized(lock) {
      routes.remove(key)
      routes[key] = chat
      while (routes.size > MAX_ROUTES) {
        val oldest = routes.keys.firstOrNull() ?: break
        routes.remove(oldest)
      }
    }
  }

  fun chatForTarget(targetId: String): String? {
    val target = targetId.trim()
    if (target.isBlank()) return null
    val exact = if (target.startsWith(ORIGIN_PREFIX)) target else null
    val tag = tagOfTarget(target)
    val byTag = tag.takeIf { it.isNotBlank() }?.let { "$ORIGIN_PREFIX$it" }
    synchronized(lock) {
      if (exact != null) {
        routes[exact]?.let { return it }
      }
      if (byTag != null) {
        routes[byTag]?.let { return it }
      }
      return routes[target]
    }
  }

  fun size(): Int = synchronized(lock) { routes.size }

  fun clearForTest() {
    synchronized(lock) { routes.clear() }
  }

  private fun normalizeOrigin(origin: String): String {
    val trimmed = origin.trim()
    if (trimmed.isBlank()) return ""
    return if (trimmed.startsWith(ORIGIN_PREFIX)) trimmed else "$ORIGIN_PREFIX$trimmed"
  }

  private fun tagOfTarget(targetId: String): String {
    val trimmed = targetId.trim().trimStart('@')
    if (trimmed.startsWith(ORIGIN_PREFIX)) return trimmed.removePrefix(ORIGIN_PREFIX)
    return trimmed.substringAfterLast('.', missingDelimiterValue = "")
  }
}


/** Bounded concurrent upload window with latest-wins pending queue so a slow upload cannot head-of-line block newer slices. */
class PopopxLiveUploadWindow(
  val maxActive: Int = 3,
  val maxPending: Int = 6,
) {
  data class Task(val key: String, val lane: String, val seq: Int, val enqueuedAtMs: Long)

  private val active = LinkedHashMap<String, Task>()
  private val pending = ArrayList<Task>()
  private val dropped = ArrayList<String>()

  fun activeCount(): Int = active.size
  fun pendingCount(): Int = pending.size
  fun activeKeys(): Set<String> = active.keys.toSet()
  fun pendingTasks(): List<Task> = pending.toList()
  fun drainDropped(): List<String> {
    val copy = dropped.toList()
    dropped.clear()
    return copy
  }

  /** Adds a task and returns tasks that should start now (including tasks promoted on drop). */
  fun offer(task: Task): List<Task> {
    val existingActive = active[task.key]
    if (existingActive != null) return emptyList()
    if (active.size < maxActive) {
      active[task.key] = task
      return listOf(task)
    }
    // A newer slice on the same lane supersedes any queued older slice: newest first.
    val iter = pending.iterator()
    while (iter.hasNext()) {
      val queued = iter.next()
      if (queued.key == task.key || (queued.lane == task.lane && queued.seq < task.seq)) {
        iter.remove()
        dropped.add(queued.key)
      }
    }
    pending.add(task)
    while (pending.size > maxPending) {
      var oldestIndex = 0
      for (i in 1 until pending.size) {
        val a = pending[i]
        val b = pending[oldestIndex]
        if (a.seq < b.seq || (a.seq == b.seq && a.enqueuedAtMs < b.enqueuedAtMs)) oldestIndex = i
      }
      val removed = pending.removeAt(oldestIndex)
      dropped.add(removed.key)
    }
    return emptyList()
  }

  /** Marks active task complete and promotes the newest queued tasks into free slots. */
  fun finish(key: String): List<Task> {
    active.remove(key)
    val started = ArrayList<Task>()
    while (active.size < maxActive && pending.isNotEmpty()) {
      var newestIndex = 0
      for (i in 1 until pending.size) {
        val a = pending[i]
        val b = pending[newestIndex]
        if (a.seq > b.seq || (a.seq == b.seq && a.enqueuedAtMs > b.enqueuedAtMs)) newestIndex = i
      }
      val promoted = pending.removeAt(newestIndex)
      active[promoted.key] = promoted
      started.add(promoted)
    }
    return started
  }

  /** Removes every active or pending task belonging to a session key prefix (session id followed by `|`). */
  fun removeSession(sessionId: String): List<String> {
    val prefix = "$sessionId|"
    val removed = ArrayList<String>()
    val iter = pending.iterator()
    while (iter.hasNext()) {
      val t = iter.next()
      if (t.key.startsWith(prefix)) {
        iter.remove()
        removed.add(t.key)
      }
    }
    active.entries.removeIf { entry ->
      if (entry.key.startsWith(prefix)) {
        removed.add(entry.key)
        true
      } else false
    }
    return removed
  }

  fun removeLane(lane: String): List<String> {
    val removed = ArrayList<String>()
    val iter = pending.iterator()
    while (iter.hasNext()) {
      val t = iter.next()
      if (t.lane == lane) {
        iter.remove()
        removed.add(t.key)
      }
    }
    active.entries.removeIf { entry ->
      if (entry.value.lane == lane) {
        removed.add(entry.key)
        true
      } else false
    }
    return removed
  }

  fun clear(): List<String> {
    val all = active.keys.toList() + pending.map { it.key }
    active.clear()
    pending.clear()
    return all
  }
}

/** Group/channel sync responses are shared by every waiting viewer; direct rooms keep strict request/viewer matching. */
object PopopxLiveSyncAcceptance {
  enum class Decision { ACCEPT, IGNORE_STALE_GROUP, REJECT_NO_VIEWER, REJECT_VIEWER, REJECT_SESSION, REJECT_UNSOLICITED, REJECT_EXPIRED }

  fun decide(
    groupScoped: Boolean,
    responseViewerId: String,
    localViewerId: String,
    sessionMatches: Boolean,
    fileIndex: Int,
    localFileIndex: Int,
    requestPending: Boolean,
    requestAgeMs: Long,
    requestTtlMs: Long,
  ): Decision {
    if (!sessionMatches) return Decision.REJECT_SESSION
    if (groupScoped) {
      // Shared pointer: viewer id/request/TTL correlation is intentionally ignored. Only a newer file index may move us.
      return if (fileIndex <= localFileIndex) Decision.IGNORE_STALE_GROUP else Decision.ACCEPT
    }
    if (localViewerId.isBlank()) return Decision.REJECT_NO_VIEWER
    if (responseViewerId.isBlank() || responseViewerId != localViewerId) return Decision.REJECT_VIEWER
    if (!requestPending) return Decision.REJECT_UNSOLICITED
    if (requestAgeMs > requestTtlMs) return Decision.REJECT_EXPIRED
    return Decision.ACCEPT
  }
}

/**
 * Last-Frame Hold state for one stage seat. A missing or delayed next slice never clears the last rendered frame;
 * only a newer non-empty slice replaces it.
 */
class PopopxLiveSeatFrameHold {
  private val frames = LinkedHashMap<String, Pair<Int, ByteArray>>()

  fun update(seatId: String, seq: Int, frame: ByteArray?): Pair<Int, ByteArray>? {
    if (frame == null || frame.isEmpty()) return frames[seatId]
    val current = frames[seatId]
    if (current == null || seq > current.first) {
      frames[seatId] = seq to frame
    }
    return frames[seatId]
  }

  fun frame(seatId: String): Pair<Int, ByteArray>? = frames[seatId]

  fun retainSeats(activeSeatIds: Set<String>) {
    frames.keys.removeIf { it !in activeSeatIds }
  }

  fun clear() = frames.clear()
  fun size(): Int = frames.size
}

/**
 * Guards a viewer sheet against stale ended snapshots. A sheet only closes after seeing this same mount's
 * room active and then ending, or when it observes an ended room created after it mounted. A leftover ended
 * snapshot from an earlier session can never close a newly entered room.
 */
class PopopxLiveViewerExitGuard(private val sessionId: String, private val mountedAtMs: Long) {
  private var observedActive = false

  fun observe(roomSessionId: String, active: Boolean, endedAtMs: Long?, roomCreatedAtMs: Long): Boolean {
    if (roomSessionId != sessionId) return false
    if (active) {
      observedActive = true
      return false
    }
    if (endedAtMs == null) return false
    if (observedActive) return true
    return roomCreatedAtMs >= mountedAtMs
  }

  fun observedActive(): Boolean = observedActive
}
