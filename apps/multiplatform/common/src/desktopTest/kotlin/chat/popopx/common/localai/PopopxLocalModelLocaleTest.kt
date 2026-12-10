package chat.popopx.common.localai

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The five-locale copy for the pocket model's card. The i18n gate only cross-checks ar/ko/pt-rBR
 * against base; zh-rCN is pinned here because a missing key would silently fall back to English
 * while the gate stays green.
 */
class PopopxLocalModelLocaleTest {
  private val keys = listOf("local_ai_model_badge_fast_lightweight", "local_ai_model_pocket_note")
  private val locales = listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")

  private fun stringsFile(locale: String): File {
    val candidates = listOf(
      File("src/commonMain/moko-resources/$locale/strings.xml"),
      File("common/src/commonMain/moko-resources/$locale/strings.xml"),
      File("apps/multiplatform/common/src/commonMain/moko-resources/$locale/strings.xml"),
      File("../common/src/commonMain/moko-resources/$locale/strings.xml"),
    )
    return candidates.firstOrNull { it.isFile }
      ?: error("moko-resources strings.xml not found for $locale from ${File("").absolutePath}")
  }

  @Test
  fun everyPinnedLocaleDefinesTheBadgeAndTheNoteExactlyOnce() {
    for (locale in locales) {
      val text = stringsFile(locale).readText()
      for (key in keys) {
        assertEquals(1, text.split("name=\"$key\"").size - 1, "$locale must define $key exactly once")
      }
    }
  }

  @Test
  fun theChineseCopyMatchesTheShippedWording() {
    val zh = stringsFile("zh-rCN").readText()
    assertTrue(zh.contains("极速轻量推荐"), "the badge copy is the product wording")
    assertTrue(
      zh.contains("极速秒出 · 极低内存占用，低语条草稿/摘要/角色回复毫秒级秒出，几秒完成下载"),
      "the note copy is the product wording",
    )
  }
}
