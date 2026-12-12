package chat.popopx.app.business

import chat.popopx.common.business.PopopxBusinessCard
import chat.popopx.common.business.PopopxBusinessDecode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The decode order is the contract: shape → compliance → signature. The fixtures are signed by the
// service suite's real signer, so every refusal below fires on a genuinely signed card and proves
// which gate owns the refusal — none of these greens depend on a Kotlin-only mock agreeing with itself.

class PopopxBusinessCardTest {
  private fun decode(text: String, key: String = BUSINESS_PUBLIC_KEY, fp: String = BUSINESS_FINGERPRINT) =
    PopopxBusinessCard.decode(text, key, fp)

  private fun refusedCode(outcome: PopopxBusinessDecode): String =
    assertIs<PopopxBusinessDecode.Refused>(outcome).code

  @Test
  fun aRealSignedCardVerifiesAndExposesItsFields() {
    val verified = assertIs<PopopxBusinessDecode.Verified>(
      decode(SIGNED_CATALOG_CARD),
    ).card
    assertEquals("bcard_fixture_0001", verified.cardId)
    assertEquals("catalog_item", verified.cardType)
    assertEquals("biz.teahouse", verified.merchant.serviceId)
    assertEquals("云栖茶馆", verified.merchant.displayName)
    assertEquals(BUSINESS_FINGERPRINT, verified.merchant.fingerprint)
    assertEquals("雨前龙井", verified.text("title"))
    assertEquals(12800L, verified.long("price_minor"))
    assertEquals("CNY", verified.text("currency"))
    assertEquals(7L, verified.long("inventory"))
    assertEquals(1700000000000L, verified.issuedAtMs)
    assertEquals(2, verified.actions.size)
    assertEquals("add_to_cart", verified.actions[0].actionId)
    assertEquals(false, verified.actions[0].requiresConfirmation)
    assertEquals("book_slot", verified.actions[1].actionId)
    assertTrue(verified.actions[1].requiresConfirmation)
  }

  @Test
  fun aTamperedBodyFailsTheSignature() {
    // The one literal change a MITM would try; the Ed25519 gate must see it.
    val tampered = SIGNED_CATALOG_CARD.replace("\"price_minor\":12800", "\"price_minor\":1")
    assertEquals("card_signature_invalid", refusedCode(decode(tampered)))
  }

  @Test
  fun aCardFromAnotherKeyNeverRendersAsTheMerchant() {
    // The key hashes elsewhere than the link fingerprint → refused before any signature work.
    assertEquals("card_fingerprint_mismatch", refusedCode(decode(SIGNED_CATALOG_CARD, OTHER_PUBLIC_KEY, BUSINESS_FINGERPRINT)))
    // The right key, but the caller expected another fingerprint.
    assertEquals("card_fingerprint_mismatch", refusedCode(decode(SIGNED_CATALOG_CARD, BUSINESS_PUBLIC_KEY, OTHER_FINGERPRINT)))
    // A card whose own merchant block names a different fingerprint is a different merchant.
    val foreign = SIGNED_CATALOG_CARD.replace(BUSINESS_FINGERPRINT, OTHER_FINGERPRINT)
    assertEquals("card_fingerprint_mismatch", refusedCode(decode(foreign)))
    // A key that does not even decode as base64url of 32 bytes.
    assertEquals("card_public_key_invalid", refusedCode(decode(SIGNED_CATALOG_CARD, "not-a-key", BUSINESS_FINGERPRINT)))
  }

  @Test
  fun theDigitalComplianceGateRefusesSignedCardsToo() {
    // Genuinely signed digital card with an external checkout (mixed-case key): refused by the
    // compliance gate, not by the signature — the gate order is asserted by the code it returns.
    assertEquals("compliance_external_payment", refusedCode(decode(SIGNED_DIGITAL_CHECKOUT_CARD)))
    // The identical URL shape under physical_goods is allowed: the gate is the fulfillment type.
    assertIs<PopopxBusinessDecode.Verified>(decode(SIGNED_PHYSICAL_CHECKOUT_CARD))
  }

