package chat.popopx.desktop.pairing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Source tripwires for the two layout defects real-device screenshots exposed. There is no Compose
// UI-test runtime in this module's cached dependencies, so these assertions pin the *mechanism* at
// the source level — the visual proof was taken from the running app (screenshots in the task
// report). A tripwire failing means someone re-introduced the fixed-height button row, the
// unbounded row label, or the floating helper card; it does not by itself prove rendering.

class PopopxLayoutConstraintsTest {
  private fun source(moduleRelative: String): String {
    val candidates = listOf(
      File("src/jvmMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/desktop/src/jvmMain/kotlin/$moduleRelative"),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private val pairingView by lazy {
    source("chat/popopx/desktop/pairing/PopopxDesktopPairingView.kt")
  }
  private val workbench by lazy {
    source("chat/popopx/desktop/shell/PopopxDesktopWorkbench.kt")
  }

  // The files explain the old defect in their comments ("a fixed `.height(32.dp)` clipped…");
  // absence checks must only look at code, never at the prose that documents the fix.
  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")

  @Test
  fun pairingActionButtonsUseMinHeightAndPaddingNotAFixedBox() {
    val code = codeOnly(pairingView)
    assertTrue("val minHeight = 36.dp" in code, "the 36dp minimum is the fix; a smaller fixed height clips 13sp text")
    assertTrue(
      "PaddingValues(horizontal = 12.dp, vertical = 8.dp)" in code,
      "8dp vertical content padding is what keeps descenders inside the pill",
    )
    // All three action buttons go through heightIn(min = …); none may keep the old `.height(32.dp)`.
    val heightInUses = Regex("heightIn\\(min = PopopxPairingActionMetrics\\.minHeight\\)").findAll(code).count()
    assertTrue(heightInUses >= 3, "refresh/copy/self-test must all use the shared minimum, found $heightInUses")
    assertFalse(".height(32.dp)" in code, "a fixed 32dp action button clips the second text line")
  }

  @Test
  fun unlinkActionKeepsTheReadableRed() {
    val code = codeOnly(pairingView)
    assertTrue(
      "Text(stringResource(MR.strings.shell_unlink), color = Color(0xFFFF453A)" in code,
      "Unlink must use the bright system red on the dark card",
    )
    assertFalse("0xFFD70015" in code, "the old low-contrast red must not come back")
  }

  @Test
  fun statusPillLabelIsBoundedSoTheSiblingColumnKeepsItsWidth() {
    val anchor = "Modifier.widthIn(max = 132.dp)"
    val index = workbench.indexOf(anchor)
    assertTrue(index >= 0, "the StatusDot label must cap its width; an unbounded Text starves Column(weight(1f))")
    val window = workbench.substring(maxOf(0, index - 500), minOf(workbench.length, index + 500))
    assertTrue("maxLines = 1" in window, "the capped label must stay on one line")
    assertTrue("TextOverflow.Ellipsis" in window, "the capped label must ellipsise instead of wrapping into a tower")
  }

  // The Me/Discover status cards used to be a full-size Box overlay; their glass double-printed the
  // last list rows and their single Row starved the text column. Both branches must keep the
  // page in a weighted box with the card in its own row beneath it, and no overlay helper may return.
  @Test
  fun statusCardsKeepTheirOwnRowBeneathThePage() {
    val code = codeOnly(workbench)
    assertFalse("BottomOverlay" in code, "a floating overlay reintroduces the double-printed list rows")
    val start = code.indexOf("private fun MiddleColumn")
    assertTrue(start >= 0, "MiddleColumn missing")
    val nextComposable = code.indexOf("@Composable", start)
    val middle = code.substring(start, if (nextComposable > start) nextComposable else code.length)
    assertTrue("MacNodeCard()" in middle, "the Mac Node card must still render on Discover")
    assertTrue("LinkedDeviceCard()" in middle, "the Linked device card must still render on Me")
    val weightedBoxes = Regex("Box\\(Modifier\\.weight\\(1f\\)\\)").findAll(middle).count()
    assertTrue(weightedBoxes >= 3, "Cabin, Discover and Me each keep the page in a weight(1f) box, found $weightedBoxes")
  }

  @Test
  fun statusCardTitlesCannotStackOneCharacterPerLine() {
    for (fn in listOf("private fun MacNodeCard", "private fun LinkedDeviceCard")) {
      val start = workbench.indexOf(fn)
      assertTrue(start >= 0, "$fn missing")
      val nextComposable = workbench.indexOf("@Composable", start)
      val body = workbench.substring(start, if (nextComposable > start) nextComposable else workbench.length)
      assertTrue("maxLines = 1" in body, "$fn must cap its title at one line")
      assertTrue("TextOverflow.Ellipsis" in body, "$fn must ellipsise instead of wrapping")
    }
  }

  @Test
  fun cabinHelperCardStaysInTheLayoutFlow() {
    val start = workbench.indexOf("PopopxTab.CABIN ->")
    assertTrue(start >= 0, "CABIN branch missing")
    val end = workbench.indexOf("PopopxTab.DISCOVER ->", start)
    assertTrue(end > start, "CABIN branch boundaries moved; update the tripwire")
    val branch = workbench.substring(start, end)
    assertTrue("BleHelperCard()" in branch, "the helper card must still render in the cabin tab")
    assertFalse(
      "BottomOverlay" in branch,
      "the helper card must not float over the #MESH card and the Turn on Cabin switch",
    )
    assertTrue("if (!meshOn)" in branch, "the helper row appears only while the fuse is off, as before")
  }
}
