package com.popopxchat.popopx

import chat.popopx.common.secure.PopopxReadingLines
import chat.popopx.common.secure.PopopxSecurePayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxSecurePayloadTest {

  @Test
  fun makeAndOpenRoundTrip() {
    val payload = assertNotNull(PopopxSecurePayload.make("hello top secret", 60))
    assertEquals(60, payload.ttlSeconds)
    assertEquals("hello top secret", payload.openText())
    assertTrue(payload.sealed.size >= PopopxSecurePayload.MINIMUM_SEALED_BYTES)
  }

  @Test
  fun wireStringParsesBackToTheSameBox() {
    val payload = assertNotNull(PopopxSecurePayload.make("wire round trip", 90))
    val parsed = assertNotNull(PopopxSecurePayload.parse(payload.wireString))
    assertEquals(payload, parsed)
    assertEquals("wire round trip", parsed.openText())
  }

  @Test
  fun parseTakesTheLastValidToken() {
    val payload = assertNotNull(PopopxSecurePayload.make("later line wins", 60))
    val composed = "🔒 human line with words\n" + payload.wireString
    assertEquals(payload, PopopxSecurePayload.parse(composed))

    val broken = "popopx://sec?ttl=60&data=AAAA&k=AAAA"
    assertEquals(payload, PopopxSecurePayload.parse("$broken ${payload.wireString}"))
  }

  @Test
  fun tamperedCiphertextCannotOpen() {
    val payload = assertNotNull(PopopxSecurePayload.make("tamper me", 60))
    val flipped = payload.sealed.copyOf()
    flipped[flipped.size - 1] = (flipped[flipped.size - 1].toInt() xor 0x01).toByte()
    val tampered = PopopxSecurePayload(payload.ttlSeconds, flipped, payload.key)
    assertNull(tampered.openText())
  }

  @Test
  fun wrongKeyCannotOpen() {
    val a = assertNotNull(PopopxSecurePayload.make("first", 60))
    val b = assertNotNull(PopopxSecurePayload.make("second", 60))
    assertNull(PopopxSecurePayload(b.ttlSeconds, a.sealed, b.key).openText())
  }

  @Test
  fun ttlIsClampedAtMintTime() {
    assertEquals(PopopxSecurePayload.MINIMUM_TTL_SECONDS, assertNotNull(PopopxSecurePayload.make("x", 1)).ttlSeconds)
    assertEquals(PopopxSecurePayload.MAXIMUM_TTL_SECONDS, assertNotNull(PopopxSecurePayload.make("x", 99_999)).ttlSeconds)
  }

  @Test
  fun mintRejectsEmptyAndOversizedPlaintext() {
    assertNull(PopopxSecurePayload.make("", 60))
    assertNull(PopopxSecurePayload.make("a".repeat(PopopxSecurePayload.MAXIMUM_PLAIN_BYTES + 1), 60))
  }

  @Test
  fun parseRejectsEveryHostileTokenShape() {
    val payload = assertNotNull(PopopxSecurePayload.make("canonical", 60))
    val data = payload.wireString.substringAfter("data=").substringBefore("&k=")
    val key = payload.wireString.substringAfter("&k=")

    // Wrong scheme or host: a location/invite line must never be read as a secure payload.
    assertNull(PopopxSecurePayload.parse("popopx://loc?ttl=60&data=$data&k=$key"))
    assertNull(PopopxSecurePayload.parse("https://sec?ttl=60&data=$data&k=$key"))
    // ttl spellings "+60" and "abc" decode or mean something else; a 5-digit ttl and out-of-range values are refused.
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=%2B60&data=$data&k=$key"))
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=abc&data=$data&k=$key"))
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=00060&data=$data&k=$key"))
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=4&data=$data&k=$key"))
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=3601&data=$data&k=$key"))
    // One character outside the base64url alphabet poisons the value.
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=60&data=${data.dropLast(1)}!&k=$key"))
    // A short sealed box and a key of the wrong size are structural failures.
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=60&data=AAAA&k=$key"))
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=60&data=$data&k=AAAA"))
    // A malformed percent escape is refused, not decoded leniently.
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=60&data=%ZZ$data&k=$key"))
    // Missing fields.
    assertNull(PopopxSecurePayload.parse("popopx://sec?ttl=60&data=$data"))
  }

  @Test
  fun percentEncodedValuesDecode() {
    val payload = assertNotNull(PopopxSecurePayload.make("percent", 60))
    val encoded = payload.wireString.replace("data=", "data=%")
      .replaceFirst("?ttl", "?ttl")
    // `data=%` alone would be invalid; build a genuinely percent-encoded form by encoding one dash as %2D is not
    // possible (base64url has no dashes here), so encode the whole data value byte by byte.
    val data = payload.wireString.substringAfter("data=").substringBefore("&k=")
    val key = payload.wireString.substringAfter("&k=")
    val percentData = data.map { c -> "%" + c.code.toString(16).uppercase().padStart(2, '0') }.joinToString("")
    val parsed = assertNotNull(PopopxSecurePayload.parse("popopx://sec?ttl=60&data=$percentData&k=$key"))
    assertEquals("percent", parsed.openText())
    assertNotNull(encoded) // silence the unused warning path without asserting on the broken form
  }

  @Test
  fun readingLinesAreLosslessAndRespectTheBudget() {
    val text = "First paragraph with several English words inside it.\n\nSecond paragraph 还有一个中文段落没有空格所以会被硬切开来显示。\r\nthird."
    val lines = PopopxReadingLines.lines(text)
    assertTrue(lines.isNotEmpty())
    assertEquals(withoutWhitespace(text), withoutWhitespace(lines.joinToString("")))
    assertTrue(lines.all { it.length <= PopopxReadingLines.CHARACTERS_PER_LINE })
    // CRLF is one boundary, not two: the empty paragraph after it must not contribute an empty line.
    assertTrue(lines.none { it.isEmpty() })
  }

  @Test
  fun readingLinesCutAtASpaceWhenOneFitsInTheSecondHalf() {
    val text = "abcdefghij klmnopqrst" // window 24: space at 10 falls before the floor (12), so hard cut
    val lines = PopopxReadingLines.lines(text)
    assertEquals(listOf("abcdefghij klmnopqrst"), lines)

    val long = "aaaaaaaaaa bbbbbbbbbb cccccccccc"
    val cut = PopopxReadingLines.lines(long)
    assertEquals("aaaaaaaaaa bbbbbbbbbb", cut[0])
    assertEquals("cccccccccc", cut[1])
  }
}

private fun withoutWhitespace(value: String): String = value.filter { !it.isWhitespace() }
