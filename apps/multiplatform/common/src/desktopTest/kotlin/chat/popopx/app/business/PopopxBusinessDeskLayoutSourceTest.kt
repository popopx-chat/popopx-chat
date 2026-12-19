package chat.popopx.app.business

import chat.popopx.common.business.bizRowStacked
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// The business screens once mounted bare `showCustomModal` content without `ModalView`, so the desk
// and connect sheet painted translucent glass over the still-visible previous page, their titles sat
// under the status bar, key/value rows collided on narrow widths, and fixed-height containers clipped
// card footers. These source contracts pin the four layout fixes per file; the pure predicate test
// pins the row-stacking rule itself.
class PopopxBusinessDeskLayoutSourceTest {

  private fun source(relativeUnderCommon: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relativeUnderCommon"), File(dir, relativeUnderCommon))) {
        if (candidate.isFile) return stripComments(candidate.readText())
      }
      dir = dir.parentFile
    }
    error("$relativeUnderCommon not found walking up from ${System.getProperty("user.dir")}")
  }

  private val businessDir = "common/src/commonMain/kotlin/chat/popopx/common/business"

  private fun stripComments(source: String): String =
    source.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
      .replace(Regex("""//[^\n]*"""), "")

  private fun funBody(source: String, signature: String): String? =
    Regex("""$signature[^{]*\{([\s\S]*?)\n\}""").find(source)?.groupValues?.get(1)

  @Test
  fun theDeskUsesTheOpaqueCardScreenModalScaffold() {
    val source = source("$businessDir/PopopxMyBusinessView.kt")
    val desk = funBody(source, "fun showPopopxBusinessDesk\\([^)]*\\)")
    assertNotNull(desk, "showPopopxBusinessDesk must exist")
    assertTrue(
      "showModalCloseable(cardScreen = true)" in desk,
      "the desk must route through the ModalView-backed card-screen scaffold so its Surface is opaque",
    )
    assertFalse(
      Regex("""showCustomModal\s*\{[^{}]*PopopxBusinessDesk""").containsMatchIn(source),
      "the desk must never mount bare showCustomModal without ModalView's opaque Surface",
    )
  }

  @Test
  fun theTicketSheetIsOpaqueAndSafeAreaPadded() {
    val source = source("$businessDir/PopopxMyBusinessView.kt")
    val host = funBody(source, "private fun PopopxBusinessDesk\\([^)]*\\)")
    assertNotNull(host, "PopopxBusinessDesk must exist")
    val ticketModal = Regex("""ModalManager\.start\.showCustomModal\s*\{[^}]*ModalView\([\s\S]*?PopopxTicketSheet\(request, close\)""")
      .find(host)
    assertNotNull(
      ticketModal,
      "the ticket player must wrap its sheet in ModalView's opaque Surface (not a bare custom modal)",
    )
    assertTrue(
      "showAppBar = false" in ticketModal.value && "cardScreen = true" in ticketModal.value,
      "the ticket sheet owns its header, so ModalView must not draw a second app bar over it",
    )
    val sheet = funBody(source, "private fun PopopxTicketSheet\\([^)]*\\)")
    assertNotNull(sheet, "PopopxTicketSheet must exist")
    assertTrue("background(MaterialTheme.colors.background)" in sheet, "ticket sheet paints an opaque theme surface")
    assertTrue("statusBarsPadding()" in sheet, "ticket header must sit below the status bar")
    assertTrue("navigationBarsPadding()" in sheet, "ticket web view must clear the navigation bar")
    assertTrue("BackHandler(onBack = close)" in sheet, "system back closes the sheet with its header button")
  }

  @Test
  fun theConnectSheetHostsUseTheOpaqueCardScreenScaffold() {
    val sheet = source("$businessDir/PopopxBusinessConnectSheet.kt")
    assertEquals(
      1,
      Regex("""ColumnWithScrollBar\s*\{""").findAll(sheet).count(),
      "the connect sheet uses the app-bar-aware scroll column for top and bottom insets",
    )
    assertTrue(
      "AppBarTitle(titleText, withPadding = false)" in sheet,
      "the sheet title relies on the scroll column's app-bar spacer instead of a bare header",
    )
    val hosts = listOf(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ChatListView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/newchat/NewChatView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/UserPicker.kt",
    )
    hosts.forEach { path ->
      val hostSource = source(path)
      assertTrue(
        Regex("""showModalCloseable\(cardScreen = true\)\s*\{[^}]*PopopxBusinessConnectSheet\(""").containsMatchIn(hostSource),
        "$path must present the connect sheet through showModalCloseable(cardScreen = true)",
      )
      assertFalse(
        Regex("""showCustomModal\s*\{[^{}]*PopopxBusinessConnectSheet\(""").containsMatchIn(hostSource),
        "$path must not mount the connect sheet bare (transparent over the previous page)",
      )
    }
  }

  @Test
  fun theDeskKeepsTheSafeAreaScrollScaffoldAndExpandsEveryCardList() {
    val source = source("$businessDir/PopopxMyBusinessView.kt")
    assertEquals(
      2,
      Regex("""ColumnWithScrollBar\s*\{""").findAll(source).count(),
      "both the my-business page and the desk keep their status/nav-aware scroll region",
    )
    assertFalse("verticalScroll(" in source, "no nested verticalScroll may compete with ColumnWithScrollBar")
    assertFalse("LazyColumn" in source, "business desk cards are plain expandable columns, not nested lazy lists")
    assertTrue(
      "AppBarTitle(connection.displayName, withPadding = false)" in source,
      "the desk title relies on the scroll column's horizontal padding instead of double-padding itself",
    )
    listOf("videoCards", "orderCards", "catalogCards", "slotCards").forEach { list ->
      assertTrue(
        Regex("""$list\.forEach \{ card ->[\s\S]*?PopopxBusinessCardView\(card""").containsMatchIn(source),
        "$list must render every card in a scrollable column (no clipped slice)",
      )
    }
  }

  @Test
  fun bizRowsUseBoundedLabelsAndStackLongValues() {
    val cards = source("$businessDir/PopopxBusinessCardUi.kt")
    val body = funBody(cards, "internal fun BizRow\\([^)]*\\)")
    assertNotNull(body, "BizRow must exist")
    assertTrue("bizRowStacked(value, stacked)" in body, "BizRow must delegate its mode to the pure predicate")
    val stackedBranch = Regex("""if \(bizRowStacked[\s\S]*?\) \{([\s\S]*?)\n  \} else \{""")
      .find(body)?.groupValues?.get(1)
    assertNotNull(stackedBranch, "BizRow must have a stacked column branch")
    assertTrue("Column(" in stackedBranch && "fillMaxWidth()" in stackedBranch, "long values stack vertically")
    val inlineBranch = body.substringAfter("} else {", "")
    assertNotNull(inlineBranch, "BizRow must have an inline row branch")
    assertTrue(
      Regex("""widthIn\(min = 76\.dp, max = 112\.dp\)""").containsMatchIn(inlineBranch),
      "inline labels get a bounded/minimum width so short values line up",
    )
    assertTrue("maxLines = 1" in inlineBranch, "inline labels never wrap into the value column")
    assertTrue(
      Regex("""value[\s\S]*?Modifier\.weight\(1f\)""").containsMatchIn(inlineBranch) ||
        Regex("""Modifier\.weight\(1f\)[\s\S]*?value""").containsMatchIn(inlineBranch),
      "the value takes the remaining width with weight(1f)",
    )
    assertTrue(
      "bizRowStacked(value, stacked)" in cards,
      "the stacking predicate must be wired into BizRow",
    )
    val scopesCalls = Regex(
      """BizRow\(\s*stringResource\(MR\.strings\.biz_connection_scopes\),[\s\S]*?stacked = true,?\s*\)""",
    ).findAll(source("$businessDir/PopopxMyBusinessView.kt")).count()
    assertEquals(2, scopesCalls, "both connection card and desk header stack the multi-scope value")
  }

  @Test
  fun businessCardsHaveNoFixedHeightClippers() {
    val cards = source("$businessDir/PopopxBusinessCardUi.kt")
    val withoutSpacers = cards.replace(Regex("""Spacer\(Modifier\.height\([^)]*\)\)"""), "")
    val fixedHeights = Regex("""\.height\(\s*(?!4\.dp)[0-9]+\.dp\s*\)""").findAll(withoutSpacers).map { it.value }.toList()
    assertTrue(
      fixedHeights.isEmpty(),
      "card bodies must wrap their content; only the 4dp progress bar may fix a height: $fixedHeights",
    )
    assertFalse("requiredHeight(" in withoutSpacers, "no card row may force a height that clips multi-line text")
    assertFalse("heightIn(max" in withoutSpacers, "no nested maxHeight cap may truncate card footers")
  }

  @Test
  fun bizRowStackingPredicateKeepsShortValuesInlineAndStacksLongOrScopedOnes() {
    assertFalse(bizRowStacked("a9f7f49fffa1b4d2…", stacked = false))
    assertFalse(bizRowStacked("123456789012345678", stacked = false))
    assertTrue(bizRowStacked("1234567890123456789", stacked = false))
    assertTrue(bizRowStacked("line one\nline two", stacked = false))
    assertTrue(bizRowStacked("商品目录, 订单", stacked = true))
  }
}
