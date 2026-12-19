package chat.popopx.common.business

// The strict JSON half of the business engine: a parser that keeps every number literal verbatim and a
// writer that reproduces Python's `json.dumps(sort_keys=True, separators=(",", ":"), ensure_ascii=False)`
// byte for byte — the gateway signs over exactly that form (`commerce.ed25519.canonical_json`).
//
// Byte equality is the whole point: a card is verified by re-serialising the body minus `signature` and
// handing the bytes to Ed25519. Any drift — key order, escaping, `1.0` vs `1` — turns a genuine card into
// a forgery. Two facts pinned against the Python implementation (PopopxBusinessJsonTest holds the vectors):
// keys sort by Unicode CODE POINT (not UTF-16 unit, which differs once supplementary characters appear),
// and a float keeps its literal spelling (`1e+20`, `1.5e-07`), so the parser stores numbers as text.

sealed class PopopxJsonValue {
  data class Obj(val members: List<Pair<String, PopopxJsonValue>>) : PopopxJsonValue() {
    fun find(name: String): PopopxJsonValue? = members.firstOrNull { it.first == name }?.second
  }

  data class Arr(val items: List<PopopxJsonValue>) : PopopxJsonValue()

  data class Text(val value: String) : PopopxJsonValue()

  /** The raw literal exactly as it appeared on the wire: `100`, `-7`, `1.0`, `1.5e-07`, `1e+20`. */
  data class Number(val raw: String) : PopopxJsonValue()

  data class Flag(val value: Boolean) : PopopxJsonValue()

  object Null : PopopxJsonValue()
}

internal class PopopxJsonException(message: String) : Exception(message)

internal object PopopxBusinessJson {
  private const val MAX_DEPTH = 64

  fun parse(text: String, maximumCharacters: Int = PopopxBusinessLimits.MAXIMUM_CARD_CHARACTERS): PopopxJsonValue {
    if (text.isEmpty() || text.length > maximumCharacters) throw PopopxJsonException("length")
    val parser = Parser(text)
    parser.skipWhitespace()
    val value = parser.readValue(0)
    parser.skipWhitespace()
    if (!parser.atEnd) throw PopopxJsonException("trailing")
    return value
  }

  fun canonicalBytes(value: PopopxJsonValue): ByteArray {
    val out = StringBuilder()
    write(value, out)
    return out.toString().encodeToByteArray()
  }

  /** Canonical text for a subtree — lossless for this parser's own trees, which is all it is ever fed. */
  fun decodeText(value: PopopxJsonValue): String = canonicalBytes(value).decodeToString()

  // MARK: - text helpers over the tree

  fun textAt(value: PopopxJsonValue?): String? = (value as? PopopxJsonValue.Text)?.value

  fun longAt(value: PopopxJsonValue?): Long? {
    val raw = (value as? PopopxJsonValue.Number)?.raw ?: return null
    return raw.toLongOrNull()
  }

  fun doubleAt(value: PopopxJsonValue?): Double? {
    val raw = (value as? PopopxJsonValue.Number)?.raw ?: return null
    return raw.toDoubleOrNull()
  }

  fun boolAt(value: PopopxJsonValue?): Boolean? = (value as? PopopxJsonValue.Flag)?.value

  fun objAt(value: PopopxJsonValue?): PopopxJsonValue.Obj? = value as? PopopxJsonValue.Obj

  fun arrAt(value: PopopxJsonValue?): PopopxJsonValue.Arr? = value as? PopopxJsonValue.Arr

  // MARK: - writer

