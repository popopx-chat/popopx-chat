package chat.popopx.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Ad-hoc test, 2026-12-10: the one-shot "check for updates?" notice fired mid-session — the
// phase-two sync import pushed the chat count past its threshold — and landed under the user's
// Renew click. The PlatformInterface override stays, but it must never re-wire the dialog again:
// update checks remain a Settings action.

class UpdateNoticeSuppressionTest {
  private fun source(moduleRelative: String): String {
    val candidates = listOf(
      File("src/jvmMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/desktop/src/jvmMain/kotlin/$moduleRelative"),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")

  @Test
  fun thePlatformHookNeverOpensTheUpdateDialog() {
    val code = codeOnly(source("chat/popopx/desktop/Main.kt"))
    assertFalse(
      code.contains("showAppUpdateNotice("),
      "the platform hook must stay silent; Settings owns update checks",
    )
    assertTrue(
      code.contains("desktopShowAppUpdateNotice"),
      "the override itself stays as the documented interface implementation",
    )
  }
}
