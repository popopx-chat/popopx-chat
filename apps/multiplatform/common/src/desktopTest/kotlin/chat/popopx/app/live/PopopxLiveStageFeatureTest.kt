package chat.popopx.app.live

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.hmacSha256
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.live.MultiStageController
import chat.popopx.common.live.PopopxDeterministicLocatorSink
import chat.popopx.common.live.PopopxDeterministicSegmentTransport
import chat.popopx.common.live.PopopxLiveChatMessage
import chat.popopx.common.live.PopopxLivePinnedCardModel
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveRoomSnapshot
import chat.popopx.common.live.PopopxLiveSessionConfig
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.live.PopopxLiveWire
import chat.popopx.common.live.PopopxPeerCandidate
import chat.popopx.common.live.PopopxStageAction
import chat.popopx.common.live.PopopxStageGridLayout
import chat.popopx.common.live.PopopxStageGridMode
import chat.popopx.common.live.PopopxStageMediaProfile
import chat.popopx.common.live.PopopxStageMode
import chat.popopx.common.live.PopopxStageQualityPolicy
import chat.popopx.common.live.PopopxStageResult
import chat.popopx.common.live.PopopxStageSeat
import chat.popopx.common.live.PopopxStageSnapshot
import chat.popopx.common.live.PopopxStageTrackCrypto
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import chat.popopx.common.live.PopopxVadSpeechDetector
import chat.popopx.common.transport.PopopxLiveP2PRequest
import chat.popopx.common.transport.PopopxLiveP2PResponse
import chat.popopx.common.transport.PopopxLivePlatformTransportCore
import chat.popopx.common.transport.PopopxXftpTransferRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxLiveStageFeatureTest {
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  private class BoundedHintTransport : PopopxLiveTransport, PopopxDeterministicSegmentTransport, PopopxDeterministicLocatorSink {
    val frames = ArrayList<PopopxLiveTransportFrame>()
    @Volatile
    var uploads = 0

    override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
      synchronized(frames) { frames.add(frame) }
    }

    override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? = null

    override suspend fun downloadSegment(locator: String): ByteArray? = null

    override suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String {
      val locator = "popopx-xftp:" + "x".repeat(200) + "?n=$uploads"
      uploads += 1
      return locator
    }

    override suspend fun downloadSegmentAt(address: String): ByteArray? = null

    override fun registerDeterministicLocator(address: String, locator: String) = Unit
  }

  @Test
  fun stateHeartbeatStaysInlineAndHintBatchesCarryLatestTrackLocators() = runBlocking {
    val transport = BoundedHintTransport()
    var now = 100_000L
    val hub = PopopxLiveRoomHub(nowMs = { now }, transport = transport)
    val config = PopopxLiveSessionConfig(
      sessionId = "bounded-room",
      title = "Bounded Room",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "#42",
      groupId = 42L,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    val contentKey = ByteArray(32) { 7 }
    assertNotNull(hub.startLive(config, contentKey))
    for (i in 0 until 16) {
      val message = PopopxLiveChatMessage(
        messageId = "msg-$i",
        sessionId = config.sessionId,
        senderId = "viewer.$i",
        senderName = "Viewer $i",
        text = "z".repeat(120),
        createdAtMs = now + i,
      )
      val encoded = assertNotNull(PopopxLiveWire.encodeChatMessage(message, contentKey))
      hub.onTransportFrame(
        PopopxLiveTransportFrame(
          op = "chat",
          sessionId = config.sessionId,
          origin = "remote",
          payload = encoded,
          frameId = "chat-$i",
          sentAtMs = now + i,
        ),
      )
    }
    for (i in 1..5) {
      assertNotNull(hub.inviteStageSpeaker(config.sessionId, "guest-$i", "Guest $i", now))
    }
    assertNotNull(hub.joinLive(config.sessionId, "viewer-1", "Viewer One", now))
    hub.publishHostSegment(config.sessionId, "main-segment".encodeToByteArray(), now)
    assertTrue(hub.publishStageSpeakerSegment(config.sessionId, "host-1", "host-segment".encodeToByteArray(), now))
    for (i in 1..5) {
      assertTrue(hub.publishStageSpeakerSegment(config.sessionId, "guest-$i", "guest-seg-$i".encodeToByteArray(), now))
    }
    withTimeout(5_000L) {
      while (transport.uploads < 7) delay(10L)
    }
    withTimeout(5_000L) {
      while (synchronized(transport.frames) { transport.frames.count { it.op == "hint" } } < 7) delay(10L)
    }
    delay(100L)
    now += PopopxLiveRoomHub.HEARTBEAT_INTERVAL_MS + 1L
    assertNotNull(hub.tick(config.sessionId, now))
    val frames = synchronized(transport.frames) { transport.frames.toList() }
    val hintFrames = frames.filter { it.op == "hint" }
    assertTrue(hintFrames.size >= 7)
    assertTrue(
      hintFrames.zipWithNext().all { (a, b) -> b.seq > a.seq && b.timestampMs >= a.timestampMs },
    )
    assertTrue(
      hintFrames.all {
        PopopxLiveTransportWire.encodeFrame(it).length <= PopopxLiveRoomHub.HINT_FRAME_CHAR_BUDGET
      },
    )
    val batchHints = hintFrames.flatMap { hintFrame ->
      assertNotNull(
        PopopxLiveTransportWire.openHints(contentKey, config.sessionId, hintFrame.payload),
      ).hints
    }
    val batchTrackIds = batchHints.map { it.trackId }.toSet()
    assertTrue("main" in batchTrackIds)
    for (i in 1..5) {
      assertTrue("stage:guest-$i" in batchTrackIds)
    }
    assertTrue("stage:host-1" in batchTrackIds)
    assertTrue(
      batchHints.all {
        it.address.length == 64 && it.locator.startsWith("popopx-xftp:") && it.locator.length > 200
      },
    )
    val stateFrames = frames.filter { it.op == "state" }
    assertTrue(stateFrames.isNotEmpty())
    assertTrue(
      stateFrames.all {
        PopopxLiveTransportWire.encodeFrame(it).length <= PopopxLiveRoomHub.STATE_FRAME_CHAR_BUDGET
      },
    )
    val finalState = assertNotNull(
      PopopxLiveTransportWire.openState(contentKey, config.sessionId, stateFrames.last().payload),
    )
    assertTrue(finalState.messages.isNotEmpty())
    assertTrue(finalState.stage?.seats?.size == 6)

    val hints = finalState.locatorHints
    assertTrue(hints.isNotEmpty())
    assertTrue(hints.size <= PopopxLiveRoomHub.MAX_HINTS_PER_STATE)
    assertTrue(hints.any { it.trackId == "main" })
    val trackIds = hints.map { it.trackId }.toSet()
    for (i in 1..5) {
      assertTrue("stage:guest-$i" in trackIds)
    }
    assertTrue("stage:host-1" in trackIds)
    assertTrue(hints.all { it.address.length == 64 && it.locator.startsWith("popopx-xftp:") && it.locator.length > 200 })
    assertEquals(hints.size, hints.map { it.address }.toSet().size)
  }

  @Test
  fun hostDownloadsRemoteSpeakerStageTrackFromLocatorAction() = runBlocking {
    class MemoryDeterministicTransport : PopopxLiveTransport, PopopxDeterministicSegmentTransport, PopopxDeterministicLocatorSink {
      val frames = ArrayList<PopopxLiveTransportFrame>()
      val objects = LinkedHashMap<String, ByteArray>()
      val locators = LinkedHashMap<String, String>()
      @Volatile
      var uploads = 0

      override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
        synchronized(frames) { frames.add(frame) }
      }

      override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? = null

      override suspend fun downloadSegment(locator: String): ByteArray? = null

      override suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String {
        val locator = "popopx-xftp:stage-$uploads"
        uploads += 1
        synchronized(this) {
          objects[address] = ciphertext.copyOf()
          locators[address] = locator
          registerDeterministicLocator(address, locator)
        }
        return locator
      }

      override suspend fun downloadSegmentAt(address: String): ByteArray? =
        synchronized(this) { objects[address]?.copyOf() }

      override fun hasSegmentAt(address: String): Boolean = synchronized(this) { locators.containsKey(address) }

      override fun registerDeterministicLocator(address: String, locator: String) {
        synchronized(this) { locators[address] = locator }
      }
    }

    val transport = MemoryDeterministicTransport()
    var now = 200_000L
    val host = PopopxLiveRoomHub(nowMs = { now }, transport = transport, localPeerId = "host-peer")
    val config = PopopxLiveSessionConfig(
      sessionId = "host-stage-download",
      title = "Host Download",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "#42",
      groupId = 42L,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    assertNotNull(host.startLive(config, ByteArray(32) { 5 }))
    val announce = synchronized(transport.frames) { transport.frames.first { it.op == "announce" } }
    val remote = PopopxLiveRoomHub(nowMs = { now }, transport = transport, localPeerId = "viewer-peer")
    assertNotNull(remote.onTransportFrame(announce), "remote should accept signed announcement")
    assertNotNull(remote.joinLive(config.sessionId, "viewer-1", "Guest One", now))
    val joinFrame = synchronized(transport.frames) { transport.frames.last { it.op == "join" } }
    assertNotNull(host.onTransportFrame(joinFrame))
    assertNotNull(host.inviteStageSpeaker(config.sessionId, "viewer-1", "Guest One", now))
    val stateFrame = synchronized(transport.frames) { transport.frames.last { it.op == "state" } }
    assertNotNull(remote.onTransportFrame(stateFrame))
    val plaintext = "remote-stage-track-0".encodeToByteArray()
    assertTrue(remote.publishStageSpeakerSegment(config.sessionId, "viewer-1", plaintext, now))
    withTimeout(5_000L) {
      while (synchronized(transport.frames) { transport.frames.none { it.op == "stage" } }) delay(10L)
    }
    val stageFrame = synchronized(transport.frames) { transport.frames.last { it.op == "stage" } }
    assertNotNull(host.onTransportFrame(stageFrame))
    assertTrue(host.hasStageSegmentLocator(config.sessionId, "viewer-1", 0))
    val opened = host.openStageSpeakerSegmentSuspend(config.sessionId, "host-1", "viewer-1", 0)
    val openedOk = assertIs<PopopxSegmentOpenResult.Opened>(opened)
    assertTrue(openedOk.plaintext.contentEquals(plaintext))
  }

  @Test
  fun remoteStageSpeechFramesAreRateLimitedForNoisyVadTransitions() {
    val transport = BoundedHintTransport()
    var now = 300_000L
    val sessionId = "stage-speech-rate"
    val config = PopopxLiveSessionConfig(
      sessionId = sessionId,
      title = "Speech Rate",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "#42",
      groupId = 42L,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    val host = PopopxLiveRoomHub(nowMs = { now }, transport = transport, localPeerId = "host-peer")
    assertNotNull(host.startLive(config, ByteArray(32) { 3 }))
    val announce = synchronized(transport.frames) { transport.frames.first { it.op == "announce" } }
    val remote = PopopxLiveRoomHub(nowMs = { now }, transport = transport, localPeerId = "viewer-peer")
    assertNotNull(remote.onTransportFrame(announce))
    assertNotNull(remote.joinLive(sessionId, "viewer-1", "Guest One", now))
    val joinFrame = synchronized(transport.frames) { transport.frames.last { it.op == "join" } }
    assertNotNull(host.onTransportFrame(joinFrame))
    assertNotNull(host.inviteStageSpeaker(sessionId, "viewer-1", "Guest One", now))
    val stateFrame = synchronized(transport.frames) { transport.frames.last { it.op == "state" } }
    assertNotNull(remote.onTransportFrame(stateFrame))
    val before = synchronized(transport.frames) { transport.frames.count { it.op == "stage" } }
    for (i in 0 until 35) {
      now += 60L
      val energy = if (i % 2 == 0) -15.0 else -55.0
      assertNotNull(remote.observeStageAudioEnergy(sessionId, "viewer-1", energy, now))
    }
    val sent = synchronized(transport.frames) { transport.frames.count { it.op == "stage" } } - before
    assertEquals(2, sent)
  }

  @Test
  fun multiStageControllerHandlesSeatRequestInviteRemoveMuteAndModeSwitch() {
    val root = ByteArray(32) { 1 }
    val stage = MultiStageController(roomId = "room-1", roomRootKey = root, hostId = "host")
    assertEquals(PopopxStageMode.MEETING, stage.mode)
    assertEquals(6, stage.snapshot().maxSpeakers)

    assertIs<PopopxStageResult.Admitted>(stage.joinStage("host", "Host", isHost = true, atMs = 100))
    assertEquals("host", stage.activeSpeakerId)
    assertEquals(1, stage.seatCount)
    assertIs<PopopxStageResult.Updated>(stage.joinStage("host", "Host again", atMs = 110))
    assertEquals(1, stage.seatCount)

    assertIs<PopopxStageResult.Raised>(stage.requestStage("guest-a", "Alice", atMs = 200))
    assertEquals(listOf("guest-a"), stage.raisedHands.map { it.viewerId })
    assertIs<PopopxStageResult.Admitted>(stage.approveRaisedHand("guest-a", atMs = 300))
    assertTrue(stage.raisedHands.isEmpty())
    assertEquals(2, stage.seatCount)
    assertIs<PopopxStageResult.Rejected>(stage.approveRaisedHand("guest-a", atMs = 301))

    assertIs<PopopxStageResult.Raised>(stage.raiseHand("guest-b", "Bob", atMs = 310))
    assertTrue(stage.declineRaisedHand("guest-b"))
    assertFalse(stage.declineRaisedHand("guest-b"))
    assertNull(stage.seat("guest-b"))

    assertIs<PopopxStageResult.Admitted>(stage.inviteSpeaker("guest-c", "Cara", atMs = 320))
    val autoAdmitted = stage.requestStage("guest-d", "Dan", atMs = 330, autoAdmit = true)
    assertIs<PopopxStageResult.Admitted>(autoAdmitted)
    assertTrue(stage.raisedHands.isEmpty())
    assertIs<PopopxStageResult.Admitted>(stage.inviteSpeaker("guest-e", "Eve", atMs = 340))
    assertIs<PopopxStageResult.Admitted>(stage.inviteSpeaker("guest-f", "Finn", atMs = 350))
    assertTrue(stage.isFull)
    assertEquals(6, stage.seatCount)

    val full = stage.inviteSpeaker("guest-g", "Gina", atMs = 360)
    assertIs<PopopxStageResult.Rejected>(full)
    assertEquals("stage full", full.reason)
    assertIs<PopopxStageResult.Raised>(stage.raiseHand("guest-g", "Gina", atMs = 370))
    assertIs<PopopxStageResult.Rejected>(stage.approveRaisedHand("guest-g", atMs = 380))
    assertEquals(listOf("guest-g"), stage.raisedHands.map { it.viewerId })

    assertIs<PopopxStageResult.Removed>(stage.removeSpeaker("guest-f", atMs = 390))
    assertEquals(5, stage.seatCount)
    assertNull(stage.seat("guest-f"))

    assertIs<PopopxStageResult.Updated>(stage.setMicMuted("guest-a", true, atMs = 400))
    assertTrue(assertNotNull(stage.seat("guest-a")).micMuted)
    assertIs<PopopxStageResult.Updated>(stage.toggleMic("guest-a", atMs = 410))
    assertFalse(assertNotNull(stage.seat("guest-a")).micMuted)
    assertIs<PopopxStageResult.Updated>(stage.toggleCamera("guest-a", atMs = 420))
    assertFalse(assertNotNull(stage.seat("guest-a")).cameraEnabled)
    assertIs<PopopxStageResult.Rejected>(stage.toggleMic("ghost", atMs = 421))

    assertTrue(stage.focus("guest-a"))
    assertFalse(stage.focus("unknown"))
    assertEquals("guest-a", stage.snapshot().focusedSpeakerId)
    assertEquals("guest-a", PopopxStageGridLayout.orderedSeats(stage.snapshot()).first().speakerId)

    assertTrue(stage.switchMode(PopopxStageMode.MULTI_SPEAKER_LIVE, atMs = 500))
    assertFalse(stage.switchMode(PopopxStageMode.MULTI_SPEAKER_LIVE, atMs = 510))
    assertEquals(PopopxStageMode.MULTI_SPEAKER_LIVE, stage.snapshot().resolvedMode)

    assertIs<PopopxStageResult.Removed>(stage.leaveStage("host", atMs = 600))
    assertEquals(4, stage.seatCount)
    val promoted = stage.activeSpeakerId
    assertTrue(promoted.isNotBlank() && promoted != "host")
    assertTrue(assertNotNull(stage.seat(promoted)).speaking)
    assertIs<PopopxStageResult.Rejected>(stage.leaveStage("ghost"))

    val mirrored = MultiStageController(roomId = "room-1", roomRootKey = root, hostId = "host")
    mirrored.applyRemoteSnapshot(stage.snapshot(atMs = 700))
    assertEquals(stage.seatCount, mirrored.seatCount)
    assertEquals(stage.activeSpeakerId, mirrored.activeSpeakerId)
    assertEquals(stage.focusedSpeakerId, mirrored.focusedSpeakerId)
    assertEquals(stage.mode, mirrored.mode)
  }

  @Test
  fun stageSeatCapClampsBetweenFourAndSixSpeakers() {
    val root = ByteArray(32) { 2 }
    val four = MultiStageController(roomId = "small", roomRootKey = root, hostId = "h", maxSpeakers = 1)
    for (i in 1..4) {
      assertIs<PopopxStageResult.Admitted>(four.joinStage("s$i", "S$i", atMs = i.toLong()))
    }
    assertEquals(4, four.seatCount)
    assertEquals(4, four.snapshot().maxSpeakers)
    assertTrue(four.isFull)
    assertIs<PopopxStageResult.Rejected>(four.joinStage("s5", "S5", atMs = 5L))

    val six = MultiStageController(roomId = "large", roomRootKey = root, hostId = "h", maxSpeakers = 9)
    assertEquals(6, six.snapshot().maxSpeakers)
  }

  @Test
  fun vadActiveSpeakerSwitches480pAnd240pWithHoldAndCameraOffUses24kAudio() {
    assertEquals(480, PopopxStageMediaProfile.MAIN_480P.width)
    assertEquals(600_000, PopopxStageMediaProfile.MAIN_480P.videoBitrateBps)
    assertEquals(240, PopopxStageMediaProfile.MINI_240P.width)
    assertEquals(220_000, PopopxStageMediaProfile.MINI_240P.videoBitrateBps)
    assertTrue(PopopxStageMediaProfile.MINI_240P.ultraSaver)
    assertEquals(0, PopopxStageMediaProfile.AUDIO_ONLY_24K.videoBitrateBps)
    assertEquals(24_000, PopopxStageMediaProfile.AUDIO_ONLY_24K.audioBitrateBps)
    assertFalse(PopopxStageMediaProfile.AUDIO_ONLY_24K.cameraEnabled)
    assertEquals(
      PopopxStageMediaProfile.MAIN_720P,
      PopopxStageQualityPolicy.profileFor(cameraEnabled = true, isActiveSpeaker = true, prefer720p = true),
    )
    assertEquals(
      PopopxStageMediaProfile.AUDIO_ONLY_24K,
      PopopxStageQualityPolicy.profileFor(cameraEnabled = false, isActiveSpeaker = true, prefer720p = true),
    )
    assertEquals(
      PopopxStageMediaProfile.MAIN_720P,
      PopopxStageSeat("s", speaking = true, cameraEnabled = true, preferredMainWire = "720p").effectiveProfile,
    )
    assertEquals(
      PopopxStageMediaProfile.AUDIO_ONLY_24K,
      PopopxStageSeat("s", speaking = true, cameraEnabled = false).effectiveProfile,
    )

    val detector = PopopxVadSpeechDetector()
    assertEquals(-45.0, PopopxStageQualityPolicy.SPEECH_THRESHOLD_DBFS)
    assertEquals(600L, PopopxStageQualityPolicy.ACTIVE_HOLD_MS)
    assertEquals(-100.0, detector.energyDbfs(ShortArray(0)))
    assertEquals(-100.0, detector.energyDbfs(ShortArray(160)))
    assertFalse(detector.isSpeech(ShortArray(160)))
    assertTrue(detector.isSpeechEnergy(-45.0))
    assertFalse(detector.isSpeechEnergy(-45.01))
    val loud = ShortArray(320) { if (it % 2 == 0) 8_000.toShort() else (-8_000).toShort() }
    val quiet = ShortArray(320) { if (it % 2 == 0) 8.toShort() else (-8).toShort() }
    assertTrue(detector.isSpeech(loud))
    assertTrue(detector.energyDbfs(loud) > -20.0)
    assertFalse(detector.isSpeech(quiet))
    assertTrue(detector.energyDbfs(quiet) < -60.0)

    val stage = MultiStageController(roomId = "room-1", roomRootKey = ByteArray(32) { 3 }, hostId = "host")
    stage.joinStage("host", "Host", isHost = true, atMs = 0)
    stage.joinStage("guest-a", "Alice", atMs = 100)
    assertEquals("host", stage.activeSpeakerId)
    assertEquals(PopopxStageMediaProfile.MAIN_480P, stage.profileFor("host"))
    assertEquals(PopopxStageMediaProfile.MINI_240P, stage.profileFor("guest-a"))
    assertTrue(assertNotNull(stage.profileFor("guest-a")).ultraSaver)

    assertEquals(PopopxStageMediaProfile.MAIN_480P, stage.profileAfterAudioFrame("guest-a", loud, 1_000))
    assertEquals("guest-a", stage.activeSpeakerId)
    assertEquals(PopopxStageMediaProfile.MINI_240P, stage.profileFor("host"))
    assertEquals(PopopxStageMediaProfile.MINI_240P, stage.profileAfterAudioFrame("host", loud, 1_200))
    assertEquals("guest-a", stage.activeSpeakerId)

    stage.setPrefer720p(true)
    assertEquals(PopopxStageMediaProfile.MAIN_720P, stage.profileFor("guest-a"))
    assertEquals(PopopxStageMediaProfile.MINI_240P, stage.profileFor("host"))
    assertEquals("720p", stage.snapshot().seats.first { it.speakerId == "guest-a" }.preferredMainWire)
    stage.setPrefer720p(false)
    assertEquals(PopopxStageMediaProfile.MAIN_480P, stage.profileFor("guest-a"))

    assertEquals(PopopxStageMediaProfile.MAIN_480P, stage.profileAfterAudioFrame("host", loud, 1_700))
    assertEquals("host", stage.activeSpeakerId)
    assertEquals(PopopxStageMediaProfile.MINI_240P, stage.profileFor("guest-a"))

    assertIs<PopopxStageResult.Updated>(stage.setCameraEnabled("guest-a", false, atMs = 1_800))
    assertEquals(PopopxStageMediaProfile.AUDIO_ONLY_24K, stage.profileFor("guest-a"))
    assertEquals(24_000, assertNotNull(stage.profileFor("guest-a")).audioBitrateBps)
    assertEquals(PopopxStageMediaProfile.MAIN_480P, stage.profileFor("host"))

    assertEquals(PopopxStageMediaProfile.AUDIO_ONLY_24K, stage.profileAfterAudioFrame("guest-a", loud, 2_500))
    assertEquals("guest-a", stage.activeSpeakerId)
    assertEquals(PopopxStageMediaProfile.MINI_240P, stage.profileFor("host"))

    assertIs<PopopxStageResult.Updated>(stage.setMicMuted("guest-a", true, atMs = 2_600))
    assertEquals(-100.0, assertNotNull(stage.seat("guest-a")).energyDbfs)
    assertEquals(PopopxStageMediaProfile.MAIN_480P, stage.profileAfterAudioFrame("host", loud, 2_700))
    assertEquals("host", stage.activeSpeakerId)
    assertEquals(PopopxStageMediaProfile.AUDIO_ONLY_24K, stage.profileFor("guest-a"))

    val mutedGuest = stage.observeAudioFrame("guest-a", loud, 3_400)
    assertEquals("host", mutedGuest)
    assertEquals("host", stage.activeSpeakerId)
  }

  @Test
  fun stageTrackCryptoDerivesHmacVectorsAndSealsIsolatedPerSpeakerAndSeq() {
    val root = ByteArray(32) { it.toByte() }
    assertEquals(
      "ffd27efec1d756354b0e517455bc484f67c63c70c34a7441709a1bd2616d90a2",
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "host", 0),
    )
    assertEquals(
      "6c84d1463194222b1b5d56b3ef24061cadfad992776c23977d1dede03658b8de",
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "host", 1),
    )
    assertEquals(
      "2efe505854f48388db95c64fcf2c3c10c4ea1068f46ddd4888d73ea0eff74a3d",
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "guest-a", 0),
    )
    assertEquals(
      "f3179b263abed51d7fd30c08094c1dc7b70a15acc4bcc0ef57ea53535914ad4b",
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-2", "host", 0),
    )
    val message = PopopxStageTrackCrypto.seqMessage("room-1", "host", 258)
    assertEquals("room-1host".encodeToByteArray().size + 8, message.size)
    assertEquals(listOf(0, 0, 0, 0, 0, 0, 1, 2), message.takeLast(8).map { it.toInt() and 0xff })
    assertEquals(
      hexEncode(assertNotNull(hmacSha256(root, message))),
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "host", 258),
    )
    assertEquals(64, assertNotNull(PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "host", 0)).length)
    val addresses = listOf(
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "host", 0),
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "host", 1),
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "guest-a", 0),
      PopopxStageTrackCrypto.deriveTrackAddress(root, "room-2", "host", 0),
    ).toSet()
    assertEquals(4, addresses.size)
    assertNull(PopopxStageTrackCrypto.deriveTrackAddress(ByteArray(31), "room-1", "host", 0))
    assertNull(PopopxStageTrackCrypto.deriveTrackAddress(root, "", "host", 0))
    assertNull(PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "", 0))
    assertNull(PopopxStageTrackCrypto.deriveTrackAddress(root, "room-1", "host", -1))

    val plaintext = "encrypted-stage-frame".encodeToByteArray()
    val envelope = assertNotNull(PopopxStageTrackCrypto.seal(root, "room-1", "host", 0, plaintext))
    assertTrue(envelope.size > PopopxStageTrackCrypto.INTEGRITY_MAC_BYTES + 16)
    assertEquals(32, PopopxStageTrackCrypto.INTEGRITY_MAC_BYTES)
    assertTrue(PopopxStageTrackCrypto.verifyIntegrity(root, "room-1", "host", 0, envelope))
    assertTrue(
      assertNotNull(PopopxStageTrackCrypto.open(root, "room-1", "host", 0, envelope)).contentEquals(plaintext),
    )
    assertFalse(PopopxStageTrackCrypto.verifyIntegrity(root, "room-1", "host", 1, envelope))
    assertNull(PopopxStageTrackCrypto.open(root, "room-1", "host", 1, envelope))
    assertNull(PopopxStageTrackCrypto.open(root, "room-1", "guest-a", 0, envelope))
    assertNull(PopopxStageTrackCrypto.open(root, "room-2", "host", 0, envelope))
    assertNull(PopopxStageTrackCrypto.open(ByteArray(32) { 9 }, "room-1", "host", 0, envelope))

    val flippedMac = envelope.copyOf()
    flippedMac[0] = (flippedMac[0].toInt() xor 1).toByte()
    assertFalse(PopopxStageTrackCrypto.verifyIntegrity(root, "room-1", "host", 0, flippedMac))
    assertNull(PopopxStageTrackCrypto.open(root, "room-1", "host", 0, flippedMac))
    val flippedBody = envelope.copyOf()
    flippedBody[40] = (flippedBody[40].toInt() xor 1).toByte()
    assertFalse(PopopxStageTrackCrypto.verifyIntegrity(root, "room-1", "host", 0, flippedBody))
    assertNull(PopopxStageTrackCrypto.open(root, "room-1", "host", 0, flippedBody))

    assertNull(PopopxStageTrackCrypto.seal(ByteArray(31), "room-1", "host", 0, plaintext))
    assertNull(PopopxStageTrackCrypto.seal(root, "", "host", 0, plaintext))
    assertNull(PopopxStageTrackCrypto.seal(root, "room-1", "", 0, plaintext))
    assertNull(PopopxStageTrackCrypto.seal(root, "room-1", "host", -1, plaintext))
    assertFalse(PopopxStageTrackCrypto.verifyIntegrity(root, "room-1", "host", 0, ByteArray(10)))
  }

  @Test
  fun stageControllerKeepsIndependentSeatTracksPoolsAndSeedQuotas() {
    val root = ByteArray(32) { 3 }
    val stage = MultiStageController(roomId = "room-1", roomRootKey = root, hostId = "host")
    stage.joinStage("host", "Host", isHost = true, atMs = 1)
    stage.joinStage("guest-a", "Alice", atMs = 2)
    stage.joinStage("guest-b", "Bob", atMs = 3)
    stage.joinStage("guest-c", "Cara", atMs = 4)

    val envA0 = assertNotNull(stage.sealTrackSegment("guest-a", 0, "a0".encodeToByteArray()))
    val envB0 = assertNotNull(stage.sealTrackSegment("guest-b", 0, "b0".encodeToByteArray()))
    assertFalse(envA0.contentEquals(envB0))
    assertTrue(stage.putTrackSegment("guest-a", 0, envA0))
    assertTrue(stage.putTrackSegment("guest-b", 0, envB0))
    assertTrue(assertNotNull(stage.getTrackSegment("guest-a", 0)).contentEquals(envA0))
    assertTrue(assertNotNull(stage.seatSegmentForPeer("guest-b", 0)).contentEquals(envB0))
    assertNull(stage.getTrackSegment("guest-a", 1))
    assertTrue(stage.verifyTrackIntegrity("guest-a", 0, envA0))
    assertFalse(stage.verifyTrackIntegrity("guest-b", 0, envA0))
    assertEquals("a0", assertNotNull(stage.openTrackSegment("guest-a", 0, envA0)).decodeToString())
    assertNull(stage.openTrackSegment("guest-b", 0, envA0))
    assertEquals(64, assertNotNull(stage.trackAddress("guest-a", 0)).length)
    assertTrue(stage.trackAddress("guest-a", 0) != stage.trackAddress("guest-b", 0))
    assertTrue(stage.trackAddress("guest-a", 0) != stage.trackAddress("guest-a", 1))

    assertEquals(100, stage.seatSeedQuota("host"))
    assertEquals(100, stage.seatSeedQuota("guest-a"))
    assertEquals(50, stage.recordSeatP2POutcome("guest-a", hit = true))
    assertEquals(20, stage.recordSeatP2POutcome("guest-a", hit = true))
    assertEquals(20, stage.recordSeatP2POutcome("guest-a", hit = true))
    assertEquals(20, stage.seatSeedQuota("guest-a"))
    assertEquals(100, stage.seatSeedQuota("guest-b"))
    assertEquals(100, stage.seatSeedQuota("host"))
    assertEquals(100, stage.recordSeatP2POutcome("guest-a", hit = false))
    assertEquals(100, stage.seatSeedQuota("guest-a"))

    assertEquals(50, stage.recordSeatP2POutcome("guest-c", hit = true))
    assertEquals(20, stage.recordSeatP2POutcome("guest-c", hit = true))
    assertEquals(20, stage.seatSeedQuota("guest-c"))
    val candidates = (1..120).map {
      PopopxPeerCandidate(peerId = "peer-$it", canServe = true, lastSeenMs = it.toLong())
    }
    assertEquals(100, stage.selectSeatSeeds("guest-b", candidates).size)
    assertEquals(20, stage.selectSeatSeeds("guest-c", candidates).size)
    assertEquals(100, stage.selectSeatSeeds("host", candidates).size)
  }

  @Test
  fun stageTrackPoolServesOlderSeqToPeerAfterBurstyPublishes() {
    val transport = BoundedHintTransport()
    val hub = PopopxLiveRoomHub(nowMs = { 70_000L }, transport = transport)
    val sessionId = "stage-p2p-burst"
    val config = PopopxLiveSessionConfig(
      sessionId = sessionId,
      title = "Burst Stage",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "42",
      groupId = 42L,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    assertNotNull(hub.startLive(config, ByteArray(32) { 5 }))
    for (seq in 0 until 30) {
      assertTrue(hub.publishStageSpeakerSegment(sessionId, "host-1", "seg-$seq".encodeToByteArray(), 70_000L))
    }
    val announceFrame = synchronized(transport.frames) { transport.frames.first { it.op == "announce" } }
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announceFrame))
    assertTrue(announcement.deterministic)
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    val viewerStage = MultiStageController(roomId = sessionId, roomRootKey = root, hostId = "host-1")
    val address = assertNotNull(viewerStage.trackAddress("host-1", 0))
    val served = assertNotNull(hub.segmentForPeerAddress(sessionId, 0, address, "host-1"))
    assertEquals("seg-0", assertNotNull(viewerStage.openTrackSegment("host-1", 0, served)).decodeToString())
    assertNull(hub.segmentForPeerAddress(sessionId, 0, address, "guest-9"))
    assertNull(hub.segmentForPeerAddress(sessionId, 0, "f".repeat(64), "host-1"))
  }

  @Test
  fun stageGridLayoutPicksFullSplitQuadAndMainStripModes() {
    assertEquals(PopopxStageGridMode.FULL, PopopxStageGridLayout.modeFor(0))
    assertEquals(PopopxStageGridMode.FULL, PopopxStageGridLayout.modeFor(1))
    assertEquals(PopopxStageGridMode.SPLIT, PopopxStageGridLayout.modeFor(2))
    assertEquals(PopopxStageGridMode.QUAD, PopopxStageGridLayout.modeFor(3))
    assertEquals(PopopxStageGridMode.QUAD, PopopxStageGridLayout.modeFor(4))
    assertEquals(PopopxStageGridMode.MAIN_STRIP, PopopxStageGridLayout.modeFor(5))
    assertEquals(PopopxStageGridMode.MAIN_STRIP, PopopxStageGridLayout.modeFor(6))

    val seats = listOf(
      PopopxStageSeat("a", "Alice", joinedAtMs = 10),
      PopopxStageSeat("b", "Bob", joinedAtMs = 20),
      PopopxStageSeat("c", "Cara", joinedAtMs = 30),
      PopopxStageSeat("d", "Dan", joinedAtMs = 40),
    )
    val activeOnly = PopopxStageSnapshot(seats = seats, activeSpeakerId = "c")
    assertEquals(listOf("c", "a", "b", "d"), PopopxStageGridLayout.orderedSeats(activeOnly).map { it.speakerId })
    val focused = PopopxStageSnapshot(seats = seats, activeSpeakerId = "c", focusedSpeakerId = "d")
    assertEquals(listOf("d", "c", "a", "b"), PopopxStageGridLayout.orderedSeats(focused).map { it.speakerId })
  }

  @Test
  fun pinnedGroupCardTracksActiveRoomsTargetsAndSpeakerInitials() {
    assertEquals("A", PopopxLivePinnedCardModel.initialOf("alice"))
    assertEquals("B", PopopxLivePinnedCardModel.initialOf("  bob"))
    assertEquals("?", PopopxLivePinnedCardModel.initialOf("   "))

    val config = PopopxLiveSessionConfig(
      sessionId = "group-live-1",
      title = "Team Sync",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "42",
      groupId = 42L,
      stageMode = PopopxStageMode.MEETING.wireValue,
      requiresPoints = true,
      entrancePoints = 25,
    )
    val stage = PopopxStageSnapshot(
      mode = PopopxStageMode.MEETING.wireValue,
      maxSpeakers = 6,
      seats = listOf(
        PopopxStageSeat("host-1", "Host One", isHost = true, speaking = true, joinedAtMs = 1),
        PopopxStageSeat("guest-a", "alice", joinedAtMs = 2),
        PopopxStageSeat("guest-b", "bob", joinedAtMs = 3),
        PopopxStageSeat("guest-c", "cara", joinedAtMs = 4),
        PopopxStageSeat("guest-d", "dan", joinedAtMs = 5),
      ),
      activeSpeakerId = "host-1",
      focusedSpeakerId = "host-1",
    )
    val active = PopopxLiveRoomSnapshot(
      config = config,
      active = true,
      viewerCount = 7,
      stage = stage,
    )
    val card = assertNotNull(PopopxLivePinnedCardModel.from(active))
    assertEquals("group-live-1", card.sessionId)
    assertEquals("Team Sync", card.title)
    assertEquals("Host One", card.hostName)
    assertEquals("H", card.hostInitial)
    assertEquals(listOf("A", "B", "C"), card.speakerInitials)
    assertEquals(5, card.seatCount)
    assertEquals(7, card.viewerCount)
    assertEquals(25, card.entrancePoints)
    assertEquals(PopopxStageMode.MEETING, card.stageMode)
    assertTrue(card.active)

    val ended = PopopxLiveRoomSnapshot(config = config, active = true, endedAtMs = 999L, stage = stage)
    assertNull(PopopxLivePinnedCardModel.from(ended))
    assertNull(PopopxLivePinnedCardModel.from(active.copy(active = false)))

    val liveModeNoStage = PopopxLiveRoomSnapshot(
      config = config.copy(
        sessionId = "group-live-2",
        stageMode = PopopxStageMode.MULTI_SPEAKER_LIVE.wireValue,
        requiresPoints = false,
        entrancePoints = 0,
      ),
      viewerCount = 2,
    )
    val liveCard = assertNotNull(PopopxLivePinnedCardModel.from(liveModeNoStage))
    assertEquals(1, liveCard.seatCount)
    assertTrue(liveCard.speakerInitials.isEmpty())
    assertEquals("Host One", liveCard.hostName)
    assertEquals(0, liveCard.entrancePoints)
    assertEquals(PopopxStageMode.MULTI_SPEAKER_LIVE, liveCard.stageMode)

    assertTrue(PopopxLivePinnedCardModel.matches(config, setOf("#42"), 42L))
    assertTrue(PopopxLivePinnedCardModel.matches(config.copy(groupId = 0L), setOf("42"), 42L))
    assertTrue(PopopxLivePinnedCardModel.matches(config.copy(targetKind = "chat"), setOf("42"), 0L))
    assertFalse(PopopxLivePinnedCardModel.matches(config.copy(groupId = 7L), setOf("other"), 42L))
    assertFalse(PopopxLivePinnedCardModel.matches(config.copy(targetKind = "discover"), setOf("42"), 42L))

    val cards = PopopxLivePinnedCardModel.cardsFor(
      rooms = listOf(
        active,
        ended,
        liveModeNoStage,
        PopopxLiveRoomSnapshot(config = config.copy(sessionId = "other", groupId = 7L, targetId = "7")),
      ),
      targetIds = setOf("42", "#42"),
      groupId = 42L,
    )
    assertEquals(listOf("group-live-1", "group-live-2"), cards.map { it.sessionId })
  }

  @Test
  fun pinnedCardMatchesInboundSessionEvenWhenLocalGroupIdsDiffer() {
    val config = PopopxLiveSessionConfig(
      sessionId = "remote-group-live",
      title = "Remote Live",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "#3",
      groupId = 3L,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    val active = PopopxLiveRoomSnapshot(config = config, active = true)
    assertTrue(
      PopopxLivePinnedCardModel.cardsFor(
        rooms = listOf(active),
        targetIds = setOf("#9"),
        groupId = 9L,
        sessionIds = setOf("remote-group-live"),
      ).map { it.sessionId } == listOf("remote-group-live"),
    )
    assertTrue(
      PopopxLivePinnedCardModel.cardsFor(
        rooms = listOf(active),
        targetIds = setOf("#9"),
        groupId = 9L,
      ).isEmpty(),
    )

    val hub = PopopxLiveRoomHub(nowMs = { 10_000L })
    assertTrue(hub.sessionIdsForChat("#9").isEmpty())
    hub.noteSessionChat("remote-group-live", "#9")
    hub.noteSessionChat("", "#9")
    hub.noteSessionChat("remote-group-live", "")
    assertEquals(setOf("remote-group-live"), hub.sessionIdsForChat("#9"))
    assertTrue(hub.sessionIdsForChat("#8").isEmpty())
  }

  @Test
  fun staleRemoteRoomExpiresRejectsJoinAndClosesPinnedCard() {
    var now = 10_000L
    val hub = PopopxLiveRoomHub(nowMs = { now })
    val (privateKey, publicKey) = ed25519KeyPair()
    val config = PopopxLiveSessionConfig(
      sessionId = "stale-room",
      title = "Stale Room",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "42",
      groupId = 42L,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    val announcement = assertNotNull(
      PopopxLiveTransportWire.encodeAnnouncement(
        config = config,
        contentKey = ByteArray(32) { 5 },
        signingPrivateKey = privateKey,
        signingPublicKey = publicKey,
        createdAtMs = 10_000L,
      ),
    )
    hub.onTransportFrame(announcement)
    assertEquals(listOf("stale-room"), hub.activeRooms().map { it.config.sessionId })
    assertNotNull(hub.joinLive("stale-room", "viewer.one", "Viewer One", 10_100L))
    assertNotNull(hub.roomSnapshot("stale-room")?.let { PopopxLivePinnedCardModel.from(it) })

    now = 10_100L + PopopxLiveRoomHub.REMOTE_ROOM_STALE_MS + 1L
    val expired = assertNotNull(hub.tick("stale-room", now))
    assertFalse(expired.active)
    assertNotNull(expired.endedAtMs)
    assertNull(PopopxLivePinnedCardModel.from(expired))
    assertTrue(hub.activeRooms().isEmpty())
    assertNull(hub.joinLive("stale-room", "viewer.two", "Viewer Two", now))
  }

  @Test
  fun hubVadEnergySwitchesActiveSpeakerAndPushesProfilesOverStageAction() {
    var now = 50_000L
    val transport = BoundedHintTransport()
    val hub = PopopxLiveRoomHub(nowMs = { now }, transport = transport)
    val sessionId = "stage-vad-room"
    val contentKey = ByteArray(32) { 9 }
    val config = PopopxLiveSessionConfig(
      sessionId = sessionId,
      title = "VAD Stage",
      hostId = "host-1",
      hostName = "Host One",
      targetKind = "group",
      targetId = "42",
      groupId = 42L,
      stageMode = PopopxStageMode.MEETING.wireValue,
    )
    assertNotNull(hub.startLive(config, contentKey))
    assertNotNull(hub.inviteStageSpeaker(sessionId, "guest.1", "Guest One", now))
    val initial = assertNotNull(hub.stageSnapshot(sessionId))
    assertEquals("host-1", initial.activeSpeakerId)
    assertEquals(480, initial.seats.first { it.speakerId == "host-1" }.effectiveProfile.width)

    val speech = assertNotNull(
      PopopxLiveTransportWire.sealStageAction(
        contentKey,
        sessionId,
        PopopxStageAction(action = "speech", actorId = "guest.1", atMs = now, energyDbfs = -18.0),
      ),
    )
    val framesBefore = synchronized(transport.frames) { transport.frames.count { it.op == "state" } }
    hub.onTransportFrame(
      PopopxLiveTransportFrame(
        op = "stage",
        sessionId = sessionId,
        origin = "remote",
        payload = speech,
        frameId = "stage-speech-1",
        sentAtMs = now,
      ),
    )
    val guestActive = assertNotNull(hub.stageSnapshot(sessionId))
    assertEquals("guest.1", guestActive.activeSpeakerId)
    val guestProfile = guestActive.seats.first { it.speakerId == "guest.1" }.effectiveProfile
    assertEquals(480, guestProfile.width)
    assertEquals(600_000, guestProfile.videoBitrateBps)
    val hostDemoted = guestActive.seats.first { it.speakerId == "host-1" }.effectiveProfile
    assertEquals(240, hostDemoted.width)
    assertEquals(220_000, hostDemoted.videoBitrateBps)
    assertTrue(hostDemoted.ultraSaver)
    val framesAfterSpeech = synchronized(transport.frames) { transport.frames.count { it.op == "state" } }
    assertTrue(framesAfterSpeech > framesBefore)

    now += PopopxStageQualityPolicy.ACTIVE_HOLD_MS + 100L
    assertNotNull(hub.observeStageAudioEnergy(sessionId, "host-1", -12.0, now))
    val hostActive = assertNotNull(hub.stageSnapshot(sessionId))
    assertEquals("host-1", hostActive.activeSpeakerId)
    assertEquals(480, hostActive.seats.first { it.speakerId == "host-1" }.effectiveProfile.width)
    assertEquals(240, hostActive.seats.first { it.speakerId == "guest.1" }.effectiveProfile.width)

    assertNotNull(hub.setStageCameraEnabled(sessionId, "host-1", false, now + 10))
    val cameraOff = assertNotNull(hub.stageSnapshot(sessionId)).seats.first { it.speakerId == "host-1" }.effectiveProfile
    assertFalse(cameraOff.cameraEnabled)
    assertEquals(0, cameraOff.videoBitrateBps)
    assertEquals(24_000, cameraOff.audioBitrateBps)

    assertNotNull(hub.setStageCameraEnabled(sessionId, "host-1", true, now + 20))
    assertNotNull(hub.setStagePrefer720p(sessionId, true, now + 30))
    val hd = assertNotNull(hub.stageSnapshot(sessionId))
    assertEquals(720, hd.seats.first { it.speakerId == "host-1" }.effectiveProfile.width)
    assertEquals(1_500_000, hd.seats.first { it.speakerId == "host-1" }.effectiveProfile.videoBitrateBps)
    assertEquals(240, hd.seats.first { it.speakerId == "guest.1" }.effectiveProfile.width)
  }

  @Test
  fun portableTransportCoreUploadsAndDownloadsDeterministicAddressesWithLocatorHints() = runBlocking {
    PopopxXftpTransferRuntime.clearDeterministicLocators()
    try {
      val uploaded = mutableListOf<Pair<String, ByteArray>>()
      val objects = LinkedHashMap<String, ByteArray>()
      var nextLocator = 0
      var legacyUploads = 0
      var legacyDownloads = 0
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
      val core = PopopxLivePlatformTransportCore(
        sender = { _, _, _, _ -> true },
        localPeerId = { "peer-a" },
        uploader = { address, bytes ->
          uploaded.add(address to bytes.copyOf())
          val locator = "popopx-xftp:obj-${nextLocator++}"
          objects[locator] = bytes.copyOf()
          locator
        },
        downloader = { address ->
          PopopxXftpTransferRuntime.deterministicLocator(address)?.let { objects[it]?.copyOf() }
        },
        legacyUploader = { _, _ ->
          legacyUploads += 1
          "popopx-xftp:legacy-1"
        },
        legacyDownloader = { _ ->
          legacyDownloads += 1
          "legacy-bytes".encodeToByteArray()
        },
        segmentSource = { _, _, _, _ -> null },
        scope = scope,
      )
      val address = "0123456789abcdef".repeat(4)
      val payload = ByteArray(160) { (it % 251).toByte() }
      val locator = core.uploadSegmentAt(address, payload)
      assertEquals("popopx-xftp:obj-0", locator)
      assertEquals(address, uploaded.single().first)
      assertTrue(uploaded.single().second.contentEquals(payload))
      assertEquals(locator, PopopxXftpTransferRuntime.deterministicLocator(address))
      assertTrue(assertNotNull(core.downloadSegmentAt(address)).contentEquals(payload))

      assertNull(core.uploadSegmentAt("", payload))
      assertNull(core.uploadSegmentAt(address, ByteArray(0)))
      assertEquals(1, uploaded.size)
      assertNull(core.downloadSegmentAt(""))
      assertNull(core.downloadSegmentAt("f".repeat(64)))
      core.registerDeterministicLocator("short", "popopx-xftp:ignored")
      assertNull(PopopxXftpTransferRuntime.deterministicLocator("short"))

      assertEquals("popopx-xftp:legacy-1", core.uploadSegment("segment-0", payload))
      assertEquals(1, legacyUploads)
      assertTrue(assertNotNull(core.downloadSegment("popopx-xftp:legacy-1")).contentEquals("legacy-bytes".encodeToByteArray()))
      assertEquals(1, legacyDownloads)

      val failing = PopopxLivePlatformTransportCore(
        sender = { _, _, _, _ -> true },
        localPeerId = { "peer-fail" },
        uploader = { _, _ -> null },
        downloader = { _ -> null },
        segmentSource = { _, _, _, _ -> null },
        scope = scope,
      )
      val otherAddress = "a".repeat(64)
      assertNull(failing.uploadSegmentAt(otherAddress, payload))
      assertNull(PopopxXftpTransferRuntime.deterministicLocator(otherAddress))
    } finally {
      PopopxXftpTransferRuntime.clearDeterministicLocators()
    }
  }

  @Test
  fun portableTransportCoreChunksOversizedFramesAndReassemblesOutOfOrder() = runBlocking {
    val outgoing = mutableListOf<String>()
    val received = mutableListOf<PopopxLiveTransportFrame>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val senderCore = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        outgoing.add(text)
        true
      },
      localPeerId = { "peer-a" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, _, _, _ -> null },
      frameDispatcher = {},
      scope = scope,
    )
    val receiverCore = PopopxLivePlatformTransportCore(
      sender = { _, _, _, _ -> true },
      localPeerId = { "peer-b" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, _, _, _ -> null },
      frameDispatcher = { received.add(it) },
      scope = scope,
    )
    val payload = "sealed-state-".repeat(1_200)
    assertTrue(payload.length > PopopxLivePlatformTransportCore.MAX_INLINE_FRAME_CHARS)
    senderCore.sendFrame(
      PopopxLiveTransportFrame(op = "state", sessionId = "group-session", payload = payload, frameId = "state-1"),
      "group",
      "42",
    )
    assertTrue(outgoing.size > 1)
    assertTrue(outgoing.all { it.length <= PopopxLivePlatformTransportCore.MAX_INLINE_FRAME_CHARS })
    val chunkFrames = outgoing.map { assertNotNull(PopopxLiveTransportWire.decodeFrame(it)) }
    assertTrue(chunkFrames.all { it.op == "chunk" && it.sessionId == "group-session" && it.origin == "peer-a" })
    assertTrue(received.isEmpty())
    for (frame in chunkFrames.reversed()) {
      assertTrue(receiverCore.handlePeerFrame(frame))
    }
    val decoded = received.single()
    assertEquals("state", decoded.op)
    assertEquals("group-session", decoded.sessionId)
    assertEquals("state-1", decoded.frameId)
    assertEquals(payload, decoded.payload)

    assertTrue(receiverCore.handlePeerFrame(chunkFrames.last()))
    assertEquals(1, received.size)
    assertTrue(
      receiverCore.handlePeerFrame(
        PopopxLiveTransportFrame(op = "chunk", sessionId = "group-session", payload = "{}"),
      ),
    )
    assertFalse(
      receiverCore.handlePeerFrame(
        PopopxLiveTransportFrame(op = "state", sessionId = "group-session"),
      ),
    )
    assertEquals(1, received.size)
  }

  @Test
  fun portableTransportCoreServesChunkedP2PRequestsAndStageTracksOverEncryptedCarrier() = runBlocking {
    val ciphertext = ByteArray(13_500) { ((it * 7) % 251).toByte() }
    val stageCiphertext = ByteArray(4_300) { ((it * 11) % 241).toByte() }
    val mainAddress = "1".repeat(64)
    val stageAddress = "2".repeat(64)
    val requestsFromA = mutableListOf<String>()
    val responsesFromB = mutableListOf<String>()
    val sourceCalls = mutableListOf<Triple<String, String, String>>()
    val targetsFromA = mutableListOf<Triple<String, String, Int>>()
    var deliver = true
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    lateinit var coreA: PopopxLivePlatformTransportCore
    lateinit var coreB: PopopxLivePlatformTransportCore
    coreB = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        responsesFromB.add(text)
        if (deliver) coreA.handlePeerFrame(assertNotNull(PopopxLiveTransportWire.decodeFrame(text)))
        true
      },
      localPeerId = { "peer-b" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { sessionId, speakerId, seq, address ->
        sourceCalls.add(Triple(sessionId, speakerId, "$seq:$address"))
        when {
          speakerId.isNotBlank() && address == stageAddress && seq == 7 -> stageCiphertext.copyOf()
          speakerId.isBlank() && address == mainAddress && seq == 5 -> ciphertext.copyOf()
          else -> null
        }
      },
      requestTimeoutMs = 500L,
      chunkBytes = 6_000,
      scope = scope,
    )
    coreA = PopopxLivePlatformTransportCore(
      sender = { text, targetKind, targetId, attempts ->
        requestsFromA.add(text)
        targetsFromA.add(Triple(targetKind, targetId, attempts))
        if (deliver) coreB.handlePeerFrame(assertNotNull(PopopxLiveTransportWire.decodeFrame(text)))
        true
      },
      localPeerId = { "peer-a" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, _, _, _ -> null },
      requestTimeoutMs = 500L,
      chunkBytes = 6_000,
      scope = scope,
    )

    coreA.sendFrame(PopopxLiveTransportFrame(op = "state", sessionId = "group-session"), "group", "42")
    assertEquals("group" to "42", coreA.routeFor("group-session"))

    val fetched = coreA.fetchSegment("peer-b", "group-session", 5, mainAddress)
    assertTrue(assertNotNull(fetched).contentEquals(ciphertext))
    val requestTexts = requestsFromA.filter { text ->
      assertNotNull(PopopxLiveTransportWire.decodeFrame(text)).op == "p2p_req"
    }
    assertEquals(1, requestTexts.size)
    val requestFrame = assertNotNull(PopopxLiveTransportWire.decodeFrame(requestTexts.single()))
    assertEquals("peer-a", requestFrame.origin)
    assertEquals("group", targetsFromA.first().first)
    assertEquals("42", targetsFromA.first().second)
    val request = json.decodeFromString(PopopxLiveP2PRequest.serializer(), requestFrame.payload)
    assertEquals("peer-a", request.requesterPeerId)
    assertEquals("peer-b", request.targetPeerId)
    assertEquals("group-session", request.sessionId)
    assertEquals(5, request.seq)
    assertEquals(mainAddress, request.address)
    assertTrue(request.speakerId.isBlank())
    assertFalse(requestFrame.payload.contains(chat.popopx.common.crypto.base64UrlEncode(ciphertext)))

    assertTrue(responsesFromB.all { it.length <= PopopxLivePlatformTransportCore.MAX_INLINE_FRAME_CHARS })
    val logicalResponses = decodeLogicalFrames(responsesFromB)
    assertEquals(3, logicalResponses.size)
    val responseFrames = logicalResponses.map { frame ->
      assertEquals("p2p_resp", frame.op)
      assertEquals("peer-b", frame.origin)
      val response = json.decodeFromString(PopopxLiveP2PResponse.serializer(), frame.payload)
      assertEquals(request.requestId, response.requestId)
      assertEquals("peer-b", response.responderPeerId)
      assertEquals("peer-a", response.targetPeerId)
      assertEquals("group-session", response.sessionId)
      assertEquals(5, response.seq)
      assertEquals(mainAddress, response.address)
      assertTrue(response.error.isBlank())
      assertEquals(3, response.totalChunks)
      response
    }
    assertEquals(listOf(0, 1, 2), responseFrames.map { it.chunkIndex })
    assertTrue(responseFrames.all { it.data.isNotBlank() })

    requestsFromA.clear()
    responsesFromB.clear()
    sourceCalls.clear()
    val fetchedStage = coreA.fetchStageSegment("peer-b", "group-session", "speaker-2", 7, stageAddress)
    assertTrue(assertNotNull(fetchedStage).contentEquals(stageCiphertext))
    val stageFrame = assertNotNull(
      PopopxLiveTransportWire.decodeFrame(requestsFromA.single { text ->
        assertNotNull(PopopxLiveTransportWire.decodeFrame(text)).op == "p2p_req"
      }),
    )
    val stageRequest = json.decodeFromString(PopopxLiveP2PRequest.serializer(), stageFrame.payload)
    assertEquals("speaker-2", stageRequest.speakerId)
    assertEquals(7, stageRequest.seq)
    assertEquals(stageAddress, stageRequest.address)
    assertEquals(listOf(Triple("group-session", "speaker-2", "7:$stageAddress")), sourceCalls)
    val stageLogical = decodeLogicalFrames(responsesFromB)
    assertEquals(1, stageLogical.size)
    val stageResponse = json.decodeFromString(
      PopopxLiveP2PResponse.serializer(),
      stageLogical.single().payload,
    )
    assertEquals("speaker-2", stageResponse.speakerId)
    assertEquals(0, stageResponse.chunkIndex)
    assertEquals(1, stageResponse.totalChunks)

    responsesFromB.clear()
    assertNull(coreA.fetchSegment("peer-b", "group-session", 9, "3".repeat(64)))
    val missingLogical = decodeLogicalFrames(responsesFromB)
    assertEquals(1, missingLogical.size)
    val missing = json.decodeFromString(
      PopopxLiveP2PResponse.serializer(),
      missingLogical.single().payload,
    )
    assertEquals("missing", missing.error)
    assertEquals("3".repeat(64), missing.address)

    sourceCalls.clear()
    responsesFromB.clear()
    deliver = false
    assertNull(coreA.fetchSegment("peer-b", "group-session", 5, mainAddress))
    deliver = true
    assertTrue(sourceCalls.isEmpty())

    val sourceCallsBeforeInvalid = sourceCalls.size
    assertTrue(
      coreB.handlePeerFrame(
        PopopxLiveTransportFrame(op = "p2p_req", sessionId = "group-session", payload = "not-json"),
      ),
    )
    assertTrue(
      coreB.handlePeerFrame(
        PopopxLiveTransportFrame(
          op = "p2p_req",
          sessionId = "group-session",
          payload = json.encodeToString(
            PopopxLiveP2PRequest.serializer(),
            PopopxLiveP2PRequest("r-mismatch", "group-session", "peer-a", "peer-x", "", 5, mainAddress),
          ),
        ),
      ),
    )
    assertTrue(
      coreB.handlePeerFrame(
        PopopxLiveTransportFrame(
          op = "p2p_req",
          sessionId = "group-session",
          payload = json.encodeToString(
            PopopxLiveP2PRequest.serializer(),
            PopopxLiveP2PRequest("r-short", "group-session", "peer-a", "peer-b", "", 5, "short"),
          ),
        ),
      ),
    )
    assertTrue(
      coreB.handlePeerFrame(
        PopopxLiveTransportFrame(
          op = "p2p_req",
          sessionId = "group-session",
          payload = json.encodeToString(
            PopopxLiveP2PRequest.serializer(),
            PopopxLiveP2PRequest("r-session", "other-session", "peer-a", "peer-b", "", 5, mainAddress),
          ),
        ),
      ),
    )
    assertTrue(
      coreB.handlePeerFrame(
        PopopxLiveTransportFrame(
          op = "p2p_resp",
          sessionId = "group-session",
          payload = json.encodeToString(
            PopopxLiveP2PResponse.serializer(),
            PopopxLiveP2PResponse("unknown", "group-session", "peer-b", "peer-a", "", 5, mainAddress, 0, 1, "AA"),
          ),
        ),
      ),
    )
    assertFalse(coreB.handlePeerFrame(PopopxLiveTransportFrame(op = "state", sessionId = "group-session")))
    assertEquals(sourceCallsBeforeInvalid, sourceCalls.size)
    assertNull(coreA.fetchSegment("", "group-session", 0, mainAddress))
    assertNull(coreA.fetchSegment("peer-a", "group-session", 0, mainAddress))
    assertNull(coreA.fetchSegment("peer-b", "group-session", -1, mainAddress))
    assertNull(coreA.fetchSegment("peer-b", "group-session", 0, ""))
  }

  @Test
  fun portableTransportCoreExtendsP2PRequestWindowWhileChunksKeepArriving() = runBlocking {
    val ciphertext = ByteArray(6_000) { ((it * 17 + 3) % 251).toByte() }
    val address = "5".repeat(64)
    val responsesFromB = mutableListOf<String>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    lateinit var coreA: PopopxLivePlatformTransportCore
    lateinit var coreB: PopopxLivePlatformTransportCore
    coreB = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        responsesFromB.add(text)
        val frame = assertNotNull(PopopxLiveTransportWire.decodeFrame(text))
        val chunkIndex = runCatching {
          json.decodeFromString(PopopxLiveP2PResponse.serializer(), frame.payload).chunkIndex
        }.getOrDefault(0)
        delay(60L * (chunkIndex + 1))
        coreA.handlePeerFrame(frame)
        true
      },
      localPeerId = { "peer-b" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, speakerId, seq, addr ->
        if (speakerId.isBlank() && seq == 2 && addr == address) ciphertext.copyOf() else null
      },
      requestTimeoutMs = 150L,
      chunkProgressTimeoutMs = 250L,
      maxFetchTimeoutMs = 3_000L,
      chunkBytes = 1_000,
      scope = scope,
    )
    coreA = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        coreB.handlePeerFrame(assertNotNull(PopopxLiveTransportWire.decodeFrame(text)))
        true
      },
      localPeerId = { "peer-a" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, _, _, _ -> null },
      requestTimeoutMs = 150L,
      chunkProgressTimeoutMs = 250L,
      maxFetchTimeoutMs = 3_000L,
      scope = scope,
    )

    val started = System.nanoTime()
    val fetched = coreA.fetchSegment("peer-b", "extended-session", 2, address)
    val elapsedMs = (System.nanoTime() - started) / 1_000_000L
    assertTrue(assertNotNull(fetched).contentEquals(ciphertext))
    assertTrue(elapsedMs > 150L && elapsedMs < 6_000L, "expected progress extension beyond initial window, took ${elapsedMs}ms")
    assertEquals(6, decodeLogicalFrames(responsesFromB).size)
  }

  @Test
  fun portableTransportCoreKeepsDefaultP2PResponsesInlineAndSuppressesDuplicateFlood() = runBlocking {
    val ciphertext = ByteArray(13_000) { ((it * 13) % 251).toByte() }
    val address = "4".repeat(64)
    val responsesFromB = mutableListOf<String>()
    val sourceCalls = mutableListOf<Int>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    lateinit var coreA: PopopxLivePlatformTransportCore
    lateinit var coreB: PopopxLivePlatformTransportCore
    coreB = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        responsesFromB.add(text)
        coreA.handlePeerFrame(assertNotNull(PopopxLiveTransportWire.decodeFrame(text)))
        true
      },
      localPeerId = { "peer-b" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, speakerId, seq, addr ->
        sourceCalls.add(seq)
        if (speakerId.isBlank() && seq == 3 && addr == address) ciphertext.copyOf() else null
      },
      requestTimeoutMs = 120L,
      scope = scope,
    )
    coreA = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        coreB.handlePeerFrame(assertNotNull(PopopxLiveTransportWire.decodeFrame(text)))
        true
      },
      localPeerId = { "peer-a" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, _, _, _ -> null },
      requestTimeoutMs = 120L,
      scope = scope,
    )

    val first = coreA.fetchSegment("peer-b", "inline-session", 3, address)
    assertTrue(assertNotNull(first).contentEquals(ciphertext))
    assertEquals(listOf(3), sourceCalls)
    assertTrue(responsesFromB.isNotEmpty())
    assertTrue(responsesFromB.all { it.length <= PopopxLivePlatformTransportCore.MAX_INLINE_FRAME_CHARS })
    assertTrue(
      responsesFromB.all { text ->
        assertEquals("p2p_resp", assertNotNull(PopopxLiveTransportWire.decodeFrame(text)).op)
        true
      },
    )
    val logical = decodeLogicalFrames(responsesFromB)
    assertEquals(4, logical.size)
    val decoded = logical.map { json.decodeFromString(PopopxLiveP2PResponse.serializer(), it.payload) }
    assertEquals(listOf(0, 1, 2, 3), decoded.map { it.chunkIndex })
    assertTrue(decoded.all { it.totalChunks == 4 && it.error.isBlank() })

    responsesFromB.clear()
    assertNull(coreA.fetchSegment("peer-b", "inline-session", 3, address))
    assertTrue(responsesFromB.isEmpty())

    responsesFromB.clear()
    assertNull(coreA.fetchSegment("peer-b", "inline-session", 4, address))
    val missing = decodeLogicalFrames(responsesFromB).map {
      json.decodeFromString(PopopxLiveP2PResponse.serializer(), it.payload)
    }
    assertEquals(1, missing.size)
    assertEquals("missing", missing.single().error)
  }

  @Test
  fun portableTransportCoreBatchesP2PResponsesAndRejectsOversizedSegments() = runBlocking {
    val ciphertext = ByteArray(7_600) { ((it * 19 + 5) % 251).toByte() }
    val address = "6".repeat(64)
    val oversizedAddress = "7".repeat(64)
    val responsesFromB = mutableListOf<String>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    lateinit var coreA: PopopxLivePlatformTransportCore
    lateinit var coreB: PopopxLivePlatformTransportCore
    coreB = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        responsesFromB.add(text)
        for (frame in PopopxLiveTransportWire.decodeFrames(text)) {
          coreA.handlePeerFrame(frame)
        }
        true
      },
      localPeerId = { "peer-b" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, speakerId, seq, addr ->
        when {
          speakerId.isBlank() && seq == 6 && addr == address -> ciphertext.copyOf()
          speakerId.isBlank() && seq == 7 && addr == oversizedAddress ->
            ByteArray(PopopxLivePlatformTransportCore.MAX_SMP_RESPONSE_BYTES + 1)
          else -> null
        }
      },
      requestTimeoutMs = 500L,
      batchP2pResponses = true,
      scope = scope,
    )
    coreA = PopopxLivePlatformTransportCore(
      sender = { text, _, _, _ ->
        for (frame in PopopxLiveTransportWire.decodeFrames(text)) {
          coreB.handlePeerFrame(frame)
        }
        true
      },
      localPeerId = { "peer-a" },
      uploader = { _, _ -> null },
      downloader = { _ -> null },
      segmentSource = { _, _, _, _ -> null },
      requestTimeoutMs = 500L,
      scope = scope,
    )

    val fetched = coreA.fetchSegment("peer-b", "batch-session", 6, address)
    assertTrue(assertNotNull(fetched).contentEquals(ciphertext))
    assertEquals(1, responsesFromB.size)
    val batchText = responsesFromB.single()
    assertTrue(batchText.startsWith(PopopxLiveTransportWire.BATCH_PREFIX))
    assertTrue(batchText.length <= PopopxLivePlatformTransportCore.MAX_INLINE_FRAME_CHARS)
    val frames = PopopxLiveTransportWire.decodeFrames(batchText)
    assertEquals(2, frames.size)
    val decoded = frames.map { json.decodeFromString(PopopxLiveP2PResponse.serializer(), it.payload) }
    assertEquals(listOf(0, 1), decoded.map { it.chunkIndex })
    assertTrue(decoded.all { it.totalChunks == 2 && it.error.isBlank() && it.data.isNotBlank() })

    responsesFromB.clear()
    assertNull(coreA.fetchSegment("peer-b", "batch-session", 7, oversizedAddress))
    assertTrue(responsesFromB.isNotEmpty())
    assertTrue(responsesFromB.all { it.length <= PopopxLivePlatformTransportCore.MAX_INLINE_FRAME_CHARS })
    val errorFrames = responsesFromB.flatMap { PopopxLiveTransportWire.decodeFrames(it) }
    assertEquals(1, errorFrames.size)
    val error = json.decodeFromString(PopopxLiveP2PResponse.serializer(), errorFrames.single().payload)
    assertEquals("too large", error.error)
  }

  private fun decodeLogicalFrames(texts: List<String>): List<PopopxLiveTransportFrame> {
    val partial = HashMap<String, Array<String?>>()
    val frames = mutableListOf<PopopxLiveTransportFrame>()
    for (text in texts) {
      for (frame in PopopxLiveTransportWire.decodeFrames(text)) {
        if (frame.op != "chunk") {
          frames.add(frame)
          continue
        }
        val chunk = json.decodeFromString(TestFrameChunk.serializer(), frame.payload)
        val parts = partial.getOrPut(chunk.transferId) { arrayOfNulls(chunk.total) }
        parts[chunk.index] = chunk.data
        if (parts.all { it != null }) {
          val assembled = buildString { for (index in parts.indices) append(parts[index]) }
          frames.add(assertNotNull(PopopxLiveTransportWire.decodeFrame(assembled)))
          partial.remove(chunk.transferId)
        }
      }
    }
    return frames
  }
}

@Serializable
private data class TestFrameChunk(
  val transferId: String,
  val index: Int,
  val total: Int,
  val data: String,
)
