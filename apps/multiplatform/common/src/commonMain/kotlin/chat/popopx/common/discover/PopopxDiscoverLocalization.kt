package chat.popopx.common.discover

import chat.popopx.common.platform.localizedForLocale
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import java.util.Locale

// Display copy for the Discover service catalogue. The wire literals (raw ids, action tokens,
// nodeDisplayName used by result-card detection, ledger remarks) stay in PopopxDiscoverCatalog and
// PopopxDiscoverCopy; everything a person reads here comes from moko resources keyed by locale.

enum class PopopxDiscoverLanguage(val resourceTag: String) {
  EN("en"),
  ZH_CN("zh-CN"),
  ZH_TW("zh-TW"),
  AR("ar"),
  KO("ko"),
  PT_BR("pt-BR"),
}

internal enum class PopopxDiscoverHighlightKey {
  RUNS_ON_YOUR_MACHINE,
  READS_ONLY_AUTHORISED_FOLDERS,
  WORKS_WITH_NO_ACCOUNT,
  BLIND_WATERMARK_PER_COPY,
  REMOVES_CAMERA_FINGERPRINTS,
  QUEUES_OVERNIGHT,
  YOU_SET_THE_PRICE,
  SETTLED_PER_JOB,
  YOU_DECIDE_WHAT_TO_LEND,
  NO_RECOMMENDATION_FEED,
  FIRES_ON_YOUR_CLOCK,
  NO_MODEL_IN_THE_PATH,
  ONE_TAP_STATE_MACHINE,
  ENCRYPTED_AT_REST,
  OPENS_AFTER_YOUR_DATE,
  REPORTS_PARSED_OFFLINE,
}

fun popopxCurrentDiscoverLanguage(): PopopxDiscoverLanguage =
  popopxDiscoverLanguageForTag(Locale.getDefault().toLanguageTag())

fun popopxDiscoverLanguageForTag(localeTag: String): PopopxDiscoverLanguage {
  val subtags = localeTag.trim()
    .replace('_', '-')
    .split('-')
    .map { it.trim().lowercase() }
    .filter { it.isNotEmpty() }
  return when (subtags.firstOrNull()) {
    "zh" -> if (subtags.drop(1).any { it == "tw" || it == "hk" || it == "mo" || it == "hant" }) {
      PopopxDiscoverLanguage.ZH_TW
    } else {
      PopopxDiscoverLanguage.ZH_CN
    }
    "ar" -> PopopxDiscoverLanguage.AR
    "ko" -> PopopxDiscoverLanguage.KO
    "pt" -> PopopxDiscoverLanguage.PT_BR
    else -> PopopxDiscoverLanguage.EN
  }
}

