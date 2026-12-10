package chat.popopx.desktop.localai

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Contract probes for the native `set_config` assembly in `popopx_mnn_jni.cpp` — the half of the
 * load path no JVM test can execute without weights. The runtime is a build artifact, so the
 * source that produces it is what these assertions pin: the trailing-slash base directory (MNN
 * concatenates file names onto the path without a separator), the dynamic `tokenizer.mtok`
 * detection with its `tokenizer.txt` fallback, and the thinking guard on both backends.
 */
class PopopxMnnConfigContractTest {
  private fun jniSource(): String {
    val candidates = listOf(
      File("../common/src/commonMain/cpp/desktop/mnn/popopx_mnn_jni.cpp"),
      File("common/src/commonMain/cpp/desktop/mnn/popopx_mnn_jni.cpp"),
      File("apps/multiplatform/common/src/commonMain/cpp/desktop/mnn/popopx_mnn_jni.cpp"),
      File("src/commonMain/cpp/desktop/mnn/popopx_mnn_jni.cpp"),
    )
    val text = candidates.firstOrNull { it.isFile }?.readText()
      ?: error("popopx_mnn_jni.cpp not found from ${File("").absolutePath}")
    // Absence assertions must not be satisfied by the prose that explains them.
    return text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")
  }

  @Test
  fun theProbedSourceIsTheRealJniBridge() {
    val source = jniSource()
    assertTrue(source.contains("Java_chat_popopx_desktop_localai_PopopxMnnJni_nativeCreate"), "wrong file read")
    assertTrue(source.contains("#include <llm/llm.hpp>"), "the bridge must bind the MNN LLM runtime")
  }

  @Test
  fun theBaseDirectoryAlwaysEndsWithASlash() {
    assertTrue(
      jniSource().contains("if (!base.empty() && base.back() != '/') base += '/';"),
      "LlmConfig concatenates file names onto the base without a separator",
    )
  }

  @Test
  fun theTokenizerIsDetectedAtConfigTimeWithItsFallback() {
    val source = jniSource()
    assertTrue(
      source.contains("(base + \"tokenizer.mtok\").c_str(), R_OK) == 0"),
      "the package directory is probed for tokenizer.mtok before the config is built",
    )
    assertTrue(
      source.contains("== 0 ? \"tokenizer.mtok\""),
      "the probe must select the file, not a hardcoded name",
    )
    assertTrue(source.contains(": \"tokenizer.txt\""), "a package without tokenizer.mtok falls back to tokenizer.txt")
    assertTrue(source.contains("tokenizer_file"), "the chosen name must be merged into set_config explicitly")
  }

  @Test
  fun bothBackendsCarryTheTokenizerAndTheThinkingGuard() {
    val source = jniSource()
    assertEquals(2, source.split("tokenizerEntry + thinkingGuardEntry").size - 1, "metal and cpu configs share both entries")
    assertEquals(2, source.split("->set_config(").size - 1, "each backend attempt configures the runtime once")
    assertTrue(
      source.contains("""\"jinja\":{\"context\":{\"enable_thinking\":false}},"""),
      "the config-layer thinking guard every Qwen turn relies on",
    )
    assertEquals(2, source.split("createLLM(base)").size - 1, "both attempts open the normalized base directory")
  }
}
