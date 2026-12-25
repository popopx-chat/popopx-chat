package chat.popopx.common.embedded

/**
 * Strategy 2 identity eligibility and Ed25519 verification, as decided by the shared
 * PECS C core (`popopx_ed25519_public_key_eligible()` / `popopx_ed25519_verify()`,
 * popopx-embedded). Android reaches both through `libpopopx-pecs-identity` (JNI
 * marshaling only); the desktop lane loads the same library built for the host. There
 * is no second Ed25519 implementation, and no signature or point validation lives in
 * Kotlin.
 *
 * Production rule: [PopopxPecsIdentityVerdict.Unavailable] and
 * [PopopxPecsVerifyVerdict.Unavailable] are REJECTIONS with their own diagnostic. No
 * production path may fall back to BouncyCastle when the core is absent - BouncyCastle
 * stays a test oracle and diagnostics-only reference.
 */

/** Numeric values are pinned to `popopx_ed25519_key_reason_t` in pecs_crypto.h. */
enum class PopopxPecsIdentityReason(val code: Int) {
  INVALID_ARGUMENT(1),
  INVALID_LENGTH(2),
  NON_CANONICAL(3),
  INVALID_POINT(4),
  IDENTITY(5),
  SMALL_ORDER(6),
  NOT_PRIME_ORDER(7),
  INTERNAL(8),
  ;

  companion object {
    fun of(code: Int): PopopxPecsIdentityReason? = entries.firstOrNull { it.code == code }
  }
}

sealed interface PopopxPecsIdentityVerdict {
  data object Eligible : PopopxPecsIdentityVerdict

  data class Ineligible(val reason: PopopxPecsIdentityReason) : PopopxPecsIdentityVerdict

  /** The shared core could not be reached; production treats this as rejection. */
  data class Unavailable(val detail: String) : PopopxPecsIdentityVerdict
}

/** The shared core's signature decision; [Unavailable] is a rejection (fail closed). */
sealed interface PopopxPecsVerifyVerdict {
  data object Valid : PopopxPecsVerifyVerdict

  data object Invalid : PopopxPecsVerifyVerdict

  data class Unavailable(val detail: String) : PopopxPecsVerifyVerdict
}

interface PopopxPecsIdentityBridge {
  fun eligible(publicKey: ByteArray): PopopxPecsIdentityVerdict

  fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): PopopxPecsVerifyVerdict
}

expect fun popopxPecsIdentityBridge(): PopopxPecsIdentityBridge

/** The app-wide identity-eligibility authority; all gates call this. */
fun popopxPecsIdentityEligible(publicKey: ByteArray): PopopxPecsIdentityVerdict =
  popopxPecsIdentityBridge().eligible(publicKey)

/**
 * The app-wide Ed25519 verifier; every PECS signature decision calls this. [publicKey]
 * must already have passed [popopxPecsIdentityEligible] - the pipeline order is the
 * caller's contract, exactly as in the C core.
 */
fun popopxPecsEd25519Verify(
  publicKey: ByteArray,
  message: ByteArray,
  signature: ByteArray,
): PopopxPecsVerifyVerdict = popopxPecsIdentityBridge().verify(publicKey, message, signature)

/**
 * The JNI return contract, shared by both platform lanes:
 * 0 = eligible, 1..8 = ineligible reason, anything else = marshaling failure.
 */
internal fun popopxPecsIdentityVerdictFromCode(code: Int): PopopxPecsIdentityVerdict =
  when (code) {
    0 -> PopopxPecsIdentityVerdict.Eligible
    else -> {
      val reason = PopopxPecsIdentityReason.of(code)
      if (reason != null) {
        PopopxPecsIdentityVerdict.Ineligible(reason)
      } else {
        PopopxPecsIdentityVerdict.Unavailable("jni rc=$code")
      }
    }
  }

/** The nativeVerify contract: 0 = valid, 1 = rejected, anything else = marshaling failure. */
internal fun popopxPecsVerifyVerdictFromCode(code: Int): PopopxPecsVerifyVerdict =
  when (code) {
    0 -> PopopxPecsVerifyVerdict.Valid
    1 -> PopopxPecsVerifyVerdict.Invalid
    else -> PopopxPecsVerifyVerdict.Unavailable("jni rc=$code")
  }
