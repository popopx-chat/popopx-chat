package chat.popopx.app.channels

import chat.popopx.common.channels.PopopxChannelShard
import chat.popopx.common.channels.PopopxChannelVideo
import chat.popopx.common.channels.PopopxChannelVideoAccess
import chat.popopx.common.channels.PopopxChannelsSnapshot
import chat.popopx.common.channels.PopopxChannelsWire
import chat.popopx.common.channels.PopopxShardPipeline
import chat.popopx.common.channels.PopopxShardRefusal
import chat.popopx.common.channels.PopopxShardVerdict
import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxComputeTarget
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.media.pipeline.PopopxEncryptedVideoCache
import com.russhwolf.settings.PropertiesSettings
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxChannelVideoAccessTest {
  private class Fixture {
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

  private val shard = PopopxChannelShard(
    index = 0,
    url = "https://example.invalid/channels/v1/0.bin",
    bytes = 4_096L,
    iv = base64UrlEncode(ByteArray(12) { 1 }),
    sha256 = "b".repeat(64),
    signature = "c2ln",
  )

  private fun video(
    id: String = "v1",
    contentKey: String = "",
    isLooping: Boolean = true,
    requiredPoints: Int = 0,
    accessPolicy: String = if (requiredPoints > 0) PopopxChannelVideoAccess.ACCESS_PAID else PopopxChannelVideoAccess.ACCESS_PUBLIC,
  ): PopopxChannelVideo = PopopxChannelVideo(
    id = id,
    title = "Channel clip",
    creator = "Alice",
    timestamp = "2026-12-20T00:00:00Z",
    durationSeconds = 42,
    contentKey = contentKey,
    shards = listOf(shard),
    sha256 = "d".repeat(64),
    signature = "c2ln",
    isLooping = isLooping,
    requiredPoints = requiredPoints,
    accessPolicy = accessPolicy,
  )

  @Test
  fun loopAndPaidMetadataRoundTripsWithoutChangingCanonicalVideoBody() {
    val plain = video(id = "plain", contentKey = base64UrlEncode(randomBytes(32)))
    val paid = video(
      id = "paid",
      contentKey = "",
      isLooping = false,
      requiredPoints = 25,
      accessPolicy = PopopxChannelVideoAccess.ACCESS_PAID,
    )
    val canonicalPlain = PopopxChannelsWire.canonicalVideoBody(plain).decodeToString()
    val canonicalPaid = PopopxChannelsWire.canonicalVideoBody(paid).decodeToString()
    assertFalse(canonicalPaid.contains("isLooping"))
    assertFalse(canonicalPaid.contains("requiredPoints"))
    assertFalse(canonicalPaid.contains("accessPolicy"))
    assertEquals(
      canonicalPlain,
      PopopxChannelsWire.canonicalVideoBody(plain.copy(isLooping = false, requiredPoints = 99, accessPolicy = "paid")).decodeToString(),
    )
    val topLevelKeys = kotlinx.serialization.json.Json.parseToJsonElement(canonicalPaid).let { (it as JsonObject).keys.toList() }
    assertEquals(
      listOf("contentKey", "creator", "durationSeconds", "id", "shards", "timestamp", "title"),
      topLevelKeys,
    )

    val encodedPlain = PopopxChannelsWire.encodeVideo(plain)
    assertTrue(encodedPlain["isLooping"].toString().toBoolean())
    assertEquals("0", encodedPlain["requiredPoints"].toString())
    assertEquals(PopopxChannelVideoAccess.ACCESS_PUBLIC, encodedPlain["accessPolicy"].toString().trim('"'))
    val decodedPlain = assertNotNull(PopopxChannelsWire.decodeVideo(encodedPlain))
    assertTrue(decodedPlain.isLooping)
    assertEquals(0, decodedPlain.requiredPoints)
    assertEquals(PopopxChannelVideoAccess.ACCESS_PUBLIC, decodedPlain.accessPolicy)

    val encodedPaid = PopopxChannelsWire.encodeVideo(paid)
    assertEquals(false, encodedPaid["isLooping"].toString().toBoolean())
    assertEquals("25", encodedPaid["requiredPoints"].toString())
    assertEquals(PopopxChannelVideoAccess.ACCESS_PAID, encodedPaid["accessPolicy"].toString().trim('"'))
    val decodedPaid = assertNotNull(PopopxChannelsWire.decodeVideo(encodedPaid))
    assertFalse(decodedPaid.isLooping)
    assertEquals(25, decodedPaid.requiredPoints)
    assertEquals(PopopxChannelVideoAccess.ACCESS_PAID, decodedPaid.accessPolicy)

    val snapshot = PopopxChannelsSnapshot(
      videos = listOf(plain, paid),
      generatedAt = "2026-12-20T10:00:00Z",
      nodeId = "node-1",
      publicKey = "pub",
    )
    val restored = assertNotNull(PopopxChannelsSnapshot.fromJson(PopopxChannelsSnapshot.toJson(snapshot)))
    assertEquals(2, restored.videos.size)
    assertEquals(plain, restored.videos[0])
    assertEquals(paid, restored.videos[1])
    assertFalse(restored.videos[1].isLooping)
    assertEquals(25, restored.videos[1].requiredPoints)
    assertEquals(PopopxChannelVideoAccess.ACCESS_PAID, restored.videos[1].accessPolicy)
  }

  @Test
  fun legacyVideoWithoutMetadataDefaultsToLoopingAndPublicAccess() {
    val legacy = video(id = "legacy", contentKey = "")
    val encoded = PopopxChannelsWire.encodeVideo(legacy)
    val stripped = LinkedHashMap(encoded)
    stripped.remove("isLooping")
    stripped.remove("requiredPoints")
    stripped.remove("accessPolicy")
    val decoded = assertNotNull(PopopxChannelsWire.decodeVideo(JsonObject(stripped)))
    assertTrue(decoded.isLooping)
    assertEquals(0, decoded.requiredPoints)
    assertEquals(PopopxChannelVideoAccess.ACCESS_PUBLIC, decoded.accessPolicy)
    assertFalse(decoded.isPaid)
  }

  @Test
  fun paidChannelVideoUnlocksOnceAndDerivesReceiptBoundContentKey() {
    val fixture = Fixture()
    fixture.seed(40)
    val paid = video(
      id = "video-paid",
      contentKey = "",
      isLooping = true,
      requiredPoints = 25,
      accessPolicy = PopopxChannelVideoAccess.ACCESS_PAID,
    )
    assertTrue(PopopxChannelVideoAccess.isPaid(paid))
    assertEquals(25, PopopxChannelVideoAccess.requiredPoints(paid))
    assertTrue(PopopxChannelVideoAccess.isLocked(paid, fixture.ledger))
    assertNull(PopopxChannelVideoAccess.resolveContentKey(paid, fixture.ledger))
    assertNull(PopopxChannelVideoAccess.resolveContentKey(paid))

    val unlocked = assertIs<PopopxUnlockResult.Unlocked>(fixture.ledger.unlockChannelVideo(paid.id, 25))
    assertEquals(15, fixture.ledger.balance())
    assertEquals(1, fixture.manager.entries.count { it.kind == chat.popopx.common.commerce.PopopxCreditsEntryKind.CHANNEL_VIDEO_UNLOCK })
    assertFalse(PopopxChannelVideoAccess.isLocked(paid, fixture.ledger))
    val key = assertNotNull(PopopxChannelVideoAccess.resolveContentKey(paid, fixture.ledger))
    assertEquals(32, key.size)
    val expected = PopopxChannelVideoAccess.paidAccessKey(
      videoId = paid.id,
      videoSha256 = paid.sha256,
      receiptId = unlocked.receipt.receiptId,
      receiptSignature = unlocked.receipt.signature,
    )
    assertTrue(key.contentEquals(expected))
    assertEquals("channel_video", unlocked.receipt.targetType)
    assertEquals(PopopxComputeTarget.CHANNEL_VIDEO.wireValue, unlocked.receipt.targetType)

    val again = assertIs<PopopxUnlockResult.AlreadyUnlocked>(fixture.ledger.unlockChannelVideo(paid.id, 25))
    assertEquals(unlocked.receipt.receiptId, again.receipt.receiptId)
    assertEquals(15, fixture.ledger.balance())
    assertTrue(
      assertNotNull(PopopxChannelVideoAccess.resolveContentKey(paid, fixture.ledger)).contentEquals(key),
    )

    val otherPaid = paid.copy(id = "video-other")
    assertTrue(PopopxChannelVideoAccess.isLocked(otherPaid, fixture.ledger))
    assertNull(PopopxChannelVideoAccess.resolveContentKey(otherPaid, fixture.ledger))
  }

  @Test
  fun publicVideoResolvesEnvelopeKeyWithoutUnlock() {
    val fixture = Fixture()
    val rawKey = randomBytes(32)
    val public = video(id = "video-public", contentKey = base64UrlEncode(rawKey))
    assertFalse(PopopxChannelVideoAccess.isPaid(public))
    assertFalse(PopopxChannelVideoAccess.isLocked(public, fixture.ledger))
    val key = assertNotNull(PopopxChannelVideoAccess.resolveContentKey(public, fixture.ledger))
    assertTrue(key.contentEquals(rawKey))
    assertTrue(key.contentEquals(PopopxChannelVideoAccess.resolveContentKey(public)))

    val paidWithEnvelopeKey = video(
      id = "video-paid-with-key",
      contentKey = base64UrlEncode(rawKey),
      requiredPoints = 10,
      accessPolicy = PopopxChannelVideoAccess.ACCESS_PAID,
    )
    assertTrue(PopopxChannelVideoAccess.isLocked(paidWithEnvelopeKey, fixture.ledger))
    assertNull(PopopxChannelVideoAccess.resolveContentKey(paidWithEnvelopeKey, fixture.ledger))
    fixture.seed(10)
    fixture.ledger.unlockChannelVideo(paidWithEnvelopeKey.id, 10)
    val resolved = assertNotNull(PopopxChannelVideoAccess.resolveContentKey(paidWithEnvelopeKey, fixture.ledger))
    assertTrue(resolved.contentEquals(rawKey))
  }

  @Test
  fun shardPipelineServesCachedPlaintextWithoutFetchAndMissesOffline() {
    val root = Files.createTempDirectory("popopx-shard-cache").toFile()
    val keyFile = File(Files.createTempDirectory("popopx-shard-cache-key").toFile(), "media.key")
    try {
      val cache = PopopxEncryptedVideoCache(rootDir = root, keyFile = keyFile, keyOverride = ByteArray(32) { 4 })
      val publicVideo = video(id = "video-cache", contentKey = base64UrlEncode(randomBytes(32)))
      val shardKey = PopopxEncryptedVideoCache.shardKey(publicVideo.id, shard)
      assertEquals(0, cache.stats().hits)
      val offlineShard = shard.copy(url = "file:///nonexistent-local-file")
      val miss = PopopxShardPipeline.fetchAndOpen(
        video = publicVideo,
        shard = offlineShard,
        nodeKey = randomBytes(32),
        cache = cache,
      )
      assertIs<PopopxShardVerdict.Refused>(miss)
      assertEquals(1, cache.stats().misses)
      assertEquals(0, cache.stats().hits)

      val plaintext = "locally-cached-video-frame".encodeToByteArray()
      assertTrue(cache.put(shardKey, plaintext))
      val hit = PopopxShardPipeline.fetchAndOpen(
        video = publicVideo,
        shard = shard,
        nodeKey = randomBytes(32),
        cache = cache,
      )
      val opened = assertIs<PopopxShardVerdict.Opened>(hit)
      assertTrue(opened.plaintext.contentEquals(plaintext))
      assertEquals(1, cache.stats().hits)
      assertEquals(1, cache.stats().misses)

      val secondHit = PopopxShardPipeline.fetchAndOpen(
        video = publicVideo,
        shard = shard,
        nodeKey = randomBytes(32),
        cache = cache,
      )
      assertIs<PopopxShardVerdict.Opened>(secondHit)
      assertEquals(2, cache.stats().hits)
    } finally {
      root.deleteRecursively()
      keyFile.parentFile?.deleteRecursively()
    }
  }

  @Test
  fun paidUnlockEnablesContentKeyForPaidVideoAndOpenStillRequiresValidCiphertext() {
    val fixture = Fixture()
    fixture.seed(30)
    val paid = video(
      id = "video-open",
      contentKey = "",
      requiredPoints = 20,
      accessPolicy = PopopxChannelVideoAccess.ACCESS_PAID,
    )
    val (nodePrivate, nodePublic) = ed25519KeyPair()
    val ciphertext = ByteArray(4_096) { 7 }
    val descriptor = shard.copy(
      url = "https://example.invalid/channels/video-open/0.bin",
      sha256 = sha256Hex(ciphertext),
    )
    val descriptorSignature = ed25519Sign(nodePrivate, PopopxChannelsWire.canonicalShardBody(descriptor))
    val signedShard = descriptor.copy(signature = base64UrlEncode(assertNotNull(descriptorSignature)))
    val verdictBefore = PopopxShardPipeline.open(
      video = paid,
      shard = signedShard,
      ciphertext = ciphertext,
      nodeKey = nodePublic,
      contentKeyOverride = PopopxChannelVideoAccess.resolveContentKey(paid, fixture.ledger),
    )
    assertIs<PopopxShardVerdict.Refused>(verdictBefore)
    assertEquals(PopopxShardRefusal.KEY, (verdictBefore as PopopxShardVerdict.Refused).reason)

    assertIs<PopopxUnlockResult.Unlocked>(fixture.ledger.unlockChannelVideo(paid.id, 20))
    val key = assertNotNull(PopopxChannelVideoAccess.resolveContentKey(paid, fixture.ledger))
    val openWrongKey = PopopxShardPipeline.open(
      video = paid,
      shard = signedShard,
      ciphertext = ciphertext,
      nodeKey = nodePublic,
      contentKeyOverride = key,
    )
    assertIs<PopopxShardVerdict.Refused>(openWrongKey)
    assertEquals(PopopxShardRefusal.DECRYPT, (openWrongKey as PopopxShardVerdict.Refused).reason)
  }
}
