package chat.popopx.common.views.tabs

import chat.popopx.common.discover.PopopxDiscoverFilter
import chat.popopx.common.discover.PopopxDiscoverHighlight
import chat.popopx.common.discover.PopopxDiscoverSection
import chat.popopx.common.discover.PopopxDiscoverServiceStatus
import chat.popopx.common.discover.PopopxNodeMenuAction
import chat.popopx.common.discover.PopopxNodeServiceId
import chat.popopx.common.localai.PopopxLocalAiTier
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource

// Display copy for the Discover plaza. The model layer keeps its English strings — service ids,
// node display names and status sentences there are wire material (the node prints them back and
// `PopopxDiscoverCatalogTest` pins them); this file is the only place that turns them into the
// localized sentence a screen shows. Keys follow iOS one-for-one (the English text was the iOS
// localization key, translated in DiscoverCatalogModels.swift).

fun popopxDiscoverSectionHeading(section: PopopxDiscoverSection): StringResource =
  when (section) {
    PopopxDiscoverSection.PRODUCTIVITY -> MR.strings.discover_section_work_title
    PopopxDiscoverSection.COMPUTE -> MR.strings.discover_section_compute_title
    PopopxDiscoverSection.SANCTUARY -> MR.strings.discover_section_sanctuary_title
  }

fun popopxDiscoverFilterLabel(filter: PopopxDiscoverFilter): StringResource =
  when (filter) {
    PopopxDiscoverFilter.ALL -> MR.strings.discover_filter_all
    PopopxDiscoverFilter.PRODUCTIVITY -> MR.strings.discover_section_work_filter
    PopopxDiscoverFilter.COMPUTE -> MR.strings.discover_section_compute_filter
    PopopxDiscoverFilter.SANCTUARY -> MR.strings.discover_section_sanctuary_filter
  }

