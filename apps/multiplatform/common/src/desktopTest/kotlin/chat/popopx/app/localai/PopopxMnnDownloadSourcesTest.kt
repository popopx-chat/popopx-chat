package chat.popopx.app.localai

import chat.popopx.common.localai.POPOPX_MNN_MIRROR_HOST
import chat.popopx.common.localai.PopopxMnnCatalogVerifier
import chat.popopx.common.localai.popopxMnnDownloadSources
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round F pins the two halves of the download-failure repair that are pure decisions:
 *
 *  1. The source walk: a Hugging Face URL gains exactly one mirror twin (hf-mirror.com, same
 *     path and query), every other host stays single-source, and the shipped catalog's own URLs
 *     all resolve that way — so the fallback cannot silently cover zero files.
 *  2. The view wiring: a failed row must say Retry (not flip back to an indistinguishable
 *     Download) and the two new reason classes must reach their localized strings.
 */
class PopopxMnnDownloadSourcesTest {

  @Test
  fun huggingFaceUrlsGainTheMirrorTwinWithTheSamePath() {
    assertEquals(
      listOf(
        "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/llm.mnn.weight",
        "https://hf-mirror.com/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/llm.mnn.weight",
      ),
      popopxMnnDownloadSources("https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/llm.mnn.weight"),
    )
    assertEquals(
      listOf("https://huggingface.co/x?download=true", "https://hf-mirror.com/x?download=true"),
      popopxMnnDownloadSources("https://huggingface.co/x?download=true"),
      "the query string must survive the host swap",
    )
  }

  @Test
  fun everyOtherHostIsTheOnlySource() {
    assertEquals(
      listOf("https://xftp1.example.invalid/model/config.json"),
      popopxMnnDownloadSources("https://xftp1.example.invalid/model/config.json"),
    )
    assertEquals(
      listOf("https://huggingface.co.example.org/a"),
      popopxMnnDownloadSources("https://huggingface.co.example.org/a"),
      "a lookalike host is not the primary and gains no mirror",
    )
  }

  @Test
  fun theEmbeddedCatalogResolvesToThePrimaryPlusTheMirrorForEveryFile() {
    val files = PopopxMnnCatalogVerifier().verify().getOrThrow().flatMap { it.files }
    assertEquals(10, files.size, "2 models × 5 files — the shape the containment proof ran against")
    for (file in files) {
      val sources = popopxMnnDownloadSources(file.url)
      assertEquals(2, sources.size, file.url)
      assertEquals(file.url, sources.first(), file.url)
      assertTrue(sources[1].startsWith("https://$POPOPX_MNN_MIRROR_HOST/"), file.url)
      assertEquals(
        file.url.removePrefix("https://huggingface.co"),
        sources[1].removePrefix("https://$POPOPX_MNN_MIRROR_HOST"),
        "the mirror must be asked for the identical path: ${file.url}",
      )
    }
  }

  @Test
  fun theTransportWaitsTenSecondsBeforeAbandoningAPrimary() {
    val src = sources("common/src/commonMain/kotlin/chat/popopx/common/localai/PopopxMnnDownloader.kt")
    assertTrue(
      "connectTimeoutMs: Int = 10_000" in src,
      "the connect timeout must stay at the briefed 10 s — a longer stall reads as a hang to the user",
    )
  }

  @Test
  fun theFailedRowSaysRetryAndMapsBothNewReasons() {
    val src = sources("common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt")
    assertTrue(
      "if (failure != null || genericFailure) MR.strings.ai_engine_retry else MR.strings.ai_engine_download" in src,
      "the failed row's button must read Retry while staying on the same tap path",
    )
    assertTrue(
      "PopopxMnnError.DOWNLOAD_NETWORK -> MR.strings.ai_engine_error_network" in src,
      "network failures need their own readable reason",
    )
    assertTrue(
      "PopopxMnnError.DOWNLOAD_HTTP -> MR.strings.ai_engine_error_http" in src,
      "HTTP failures need their own readable reason",
    )
  }

  private fun sources(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate.readText()
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }
}
