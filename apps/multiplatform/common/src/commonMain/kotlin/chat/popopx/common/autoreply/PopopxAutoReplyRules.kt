package chat.popopx.common.autoreply

/**
 * One received 1:1 text as the auto-reply rules see it. [chatKey] is the whisper bar's local session
 * key (`"<rh>:<chatId>"` or `"<chatId>"`), so a draft lands on exactly the surface the user opens.
 */
data class PopopxAutoReplyIncoming(
  val chatKey: String,
  val contactId: Long,
  val isDirect: Boolean,
  val contactActive: Boolean,
  /** Service accounts never get auto-replies: their side may itself be a bot. */
  val isBot: Boolean = false,
  val text: String,
)

/** The 「本机助理」 marker, its detector, and the append rule. */
object PopopxAutoReplyText {
  /** Appended (on its own line) to every auto-sent reply while the marker is enabled. */
  const val MARKER = "——本机助理"

  /** Any form counts as machine speech: the loop must break even if the peer edits the marker. */
  private val MARKERS = listOf("本机助理", "本機助理", "on-device assistant")

  fun hasMarker(text: String): Boolean {
    val lowered = text.lowercase()
    return MARKERS.any { lowered.contains(it) }
  }

  fun withMarker(body: String, enabled: Boolean): String =
    if (enabled && !hasMarker(body)) "$body\n$MARKER" else body
}

/**
 * The high-risk intents the brief names — money/transfers, verification codes/passwords, and private
 * schedule inquiries. A whitelisted chat that receives one of these is downgraded to an L1 draft:
 * nothing about money, credentials or the owner's calendar is ever auto-answered.
 *
 * CJK terms match as substrings (they are not whitespace-delimited); ASCII terms match on word
 * boundaries so `bank` cannot fire inside `bankrupt`'s neighbours and `pay` cannot fire inside
 * `display`.
 */
object PopopxAutoReplyRisk {
  private val CJK_TERMS = listOf(
    "转账", "汇款", "打钱", "还钱", "借钱", "付款", "支付", "收款", "红包", "多少钱", "金额", "银行卡",
    "验证码", "密码", "口令", "私钥", "助记词",
    "日程", "行程", "安排", "日历", "会议", "约个时间",
  )

  private val ASCII_TERMS = listOf(
    "transfer", "wire transfer", "bank", "payment", "pay me", "invoice", "deposit",
    "verification code", "one-time code", "otp", "password", "passcode", "private key", "seed phrase",
    "calendar", "schedule", "appointment", "meeting", "availability",
  )

  /** Amount mentions (`500 块`, `200元`) and transfer intent (`转 500`, `转给我`) the term list misses. */
  private val CJK_PATTERNS = listOf(
    Regex("\\d+\\s*(块|元|万|千|百)"),
    Regex("转\\s*(\\d|给|账|我|你|他|她)"),
  )

  private val ASCII_PATTERNS = ASCII_TERMS.map { Regex("\\b" + Regex.escape(it) + "\\b", RegexOption.IGNORE_CASE) }

  fun isHighRisk(text: String): Boolean {
    if (CJK_TERMS.any { text.contains(it) }) return true
    if (CJK_PATTERNS.any { it.containsMatchIn(text) }) return true
    return ASCII_PATTERNS.any { it.containsMatchIn(text) }
  }
}

/**
 * The anti-loop ledger: at most [maxConsecutive] auto-replies per chat inside [windowMs]. It counts
 * what THIS device auto-sent, so a peer's chatter cannot reset or exhaust it, and it forgets old
 * entries on every read by construction.
 */
class PopopxAutoReplyLedger(
  private val windowMs: Long = 10 * 60 * 1_000L,
  private val maxConsecutive: Int = 3,
) {
  private val sent = HashMap<String, MutableList<Long>>()

  fun countInWindow(chatKey: String, nowMs: Long): Int {
    val times = sent[chatKey] ?: return 0
    times.removeAll { nowMs - it >= windowMs }
    return times.size
  }

  fun isCircuitBroken(chatKey: String, nowMs: Long): Boolean = countInWindow(chatKey, nowMs) >= maxConsecutive

  fun record(chatKey: String, nowMs: Long) {
    val times = sent.getOrPut(chatKey) { mutableListOf() }
    times.removeAll { nowMs - it >= windowMs }
    times.add(nowMs)
  }
}

