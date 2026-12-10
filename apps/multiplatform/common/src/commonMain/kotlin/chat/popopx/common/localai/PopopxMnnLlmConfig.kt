package chat.popopx.common.localai

import java.io.File

/**
 * The MNN 3.6.2 `LlmConfig` contract, ported from the desktop round (`8a790e59e`) where it was
 * measured against a real 1.7B model under Metal:
 *
 *  1. **The trailing slash is load-bearing.** `LlmConfig` treats the path it is handed as a base
 *     directory and concatenates file names onto it without inserting a separator; without the
 *     slash the engine looks for "...qwen3-1.7b-int4llm.mnn" and fails with "file not found".
 *  2. **The tokenizer entry must be merged via `set_config`.** The catalog models ship
 *     `tokenizer.mtok`, while MNN's default key names `tokenizer.txt`; the override is applied
 *     only when the file is actually there, so a catalog that switches formats later still loads.
 *  3. **Qwen3 thinking is disabled at the template level.** `set_config` merges this JSON into
 *     the model's own config, and the Qwen3 chat template checks
 *     `enable_thinking is defined and enable_thinking is false` — the same jinja-context switch
 *     the iOS bridge pins. Without it the template emits its reasoning branch, which on device
 *     (2026-12-10, iOS lane) leaked "Okay, let's see…" drafting talk ahead of the answer.
 *
 * This lives on the JVM side rather than only inside the JNI shim for one reason: the gradle
 * build never compiles the native shim, so this is the only form of the construction a unit test
 * can pin. The Android bridge resolves the directory and JSON through here and hands them to the
 * JNI, which still re-checks the slash defensively — normalisation is idempotent.
 */
object PopopxMnnLlmConfig {
  /** Backend attempts, strongest hardware first with a guaranteed CPU floor. */
  val BACKENDS: List<String> = listOf("vulkan", "opencl", "cpu")

  fun normalizedDirectory(modelDirectory: String): String =
    when {
      modelDirectory.isEmpty() || modelDirectory.endsWith("/") -> modelDirectory
      else -> "$modelDirectory/"
    }

  /** `tokenizer.mtok` when the installed model actually carries it; MNN's default otherwise. */
  fun tokenizerFile(directoryWithSlash: String): String =
    if (directoryWithSlash.isNotEmpty() && File(directoryWithSlash + TOKENIZER_MTOK).canRead()) {
      TOKENIZER_MTOK
    } else {
      TOKENIZER_TXT
    }

  /** The exact JSON merged into the model's runtime config before `load()` (the desktop shape). */
  fun configJson(directoryWithSlash: String, backend: String): String =
    """{"tokenizer_file":"${tokenizerFile(directoryWithSlash)}","backend_type":"$backend",""" +
      """"jinja":{"context":{"enable_thinking":false}}}"""

  private const val TOKENIZER_MTOK = "tokenizer.mtok"
  private const val TOKENIZER_TXT = "tokenizer.txt"
}
