package chat.popopx.common.commerce

import chat.popopx.common.crypto.base64Decode
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Play's local receipt check, the JVM half of `GooglePlayBillingManager`'s trust boundary.
 *
 * Play signs every settled purchase's `originalJson` with the app's license key (RSA, SHA-1), and the
 * signature rides along on the `Purchase`. The public half of that key is published on the Play
 * Console, so verifying here needs no server, no account and no secret — it only answers "Google
 * minted this receipt", which is exactly what an app that credits goods offline can honestly check.
 * A tampered `originalJson` or a signature from any other key fails.
 *
 * The key is injected per build (`-Ppopopx.playLicensePublicKey`, Base64 of the RSA
 * SubjectPublicKeyInfo the console prints) so the production key does not live in the tree. An empty
 * key is the unconfigured state: everything is refused, and the caller must never grow a fallback
 * that trusts an unverifiable receipt.
 */
object PopopxPlayPurchaseVerifier {
  /**
   * True only for a well-formed key, a well-formed signature, and a signature that verifies over the
   * exact JSON bytes. Every failure — blank input, bad Base64, a non-RSA key, a wrong signature —
   * answers the same false, so no caller can tell "forged" apart from "misconfigured" and treat one
   * of them leniently.
   */
  fun verify(licensePublicKeyBase64: String, originalJson: String, signatureBase64: String): Boolean {
    if (licensePublicKeyBase64.isEmpty() || originalJson.isEmpty() || signatureBase64.isEmpty()) return false
    val keyBytes = base64Decode(licensePublicKeyBase64) ?: return false
    val signature = base64Decode(signatureBase64) ?: return false
    return try {
      val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes))
      val verifier = Signature.getInstance("SHA1withRSA")
      verifier.initVerify(publicKey)
      verifier.update(originalJson.encodeToByteArray())
      verifier.verify(signature)
    } catch (e: Exception) {
      false
    }
  }
}
