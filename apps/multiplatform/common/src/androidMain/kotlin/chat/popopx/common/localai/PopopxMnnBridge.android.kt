package chat.popopx.common.localai

/**
 * JNI seam for `libpopopx-mnn.so`, the same guarded-load pattern as the cactus shim: the library
 * is gitignored and produced by `scripts/android/build-mnn-android.sh`, so a rules-only APK must
 * probe ONCE and report unavailable instead of throwing from a class initializer.
 *
 * The handle model (create → generate* → release) makes the native side's lifetime explicit:
 * `create` loads the LLM from `config.json` in the decrypted working directory, and every later
 * call is dropped after a release, so a racing 30-second reclaimer can never touch freed weights.
 */
internal object PopopxMnnJni {
  private var probed = false
  private var present = false

  fun available(): Boolean {
    if (!probed) {
      probed = true
      present = runCatching { System.loadLibrary(MNN_JNI_LIBRARY) }.isSuccess
    }
    return present
  }

  fun create(modelDirectory: String): Long =
    if (!available()) 0L else runCatching { nativeCreate(modelDirectory) }.getOrDefault(0L)

  fun generate(handle: Long, prompt: String, maxTokens: Int): String? =
    if (handle == 0L) null else runCatching { nativeGenerate(handle, prompt, maxTokens) }.getOrNull()

  fun reset(handle: Long) {
    if (handle != 0L) runCatching { nativeReset(handle) }
  }

  fun release(handle: Long) {
    if (handle != 0L) runCatching { nativeRelease(handle) }
  }

  private external fun nativeCreate(modelDirectory: String): Long
  private external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int): String?
  private external fun nativeReset(handle: Long)
  private external fun nativeRelease(handle: Long)

  private const val MNN_JNI_LIBRARY = "popopx-mnn"
}

private class PopopxMnnJniBridge : PopopxMnnNativeBridge {
  private var handle: Long = 0L

  override val available: Boolean get() = PopopxMnnJni.available()

  override fun load(modelDirectory: String): Boolean {
    release()
    val created = PopopxMnnJni.create(modelDirectory)
    handle = created
    return created != 0L
  }

  override fun generate(prompt: String, maxTokens: Int): String? =
    PopopxMnnJni.generate(handle, prompt, maxTokens)

  override fun reset() {
    PopopxMnnJni.reset(handle)
  }

  override fun release() {
    PopopxMnnJni.release(handle)
    handle = 0L
  }
}

private val androidMnnBridge: PopopxMnnNativeBridge = PopopxMnnJniBridge()

actual fun popopxMnnNativeBridge(): PopopxMnnNativeBridge = androidMnnBridge