  private fun write(value: PopopxJsonValue, out: StringBuilder) {
    when (value) {
      is PopopxJsonValue.Obj -> {
        val sorted = value.members.sortedWith { a, b -> compareCodePoints(a.first, b.first) }
        out.append('{')
        sorted.forEachIndexed { index, (name, child) ->
          if (index > 0) out.append(',')
          appendString(name, out)
          out.append(':')
          write(child, out)
        }
        out.append('}')
      }
      is PopopxJsonValue.Arr -> {
        out.append('[')
        value.items.forEachIndexed { index, child ->
          if (index > 0) out.append(',')
          write(child, out)
        }
        out.append(']')
      }
      is PopopxJsonValue.Text -> appendString(value.value, out)
      is PopopxJsonValue.Number -> out.append(value.raw)
      is PopopxJsonValue.Flag -> out.append(if (value.value) "true" else "false")
      PopopxJsonValue.Null -> out.append("null")
    }
  }

  // Python json.dumps escapes quote, backslash, the five short forms, and every remaining code unit
  // below 0x20 as lower-case \u00xx; DEL (0x7f), U+2028 and non-ASCII pass through raw as UTF-8.
  private fun appendString(text: String, out: StringBuilder) {
    out.append('"')
    for (ch in text) {
      when (ch) {
        '"' -> out.append("\\\"")
        '\\' -> out.append("\\\\")
        '\b' -> out.append("\\b")
        '\u000C' -> out.append("\\f")
        '\n' -> out.append("\\n")
        '\r' -> out.append("\\r")
        '\t' -> out.append("\\t")
        else -> if (ch.code < 0x20) {
          out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
        } else {
          out.append(ch)
        }
      }
    }
    out.append('"')
  }

