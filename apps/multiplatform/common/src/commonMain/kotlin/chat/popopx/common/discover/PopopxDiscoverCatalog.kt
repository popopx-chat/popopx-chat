package chat.popopx.common.discover

// Ported from apps/ios/Shared/Features/Discover/DiscoverCatalogModels.swift — the ten official
// edge services, the billing vocabulary of the 30-day cycle, and the display-only console text.
//
// Every string that leaves or re-enters this device as data — service ids, action tokens, the
// node's result-card names, the pairing notice — is a WIRE LITERAL here, kept as a plain Kotlin
// constant rather than a resource lookup: iOS states the same rule for `nodeDisplayName`
// (DiscoverCatalogModels.swift:249-250, "**Never localized** — it is a wire literal, and
// `PopopxNodeResultCard.detect` matches on it") and for the ledger remarks
// (DiscoverSubscriptionManager.swift:619-621, "the sentence is frozen at the moment of the
// charge"). User-visible catalogue copy (section/filter names, service titles and taglines,
// highlights, menu-button titles, price chips and notices) lives in moko resources and resolves
// through PopopxDiscoverLocalization. The canonical English properties below resolve the base
// resources so the subscription engine's stored remarks and existing English contracts stay
// deterministic, while the UI calls the locale-aware helpers.
//
// Character counts are UTF-16 code units. On every field this module measures (ASCII ids, tokens,
// JSON payloads) that equals Swift's grapheme count; they diverge only off-ASCII, where the Kotlin
// count is larger, so the guards reject more, never less — the same convention the eco port took
// (PopopxEcoModels.kt:15-19).

/** Every numeric ceiling of the Discover module, in one place, each measured from the Swift. */
object PopopxDiscoverLimits {
  /** The signalling payload ceiling this module inherits from the commerce codec (`PopopxCommerceLimits.maximumSignalPayloadCharacters`, PopopxBadgeCreditsModels.swift:47). */
  const val MAXIMUM_SIGNAL_PAYLOAD_CHARACTERS = 1_024

  /** `PopopxNodeWire.segmentCount`, DiscoverCatalogModels.swift:56 — `serviceId`, `action`, `payload`. */
  const val SEGMENT_COUNT = 3

  /** `PopopxNodeWire.pairingOfferLifetime`, DiscoverCatalogModels.swift:77: 15 minutes, in seconds. */
  const val PAIRING_OFFER_LIFETIME_SECONDS = 15L * 60L

  /** An `iat`/`exp` beyond this cannot be multiplied to milliseconds without overflowing a Long. */
  const val MAXIMUM_OFFER_EPOCH_SECONDS = 4_000_000_000L

  /** `PopopxNodeWire.bridgeSecretMinimumCharacters`, DiscoverCatalogModels.swift:81. */
  const val BRIDGE_SECRET_MINIMUM_CHARACTERS = 16

  /** `DiscoverCopy.cycleDays`, DiscoverCatalogModels.swift:698. */
  const val CYCLE_DAYS = 30

  /** `PopopxDiscoverClock.cycleSeconds`, DiscoverSubscriptionManager.swift:96: 30 days. */
  const val CYCLE_SECONDS = 30L * 86_400L

  /** `PopopxDiscoverClock.cycleMilliseconds`, DiscoverSubscriptionManager.swift:100. */
  const val CYCLE_MILLIS = CYCLE_SECONDS * 1_000L

  /** `PopopxDiscoverClock.renewalWindowSeconds`, DiscoverSubscriptionManager.swift:97: 24 h. */
  const val RENEWAL_WINDOW_SECONDS = 24L * 3_600L

  /** `PopopxDiscoverClock.renewalWindowSeconds * 1_000`, the unit `millisecondsRemaining` is in. */
  const val RENEWAL_WINDOW_MILLIS = RENEWAL_WINDOW_SECONDS * 1_000L

  /** `PopopxDiscoverClock.secondsPerDay`, DiscoverSubscriptionManager.swift:98. */
  const val SECONDS_PER_DAY = 86_400L

