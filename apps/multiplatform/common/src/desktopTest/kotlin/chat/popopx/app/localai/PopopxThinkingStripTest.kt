package chat.popopx.app.localai

import chat.popopx.common.localai.PopopxThinkingStrip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// Pins the contract behind the 2026-12-10 on-device leak (iOS lane, ported here): the model's
// internal reasoning must never reach a contact — not inside <think> tags, not as a truncated
// block, not as bare English meta-analysis ahead of the real reply. A body that is only reasoning
// is null, which the router reads as "degrade" and auto-reply reads as "no draft, nothing sent".
class PopopxThinkingStripTest {

  @Test
  fun taggedThinkingBlockIsStrippedKeepingBody() {
    val tagged = """
      <think>
      Okay, let's see. The user wants a friendly reply.
      The tone should be warm.
      </think>

      你好！照片拍得真好。
    """.trimIndent()
    assertEquals("你好！照片拍得真好。", PopopxThinkingStrip.clean(tagged))

    // A stream cut off inside an unclosed block has no trustable answer after the tag.
    assertEquals(
      "好的，明天见！",
      PopopxThinkingStrip.clean("好的，明天见！<think>Okay, let's see. The user wants…"),
    )

    // The disabled-thinking template can leave a lone closer at the head of the completion.
    assertEquals("好的，明天见！", PopopxThinkingStrip.clean("</think>\n\n好的，明天见！"))
  }

  @Test
  fun screenshotStyleUntaggedReasoningIsCleaned() {
    val oneParagraph = """
      Okay, let's see. The user wants a friendly reply about the photos from Tuesday. Checks the rules: no calendar, no payments, reply in Chinese at most 80 words.
      照片拍得真好！周二那天的天气也很给力。
    """.trimIndent()
    assertEquals("照片拍得真好！周二那天的天气也很给力。", PopopxThinkingStrip.clean(oneParagraph))

    val severalParagraphs = """
      Okay, let's see. The user wants a friendly reply.
      Checks the rules: no calendar, no payments, reply in Chinese at most 80 words.
      The tone should be warm and casual.

      照片拍得真好！周二那天的天气也很给力。
    """.trimIndent()
    assertEquals("照片拍得真好！周二那天的天气也很给力。", PopopxThinkingStrip.clean(severalParagraphs))
  }

  @Test
  fun thinkingOnlyAnswerIsBlocked() {
    assertNull(PopopxThinkingStrip.clean("<think>Okay, let's see. The user wants a reply."))
    assertNull(
      PopopxThinkingStrip.clean("Okay, let's see. The user wants a friendly reply. I should draft it in Chinese."),
    )
    assertNull(PopopxThinkingStrip.clean(" \n\n "))
  }

  @Test
  fun normalRepliesSurviveUnchanged() {
    // Negative controls: the guard must not eat ordinary replies.
    val english = "Okay, let's meet at 5pm at the usual place."
    assertEquals(english, PopopxThinkingStrip.clean(english))
    val casual = "Sure, I'll send it over tonight. Let me know if the time works."
    assertEquals(casual, PopopxThinkingStrip.clean(casual))
    assertEquals("好的，明天见！", PopopxThinkingStrip.clean("好的，明天见！"))
  }

  @Test
  fun quotedAnswerIsUnwrappedAfterReasoningIsDropped() {
    val text = """
      The user asks for a short confirmation. I need to reply in Chinese.
      「好的，明天见！」
    """.trimIndent()
    assertEquals("好的，明天见！", PopopxThinkingStrip.clean(text))
  }
}
