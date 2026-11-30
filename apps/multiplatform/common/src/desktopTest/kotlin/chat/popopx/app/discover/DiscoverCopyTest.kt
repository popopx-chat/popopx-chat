package chat.popopx.app.discover

import chat.popopx.common.discover.PopopxDiscoverCopy
import chat.popopx.common.discover.PopopxDiscoverHighlight
import chat.popopx.common.discover.PopopxDiscoverSection
import chat.popopx.common.discover.PopopxNodeCycleCost
import chat.popopx.common.discover.PopopxNodeServiceId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The plain-language pass, pinned where it is user-visible.
 *
 * Two halves. The catalogue half asserts that the headings, filter chips, taglines, highlights and
 * menu buttons carry none of the old jargon and still pin the sentences that replaced it - a future
 * edit that reintroduces "state machine" or a bare percent sign fails here, not after a screenshot
 * review. The resource half reads the four shipped moko locales directly: W4 rewrote values in place
 * under unchanged keys, so the key census in `check-i18n-complete.py` cannot see a half-finished
 * migration - only comparing the stored sentence against the retired English one can.
 *
 * The catalogue half cannot use the generated `MR`: the test source set builds its own moko `MR`
 * without the app's strings. The resource half therefore parses the XML files, located by walking up
 * from the test's working directory (the Gradle project dir) - if the tree cannot be found the test
 * fails loudly instead of passing vacuously.
 */
class DiscoverCopyTest {
  private val locales = listOf("base", "ar", "ko", "pt-rBR")

  /** The keys W4 rewrote in place (PopopxDiscoverCatalog.kt / strings.xml diff of the same commit). */
  private val migratedKeys = listOf(
    "discover_bond_action",
    "discover_pairing_title",
    "discover_pairing_intro",
    "discover_node_chat_picker_title",
    "discover_banner_no_node",
    "discover_banner_connected_format",
    "discover_banner_idle",
    "discover_banner_needs_chat",
    "webrtc_ice_servers",
    "your_ICE_servers",
    "saved_ICE_servers_will_be_removed",
  )

  /** The retired English sentences. A locale still carrying one of these was not migrated. */
  private val retiredValues = listOf(
    "Bond a Mac",
    "Bond a Mac node",
    "Open the POPOPX Mac node, go to wizard step 2 and scan its QR code.",
    "Which conversation is this Mac?",
    "No Mac node bonded",
    "Bonded, not responding",
    "Bonded, but no conversation is attached yet",
    "WebRTC ICE servers",
    "Your ICE servers",
    "Saved WebRTC ICE servers will be removed.",
  )

  /** Jargon the pass removed from user-visible catalogue copy. Matched case-insensitively. */
  private val retiredJargon = listOf(
    "state machine",
    "protocol fee",
    "WebRTC",
    "Metered",
    "Bonded",
    "bond node",
    "Bond a Mac",
  )

  @Test
  fun theCatalogueCarriesNoneOfTheRetiredJargon() {
    val corpus = catalogueCopy()
    for ((where, value) in corpus) {
      for (jargon in retiredJargon) {
        assertFalse(
          value.lowercase().contains(jargon.lowercase()),
          "$where still says '$jargon': $value",
        )
      }
      assertFalse(
        Regex("\\bICE\\b").containsMatchIn(value),
        "$where still says 'ICE': $value",
      )
      assertFalse(value.contains('%'), "$where contains a bare percent sign: $value")
    }
  }

