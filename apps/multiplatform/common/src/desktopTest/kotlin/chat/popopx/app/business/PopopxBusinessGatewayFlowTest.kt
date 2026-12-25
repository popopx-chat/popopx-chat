package chat.popopx.app.business

import chat.popopx.common.business.BUSINESS_ORIGIN_SCAFFOLD
import chat.popopx.common.business.ConnectOrigin
import chat.popopx.common.business.PopopxBusinessClient
import chat.popopx.common.business.PopopxBusinessLink
import chat.popopx.common.business.PopopxBusinessOutcome
import chat.popopx.common.business.PopopxBusinessRedeemed
import chat.popopx.common.business.connectOriginInitial
import chat.popopx.common.business.decideConnectOrigin
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

// The `gateway` parameter, end to end: an encoded hint in the URI must decode, pre-empt the stored
// origin, pass the one connect-time gate and carry the redeem request to exactly that server; a link
// without one falls back to the stored origin and surfaces the no-gateway sentence when there is
// nothing at all — mirroring the iOS `PopopxServiceLink` / `redeem(link:gateway:)` behaviour
// (`gateway ?? link.gateway ?? configured`, refusal `.noGateway`). Every host here is
// `example.invalid` (with a subdomain) or loopback, so the no-prod-servers and smp-link gates hold
// by construction.

@Suppress("UNCHECKED_CAST")
private fun PopopxBusinessOutcome<PopopxBusinessRedeemed>.okValue(): PopopxBusinessRedeemed =
  (this as? PopopxBusinessOutcome.Ok<PopopxBusinessRedeemed>)?.value
    ?: throw AssertionError("expected Ok, was $this")

class PopopxBusinessGatewayFlowTest {

  @Test
  fun anEncodedGatewayFromTheUriCarriesTheRedeemToThatServer() = runBlocking<Unit> {
    val profile = mintMerchantProfile()
    val hits = AtomicInteger()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api/v1/business/connect/redeem") { exchange ->
      hits.incrementAndGet()
      exchange.requestBody.use { it.readBytes() }
      val bytes = (
        "{\"ok\":true,\"pairwise_connection_id\":\"pair_abcdef01\",\"session_token\":\"sess_9Yd3Qm2Kp0\"," +
          "\"merchant\":{\"service_id\":\"${profile.serviceId}\"," +
          "\"service_public_key\":\"${profile.publicKeyB64Url}\",\"fingerprint\":\"${profile.fingerprintHex}\"}," +
          "\"consent\":{\"scopes\":[\"profile:read\"]},\"card\":${profile.cardJson}}"
        ).toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val port = server.address.port
      // The shape a suite QR mints: everything after `gateway=` percent-encoded, port included.
      val uri = "popopx://service/${profile.serviceId}?fp=${profile.fingerprintHex}&token=bct_tok9" +
        "&gateway=http%3A%2F%2F127.0.0.1%3A$port%2F"
      val link = assertNotNull(PopopxBusinessLink.parse(uri))
      assertEquals("http://127.0.0.1:$port", link.gateway)
      // The sheet opens with the URI's gateway, not the origin some earlier session remembered.
      val initial = connectOriginInitial(link.gateway, "http://192.0.2.44:9999")
      assertEquals("http://127.0.0.1:$port", initial)
      val decision = assertIs<ConnectOrigin.Ready>(decideConnectOrigin(initial))
      val redeemed = PopopxBusinessClient
        .redeem(decision.origin, link.channel, "nonce_0123456789", link.serviceId, link.fingerprint)
        .okValue()
      assertEquals(profile.publicKeyB64Url, redeemed.servicePublicKey)
      // One request, and it arrived at the server the URI named — not the remembered origin.
      assertEquals(1, hits.get())
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun aLinkWithoutGatewayFallsBackToTheStoredOriginAndTheEmptyFieldAsksForOne() {
    val profile = mintMerchantProfile()
    val bare = assertNotNull(
      PopopxBusinessLink.parse("popopx://service/${profile.serviceId}?fp=${profile.fingerprintHex}&token=bct_tok9")
    )
    assertNull(bare.gateway)
    // URI hint absent: the last origin this device used is the sheet's opening value (local config).
    assertEquals("http://192.0.2.44:9999", connectOriginInitial(bare.gateway, "http://192.0.2.44:9999"))
    // Neither the link nor the store names one — the field is the bare scaffold, and Connect answers
    // with the no-gateway sentence instead of guessing an address (and never throws).
    assertEquals(BUSINESS_ORIGIN_SCAFFOLD, connectOriginInitial(bare.gateway, BUSINESS_ORIGIN_SCAFFOLD))
    for (typed in listOf("", "   \n\t ", BUSINESS_ORIGIN_SCAFFOLD, "HTTPS:///")) {
      val refused = assertIs<ConnectOrigin.Refused>(decideConnectOrigin(typed), typed)
      assertEquals("no_gateway", refused.code, typed)
    }
  }

  @Test
  fun nonHttpsGatewaySchemesAreInterceptedEverywhere() {
    val fp = "ab".repeat(32)
    // At parse time a bad hint is dropped, never a refusal of the whole link — the iOS rule: a token
    // is still a good token when the address beside it is broken.
    for (raw in listOf(
      "ftp%3A%2F%2Fgateway.example.invalid",
      "javascript%3Aalert(1)",
      "file%3A%2F%2F%2Ftmp%2Fsock",
      "gateway.example.invalid", // no scheme at all
    )) {
      val link = assertNotNull(
        PopopxBusinessLink.parse("popopx://service/biz.teahouse?fp=$fp&token=bct_t9&gateway=$raw"), raw
      )
      assertNull(link.gateway, raw)
    }
    // The same whitelist guards the typed origin: anything that is not an http(s) URL is refused as
    // an invalid address, not sent anywhere.
    for (typed in listOf(
      "ftp://gateway.example.invalid",
      "javascript:alert(1)",
      "file:///tmp",
      "gateway.example.invalid",
    )) {
      val refused = assertIs<ConnectOrigin.Refused>(decideConnectOrigin(typed), typed)
      assertEquals("origin_invalid", refused.code, typed)
    }
    // Positive control: scheme matching is case-insensitive, exactly like iOS's lowercased compare.
    val ready = assertIs<ConnectOrigin.Ready>(decideConnectOrigin("HTTPS://merchant.example.invalid/"))
    assertEquals("HTTPS://merchant.example.invalid", ready.origin)
  }
}
