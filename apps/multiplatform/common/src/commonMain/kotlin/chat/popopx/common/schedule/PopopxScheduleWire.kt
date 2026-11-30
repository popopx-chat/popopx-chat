package chat.popopx.common.schedule

import chat.popopx.common.agent.PopopxAgentTaskWire
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.discover.popopxJsonDecode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Kotlin twin of `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Schedule/PopopxScheduleWire.swift`:
 * the free/busy slot card (`popopx.schedule.negotiate.v1`), the signed agreement
 * (`popopx.schedule.receipt.v1`) and the booking-service card (`popopx.booking.receipt.v1`).
 *
 * Both sides are held to the same pinned literal bodies by `PopopxScheduleWireTest` (here) and
 * `PopopxScheduleWireTests.swift`, so an encoder that reorders a key, escapes `/`, writes `start`
 * as a JSON number, or admits a slot the other side refuses fails a test instead of shipping two
 * receivers that disagree.
 *
 * Shape on the wire is one line; a producer may prefix a human sentence:
 *
 *     ::POPOPX_SCHEDULE::v1::{"round":"1","schema":"popopx.schedule.negotiate.v1",…}
 *
 * The card carries only slot ids, minute-aligned start instants (Unix seconds, UTC) and durations.
 * No calendar title, detail, attendee, location or event id ever crosses the wire, and the privacy
 * badge on the rendered card is derived from `"retention":"zero"` — never assumed.
 */
data class PopopxScheduleSlot(
  val id: String,
  /** Unix seconds, UTC. Minute-aligned. 64-bit: 2100 does not fit in Int. */
  val start: Long,
  val minutes: Int,
)

data class PopopxScheduleProposal(
  val threadId: String,
  val round: Int,
  val state: State,
  val slots: List<PopopxScheduleSlot>,
  /** The producer's own clock, carried unvalidated (display data, never ordering). */
  val updatedAt: String? = null,
  /** `retention == "zero"` on the wire. Drives the privacy badge; never assumed. */
  val retentionZero: Boolean = true,
) {
  enum class State(val raw: String) {
    /** A fresh set of candidate slots. */
    PROPOSE("propose"),

    /** A reply that replaces the previous candidate set with the sender's own. */
    COUNTER("counter"),
    ;

    companion object {
      fun from(raw: String): State? = entries.firstOrNull { it.raw == raw }
    }
  }
}

object PopopxScheduleWire {
  const val MARKER = "::POPOPX_SCHEDULE::"
  const val SCHEMA_VERSION = "v1"
  const val SCHEMA_IDENTIFIER = "popopx.schedule.negotiate.v1"

  const val MAXIMUM_LINE_CHARACTERS = 4_096
  const val MAXIMUM_SLOTS = 8
  const val MAXIMUM_ROUND = 999_999
  const val MINIMUM_START = 946_684_800L      // 2000-01-01T00:00:00Z
  const val MAXIMUM_START = 4_102_444_800L    // 2100-01-01T00:00:00Z
  const val MINIMUM_MINUTES = 5
  const val MAXIMUM_MINUTES = 480
  const val MAXIMUM_THREAD_CHARACTERS = 64
  const val MAXIMUM_SLOT_ID_CHARACTERS = 32
  const val MAXIMUM_UPDATED_AT_CHARACTERS = 40

  fun parseVisibleCard(text: String): PopopxScheduleProposal? {
    val start = text.indexOf(MARKER)
    if (start < 0) return null
    var end = start + MARKER.length
    while (end < text.length && !isNewline(text[end])) end++
    val line = text.substring(start, end)
    if (line.length > MAXIMUM_LINE_CHARACTERS) return null
    val versionPrefix = SCHEMA_VERSION + "::"
    if (!line.startsWith(MARKER + versionPrefix)) return null
    val body = line.substring(MARKER.length + versionPrefix.length)
    if (body.isEmpty()) return null
    return parseBody(body)
  }