  /** `PopopxDiscoverClock.maximumInboxRows`, DiscoverSubscriptionManager.swift:581. */
  const val MAXIMUM_INBOX_ROWS = 40

  /** `PopopxDiscoverNotice.categoryIdentifier`, DiscoverSubscriptionManager.swift:585 — a wire literal: the notification channel this module posts into and nothing else. */
  const val SHORTFALL_CHANNEL_ID = "popopx.discover.shortfall"
}

/**
 * The three plaza shelves (DiscoverCatalogModels.swift:168-200). The raw values are STORAGE keys:
 * a subscription is filed under its section's raw value on iOS, so renaming one re-reads an
 * existing subscription as unsectioned (:166-167). Titles are the iOS localization keys, verbatim.
 */
enum class PopopxDiscoverSection(val rawValue: String) {
  PRODUCTIVITY("productivity"),
  COMPUTE("compute"),
  SANCTUARY("sanctuary"),
  ;

  val id: String get() = rawValue

  /** The shelf heading (`title`, DiscoverCatalogModels.swift:175-181), canonical English. */
  val title: String
    get() = localizedTitle(PopopxDiscoverLanguage.EN)

  /** The filter chip, deliberately shorter than the heading (:183-191), canonical English. */
  val filterTitle: String
    get() = localizedFilterTitle(PopopxDiscoverLanguage.EN)

  val symbol: String
    get() = when (this) {
      PRODUCTIVITY -> "square.grid.2x2"
      COMPUTE -> "point.3.connected.trianglepath.dotted"
      SANCTUARY -> "house.and.flag"
    }

  companion object {
    fun from(rawValue: String): PopopxDiscoverSection? = entries.firstOrNull { it.rawValue == rawValue }
  }
}

/** The plaza filter (PopopxDiscoverView.swift:498-523). `ALL` is a case, not null, as on iOS. */
enum class PopopxDiscoverFilter(val rawValue: String) {
  ALL("all"),
  PRODUCTIVITY("productivity"),
  COMPUTE("compute"),
  SANCTUARY("sanctuary"),
  ;

  val id: String get() = rawValue

  /** Canonical English title; the UI resolves the current locale through [localizedTitle]. */
  val title: String
    get() = localizedTitle(PopopxDiscoverLanguage.EN)

  fun matches(section: PopopxDiscoverSection): Boolean =
    this == ALL || rawValue == section.rawValue
}

/**
 * What one 30-day cycle of a service costs (DiscoverCatalogModels.swift:208-229). MEASURED: there
 * is no tiered price — each service carries exactly one `cycleCost`, nine flat packs and one
 * metered node. `renewalCredits == null` is the answer that stops the renewal engine: a metered
 * service has no cycle to renew and must never be given a nominal figure (:213-215).
 */
sealed class PopopxNodeCycleCost {
  data class Credits(val amount: Int) : PopopxNodeCycleCost()

  data object UsageBased : PopopxNodeCycleCost()

  val renewalCredits: Int?
    get() = when (this) {
      is Credits -> amount
      UsageBased -> null
    }

  val isRenewable: Boolean get() = renewalCredits != null

  /** The canonical English price chip; the UI resolves the locale through [localizedPriceLabel]. */
  val priceLabel: String
    get() = localizedPriceLabel(PopopxDiscoverLanguage.EN)
}

/** One button of a service's bottom menu (DiscoverCatalogModels.swift:427-435). */
data class PopopxNodeMenuAction(val title: String, val action: String, val serviceId: PopopxNodeServiceId) {
  val id: String get() = "${serviceId.rawValue}.$action"

  val command: PopopxNodeCommand get() = PopopxNodeCommand(serviceId, action)
}

/**
 * The ten official service accounts, keyed by the host's `EngineKind` raw values
 * (DiscoverCatalogModels.swift:234-424). Those 10 strings are the whole interoperability surface
 * (:14-17): `NodeWire.parseCommand` on the host rejects a command whose first segment is not one
 * of them, so this list is a character-for-character mirror and must never be renamed for taste.
 */
