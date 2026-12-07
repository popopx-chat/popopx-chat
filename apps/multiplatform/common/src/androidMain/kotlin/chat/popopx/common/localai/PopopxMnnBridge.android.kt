package chat.popopx.common.localai

/**
 * JNI seam for `libpopopx-mnn.so`, the same guarded-load pattern as the cactus shim: the library
 * is gitignored and produced by `scripts/android/build-mnn-android.sh`, so a rules-only APK must
 * probe ONCE and report unavailable instead of throwing from a class initializer.
 *
 * The handle model (create → generate* → release) makes the native side's lifetime explicit:
 * `create` loads the LLM from the decrypted working directory, and every later call is dropped
 * after a release, so a racing 30-second reclaimer can never touch freed weights.
 *
 * The MNN 3.6.2 config contract ([PopopxMnnLlmConfig]) is resolved HERE, before the call: the
 * native shim receives an already-normalised directory and the exact JSON to merge, because the
 * gradle build never compiles the shim and this is the only place the construction can be tested.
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

  fun create(modelDirectory: String, configJson: String): Long =
    if (!available()) 0L else runCatching { nativeCreate(modelDirectory, configJson) }.getOrDefault(0L)

  fun generate(handle: Long, prompt: String, maxTokens: Int): String? =
    if (handle == 0L) null else runCatching { nativeGenerate(handle, prompt, maxTokens) }.getOrNull()

  fun reset(handle: Long) {
    if (handle != 0L) runCatching { nativeReset(handle) }
  }

  fun release(handle: Long) {
    if (handle != 0L) runCatching { nativeRelease(handle) }
  }

  private external fun nativeCreate(modelDirectory: String, configJson: String): Long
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
    val directory = PopopxMnnLlmConfig.normalizedDirectory(modelDirectory)
    if (directory.isEmpty()) return false
    // Hardware first, CPU floor: MNN builds the backend during load(), so one create() call is
    // one attempt and the first backend that loads wins (the desktop metal→cpu retry, generalised).
    for (backend in PopopxMnnLlmConfig.BACKENDS) {
      val created = PopopxMnnJni.create(directory, PopopxMnnLlmConfig.configJson(directory, backend))
      if (created != 0L) {
        handle = created
        return true
      }
    }
    return false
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