  fun isScheduleCard(text: String): Boolean = parseVisibleCard(text) != null

  /** The one-line message a producer sends. [isValid] should hold before sending. */
  fun wireText(proposal: PopopxScheduleProposal): String =
    MARKER + SCHEMA_VERSION + "::" + canonicalBody(proposal).decodeToString()

  fun isValid(proposal: PopopxScheduleProposal): Boolean {
    if (!isIdentifier(proposal.threadId, MAXIMUM_THREAD_CHARACTERS)) return false
    if (proposal.round !in 1..MAXIMUM_ROUND) return false
    if (proposal.slots.isEmpty() || proposal.slots.size > MAXIMUM_SLOTS) return false
    val seen = HashSet<String>()
    for (slot in proposal.slots) {
      if (!isSlotValid(slot) || !seen.add(slot.id)) return false
    }
    val updated = proposal.updatedAt
    if (updated != null && updated.length !in 1..MAXIMUM_UPDATED_AT_CHARACTERS) return false
    return true
  }

  // Canonical body

  /** Keys in the order Foundation's `.sortedKeys` emits them; optional fields are omitted. */
  internal val PROPOSAL_KEYS = listOf("retention", "round", "schema", "slots", "state", "thread", "updated")

  fun canonicalBody(proposal: PopopxScheduleProposal): ByteArray {
    val builder = StringBuilder()
    builder.append('{')
    var first = true
    fun key(name: String) {
      if (!first) builder.append(',')
      first = false
      PopopxAgentTaskWire.appendQuoted(builder, name)
      builder.append(':')
    }
    if (proposal.retentionZero) {
      key("retention"); PopopxAgentTaskWire.appendQuoted(builder, "zero")
    }
    key("round"); PopopxAgentTaskWire.appendQuoted(builder, proposal.round.toString())
    key("schema"); PopopxAgentTaskWire.appendQuoted(builder, SCHEMA_IDENTIFIER)
    key("slots")
    builder.append('[')
    proposal.slots.forEachIndexed { index, slot ->
      if (index > 0) builder.append(',')
      builder.append('{')
      PopopxAgentTaskWire.appendQuoted(builder, "id"); builder.append(':')
      PopopxAgentTaskWire.appendQuoted(builder, slot.id)
      builder.append(',')
      PopopxAgentTaskWire.appendQuoted(builder, "mins"); builder.append(':')
      PopopxAgentTaskWire.appendQuoted(builder, slot.minutes.toString())
      builder.append(',')
      PopopxAgentTaskWire.appendQuoted(builder, "start"); builder.append(':')
      PopopxAgentTaskWire.appendQuoted(builder, slot.start.toString())
      builder.append('}')
    }
    builder.append(']')
    key("state"); PopopxAgentTaskWire.appendQuoted(builder, proposal.state.raw)
    key("thread"); PopopxAgentTaskWire.appendQuoted(builder, proposal.threadId)
    proposal.updatedAt?.takeIf { it.isNotEmpty() }?.let {
      key("updated"); PopopxAgentTaskWire.appendQuoted(builder, it)
    }
    builder.append('}')
    return builder.toString().encodeToByteArray()
  }

  // Parsing