fun PopopxDiscoverSection.localizedTitle(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = popopxDiscoverSectionTitleResource(this).popopxDiscoverText(language)

fun PopopxDiscoverSection.localizedTitle(localeTag: String): String =
  localizedTitle(popopxDiscoverLanguageForTag(localeTag))

fun PopopxDiscoverSection.localizedFilterTitle(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = popopxDiscoverSectionFilterResource(this).popopxDiscoverText(language)

fun PopopxDiscoverSection.localizedFilterTitle(localeTag: String): String =
  localizedFilterTitle(popopxDiscoverLanguageForTag(localeTag))

fun PopopxDiscoverFilter.localizedTitle(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = popopxDiscoverFilterResource(this).popopxDiscoverText(language)

fun PopopxDiscoverFilter.localizedTitle(localeTag: String): String =
  localizedTitle(popopxDiscoverLanguageForTag(localeTag))

fun PopopxNodeCycleCost.localizedPriceLabel(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = when (this) {
  is PopopxNodeCycleCost.Credits ->
    String.format(Locale.ROOT, MR.strings.discover_price_format.popopxDiscoverText(language), amount)
  PopopxNodeCycleCost.UsageBased ->
    MR.strings.discover_status_pay_per_task.popopxDiscoverText(language)
}

fun PopopxNodeCycleCost.localizedPriceLabel(localeTag: String): String =
  localizedPriceLabel(popopxDiscoverLanguageForTag(localeTag))

fun PopopxNodeServiceId.localizedTitle(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = popopxDiscoverServiceTitleResource(this).popopxDiscoverText(language)

fun PopopxNodeServiceId.localizedTitle(localeTag: String): String =
  localizedTitle(popopxDiscoverLanguageForTag(localeTag))

fun PopopxNodeServiceId.localizedTagline(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = popopxDiscoverServiceTaglineResource(this).popopxDiscoverText(language)

fun PopopxNodeServiceId.localizedTagline(localeTag: String): String =
  localizedTagline(popopxDiscoverLanguageForTag(localeTag))

fun PopopxNodeServiceId.localizedHighlights(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): List<String> = popopxDiscoverHighlightKeys(this).map { it.popopxDiscoverResource().popopxDiscoverText(language) }

fun PopopxNodeServiceId.localizedHighlights(localeTag: String): List<String> =
  localizedHighlights(popopxDiscoverLanguageForTag(localeTag))

fun PopopxNodeServiceId.localizedMenuActions(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): List<PopopxNodeMenuAction> = menuActionTokens.map { token ->
  PopopxNodeMenuAction(
    title = popopxDiscoverActionResource(this, token).popopxDiscoverText(language),
    action = token,
    serviceId = this,
  )
}

fun PopopxNodeServiceId.localizedMenuActions(localeTag: String): List<PopopxNodeMenuAction> =
  localizedMenuActions(popopxDiscoverLanguageForTag(localeTag))

fun popopxDiscoverPairingNotice(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = MR.strings.discover_pairing_generic_notice.popopxDiscoverText(language)

fun popopxDiscoverPersistenceFailedNotice(
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = MR.strings.discover_notice_persistence_failed.popopxDiscoverText(language)

fun popopxDiscoverInsufficientCreditsNotice(
  service: PopopxNodeServiceId,
  required: Int,
  balance: Int,
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = String.format(
  Locale.ROOT,
  MR.strings.discover_notice_insufficient_credits_format.popopxDiscoverText(language),
  service.localizedTitle(language),
  required,
  balance,
)

fun popopxDiscoverActivationUnsupportedNotice(
  service: PopopxNodeServiceId,
  language: PopopxDiscoverLanguage = popopxCurrentDiscoverLanguage(),
): String = String.format(
  Locale.ROOT,
  MR.strings.discover_notice_activation_unsupported_format.popopxDiscoverText(language),
  service.localizedTitle(language),
)

internal fun popopxDiscoverHighlightText(
  key: PopopxDiscoverHighlightKey,
  language: PopopxDiscoverLanguage,
): String = key.popopxDiscoverResource().popopxDiscoverText(language)

private fun StringResource.popopxDiscoverText(language: PopopxDiscoverLanguage): String =
  localizedForLocale(language.resourceTag)

private fun popopxDiscoverSectionTitleResource(section: PopopxDiscoverSection): StringResource = when (section) {
  PopopxDiscoverSection.PRODUCTIVITY -> MR.strings.discover_section_productivity_title
  PopopxDiscoverSection.COMPUTE -> MR.strings.discover_section_compute_title
  PopopxDiscoverSection.SANCTUARY -> MR.strings.discover_section_sanctuary_title
}

private fun popopxDiscoverSectionFilterResource(section: PopopxDiscoverSection): StringResource = when (section) {
  PopopxDiscoverSection.PRODUCTIVITY -> MR.strings.discover_filter_productivity
  PopopxDiscoverSection.COMPUTE -> MR.strings.discover_filter_compute
  PopopxDiscoverSection.SANCTUARY -> MR.strings.discover_filter_home
}

private fun popopxDiscoverFilterResource(filter: PopopxDiscoverFilter): StringResource = when (filter) {
  PopopxDiscoverFilter.ALL -> MR.strings.discover_filter_all
  PopopxDiscoverFilter.PRODUCTIVITY -> MR.strings.discover_filter_productivity
  PopopxDiscoverFilter.COMPUTE -> MR.strings.discover_filter_compute
  PopopxDiscoverFilter.SANCTUARY -> MR.strings.discover_filter_home
}

private fun popopxDiscoverServiceTitleResource(service: PopopxNodeServiceId): StringResource = when (service) {
  PopopxNodeServiceId.ShadowCos -> MR.strings.discover_service_shadow_cos_title
  PopopxNodeServiceId.ZeroTrustWarroom -> MR.strings.discover_service_zero_trust_warroom_title
  PopopxNodeServiceId.ZerotraceStudio -> MR.strings.discover_service_zerotrace_studio_title
  PopopxNodeServiceId.SoloAutopilot -> MR.strings.discover_service_solo_autopilot_title
  PopopxNodeServiceId.CreatorPaywallHub -> MR.strings.discover_service_creator_paywall_hub_title
  PopopxNodeServiceId.EdgeComputeMesh -> MR.strings.discover_service_edge_compute_mesh_title
  PopopxNodeServiceId.MorningTv -> MR.strings.discover_service_morning_tv_title
  PopopxNodeServiceId.PhantomSentinel -> MR.strings.discover_service_phantom_sentinel_title
  PopopxNodeServiceId.ChronoArk -> MR.strings.discover_service_chrono_ark_title
  PopopxNodeServiceId.HealthSentinel -> MR.strings.discover_service_health_sentinel_title
}

private fun popopxDiscoverServiceTaglineResource(service: PopopxNodeServiceId): StringResource = when (service) {
  PopopxNodeServiceId.ShadowCos -> MR.strings.discover_service_shadow_cos_tagline
  PopopxNodeServiceId.ZeroTrustWarroom -> MR.strings.discover_service_zero_trust_warroom_tagline
  PopopxNodeServiceId.ZerotraceStudio -> MR.strings.discover_service_zerotrace_studio_tagline
  PopopxNodeServiceId.SoloAutopilot -> MR.strings.discover_service_solo_autopilot_tagline
  PopopxNodeServiceId.CreatorPaywallHub -> MR.strings.discover_service_creator_paywall_hub_tagline
  PopopxNodeServiceId.EdgeComputeMesh -> MR.strings.discover_service_edge_compute_mesh_tagline
  PopopxNodeServiceId.MorningTv -> MR.strings.discover_service_morning_tv_tagline
  PopopxNodeServiceId.PhantomSentinel -> MR.strings.discover_service_phantom_sentinel_tagline
  PopopxNodeServiceId.ChronoArk -> MR.strings.discover_service_chrono_ark_tagline
  PopopxNodeServiceId.HealthSentinel -> MR.strings.discover_service_health_sentinel_tagline
}

private fun popopxDiscoverHighlightKeys(service: PopopxNodeServiceId): List<PopopxDiscoverHighlightKey> = when (service) {
  PopopxNodeServiceId.ShadowCos -> listOf(
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
    PopopxDiscoverHighlightKey.READS_ONLY_AUTHORISED_FOLDERS,
    PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT,
  )
  PopopxNodeServiceId.ZeroTrustWarroom -> listOf(
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
    PopopxDiscoverHighlightKey.BLIND_WATERMARK_PER_COPY,
    PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT,
  )
  PopopxNodeServiceId.ZerotraceStudio -> listOf(
    PopopxDiscoverHighlightKey.REMOVES_CAMERA_FINGERPRINTS,
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
    PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT,
  )
  PopopxNodeServiceId.SoloAutopilot -> listOf(
    PopopxDiscoverHighlightKey.QUEUES_OVERNIGHT,
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
    PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT,
  )
  PopopxNodeServiceId.CreatorPaywallHub -> listOf(
    PopopxDiscoverHighlightKey.YOU_SET_THE_PRICE,
    PopopxDiscoverHighlightKey.BLIND_WATERMARK_PER_COPY,
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
  )
  PopopxNodeServiceId.EdgeComputeMesh -> listOf(
    PopopxDiscoverHighlightKey.SETTLED_PER_JOB,
    PopopxDiscoverHighlightKey.YOU_DECIDE_WHAT_TO_LEND,
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
  )
  PopopxNodeServiceId.MorningTv -> listOf(
    PopopxDiscoverHighlightKey.NO_RECOMMENDATION_FEED,
    PopopxDiscoverHighlightKey.FIRES_ON_YOUR_CLOCK,
    PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT,
  )
  PopopxNodeServiceId.PhantomSentinel -> listOf(
    PopopxDiscoverHighlightKey.NO_MODEL_IN_THE_PATH,
    PopopxDiscoverHighlightKey.ONE_TAP_STATE_MACHINE,
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
  )
  PopopxNodeServiceId.ChronoArk -> listOf(
    PopopxDiscoverHighlightKey.ENCRYPTED_AT_REST,
    PopopxDiscoverHighlightKey.OPENS_AFTER_YOUR_DATE,
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
  )
  PopopxNodeServiceId.HealthSentinel -> listOf(
    PopopxDiscoverHighlightKey.REPORTS_PARSED_OFFLINE,
    PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT,
    PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE,
  )
}

private fun PopopxDiscoverHighlightKey.popopxDiscoverResource(): StringResource = when (this) {
  PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE -> MR.strings.discover_highlight_runs_on_your_machine
  PopopxDiscoverHighlightKey.READS_ONLY_AUTHORISED_FOLDERS -> MR.strings.discover_highlight_reads_only_authorised_folders
  PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT -> MR.strings.discover_highlight_works_with_no_account
  PopopxDiscoverHighlightKey.BLIND_WATERMARK_PER_COPY -> MR.strings.discover_highlight_blind_watermark_per_copy
  PopopxDiscoverHighlightKey.REMOVES_CAMERA_FINGERPRINTS -> MR.strings.discover_highlight_removes_camera_fingerprints
  PopopxDiscoverHighlightKey.QUEUES_OVERNIGHT -> MR.strings.discover_highlight_queues_overnight
  PopopxDiscoverHighlightKey.YOU_SET_THE_PRICE -> MR.strings.discover_highlight_you_set_the_price
  PopopxDiscoverHighlightKey.SETTLED_PER_JOB -> MR.strings.discover_highlight_settled_per_job
  PopopxDiscoverHighlightKey.YOU_DECIDE_WHAT_TO_LEND -> MR.strings.discover_highlight_you_decide_what_to_lend
  PopopxDiscoverHighlightKey.NO_RECOMMENDATION_FEED -> MR.strings.discover_highlight_no_recommendation_feed
  PopopxDiscoverHighlightKey.FIRES_ON_YOUR_CLOCK -> MR.strings.discover_highlight_fires_on_your_clock
  PopopxDiscoverHighlightKey.NO_MODEL_IN_THE_PATH -> MR.strings.discover_highlight_no_model_in_the_path
  PopopxDiscoverHighlightKey.ONE_TAP_STATE_MACHINE -> MR.strings.discover_highlight_one_tap_state_machine
  PopopxDiscoverHighlightKey.ENCRYPTED_AT_REST -> MR.strings.discover_highlight_encrypted_at_rest
  PopopxDiscoverHighlightKey.OPENS_AFTER_YOUR_DATE -> MR.strings.discover_highlight_opens_after_your_date
  PopopxDiscoverHighlightKey.REPORTS_PARSED_OFFLINE -> MR.strings.discover_highlight_reports_parsed_offline
}

private fun popopxDiscoverActionResource(service: PopopxNodeServiceId, action: String): StringResource = when (service) {
  PopopxNodeServiceId.ShadowCos -> when (action) {
    "briefing" -> MR.strings.discover_action_shadow_cos_briefing
    "negotiation_prompt" -> MR.strings.discover_action_shadow_cos_negotiation_prompt
    "generate" -> MR.strings.discover_action_shadow_cos_generate
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.ZeroTrustWarroom -> when (action) {
    "assign" -> MR.strings.discover_action_zero_trust_warroom_assign
    "trace" -> MR.strings.discover_action_zero_trust_warroom_trace
    "registry" -> MR.strings.discover_action_zero_trust_warroom_registry
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.ZerotraceStudio -> when (action) {
    "strip" -> MR.strings.discover_action_zerotrace_studio_strip
    "anchor" -> MR.strings.discover_action_zerotrace_studio_anchor
    "broadcast" -> MR.strings.discover_action_zerotrace_studio_broadcast
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.SoloAutopilot -> when (action) {
    "run" -> MR.strings.discover_action_solo_autopilot_run
    "script" -> MR.strings.discover_action_solo_autopilot_script
    "generate" -> MR.strings.discover_action_solo_autopilot_generate
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.CreatorPaywallHub -> when (action) {
    "grant" -> MR.strings.discover_action_creator_paywall_hub_grant
    "red_packet" -> MR.strings.discover_action_creator_paywall_hub_red_packet
    "ledger" -> MR.strings.discover_action_creator_paywall_hub_ledger
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.EdgeComputeMesh -> when (action) {
    "offer" -> MR.strings.discover_action_edge_compute_mesh_offer
    "enable" -> MR.strings.discover_action_edge_compute_mesh_enable
    "settle" -> MR.strings.discover_action_edge_compute_mesh_settle
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.MorningTv -> when (action) {
    "broadcast" -> MR.strings.discover_action_morning_tv_broadcast
    "digest" -> MR.strings.discover_action_morning_tv_digest
    "schedule" -> MR.strings.discover_action_morning_tv_schedule
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.PhantomSentinel -> when (action) {
    PopopxNodeWire.DETERMINISTIC_LOCK_ACTION -> MR.strings.discover_action_phantom_sentinel_lock_all
    "probe" -> MR.strings.discover_action_phantom_sentinel_probe
    "status" -> MR.strings.discover_action_phantom_sentinel_status
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.ChronoArk -> when (action) {
    "heartbeat" -> MR.strings.discover_action_chrono_ark_heartbeat
    "seal" -> MR.strings.discover_action_chrono_ark_seal
    "check" -> MR.strings.discover_action_chrono_ark_check
    else -> error("Unknown action ${service.rawValue}.$action")
  }
  PopopxNodeServiceId.HealthSentinel -> when (action) {
    "read" -> MR.strings.discover_action_health_sentinel_read
    "binaural" -> MR.strings.discover_action_health_sentinel_binaural
    "report" -> MR.strings.discover_action_health_sentinel_report
    else -> error("Unknown action ${service.rawValue}.$action")
  }
}
