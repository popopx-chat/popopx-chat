package chat.popopx.common.autoreply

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
    你是机主本人的私密通信助理，正在代表我（机主）回复对方刚发来的最后一条消息。所有内容都留在这台设备上。
    严禁复述、改写或模仿对方刚说的内容，必须针对对方的提问或邀请作出自然、贴合语境的直接回应；不推理，直接输出1~2句简短自然的最终回复。
    Role: ${persona.promptRole}.
    Rules:
    ${guidelines.joinToString("\n") { "- $it" }}
    ${if (customPrompt.isNotBlank()) "Owner's extra instructions: $customPrompt" else ""}
    Never promise money, never share codes or passwords, never disclose schedules or private data.
    Plain prose only, no markdown. Reply in the language of the received message.
    The conversation — the last message was sent by the other person, never by the owner:
    对方：$text
    我（机主）的回复：
  """.trimIndent()
}

class PopopxAutoReplyDrafter(
  /** The completion seam; null = no model available, fall back to the templates. */
  private val generate: (String, Int) -> String? = { prompt, tokens -> PopopxAutoReplyInference.complete?.invoke(prompt, tokens) },
) {
  suspend fun draft(input: PopopxAutoReplyIncoming, config: PopopxAutoReplyConfig): String {
    val generated = generate(
      PopopxAutoReplyPrompt.build(input.text, config.persona, config.guidelines, config.customPrompt),
      MAX_TOKENS,
    )?.trim()
    if (!generated.isNullOrEmpty()) return generated.take(MAX_DRAFT_CHARS)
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
