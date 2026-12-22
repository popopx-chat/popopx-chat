package chat.popopx.common.mesh

import java.math.BigDecimal
import java.util.Base64

/**
 * The payload a mesh chat message travels in: sorted-key JSON, the same bytes iOS writes with
 * `JSONEncoder` + `[.sortedKeys]` (`Events/PopopxMeshEvents.swift`). Every decode rule here was
 * measured against the iOS decoder.
 */
class PopopxMeshEnvelope(
  val id: String,
  /** Wall-clock millis. Unsigned 64-bit held in a Long, so compare with java.lang.Long.compareUnsigned. */
  val sentAt: Long = PopopxMeshPacket.nowMillis(),
  val kind: Kind,
  val body: String,
  val hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL,
  packetID: String? = null,
  val localMeshOnly: Boolean = false,
  val smpBridge: PopopxMeshSMPBridgeAttachment? = null,
) {
  val packetID: String = packetID ?: id

  enum class Kind(val wire: String) {
    TEXT("text"),
    CONTROL("control"),
    ;

    companion object {
      fun of(wire: String): Kind? = entries.firstOrNull { it.wire == wire }
    }
  }

  /** Nil for a TEXT envelope as well as for a CONTROL body that is not a frame. */
  val controlFrame: PopopxMeshControlFrame?
    get() = if (kind == Kind.CONTROL) PopopxMeshControlFrame.of(body) else null

  fun withTransport(hopTTL: Int, packetID: String? = null): PopopxMeshEnvelope =
    PopopxMeshEnvelope(
      id = id,
      sentAt = sentAt,
      kind = kind,
      body = body,
      hopTTL = hopTTL,
      packetID = packetID ?: this.packetID,
      localMeshOnly = localMeshOnly,
      smpBridge = smpBridge,
    )

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshEnvelope &&
      other.id == id &&
      other.sentAt == sentAt &&
      other.kind == kind &&
      other.body == body &&
      other.hopTTL == hopTTL &&
      other.packetID == packetID &&
      other.localMeshOnly == localMeshOnly &&
      other.smpBridge == smpBridge

  override fun hashCode(): Int {
    var result = id.hashCode()
    result = 31 * result + sentAt.hashCode()
    result = 31 * result + kind.hashCode()
    result = 31 * result + body.hashCode()
    result = 31 * result + hopTTL
    result = 31 * result + packetID.hashCode()
    result = 31 * result + localMeshOnly.hashCode()
    result = 31 * result + (smpBridge?.hashCode() ?: 0)
    return result
  }

  override fun toString(): String =
    "PopopxMeshEnvelope(id=$id, sentAt=${java.lang.Long.toUnsignedString(sentAt)}, kind=${kind.wire}, body=$body)"

  companion object {
    /** Key order is the sorted order iOS emits, and `sentAt` is a bare unsigned integer. */
    fun encode(envelope: PopopxMeshEnvelope): ByteArray =
      buildString {
        append("{\"body\":")
        append(jsonString(envelope.body))
        if (envelope.hopTTL != PopopxMeshHopPolicy.defaultHopTTL) {
          append(",\"hop_ttl\":")
          append(envelope.hopTTL)
        }
        append(",\"id\":")
        append(jsonString(envelope.id))
        append(",\"kind\":\"")
        append(envelope.kind.wire)
        append('"')
        if (envelope.localMeshOnly) append(",\"local_mesh_only\":true")
        if (envelope.packetID != envelope.id) {
          append(",\"packet_id\":")
          append(jsonString(envelope.packetID))
        }
        append(",\"sentAt\":")
        append(java.lang.Long.toUnsignedString(envelope.sentAt))
        envelope.smpBridge?.let { bridge ->
          append(",\"smp_bridge\":{")
          append("\"ciphertext\":")
          append(jsonString(Base64.getEncoder().encodeToString(bridge.ciphertext)))
          append(",\"payload_kind\":")
          append(jsonString(bridge.payloadKind.wire))
          bridge.recipientMeshFingerprint?.let {
            append(",\"recipient_mesh_fp\":")
            append(jsonString(it))
          }
          bridge.sharedMsgId?.let {
            append(",\"shared_msg_id\":")
            append(jsonString(it))
          }
          append(",\"smp_header\":{")
          bridge.smpHeader.queueID?.let {
            append("\"queue_id\":")
            append(jsonString(it))
            append(',')
          }
          append("\"recipient_key\":")
          append(jsonString(bridge.smpHeader.recipientKey))
          append(",\"relay_address\":")
          append(jsonString(bridge.smpHeader.relayAddress))
          append("}}")
        }
        append('}')
      }.toByteArray(Charsets.UTF_8)

    fun decode(data: ByteArray): PopopxMeshEnvelope? = decode(data.toString(Charsets.UTF_8))

    /** nil unless the document is exactly what iOS' JSONDecoder accepts for this shape. */
    fun decode(json: String): PopopxMeshEnvelope? {
      val fields = JsonFlatReader(json).readObject() ?: return null
      val body = (fields["body"] as? JsonValue.Str)?.text ?: return null
      val id = (fields["id"] as? JsonValue.Str)?.text ?: return null
      val wire = (fields["kind"] as? JsonValue.Str)?.text ?: return null
      val kind = Kind.of(wire) ?: return null
      val number = fields["sentAt"] as? JsonValue.Num ?: return null
      val sentAt = unsignedInteger(number.literal) ?: return null
      val hopTTL = when (val value = fields["hop_ttl"]) {
        null, is JsonValue.Null -> PopopxMeshHopPolicy.defaultHopTTL
        is JsonValue.Num -> signedInt(value.literal) ?: return null
        else -> return null
      }
      val packetID = when (val value = fields["packet_id"]) {
        null, is JsonValue.Null -> id
        is JsonValue.Str -> value.text
        else -> return null
      }
      val localMeshOnly = when (val value = fields["local_mesh_only"]) {
        null, is JsonValue.Null -> false
        is JsonValue.Bool -> value.value
        else -> return null
      }
      val smpBridge = when (val value = fields["smp_bridge"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Obj -> decodeAttachment(value) ?: return null
        else -> return null
      }
      return PopopxMeshEnvelope(
        id = id,
        sentAt = sentAt,
        kind = kind,
        body = body,
        hopTTL = hopTTL,
        packetID = packetID,
        localMeshOnly = localMeshOnly,
        smpBridge = smpBridge,
      )
    }

    private fun decodeAttachment(value: JsonValue.Obj): PopopxMeshSMPBridgeAttachment? {
      val fields = value.fields
      val header = (fields["smp_header"] as? JsonValue.Obj)?.fields ?: return null
      val relay = (header["relay_address"] as? JsonValue.Str)?.text ?: return null
      val recipient = (header["recipient_key"] as? JsonValue.Str)?.text ?: return null
      val queue = when (val q = header["queue_id"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Str -> q.text
        else -> return null
      }
      val ciphertextRaw = (fields["ciphertext"] as? JsonValue.Str)?.text ?: return null
      val ciphertext = try {
        Base64.getDecoder().decode(ciphertextRaw)
      } catch (e: Throwable) {
        return null
      }
      val payloadKind = when (val kind = fields["payload_kind"]) {
        null, is JsonValue.Null -> PopopxMeshBridgePayloadKind.TEXT
        is JsonValue.Str -> PopopxMeshBridgePayloadKind.of(kind.text) ?: return null
        else -> return null
      }
      val recipientMeshFingerprint = when (val fp = fields["recipient_mesh_fp"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Str -> fp.text
        else -> return null
      }
      val sharedMsgId = when (val value = fields["shared_msg_id"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Str -> value.text
        else -> return null
      }
      return PopopxMeshSMPBridgeAttachment(
        smpHeader = PopopxMeshSMPDeliveryHeader(relay, recipient, queue),
        ciphertext = ciphertext,
        payloadKind = payloadKind,
        recipientMeshFingerprint = recipientMeshFingerprint,
        sharedMsgId = sharedMsgId,
      )
    }

    fun text(
      id: String,
      body: String,
      hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL,
      packetID: String? = null,
      localMeshOnly: Boolean = false,
      smpBridge: PopopxMeshSMPBridgeAttachment? = null,
    ): PopopxMeshEnvelope =
      PopopxMeshEnvelope(
        id = id, kind = Kind.TEXT, body = body, hopTTL = hopTTL, packetID = packetID,
        localMeshOnly = localMeshOnly, smpBridge = smpBridge,
      )

    fun control(id: String, frame: PopopxMeshControlFrame): PopopxMeshEnvelope =
      PopopxMeshEnvelope(id = id, kind = Kind.CONTROL, body = frame.text)

    fun controlText(id: String, body: String, hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL): PopopxMeshEnvelope =
      PopopxMeshEnvelope(id = id, kind = Kind.CONTROL, body = body, hopTTL = hopTTL)

    /**
     * A JSON string literal, escaped the way Swift's encoder escapes it. The solidus is escaped too,
     * because the sender's hashed bytes must match iOS'.
     */
    fun jsonString(value: String): String {
      val out = StringBuilder(value.length + 2)
      out.append('"')
      for (char in value) {
        val code = char.code
        when {
          char == '"' -> out.append("\\\"")
          char == '\\' -> out.append("\\\\")
          char == '/' -> out.append("\\/")
          char == '\n' -> out.append("\\n")
          char == '\r' -> out.append("\\r")
          char == '\t' -> out.append("\\t")
          code == 0x08 -> out.append("\\b")
          code == 0x0C -> out.append("\\f")
          code < 0x20 -> out.append("\\u00").append(hexNibble(code shr 4)).append(hexNibble(code and 0x0F))
          else -> out.append(char)
        }
      }
      out.append('"')
      return out.toString()
    }

    /** The literal a peer put in `sentAt`, read the way Swift's `UInt64` JSON decoding reads it. */
    internal fun unsignedInteger(literal: String): Long? {
      if (!JSON_NUMBER_GRAMMAR.matches(literal)) return null
      val value = runCatching { BigDecimal(literal).toBigIntegerExact() }.getOrNull() ?: return null
      if (value.signum() < 0 || value.bitLength() > 64) return null
      return value.toLong()
    }

    internal fun signedInt(literal: String): Int? {
      if (!JSON_NUMBER_GRAMMAR.matches(literal)) return null
      val value = runCatching { BigDecimal(literal).toBigIntegerExact() }.getOrNull() ?: return null
      if (value.bitLength() > 31) return null
      return value.toInt()
    }

    private const val HEX = "0123456789abcdef"

    private fun hexNibble(value: Int): Char = HEX[value and 0x0F]
  }
}

/** What a JSON member value can be. */
internal sealed class JsonValue {
  class Str(val text: String) : JsonValue()
  class Num(val literal: String) : JsonValue()
  class Bool(val value: Boolean) : JsonValue()
  class Obj(val fields: Map<String, JsonValue>) : JsonValue()
  class Arr(val items: List<JsonValue>) : JsonValue()
  object Null : JsonValue()
}

/**
 * The smallest reader that reproduces iOS' `JSONDecoder` for this document. Duplicate keys keep the
 * first occurrence, as iOS does; the bridge carrier decoder turns on [rejectDuplicateKeys] because the
 * `PPXBRG1:` contract requires strict duplicate rejection.
 */
internal class JsonFlatReader(
  private val text: String,
  private val rejectDuplicateKeys: Boolean = false,
) {
  private var pos = 0

  fun readObject(): Map<String, JsonValue>? {
    skipWhitespace()
    if (pos < text.length && text[pos] == '\uFEFF') pos += 1
    skipWhitespace()
    if (!consume('{')) return null
    val members = readMembers()
    if (!restIsBlank()) return null
    return members
  }

  private fun readMembers(): Map<String, JsonValue>? {
    val members = LinkedHashMap<String, JsonValue>()
    skipWhitespace()
    if (consume('}')) return members
    while (true) {
      skipWhitespace()
      val key = readString() ?: return null
      skipWhitespace()
      if (!consume(':')) return null
      skipWhitespace()
      val value = readValue() ?: return null
      if (members.containsKey(key)) {
        if (rejectDuplicateKeys) return null
      } else {
        members[key] = value
      }
      skipWhitespace()
      if (consume(',')) continue
      if (consume('}')) return members
      return null
    }
  }

  private fun readValue(): JsonValue? {
    if (pos >= text.length) return null
    return when (text[pos]) {
      '"' -> readString()?.let { JsonValue.Str(it) }
      '{' -> {
        pos += 1
        val fields = readMembers() ?: return null
        JsonValue.Obj(fields)
      }
      '[' -> readArray()
      else -> readLiteral()
    }
  }

  private fun readArray(): JsonValue? {
    pos += 1
    val items = ArrayList<JsonValue>()
    skipWhitespace()
    if (consume(']')) return JsonValue.Arr(items)
    while (true) {
      skipWhitespace()
      val item = readValue() ?: return null
      items.add(item)
      skipWhitespace()
      if (consume(',')) continue
      if (consume(']')) return JsonValue.Arr(items)
      return null
    }
  }

  private fun readLiteral(): JsonValue? {
    if (text.startsWith("true", pos)) {
      pos += 4
      return JsonValue.Bool(true)
    }
    if (text.startsWith("false", pos)) {
      pos += 5
      return JsonValue.Bool(false)
    }
    if (text.startsWith("null", pos)) {
      pos += 4
      return JsonValue.Null
    }
    return readNumber()
  }

  private fun readNumber(): JsonValue? {
    val start = pos
    while (pos < text.length && text[pos] in NUMBER_CHARS) pos += 1
    if (pos == start) return null
    val literal = text.substring(start, pos)
    return if (JSON_NUMBER_GRAMMAR.matches(literal)) JsonValue.Num(literal) else null
  }

  /** A string member, quoted, with Swift's escapes and Swift's refusal of a raw control character. */
  private fun readString(): String? {
    if (!consume('"')) return null
    val out = StringBuilder()
    while (pos < text.length) {
      val char = text[pos]
      when {
        char == '"' -> {
          pos += 1
          return out.toString()
        }
        char == '\\' -> {
          pos += 1
          if (pos >= text.length) return null
          val escape = text[pos]
          pos += 1
          when (escape) {
            '"' -> out.append('"')
            '\\' -> out.append('\\')
            '/' -> out.append('/')
            'b' -> out.append('\b')
            'f' -> out.append(FF)
            'n' -> out.append('\n')
            'r' -> out.append('\r')
            't' -> out.append('\t')
            'u' -> {
              if (pos + 4 > text.length) return null
              val digits = text.substring(pos, pos + 4)
              val code = digits.toIntOrNull(radix = 16) ?: return null
              if (digits.any { it !in HEX_DIGITS }) return null
              pos += 4
              out.append(code.toChar())
            }
            else -> return null
          }
        }
        else -> {
          if (char.code < 0x20) return null
          out.append(char)
          pos += 1
        }
      }
    }
    return null
  }

  private fun consume(char: Char): Boolean {
    if (pos >= text.length || text[pos] != char) return false
    pos += 1
    return true
  }

  private fun skipWhitespace() {
    while (pos < text.length && text[pos] in JSON_WHITESPACE) pos += 1
  }

  /** Nothing but whitespace may follow the closing brace. */
  private fun restIsBlank(): Boolean {
    skipWhitespace()
    return pos == text.length
  }

  private companion object {
    val FF = 12.toChar()
    const val JSON_WHITESPACE = " \t\n\r"
    const val NUMBER_CHARS = "-+.eE0123456789"
    const val HEX_DIGITS = "0123456789abcdefABCDEF"
  }
}

/** JSON's own number grammar. */
internal val JSON_NUMBER_GRAMMAR = Regex("-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?")
