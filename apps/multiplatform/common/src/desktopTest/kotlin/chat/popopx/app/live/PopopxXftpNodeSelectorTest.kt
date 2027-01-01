package chat.popopx.app.live

import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.live.PopopxLiveAnnouncement
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveSessionConfig
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.live.PopopxLiveXftpNodeRef
import chat.popopx.common.live.PopopxXftpNode
import chat.popopx.common.live.PopopxXftpNodeLock
import chat.popopx.common.live.PopopxXftpNodeProbe
import chat.popopx.common.live.PopopxXftpNodeSelector
import chat.popopx.common.live.PopopxXftpProbeTransport
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.model.UserServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxXftpNodeSelectorTest {
  private fun config(sessionId: String) = PopopxLiveSessionConfig(
    sessionId = sessionId,
    title = "XFTP node live",
    hostId = "host-xftp",
    hostName = "Host XFTP",
    qualityPreset = PopopxQualityPreset.default.wireValue,
  )

  private fun node(uri: String): PopopxXftpNode = assertNotNull(PopopxXftpNodeSelector.parseServer(uri))

  private fun server(uri: String, enabled: Boolean = true, deleted: Boolean = false) = UserServer(
    remoteHostId = null,
    serverId = null,
    server = uri,
    preset = false,
    tested = null,
    enabled = enabled,
    deleted = deleted,
  )

  private class ScriptedLiveTransport(
    private val failUploads: Int,
  ) : PopopxLiveTransport {
    val frames = CopyOnWriteArrayList<PopopxLiveTransportFrame>()
    val uploadAttempts = AtomicInteger(0)

    override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
      frames.add(frame)
    }

    override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? {
      val attempt = uploadAttempts.incrementAndGet()
      return if (attempt <= failUploads) null else "locator-$segmentId"
    }

    override suspend fun downloadSegment(locator: String): ByteArray? = null
  }

  private suspend fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
    withTimeout(timeoutMs) {
      while (!condition()) delay(5L)
    }
  }

  @Test
  fun concurrentProbeRanksLocalAndFastHealthyNodesConcurrentlyAndDropsFailures() = runBlocking {
    val local = node("xftp://key@popopx-mac-node:443")
    val fast = node("xftp://key@fast.relay.example:443")
    val medium = node("xftp://key@medium.relay.example:8443")
    val dead = node("xftp://key@dead.relay.example:443")
    val running = AtomicInteger(0)
    val maxRunning = AtomicInteger(0)
    val transport = PopopxXftpProbeTransport { host, _, _ ->
      val active = running.incrementAndGet()
      maxRunning.updateAndGet { maxOf(it, active) }
      try {
        when (host) {
          "popopx-mac-node" -> {
            delay(150L)
            92L
          }
          "fast.relay.example" -> {
            delay(150L)
            12L
          }
          "medium.relay.example" -> {
            delay(150L)
            48L
          }
          else -> {
            delay(150L)
            throw IllegalStateException("relay down")
          }
        }
      } finally {
        running.decrementAndGet()
      }
    }
    val round = PopopxXftpNodeSelector.probe(
      nodes = listOf(fast, local, dead, medium),
      transport = transport,
    )
    assertEquals(listOf(local.id, fast.id, medium.id), round.ranked.map { it.id })
    assertEquals(local.id, round.selected?.id)
    assertTrue(dead.id !in round.ranked.map { it.id })
    assertEquals(PopopxXftpNodeSelector.UNREACHABLE_REASON, round.probes[dead.id]?.reason)
    assertFalse(round.probes[dead.id]?.healthy ?: true)
    assertEquals(92L, round.probes[local.id]?.rttMs)
    assertEquals(4, maxRunning.get())
    assertTrue(round.elapsedMs < PopopxXftpNodeSelector.PROBE_BUDGET_MS, "probe round took ${round.elapsedMs} ms")
  }

  @Test
  fun probeExcludesTimedOutNodeWithinBudget() = runBlocking {
    val good = node("xftp://key@good.relay.example:443")
    val slow = node("xftp://key@slow.relay.example:443")
    val transport = PopopxXftpProbeTransport { host, _, _ ->
      if (host == "slow.relay.example") {
        delay(5_000L)
        5L
      } else {
        delay(10L)
        25L
      }
    }
    val round = PopopxXftpNodeSelector.probe(
      nodes = listOf(good, slow),
      transport = transport,
      budgetMs = 150L,
      perNodeTimeoutMs = 80L,
    )
    assertEquals(listOf(good.id), round.ranked.map { it.id })
    assertEquals(good.id, round.selected?.id)
    assertEquals(25L, round.probes[good.id]?.rttMs)
    assertNull(round.probes[slow.id]?.rttMs)
    assertEquals(PopopxXftpNodeSelector.UNREACHABLE_REASON, round.probes[slow.id]?.reason)
    assertTrue(round.elapsedMs < 800L, "bounded probe took ${round.elapsedMs} ms")
  }

  @Test
  fun parseServerSanitizesAddressesAndDetectsLocalNode() {
    val parsed = node(" xftp://abc@relay.example:8443/path?x=1#f ")
    assertEquals("relay.example", parsed.host)
    assertEquals(8443, parsed.port)
    assertEquals("xftp://abc@relay.example:8443/path?x=1#f", parsed.address)
    assertEquals("relay.example", parsed.label)
    assertFalse(parsed.local)
    assertEquals("xftp:relay.example:8443", parsed.id)

    val local = node("xftp://key@popopx-mac-node")
    assertTrue(local.local)
    assertEquals("popopx-mac-node", local.label)
    assertEquals(443, local.port)

    val ipv6 = node("xftp://key@[2001:db8::1]:9443")
    assertEquals("2001:db8::1", ipv6.host)
    assertEquals(9443, ipv6.port)

    assertNull(PopopxXftpNodeSelector.parseServer("smp://key@relay.example"))
    assertNull(PopopxXftpNodeSelector.parseServer("xftp://key@relay.example:0"))
    assertNull(PopopxXftpNodeSelector.parseServer("xftp://key@relay.example:70000"))
    assertNull(PopopxXftpNodeSelector.parseServer("xftp://key@bad host"))
    assertNull(PopopxXftpNodeSelector.parseServer("xftp://"))
    assertNull(PopopxXftpNodeSelector.parseServer("not a uri"))
  }

  @Test
  fun nodesFromServersPrefersEnabledRowsDeduplicatesAndFallsBackToDisabledWhenNeeded() {
    val group = UserOperatorServers(
      operator = null,
      smpServers = emptyList(),
      xftpServers = listOf(
        server("xftp://k@old-disabled.example:443", enabled = false),
        server("xftp://k@fast.example:443", enabled = true),
        server("xftp://k@fast.example:443", enabled = true),
        server("xftp://k@slow.example:443", enabled = true),
        server("xftp://k@deleted.example:443", enabled = true, deleted = true),
        server("", enabled = true),
      ),
    )
    assertEquals(
      listOf("xftp:fast.example:443", "xftp:slow.example:443"),
      PopopxXftpNodeSelector.nodesFromServers(listOf(group)).map { it.id },
    )

    val allDisabled = group.copy(
      xftpServers = listOf(
        server("xftp://k@first.example:443", enabled = false),
        server("xftp://k@second.example:443", enabled = false),
      ),
    )
    assertEquals(
      listOf("xftp:first.example:443", "xftp:second.example:443"),
      PopopxXftpNodeSelector.nodesFromServers(listOf(allDisabled)).map { it.id },
    )
  }

  @Test
  fun probeFreshnessDropsExpiredEntries() {
    val probe = PopopxXftpNodeProbe("node-a", 18L, completedAtMs = 1_000_000L)
    assertTrue(PopopxXftpNodeSelector.fresh(mapOf("node-a" to probe), 1_000_000L + 299_999L).containsKey("node-a"))
    assertFalse(PopopxXftpNodeSelector.fresh(mapOf("node-a" to probe), 1_000_000L + 300_000L).containsKey("node-a"))
  }

  @Test
  fun nodeLockFailsOverEveryTwoConsecutiveFailuresAndResetsOnSuccess() {
    val a = node("xftp://k@a.relay.example:443")
    val b = node("xftp://k@b.relay.example:443")
    val c = node("xftp://k@c.relay.example:443")
    val lock = PopopxXftpNodeLock(listOf(a, b, c), initial = b)
    assertEquals(b.id, lock.current()?.id)

    assertNull(lock.onFailure())
    assertEquals(1, lock.consecutiveFailures())
    assertEquals(c.id, lock.onFailure()?.id)
    assertEquals(c.id, lock.current()?.id)
    assertEquals(0, lock.consecutiveFailures())
    assertNull(lock.onFailure())
    assertEquals(a.id, lock.onFailure()?.id)
    assertTrue(lock.switchTo(b))
    assertEquals(b.id, lock.current()?.id)
    assertFalse(lock.switchTo(node("xftp://k@missing.relay.example:443")))
    assertEquals(b.id, lock.current()?.id)

    val reset = PopopxXftpNodeLock(listOf(a, b), initial = a)
    assertNull(reset.onFailure())
    assertEquals(1, reset.consecutiveFailures())
    reset.onSuccess()
    assertEquals(0, reset.consecutiveFailures())
    assertNull(reset.onFailure())
    assertEquals(a.id, reset.current()?.id)
    assertEquals(b.id, reset.onFailure()?.id)

    val single = PopopxXftpNodeLock(listOf(a), initial = a)
    assertNull(single.onFailure())
    assertNull(single.onFailure())
    assertEquals(a.id, single.current()?.id)
    assertEquals(0, single.consecutiveFailures())
    val empty = PopopxXftpNodeLock(emptyList())
    assertNull(empty.current())
    assertNull(empty.onFailure())
    assertFalse(empty.switchTo(a))
  }

  @Test
  fun announcementCarriesLockedPrimaryAndFallbackNodesWithSignature() {
    val contentKey = randomBytes(32)
    val (privateKey, publicKey) = ed25519KeyPair()
    val primary = node("xftp://key@popopx-mac-node:443")
    val fallbackA = node("xftp://key@relay-b.example:443")
    val fallbackB = node("xftp://key@relay-c.example:8443")

    val frame = assertNotNull(
      PopopxLiveTransportWire.encodeAnnouncement(
        config = config("xftp-announcement"),
        contentKey = contentKey,
        signingPrivateKey = privateKey,
        signingPublicKey = publicKey,
        createdAtMs = 1_000L,
        xftpNode = primary,
        xftpFallbackNodes = listOf(fallbackA, primary, fallbackB),
      ),
    )
    val decoded = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(frame))
    assertTrue(decoded.hasXftpNode)
    assertEquals(primary.id, decoded.xftpNodeId)
    assertEquals(primary.address, decoded.xftpNodeAddress)
    assertEquals(
      listOf(
        PopopxLiveXftpNodeRef(fallbackA.id, fallbackA.address),
        PopopxLiveXftpNodeRef(fallbackB.id, fallbackB.address),
      ),
      decoded.xftpFallbackNodes,
    )

    val many = (1..6).map { node("xftp://key@relay-$it.example:443") }
    val boundedFrame = assertNotNull(
      PopopxLiveTransportWire.encodeAnnouncement(
        config = config("xftp-many-fallbacks"),
        contentKey = contentKey,
        signingPrivateKey = privateKey,
        signingPublicKey = publicKey,
        createdAtMs = 2_000L,
        xftpNode = primary,
        xftpFallbackNodes = many,
      ),
    )
    val bounded = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(boundedFrame))
    assertEquals(4, bounded.xftpFallbackNodes.size)

    val legacyFrame = assertNotNull(
      PopopxLiveTransportWire.encodeAnnouncement(
        config = config("xftp-legacy"),
        contentKey = contentKey,
        signingPrivateKey = privateKey,
        signingPublicKey = publicKey,
        createdAtMs = 3_000L,
      ),
    )
    val legacy = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(legacyFrame))
    assertFalse(legacy.hasXftpNode)
    assertEquals("", legacy.xftpNodeId)
    assertFalse(legacy.canonical().decodeToString().contains("|xftp|"))

    val tampered = decoded.copy(xftpNodeAddress = "xftp://key@evil.example:443")
    val tamperedPayload = base64UrlEncode(
      PopopxLiveTransportWire.json.encodeToString(PopopxLiveAnnouncement.serializer(), tampered).encodeToByteArray(),
    )
    assertNull(PopopxLiveTransportWire.decodeAnnouncement(frame.copy(payload = tamperedPayload)))

    val malformed = decoded.copy(
      xftpNodeId = "",
      xftpNodeAddress = "",
      xftpFallbackNodes = listOf(PopopxLiveXftpNodeRef(fallbackA.id, fallbackA.address)),
      signature = "invalid",
    )
    assertFalse(malformed.validate())
  }

  @Test
  fun hubAnnouncesSelectedNodeToViewerAndFailsOverToFallbackAfterTwoUploadFailures() = runBlocking {
    val transport = ScriptedLiveTransport(failUploads = 2)
    var now = 8_000_000L
    val contentKey = ByteArray(32) { 17 }
    val host = PopopxLiveRoomHub(
      nowMs = { now },
      transport = transport,
      localPeerId = "host-xftp-peer",
    )
    val viewer = PopopxLiveRoomHub(
      nowMs = { now },
      localPeerId = "viewer-xftp-peer",
    )
    val primary = node("xftp://secret@popopx-mac-node:443")
    val fallback = node("xftp://secret2@backup.relay.example:8443")
    val session = "live-xftp-propagation"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#7",
      groupId = 7L,
      createdAtMs = now,
    )
    assertNotNull(host.startLive(cfg, contentKey, primary, listOf(fallback)))
    assertEquals(primary.id, host.roomSnapshot(session)?.xftpNodeId)

    val firstAnnounce = assertNotNull(transport.frames.lastOrNull { it.op == "announce" })
    val firstDecoded = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(firstAnnounce))
    assertEquals(primary.id, firstDecoded.xftpNodeId)
    assertEquals(primary.address, firstDecoded.xftpNodeAddress)
    assertEquals(listOf(PopopxLiveXftpNodeRef(fallback.id, fallback.address)), firstDecoded.xftpFallbackNodes)

    viewer.onTransportFrame(firstAnnounce)
    assertEquals(primary.id, viewer.roomSnapshot(session)?.xftpNodeId)

    assertNull(host.publishHostSegment(session, "xftp-seg-0".encodeToByteArray(), now + 800L))
    waitUntil { transport.uploadAttempts.get() >= 1 }
    assertNull(host.publishHostSegment(session, "xftp-seg-1".encodeToByteArray(), now + 1_600L))
    waitUntil {
      transport.uploadAttempts.get() >= 2 &&
        host.roomSnapshot(session)?.xftpNodeId == fallback.id &&
        transport.frames.count { it.op == "announce" } >= 2
    }
    val failoverAnnounce = assertNotNull(transport.frames.lastOrNull { it.op == "announce" })
    val failoverDecoded = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(failoverAnnounce))
    assertEquals(fallback.id, failoverDecoded.xftpNodeId)
    assertEquals(fallback.address, failoverDecoded.xftpNodeAddress)
    assertEquals(listOf(PopopxLiveXftpNodeRef(primary.id, primary.address)), failoverDecoded.xftpFallbackNodes)
    assertEquals(fallback.id, host.roomSnapshot(session)?.xftpNodeId)

    viewer.onTransportFrame(failoverAnnounce)
    assertEquals(fallback.id, viewer.roomSnapshot(session)?.xftpNodeId)

    assertNull(host.publishHostSegment(session, "xftp-seg-2".encodeToByteArray(), now + 2_400L))
    waitUntil { transport.uploadAttempts.get() >= 3 }
    assertEquals(fallback.id, host.roomSnapshot(session)?.xftpNodeId)
  }
}
