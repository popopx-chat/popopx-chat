package chat.popopx.app.security

import chat.popopx.common.eco.PopopxEcoLink
import chat.popopx.common.linking.PopopxLinkOffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// The two entries that parse attacker-controlled text on a `popopx://` route: the Mac pairing offer
// (PopopxLinkOffer.parse, reached from the QR scanner, the VIEW deep link and paste) and the eco link
// (PopopxEcoLink.parse, reached from the same routes). Hostile input must come back as null, never as
// a throw — a crash here happens before any screen is drawn, i.e. it is the app dying on a scanned QR.

class PopopxUriIntakeTest {
  private val token = "A".repeat(32) // unpadded base64url, decodes to 24 bytes

  private fun offer(query: String) = "popopx://link-device?$query"

  private val validOfferQuery =
    "v=1&token=$token&lan=192.168.1.5&port=47820&exp=4102444800000"

  // Positive controls: the refusals below only mean something while these same entries still accept
  // the real shapes.

  @Test
  fun theRealShapesStillParse() {
    val parsed = assertNotNull(PopopxLinkOffer.parse(offer(validOfferQuery)))
    assertEquals("192.168.1.5", parsed.lanAddress)
    assertEquals(47820, parsed.port)

    val eco = assertNotNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c&ref=a-1"))
    assertEquals("smp://h/c", eco.serviceURI)
  }

  @Test
  fun truncatedOrMalformedPercentEscapesAreRefusedNotCrashed() {
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c%&ref=a-1"))
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c&ref=a%zz"))
    // A bare trailing escape is illegal URI syntax, so java.net.URI refuses the whole offer before
    // any field is decoded — no offer (and no name) ever reaches the card.
    assertNull(PopopxLinkOffer.parse(offer("$validOfferQuery&name=abc%")))
  }

  @Test
  fun hostileFieldValuesAreRefused() {
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c&uri=smp://other&ref=a-1"))
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c&ref=a-1&ref=a-2"))
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c\"\$(x)&ref=a-1"))
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c&ref=a-1 b"))
    assertNull(PopopxLinkOffer.parse(offer(validOfferQuery.replace("lan=192.168.1.5", "lan=1.2.3.4%00"))))
    assertNull(PopopxLinkOffer.parse(offer(validOfferQuery.replace("lan=192.168.1.5", "lan=192.168.1.5.6"))))
  }

  @Test
  fun veryLongInputsAreRefused() {
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/" + "a".repeat(4096) + "&ref=a-1"))
    // The offer keeps parsing past an oversized name but only ever shows the capped remainder.
    val parsed = assertNotNull(PopopxLinkOffer.parse(offer("$validOfferQuery&name=" + "x".repeat(4096))))
    assertEquals(60, parsed.macName?.length)
  }

  @Test
  fun controlCharactersAndNulsAreRefused() {
    assertNull(PopopxLinkOffer.parse("\u0000popopx://link-device?$validOfferQuery"))
    assertNull(PopopxLinkOffer.parse(offer(validOfferQuery + "&did=ab\u0000cd")))
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c\u0000&ref=a-1"))
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c&ref=a\nb"))
  }

  @Test
  fun hostSpoofsAndSiblingSchemesAreRefused() {
    assertNull(PopopxLinkOffer.parse(offer(validOfferQuery).replace("link-device", "link-deviceevil")))
    assertNull(PopopxLinkOffer.parse("popopx://link-device@evil.example/?$validOfferQuery"))
    assertNull(PopopxLinkOffer.parse("POPOPX://link-device?$validOfferQuery"))
    assertNull(PopopxLinkOffer.parse("https://popopx.chat/link-device?$validOfferQuery"))
    assertNull(PopopxEcoLink.parse("popopx://serviceX?uri=smp://h/c&ref=a-1"))
    assertNull(PopopxEcoLink.parse("popopx://service"))
    assertNull(PopopxEcoLink.parse("popopx://service?uri=smp://h/c"))
  }
}
