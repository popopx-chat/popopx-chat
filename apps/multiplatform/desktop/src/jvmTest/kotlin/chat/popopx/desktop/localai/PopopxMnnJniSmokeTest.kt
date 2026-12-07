package chat.popopx.desktop.localai

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Binds the real `libpopopx-mnn.dylib` through the app's own loader. The library is a build
 * artifact (`scripts/desktop/build-mnn-mac.sh`); hosts that never built it skip instead of
 * pretending. The end-to-end generation case is opt-in via `POPOPX_MNN_E2E_MODEL_DIR` so the
 * regular suite never needs the 1.1 GB weights.
 */
class PopopxMnnJniSmokeTest {
  private fun dylibOnDisk(): File? {
    var dir: File? = File("").absoluteFile
    var depth = 0
    while (dir != null && depth < 8) {
      for (relative in listOf(
        "common/src/commonMain/cpp/desktop/libs/mac-aarch64/libpopopx-mnn.dylib",
        "apps/multiplatform/common/src/commonMain/cpp/desktop/libs/mac-aarch64/libpopopx-mnn.dylib",
      )) {
        val candidate = File(dir, relative)
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
      depth++
    }
    return null
  }

  @Test
  fun loaderResolvesThePackagedLibrary() {
    assumeTrue("libpopopx-mnn.dylib not built on this host", dylibOnDisk() != null)
    assertNull(PopopxMnnJni.ensureLoaded(), "the repo candidate must load: ${PopopxMnnJni.error}")
  }

  @Test
  fun missingModelDirectoryFailsCleanly() {
    assumeTrue("libpopopx-mnn.dylib not built on this host", dylibOnDisk() != null)
    assumeTrue("library unavailable", PopopxMnnJni.ensureLoaded() == null)
    val engine = PopopxMnnEngine()
    val bogus = kotlin.io.path.createTempDirectory("popopx-mnn-bogus").toFile()
    try {
      assertFalse(engine.load("bogus", bogus), "no model files must not produce a handle")
      assertTrue(PopopxMnnJni.nativeLastError().isNotBlank(), "the failure must carry a reason")
    } finally {
      engine.release()
      bogus.deleteRecursively()
    }
  }

  @Test
  fun generatesWithARealModelWhenAsked() {
    val modelPath = System.getenv("POPOPX_MNN_E2E_MODEL_DIR")
    assumeTrue("POPOPX_MNN_E2E_MODEL_DIR not set", modelPath != null && File(modelPath).isDirectory)
    assumeTrue("library unavailable", PopopxMnnJni.ensureLoaded() == null)
    val engine = PopopxMnnEngine()
    try {
      assertTrue(
        engine.load("qwen3-1.7b-int4", File(modelPath)),
        "model load failed: ${PopopxMnnJni.nativeLastError()}",
      )
      val text = engine.generate("用一句话介绍你自己。", 96)
      assertNotNull(text, "generation returned nothing: ${PopopxMnnJni.nativeLastError()}")
      assertTrue(text.isNotBlank())
      println("MNN_E2E_TEXT: $text")
    } finally {
      engine.release()
    }
  }
}
