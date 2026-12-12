package chat.popopx.app.business

import chat.popopx.common.business.PopopxBusinessLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The join link grammar: `popopx://service/<service_id>?fp=<sha256-hex>&channel=<token>`.
// `claims` decides whose route a scanned string is (prefix only); `parse` decides whether the
// route has a usable payload. Both must stay disjoint from the ecosystem's `popopx://service?uri=…`.

class PopopxBusinessLinkTest {
  private val fp = "ab".repeat(32)

  private fun link(id: String = "biz.teahouse", fingerprint: String = fp, channel: String = "bct_abc123") =
    "popopx://service/$id?fp=$fingerprint&channel=$channel"

  @Test
  fun aWellFormedJoinLinkParsesEveryField() {
    val parsed = assertNotNull(PopopxBusinessLink.parse(link()))
    assertEquals("biz.teahouse", parsed.serviceId)
    assertEquals(fp, parsed.fingerprint)
    assertEquals("bct_abc123", parsed.channel)
    // Surrounding noise from a scanned QR is trimmed, not refused.
    val padded = assertNotNull(PopopxBusinessLink.parse("  \n${link()}\t "))
    assertEquals("biz.teahouse", padded.serviceId)
  }

  @Test
  fun theFingerprintIsNormalisedButEverythingElseIsStrict() {
    val upper = assertNotNull(PopopxBusinessLink.parse(link(fingerprint = fp.uppercase())))
    assertEquals(fp, upper.fingerprint)
    // Unknown query fields are ignored so a future gateway field cannot break old clients.
    val extra = assertNotNull(PopopxBusinessLink.parse(link() + "&ref=eco-1&v=2"))
    assertEquals("bct_abc123", extra.channel)
    // Percent-decoding applies to the channel only, and only printable ASCII survives it.
    val decoded = assertNotNull(PopopxBusinessLink.parse(link(channel = "bct%2Dv1%3Fx")))
    assertEquals("bct-v1?x", decoded.channel)
  }

  @Test
  fun malformedLinksAreRefused() {
    val malformed = listOf(
      "popopx://service/biz.teahouse", // no query at all
      "popopx://service/biz.teahouse?fp=$fp", // channel missing
      "popopx://service/biz.teahouse?channel=bct_abc123", // fingerprint missing
      "popopx://service/biz.teahouse?fp=$fp&channel=", // empty channel
      "popopx://service/biz.teahouse?fp=$fp&channel=bct_abc123&fp=$fp", // duplicate fp
      "popopx://service/biz.teahouse?fp=$fp&channel=bct_abc123&channel=bct_other", // duplicate channel
      "popopx://service/biz.teahouse?fp=${fp.dropLast(1)}&channel=bct_abc123", // 63 hex chars
      "popopx://service/biz.teahouse?fp=${fp}00&channel=bct_abc123", // 65 hex chars
      "popopx://service/biz.teahouse?fp=${fp.dropLast(1)}g&channel=bct_abc123", // non-hex char
      "popopx://service/?fp=$fp&channel=bct_abc123", // empty service id
      "popopx://service/biz teahouse?fp=$fp&channel=bct_abc123", // space in id
      "popopx://service/${"s".repeat(65)}?fp=$fp&channel=bct_abc123", // bounded id
      "popopx://service/biz.teahouse?fp=$fp&channel=bct_abc123#frag", // URL readers would cut here
      "popopx://service/biz.teahouse?fp=$fp&channel=bct%00abc", // control byte via percent
      "popopx://service/biz.teahouse?fp=$fp&channel=bct%zzabc", // bad percent escape
      "popopx://service/biz.teahouse?fp=$fp&channel=bct%2", // truncated percent escape
      "popopx://service/biz.teahouse?fp=$fp&channel=a%20b", // space via percent
      "popopx://" + "s".repeat(2048),
    )
    for (raw in malformed) {
      assertNull(PopopxBusinessLink.parse(raw), raw.take(80))
    }
  }

  @Test
  fun claimsIsPrefixOnlyAndParseIsThePayloadGate() {
    // The prefix alone claims the route: an invalid service code must be able to say so.
    assertTrue(PopopxBusinessLink.claims(link()))
    assertTrue(PopopxBusinessLink.claims("  popopx://service/biz.teahouse\n"))
    assertTrue(PopopxBusinessLink.claims("popopx://service/biz.teahouse")) // parse refuses, claims holds
    assertTrue(PopopxBusinessLink.claims("popopx://service/"))
    // The ecosystem's payload-carrying form has no path segment: it is NOT a business link.
    assertFalse(PopopxBusinessLink.claims("popopx://service?uri=https%3A%2F%2Fsmp8.example.invalid%2Fa&ref=r1"))
    // Wrong case, sibling hosts and other schemes stay outside.
    assertFalse(PopopxBusinessLink.claims("POPOPX://service/biz.teahouse?fp=$fp&channel=bct_abc123"))
    assertFalse(PopopxBusinessLink.claims("popopx://serviceX/biz?fp=$fp&channel=bct_abc123"))
    assertFalse(PopopxBusinessLink.claims("https://service/biz.teahouse?fp=$fp&channel=bct_abc123"))
    assertFalse(PopopxBusinessLink.claims(""))
    // `isFingerprint` is the documented shape of `fp`.
    assertTrue(PopopxBusinessLink.isFingerprint(fp))
    assertFalse(PopopxBusinessLink.isFingerprint(fp.uppercase()))
    assertFalse(PopopxBusinessLink.isFingerprint("ab"))
  }

  @Test
  fun oversizedOrNonAsciiLinksNeverThrow() {
    for (raw in listOf(
      "popopx://service/biz.teahouse?fp=$fp&channel=$" + "a".repeat(3000),
      "popopx://service/биз?fp=$fp&channel=bct_abc123",
      "\u0000popopx://service/biz.teahouse?fp=$fp&channel=bct_abc123",
      "popopx://service/biz.teahouse?fp=$fp&channel=бct",
    )) {
      // Any outcome is acceptable; throwing is not.
      PopopxBusinessLink.claims(raw)
      PopopxBusinessLink.parse(raw)
    }
  }
}
