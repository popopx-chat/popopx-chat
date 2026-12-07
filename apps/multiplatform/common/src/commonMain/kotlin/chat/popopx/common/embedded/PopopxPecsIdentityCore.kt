package chat.popopx.common.embedded

/**
 * Strategy 2 identity eligibility, as decided by the shared PECS C core
 * (`popopx_ed25519_public_key_eligible()`, popopx-embedded). Android reaches it through
 * `libpopopx-pecs-identity` (JNI marshaling only); the desktop lane loads the same
 * library built for the host. There is no second Ed25519 implementation, and no point
 * validation lives in Kotlin.
 *
 * Production rule: [PopopxPecsIdentityVerdict.Unavailable] is a REJECTION with its own
 * diagnostic. No production path may fall back to BouncyCastle when the core is absent -
 * BouncyCastle stays a test oracle and diagnostics-only reference.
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

interface PopopxPecsIdentityBridge {
  fun eligible(publicKey: ByteArray): PopopxPecsIdentityVerdict
}

expect fun popopxPecsIdentityBridge(): PopopxPecsIdentityBridge

/** The app-wide identity-eligibility authority; all gates call this. */
fun popopxPecsIdentityEligible(publicKey: ByteArray): PopopxPecsIdentityVerdict =
  popopxPecsIdentityBridge().eligible(publicKey)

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
