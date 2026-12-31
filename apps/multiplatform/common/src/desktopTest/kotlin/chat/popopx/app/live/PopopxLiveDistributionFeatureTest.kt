package chat.popopx.app.live

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.MsgContent
import chat.popopx.common.transport.PopopxLiveChannelInbound
import kotlinx.datetime.Instant
import chat.popopx.common.commerce.PopopxBandwidthRebateResult
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxCreditsEntryKind
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.live.PopopxAdaptiveJitterBuffer
import chat.popopx.common.live.PopopxDeterministicSegmentTransport
import chat.popopx.common.live.PopopxLiveP2PFetch
import chat.popopx.common.live.PopopxLiveP2PGuard
import chat.popopx.common.live.PopopxLivePeerTransport
import chat.popopx.common.live.PopopxLivePlaybackPolicy
import chat.popopx.common.live.PopopxLiveQualityController
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveSegmentClock
import chat.popopx.common.live.PopopxLiveSegmentCrypto
import chat.popopx.common.live.PopopxLiveSegmentPool
import chat.popopx.common.live.PopopxLiveSessionConfig
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.live.PopopxP2PPauseReason
import chat.popopx.common.live.PopopxPeerCandidate
import chat.popopx.common.live.PopopxPeerNodeKind
import chat.popopx.common.live.PopopxPeerRanking
import chat.popopx.common.live.PopopxPeerServeReceipt
import chat.popopx.common.live.PopopxSeedQuotaAction
import chat.popopx.common.live.PopopxSeedQuotaController
import chat.popopx.common.live.PopopxStageMode
import chat.popopx.common.live.PopopxStageTrackCrypto
import chat.popopx.common.media.pipeline.PopopxInteractionAggregator
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import chat.popopx.common.tips.PopopxComputeTipDeviceStatus
import com.russhwolf.settings.PropertiesSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxLiveDistributionFeatureTest {
  private class LedgerFixture {
    val defaults = PropertiesSettings(Properties()) { }
    var now = 1_700_000_000_000L
    private var nextId = 0
    private var seedCount = 0
    val manager = newManager()
    val ledger = newLedger(manager)

    private fun newManager(): PopopxCreditsManager =
      PopopxCreditsManager(
        defaults = defaults,
        store = PopopxCommerceStore(defaults),
        nowMs = { now },
        newId = { "manager.${++nextId}" },
      )

    private fun newLedger(manager: PopopxCreditsManager): ComputePointLedger =
      ComputePointLedger(
        manager = manager,
        store = PopopxCommerceStore(defaults),
        signature = PopopxCommerceSignature(defaults),
        nowMs = { now },
        newId = { "ledger.${++nextId}" },
      )

    fun reopen(): Pair<PopopxCreditsManager, ComputePointLedger> {
      val reopenedManager = newManager()
      return reopenedManager to newLedger(reopenedManager)
    }

    fun seed(amount: Int) {
      seedCount += 1
      check(manager.claimRedPacket("seed.$seedCount", amount, "seed"))
    }
  }

  private class SegmentNetwork {
    val objects = ConcurrentHashMap<String, ByteArray>()
    val uploadAddresses = Collections.synchronizedList(mutableListOf<String>())
  }

  private class DeterministicFakeTransport(
    val network: SegmentNetwork,
  ) : PopopxLiveTransport, PopopxDeterministicSegmentTransport {
    val frames = ArrayList<PopopxLiveTransportFrame>()
    var legacyUploadCalls = 0
    var uploadAtCalls = 0
    var downloadAtCalls = 0

    override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
      frames.add(frame)
    }

    override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? {
      legacyUploadCalls += 1
      return null
    }

    override suspend fun downloadSegment(locator: String): ByteArray? = null

    override suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String? {
      uploadAtCalls += 1
      network.objects[address] = ciphertext.copyOf()
      network.uploadAddresses.add(address)
      return address
    }

    override suspend fun downloadSegmentAt(address: String): ByteArray? {
      downloadAtCalls += 1
      return network.objects[address]?.copyOf()
    }

    override fun hasSegmentAt(address: String): Boolean = network.objects.containsKey(address)
  }

  private fun config(
    sessionId: String,
    quality: String = PopopxQualityPreset.default.wireValue,
  ) = PopopxLiveSessionConfig(
    sessionId = sessionId,
    title = "Distribution live",
    hostId = "host-dist",
    hostName = "Host",
    qualityPreset = quality,
  )

  private fun status(
    onWifi: Boolean = true,
    charging: Boolean = false,
    batteryPercent: Int? = 80,
  ) = PopopxComputeTipDeviceStatus(onWifi = onWifi, charging = charging, batteryPercent = batteryPercent)

  private fun candidate(
    peerId: String,
    kind: PopopxPeerNodeKind = PopopxPeerNodeKind.WIFI,
    sameGroupFriend: Boolean = false,
    canServe: Boolean = true,
    lastSeenMs: Long = 0L,
  ) = PopopxPeerCandidate(
    peerId = peerId,
    nodeKind = kind,
    sameGroupFriend = sameGroupFriend,
    canServe = canServe,
    lastSeenMs = lastSeenMs,
  )

  private suspend fun awaitUpload(network: SegmentNetwork, address: String): ByteArray {
    withTimeout(5_000L) {
      while (network.uploadAddresses.none { it == address }) delay(5L)
    }
    return assertNotNull(network.objects[address])
  }

  @Test
  fun deterministicSegmentAddressMatchesHmacVectorAndRejectsMalformedInputs() {
    val root = ByteArray(32) { it.toByte() }
    assertEquals(
      "c567963b4e638ab2762ddd25e6ac71987b35e9e7dbb345fc30d778e72cfb9a2e",
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, "live-demo", 0),
    )
    assertEquals(
      "f856a44f05a4aa0d3c99624618198f39f60b8974ebc4a9dc2a729beb6c9d9a4f",
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, "live-demo", 1),
    )
    assertEquals(
      "d1c89ed0a98197fb67eeb71cda28603b358bb65160e54257f9334eee8d94c106",
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, "live-demo", 7),
    )
    assertEquals(
      "459ea9c6ac25976fd8b258e8ba52d037af15fbbb96bfedaf05eb6baa555028a7",
      PopopxLiveSegmentCrypto.deriveSegmentAddress(root, "live-demo", 42),
    )
    assertEquals(64, PopopxLiveSegmentCrypto.deriveSegmentAddress(root, "live-demo", 0)?.length)
    assertNull(PopopxLiveSegmentCrypto.deriveSegmentAddress(ByteArray(31), "live-demo", 0))
    assertNull(PopopxLiveSegmentCrypto.deriveSegmentAddress(root, "", 0))
    assertNull(PopopxLiveSegmentCrypto.deriveSegmentAddress(root, "live-demo", -1))
    assertNull(PopopxLiveSegmentCrypto.deriveSegmentKey(root, "live-demo", -1))
    assertNull(PopopxLiveSegmentCrypto.deriveSegmentNonce(ByteArray(0), "live-demo", 0))
    assertEquals(32, assertNotNull(PopopxLiveSegmentCrypto.deriveSegmentKey(root, "live-demo", 0)).size)
    assertEquals(12, assertNotNull(PopopxLiveSegmentCrypto.deriveSegmentNonce(root, "live-demo", 0)).size)
    val message = PopopxLiveSegmentCrypto.seqMessage("live-demo", 1)
    assertEquals("live-demo".encodeToByteArray().size + 8, message.size)
    assertEquals(1, message.last().toInt())
  }

  @Test
  fun deterministicSegmentEnvelopeRoundTripsAndRejectsTamperWrongSeqLiveOrKey() {
    val root = ByteArray(32) { 5 }
    val plaintext = "encrypted-live-frame".encodeToByteArray()
    val envelope = assertNotNull(PopopxLiveSegmentCrypto.seal(root, "live-a", 3, plaintext))
    assertTrue(envelope.size > PopopxLiveSegmentCrypto.INTEGRITY_MAC_BYTES + 16)
    assertTrue(PopopxLiveSegmentCrypto.verifyIntegrity(root, "live-a", 3, envelope))
    assertTrue(assertNotNull(PopopxLiveSegmentCrypto.open(root, "live-a", 3, envelope)).contentEquals(plaintext))
    assertEquals(2, assertNotNull(PopopxLiveSegmentCrypto.splitEnvelope(envelope)).toList().size)

    assertFalse(PopopxLiveSegmentCrypto.verifyIntegrity(root, "live-a", 4, envelope))
    assertNull(PopopxLiveSegmentCrypto.open(root, "live-a", 4, envelope))
    assertNull(PopopxLiveSegmentCrypto.open(root, "live-b", 3, envelope))
    assertNull(PopopxLiveSegmentCrypto.open(ByteArray(32) { 6 }, "live-a", 3, envelope))

    val flippedBody = envelope.copyOf()
    flippedBody[40] = (flippedBody[40].toInt() xor 1).toByte()
    assertFalse(PopopxLiveSegmentCrypto.verifyIntegrity(root, "live-a", 3, flippedBody))
    assertNull(PopopxLiveSegmentCrypto.open(root, "live-a", 3, flippedBody))

    val flippedMac = envelope.copyOf()
    flippedMac[0] = (flippedMac[0].toInt() xor 1).toByte()
    assertFalse(PopopxLiveSegmentCrypto.verifyIntegrity(root, "live-a", 3, flippedMac))

    assertNull(PopopxLiveSegmentCrypto.seal(ByteArray(16), "live-a", 0, plaintext))
    assertNull(PopopxLiveSegmentCrypto.seal(root, "", 0, plaintext))
    assertNull(PopopxLiveSegmentCrypto.seal(root, "live-a", -1, plaintext))
    assertNull(PopopxLiveSegmentCrypto.splitEnvelope(ByteArray(10)))
  }

  @Test
  fun segmentClockDerivesLatestSeqRetryBackoffAndReconnectJump() {
    assertEquals(800L, PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS)
    assertEquals(300L, PopopxLiveSegmentClock.RETRY_BACKOFF_MS)
    val epoch = 1_000_000L
    assertEquals(0, PopopxLiveSegmentClock.latestSeq(epoch, epoch))
    assertEquals(0, PopopxLiveSegmentClock.latestSeq(epoch, epoch + 799L))
    assertEquals(1, PopopxLiveSegmentClock.latestSeq(epoch, epoch + 800L))
    assertEquals(2, PopopxLiveSegmentClock.latestSeq(epoch, epoch + 1_600L))
    assertEquals(0, PopopxLiveSegmentClock.latestSeq(0L, 5_000L))
    assertEquals(0, PopopxLiveSegmentClock.latestSeq(epoch, epoch - 1L))
    assertEquals(epoch + 2_400L, PopopxLiveSegmentClock.timestampMs(epoch, 3))
    assertEquals(3, PopopxLiveSegmentClock.RECONNECT_JUMP_THRESHOLD)

    assertEquals(-1, PopopxLiveSegmentClock.nextTargetSeq(-1, -1))
    assertEquals(-1, PopopxLiveSegmentClock.nextTargetSeq(0, -1))
    assertEquals(4, PopopxLiveSegmentClock.nextTargetSeq(-1, 4))
    assertEquals(0, PopopxLiveSegmentClock.nextTargetSeq(0, 3))
    assertEquals(4, PopopxLiveSegmentClock.nextTargetSeq(0, 4))
    assertEquals(2, PopopxLiveSegmentClock.nextTargetSeq(2, 2))
    assertEquals(3, PopopxLiveSegmentClock.nextTargetSeq(5, 3))
    assertEquals(7, PopopxLiveSegmentClock.reconnectTargetSeq(epoch, epoch + 7 * 800L + 123L))
    assertEquals(0, PopopxLiveSegmentClock.reconnectTargetSeq(epoch, epoch + 100L))

    assertEquals(4, PopopxLiveSegmentClock.SKEW_LOOKAHEAD_SEGMENTS)
    assertEquals(10, PopopxLiveSegmentClock.effectiveLatestSeq(10) { false })
    assertEquals(13, PopopxLiveSegmentClock.effectiveLatestSeq(10) { it == 13 || it == 11 })
    assertEquals(14, PopopxLiveSegmentClock.effectiveLatestSeq(10) { it == 14 || it == 12 })
    assertEquals(10, PopopxLiveSegmentClock.effectiveLatestSeq(10, 0) { true })
    assertEquals(-1, PopopxLiveSegmentClock.effectiveLatestSeq(-1) { true })
  }

  @Test
  fun microsegmentPlaybackPolicyCatchesUpSmoothlyAndSkipsStaleBacklog() {
    assertEquals(2_200L, PopopxLivePlaybackPolicy.CATCH_UP_THRESHOLD_MS)
    assertEquals(1_800L, PopopxLivePlaybackPolicy.CATCH_UP_EXIT_MS)
    assertEquals(1.15f, PopopxLivePlaybackPolicy.CATCH_UP_SPEED)
    assertFalse(PopopxLivePlaybackPolicy.shouldCatchUp(2_200L))
    assertTrue(PopopxLivePlaybackPolicy.shouldCatchUp(2_201L))
    assertEquals(1.0f, PopopxLivePlaybackPolicy.catchUpSpeed(2_200L))
    assertEquals(1.15f, PopopxLivePlaybackPolicy.catchUpSpeed(2_201L))
    assertTrue(PopopxLivePlaybackPolicy.shouldCatchUp(1_801L, currentlyCatchingUp = true))
    assertFalse(PopopxLivePlaybackPolicy.shouldCatchUp(1_800L, currentlyCatchingUp = true))
    assertEquals(1.0f, PopopxLivePlaybackPolicy.catchUpSpeed(1_800L, currentlyCatchingUp = true))
    assertEquals(0L, PopopxLivePlaybackPolicy.lagMs(5_000L, 6_000L))
    assertEquals(2_400L, PopopxLivePlaybackPolicy.lagMs(10_000_000L, 7_600_000L))

    assertFalse(PopopxLivePlaybackPolicy.shouldSkipStale(lagMs = 3_999L, backlogSegments = 2))
    assertTrue(PopopxLivePlaybackPolicy.shouldSkipStale(lagMs = 4_000L, backlogSegments = 0))
    assertFalse(PopopxLivePlaybackPolicy.shouldSkipStale(lagMs = 2_200L, backlogSegments = 3))
    assertTrue(PopopxLivePlaybackPolicy.shouldSkipStale(lagMs = 2_201L, backlogSegments = 3))
    assertFalse(PopopxLivePlaybackPolicy.shouldSkipStale(lagMs = 2_201L, backlogSegments = 2))
  }

  @Test
  fun adaptiveJitterBufferExpandsOnLateOrLostSegmentsAndShrinksAfterStableHold() {
    val jitter = PopopxAdaptiveJitterBuffer()
    assertEquals(1, jitter.steadySegments)
    assertEquals(2, jitter.expandedSegments)
    assertEquals(1, jitter.targetSegments)
    assertEquals(1, jitter.observeArrival(0L))
    assertEquals(1, jitter.observeArrival(800L))
    assertEquals(1, jitter.observeArrival(1_600L))
    assertEquals(2, jitter.observeArrival(2_800L))
    assertEquals(2, jitter.observeArrival(3_600L))
    assertEquals(2, jitter.observeArrival(4_400L))
    assertEquals(2, jitter.observeArrival(5_200L))
    assertEquals(2, jitter.observeArrival(6_000L))
    assertEquals(1, jitter.observeArrival(6_800L), "stable 4s hold should shrink back to a single segment")

    assertEquals(2, jitter.observeLoss(7_600L))
    assertEquals(2, jitter.observeArrival(8_400L))
    jitter.reset()
    assertEquals(1, jitter.targetSegments)
    assertEquals(1, jitter.observeArrival(9_200L))

    assertEquals(2, jitter.observeArrival(10_000L, expectedIntervalMs = 800L, lostSegments = 1))
  }

  @Test
  fun segmentPoolKeepsRecentTenWithinByteCapAndReturnsCopies() {
    val pool = PopopxLiveSegmentPool()
    assertEquals(10, pool.maxEntries)
    assertEquals(4L * 1024L * 1024L, pool.maxBytes)
    val first = ByteArray(10) { 1 }
    assertTrue(pool.put(0, first))
    first[0] = 99
    assertEquals(1, assertNotNull(pool.get(0))[0])
    for (seq in 1..9) assertTrue(pool.put(seq, ByteArray(10) { seq.toByte() }))
    assertEquals(10, pool.size())
    assertTrue(pool.put(10, ByteArray(10) { 10 }))
    assertEquals(10, pool.size())
    assertFalse(pool.contains(0))
    assertTrue(pool.contains(10))
    assertEquals((1..10).toList(), pool.sequences())
    val served = assertNotNull(pool.get(10))
    served[0] = 77
    assertEquals(10, assertNotNull(pool.get(10))[0])

    val capped = PopopxLiveSegmentPool(maxBytes = 100L)
    assertTrue(capped.put(0, ByteArray(60) { 1 }))
    assertTrue(capped.put(1, ByteArray(60) { 2 }))
    assertEquals(listOf(1), capped.sequences())
    assertEquals(60L, capped.totalBytes())
    assertFalse(capped.put(2, ByteArray(101) { 3 }))
    assertFalse(capped.put(-1, ByteArray(10)))
    assertFalse(capped.put(3, ByteArray(0)))
    assertTrue(capped.put(2, ByteArray(40) { 4 }))
    assertEquals(listOf(1, 2), capped.sequences())
    assertEquals(100L, capped.totalBytes())
    assertTrue(capped.put(3, ByteArray(1)))
    assertEquals(listOf(2, 3), capped.sequences())
    assertEquals(41L, capped.totalBytes())
    capped.clear()
    assertEquals(0, capped.size())
    assertNull(capped.get(2))
  }

  @Test
  fun seedRankingPrioritizesMacThenWifiChargingThenWifiAndExcludesCellular() {
    val mac = candidate("mac", PopopxPeerNodeKind.MAC_NODE)
    val charging = candidate("charging", PopopxPeerNodeKind.WIFI_CHARGING)
    val wifiFriend = candidate("wifi-friend", PopopxPeerNodeKind.WIFI, sameGroupFriend = true, lastSeenMs = 5L)
    val wifiOld = candidate("wifi-old", PopopxPeerNodeKind.WIFI, lastSeenMs = 100L)
    val cellular = candidate("cell", PopopxPeerNodeKind.CELLULAR, sameGroupFriend = true)
    val disabled = candidate("off", PopopxPeerNodeKind.WIFI, canServe = false)
    val ordered = PopopxPeerRanking.seedOrder(listOf(wifiOld, cellular, wifiFriend, charging, disabled, mac))
    assertEquals(listOf("mac", "charging", "wifi-friend", "wifi-old"), ordered.map { it.peerId })
    assertEquals(0, mac.seedPriority)
    assertEquals(1, charging.seedPriority)
    assertEquals(2, wifiOld.seedPriority)
    assertEquals(99, cellular.seedPriority)
    assertFalse(cellular.eligibleForSeed)
    assertFalse(disabled.eligibleForSeed)
    assertEquals(PopopxPeerNodeKind.MAC_NODE, PopopxPeerNodeKind.fromWire("mac_node"))
    assertEquals(PopopxPeerNodeKind.WIFI_CHARGING, PopopxPeerNodeKind.fromWire("wifi_charging"))
    assertNull(PopopxPeerNodeKind.fromWire("unknown"))
  }

  @Test
  fun seedQuotaConvergesAcrossTiersAndReboundsOnFallbackOrStall() {
    val quota = PopopxSeedQuotaController()
    assertEquals(100, quota.quota)
    assertEquals(listOf(100, 50, 20), PopopxSeedQuotaController.TIERS)
    assertEquals(100, PopopxSeedQuotaController.nearestTier(99))
    assertEquals(100, PopopxSeedQuotaController.nearestTier(80))
    assertEquals(50, PopopxSeedQuotaController.nearestTier(74))
    assertEquals(50, PopopxSeedQuotaController.nearestTier(50))
    assertEquals(20, PopopxSeedQuotaController.nearestTier(30))
    assertEquals(20, PopopxSeedQuotaController.nearestTier(20))

    assertEquals(50, quota.observe(0.95, 0.05))
    assertEquals(PopopxSeedQuotaAction.CONVERGED, quota.lastAction)
    assertEquals(20, quota.observe(0.92, 0.08))
    assertEquals(PopopxSeedQuotaAction.CONVERGED, quota.lastAction)
    assertEquals(20, quota.observe(1.0, 0.0))
    assertEquals(PopopxSeedQuotaAction.UNCHANGED, quota.lastAction)
    assertEquals(50, quota.observe(0.90, 0.10))
    assertEquals(PopopxSeedQuotaAction.REBOUNDED, quota.lastAction)
    assertEquals(20, quota.observe(0.95, 0.05))
    assertEquals(100, quota.observe(0.79, 0.21))
    assertEquals(PopopxSeedQuotaAction.REBOUNDED, quota.lastAction)
    assertEquals(100, quota.observe(0.5, 0.5))
    assertEquals(PopopxSeedQuotaAction.UNCHANGED, quota.lastAction)

    val small = PopopxSeedQuotaController(initialQuota = 20)
    assertEquals(20, small.quota)
    assertEquals(50, small.observe(1.0, 0.0, stalls = 1))
    assertEquals(PopopxSeedQuotaAction.REBOUNDED, small.lastAction)
    assertEquals(50, small.observe(1.0, 0.0, stalls = 2))
    assertEquals(PopopxSeedQuotaAction.UNCHANGED, small.lastAction)

    val manual = PopopxSeedQuotaController(initialQuota = 50, autoAdjust = false)
    assertEquals(50, manual.observe(1.0, 0.0))
    assertEquals(PopopxSeedQuotaAction.UNCHANGED, manual.lastAction)
    assertEquals(0, manual.healthyWindows)

    val candidates = (0 until 25).map { candidate("p%02d".format(it)) } + cellularCandidate()
    assertEquals(25, quota.selectSeeds(candidates).size)
    val capped = PopopxSeedQuotaController(initialQuota = 20)
    val selected = capped.selectSeeds(candidates)
    assertEquals(20, selected.size)
    assertEquals((0 until 20).map { "p%02d".format(it) }, selected.map { it.peerId })
  }

  private fun cellularCandidate() = candidate("z-cell", PopopxPeerNodeKind.CELLULAR, sameGroupFriend = true)

  @Test
  fun p2pGuardPausesOnCellularLowBatteryOrDisabled() {
    assertEquals(20, PopopxLiveP2PGuard.MIN_BATTERY_PERCENT)
    val wifi = PopopxLiveP2PGuard(enabled = true, status = status(batteryPercent = 80))
    assertTrue(wifi.serveAllowed)
    assertNull(wifi.pauseReason)
    assertFalse(wifi.cellular)
    assertFalse(wifi.lowBattery)

    val chargingWifi = PopopxLiveP2PGuard(enabled = true, status = status(charging = true, batteryPercent = 80))
    assertTrue(chargingWifi.serveAllowed)

    val cellular = PopopxLiveP2PGuard(enabled = true, status = status(onWifi = false, charging = true, batteryPercent = 90))
    assertFalse(cellular.serveAllowed)
    assertEquals(PopopxP2PPauseReason.CELLULAR, cellular.pauseReason)
    assertTrue(cellular.cellular)

    val low = PopopxLiveP2PGuard(enabled = true, status = status(batteryPercent = 19))
    assertFalse(low.serveAllowed)
    assertEquals(PopopxP2PPauseReason.LOW_BATTERY, low.pauseReason)
    assertTrue(low.lowBattery)
    assertTrue(PopopxLiveP2PGuard(enabled = true, status = status(batteryPercent = 20)).serveAllowed)
    assertTrue(PopopxLiveP2PGuard(enabled = true, status = status(batteryPercent = null)).serveAllowed)

    val disabled = PopopxLiveP2PGuard(enabled = false, status = status(batteryPercent = 80))
    assertFalse(disabled.serveAllowed)
    assertEquals(PopopxP2PPauseReason.DISABLED, disabled.pauseReason)
    assertEquals(
      PopopxP2PPauseReason.DISABLED,
      PopopxLiveP2PGuard(enabled = false, status = status(onWifi = false, batteryPercent = 5)).pauseReason,
    )
  }

  @Test
  fun p2pFetchReturnsFirstValidPeerAndUsesRelayTolerantTimeout() = runBlocking {
    assertEquals(65_000L, PopopxLiveP2PFetch.PEER_TIMEOUT_MS)
    assertEquals(3, PopopxLiveP2PFetch.MAX_PARALLEL_PEERS)
    val good = "good-envelope".encodeToByteArray()
    val called = Collections.synchronizedList(mutableListOf<String>())
    val mixed = object : PopopxLivePeerTransport {
      override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? {
        called.add(peerId)
        return when (peerId) {
          "p1" -> "bad".encodeToByteArray()
          "p2" -> {
            delay(20L)
            good
          }
          "p3" -> null
          else -> {
            delay(2_000L)
            good
          }
        }
      }
    }
    val peers = listOf(candidate("p1"), candidate("p2"), candidate("p3"), candidate("p4"))
    val fetched = PopopxLiveP2PFetch.fetchFirstValid(mixed, peers, "s", 4, "addr") { it.contentEquals(good) }
    assertTrue(assertNotNull(fetched).contentEquals(good))
    assertTrue("p1" in called && "p2" in called)
    assertFalse("p4" in called)

    val throwing = object : PopopxLivePeerTransport {
      override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? {
        if (peerId == "boom") throw IllegalStateException("offline")
        return good
      }
    }
    assertTrue(
      assertNotNull(
        PopopxLiveP2PFetch.fetchFirstValid(throwing, listOf(candidate("boom"), candidate("ok")), "s", 0, "addr") {
          it.contentEquals(good)
        },
      ).contentEquals(good),
    )

    var emptyCalls = 0
    val untouched = object : PopopxLivePeerTransport {
      override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? {
        emptyCalls += 1
        return good
      }
    }
    assertNull(PopopxLiveP2PFetch.fetchFirstValid(untouched, emptyList(), "s", 0, "addr") { true })
    assertEquals(0, emptyCalls)

    val slow = object : PopopxLivePeerTransport {
      override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? {
        delay(5_000L)
        return good
      }
    }
    val started = System.nanoTime()
    assertNull(
      PopopxLiveP2PFetch.fetchFirstValid(slow, listOf(candidate("slow")), "s", 0, "addr", timeoutMs = 300L) { true },
    )
    val elapsedMs = (System.nanoTime() - started) / 1_000_000L
    assertTrue(elapsedMs >= 200L && elapsedMs < 2_500L, "expected ~300ms peer timeout, took ${elapsedMs}ms")

    val allMiss = object : PopopxLivePeerTransport {
      override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? = null
    }
    val missStarted = System.nanoTime()
    assertNull(PopopxLiveP2PFetch.fetchFirstValid(allMiss, listOf(candidate("m1"), candidate("m2")), "s", 0, "addr") { true })
    val missElapsedMs = (System.nanoTime() - missStarted) / 1_000_000L
    assertTrue(missElapsedMs < 2_000L, "expected immediate all-miss return, took ${missElapsedMs}ms")
  }

  @Test
  fun peerReceiptsVerifySignaturesAccumulateTenMegabytesAndCreditPointsIdempotently() {
    val fixture = LedgerFixture()
    val (receiverPrivate, receiverPublic) = ed25519KeyPair()
    val sixMb = 6L * 1024L * 1024L
    val fourMb = 4L * 1024L * 1024L
    val tenMb = 10L * 1024L * 1024L
    assertEquals(tenMb, ComputePointLedger.BANDWIDTH_REBATE_UNIT_BYTES)

    val first = assertNotNull(
      PopopxPeerServeReceipt.sign("r1", "live-rebate", 0, sixMb, "viewer-a", "viewer-b", 1_000L, receiverPrivate, receiverPublic),
    )
    assertTrue(first.verify())
    assertIs<PopopxBandwidthRebateResult.Accumulated>(fixture.ledger.creditBandwidthReceipt(first))
    assertEquals(0, fixture.ledger.balance())
    assertEquals(0, fixture.ledger.bandwidthRebateSummary("live-rebate").totalPoints)
    assertEquals(sixMb, fixture.ledger.bandwidthRebateSummary("live-rebate").pendingBytes)

    val duplicate = assertIs<PopopxBandwidthRebateResult.Duplicate>(fixture.ledger.creditBandwidthReceipt(first))
    assertEquals(0, duplicate.totalPoints)
    assertEquals(sixMb, duplicate.totalBytes)
    assertEquals(0, fixture.ledger.balance())

    val second = assertNotNull(
      PopopxPeerServeReceipt.sign("r2", "live-rebate", 1, fourMb, "viewer-a", "viewer-b", 2_000L, receiverPrivate, receiverPublic),
    )
    val credited = assertIs<PopopxBandwidthRebateResult.Credited>(fixture.ledger.creditBandwidthReceipt(second))
    assertEquals(1, credited.points)
    assertEquals(1, credited.totalPoints)
    assertEquals(tenMb, credited.totalBytes)
    assertEquals(1, fixture.ledger.balance())
    assertEquals(1, fixture.manager.entries.count { it.kind == PopopxCreditsEntryKind.BANDWIDTH_REBATE })
    val entry = fixture.manager.entries.first { it.kind == PopopxCreditsEntryKind.BANDWIDTH_REBATE }
    assertEquals(1, entry.amount)
    assertEquals(1, entry.balanceAfter)
    assertTrue(PopopxCreditsEntryKind.BANDWIDTH_REBATE.isIncome)

    val summary = fixture.ledger.bandwidthRebateSummary("live-rebate")
    assertEquals(tenMb, summary.totalBytes)
    assertEquals(0L, summary.pendingBytes)
    assertEquals(1, summary.totalPoints)
    assertEquals(2, summary.receipts)
    assertEquals(0, fixture.ledger.bandwidthRebateSummary("other-session").totalPoints)

    val (reopenedManager, reopenedLedger) = fixture.reopen()
    assertEquals(1, reopenedLedger.balance())
    assertEquals(1, reopenedLedger.bandwidthRebateSummary("live-rebate").totalPoints)
    assertEquals(2, reopenedLedger.bandwidthRebateSummary("live-rebate").receipts)
    val coldDuplicate = assertIs<PopopxBandwidthRebateResult.Duplicate>(reopenedLedger.creditBandwidthReceipt(second))
    assertEquals(1, coldDuplicate.totalPoints)
    assertEquals(1, reopenedManager.balance)

    assertFalse(second.copy(bytes = fourMb + 1L).verify())
    assertFalse(second.copy(sessionId = "other").verify())
    assertFalse(second.copy(signature = "").verify())
    assertIs<PopopxBandwidthRebateResult.Rejected>(fixture.ledger.creditBandwidthReceipt(second.copy(bytes = fourMb + 1L)))
    assertIs<PopopxBandwidthRebateResult.Rejected>(
      fixture.ledger.creditBandwidthReceipt(second.copy(sessionId = "")),
    )
    assertEquals(1, fixture.ledger.balance())
    assertFalse(
      assertNotNull(
        PopopxPeerServeReceipt.sign("r3", "live-rebate", 2, 0L, "viewer-a", "viewer-b", 3_000L, receiverPrivate, receiverPublic),
      ).verify(),
    )
  }

  @Test
  fun qualityControllerDowngradesUnderPressureAndRestoresAfterHold() {
    assertEquals(PopopxQualityPreset.SMOOTH_480P, PopopxQualityPreset.default)
    assertTrue(PopopxQualityPreset.SMOOTH_480P.isRecommended)
    assertEquals(480, PopopxQualityPreset.SMOOTH_480P.shortEdge)
    assertEquals(600_000, PopopxQualityPreset.SMOOTH_480P.targetBitrateBps)
    assertEquals(720, PopopxQualityPreset.HD_720P.shortEdge)
    assertEquals(1_500_000, PopopxQualityPreset.HD_720P.targetBitrateBps)
    assertEquals(1080, PopopxQualityPreset.ULTRA_1080P.shortEdge)
    assertEquals(3_000_000, PopopxQualityPreset.ULTRA_1080P.targetBitrateBps)
    val defaultConfig = config("live-default-quality")
    assertEquals("480p", defaultConfig.qualityPreset)
    assertEquals(PopopxQualityPreset.SMOOTH_480P, defaultConfig.resolvedQuality)

    val controller = PopopxLiveQualityController(preferred = PopopxQualityPreset.HD_720P)
    assertEquals(100, PopopxLiveQualityController.HIGH_CONCURRENCY_VIEWER_THRESHOLD)
    assertEquals(600L, PopopxLiveQualityController.CONGESTION_QUEUE_DELAY_MS)
    assertEquals(0.05, PopopxLiveQualityController.CONGESTION_LOSS_RATE)
    assertEquals(0.20, PopopxLiveQualityController.HIGH_FALLBACK_RATE)
    assertEquals(10_000L, PopopxLiveQualityController.RECOVERY_HOLD_MS)
    assertEquals(PopopxQualityPreset.HD_720P, controller.observe(100, 599L, 0.049, 0.199, 0L))
    assertEquals(PopopxQualityPreset.SMOOTH_480P, controller.observe(101, 0L, 0.0, 0.0, 1_000L))
    assertEquals(1_000L, controller.lastPressureAtMs)
    assertEquals(PopopxQualityPreset.SMOOTH_480P, controller.observe(50, 0L, 0.0, 0.0, 10_999L))
    assertEquals(PopopxQualityPreset.HD_720P, controller.observe(50, 0L, 0.0, 0.0, 11_000L))

    assertEquals(
      PopopxQualityPreset.SMOOTH_480P,
      PopopxLiveQualityController(preferred = PopopxQualityPreset.HD_720P).observe(1, 600L, 0.0, 0.0, 1L),
    )
    assertEquals(
      PopopxQualityPreset.SMOOTH_480P,
      PopopxLiveQualityController(preferred = PopopxQualityPreset.HD_720P).observe(1, 0L, 0.05, 0.0, 1L),
    )
    assertEquals(
      PopopxQualityPreset.SMOOTH_480P,
      PopopxLiveQualityController(preferred = PopopxQualityPreset.HD_720P).observe(1, 0L, 0.0, 0.20, 1L),
    )
    val defaultController = PopopxLiveQualityController()
    assertEquals(PopopxQualityPreset.SMOOTH_480P, defaultController.effective)
    assertEquals(PopopxQualityPreset.SMOOTH_480P, defaultController.observe(1000, 5_000L, 1.0, 1.0, 1L))
  }

  @Test
  fun hostAdaptsAggregationWindowSeedQuotaAndQuality() {
    val fixture = LedgerFixture()
    var now = 1_000_000L
    val hub = PopopxLiveRoomHub(ledger = fixture.ledger, nowMs = { now })
    assertNotNull(hub.startLive(config("live-adapt", quality = "720p").copy(createdAtMs = now)))
    assertEquals(1_500L, hub.interactionWindowMs("live-adapt"))
    val initial = assertNotNull(hub.roomSnapshot("live-adapt"))
    assertEquals(PopopxQualityPreset.HD_720P, initial.effectiveQualityPreset)
    assertEquals(100, initial.seedQuota)
    assertEquals(100, PopopxInteractionAggregator.LARGE_ROOM_VIEWER_THRESHOLD)

    for (i in 1..100) assertNotNull(hub.joinLive("live-adapt", "v$i", "V$i", now))
    val atHundred = assertNotNull(hub.roomSnapshot("live-adapt"))
    assertEquals(100, atHundred.viewerCount)
    assertEquals(1_500L, hub.interactionWindowMs("live-adapt"))
    assertEquals(PopopxQualityPreset.HD_720P, atHundred.effectiveQualityPreset)

    assertNotNull(hub.joinLive("live-adapt", "v101", "V101", now))
    val large = assertNotNull(hub.roomSnapshot("live-adapt"))
    assertEquals(101, large.viewerCount)
    assertEquals(3_000L, hub.interactionWindowMs("live-adapt"))
    assertEquals(3_000L, large.interactionWindowMs)
    assertEquals(PopopxQualityPreset.SMOOTH_480P, large.effectiveQualityPreset)

    hub.registerPeerCandidate("live-adapt", candidate("cell", PopopxPeerNodeKind.CELLULAR, sameGroupFriend = true))
    hub.registerPeerCandidate("live-adapt", candidate("wifi", PopopxPeerNodeKind.WIFI))
    hub.registerPeerCandidate("live-adapt", candidate("charging", PopopxPeerNodeKind.WIFI_CHARGING))
    val ranked = assertNotNull(hub.registerPeerCandidate("live-adapt", candidate("mac", PopopxPeerNodeKind.MAC_NODE)))
    assertEquals(listOf("mac", "charging", "wifi"), ranked.selectedSeedPeerIds)
    assertEquals(100, ranked.seedQuota)

    val afterOneHit = assertNotNull(hub.reportP2POutcome("live-adapt", hit = true, atMs = now))
    assertEquals(50, afterOneHit.seedQuota)
    assertEquals(PopopxSeedQuotaAction.CONVERGED, afterOneHit.seedQuotaAction)
    val afterTwoHits = assertNotNull(hub.reportP2POutcome("live-adapt", hit = true, atMs = now))
    assertEquals(20, afterTwoHits.seedQuota)
    assertEquals(PopopxSeedQuotaAction.CONVERGED, afterTwoHits.seedQuotaAction)

    assertTrue(hub.leaveLive("live-adapt", "v101", now))
    assertEquals(1_500L, hub.interactionWindowMs("live-adapt"))
    assertEquals(100, hub.roomSnapshot("live-adapt")?.viewerCount)

    val rebound = assertNotNull(hub.reportP2POutcome("live-adapt", hit = false, atMs = now))
    assertEquals(100, rebound.seedQuota)
    assertEquals(PopopxSeedQuotaAction.REBOUNDED, rebound.seedQuotaAction)
    assertEquals(PopopxQualityPreset.SMOOTH_480P, rebound.effectiveQualityPreset)

    for (i in 1..20) hub.reportP2POutcome("live-adapt", hit = true, atMs = now + i * 100L)
    val stabilized = assertNotNull(hub.roomSnapshot("live-adapt"))
    assertEquals(20, stabilized.seedQuota)
    assertEquals(PopopxQualityPreset.SMOOTH_480P, stabilized.effectiveQualityPreset)
    val recovered = assertNotNull(hub.reportP2POutcome("live-adapt", hit = true, atMs = now + 12_000L))
    assertEquals(PopopxQualityPreset.HD_720P, recovered.effectiveQualityPreset)
  }

  @Test
  fun hostPeerAdvertAndClockAlignedStagePullResolveThroughLocatorWindow() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    var now = 200_000L
    val contentKey = ByteArray(32) { 5 }
    val host = PopopxLiveRoomHub(
      nowMs = { now },
      transport = hostTransport,
      localPeerId = "host-peer",
      deviceStatus = { status() },
    )
    val viewer = PopopxLiveRoomHub(
      nowMs = { now },
      transport = viewerTransport,
      localPeerId = "viewer-peer",
      deviceStatus = { status() },
    )
    val session = "live-stage-clock"
    val cfg = config(session).copy(
      targetKind = "group",
      targetId = "#1",
      groupId = 1L,
      hostId = "host-stage",
      stageMode = PopopxStageMode.MEETING.wireValue,
      createdAtMs = now,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    val hostPeerFrame = assertNotNull(hostTransport.frames.firstOrNull { it.op == "peer" })
    val hostAdvert = assertNotNull(PopopxLiveTransportWire.openPeer(contentKey, session, hostPeerFrame.payload))
    assertEquals("host-peer", hostAdvert.peerId)
    assertEquals("host-stage", hostAdvert.viewerId)
    assertEquals("wifi", hostAdvert.nodeKind)
    assertTrue(hostAdvert.canServe)
    assertTrue(hostAdvert.sameGroupFriend)

    viewer.onTransportFrame(announce)
    viewer.onTransportFrame(hostPeerFrame)
    assertNotNull(viewer.joinLive(session, "viewer-b", "Bob"))
    val join = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "join" })
    host.onTransportFrame(join)
    assertTrue(hostTransport.frames.count { it.op == "peer" } >= 2)
    hostTransport.frames.filter { it.op == "state" || it.op == "peer" }.forEach { viewer.onTransportFrame(it) }
    assertTrue(assertNotNull(viewer.roomSnapshot(session)).selectedSeedPeerIds.contains("host-peer"))

    val timestamp = now + 1_600L
    assertTrue(host.publishStageSpeakerSegment(session, "host-stage", "stage-frame-two".encodeToByteArray(), timestamp))
    val addressTwo = assertNotNull(
      PopopxStageTrackCrypto.deriveTrackAddress(root, session, "host-stage", 2),
    )
    assertTrue(awaitUpload(network, addressTwo).isNotEmpty())
    assertTrue(viewer.hasStageSegmentLocator(session, "host-stage", 2))
    assertFalse(viewer.hasStageSegmentLocator(session, "host-stage", 1))
    assertEquals(2, viewer.readyStageSegmentSeq(session, "host-stage", latest = 5, minExclusive = 0, lookback = 8))
    val opened = assertIs<PopopxSegmentOpenResult.Opened>(
      viewer.openStageSpeakerSegmentSuspend(session, "viewer-b", "host-stage", 2),
    )
    assertEquals("stage-frame-two", opened.plaintext.decodeToString())
  }

  @Test
  fun smpP2PCarrierBudgetAdmitsOnlyLowBitrateLanes() {
    assertEquals(24_400L, PopopxLiveP2PFetch.estimatedSegmentBytes(220_000, 24_000))
    assertEquals(66_400L, PopopxLiveP2PFetch.estimatedSegmentBytes(600_000, 64_000))
    assertEquals(2_400L, PopopxLiveP2PFetch.estimatedSegmentBytes(0, 24_000))
    assertFalse(PopopxLiveP2PFetch.fitsSmpCarrier(600_000, 64_000))
    assertFalse(PopopxLiveP2PFetch.fitsSmpCarrier(600_000, 32_000))
    assertFalse(PopopxLiveP2PFetch.fitsSmpCarrier(1_500_000, 64_000))
    assertFalse(PopopxLiveP2PFetch.fitsSmpCarrier(1_500_000, 32_000))
    assertTrue(PopopxLiveP2PFetch.fitsSmpCarrier(220_000, 24_000))
    assertTrue(PopopxLiveP2PFetch.fitsSmpCarrier(220_000, 32_000))
    assertTrue(PopopxLiveP2PFetch.fitsSmpCarrier(0, 24_000))
    assertTrue(PopopxLiveP2PFetch.fitsSmpCarrier(220_000, 64_000))
  }

  @Test
  fun defaultSmpBudgetSkipsHighBitrateMainP2PButAllowsAudioOnlyStageP2P() = runBlocking {
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    var now = 500_000L
    val contentKey = ByteArray(32) { 7 }
    val mainPeerCalls = Collections.synchronizedList(mutableListOf<String>())
    val stagePeerCalls = Collections.synchronizedList(mutableListOf<String>())
    val host = PopopxLiveRoomHub(
      nowMs = { now },
      transport = hostTransport,
      localPeerId = "host-peer",
      deviceStatus = { status() },
    )
    val viewer = PopopxLiveRoomHub(
      nowMs = { now },
      transport = viewerTransport,
      peerTransport = object : PopopxLivePeerTransport {
        override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? {
          mainPeerCalls.add("$peerId|$seq")
          return network.objects[address]?.copyOf()
        }

        override suspend fun fetchStageSegment(
          peerId: String,
          sessionId: String,
          speakerId: String,
          seq: Int,
          address: String,
        ): ByteArray? {
          stagePeerCalls.add("$peerId|$speakerId|$seq")
          return network.objects[address]?.copyOf()
        }
      },
      localPeerId = "viewer-peer",
      deviceStatus = { status() },
    )
    val session = "live-budget"
    val cfg = config(session, quality = "720p").copy(
      targetKind = "group",
      targetId = "#1",
      groupId = 1L,
      hostId = "host-budget",
      stageMode = PopopxStageMode.MEETING.wireValue,
      createdAtMs = now,
    )
    assertNotNull(host.startLive(cfg, contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val hostPeerFrame = assertNotNull(hostTransport.frames.firstOrNull { it.op == "peer" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    viewer.onTransportFrame(announce)
    viewer.onTransportFrame(hostPeerFrame)
    assertNotNull(viewer.joinLive(session, "viewer-b", "Bob"))
    viewerTransport.frames.filter { it.op == "join" || it.op == "peer" }.forEach { host.onTransportFrame(it) }
    hostTransport.frames.filter { it.op == "state" || it.op == "peer" }.forEach { viewer.onTransportFrame(it) }
    assertTrue(assertNotNull(viewer.roomSnapshot(session)).selectedSeedPeerIds.contains("host-peer"))

    val address0 = assertNotNull(PopopxLiveSegmentCrypto.deriveSegmentAddress(root, announcement.liveId, 0))
    assertNull(host.publishHostSegment(session, "main-frame-0".encodeToByteArray(), now))
    val envelope0 = awaitUpload(network, address0)
    assertEquals("main-frame-0", assertNotNull(PopopxLiveSegmentCrypto.open(root, announcement.liveId, 0, envelope0)).decodeToString())
    val openedMain = assertIs<PopopxSegmentOpenResult.Opened>(
      viewer.openViewerSegmentSuspend(session, "viewer-b", 0),
    )
    assertEquals("main-frame-0", openedMain.plaintext.decodeToString())
    assertTrue(mainPeerCalls.isEmpty(), "720p main track should skip SMP P2P on throughput budget")
    assertEquals(1, viewerTransport.downloadAtCalls)
    val afterMain = assertNotNull(viewer.roomSnapshot(session))
    assertEquals(0, afterMain.p2pHits)
    assertEquals(0, afterMain.p2pMisses)

    assertNotNull(host.setStageCameraEnabled(session, "host-budget", false, now + 100L))
    hostTransport.frames.filter { it.op == "state" || it.op == "peer" || it.op == "stage" }.forEach { viewer.onTransportFrame(it) }
    val hostSeat = assertNotNull(viewer.stageSnapshot(session)).seats.first { it.speakerId == "host-budget" }
    assertFalse(hostSeat.effectiveProfile.cameraEnabled)
    assertEquals(0, hostSeat.effectiveProfile.videoBitrateBps)
    assertEquals(24_000, hostSeat.effectiveProfile.audioBitrateBps)

    assertTrue(host.publishStageSpeakerSegment(session, "host-budget", "audio-frame-0".encodeToByteArray(), now + 200L))
    val trackAddress = assertNotNull(PopopxStageTrackCrypto.deriveTrackAddress(root, session, "host-budget", 0))
    val stageEnvelope = awaitUpload(network, trackAddress)
    val openedStage = assertIs<PopopxSegmentOpenResult.Opened>(
      viewer.openStageSpeakerSegmentSuspend(session, "viewer-b", "host-budget", 0),
    )
    assertEquals("audio-frame-0", openedStage.plaintext.decodeToString())
    assertEquals(listOf("host-peer|host-budget|0"), stagePeerCalls)
    assertEquals(1, viewerTransport.downloadAtCalls)
    val afterStage = assertNotNull(viewer.roomSnapshot(session))
    assertEquals(1, afterStage.p2pHits)
    assertEquals(0, afterStage.p2pMisses)
    assertEquals(stageEnvelope.size.toLong(), afterStage.p2pSavedXftpBytes)
  }

  @Test
  fun hostQualityDowngradesOnUplinkCongestionAndRecoversAfterHold() {
    val fixture = LedgerFixture()
    var now = 2_000_000L
    val hub = PopopxLiveRoomHub(ledger = fixture.ledger, nowMs = { now })
    assertNotNull(hub.startLive(config("live-quality", quality = "720p").copy(createdAtMs = now)))
    assertNotNull(hub.joinLive("live-quality", "v1", "Alice", now))
    assertEquals(PopopxQualityPreset.HD_720P, hub.roomSnapshot("live-quality")?.effectiveQualityPreset)

    assertNotNull(hub.reportUplinkSample("live-quality", queueDelayMs = 650L, packetLossRate = 0.0, atMs = now + 1_000L))
    assertEquals(PopopxQualityPreset.SMOOTH_480P, hub.roomSnapshot("live-quality")?.effectiveQualityPreset)
    assertNotNull(hub.reportUplinkSample("live-quality", queueDelayMs = 0L, packetLossRate = 0.0, atMs = now + 5_000L))
    assertEquals(PopopxQualityPreset.SMOOTH_480P, hub.roomSnapshot("live-quality")?.effectiveQualityPreset)
    assertNotNull(hub.reportUplinkSample("live-quality", queueDelayMs = 0L, packetLossRate = 0.0, atMs = now + 11_000L))
    assertEquals(PopopxQualityPreset.HD_720P, hub.roomSnapshot("live-quality")?.effectiveQualityPreset)

    assertNotNull(hub.reportUplinkSample("live-quality", queueDelayMs = 0L, packetLossRate = 0.05, atMs = now + 12_000L))
    assertEquals(PopopxQualityPreset.SMOOTH_480P, hub.roomSnapshot("live-quality")?.effectiveQualityPreset)
    assertNotNull(hub.reportUplinkSample("live-quality", queueDelayMs = 0L, packetLossRate = 0.0, atMs = now + 22_000L))
    assertEquals(PopopxQualityPreset.HD_720P, hub.roomSnapshot("live-quality")?.effectiveQualityPreset)
  }

  @Test
  fun deterministicHubPullPeerReuseFallbackGuardAndRebateStayWired() = runBlocking {
    val hostFixture = LedgerFixture()
    val viewerFixture = LedgerFixture()
    val viewerTwoFixture = LedgerFixture()
    val viewerThreeFixture = LedgerFixture()
    val network = SegmentNetwork()
    val hostTransport = DeterministicFakeTransport(network)
    val viewerTransport = DeterministicFakeTransport(network)
    val viewerTwoTransport = DeterministicFakeTransport(network)
    val viewerThreeTransport = DeterministicFakeTransport(network)
    var hostNow = 10_000L
    var viewerNow = 10_000L
    var viewerStatus = status(onWifi = true, charging = false, batteryPercent = 80)
    var viewerTwoStatus = status(onWifi = true, charging = false, batteryPercent = 80)
    var viewerThreeStatus = status(onWifi = true, charging = false, batteryPercent = 80)
    val contentKey = ByteArray(32) { 9 }

    val host = PopopxLiveRoomHub(
      ledger = hostFixture.ledger,
      nowMs = { hostNow },
      transport = hostTransport,
      localPeerId = "host-peer",
      deviceStatus = { status() },
    )
    val viewer = PopopxLiveRoomHub(
      ledger = viewerFixture.ledger,
      nowMs = { viewerNow },
      transport = viewerTransport,
      localPeerId = "viewer-peer",
      deviceStatus = { viewerStatus },
    )
    val peerFetches = Collections.synchronizedList(mutableListOf<String>())
    val viewerTwo = PopopxLiveRoomHub(
      ledger = viewerTwoFixture.ledger,
      nowMs = { viewerNow },
      transport = viewerTwoTransport,
      peerTransport = object : PopopxLivePeerTransport {
        override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? {
          peerFetches.add("$peerId|$seq")
          return if (peerId == "viewer-peer") viewer.segmentForPeer(sessionId, seq) else null
        }
      },
      localPeerId = "viewer2-peer",
      deviceStatus = { viewerTwoStatus },
      p2pCarrierBudgetCheck = { _, _ -> true },
    )
    val viewerThreePeerCalls = Collections.synchronizedList(mutableListOf<String>())
    val viewerThree = PopopxLiveRoomHub(
      ledger = viewerThreeFixture.ledger,
      nowMs = { viewerNow },
      transport = viewerThreeTransport,
      peerTransport = object : PopopxLivePeerTransport {
        override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? {
          viewerThreePeerCalls.add("$peerId|$seq")
          return if (peerId == "bad-peer") "corrupted-peer-bytes".encodeToByteArray() else null
        }
      },
      localPeerId = "viewer3-peer",
      deviceStatus = { viewerThreeStatus },
      p2pCarrierBudgetCheck = { _, _ -> true },
    )

    assertNotNull(host.startLive(config("live-dist", quality = "720p"), contentKey))
    val announce = assertNotNull(hostTransport.frames.firstOrNull { it.op == "announce" })
    val announcement = assertNotNull(PopopxLiveTransportWire.decodeAnnouncement(announce))
    assertTrue(announcement.deterministic)
    val liveId = announcement.liveId
    val epoch = announcement.epochStartMs
    val root = assertNotNull(base64UrlDecode(announcement.segmentRootKey))
    assertEquals(32, root.size)
    assertEquals(PopopxQualityPreset.HD_720P, host.roomSnapshot("live-dist")?.effectiveQualityPreset)
    assertTrue(assertNotNull(host.roomSnapshot("live-dist")).deterministicSegments)

    viewer.onTransportFrame(announce)
    val viewerInitial = assertNotNull(viewer.roomSnapshot("live-dist"))
    assertTrue(viewerInitial.deterministicSegments)
    assertEquals(liveId, viewerInitial.liveId)
    assertEquals(epoch, viewerInitial.epochStartMs)
    assertEquals(PopopxQualityPreset.HD_720P, viewerInitial.effectiveQualityPreset)
    assertTrue(viewer.deterministicSegmentsEnabled("live-dist"))
    assertEquals(0, viewer.expectedSegmentSeq("live-dist", hostNow))
    assertEquals(0, viewer.expectedSegmentSeq("live-dist", hostNow + 799L))
    assertEquals(1, viewer.expectedSegmentSeq("live-dist", hostNow + 800L))
    assertEquals(7, viewer.reconnectSegmentSeq("live-dist", hostNow + 6_000L))
    assertEquals(0, viewer.nextSegmentTargetSeq("live-dist", -1, hostNow))
    assertEquals(10, viewer.nextSegmentTargetSeq("live-dist", 0, hostNow + 8_000L))

    assertNotNull(viewer.joinLive("live-dist", "viewer-b", "Bob"))
    val toHost = viewerTransport.frames.filter { it.op == "join" || it.op == "peer" }
    assertTrue(toHost.any { it.op == "join" })
    assertTrue(toHost.any { it.op == "peer" })
    toHost.forEach { host.onTransportFrame(it) }
    assertEquals(1, host.roomSnapshot("live-dist")?.viewerCount)
    val stateAfterJoin = assertNotNull(hostTransport.frames.lastOrNull { it.op == "state" })
    viewer.onTransportFrame(stateAfterJoin)
    assertEquals(1, viewer.roomSnapshot("live-dist")?.viewerCount)

    val address0 = assertNotNull(PopopxLiveSegmentCrypto.deriveSegmentAddress(root, liveId, 0))
    assertNull(host.publishHostSegment("live-dist", "frame-0".encodeToByteArray(), hostNow))
    val envelope0 = awaitUpload(network, address0)
    assertTrue(hostTransport.frames.none { it.op == "index" })
    assertEquals(1, hostTransport.uploadAtCalls)
    assertEquals(0, hostTransport.legacyUploadCalls)
    assertTrue(PopopxLiveSegmentCrypto.verifyIntegrity(root, liveId, 0, envelope0))
    assertEquals("frame-0", assertNotNull(PopopxLiveSegmentCrypto.open(root, liveId, 0, envelope0)).decodeToString())

    val openedByXftp = assertIs<PopopxSegmentOpenResult.Opened>(
      viewer.openViewerSegmentSuspend("live-dist", "viewer-b", 0),
    )
    assertEquals("frame-0", openedByXftp.plaintext.decodeToString())
    assertEquals(1, viewerTransport.downloadAtCalls)
    assertEquals(0, viewerTransport.legacyUploadCalls)
    assertEquals(0, viewer.roomSnapshot("live-dist")?.p2pHits)
    assertEquals(0, viewer.roomSnapshot("live-dist")?.p2pMisses)
    assertTrue(assertNotNull(viewer.segmentForPeer("live-dist", 0)).contentEquals(envelope0))
    assertNull(viewer.segmentForPeer("live-dist", 99))
    assertIs<PopopxSegmentOpenResult.Opened>(viewer.openViewerSegmentSuspend("live-dist", "viewer-b", 0))
    assertEquals(1, viewerTransport.downloadAtCalls)

    viewerTwo.onTransportFrame(announce)
    assertNotNull(viewerTwo.joinLive("live-dist", "viewer-c", "Carol"))
    val viewerOnePeerFrame = assertNotNull(viewerTransport.frames.firstOrNull { it.op == "peer" })
    viewerTwo.onTransportFrame(viewerOnePeerFrame)
    assertEquals(listOf("viewer-peer"), viewerTwo.roomSnapshot("live-dist")?.selectedSeedPeerIds)
    val openedByPeer = assertIs<PopopxSegmentOpenResult.Opened>(
      viewerTwo.openViewerSegmentSuspend("live-dist", "viewer-c", 0),
    )
    assertEquals("frame-0", openedByPeer.plaintext.decodeToString())
    assertEquals(0, viewerTwoTransport.downloadAtCalls)
    assertTrue(peerFetches.contains("viewer-peer|0"))
    val viewerTwoAfterHit = assertNotNull(viewerTwo.roomSnapshot("live-dist"))
    assertEquals(1, viewerTwoAfterHit.p2pHits)
    assertEquals(0, viewerTwoAfterHit.p2pMisses)
    assertEquals(envelope0.size.toLong(), viewerTwoAfterHit.p2pSavedXftpBytes)
    assertEquals(50, viewerTwoAfterHit.seedQuota)
    assertEquals(PopopxSeedQuotaAction.CONVERGED, viewerTwoAfterHit.seedQuotaAction)

    val address1 = assertNotNull(PopopxLiveSegmentCrypto.deriveSegmentAddress(root, liveId, 1))
    assertNull(host.publishHostSegment("live-dist", "frame-1".encodeToByteArray(), hostNow + 800L))
    val envelope1 = awaitUpload(network, address1)
    assertTrue(hostTransport.frames.none { it.op == "index" })
    viewerThree.onTransportFrame(announce)
    assertNotNull(viewerThree.joinLive("live-dist", "viewer-d", "Dave"))
    assertNotNull(viewerThree.registerPeerCandidate("live-dist", candidate("bad-peer")))
    val startedFallback = System.nanoTime()
    val openedByFallback = assertIs<PopopxSegmentOpenResult.Opened>(
      viewerThree.openViewerSegmentSuspend("live-dist", "viewer-d", 1),
    )
    val fallbackElapsedMs = (System.nanoTime() - startedFallback) / 1_000_000L
    assertEquals("frame-1", openedByFallback.plaintext.decodeToString())
    assertTrue(viewerThreePeerCalls.contains("bad-peer|1"), "expected P2P peer attempt before XFTP fallback")
    assertTrue(fallbackElapsedMs < 2_000L, "expected prompt XFTP fallback after bad peer data, took ${fallbackElapsedMs}ms")
    assertEquals(1, viewerThreeTransport.downloadAtCalls)
    assertTrue(assertNotNull(viewerThree.segmentForPeer("live-dist", 1)).contentEquals(envelope1))
    val viewerThreeAfterMiss = assertNotNull(viewerThree.roomSnapshot("live-dist"))
    assertEquals(0, viewerThreeAfterMiss.p2pHits)
    assertEquals(1, viewerThreeAfterMiss.p2pMisses)
    assertEquals(0L, viewerThreeAfterMiss.p2pSavedXftpBytes)
    assertEquals(PopopxQualityPreset.SMOOTH_480P, viewerThreeAfterMiss.effectiveQualityPreset)

    val (receiverPrivate, receiverPublic) = ed25519KeyPair()
    val sixMb = 6L * 1024L * 1024L
    val fourMb = 4L * 1024L * 1024L
    val tenMb = 10L * 1024L * 1024L
    val receiptOne = assertNotNull(
      PopopxPeerServeReceipt.sign("serve-1", "live-dist", 0, sixMb, "viewer-peer", "viewer2-peer", 10_500L, receiverPrivate, receiverPublic),
    )
    assertTrue(receiptOne.verify())
    val accumulated = assertIs<PopopxBandwidthRebateResult.Accumulated>(
      viewer.recordPeerServeReceipt("live-dist", receiptOne),
    )
    assertEquals(0, accumulated.totalPoints)
    assertEquals(sixMb, accumulated.totalBytes)
    assertEquals(0, viewerFixture.ledger.balance())
    val duplicate = assertIs<PopopxBandwidthRebateResult.Duplicate>(
      viewer.recordPeerServeReceipt("live-dist", receiptOne),
    )
    assertEquals(0, duplicate.totalPoints)
    assertEquals(sixMb, duplicate.totalBytes)

    val receiptTwo = assertNotNull(
      PopopxPeerServeReceipt.sign("serve-2", "live-dist", 1, fourMb, "viewer-peer", "viewer2-peer", 11_000L, receiverPrivate, receiverPublic),
    )
    val credited = assertIs<PopopxBandwidthRebateResult.Credited>(
      viewer.recordPeerServeReceipt("live-dist", receiptTwo),
    )
    assertEquals(1, credited.points)
    assertEquals(1, credited.totalPoints)
    assertEquals(tenMb, credited.totalBytes)
    assertEquals(1, viewerFixture.ledger.balance())
    assertEquals(1, viewerFixture.manager.entries.count { it.kind == PopopxCreditsEntryKind.BANDWIDTH_REBATE })
    val summary = viewer.bandwidthRebateSummary("live-dist")
    assertEquals(tenMb, summary.totalBytes)
    assertEquals(1, summary.totalPoints)
    assertEquals(2, summary.receipts)
    val viewerAfterRebate = assertNotNull(viewer.roomSnapshot("live-dist"))
    assertEquals(tenMb, viewerAfterRebate.p2pServedBytes)
    assertEquals(1, viewerAfterRebate.bandwidthRebatePoints)

    val badSignature = receiptTwo.copy(bytes = fourMb + 1L)
    assertFalse(badSignature.verify())
    val rejectedSignature = assertIs<PopopxBandwidthRebateResult.Rejected>(
      viewer.recordPeerServeReceipt("live-dist", badSignature),
    )
    assertEquals("bad receipt signature", rejectedSignature.reason)
    val otherSession = assertNotNull(
      PopopxPeerServeReceipt.sign("serve-3", "other-live", 0, tenMb, "viewer-peer", "viewer2-peer", 12_000L, receiverPrivate, receiverPublic),
    )
    val rejectedSession = assertIs<PopopxBandwidthRebateResult.Rejected>(
      viewer.recordPeerServeReceipt("live-dist", otherSession),
    )
    assertEquals("session mismatch", rejectedSession.reason)
    assertEquals(1, viewerFixture.ledger.balance())
    val (reopenedManager, reopenedLedger) = viewerFixture.reopen()
    assertEquals(1, reopenedLedger.balance())
    assertEquals(1, reopenedManager.balance)
    assertEquals(1, reopenedLedger.bandwidthRebateSummary("live-dist").totalPoints)
    assertEquals(2, reopenedLedger.bandwidthRebateSummary("live-dist").receipts)

    assertNotNull(viewer.segmentForPeer("live-dist", 0))
    viewerStatus = status(onWifi = false, charging = true, batteryPercent = 90)
    assertNull(viewer.segmentForPeer("live-dist", 0))
    viewer.tick("live-dist", 12_500L)
    assertEquals(PopopxP2PPauseReason.CELLULAR, viewer.roomSnapshot("live-dist")?.p2pGuard?.pauseReason)
    assertFalse(assertNotNull(viewer.roomSnapshot("live-dist")?.p2pGuard).serveAllowed)

    viewerStatus = status(onWifi = true, charging = false, batteryPercent = 19)
    assertNull(viewer.segmentForPeer("live-dist", 0))
    viewer.tick("live-dist", 12_600L)
    assertEquals(PopopxP2PPauseReason.LOW_BATTERY, viewer.roomSnapshot("live-dist")?.p2pGuard?.pauseReason)

    viewerStatus = status(onWifi = true, charging = false, batteryPercent = 20)
    assertNotNull(viewer.segmentForPeer("live-dist", 0))
    val disabled = assertNotNull(viewer.setBandwidthSharingEnabled("live-dist", enabled = false))
    assertFalse(disabled.p2pSharingEnabled)
    assertEquals(PopopxP2PPauseReason.DISABLED, disabled.p2pGuard?.pauseReason)
    assertNull(viewer.segmentForPeer("live-dist", 0))
    val reenabled = assertNotNull(viewer.setBandwidthSharingEnabled("live-dist", enabled = true))
    assertTrue(reenabled.p2pSharingEnabled)
    assertNotNull(viewer.segmentForPeer("live-dist", 0))

    viewerStatus = status(onWifi = false, charging = false, batteryPercent = 80)
    val announced = assertNotNull(viewer.announcePeer("live-dist", "viewer-b", atMs = 12_700L))
    assertFalse(assertNotNull(announced.p2pGuard).serveAllowed)
    val cellularPeerFrame = assertNotNull(viewerTransport.frames.lastOrNull { it.op == "peer" })
    val cellularAdvert = assertNotNull(
      PopopxLiveTransportWire.openPeer(contentKey, "live-dist", cellularPeerFrame.payload),
    )
    assertEquals("cellular", cellularAdvert.nodeKind)
    assertFalse(cellularAdvert.canServe)
  }

  @Test
  fun partitionLoadedItemsDropsLiveAndChannelCarrierHistory() {
    val now = Instant.parse("2026-12-31T12:00:00Z")
    fun row(id: Long, text: String): ChatItem = ChatItem(
      chatDir = CIDirection.GroupSnd(),
      meta = CIMeta(
        itemId = id,
        itemTs = now,
        itemText = text,
        itemStatus = CIStatus.SndNew(),
        sentViaProxy = null,
        createdAt = now,
        updatedAt = now,
        itemForwarded = null,
        itemDeleted = null,
        itemEdited = false,
        itemTimed = null,
        itemLive = null,
        userMention = false,
        deletable = true,
        editable = true,
        showGroupAsSender = false,
      ),
      content = CIContent.SndMsgContent(MsgContent.MCText(text)),
      reactions = emptyList(),
    )
    val items = listOf(
      row(1, "hello"),
      row(2, "PPXLV1:live_segment_frame"),
      row(3, "PPXCH1:channel_carrier"),
      row(4, "world"),
      row(5, "PPXLV1B:[{\"op\":\"p2p_resp\"}]"),
    )
    val (visible, carriers) = PopopxLiveChannelInbound.partitionLoadedItems(items)
    assertEquals(listOf(1L, 4L), visible.map { it.id })
    assertEquals(listOf(2L, 3L, 5L), carriers)
    assertEquals(emptyList(), PopopxLiveChannelInbound.partitionLoadedItems(visible).second)
  }
}
