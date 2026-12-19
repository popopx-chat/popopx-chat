package chat.popopx.app.invite

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Source tripwires for the raw-server-link de-noise and the placeholder audit. Absence scans strip
 * comments first so prose explaining why a control was removed cannot fail the gate, and a positive
 * control proves each strip/scanner is live.
 */
class PopopxRawLinkRemovalTest {
  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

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

  private fun stripKotlinComments(text: String): String = text
    .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
    .replace(Regex("//[^\n]*"), " ")

  private fun productionKotlin(): List<File> =
    listOf("common/src/commonMain", "common/src/androidMain", "android/src/main", "android/src/foss", "android/src/play")
      .map { repoDir(it) }
      .filter { it.isDirectory }
      .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }

  private val fiveLocales = listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")

  @Test
  fun rawServerLinkControlsAndKeysAreGoneFromProductionCode() {
    val files = productionKotlin()
    assertTrue(files.size > 100, "source liveness: ${files.size}")
    val tokens = listOf(
      "ToggleShortLinkButton", "PopopxOriginalLinkFold",
      "invite_show_original_link", "invite_hide_original_link", "invite_original_link_note",
      "or_show_this_qr_code", "onboarding_or_show_qr_code",
      "full_link_button_text", "short_link_button_text",
    )
    for (file in files) {
      val code = stripKotlinComments(file.readText())
      for (token in tokens) assertFalse(token in code, "${file.path} still mentions $token")
    }
    // Positive controls: the stripped production code still contains the kept short-link surfaces,
    // and the scanner does catch a token that really is present.
    val newChat = stripKotlinComments(repoFile("common/src/commonMain/kotlin/chat/popopx/common/views/newchat/NewChatView.kt").readText())
    assertTrue("PopopxInviteShareForm.make" in newChat)
    assertTrue("short = true" in newChat)
    assertTrue(tokens.none { it in newChat })
  }

  @Test
  fun removedInviteKeysAreAbsentFromTheFiveLocaleFilesAndCoreLocalesStayAligned() {
    val removed = listOf(
      "invite_show_original_link", "invite_hide_original_link", "invite_original_link_note",
      "or_show_this_qr_code", "onboarding_or_show_qr_code",
      "full_link_button_text", "short_link_button_text",
      "in_developing_title", "in_developing_desc",
    )
    val keysByLocale = linkedMapOf<String, Set<String>>()
    for (locale in fiveLocales) {
      val text = repoFile("common/src/commonMain/moko-resources/$locale/strings.xml").readText()
      val keys = Regex("<string name=\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }.toSet()
      keysByLocale[locale] = keys
      for (key in removed) assertFalse(key in keys, "$locale still carries $key")
      assertTrue("ai_engine_state_dormant" in keys)
      assertFalse("Engine not in this build" in text || "not in this build" in text, locale)
    }
    // Whole key sets agree across the audited locales.
    val reference = keysByLocale.getValue("base")
    for (locale in fiveLocales.drop(1)) {
      assertEquals(reference, keysByLocale.getValue(locale), "$locale keys drifted from base")
    }
    // Scanner control: a key that is definitely present was found by the same regex pass.
    assertTrue("cabin_groups_title" in reference)
  }

  @Test
  fun fiveLocalesKeepPlaceholdersAlignedAndCarryNoFreeTrialCopy() {
    val xmlComment = Regex("<!--[\\s\\S]*?-->")
    val placeholder = Regex("%(?:[0-9]+\\x24)?[-#0-9+.,]*[a-zA-Z@]")
    // Positive control: every Android positional/non-positional placeholder shape is found and a
    // malformed token is not misread as one.
    val probe = "%1\$s %2\$d %s %@ %.2f %%"
    assertEquals(
      listOf("%1\$s", "%2\$d", "%@", "%s", "%.2f").sorted(),
      placeholder.findAll(probe).map { it.value }.toList().sorted(),
    )
    val byLocale = linkedMapOf<String, List<String>>()
    for (locale in fiveLocales) {
      val code = xmlComment.replace(repoFile("common/src/commonMain/moko-resources/$locale/strings.xml").readText(), " ")
      val found = placeholder.findAll(code).map { it.value }.toList().sorted()
      assertTrue(found.isNotEmpty(), "$locale placeholder scan liveness")
      assertFalse(Regex("(?i)free\\s*trial").containsMatchIn(code), "$locale carries free-trial copy")
      byLocale[locale] = found
    }
    val reference = byLocale.getValue("base")
    for (locale in fiveLocales.drop(1)) {
      assertEquals(reference, byLocale.getValue(locale), "$locale placeholders drifted from base")
    }
  }

  @Test
  fun productionCodeHasNoComingSoonOrDeadDevelopingAlertStub() {
    val files = productionKotlin()
    val todoMarker = Regex("\\b(?:TODO|FIXME)\\b")
    val emptyClick = Regex("onClick\\s*=\\s*\\{\\s*\\}")
    for (file in files) {
      val raw = file.readText()
      val code = stripKotlinComments(raw)
      assertFalse("showInDevelopingAlert" in code, file.path)
      assertFalse("coming soon" in code.lowercase(), file.path)
      assertFalse("not in this build" in code.lowercase(), file.path)
      assertFalse("TODO()" in code, file.path)
      assertFalse(todoMarker.containsMatchIn(raw), "${file.path} carries a TODO/FIXME marker")
      assertFalse(emptyClick.containsMatchIn(code), "${file.path} carries an empty onClick stub")
    }
    // Control: the scanners see phrases that really are present in production Kotlin.
    val hasRealSql = files.any { "SELECT" in stripKotlinComments(it.readText()) }
    assertTrue(hasRealSql, "scanner liveness")
    assertTrue(todoMarker.containsMatchIn("// TODO: finish this later"))
    assertTrue(emptyClick.containsMatchIn("Button(onClick = { }) {}"))
  }
}
