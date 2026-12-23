package chat.popopx.app.usersettings

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxLocalExplanationsTripwireTest {
  private fun source(relative: String): String = repoFile(relative).readText()

  private fun stripped(relative: String): String = stripKotlinComments(source(relative))

  private fun stripKotlinComments(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    var state = 0
    while (i < text.length) {
      val c = text[i]
      val n = text.getOrNull(i + 1)
      when (state) {
        0 -> when {
          c == '/' && n == '/' -> { state = 1; i += 2 }
          c == '/' && n == '*' -> { state = 2; i += 2 }
          c == '"' -> { state = 3; out.append(c); i++ }
          c == '\'' -> { state = 4; out.append(c); i++ }
          else -> { out.append(c); i++ }
        }
        1 -> if (c == '\n') { out.append(c); state = 0; i++ } else i++
        2 -> if (c == '*' && n == '/') { state = 0; i += 2 } else i++
        3 -> {
          out.append(c)
          if (c == '\\' && n != null) { out.append(n); i += 2 }
          else { if (c == '"') state = 0; i++ }
        }
        4 -> {
          out.append(c)
          if (c == '\\' && n != null) { out.append(n); i += 2 }
          else { if (c == '\'') state = 0; i++ }
        }
        else -> i++
      }
    }
    return out.toString()
  }

  @Test
  fun testAndDemoExternalLinksAreRemoved() {
    val domain = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/SetPopopxDomainView.kt")
    assertFalse("simplex.domains" in domain)
    assertFalse("register_test_name" in domain)
    assertFalse("openBrowserAlert" in domain)
    assertTrue("popopx_local_domain_footer" in domain)

    val address = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/UserAddressView.kt")
    assertFalse("simplex.chat/contact" in address)
    assertFalse("smp6.simplex.im" in address)
    assertTrue("sendEmail" in address)

    val contact = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/newchat/ContactConnectionInfoView.kt")
    assertFalse("simplex.chat/invitation" in contact)
    assertFalse("smp4.simplex.im" in contact)
    val qr = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/newchat/QRCode.kt")
    assertFalse("smp6.simplex.im" in qr)
  }

  @Test
  fun helpTermsAndDocsLinksOpenLocalExplanations() {
    val checks = listOf(
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/UserAddressLearnMore.kt", "https://popopx.chat/docs", "PopopxLocalLinkText"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/IncognitoView.kt", "https://popopx.chat/docs", "PopopxLocalLinkText"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/newchat/AddContactLearnMore.kt", "https://popopx.chat/docs", "PopopxLocalLinkText"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/PopopxHelpSheets.kt", "github.com", "PopopxLocalInfoTopic.HELP_SOURCE"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/PopopxHelpSheets.kt", "https://popopx.chat", "PopopxLocalInfoTopic.HELP_SUPPORT_SITE"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/ProtocolServersView.kt", "popopx.chat/docs", "PopopxLocalInfoTopic.SERVER_GUIDE"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/RTCServers.kt", "popopx.chat/docs", "PopopxLocalInfoTopic.RTC_GUIDE"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/OperatorView.kt", "github.com", "PopopxLocalInfoTopic.OPERATOR_CONDITIONS"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/NetworkAndServers.kt", "github.com", "PopopxLocalInfoTopic.OPERATOR_CHANGES"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/chat/item/CIFileView.kt", "simplex.chat/blog", "PopopxLocalInfoTopic.CONTENT_MODERATION"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/chat/group/GroupChatInfoView.kt", "openUriCatching(webPage)", "popopx_local_group_webpage_title"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxMembershipViews.kt", "https://popopx.chat/privacy", "showPopopxLocalLegalDocument"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxMembershipViews.kt", "https://popopx.chat/terms", "showPopopxLocalLegalDocument"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/badges/BadgesSupportPopopxView.kt", "https://popopx.chat/privacy", "showPopopxLocalLegalDocument"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/badges/BadgesSupportPopopxView.kt", "https://popopx.chat/terms", "showPopopxLocalLegalDocument"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/SettingsView.kt", "github.com", "PopopxLocalInfoTopic.CONTRIBUTE"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/tabs/PopopxDiscoverTabView.kt", "https://popopx.chat", "PopopxLocalInfoTopic.DISCOVER_GUIDE"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/tabs/PopopxDiscoverTabView.kt", "openUri(target)", "popopx_local_node_feed_title"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/onboarding/WhatsNewView.kt", "popopx.chat/downloads", "showPopopxLocalExternalUnavailableAlert"),
      Triple("common/src/commonMain/kotlin/chat/popopx/common/views/onboarding/WhatsNewView.kt", "simplex.domains", "showPopopxLocalExternalUnavailableAlert"),
    )
    for ((file, forbidden, expected) in checks) {
      val src = stripped(file)
      assertFalse(forbidden in src, "$file still contains $forbidden")
      assertTrue(expected in src, "$file missing local explanation $expected")
    }

    val chatModel = stripped("common/src/commonMain/kotlin/chat/popopx/common/model/ChatModel.kt")
    assertFalse("contentModerationPostLink" in chatModel)
    assertTrue("hasMoreInfoButton" in chatModel)

    val api = stripped("common/src/commonMain/kotlin/chat/popopx/common/model/PopopxAPI.kt")
    assertFalse("contentModerationPostLink" in api)
    assertFalse("defaultConditionsLink" in api)
    assertTrue("popopx_client_notice_title" in api)
    assertTrue("showPopopxLocalInfoAlert(PopopxLocalInfoTopic.CONTENT_MODERATION)" in api)

    val how = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/onboarding/HowItWorks.kt")
    assertFalse("openExternalLink(link)" in how)
    assertTrue("showPopopxLocalExternalUnavailableAlert()" in how)
  }

  @Test
  fun businessLinksAndSystemActionsArePreserved() {
    val settings = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/SettingsView.kt")
    assertTrue("market://details?id=com.popopxchat.popopx" in settings)
    assertTrue("mailto:chat@popopx.chat" in settings)
    assertTrue("openVerifiedPopopxUri(popopxTeamUri)" in settings)

    val help = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/PopopxHelpSheets.kt")
    assertTrue("mailto:" in help)

    val membership = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxMembershipViews.kt")
    assertTrue("badgePaymentUrl(" in membership)

    val badges = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/badges/BadgesSupportPopopxView.kt")
    assertTrue("badgePageUrl(" in badges)
    assertTrue("badgePaymentUrl(" in badges)

    val address = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/UserAddressView.kt")
    assertTrue("sendEmail(" in address)

    val newStrings = listOf(
      "popopx_local_domain_title", "popopx_local_connections_body", "popopx_local_incognito_body",
      "popopx_local_server_guide_body", "popopx_local_rtc_guide_body", "popopx_local_content_moderation_body",
      "popopx_local_conditions_body", "popopx_local_changes_body", "popopx_local_discover_guide_body",
      "popopx_client_notice_title", "popopx_keepalive_title", "popopx_update_verify_failed_body",
      "popopx_update_rate_limited_title", "popopx_update_rate_limited_body",
    )
    for (lang in listOf("base", "zh-rCN", "zh-rTW", "ar", "ko", "pt-rBR")) {
      val xml = source("common/src/commonMain/moko-resources/$lang/strings.xml")
      for (key in newStrings) {
        assertTrue("name=\"$key\"" in xml, "$lang missing string $key")
      }
    }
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
}
