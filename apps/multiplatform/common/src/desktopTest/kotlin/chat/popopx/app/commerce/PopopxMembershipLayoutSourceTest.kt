package chat.popopx.app.commerce

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The paywall-whitespace defect, pinned against its exact mechanism: the commerce sheets once
// wrapped `ColumnWithScrollBar` in a plain Column that ALSO padded itself by
// `AppBarHeight * fontSizeSqrtMultiplier`. The scrolling column already offsets its first child by
// exactly that app-bar footprint (statusBarsPadding + a height spacer), so the two offsets
// stacked — status bar + two app bars of blank space between the subtitle and the segmented
// control, pushing every tier card off the first screen. The restructure moved the headers inside
// the single scroll region; this gate makes a reintroduction loud.

class PopopxMembershipLayoutSourceTest {

  private fun membershipViews(): File {
    val relative = "common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxMembershipViews.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("PopopxMembershipViews.kt not found walking up from ${System.getProperty("user.dir")}")
  }

  @Test
  fun theCommerceSheetsNeverHandRollTheAppBarOffsetAboveTheScrollColumn() {
    val source = membershipViews().readText()
    // Both identifiers are the ingredients of the doubled spacer. The file imports neither any
    // more; a fresh import plus usage — the only way the pattern can come back — lands here.
    assertTrue(
      "AppBarHeight" !in source,
      "a hand-rolled AppBarHeight offset would stack on ColumnWithScrollBar's own app-bar spacer",
    )
    assertTrue(
      "fontSizeSqrtMultiplier" !in source,
      "a hand-rolled fontSizeSqrtMultiplier offset would stack on ColumnWithScrollBar's own app-bar spacer",
    )
    // Positive control: every sheet still routes its content through the scrolling column that
    // supplies the offset — five sheets, five scroll regions.
    assertEquals(
      5, Regex("""ColumnWithScrollBar\(""").findAll(source).count(),
      "the five commerce sheets keep their single scroll region",
    )
  }
}
