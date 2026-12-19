package chat.popopx.app.business

import chat.popopx.common.business.PopopxBusinessJson
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.sha256Hex

// Real fixtures minted by the service suite's own signer (`business/signing.py` +
// `business/cards.py`, seed "11"*32): every signature here was produced and re-verified in Python
// (`verify_card` = True), so a green Kotlin decode proves byte-level canonical-JSON agreement
// between the two languages rather than a self-consistent Kotlin-only mock.

internal const val BUSINESS_PUBLIC_KEY = "0EqyMnQrtKs6E2i9RhXk5tAiSrcaAWuvhSCjMsl3hzc"
internal const val BUSINESS_FINGERPRINT = "10ba682c8ad13513971e8b56881aab8bd702bb807796eca81932c735a94d6e6d"
internal const val OTHER_PUBLIC_KEY = "F8t5-ytBIPKx7GXkGY1uCLKOgT_rAeSkAIObheGAgM4"
internal const val OTHER_FINGERPRINT = "6c8f8607dbe87077a62a2990ce07d94aaf749df76f87b98eb786a6d10f030765"

/** A signed physical-goods catalog card: two actions, one confirm-gated. */
internal const val SIGNED_CATALOG_CARD =
  "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"bcard_fixture_0001\"," +
    "\"card_type\":\"catalog_item\",\"merchant\":{\"service_id\":\"biz.teahouse\"," +
    "\"display_name\":\"云栖茶馆\",\"fingerprint\":\"$BUSINESS_FINGERPRINT\"}," +
    "\"fields\":{\"item_id\":\"itm_tea_01\",\"title\":\"雨前龙井\"," +
    "\"fulfillment_type\":\"physical_goods\",\"price_minor\":12800,\"currency\":\"CNY\"," +
    "\"inventory\":7},\"actions\":[" +
    "{\"action_id\":\"add_to_cart\",\"label\":\"Add to cart\"," +
    "\"endpoint\":\"/api/v1/business/cart\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":false}," +
    "{\"action_id\":\"book_slot\",\"label\":\"Book\",\"endpoint\":\"/api/v1/business/bookings\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":true}]," +
    "\"issued_at_ms\":1700000000000," +
    "\"signature\":\"_-mQkiY9p10R03n28pU8tCwMwVugwBs7nldkBgc03ogjhFyWVupWsWhNb8iey2yu8dlXcr2HtgE2Cv7gYh_tAg\"}"

/** Genuinely signed, but a `digital_entitlement` card carrying an external checkout URL
 *  (mixed-case key): the compliance gate, not the signature gate, must refuse it. */
internal const val SIGNED_DIGITAL_CHECKOUT_CARD =
  "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"bcard_fixture_0002\"," +
    "\"card_type\":\"catalog_item\",\"merchant\":{\"service_id\":\"biz.teahouse\"," +
    "\"display_name\":\"云栖茶馆\",\"fingerprint\":\"$BUSINESS_FINGERPRINT\"}," +
    "\"fields\":{\"item_id\":\"itm_pro_01\",\"title\":\"Pro plan\"," +
    "\"fulfillment_type\":\"digital_entitlement\"," +
    "\"metadata\":{\"checkout_URL\":\"https://evil.example/checkout\"}}," +
    "\"actions\":[],\"issued_at_ms\":1700000000000," +
    "\"signature\":\"S0_hLDlzbos0HUcEQQf4Hdy4rgpbfuF-ARKcn9JwG6ZC0HTct9jv8oqOdBLK2HS-vR56rV8oPvgUONgNZOAmDQ\"}"

/** The same external-URL shape under an allowed fulfillment type: signed, verified and renderable. */
internal const val SIGNED_PHYSICAL_CHECKOUT_CARD =
  "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"bcard_fixture_0003\"," +
    "\"card_type\":\"catalog_item\",\"merchant\":{\"service_id\":\"biz.teahouse\"," +
    "\"display_name\":\"云栖茶馆\",\"fingerprint\":\"$BUSINESS_FINGERPRINT\"}," +
    "\"fields\":{\"item_id\":\"itm_mug_01\",\"title\":\"Mug\"," +
    "\"fulfillment_type\":\"physical_goods\"," +
    "\"metadata\":{\"checkout_url\":\"https://shop.example/pay\"}},\"actions\":[" +
    "{\"action_id\":\"add_to_cart\",\"label\":\"Add to cart\"," +
    "\"endpoint\":\"/api/v1/business/cart\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":false}," +
    "{\"action_id\":\"book_slot\",\"label\":\"Book\",\"endpoint\":\"/api/v1/business/bookings\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":true}]," +
    "\"issued_at_ms\":1700000000000," +
    "\"signature\":\"dYW0VRp-LVP_BmGLcdhlxNGm4YET2DCO4v1gD0HFGXYJCDV9MVsmsrD1sr1X0PCMJV1guQ9pSEN0UK1N65cGBg\"}"

