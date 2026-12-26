package chat.popopx.app.commerce

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PopopxCommerceLocaleStringsTest {
  private fun repoDir(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isDirectory) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  @Test
  fun allLocaleFilesDefineTheFourNewCardCaptionKeys() {
    val root = repoDir("common/src/commonMain/moko-resources")
    val locales = root.listFiles()
      ?.filter { it.isDirectory && File(it, "strings.xml").isFile }
      ?.sortedBy { it.name }
      .orEmpty()
    assertEquals(41, locales.size, "expected all supported moko-resources locales")
    val keys = listOf(
      "commerce_gift_caption_sent",
      "commerce_credit_caption_sent",
      "commerce_packet_caption",
      "commerce_packet_caption_sent",
    )
    for (locale in locales) {
      val text = File(locale, "strings.xml").readText()
      for (key in keys) {
        val pattern = Regex("<string name=\"$key\">([^<]*)</string>")
        val matches = pattern.findAll(text).toList()
        assertEquals(1, matches.size, "${locale.name}/strings.xml must define $key exactly once")
        assertTrue(matches.single().groupValues[1].isNotBlank(), "${locale.name}/strings.xml has blank $key")
      }
    }
  }
}
