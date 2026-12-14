package chat.popopx.app.commerce

import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ConnStatus
import chat.popopx.common.model.Connection
import chat.popopx.common.model.Contact
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.views.commerce.PopopxBotPay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The hardening seams of the BotPay purchase lane: ready-contact selection is the CONTACT's
// sndReady (never the chat-level compose gate), the settle wait is a deadline that cancels with its
// caller, and one order gate serialises concurrent taps so two calls cannot prepare two fresh
// contacts for the same bot. The 60 s production window itself is a constant, not waited out here.

private const val BOT_LINK = "https://smp9.example.invalid/a#bot?c=cs"

private fun botChat(id: Long, link: String?, ready: Boolean): Chat {
  val profile = LocalProfile.sampleData.copy(profileId = id, displayName = "bot-$id", fullName = "bot-$id", contactLink = link)
  val conn = if (ready) Connection.sampleData else Connection.sampleData.copy(connStatus = ConnStatus.Prepared)
  val contact = Contact.sampleData.copy(
    contactId = id,
    localDisplayName = "bot-$id",
    profile = profile,
    activeConn = conn,
  )
  return Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList())
}

class PopopxBotPayHardeningTest {
  @Test
  fun theReadyContactIsReusedAndAnInvalidatedOneIsSkipped() {
    val wrongLink = botChat(1, "https://smp1.example.invalid/a#other?c=cs", ready = true)
    val invitedButDead = botChat(2, BOT_LINK, ready = false)
    val ready = botChat(3, BOT_LINK, ready = true)
    val reusable = PopopxBotPay.selectReadyContact(listOf(wrongLink, invitedButDead, ready), BOT_LINK)
    assertEquals(3L, reusable?.contactId, "the first READY contact on the bot's link wins")
    assertTrue(reusable?.sndReady == true)

    assertNull(
      PopopxBotPay.selectReadyContact(listOf(wrongLink, invitedButDead), BOT_LINK),
      "a channel whose contact never reached sndReady must not be reused, whatever the chat gate says",
    )
  }

  @Test
  fun aChannelThatBecomesReadyInsideTheWindowSettles() = runBlocking {
    val notReady = botChat(5, BOT_LINK, ready = false)
    val ready = botChat(5, BOT_LINK, ready = true)
    var polls = 0
    val ok = PopopxBotPay.awaitSendable(timeoutMs = 5_000, pollIntervalMs = 10) {
      polls++
      if (polls >= 3) ready else notReady
    }
    assertTrue(ok)
    assertEquals(3, polls, "the poll stops at the first sendable observation")
  }

  @Test
  fun aChannelThatNeverBecomesReadyTimesOut() = runBlocking {
    val dead = botChat(6, BOT_LINK, ready = false)
    val started = System.currentTimeMillis()
    val ok = PopopxBotPay.awaitSendable(timeoutMs = 120, pollIntervalMs = 10) { dead }
    val elapsed = System.currentTimeMillis() - started
    assertFalse(ok, "no sndReady inside the window is BotUnreachable, never a fake success")
    assertTrue(elapsed >= 120, "the full window must elapse ($elapsed ms)")

    val startedNull = System.currentTimeMillis()
    assertFalse(PopopxBotPay.awaitSendable(timeoutMs = 60, pollIntervalMs = 10) { null })
    assertTrue(System.currentTimeMillis() - startedNull >= 60, "a missing chat is a wait too, not an instant verdict")
  }

  @Test
  fun theSettleWaitCancelsWithItsCaller() = runBlocking {
    val dead = botChat(7, BOT_LINK, ready = false)
    var polls = 0
    val job = launch(Dispatchers.Default) {
      PopopxBotPay.awaitSendable(timeoutMs = 60_000, pollIntervalMs = 60_000) { polls++; dead }
    }
    delay(100)
    val started = System.currentTimeMillis()
    job.cancelAndJoin()
    assertTrue(job.isCancelled)
    assertTrue(System.currentTimeMillis() - started < 5_000, "cancellation must not wait out the 60 s pole")
    assertTrue(polls <= 2, "no polls after cancellation ($polls)")
  }

  @Test
  fun concurrentOrdersSerializeBehindOneGate() = runBlocking {
    var active = 0
    var maxActive = 0
    val ran = ArrayList<String>()
    suspend fun body(id: String) {
      PopopxBotPay.serializeOrders {
        active++
        maxActive = maxOf(maxActive, active)
        delay(60)
        ran.add(id)
        active--
      }
    }
    val first = launch(Dispatchers.Default) { body("first") }
    val second = launch(Dispatchers.Default) { body("second") }
    first.join()
    second.join()
    assertEquals(1, maxActive, "two taps must never run their prepare/send phases at once")
    assertEquals(setOf("first", "second"), ran.toSet())
    assertEquals(2, ran.size)
  }

  @Test
  fun aFailedOrderReleasesTheGateForTheNextTap() = runBlocking {
    val failed = runCatching {
      PopopxBotPay.serializeOrders<Unit> { throw IllegalStateException("minting failed") }
    }
    assertTrue(failed.isFailure)
    val next = PopopxBotPay.serializeOrders { "ran" }
    assertEquals("ran", next, "the gate is released on every path; no waiter leaks")
  }

  @Test
  fun theAssistantBarHidesOnlyOnThePaymentBotsOwnChat() {
    val prefix = "https://smp9.example.invalid/a#bot"
    // The invite link the chat was created from, with and without the certificate parameter, plus a
    // canonical /contact#/ address: all three are the bot's own conversation.
    assertTrue(PopopxBotPay.hidesAssistant("$prefix?c=cs", prefix))
    assertTrue(PopopxBotPay.hidesAssistant(prefix, prefix))
    assertTrue(PopopxBotPay.hidesAssistant("https://popopx.chat/contact#/Zm9vYmFy", "https://popopx.chat/contact#/Zm9vYmFy"))
    // Every other chat keeps its bar: a different address, the same host under another path, no address.
    assertFalse(PopopxBotPay.hidesAssistant("https://smp1.example.invalid/a#other?c=cs", prefix))
    assertFalse(PopopxBotPay.hidesAssistant(null, prefix))
    assertFalse(PopopxBotPay.hidesAssistant("$prefix?c=cs", null), "no sealed address means no bot chat to hide")
  }
}