  private fun parseBody(body: String): PopopxScheduleProposal? {
    val root = popopxJsonDecode(body) as? JsonObject ?: return null
    val schema = root.strictText("schema") ?: return null
    if (schema != SCHEMA_IDENTIFIER) return null
    val threadId = root.strictText("thread") ?: return null
    if (!isIdentifier(threadId, MAXIMUM_THREAD_CHARACTERS)) return null
    val round = root.strictText("round")?.let(::parseRound) ?: return null
    val state = root.strictText("state")?.let(PopopxScheduleProposal.State::from) ?: return null
    val rawSlots = root["slots"] as? JsonArray ?: return null
    if (rawSlots.isEmpty() || rawSlots.size > MAXIMUM_SLOTS) return null

    val seen = HashSet<String>()
    val slots = rawSlots.map { entry ->
      val obj = entry as? JsonObject ?: return null
      val id = obj.strictText("id") ?: return null
      if (!isIdentifier(id, MAXIMUM_SLOT_ID_CHARACTERS) || !seen.add(id)) return null
      val minutes = obj.strictText("mins")?.let(::parseMinutes) ?: return null
      val start = obj.strictText("start")?.let(::parseStart) ?: return null
      PopopxScheduleSlot(id, start, minutes)
    }

    var updatedAt: String? = null
    root["updated"]?.let { raw ->
      val text = raw.strictTextValue() ?: return null
      if (text.length !in 1..MAXIMUM_UPDATED_AT_CHARACTERS) return null
      updatedAt = text
    }

    var retentionZero = false
    root["retention"]?.let { raw ->
      val text = raw.strictTextValue() ?: return null
      retentionZero = text == "zero"
    }

    return PopopxScheduleProposal(
      threadId = threadId, round = round, state = state, slots = slots,
      updatedAt = updatedAt, retentionZero = retentionZero,
    )
  }

  // Field validation (shared with the receipt and the UI)

  internal fun isIdentifier(text: String, maximum: Int): Boolean {
    if (text.length !in 1..maximum) return false
    return text.all { c ->
      c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '_' || c == '-'
    }
  }

  internal fun isSlotValid(slot: PopopxScheduleSlot): Boolean =
    isIdentifier(slot.id, MAXIMUM_SLOT_ID_CHARACTERS) &&
      slot.start in MINIMUM_START..MAXIMUM_START &&
      slot.start % 60L == 0L &&
      slot.minutes in MINIMUM_MINUTES..MAXIMUM_MINUTES

  /** Decimal text, no sign, at most six digits, value in 1…999 999. */
  internal fun parseRound(text: String): Int? {
    if (text.length !in 1..6 || text.any { !it.isDigit() }) return null
    val value = text.toIntOrNull() ?: return null
    return if (value in 1..MAXIMUM_ROUND) value else null
  }

  /** Decimal epoch seconds, 9…10 digits, minute-aligned, inside 2000…2100. */
  internal fun parseStart(text: String): Long? {
    if (text.length !in 9..10 || text.any { !it.isDigit() }) return null
    val value = text.toLongOrNull() ?: return null
    if (value !in MINIMUM_START..MAXIMUM_START) return null
    return if (value % 60L == 0L) value else null
  }

  /** Decimal minutes, 1…3 digits, value in 5…480. */
  internal fun parseMinutes(text: String): Int? {
    if (text.length !in 1..3 || text.any { !it.isDigit() }) return null
    val value = text.toIntOrNull() ?: return null
    return if (value in MINIMUM_MINUTES..MAXIMUM_MINUTES) value else null
  }

  private fun isNewline(c: Char): Boolean =
    c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' || c == '\u0085' || c == '\u2028' || c == '\u2029'
}

/**
 * One party's signed "I agree to this slot". Both parties sign the same slot after a proposal; a
 * card carrying both receipts is the double-signed record. The signature covers the canonical
 * nine-key body rebuilt from decoded values, never the envelope it arrived in.
 */
data class PopopxScheduleReceipt(
  val threadId: String,
  val round: Int,
  val slotId: String,
  val start: Long,
  val minutes: Int,
  /** ISO 8601 UTC, second precision (`2026-11-30T08:05:00Z`). */
  val at: String,
  /** Unpadded base64url of the 32-byte Ed25519 public key. */
  val publicKey: String,
  /** Unpadded base64url of the 64-byte signature. */
  val signature: String,
) {
  val slot: PopopxScheduleSlot get() = PopopxScheduleSlot(slotId, start, minutes)
}

