package chat.popopx.app.live

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.live.PopopxDeterministicSegmentTransport
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveSeatFrameHold
import chat.popopx.common.live.PopopxLiveSegmentCrypto
import chat.popopx.common.live.PopopxLiveSessionConfig
import chat.popopx.common.live.PopopxLiveSyncAcceptance
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.live.PopopxLiveUploadWindow
import chat.popopx.common.live.PopopxLiveViewerExitGuard
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PopopxLiveHardeningTest {
  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  private fun stripComments(source: String): String =
    source
      .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
      .replace(Regex("(?m)//.*$"), " ")

  private suspend fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
    withTimeout(timeoutMs) {
      while (!condition()) delay(5L)
    }
  }

  private class ControlledDeterministicTransport : PopopxLiveTransport, PopopxDeterministicSegmentTransport {
    val frames = CopyOnWriteArrayList<PopopxLiveTransportFrame>()
    val uploads = ConcurrentHashMap<String, ByteArray>()
    val uploadedAddresses = CopyOnWriteArrayList<String>()
    val blockedAddress = AtomicReference<String?>(null)
    val blockedStarted = CompletableDeferred<Unit>()
    val releaseBlocked = CompletableDeferred<Unit>()
    val heldAddresses = ConcurrentHashMap.newKeySet<String>()
    val heldStarted = AtomicInteger(0)
    val releaseHeld = CompletableDeferred<Unit>()

    override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
      frames.add(frame)
    }

    override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? = null

    override suspend fun downloadSegment(locator: String): ByteArray? = null

    override suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String? {
      if (address == blockedAddress.get()) {
        blockedStarted.complete(Unit)
        releaseBlocked.await()
      } else if (address in heldAddresses) {
        heldStarted.incrementAndGet()
        releaseHeld.await()
      }
      uploads[address] = ciphertext.copyOf()
      uploadedAddresses.add(address)
      return "locator-$address"
    }

    override suspend fun downloadSegmentAt(address: String): ByteArray? = uploads[address]?.copyOf()

    override fun hasSegmentAt(address: String): Boolean = uploads.containsKey(address)
  }

  private fun config(sessionId: String) = PopopxLiveSessionConfig(
    sessionId = sessionId,
    title = "Hardening live",
    hostId = "host-hardening",
    hostName = "Host",
    qualityPreset = PopopxQualityPreset.default.wireValue,
  )

  @Test
  fun uploadWindowKeepsThreeActiveSlotsAndPromotesNewestPendingFirst() {
    val window = PopopxLiveUploadWindow(maxActive = 3, maxPending = 6)
    val active = (0 until 3).map { PopopxLiveUploadWindow.Task("s|main|$it", "s|main", it, it.toLong()) }
    for (task in active) assertEquals(listOf(task), window.offer(task))
    assertEquals(3, window.activeCount())
    assertEquals(emptyList(), window.offer(active[0]))
    assertEquals(3, window.activeCount())

    val pending = (3..8).map {
      PopopxLiveUploadWindow.Task("s|aux$it|$it", "s|aux$it", it, 100L + it)
    }
    for (task in pending) assertEquals(emptyList(), window.offer(task))
    assertEquals(6, window.pendingCount())

    val overflow = PopopxLiveUploadWindow.Task("s|aux9|9", "s|aux9", 9, 109L)
    assertEquals(emptyList(), window.offer(overflow))
    assertEquals(listOf("s|aux3|3"), window.drainDropped())
    assertEquals((4..9).map { "s|aux$it|$it" }, window.pendingTasks().map { it.key })

    assertEquals(listOf("s|aux9|9"), window.finish("s|main|0").map { it.key })
    assertEquals(setOf("s|main|1", "s|main|2", "s|aux9|9"), window.activeKeys())
    assertEquals(listOf("s|aux8|8"), window.finish("s|main|1").map { it.key })
    assertEquals(listOf("s|aux7|7"), window.finish("s|main|2").map { it.key })
    assertEquals(3, window.activeCount())
    assertEquals(setOf("s|aux7|7", "s|aux8|8", "s|aux9|9"), window.activeKeys())
    assertEquals(3, window.pendingCount())
  }

  @Test
  fun uploadWindowSupersedesOlderPendingSliceOnSameLane() {
    val window = PopopxLiveUploadWindow(maxActive = 1, maxPending = 4)
    val active = PopopxLiveUploadWindow.Task("s|main|0", "s|main", 0, 0L)
    assertEquals(listOf(active), window.offer(active))
    assertEquals(emptyList(), window.offer(active))

    val one = PopopxLiveUploadWindow.Task("s|main|1", "s|main", 1, 1L)
    val two = PopopxLiveUploadWindow.Task("s|main|2", "s|main", 2, 2L)
    val three = PopopxLiveUploadWindow.Task("s|main|3", "s|main", 3, 3L)
    assertEquals(emptyList(), window.offer(one))
    assertEquals(emptyList(), window.offer(two))
    assertEquals(listOf("s|main|1"), window.drainDropped())
    assertEquals(listOf("s|main|2"), window.pendingTasks().map { it.key })
    assertEquals(emptyList(), window.offer(three))
    assertEquals(listOf("s|main|2"), window.drainDropped())
    assertEquals(listOf("s|main|3"), window.pendingTasks().map { it.key })

    assertEquals(listOf("s|main|3"), window.finish("s|main|0").map { it.key })
    assertEquals(setOf("s|main|3"), window.activeKeys())
    assertEquals(0, window.pendingCount())
  }

  @Test
  fun uploadWindowCleansUpSessionsLanesAndAllTasks() {
    val window = PopopxLiveUploadWindow(maxActive = 2, maxPending = 3)
    val a = PopopxLiveUploadWindow.Task("s1|main|0", "s1|main", 0, 0L)
    val b = PopopxLiveUploadWindow.Task("s2|main|1", "s2|main", 1, 1L)
    val c = PopopxLiveUploadWindow.Task("s1|stage:x|1", "s1|stage:x", 1, 2L)
    val d = PopopxLiveUploadWindow.Task("s2|stage:y|2", "s2|stage:y", 2, 3L)
    window.offer(a)
    window.offer(b)
    window.offer(c)
    window.offer(d)

    assertEquals(setOf("s1|main|0", "s1|stage:x|1"), window.removeSession("s1").toSet())
    assertTrue(window.activeKeys().contains("s2|main|1"))
    assertEquals(listOf("s2|stage:y|2"), window.removeLane("s2|stage:y"))
    assertEquals(listOf("s2|main|1"), window.clear())
    assertEquals(0, window.activeCount())
    assertEquals(0, window.pendingCount())
  }

  @Test
  fun sharedGroupSyncAcceptsAnyViewerNewerPointerAndDirectStaysStrict() {
    val accept = PopopxLiveSyncAcceptance.Decision.ACCEPT
    val staleGroup = PopopxLiveSyncAcceptance.Decision.IGNORE_STALE_GROUP
    val rejectSession = PopopxLiveSyncAcceptance.Decision.REJECT_SESSION
    val rejectNoViewer = PopopxLiveSyncAcceptance.Decision.REJECT_NO_VIEWER
    val rejectViewer = PopopxLiveSyncAcceptance.Decision.REJECT_VIEWER
    val rejectUnsolicited = PopopxLiveSyncAcceptance.Decision.REJECT_UNSOLICITED
    val rejectExpired = PopopxLiveSyncAcceptance.Decision.REJECT_EXPIRED

    assertEquals(
      rejectSession,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = true,
        responseViewerId = "other",
        localViewerId = "viewer-2",
        sessionMatches = false,
        fileIndex = 9,
        localFileIndex = -2,
        requestPending = false,
        requestAgeMs = 99_999L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      accept,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = true,
        responseViewerId = "other-viewer",
        localViewerId = "viewer-2",
        sessionMatches = true,
        fileIndex = 0,
        localFileIndex = -2,
        requestPending = false,
        requestAgeMs = 99_999L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      staleGroup,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = true,
        responseViewerId = "other-viewer",
        localViewerId = "viewer-2",
        sessionMatches = true,
        fileIndex = 5,
        localFileIndex = 5,
        requestPending = true,
        requestAgeMs = 1L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      staleGroup,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = true,
        responseViewerId = "viewer-2",
        localViewerId = "viewer-2",
        sessionMatches = true,
        fileIndex = 4,
        localFileIndex = 5,
        requestPending = true,
        requestAgeMs = 1L,
        requestTtlMs = 10_000L,
      ),
    )

    assertEquals(
      rejectSession,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = false,
        responseViewerId = "viewer-2",
        localViewerId = "viewer-2",
        sessionMatches = false,
        fileIndex = 9,
        localFileIndex = 0,
        requestPending = true,
        requestAgeMs = 1L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      rejectNoViewer,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = false,
        responseViewerId = "viewer-2",
        localViewerId = "",
        sessionMatches = true,
        fileIndex = 9,
        localFileIndex = 0,
        requestPending = true,
        requestAgeMs = 1L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      rejectViewer,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = false,
        responseViewerId = "other",
        localViewerId = "viewer-2",
        sessionMatches = true,
        fileIndex = 9,
        localFileIndex = 0,
        requestPending = true,
        requestAgeMs = 1L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      rejectUnsolicited,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = false,
        responseViewerId = "viewer-2",
        localViewerId = "viewer-2",
        sessionMatches = true,
        fileIndex = 9,
        localFileIndex = 0,
        requestPending = false,
        requestAgeMs = 1L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      rejectExpired,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = false,
        responseViewerId = "viewer-2",
        localViewerId = "viewer-2",
        sessionMatches = true,
        fileIndex = 9,
        localFileIndex = 0,
        requestPending = true,
        requestAgeMs = 10_001L,
        requestTtlMs = 10_000L,
      ),
    )
    assertEquals(
      accept,
      PopopxLiveSyncAcceptance.decide(
        groupScoped = false,
        responseViewerId = "viewer-2",
        localViewerId = "viewer-2",
        sessionMatches = true,
        fileIndex = 9,
        localFileIndex = 0,
        requestPending = true,
        requestAgeMs = 10_000L,
        requestTtlMs = 10_000L,
      ),
    )
  }

  @Test
  fun seatFrameHoldKeepsLastNonEmptyFrameAndDropsInactiveSeats() {
    val hold = PopopxLiveSeatFrameHold()
    assertNull(hold.update("seat-1", 0, null))
    assertNull(hold.update("seat-1", 0, ByteArray(0)))

    val first = byteArrayOf(1, 2, 3)
    val kept = assertNotNull(hold.update("seat-1", 1, first))
    assertEquals(1, kept.first)
    assertSame(first, kept.second)
    assertSame(first, hold.update("seat-1", 2, null)?.second)
    assertSame(first, hold.update("seat-1", 2, ByteArray(0))?.second)
    assertSame(first, hold.update("seat-1", 1, byteArrayOf(9))?.second)
    assertSame(first, hold.update("seat-1", 0, byteArrayOf(9))?.second)

    val second = byteArrayOf(4, 5)
    val replaced = assertNotNull(hold.update("seat-1", 3, second))
    assertEquals(3, replaced.first)
    assertSame(second, replaced.second)
    assertSame(second, hold.frame("seat-1")?.second)

    val other = assertNotNull(hold.update("seat-2", 1, byteArrayOf(7)))
    assertEquals(1, other.first)
    assertEquals(2, hold.size())

    hold.retainSeats(setOf("seat-1"))
    assertEquals(1, hold.size())
    assertNotNull(hold.frame("seat-1"))
    assertNull(hold.frame("seat-2"))

    hold.retainSeats(emptySet())
    assertEquals(0, hold.size())
    hold.update("seat-3", 1, byteArrayOf(8))
    hold.clear()
    assertEquals(0, hold.size())
  }

  @Test
  fun viewerExitGuardIgnoresStaleEndedRoomsAndClosesOnlyAfterObservedEnd() {
    val guard = PopopxLiveViewerExitGuard("session-1", mountedAtMs = 1_000L)
    assertFalse(guard.observe("session-2", active = false, endedAtMs = 2_000L, roomCreatedAtMs = 2_000L))
    assertFalse(guard.observe("session-1", active = false, endedAtMs = 500L, roomCreatedAtMs = 900L))
    assertFalse(guard.observe("session-1", active = true, endedAtMs = null, roomCreatedAtMs = 900L))
    assertFalse(guard.observe("session-1", active = false, endedAtMs = null, roomCreatedAtMs = 900L))
    assertTrue(guard.observe("session-1", active = false, endedAtMs = 2_000L, roomCreatedAtMs = 900L))

    val newerEnded = PopopxLiveViewerExitGuard("session-1", mountedAtMs = 1_000L)
    assertFalse(newerEnded.observe("session-1", active = false, endedAtMs = null, roomCreatedAtMs = 900L))
    assertTrue(newerEnded.observe("session-1", active = false, endedAtMs = 1_500L, roomCreatedAtMs = 1_000L))
  }

  @Test
  fun stageTilesBindPlaybackSurfaceThroughSharedSeatFrameHold() {
    val stage = stripComments(
      repoFile("common/src/commonMain/kotlin/chat/popopx/common/live/PopopxStageViews.kt").readText(),
    )
    assertTrue(stage.contains("val frameHold = remember { PopopxLiveSeatFrameHold() }"))
    assertTrue(stage.contains("frameHold.retainSeats(seats.map { it.speakerId }.toSet())"))
    val tile = stage
      .substringAfter("private fun StageSeatTile(")
      .substringBefore("private fun StageSideDanmaku(")
    assertEquals(1, Regex("PopopxLivePlaybackSurface\\(").findAll(tile).count())
    assertTrue(tile.contains("frameHold.update(seat.speakerId, seq, playback)"))
    assertTrue(tile.contains("segment = surfaceSegment"))
    assertTrue(tile.contains("segmentKey = surfaceSeq"))
    assertTrue(tile.contains("if (surfaceSegment == null)"))

    val playback = stripComments(
      repoFile(
        "common/src/androidMain/kotlin/chat/popopx/common/live/PopopxLivePlayback.android.kt",
      ).readText(),
    )
    val surface = playback.substringAfter("actual fun PopopxLivePlaybackSurface(")
    assertTrue(surface.contains("val player = remember { Pxl1Player() }"))
    assertTrue(surface.contains("TextureView(context).apply"))
    assertTrue(surface.contains("player.setSurface(surface)"))
  }

  @Test
  fun hubUploadWindowDoesNotHeadOfLineBlockNewerSlicesBehindSlowUpload() = runBlocking {
    val transport = ControlledDeterministicTransport()
    val initialNow = 9_000_000L
    var now = initialNow
    val contentKey = ByteArray(32) { 31 }
    val host = PopopxLiveRoomHub(
      nowMs = { now },
      transport = transport,
      localPeerId = "host-overtake-peer",
    )
    val session = "live-hardening-overtake"
    assertNotNull(host.startLive(config(session), contentKey))
    val announce = assertNotNull(transport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    val addrs = (0..4).map {
      assertNotNull(PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, it))
    }
    transport.blockedAddress.set(addrs[0])
    transport.heldAddresses.addAll(listOf(addrs[1], addrs[2]))

    assertNull(host.publishHostSegment(session, "overtake-0".encodeToByteArray(), initialNow))
    withTimeout(5_000L) { transport.blockedStarted.await() }
    now = initialNow + 800L
    assertNull(host.publishHostSegment(session, "overtake-1".encodeToByteArray(), now))
    now = initialNow + 1_600L
    assertNull(host.publishHostSegment(session, "overtake-2".encodeToByteArray(), now))
    waitUntil { transport.heldStarted.get() >= 2 }
    now = initialNow + 2_400L
    assertNull(host.publishHostSegment(session, "overtake-3".encodeToByteArray(), now))
    now = initialNow + 3_200L
    assertNull(host.publishHostSegment(session, "overtake-4".encodeToByteArray(), now))

    transport.releaseHeld.complete(Unit)
    waitUntil { listOf(addrs[1], addrs[2], addrs[4]).all { transport.uploadedAddresses.contains(it) } }
    assertFalse(transport.uploadedAddresses.contains(addrs[0]))
    assertFalse(transport.uploadedAddresses.contains(addrs[3]))

    transport.releaseBlocked.complete(Unit)
    waitUntil { transport.uploadedAddresses.contains(addrs[0]) }
    assertEquals(setOf(addrs[0], addrs[1], addrs[2], addrs[4]), transport.uploadedAddresses.toSet())
  }
}
