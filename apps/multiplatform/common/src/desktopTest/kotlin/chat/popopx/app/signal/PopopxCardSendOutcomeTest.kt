package chat.popopx.app.signal

import chat.popopx.common.signal.PopopxSignalInvite
import chat.popopx.common.signal.PopopxSilentDeleteMode
import chat.popopx.common.signal.PopopxSilentSendOutcome
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.signal.PopopxSilentTransport
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Card sends flow sheet → router → host transport. The sheet may only close and scroll once the host
// accepted the row and returned its local id; a boolean-only transport still means "sent", just
// without a row to land on.

private class BooleanOnlyTransport(private val accepts: Boolean) : PopopxSilentTransport {
  var sends = 0
    private set

  override suspend fun send(
    chatId: Long,
    isGroup: Boolean,
    text: String,
    live: Boolean,
    ttlSeconds: Int?,
  ): Boolean {
    sends += 1
    return accepts
  }

  override suspend fun delete(chatId: Long, itemIds: List<Long>, mode: PopopxSilentDeleteMode): Boolean = false
  override suspend fun addContact(incognito: Boolean): PopopxSignalInvite? = null
  override suspend fun connect(incognito: Boolean, connFullLink: String): Long? = null
  override suspend fun deleteContact(contactId: Long, notifyPeer: Boolean): Boolean = false
  override suspend fun deleteConnection(connId: Long): Boolean = false
}

class PopopxCardSendOutcomeTest {
  private val giftText = "🎁 [Gift badge] 30 days\npopopx://gift?v=v1&p=m&n=&t=1&s=sig"
  private val creditText = "🎁 [Compute Credits gift card] 500\npopopx://creditgift?v=vc1&a=500&n=&t=1&s=sig"

  @Test
  fun trackedCardSendsCarryTheLocalRowIdOfTheBubbleThatJustLanded() = runBlocking<Unit> {
    val transport = RecordingTransport(sentItemId = 4242L)
    val router = PopopxSilentSignalingRouter(transport, ScriptedGate(), signalSettings(), nowMs = { 1L })

    val gift = assertNotNull(router.sendGiftCardTracked(giftText, 7L))
    assertEquals(4242L, gift.itemId)
    assertEquals(
      listOf(RecordingTransport.Sent(7L, isGroup = false, giftText, live = false, ttlSeconds = null)),
      transport.sent,
    )

    val credit = assertNotNull(router.sendCreditGiftCardTracked(creditText, 8L))
    assertEquals(4242L, credit.itemId)
    assertEquals(
      RecordingTransport.Sent(8L, isGroup = false, creditText, live = false, ttlSeconds = null),
      transport.sent.last(),
    )

    // The boolean entry points stay boolean: same send, same payload, just dropping the row id.
    assertTrue(router.sendGiftCard(giftText, 9L))
    assertTrue(router.sendCreditGiftCard(creditText, 10L))
    assertEquals(listOf(9L, 10L), transport.sent.takeLast(2).map { it.chatId })
  }

  @Test
  fun aRefusedHostSendYieldsNoOutcomeSoTheSheetStaysOpenForRetry() = runBlocking<Unit> {
    val transport = RecordingTransport(delivers = false)
    val router = PopopxSilentSignalingRouter(transport, ScriptedGate(), signalSettings(), nowMs = { 1L })

    assertNull(router.sendGiftCardTracked(giftText, 7L))
    assertNull(router.sendCreditGiftCardTracked(creditText, 7L))
    assertTrue(!router.sendGiftCard(giftText, 7L))
    assertTrue(!router.sendCreditGiftCard(creditText, 7L))
    assertEquals(4, transport.sent.size, "every refusal is a real host call, not a skipped one")
  }

  @Test
  fun aSuccessfulSendWithoutARowIdStillClosesTheSheet() = runBlocking<Unit> {
    val transport = RecordingTransport(delivers = true, sentItemId = null)
    val router = PopopxSilentSignalingRouter(transport, ScriptedGate(), signalSettings(), nowMs = { 1L })

    val outcome = assertNotNull(router.sendGiftCardTracked(giftText, 7L))
    assertNull(outcome.itemId)
    assertTrue(router.sendCreditGiftCard(creditText, 7L))
  }

  @Test
  fun theDefaultTrackedSendKeepsBooleanOnlyTransportsWorking() = runBlocking<Unit> {
    val accepted = BooleanOnlyTransport(accepts = true)
    val acceptedOutcome = assertNotNull(accepted.sendTracked(5L, false, giftText, live = false, ttlSeconds = null))
    assertNull(acceptedOutcome.itemId)
    assertEquals(1, accepted.sends)

    val refused = BooleanOnlyTransport(accepts = false)
    assertNull(refused.sendTracked(5L, false, giftText, live = false, ttlSeconds = null))
    assertEquals(1, refused.sends)
  }
}
