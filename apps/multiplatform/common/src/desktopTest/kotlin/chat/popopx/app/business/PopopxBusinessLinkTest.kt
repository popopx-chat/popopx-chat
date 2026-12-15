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
  fun theExplicitTokenFormsResolveWithTheSuitePrecedence() {
    // token > code > channel, and any one of the three may satisfy the credential requirement alone.
    val all = assertNotNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&channel=bct_abc123&code=bct_code2&token=bct_token1"
      )
    )
    assertEquals("bct_token1", all.channel)
    val codeOverChannel = assertNotNull(
      PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&channel=bct_abc123&code=bct_code2")
    )
    assertEquals("bct_code2", codeOverChannel.channel)
    val tokenOnly = assertNotNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=bct_token1"))
    assertEquals("bct_token1", tokenOnly.channel)
    val codeOnly = assertNotNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&code=bct_code2"))
    assertEquals("bct_code2", codeOnly.channel)
  }

  @Test
  fun explicitTokensMustCarryTheirPrefix() {
    for (raw in listOf(
      "popopx://service/biz.teahouse?fp=$fp&token=abc123",
      "popopx://service/biz.teahouse?fp=$fp&code=tok%5Fabc", // decodes to `tok_abc`
      // An explicit form that fails poisons the link — it never silently falls back to `channel`.
      "popopx://service/biz.teahouse?fp=$fp&token=abc123&channel=bct_abc123",
      "popopx://service/biz.teahouse?fp=$fp&code=abc123&channel=bct_abc123",
      // Duplicates of the new names refuse like every other known parameter.
      "popopx://service/biz.teahouse?fp=$fp&token=bct_a&token=bct_b",
      "popopx://service/biz.teahouse?fp=$fp&code=bct_a&code=bct_b",
    )) {
      assertNull(PopopxBusinessLink.parse(raw), raw)
    }
    // A prefix-less `channel` is the pre-suite spelling and stays accepted.
    val legacy = assertNotNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&channel=legacy-token.v1"))
    assertEquals("legacy-token.v1", legacy.channel)
  }

  @Test
  fun theTokenCapRefusesRatherThanTruncates() {
    val exact = "bct_" + "a".repeat(508)
    assertEquals(512, exact.length)
    val atCap = assertNotNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=$exact"))
    assertEquals(exact, atCap.channel)
    assertNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=bct_" + "a".repeat(509)))
  }

  @Test
  fun theGatewayHintIsOptionalAndNormalized() {
    // `gateway` is percent-decoded and normalized like a typed origin (trailing slash trimmed).
    val direct = assertNotNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=https%3A%2F%2Fmerchant.example.invalid%2F"
      )
    )
    assertEquals("https://merchant.example.invalid", direct.gateway)
    // Scheme matching is case-insensitive (iOS lowercases before comparing; the JVM URL does the same).
    val upper = assertNotNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=HTTPS%3A%2F%2Fmerchant.example.invalid"
      )
    )
    assertEquals("HTTPS://merchant.example.invalid", upper.gateway)
    // `host` is the alias; plain http survives only for loopback/RFC1918 LAN gateways, with the port.
    val alias = assertNotNull(
      PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=bct_t&host=http://192.168.1.10:18920/")
    )
    assertEquals("http://192.168.1.10:18920", alias.gateway)
    val loopback = assertNotNull(
      PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=bct_t&host=http://127.0.0.1:18920/")
    )
    assertEquals("http://127.0.0.1:18920", loopback.gateway)
    // A public host over plain http is dropped; the link still parses without a gateway hint.
    assertNull(
      assertNotNull(
        PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=bct_t&host=http://192.0.2.10:8443/")
      ).gateway
    )
    assertNull(
      assertNotNull(
        PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=http%3A%2F%2Fmerchant.example.invalid")
      ).gateway
    )
    // `gateway` wins over `host`; an unusable `gateway` falls through to a usable `host`.
    val preferred = assertNotNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=https://a.example.invalid&host=https://b.example.invalid"
      )
    )
    assertEquals("https://a.example.invalid", preferred.gateway)
    val fellBack = assertNotNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=javascript:alert(1)&host=https://b.example.invalid"
      )
    )
    assertEquals("https://b.example.invalid", fellBack.gateway)
    // With both hints unusable the link still parses — a bad origin hint is never a refusal.
    val dropped = assertNotNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=not-a-url&host=ftp://x.example.invalid"
      )
    )
    assertNull(dropped.gateway)
    assertNull(assertNotNull(PopopxBusinessLink.parse(link())).gateway)
    // Credentials inside the hint are dropped like in a typed origin; duplicate hints refuse the link.
    assertNull(
      assertNotNull(
        PopopxBusinessLink.parse(
          "popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=https%3A%2F%2Fuser%3Apass%40m.example.invalid"
        )
      ).gateway
    )
    assertNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&token=bct_t&gateway=https://a.example.invalid&gateway=https://b.example.invalid"
      )
    )
    assertNull(
      PopopxBusinessLink.parse(
        "popopx://service/biz.teahouse?fp=$fp&token=bct_t&host=https://a.example.invalid&host=https://b.example.invalid"
      )
    )
  }

  @Test
  fun theLegacyBase64UrlFingerprintParsesVerbatim() {
    // 43 base64url characters — the pre-suite spelling. Case is significant, so nothing is lowered;
    // the redeem chain refuses it later (it compares hex), which is the honest outcome for this lane.
    val legacy = "aB".repeat(21) + "c"
    assertEquals(43, legacy.length)
    val parsed = assertNotNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$legacy&channel=bct_abc123"))
    assertEquals(legacy, parsed.fingerprint)
    // Shapes between the two spellings stay refused.
    assertNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=${"a".repeat(42)}&channel=bct_abc123"))
    assertNull(PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=${"a".repeat(44)}&channel=bct_abc123"))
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
