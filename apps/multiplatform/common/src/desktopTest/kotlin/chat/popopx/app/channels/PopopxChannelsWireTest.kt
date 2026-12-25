package chat.popopx.app.channels

//
//  PopopxChannelsWireTest.kt
//  desktopTest
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Android drafts the `popopx.channels.v1` contract (the ruling that cancelled the "align with iOS" premise:
//  no iOS producer exists), so there is no foreign envelope to pin against. What can be pinned here is the
//  CANONICAL FORM itself: canonicalBodiesAreTheSpec compares the rebuilt bytes against hand-written expected
//  JSON, which is the artifact iOS and the Mac Node will align to. Everything below that — signatures,
//  ingest, pin rotation — is self-consistency plus behaviour, and is honestly no stronger than that.
//

import chat.popopx.common.channels.PopopxChannelShard
import chat.popopx.common.channels.PopopxChannelVideo
import chat.popopx.common.channels.PopopxChannelsApply
import chat.popopx.common.channels.PopopxChannelsFeed
import chat.popopx.common.channels.PopopxChannelsRefusal
import chat.popopx.common.channels.PopopxChannelsVerdict
import chat.popopx.common.channels.PopopxChannelsWire
import chat.popopx.common.channels.PopopxShardPipeline
import chat.popopx.common.channels.PopopxShardRefusal
import chat.popopx.common.channels.PopopxShardVerdict
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PopopxChannelsWireTest {

  private val nodeKeys = ed25519KeyPair()
  private val privateKey: ByteArray = nodeKeys.first
  private val publicKey: ByteArray = nodeKeys.second
  private val publicKeyB64 = base64UrlEncode(publicKey)

  /** videoId → sealed bytes, so the tests can hand the pipeline the exact ciphertext the descriptor covers. */
  private val ciphertexts = HashMap<String, ByteArray>()

  // MARK: The canonical form, pinned by hand

  @Test
  fun canonicalBodiesAreTheSpec() {
    val shard = PopopxChannelShard(
      index = 0,
      url = "https://cdn.example/ch/1/0.bin",
      bytes = 4096,
      iv = "AAECAwQFBgcICQoL",
      sha256 = DIGEST,
      signature = "c2ln",
    )
    assertEquals(
      "{\"bytes\":4096,\"index\":0,\"iv\":\"AAECAwQFBgcICQoL\",\"sha256\":\"$DIGEST\"," +
        "\"url\":\"https://cdn.example/ch/1/0.bin\"}",
      PopopxChannelsWire.canonicalShardBody(shard).decodeToString(),
    )

    val video = PopopxChannelVideo(
      id = "v1",
      title = "He said \"hi\"\n/nice",
      creator = "Alice",
      timestamp = "2026-12-14T00:00:00Z",
      durationSeconds = 75,
      contentKey = "",
      shards = listOf(shard),
      sha256 = DIGEST,
      signature = "c2ln",
    )
    assertEquals(
      "{\"contentKey\":\"\",\"creator\":\"Alice\",\"durationSeconds\":75,\"id\":\"v1\",\"shards\":" +
        "[{\"bytes\":4096,\"index\":0,\"iv\":\"AAECAwQFBgcICQoL\",\"sha256\":\"$DIGEST\",\"signature\":\"c2ln\"," +
        "\"url\":\"https://cdn.example/ch/1/0.bin\"}],\"timestamp\":\"2026-12-14T00:00:00Z\"," +
        "\"title\":\"He said \\\"hi\\\"\\n/nice\"}",
      PopopxChannelsWire.canonicalVideoBody(video).decodeToString(),
    )

    val feed = PopopxChannelsFeed(
      schema = PopopxChannelsWire.SCHEMA_IDENTIFIER,
      generatedAt = "2026-12-14T10:00:00Z",
      nodeId = "n1",
      publicKey = publicKeyB64,
      videos = listOf(video),
      signature = "c2ln",
    )
    val envelope = PopopxChannelsWire.canonicalEnvelopeBody(feed).decodeToString()
    assertTrue(envelope.startsWith("{\"generatedAt\":\"2026-12-14T10:00:00Z\",\"items\":[{\"contentKey\":\"\""))
    assertTrue(
      envelope.endsWith(
        "\"timestamp\":\"2026-12-14T00:00:00Z\",\"title\":\"He said \\\"hi\\\"\\n/nice\"}],\"nodeId\":\"n1\"," +
          "\"publicKey\":\"$publicKeyB64\",\"schema\":\"popopx.channels.v1\"}",
      ),
    )
    // `/` inside a URL must stay raw — the `.withoutEscapingSlashes` half of the canonical form.
    assertTrue(envelope.contains("https://cdn.example/ch/1/0.bin"))
    assertTrue(!envelope.contains("\\/"))
  }

  // MARK: Ingest

  @Test
  fun honestEnvelopeIngestsAndOpens() {
    val plaintext = randomBytes(4096 - 16)
    val video = mintVideo(plaintext)
    val feed = mintFeed(listOf(video), "2026-12-14T10:00:00Z")

    val stored = assertIs<PopopxChannelsApply.Stored>(
      PopopxChannelsWire.ingest(envelopeJson(feed), null, 1_000L),
    )
    assertEquals(1, stored.snapshot.videos.size)
    assertEquals(publicKeyB64, stored.snapshot.publicKey)

    val opened = assertIs<PopopxShardVerdict.Opened>(
      PopopxShardPipeline.open(video, video.shards[0], ciphertexts.getValue(video.id), publicKey),
    )
    assertTrue(opened.plaintext.contentEquals(plaintext))
  }

  @Test
  fun unicodeAndEscapesSurviveTheRoundTrip() {
    val title = "标題 \"q\" \\ \u0001 \uD83C\uDFA5"
    val video = mintVideo(randomBytes(64), title = title)
    val stored = assertIs<PopopxChannelsApply.Stored>(
      PopopxChannelsWire.ingest(envelopeJson(mintFeed(listOf(video), "2026-12-14T10:00:00Z")), null, 1_000L),
    )
    assertEquals(title, stored.snapshot.videos[0].title)
  }

  @Test
  fun aLaterEnvelopeMustBeStrictlyNewer() {
    val video = mintVideo(randomBytes(64))
    val first = mintFeed(listOf(video), "2026-12-14T10:00:00Z")
    val stored = assertIs<PopopxChannelsApply.Stored>(
      PopopxChannelsWire.ingest(envelopeJson(first), null, 1_000L),
    ).snapshot
    val same = assertIs<PopopxChannelsApply.Refused>(
      PopopxChannelsWire.ingest(envelopeJson(first), stored, 2_000L),
    )
    assertEquals(PopopxChannelsRefusal.STALE, same.reason)
  }

  @Test
  fun keyRotationIsRefusedAndStamped() {
    val stored = assertIs<PopopxChannelsApply.Stored>(
      PopopxChannelsWire.ingest(
        envelopeJson(mintFeed(listOf(mintVideo(randomBytes(64))), "2026-12-14T10:00:00Z")),
        null,
        1_000L,
      ),
    ).snapshot

    val (otherPrivate, otherPublic) = ed25519KeyPair()
    val otherPublicB64 = base64UrlEncode(otherPublic)
    val forgedVideo = mintVideo(randomBytes(64), privateKey = otherPrivate, publicKeyB64 = otherPublicB64)
    val rotated = assertIs<PopopxChannelsApply.Refused>(
      PopopxChannelsWire.ingest(
        envelopeJson(mintFeed(listOf(forgedVideo), "2026-12-14T11:00:00Z", otherPrivate, otherPublicB64)),
        stored,
        2_000L,
      ),
    )
    assertEquals(PopopxChannelsRefusal.KEY_MISMATCH, rotated.reason)
    assertEquals(2_000L, rotated.state?.keyChangedAtMs)
  }

  // MARK: Tampering

  @Test
  fun aRenamedVideoIsRefused() {
    val video = mintVideo(randomBytes(64))
    val feed = mintFeed(listOf(video), "2026-12-14T10:00:00Z")
    // Plain edit: the digest gate fires first.
    val renamed = feed.copy(videos = listOf(video.copy(title = "something else")))
    val verdict = assertIs<PopopxChannelsVerdict.Refused>(PopopxChannelsWire.verify(renamed, null, null))
    assertEquals(PopopxChannelsRefusal.VIDEO_DIGEST, verdict.reason)

    // The attacker recomputes the digest — and still cannot sign: the signature gate holds.
    val forged = video.copy(title = "something else")
    val resigned = forged.copy(sha256 = sha256Hex(PopopxChannelsWire.canonicalVideoBody(forged)))
    val forgedFeed = feed.copy(videos = listOf(resigned))
    val signatureVerdict = assertIs<PopopxChannelsVerdict.Refused>(PopopxChannelsWire.verify(forgedFeed, null, null))
    assertEquals(PopopxChannelsRefusal.VIDEO_SIGNATURE, signatureVerdict.reason)
  }

  @Test
  fun aSwappedContentKeyIsRefusedByTheVideoDigest() {
    val video = mintVideo(randomBytes(64))
    val feed = mintFeed(listOf(video), "2026-12-14T10:00:00Z")
    val swapped = feed.copy(videos = listOf(video.copy(contentKey = base64UrlEncode(randomBytes(32)))))
    val verdict = assertIs<PopopxChannelsVerdict.Refused>(PopopxChannelsWire.verify(swapped, null, null))
    assertEquals(PopopxChannelsRefusal.VIDEO_DIGEST, verdict.reason)
  }

  @Test
  fun shardPipelineRefusesEachBadInputInOrder() {
    val plaintext = randomBytes(200)
    val video = mintVideo(plaintext)
    val shard = video.shards[0]
    val ciphertext = ciphertexts.getValue(video.id)

    val oversized = assertIs<PopopxShardVerdict.Refused>(
      PopopxShardPipeline.open(video, shard, ciphertext + byteArrayOf(0), publicKey),
    )
    assertEquals(PopopxShardRefusal.SIZE, oversized.reason)

    val flipped = ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
    val digest = assertIs<PopopxShardVerdict.Refused>(
      PopopxShardPipeline.open(video, shard, flipped, publicKey),
    )
    assertEquals(PopopxShardRefusal.DIGEST, digest.reason)

    val movedIv = shard.copy(iv = base64UrlEncode(randomBytes(12)))
    val signature = assertIs<PopopxShardVerdict.Refused>(
      PopopxShardPipeline.open(video, movedIv, ciphertext, publicKey),
    )
    assertEquals(PopopxShardRefusal.SIGNATURE, signature.reason)

    val locked = video.copy(contentKey = "")
    val missingKey = assertIs<PopopxShardVerdict.Refused>(
      PopopxShardPipeline.open(locked, shard, ciphertext, publicKey),
    )
    assertEquals(PopopxShardRefusal.KEY, missingKey.reason)

    // A wrong NODE key fails the descriptor signature first — the refusal names the earlier gate.
    val wrongNodeKey = assertIs<PopopxShardVerdict.Refused>(
      PopopxShardPipeline.open(video, shard, ciphertext, randomBytes(32)),
    )
    assertEquals(PopopxShardRefusal.SIGNATURE, wrongNodeKey.reason)

    val wrongContentKey = video.copy(contentKey = base64UrlEncode(randomBytes(32)))
    val decrypt = assertIs<PopopxShardVerdict.Refused>(
      PopopxShardPipeline.open(wrongContentKey, shard, ciphertext, publicKey),
    )
    assertEquals(PopopxShardRefusal.DECRYPT, decrypt.reason)
  }

  @Test
  fun aesGcmIsTheSealedPairItClaims() {
    val key = randomBytes(32)
    val nonce = randomBytes(12)
    val plaintext = randomBytes(777)
    val sealed = assertNotNull(aesGcmSeal(key, nonce, plaintext, ByteArray(0)))
    assertTrue(assertNotNull(aesGcmOpen(key, nonce, sealed, ByteArray(0))).contentEquals(plaintext))
    val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
    assertEquals(null, aesGcmOpen(key, nonce, tampered, ByteArray(0)))
    assertEquals(null, aesGcmOpen(randomBytes(31), nonce, sealed, ByteArray(0)))
  }

  // MARK: Shape refusals

  @Test
  fun structuralDeviationsAreRefusedBeforeAnyCryptography() {
    val video = mintVideo(randomBytes(64))
    val feed = mintFeed(listOf(video), "2026-12-14T10:00:00Z")

    // Shard indices must be 0..n-1 in order; index 1 alone is not a playlist.
    val moved = video.copy(shards = listOf(video.shards[0].copy(index = 1)))
    assertEquals(PopopxChannelsRefusal.VIDEO_SHAPE, reasonOfEnvelope(feed, moved))

    val badIv = video.copy(shards = listOf(video.shards[0].copy(iv = base64UrlEncode(randomBytes(16)))))
    assertEquals(PopopxChannelsRefusal.VIDEO_SHAPE, reasonOfEnvelope(feed, badIv))

    val badKey = video.copy(contentKey = base64UrlEncode(randomBytes(16)))
    assertEquals(PopopxChannelsRefusal.VIDEO_SHAPE, reasonOfEnvelope(feed, badKey))

    val noShards = video.copy(shards = emptyList())
    assertEquals(PopopxChannelsRefusal.VIDEO_SHAPE, reasonOfEnvelope(feed, noShards))

    // And the whole file goes through the same shape gate: an envelope claiming a non-list "items".
    val wrongItems = envelopeJson(feed).decodeToString()
      .replace("\"items\":[", "\"items\":\"nope\",\"unused\":[")
    val parsed = assertIs<PopopxChannelsVerdict.Refused>(
      PopopxChannelsWire.parse(wrongItems.encodeToByteArray()),
    )
    assertEquals(PopopxChannelsRefusal.VIDEO_SHAPE, parsed.reason)
  }

  @Test
  fun artifactPredicateKeepsTheByteCeiling() {
    val name = PopopxChannelsWire.ARTIFACT_FILE_NAME
    assertTrue(PopopxChannelsWire.isArtifact(name, PopopxChannelsWire.MAXIMUM_FEED_BYTES))
    assertTrue(!PopopxChannelsWire.isArtifact(name, PopopxChannelsWire.MAXIMUM_FEED_BYTES + 1))
    assertTrue(!PopopxChannelsWire.isArtifact(name, 0L))
    assertTrue(!PopopxChannelsWire.isArtifact("Channels.json", 1L))
    assertTrue(!PopopxChannelsWire.isArtifact("feed.json", 1L))
  }

  // MARK: Builders

  /** Re-encode a feed whose ONE video was structurally replaced, then parse it: refusals must be shape-level. */
  private fun reasonOfEnvelope(
    feed: PopopxChannelsFeed,
    replacement: PopopxChannelVideo,
  ): PopopxChannelsRefusal {
    val swapped = feed.copy(videos = listOf(replacement))
    val verdict = PopopxChannelsWire.parse(envelopeJson(swapped))
    return (verdict as PopopxChannelsVerdict.Refused).reason
  }

  /** Seal a fresh content key under this class's node key; returns the signed video. */
  private fun mintVideo(
    plaintext: ByteArray,
    title: String = "First light",
    privateKey: ByteArray = this.privateKey,
    publicKeyB64: String = this.publicKeyB64,
  ): PopopxChannelVideo {
    val contentKey = randomBytes(32)
    val nonce = randomBytes(12)
    val ciphertext = assertNotNull(aesGcmSeal(contentKey, nonce, plaintext, ByteArray(0)))
    val unsignedShard = PopopxChannelShard(
      index = 0,
      url = "https://cdn.example/v/" + sha256Hex(title.encodeToByteArray()).take(12) + "/0.bin",
      bytes = ciphertext.size.toLong(),
      iv = base64UrlEncode(nonce),
      sha256 = sha256Hex(ciphertext),
      signature = "",
    )
    val shard = unsignedShard.copy(
      signature = base64UrlEncode(
        assertNotNull(ed25519Sign(privateKey, PopopxChannelsWire.canonicalShardBody(unsignedShard))),
      ),
    )
    val videoId = "video-" + sha256Hex(title.encodeToByteArray()).take(16)
    val unsignedVideo = PopopxChannelVideo(
      id = videoId,
      title = title,
      creator = "POPOPX Creator",
      timestamp = "2026-12-13T09:00:00Z",
      durationSeconds = 120,
      contentKey = base64UrlEncode(contentKey),
      shards = listOf(shard),
      sha256 = "",
      signature = "",
    )
    val video = unsignedVideo.copy(
      sha256 = sha256Hex(PopopxChannelsWire.canonicalVideoBody(unsignedVideo)),
      signature = base64UrlEncode(
        assertNotNull(ed25519Sign(privateKey, PopopxChannelsWire.canonicalVideoBody(unsignedVideo))),
      ),
    )
    ciphertexts[videoId] = ciphertext
    return video
  }

  private fun mintFeed(
    videos: List<PopopxChannelVideo>,
    generatedAt: String,
    privateKey: ByteArray = this.privateKey,
    publicKeyB64: String = this.publicKeyB64,
  ): PopopxChannelsFeed {
    val unsigned = PopopxChannelsFeed(
      schema = PopopxChannelsWire.SCHEMA_IDENTIFIER,
      generatedAt = generatedAt,
      nodeId = "node-" + publicKeyB64.take(8),
      publicKey = publicKeyB64,
      videos = videos,
      signature = "",
    )
    return unsigned.copy(
      signature = base64UrlEncode(
        assertNotNull(ed25519Sign(privateKey, PopopxChannelsWire.canonicalEnvelopeBody(unsigned))),
      ),
    )
  }

  private fun envelopeJson(feed: PopopxChannelsFeed): ByteArray {
    val obj = JsonObject(
      linkedMapOf(
        "schema" to JsonPrimitive(feed.schema),
        "generatedAt" to JsonPrimitive(feed.generatedAt),
        "nodeId" to JsonPrimitive(feed.nodeId),
        "publicKey" to JsonPrimitive(feed.publicKey),
        "items" to JsonArray(feed.videos.map { PopopxChannelsWire.encodeVideo(it) }),
        "signature" to JsonPrimitive(feed.signature),
      ),
    )
    return obj.toString().encodeToByteArray()
  }

  private companion object {
    const val DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
  }
}
