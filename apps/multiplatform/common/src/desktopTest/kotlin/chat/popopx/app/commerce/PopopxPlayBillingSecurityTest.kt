package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.commerce.PopopxPlayPurchaseVerifier
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The local trust boundary of the Play channel: the store signs `originalJson` with the Play license key, and this
// build refuses every receipt whose exact bytes fail that signature before any token is cached, credited,
// acknowledged or consumed. These tests pin the four refusals the verifier exists for — tampered payload, a
// signature from a foreign key, the shipped-empty key, malformed material — and the one acceptance.
class PopopxPlayBillingSecurityTest {
  private val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
  private val otherKeyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
  private val licenseKeyBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)

  private val originalJson =
    """{"orderId":"GPA.0000-0000-0000-00001","productId":"com.popopx.credits.100","purchaseState":0,"purchaseToken":"token.1"}"""

  private fun signatureFor(json: String, pair: KeyPair = keyPair): String {
    val signer = Signature.getInstance("SHA1withRSA")
    signer.initSign(pair.private)
    signer.update(json.encodeToByteArray())
    return Base64.getEncoder().encodeToString(signer.sign())
  }

  @Test
  fun aReceiptSignedByTheLicenseKeyVerifies() {
    assertTrue(PopopxPlayPurchaseVerifier.verify(licenseKeyBase64, originalJson, signatureFor(originalJson)))
  }

  @Test
  fun aTamperedPayloadIsRefused() {
    val signature = signatureFor(originalJson)
    // Same signature, different bytes: the purchase now names the 2000-credit tier.
    val tampered = originalJson.replace("com.popopx.credits.100", "com.popopx.credits.2000")
    assertFalse(PopopxPlayPurchaseVerifier.verify(licenseKeyBase64, tampered, signature))
  }

  @Test
  fun aSignatureFromAForeignKeyIsRefused() {
    // The attacker signs their own receipt with their own key: right shape, wrong origin.
    assertFalse(PopopxPlayPurchaseVerifier.verify(licenseKeyBase64, originalJson, signatureFor(originalJson, otherKeyPair)))
  }

  @Test
  fun anUnconfiguredKeyRefusesEveryReceipt() {
    // The shipped default when no license key is injected: nothing can verify, so purchases are refused rather
    // than trusted unverified.
    assertFalse(PopopxPlayPurchaseVerifier.verify("", originalJson, signatureFor(originalJson)))
  }

  @Test
  fun malformedMaterialAnswersFalseInsteadOfThrowing() {
    assertFalse(PopopxPlayPurchaseVerifier.verify(licenseKeyBase64, originalJson, "not-base64!!"))
    assertFalse(PopopxPlayPurchaseVerifier.verify("bm90LWEta2V5", originalJson, signatureFor(originalJson)))
    assertFalse(PopopxPlayPurchaseVerifier.verify(licenseKeyBase64, "", signatureFor(originalJson)))
    assertFalse(PopopxPlayPurchaseVerifier.verify(licenseKeyBase64, originalJson, ""))
  }

  @Test
  fun theProductWhitelistAdmitsOnlyTheSevenSkus() {
    assertEquals(7, PopopxBillingSku.entries.size)
    for (sku in PopopxBillingSku.entries) {
      assertEquals(sku, PopopxBillingSku.fromProductId(sku.productId))
    }
    assertNull(PopopxBillingSku.fromProductId("com.popopx.credits.999999"))
    assertNull(PopopxBillingSku.fromProductId("com.popopx.badge.node.lifetime"))
    assertNull(PopopxBillingSku.fromProductId(""))
  }
}
