package chat.popopx.app.commerce

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxComputeTarget
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxCreditsEntryKind
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxTipResult
import chat.popopx.common.commerce.PopopxUnlockResult
import com.russhwolf.settings.PropertiesSettings
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ComputePointLedgerTest {
  private class Fixture {
    val defaults = PropertiesSettings(Properties()) { }
    val store = PopopxCommerceStore(defaults)
    val signature = PopopxCommerceSignature(defaults)
    var now = 1_700_000_000_000L
    private var nextId = 0
    private var seedCount = 0
    val manager = newManager()
    val ledger = ComputePointLedger(
      manager = manager,
      store = store,
      signature = signature,
      nowMs = { now },
      newId = { "ledger.${++nextId}" },
    )

    private fun newManager(): PopopxCreditsManager =
      PopopxCreditsManager(
        defaults = defaults,
        store = PopopxCommerceStore(defaults),
        nowMs = { now },
        newId = { "manager.${++nextId}" },
      )

    fun seed(amount: Int): PopopxCreditsManager {
      seedCount += 1
      check(manager.claimRedPacket("seed.$seedCount", amount, "seed"))
      return manager
    }

    fun reopen(): ComputePointLedger {
      val restartedManager = newManager()
      return ComputePointLedger(
        manager = restartedManager,
        store = PopopxCommerceStore(defaults),
        signature = signature,
        nowMs = { now },
        newId = { "ledger.${++nextId}" },
      )
    }
  }

  @Test
  fun unlockLiveIsIdempotentPaysOnceAndPersistsVerifiedReceipt() {
    val fixture = Fixture()
    fixture.seed(30)

    val first = assertIs<PopopxUnlockResult.Unlocked>(fixture.ledger.unlockLive("live-1", 10))
    val receipt = first.receipt
    assertEquals(PopopxComputeTarget.LIVE_SESSION.wireValue, receipt.targetType)
    assertEquals("live-1", receipt.targetId)
    assertEquals(10, receipt.amount)
    assertTrue(receipt.receiptId.isNotBlank())
    assertTrue(receipt.transactionId.isNotBlank())
    assertTrue(receipt.nonce.isNotBlank())
    assertTrue(receipt.issuerPublicKey.isNotBlank())
    assertTrue(receipt.signature.isNotBlank())
    assertTrue(fixture.ledger.verifyReceipt(receipt))
    assertTrue(fixture.ledger.verifyStoredReceipt(receipt))
    assertTrue(fixture.ledger.hasUnlockedLive("live-1"))
    assertEquals(20, fixture.ledger.balance())
    assertEquals(1, fixture.manager.entries.count { it.kind == PopopxCreditsEntryKind.LIVE_UNLOCK })
    assertEquals(-10, fixture.manager.entries.first { it.kind == PopopxCreditsEntryKind.LIVE_UNLOCK }.amount)

    val retry = assertIs<PopopxUnlockResult.AlreadyUnlocked>(fixture.ledger.unlockLive("live-1", 10))
    assertEquals(receipt, retry.receipt)
    assertEquals(20, fixture.ledger.balance())
    assertEquals(2, fixture.manager.entries.size)

    val restarted = fixture.reopen()
    assertEquals(20, restarted.balance())
    assertTrue(restarted.hasUnlockedLive("live-1"))
    assertEquals(receipt, restarted.unlockReceipt(PopopxComputeTarget.LIVE_SESSION, "live-1"))
    val coldRetry = assertIs<PopopxUnlockResult.AlreadyUnlocked>(restarted.unlockLive("live-1", 10))
    assertEquals(receipt.receiptId, coldRetry.receipt.receiptId)
    assertEquals(20, restarted.balance())
  }

  @Test
  fun tamperedReceiptFailsVerificationAndStoredTamperDropsEntitlement() {
    val fixture = Fixture()
    fixture.seed(20)
    val receipt = assertIs<PopopxUnlockResult.Unlocked>(fixture.ledger.unlockLive("live-tamper", 10)).receipt

    assertFalse(fixture.ledger.verifyReceipt(receipt.copy(targetId = "live-other")))
    assertFalse(fixture.ledger.verifyReceipt(receipt.copy(amount = 9)))
    assertFalse(fixture.ledger.verifyReceipt(receipt.copy(issuerPublicKey = "")))
    assertFalse(fixture.ledger.verifyReceipt(receipt.copy(signature = "")))
    assertFalse(fixture.ledger.verifyReceipt(receipt.copy(nonce = "not-a-16-byte-nonce")))

    val sealed = assertNotNull(fixture.store.readComputeState())
    assertTrue(sealed.contains("\"amount\":10"))
    assertTrue(fixture.store.writeComputeState(sealed.replaceFirst("\"amount\":10", "\"amount\":1")))

    val restarted = fixture.reopen()
    assertFalse(restarted.hasUnlockedLive("live-tamper"))
    val stored = restarted.unlockReceipt(PopopxComputeTarget.LIVE_SESSION, "live-tamper")
    assertNotNull(stored)
    assertFalse(restarted.verifyReceipt(stored))
  }

  @Test
  fun insufficientBalanceDoesNotChargeAndStaysRetryable() {
    val fixture = Fixture()
    fixture.seed(5)

    val refused = assertIs<PopopxUnlockResult.Insufficient>(fixture.ledger.unlockChannelVideo("video-1", 10))
    assertEquals(5, refused.balance)
    assertEquals(10, refused.required)
    assertEquals(5, fixture.ledger.balance())
    assertFalse(fixture.ledger.hasUnlockedChannelVideo("video-1"))
    assertNull(fixture.ledger.unlockReceipt(PopopxComputeTarget.CHANNEL_VIDEO, "video-1"))
    assertTrue(fixture.manager.entries.none { it.kind == PopopxCreditsEntryKind.CHANNEL_VIDEO_UNLOCK })

    fixture.seed(10)
    val success = assertIs<PopopxUnlockResult.Unlocked>(fixture.ledger.unlockChannelVideo("video-1", 10))
    assertEquals(5, fixture.ledger.balance())
    assertTrue(fixture.ledger.hasUnlockedChannelVideo("video-1"))
    assertEquals(PopopxComputeTarget.CHANNEL_VIDEO.wireValue, success.receipt.targetType)
    assertEquals(1, fixture.manager.entries.count { it.kind == PopopxCreditsEntryKind.CHANNEL_VIDEO_UNLOCK })
  }

  @Test
  fun invalidUnlockRequestsAreRejectedWithoutMovingMoney() {
    val fixture = Fixture()
    fixture.seed(20)

    assertIs<PopopxUnlockResult.Rejected>(fixture.ledger.unlockLive("", 10))
    assertIs<PopopxUnlockResult.Rejected>(fixture.ledger.unlockLive("live-zero", 0))
    assertIs<PopopxUnlockResult.Rejected>(fixture.ledger.unlockChannelVideo("video-neg", -3))
    assertEquals(20, fixture.ledger.balance())
    assertTrue(fixture.manager.entries.none { it.kind == PopopxCreditsEntryKind.LIVE_UNLOCK || it.kind == PopopxCreditsEntryKind.CHANNEL_VIDEO_UNLOCK })
  }

  @Test
  fun tipsAreIdempotentAccumulateAndRankPerSession() {
    val fixture = Fixture()
    fixture.seed(100)

    val first = assertIs<PopopxTipResult.Sent>(
      fixture.ledger.tipLive(
        sessionId = "s1",
        senderId = "v1",
        senderName = "Alice",
        amount = 10,
        actionId = "thanks_heart",
        actionTitle = "Thank-you heart",
        message = "cheer",
        tipId = "tip-1",
      ),
    )
    assertEquals("tip-1", first.record.tipId)
    assertEquals("thanks_heart", first.record.actionId)
    assertEquals(10, first.stats.totalAmount)
    assertEquals(1, first.stats.tipCount)
    assertEquals(90, fixture.ledger.balance())
    assertTrue(fixture.signature.verify(first.record.signature, first.record.canonical(), fixture.signature.localPublicKeyBase64URL()))

    val duplicate = assertIs<PopopxTipResult.Duplicate>(
      fixture.ledger.tipLive("s1", "v1", "Alice", 10, tipId = "tip-1"),
    )
    assertEquals(first.record, duplicate.record)
    assertEquals(90, fixture.ledger.balance())
    assertEquals(1, duplicate.stats.tipCount)

    assertIs<PopopxTipResult.Sent>(fixture.ledger.tipLive("s1", "v2", "Bob", 25, tipId = "tip-2"))
    assertIs<PopopxTipResult.Sent>(fixture.ledger.tipLive("s1", "v1", "Alice", 20, tipId = "tip-3"))
    assertEquals(45, fixture.ledger.balance())

    val stats = fixture.ledger.tipStats("s1")
    assertEquals(55, stats.totalAmount)
    assertEquals(3, stats.tipCount)
    assertEquals(listOf("v1", "v2"), stats.leaderboard.map { it.senderId })
    assertEquals(listOf(30, 25), stats.leaderboard.map { it.totalAmount })
    assertEquals(listOf(2, 1), stats.leaderboard.map { it.tipCount })
    assertEquals(stats.leaderboard, fixture.ledger.leaderboard("s1"))
    assertEquals(55, fixture.ledger.totalTipsForSession("s1"))
    assertEquals(3, fixture.ledger.tipsForSession("s1").size)
    assertEquals(0, fixture.ledger.tipStats("s2").totalAmount)
    assertEquals(0, fixture.ledger.leaderboard("s2").size)

    val insufficient = assertIs<PopopxTipResult.Insufficient>(
      fixture.ledger.tipLive("s1", "v3", "Carol", 100, tipId = "tip-4"),
    )
    assertEquals(45, insufficient.balance)
    assertEquals(100, insufficient.required)
    assertEquals(45, fixture.ledger.balance())
    assertEquals(55, fixture.ledger.tipStats("s1").totalAmount)
    assertIs<PopopxTipResult.Rejected>(fixture.ledger.tipLive("", "v1", "Alice", 5, tipId = "bad-1"))
    assertIs<PopopxTipResult.Rejected>(fixture.ledger.tipLive("s1", "v1", "Alice", 0, tipId = "bad-2"))
    assertEquals(45, fixture.ledger.balance())

    val restarted = fixture.reopen()
    assertEquals(45, restarted.balance())
    assertEquals(55, restarted.tipStats("s1").totalAmount)
    assertEquals(listOf("v1", "v2"), restarted.leaderboard("s1").map { it.senderId })
    val coldDuplicate = assertIs<PopopxTipResult.Duplicate>(
      restarted.tipLive("s1", "v1", "Alice", 10, tipId = "tip-1"),
    )
    assertEquals("tip-1", coldDuplicate.record.tipId)
    assertEquals(45, restarted.balance())
  }
}