enum class PopopxNodeServiceId(
  val rawValue: String,
  /**
   * The name the host prints in its result card — a WIRE MATCHING STRING used by
   * [PopopxNodeResultCard.detect], never localized (DiscoverCatalogModels.swift:248-263).
   */
  val nodeDisplayName: String,
  val symbol: String,
  val section: PopopxDiscoverSection,
  val cycleCost: PopopxNodeCycleCost,
) {
  ShadowCos(
    rawValue = "shadow_cos",
    nodeDisplayName = "Shadow Chief of Staff",
    symbol = "brain.head.profile",
    section = PopopxDiscoverSection.PRODUCTIVITY,
    cycleCost = PopopxNodeCycleCost.Credits(200),
  ),
  ZeroTrustWarroom(
    rawValue = "zero_trust_warroom",
    nodeDisplayName = "Zero-Trust War Room",
    symbol = "water.waves",
    section = PopopxDiscoverSection.PRODUCTIVITY,
    cycleCost = PopopxNodeCycleCost.Credits(500),
  ),
  ZerotraceStudio(
    rawValue = "zerotrace_studio",
    nodeDisplayName = "Zero-Trace Studio",
    symbol = "eye.slash",
    section = PopopxDiscoverSection.PRODUCTIVITY,
    cycleCost = PopopxNodeCycleCost.Credits(300),
  ),
  SoloAutopilot(
    rawValue = "solo_autopilot",
    nodeDisplayName = "Solo Autopilot",
    symbol = "film.stack",
    section = PopopxDiscoverSection.PRODUCTIVITY,
    cycleCost = PopopxNodeCycleCost.Credits(500),
  ),
  CreatorPaywallHub(
    rawValue = "creator_paywall_hub",
    nodeDisplayName = "Creator Paywall Hub",
    symbol = "play.tv",
    section = PopopxDiscoverSection.PRODUCTIVITY,
    cycleCost = PopopxNodeCycleCost.Credits(300),
  ),
  EdgeComputeMesh(
    rawValue = "edge_compute_mesh",
    nodeDisplayName = "Edge Compute Mesh",
    symbol = "point.3.connected.trianglepath.dotted",
    section = PopopxDiscoverSection.COMPUTE,
    cycleCost = PopopxNodeCycleCost.UsageBased,
  ),
  MorningTv(
    rawValue = "morning_tv",
    nodeDisplayName = "Morning TV",
    symbol = "sun.horizon",
    section = PopopxDiscoverSection.COMPUTE,
    cycleCost = PopopxNodeCycleCost.Credits(100),
  ),
  PhantomSentinel(
    rawValue = "phantom_sentinel",
    nodeDisplayName = "Phantom Sentinel",
    symbol = "lock.shield",
    section = PopopxDiscoverSection.SANCTUARY,
    cycleCost = PopopxNodeCycleCost.Credits(100),
  ),
  ChronoArk(
    rawValue = "chrono_ark",
    nodeDisplayName = "Chrono Ark",
    symbol = "hourglass",
    section = PopopxDiscoverSection.SANCTUARY,
    cycleCost = PopopxNodeCycleCost.Credits(200),
  ),
  HealthSentinel(
    rawValue = "health_sentinel",
    nodeDisplayName = "Health Sentinel",
    symbol = "heart.text.square",
    section = PopopxDiscoverSection.SANCTUARY,
    cycleCost = PopopxNodeCycleCost.Credits(200),
  ),
  ;

  val id: String get() = rawValue

  /** The canonical English plaza name; the UI resolves the current locale via [localizedTitle]. */
  val title: String get() = localizedTitle(PopopxDiscoverLanguage.EN)

  /** The canonical English tagline; the UI resolves the current locale via [localizedTagline]. */
  val tagline: String get() = localizedTagline(PopopxDiscoverLanguage.EN)

  /** The canonical English selling points; the UI resolves the current locale via [localizedHighlights]. */
  val highlights: List<String> get() = localizedHighlights(PopopxDiscoverLanguage.EN)

  /**
   * Three action tokens per service, and every token is in that engine's accepted set on the host
   * (`TenBusinessEngines.swift:2199-2325`, transcribed at DiscoverCatalogModels.swift:330-393).
   * A token outside that table is answered by the node's `unsupported(...)` card, which is a
   * protocol deviation, not a feature. Titles live in resources and resolve per locale.
   */
  internal val menuActionTokens: List<String>
    get() = when (this) {
      ShadowCos -> listOf("briefing", "negotiation_prompt", "generate")
      ZeroTrustWarroom -> listOf("assign", "trace", "registry")
      ZerotraceStudio -> listOf("strip", "anchor", "broadcast")
      SoloAutopilot -> listOf("run", "script", "generate")
      CreatorPaywallHub -> listOf("grant", "red_packet", "ledger")
      EdgeComputeMesh -> listOf("offer", "enable", "settle")
      MorningTv -> listOf("broadcast", "digest", "schedule")
      PhantomSentinel -> listOf(PopopxNodeWire.DETERMINISTIC_LOCK_ACTION, "probe", "status")
      ChronoArk -> listOf("heartbeat", "seal", "check")
      HealthSentinel -> listOf("read", "binaural", "report")
    }

  val menuActions: List<PopopxNodeMenuAction>
    get() = localizedMenuActions(PopopxDiscoverLanguage.EN)

  companion object {
    /** The host's `EngineKind` lookup: an unknown id is not a service, as on the wire. */
    fun from(rawValue: String): PopopxNodeServiceId? = entries.firstOrNull { it.rawValue == rawValue }
  }
}

