package chat.popopx.app.live

import chat.popopx.common.channels.PopopxChannelPhoneWire
import chat.popopx.common.channels.PopopxChannelShard
import chat.popopx.common.channels.PopopxChannelVideo
import chat.popopx.common.channels.PopopxChannelVideoAccess
import chat.popopx.common.channels.PopopxChannelVideoFetcher
import chat.popopx.common.channels.PopopxChannelsCatalog
import chat.popopx.common.channels.PopopxChannelsWire
import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxTipResult
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.live.PopopxLiveAction
import chat.popopx.common.live.PopopxLiveActionCatalog
import chat.popopx.common.live.PopopxLiveChatPolicy
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveSessionConfig
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.media.pipeline.PopopxEncryptedVideoCache
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import com.russhwolf.settings.PropertiesSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxLiveTransportFeatureTest {
  private class FakeNetwork {
    val objects = LinkedHashMap<String, ByteArray>()
    private var next = 0
    fun nextLocator(): String = "popopx-xftp:mem-${next++}"
  }

  private class FakeTransport(val network: FakeNetwork) : PopopxLiveTransport {
    val frames = ArrayList<PopopxLiveTransportFrame>()
    override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
      frames.add(frame)
    }
    override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String {
      val locator = network.nextLocator()
      network.objects[locator] = ciphertext.copyOf()
      return locator
    }
    override suspend fun downloadSegment(locator: String): ByteArray? = network.objects[locator]?.copyOf()
  }

  private class LedgerFixture {
    val defaults = PropertiesSettings(Properties()) { }
    var now = 1_700_000_000_000L
    private var nextId = 0
    private var seedCount = 0
    val manager = PopopxCreditsManager(
      defaults = defaults,
      store = PopopxCommerceStore(defaults),
      nowMs = { now },
      newId = { "manager.${++nextId}" },
    )
    val ledger = ComputePointLedger(
      manager = manager,
      store = PopopxCommerceStore(defaults),
      signature = PopopxCommerceSignature(defaults),
      nowMs = { now },
      newId = { "ledger.${++nextId}" },
    )
    fun seed(amount: Int) {
      seedCount += 1
      check(manager.claimRedPacket("seed.$seedCount", amount, "seed"))
    }
  }

  private fun config(sessionId: String = "live-net", paid: Boolean = true, points: Int = 10) =
    PopopxLiveSessionConfig(
      sessionId = sessionId,
      title = "Cross-device live",
      hostId = "host-a",
      hostName = "Host A",
      qualityPreset = "720p",
      requiresPoints = paid,
      entrancePoints = if (paid) points else 0,
      chatPolicy = PopopxLiveChatPolicy.EVERYONE,
      actions = PopopxLiveActionCatalog.defaults(),
    )

  @Test
  fun announcementCarrierSignsAndRejectsTampering() {
    val key = randomBytes(32)
    val (privateKey, publicKey) = ed25519KeyPair()
    val frame = assertNotNull(
      PopopxLiveTransportWire.encodeAnnouncement(
        config = config(),
        contentKey = key,
        signingPrivateKey = privateKey,
        signingPublicKey = publicKey,
        createdAtMs = 1_000L,
      ),
    )
    val encoded = PopopxLiveTransportWire.encodeFrame(frame)
    assertTrue(encoded.startsWith(PopopxLiveTransportWire.PREFIX))
    assertFalse(encoded.contains("Cross-device live"))
    val decodedFrame = assertNotNull(PopopxLiveTransportWire.decodeFrame(encoded))
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(decodedFrame))
    assertEquals("live-net", announcement.config.sessionId)
    assertTrue(announcement.contentKey.isNotEmpty())

    val tampered = announcement.copy(signature = if (announcement.signature.first() == 'A') "B" + announcement.signature.drop(1) else "A" + announcement.signature.drop(1))
    val tamperedPayload = base64UrlEncode(PopopxLiveTransportWire.json.encodeToString(chat.popopx.common.live.PopopxLiveAnnouncement.serializer(), tampered).encodeToByteArray())
    assertNull(PopopxLiveTransportWire.decodeAnnouncement(decodedFrame.copy(payload = tamperedPayload)))

    val (otherPrivate, otherPublic) = ed25519KeyPair()
    val wrongKeyFrame = assertNotNull(
      PopopxLiveTransportWire.encodeAnnouncement(config(), key, otherPrivate, otherPublic, 1_000L),
    )
    val wrongKeyAnnouncement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(wrongKeyFrame))
    assertEquals(base64UrlEncode(otherPublic), wrongKeyAnnouncement.signingPublicKey)
  }

  @Test
  fun wireEncodesRawJsonLegacyBase64AndBatchFrames() {
    val first = PopopxLiveTransportFrame(
      op = "p2p_resp",
      sessionId = "live-wire",
      origin = "peer-a",
      payload = "alpha",
      frameId = "f1",
      sentAtMs = 1L,
    )
    val second = first.copy(op = "p2p_req", origin = "peer-b", payload = "beta", frameId = "f2", sentAtMs = 2L)
    val single = PopopxLiveTransportWire.encodeFrame(first)
    assertTrue(single.startsWith(PopopxLiveTransportWire.PREFIX))
    val body = single.removePrefix(PopopxLiveTransportWire.PREFIX)
    assertTrue(body.startsWith("{"))
    assertEquals(first, PopopxLiveTransportWire.decodeFrame(single))
    assertEquals(listOf(first), PopopxLiveTransportWire.decodeFrames(single))

    val legacyBody = base64UrlEncode(PopopxLiveTransportWire.json.encodeToString(PopopxLiveTransportFrame.serializer(), first).encodeToByteArray())
    val legacy = PopopxLiveTransportWire.PREFIX + legacyBody
    assertFalse(legacyBody.startsWith("{"))
    assertEquals(first, PopopxLiveTransportWire.decodeFrame(legacy))

    val batch = PopopxLiveTransportWire.encodeFrameBatch(listOf(first, second))
    assertTrue(batch.startsWith(PopopxLiveTransportWire.BATCH_PREFIX))
    assertTrue(PopopxLiveTransportWire.isCarrier(batch))
    assertEquals(listOf(first, second), PopopxLiveTransportWire.decodeFrames(batch))
    assertNull(PopopxLiveTransportWire.decodeFrame(batch))
    assertTrue(PopopxLiveTransportWire.decodeFrames(PopopxLiveTransportWire.BATCH_PREFIX + "not-json").isEmpty())
    assertNull(PopopxLiveTransportWire.decodeFrame(PopopxLiveTransportWire.PREFIX + "not-json"))
  }

  @Test
  fun hostAndViewerSyncLiveAnnouncementSegmentsChatLikesTipAndCue() = runBlocking {
    val network = FakeNetwork()
    val hostTransport = FakeTransport(network)
    val viewerTransport = FakeTransport(network)
    val hostFixture = LedgerFixture()
    val viewerFixture = LedgerFixture()
    viewerFixture.seed(20)
    var hostNow = 1_000L
    var viewerNow = 1_000L
    val contentKey = ByteArray(32) { 9 }
    val host = PopopxLiveRoomHub(
      ledger = hostFixture.ledger,
      nowMs = { hostNow },
      transport = hostTransport,
    )
    val viewer = PopopxLiveRoomHub(
      ledger = viewerFixture.ledger,
      nowMs = { viewerNow },
      transport = viewerTransport,
    )
    assertNotNull(host.startLive(config(), contentKey))

    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    viewer.onTransportFrame(announce)
    assertTrue(viewer.activeRooms().any { it.config.sessionId == "live-net" })
    assertEquals(PopopxLiveActionCatalog.defaults().map { it.id }, viewer.roomSnapshot("live-net")?.config?.resolvedActions?.map { it.id })
    assertFalse(assertNotNull(viewer.roomSnapshot("live-net")?.config).cameraFront)
    assertNotNull(host.changeCamera("live-net", true))
    val cameraConfigFrame = assertNotNull(hostTransport.frames.lastOrNull { it.op == "config" })
    viewer.onTransportFrame(cameraConfigFrame)
    assertTrue(assertNotNull(viewer.roomSnapshot("live-net")?.config).cameraFront)
    assertNotNull(host.changeCamera("live-net", false))
    viewer.onTransportFrame(assertNotNull(hostTransport.frames.lastOrNull { it.op == "config" }))
    assertFalse(assertNotNull(viewer.roomSnapshot("live-net")?.config).cameraFront)

    assertNotNull(viewer.joinLive("live-net", "viewer-b", "Bob"))
    val join = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    host.onTransportFrame(join)
    assertEquals(1, host.roomSnapshot("live-net")?.viewerCount)
    val stateAfterJoin = hostTransport.frames.lastOrNull { it.op == "state" }
    assertNotNull(stateAfterJoin)
    viewer.onTransportFrame(stateAfterJoin)

    assertNull(host.publishHostSegment("live-net", "frame-0".encodeToByteArray(), 1_000L))
    withTimeout(5_000L) {
      while (hostTransport.frames.none { it.op == "index" }) delay(10L)
    }
    val indexFrame = assertNotNull(hostTransport.frames.firstOrNull { it.op == "index" })
    viewer.onTransportFrame(indexFrame)
    assertEquals(1, viewer.roomSnapshot("live-net")?.segments?.size)

    assertIs<PopopxUnlockResult.Unlocked>(viewer.unlockViewer("live-net", "viewer-b"))
    val opened = viewer.openViewerSegmentSuspend("live-net", "viewer-b", 0)
    val plain = assertIs<PopopxSegmentOpenResult.Opened>(opened)
    assertEquals("frame-0", plain.plaintext.decodeToString())

    val viewerChat = viewer.sendViewerChat("live-net", "viewer-b", "  hello host  ")
    assertEquals("hello host", viewerChat.message?.text)
    val chatFrame = assertNotNull(viewerTransport.frames.lastOrNull { it.op == "chat" })
    host.onTransportFrame(chatFrame)
    assertEquals("hello host", host.roomSnapshot("live-net")?.messages?.lastOrNull()?.text)
    assertNotNull(host.sendHostChat("live-net", "welcome").message)
    val hostChatFrame = assertNotNull(hostTransport.frames.lastOrNull { it.op == "chat" })
    viewer.onTransportFrame(hostChatFrame)
    assertEquals("welcome", viewer.roomSnapshot("live-net")?.messages?.lastOrNull()?.text)

    assertEquals(3L, viewer.recordLike("live-net", "viewer-b", 3))
    val likeFrame = assertNotNull(viewer.flushInteractions("live-net", 1_100L))
    assertEquals(3, likeFrame.totalLikes)
    val likeCarrier = assertNotNull(viewerTransport.frames.lastOrNull { it.op == "like" })
    host.onTransportFrame(likeCarrier)
    assertEquals(3L, host.roomSnapshot("live-net")?.totalLikes)

    val tip = viewer.sendTip("live-net", "viewer-b", "Bob", 10, actionId = "thanks_heart", message = "love", tipId = "tip-net")
    assertIs<PopopxTipResult.Sent>(tip.result)
    assertNotNull(tip.cue)
    val tipCarrier = assertNotNull(viewerTransport.frames.lastOrNull { it.op == "tip" })
    host.onTransportFrame(tipCarrier)
    val hostAfterTip = assertNotNull(host.roomSnapshot("live-net"))
    assertEquals(10, hostAfterTip.totalTips)
    assertEquals(listOf("viewer-b"), hostAfterTip.leaderboard.map { it.senderId })
    val activeCue = assertNotNull(hostAfterTip.activeCue)
    assertEquals("感谢比心", activeCue.actionTitle)
    assertEquals("Bob", activeCue.viewerName)
    val hostCueCarrier = hostTransport.frames.lastOrNull { it.op == "cue" }
    assertNotNull(hostCueCarrier)
    viewer.onTransportFrame(hostCueCarrier)

    val completed = host.completeCue("live-net", activeCue.cueId, 2_000L)
    assertEquals("completed", completed.cue?.status?.name?.lowercase())
    val completedCarrier = assertNotNull(hostTransport.frames.lastOrNull { it.op == "cue" })
    viewer.onTransportFrame(completedCarrier)
    assertNull(viewer.roomSnapshot("live-net")?.activeCue)
    assertEquals(10, viewer.roomSnapshot("live-net")?.totalTips)
  }

  @Test
  fun lateJoinAfterHostEndDoesNotRebroadcastOrResurrectRoom() {
    val network = FakeNetwork()
    val hostTransport = FakeTransport(network)
    val viewerTransport = FakeTransport(network)
    val host = PopopxLiveRoomHub(
      ledger = LedgerFixture().ledger,
      nowMs = { 1_000L },
      transport = hostTransport,
    )
    val viewer = PopopxLiveRoomHub(
      ledger = LedgerFixture().ledger,
      nowMs = { 1_000L },
      transport = viewerTransport,
    )
    assertNotNull(host.startLive(config()))
    viewer.onTransportFrame(assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" }))
    assertNotNull(viewer.joinLive("live-net", "viewer-b", "Bob"))
    val join = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })

    assertNotNull(host.endLive("live-net", 1_500L))
    assertNotNull(hostTransport.frames.firstOrNull { it.op == "end" })
    hostTransport.frames.clear()

    host.onTransportFrame(join)
    assertTrue(hostTransport.frames.isEmpty())
    assertFalse(assertNotNull(host.roomSnapshot("live-net")).active)
  }

  private fun mintPhoneVideo(
    plaintext: ByteArray,
    requiredPoints: Int = 10,
    loop: Boolean = true,
  ): Triple<PopopxChannelVideo, String, MutableMap<String, ByteArray>> {
    val contentKey = randomBytes(32)
    val nonce = randomBytes(12)
    val ciphertext = assertNotNull(aesGcmSeal(contentKey, nonce, plaintext, ByteArray(0)))
    val (privateKey, publicKey) = ed25519KeyPair()
    val publicB64 = base64UrlEncode(publicKey)
    val locator = "popopx-xftp:mem-video-0"
    val unsignedShard = PopopxChannelShard(
      index = 0,
      url = locator,
      bytes = ciphertext.size.toLong(),
      iv = base64UrlEncode(nonce),
      sha256 = sha256Hex(ciphertext),
      signature = "",
    )
    val shard = unsignedShard.copy(
      signature = base64UrlEncode(assertNotNull(ed25519Sign(privateKey, PopopxChannelsWire.canonicalShardBody(unsignedShard)))),
    )
    val unsignedVideo = PopopxChannelVideo(
      id = "phone-test-video",
      title = "Phone clip",
      creator = "Alice",
      timestamp = "2026-12-30T00:00:00Z",
      durationSeconds = 4,
      contentKey = base64UrlEncode(contentKey),
      shards = listOf(shard),
      sha256 = "",
      signature = "",
      isLooping = loop,
      requiredPoints = requiredPoints,
      accessPolicy = if (requiredPoints > 0) PopopxChannelVideoAccess.ACCESS_PAID else PopopxChannelVideoAccess.ACCESS_PUBLIC,
    )
    val body = PopopxChannelsWire.canonicalVideoBody(unsignedVideo)
    val video = unsignedVideo.copy(
      sha256 = sha256Hex(body),
      signature = base64UrlEncode(assertNotNull(ed25519Sign(privateKey, body))),
    )
    val carrier = assertNotNull(
      PopopxChannelPhoneWire.encodeFrame(
        publisherPrivateKey = privateKey,
        publisherPublicKey = publicKey,
        publisherId = "user.test",
        video = video,
        createdAtMs = 1_000L,
      ),
    )
    val decoded = assertNotNull(PopopxChannelPhoneWire.decodeCarrier(carrier))
    assertEquals(video, decoded.first)
    val objects = mutableMapOf(locator to ciphertext)
    return Triple(video, publicB64, objects)
  }

  @Test
  fun phoneChannelWireCatalogAndPaidXftpPrefetchStateMachine() = runBlocking {
    val plaintext = "phone-channel-video".encodeToByteArray()
    val (video, publicKeyB64, objects) = mintPhoneVideo(plaintext, requiredPoints = 10, loop = true)
    val fixture = LedgerFixture()
    fixture.seed(25)
    val root = Files.createTempDirectory("popopx-phone-cache").toFile()
    val keyFile = File(Files.createTempDirectory("popopx-phone-cache-key").toFile(), "media.key")
    val cache = PopopxEncryptedVideoCache(rootDir = root, keyFile = keyFile, keyOverride = ByteArray(32) { 6 })
    PopopxChannelsCatalog.clearPhoneEntriesForTest()
    try {
      assertTrue(PopopxChannelPhoneWire.verifyVideo(video, publicKeyB64))
      assertTrue(PopopxChannelsCatalog.addPhoneVideo(video, publicKeyB64))
      assertEquals("phone-test-video", PopopxChannelsCatalog.videos.firstOrNull()?.id)
      assertTrue(PopopxChannelsCatalog.phoneEntry(video.id) != null)
      assertTrue(PopopxChannelVideoFetcher.needsPrefetch(video))

      var downloads = 0
      val signerKey = assertNotNull(base64UrlDecode(publicKeyB64))
      val downloader: suspend (String) -> ByteArray? = { locator ->
        downloads += 1
        objects[locator]?.copyOf()
      }
      assertFalse(PopopxChannelVideoFetcher.prefetch(video, fixture.ledger, cache, signerKey, downloader))
      assertEquals(0, downloads)
      assertEquals(0, cache.stats().entries)

      assertIs<PopopxUnlockResult.Unlocked>(fixture.ledger.unlockChannelVideo(video.id, 10))
      assertTrue(PopopxChannelVideoFetcher.prefetch(video, fixture.ledger, cache, signerKey, downloader))
      assertEquals(1, downloads)
      assertTrue(cache.keysInLruOrder().isNotEmpty())
      val cacheKey = PopopxEncryptedVideoCache.shardKey(video.id, video.shards.first())
      assertTrue(assertNotNull(cache.get(cacheKey)).contentEquals(plaintext))

      val tampered = video.copy(shards = listOf(video.shards.first().copy(url = "popopx-xftp:mem-tampered")))
      val freshCache = PopopxEncryptedVideoCache(rootDir = Files.createTempDirectory("popopx-phone-cache-2").toFile(), keyFile = File(Files.createTempDirectory("popopx-phone-key-2").toFile(), "media.key"), keyOverride = ByteArray(32) { 7 })
      val wrongKey = ByteArray(32) { 8 }
      assertFalse(
        PopopxChannelVideoFetcher.prefetch(tampered, fixture.ledger, freshCache, wrongKey) { objects[it]?.copyOf() },
      )
    } finally {
      PopopxChannelsCatalog.clearPhoneEntriesForTest()
      root.deleteRecursively()
      keyFile.parentFile?.deleteRecursively()
    }
  }
}