  @Test
  fun theReplacementCopyIsThePinnedSentence() {
    // Exact pins, because these are the sentences the review approved; a reword is a product decision.
    assertEquals("Computing power & sharing", PopopxDiscoverSection.COMPUTE.title)
    assertEquals("Home & wellbeing", PopopxDiscoverSection.SANCTUARY.title)
    assertEquals("Computing power", PopopxDiscoverSection.COMPUTE.filterTitle)
    assertEquals("Home", PopopxDiscoverSection.SANCTUARY.filterTitle)
    assertEquals("Pay per task", PopopxNodeCycleCost.UsageBased.priceLabel)
    assertEquals(PopopxDiscoverCopy.USAGE_BASED_PRICE, PopopxNodeCycleCost.UsageBased.priceLabel)
    assertEquals("Paid per task, with a 10 percent service fee", PopopxDiscoverHighlight.SETTLED_PER_JOB)
    assertEquals("One tap, and you always see the state", PopopxDiscoverHighlight.ONE_TAP_STATE_MACHINE)
    assertEquals("No AI model involved", PopopxDiscoverHighlight.NO_MODEL_IN_THE_PATH)
    assertEquals(
      "Connect your Mac, accept tasks",
      PopopxNodeServiceId.EdgeComputeMesh.menuActions[1].title,
    )
    // The wire identities did not move in the same pass: storage keys and engine ids are not copy.
    assertEquals(listOf("productivity", "compute", "sanctuary"), PopopxDiscoverSection.entries.map { it.rawValue })
    assertEquals("Edge Compute Mesh", PopopxNodeServiceId.EdgeComputeMesh.nodeDisplayName)
  }

  @Test
  fun everyRetiredSentenceIsGoneFromTheFourShippedLocales() {
    val tables = locales.associateWith { locale -> mokoStrings(locale) }
    for (locale in locales) {
      val table = tables.getValue(locale)
      for (key in migratedKeys) {
        val value = table[key]
        assertTrue(value != null && value.isNotBlank(), "$locale/$key is missing or empty")
        for (retired in retiredValues) {
          assertFalse(
            value!!.contains(retired),
            "$locale/$key still carries the retired sentence '$retired': $value",
          )
        }
      }
    }
    // The one placeholder must survive translation; its absence would print a broken banner.
    for (locale in locales) {
      val value = tables.getValue(locale).getValue("discover_banner_connected_format")
      assertTrue(value.contains("%1\$s"), "$locale/discover_banner_connected_format lost its %1\$s placeholder: $value")
    }
    // A translated locale repeating the new English sentence means the migration fell back to base.
    val base = tables.getValue("base")
    for (locale in locales - "base") {
      for (key in migratedKeys) {
        assertTrue(
          tables.getValue(locale).getValue(key) != base.getValue(key),
          "$locale/$key is identical to the English base - the value was never translated",
        )
      }
    }
  }

  private fun catalogueCopy(): List<Pair<String, String>> {
    val copy = mutableListOf<Pair<String, String>>()
    for (section in PopopxDiscoverSection.entries) {
      copy += "section ${section.rawValue} title" to section.title
      copy += "section ${section.rawValue} filterTitle" to section.filterTitle
    }
    for (service in PopopxNodeServiceId.entries) {
      copy += "tagline ${service.rawValue}" to service.tagline
      service.highlights.forEachIndexed { index, highlight -> copy += "highlight ${service.rawValue}[$index]" to highlight }
      service.menuActions.forEach { copy += "menu ${it.id}" to it.title }
      copy += "price ${service.rawValue}" to service.cycleCost.priceLabel
    }
    copy += "pairing notice" to PopopxDiscoverCopy.GENERIC_PAIRING_NOTICE
    copy += "no node notice" to PopopxDiscoverCopy.NO_NODE_BONDED_NOTICE
    copy += "shortfall title" to PopopxDiscoverCopy.SHORTFALL_TITLE
    return copy
  }

  private fun mokoStrings(locale: String): Map<String, String> {
    val file = File(mokoResourcesRoot(), "$locale/strings.xml")
    assertTrue(file.isFile, "missing moko resource file: ${file.path}")
    val text = file.readText()
    return Regex("""<string name="([^"]+)">(.*?)</string>""", setOf(RegexOption.DOT_MATCHES_ALL))
      .findAll(text)
      .associate { it.groupValues[1] to it.groupValues[2] }
  }

  /** Find `common/src/commonMain/moko-resources` from the Gradle project dir (or any parent of it). */
  private fun mokoResourcesRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        File(dir, "apps/multiplatform/common/src/commonMain/moko-resources"),
        File(dir, "common/src/commonMain/moko-resources"),
        File(dir, "src/commonMain/moko-resources"),
      )) {
        if (candidate.isDirectory) return candidate
      }
      dir = dir.parentFile
    }
    throw AssertionError("cannot locate moko-resources from ${System.getProperty("user.dir")}")
  }
}
