package chat.popopx.common.location

import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * The payload of one location message, ported from
 * `apps/ios/Shared/Features/ChatInfo/PopopxLocation.swift`. That file is the only contract of the feature
 * on iOS and this one keeps the same shape: the wire is two lines of text, and what is sent is both:
 *
 * ```text
 * 📍 [Location] Shenzhen North Railway Station (22.543096, 114.057865)
 * popopx://loc?lat=22.543096&lon=114.057865&name=%E6%B7%B1%E5%9C%B3%E5%8C%97%E7%AB%99
 * ```
 *
 * The first line is for people: a receiver that is not POPOPX (or a card that has not rendered yet)
 * still sees one readable line rather than a bare scheme.
 *
 * Three constraints are load-bearing and were measured against Foundation, not assumed:
 *
 * 1. `popopx:/` / `popopx://` are the prefixes of one-time invite links, so `popopx://loc?...` must stay
 *    forever mutually exclusive with them — the host accepts only `loc`, both coordinates must be finite
 *    and in range, and if any single condition fails the whole string is rejected (falls back to plain text).
 * 2. Encoding keeps only ASCII alphanumerics and escapes everything else byte by byte. Measured on
 *    `"深圳 北&a=b#c\n".addingPercentEncoding(withAllowedCharacters: .alphanumerics)`:
 *    `%E6%B7%B1%E5%9C%B3%20%E5%8C%97%26a%3Db%23c%0A` — spaces, `&`, `#` and newlines can therefore never
 *    appear inside a field value, which is what makes the parsing side safe to split tokens on whitespace,
 *    fields on `&`, and key/value on the first `=`.
 * 3. Parsing splits the raw query, never the decoded one: `name=a%26b` decoded first becomes `name=a&b` and
 *    splitting on `&` then cuts the place name down to `a`. The key whitelist compares the raw encoded bytes,
 *    so a bypass spelling like `na%6De` never lands inside it either.
 *
 * The unanchored match (whitespace tokens tried from the **last** backwards) is deliberate: the producer
 * appends the machine line after the readable line, and taking the first hit would let a place name that
 * literally reads like a payload walk the card away from the coordinates it prints. A strict tokenizer is
 * the wrong trade here — once punctuation is added around the payload, a strict parse silently degrades the
 * card into one line of plain text, which is far harder to trace than recognising too much.
 */