enum class PopopxAutoReplyAction { IGNORE, DRAFT, AUTO_SEND }

/** Every outcome names its cause; the enum is the contract the tests pin and the UI may explain. */
enum class PopopxAutoReplyReason {
  GROUP_CHAT,
  BOT_CHAT,
  STRANGER_OR_NO_CHAT,
  MACHINE_MESSAGE,
  MODE_OFF,
  DRAFT_MODE,
  NOT_WHITELISTED,
  HIGH_RISK_DOWNGRADE,
  LOOP_BREAK,
  QUIET_HOURS,
  DAILY_CAP,
  MEMBER_REQUIRED,
  WHITELIST_AUTO,
}

data class PopopxAutoReplyDecision(
  val action: PopopxAutoReplyAction,
  val reason: PopopxAutoReplyReason,
  /** True when the whitelist WOULD have sent but a guardrail held it back to a draft. */
  val downgraded: Boolean = false,
)

/**
 * The whole trust decision as one pure function of (message, config, ledger, clock, quota).
 *
 * The guardrail order inside the whitelist tier is deliberate: content risk first (it is the one
 * that protects money and credentials), then the loop breaker, then the clock-based and quota-based
 * limits, then membership. Every hold-back that could have sent is a DRAFT — the user can always
 * one-tap it — never a silent drop.
 */
object PopopxAutoReplyDecider {

  fun decide(
    input: PopopxAutoReplyIncoming,
    config: PopopxAutoReplyConfig,
    ledger: PopopxAutoReplyLedger,
    nowMs: Long,
    minuteOfDay: Int,
    sentToday: Int,
    memberAllowed: Boolean,
  ): PopopxAutoReplyDecision {
    // L0 is the floor for shapes this feature must never touch, whatever the config says.
    if (!input.isDirect) return PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.GROUP_CHAT)
    if (input.isBot) return PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.BOT_CHAT)
    if (!input.contactActive) {
      return PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.STRANGER_OR_NO_CHAT)
    }
    // Never answer machine speech: that is how two auto-responders would talk forever.
    if (PopopxAutoReplyText.hasMarker(input.text)) {
      return PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.MACHINE_MESSAGE)
    }
    return when (config.modeFor(input.contactId)) {
      PopopxAutoReplyMode.OFF -> PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.MODE_OFF)
      PopopxAutoReplyMode.DRAFT -> PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.DRAFT_MODE)
      PopopxAutoReplyMode.WHITELIST -> {
        if (input.contactId !in config.whitelist) {
          return PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.NOT_WHITELISTED)
        }
        if (PopopxAutoReplyRisk.isHighRisk(input.text)) {
          return PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.HIGH_RISK_DOWNGRADE, downgraded = true)
        }
        if (ledger.isCircuitBroken(input.chatKey, nowMs)) {
          return PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.LOOP_BREAK, downgraded = true)
        }
        if (config.quietEnabled && inQuietHours(minuteOfDay, config.quietStartMinute, config.quietEndMinute)) {
          return PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.QUIET_HOURS, downgraded = true)
        }
        if (sentToday >= config.dailyCap) {
          return PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.DAILY_CAP, downgraded = true)
        }
        if (!memberAllowed) {
          return PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.MEMBER_REQUIRED, downgraded = true)
        }
        PopopxAutoReplyDecision(PopopxAutoReplyAction.AUTO_SEND, PopopxAutoReplyReason.WHITELIST_AUTO)
      }
    }
  }

  /** `[start, end)`; a window crossing midnight wraps; `start == end` means no quiet window at all. */
  fun inQuietHours(minuteOfDay: Int, startMinute: Int, endMinute: Int): Boolean = when {
    startMinute == endMinute -> false
    startMinute < endMinute -> minuteOfDay in startMinute until endMinute
    else -> minuteOfDay >= startMinute || minuteOfDay < endMinute
  }
}
