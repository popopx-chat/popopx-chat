package chat.popopx.app.live

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.live.PopopxDeterministicLocatorSink
import chat.popopx.common.live.PopopxDeterministicSegmentTransport
import chat.popopx.common.live.PopopxLiveBeautyBackpressurePolicy
import chat.popopx.common.live.PopopxLiveFrameOrdering
import chat.popopx.common.live.PopopxLivePeerRoutes
import chat.popopx.common.live.PopopxLivePresenceFrame
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveSegmentCrypto
import chat.popopx.common.live.PopopxLiveSendPriority
import chat.popopx.common.live.PopopxLiveSendPriorityPolicy
import chat.popopx.common.live.PopopxLiveSessionConfig
import chat.popopx.common.live.PopopxLiveSoftwareDecodePolicy
import chat.popopx.common.live.PopopxLiveStagePlaybackPolicy
import chat.popopx.common.live.MultiStageController
import chat.popopx.common.live.PopopxStageMode
import chat.popopx.common.live.PopopxLiveSyncResponse
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import chat.popopx.common.transport.PopopxLivePlatformTransportCore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxLiveFlowControlFeatureTest {
  private class SegmentNetwork {
    val objects = ConcurrentHashMap<String, ByteArray>()
    val uploadAddresses = Collections.synchronizedList(mutableListOf<String>())
  }

  private class DeterministicFakeTransport(
    val network: SegmentNetwork,
  ) : PopopxLiveTransport, PopopxDeterministicSegmentTransport, PopopxDeterministicLocatorSink {
    val frames = CopyOnWriteArrayList<PopopxLiveTransportFrame>()
    val locators = ConcurrentHashMap<String, String>()

    override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
      frames.add(frame)
    }

    override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? = null

    override suspend fun downloadSegment(locator: String): ByteArray? = null

    override suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String? {
      network.objects[address] = ciphertext.copyOf()
      network.uploadAddresses.add(address)
      val locator = "xfp-locator-$address"
      locators[address] = locator
      return locator
    }

    override suspend fun downloadSegmentAt(address: String): ByteArray? = network.objects[address]?.copyOf()

    override fun hasSegmentAt(address: String): Boolean = locators.containsKey(address)

    override fun registerDeterministicLocator(address: String, locator: String) {
      if (address.length == 64 && locator.isNotBlank()) locators[address] = locator
    }
  }

  private fun config(sessionId: String) = PopopxLiveSessionConfig(
    sessionId = sessionId,
    title = "Flow control live",
    hostId = "host-flow",
    hostName = "Host",
    qualityPreset = PopopxQualityPreset.default.wireValue,
  )

  private fun frame(
    op: String,
    sessionId: String,
    seq: Long = 0L,
    timestampMs: Long = 0L,
    sentAtMs: Long = 0L,
    payload: String = "",
  ) = PopopxLiveTransportFrame(
    op = op,
    sessionId = sessionId,
    payload = payload,
    frameId = "$op.$sessionId.$seq.$timestampMs",
    sentAtMs = sentAtMs,
    seq = seq,
    timestampMs = timestampMs,
  )

  private suspend fun awaitUpload(network: SegmentNetwork, address: String): ByteArray {
    withTimeout(5_000L) {
      while (network.uploadAddresses.none { it == address }) delay(5L)
    }
    return assertNotNull(network.objects[address])
  }

  private suspend fun awaitHints(transport: DeterministicFakeTransport, count: Int) {
    withTimeout(5_000L) {
      while (transport.frames.count { it.op == "hint" } < count) delay(5L)
    }
  }

  @Test
  fun frameOrderingCoalescesStatesAndRejectsStaleVersions() {
    val stateNew = frame("state", "s1", seq = 12L, timestampMs = 1_200L, payload = "new")
    val chat = frame("chat", "s1", payload = "hello")
    val stateOld = frame("state", "s1", seq = 10L, timestampMs = 1_000L, payload = "old")
    val stateDuplicate = frame("state", "s1", seq = 10L, timestampMs = 1_000L, payload = "dup")
    val syncReq = frame(
      PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ,
      "s1",
      seq = 13L,
      timestampMs = 1_300L,
      payload = "sync",
    )
    val otherSession = frame("state", "s2", seq = 1L, timestampMs = 300L, payload = "other")
    val dropped = mutableListOf<Pair<PopopxLiveTransportFrame, PopopxLiveTransportFrame>>()
    val coalesced = PopopxLiveFrameOrdering.coalesceInbound(
      listOf(stateNew, chat, stateOld, stateDuplicate, syncReq, otherSession),
    ) { old, kept -> dropped.add(old to kept) }
    assertEquals(listOf(stateNew, chat, syncReq, otherSession), coalesced)
    assertEquals(2, dropped.size)
    assertTrue(dropped.all { it.second == stateNew })
    assertEquals(setOf("old", "dup"), dropped.map { it.first.payload }.toSet())

    val unversionedFirst = frame("state", "s3")
    val unversionedSecond = frame("state", "s3")
    val unversionedKept = PopopxLiveFrameOrdering.coalesceInbound(listOf(unversionedFirst, unversionedSecond))
    assertEquals(listOf(unversionedSecond), unversionedKept)
    assertTrue(PopopxLiveFrameOrdering.compareFreshness(stateNew, stateOld) > 0)
    assertTrue(PopopxLiveFrameOrdering.compareFreshness(stateOld, stateNew) < 0)
    assertEquals(0, PopopxLiveFrameOrdering.compareFreshness(stateNew, stateNew))

    assertTrue(PopopxLiveFrameOrdering.shouldAcceptState(0L, 0L, stateOld))
    assertTrue(PopopxLiveFrameOrdering.shouldAcceptState(10L, 1_000L, stateNew))
    assertFalse(PopopxLiveFrameOrdering.shouldAcceptState(12L, 1_200L, stateOld))
    assertFalse(PopopxLiveFrameOrdering.shouldAcceptState(12L, 1_200L, stateNew))
    assertTrue(
      PopopxLiveFrameOrdering.shouldAcceptState(
        12L,
        1_200L,
        frame("state", "s1", seq = 12L, timestampMs = 1_201L),
      ),
    )
    assertTrue(
      PopopxLiveFrameOrdering.shouldAcceptState(
        12L,
        1_200L,
        frame("state", "s1", seq = 0L, timestampMs = 1_300L),
      ),
    )
    assertFalse(
      PopopxLiveFrameOrdering.shouldAcceptState(
        12L,
        1_200L,
        frame("state", "s1", seq = 0L, timestampMs = 1_100L),
      ),
    )
  }

  @Test
  fun sendPriorityPolicyMarksLiveControlHighAndSeparatesLanes() {
    val highOps = listOf(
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
    for (op in highOps) {
      assertEquals(PopopxLiveSendPriority.HIGH, PopopxLiveSendPriorityPolicy.priorityFor(op), op)
      assertEquals(PopopxLiveSendPriorityPolicy.CONTROL_LANE, PopopxLiveSendPriorityPolicy.laneFor(op), op)
    }
    for (op in listOf("state", "heartbeat", "hint", "chat", "like", "tip", "chunk", "index")) {
      assertEquals(PopopxLiveSendPriority.NORMAL, PopopxLiveSendPriorityPolicy.priorityFor(op), op)
    }
    assertEquals(PopopxLiveSendPriorityPolicy.STATE_LANE, PopopxLiveSendPriorityPolicy.laneFor("state"))
    assertEquals(PopopxLiveSendPriorityPolicy.STATE_LANE, PopopxLiveSendPriorityPolicy.laneFor("heartbeat"))
    assertEquals(PopopxLiveSendPriorityPolicy.STATE_LANE, PopopxLiveSendPriorityPolicy.laneFor("hint"))
    assertEquals(PopopxLiveSendPriorityPolicy.BULK_LANE, PopopxLiveSendPriorityPolicy.laneFor("chat"))
    assertEquals(PopopxLiveSendPriorityPolicy.BULK_LANE, PopopxLiveSendPriorityPolicy.laneFor("chunk"))
    assertEquals(PopopxLiveSendPriorityPolicy.BULK_LANE, PopopxLiveSendPriorityPolicy.laneFor("like"))
    assertTrue(PopopxLiveFrameOrdering.isConflatable("state"))
    assertTrue(PopopxLiveFrameOrdering.isConflatable("heartbeat"))
    assertTrue(PopopxLiveFrameOrdering.isConflatable("hint"))
    assertFalse(PopopxLiveFrameOrdering.isConflatable("chat"))
    assertFalse(PopopxLiveFrameOrdering.isConflatable(PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ))
    assertTrue(PopopxLiveSendPriorityPolicy.CONTROL_LANE.startsWith(PopopxLiveSendPriorityPolicy.CONTROL_CHANNEL_PREFIX))
    assertTrue(PopopxLiveSendPriorityPolicy.BULK_LANE.startsWith(PopopxLiveSendPriorityPolicy.CONTROL_CHANNEL_PREFIX))
    assertTrue(PopopxLiveSendPriorityPolicy.STATE_LANE.startsWith(PopopxLiveSendPriorityPolicy.CONTROL_CHANNEL_PREFIX))
  }

  @Test
  fun platformCoreConflatesStateFramesAndHighPriorityControlPreemptsNormalLane() = runBlocking {
    val normalExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "flow-control-normal").apply { isDaemon = true }
    }
    val highExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "flow-control-high").apply { isDaemon = true }
    }
    val normalScope = CoroutineScope(SupervisorJob() + normalExecutor.asCoroutineDispatcher())
    val highScope = CoroutineScope(SupervisorJob() + highExecutor.asCoroutineDispatcher())
    try {
      val sent = Collections.synchronizedList(mutableListOf<PopopxLiveTransportFrame>())
      val firstStarted = CompletableDeferred<Unit>()
      val releaseFirst = CompletableDeferred<Unit>()
      val highSent = CompletableDeferred<PopopxLiveTransportFrame>()
      var blockedNormal = false
      val core = PopopxLivePlatformTransportCore(
        sender = { text, _, _, _ ->
          val decoded = assertNotNull(PopopxLiveTransportWire.decodeFrame(text))
          sent.add(decoded)
          if (decoded.op == "state" && !blockedNormal) {
            blockedNormal = true
            firstStarted.complete(Unit)
            releaseFirst.await()
          }
          if (decoded.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ) {
            highSent.complete(decoded)
          }
          true
        },
        localPeerId = { "peer-flow" },
        scope = normalScope,
        highPriorityScope = highScope,
      )
      core.sendFrame(
        frame("state", "room-1", seq = 1L, timestampMs = 100L, payload = "one"),
        "group",
        "#1",
      )
      withTimeout(2_000L) { firstStarted.await() }
      core.sendFrame(
        frame("state", "room-1", seq = 2L, timestampMs = 200L, payload = "two"),
        "group",
        "#1",
      )
      core.sendFrame(
        frame("state", "room-1", seq = 3L, timestampMs = 300L, payload = "three"),
        "group",
        "#1",
      )
      core.sendFrame(
        frame("state", "room-1", seq = 2L, timestampMs = 200L, payload = "stale"),
        "group",
        "#1",
      )
      core.sendFrame(
        frame(
          PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ,
          "room-1",
          seq = 4L,
          timestampMs = 400L,
          payload = "sync",
        ),
        "group",
        "#1",
      )
      val preempted = withTimeout(2_000L) { highSent.await() }
      assertEquals(PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ, preempted.op)
      val statesBeforeRelease = synchronized(sent) {
        sent.filter { it.op == "state" }.map { it.payload }
      }
      assertEquals(listOf("one"), statesBeforeRelease)
      releaseFirst.complete(Unit)
      withTimeout(2_000L) {
        while (synchronized(sent) { sent.count { it.op == "state" } } < 2) delay(5L)
      }
      delay(50L)
      val finalSent = synchronized(sent) { sent.toList() }
      val statePayloads = finalSent.filter { it.op == "state" }.map { it.payload }
      assertEquals(listOf("one", "three"), statePayloads)
      assertEquals(1, finalSent.count { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ })
    } finally {
      normalScope.cancel()
      highScope.cancel()
      normalExecutor.shutdownNow()
      highExecutor.shutdownNow()
    }
  }

  @Test
  fun platformCoreConflatesHintFramesWithoutBlockingControlLane() = runBlocking {
    val normalExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "flow-control-hint-normal").apply { isDaemon = true }
    }
    val highExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "flow-control-hint-high").apply { isDaemon = true }
    }
    val normalScope = CoroutineScope(SupervisorJob() + normalExecutor.asCoroutineDispatcher())
    val highScope = CoroutineScope(SupervisorJob() + highExecutor.asCoroutineDispatcher())
    try {
      val sent = Collections.synchronizedList(mutableListOf<PopopxLiveTransportFrame>())
      val firstStarted = CompletableDeferred<Unit>()
      val releaseFirst = CompletableDeferred<Unit>()
      val highSent = CompletableDeferred<PopopxLiveTransportFrame>()
      var blockedHint = false
      val core = PopopxLivePlatformTransportCore(
        sender = { text, _, _, _ ->
          val decoded = assertNotNull(PopopxLiveTransportWire.decodeFrame(text))
          sent.add(decoded)
          if (decoded.op == "hint" && !blockedHint) {
            blockedHint = true
            firstStarted.complete(Unit)
            releaseFirst.await()
          }
          if (decoded.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ) {
            highSent.complete(decoded)
          }
          true
        },
        localPeerId = { "peer-hint" },
        scope = normalScope,
        highPriorityScope = highScope,
      )
      core.sendFrame(frame("hint", "room-hint", seq = 1L, timestampMs = 100L, payload = "one"), "group", "#2")
      withTimeout(2_000L) { firstStarted.await() }
      core.sendFrame(frame("hint", "room-hint", seq = 2L, timestampMs = 200L, payload = "two"), "group", "#2")
      core.sendFrame(frame("hint", "room-hint", seq = 3L, timestampMs = 300L, payload = "three"), "group", "#2")
      core.sendFrame(frame("hint", "room-hint", seq = 2L, timestampMs = 250L, payload = "stale"), "group", "#2")
      core.sendFrame(
        frame(
          PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ,
          "room-hint",
          seq = 4L,
          timestampMs = 400L,
          payload = "sync",
        ),
        "group",
        "#2",
      )
      val preempted = withTimeout(2_000L) { highSent.await() }
      assertEquals(PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ, preempted.op)
      val hintsBeforeRelease = synchronized(sent) {
        sent.filter { it.op == "hint" }.map { it.payload }
      }
      assertEquals(listOf("one"), hintsBeforeRelease)
      releaseFirst.complete(Unit)
      withTimeout(2_000L) {
        while (synchronized(sent) { sent.count { it.op == "hint" } } < 2) delay(5L)
      }
      delay(50L)
      val finalSent = synchronized(sent) { sent.toList() }
      assertEquals(listOf("one", "three"), finalSent.filter { it.op == "hint" }.map { it.payload })
      assertEquals(1, finalSent.count { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ })
    } finally {
      normalScope.cancel()
      highScope.cancel()
      normalExecutor.shutdownNow()
      highExecutor.shutdownNow()
    }
  }

  @Test
  fun hubPresenceBindsSessionTracksThreeViewersAndDropsStaleState() {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    var now = 2_000_000L
    val contentKey = ByteArray(32) { 11 }
    val host = PopopxLiveRoomHub(
      nowMs = { now },
      transport = hostTransport,
      localPeerId = "host-peer",
    )
    val viewer = PopopxLiveRoomHub(
      nowMs = { now },
      transport = viewerTransport,
      localPeerId = "viewer-peer",
    )
    val session = "live-flow-presence"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#1",
      groupId = 1L,
      createdAtMs = now,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    viewer.onTransportFrame(announce)
    assertNotNull(viewer.joinLive(session, "viewer-1", "Alice"))
    val join1 = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    val presence1 = assertNotNull(
      PopopxLiveTransportWire.openPresence(contentKey, session, "join", join1.payload),
    )
    assertEquals(session, presence1.sessionId)
    assertEquals("viewer-1", presence1.viewerId)
    assertTrue(presence1.seq > 0L)
    assertEquals(presence1.seq, join1.seq)
    assertEquals(session, join1.sessionId)
    assertTrue(join1.timestampMs > 0L)
    val reqFrame = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    assertTrue(reqFrame.seq > join1.seq)
    assertEquals(cfg.hostId, reqFrame.target)
    assertEquals(session, reqFrame.sessionId)
    val syncReq = assertNotNull(
      PopopxLiveTransportWire.openSyncRequest(contentKey, session, reqFrame.payload),
    )
    assertEquals("viewer-1", syncReq.viewerId)
    assertEquals(session, syncReq.sessionId)

    host.onTransportFrame(join1)
    val join2Payload = assertNotNull(
      PopopxLiveTransportWire.sealPresence(
        contentKey,
        session,
        "join",
        PopopxLivePresenceFrame(
          viewerId = "viewer-2",
          viewerName = "Bob",
          sessionId = session,
          seq = 1L,
          timestampMs = now + 10L,
        ),
      ),
    )
    host.onTransportFrame(
      PopopxLiveTransportFrame(
        op = "join",
        sessionId = session,
        payload = join2Payload,
        frameId = "join.viewer-2.1",
        sentAtMs = now + 10L,
        seq = 1L,
        timestampMs = now + 10L,
      ),
    )
    val join3Payload = assertNotNull(
      PopopxLiveTransportWire.sealPresence(
        contentKey,
        session,
        "join",
        PopopxLivePresenceFrame(
          viewerId = "viewer-3",
          viewerName = "Carol",
          sessionId = session,
          seq = 1L,
          timestampMs = now + 20L,
        ),
      ),
    )
    host.onTransportFrame(
      PopopxLiveTransportFrame(
        op = "join",
        sessionId = session,
        payload = join3Payload,
        frameId = "join.viewer-3.1",
        sentAtMs = now + 20L,
        seq = 1L,
        timestampMs = now + 20L,
      ),
    )
    val hostSnap = assertNotNull(host.roomSnapshot(session))
    assertEquals(3, hostSnap.viewerCount)
    assertEquals(setOf("viewer-1", "viewer-2", "viewer-3"), hostSnap.onlineViewerIds)

    val mismatchPayload = assertNotNull(
      PopopxLiveTransportWire.sealPresence(
        contentKey,
        session,
        "join",
        PopopxLivePresenceFrame(
          viewerId = "viewer-bad",
          sessionId = "other-session",
          seq = 1L,
          timestampMs = now + 30L,
        ),
      ),
    )
    host.onTransportFrame(
      PopopxLiveTransportFrame(
        op = "join",
        sessionId = session,
        payload = mismatchPayload,
        frameId = "join.viewer-bad.1",
        sentAtMs = now + 30L,
        seq = 1L,
        timestampMs = now + 30L,
      ),
    )
    val afterBad = assertNotNull(host.roomSnapshot(session))
    assertEquals(3, afterBad.viewerCount)
    assertFalse("viewer-bad" in afterBad.onlineViewerIds)

    val stateFrames = hostTransport.frames.filter { it.op == "state" }
    assertTrue(stateFrames.size >= 3)
    assertTrue(stateFrames.zipWithNext().all { (a, b) -> b.seq > a.seq && b.timestampMs >= a.timestampMs })
    val latestState = stateFrames.last()
    val staleState = stateFrames[stateFrames.size - 2]
    viewer.onTransportFrame(latestState)
    var viewerSnap = assertNotNull(viewer.roomSnapshot(session))
    assertEquals(3, viewerSnap.viewerCount)
    assertEquals(setOf("viewer-1", "viewer-2", "viewer-3"), viewerSnap.onlineViewerIds)
    assertEquals(latestState.seq, viewerSnap.stateSeq)
    viewer.onTransportFrame(staleState)
    viewerSnap = assertNotNull(viewer.roomSnapshot(session))
    assertEquals(3, viewerSnap.viewerCount)
    assertEquals(3, viewerSnap.onlineViewerIds.size)
    assertEquals(latestState.seq, viewerSnap.stateSeq)
  }

  @Test
  fun liveSyncRequestReturnsLatestFileIndexImmediatelyAndAlignsViewer() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    val initialNow = 3_000_000L
    var now = initialNow
    val contentKey = ByteArray(32) { 9 }
    val host = PopopxLiveRoomHub(
      nowMs = { now },
      transport = hostTransport,
      localPeerId = "host-sync-peer",
    )
    val viewer = PopopxLiveRoomHub(
      nowMs = { now },
      transport = viewerTransport,
      localPeerId = "viewer-sync-peer",
    )
    val session = "live-flow-sync"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#1",
      groupId = 1L,
      createdAtMs = initialNow,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    viewer.onTransportFrame(announce)

    for (seq in 0..2) {
      val address = assertNotNull(
        PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, seq),
      )
      assertNull(
        host.publishHostSegment(
          session,
          "sync-seg-$seq".encodeToByteArray(),
          initialNow + seq * 800L,
        ),
      )
      awaitUpload(network, address)
    }

    now = initialNow + 1_700L
    assertNotNull(viewer.joinLive(session, "viewer-2", "Bob"))
    for (seq in 0..2) {
      val opened = assertIs<PopopxSegmentOpenResult.Opened>(
        viewer.openViewerSegmentSuspend(session, "viewer-2", seq),
      )
      assertEquals("sync-seg-$seq", opened.plaintext.decodeToString())
    }
    assertNotNull(viewer.cachedViewerSegment(session, "viewer-2", 0))
    assertNotNull(viewer.cachedViewerSegment(session, "viewer-2", 2))

    val joinFrame = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    val reqFrame = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    val request = assertNotNull(
      PopopxLiveTransportWire.openSyncRequest(contentKey, session, reqFrame.payload),
    )
    assertEquals(session, request.sessionId)
    assertEquals("viewer-2", request.viewerId)
    assertTrue(request.requestId.isNotBlank())

    host.onTransportFrame(joinFrame)
    host.onTransportFrame(reqFrame)
    val hostSnap = assertNotNull(host.roomSnapshot(session))
    assertEquals(setOf("viewer-2"), hostSnap.onlineViewerIds)
    val respFrame = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    assertEquals("viewer-2", respFrame.target)
    assertEquals("syncresp.${request.requestId}", respFrame.frameId)
    assertEquals(hostSnap.stateSeq, respFrame.seq)
    val response = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, respFrame.payload),
    )
    assertEquals("viewer-2", response.viewerId)
    assertEquals(request.requestId, response.requestId)
    assertEquals(2, response.fileIndex)
    assertEquals(2, response.latestSeq)
    assertEquals(initialNow, response.epochStartMs)
    assertEquals(now, response.atMs)

    viewer.onTransportFrame(respFrame)
    val applied = assertNotNull(viewer.roomSnapshot(session))
    assertEquals(1, applied.syncRevision)
    assertEquals(2, applied.syncFileIndex)
    assertEquals(initialNow, applied.syncEpochStartMs)
    assertEquals(2, viewer.liveSyncTargetSeq(session, now))
    assertNull(viewer.cachedViewerSegment(session, "viewer-2", 0))
    assertNull(viewer.cachedViewerSegment(session, "viewer-2", 1))
    assertEquals(
      "sync-seg-2",
      assertNotNull(viewer.cachedViewerSegment(session, "viewer-2", 2)).decodeToString(),
    )
    assertNull(viewer.liveSyncTargetSeq(session, now + 2_501L))

    val otherPayload = assertNotNull(
      PopopxLiveTransportWire.sealSyncResponse(
        contentKey,
        session,
        PopopxLiveSyncResponse(
          sessionId = session,
          viewerId = "viewer-other",
          requestId = "sync.other",
          epochStartMs = initialNow,
          fileIndex = 99,
          latestSeq = 99,
          stateSeq = 99L,
          atMs = now,
        ),
      ),
    )
    viewer.onTransportFrame(
      PopopxLiveTransportFrame(
        op = PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP,
        sessionId = session,
        payload = otherPayload,
        frameId = "syncresp.other",
        sentAtMs = now,
        seq = 99L,
        timestampMs = now,
      ),
    )
    assertEquals(2, viewer.syncRevision(session))
    assertEquals(99, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)

    val staleSharedPayload = assertNotNull(
      PopopxLiveTransportWire.sealSyncResponse(
        contentKey,
        session,
        PopopxLiveSyncResponse(
          sessionId = session,
          viewerId = "viewer-stale",
          requestId = "sync.stale",
          epochStartMs = initialNow,
          fileIndex = 50,
          latestSeq = 50,
          stateSeq = 50L,
          atMs = now,
        ),
      ),
    )
    viewer.onTransportFrame(
      PopopxLiveTransportFrame(
        op = PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP,
        sessionId = session,
        payload = staleSharedPayload,
        frameId = "syncresp.stale",
        sentAtMs = now,
        seq = 50L,
        timestampMs = now,
      ),
    )
    assertEquals(2, viewer.syncRevision(session))
    assertEquals(99, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)

    assertNotNull(viewer.joinLive(session, "viewer-2", "Bob", now))
    val reqFrames = viewerTransport.frames.filter { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ }
    assertEquals(2, reqFrames.size)
    assertTrue(reqFrames.last().seq > reqFrame.seq)
    assertTrue(reqFrames.last().frameId != reqFrame.frameId)
  }

  @Test
  fun peerRoutesResolveDirectTargetsByInstallTagAndEvictOldest() {
    PopopxLivePeerRoutes.clearForTest()
    try {
      PopopxLivePeerRoutes.noteOrigin("device.eleTag", "@101")
      PopopxLivePeerRoutes.noteOrigin("tasTag", "@102")
      assertEquals("@101", PopopxLivePeerRoutes.chatForTarget("host.user.7.eleTag"))
      assertEquals("@101", PopopxLivePeerRoutes.chatForTarget("viewer.user.3.eleTag"))
      assertEquals("@101", PopopxLivePeerRoutes.chatForTarget("device.eleTag"))
      assertEquals("@102", PopopxLivePeerRoutes.chatForTarget("host.user.7.tasTag"))
      assertNull(PopopxLivePeerRoutes.chatForTarget("viewer.user.9.unknownTag"))
      assertNull(PopopxLivePeerRoutes.chatForTarget(""))
      assertNull(PopopxLivePeerRoutes.chatForTarget("   "))

      PopopxLivePeerRoutes.clearForTest()
      for (i in 0 until 260) {
        PopopxLivePeerRoutes.noteOrigin("device.tag$i", "@${i + 1}")
      }
      assertEquals(256, PopopxLivePeerRoutes.size())
      assertNull(PopopxLivePeerRoutes.chatForTarget("host.user.1.tag0"))
      assertEquals("@260", PopopxLivePeerRoutes.chatForTarget("host.user.1.tag259"))
    } finally {
      PopopxLivePeerRoutes.clearForTest()
    }
  }

  @Test
  fun platformCoreKeepsGroupRouteAndStateSlotsScopedPerTarget() = runBlocking {
    val executor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "flow-control-targets").apply { isDaemon = true }
    }
    val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    try {
      val sent = Collections.synchronizedList(mutableListOf<Pair<String, PopopxLiveTransportFrame>>())
      val firstStarted = CompletableDeferred<Unit>()
      val releaseFirst = CompletableDeferred<Unit>()
      var blocked = false
      val core = PopopxLivePlatformTransportCore(
        sender = { text, _, targetId, _ ->
          val decoded = assertNotNull(PopopxLiveTransportWire.decodeFrame(text))
          sent.add(targetId to decoded)
          if (decoded.payload == "first" && !blocked) {
            blocked = true
            firstStarted.complete(Unit)
            releaseFirst.await()
          }
          true
        },
        localPeerId = { "peer-targets" },
        scope = scope,
        highPriorityScope = scope,
      )
      core.sendFrame(frame("state", "room-targets", seq = 1L, timestampMs = 100L, payload = "first"), "direct", "viewer-1")
      withTimeout(2_000L) { firstStarted.await() }
      core.sendFrame(frame("state", "room-targets", seq = 2L, timestampMs = 200L, payload = "second"), "direct", "viewer-1")
      core.sendFrame(frame("state", "room-targets", seq = 1L, timestampMs = 150L, payload = "other"), "direct", "viewer-2")
      core.sendFrame(frame("sync", "room-targets", seq = 3L, timestampMs = 300L), "group", "#9")
      releaseFirst.complete(Unit)
      withTimeout(2_000L) {
        while (synchronized(sent) { sent.count { it.second.op == "state" } } < 3) delay(5L)
      }
      withTimeout(2_000L) {
        while (core.routeFor("room-targets")?.first != "group") delay(5L)
      }
      assertEquals("group" to "#9", core.routeFor("room-targets"))
      val states = synchronized(sent) {
        sent.filter { it.second.op == "state" }.map { it.first to it.second.payload }
      }
      assertEquals(listOf("first", "second"), states.filter { it.first == "viewer-1" }.map { it.second })
      assertEquals(listOf("other"), states.filter { it.first == "viewer-2" }.map { it.second })
    } finally {
      scope.cancel()
      executor.shutdownNow()
    }
  }

  @Test
  fun liveSyncRejectsUnsolicitedAndExpiredResponses() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    var now = 4_000_000L
    val contentKey = ByteArray(32) { 5 }
    val host = PopopxLiveRoomHub(nowMs = { now }, transport = hostTransport, localPeerId = "host-reject-peer")
    val viewer = PopopxLiveRoomHub(nowMs = { now }, transport = viewerTransport, localPeerId = "viewer-reject-peer")
    val session = "live-flow-sync-reject"
    val cfg = config(session).copy(
      createdAtMs = now,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    viewer.onTransportFrame(announce)
    assertNotNull(viewer.joinLive(session, "viewer-9", "Nine"))
    val joinFrame = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    val reqFrame = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    host.onTransportFrame(joinFrame)
    host.onTransportFrame(reqFrame)
    val respFrame = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    viewer.onTransportFrame(respFrame)
    assertEquals(1, viewer.syncRevision(session))
    val initialFileIndex = assertNotNull(viewer.roomSnapshot(session)).syncFileIndex

    val unsolicitedPayload = assertNotNull(
      PopopxLiveTransportWire.sealSyncResponse(
        contentKey,
        session,
        PopopxLiveSyncResponse(
          sessionId = session,
          viewerId = "viewer-9",
          requestId = "sync.unsolicited",
          epochStartMs = cfg.createdAtMs,
          fileIndex = 77,
          latestSeq = 77,
          stateSeq = 77L,
          atMs = now,
        ),
      ),
    )
    viewer.onTransportFrame(
      PopopxLiveTransportFrame(
        op = PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP,
        sessionId = session,
        payload = unsolicitedPayload,
        frameId = "syncresp.unsolicited",
        sentAtMs = now,
        seq = 77L,
        timestampMs = now,
      ),
    )
    assertEquals(1, viewer.syncRevision(session))
    assertEquals(initialFileIndex, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)

    now += 1_000L
    assertTrue(viewer.requestLiveSync(session, "viewer-9", "Nine", now))
    val retryFrame = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    val retryRequest = assertNotNull(
      PopopxLiveTransportWire.openSyncRequest(contentKey, session, retryFrame.payload),
    )
    now += 10_001L
    val expiredPayload = assertNotNull(
      PopopxLiveTransportWire.sealSyncResponse(
        contentKey,
        session,
        PopopxLiveSyncResponse(
          sessionId = session,
          viewerId = "viewer-9",
          requestId = retryRequest.requestId,
          epochStartMs = cfg.createdAtMs,
          fileIndex = 88,
          latestSeq = 88,
          stateSeq = 88L,
          atMs = now,
        ),
      ),
    )
    viewer.onTransportFrame(
      PopopxLiveTransportFrame(
        op = PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP,
        sessionId = session,
        payload = expiredPayload,
        frameId = "syncresp.expired",
        sentAtMs = now,
        seq = 88L,
        timestampMs = now,
      ),
    )
    assertEquals(1, viewer.syncRevision(session))
    assertEquals(initialFileIndex, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)
  }

  @Test
  fun liveLatestSeqAnchorsToHostSyncIgnoringViewerClockSkewAndUsesHintBatches() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    var hostNow = 5_000_000L
    var viewerNow = hostNow + 5_000L
    val contentKey = ByteArray(32) { 21 }
    val host = PopopxLiveRoomHub(
      nowMs = { hostNow },
      transport = hostTransport,
      localPeerId = "host-skew-peer",
    )
    val viewer = PopopxLiveRoomHub(
      nowMs = { viewerNow },
      transport = viewerTransport,
      localPeerId = "viewer-skew-peer",
    )
    val session = "live-flow-skew"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#3",
      groupId = 3L,
      createdAtMs = hostNow,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    viewer.onTransportFrame(announce)

    for (seq in 0..2) {
      val address = assertNotNull(
        PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, seq),
      )
      assertNull(
        host.publishHostSegment(
          session,
          "skew-seg-$seq".encodeToByteArray(),
          hostNow + seq * 800L,
        ),
      )
      awaitUpload(network, address)
    }
    awaitHints(hostTransport, 3)
    val hintFrame = assertNotNull(hostTransport.frames.lastOrNull { it.op == "hint" })
    val hintBatch = assertNotNull(
      PopopxLiveTransportWire.openHints(contentKey, session, hintFrame.payload),
    )
    assertTrue(hintBatch.hints.size >= 1)
    assertEquals(
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, 2),
      hintBatch.hints.first().address,
    )

    hostNow = 5_001_700L
    viewerNow = hostNow + 5_000L
    assertNotNull(viewer.joinLive(session, "viewer-3", "Carol", viewerNow))
    for (frame in hostTransport.frames.filter { it.op == "hint" }) {
      viewer.onTransportFrame(frame)
    }
    val joinFrame = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    val reqFrame = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    host.onTransportFrame(joinFrame)
    host.onTransportFrame(reqFrame)
    val respFrame = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    val response = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, respFrame.payload),
    )
    assertEquals(2, response.fileIndex)
    viewer.onTransportFrame(respFrame)

    assertEquals(8, viewer.expectedSegmentSeq(session, viewerNow))
    assertEquals(2, viewer.liveLatestSeq(session, viewerNow))
    viewerNow += 800L
    assertEquals(3, viewer.liveLatestSeq(session, viewerNow))

    hostNow += 800L
    val address3 = assertNotNull(
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, 3),
    )
    assertNull(
      host.publishHostSegment(session, "skew-seg-3".encodeToByteArray(), hostNow),
    )
    awaitUpload(network, address3)
    awaitHints(hostTransport, 4)
    val hintFrame3 = assertNotNull(hostTransport.frames.lastOrNull { it.op == "hint" })
    val hintBatch3 = assertNotNull(
      PopopxLiveTransportWire.openHints(contentKey, session, hintFrame3.payload),
    )
    assertEquals(address3, hintBatch3.hints.first().address)
    assertFalse(viewer.hasSegmentLocator(session, 3))
    viewer.onTransportFrame(hintFrame3)
    assertTrue(viewer.hasSegmentLocator(session, 3))
    assertEquals(3, viewer.liveLatestSeq(session, viewerNow))
  }

  @Test
  fun liveSyncResponseStaleDoesNotRegressAndIncludesFileIndexAndWindowHints() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    val initialNow = 6_000_000L
    var now = initialNow
    val contentKey = ByteArray(32) { 23 }
    val host = PopopxLiveRoomHub(nowMs = { now }, transport = hostTransport, localPeerId = "host-stale-peer")
    val viewer = PopopxLiveRoomHub(nowMs = { now }, transport = viewerTransport, localPeerId = "viewer-stale-peer")
    val session = "live-flow-stale-sync"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#4",
      groupId = 4L,
      createdAtMs = initialNow,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    viewer.onTransportFrame(announce)

    for (seq in 0..3) {
      val address = assertNotNull(
        PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, seq),
      )
      assertNull(
        host.publishHostSegment(
          session,
          "stale-seg-$seq".encodeToByteArray(),
          initialNow + seq * 800L,
        ),
      )
      awaitUpload(network, address)
    }
    awaitHints(hostTransport, 4)

    now = initialNow + 4_000L
    assertNotNull(viewer.joinLive(session, "viewer-2", "Bob", now))
    val joinFrame = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    val req1 = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    host.onTransportFrame(joinFrame)
    host.onTransportFrame(req1)
    val resp1 = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    val response1 = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, resp1.payload),
    )
    assertEquals(3, response1.fileIndex)
    assertTrue(response1.locatorHints.size >= 3)
    val address3 = assertNotNull(
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, 3),
    )
    assertEquals(address3, response1.locatorHints.first().address)
    viewer.onTransportFrame(resp1)
    assertEquals(1, viewer.syncRevision(session))
    assertEquals(3, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)
    assertTrue(viewer.hasSegmentLocator(session, 3))
    assertIs<PopopxSegmentOpenResult.Opened>(
      viewer.openViewerSegmentSuspend(session, "viewer-2", 3),
    )
    assertNotNull(viewer.cachedViewerSegment(session, "viewer-2", 3))

    now += 100L
    assertTrue(viewer.requestLiveSync(session, "viewer-2", "Bob", now))
    val req2 = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    now += 50L
    assertTrue(viewer.requestLiveSync(session, "viewer-2", "Bob", now))
    val req3 = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    assertTrue(req3.seq > req2.seq)

    now += 50L
    host.onTransportFrame(req2)
    val resp2 = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    val response2 = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, resp2.payload),
    )
    assertEquals(3, response2.fileIndex)
    now += 800L
    val address4 = assertNotNull(
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, 4),
    )
    assertNull(host.publishHostSegment(session, "stale-seg-4".encodeToByteArray(), initialNow + 3_200L))
    awaitUpload(network, address4)
    awaitHints(hostTransport, 5)
    host.onTransportFrame(req3)
    val resp3 = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    val response3 = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, resp3.payload),
    )
    assertEquals(4, response3.fileIndex)
    viewer.onTransportFrame(resp3)
    assertEquals(2, viewer.syncRevision(session))
    assertEquals(4, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)
    assertNull(viewer.cachedViewerSegment(session, "viewer-2", 3))

    now += 100L
    viewer.onTransportFrame(resp2)
    assertEquals(2, viewer.syncRevision(session))
    assertEquals(4, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)
    assertEquals(initialNow, assertNotNull(viewer.roomSnapshot(session)).syncEpochStartMs)
    assertNull(viewer.cachedViewerSegment(session, "viewer-2", 3))

    now += 100L
    assertTrue(viewer.requestLiveSync(session, "viewer-2", "Bob", now))
    val req4 = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    host.onTransportFrame(req4)
    val resp4 = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    val response4 = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, resp4.payload),
    )
    assertEquals(4, response4.fileIndex)
    viewer.onTransportFrame(resp4)
    assertEquals(2, viewer.syncRevision(session))
    assertEquals(4, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)
    assertEquals(4, viewer.liveSyncTargetSeq(session, now + 2_300L))
    assertNull(viewer.liveSyncTargetSeq(session, now + 2_501L))
  }

  @Test
  fun pendingSyncRequestsCapKeepsNewestAndTickDoesNotStormAfterSync() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    var now = 7_000_000L
    val contentKey = ByteArray(32) { 25 }
    val host = PopopxLiveRoomHub(nowMs = { now }, transport = hostTransport, localPeerId = "host-cap-peer")
    val viewer = PopopxLiveRoomHub(nowMs = { now }, transport = viewerTransport, localPeerId = "viewer-cap-peer")
    val session = "live-flow-pending-cap"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#5",
      groupId = 5L,
      createdAtMs = now,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    viewer.onTransportFrame(announce)
    val address0 = assertNotNull(
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, 0),
    )
    assertNull(host.publishHostSegment(session, "cap-seg-0".encodeToByteArray(), now))
    awaitUpload(network, address0)
    awaitHints(hostTransport, 1)

    now += 500L
    assertNotNull(viewer.joinLive(session, "viewer-4", "Dave", now))
    val joinFrame = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    assertEquals(1, viewerTransport.frames.count { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ })
    for (i in 0 until 40) {
      assertTrue(viewer.requestLiveSync(session, "viewer-4", "Dave", now))
    }
    assertEquals(
      41,
      viewerTransport.frames.count { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    now += 1_000L
    viewer.tick(session, now)
    assertEquals(
      42,
      viewerTransport.frames.count { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    val newestReq = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    host.onTransportFrame(joinFrame)
    host.onTransportFrame(newestReq)
    val resp = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    val response = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, resp.payload),
    )
    assertEquals(newestReq.frameId, response.requestId)
    viewer.onTransportFrame(resp)
    assertEquals(1, viewer.syncRevision(session))
    assertEquals(0, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)

    now += 1_000L
    val beforeQuietTick = viewerTransport.frames.count {
      it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ
    }
    viewer.tick(session, now)
    assertEquals(
      beforeQuietTick,
      viewerTransport.frames.count { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
  }

  @Test
  fun stagePlaybackPolicyAlignsReconnectToLatestAndOverlapsPrefetch() {
    val policy = PopopxLiveStagePlaybackPolicy
    assertEquals(3, policy.PREFETCH_AHEAD)
    assertEquals(3, policy.MAX_IN_FLIGHT)
    assertTrue(policy.needsJump(previous = -1, latest = 5))
    assertTrue(policy.needsJump(previous = 1, latest = 5))
    assertFalse(policy.needsJump(previous = 2, latest = 5))
    assertFalse(policy.needsJump(previous = 5, latest = 5))

    // Fresh/reconnected viewer aligns directly to the newest ready sequence, skipping stale local cache.
    val ready = setOf(3, 5, 6)
    assertEquals(
      6,
      policy.choosePlaybackTarget(
        previous = -1,
        latest = 9,
        cached = { it == 3 },
        locatorReady = { it in ready },
      ),
    )
    assertEquals(
      5,
      policy.choosePlaybackTarget(
        previous = 0,
        latest = 5,
        cached = { false },
        locatorReady = { it in ready },
      ),
    )
    assertNull(policy.choosePlaybackTarget(previous = 5, latest = 5, cached = { true }, locatorReady = { true }))

    // Steady playback stays sequential and only skips ahead when the immediate successor is missing.
    assertEquals(
      4,
      policy.choosePlaybackTarget(previous = 3, latest = 5, cached = { it == 4 }, locatorReady = { it == 5 }),
    )
    assertEquals(
      4,
      policy.choosePlaybackTarget(previous = 3, latest = 5, cached = { false }, locatorReady = { it == 4 }),
    )
    assertEquals(
      5,
      policy.choosePlaybackTarget(previous = 3, latest = 5, cached = { false }, locatorReady = { it == 5 }),
    )
    assertNull(
      policy.choosePlaybackTarget(previous = 3, latest = 5, cached = { false }, locatorReady = { false }),
    )

    // Reconnect prefetch asks newest first up to capacity; steady prefetch walks ascending and overlaps.
    assertEquals(
      listOf(5, 4, 3),
      policy.prefetchCandidates(
        previous = -1,
        latest = 5,
        jump = true,
        cached = { false },
        locatorReady = { it >= 3 },
        inFlight = emptySet(),
        capacity = 3,
      ),
    )
    assertEquals(
      listOf(4, 3),
      policy.prefetchCandidates(
        previous = -1,
        latest = 5,
        jump = true,
        cached = { false },
        locatorReady = { it >= 3 },
        inFlight = setOf(5),
        capacity = 4,
      ),
    )
    assertEquals(
      listOf(5, 3),
      policy.prefetchCandidates(
        previous = 0,
        latest = 5,
        jump = true,
        cached = { it == 4 },
        locatorReady = { it in setOf(2, 3, 4, 5) },
        inFlight = setOf(2),
        capacity = 3,
      ),
    )
    assertEquals(
      listOf(4, 5, 6),
      policy.prefetchCandidates(
        previous = 3,
        latest = 6,
        jump = false,
        cached = { false },
        locatorReady = { true },
        inFlight = emptySet(),
        capacity = 3,
      ),
    )
    assertEquals(
      listOf(6),
      policy.prefetchCandidates(
        previous = 3,
        latest = 6,
        jump = false,
        cached = { it != 6 },
        locatorReady = { true },
        inFlight = emptySet(),
        capacity = 3,
      ),
    )
    assertTrue(
      policy.prefetchCandidates(
        previous = 3,
        latest = 6,
        jump = false,
        cached = { true },
        locatorReady = { true },
        inFlight = emptySet(),
        capacity = 3,
      ).isEmpty(),
    )
  }

  @Test
  fun stageSyncResponseTracksHostStageUploadsAndStaysLightweight() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    val initialNow = 9_000_000L
    var now = initialNow
    val contentKey = ByteArray(32) { 31 }
    val host = PopopxLiveRoomHub(nowMs = { now }, transport = hostTransport, localPeerId = "host-stage-sync")
    val viewer = PopopxLiveRoomHub(nowMs = { now }, transport = viewerTransport, localPeerId = "viewer-stage-sync")
    val session = "live-stage-sync"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#8",
      groupId = 8L,
      createdAtMs = initialNow,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    viewer.onTransportFrame(announce)
    val viewerStage = MultiStageController(roomId = session, roomRootKey = root, hostId = "host-flow")

    for (seq in 0..2) {
      assertTrue(
        host.publishStageSpeakerSegment(
          session,
          "host-flow",
          "stage-secret-$seq".encodeToByteArray(),
          initialNow + seq * 800L,
        ),
      )
      val address = assertNotNull(viewerStage.trackAddress("host-flow", seq))
      awaitUpload(network, address)
    }
    awaitHints(hostTransport, 3)
    delay(100L)

    now = initialNow + 2_500L
    assertNotNull(viewer.joinLive(session, "viewer-3", "Cara", now))
    val joinFrame = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    val reqFrame = assertNotNull(
      viewerTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_REQ },
    )
    host.onTransportFrame(joinFrame)
    host.onTransportFrame(reqFrame)
    val respFrame = assertNotNull(
      hostTransport.frames.lastOrNull { it.op == PopopxLiveFrameOrdering.OP_LIVE_SYNC_RESP },
    )
    val response = assertNotNull(
      PopopxLiveTransportWire.openSyncResponse(contentKey, session, respFrame.payload),
    )
    assertEquals(2, response.fileIndex)
    assertEquals(2, response.latestSeq)
    assertEquals(initialNow, response.epochStartMs)
    assertTrue(response.locatorHints.isNotEmpty())
    assertTrue(response.locatorHints.size <= 3)
    assertEquals(viewerStage.trackAddress("host-flow", 2), response.locatorHints.first().address)
    assertTrue(PopopxLiveTransportWire.encodeFrame(respFrame).length <= 6_000)
    assertEquals("viewer-3", respFrame.target)

    viewer.onTransportFrame(respFrame)
    assertEquals(1, viewer.syncRevision(session))
    assertEquals(2, assertNotNull(viewer.roomSnapshot(session)).syncFileIndex)
    assertEquals(2, viewer.liveSyncTargetSeq(session, now))
    assertTrue(viewer.liveLatestSeq(session, now) >= 2)
    val opened = assertIs<PopopxSegmentOpenResult.Opened>(
      viewer.openStageSpeakerSegmentSuspend(session, "viewer-3", "host-flow", 2),
    )
    assertEquals("stage-secret-2", opened.plaintext.decodeToString())
  }

  @Test
  fun beautyBackpressurePolicySkipsOnlyConstrainedFrames() {
    val policy = PopopxLiveBeautyBackpressurePolicy
    assertEquals(16_000_000L, policy.MIN_ENCODE_INTERVAL_NS)
    assertFalse(policy.shouldSkipEncode(previousEncodeUnreleased = false, frameIntervalNs = 1L))
    assertFalse(
      policy.shouldSkipEncode(
        previousEncodeUnreleased = false,
        frameIntervalNs = 33_000_000L,
        pendingAgeNs = 100_000_000L,
        pendingFrames = 5,
        swapStalled = true,
      ),
    )
    assertTrue(policy.shouldSkipEncode(previousEncodeUnreleased = true, frameIntervalNs = 8_000_000L))
    assertTrue(policy.shouldSkipEncode(previousEncodeUnreleased = true, frameIntervalNs = 15_999_999L))
    assertFalse(policy.shouldSkipEncode(previousEncodeUnreleased = true, frameIntervalNs = 16_000_000L))
    assertFalse(policy.shouldSkipEncode(previousEncodeUnreleased = true, frameIntervalNs = 33_000_000L))
    assertTrue(
      policy.shouldSkipEncode(
        previousEncodeUnreleased = true,
        frameIntervalNs = 33_000_000L,
        pendingFrames = 1,
        swapStalled = true,
      ),
    )
    assertTrue(
      policy.shouldSkipEncode(
        previousEncodeUnreleased = true,
        frameIntervalNs = 33_000_000L,
        pendingAgeNs = 16_000_000L,
        pendingFrames = 3,
      ),
    )
    assertFalse(
      policy.shouldSkipEncode(
        previousEncodeUnreleased = true,
        frameIntervalNs = 33_000_000L,
        pendingAgeNs = 15_999_999L,
        pendingFrames = 3,
      ),
    )
    assertFalse(
      policy.shouldSkipEncode(
        previousEncodeUnreleased = true,
        frameIntervalNs = 33_000_000L,
        pendingAgeNs = 50_000_000L,
        pendingFrames = 2,
      ),
    )
    assertFalse(
      policy.shouldSkipEncode(
        previousEncodeUnreleased = true,
        frameIntervalNs = 0L,
        pendingAgeNs = 100_000_000L,
        pendingFrames = 1,
      ),
    )
  }

  @Test
  fun softwareDecodePolicyFastForwardsToIdrWhenConstrained() {
    val policy = PopopxLiveSoftwareDecodePolicy
    assertFalse(policy.isSoftwareDecodeEnvironment(hardwareAccelerated = true, qemu = false, goldfish = false))
    assertTrue(policy.isSoftwareDecodeEnvironment(hardwareAccelerated = false, qemu = false, goldfish = false))
    assertTrue(policy.isSoftwareDecodeEnvironment(hardwareAccelerated = true, qemu = true, goldfish = false))
    assertTrue(policy.isSoftwareDecodeEnvironment(hardwareAccelerated = true, qemu = false, goldfish = true))
    assertEquals(200L, policy.nextLatencyEmaMs(previousMs = 0L, sampleMs = 200L))
    assertEquals(125L, policy.nextLatencyEmaMs(previousMs = 100L, sampleMs = 200L))
    assertEquals(75L, policy.nextLatencyEmaMs(previousMs = 100L, sampleMs = 0L))
    assertEquals(120L, policy.nextLatencyEmaMs(previousMs = 120L, sampleMs = -1L))
    assertEquals(0L, policy.nextLatencyEmaMs(previousMs = 100L, sampleMs = 0L, hasPrevious = false))
    assertFalse(policy.isConstrained(softwareDecode = false, decodeLatencyMs = 150L))
    assertTrue(policy.isConstrained(softwareDecode = false, decodeLatencyMs = 151L))
    assertTrue(policy.isConstrained(softwareDecode = true, decodeLatencyMs = 0L))
    assertFalse(policy.shouldFastForwardToIdr(softwareDecode = false, decodeLatencyMs = 60L, lagMs = 2_000L, queuedVideoPackets = 20))
    assertTrue(policy.shouldFastForwardToIdr(softwareDecode = false, decodeLatencyMs = 151L, lagMs = 2_000L, queuedVideoPackets = 0))
    assertFalse(policy.shouldFastForwardToIdr(softwareDecode = true, decodeLatencyMs = 0L, lagMs = 850L, queuedVideoPackets = 24))
    assertFalse(policy.shouldFastForwardToIdr(softwareDecode = true, decodeLatencyMs = 0L, lagMs = 1_799L, queuedVideoPackets = 71))
    assertTrue(policy.shouldFastForwardToIdr(softwareDecode = true, decodeLatencyMs = 0L, lagMs = 1_800L, queuedVideoPackets = 0))
    assertFalse(policy.shouldFastForwardToIdr(softwareDecode = true, decodeLatencyMs = 0L, lagMs = 0L, queuedVideoPackets = 71))
    assertTrue(policy.shouldFastForwardToIdr(softwareDecode = true, decodeLatencyMs = 0L, lagMs = 0L, queuedVideoPackets = 72))
    assertFalse(
      policy.shouldFastForwardToIdr(
        softwareDecode = true,
        decodeLatencyMs = 0L,
        lagMs = 0L,
        queuedVideoPackets = 0,
        e2eLagMs = 2_999L,
      ),
    )
    assertTrue(
      policy.shouldFastForwardToIdr(
        softwareDecode = true,
        decodeLatencyMs = 0L,
        lagMs = 0L,
        queuedVideoPackets = 0,
        e2eLagMs = 3_000L,
      ),
    )
    assertFalse(
      policy.shouldFastForwardToIdr(
        softwareDecode = false,
        decodeLatencyMs = 60L,
        lagMs = 0L,
        queuedVideoPackets = 0,
        e2eLagMs = 5_000L,
      ),
    )
    assertTrue(
      policy.shouldFastForwardToIdr(
        softwareDecode = false,
        decodeLatencyMs = 151L,
        lagMs = 0L,
        queuedVideoPackets = 0,
        e2eLagMs = 3_000L,
      ),
    )
  }
}