  private fun compareCodePoints(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
      val ca = codePointAt(a, i)
      val cb = codePointAt(b, j)
      if (ca != cb) return ca.compareTo(cb)
      i += if (ca > 0xFFFF) 2 else 1
      j += if (cb > 0xFFFF) 2 else 1
    }
    return (a.length - i) - (b.length - j)
  }

  private fun codePointAt(text: String, index: Int): Int {
    val unit = text[index]
    if (unit.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
      return 0x10000 + ((unit.code - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
    }
    return unit.code
  }

  private class Parser(private val text: String) {
    var pos = 0
      private set
    val atEnd get() = pos >= text.length

    fun skipWhitespace() {
      while (!atEnd) {
        when (text[pos]) {
          ' ', '\t', '\n', '\r' -> pos++
          else -> return
        }
      }
    }

    fun readValue(depth: Int): PopopxJsonValue {
      if (depth > MAX_DEPTH) throw PopopxJsonException("depth")
      if (atEnd) throw PopopxJsonException("end")
      return when (val ch = text[pos]) {
        '{' -> readObject(depth)
        '[' -> readArray(depth)
        '"' -> PopopxJsonValue.Text(readString())
        't' -> readLiteral("true", PopopxJsonValue.Flag(true))
        'f' -> readLiteral("false", PopopxJsonValue.Flag(false))
        'n' -> readLiteral("null", PopopxJsonValue.Null)
        else -> if (ch == '-' || ch in '0'..'9') readNumber() else throw PopopxJsonException("value")
      }
    }

    private fun readLiteral(literal: String, value: PopopxJsonValue): PopopxJsonValue {
      if (pos + literal.length > text.length) throw PopopxJsonException("literal")
      if (text.regionMatches(pos, literal, 0, literal.length).not()) throw PopopxJsonException("literal")
      pos += literal.length
      return value
    }

    private fun readObject(depth: Int): PopopxJsonValue.Obj {
      pos++ // {
      skipWhitespace()
      val members = ArrayList<Pair<String, PopopxJsonValue>>()
      if (!atEnd && text[pos] == '}') {
        pos++
        return PopopxJsonValue.Obj(members)
      }
      while (true) {
        skipWhitespace()
        if (atEnd || text[pos] != '"') throw PopopxJsonException("key")
        val name = readString()
        // A duplicate key would verify under "last one wins" and silently disagree with every other
        // reader; a signed body can never legitimately contain one, so the card is refused whole.
        if (members.any { it.first == name }) throw PopopxJsonException("duplicate key")
        skipWhitespace()
        expect(':')
        skipWhitespace()
        members.add(name to readValue(depth + 1))
        skipWhitespace()
        if (atEnd) throw PopopxJsonException("end")
        when (text[pos]) {
          ',' -> pos++
          '}' -> {
            pos++
            return PopopxJsonValue.Obj(members)
          }
          else -> throw PopopxJsonException("object")
        }
      }
    }

    private fun readArray(depth: Int): PopopxJsonValue.Arr {
      pos++ // [
      skipWhitespace()
      val items = ArrayList<PopopxJsonValue>()
      if (!atEnd && text[pos] == ']') {
        pos++
        return PopopxJsonValue.Arr(items)
      }
      while (true) {
        skipWhitespace()
        items.add(readValue(depth + 1))
        skipWhitespace()
        if (atEnd) throw PopopxJsonException("end")
        when (text[pos]) {
          ',' -> pos++
          ']' -> {
            pos++
            return PopopxJsonValue.Arr(items)
          }
          else -> throw PopopxJsonException("array")
        }
      }
    }

    private fun readString(): String {
      pos++ // "
      val out = StringBuilder()
      while (true) {
        if (atEnd) throw PopopxJsonException("unterminated")
        val ch = text[pos++]
        when {
          ch == '"' -> return out.toString()
          ch == '\\' -> {
            if (atEnd) throw PopopxJsonException("escape")
            when (text[pos++]) {
              '"' -> out.append('"')
              '\\' -> out.append('\\')
              '/' -> out.append('/')
              'b' -> out.append('\b')
              'f' -> out.append('\u000C')
              'n' -> out.append('\n')
              'r' -> out.append('\r')
              't' -> out.append('\t')
              'u' -> {
                val unit = readHex4()
                when {
                  unit in 0xD800..0xDBFF -> {
                    if (pos + 1 >= text.length || text[pos] != '\\' || text[pos + 1] != 'u') {
                      throw PopopxJsonException("lone high surrogate")
                    }
                    pos += 2
                    val low = readHex4()
                    if (low !in 0xDC00..0xDFFF) throw PopopxJsonException("bad surrogate pair")
                    out.append(unit.toChar()).append(low.toChar())
                  }
                  unit in 0xDC00..0xDFFF -> throw PopopxJsonException("lone low surrogate")
                  else -> out.append(unit.toChar())
                }
              }
              else -> throw PopopxJsonException("escape")
            }
          }
          ch.code < 0x20 -> throw PopopxJsonException("raw control")
          else -> out.append(ch)
        }
      }
    }

    private fun readHex4(): Int {
      if (pos + 4 > text.length) throw PopopxJsonException("hex")
      var value = 0
      repeat(4) {
        val digit = Character.digit(text[pos], 16)
        if (digit < 0) throw PopopxJsonException("hex")
        value = (value shl 4) or digit
        pos++
      }
      return value
    }

    private fun readNumber(): PopopxJsonValue.Number {
      val start = pos
      if (text[pos] == '-') pos++
      if (atEnd) throw PopopxJsonException("number")
      when {
        text[pos] == '0' -> pos++
        text[pos] in '1'..'9' -> {
          pos++
          while (!atEnd && text[pos] in '0'..'9') pos++
        }
        else -> throw PopopxJsonException("number")
      }
      if (!atEnd && text[pos] == '.') {
        pos++
        if (atEnd || text[pos] !in '0'..'9') throw PopopxJsonException("number")
        while (!atEnd && text[pos] in '0'..'9') pos++
      }
      if (!atEnd && (text[pos] == 'e' || text[pos] == 'E')) {
        pos++
        if (!atEnd && (text[pos] == '+' || text[pos] == '-')) pos++
        if (atEnd || text[pos] !in '0'..'9') throw PopopxJsonException("number")
        while (!atEnd && text[pos] in '0'..'9') pos++
      }
      return PopopxJsonValue.Number(text.substring(start, pos))
    }

    private fun expect(ch: Char) {
      if (atEnd || text[pos] != ch) throw PopopxJsonException("expected $ch")
      pos++
    }
  }
}