/**
 * The five capability buckets the devices tier summarises (DiscoverCatalogModels.swift:432-484).
 * Each paid engine belongs to exactly one bucket, so "what can this Mac do for me" is a set union
 * over the services the user runs, not a second catalogue that could drift. [coverage] is the
 * invariant a future engine must keep: every service id appears in exactly one bucket.
 */
enum class PopopxNodeCapability(val rawValue: String) {
  COMPUTE_SANDBOX("computeSandbox"),
  SMART_HOME("smartHome"),
  CALENDAR("calendar"),
  VISUAL_SECURITY("visualSecurity"),
  IM_BRIDGE("imBridge"),
  ;

  val id: String get() = rawValue

  /** The engines that mount this capability. */
  val services: Set<PopopxNodeServiceId>
    get() =
      when (this) {
        COMPUTE_SANDBOX ->
          setOf(PopopxNodeServiceId.EdgeComputeMesh, PopopxNodeServiceId.SoloAutopilot, PopopxNodeServiceId.ZerotraceStudio)
        SMART_HOME -> setOf(PopopxNodeServiceId.MorningTv, PopopxNodeServiceId.HealthSentinel)
        CALENDAR -> setOf(PopopxNodeServiceId.ShadowCos, PopopxNodeServiceId.ChronoArk)
        VISUAL_SECURITY -> setOf(PopopxNodeServiceId.PhantomSentinel, PopopxNodeServiceId.ZeroTrustWarroom)
        IM_BRIDGE -> setOf(PopopxNodeServiceId.CreatorPaywallHub)
      }

  companion object {
    /** Capabilities mounted by any of `running`, in declaration order. */
    fun mounted(running: Set<PopopxNodeServiceId>): List<PopopxNodeCapability> =
      entries.filter { capability -> capability.services.any { it in running } }

    /** Every service id across all five buckets; the union the summary is built on. */
    val coverage: Set<PopopxNodeServiceId> get() = entries.flatMap { it.services }.toSet()
  }
}

