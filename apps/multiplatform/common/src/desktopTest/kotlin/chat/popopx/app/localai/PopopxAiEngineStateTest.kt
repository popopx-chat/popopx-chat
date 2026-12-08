package chat.popopx.app.localai

import chat.popopx.common.localai.PopopxMnnCatalogVerifier
import chat.popopx.common.localai.popopxMnnDownloadSources
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Round G pins the three repairs on the engine page that are decided outside the install loop:
 *
 *  1. Every failure class the brief names (network timeout, HTTP status, storage, SHA-256, local
 *     write) reaches its own readable string — the generic "could not be installed" copy must not
 *     be the one the row shows.
 *  2. An installed model that already equals the catalog's file set says so ("latest version")
 *     instead of offering a misleading Upgrade.
 *  3. The 4B entry's manifest values match the published files, and its mirror derivation is the
 *     same pure host-swap the downloader runs.
 */
class PopopxAiEngineStateTest {

  @Test
  fun everyInstallFailureClassHasItsOwnReadableReason() {
    val view = sources("common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt")
    for (mapping in listOf(
      "PopopxMnnError.NOT_ENOUGH_SPACE -> MR.strings.ai_engine_error_space",
      "PopopxMnnError.DOWNLOAD_NETWORK -> MR.strings.ai_engine_error_network",
      "PopopxMnnError.DOWNLOAD_HTTP -> MR.strings.ai_engine_error_http",
      "PopopxMnnError.WRITE_FAILED -> MR.strings.ai_engine_error_write",
      "PopopxMnnError.DIGEST_MISMATCH -> MR.strings.ai_engine_error_digest",
    )) {
      assertTrue(mapping in view, "missing specific failure reason: $mapping")
    }
  }

  @Test
  fun anUpToDateModelShowsTheLatestVersionInsteadOfUpgrade() {
    val view = sources("common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt")
    assertTrue(
      "upToDate = entry.id in state.upToDateIds" in view,
      "the row must be told whether the sealed file set already equals the catalog's",
    )
    assertTrue(
      "if (upToDate) {" in view && "stringResource(MR.strings.ai_engine_latest)" in view,
      "an up-to-date row must show the latest-version state",
    )
    assertTrue(
      "installed[entry.id]?.let { popopxMnnModelUpToDate(it, entry) } == true" in view,
      "the up-to-date set must be derived from the catalog entry and the installed record",
    )
  }

  @Test
  fun theUsageCardExplainsTheAutomaticMountInTheChat() {
    val view = sources("common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt")
    assertTrue(
      "PopopxSection(title = stringResource(MR.strings.ai_engine_usage_title))" in view,
      "the page must carry a usage section at its top",
    )
    assertTrue(
      "stringResource(MR.strings.ai_engine_usage_body)" in view,
      "the usage section must render the explanation",
    )
    val zh = sources("common/src/commonMain/moko-resources/zh-rCN/strings.xml")
    assertTrue(
      "下载完成的模型会自动挂载为当前对话的端侧隐私 AI 引擎" in zh,
      "the zh copy must state the automatic mount as the conversation's on-device engine",
    )
    assertTrue(
      "本地语音转写、离线消息摘要与隐私智能助手" in zh && "数据零上传" in zh,
      "the zh copy must name the three local capabilities and the zero-upload guarantee",
    )
  }

  @Test
  fun theDownloadPathNeverConsultsTheInferenceTierPolicy() {
    // FIX_LOCAL_MODEL_DOWNLOAD_BLOCKED_IN_LOCAL_TIER_MODE: model weights are an asset fetch, not
    // a chat request. The tier policy may only steer inference; if a future edit routes the
    // download through the policy (or through the AIRuntime facade that owns it), the pinned
    // 优先 MNN 端侧 tier would again be unable to fetch the very package it needs.
    for (relative in listOf(
      "common/src/commonMain/kotlin/chat/popopx/common/localai/PopopxMnnModelManager.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/localai/PopopxMnnDownloader.kt",
    )) {
      val code = codeOnly(sources(relative))
      for (guard in listOf("PopopxLocalAIPolicy", "PopopxAIRuntime", "POLICY_KEY")) {
        assertFalse(
          guard in code,
          "$relative must not consult $guard — model downloads run in every tier",
        )
      }
    }
  }

  @Test
  fun theFourBModelManifestPinsThePublishedFiles() {
    val models = PopopxMnnCatalogVerifier().verify().getOrThrow()
    val fourB = models.single { it.id == "qwen3-4b-4bit" }
    assertEquals("Qwen3 4B · 4-bit", fourB.displayName)
    assertEquals(
      listOf(
        Triple("config.json", 407L, "50603741dcb3cd5f2fb9ec3c637c944c116bf1ef2c1340fd339f0d218249b977"),
        Triple("llm_config.json", 4868L, "b16a9f9bf8676ade66d9aa460757b0389879310d42f0181b580a7954539e8e67"),
        Triple("llm.mnn", 1337752L, "bfab33873bc63f001723f8afb050cfd196598afba2bde4f4a57da55dd287564f"),
        Triple("llm.mnn.weight", 2458506930L, "bb16914912693ea9df12347880c37e8554a831fcd7031dae2d351762257b340a"),
        Triple("tokenizer.mtok", 4111426L, "259f6da772b8c3535a778455f3820f529d8ed8cc8c854d14b799917ed8d319d0"),
      ),
      fourB.files.map { Triple(it.path, it.bytes, it.sha256) },
      "the 4B entry's published sizes and digests are pinned — a republished model must update this test",
    )
    assertEquals(2_463_961_383L, fourB.totalBytes)
    for (file in fourB.files) {
      assertTrue(file.url.startsWith("https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/"), file.url)
      val sources = popopxMnnDownloadSources(file.url)
      assertEquals(2, sources.size, file.url)
      assertEquals(
        file.url.removePrefix("https://huggingface.co"),
        sources[1].removePrefix("https://hf-mirror.com"),
        "the 4B files must gain the domestic mirror on the identical path: ${file.url}",
      )
    }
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

  /** Strip comments before absence censuses; `//` inside URLs must survive. */
  private fun codeOnly(text: String): String =
    text.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("(?<!:)\\/\\/[^\\n]*"), "")
}
