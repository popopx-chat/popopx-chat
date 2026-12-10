package chat.popopx.app.discover

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Discover localization pass, pinned at the resource layer: the 101 keys this round added must
 * exist in the five shipped files, the Chinese file must carry real (non-identity, CJK) text for
 * every one of them, and the placeholder-bearing keys must keep their exact placeholder set.
 *
 * Service *titles* are the one deliberate exception outside Chinese: iOS ships the ten brand names
 * in English in ar/ko/pt-BR, and this client mirrors that surface (the same English string is also
 * the `NSLocalizedString` key there). That choice is pinned here so a future pass cannot silently
 * "fix" it without deciding it.
 */
class DiscoverLocalizationTest {
  private val locales = listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")

  private val serviceTokens = listOf(
    "shadow_cos", "zero_trust_warroom", "zerotrace_studio", "solo_autopilot", "creator_paywall_hub",
    "edge_compute_mesh", "morning_tv", "phantom_sentinel", "chrono_ark", "health_sentinel",
  )

  private val serviceTitleKeys = serviceTokens.map { "discover_service_${it}_title" }

  /** Every key this round added to the moko files (101 = 83 catalogue + 18 local-AI). */
  private val addedKeys: List<String> = buildList {
    add("discover_section_work_title")
    add("discover_section_compute_title")
    add("discover_section_sanctuary_title")
    add("discover_filter_all")
    add("discover_section_work_filter")
    add("discover_section_compute_filter")
    add("discover_section_sanctuary_filter")
    serviceTokens.forEach { add("discover_service_${it}_title") }
    serviceTokens.forEach { add("discover_service_${it}_tagline") }
    listOf(
      "runs_on_your_machine", "reads_only_authorised_folders", "works_with_no_account",
      "blind_watermark_per_copy", "removes_camera_fingerprints", "queues_overnight",
      "you_set_the_price", "settled_per_job", "you_decide_what_to_lend", "no_recommendation_feed",
      "fires_on_your_clock", "no_model_in_the_path", "one_tap_state_machine", "encrypted_at_rest",
      "opens_after_your_date", "reports_parsed_offline",
    ).forEach { add("discover_highlight_$it") }
    listOf(
      "shadow_cos" to listOf("briefing", "negotiation_prompt", "generate"),
      "zero_trust_warroom" to listOf("assign", "trace", "registry"),
      "zerotrace_studio" to listOf("strip", "anchor", "broadcast"),
      "solo_autopilot" to listOf("run", "script", "generate"),
      "creator_paywall_hub" to listOf("grant", "red_packet", "ledger"),
      "edge_compute_mesh" to listOf("offer", "enable", "settle"),
      "morning_tv" to listOf("broadcast", "digest", "schedule"),
      "phantom_sentinel" to listOf("lock_all", "probe", "status"),
      "chrono_ark" to listOf("heartbeat", "seal", "check"),
      "health_sentinel" to listOf("read", "binaural", "report"),
    ).forEach { (service, actions) -> actions.forEach { add("discover_menu_${service}_$it") } }
    add("discover_price_credits_format")
    add("discover_price_usage")
    add("discover_status_running")
    add("discover_status_running_auto_renew")
    add("discover_status_paused")
    add("discover_status_expires_today")
    add("discover_status_not_activated")
    add("discover_status_waiting_credits")
    add("discover_pairing_rejected")
    add("discover_console_local_only")
    listOf(
      "local_ai_portal_title", "local_ai_tier_current_format", "local_ai_tier_ollama",
      "local_ai_tier_mnn", "local_ai_tier_rules", "local_ai_tier_checking",
      "local_ai_preference_section", "local_ai_preference_auto", "local_ai_preference_builtin",
      "local_ai_preference_rules", "local_ai_preference_note", "local_ai_refresh_action",
      "local_ai_summaries_section", "local_ai_health_entry_note", "local_ai_summary_entry_note_format",
      "local_ai_summary_entry_empty", "local_ai_summary_loading", "local_ai_summary_failed",
    ).forEach { add(it) }
  }

  private val placeholderKeys = listOf(
    "discover_price_credits_format",
    "local_ai_tier_current_format",
    "local_ai_summary_entry_note_format",
  )

  @Test
  fun everyAddedKeyExistsAndIsNotEmptyInAllFiveLocales() {
    val tables = locales.associateWith(::mokoStrings)
    for (locale in locales) {
      val table = tables.getValue(locale)
      for (key in addedKeys) {
        val value = table[key]
        assertTrue(value != null && value.isNotBlank(), "$locale/$key is missing or empty")
      }
    }
  }

  @Test
  fun theChineseLocaleCarriesTranslatedTextForEveryAddedKey() {
    val base = mokoStrings("base")
    val zh = mokoStrings("zh-rCN")
    for (key in addedKeys) {
      val value = zh.getValue(key)
      assertTrue(
        value != base.getValue(key),
        "zh-rCN/$key is identical to the English base - the value was never translated: $value",
      )
      assertTrue(
        value.any { it.code in 0x4E00..0x9FFF },
        "zh-rCN/$key contains no Chinese text: $value",
      )
    }
  }

  @Test
  fun theServiceTitlesStayBrandIdenticalOutsideChineseAsOnIos() {
    val base = mokoStrings("base")
    for (locale in listOf("ar", "ko", "pt-rBR")) {
      val table = mokoStrings(locale)
      for (key in serviceTitleKeys) {
        assertEquals(
          base.getValue(key),
          table.getValue(key),
          "$locale/$key should stay the English brand name, as iOS ships it",
        )
      }
    }
  }

  @Test
  fun thePlaceholderKeysKeepTheirPlaceholderInEveryLocale() {
    val tables = locales.associateWith(::mokoStrings)
    for (key in placeholderKeys) {
      val expected = placeholders(tables.getValue("base").getValue(key))
      assertTrue(expected.isNotEmpty(), "base/$key is supposed to carry a placeholder")
      for (locale in locales) {
        assertEquals(
          expected,
          placeholders(tables.getValue(locale).getValue(key)),
          "$locale/$key changed its placeholders",
        )
      }
    }
  }

  /** The conversion characters (`%1$s` → "s", `%d` → "d"), order-insensitive. */
  private fun placeholders(value: String): List<String> =
    Regex("""%(\d+\$)?[a-z]""").findAll(value).map { it.value.last().toString() }.sorted().toList()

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
