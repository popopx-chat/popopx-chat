package chat.popopx.common.views.commerce

import chat.popopx.common.commerce.PopopxInheritedEntitlement
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

// The entitlement sync row's caption. A dormant frame carries expiresAtMs = 0 by contract ("no
// deadline"), and rendering that as a date is what used to print "1970-01-01"; these pin the
// decision table so the epoch can never come back through a caption.

class PopopxEntitlementCaptionTest {
  private val notActive: String get() = generalGetString(MR.strings.ent_sync_not_active)
  private val dateShape = Regex("""\d{4}-\d{2}-\d{2}""")

  @Test
  fun aDormantSnapshotNeverRendersAnEpochDate() {
    val dormant = PopopxInheritedEntitlement(phaseWire = "dormant", updatedAtMs = 5)
    val caption = entSyncCaption(dormant)
    assertEquals(notActive, caption)
    assertFalse(dateShape.matches(caption), "a dormant row must not read as a date")
    assertFalse(caption.startsWith("1970"))
  }

  @Test
  fun aLitSnapshotWithoutADeadlineFallsBackToTheNotActiveCaption() {
    val litNoDeadline = PopopxInheritedEntitlement(phaseWire = "active", expiresAtMs = 0, updatedAtMs = 5)
    assertEquals(notActive, entSyncCaption(litNoDeadline))
  }

  @Test
  fun aLitSnapshotWithADeadlineRendersTheDay() {
    val lit = PopopxInheritedEntitlement(phaseWire = "active", expiresAtMs = 1_700_000_000_000, updatedAtMs = 5)
    val caption = entSyncCaption(lit)
    assertTrue(dateShape.matches(caption), "a lit row shows its expiry day: $caption")
    assertFalse(caption.startsWith("1970"))
    assertNotEquals(notActive, caption)
  }

  @Test
  fun aLifetimeTierShowsInfinityRegardlessOfTheEpochExpiry() {
    val lifetime = PopopxInheritedEntitlement(
      phaseWire = "active", tierWire = "lifetime", expiresAtMs = 0, updatedAtMs = 5,
    )
    assertEquals("∞", entSyncCaption(lifetime))
  }
}
