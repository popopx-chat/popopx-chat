package chat.popopx.app.linking

import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.linking.popopxLinkDatagram
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The phone side of the v1 link-device wire (`feat/macos-client` .../pairing/PopopxLinkDevice.kt is the
// producer contract). Everything below is the exact byte shape the Mac builds: URLEncoder query values,
// a 24-byte unpadded-base64url token, an IPv4 `lan` and a 5-minute `exp`.
private const val TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 24 zero bytes, unpadded base64url

private fun macOffer(
  token: String = TOKEN,
  name: String = "Mac Studio",
  lan: String = "192.168.1.7",
  port: String = "51234",
  exp: String = "9999999999999",
  v: String = "1",
  sync: String? = "51235",
): String {
  fun q(value: String) = URLEncoder.encode(value, "UTF-8")
  return "popopx://link-device?v=$v&device=${q("pubkey")}&did=${q("mac-1")}" +
    "&token=${q(token)}&name=${q(name)}&lan=${q(lan)}&port=$port" +
    (sync?.let { "&sync=$it" } ?: "") +
    "&iat=1000&exp=$exp&sig=${q("sig")}"
}

class PopopxLinkDeviceTest {
  @Test
  fun theMacOfferParsesToTheExactEndpoint() {
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer()))
    assertEquals(TOKEN, offer.token)
    assertEquals("192.168.1.7", offer.lanAddress)
    assertEquals(51234, offer.port)
    assertEquals("192.168.1.7:51234", offer.endpoint)
    assertEquals(9_999_999_999_999L, offer.expiresAtMs)
    assertEquals("Mac Studio", offer.macName)
    assertEquals("mac-1", offer.deviceId)
  }

  @Test
  fun theDatagramIsTheLineTheMacSplitsOnSpaces() {
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer()))
    val datagram = popopxLinkDatagram(offer, "Elliot's phone")
    // `PPX-LINK 1 <token> <phone-name-b64url>`; the name is UTF-8 base64url without padding.
    val parts = datagram.split(' ')
    assertEquals(4, parts.size)
    assertEquals("PPX-LINK", parts[0])
    assertEquals("1", parts[1])
    assertEquals(TOKEN, parts[2])
    assertEquals("Elliot's phone", String(java.util.Base64.getUrlDecoder().decode(parts[3])))
    assertTrue(!parts[3].contains('='))
  }

  @Test
  fun aBlankPhoneNameFallsBackWithoutBreakingTheLine() {
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer()))
    val parts = popopxLinkDatagram(offer, "   ").split(' ')
    assertEquals(4, parts.size)
    assertEquals("POPOPX Android", String(java.util.Base64.getUrlDecoder().decode(parts[3])))
  }

  @Test
  fun formEncodingDecodesPlusToSpaceInTheMacName() {
    // URLEncoder (the Mac) writes a space as `+`; the card must show "Mac Studio", not "Mac+Studio".
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer(name = "Mac Studio")))
    assertEquals("Mac Studio", offer.macName)
  }

  @Test
  fun expiryIsATimeComparisonNotAFlag() {
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer(exp = "2000")))
    assertTrue(!offer.isLive(2_000))
    assertTrue(offer.isLive(1_999))
  }

  @Test
  fun theSyncPortIsParsedAndStrictWhenPresent() {
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer()))
    assertEquals(51235, offer.syncPort)
    // A v1 offer without `sync` links without a sync port; the card simply omits the row.
    assertNull(PopopxLinkOffer.parse(macOffer(sync = null))?.syncPort)
    // Present but unusable must not silently fall back to the handshake port.
    assertNull(PopopxLinkOffer.parse(macOffer(sync = "0")))
    assertNull(PopopxLinkOffer.parse(macOffer(sync = "70000")))
    assertNull(PopopxLinkOffer.parse(macOffer(sync = "abc")))
  }

  @Test
  fun foreignOrMalformedStringsNeverParse() {
    assertNull(PopopxLinkOffer.parse("https://popopx.chat/link-device?v=1"))
    assertNull(PopopxLinkOffer.parse("popopx://link?v=1"))
    assertNull(PopopxLinkOffer.parse(macOffer(v = "2")))
    assertNull(PopopxLinkOffer.parse(macOffer(lan = "not-an-ip")))
    assertNull(PopopxLinkOffer.parse(macOffer(lan = "999.1.1.1")))
    assertNull(PopopxLinkOffer.parse(macOffer(port = "0")))
    assertNull(PopopxLinkOffer.parse(macOffer(port = "70000")))
    assertNull(PopopxLinkOffer.parse(macOffer(token = "")))
    assertNull(PopopxLinkOffer.parse(macOffer(token = "short")))
    assertNull(PopopxLinkOffer.parse(macOffer(exp = "0")))
  }

  @Test
  fun everyPrivateLanRangeParsesToTheExactEndpoint() {
    // The Mac's bestLanAddress() only ever emits site-local IPv4; each RFC1918 range must survive
    // parse byte-identical, because `lan:port` is the address the handshake datagram goes to.
    for (lan in listOf("10.0.0.23", "172.16.5.9", "172.31.255.1", "192.168.31.244")) {
      val offer = assertNotNull(PopopxLinkOffer.parse(macOffer(lan = lan)))
      assertEquals(lan, offer.lanAddress)
      assertEquals("$lan:51234", offer.endpoint)
    }
  }

  @Test
  fun theTokenFieldKeepsItsFullBase64UrlAlphabet() {
    // 32 chars covering both url-safe extras; the Mac's randomToken() can produce any mix.
    val token = "ab_-CDEFGHIJKLMNOPQRSTUVWXyz012345"
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer(token = token)))
    assertEquals(token, offer.token)
  }

  @Test
  fun aUtf8NameSurvivesFormDecodingIntact() {
    // URLEncoder on the Mac percent-encodes the UTF-8 bytes; the card must show the whole name.
    val offer = assertNotNull(PopopxLinkOffer.parse(macOffer(name = "Mac 宏观工作室")))
    assertEquals("Mac 宏观工作室", offer.macName)
  }

  @Test
  fun aBomOrZeroWidthPrefixDoesNotSwallowTheOffer() {
    // Scanners and clipboards can glue an invisible prefix onto the scanned text; it must not
    // turn a valid QR into "not a POPOPX link".
    val offer = assertNotNull(PopopxLinkOffer.parse("\uFEFF \u200B" + macOffer()))
    assertEquals("192.168.1.7", offer.lanAddress)
    assertEquals(51234, offer.port)
    assertEquals(TOKEN, offer.token)
  }

  @Test
  fun theCardLocksTheButtonOnTapAndClosesItselfOnlyAfterTheAck() {
    // Compose UI runs on-device, so the card's contract is pinned at its source: the submit lock
    // (button disabled while sending + a same-frame re-entry guard), the success receipt path
    // (toast + self-close only for Linked), and the failure path (error text, button restored).
    val src = sources("common/src/commonMain/kotlin/chat/popopx/common/views/linking/PopopxLinkDeviceCard.kt")
    assertTrue(
      "if (sending || outcome is PopopxAuthorizeResult.Linked) return@send" in src,
      "the same-frame re-entry guard is gone: a double tap could start two handshake bursts",
    )
    assertTrue(
      "enabled = live && !sending && outcome !is PopopxAuthorizeResult.Linked" in src,
      "the Authorize button must stay disabled while a submit is in flight",
    )
    assertTrue(
      "showToast(generalGetString(MR.strings.link_device_linked_toast))" in src,
      "the success receipt must confirm with the linked toast",
    )
    val linkedEffect = src.indexOf("outcome is PopopxAuthorizeResult.Linked -> Text")
    assertTrue(linkedEffect > 0, "the Linked outcome row is gone")
    assertTrue(
      Regex("""showToast\([^\n]*\)\s*\n\s*delay\(900\)\s*\n\s*onDismiss\(\)""").containsMatchIn(src),
      "the Linked effect must toast and then close the card by itself",
    )
    for (failure in listOf("NoAck", "SendFailed")) {
      assertTrue("outcome is PopopxAuthorizeResult.$failure ->" in src, "$failure path is gone")
    }
    assertTrue("outcome is PopopxAuthorizeResult.Busy ->" in src, "the Busy outcome has no row")
  }

  @Test
  fun theCardShowsNoBindTimeDataChoice() {
    // Step 1 zero-data discipline: the old 「同步近期聊天记录」 switch promised a bind-time data
    // choice the Mac's gate no longer honours. The card must not offer it, must call the
    // no-syncHistory authorize entry, and must say when data actually leaves instead.
    val src = sources("common/src/commonMain/kotlin/chat/popopx/common/views/linking/PopopxLinkDeviceCard.kt")
    assertFalse("syncHistory" in src, "the bind-time history switch is back")
    assertFalse("link_device_sync_history" in src, "the removed string is still referenced")
    assertFalse("Switch(" in src, "the toggle row is back on the card")
    assertTrue(
      "PopopxPhoneSync.authorize(offer, phoneDisplayName)" in src,
      "the card must call the Step-1 authorize entry (no syncHistory argument)",
    )
    assertTrue(
      "stringResource(MR.strings.link_device_phase_note)" in src,
      "the card must state that data waits for the Use from desktop session",
    )
    // The sheet no longer renders a per-link sync toggle either.
    val sheet = sources("common/src/commonMain/kotlin/chat/popopx/common/views/linking/PopopxLinkedDevicesSheet.kt")
    assertFalse("syncHistory" in sheet, "the linked-devices sheet still reads syncHistory")
    assertFalse("link_device_sync_history" in sheet, "the linked-devices sheet still renders the removed toggle row")
  }

  private fun sources(relative: String): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(java.io.File(dir, "apps/multiplatform/$relative"), java.io.File(dir, relative))) {
        if (candidate.isFile) return candidate.readText()
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }
}
