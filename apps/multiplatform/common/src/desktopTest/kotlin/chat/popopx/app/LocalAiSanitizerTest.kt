package chat.popopx.app

import chat.popopx.common.localai.PopopxLocalAiSanitizer
import chat.popopx.common.localai.PopopxLocalAiSanitizer.noThinkPrompt
import chat.popopx.common.localai.PopopxLocalAiSanitizer.stripThinkingContent
import chat.popopx.common.localai.PopopxLocalAiSanitizer.usableAnswer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The Qwen3 guard's response half. Each case here is a shape that reached a real device's UI as
 * if the model had said it: a tagged thinking block, an unclosed block when the token budget ran
 * out mid-reasoning, and an untagged "Okay, let's see…" preamble. The controls at the bottom pin
 * what must NOT change — a courtesy opener in a legitimate reply, and an ordinary clean answer.
 */
class LocalAiSanitizerTest {
  @Test
  fun aClosedThinkingBlockIsRemovedAndTheAnswerAfterItKept() {
    val raw = "<think>The user asks for a summary.\nLet me think through the conversation.</think>\nKey points:\n- alpha\n- beta"
    assertEquals("Key points:\n- alpha\n- beta", stripThinkingContent(raw))
  }

  @Test
  fun everyClosedBlockGoesEvenWhenThereAreSeveral() {
    val raw = "<think>first pass</think>Answer one.\n<think>second pass</think>Answer two."
    assertEquals("Answer one.\nAnswer two.", stripThinkingContent(raw))
  }

  @Test
  fun anUnclosedThinkingTagDropsTheTailButKeepsTheAnswerBeforeIt() {
    assertEquals(
      "The answer is 42.",
      stripThinkingContent("The answer is 42.<think>but wait, let me reconsider the conversation"),
    )
    assertEquals(
      "建议每周三次有氧运动。",
      stripThinkingContent("建议每周三次有氧运动。\n<think>\n再想想心率数据"),
    )
  }

  @Test
  fun aThinkingOnlyAnswerCleansToNothingAndCallersFallBack() {
    assertNull(usableAnswer("<think>still reasoning when the budget ran out"))
    assertNull(usableAnswer("<think>closed block only</think>"))
    assertEquals("", stripThinkingContent("<think>only reasoning</think>"))
  }

  @Test
  fun untaggedReasoningParagraphsAreDroppedBeforeTheAnswer() {
    val raw = "Okay, let's see what we have here. The user asks for a summary of the conversation." +
      "\n\nKey points: the team agreed on Tuesday."
    assertEquals("Key points: the team agreed on Tuesday.", stripThinkingContent(raw))
  }

  @Test
  fun anUntaggedPreambleInsideOneParagraphIsCutAtItsAnswerPivot() {
    val raw = "Okay, let's see. The user asks for a summary. Let me summarize: the team agreed on Tuesday."
    assertEquals("Let me summarize: the team agreed on Tuesday.", stripThinkingContent(raw))
  }

  @Test
  fun aSingleParagraphThatIsAllTaskTalkCleansToNothing() {
    assertNull(
      usableAnswer("The user asks for a summary of the conversation and the messages in it."),
      "a monologue about the request itself must not be shown as the answer",
    )
  }

  @Test
  fun courtesyOpenersInLegitimateRepliesAreUntouched() {
    for (reply in listOf(
      "Okay, I'll be there at eight.",
      "Let me check with the team and get back to you.",
      "Let me know if you need anything else.",
    )) {
      assertEquals(reply, stripThinkingContent(reply), "a legitimate reply must never be eaten: $reply")
    }
  }

  @Test
  fun anAnswerThatMerelyStartsWithLetsSeeAboutTheWorldIsKept() {
    val reply = "Let's see how the weather looks.\n\nI'll bring an umbrella."
    assertEquals(reply, stripThinkingContent(reply), "no task words: this is a reply, not reasoning")
  }

  @Test
  fun aCleanAnswerPassesThroughUnchanged() {
    val answer = "• 会议定在周二\n• 预算待确认"
    assertEquals(answer, stripThinkingContent(answer))
    assertEquals(answer, usableAnswer(answer))
  }

  @Test
  fun chatTemplateControlTokensAreRemoved() {
    assertEquals("Answer.", stripThinkingContent("Answer.<|im_end|>"))
    assertEquals("Answer.", stripThinkingContent("<|im_start|>Answer.<|endoftext|>"))
  }

  @Test
  fun aStrayClosingTagIsRemovedEvenWithoutItsOpening() {
    assertEquals("Answer.", stripThinkingContent("Answer."))
  }

  @Test
  fun theNoThinkMarkerIsAppendedExactlyOnce() {
    val prompt = "Summarize the conversation."
    val once = noThinkPrompt(prompt)
    assertEquals("Summarize the conversation.\n/no_think", once)
    assertEquals(once, noThinkPrompt(once), "the marker must be idempotent: router and engine both call it")
    assertEquals("already has /no_think here", noThinkPrompt("already has /no_think here"))
  }

  @Test
  fun theObjectFacadeAndTheDirectImportAgree() {
    assertEquals(stripThinkingContent("<think>x</think>Answer"), PopopxLocalAiSanitizer.stripThinkingContent("<think>x</think>Answer"))
  }
}
