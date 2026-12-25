package chat.popopx.common.embedded

/**
 * Android lane: `libpopopx-pecs-identity.so` is compiled by the app's CMake from the
 * popopx-embedded sources (no prebuilt blob, no empty shell). Loading is probed once;
 * a missing library surfaces as [PopopxPecsIdentityVerdict.Unavailable] and every
 * production gate fails closed.
 */
internal object PopopxPecsIdentityJni {
  private var probed = false
  private var present = false

  fun available(): Boolean {
    if (!probed) {
      probed = true
      present =
        runCatching { System.loadLibrary(PECS_IDENTITY_LIBRARY) }.isSuccess
    }
    return present
  }

  external fun nativeEligible(publicKey: ByteArray): Int

  external fun nativeVerify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Int

  private const val PECS_IDENTITY_LIBRARY = "popopx-pecs-identity"
}

private object AndroidIdentityBridge : PopopxPecsIdentityBridge {
  override fun eligible(publicKey: ByteArray): PopopxPecsIdentityVerdict {
    if (!PopopxPecsIdentityJni.available()) {
      return PopopxPecsIdentityVerdict.Unavailable("libpopopx-pecs-identity.so not packaged")
    }
    val code =
      runCatching { PopopxPecsIdentityJni.nativeEligible(publicKey) }
        .getOrElse { return PopopxPecsIdentityVerdict.Unavailable("jni call failed: ${it.javaClass.simpleName}") }
    return popopxPecsIdentityVerdictFromCode(code)
  }

  override fun verify(
    publicKey: ByteArray,
    message: ByteArray,
    signature: ByteArray,
  ): PopopxPecsVerifyVerdict {
    if (!PopopxPecsIdentityJni.available()) {
      return PopopxPecsVerifyVerdict.Unavailable("libpopopx-pecs-identity.so not packaged")
    }
    val code =
      runCatching { PopopxPecsIdentityJni.nativeVerify(publicKey, message, signature) }
        .getOrElse { return PopopxPecsVerifyVerdict.Unavailable("jni call failed: ${it.javaClass.simpleName}") }
    return popopxPecsVerifyVerdictFromCode(code)
  }
}

actual fun popopxPecsIdentityBridge(): PopopxPecsIdentityBridge = AndroidIdentityBridge
