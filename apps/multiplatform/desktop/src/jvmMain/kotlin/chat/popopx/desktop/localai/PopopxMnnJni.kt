package chat.popopx.desktop.localai

import java.io.File

/**
 * The JNI seam to the statically linked MNN runtime (`libpopopx-mnn.dylib`).
 *
 * The library is loaded lazily and from an explicit path: a packaged app carries it in
 * `Contents/app/resources` (the `compose.application.resources.dir` property), and a dev run
 * finds it through the repo's native-libs directory. Nothing is loaded until the user actually
 * asks for a built-in-model turn, so a machine that only uses Ollama never maps the weights.
 */
object PopopxMnnJni {
  @Volatile private var loaded = false
  @Volatile private var loadError: String? = null

  val available: Boolean get() = ensureLoaded() == null

  val error: String? get() = if (ensureLoaded() == null) null else loadError

  /** Null on success, otherwise a message for the settings page. */
  fun ensureLoaded(): String? {
    if (loaded) return null
    synchronized(this) {
      if (loaded) return null
      loadError?.let { return it }
      val attempts = ArrayList<String>()
      for (candidate in libraryCandidates()) {
        try {
          System.load(candidate.absolutePath)
          loaded = true
          return null
        } catch (e: Throwable) {
          attempts.add("${candidate.name}: ${e.message}")
        }
      }
      loadError = attempts.joinToString("; ").ifEmpty { "libpopopx-mnn.dylib was not found" }
      return loadError
    }
  }

  private fun libraryCandidates(): List<File> {
    val candidates = ArrayList<File>()
    System.getProperty("compose.application.resources.dir")?.let { resources ->
      candidates.add(File(resources, LIBRARY_NAME))
    }
    var directory: File? = runCatching { File("").absoluteFile }.getOrNull()
    var depth = 0
    while (directory != null && depth < 8) {
      for (relative in REPO_PATHS) {
        val candidate = File(directory, relative)
        if (candidate.isFile) candidates.add(candidate)
      }
      directory = directory.parentFile
      depth++
    }
    return candidates
  }

  // Implemented in `common/src/commonMain/cpp/desktop/mnn/popopx_mnn_jni.cpp`.

  /** Loads a model directory; returns a handle, or 0 with [nativeLastError] set. */
  external fun nativeCreate(modelDir: String, threads: Int): Long

  /** Blocking generation. Returns the text, or an empty string with [nativeLastError] set. */
  external fun nativeGenerate(handle: Long, prompt: String, maxNewTokens: Int): String

  external fun nativeRelease(handle: Long)

  external fun nativeLastError(): String

  private const val LIBRARY_NAME = "libpopopx-mnn.dylib"

  private val REPO_PATHS = listOf(
    "common/src/commonMain/cpp/desktop/libs/mac-aarch64/$LIBRARY_NAME",
    "apps/multiplatform/common/src/commonMain/cpp/desktop/libs/mac-aarch64/$LIBRARY_NAME",
  )
}

/**
 * One loaded built-in model. Generation is serialized: the runtime is not re-entrant, and two
 * simultaneous turns would compete for the same KV cache.
 */
class PopopxMnnEngine {
  private var handle = 0L
  var loadedModelId: String? = null
    private set

  val isLoaded: Boolean get() = handle != 0L

  @Synchronized
  fun load(modelId: String, modelDir: File, threads: Int = 4): Boolean {
    if (handle != 0L && loadedModelId == modelId) return true
    release()
    if (PopopxMnnJni.ensureLoaded() != null) return false
    val created = runCatching { PopopxMnnJni.nativeCreate(modelDir.absolutePath, threads) }.getOrDefault(0L)
    if (created == 0L) return false
    handle = created
    loadedModelId = modelId
    return true
  }

  @Synchronized
  fun generate(prompt: String, maxNewTokens: Int = 320): String? {
    if (handle == 0L) return null
    val raw = runCatching { PopopxMnnJni.nativeGenerate(handle, prompt, maxNewTokens) }.getOrNull() ?: return null
    return cleanModelText(raw).takeIf { it.isNotBlank() }
  }

  @Synchronized
  fun release() {
    if (handle != 0L) {
      runCatching { PopopxMnnJni.nativeRelease(handle) }
      handle = 0L
      loadedModelId = null
    }
  }

  companion object {
    /**
     * Qwen3 can wrap its answer in a thinking block; the user asked for the brief, not the
     * monologue. Control tags are stripped for the same reason.
     */
    fun cleanModelText(raw: String): String {
      var text = raw.replace(Regex("(?s) thinking.*?</think>"), "")
      text = text.replace(Regex("(?s)  thinking.*? response"), "")
      text = text.replace("<|im_end|>", "").replace("<|endoftext|>", "").replace("<|im_start|>", "")
      return text.trim()
    }
  }
}
