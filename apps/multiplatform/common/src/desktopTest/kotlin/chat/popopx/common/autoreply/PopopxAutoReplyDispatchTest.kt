package chat.popopx.common.autoreply

import chat.popopx.common.copilot.PopopxEcoDirectChatState
import chat.popopx.common.views.helpers.withBGApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The chat-event lane contract of the auto-reply host — the preventive half of the 2026-12-10
 * iOS stall ("推理阻塞后续消息状态与已读回执更新"): a seconds-long generation runs on the host's
 * own inference lane, so the shared `withBGApi` executor (the single thread that also runs the
 * `CR.NewChatItems` handler, i.e. the next message's on-screen update) keeps turning while the
 * model thinks; and a newer message in the same chat cancels the older turn before it can put a
 * stale draft into the inbox or a stale auto-reply onto the wire.
 *
 * The generation seam is a genuinely blocking call here (latches), mirroring the native MNN
 * call the real seam wraps — a suspend-only fake would prove the wrong thing.
 */
class PopopxAutoReplyDispatchTest {

  private class Rig {
    // The lane thread writes; the test thread reads. @Volatile carries the happens-before: the
    // delivery bookkeeping below runs after the body lands, so observing the final count makes
    // the body list and ledger writes visible too.
    @Volatile
    var sentToday = 0
    val bodies: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
    val host = PopopxAutoReplyHost

    init {
      PopopxAutoReplyInbox.clearAll()
      host.ledger = PopopxAutoReplyLedger()
      host.deliverTo = { _, body -> bodies.add(body); true }
      host.chatSendState = { PopopxEcoDirectChatState.SEND_ENABLED }
      host.memberAllowed = { true }
      host.clock = { NOW }
      host.minuteOfDay = { 12 * 60 }
      host.sentToday = { sentToday }
      host.recordAutoSent = { sentToday += 1 }
    }

    fun deliveredBodies(): List<String> = synchronized(bodies) { bodies.toList() }

    companion object {
      const val NOW = 1_000_000L
    }
  }

  /** A model seam that blocks on [slowMarker] (bounded, so a bug cannot wedge the suite). */
  private class GatedGenerate(private val slowMarker: String) {
    val slowStarted = CountDownLatch(1)
    val releaseSlow = CountDownLatch(1)

    fun generate(prompt: String, tokens: Int): String? {
      if (!prompt.contains(slowMarker)) return "第二稿"
      slowStarted.countDown()
      releaseSlow.await(30, TimeUnit.SECONDS)
      return "第一稿"
    }
  }

  private fun incoming(text: String) =
    PopopxAutoReplyIncoming("1:1", 1L, isDirect = true, contactActive = true, text = text)

  private fun waitForDraft(chatKey: String, timeoutMs: Long = 5_000): PopopxAutoReplyDraft? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      PopopxAutoReplyInbox.drafts[chatKey]?.let { return it }
      Thread.sleep(10)
    }
    return PopopxAutoReplyInbox.drafts[chatKey]
  }

  private fun waitFor(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (condition()) return true
      Thread.sleep(10)
    }
    return condition()
  }

  @Test
  fun aGeneratingModelDoesNotHoldTheChatEventLane() {
    val rig = Rig()
    val gate = GatedGenerate(slowMarker = "第一条")
    rig.host.drafter = PopopxAutoReplyDrafter { prompt, tokens -> gate.generate(prompt, tokens) }
    try {
      rig.host.dispatch(incoming("第一条"), PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.DRAFT))
      assertTrue(gate.slowStarted.await(5, TimeUnit.SECONDS), "the draft never started on the model lane")
      // The CR.NewChatItems handler hops onto this same withBGApi executor before it can put the
      // next message into the model. If the model lane were that executor, this probe could not
      // complete while the generation is still blocking.
      val laneTurned = CountDownLatch(1)
      withBGApi { laneTurned.countDown() }
      assertTrue(
        laneTurned.await(2, TimeUnit.SECONDS),
        "the shared chat-event lane stalled behind model generation",
      )
      assertTrue(PopopxAutoReplyInbox.drafts.isEmpty(), "no draft may land while the model is still generating")
    } finally {
      gate.releaseSlow.countDown()
    }
    assertEquals("第一稿", assertNotNull(waitForDraft("1:1")).text)
  }

  @Test
  fun aNewerMessageCancelsTheStaleAutoSendBeforeItReachesTheWire() {
    val rig = Rig()
    val gate = GatedGenerate(slowMarker = "帮我看下老问题")
    rig.host.drafter = PopopxAutoReplyDrafter { prompt, tokens -> gate.generate(prompt, tokens) }
    val whitelisted = PopopxAutoReplyConfig(
      mode = PopopxAutoReplyMode.WHITELIST,
      whitelist = setOf(1L),
      markerEnabled = false,
    )
    try {
      rig.host.dispatch(incoming("帮我看下老问题"), whitelisted)
      assertTrue(gate.slowStarted.await(5, TimeUnit.SECONDS), "the first turn never started")
      // The owner's newer message supersedes the turn still thinking about the old one.
      rig.host.dispatch(incoming("其实已经解决了"), whitelisted)
    } finally {
      gate.releaseSlow.countDown()
    }
    // Both turns are serial on the lane; the volatile counter turning 1 means the newer turn has
    // delivered and the stale one has already returned and been refused at its checkpoint.
    assertTrue(waitFor { rig.sentToday == 1 }, "the newer turn never delivered")
    val delivered = rig.deliveredBodies()
    assertEquals(1, delivered.size, "the superseded turn must not reach the wire")
    assertTrue(delivered.single().startsWith("第二稿"), delivered.single())
    assertEquals(1, rig.host.ledger.countInWindow("1:1", Rig.NOW))
  }
}
