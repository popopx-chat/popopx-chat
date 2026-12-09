package chat.popopx.desktop.shell

import kotlin.test.Test
import kotlin.test.assertEquals

// The rail capsule, the Me row and the card's Manage button all bump one counter; the workbench
// effect asks this decision so a re-click can never push a second Linked panel onto the stack.
class LinkedPanelToggleTest {
  @Test
  fun firstClickOpensTheSinglePanel() {
    assertEquals(LinkedPanelToggle.Open, linkedPanelToggle(topIsLinked = false, linkedOpen = false))
  }

  @Test
  fun clickingTheEntryWhileItsPanelIsOnTopClosesIt() {
    assertEquals(LinkedPanelToggle.Close, linkedPanelToggle(topIsLinked = true, linkedOpen = true))
  }

  @Test
  fun clickingWhileThePanelIsBuriedKeepsBothModals() {
    assertEquals(LinkedPanelToggle.Keep, linkedPanelToggle(topIsLinked = false, linkedOpen = true))
  }
}
