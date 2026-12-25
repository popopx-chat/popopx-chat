package chat.popopx.common.embedded

import java.io.File

/**
 * Desktop lane: loads the host build of the same JNI bridge (same C file, same core
 * sources) so the desktop test suite exercises the real shared-core decision path.
 * The host library is produced by `tools/pecs-identity/build-host.sh`. When it is
 * absent the bridge reports [PopopxPecsIdentityVerdict.Unavailable] - the desktop app
 * itself never needs eligibility, but tests assert the fail-closed behaviour.
 */
internal object PopopxPecsIdentityJni {
  private var probed = false
  private var present = false

  fun available(): Boolean {
    if (!probed) {
      probed = true
      present = runCatching { System.load(resolveLibrary()) }.isSuccess
    }
    return present
  }

  external fun nativeEligible(publicKey: ByteArray): Int

  external fun nativeVerify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Int

  private fun resolveLibrary(): String {
    val explicit = System.getenv("POPOPX_PECS_IDENTITY_JNI")
    if (!explicit.isNullOrBlank() && File(explicit).isFile) return explicit
    val name =
      when {
        System.getProperty("os.name").lowercase().contains("mac") ->
          "libpopopx-pecs-identity.dylib"
        System.getProperty("os.name").lowercase().contains("win") ->
          "popopx-pecs-identity.dll"
        else -> "libpopopx-pecs-identity.so"
      }
    val roots =
      listOf(
        System.getProperty("user.dir"),
        File(System.getProperty("user.dir"), "../..").path,
        File(System.getProperty("user.dir"), "../../..").path,
      )
    val candidate =
      roots
        .map { File(it, "build/pecs-identity/$name") }
        .firstOrNull { it.isFile }
        ?: error("libpopopx-pecs-identity host build not found (run tools/pecs-identity/build-host.sh)")
    return candidate.path
  }
}

private object DesktopIdentityBridge : PopopxPecsIdentityBridge {
  override fun eligible(publicKey: ByteArray): PopopxPecsIdentityVerdict {
    if (!PopopxPecsIdentityJni.available()) {
      return PopopxPecsIdentityVerdict.Unavailable("host libpopopx-pecs-identity not built")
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
      return PopopxPecsVerifyVerdict.Unavailable("host libpopopx-pecs-identity not built")
    }
    val code =
      runCatching { PopopxPecsIdentityJni.nativeVerify(publicKey, message, signature) }
        .getOrElse { return PopopxPecsVerifyVerdict.Unavailable("jni call failed: ${it.javaClass.simpleName}") }
    return popopxPecsVerifyVerdictFromCode(code)
  }
}

/**
 * TEST-ONLY seam for the desktop lane: lets desktopTest simulate a missing native core
 * (fail-closed assertions) without touching the Android production lane, which has no such
 * hook. Never set this outside tests.
 */
internal var popopxPecsIdentityBridgeOverride: PopopxPecsIdentityBridge? = null

actual fun popopxPecsIdentityBridge(): PopopxPecsIdentityBridge =
  popopxPecsIdentityBridgeOverride ?: DesktopIdentityBridge