fun popopxServiceTitle(service: PopopxNodeServiceId): StringResource =
  when (service) {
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

fun popopxServiceTagline(service: PopopxNodeServiceId): StringResource =
  when (service) {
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

/** Keyed by the model's English constant; an unknown constant falls back to itself on screen. */
fun popopxHighlightLabel(highlight: String): StringResource? =
  when (highlight) {
    PopopxDiscoverHighlight.RUNS_ON_YOUR_MACHINE -> MR.strings.discover_highlight_runs_on_your_machine
    PopopxDiscoverHighlight.READS_ONLY_AUTHORISED_FOLDERS -> MR.strings.discover_highlight_reads_only_authorised_folders
    PopopxDiscoverHighlight.WORKS_WITH_NO_ACCOUNT -> MR.strings.discover_highlight_works_with_no_account
    PopopxDiscoverHighlight.BLIND_WATERMARK_PER_COPY -> MR.strings.discover_highlight_blind_watermark_per_copy
    PopopxDiscoverHighlight.REMOVES_CAMERA_FINGERPRINTS -> MR.strings.discover_highlight_removes_camera_fingerprints
    PopopxDiscoverHighlight.QUEUES_OVERNIGHT -> MR.strings.discover_highlight_queues_overnight
    PopopxDiscoverHighlight.YOU_SET_THE_PRICE -> MR.strings.discover_highlight_you_set_the_price
    PopopxDiscoverHighlight.SETTLED_PER_JOB -> MR.strings.discover_highlight_settled_per_job
    PopopxDiscoverHighlight.YOU_DECIDE_WHAT_TO_LEND -> MR.strings.discover_highlight_you_decide_what_to_lend
    PopopxDiscoverHighlight.NO_RECOMMENDATION_FEED -> MR.strings.discover_highlight_no_recommendation_feed
    PopopxDiscoverHighlight.FIRES_ON_YOUR_CLOCK -> MR.strings.discover_highlight_fires_on_your_clock
    PopopxDiscoverHighlight.NO_MODEL_IN_THE_PATH -> MR.strings.discover_highlight_no_model_in_the_path
    PopopxDiscoverHighlight.ONE_TAP_STATE_MACHINE -> MR.strings.discover_highlight_one_tap_state_machine
    PopopxDiscoverHighlight.ENCRYPTED_AT_REST -> MR.strings.discover_highlight_encrypted_at_rest
    PopopxDiscoverHighlight.OPENS_AFTER_YOUR_DATE -> MR.strings.discover_highlight_opens_after_your_date
    PopopxDiscoverHighlight.REPORTS_PARSED_OFFLINE -> MR.strings.discover_highlight_reports_parsed_offline
    else -> null
  }

/** Keyed by (service, action token) — the token is what the node executes, so the key cannot drift. */
fun popopxMenuActionLabel(action: PopopxNodeMenuAction): StringResource? =
  when (action.serviceId to action.action) {
    PopopxNodeServiceId.ShadowCos to "briefing" -> MR.strings.discover_menu_shadow_cos_briefing
    PopopxNodeServiceId.ShadowCos to "negotiation_prompt" -> MR.strings.discover_menu_shadow_cos_negotiation_prompt
    PopopxNodeServiceId.ShadowCos to "generate" -> MR.strings.discover_menu_shadow_cos_generate
    PopopxNodeServiceId.ZeroTrustWarroom to "assign" -> MR.strings.discover_menu_zero_trust_warroom_assign
    PopopxNodeServiceId.ZeroTrustWarroom to "trace" -> MR.strings.discover_menu_zero_trust_warroom_trace
    PopopxNodeServiceId.ZeroTrustWarroom to "registry" -> MR.strings.discover_menu_zero_trust_warroom_registry
    PopopxNodeServiceId.ZerotraceStudio to "strip" -> MR.strings.discover_menu_zerotrace_studio_strip
    PopopxNodeServiceId.ZerotraceStudio to "anchor" -> MR.strings.discover_menu_zerotrace_studio_anchor
    PopopxNodeServiceId.ZerotraceStudio to "broadcast" -> MR.strings.discover_menu_zerotrace_studio_broadcast
    PopopxNodeServiceId.SoloAutopilot to "run" -> MR.strings.discover_menu_solo_autopilot_run
    PopopxNodeServiceId.SoloAutopilot to "script" -> MR.strings.discover_menu_solo_autopilot_script
    PopopxNodeServiceId.SoloAutopilot to "generate" -> MR.strings.discover_menu_solo_autopilot_generate
    PopopxNodeServiceId.CreatorPaywallHub to "grant" -> MR.strings.discover_menu_creator_paywall_hub_grant
    PopopxNodeServiceId.CreatorPaywallHub to "red_packet" -> MR.strings.discover_menu_creator_paywall_hub_red_packet
    PopopxNodeServiceId.CreatorPaywallHub to "ledger" -> MR.strings.discover_menu_creator_paywall_hub_ledger
    PopopxNodeServiceId.EdgeComputeMesh to "offer" -> MR.strings.discover_menu_edge_compute_mesh_offer
    PopopxNodeServiceId.EdgeComputeMesh to "enable" -> MR.strings.discover_menu_edge_compute_mesh_enable
    PopopxNodeServiceId.EdgeComputeMesh to "settle" -> MR.strings.discover_menu_edge_compute_mesh_settle
    PopopxNodeServiceId.MorningTv to "broadcast" -> MR.strings.discover_menu_morning_tv_broadcast
    PopopxNodeServiceId.MorningTv to "digest" -> MR.strings.discover_menu_morning_tv_digest
    PopopxNodeServiceId.MorningTv to "schedule" -> MR.strings.discover_menu_morning_tv_schedule
    PopopxNodeServiceId.PhantomSentinel to "lock_all" -> MR.strings.discover_menu_phantom_sentinel_lock_all
    PopopxNodeServiceId.PhantomSentinel to "probe" -> MR.strings.discover_menu_phantom_sentinel_probe
    PopopxNodeServiceId.PhantomSentinel to "status" -> MR.strings.discover_menu_phantom_sentinel_status
    PopopxNodeServiceId.ChronoArk to "heartbeat" -> MR.strings.discover_menu_chrono_ark_heartbeat
    PopopxNodeServiceId.ChronoArk to "seal" -> MR.strings.discover_menu_chrono_ark_seal
    PopopxNodeServiceId.ChronoArk to "check" -> MR.strings.discover_menu_chrono_ark_check
    PopopxNodeServiceId.HealthSentinel to "read" -> MR.strings.discover_menu_health_sentinel_read
    PopopxNodeServiceId.HealthSentinel to "binaural" -> MR.strings.discover_menu_health_sentinel_binaural
    PopopxNodeServiceId.HealthSentinel to "report" -> MR.strings.discover_menu_health_sentinel_report
    else -> null
  }

fun popopxStatusLabel(status: PopopxDiscoverServiceStatus): StringResource =
  when (status) {
    PopopxDiscoverServiceStatus.NotActivated -> MR.strings.discover_status_not_activated
    is PopopxDiscoverServiceStatus.Active ->
      if (status.autoRenew) MR.strings.discover_status_running_auto_renew else MR.strings.discover_status_running
    is PopopxDiscoverServiceStatus.ExpiringToday -> MR.strings.discover_status_expires_today
    is PopopxDiscoverServiceStatus.AwaitingBalance -> MR.strings.discover_status_waiting_credits
    PopopxDiscoverServiceStatus.Expired -> MR.strings.discover_status_paused
    PopopxDiscoverServiceStatus.Metered -> MR.strings.discover_price_usage
  }

fun popopxLocalAiTierLabel(tier: PopopxLocalAiTier): StringResource =
  when (tier) {
    PopopxLocalAiTier.Ollama -> MR.strings.local_ai_tier_ollama
    PopopxLocalAiTier.Builtin -> MR.strings.local_ai_tier_mnn
    PopopxLocalAiTier.Rules -> MR.strings.local_ai_tier_rules
  }
