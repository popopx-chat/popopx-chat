package chat.popopx.desktop.pairing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The linked-devices panel's bottom rows (Mock switch, repair/unlink, lock note) were clipped by
// the modal's bottom edge on small windows with no way to scroll. The panel must claim the modal
// viewport, scroll, and keep a 32.dp bottom pad INSIDE the scroll content so the last row clears
// the edge. Source-level pin: the panel is Compose, and the regression is a modifier edit.

class DesktopLinkedPanelScrollTest {
  @Test
  fun thePanelScrollsWithBottomPaddingInsideTheScroll() {
    val code = codeOnly(repoSource("desktop/src/jvmMain/kotlin/chat/popopx/desktop/pairing/PopopxLinkedDevicesPanel.kt"))
    val start = code.indexOf("fun PopopxLinkedDevicesPanel(")
    assertTrue(start >= 0, "the panel entry point must exist")
    val end = code.indexOf("\n}", start)
    assertTrue(end > start, "the panel function must close at top level")
    val panel = code.substring(start, end)

    val fillAt = panel.indexOf(".fillMaxSize()")
    val scrollAt = panel.indexOf(".verticalScroll(rememberScrollState())")
    val bottomPadAt = panel.indexOf(".padding(bottom = 32.dp)")
    assertTrue(fillAt >= 0, "the panel must claim the modal viewport height")
    assertTrue(scrollAt >= 0, "the panel must scroll")
    assertTrue(bottomPadAt >= 0, "the scroll content must end with a 32.dp bottom pad")
    assertTrue(fillAt < scrollAt, "fillMaxSize on the viewport, then the scroll")
    assertTrue(scrollAt < bottomPadAt, "the bottom padding must sit inside the scroll content")

    val mockAt = panel.indexOf("shell_mock_title")
    assertTrue(mockAt > scrollAt, "the Mock section must live inside the scroll container")
    assertFalse(
      "Column(Modifier.fillMaxWidth().padding(2.dp))" in panel,
      "the old fixed, non-scrollable opener must be gone",
    )
  }

  private fun repoSource(moduleRelative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        File(dir, "apps/multiplatform/$moduleRelative"),
        File(dir, moduleRelative),
        File(dir, moduleRelative.removePrefix("desktop/")),
      )) {
        if (candidate.isFile) return candidate.readText()
      }
      dir = dir.parentFile
    }
    error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")
}