/** The 16 selling-point sentences, one property each (DiscoverCatalogModels.swift:797-812), canonical English. */
object PopopxDiscoverHighlight {
  val RUNS_ON_YOUR_MACHINE: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.RUNS_ON_YOUR_MACHINE, PopopxDiscoverLanguage.EN)
  val READS_ONLY_AUTHORISED_FOLDERS: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.READS_ONLY_AUTHORISED_FOLDERS, PopopxDiscoverLanguage.EN)
  val WORKS_WITH_NO_ACCOUNT: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.WORKS_WITH_NO_ACCOUNT, PopopxDiscoverLanguage.EN)
  val BLIND_WATERMARK_PER_COPY: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.BLIND_WATERMARK_PER_COPY, PopopxDiscoverLanguage.EN)
  val REMOVES_CAMERA_FINGERPRINTS: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.REMOVES_CAMERA_FINGERPRINTS, PopopxDiscoverLanguage.EN)
  val QUEUES_OVERNIGHT: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.QUEUES_OVERNIGHT, PopopxDiscoverLanguage.EN)
  val YOU_SET_THE_PRICE: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.YOU_SET_THE_PRICE, PopopxDiscoverLanguage.EN)
  val SETTLED_PER_JOB: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.SETTLED_PER_JOB, PopopxDiscoverLanguage.EN)
  val YOU_DECIDE_WHAT_TO_LEND: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.YOU_DECIDE_WHAT_TO_LEND, PopopxDiscoverLanguage.EN)
  val NO_RECOMMENDATION_FEED: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.NO_RECOMMENDATION_FEED, PopopxDiscoverLanguage.EN)
  val FIRES_ON_YOUR_CLOCK: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.FIRES_ON_YOUR_CLOCK, PopopxDiscoverLanguage.EN)
  val NO_MODEL_IN_THE_PATH: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.NO_MODEL_IN_THE_PATH, PopopxDiscoverLanguage.EN)
  val ONE_TAP_STATE_MACHINE: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.ONE_TAP_STATE_MACHINE, PopopxDiscoverLanguage.EN)
  val ENCRYPTED_AT_REST: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.ENCRYPTED_AT_REST, PopopxDiscoverLanguage.EN)
  val OPENS_AFTER_YOUR_DATE: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.OPENS_AFTER_YOUR_DATE, PopopxDiscoverLanguage.EN)
  val REPORTS_PARSED_OFFLINE: String
    get() = popopxDiscoverHighlightText(PopopxDiscoverHighlightKey.REPORTS_PARSED_OFFLINE, PopopxDiscoverLanguage.EN)
}

/** The plaza catalogue: the ten services, their shelves, and the search the plaza runs over them. */
object PopopxDiscoverCatalog {
  /** Declaration order is `CaseIterable` order on iOS, which is the shelf order. */
  val services: List<PopopxNodeServiceId> = PopopxNodeServiceId.entries.toList()

  /** `PopopxNodeServiceId.grouped(_:)`, DiscoverCatalogModels.swift:421-423. */
  fun grouped(section: PopopxDiscoverSection): List<PopopxNodeServiceId> = services.filter { it.section == section }

  /**
   * The search the plaza runs (PopopxDiscoverView.swift:539-551): lower-cased substring match over
   * the plaza name, the name the Mac itself prints, the tagline, the service id with its
   * underscores turned into spaces, and the menu-button titles. Matching [PopopxNodeServiceId.nodeDisplayName]
   * is what lets a user who has read a result card find the tile that produced it.
   */
  fun matchesSearch(service: PopopxNodeServiceId, query: String): Boolean =
    matchesSearch(service, query, PopopxDiscoverLanguage.EN)

  /**
   * Locale-aware search: matches both the localized visible copy and the canonical English / wire
   * strings, so a Chinese query finds the Chinese tile and an English result-card name still finds
   * the service that produced it.
   */
  fun matchesSearch(service: PopopxNodeServiceId, query: String, language: PopopxDiscoverLanguage): Boolean {
    val needle = query.lowercase()
    val localizedTitle = service.localizedTitle(language).lowercase()
    val localizedTagline = service.localizedTagline(language).lowercase()
    val localizedActions = service.localizedMenuActions(language)
    return service.title.lowercase().contains(needle) ||
      service.nodeDisplayName.lowercase().contains(needle) ||
      service.tagline.lowercase().contains(needle) ||
      localizedTitle.contains(needle) ||
      localizedTagline.contains(needle) ||
      service.rawValue.lowercase().replace('_', ' ').contains(needle) ||
      service.menuActions.any { it.title.lowercase().contains(needle) } ||
      localizedActions.any { it.title.lowercase().contains(needle) }
  }

