package chat.popopx.common.embedded

import chat.popopx.common.crypto.ED25519_PRIVATE_BYTES
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.eco.PopopxEcoSecrets
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

/**
 * The owner key of the PECS key hierarchy (`docs-en.ts` "Key hierarchy": *Owner key (Ed25519) —
 * phone secure element, long-lived*). This is the one secret the embedded wallet adds: a 32-byte
 * Ed25519 seed, generated on first use with the platform CSPRNG and sealed at rest by the same
 * Keystore AES-GCM [chat.popopx.common.platform.cryptor] the commerce ledger uses (the plaintext
 * handed to the cipher is the seed's hex, which survives the text-only API losslessly).
 *
 * Minting is write-once and fail-closed, mirroring `PopopxCommerceSignature.signingScalar()`:
 * the candidate is validated by deriving its public key before it is stored, the stored slot is
 * read back, and any failure returns null instead of continuing with a throwaway key. A slot that
 * exists but no longer decodes to a usable seed also returns null — silently minting a
 * replacement would invalidate every grant the owner has already issued without anyone noticing.
 */
object PopopxPecsOwnerKey {
  private const val ACCOUNT = "popopx.pecs.owner-seed"

  /** Load the owner seed, minting it on the very first call. Null = no usable owner key. */
  fun seed(defaults: Settings = settings): ByteArray? {
    val stored = PopopxEcoSecrets.read(ACCOUNT, defaults)
    if (stored != null) {
      return if (stored.size == ED25519_PRIVATE_BYTES && ed25519PublicKey(stored) != null) stored else null
    }
    val candidate = randomBytes(ED25519_PRIVATE_BYTES)
    ed25519PublicKey(candidate) ?: return null
    if (!PopopxEcoSecrets.write(candidate, ACCOUNT, defaults)) return null
    val readBack = PopopxEcoSecrets.read(ACCOUNT, defaults) ?: return null
    return if (readBack.contentEquals(candidate)) readBack else null
  }

  fun publicKey(seed: ByteArray): ByteArray? {
    val public = ed25519PublicKey(seed) ?: return null
    // Strategy 2 (`popopx_init` semantics): an ineligible local identity fails closed.
    return if (popopxPecsIdentityEligible(public) is PopopxPecsIdentityVerdict.Eligible) public else null
  }
}