  @Test
  fun actionEndpointsMustStayInsideTheGatewayNamespace() {
    assertEquals("card_action_invalid", refusedCode(decode(SIGNED_EXTERNAL_ENDPOINT_CARD)))
    assertTrue(PopopxBusinessCard.endpointAllowed("/api/v1/business/catalog"))
    assertTrue(PopopxBusinessCard.endpointAllowed("/api/v1/business/ai/task"))
    for (endpoint in listOf(
      "",
      "https://evil.example/pay",
      "http://merchant.example/api/v1/business/catalog",
      "/api/v1/business/../admin",
      "/api/v1/business\\pay",
      "/other/v1/business/catalog",
      "/api/v1/business/" + "a".repeat(600),
      "/api/v1/business/catalog\u00e9",
    )) {
      assertTrue(!PopopxBusinessCard.endpointAllowed(endpoint), endpoint)
    }
  }

  @Test
  fun theShapeGateFiresBeforeAuthentication() {
    // Both cards carry genuine signatures; the shape refusals must not depend on crypto succeeding.
    assertEquals("card_type_unknown", refusedCode(decode(SIGNED_UNKNOWN_TYPE_CARD)))
    assertEquals("card_schema_mismatch", refusedCode(decode(SIGNED_WRONG_SCHEMA_CARD)))
    assertEquals("card_unparseable", refusedCode(decode("not json at all")))
    assertEquals("card_unparseable", refusedCode(decode("[1,2,3]")))
  }

  @Test
  fun missingAndMalformedSignaturesAreRefused() {
    val unsigned = SIGNED_CATALOG_CARD.substringBefore(",\"signature\"") + "}"
    assertEquals("card_signature_invalid", refusedCode(decode(unsigned)))
    val shortSig = SIGNED_CATALOG_CARD.replace(
      "\"signature\":\"_-mQkiY9p10R03n28pU8tCwMwVugwBs7nldkBgc03ogjhFyWVupWsWhNb8iey2yu8dlXcr2HtgE2Cv7gYh_tAg\"",
      "\"signature\":\"AAAA\"",
    )
    assertEquals("card_signature_invalid", refusedCode(decode(shortSig)))
  }

  @Test
  fun duplicateActionIdsAreRefusedBeforeAuthentication() {
    // Unsigned on purpose: the duplicate gate precedes the auth chain, so no signature is needed.
    val action = "{\"action_id\":\"x\",\"label\":\"l\",\"endpoint\":\"/api/v1/business/x\"}"
    val text = "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"bcard_x\"," +
      "\"card_type\":\"catalog_item\",\"merchant\":{\"service_id\":\"s\"," +
      "\"display_name\":\"d\",\"fingerprint\":\"$BUSINESS_FINGERPRINT\"}," +
      "\"fields\":{},\"actions\":[$action,$action],\"issued_at_ms\":1,\"signature\":\"\"}"
    assertEquals("card_action_invalid", refusedCode(decode(text)))
  }

  @Test
  fun boundedFieldsAreRefusedRatherThanTruncated() {
    val hugeCardId = SIGNED_CATALOG_CARD.replace("bcard_fixture_0001", "b".repeat(65))
    assertEquals("card_id_invalid", refusedCode(decode(hugeCardId)))
    val noIssued = SIGNED_CATALOG_CARD.replace(",\"issued_at_ms\":1700000000000", "")
    assertEquals("card_issued_at_invalid", refusedCode(decode(noIssued)))
    val emptyMerchant = SIGNED_CATALOG_CARD.replace("\"service_id\":\"biz.teahouse\"", "\"service_id\":\"\"")
    assertEquals("card_merchant_invalid", refusedCode(decode(emptyMerchant)))
    val noFields = SIGNED_CATALOG_CARD.replace(
      "{\"item_id\":\"itm_tea_01\",\"title\":\"雨前龙井\"," +
        "\"fulfillment_type\":\"physical_goods\",\"price_minor\":12800,\"currency\":\"CNY\"," +
        "\"inventory\":7}",
      "[]",
    )
    assertEquals("card_fields_invalid", refusedCode(decode(noFields)))
    assertNull((PopopxBusinessCard.decode(SIGNED_CATALOG_CARD, BUSINESS_PUBLIC_KEY, BUSINESS_FINGERPRINT)
      as? PopopxBusinessDecode.Refused)?.code)
  }
}
