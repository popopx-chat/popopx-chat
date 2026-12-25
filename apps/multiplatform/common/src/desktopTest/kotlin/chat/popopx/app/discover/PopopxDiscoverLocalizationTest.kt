package chat.popopx.app.discover

import chat.popopx.common.discover.PopopxDiscoverCatalog
import chat.popopx.common.discover.PopopxDiscoverCopy
import chat.popopx.common.discover.PopopxDiscoverFilter
import chat.popopx.common.discover.PopopxDiscoverHighlight
import chat.popopx.common.discover.PopopxDiscoverLanguage
import chat.popopx.common.discover.PopopxDiscoverSection
import chat.popopx.common.discover.PopopxNodeCycleCost
import chat.popopx.common.discover.PopopxNodeServiceId
import chat.popopx.common.discover.localizedFilterTitle
import chat.popopx.common.discover.localizedHighlights
import chat.popopx.common.discover.localizedMenuActions
import chat.popopx.common.discover.localizedPriceLabel
import chat.popopx.common.discover.localizedTagline
import chat.popopx.common.discover.localizedTitle
import chat.popopx.common.discover.popopxDiscoverActivationUnsupportedNotice
import chat.popopx.common.discover.popopxDiscoverInsufficientCreditsNotice
import chat.popopx.common.discover.popopxDiscoverLanguageForTag
import chat.popopx.common.discover.popopxDiscoverPairingNotice
import chat.popopx.common.discover.popopxDiscoverPersistenceFailedNotice
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxDiscoverLocalizationTest {
  private val shippedLanguages = PopopxDiscoverLanguage.entries

  @Test
  fun localeResolutionHandlesScriptsRegionsAndUnknownLocales() {
    assertEquals(PopopxDiscoverLanguage.ZH_CN, popopxDiscoverLanguageForTag("zh-CN"))
    assertEquals(PopopxDiscoverLanguage.ZH_CN, popopxDiscoverLanguageForTag("zh-Hans"))
    assertEquals(PopopxDiscoverLanguage.ZH_CN, popopxDiscoverLanguageForTag("zh"))
    assertEquals(PopopxDiscoverLanguage.ZH_TW, popopxDiscoverLanguageForTag("zh-TW"))
    assertEquals(PopopxDiscoverLanguage.ZH_TW, popopxDiscoverLanguageForTag("zh-Hant"))
    assertEquals(PopopxDiscoverLanguage.ZH_TW, popopxDiscoverLanguageForTag("zh_HK"))
    assertEquals(PopopxDiscoverLanguage.AR, popopxDiscoverLanguageForTag("ar-EG"))
    assertEquals(PopopxDiscoverLanguage.KO, popopxDiscoverLanguageForTag("ko-KR"))
    assertEquals(PopopxDiscoverLanguage.PT_BR, popopxDiscoverLanguageForTag("pt-BR"))
    assertEquals(PopopxDiscoverLanguage.PT_BR, popopxDiscoverLanguageForTag("pt-PT"))
    assertEquals(PopopxDiscoverLanguage.EN, popopxDiscoverLanguageForTag("en-US"))
    assertEquals(PopopxDiscoverLanguage.EN, popopxDiscoverLanguageForTag("fr-FR"))
  }

  @Test
  fun englishLocalizationMatchesTheCanonicalCatalogContracts() {
    val en = PopopxDiscoverLanguage.EN
    for (section in PopopxDiscoverSection.entries) {
      assertEquals(section.title, section.localizedTitle(en), section.rawValue)
      assertEquals(section.filterTitle, section.localizedFilterTitle(en), section.rawValue)
    }
    for (filter in PopopxDiscoverFilter.entries) {
      assertEquals(filter.title, filter.localizedTitle(en), filter.rawValue)
    }
    for (service in PopopxNodeServiceId.entries) {
      assertEquals(service.title, service.localizedTitle(en), service.rawValue)
      assertEquals(service.tagline, service.localizedTagline(en), service.rawValue)
      assertEquals(service.highlights, service.localizedHighlights(en), service.rawValue)
      assertEquals(service.menuActions, service.localizedMenuActions(en), service.rawValue)
      assertEquals(service.cycleCost.priceLabel, service.cycleCost.localizedPriceLabel(en), service.rawValue)
    }
    assertEquals(
      mapOf(
        "runs" to "Runs on your own Mac",
        "reads" to "Reads only the folders you authorise",
        "account" to "Works with no account",
        "watermark" to "Hidden watermark in every copy",
        "fingerprints" to "Removes hidden photo fingerprints",
        "overnight" to "Queues overnight, reports in the morning",
        "price" to "You set the price per member",
        "settled" to "Paid per task, with a 10 percent service fee",
        "lend" to "Your machine decides what to lend",
        "feed" to "No recommendation feed",
        "clock" to "Fires on your own clock",
        "model" to "No AI model involved",
        "state" to "One tap, and you always see the state",
        "rest" to "Encrypted at rest on your Mac",
        "date" to "Opens only after the date you set",
        "offline" to "Reports are parsed offline",
      ),
      mapOf(
        "runs" to PopopxDiscoverHighlight.RUNS_ON_YOUR_MACHINE,
        "reads" to PopopxDiscoverHighlight.READS_ONLY_AUTHORISED_FOLDERS,
        "account" to PopopxDiscoverHighlight.WORKS_WITH_NO_ACCOUNT,
        "watermark" to PopopxDiscoverHighlight.BLIND_WATERMARK_PER_COPY,
        "fingerprints" to PopopxDiscoverHighlight.REMOVES_CAMERA_FINGERPRINTS,
        "overnight" to PopopxDiscoverHighlight.QUEUES_OVERNIGHT,
        "price" to PopopxDiscoverHighlight.YOU_SET_THE_PRICE,
        "settled" to PopopxDiscoverHighlight.SETTLED_PER_JOB,
        "lend" to PopopxDiscoverHighlight.YOU_DECIDE_WHAT_TO_LEND,
        "feed" to PopopxDiscoverHighlight.NO_RECOMMENDATION_FEED,
        "clock" to PopopxDiscoverHighlight.FIRES_ON_YOUR_CLOCK,
        "model" to PopopxDiscoverHighlight.NO_MODEL_IN_THE_PATH,
        "state" to PopopxDiscoverHighlight.ONE_TAP_STATE_MACHINE,
        "rest" to PopopxDiscoverHighlight.ENCRYPTED_AT_REST,
        "date" to PopopxDiscoverHighlight.OPENS_AFTER_YOUR_DATE,
        "offline" to PopopxDiscoverHighlight.REPORTS_PARSED_OFFLINE,
      ),
    )
  }

  @Test
  fun chineseLocalesTranslateSectionsFiltersServicesHighlightsAndActions() {
    val en = PopopxDiscoverLanguage.EN
    val zhCn = PopopxDiscoverLanguage.ZH_CN
    val zhTw = PopopxDiscoverLanguage.ZH_TW

    assertEquals("工作与效率", PopopxDiscoverSection.PRODUCTIVITY.localizedTitle(zhCn))
    assertEquals("算力与共享", PopopxDiscoverSection.COMPUTE.localizedTitle(zhCn))
    assertEquals("家庭与健康", PopopxDiscoverSection.SANCTUARY.localizedTitle(zhCn))
    assertEquals("效率", PopopxDiscoverSection.PRODUCTIVITY.localizedFilterTitle(zhCn))
    assertEquals("算力", PopopxDiscoverSection.COMPUTE.localizedFilterTitle(zhCn))
    assertEquals("家庭", PopopxDiscoverSection.SANCTUARY.localizedFilterTitle(zhCn))
    assertEquals("全部", PopopxDiscoverFilter.ALL.localizedTitle(zhCn))
    assertEquals("工作與效率", PopopxDiscoverSection.PRODUCTIVITY.localizedTitle(zhTw))
    assertEquals("算力與共享", PopopxDiscoverSection.COMPUTE.localizedTitle(zhTw))
    assertEquals("家庭與健康", PopopxDiscoverSection.SANCTUARY.localizedTitle(zhTw))
    assertEquals("效率", PopopxDiscoverSection.PRODUCTIVITY.localizedFilterTitle(zhTw))
    assertEquals("算力", PopopxDiscoverSection.COMPUTE.localizedFilterTitle(zhTw))
    assertEquals("家庭", PopopxDiscoverSection.SANCTUARY.localizedFilterTitle(zhTw))
    assertEquals("全部", PopopxDiscoverFilter.ALL.localizedTitle(zhTw))

    assertEquals("影子首席参谋", PopopxNodeServiceId.ShadowCos.localizedTitle(zhCn))
    assertEquals("每日简报和会议实时提示，全部在你的 Mac 上完成", PopopxNodeServiceId.ShadowCos.localizedTagline(zhCn))
    assertEquals("健康哨兵", PopopxNodeServiceId.HealthSentinel.localizedTitle(zhCn))
    assertEquals("影子首席參謀", PopopxNodeServiceId.ShadowCos.localizedTitle(zhTw))
    assertEquals("每日簡報和會議即時提示，全部在你的 Mac 上完成", PopopxNodeServiceId.ShadowCos.localizedTagline(zhTw))
    assertEquals("健康哨兵", PopopxNodeServiceId.HealthSentinel.localizedTitle(zhTw))

    assertEquals(
      listOf("在你自己的 Mac 上运行", "只读取你授权的文件夹", "无需账号即可使用"),
      PopopxNodeServiceId.ShadowCos.localizedHighlights(zhCn),
    )
    assertEquals(
      listOf("按任务结算，服务网络收取 10％", "借出什么由你的设备决定", "在你自己的 Mac 上运行"),
      PopopxNodeServiceId.EdgeComputeMesh.localizedHighlights(zhCn),
    )
    assertEquals("今日行动简报", PopopxNodeServiceId.ShadowCos.localizedMenuActions(zhCn).first().title)
    assertEquals("连接你的 Mac，接收任务", PopopxNodeServiceId.EdgeComputeMesh.localizedMenuActions(zhCn)[1].title)
    assertEquals("锁定全屋", PopopxNodeServiceId.PhantomSentinel.localizedMenuActions(zhCn).first().title)

    for (service in PopopxNodeServiceId.entries) {
      val enTitle = service.localizedTitle(en)
      val cnTitle = service.localizedTitle(zhCn)
      val twTitle = service.localizedTitle(zhTw)
      assertTrue(cnTitle != enTitle, "zh-CN title must be translated for ${service.rawValue}")
      assertTrue(twTitle != enTitle, "zh-TW title must be translated for ${service.rawValue}")
      assertTrue(cnTitle.any { it.code > 0x2E00 }, "zh-CN title must be Chinese for ${service.rawValue}: $cnTitle")
      assertTrue(twTitle.any { it.code > 0x2E00 }, "zh-TW title must be Chinese for ${service.rawValue}: $twTitle")

      val taglines = mapOf(en to service.localizedTagline(en), zhCn to service.localizedTagline(zhCn), zhTw to service.localizedTagline(zhTw))
      for ((language, value) in taglines) {
        assertTrue(value.isNotBlank(), "blank tagline for ${service.rawValue} in $language")
      }
      assertTrue(taglines.getValue(zhCn) != taglines.getValue(en), "zh-CN tagline must be translated for ${service.rawValue}")
      assertTrue(taglines.getValue(zhTw) != taglines.getValue(en), "zh-TW tagline must be translated for ${service.rawValue}")
      assertTrue(taglines.getValue(zhCn).any { it.code > 0x2E00 }, "zh-CN tagline must be Chinese for ${service.rawValue}")
      assertTrue(taglines.getValue(zhTw).any { it.code > 0x2E00 }, "zh-TW tagline must be Chinese for ${service.rawValue}")

      for (language in listOf(en, zhCn, zhTw)) {
        val highlights = service.localizedHighlights(language)
        val actions = service.localizedMenuActions(language)
        assertEquals(3, highlights.size, "${service.rawValue} highlights in $language")
        assertEquals(3, highlights.toSet().size, "${service.rawValue} unique highlights in $language")
        assertEquals(3, actions.size, "${service.rawValue} actions in $language")
        assertEquals(3, actions.map { it.id }.toSet().size, "${service.rawValue} unique actions in $language")
        assertTrue(highlights.all { it.isNotBlank() })
        assertTrue(actions.all { it.title.isNotBlank() })
        if (language != en) {
          val englishHighlights = service.localizedHighlights(en)
          assertTrue(
            highlights != englishHighlights && highlights.all { it.any { ch -> ch.code > 0x2E00 } },
            "highlights translated for ${service.rawValue} in $language",
          )
          assertTrue(actions.all { it.title.any { ch -> ch.code > 0x2E00 } }, "actions translated for ${service.rawValue} in $language")
        }
      }
    }
  }

  @Test
  fun everyLocaleHasNonEmptyCopyAndActionTokensStayWireIdentical() {
    for (language in shippedLanguages) {
      for (section in PopopxDiscoverSection.entries) {
        assertTrue(section.localizedTitle(language).isNotBlank(), "${section.rawValue} title in $language")
        assertTrue(section.localizedFilterTitle(language).isNotBlank(), "${section.rawValue} filter in $language")
      }
      for (filter in PopopxDiscoverFilter.entries) {
        assertTrue(filter.localizedTitle(language).isNotBlank(), "${filter.rawValue} filter in $language")
      }
      for (service in PopopxNodeServiceId.entries) {
        assertTrue(service.localizedTitle(language).isNotBlank(), "${service.rawValue} title in $language")
        assertTrue(service.localizedTagline(language).isNotBlank(), "${service.rawValue} tagline in $language")
        assertEquals(3, service.localizedHighlights(language).size, "${service.rawValue} highlights in $language")
        val actions = service.localizedMenuActions(language)
        assertEquals(service.menuActions.map { it.action }, actions.map { it.action }, "${service.rawValue} tokens in $language")
        assertEquals(service.menuActions.map { it.id }, actions.map { it.id }, "${service.rawValue} ids in $language")
        assertEquals(service.menuActions.map { it.command }, actions.map { it.command }, "${service.rawValue} commands in $language")
        assertTrue(actions.all { it.serviceId == service }, "${service.rawValue} serviceId in $language")
        assertTrue(service.cycleCost.localizedPriceLabel(language).isNotBlank(), "${service.rawValue} price in $language")
      }
      assertTrue(popopxDiscoverPairingNotice(language).isNotBlank(), "pairing notice in $language")
      assertTrue(popopxDiscoverPersistenceFailedNotice(language).isNotBlank(), "persistence notice in $language")
      assertTrue(popopxDiscoverInsufficientCreditsNotice(PopopxNodeServiceId.ShadowCos, 200, 10, language).isNotBlank())
      assertTrue(popopxDiscoverActivationUnsupportedNotice(PopopxNodeServiceId.EdgeComputeMesh, language).isNotBlank())
    }

    val en = PopopxDiscoverLanguage.EN
    for (locale in shippedLanguages.filter { it != en }) {
      for (service in PopopxNodeServiceId.entries) {
        assertTrue(
          service.localizedTitle(locale) != service.localizedTitle(en),
          "title must be translated for ${service.rawValue} in $locale",
        )
        assertTrue(
          service.localizedTagline(locale) != service.localizedTagline(en),
          "tagline must be translated for ${service.rawValue} in $locale",
        )
        assertTrue(
          service.localizedHighlights(locale) != service.localizedHighlights(en),
          "highlights must be translated for ${service.rawValue} in $locale",
        )
        assertTrue(
          service.localizedMenuActions(locale).map { it.title } != service.localizedMenuActions(en).map { it.title },
          "menu actions must be translated for ${service.rawValue} in $locale",
        )
        assertTrue(
          service.cycleCost.localizedPriceLabel(locale) != service.cycleCost.localizedPriceLabel(en),
          "price label must be translated for ${service.rawValue} in $locale",
        )
      }
      for (section in PopopxDiscoverSection.entries) {
        assertTrue(
          section.localizedTitle(locale) != section.localizedTitle(en),
          "section title must be translated for ${section.rawValue} in $locale",
        )
        assertTrue(
          section.localizedFilterTitle(locale) != section.localizedFilterTitle(en),
          "section filter must be translated for ${section.rawValue} in $locale",
        )
      }
      for (filter in PopopxDiscoverFilter.entries) {
        assertTrue(
          filter.localizedTitle(locale) != filter.localizedTitle(en),
          "filter must be translated for ${filter.rawValue} in $locale",
        )
      }
      assertTrue(
        popopxDiscoverPairingNotice(locale) != popopxDiscoverPairingNotice(en),
        "pairing notice must be translated in $locale",
      )
      assertTrue(
        popopxDiscoverPersistenceFailedNotice(locale) != popopxDiscoverPersistenceFailedNotice(en),
        "persistence notice must be translated in $locale",
      )
      assertTrue(
        popopxDiscoverInsufficientCreditsNotice(PopopxNodeServiceId.ShadowCos, 200, 50, locale) !=
          popopxDiscoverInsufficientCreditsNotice(PopopxNodeServiceId.ShadowCos, 200, 50, en),
        "insufficient-credits notice must be translated in $locale",
      )
      assertTrue(
        popopxDiscoverActivationUnsupportedNotice(PopopxNodeServiceId.EdgeComputeMesh, locale) !=
          popopxDiscoverActivationUnsupportedNotice(PopopxNodeServiceId.EdgeComputeMesh, en),
        "activation-unsupported notice must be translated in $locale",
      )
    }
  }

  @Test
  fun allDiscoverCardModulesResolveEveryResourceInAllSixLocales() {
    val modules = listOf(
      "common/src/commonMain/kotlin/chat/popopx/common/views/tabs/PopopxDiscoverTabView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/discover/PopopxDiscoverLocalization.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/discover/PopopxDiscoverCatalog.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/channels/PopopxChannelsDirectory.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/channels/PopopxChannelTipSheet.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/channels/PopopxChannelsLocalization.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/channels/PopopxChannelsCatalog.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/channels/PopopxChannelsFeedView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/health/PopopxHealthBriefingView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAutoReplySettingsView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/eco/PopopxNodeResultCardView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/copilot/PopopxEcoWhisperBar.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/copilot/PopopxEcoAssistantHost.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/copilot/PopopxEcoConfirmCard.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/copilot/PopopxReplyPersonaSheet.kt",
      "common/src/androidMain/kotlin/chat/popopx/common/channels/PopopxChannelsFeed.android.kt",
      "common/src/desktopMain/kotlin/chat/popopx/common/channels/PopopxChannelsFeed.desktop.kt",
    )
    val keys = linkedSetOf<String>()
    for (module in modules) {
      val source = stripKotlinComments(repoFile(module).readText())
      keys += Regex("MR\\.strings\\.([A-Za-z0-9_]+)").findAll(source).map { it.groupValues[1] }
    }
    assertTrue(keys.size > 300, "expected the Discover card modules to reference hundreds of resources, got ${keys.size}")
    for (anchor in listOf(
      "discover_service_shadow_cos_title", "discover_section_productivity_title",
      "discover_filter_all", "channels_default_official_updates_title",
      "ai_engine_state_dormant", "health_title",
    )) {
      assertTrue(anchor in keys, "Discover card module audit lost anchor key $anchor")
    }

    val allowedSameAsEnglish = setOf(
      "ai_engine_size_gb", "ai_engine_size_mb", "ai_engine_tier_mac", "commerce_bot_pay_sats",
      "copilot_schedule_joiner", "discover_duration_ms_format", "discover_menu", "health_hr_value",
      "health_sleep_hours_only", "health_sleep_minutes_format", "ok", "relay_latency_ms",
      "tips_route_btc", "tips_route_btcpay", "tips_route_lightning",
    )
    val tables = listOf("base", "zh-rCN", "zh-rTW", "ar", "ko", "pt-rBR").associateWith { mokoStrings(it) }
    val base = tables.getValue("base")
    for ((locale, table) in tables) {
      val missing = keys.filter { table[it].isNullOrBlank() }.sorted()
      assertTrue(missing.isEmpty(), "$locale is missing Discover card resources: $missing")
    }
    for ((locale, table) in tables) {
      if (locale == "base") continue
      val untranslated = keys.filter { key ->
        key !in allowedSameAsEnglish && table.getValue(key) == base.getValue(key)
      }.sorted()
      assertTrue(
        untranslated.isEmpty(),
        "$locale still carries English copy for Discover card resources: $untranslated",
      )
    }
  }

  private fun mokoStrings(locale: String): Map<String, String> {
    val file = File(mokoResourcesRoot(), "$locale/strings.xml")
    assertTrue(file.isFile, "missing moko resource file: ${file.path}")
    return Regex("""<string name="([^"]+)">(.*?)</string>""", setOf(RegexOption.DOT_MATCHES_ALL))
      .findAll(file.readText())
      .associate { it.groupValues[1] to it.groupValues[2] }
  }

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
    error("cannot locate moko-resources from ${System.getProperty("user.dir")}")
  }

  @Test
  fun localizedPriceLabelsAndNoticesFormatInTheSelectedLocale() {
    val en = PopopxDiscoverLanguage.EN
    val zhCn = PopopxDiscoverLanguage.ZH_CN
    val zhTw = PopopxDiscoverLanguage.ZH_TW

    assertEquals("200 Compute Credits / 30 days", PopopxNodeCycleCost.Credits(200).localizedPriceLabel(en))
    assertEquals("Pay per task", PopopxNodeCycleCost.UsageBased.localizedPriceLabel(en))
    assertEquals("每 30 天 200 算力点", PopopxNodeCycleCost.Credits(200).localizedPriceLabel(zhCn))
    assertEquals("按任务付费", PopopxNodeCycleCost.UsageBased.localizedPriceLabel(zhCn))
    assertEquals("200 算力點 / 30 天", PopopxNodeCycleCost.Credits(200).localizedPriceLabel(zhTw))
    assertEquals("按任務付費", PopopxNodeCycleCost.UsageBased.localizedPriceLabel(zhTw))
    assertEquals("200 Créditos de Computação / 30 dias", PopopxNodeCycleCost.Credits(200).localizedPriceLabel(PopopxDiscoverLanguage.PT_BR))
    assertEquals("Pague por tarefa", PopopxNodeCycleCost.UsageBased.localizedPriceLabel(PopopxDiscoverLanguage.PT_BR))
    assertEquals("200 Compute Credits / 30 days", PopopxNodeCycleCost.Credits(200).localizedPriceLabel("en-US"))
    assertEquals("每 30 天 200 算力点", PopopxNodeCycleCost.Credits(200).localizedPriceLabel("zh-Hans"))
    assertEquals("200 算力點 / 30 天", PopopxNodeCycleCost.Credits(200).localizedPriceLabel("zh-Hant"))

    assertEquals(PopopxDiscoverCopy.GENERIC_PAIRING_NOTICE, popopxDiscoverPairingNotice(en))
    assertEquals(PopopxDiscoverCopy.PERSISTENCE_FAILED_NOTICE, popopxDiscoverPersistenceFailedNotice(en))
    assertEquals(
      PopopxDiscoverCopy.insufficientCreditsNotice(PopopxNodeServiceId.ShadowCos.title, 200, 50),
      popopxDiscoverInsufficientCreditsNotice(PopopxNodeServiceId.ShadowCos, 200, 50, en),
    )
    assertEquals(
      PopopxDiscoverCopy.activationNotSupportedNotice(PopopxNodeServiceId.EdgeComputeMesh.title),
      popopxDiscoverActivationUnsupportedNotice(PopopxNodeServiceId.EdgeComputeMesh, en),
    )

    assertEquals("该码不是当前可用的 Mac 配对码", popopxDiscoverPairingNotice(zhCn))
    assertEquals("此设备无法保存这次激活。算力点没有被扣两次；请重新打开发现。", popopxDiscoverPersistenceFailedNotice(zhCn))
    assertEquals(
      "影子首席参谋 需要 200 算力点，此钱包当前有 50。",
      popopxDiscoverInsufficientCreditsNotice(PopopxNodeServiceId.ShadowCos, 200, 50, zhCn),
    )
    assertEquals(
      "边缘运算网格 按任务结算，无需购买 30 天激活。",
      popopxDiscoverActivationUnsupportedNotice(PopopxNodeServiceId.EdgeComputeMesh, zhCn),
    )
    assertEquals("該碼不是目前可用的 Mac 配對碼", popopxDiscoverPairingNotice(zhTw))
  }

  @Test
  fun searchAndVisibleShelvesMatchLocalizedCopyAndStillMatchEnglishWireText() {
    val zhCn = PopopxDiscoverLanguage.ZH_CN

    assertTrue(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.ShadowCos, "影子", zhCn))
    assertFalse(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.ShadowCos, "影子", PopopxDiscoverLanguage.EN))
    assertTrue(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.ShadowCos, "影子", "zh-CN"))
    assertTrue(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.ShadowCos, "每日简报", zhCn))
    assertTrue(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.EdgeComputeMesh, "接收任务", zhCn))
    assertTrue(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.HealthSentinel, "健康哨兵", zhCn))

    assertTrue(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.HealthSentinel, "sentinel", zhCn))
    assertTrue(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.ShadowCos, "knowledge base", zhCn))
    assertFalse(PopopxDiscoverCatalog.matchesSearch(PopopxNodeServiceId.MorningTv, "warroom", zhCn))

    val health = PopopxDiscoverCatalog.visibleSections(PopopxDiscoverFilter.ALL, "健康哨兵", zhCn)
    assertEquals(listOf(PopopxDiscoverSection.SANCTUARY), health.map { it.section })
    assertEquals(listOf(PopopxNodeServiceId.HealthSentinel), health.single().services)
    assertEquals(health, PopopxDiscoverCatalog.visibleSections(PopopxDiscoverFilter.ALL, "健康哨兵", "zh-CN"))

    val edge = PopopxDiscoverCatalog.visibleSections(PopopxDiscoverFilter.COMPUTE, "边缘运算网格", zhCn)
    assertEquals(listOf(PopopxDiscoverSection.COMPUTE), edge.map { it.section })
    assertEquals(listOf(PopopxNodeServiceId.EdgeComputeMesh), edge.single().services)

    val compute = PopopxDiscoverCatalog.visibleSections(PopopxDiscoverFilter.COMPUTE, "", zhCn)
    assertEquals(listOf(PopopxDiscoverSection.COMPUTE), compute.map { it.section })
    assertEquals(2, compute.single().services.size)

    val all = PopopxDiscoverCatalog.visibleSections(PopopxDiscoverFilter.ALL, "", zhCn)
    assertEquals(listOf(PopopxDiscoverSection.PRODUCTIVITY, PopopxDiscoverSection.COMPUTE, PopopxDiscoverSection.SANCTUARY), all.map { it.section })
    assertEquals(10, all.sumOf { it.services.size })
  }

  @Test
  fun catalogSourceKeepsOnlyWireLiteralsAndUiUsesLocalizedCopy() {
    fun stripped(relative: String): String = stripKotlinComments(repoFile(relative).readText())

    val catalog = stripped("common/src/commonMain/kotlin/chat/popopx/common/discover/PopopxDiscoverCatalog.kt")
    assertFalse("\"Runs on your own Mac\"" in catalog)
    assertFalse("\"A daily briefing and live meeting hints, all on your Mac\"" in catalog)
    assertFalse("\"Today's action brief\"" in catalog)
    assertFalse("\"Paid per task, with a 10 percent service fee\"" in catalog)
    assertFalse("\"Connect your Mac, accept tasks\"" in catalog)
    assertTrue("\"Shadow Chief of Staff\"" in catalog, "nodeDisplayName must remain the English wire literal")

    val tab = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/tabs/PopopxDiscoverTabView.kt")
    assertFalse("PopopxDiscoverCopy" in tab)
    assertFalse("nodeDisplayName" in tab)
    assertFalse("service.title" in tab)
    assertFalse("service.tagline" in tab)
    assertFalse("service.highlights" in tab)
    assertFalse("service.menuActions" in tab)
    assertFalse("section.title" in tab)
    assertFalse("filter.title" in tab)
    assertFalse("status.label" in tab)
    assertFalse("service.rawValue" in tab, "detail menu must not expose raw wire tokens")
    assertFalse("action.action" in tab, "detail menu must not expose raw wire tokens")
    assertFalse("TextOverflow" in tab, "Discover cards must show full localized copy without ellipsis")
    assertTrue("height(IntrinsicSize.Min)" in tab, "two-column card rows must share the tallest card's height")
    assertTrue("fillMaxHeight()" in tab, "two-column cards must stretch to the row height")
    fun composableBlock(name: String): String {
      val start = tab.indexOf("private fun $name(")
      assertTrue(start >= 0, "missing composable $name")
      val end = listOf(
        tab.indexOf("\n@Composable", start + 1),
        tab.indexOf("\nprivate fun ", start + 1),
      ).filter { it > start }.minOrNull() ?: tab.length
      return tab.substring(start, end)
    }
    for (name in listOf(
      "PopopxDiscoverNodeBanner", "PopopxDiscoverGuideRow", "PopopxDiscoverAssistantRow",
      "PopopxDiscoverFollowedRow", "PopopxDiscoverDirectoryCard", "PopopxDiscoverDirectoryShelf",
      "PopopxDiscoverTierHeader", "PopopxDiscoverCapabilityCard", "PopopxDiscoverBlockedBar",
    )) {
      val block = composableBlock(name)
      assertFalse("maxLines" in block, "$name must not clamp localized copy with maxLines")
      assertFalse("TextOverflow" in block, "$name must not truncate localized copy")
    }
    assertTrue("popopxCurrentDiscoverLanguage()" in tab)
    assertTrue("localizedTitle()" in tab)
    assertTrue("localizedTagline()" in tab)
    assertTrue("localizedHighlights()" in tab)
    assertTrue("localizedMenuActions()" in tab)
    assertTrue("filter.localizedTitle()" in tab)
    assertTrue("popopxDiscoverStatusLabel(status)" in tab)
    assertTrue("popopxDiscoverActivationUnsupportedNotice(service)" in tab)
    assertTrue("popopxDiscoverInsufficientCreditsNotice(service, result.required, result.balance)" in tab)
    assertTrue("popopxDiscoverPersistenceFailedNotice()" in tab)
    assertTrue("MR.strings.discover_pairing_generic_notice" in tab)

    val cardView = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/eco/PopopxNodeResultCardView.kt")
    assertFalse("nodeDisplayName" in cardView)
    assertTrue("card.serviceId.localizedTitle()" in cardView)
  }

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  private fun stripKotlinComments(text: String): String = text
    .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
    .replace(Regex("//[^\n]*"), " ")
}