object PopopxScheduleReceiptWire {
  const val MARKER = "::POPOPX_SCHEDULE_RCPT::"
  const val SCHEMA_VERSION = "v1"
  const val SCHEMA_IDENTIFIER = "popopx.schedule.receipt.v1"
  const val MAXIMUM_LINE_CHARACTERS = 4_096
  const val MAXIMUM_AT_CHARACTERS = 40

  /** Sorted-key order; `sig` is excluded from the signed body and appended to the envelope. */
  internal val BODY_KEYS = listOf("at", "key", "mins", "round", "schema", "slot", "start", "thread")
  internal val ENVELOPE_KEYS =
    listOf("at", "key", "mins", "round", "schema", "sig", "slot", "start", "thread")

  fun canonicalBody(
    threadId: String,
    round: Int,
    slotId: String,
    start: Long,
    minutes: Int,
    at: String,
    publicKey: String,
  ): ByteArray {
    val builder = StringBuilder()
    builder.append('{')
    BODY_KEYS.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      PopopxAgentTaskWire.appendQuoted(builder, key)
      builder.append(':')
      val value = when (key) {
        "at" -> at
        "key" -> publicKey
        "mins" -> minutes.toString()
        "round" -> round.toString()
        "schema" -> SCHEMA_IDENTIFIER
        "slot" -> slotId
        "start" -> start.toString()
        "thread" -> threadId
        else -> ""
      }
      PopopxAgentTaskWire.appendQuoted(builder, value)
    }
    builder.append('}')
    return builder.toString().encodeToByteArray()
  }

  /** Signs the canonical body with a 32-byte Ed25519 seed. */
  fun make(
    threadId: String,
    round: Int,
    slot: PopopxScheduleSlot,
    at: String,
    seed: ByteArray,
  ): PopopxScheduleReceipt? {
    if (seed.size != 32) return null
    if (!PopopxScheduleWire.isIdentifier(threadId, PopopxScheduleWire.MAXIMUM_THREAD_CHARACTERS)) return null
    if (round !in 1..PopopxScheduleWire.MAXIMUM_ROUND) return null
    if (!PopopxScheduleWire.isSlotValid(slot)) return null
    if (at.length !in 1..MAXIMUM_AT_CHARACTERS) return null
    val publicKey = ed25519PublicKey(seed) ?: return null
    val publicKeyText = base64UrlEncode(publicKey)
    val body = canonicalBody(threadId, round, slot.id, slot.start, slot.minutes, at, publicKeyText)
    val signature = ed25519Sign(seed, body) ?: return null
    return PopopxScheduleReceipt(
      threadId, round, slot.id, slot.start, slot.minutes, at, publicKeyText, base64UrlEncode(signature),
    )
  }

  fun verify(receipt: PopopxScheduleReceipt): Boolean {
    if (!PopopxScheduleWire.isIdentifier(
        receipt.threadId, PopopxScheduleWire.MAXIMUM_THREAD_CHARACTERS,
      )
    ) {
      return false
    }
    if (receipt.round !in 1..PopopxScheduleWire.MAXIMUM_ROUND) return false
    if (!PopopxScheduleWire.isSlotValid(receipt.slot)) return false
    if (receipt.at.length !in 1..MAXIMUM_AT_CHARACTERS) return false
    val key = base64UrlDecode(receipt.publicKey) ?: return false
    if (key.size != 32) return false
    val signature = base64UrlDecode(receipt.signature) ?: return false
    if (signature.size != 64) return false
    val body = canonicalBody(
      receipt.threadId, receipt.round, receipt.slotId, receipt.start, receipt.minutes,
      receipt.at, receipt.publicKey,
    )
    return ed25519Verify(key, body, signature)
  }

  fun wireText(receipt: PopopxScheduleReceipt): String {
    val builder = StringBuilder()
    builder.append('{')
    ENVELOPE_KEYS.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      PopopxAgentTaskWire.appendQuoted(builder, key)
      builder.append(':')
      val value = when (key) {
        "at" -> receipt.at
        "key" -> receipt.publicKey
        "mins" -> receipt.minutes.toString()
        "round" -> receipt.round.toString()
        "schema" -> SCHEMA_IDENTIFIER
        "sig" -> receipt.signature
        "slot" -> receipt.slotId
        "start" -> receipt.start.toString()
        "thread" -> receipt.threadId
        else -> ""
      }
      PopopxAgentTaskWire.appendQuoted(builder, value)
    }
    builder.append('}')
    return MARKER + SCHEMA_VERSION + "::" + builder.toString()
  }

  /** A whole-string test: receipts are machine frames and must never be drawn, previewed or read
   * aloud. */
  fun isReceiptText(text: String): Boolean = text.trim { it.isWhitespace() }.startsWith(MARKER)

  fun parseReceipt(text: String): PopopxScheduleReceipt? {
    val trimmed = text.trim { it.isWhitespace() }
    if (!trimmed.startsWith(MARKER) || trimmed.length > MAXIMUM_LINE_CHARACTERS) return null
    val versionPrefix = SCHEMA_VERSION + "::"
    if (!trimmed.startsWith(MARKER + versionPrefix)) return null
    val body = trimmed.substring(MARKER.length + versionPrefix.length)
    val root = popopxJsonDecode(body) as? JsonObject ?: return null
    val schema = root.strictText("schema") ?: return null
    if (schema != SCHEMA_IDENTIFIER) return null
    val threadId = root.strictText("thread") ?: return null
    val round = root.strictText("round")?.let(PopopxScheduleWire::parseRound) ?: return null
    val slotId = root.strictText("slot") ?: return null
    val start = root.strictText("start")?.let(PopopxScheduleWire::parseStart) ?: return null
    val minutes = root.strictText("mins")?.let(PopopxScheduleWire::parseMinutes) ?: return null
    val at = root.strictText("at") ?: return null
    if (at.length !in 1..MAXIMUM_AT_CHARACTERS) return null
    val publicKey = root.strictText("key") ?: return null
    val signature = root.strictText("sig") ?: return null
    val receipt = PopopxScheduleReceipt(threadId, round, slotId, start, minutes, at, publicKey, signature)
    if (!PopopxScheduleWire.isIdentifier(threadId, PopopxScheduleWire.MAXIMUM_THREAD_CHARACTERS)) return null
    if (!PopopxScheduleWire.isSlotValid(receipt.slot)) return null
    return receipt
  }
}

