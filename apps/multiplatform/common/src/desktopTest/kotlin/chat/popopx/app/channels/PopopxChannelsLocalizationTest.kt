package chat.popopx.app.channels

import chat.popopx.common.channels.PopopxChannelCategory
import chat.popopx.common.channels.PopopxChannelLanguage
import chat.popopx.common.channels.PopopxChannelListing
import chat.popopx.common.channels.PopopxChannelLocalCatalog
import chat.popopx.common.channels.PopopxChannelServerContent
import chat.popopx.common.channels.PopopxLocalizedChannelText
import chat.popopx.common.channels.popopxChannelLanguageForTag
import chat.popopx.common.channels.popopxDefaultChannelCards
import chat.popopx.common.channels.popopxResolveChannelCardContent
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxChannelsLocalizationTest {
  @Test
  fun defaultChannelCardsLocalizeTitlesAndDescriptionsInChineseAndEnglish() {
    val en = popopxDefaultChannelCards("en")
    val zhCn = popopxDefaultChannelCards("zh-CN")
    val zhTw = popopxDefaultChannelCards("zh-TW")

    val expectedIds = listOf(
      "official_updates",
      "security_notes",
      "privacy_basics",
      "mesh_handbook",
      "creator_journal",
    )
    assertEquals(expectedIds, PopopxChannelLocalCatalog.defaultChannels.map { it.id })
    assertEquals(expectedIds, en.map { it.id })
    assertEquals(expectedIds, zhCn.map { it.id })
    assertEquals(expectedIds, zhTw.map { it.id })

    val officialEn = en.first { it.id == "official_updates" }
    assertEquals("POPOPX Official Updates", officialEn.title)
    assertEquals("Releases, security advisories, and product updates straight from the team.", officialEn.description)
    assertEquals("Official", officialEn.categoryLabel)

    val officialZh = zhCn.first { it.id == "official_updates" }
    assertEquals("POPOPX 官方动态", officialZh.title)
    assertEquals("版本发布、安全公告与产品更新，来自官方团队的一手消息。", officialZh.description)
    assertEquals("官方", officialZh.categoryLabel)

    val securityZh = zhCn.first { it.id == "security_notes" }
    assertEquals("安全通讯手记", securityZh.title)
    assertEquals("从设备锁到识别钓鱼，分享守护日常沟通的实用安全习惯。", securityZh.description)
    assertEquals("隐私与安全", securityZh.categoryLabel)

    val meshZh = zhCn.first { it.id == "mesh_handbook" }
    assertEquals("离线网状网络手册", meshZh.title)
    assertEquals("详解蓝牙中继、断网通信与邻居设备配对的实际用法。", meshZh.description)
    assertEquals("离线网络", meshZh.categoryLabel)

    val officialTw = zhTw.first { it.id == "official_updates" }
    assertEquals("POPOPX 官方動態", officialTw.title)
    assertEquals("版本發布、安全公告與產品更新，來自官方團隊的第一手消息。", officialTw.description)
    assertEquals("官方", officialTw.categoryLabel)
    assertTrue(zhTw.first { it.id == "privacy_basics" }.title == "隱私與加密基礎")

    for (enCard in en) {
      val zhCard = zhCn.first { it.id == enCard.id }
      assertTrue(zhCard.title != enCard.title, "zh-CN title must differ from English for ${enCard.id}")
      assertTrue(zhCard.description != enCard.description, "zh-CN description must differ from English for ${enCard.id}")
      assertTrue(zhCard.categoryLabel.any { it.code > 0x2E00 }, "category label must be localized for ${enCard.id}")
    }
  }

  @Test
  fun localeResolutionHandlesScriptsRegionsAndUnknownLocales() {
    assertEquals(PopopxChannelLanguage.ZH_CN, popopxChannelLanguageForTag("zh-CN"))
    assertEquals(PopopxChannelLanguage.ZH_CN, popopxChannelLanguageForTag("zh-Hans"))
    assertEquals(PopopxChannelLanguage.ZH_CN, popopxChannelLanguageForTag("zh"))
    assertEquals(PopopxChannelLanguage.ZH_TW, popopxChannelLanguageForTag("zh-TW"))
    assertEquals(PopopxChannelLanguage.ZH_TW, popopxChannelLanguageForTag("zh-Hant"))
    assertEquals(PopopxChannelLanguage.ZH_TW, popopxChannelLanguageForTag("zh_HK"))
    assertEquals(PopopxChannelLanguage.AR, popopxChannelLanguageForTag("ar-EG"))
    assertEquals(PopopxChannelLanguage.KO, popopxChannelLanguageForTag("ko-KR"))
    assertEquals(PopopxChannelLanguage.PT_BR, popopxChannelLanguageForTag("pt-BR"))
    assertEquals(PopopxChannelLanguage.PT_BR, popopxChannelLanguageForTag("pt-PT"))
    assertEquals(PopopxChannelLanguage.EN, popopxChannelLanguageForTag("en-US"))
    assertEquals(PopopxChannelLanguage.EN, popopxChannelLanguageForTag("fr-FR"))

    assertEquals("POPOPX Official Updates", popopxDefaultChannelCards("fr-FR").first().title)
  }

  @Test
  fun serverLocalizedFieldsWinOverLocalDictionaryAndFallbackToDefault() {
    val listing = PopopxChannelListing(
      id = "official_updates",
      category = PopopxChannelCategory.OFFICIAL,
      serverContent = PopopxChannelServerContent(
        default = PopopxLocalizedChannelText("Server Default", "Server default description"),
        translations = mapOf(
          "zh-CN" to PopopxLocalizedChannelText("服务端中文标题", "服务端中文简介"),
          "en" to PopopxLocalizedChannelText("Server English", "Server English description"),
        ),
      ),
    )

    val zh = popopxResolveChannelCardContent(listing, "zh-CN")
    assertEquals("服务端中文标题", zh.title)
    assertEquals("服务端中文简介", zh.description)
    assertEquals("官方", zh.categoryLabel)

    val tw = popopxResolveChannelCardContent(listing, "zh-TW")
    assertEquals("POPOPX 官方動態", tw.title)
    assertEquals("版本發布、安全公告與產品更新，來自官方團隊的第一手消息。", tw.description)

    val en = popopxResolveChannelCardContent(listing, "en")
    assertEquals("Server English", en.title)
    assertEquals("Server English description", en.description)
    assertEquals("Official", en.categoryLabel)

    val fr = popopxResolveChannelCardContent(listing, "fr")
    assertEquals("Server English", fr.title)
  }

  @Test
  fun serverDefaultContentIsUsedWhenLocalDictionaryHasNoEntry() {
    val custom = PopopxChannelListing(
      id = "server_custom_channel",
      category = PopopxChannelCategory.CREATORS,
      serverContent = PopopxChannelServerContent(
        default = PopopxLocalizedChannelText("Custom title", "Custom description"),
      ),
    )

    val zh = popopxResolveChannelCardContent(custom, "zh-CN")
    assertEquals("Custom title", zh.title)
    assertEquals("Custom description", zh.description)
    assertEquals("创作者", zh.categoryLabel)
  }

  @Test
  fun serverExplicitLocaleMatchesUnderscoreAndScriptKeys() {
    val listing = PopopxChannelListing(
      id = "custom_zh",
      category = PopopxChannelCategory.PRIVACY,
      serverContent = PopopxChannelServerContent(
        default = PopopxLocalizedChannelText("Default", "Default desc"),
        translations = mapOf(
          "zh_Hant" to PopopxLocalizedChannelText("繁體標題", "繁體簡介"),
          "pt" to PopopxLocalizedChannelText("Título PT", "Descrição PT"),
        ),
      ),
    )

    val tw = popopxResolveChannelCardContent(listing, "zh-HK")
    assertEquals("繁體標題", tw.title)
    assertEquals("繁體簡介", tw.description)

    val pt = popopxResolveChannelCardContent(listing, "pt-PT")
    assertEquals("Título PT", pt.title)
    assertEquals("Descrição PT", pt.description)
  }

  @Test
  fun categoryFilterAndDefaultChannelIdsAreStable() {
    val cards = popopxDefaultChannelCards("zh-CN", PopopxChannelCategory.MESH)
    assertEquals(listOf("mesh_handbook"), cards.map { it.id })
    assertEquals("离线网状网络手册", cards.single().title)
    assertEquals("离线网络", cards.single().categoryLabel)

    assertEquals(5, popopxDefaultChannelCards("en").size)
    assertEquals(2, popopxDefaultChannelCards("zh-CN", PopopxChannelCategory.PRIVACY).size)
  }

  @Test
  fun channelUiAndTipSheetAreWiredToLocalizedResources() {
    fun stripped(relative: String): String = stripKotlinComments(repoFile(relative).readText())

    val directory = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/channels/PopopxChannelsDirectory.kt")
    assertTrue("MR.strings.channels_filter_all" in directory)
    assertTrue("MR.strings.channels_directory_title" in directory)
    assertTrue("popopxChannelCategoryLabel(category, localeTag)" in directory)
    assertTrue("popopxDefaultChannelCards(localeTag, selectedCategory)" in directory)
    assertTrue("card.title" in directory)
    assertTrue("card.categoryLabel" in directory)
    assertTrue("card.description" in directory)

    val discover = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/tabs/PopopxDiscoverTabView.kt")
    assertTrue("PopopxDiscoverChannelsSection(" in discover)
    assertTrue("PopopxChannelsFeedView(close)" in discover)

    val tipSheet = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/channels/PopopxChannelTipSheet.kt")
    assertFalse("\$preset sats" in tipSheet, "amount chips must use the localized sats resource")
    assertTrue("MR.strings.commerce_bot_pay_sats, preset.toString()" in tipSheet)
    assertTrue("MR.strings.channels_tip_qr_unavailable" in tipSheet)
    assertTrue("popopxChannelLocalizedTitle(video.id, video.title, localeTag)" in tipSheet)

    val androidFeed = stripped("common/src/androidMain/kotlin/chat/popopx/common/channels/PopopxChannelsFeed.android.kt")
    assertTrue("popopxChannelLocalizedTitle(current.id, current.title, localeTag)" in androidFeed)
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
