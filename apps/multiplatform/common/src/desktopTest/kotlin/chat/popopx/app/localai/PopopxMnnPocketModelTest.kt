package chat.popopx.app.localai

import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.localai.PopopxMemorySnapshot
import chat.popopx.common.localai.PopopxMnnCatalog
import chat.popopx.common.localai.PopopxMnnCatalogVerifier
import chat.popopx.common.localai.PopopxMnnDownloadFailureKind
import chat.popopx.common.localai.PopopxMnnDownloadResult
import chat.popopx.common.localai.PopopxMnnError
import chat.popopx.common.localai.PopopxMnnFailure
import chat.popopx.common.localai.PopopxMnnFileEntry
import chat.popopx.common.localai.PopopxMnnFileTransport
import chat.popopx.common.localai.PopopxMnnLlmConfig
import chat.popopx.common.localai.PopopxMnnMemory
import chat.popopx.common.localai.PopopxMnnModelManager
import chat.popopx.common.localai.PopopxMnnSecrets
import chat.popopx.common.localai.popopxMnnDownloadSources
import chat.popopx.common.views.localai.popopxAiModelSizeLabel
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The MNN-Pocket-0.3B light tier, pinned where it can silently rot:
 *
 *  1. the signed catalog — the entry leads the list, and its five published files (sizes and
 *     digests measured from the repository's actual bytes) are frozen here, so a republished
 *     model must consciously update this test;
 *  2. the MNN 3.6.2 load config — the trailing-slash directory and the tokenizer_file rule, on a
 *     working directory shaped like this very pack (it does carry tokenizer.mtok);
 *  3. the per-file SHA-256 gate — the pocket entry goes through the same real manager, and a
 *     corrupted byte still surfaces as DIGEST_MISMATCH (self-signed fixture catalog, no network);
 *  4. the presentation and memory decisions — the low-RAM hint names the pocket first, the size
 *     label switches to decimal MB below one GiB, and the four new strings exist in all six
 *     shipped locales.
 */
class PopopxMnnPocketModelTest {

  @Test
  fun thePocketTierLeadsTheSignedCatalogWithThePublishedFiles() {
    val models = PopopxMnnCatalogVerifier().verify().getOrThrow()
    assertEquals(
      listOf("mnn-pocket-0.3b", "qwen3-1.7b-4bit", "qwen3-4b-4bit"),
      models.map { it.id },
      "the light tier must lead the catalog; the Qwen2 tiers keep their order behind it",
    )
    val pocket = models.first()
    assertEquals(PopopxMnnCatalog.POCKET_MODEL_ID, pocket.id)
    assertEquals("MNN-Pocket-0.3B", pocket.displayName)
    assertEquals("Apache-2.0", pocket.license)
    assertEquals(0.3, pocket.parametersBillion)
    assertTrue(pocket.quantization.orEmpty().contains("INT4"), pocket.quantization.orEmpty())
    assertEquals(40960, pocket.contextLength)
    assertEquals(
      listOf(
        Triple("config.json", 502L, "801311d0461dceffb4fe06f71a38b8ffb9616022626109537d3343ecc747619f"),
        Triple("llm_config.json", 3237L, "64e1b9fc5905fc9e91a8b2007c225b70dc82ffb183ecdb4bfc28e01ac42adc45"),
        Triple("llm.mnn", 953112L, "d42a7d9c7152b45b2b6805f9a5ab6dd95c485ad718be88ec723087d4f5d71d7c"),
        Triple("llm.mnn.weight", 171481330L, "c9e0f2950718c057aeb2c20e5b8dd669cd02477c6c355b46d153256a312a248d"),
        Triple("tokenizer.mtok", 1710861L, "9f806cad88e8be82e0ca3868903f3528eb1ffcbe4de1437e20549b94fccb4440"),
      ),
      pocket.files.map { Triple(it.path, it.bytes, it.sha256) },
      "the pocket entry's measured sizes and digests are pinned — a republished model must update this test",
    )
    assertEquals(174_149_042L, pocket.totalBytes)
    // The pack carries tokenizer.mtok, which is the fact that lets [PopopxMnnLlmConfig] name it in
    // the load config; if a republication ever drops it the config falls back to tokenizer.txt.
    assertTrue(pocket.files.any { it.path == "tokenizer.mtok" })
    for (file in pocket.files) {
      assertTrue(
        file.url.startsWith("https://huggingface.co/taobao-mnn/MNN-Pocket-0.3B-MNN/resolve/main/"),
        file.url,
      )
      val sources = popopxMnnDownloadSources(file.url)
      assertEquals(2, sources.size, file.url)
      assertEquals(file.url, sources.first(), file.url)
      assertEquals(
        file.url.removePrefix("https://huggingface.co"),
        sources[1].removePrefix("https://hf-mirror.com"),
        "the pocket files must gain the domestic mirror on the identical path: ${file.url}",
      )
    }
  }

  @Test
  fun thePocketWorkingDirectoryPicksMtokOnlyBecauseThePackCarriesIt() {
    val dir = Files.createTempDirectory("popopx-pocket-config").toFile()
    try {
      // Shaped like the sealed working directory: the pack's five file names, nothing else.
      File(dir, "config.json").writeBytes(ByteArray(4))
      File(dir, "llm_config.json").writeBytes(ByteArray(4))
      File(dir, "llm.mnn").writeBytes(ByteArray(4))
      File(dir, "llm.mnn.weight").writeBytes(ByteArray(4))
      val normalized = PopopxMnnLlmConfig.normalizedDirectory(dir.absolutePath)
      assertTrue(normalized.endsWith("/"), "MNN 3.6.2 needs the trailing slash to treat the path as a directory")

      // Without the mtok the config must name the txt tokenizer — writing tokenizer.mtok here
      // would fail the load of every pack that does not ship one.
      assertEquals("tokenizer.txt", PopopxMnnLlmConfig.tokenizerFile(normalized))
      assertEquals(
        """{"tokenizer_file":"tokenizer.txt","backend_type":"vulkan","jinja":{"context":{"enable_thinking":false}}}""",
        PopopxMnnLlmConfig.configJson(normalized, "vulkan"),
      )

      File(dir, "tokenizer.mtok").writeBytes(ByteArray(4))
      assertEquals("tokenizer.mtok", PopopxMnnLlmConfig.tokenizerFile(normalized))
      assertEquals(
        """{"tokenizer_file":"tokenizer.mtok","backend_type":"vulkan","jinja":{"context":{"enable_thinking":false}}}""",
        PopopxMnnLlmConfig.configJson(normalized, "vulkan"),
      )
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun installingThePocketEntryStaysBehindTheDigestGate() {
    val keyPair = ed25519KeyPair()
    val publicKeyBase64 = base64Encode(keyPair.second)
    val config = ByteArray(1500) { (it * 13 + 5).toByte() }
    val mtok = ByteArray(640) { (it * 7 + 1).toByte() }
    val base = "https://huggingface.co/taobao-mnn/MNN-Pocket-0.3B-MNN/resolve/main/"
    val files = listOf(
      PopopxMnnFileEntry("config.json", config.size.toLong(), sha256Hex(config), base + "config.json"),
      PopopxMnnFileEntry("tokenizer.mtok", mtok.size.toLong(), sha256Hex(mtok), base + "tokenizer.mtok"),
    )
    val manifest = """{"version":1,"generatedAtMs":1796914150982,"models":[{""" +
      """"id":"${PopopxMnnCatalog.POCKET_MODEL_ID}","displayName":"MNN-Pocket-0.3B","license":"Apache-2.0",""" +
      """"parametersBillion":0.3,"quantization":"INT4 W4A16 QAT, group 64","contextLength":40960,"files":[""" +
      files.joinToString(",") { file ->
        """{"path":"${file.path}","bytes":${file.bytes},"sha256":"${file.sha256}","url":"${file.url}"}"""
      } + "]}]}"
    val payload = manifest.encodeToByteArray()
    val signature = checkNotNull(ed25519Sign(keyPair.first, payload))
    val envelope = """{"keyId":"mnn-catalog-test-v1","payload":"${base64Encode(payload)}","sig":"${base64Encode(signature)}"}"""
    // Every source the walk can reach, mirror twin included: a corrupt primary must fail the
    // digest gate and the mirror leg must fail it the same way, not fall off the map as a network
    // error — that distinction is exactly what this test pins.
    val contents = buildMap {
      for (file in files) {
        for (source in popopxMnnDownloadSources(file.url)) {
          put(source, if (file.path == "config.json") config else mtok)
        }
      }
    }

    fun manager(dir: File, transport: PopopxMnnFileTransport) = PopopxMnnModelManager(
      rootDirectory = dir,
      secrets = object : PopopxMnnSecrets {
        override fun acquireKey(): ByteArray? = randomBytes(32)
        override fun burnKey() {}
      },
      transport = transport,
      envelopeJson = { envelope },
      verifier = PopopxMnnCatalogVerifier("mnn-catalog-test-v1", publicKeyBase64),
      chunkBytes = 1024,
      keyOverride = randomBytes(32),
    )

    fun withTempDir(block: (File) -> Unit) {
      val dir = Files.createTempDirectory("popopx-pocket-install").toFile()
      try {
        block(dir)
      } finally {
        dir.deleteRecursively()
      }
    }

    withTempDir { dir ->
      val clean = manager(dir, object : PopopxMnnFileTransport {
        override fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit): PopopxMnnDownloadResult {
          val data = contents[url] ?: return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.NETWORK)
          destination.writeBytes(data)
          onProgress(data.size.toLong())
          return PopopxMnnDownloadResult.Downloaded
        }
      })
      val entry = clean.catalog().getOrThrow().single()
      val record = clean.install(entry)
      assertEquals(PopopxMnnCatalog.POCKET_MODEL_ID, record.id)
    }

    withTempDir { dir ->
      val corrupt = manager(dir, object : PopopxMnnFileTransport {
        override fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit): PopopxMnnDownloadResult {
          val data = contents[url] ?: return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.NETWORK)
          destination.writeBytes(data.copyOf().also { it[0] = (it[0].toInt() xor 0x55).toByte() })
          return PopopxMnnDownloadResult.Downloaded
        }
      })
      val failure = assertFailsWith<PopopxMnnFailure> { corrupt.install(corrupt.catalog().getOrThrow().single()) }
      assertEquals(PopopxMnnError.DIGEST_MISMATCH, failure.error)
      assertFalse(File(dir, "installed.json").exists(), "a corrupt download must not leave an install record")
    }

    withTempDir { dir ->
      val short = manager(dir, object : PopopxMnnFileTransport {
        override fun download(url: String, destination: File, expectedBytes: Long, onProgress: (Long) -> Unit): PopopxMnnDownloadResult {
          val data = contents[url] ?: return PopopxMnnDownloadResult.Failed(PopopxMnnDownloadFailureKind.NETWORK)
          destination.writeBytes(data.copyOf((data.size - 10).coerceAtLeast(0)))
          return PopopxMnnDownloadResult.Downloaded
        }
      })
      val failure = assertFailsWith<PopopxMnnFailure> { short.install(short.catalog().getOrThrow().single()) }
      assertEquals(PopopxMnnError.SIZE_MISMATCH, failure.error)
    }
  }

  @Test
  fun lowRamDevicesGetThePocketNamedAsTheFirstLightModel() {
    val gib = PopopxMemorySnapshot.GIB
    // The memory verdict on its own, away from any UI.
    assertTrue(PopopxMnnMemory.prefersLightModel(PopopxMemorySnapshot(2 * gib, gib, true)))
    assertTrue(PopopxMnnMemory.prefersLightModel(PopopxMemorySnapshot(3 * gib, gib, false)))
    assertFalse(PopopxMnnMemory.prefersLightModel(PopopxMemorySnapshot(4 * gib, gib, false)))
    assertFalse(PopopxMnnMemory.prefersLightModel(PopopxMemorySnapshot(8 * gib, gib, false)))
    assertFalse(PopopxMnnMemory.prefersLightModel(PopopxMemorySnapshot.unknown), "an unmeasurable host gets no advice")

    // The light tier stays recommendable under every snapshot class the engine understands.
    val pocketBytes = PopopxMnnCatalogVerifier().verify().getOrThrow().first().totalBytes
    assertTrue(PopopxMnnMemory.isRecommended(pocketBytes, PopopxMemorySnapshot(2 * gib, gib, true)))
    assertTrue(PopopxMnnMemory.isRecommended(pocketBytes, PopopxMemorySnapshot(3 * gib, gib, false)))
    assertTrue(PopopxMnnMemory.isRecommended(pocketBytes, PopopxMemorySnapshot.unknown))

    // The page wiring: the hint is gated on the memory verdict and names the pocket tier.
    val view = sources("common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt")
    assertTrue("lowRam = PopopxMnnMemory.prefersLightModel()" in view, "the page state must carry the light-tier verdict")
    assertTrue("if (state.lowRam) {" in view && "MR.strings.ai_engine_low_ram_pocket_hint" in view)
    assertTrue("entry.id == PopopxMnnCatalog.POCKET_MODEL_ID" in view, "the pocket row is matched by id, never by display name")
    assertTrue("MR.strings.ai_engine_pocket_recommended" in view)
    assertTrue("MR.strings.ai_engine_pocket_description" in view)

    // The copy exists in every shipped locale, and the zh copy is the briefed one.
    val locales = listOf("base", "zh-rCN", "zh-rTW", "ar", "ko", "pt-rBR")
    val keys = listOf(
      "ai_engine_pocket_recommended",
      "ai_engine_pocket_description",
      "ai_engine_low_ram_pocket_hint",
      "ai_engine_size_mb",
    )
    for (locale in locales) {
      val xml = sources("common/src/commonMain/moko-resources/$locale/strings.xml")
      for (key in keys) {
        assertTrue("name=\"$key\"" in xml, "$locale is missing $key")
      }
      assertTrue("%1\$s" in xml.substringAfter("name=\"ai_engine_size_mb\"").substringBefore("</string>"),
        "$locale: the size_mb format placeholder must survive translation")
    }
    val zh = sources("common/src/commonMain/moko-resources/zh-rCN/strings.xml")
    assertTrue("极速轻量推荐" in zh)
    assertTrue("极速秒出 · 专为手机端侧设计，自动应答/草稿/日程识别毫秒级响应，几秒完成下载" in zh)
    assertTrue("MNN-Pocket-0.3B（174 MB）" in zh, "the low-RAM hint must name the pocket tier with its measured size")
  }

  @Test
  fun theSizeLabelSwitchesToDecimalMegabytesBelowOneGiB() {
    val pocketBytes = PopopxMnnCatalogVerifier().verify().getOrThrow().first().totalBytes
    assertEquals("174 MB", popopxAiModelSizeLabel(pocketBytes, "%1\$s MB", "%1\$s GB"))
    val models = PopopxMnnCatalogVerifier().verify().getOrThrow()
    val oneSeven = models.single { it.id == "qwen3-1.7b-4bit" }
    val four = models.single { it.id == "qwen3-4b-4bit" }
    assertEquals("1.1 GB", popopxAiModelSizeLabel(oneSeven.totalBytes, "%1\$s MB", "%1\$s GB"))
    assertEquals("2.3 GB", popopxAiModelSizeLabel(four.totalBytes, "%1\$s MB", "%1\$s GB"))
    val gib = 1024L * 1024 * 1024
    assertEquals("1.0 GB", popopxAiModelSizeLabel(gib, "%1\$s MB", "%1\$s GB"), "one GiB is already the GB bucket")
    assertEquals("1074 MB", popopxAiModelSizeLabel(gib - 1, "%1\$s MB", "%1\$s GB"))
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
