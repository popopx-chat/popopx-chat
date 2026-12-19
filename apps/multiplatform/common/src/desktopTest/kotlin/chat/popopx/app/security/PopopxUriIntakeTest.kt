package chat.popopx.app.security

import chat.popopx.common.eco.PopopxEcoLink
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.linking.PopopxLinkOffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// The three entries that parse attacker-controlled text on a `popopx://` route: the Mac pairing offer
// (PopopxLinkOffer.parse), the PECS device pairing code (PopopxDevicePairOffer.parse) and the eco link
// (PopopxEcoLink.parse) — all reached from the QR scanner, the VIEW deep link and paste. Hostile input
// must come back as null, never as a throw — a crash here happens before any screen is drawn, i.e. it
// is the app dying on a scanned QR. The codes must also stay classified apart: a device-pair code may
// never be swallowed by the link-device card (or vice versa), because the two cards authorize very
// different things.

class PopopxUriIntakeTest {
  private val token = "A".repeat(32) // unpadded base64url, decodes to 24 bytes

  private fun offer(query: String) = "popopx://link-device?$query"

  private val validOfferQuery =
    "v=1&token=$token&lan=192.168.1.5&port=47820&exp=4102444800000"

  // The pinned 32-byte ed25519 device key from the PECS fixtures, and an 8-byte hex nonce.
  private val devicePk = "Kay64UG8yvCyLhqU000LxzYeUm0L_hLIl5S8kyKWbdc"
  private val validPairQuery =
    "v=1&id=POPX-A1B2-C3D4&pk=$devicePk&n=0011223344556677" +
      "&scopes=gpio.control,sensor.read&caps=wifi&name=Green%20Node%201&chip=ESP32-S3" +
      "&lan=192.168.1.9&port=47820&exp=4102444800000"

  private fun pair(query: String, host: String = "device-pair") = "popopx://$host?$query"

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
  fun theDevicePairCodeReachesTheSigningSheetAndStaysClassifiedApart() {
    val parsed = assertNotNull(PopopxDevicePairOffer.parse(pair(validPairQuery)))
    assertEquals("POPX-A1B2-C3D4", parsed.deviceId)
    assertEquals(listOf("sensor.read", "gpio.control"), parsed.scopes)
    assertEquals(listOf("wifi"), parsed.transports)
    assertEquals("Green Node 1", parsed.displayName)
    assertEquals("192.168.1.9:47820", parsed.endpoint)
    // The docs' shorter host spelling is the same code.
    assertEquals(
      "POPX-A1B2-C3D4",
      assertNotNull(PopopxDevicePairOffer.parse(pair(validPairQuery, "pair"))).deviceId,
    )
    // The two authorization cards must not steal each other's codes: a PECS pairing code never
    // reaches the Mac link-device card, and a link-device offer never reaches the signing sheet.
    assertNull(PopopxLinkOffer.parse(pair(validPairQuery)))
    assertNull(PopopxEcoLink.parse(pair(validPairQuery)))
    assertNull(PopopxDevicePairOffer.parse(offer(validOfferQuery)))
  }

  @Test
  fun hostileDevicePairCodesAreRefusedNotCrashed() {
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery).replace("popopx://device-pair", "POPOPX://device-pair")))
    assertNull(PopopxDevicePairOffer.parse("https://popopx.chat/device-pair?$validPairQuery"))
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery).replace("device-pair", "device-pairevil")))
    assertNull(PopopxDevicePairOffer.parse("popopx://device-pair@evil.example/?$validPairQuery"))
    assertNull(PopopxDevicePairOffer.parse("\u0000" + pair(validPairQuery)))
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery + "&name=abc%")))
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery.replace("v=1", "v=2"))))
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery.replace("&n=0011223344556677", "&n=zz"))))
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery.replace("&lan=192.168.1.9", ""))))
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery.replace("&port=47820", "&port=70000"))))
    assertNull(PopopxDevicePairOffer.parse(pair(validPairQuery.replace("&exp=4102444800000", "&exp=soon"))))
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
