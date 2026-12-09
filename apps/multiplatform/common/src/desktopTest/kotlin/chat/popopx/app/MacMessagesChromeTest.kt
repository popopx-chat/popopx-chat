package chat.popopx.app

import androidx.compose.ui.unit.dp
import chat.popopx.common.views.chatlist.PopopxMacMessagesChrome
import chat.popopx.common.views.chatlist.popopxDesktopStatusStackHeight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MacMessagesChromeTest {
  @Test
  fun macOSMessagesHeaderCollapsesToASingleNavigationRow() {
    assertEquals(1, PopopxMacMessagesChrome.headerRows(desktop = true))
    assertEquals(2, PopopxMacMessagesChrome.headerRows(desktop = false))
    assertFalse(PopopxMacMessagesChrome.showsStatusRow(desktop = true))
    assertTrue(PopopxMacMessagesChrome.showsStatusRow(desktop = false))
  }

  @Test
  fun macOSMessagesListDropsTheBottomBarAndConnectBanners() {
    assertFalse(PopopxMacMessagesChrome.showsOneHandToggleCard(desktop = true))
    assertFalse(PopopxMacMessagesChrome.showsConnectBanner(desktop = true))
    assertTrue(PopopxMacMessagesChrome.showsOneHandToggleCard(desktop = false))
    assertTrue(PopopxMacMessagesChrome.showsConnectBanner(desktop = false))
  }

  @Test
  fun macOSMessagesKeepsNewLinkAndPasteRoutesInThePlusMenu() {
    assertTrue(PopopxMacMessagesChrome.plusMenuShowsPasteLink(desktop = true))
    assertFalse(PopopxMacMessagesChrome.plusMenuShowsPasteLink(desktop = false))
  }

  @Test
  fun statusRowIsReservedOnAndroidOnly() {
    assertEquals(40.dp, PopopxMacMessagesChrome.statusRowReserve(android = true, height = 40.dp))
    assertEquals(0.dp, PopopxMacMessagesChrome.statusRowReserve(android = false, height = 40.dp))
  }

  @Test
  fun macOSHeaderStacksCapsulesAndBadgeOnTheirOwnLines() {
    // 4dp top + capsule line 48 + 4dp gap + badge line 48 + 8dp bottom, at the labelled tier.
    assertEquals(112.dp, popopxDesktopStatusStackHeight())
    assertEquals(112.dp, PopopxMacMessagesChrome.statusStackReserve(desktop = true, height = 112.dp))
    assertEquals(0.dp, PopopxMacMessagesChrome.statusStackReserve(desktop = false, height = 112.dp))
  }
}