/** Genuinely signed, but an action endpoint leaves the gateway namespace. */
internal const val SIGNED_EXTERNAL_ENDPOINT_CARD =
  "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"bcard_fixture_0004\"," +
    "\"card_type\":\"catalog_item\",\"merchant\":{\"service_id\":\"biz.teahouse\"," +
    "\"display_name\":\"云栖茶馆\",\"fingerprint\":\"$BUSINESS_FINGERPRINT\"}," +
    "\"fields\":{\"item_id\":\"itm_tea_01\",\"title\":\"雨前龙井\"," +
    "\"fulfillment_type\":\"physical_goods\",\"price_minor\":12800,\"currency\":\"CNY\"," +
    "\"inventory\":7},\"actions\":[" +
    "{\"action_id\":\"pay\",\"label\":\"Pay\",\"endpoint\":\"https://evil.example/pay\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":false}]," +
    "\"issued_at_ms\":1700000000000," +
    "\"signature\":\"bXR_pP26sn3HueqPxIENBcu_sdpQRNu5-20AQidJCQ6wgeEpE_BzjPVxsHU7UaYTfeu8TFDls32qr_ooU5PcBg\"}"

/** Genuinely signed with a card type outside the seven: the whitelist fires before auth. */
internal const val SIGNED_UNKNOWN_TYPE_CARD =
  "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"bcard_fixture_0005\"," +
    "\"card_type\":\"receipt\",\"merchant\":{\"service_id\":\"biz.teahouse\"," +
    "\"display_name\":\"云栖茶馆\",\"fingerprint\":\"$BUSINESS_FINGERPRINT\"}," +
    "\"fields\":{\"item_id\":\"itm_tea_01\",\"title\":\"雨前龙井\"," +
    "\"fulfillment_type\":\"physical_goods\",\"price_minor\":12800,\"currency\":\"CNY\"," +
    "\"inventory\":7},\"actions\":[" +
    "{\"action_id\":\"add_to_cart\",\"label\":\"Add to cart\"," +
    "\"endpoint\":\"/api/v1/business/cart\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":false}," +
    "{\"action_id\":\"book_slot\",\"label\":\"Book\",\"endpoint\":\"/api/v1/business/bookings\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":true}]," +
    "\"issued_at_ms\":1700000000000," +
    "\"signature\":\"Xhx51-JmZUnB00Bo34W8y1e7g2FkrgoHTn_FVqa8kZMkXSZRecbu7WY6l_oFN9JRVkPMqAQIp90pqz-owh2eCA\"}"

/** Genuinely signed with an unknown schema tag. */
internal const val SIGNED_WRONG_SCHEMA_CARD =
  "{\"schema\":\"popopx.business.card.v0\",\"card_id\":\"bcard_fixture_0006\"," +
    "\"card_type\":\"catalog_item\",\"merchant\":{\"service_id\":\"biz.teahouse\"," +
    "\"display_name\":\"云栖茶馆\",\"fingerprint\":\"$BUSINESS_FINGERPRINT\"}," +
    "\"fields\":{\"item_id\":\"itm_tea_01\",\"title\":\"雨前龙井\"," +
    "\"fulfillment_type\":\"physical_goods\",\"price_minor\":12800,\"currency\":\"CNY\"," +
    "\"inventory\":7},\"actions\":[" +
    "{\"action_id\":\"add_to_cart\",\"label\":\"Add to cart\"," +
    "\"endpoint\":\"/api/v1/business/cart\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":false}," +
    "{\"action_id\":\"book_slot\",\"label\":\"Book\",\"endpoint\":\"/api/v1/business/bookings\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":true}]," +
    "\"issued_at_ms\":1700000000000," +
    "\"signature\":\"DBnJQxE_RYmPlW3gFWijh3kg4tGH6VU8NAY1u00yMcvgpe_ZZIbmK_MJQT8gS4ZtyKkgPyJToOkgh7ybmYi6Bg\"}"

internal fun unhex(text: String): ByteArray {
  require(text.length % 2 == 0)
  return ByteArray(text.length / 2) { index ->
    text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
  }
}

/**
 * One `merchant_profile` identity card, signed here with a throwaway seed at test time — the shape a
 * redeem response carries and the one card type the suite constants above do not cover. The signed bytes
 * come from the same canonical writer the verifier uses, so the helper cannot drift from `decode`; what
 * a green decode proves is the binding chain, not the Python canonical-JSON agreement (the constants
 * above keep holding that end).
 */
internal class MintedMerchantProfile(
  val cardJson: String,
  val publicKeyB64Url: String,
  val fingerprintHex: String,
  val serviceId: String,
  val displayName: String,
)

internal fun mintMerchantProfile(
  serviceId: String = "biz.test",
  displayName: String = "Test Merchant",
): MintedMerchantProfile {
  val seed = ByteArray(32) { (it + 1).toByte() }
  val publicKey = checkNotNull(ed25519PublicKey(seed))
  val fingerprint = sha256Hex(publicKey)
  val body =
    "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"bcard_merchant_profile_fixture\"," +
      "\"card_type\":\"merchant_profile\",\"merchant\":{\"service_id\":\"$serviceId\"," +
      "\"display_name\":\"$displayName\",\"fingerprint\":\"$fingerprint\"}," +
      "\"fields\":{},\"actions\":[],\"issued_at_ms\":1700000000000}"
  val canonical = PopopxBusinessJson.canonicalBytes(PopopxBusinessJson.parse(body))
  val signature = checkNotNull(ed25519Sign(seed, canonical))
  val cardJson = body.dropLast(1) + ",\"signature\":\"" + base64UrlEncode(signature) + "\"}"
  return MintedMerchantProfile(
    cardJson = cardJson,
    publicKeyB64Url = base64UrlEncode(publicKey),
    fingerprintHex = fingerprint,
    serviceId = serviceId,
    displayName = displayName,
  )
}
