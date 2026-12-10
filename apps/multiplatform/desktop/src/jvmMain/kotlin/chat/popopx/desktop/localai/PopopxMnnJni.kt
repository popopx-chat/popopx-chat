package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxLocalAiSanitizer
import java.io.File

/**
 * The JNI seam to the statically linked MNN runtime (`libpopopx-mnn.dylib`).
 *
 * The library is loaded lazily and from an explicit path. A packaged app is probed in bundle
 * order — `Contents/app/resources/macos-arm64/`, `Contents/app/resources/`,
 * `Contents/Frameworks/` — then through `java.library.path`; a dev run falls through to the
 * repo's native-libs directory. Nothing is loaded until the user actually asks for a
 * built-in-model turn, so a machine that only uses Ollama never maps the weights.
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
      try {
        System.loadLibrary(LIBRARY_BASENAME)
        loaded = true
        return null
      } catch (e: Throwable) {
        attempts.add("$LIBRARY_NAME (java.library.path): ${e.message}")
      }
      loadError = attempts.joinToString("; ").ifEmpty { "libpopopx-mnn.dylib was not found" }
      return loadError
    }
  }

  private fun libraryCandidates(): List<File> =
    libraryCandidates(
      System.getProperty(RESOURCES_DIR_PROPERTY)?.let(::File),
      runCatching { File("").absoluteFile }.getOrNull(),
    )

  /**
   * Packaged candidates keep the mandated probe order: the arm64 subdir, the resources root,
   * then `Contents/Frameworks` (derived from `<app>/Contents/app/resources`). The repo-native
   * libs directory follows for dev runs.
   */
  internal fun libraryCandidates(resourcesDir: File?, start: File?): List<File> {
    val candidates = ArrayList<File>()
    if (resourcesDir != null) {
      candidates.add(File(resourcesDir, "macos-arm64/$LIBRARY_NAME"))
      candidates.add(File(resourcesDir, LIBRARY_NAME))
      resourcesDir.parentFile?.parentFile?.let { contents ->
        candidates.add(File(contents, "Frameworks/$LIBRARY_NAME"))
      }
    }
    var directory: File? = start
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
  private const val LIBRARY_BASENAME = "popopx-mnn"
  private const val RESOURCES_DIR_PROPERTY = "compose.application.resources.dir"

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
    // The Qwen3 soft switch rides on every request; idempotent, so a router that already
    // appended the marker does not get a second one.
    val request = PopopxLocalAiSanitizer.noThinkPrompt(prompt)
    val raw = runCatching { PopopxMnnJni.nativeGenerate(handle, request, maxNewTokens) }.getOrNull() ?: return null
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
     * The engine-level half of the Qwen3 guard: the shared sanitizer decides what is thinking
     * (tagged blocks, an unclosed cut-off block, an untagged monologue preamble) and what the
     * answer is. A thinking-only turn cleans to "" and the caller treats it as no answer.
     */
    fun cleanModelText(raw: String): String = PopopxLocalAiSanitizer.stripThinkingContent(raw)
  }
}
