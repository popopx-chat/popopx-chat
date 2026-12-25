package chat.popopx.app.business

import chat.popopx.common.business.PopopxBusinessClient
import chat.popopx.common.business.PopopxBusinessJson
import chat.popopx.common.business.PopopxBusinessOutcome
import chat.popopx.common.business.PopopxBusinessRedeemed
import chat.popopx.common.business.PopopxJsonValue
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// The redeem binding chain behind `popopx://service/<id>?fp=…&token=bct_…`: the response may only bind a
// session to the link when the merchant echo, the service id, the key hash-back and the identity card's
// signature all agree. The pure seam (`verifyRedeemResponse`) walks every tamper case offline; the two
// loopback tests prove the HTTP half — request shape and error-code pass-through — against a real socket.
//
// Every host here is `example.invalid` or loopback, so the no-prod-servers gate holds by construction.

private fun envelopeText(
  profile: MintedMerchantProfile,
  ok: String = "true",
  pairwise: String = "pair_abcdef01",
  session: String = "sess_9Yd3Qm2Kp0",
  serviceId: String = profile.serviceId,
  echoFingerprint: String? = profile.fingerprintHex,
  card: String = profile.cardJson,
): String =
  "{\"ok\":$ok,\"pairwise_connection_id\":\"$pairwise\",\"session_token\":\"$session\"," +
    "\"merchant\":{\"service_id\":\"$serviceId\",\"service_public_key\":\"${profile.publicKeyB64Url}\"" +
    (echoFingerprint?.let { ",\"fingerprint\":\"$it\"" } ?: "") + "}," +
    "\"consent\":{\"scopes\":[\"profile:read\",\"catalog:read\"]},\"card\":$card}"

private fun envelope(profile: MintedMerchantProfile): PopopxJsonValue = PopopxBusinessJson.parse(envelopeText(profile))

@Suppress("UNCHECKED_CAST")
private fun PopopxBusinessOutcome<PopopxBusinessRedeemed>.okValue(): PopopxBusinessRedeemed =
  (this as? PopopxBusinessOutcome.Ok<PopopxBusinessRedeemed>)?.value
    ?: throw AssertionError("expected Ok, was $this")

private fun PopopxBusinessOutcome<PopopxBusinessRedeemed>.failure(): PopopxBusinessOutcome.Failure =
  this as? PopopxBusinessOutcome.Failure ?: throw AssertionError("expected Failure, was $this")

class PopopxBusinessRedeemTest {
  private val profile = mintMerchantProfile()

  // MARK: - The pure binding chain

  @Test
  fun aVerifiedEnvelopeBindsTheSessionToTheLink() {
    val redeemed = PopopxBusinessClient
      .verifyRedeemResponse(envelope(profile), profile.serviceId, profile.fingerprintHex)
      .okValue()
    assertEquals("pair_abcdef01", redeemed.pairwiseId)
    assertEquals("sess_9Yd3Qm2Kp0", redeemed.sessionToken)
    assertEquals(listOf("profile:read", "catalog:read"), redeemed.scopes)
    assertEquals(profile.publicKeyB64Url, redeemed.servicePublicKey)
    assertEquals("merchant_profile", redeemed.identityCard.cardType)
    assertEquals(profile.displayName, redeemed.identityCard.merchant.displayName)
    assertEquals(profile.serviceId, redeemed.identityCard.merchant.serviceId)
  }

  @Test
  fun aMerchantEchoThatContradictsTheLinkIsRefused() {
    val root = PopopxJsonValue.Obj(
      (envelope(profile) as PopopxJsonValue.Obj).members.toMutableList().also { members ->
        val index = members.indexOfFirst { it.first == "merchant" }
        val merchant = members[index].second as PopopxJsonValue.Obj
        members[index] = "merchant" to PopopxJsonValue.Obj(
          merchant.members.map { (name, value) ->
            if (name == "fingerprint") name to PopopxJsonValue.Text(OTHER_FINGERPRINT) else name to value
          }
        )
      }
    )
    val failure = PopopxBusinessClient.verifyRedeemResponse(root, profile.serviceId, profile.fingerprintHex).failure()
    assertEquals("card_fingerprint_mismatch", failure.code)
  }

  @Test
  fun anEnvelopeForAnotherServiceIsRefused() {
    val root = PopopxBusinessJson.parse(envelopeText(profile, serviceId = "biz.someone_else"))
    val failure = PopopxBusinessClient.verifyRedeemResponse(root, profile.serviceId, profile.fingerprintHex).failure()
    assertEquals("card_service_mismatch", failure.code)
  }

  @Test
  fun aKeyThatHashesElsewhereIsRefusedEvenWithoutAnEcho() {
    // No echo field, so only the hash-back gate can catch this: the link expects a different fingerprint
    // than the key the gateway named hashes to.
    val root = PopopxBusinessJson.parse(envelopeText(profile, echoFingerprint = null))
    val failure = PopopxBusinessClient.verifyRedeemResponse(root, profile.serviceId, OTHER_FINGERPRINT).failure()
    assertEquals("card_fingerprint_mismatch", failure.code)
  }

