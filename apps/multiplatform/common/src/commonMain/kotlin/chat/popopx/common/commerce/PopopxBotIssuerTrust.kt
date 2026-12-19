package chat.popopx.common.commerce

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.crypto.sha256

/**
 * The trusted-issuer registry for `popopx-chat-BTCPay` purchase receipts: the signing keys the app recognises as
 * the official online signer's, plus the 16-hex-char fingerprint the bot's `keygen` prints for each of them
 * (`bot/src/tools/keygen.ts`: SHA-256 over the x9.63 point, first 8 digest bytes as hex).
 *
 * ### What membership means — and deliberately does not
 * This is an identity annotation, not a root of trust and not a validity shortcut. A receipt is still checked
 * with [PopopxCommerceSignature.verify] against the key it carries; membership only answers "is this the official
 * issuer", so the receipt card can mark the official signer and a support conversation can match a fingerprint.
 * An unlisted key is **not** refused: receipts delivered by earlier deployments and by self-hosted bots keep
 * verifying exactly as before, which is the backward-compatibility promise this registry must never break. In
 * particular, carrying [OFFICIAL_ISSUER_PUBLIC_KEY_BASE64URL] does not make a foreign signature pass.
 *
 * ### Rotation
 * The list is append-only across releases: rotating the bot's signer appends the new key (published together
 * with its fingerprint) and keeps the previous ones until no receipt signed by them can still be in a chat.
 * Never replace an entry to "rotate" — that silently turns old receipts into red cards.
 */
object PopopxBotIssuerTrust {
  /**
   * The online `popopx-chat-BTCPay` production receipt signer, x9.63 uncompressed P-256 point as unpadded
   * base64url — the `e=` value its receipts carry.
   */
  const val OFFICIAL_ISSUER_PUBLIC_KEY_BASE64URL =
    "BHZHlz4U64c_7ob5GsSZEdVjD8PaJVsLh9KiJVm4VFZFHpbfH9UPNTGq-Zuw0H9V7wBd6zFhRvUEc4uK5nlLWJ4"

  /** [OFFICIAL_ISSUER_PUBLIC_KEY_BASE64URL]'s fingerprint, formatted exactly as the bot's `keygen` prints it. */
  const val OFFICIAL_ISSUER_FINGERPRINT = "5bd044af12db9ce1"

  /** Every key recognised as a purchase-receipt signer; official first, append-only (see the KDoc above). */
  val trustedIssuerPublicKeysBase64URL: List<String> = listOf(OFFICIAL_ISSUER_PUBLIC_KEY_BASE64URL)

  fun isTrustedIssuer(publicKeyBase64URL: String): Boolean =
    publicKeyBase64URL in trustedIssuerPublicKeysBase64URL

  /** The fingerprint `keygen` would print for [publicKeyBase64URL], or null when the text is not base64url. */
  fun fingerprint(publicKeyBase64URL: String): String? =
    base64UrlDecode(publicKeyBase64URL)?.let { hexEncode(sha256(it)).substring(0, 16) }
}