class PopopxLocationPayload(
  val latitude: Double,
  val longitude: Double,
  name: String? = null,
  address: String? = null,
) {
  /** Place name; whitespace-only counts as nil, and runs of internal whitespace collapse to one space. */
  val name: String? = popopxLocationTrimmedOrNil(name)

  /** Detailed address, for display only — it plays no part in any decision. */
  val address: String? = popopxLocationTrimmedOrNil(address)

  /**
   * Decimal degrees with 6 fractional digits (about 0.11 m, finer than consumer GPS) and a dot decimal
   * separator in every locale — `Locale.US` is what keeps `lat=` wire bytes ASCII on an Arabic phone.
   * Latitude first, longitude second, the same order as CoreLocation.
   */
  val coordinateString: String
    get() = "(${degree(latitude)}, ${degree(longitude)})"

  /** When there is no place name the coordinates stand in, so the card always has a first line. */
  val displayName: String
    get() = name ?: coordinateString

  /** The stable form used as the snapshot cache key (the card dedupes bitmaps by it). */
  val coordinateKey: String
    get() = "${degree(latitude)},${degree(longitude)}"

  /** The machine-read line: `popopx://loc?lat=...&lon=...&name=...&addr=...`. */
  val wireString: String
    get() {
      val query = StringBuilder("lat=").append(degree(latitude)).append("&lon=").append(degree(longitude))
      val n = name
      if (n != null) query.append("&name=").append(popopxLocationEncoded(n))
      val a = address
      if (a != null) query.append("&addr=").append(popopxLocationEncoded(a))
      return "popopx://loc?$query"
    }

  /** The text actually sent out: the readable degrade line + newline + the machine line. */
  val messageContent: String
    get() = degradeLine + "\n" + wireString

  /** That degrade line on its own; exactly one line, because `name` / `address` are whitespace-collapsed. */
  val degradeLine: String
    get() = "📍 " + generalGetString(MR.strings.location_degrade_tag) + " " + displayName + " " + coordinateString

  override fun equals(other: Any?): Boolean =
    other is PopopxLocationPayload && latitude == other.latitude && longitude == other.longitude &&
      name == other.name && address == other.address

  override fun hashCode(): Int {
    var result = latitude.hashCode()
    result = 31 * result + longitude.hashCode()
    result = 31 * result + (name?.hashCode() ?: 0)
    result = 31 * result + (address?.hashCode() ?: 0)
    return result
  }

  companion object {
    private val FIELD_NAMES = setOf("lat", "lon", "name", "addr")

    // `\.isWhitespace` in Swift covers the Unicode space separators; Java's `\s` alone stops at ASCII,
    // and a place name arriving with U+3000 must collapse the same way on both ends.
    private val WHITESPACE = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")

    /**
     * Read one `popopx://loc` payload out of arbitrary text; nil means "this is not a location message"
     * and the caller falls back to the original plain-text rendering.
     */
    fun parse(from: String): PopopxLocationPayload? {
      for (token in from.split(WHITESPACE).asReversed()) {
        if (token.isEmpty()) continue
        parseToken(token)?.let { return it }
      }
      return null
    }

    private fun parseToken(token: String): PopopxLocationPayload? {
      val uri = try {
        URI(token)
      } catch (e: Exception) {
        return null
      }
      // Exact comparison, not lowercase: measured with Foundation, `URLComponents` hands back the scheme
      // and host exactly as written (`POPOPX`/`LOC`), and the iOS guard compares them exactly.
      if (uri.scheme != "popopx" || uri.host != "loc") return null
      val query = uri.rawQuery ?: return null
      val fields = HashMap<String, String>()
      for (pair in query.split('&')) {
        val separator = pair.indexOf('=')
        if (separator < 0) continue
        val key = pair.substring(0, separator)
        if (key !in FIELD_NAMES) continue
        // A syntactically legal escape sequence that is not valid UTF-8 (`%C0%80`, `%FF`) kills the whole
        // token here: no half field is let in and there is no fallback to the original string.
        val value = percentDecode(pair.substring(separator + 1)) ?: return null
        fields[key] = value
      }
      val rawLat = fields["lat"] ?: return null
      val rawLon = fields["lon"] ?: return null
      val latitude = strictDouble(rawLat) ?: return null
      val longitude = strictDouble(rawLon) ?: return null
      // `toDouble()` also accepts `inF`, `0x1p3` and `1d`; Swift's `Double(_:)` does not, so the grammar
      // gate above keeps the accepted spellings on the same side. Finiteness is still tested separately:
      // `1e9` parses fine and is two steps away from being a coordinate.
      if (!latitude.isFinite() || !longitude.isFinite()) return null
      if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
      return PopopxLocationPayload(latitude, longitude, fields["name"], fields["addr"])
    }

    /** Swift `Double(String)` grammar minus the words (`inf`/`nan` fail finiteness anyway). */
    private fun strictDouble(raw: String): Double? {
      if (raw.isEmpty()) return null
      if (raw.any { it !in "0123456789+-.eE" }) return null
      return raw.toDoubleOrNull()
    }

    private fun percentDecode(text: String): String? {
      if (!text.contains('%')) return text
      val raw = text.encodeToByteArray()
      val out = ByteArray(raw.size)
      var size = 0
      var index = 0
      while (index < raw.size) {
        val byte = raw[index].toInt() and 0xff
        if (byte == '%'.code) {
          if (index + 2 >= raw.size) return null
          val high = Character.digit(raw[index + 1].toInt().toChar(), 16)
          val low = Character.digit(raw[index + 2].toInt().toChar(), 16)
          if (high < 0 || low < 0) return null
          out[size++] = ((high shl 4) or low).toByte()
          index += 3
        } else {
          out[size++] = raw[index]
          index += 1
        }
      }
      return try {
        Charsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(out, 0, size))
          .toString()
      } catch (e: CharacterCodingException) {
        null
      }
    }

    private const val HEX = "0123456789ABCDEF"

    /** Field encoding: only ASCII alphanumerics survive; every UTF-8 byte of anything else is escaped. */
    private fun popopxLocationEncoded(text: String): String {
      val out = StringBuilder(text.length)
      for (byte in text.encodeToByteArray()) {
        val value = byte.toInt() and 0xff
        val ch = value.toChar()
        if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9') {
          out.append(ch)
        } else {
          out.append('%').append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
      }
      return out.toString()
    }

    /**
     * A whitespace-only string counts as nil — a place name made only of spaces is worse than none, since
     * the UI shows it as a blank line. Runs of internal whitespace collapse to one space, so a `CLPlacemark`
     * postal address carrying newlines can never stretch the degrade line into three lines.
     */
    private fun popopxLocationTrimmedOrNil(text: String?): String? {
      if (text == null) return null
      val collapsed = text.split(WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ")
      return collapsed.ifEmpty { null }
    }

    /** `%.6f` with `Locale.US`: the Arabic-Indic digit forms never reach the wire. */
    private fun degree(value: Double): String = String.format(Locale.US, "%.6f", value)
  }
}
