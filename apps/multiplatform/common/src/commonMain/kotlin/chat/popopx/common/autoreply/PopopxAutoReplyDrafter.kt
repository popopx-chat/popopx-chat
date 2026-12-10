package chat.popopx.common.autoreply

import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.localai.PopopxThinkingStrip

/**
 * Reply drafting: one on-device generation attempt, then a deterministic fallback.
 *
 * The prompt carries ONLY the received message — no calendar, no files, no history — which is
 * structural here, not a rule to remember: this function cannot see anything else. The fallback
 * exists because the MNN bridge can be dormant (no weights installed); it must still read as a
 * sane reply so the draft tier works on a fresh install.
 */
object PopopxAutoReplyPrompt {
  fun build(text: String, persona: PopopxAutoReplyPersona, guidelines: List<String>, customPrompt: String): String = """
    You are the on-device auto-reply assistant of a privacy-first phone. Everything below stays on this device.
    Role: ${persona.promptRole}.
    Write ONE short reply the owner could send back to the received message.
    Rules:
    ${guidelines.joinToString("\n") { "- $it" }}
    ${if (customPrompt.isNotBlank()) "Owner's extra instructions: $customPrompt" else ""}
    Never promise money, never share codes or passwords, never disclose schedules or private data.
    Plain prose only, no markdown. Reply in the language of the received message.
    - Do not reason out loud. No analysis, no drafts, no thinking steps — output only the final message.
    Received message: "$text"
  """.trimIndent()
}

class PopopxAutoReplyDrafter(
  /** The MNN completion seam; null = no model available, fall back to the templates. */
  private val generate: (String, Int) -> String? = { prompt, tokens -> PopopxAIRuntime.router.complete(prompt, tokens) },
) {
  suspend fun draft(input: PopopxAutoReplyIncoming, config: PopopxAutoReplyConfig): String {
    val generated = generate(
      PopopxAutoReplyPrompt.build(input.text, config.persona, config.guidelines, config.customPrompt),
      MAX_TOKENS,
    )
    // Defense in depth behind the router's own clean: a raw completion must never carry a
    // <think> block or a meta-analysis draft into a message. Empty after cleaning means the
    // model only reasoned — fall back to the deterministic template instead of sending it.
    val cleaned = generated?.let { PopopxThinkingStrip.clean(it) }
    if (!cleaned.isNullOrEmpty()) return cleaned.take(MAX_DRAFT_CHARS)
    return fallback(input.text, config.persona)
  }

  /** Deterministic, persona-shaped, and honest — it reacts to the message without reading anything. */
  fun fallback(text: String, persona: PopopxAutoReplyPersona): String {
    val chinese = text.any { it.code in 0x4E00..0x9FFF }
    return when (persona) {
      PopopxAutoReplyPersona.PROFESSIONAL ->
        if (chinese) "收到，我看一下，稍后回复你。" else "Got it — I'll take a look and get back to you shortly."
      PopopxAutoReplyPersona.FRIENDLY ->
        if (chinese) "好嘞，看到啦，晚点聊～" else "Hey, got it! Talk soon~"
      PopopxAutoReplyPersona.SUPPORT ->
        if (chinese) "您好，消息已收到，我们会尽快处理并回复您。" else "Hello, we've received your message and will follow up shortly."
    }
  }

  companion object {
    const val MAX_TOKENS = 120
    const val MAX_DRAFT_CHARS = 500
  }
}