/**
 * A booking service's confirmation card. Display data like an agent task card: no signature, no
 * calendar title, detail or location — the same privacy shape as a slot proposal.
 */
data class PopopxBookingReceipt(
  val bookingId: String,
  /** The booking service's display name. Not a calendar title. */
  val service: String,
  val start: Long,
  val minutes: Int,
  val state: State,
  /** The producer's own clock, carried unvalidated. */
  val updatedAt: String? = null,
) {
  enum class State(val raw: String) {
    CONFIRMED("confirmed"),
    PENDING("pending"),
    CANCELLED("cancelled"),
    ;

    companion object {
      fun from(raw: String): State? = entries.firstOrNull { it.raw == raw }
    }
  }
}

object PopopxBookingWire {
  const val MARKER = "::POPOPX_BOOKING::"
  const val SCHEMA_VERSION = "v1"
  const val SCHEMA_IDENTIFIER = "popopx.booking.receipt.v1"
  const val MAXIMUM_LINE_CHARACTERS = 2_048
  const val MAXIMUM_BOOKING_CHARACTERS = 64
  const val MAXIMUM_SERVICE_CHARACTERS = 64
  const val MAXIMUM_UPDATED_AT_CHARACTERS = 40

  /** Keys in sorted order; optional fields are omitted. */
  internal val BOOKING_KEYS =
    listOf("booking", "mins", "schema", "service", "start", "state", "updated")