  @Test
  fun aTamperedCardIsRefusedByTheSignatureChain() {
    val tampered = profile.cardJson.replace(profile.displayName, "Mallory Merchant")
    val root = PopopxBusinessJson.parse(envelopeText(profile, card = tampered))
    val failure = PopopxBusinessClient.verifyRedeemResponse(root, profile.serviceId, profile.fingerprintHex).failure()
    assertEquals("card_signature_invalid", failure.code)
  }

  @Test
  fun theEnvelopeShapeIsEnforced() {
    val cases = mapOf(
      // `ok` must be true; a 2xx with ok:false is the gateway declining in its own envelope.
      PopopxBusinessJson.parse(envelopeText(profile, ok = "false")) to "gateway_error",
      // Pairwise ids and session tokens have bounded shapes.
      PopopxBusinessJson.parse(envelopeText(profile, pairwise = "bad pair")) to "gateway_error",
      PopopxBusinessJson.parse(envelopeText(profile, session = "s".repeat(513))) to "gateway_error",
      PopopxBusinessJson.parse(envelopeText(profile, session = "")) to "gateway_error",
    )
    for ((root, code) in cases) {
      assertEquals(code, PopopxBusinessClient.verifyRedeemResponse(root, profile.serviceId, profile.fingerprintHex).failure().code)
    }
    // A response that says nothing at all (null tree) cannot bind anything either.
    assertEquals(
      "gateway_error",
      PopopxBusinessClient.verifyRedeemResponse(null, profile.serviceId, profile.fingerprintHex).failure().code
    )
    // A missing `card` is structural.
    val noCard = PopopxJsonValue.Obj(
      (envelope(profile) as PopopxJsonValue.Obj).members.filter { it.first != "card" }
    )
    assertEquals(
      "gateway_error",
      PopopxBusinessClient.verifyRedeemResponse(noCard, profile.serviceId, profile.fingerprintHex).failure().code
    )
    // A key that is not a 32-byte base64url is named as such.
    val badKey = PopopxJsonValue.Obj(
      (envelope(profile) as PopopxJsonValue.Obj).members.toMutableList().also { members ->
        val index = members.indexOfFirst { it.first == "merchant" }
        val merchant = members[index].second as PopopxJsonValue.Obj
        members[index] = "merchant" to PopopxJsonValue.Obj(
          merchant.members.map { (name, value) ->
            if (name == "service_public_key") name to PopopxJsonValue.Text("not-a-key") else name to value
          }
        )
      }
    )
    assertEquals(
      "card_public_key_invalid",
      PopopxBusinessClient.verifyRedeemResponse(badKey, profile.serviceId, profile.fingerprintHex).failure().code
    )
  }

  // MARK: - The HTTP half over a real loopback socket

  @Test
  fun redeemOverLoopbackHttpVerifiesTheWholeChain() = runBlocking<Unit> {
    val requests = mutableListOf<String>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api/v1/business/connect/redeem") { exchange ->
      requests.add(
        exchange.requestMethod + " " + exchange.requestBody.use { it.readBytes().decodeToString() }
      )
      val bytes = envelopeText(profile).toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val origin = "http://127.0.0.1:${server.address.port}"
      val redeemed = PopopxBusinessClient
        .redeem(origin, "bct_tok9", "nonce_0123456789", profile.serviceId, profile.fingerprintHex)
        .okValue()
      assertEquals("pair_abcdef01", redeemed.pairwiseId)
      assertEquals(profile.publicKeyB64Url, redeemed.servicePublicKey)
      assertEquals(1, requests.size)
      assertTrue(requests.single().startsWith("POST "), requests.single())
      assertTrue(requests.single().contains("\"token\":\"bct_tok9\""), requests.single())
      assertTrue(requests.single().contains("\"client_nonce\":\"nonce_0123456789\""), requests.single())
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun redeemSurfacesTheGatewaysTokenErrorCode() = runBlocking<Unit> {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api/v1/business/connect/redeem") { exchange ->
      exchange.requestBody.use { it.readBytes() }
      val bytes = "{\"error\":\"connection_token_expired\",\"detail\":\"expired\"}".toByteArray()
      exchange.sendResponseHeaders(410, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val origin = "http://127.0.0.1:${server.address.port}"
      val failure = PopopxBusinessClient
        .redeem(origin, "bct_x", "n0nce_01234567", profile.serviceId, profile.fingerprintHex)
        .failure()
      assertEquals("connection_token_expired", failure.code)
      assertEquals(410, failure.httpStatus)
      assertEquals("expired", failure.detail)
    } finally {
      server.stop(0)
    }
  }
}
