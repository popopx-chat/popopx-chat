package chat.popopx.app

import chat.popopx.common.localai.PopopxDigestWindow
import chat.popopx.common.localai.PopopxHealthBriefComposer
import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.localai.PopopxLocalAiPrompts
import chat.popopx.common.localai.PopopxLocalModelBadge
import chat.popopx.common.localai.PopopxLocalModelCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalAiCommonTest {
  @Test
  fun catalogPinsThreeModelsInPickerOrderWithFullDigests() {
    assertEquals(
      listOf("mnn-pocket-0.3b", "qwen3-1.7b-int4", "qwen3-4b-int4"),
      PopopxLocalModelCatalog.all.map { it.id },
      "the picker renders the catalog in declaration order; the pocket build leads",
    )
    val fileCounts = mapOf("mnn-pocket-0.3b" to 5, "qwen3-1.7b-int4" to 6, "qwen3-4b-int4" to 6)
    PopopxLocalModelCatalog.all.forEach { model ->
      assertEquals(fileCounts.getValue(model.id), model.files.size, "${model.id} must pin every runtime file")
      val heaviest = model.files.maxByOrNull { it.bytes }!!
      assertTrue(heaviest.bytes * 10 > model.totalBytes * 9, "${model.id}: the weight file must dominate the total")
      assertEquals(model.files.sumOf { it.bytes }, model.totalBytes)
      model.files.forEach { file ->
        assertEquals(64, file.sha256.length, "${model.id}/${file.name} needs a full SHA-256")
        assertTrue(file.sha256.all { it in "0123456789abcdef" }, "digests are lowercase hex")
        assertTrue(file.matches(file.bytes, file.sha256.uppercase()), "size and digest, case-insensitive")
        assertFalse(file.matches(file.bytes - 1, file.sha256), "a truncated file never matches")
        assertFalse(file.matches(file.bytes, file.sha256.reversed()), "a swapped digest never matches")
      }
      assertTrue(model.fileUrl(model.files.first()).startsWith("https://huggingface.co/${model.repo}/resolve/${model.commit}/"))
    }
  }

  @Test
  fun thePocketModelCarriesItsBadgeLabelAndSecondOfficialHost() {
    val pocket = PopopxLocalModelCatalog.pocket03
    assertEquals("MNN-Pocket-0.3B", pocket.displayName)
    assertEquals("0.3B", pocket.parameters)
    assertEquals("174 MB", pocket.sizeLabel, "the cross-platform list uses the decimal figure")
    assertEquals(PopopxLocalModelBadge.FASTEST_LIGHTWEIGHT, pocket.badge)
    assertEquals(
      listOf("config.json", "llm_config.json", "tokenizer.mtok", "llm.mnn", "llm.mnn.weight"),
      pocket.files.map { it.name },
      "the pocket export has no llm.mnn.json; its graph rides in llm.mnn",
    )
    assertEquals(174_149_042L, pocket.totalBytes, "sum of the five measured files")
    assertEquals("174 MB", PopopxLocalModelCatalog.formatBytes(pocket.totalBytes), "progress math drops tenths at three-digit wholes")
    assertEquals(
      "https://huggingface.co/taobao-mnn/MNN-Pocket-0.3B-MNN/resolve/05e05fd35206c6b1f9c662e7c8e56af21cd6b836/llm.mnn.weight",
      pocket.fileUrl(pocket.files.last()),
    )
    assertEquals(
      "https://modelscope.cn/models/MNN/MNN-Pocket-0.3B-MNN/resolve/92aaad61ae9ecc5a560402a70d1583c08f1c6442/llm.mnn.weight",
      pocket.alternateFileUrls(pocket.files.last()).single(),
      "the second official host pins its own commit and the same file path",
    )
    assertEquals(
      emptyList(),
      PopopxLocalModelCatalog.qwen17.alternateFileUrls(PopopxLocalModelCatalog.qwen17.files.first()),
      "the Qwen entries pin no second host",
    )
  }

  @Test
  fun byteFormattingUsesTenthsAndNoGrouping() {
    assertEquals("0 B", PopopxLocalModelCatalog.formatBytes(0))
    assertEquals("999 B", PopopxLocalModelCatalog.formatBytes(999))
    assertEquals("1 KB", PopopxLocalModelCatalog.formatBytes(1_000))
    assertEquals("1.5 KB", PopopxLocalModelCatalog.formatBytes(1_500))
    assertEquals("1 MB", PopopxLocalModelCatalog.formatBytes(1_000_000))
    assertEquals("1.1 GB", PopopxLocalModelCatalog.formatBytes(1_132_760_011L))
  }

  @Test
  fun snapshotParsesIsoDaysAndDropsOnlyBrokenFields() {
    val iso = PopopxHealthSnapshot.fromJson(
      """{"day":"2026-12-07T23:59:00+08:00","steps":9000,"restingHeartRate":400,"sleepMinutes":420,"updatedAtMs":7}"""
    )
    assertNotNull(iso)
    assertEquals("2026-12-07", iso.day, "an instant reduces to its UTC day")
    assertEquals(9000, iso.steps)
    assertNull(iso.restingHeartRate, "an impossible heart rate is dropped alone")
    assertEquals(420, iso.sleepMinutes)

    assertNull(PopopxHealthSnapshot.fromJson("""{"steps":9000}"""), "a day is mandatory")
    assertNull(PopopxHealthSnapshot.fromJson("""{"day":"7 December 2026"}"""))
    assertNull(
      PopopxHealthSnapshot.fromJson("""{"day":"2026-12-07","steps":900000}"""),
      "an all-broken snapshot stores nothing"
    )
  }

  @Test
  fun windowKeepsTheNewestAndReportsWhatFellOut() {
    val many = (1..100).map { "m$it" }
    val bounded = PopopxLocalAiPrompts.window(many)
    assertEquals(80, bounded.messages.size)
    assertEquals("m21", bounded.messages.first())
    assertEquals("m100", bounded.messages.last())
    assertTrue(bounded.truncated)
    assertEquals(20, bounded.droppedMessages)

    val short = PopopxLocalAiPrompts.window(listOf("a", "b"))
    assertFalse(short.truncated)

    val huge = PopopxLocalAiPrompts.window(listOf("x".repeat(50_000)))
    assertEquals(6_000, huge.messages.single().length, "a single oversized message is clipped")
    assertEquals(emptyList(), PopopxLocalAiPrompts.window(listOf("  ", "")).messages)
  }

  @Test
  fun promptsCarryTheBoundedBodyAndBothLanguages() {
    val window = PopopxLocalAiPrompts.window(listOf("hello", "world"))
    val english = PopopxLocalAiPrompts.chatDigest(window, chinese = false)
    assertTrue(english.contains("[1] hello") && english.contains("[2] world"))
    assertTrue(english.contains("local") || english.contains("device"))
    val chinese = PopopxLocalAiPrompts.chatDigest(window, chinese = true)
    assertTrue(chinese.contains("隐私摘要"))

    val metrics = PopopxHealthSnapshot(day = "2026-12-07", steps = 8000, restingHeartRate = 58, sleepMinutes = 420)
    val prompt = PopopxLocalAiPrompts.healthDeepAnalysis("brief text", metrics, chinese = false)
    assertTrue(prompt.contains("brief text"))
    assertTrue(prompt.contains("steps 8000"))
    assertTrue(prompt.contains("resting heart rate 58 bpm"))
    assertTrue(prompt.contains("sleep 420 minutes"))
  }

  @Test
  fun composerSpeaksBothThresholds() {
    val active = PopopxHealthSnapshot(day = "2026-12-07", steps = 12_000, restingHeartRate = 54, sleepMinutes = 450)
    val activeText = PopopxHealthBriefComposer.compose(active, chinese = true)
    assertTrue(activeText.contains("已达到活跃目标"))
    assertTrue(activeText.contains("恢复状态不错"))
    assertTrue(activeText.contains("睡眠充足"))

    val rough = PopopxHealthSnapshot(day = "2026-12-07", steps = 3_000, restingHeartRate = 82, sleepMinutes = 300)
    val roughText = PopopxHealthBriefComposer.compose(rough, chinese = false)
    assertTrue(roughText.contains("a little below"))
    assertTrue(roughText.contains("a little high"))
    assertTrue(roughText.contains("clearly too little"))
    assertTrue(roughText.contains("Prioritise sleep"))

    assertEquals("7 h 30 min", PopopxHealthBriefComposer.sleepText(450, chinese = false))
    assertEquals("7 小时 30 分", PopopxHealthBriefComposer.sleepText(450, chinese = true))
  }
}