  fun parseVisibleCard(text: String): PopopxBookingReceipt? {
    val start = text.indexOf(MARKER)
    if (start < 0) return null
    var end = start + MARKER.length
    while (end < text.length && !isNewline(text[end])) end++
    val line = text.substring(start, end)
    if (line.length > MAXIMUM_LINE_CHARACTERS) return null
    val versionPrefix = SCHEMA_VERSION + "::"
    if (!line.startsWith(MARKER + versionPrefix)) return null
    val body = line.substring(MARKER.length + versionPrefix.length)
    if (body.isEmpty()) return null
    return parseBody(body)
  }

  fun isBookingCard(text: String): Boolean = parseVisibleCard(text) != null

  fun wireText(receipt: PopopxBookingReceipt): String =
    MARKER + SCHEMA_VERSION + "::" + canonicalBody(receipt).decodeToString()

  fun canonicalBody(receipt: PopopxBookingReceipt): ByteArray {
    val builder = StringBuilder()
    builder.append('{')
    var first = true
    fun key(name: String) {
      if (!first) builder.append(',')
      first = false
      PopopxAgentTaskWire.appendQuoted(builder, name)
      builder.append(':')
    }
    key("booking"); PopopxAgentTaskWire.appendQuoted(builder, receipt.bookingId)
    key("mins"); PopopxAgentTaskWire.appendQuoted(builder, receipt.minutes.toString())
    key("schema"); PopopxAgentTaskWire.appendQuoted(builder, SCHEMA_IDENTIFIER)
    key("service"); PopopxAgentTaskWire.appendQuoted(builder, receipt.service)
    key("start"); PopopxAgentTaskWire.appendQuoted(builder, receipt.start.toString())
    key("state"); PopopxAgentTaskWire.appendQuoted(builder, receipt.state.raw)
    receipt.updatedAt?.takeIf { it.isNotEmpty() }?.let {
      key("updated"); PopopxAgentTaskWire.appendQuoted(builder, it)
    }
    builder.append('}')
    return builder.toString().encodeToByteArray()
  }

  private fun parseBody(body: String): PopopxBookingReceipt? {
    val root = popopxJsonDecode(body) as? JsonObject ?: return null
    val schema = root.strictText("schema") ?: return null
    if (schema != SCHEMA_IDENTIFIER) return null
    val bookingId = root.strictText("booking") ?: return null
    if (!PopopxScheduleWire.isIdentifier(bookingId, MAXIMUM_BOOKING_CHARACTERS)) return null
    val service = root.strictText("service") ?: return null
    if (service.length !in 1..MAXIMUM_SERVICE_CHARACTERS) return null
    val start = root.strictText("start")?.let(PopopxScheduleWire::parseStart) ?: return null
    val minutes = root.strictText("mins")?.let(PopopxScheduleWire::parseMinutes) ?: return null
    val state = root.strictText("state")?.let(PopopxBookingReceipt.State::from) ?: return null
    var updatedAt: String? = null
    root["updated"]?.let { raw ->
      val text = raw.strictTextValue() ?: return null
      if (text.length !in 1..MAXIMUM_UPDATED_AT_CHARACTERS) return null
      updatedAt = text
    }
    return PopopxBookingReceipt(bookingId, service, start, minutes, state, updatedAt)
  }

  private fun isNewline(c: Char): Boolean =
    c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' || c == '\u0085' || c == '\u2028' || c == '\u2029'
}

private fun JsonObject.strictText(key: String): String? {
  val primitive = this[key] as? JsonPrimitive ?: return null
  return if (primitive.isString) primitive.content else null
}

private fun kotlinx.serialization.json.JsonElement.strictTextValue(): String? {
  val primitive = this as? JsonPrimitive ?: return null
  return if (primitive.isString) primitive.content else null
}