  fun matchesSearch(service: PopopxNodeServiceId, query: String, localeTag: String): Boolean =
    matchesSearch(service, query, popopxDiscoverLanguageForTag(localeTag))

  /** One shelf that still holds something after filter and search (PopopxDiscoverView.swift:95-104). */
  data class Shelf(val section: PopopxDiscoverSection, val services: List<PopopxNodeServiceId>) {
    val id: String get() = section.rawValue
  }

  /** The plaza's visible shelves: filter first, then search, empty shelves dropped whole. */
  fun visibleSections(filter: PopopxDiscoverFilter, query: String): List<Shelf> =
    visibleSections(filter, query, PopopxDiscoverLanguage.EN)

  fun visibleSections(
    filter: PopopxDiscoverFilter,
    query: String,
    language: PopopxDiscoverLanguage,
  ): List<Shelf> {
    val trimmed = query.trim { it.isWhitespace() }
    return PopopxDiscoverSection.entries.mapNotNull { section ->
      if (!filter.matches(section)) return@mapNotNull null
      val services = grouped(section).filter { trimmed.isEmpty() || matchesSearch(it, trimmed, language) }
      if (services.isEmpty()) null else Shelf(section, services)
    }
  }

  fun visibleSections(filter: PopopxDiscoverFilter, query: String, localeTag: String): List<Shelf> =
    visibleSections(filter, query, popopxDiscoverLanguageForTag(localeTag))
}

/**
 * The local console bridge, as `popopx-mac-node` publishes it.
 *
 * MEASURED AND BINDING: this app never opens a connection to [CONSOLE_HOST]:[CONSOLE_PORT]
 * (MacNodePairingSheet.swift:616-619 — "the app does not open a socket to 127.0.0.1:18920; on a
 * phone that address is the phone"). On iOS the address is shown so a tool running on the same
 * Mac can be configured, and the transport that actually carries a node command is the SMP
 * invisible text in [PopopxNodeCommand]. Everything in this object is therefore display and copy
 * text, and nothing here may become a network call.
 */
object PopopxNodeConsole {
  /** `PopopxNodeWire.consoleHost`, DiscoverCatalogModels.swift:70. */
  const val CONSOLE_HOST = "127.0.0.1"

  /** `PopopxNodeWire.consolePort`, DiscoverCatalogModels.swift:71. */
  const val CONSOLE_PORT = 18_920

  /** `PopopxNodeWire.consoleTokenHeader`, DiscoverCatalogModels.swift:72. */
  const val CONSOLE_TOKEN_HEADER = "X-PPX-Token"

  /** `PopopxNodeWire.consoleTokenQueryItem`, DiscoverCatalogModels.swift:73. */
  const val CONSOLE_TOKEN_QUERY_ITEM = "t"

  /** The string the bridge pane shows and the copy button writes to the clipboard (MacNodePairingSheet.swift:647-649, :638-640). */
  fun consoleDisplayUrl(): String = "http://$CONSOLE_HOST:$CONSOLE_PORT/"

  /** Same text as [consoleDisplayUrl] — named apart so no caller mistakes "copy" for "connect". */
  fun copyText(): String = consoleDisplayUrl()

  /** The token contract line, shown verbatim, never sent by this app (MacNodePairingSheet.swift:651-653). */
  fun tokenContractText(): String = "$CONSOLE_TOKEN_HEADER: \$PPX_BRIDGE_SECRET · ?$CONSOLE_TOKEN_QUERY_ITEM=\$PPX_BRIDGE_SECRET"

  /** The pasteboard carries only the address; this is that action's one honest description. */
  const val LOCAL_ONLY_NOTE =
    "This address is on the Mac itself. The app shows it so a tool running there can be configured; it does not connect to it."
}
