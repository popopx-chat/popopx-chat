package chat.popopx.app.live

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxTipResult
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.live.PopopxActionCueQueue
import chat.popopx.common.live.PopopxActionCueSnapshot
import chat.popopx.common.live.PopopxActionCueStatus
import chat.popopx.common.live.PopopxActionQueueResult
import chat.popopx.common.live.PopopxLiveAction
import chat.popopx.common.live.PopopxLiveActionCatalog
import chat.popopx.common.live.PopopxLiveActionTipPayload
import chat.popopx.common.live.PopopxLiveChatGate
import chat.popopx.common.live.PopopxLiveChatGateResult
import chat.popopx.common.live.PopopxLiveChatPolicy
import chat.popopx.common.live.PopopxLiveGateState
import chat.popopx.common.live.PopopxLivePaywallGate
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveSessionConfig
import chat.popopx.common.live.PopopxLiveWire
import chat.popopx.common.media.pipeline.PopopxMemorySegmentStorage
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import com.russhwolf.settings.PropertiesSettings
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxLiveFeatureTest {
  private class Fixture {
    val defaults = PropertiesSettings(Properties()) { }
    val store = PopopxCommerceStore(defaults)
    val signature = PopopxCommerceSignature(defaults)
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
      store = store,
      signature = signature,
      nowMs = { now },
      newId = { "ledger.${++nextId}" },
    )
    val storage = PopopxMemorySegmentStorage()
    val hub = PopopxLiveRoomHub(
      ledger = ledger,
      storage = storage,
      nowMs = { now },
    )

    fun seed(amount: Int) {
      seedCount += 1
      check(manager.claimRedPacket("seed.$seedCount", amount, "seed"))
    }

    fun config(
      sessionId: String = "live-1",
      paid: Boolean = false,
      points: Int = 10,
      chatPolicy: String = PopopxLiveChatPolicy.EVERYONE,
      actions: List<PopopxLiveAction> = PopopxLiveActionCatalog.defaults(),
      quality: String = "720p",
    ): PopopxLiveSessionConfig = PopopxLiveSessionConfig(
      sessionId = sessionId,
      title = "Test live",
      hostId = "host-1",
      hostName = "Host",
      qualityPreset = quality,
      requiresPoints = paid,
      entrancePoints = points,
      chatPolicy = chatPolicy,
      actions = actions,
    )
  }

  @Test
  fun paywallGateRunsPreviewLockUnlockAndInsufficientStateMachine() {
    val fixture = Fixture()
    fixture.seed(20)

    val free = PopopxLivePaywallGate(requiredPoints = 0, previewDurationMs = PopopxLivePaywallGate.DEFAULT_PREVIEW_MS)
    val freeState = free.start(1_000L)
    assertEquals(PopopxLiveGateState.Free, freeState)
    assertTrue(free.canPlay)
    assertFalse(free.overlayVisible)
    assertFalse(free.beginUnlock())

    val gate = PopopxLivePaywallGate(requiredPoints = 10, previewDurationMs = PopopxLivePaywallGate.DEFAULT_PREVIEW_MS)
    val preview = assertIs<PopopxLiveGateState.Preview>(gate.start(1_000L, fixture.ledger, "live-gate"))
    assertEquals(16_000L, preview.endsAtMs)
    assertEquals(15_000L, gate.previewRemainingMs(1_000L))
    assertTrue(gate.canPlay)
    assertFalse(gate.overlayVisible)
    assertEquals(PopopxLiveGateState.Preview(16_000L), gate.tick(15_999L))
    assertEquals(PopopxLiveGateState.Locked, gate.tick(16_000L))
    assertFalse(gate.canPlay)
    assertTrue(gate.overlayVisible)
    assertEquals(0L, gate.previewRemainingMs(16_000L))

    assertTrue(gate.beginUnlock())
    assertEquals(PopopxLiveGateState.Unlocking, gate.state)
    assertFalse(gate.canPlay)
    assertTrue(gate.overlayVisible)
    assertFalse(gate.beginUnlock())

    val insufficient = assertIs<PopopxLiveGateState.Insufficient>(
      gate.completeUnlock(PopopxUnlockResult.Insufficient(balance = 3, required = 10)),
    )
    assertEquals(3, insufficient.balance)
    assertEquals(10, insufficient.required)
    assertFalse(gate.canPlay)
    assertTrue(gate.overlayVisible)

    val failed = assertIs<PopopxLiveGateState.Failed>(
      gate.completeUnlock(PopopxUnlockResult.Rejected("offline")),
    )
    assertEquals("offline", failed.reason)
    assertFalse(gate.canPlay)
    assertTrue(gate.beginUnlock())

    val unlocked = assertIs<PopopxUnlockResult.Unlocked>(fixture.ledger.unlockLive("live-gate", 10))
    val unlockedState = assertIs<PopopxLiveGateState.Unlocked>(gate.completeUnlock(unlocked))
    assertEquals(unlocked.receipt, unlockedState.receipt)
    assertTrue(gate.canPlay)
    assertFalse(gate.overlayVisible)
    assertFalse(gate.beginUnlock())

    val restored = PopopxLivePaywallGate(requiredPoints = 10)
    val restoredState = assertIs<PopopxLiveGateState.Unlocked>(
      restored.start(2_000L, fixture.ledger, "live-gate"),
    )
    assertEquals(unlocked.receipt, restoredState.receipt)
    assertTrue(restored.canPlay)
    assertFalse(restored.overlayVisible)

    val fresh = PopopxLivePaywallGate(requiredPoints = 10)
    assertIs<PopopxLiveGateState.Unlocked>(fresh.restoreUnlocked(unlocked.receipt))
    assertTrue(fresh.canPlay)
  }

  @Test
  fun hubPaywallPreviewLocksThenUnlockDebitsOnceForEveryViewer() {
    val fixture = Fixture()
    fixture.seed(40)
    val startAt = fixture.now
    val config = fixture.config(paid = true, points = 10)
    assertNotNull(fixture.hub.startLive(config))
    assertNull(fixture.hub.startLive(config))
    assertNull(fixture.hub.startLive(fixture.config(sessionId = "invalid", paid = true, points = 0)))

    val handle = assertNotNull(fixture.hub.joinLive("live-1", "v1", "Alice"))
    assertIs<PopopxLiveGateState.Preview>(handle.gate.state)
    assertEquals(startAt + 15_000L, (handle.gate.state as PopopxLiveGateState.Preview).endsAtMs)
    assertTrue(handle.gate.canPlay)
    assertEquals(1, fixture.hub.roomSnapshot("live-1")?.viewerCount)
    assertEquals(setOf("v1"), fixture.hub.roomSnapshot("live-1")?.onlineViewerIds)

    val publication = assertNotNull(fixture.hub.publishHostSegment("live-1", "frame-0".encodeToByteArray()))
    assertEquals(1, fixture.storage.totalUploads())
    assertEquals(0, publication.index.segmentIndex)
    val previewOpen = assertIs<PopopxSegmentOpenResult.Opened>(fixture.hub.openViewerSegment("live-1", "v1", 0))
    assertEquals("frame-0", previewOpen.plaintext.decodeToString())

    fixture.now = startAt + 15_000L
    fixture.hub.tick("live-1")
    assertIs<PopopxLiveGateState.Locked>(fixture.hub.viewerGateState("live-1", "v1"))
    val lockedOpen = assertIs<PopopxSegmentOpenResult.Refused>(fixture.hub.openViewerSegment("live-1", "v1", 0))
    assertEquals("paywall locked", lockedOpen.reason)

    val unlocked = assertIs<PopopxUnlockResult.Unlocked>(fixture.hub.unlockViewer("live-1", "v1"))
    assertEquals(30, fixture.ledger.balance())
    assertTrue(fixture.hub.viewerHasPaidAccess("live-1", "v1"))
    val played = assertIs<PopopxSegmentOpenResult.Opened>(fixture.hub.openViewerSegment("live-1", "v1", 0))
    assertEquals("frame-0", played.plaintext.decodeToString())

    val secondViewer = assertNotNull(fixture.hub.joinLive("live-1", "v2", "Bob"))
    val secondState = assertIs<PopopxLiveGateState.Unlocked>(secondViewer.gate.state)
    assertEquals(unlocked.receipt.receiptId, secondState.receipt.receiptId)
    fixture.hub.publishHostSegment("live-1", "frame-1".encodeToByteArray())
    fixture.hub.publishHostSegment("live-1", "frame-2".encodeToByteArray())
    assertEquals(3, fixture.storage.totalUploads())
    val bobOpen = assertIs<PopopxSegmentOpenResult.Opened>(fixture.hub.openViewerSegment("live-1", "v2", 1))
    assertEquals("frame-1", bobOpen.plaintext.decodeToString())
    val aliceOpen = assertIs<PopopxSegmentOpenResult.Opened>(fixture.hub.openViewerSegment("live-1", "v1", 2))
    assertEquals("frame-2", aliceOpen.plaintext.decodeToString())
    assertEquals(3, fixture.storage.totalUploads())

    val retry = assertIs<PopopxUnlockResult.AlreadyUnlocked>(fixture.hub.unlockViewer("live-1", "v1"))
    assertEquals(unlocked.receipt.receiptId, retry.receipt.receiptId)
    assertEquals(30, fixture.ledger.balance())
    assertEquals(1, fixture.manager.entries.count { it.kind == chat.popopx.common.commerce.PopopxCreditsEntryKind.LIVE_UNLOCK })

    fixture.hub.endLive("live-1")
    assertFalse(fixture.hub.roomSnapshot("live-1")?.active ?: true)
    assertTrue(fixture.hub.activeRooms().isEmpty())
    assertNull(fixture.hub.startLive(config))
  }

  @Test
  fun hubInsufficientUnlockShowsInsufficientAndSucceedsAfterTopUp() {
    val fixture = Fixture()
    fixture.seed(5)
    assertNotNull(fixture.hub.startLive(fixture.config(sessionId = "live-poor", paid = true, points = 10)))
    assertNotNull(fixture.hub.joinLive("live-poor", "v1", "Alice"))
    fixture.hub.publishHostSegment("live-poor", "frame".encodeToByteArray())
    fixture.now += 15_000L
    fixture.hub.tick("live-poor")

    val insufficient = assertIs<PopopxUnlockResult.Insufficient>(fixture.hub.unlockViewer("live-poor", "v1"))
    assertEquals(5, insufficient.balance)
    assertEquals(10, insufficient.required)
    val gateState = assertIs<PopopxLiveGateState.Insufficient>(fixture.hub.viewerGateState("live-poor", "v1"))
    assertEquals(5, gateState.balance)
    assertEquals(10, gateState.required)
    assertFalse(fixture.hub.viewerHasPaidAccess("live-poor", "v1"))
    assertIs<PopopxSegmentOpenResult.Refused>(fixture.hub.openViewerSegment("live-poor", "v1", 0))
    assertEquals(5, fixture.ledger.balance())

    fixture.seed(10)
    val unlocked = assertIs<PopopxUnlockResult.Unlocked>(fixture.hub.unlockViewer("live-poor", "v1"))
    assertEquals(5, fixture.ledger.balance())
    assertTrue(fixture.hub.viewerHasPaidAccess("live-poor", "v1"))
    assertIs<PopopxSegmentOpenResult.Opened>(fixture.hub.openViewerSegment("live-poor", "v1", 0))
    assertEquals("live-poor", unlocked.receipt.targetId)
  }

  @Test
  fun freeLiveNeverPaywallsAndUnlockRequestIsRejected() {
    val fixture = Fixture()
    assertNotNull(fixture.hub.startLive(fixture.config(sessionId = "live-free")))
    val handle = assertNotNull(fixture.hub.joinLive("live-free", "v1", "Alice"))
    assertEquals(PopopxLiveGateState.Free, handle.gate.state)
    assertTrue(handle.gate.canPlay)
    assertFalse(handle.gate.overlayVisible)
    assertNotNull(fixture.hub.publishHostSegment("live-free", "free-frame".encodeToByteArray()))
    val opened = assertIs<PopopxSegmentOpenResult.Opened>(fixture.hub.openViewerSegment("live-free", "v1", 0))
    assertEquals("free-frame", opened.plaintext.decodeToString())
    val refused = assertIs<PopopxUnlockResult.Rejected>(fixture.hub.unlockViewer("live-free", "v1"))
    assertEquals("live is free", refused.reason)
    assertEquals(0, fixture.ledger.balance())
  }

  @Test
  fun chatGateEnforcesPaidOnlyMaxLengthAndThrottle() {
    val gate = PopopxLiveChatGate()
    assertEquals(120, gate.maxChars)
    assertEquals(700L, gate.throttleMs)
    assertIs<PopopxLiveChatGateResult.Empty>(gate.check("   ", PopopxLiveChatPolicy.EVERYONE, true, 0L))
    val tooLong = assertIs<PopopxLiveChatGateResult.TooLong>(
      gate.check("a".repeat(121), PopopxLiveChatPolicy.EVERYONE, true, 0L),
    )
    assertEquals(120, tooLong.maxChars)
    assertEquals(PopopxLiveChatGateResult.Allowed("a".repeat(120)), gate.check("a".repeat(120), PopopxLiveChatPolicy.EVERYONE, true, 0L))

    val allowed = assertIs<PopopxLiveChatGateResult.Allowed>(
      gate.submit("  hello  ", PopopxLiveChatPolicy.EVERYONE, true, 1_000L),
    )
    assertEquals("hello", allowed.text)
    assertEquals(PopopxLiveChatGateResult.Throttled(699L), gate.submit("again", PopopxLiveChatPolicy.EVERYONE, true, 1_001L))
    assertEquals(PopopxLiveChatGateResult.Throttled(1L), gate.submit("again", PopopxLiveChatPolicy.EVERYONE, true, 1_699L))
    assertEquals(PopopxLiveChatGateResult.Allowed("again"), gate.submit("again", PopopxLiveChatPolicy.EVERYONE, true, 1_700L))
    assertIs<PopopxLiveChatGateResult.PaidOnly>(
      gate.submit("paid?", PopopxLiveChatPolicy.PAID_ONLY, hasPaidAccess = false, nowMs = 5_000L),
    )
    assertIs<PopopxLiveChatGateResult.Allowed>(
      gate.submit("paid!", PopopxLiveChatPolicy.PAID_ONLY, hasPaidAccess = true, nowMs = 5_000L),
    )
    assertEquals(
      PopopxLiveChatGateResult.Allowed("host line"),
      gate.submit("host line", PopopxLiveChatPolicy.PAID_ONLY, hasPaidAccess = false, nowMs = 5_001L, isHost = true),
    )
    gate.reset()
    assertIs<PopopxLiveChatGateResult.Allowed>(
      gate.submit("after reset", PopopxLiveChatPolicy.EVERYONE, true, 5_002L),
    )
  }

  @Test
  fun hubChatEnforcesHostTogglePaidGateThrottleAndEncryption() {
    val fixture = Fixture()
    fixture.seed(30)
    val key = ByteArray(32) { 7 }
    assertNotNull(
      fixture.hub.startLive(
        fixture.config(
          sessionId = "live-chat",
          paid = true,
          points = 10,
          chatPolicy = PopopxLiveChatPolicy.PAID_ONLY,
        ),
        contentKey = key,
      ),
    )
    assertNotNull(fixture.hub.joinLive("live-chat", "v1", "Alice"))
    assertNotNull(fixture.hub.joinLive("live-chat", "v2", "Bob"))

    val paidOnly = fixture.hub.sendViewerChat("live-chat", "v1", "hello")
    assertEquals(PopopxLiveChatGateResult.PaidOnly, paidOnly.result)
    assertNull(paidOnly.message)
    assertNull(paidOnly.encoded)
    val unjoined = fixture.hub.sendViewerChat("live-chat", "missing", "hello")
    assertEquals(PopopxLiveChatGateResult.PaidOnly, unjoined.result)

    val host = fixture.hub.sendHostChat("live-chat", "welcome")
    val hostResult = assertIs<PopopxLiveChatGateResult.Allowed>(host.result)
    assertEquals("welcome", hostResult.text)
    val hostMessage = assertNotNull(host.message)
    assertEquals("host-1", hostMessage.senderId)
    assertFalse(hostMessage.tipHighlight)
    val hostEncoded = assertNotNull(host.encoded)
    assertEquals(hostMessage, fixture.hub.decodeChatForSession("live-chat", hostEncoded))
    assertNull(fixture.hub.decodeChatForSession("other-session", hostEncoded))

    fixture.hub.unlockViewer("live-chat", "v1")
    assertEquals(20, fixture.ledger.balance())
    val viewer = fixture.hub.sendViewerChat("live-chat", "v1", "  hi host  ")
    val viewerResult = assertIs<PopopxLiveChatGateResult.Allowed>(viewer.result)
    assertEquals("hi host", viewerResult.text)
    val viewerMessage = assertNotNull(viewer.message)
    assertEquals("Alice", viewerMessage.senderName)
    val viewerEncoded = assertNotNull(viewer.encoded)
    assertEquals(viewerMessage, fixture.hub.decodeChatForSession("live-chat", viewerEncoded))
    val wireDecoded = assertNotNull(PopopxLiveWire.decodeChatMessage(viewerEncoded, key, "live-chat"))
    assertEquals(viewerMessage.messageId, wireDecoded.messageId)
    assertNull(PopopxLiveWire.decodeChatMessage(viewerEncoded, ByteArray(32) { 9 }, "live-chat"))
    assertNull(PopopxLiveWire.decodeChatMessage(viewerEncoded, key, "other"))

    val throttled = fixture.hub.sendViewerChat("live-chat", "v1", "too fast")
    assertIs<PopopxLiveChatGateResult.Throttled>(throttled.result)
    assertNull(throttled.message)
    fixture.now += 700L
    assertIs<PopopxLiveChatGateResult.Allowed>(fixture.hub.sendViewerChat("live-chat", "v1", "after wait").result)
    fixture.now += 700L
    val tooLong = fixture.hub.sendViewerChat("live-chat", "v1", "x".repeat(121))
    assertIs<PopopxLiveChatGateResult.TooLong>(tooLong.result)
    assertIs<PopopxLiveChatGateResult.Allowed>(fixture.hub.sendHostChat("live-chat", "host continues").result)

    val everyone = assertNotNull(fixture.hub.changeChatPolicy("live-chat", PopopxLiveChatPolicy.EVERYONE))
    assertEquals(PopopxLiveChatPolicy.EVERYONE, everyone.config.chatPolicy)
    fixture.now += 1_000L
    val bob = fixture.hub.sendViewerChat("live-chat", "v2", "bob speaks")
    val bobResult = assertIs<PopopxLiveChatGateResult.Allowed>(bob.result)
    assertEquals("bob speaks", bobResult.text)
    assertEquals(5, fixture.hub.roomSnapshot("live-chat")?.messages?.size)
  }

  @Test
  fun actionTipPayloadEncryptsDecryptsSignsAndRejectsTampering() {
    val key = ByteArray(32) { 5 }
    val wrongKey = ByteArray(32) { 6 }
    val (privateKey, publicKey) = ed25519KeyPair()
    val (_, otherPublicKey) = ed25519KeyPair()
    val unsigned = PopopxLiveActionTipPayload(
      tipId = "tip-1",
      sessionId = "live-wire",
      senderId = "v1",
      senderName = "Alice",
      actionId = "thanks_heart",
      actionTitle = "Thank-you heart",
      amount = 10,
      message = "cheer",
      createdAtMs = 1_700_000_000_000L,
      transactionId = "tx-1",
    )
    assertTrue(unsigned.validate())
    val signature = assertNotNull(PopopxLiveWire.signActionTip(unsigned, privateKey))
    val signed = unsigned.copy(signature = signature)
    assertTrue(PopopxLiveWire.verifyActionTipSignature(signed, publicKey))
    assertFalse(PopopxLiveWire.verifyActionTipSignature(signed.copy(amount = 11), publicKey))
    assertFalse(PopopxLiveWire.verifyActionTipSignature(signed.copy(actionTitle = "Other"), publicKey))
    assertFalse(PopopxLiveWire.verifyActionTipSignature(signed, otherPublicKey))

    val encoded = assertNotNull(PopopxLiveWire.encodeActionTip(signed, key))
    assertFalse(encoded.contains("Alice"))
    assertFalse(encoded.contains("cheer"))
    val decoded = assertNotNull(PopopxLiveWire.decodeActionTip(encoded, key, "live-wire"))
    assertEquals(signed, decoded)
    assertTrue(PopopxLiveWire.verifyActionTipSignature(decoded, publicKey))
    assertNull(PopopxLiveWire.decodeActionTip(encoded, wrongKey, "live-wire"))
    assertNull(PopopxLiveWire.decodeActionTip(encoded, key, "other-session"))
    val tampered = (if (encoded.first() == 'A') 'B' else 'A') + encoded.substring(1)
    assertNull(PopopxLiveWire.decodeActionTip(tampered, key, "live-wire"))
    assertNull(PopopxLiveWire.encodeActionTip(unsigned.copy(amount = 0), key))
    assertFalse(unsigned.copy(amount = 0).validate())
  }

  @Test
  fun actionCueQueueTransitionsPendingActiveCompletedAndExpired() {
    fun cue(id: String, tipId: String = "tip.$id", duration: Int = 30) = PopopxActionCueSnapshot(
      cueId = id,
      tipId = tipId,
      sessionId = "live-queue",
      viewerId = "v1",
      viewerName = "Alice",
      actionId = "thanks_heart",
      actionTitle = "Thank-you heart",
      amount = 10,
      createdAtMs = 1_000L,
      durationSeconds = duration,
    )

    val queue = PopopxActionCueQueue(maxSize = 3)
    assertIs<PopopxActionQueueResult.Rejected>(queue.enqueue(cue("bad", duration = 30).copy(amount = 0)))
    val first = assertIs<PopopxActionQueueResult.Added>(queue.enqueue(cue("c1", "t1"))).cue
    assertEquals(PopopxActionCueStatus.PENDING, first.status)
    assertEquals(30_000L, first.remainingMs(9_999L))
    val duplicate = assertIs<PopopxActionQueueResult.Duplicate>(queue.enqueue(cue("c1-dup", "t1"))).cue
    assertEquals("c1", duplicate.cueId)
    assertIs<PopopxActionQueueResult.Added>(queue.enqueue(cue("c2", "t2", duration = 5)))
    assertIs<PopopxActionQueueResult.Added>(queue.enqueue(cue("c3", "t3")))
    assertIs<PopopxActionQueueResult.Rejected>(queue.enqueue(cue("c4", "t4")))
    assertEquals(listOf("c1", "c2", "c3"), queue.pending().map { it.cueId })

    val started = assertIs<PopopxActionQueueResult.Transitioned>(queue.begin("c1", 10_000L)).cue
    assertEquals(PopopxActionCueStatus.IN_PROGRESS, started.status)
    assertEquals(10_000L, started.startedAtMs)
    assertEquals(29_000L, started.remainingMs(11_000L))
    assertEquals("c1", queue.activateNext(11_000L)?.cueId)
    assertIs<PopopxActionQueueResult.NotFound>(queue.begin("missing", 11_000L))

    val completed = assertIs<PopopxActionQueueResult.Transitioned>(queue.complete("c1", 12_000L)).cue
    assertEquals(PopopxActionCueStatus.COMPLETED, completed.status)
    assertEquals(12_000L, completed.completedAtMs)
    assertEquals("c2", queue.activateNext(13_000L)?.cueId)
    assertEquals(5_000L, queue.active()?.remainingMs(13_000L))
    val expired = queue.expireOverdue(18_000L)
    assertEquals(listOf("c2"), expired.map { it.cueId })
    assertEquals(PopopxActionCueStatus.EXPIRED, queue.snapshots().first { it.cueId == "c2" }.status)
    assertNull(queue.active())
    assertEquals(listOf("c3"), queue.pending().map { it.cueId })
    assertIs<PopopxActionQueueResult.Transitioned>(queue.complete("c2", 19_000L)) // already terminal: no change
    assertEquals(PopopxActionCueStatus.EXPIRED, queue.snapshots().first { it.cueId == "c2" }.status)
    queue.clear()
    assertTrue(queue.snapshots().isEmpty())
  }

  @Test
  fun hubActionTipsQueueCuesBroadcastEffectsAndLeaderboard() {
    val fixture = Fixture()
    fixture.seed(200)
    assertNotNull(fixture.hub.startLive(fixture.config(sessionId = "live-tip")))
    assertNotNull(fixture.hub.joinLive("live-tip", "v1", "Alice"))
    assertNotNull(fixture.hub.joinLive("live-tip", "v2", "Bob"))

    val firstTip = fixture.hub.sendTip(
      sessionId = "live-tip",
      viewerId = "v1",
      viewerName = "Alice",
      amount = 10,
      actionId = "thanks_heart",
      message = "love it",
      tipId = "tip-a",
    )
    val firstRecord = assertIs<PopopxTipResult.Sent>(firstTip.result).record
    assertEquals("感谢比心", firstRecord.actionTitle)
    assertEquals(190, fixture.ledger.balance())
    val firstPayload = assertNotNull(firstTip.payload)
    assertEquals("thanks_heart", firstPayload.actionId)
    assertEquals("感谢比心", firstPayload.actionTitle)
    assertEquals(10, firstPayload.amount)
    assertEquals("love it", firstPayload.message)
    val firstEncoded = assertNotNull(firstTip.encoded)
    assertEquals(firstPayload, fixture.hub.decodeActionTipForSession("live-tip", firstEncoded))
    val firstCue = assertNotNull(firstTip.cue)
    assertEquals(PopopxActionCueStatus.IN_PROGRESS, firstCue.status)
    assertEquals("感谢比心", firstCue.actionTitle)
    assertEquals("Alice", firstCue.viewerName)
    assertEquals(20_000L, firstCue.durationSeconds * 1_000L)
    assertEquals(20_000L, firstCue.remainingMs(firstCue.startedAtMs))
    val firstCueEncoded = assertNotNull(firstTip.cueEncoded)
    val firstCueBroadcast = assertNotNull(fixture.hub.decodeCueForSession("live-tip", firstCueEncoded))
    assertEquals("in_progress", firstCueBroadcast.status)
    assertEquals("live-tip", firstCueBroadcast.sessionId)

    val afterFirst = assertNotNull(fixture.hub.roomSnapshot("live-tip"))
    assertEquals(10, afterFirst.totalTips)
    assertEquals(listOf("v1"), afterFirst.leaderboard.map { it.senderId })
    assertEquals(10, afterFirst.leaderboard.first().totalAmount)
    assertEquals(firstCue.cueId, afterFirst.activeCue?.cueId)
    assertEquals(1, afterFirst.cues.size)
    val tipMessage = afterFirst.messages.last()
    assertTrue(tipMessage.tipHighlight)
    assertEquals(10, tipMessage.tipAmount)
    assertEquals("Alice", tipMessage.senderName)
    assertTrue(tipMessage.text.contains("感谢比心"))
    assertTrue(tipMessage.text.contains("love it"))
    assertEquals(1, afterFirst.messages.size)

    val duplicateOutcome = fixture.hub.sendTip(
      sessionId = "live-tip",
      viewerId = "v1",
      viewerName = "Alice",
      amount = 10,
      actionId = "thanks_heart",
      message = "love it",
      tipId = "tip-a",
    )
    assertIs<PopopxTipResult.Duplicate>(duplicateOutcome.result)
    assertNotNull(duplicateOutcome.payload)
    assertNull(duplicateOutcome.cue)
    assertEquals(190, fixture.ledger.balance())
    assertEquals(10, fixture.hub.roomSnapshot("live-tip")?.totalTips)
    assertEquals(1, fixture.hub.roomSnapshot("live-tip")?.messages?.size)

    val secondTip = fixture.hub.sendTip(
      sessionId = "live-tip",
      viewerId = "v2",
      viewerName = "Bob",
      amount = 50,
      actionId = "talent_show",
      tipId = "tip-b",
    )
    assertIs<PopopxTipResult.Sent>(secondTip.result)
    assertEquals(140, fixture.ledger.balance())
    val queued = assertNotNull(fixture.hub.roomSnapshot("live-tip"))
    assertEquals(60, queued.totalTips)
    assertEquals(listOf("v2", "v1"), queued.leaderboard.map { it.senderId })
    assertEquals(listOf(50, 10), queued.leaderboard.map { it.totalAmount })
    assertEquals(listOf(PopopxActionCueStatus.IN_PROGRESS, PopopxActionCueStatus.PENDING), queued.cues.map { it.status })
    assertEquals(firstCue.cueId, queued.activeCue?.cueId)
    assertEquals("才艺展示", queued.cues.last().actionTitle)

    val completed = fixture.hub.completeCue("live-tip", firstCue.cueId)
    val completedCue = assertNotNull(completed.cue)
    assertEquals(PopopxActionCueStatus.COMPLETED, completedCue.status)
    val completedEncoded = assertNotNull(completed.encoded)
    assertEquals("completed", fixture.hub.decodeCueForSession("live-tip", completedEncoded)?.status)
    assertNull(fixture.hub.roomSnapshot("live-tip")?.activeCue)

    val next = fixture.hub.activateNextCue("live-tip")
    val nextCue = assertNotNull(next.cue)
    assertEquals(PopopxActionCueStatus.IN_PROGRESS, nextCue.status)
    assertEquals("才艺展示", nextCue.actionTitle)
    assertEquals("Bob", nextCue.viewerName)
    assertNotNull(next.encoded)
    assertNotNull(fixture.hub.completeCue("live-tip", nextCue.cueId).cue)
    assertNull(fixture.hub.activateNextCue("live-tip").cue)
    assertEquals(
      listOf(PopopxActionCueStatus.COMPLETED, PopopxActionCueStatus.COMPLETED),
      fixture.hub.roomSnapshot("live-tip")?.cues?.map { it.status },
    )
    assertEquals(60, fixture.hub.ledgerStats("live-tip").totalAmount)
    assertEquals(2, fixture.hub.ledgerStats("live-tip").tipCount)
  }

  @Test
  fun hubExpiresOverdueActiveCueAndRejectsUnknownActionOrInsufficientTip() {
    val fixture = Fixture()
    fixture.seed(20)
    val actions = listOf(
      PopopxLiveAction("a1", "Heart", 10, durationSeconds = 5),
      PopopxLiveAction("a2", "Wave", 20, durationSeconds = 5),
      PopopxLiveAction("a3", "Song", 30, durationSeconds = 5),
    )
    assertNotNull(fixture.hub.startLive(fixture.config(sessionId = "live-expire", actions = actions)))
    assertNotNull(fixture.hub.joinLive("live-expire", "v1", "Alice"))

    val unknown = fixture.hub.sendTip("live-expire", "v1", "Alice", 10, actionId = "missing", tipId = "t-unknown")
    assertIs<PopopxTipResult.Rejected>(unknown.result)
    assertNull(unknown.cue)
    assertEquals(20, fixture.ledger.balance())

    val tooDear = fixture.hub.sendTip("live-expire", "v1", "Alice", 100, actionId = "a1", tipId = "t-dear")
    assertIs<PopopxTipResult.Insufficient>(tooDear.result)
    assertNull(tooDear.cue)
    assertEquals(20, fixture.ledger.balance())
    assertEquals(0, fixture.hub.roomSnapshot("live-expire")?.totalTips)

    val sent = fixture.hub.sendTip("live-expire", "v1", "Alice", 10, actionId = "a1", tipId = "t-ok")
    assertIs<PopopxTipResult.Sent>(sent.result)
    val active = assertNotNull(sent.cue)
    assertEquals(PopopxActionCueStatus.IN_PROGRESS, active.status)
    assertEquals(10, fixture.ledger.balance())
    fixture.now += 5_001L
    val expired = fixture.hub.tick("live-expire")
    assertNotNull(expired)
    assertNull(expired?.activeCue)
    assertEquals(PopopxActionCueStatus.EXPIRED, expired?.cues?.single()?.status)
    val outcomes = fixture.hub.expireCues("live-expire")
    assertTrue(outcomes.isEmpty())
    val directExpired = fixture.hub.expireCues("live-expire")
    assertTrue(directExpired.isEmpty())
  }

  @Test
  fun hubLikesAndPresenceAggregateInFifteenHundredMillisecondWindow() {
    val fixture = Fixture()
    assertNotNull(fixture.hub.startLive(fixture.config(sessionId = "live-likes")))
    assertNotNull(fixture.hub.joinLive("live-likes", "v1", "Alice"))
    assertNotNull(fixture.hub.joinLive("live-likes", "v2", "Bob"))

    assertEquals(3L, fixture.hub.recordLike("live-likes", "v1", 3))
    fixture.now += 100L
    assertEquals(5L, fixture.hub.recordLike("live-likes", "v2", 2))
    fixture.now += 100L
    val frame = assertNotNull(fixture.hub.flushInteractions("live-likes"))
    assertEquals("live-likes", frame.sessionId)
    assertEquals(5, frame.totalLikes)
    assertEquals(mapOf("v1" to 3, "v2" to 2), frame.likesByViewer)
    assertEquals(setOf("v1", "v2"), frame.onlineViewerIds)
    assertEquals(1_500L, frame.windowEndMs - frame.windowStartMs)
    val roundTrip = assertNotNull(PopopxLiveWire.decodeLikeFrame(PopopxLiveWire.encodeLikeFrame(frame)))
    assertEquals(frame, roundTrip)
    assertEquals(5L, fixture.hub.roomSnapshot("live-likes")?.totalLikes)
    assertEquals(0, fixture.hub.roomSnapshot("live-likes")?.likesInWindow)
    val empty = assertNotNull(fixture.hub.flushInteractions("live-likes"))
    assertEquals(0, empty.totalLikes)
    assertTrue(empty.likesByViewer.isEmpty())
    assertEquals(setOf("v1", "v2"), empty.onlineViewerIds)

    fixture.now += 1_000L
    fixture.hub.recordLike("live-likes", "v1", 1)
    fixture.now += 500L
    val boundary = assertNotNull(fixture.hub.flushInteractions("live-likes"))
    assertEquals(1, boundary.totalLikes)
    fixture.hub.recordLike("live-likes", "v1", 1)
    fixture.now += 1_501L
    val expired = assertNotNull(fixture.hub.flushInteractions("live-likes"))
    assertEquals(0, expired.totalLikes)
    assertTrue(expired.likesByViewer.isEmpty())

    assertTrue(fixture.hub.leaveLive("live-likes", "v2"))
    val afterLeave = assertNotNull(fixture.hub.roomSnapshot("live-likes"))
    assertEquals(1, afterLeave.viewerCount)
    assertEquals(setOf("v1"), afterLeave.onlineViewerIds)
  }
}
