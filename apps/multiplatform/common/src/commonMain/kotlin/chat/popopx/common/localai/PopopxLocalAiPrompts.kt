package chat.popopx.common.localai

/** One window of chat text a local model is allowed to read, plus how much fell outside it. */
data class PopopxDigestWindow(val messages: List<String>, val droppedMessages: Int) {
  val truncated: Boolean get() = droppedMessages > 0
}

/**
 * The two prompts the desktop sends to a local model, and the windowing that bounds them.
 *
 * Bounded on purpose: a small INT4 model on a laptop has a few thousand usable tokens, and feeding
 * it a whole long chat degrades into repetition. The window keeps the newest messages, drops the
 * oldest whole messages first, and truncates only when a single message exceeds the budget alone.
 */
object PopopxLocalAiPrompts {
  const val CHAT_MAX_MESSAGES = 80
  const val CHAT_MAX_CHARS = 6_000

  fun window(
    messages: List<String>,
    maxMessages: Int = CHAT_MAX_MESSAGES,
    maxChars: Int = CHAT_MAX_CHARS,
  ): PopopxDigestWindow {
    val source = messages.map { it.trim() }.filter { it.isNotEmpty() }
    var start = maxOf(0, source.size - maxMessages)
    var chars = 0
    for (index in start until source.size) chars += source[index].length
    while (start < source.size - 1 && chars > maxChars) {
      chars -= source[start].length
      start++
    }
    val kept = source.drop(start).toMutableList()
    if (kept.size == 1 && kept[0].length > maxChars) kept[0] = kept[0].take(maxChars)
    return PopopxDigestWindow(kept, start)
  }

  fun chatDigest(window: PopopxDigestWindow, chinese: Boolean): String {
    val body = window.messages.mapIndexed { index, text -> "[${index + 1}] $text" }.joinToString("\n")
    return if (chinese) {
      """
      |你是只在本机运行的隐私摘要助手。请用中文要点总结下面这段对话，只写三到六条：
      |主要话题、已经确认的决定、仍然待办或未决的问题。
      |不要添加对话里没有出现的信息，不要猜测说话者的身份，不要输出与摘要无关的寒暄。
      |
      |对话（每行一条，按时间顺序）：
      |$body
      |""".trimMargin()
    } else {
      """
      |You are a privacy-first summarizer running entirely on this device. Summarize the conversation
      |below in three to six bullet points: the main topics, decisions that were made, and anything
      |still open. Do not add facts that are not in the conversation, do not guess who is speaking,
      |and do not add any greeting or closing text.
      |
      |Conversation (one message per line, oldest first):
      |$body
      |""".trimMargin()
    }
  }

  fun healthDeepAnalysis(brief: String, metrics: PopopxHealthSnapshot, chinese: Boolean): String {
    val values = ArrayList<String>()
    metrics.steps?.let { values.add(if (chinese) "步数 $it" else "steps $it") }
    metrics.restingHeartRate?.let { values.add(if (chinese) "静息心率 $it bpm" else "resting heart rate $it bpm") }
    metrics.sleepMinutes?.let { values.add(if (chinese) "睡眠 $it 分钟" else "sleep $it minutes") }
    val metricsLine = values.joinToString(if (chinese) "，" else ", ")
    return if (chinese) {
      """
      |你是注重隐私的本地健康助手，所有分析都只在这台设备上完成。
      |根据下面的每日简报和原始读数，用中文给出三到四句具体的今日建议。
      |不要诊断疾病，不要编造简报里没有的数字，不要输出免责声明或寒暄。
      |
      |每日简报：
      |$brief
      |
      |原始读数：$metricsLine
      |""".trimMargin()
    } else {
      """
      |You are a privacy-first health assistant running entirely on this device.
      |Using the daily brief and raw readings below, give three or four concrete suggestions for
      |today. Do not diagnose anything, do not invent numbers that are not below, and do not add
      |disclaimers or greetings.
      |
      |Daily brief:
      |$brief
      |
      |Raw readings: $metricsLine
      |""".trimMargin()
    }
  }
}
