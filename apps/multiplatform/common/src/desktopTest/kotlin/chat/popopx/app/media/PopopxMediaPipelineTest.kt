package chat.popopx.app.media

import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.media.PopopxVideoSourceInfo
import chat.popopx.common.media.pipeline.PopopxAbrController
import chat.popopx.common.media.pipeline.PopopxAbrReason
import chat.popopx.common.media.pipeline.PopopxAbrSample
import chat.popopx.common.media.pipeline.PopopxAudioCodec
import chat.popopx.common.media.pipeline.PopopxEncryptedSegmentPublisher
import chat.popopx.common.media.pipeline.PopopxEncryptedSegmentStorage
import chat.popopx.common.media.pipeline.PopopxEncryptedSegmentSubscriber
import chat.popopx.common.media.pipeline.PopopxEncryptedVideoCache
import chat.popopx.common.media.pipeline.PopopxHardwareEncodeSpec
import chat.popopx.common.media.pipeline.PopopxInteractionAggregator
import chat.popopx.common.media.pipeline.PopopxInteractionKind
import chat.popopx.common.media.pipeline.PopopxMemorySegmentStorage
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import chat.popopx.common.media.pipeline.PopopxVideoCodec
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxMediaPipelineTest {
  @Test
  fun qualityPresetsValidateExactBitratesGopAndHardwareSpec() {
    assertEquals(
      listOf(PopopxQualityPreset.SMOOTH_480P, PopopxQualityPreset.HD_720P, PopopxQualityPreset.ULTRA_1080P),
      PopopxQualityPreset.entries,
    )
    assertEquals(PopopxQualityPreset.SMOOTH_480P, PopopxQualityPreset.default)
    assertEquals(listOf("480p", "720p", "1080p"), PopopxQualityPreset.entries.map { it.wireValue })
    assertEquals(listOf(600_000, 1_500_000, 3_000_000), PopopxQualityPreset.entries.map { it.targetBitrateBps })
    assertEquals(listOf(480, 720, 1080), PopopxQualityPreset.entries.map { it.shortEdge })
    assertTrue(PopopxQualityPreset.SMOOTH_480P.isRecommended)
    assertFalse(PopopxQualityPreset.HD_720P.isRecommended)
    assertFalse(PopopxQualityPreset.ULTRA_1080P.isRecommended)
    assertTrue(PopopxQualityPreset.allValid())
    for (preset in PopopxQualityPreset.entries) {
      assertTrue(preset.validate().isEmpty(), "preset ${preset.wireValue} must validate")
      assertEquals(2, preset.gopSeconds)
      assertEquals(60, preset.gopFrames)
      assertEquals(30, preset.frameRate)
      assertEquals(preset, PopopxQualityPreset.fromWire(preset.wireValue))
      assertEquals(preset, PopopxQualityPreset.fromWire(preset.name))
    }
    assertNull(PopopxQualityPreset.fromWire("4k"))
    assertNull(PopopxQualityPreset.fromWire(""))

    val landscape = PopopxVideoSourceInfo(1920, 1080, 0, 60f, 10_000L)
    val hd = PopopxQualityPreset.HD_720P.profileFor(landscape)
    assertNotNull(hd)
    assertEquals(1280, hd.width)
    assertEquals(720, hd.height)
    assertEquals(1_500_000, hd.bitrateBps)
    assertEquals(30, hd.frameRate)
    assertEquals(2, hd.gopSeconds)
    assertEquals(60, hd.keyframeInterval)
    assertEquals(0, hd.rotationDegrees)

    val smooth = assertNotNull(PopopxQualityPreset.SMOOTH_480P.profileFor(landscape))
    assertEquals(852, smooth.width)
    assertEquals(480, smooth.height)
    assertEquals(600_000, smooth.bitrateBps)
    assertTrue(smooth.width % 2 == 0 && smooth.height % 2 == 0)

    val ultra = assertNotNull(PopopxQualityPreset.ULTRA_1080P.profileFor(landscape))
    assertEquals(1920, ultra.width)
    assertEquals(1080, ultra.height)
    assertEquals(3_000_000, ultra.bitrateBps)

    val portrait = assertNotNull(
      PopopxQualityPreset.HD_720P.profileFor(PopopxVideoSourceInfo(1920, 1080, 90, 30f, null)),
    )
    assertEquals(1280, portrait.width)
    assertEquals(720, portrait.height)
    assertEquals(90, portrait.rotationDegrees)
    assertNull(PopopxQualityPreset.HD_720P.profileFor(PopopxVideoSourceInfo(0, 0, 0, 30f, null)))

    val spec = assertNotNull(PopopxQualityPreset.HD_720P.hardwareSpec(landscape))
    assertEquals(PopopxVideoCodec.H264, spec.videoCodec)
    assertEquals(PopopxAudioCodec.AAC_LC, spec.audioCodec)
    assertEquals(1280, spec.width)
    assertEquals(720, spec.height)
    assertEquals(1_500_000, spec.bitrateBps)
    assertEquals(30, spec.frameRate)
    assertEquals(2, spec.gopSeconds)
    assertEquals(60, spec.gopFrames)
    assertTrue(spec.isValid())
    assertTrue(spec.validate().isEmpty())
    assertEquals(64_000, spec.audioBitrateBps)
    assertEquals(48_000, spec.audioSampleRateHz)
    assertEquals(1, spec.audioChannelCount)
    assertEquals(2, PopopxAudioCodec.AAC_LC.aacProfile)

    assertEquals("video/avc", PopopxVideoCodec.H264.mimeType)
    assertEquals("video/hevc", PopopxVideoCodec.HEVC.mimeType)
    assertEquals("audio/mp4a-latm", PopopxAudioCodec.AAC_LC.mimeType)

    assertFalse(spec.copy(width = 1279).isValid())
    assertFalse(spec.copy(height = 719).isValid())
    assertFalse(spec.copy(bitrateBps = 100_000).isValid())
    assertFalse(spec.copy(frameRate = 60).isValid())
    assertFalse(spec.copy(gopSeconds = 1).isValid())
    assertFalse(spec.copy(audioBitrateBps = 16_000).isValid())
    assertFalse(spec.copy(audioChannelCount = 3).isValid())
    assertFalse(spec.copy(audioSampleRateHz = 4_000).isValid())

    assertEquals(
      PopopxVideoCodec.H264,
      PopopxHardwareEncodeSpec.selectVideoCodec(
        PopopxVideoCodec.HEVC,
        setOf(PopopxVideoCodec.H264.mimeType),
      ),
    )
    assertEquals(
      PopopxVideoCodec.HEVC,
      PopopxHardwareEncodeSpec.selectVideoCodec(
        PopopxVideoCodec.HEVC,
        setOf(PopopxVideoCodec.H264.mimeType, PopopxVideoCodec.HEVC.mimeType),
      ),
    )
    assertEquals(
      PopopxVideoCodec.H264,
      PopopxHardwareEncodeSpec.selectVideoCodec(
        PopopxVideoCodec.H264,
        setOf(PopopxVideoCodec.H264.mimeType, PopopxVideoCodec.HEVC.mimeType),
      ),
    )
    assertNull(PopopxHardwareEncodeSpec.selectVideoCodec(PopopxVideoCodec.H264, emptySet()))
  }

  @Test
  fun abrSmoothlyDowngradesOnCongestionAndProtectsAudio() {
    val abr = PopopxAbrController(
      initialVideoBitrateBps = 1_500_000,
      minVideoBitrateBps = 200_000,
      maxVideoBitrateBps = 1_500_000,
      audioBitrateBps = 64_000,
      frameRate = 30,
    )
    assertEquals(PopopxAbrReason.INITIAL, abr.state.reason)
    assertEquals(1_500_000, abr.state.targetVideoBitrateBps)
    assertEquals(64_000, abr.state.audioBitrateBps)
    assertTrue(abr.state.audioProtected)

    val healthy = abr.observe(PopopxAbrSample(nowMs = 0L, queueDelayMs = 100L, packetLossRate = 0.0))
    assertEquals(PopopxAbrReason.HEALTHY, healthy.reason)
    assertEquals(1_500_000, healthy.targetVideoBitrateBps)

    val congested = abr.observe(PopopxAbrSample(nowMs = 1_000L, queueDelayMs = 900L, packetLossRate = 0.0))
    assertEquals(PopopxAbrReason.CONGESTED, congested.reason)
    assertEquals(1_120_000, congested.targetVideoBitrateBps)
    assertEquals(64_000, congested.audioBitrateBps)
    assertTrue(congested.audioProtected)
    assertEquals(30, congested.targetFrameRate)

    // Inside the 1-second downgrade cooldown the bitrate holds steady rather than collapsing.
    val cooldown = abr.observe(PopopxAbrSample(nowMs = 1_400L, queueDelayMs = 900L, packetLossRate = 0.02))
    assertEquals(1_120_000, cooldown.targetVideoBitrateBps)
    assertEquals(PopopxAbrReason.CONGESTED, cooldown.reason)

    val severe = abr.observe(PopopxAbrSample(nowMs = 2_000L, queueDelayMs = 1_700L, packetLossRate = 0.0))
    assertEquals(PopopxAbrReason.SEVERE, severe.reason)
    assertEquals(670_000, severe.targetVideoBitrateBps)
    assertEquals(64_000, severe.audioBitrateBps)

    val lossSevere = abr.observe(PopopxAbrSample(nowMs = 3_100L, queueDelayMs = 0L, packetLossRate = 0.16))
    assertEquals(PopopxAbrReason.SEVERE, lossSevere.reason)
    assertEquals(400_000, lossSevere.targetVideoBitrateBps)

    val floorHit = abr.observe(PopopxAbrSample(nowMs = 4_200L, queueDelayMs = 2_000L, packetLossRate = 0.2))
    assertEquals(PopopxAbrReason.SEVERE, floorHit.reason)
    assertEquals(240_000, floorHit.targetVideoBitrateBps)
    val floorClamp = abr.observe(PopopxAbrSample(nowMs = 5_300L, queueDelayMs = 2_500L, packetLossRate = 0.3))
    assertEquals(200_000, floorClamp.targetVideoBitrateBps)
    assertEquals(PopopxAbrReason.FLOOR, floorClamp.reason)
    assertEquals(64_000, floorClamp.audioBitrateBps)
  }

  @Test
  fun abrRecoversGraduallyAfterHealthyHoldAndLossTriggersDowngrade() {
    val abr = PopopxAbrController(initialVideoBitrateBps = 1_500_000, minVideoBitrateBps = 200_000)
    abr.observe(PopopxAbrSample(0L, 50L, 0.0))
    abr.observe(PopopxAbrSample(1_000L, 900L, 0.0))
    assertEquals(1_120_000, abr.state.targetVideoBitrateBps)

    assertEquals(1_120_000, abr.observe(PopopxAbrSample(2_000L, 100L, 0.0)).targetVideoBitrateBps)
    assertEquals(PopopxAbrReason.RECOVERING, abr.state.reason)
    assertEquals(1_120_000, abr.observe(PopopxAbrSample(3_500L, 100L, 0.0)).targetVideoBitrateBps)
    assertEquals(1_250_000, abr.observe(PopopxAbrSample(4_000L, 100L, 0.0)).targetVideoBitrateBps)
    assertEquals(1_400_000, abr.observe(PopopxAbrSample(5_000L, 100L, 0.0)).targetVideoBitrateBps)
    val capped = abr.observe(PopopxAbrSample(6_000L, 100L, 0.0))
    assertEquals(1_500_000, capped.targetVideoBitrateBps)
    assertEquals(64_000, capped.audioBitrateBps)
    val healthyAgain = abr.observe(PopopxAbrSample(7_000L, 100L, 0.0))
    assertEquals(PopopxAbrReason.HEALTHY, healthyAgain.reason)
    assertEquals(1_500_000, healthyAgain.targetVideoBitrateBps)

    val lossAb = PopopxAbrController(initialVideoBitrateBps = 1_500_000, minVideoBitrateBps = 200_000)
    lossAb.observe(PopopxAbrSample(0L, 100L, 0.0))
    val lossDrop = lossAb.observe(PopopxAbrSample(1_000L, 100L, 0.06))
    assertEquals(PopopxAbrReason.CONGESTED, lossDrop.reason)
    assertEquals(1_120_000, lossDrop.targetVideoBitrateBps)
    val midRange = lossAb.observe(PopopxAbrSample(2_000L, 500L, 0.02))
    assertEquals(PopopxAbrReason.RECOVERING, midRange.reason)
    assertEquals(1_120_000, midRange.targetVideoBitrateBps)
  }

  @Test
  fun encryptedSegmentsUploadOnceAndSupportHundredConcurrentViewers() {
    val contentKey = randomBytes(32)
    val (signingPrivate, signingPublic) = ed25519KeyPair()
    val storage = PopopxMemorySegmentStorage()
    var now = 10_000L
    val publisher = PopopxEncryptedSegmentPublisher(
      sessionId = "live-1",
      contentKey = contentKey,
      storage = storage,
      signingPrivateKey = signingPrivate,
      signingPublicKey = signingPublic,
      durationMs = 2_000L,
      nowMs = { now },
    )
    val plaintext = "segment-zero".encodeToByteArray()
    val publication = publisher.publish(plaintext, now)
    assertEquals(0, publication.index.segmentIndex)
    assertEquals("live-1", publication.index.sessionId)
    assertEquals(now, publication.index.timestampMs)
    assertEquals(2_000L, publication.index.durationMs)
    assertTrue(publication.index.locator.startsWith(PopopxMemorySegmentStorage.LOCATOR_PREFIX))
    assertTrue(publication.index.signature.isNotBlank())
    assertEquals(base64UrlEncode(signingPublic), publication.index.signingPublicKey)
    assertTrue(publication.index.bytes > plaintext.size.toLong())
    assertEquals(publication.index.bytes, base64UrlDecode(publication.encrypted.ciphertext)?.size?.toLong())
    assertFalse(publication.encrypted.ciphertext.contains("segment-zero"))
    assertEquals(1, storage.totalUploads())
    assertEquals(1, storage.storedObjects())

    val subscriber = PopopxEncryptedSegmentSubscriber("live-1", contentKey, storage, signingPublic)
    repeat(100) { viewer ->
      val opened = assertIs<PopopxSegmentOpenResult.Opened>(subscriber.open(publication.index), "viewer $viewer")
      assertEquals("live-1", opened.sessionId)
      assertEquals(0, opened.segmentIndex)
      assertTrue(opened.plaintext.contentEquals(plaintext))
    }
    assertEquals(1, storage.totalUploads(), "one upload must feed all 100 concurrent viewers")

    now += 2_000L
    val second = publisher.publish("segment-one".encodeToByteArray(), now)
    assertEquals(1, second.index.segmentIndex)
    assertEquals(2, storage.totalUploads())
    val secondOpened = assertIs<PopopxSegmentOpenResult.Opened>(subscriber.open(second.index))
    assertEquals("segment-one", secondOpened.plaintext.decodeToString())
  }

  @Test
  fun segmentSubscriberRefusesWrongSessionKeyTamperingAndMissingObjects() {
    val contentKey = randomBytes(32)
    val (privateKey, publicKey) = ed25519KeyPair()
    val (_, otherPublicKey) = ed25519KeyPair()
    val storage = PopopxMemorySegmentStorage()
    val publisher = PopopxEncryptedSegmentPublisher(
      sessionId = "live-s",
      contentKey = contentKey,
      storage = storage,
      signingPrivateKey = privateKey,
      signingPublicKey = publicKey,
      nowMs = { 1_000L },
    )
    val publication = publisher.publish("payload".encodeToByteArray(), 1_000L)

    val wrongSession = PopopxEncryptedSegmentSubscriber("live-other", contentKey, storage, publicKey)
    assertEquals(
      "session mismatch",
      assertIs<PopopxSegmentOpenResult.Refused>(wrongSession.open(publication.index)).reason,
    )
    val wrongPublicKey = PopopxEncryptedSegmentSubscriber("live-s", contentKey, storage, otherPublicKey)
    assertEquals(
      "signing key mismatch",
      assertIs<PopopxSegmentOpenResult.Refused>(wrongPublicKey.open(publication.index)).reason,
    )
    val wrongContentKey = PopopxEncryptedSegmentSubscriber("live-s", randomBytes(32), storage, publicKey)
    assertEquals(
      "decrypt failed",
      assertIs<PopopxSegmentOpenResult.Refused>(wrongContentKey.open(publication.index)).reason,
    )
    val tamperedIndex = publication.index.copy(sha256 = "0".repeat(64))
    assertEquals(
      "bad signature",
      assertIs<PopopxSegmentOpenResult.Refused>(wrongContentKey.open(tamperedIndex)).reason,
    )
    val badSignature = publication.index.copy(signature = "AAAA")
    assertIs<PopopxSegmentOpenResult.Refused>(wrongContentKey.open(badSignature))

    val corruptingStorage = object : PopopxEncryptedSegmentStorage {
      override fun upload(segmentId: String, ciphertext: ByteArray): String = storage.upload(segmentId, ciphertext)
      override fun download(locator: String): ByteArray? = storage.download(locator)?.also { bytes ->
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 1).toByte()
      }
    }
    val corruptingSubscriber = PopopxEncryptedSegmentSubscriber("live-s", contentKey, corruptingStorage, publicKey)
    assertEquals(
      "digest mismatch",
      assertIs<PopopxSegmentOpenResult.Refused>(corruptingSubscriber.open(publication.index)).reason,
    )
    val emptyStorage = object : PopopxEncryptedSegmentStorage {
      override fun upload(segmentId: String, ciphertext: ByteArray): String = ""
      override fun download(locator: String): ByteArray? = null
    }
    val missingSubscriber = PopopxEncryptedSegmentSubscriber("live-s", contentKey, emptyStorage, publicKey)
    assertEquals(
      "missing object",
      assertIs<PopopxSegmentOpenResult.Refused>(missingSubscriber.open(publication.index)).reason,
    )
  }

  @Test
  fun interactionAggregatorSlidesOverFifteenHundredMilliseconds() {
    val aggregator = PopopxInteractionAggregator()
    assertEquals(1_500L, aggregator.windowMs)
    aggregator.recordPresence("v1", 1_000L)
    aggregator.recordLike("v1", 2, 1_000L)
    aggregator.recordLike("v2", 1, 2_000L)
    assertEquals(3, aggregator.pendingEvents())

    val snapshot = aggregator.snapshot(2_500L)
    assertEquals(3, snapshot.eventCount)
    assertEquals(3, snapshot.totalLikes)
    assertEquals(mapOf("v1" to 2, "v2" to 1), snapshot.likesByViewer)
    assertEquals(setOf("v1"), snapshot.onlineViewerIds)
    assertEquals(1_000L, snapshot.windowStartMs)
    assertEquals(2_500L, snapshot.windowEndMs)

    val afterWindow = aggregator.snapshot(2_501L)
    assertEquals(1, afterWindow.eventCount)
    assertEquals(1, afterWindow.totalLikes)
    assertEquals(mapOf("v2" to 1), afterWindow.likesByViewer)
    assertTrue(afterWindow.onlineViewerIds.isEmpty())

    val drained = aggregator.drain(2_501L)
    assertEquals(1, drained.totalLikes)
    assertEquals(0, aggregator.pendingEvents())
    assertEquals(0, aggregator.snapshot(2_501L).totalLikes)
    assertEquals(PopopxInteractionKind.LIKE, PopopxInteractionKind.LIKE)
    assertNotNull(PopopxInteractionKind.PRESENCE)
  }

  @Test
  fun interactionAggregatorAdaptsWindowForLargeRooms() {
    val aggregator = PopopxInteractionAggregator()
    assertEquals(1_500L, aggregator.windowMs)
    assertEquals(100, PopopxInteractionAggregator.LARGE_ROOM_VIEWER_THRESHOLD)
    assertEquals(3_000L, PopopxInteractionAggregator.LARGE_ROOM_WINDOW_MS)
    aggregator.recordLike("v1", 5, 2_000L)
    aggregator.updateWindowMs(PopopxInteractionAggregator.LARGE_ROOM_WINDOW_MS)
    assertEquals(3_000L, aggregator.windowMs)
    val large = aggregator.snapshot(4_000L)
    assertEquals(5, large.totalLikes)
    assertEquals(1_000L, large.windowStartMs)
    assertEquals(4_000L, large.windowEndMs)
    assertEquals(5, aggregator.snapshot(4_999L).totalLikes)
    assertEquals(0, aggregator.snapshot(5_001L).totalLikes)
    aggregator.updateWindowMs(100L)
    assertEquals(3_000L, aggregator.windowMs)
    aggregator.updateWindowMs(PopopxInteractionAggregator.DEFAULT_WINDOW_MS)
    assertEquals(1_500L, aggregator.windowMs)
  }

  @Test
  fun encryptedCacheStoresCiphertextAndServesHitsAfterRestart() {
    val root = Files.createTempDirectory("popopx-cache-hit").toFile()
    val keyFile = File(Files.createTempDirectory("popopx-cache-key").toFile(), "media.key")
    try {
      var now = 100L
      val cache = PopopxEncryptedVideoCache(rootDir = root, keyFile = keyFile, nowMs = { now })
      assertEquals(PopopxEncryptedVideoCache.DEFAULT_QUOTA_BYTES, cache.quotaBytes)
      val plaintext = "sealed-video-shard-payload".encodeToByteArray()
      assertFalse(cache.contains("video|v1|0"))
      assertEquals(0, cache.stats().hits)
      assertNull(cache.get("video|v1|0"))
      assertEquals(1, cache.stats().misses)

      now = 200L
      assertTrue(cache.put("video|v1|0", plaintext))
      assertTrue(cache.contains("video|v1|0"))
      assertEquals(listOf("video|v1|0"), cache.keysInLruOrder())
      val stats = cache.stats()
      assertEquals(1, stats.entries)
      assertEquals(plaintext.size + 28L, stats.storedBytes)
      assertTrue(keyFile.isFile)
      assertEquals(32, java.util.Base64.getDecoder().decode(keyFile.readText().trim()).size)
      val dataFile = root.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".bin") }
      assertNotNull(dataFile)
      assertFalse(dataFile.readBytes().decodeToString().contains("sealed-video-shard-payload"))

      now = 300L
      val hit = cache.get("video|v1|0")
      assertNotNull(hit)
      assertTrue(hit.contentEquals(plaintext))
      assertEquals(1, cache.stats().hits)

      val restarted = PopopxEncryptedVideoCache(rootDir = root, keyFile = keyFile, nowMs = { now })
      assertTrue(restarted.contains("video|v1|0"))
      val restartedHit = restarted.get("video|v1|0")
      assertNotNull(restartedHit)
      assertTrue(restartedHit.contentEquals(plaintext))
      assertEquals(1, restarted.stats().hits)
      assertEquals(1, restarted.stats().entries)

      // A cache opened under a different device key must not silently return plaintext.
      val wrongKey = PopopxEncryptedVideoCache(
        rootDir = root,
        keyFile = keyFile,
        nowMs = { now },
        keyOverride = ByteArray(32) { 9 },
      )
      assertNull(wrongKey.get("video|v1|0"))
      assertFalse(wrongKey.contains("video|v1|0"))
    } finally {
      root.deleteRecursively()
      keyFile.parentFile?.deleteRecursively()
    }
  }

  @Test
  fun encryptedCacheEvictsLeastRecentlyUsedWithinQuotaAndRejectsOversizedEntries() {
    val root = Files.createTempDirectory("popopx-cache-lru").toFile()
    val keyFile = File(Files.createTempDirectory("popopx-cache-lru-key").toFile(), "media.key")
    try {
      var now = 1_000L
      val cache = PopopxEncryptedVideoCache(
        rootDir = root,
        keyFile = keyFile,
        quotaBytes = 300L,
        nowMs = { now },
      )
      val payload = ByteArray(100) { it.toByte() }
      assertEquals(128L, payload.size + 28L)

      assertTrue(cache.put("a", payload))
      now += 10L
      assertTrue(cache.put("b", payload))
      assertEquals(2, cache.stats().entries)
      assertEquals(256L, cache.stats().storedBytes)

      now += 10L
      assertNotNull(cache.get("a"))
      now += 10L
      assertTrue(cache.put("c", payload))
      val stats = cache.stats()
      assertEquals(1, stats.evictions)
      assertEquals(2, stats.entries)
      assertEquals(256L, stats.storedBytes)
      assertNotNull(cache.get("a"))
      assertNull(cache.get("b"))
      assertNotNull(cache.get("c"))
      assertEquals(listOf("a", "c"), cache.keysInLruOrder())

      val beforeOversize = cache.stats()
      assertFalse(cache.put("too-big", ByteArray(300) { 1 }))
      assertEquals(beforeOversize.entries, cache.stats().entries)
      assertEquals(beforeOversize.evictions, cache.stats().evictions)
      assertFalse(cache.contains("too-big"))

      cache.remove("a")
      assertFalse(cache.contains("a"))
      assertEquals(1, cache.stats().entries)
      assertNotNull(cache.get("c"))
      now += 10L
      cache.clear()
      assertEquals(0, cache.stats().entries)
      assertEquals(0L, cache.stats().storedBytes)
      assertFalse(cache.contains("c"))

      val restarted = PopopxEncryptedVideoCache(rootDir = root, keyFile = keyFile, quotaBytes = 300L)
      assertFalse(restarted.contains("c"))
    } finally {
      root.deleteRecursively()
      keyFile.parentFile?.deleteRecursively()
    }
  }

  @Test
  fun cacheTamperIsDetectedAndEncryptedShardKeyIsDeterministic() {
    val root = Files.createTempDirectory("popopx-cache-tamper").toFile()
    val keyFile = File(Files.createTempDirectory("popopx-cache-tamper-key").toFile(), "media.key")
    try {
      val cache = PopopxEncryptedVideoCache(
        rootDir = root,
        keyFile = keyFile,
        keyOverride = ByteArray(32) { 3 },
      )
      assertTrue(cache.put("tamper", "plain".encodeToByteArray()))
      val dataFile = root.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".bin") }
      assertNotNull(dataFile)
      val bytes = dataFile.readBytes()
      bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x55).toByte()
      dataFile.writeBytes(bytes)
      assertEquals(1, cache.stats().entries)
      assertNull(cache.get("tamper"))
      assertFalse(cache.contains("tamper"))
      assertEquals(1, cache.stats().misses)
      assertEquals(0, cache.stats().entries)

      val shard = chat.popopx.common.channels.PopopxChannelShard(
        index = 0,
        url = "https://example.invalid/v/0",
        bytes = 123,
        iv = base64UrlEncode(ByteArray(12)),
        sha256 = "a".repeat(64),
        signature = "sig",
      )
      val key1 = PopopxEncryptedVideoCache.shardKey("video-1", shard)
      val key2 = PopopxEncryptedVideoCache.shardKey("video-1", shard)
      assertEquals(key1, key2)
      assertEquals("channel-video|video-1|0|${"a".repeat(64)}", key1)
      assertTrue(key1 != PopopxEncryptedVideoCache.shardKey("video-2", shard))
      assertTrue(key1 != PopopxEncryptedVideoCache.shardKey("video-1", shard.copy(index = 1)))
    } finally {
      root.deleteRecursively()
      keyFile.parentFile?.deleteRecursively()
    }
  }
}
