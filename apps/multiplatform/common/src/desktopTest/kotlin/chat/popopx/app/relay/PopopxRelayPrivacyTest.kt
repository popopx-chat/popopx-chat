package chat.popopx.app.relay

import chat.popopx.common.model.POPOPX_MASKED_SERVER
import chat.popopx.common.model.POPOPX_OFFICIAL_RELAY_DOMAINS
import chat.popopx.common.model.popopxDisplayServer
import chat.popopx.common.model.popopxDisplayServerAddress
import chat.popopx.common.model.popopxDisplayServerHost
import chat.popopx.common.model.popopxIsOfficialRelay
import chat.popopx.common.model.popopxOfficialFileRelaysOnly
import chat.popopx.common.model.popopxSanitizeUserFacingText
import chat.popopx.common.model.popopxSettingsServerAddress
import chat.popopx.common.model.popopxSettingsServerDisplay
import chat.popopx.common.model.popopxSettingsServerHost
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The 2026-12-08 on-device defect, pinned at the seam that decides it: receiving a voice message
// raised "Without Tor or VPN, your IP address will be visible to these XFTP relays:
// <xftp6>.<our-domain>" — our own infrastructure node name in an ordinary user's face. The receive
// path now approves files silently when every unknown relay is an official POPOPX host, and every
// surviving prompt/screen shows the neutral network label instead of an internal node name.
//
// The privacy UI pass tightened the rule further: third-party relays are masked as well (only a
// scheme survives), server settings screens hide every raw address behind an explicit reveal
// toggle, and user-facing error text runs through the sanitizer before reaching a dialog.
//
// Fixtures are derived from the same list the product derives from the admission seam
// (`PopopxServerConfigLimits.ADMITTED_HOSTNAME_SUFFIXES`): this tracked test may not name
// production topology, and the factory presets every clone carries guarantee the app's own
// linked site, which is enough to exercise the whole rule table.

private const val NEUTRAL = "POPOPX encrypted relay network"

class PopopxRelayPrivacyTest {

  // The factory presets put the app's own linked site first, so public builds (no operator
  // injection) still resolve a concrete domain here; an operator build only widens the list.
  private val officialDomain = POPOPX_OFFICIAL_RELAY_DOMAINS.first()

  // What the core sends as `unknownServers`: full addresses with scheme, key and port.
  private val officialXftp = "xftp://ZmFrZWZpbmdlcnByaW50@xftp6.$officialDomain:443"
  private val officialSmp = "smp://LcJUMfVhwD8yxjAiSaDzzGF3-kLG4Uh0Fl_ZIjrRwjI=@smp1.$officialDomain:5223"
  private val thirdParty = "xftp://c29tZWtleQ@relay.example.org:443"
  private val masked = POPOPX_MASKED_SERVER

  @Test
  fun aVoiceFromTheOfficialXftpClusterIsApprovedSilentlyAndItsNodesStayUnnamed() {
    // This is the decision receiveFiles() makes for each FileNotApproved error: all-official
    // relay lists take the silent approval branch — no prompt pauses a voice message, and with no
    // prompt there is nothing that could name our node.
    assertTrue(popopxOfficialFileRelaysOnly(listOf(officialXftp)))
    assertTrue(popopxOfficialFileRelaysOnly(listOf(officialSmp, officialXftp)))

    // Whatever does get rendered from that address (status rows, share text) is the neutral label.
    val shown = popopxDisplayServer(officialXftp, NEUTRAL)
    assertEquals(NEUTRAL, shown)
    assertFalse(shown.contains("popopx."), shown)
    assertFalse(shown.contains("xftp6"), shown)
    assertEquals(NEUTRAL, popopxDisplayServer(officialSmp, NEUTRAL))
  }

  @Test
  fun theDomainListIsTheAdmissionSeamAndNeverVacuouslyEmpty() {
    // Every build ships the factory presets; the app's own linked site is always one of them, so
    // the silent branch can never go dark by an empty list, and an injection widens rather than
    // replaces the set.
    assertTrue(POPOPX_OFFICIAL_RELAY_DOMAINS.isNotEmpty())
    assertTrue(POPOPX_OFFICIAL_RELAY_DOMAINS.none { it.startsWith(".") || it.contains("$(") }, "$POPOPX_OFFICIAL_RELAY_DOMAINS")
    assertTrue(popopxIsOfficialRelay("smp://k@smp1.popopx.chat:5223"))
  }

  @Test
  fun thirdPartyRelaysStillAskAndAreMaskedWithoutNamingEitherParty() {
    // A genuinely unknown third-party relay is the user's decision to make — the prompt survives.
    assertFalse(popopxOfficialFileRelaysOnly(listOf(thirdParty)))
    assertFalse(popopxOfficialFileRelaysOnly(listOf(officialXftp, thirdParty)))

    // In that prompt the official entries collapse to the neutral label while every other entry
    // is masked down to its scheme: no POPOPX node name and no third-party hostname is shown.
    val entries = listOf(officialXftp, thirdParty).map { popopxDisplayServer(it, NEUTRAL) }
    assertEquals(listOf(NEUTRAL, "xftp://$masked"), entries)
    assertTrue(entries.none { it.contains("popopx.") || it.contains("relay.example.org") }, entries.toString())
  }

  @Test
  fun lookalikeDomainsAreNeitherTrustedNorShown() {
    val lookalikes = listOf(
      "xftp://k@$officialDomain.evil.com:443",
      "xftp://k@not$officialDomain:443",
      "xftp://k@my$officialDomain:443",
      "xftp://k@${officialDomain}mit:443",
    )
    for (lookalike in lookalikes) {
      assertFalse(popopxIsOfficialRelay(lookalike), lookalike)
      val shown = popopxDisplayServer(lookalike, NEUTRAL)
      assertEquals("xftp://$masked", shown, lookalike)
      assertFalse(shown.contains(officialDomain) || shown.contains("evil") || shown.contains("not$officialDomain"), shown)
    }
    // Positive control: the genuine host remains trusted.
    assertTrue(popopxIsOfficialRelay(officialXftp))
  }

  @Test
  fun bareHostnamesQueuesQueriesAndCaseAreUnderstood() {
    // The core has handed hostnames without a scheme before; case and trailing dots must not
    // defeat the match, and query parameters must not become part of the hostname.
    assertTrue(popopxIsOfficialRelay("xftp6.$officialDomain"))
    assertTrue(popopxIsOfficialRelay("SMP1.${officialDomain.uppercase()}"))
    assertTrue(popopxIsOfficialRelay("xftp6.$officialDomain."))
    assertTrue(popopxIsOfficialRelay("smp://k@smp1.$officialDomain:5223?password=x"))

    // A multi-host address that mixes an official hostname with another one is masked on sight
    // (any official host wins the display) but still asks before receiving (not every host is
    // ours to approve).
    val mixed = "smp://k@node.example.org,edge.$officialDomain:5223"
    assertTrue(popopxIsOfficialRelay(mixed))
    assertFalse(popopxOfficialFileRelaysOnly(listOf(mixed)))
    assertEquals(NEUTRAL, popopxDisplayServer(mixed, NEUTRAL))
    assertEquals(masked, popopxDisplayServerHost("node.example.org", NEUTRAL))
    assertEquals(NEUTRAL, popopxDisplayServerHost("smp1.$officialDomain", NEUTRAL))
    assertEquals(masked, popopxDisplayServerHost("[2001:db8::1]", NEUTRAL))
  }

  @Test
  fun maskedDisplaysNeverLeakHostsCredentialsPortsQueuesOrIpLiterals() {
    assertEquals("smp://$masked", popopxDisplayServer("smp://key@node.example.org:5223/queue?q=1", NEUTRAL))
    assertEquals("http://$masked", popopxDisplayServer("http://203.0.113.5:5223", NEUTRAL))
    assertEquals("smp://$masked", popopxDisplayServer("smp://key@[2001:db8::1]:5223", NEUTRAL))
    assertEquals(masked, popopxDisplayServer("node.example.org:5223", NEUTRAL))
    assertEquals(masked, popopxDisplayServer("[2001:db8::1]:5223", NEUTRAL))
    assertEquals("xftp://$masked", popopxDisplayServerAddress(thirdParty, NEUTRAL))
    assertEquals("https://$masked", popopxDisplayServerAddress("https://relay.example.org/x", NEUTRAL))
    assertEquals("https://$masked", popopxDisplayServerAddress("https://$officialDomain/x", NEUTRAL))
    assertEquals(masked, popopxDisplayServerAddress("relay.example.org", NEUTRAL))
  }

  @Test
  fun emptyOrMangledRelayListsNeverSilenceTheApproval() {
    assertFalse(popopxOfficialFileRelaysOnly(emptyList()))
    assertFalse(popopxOfficialFileRelaysOnly(listOf("")))
    assertFalse(popopxOfficialFileRelaysOnly(listOf("   ")))
    assertFalse(popopxIsOfficialRelay("[::1]:5223"))
    assertEquals(NEUTRAL, popopxDisplayServerAddress(officialXftp, NEUTRAL))
  }

  @Test
  fun settingsScreensHideRawAddressesUntilExplicitlyRevealed() {
    // Official relays collapse to the neutral label while hidden, and show the stored value when
    // the user explicitly reveals them.
    assertEquals(NEUTRAL, popopxSettingsServerDisplay(officialXftp, revealed = false, officialLabel = NEUTRAL))
    assertEquals(NEUTRAL, popopxSettingsServerHost("smp1.$officialDomain", revealed = false, officialLabel = NEUTRAL))
    assertEquals(NEUTRAL, popopxSettingsServerAddress(officialXftp, revealed = false, officialLabel = NEUTRAL))
    assertEquals(officialXftp, popopxSettingsServerDisplay(" $officialXftp ", revealed = true, officialLabel = NEUTRAL))
    assertEquals("smp1.$officialDomain", popopxSettingsServerHost(" smp1.$officialDomain ", revealed = true, officialLabel = NEUTRAL))
    assertEquals(officialXftp, popopxSettingsServerAddress(" $officialXftp ", revealed = true, officialLabel = NEUTRAL))

    // Third-party addresses stay masked until the toggle is on; the hidden form never contains
    // the hostname, port or key material.
    val hiddenServer = popopxSettingsServerDisplay(thirdParty, revealed = false, officialLabel = NEUTRAL)
    val hiddenHost = popopxSettingsServerHost("node.example.org", revealed = false, officialLabel = NEUTRAL)
    val hiddenAddress = popopxSettingsServerAddress(thirdParty, revealed = false, officialLabel = NEUTRAL)
    assertEquals("xftp://$masked", hiddenServer)
    assertEquals(masked, hiddenHost)
    assertEquals("xftp://$masked", hiddenAddress)
    for (hidden in listOf(hiddenServer, hiddenHost, hiddenAddress)) {
      assertFalse(hidden.contains("relay.example.org") || hidden.contains("node.example.org") || hidden.contains("443") || hidden.contains("c29tZWtleQ"), hidden)
    }
    assertEquals(thirdParty, popopxSettingsServerDisplay(thirdParty, revealed = true, officialLabel = NEUTRAL))
    assertEquals("node.example.org", popopxSettingsServerHost("node.example.org", revealed = true, officialLabel = NEUTRAL))
    assertEquals(thirdParty, popopxSettingsServerAddress(thirdParty, revealed = true, officialLabel = NEUTRAL))
  }

  @Test
  fun userFacingTextSanitizerMasksUrlsHostsIpsPortsAndJsonEscaping() {
    assertEquals(
      "failed to connect to smp://$masked after timeout",
      popopxSanitizeUserFacingText("failed to connect to smp://LcJUMf@node.example.org:5223/queue after timeout"),
    )
    assertEquals(
      """{"server":"xftp://$masked","err":"$masked"}""",
      popopxSanitizeUserFacingText("""{"server":"xftp:\/\/key@node.example.org:443","err":"relay.example.org:5223"}"""),
    )
    assertEquals("dial $masked failed", popopxSanitizeUserFacingText("dial [2001:db8::1]:5223 failed"))
    assertEquals("dial $masked failed", popopxSanitizeUserFacingText("dial 203.0.113.9:8080 failed"))
    assertEquals("host $masked port", popopxSanitizeUserFacingText("host node.example.org port"))
    assertEquals("proxy $masked", popopxSanitizeUserFacingText("proxy localhost:9000"))

    // Positive control: ordinary localized copy (including version and count dots) is untouched.
    val plain = "End-to-end encryption. Version 1.2.0 (build 394). Retry in 5 seconds."
    assertEquals(plain, popopxSanitizeUserFacingText(plain))
  }

  @Test
  fun everySweptSurfaceUsesTheMaskAndTheReceivePathUsesTheSilentPredicate() {
    val api = sources("common/src/commonMain/kotlin/chat/popopx/common/model/PopopxAPI.kt")
    // The silent branch is wired to the strict predicate, and no prompt formats a raw hostname.
    assertTrue(api.contains("popopxOfficialFileRelaysOnly(maybeChatError.unknownServers)"), "silent approval branch missing")
    assertFalse(api.contains("serverHostname("), "a raw hostname formatter is back in the prompts")
    assertTrue(Regex("""popopxDisplayServer\(""").findAll(api).count() >= 17, "error prompts stopped masking")
    assertTrue(Regex("""popopxSanitizeUserFacingText\(""").findAll(api).count() >= 20, "error alerts stopped sanitizing")

    val required = mapOf(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatInfoView.kt" to listOf(
        "popopx_e2e_encryption_row_label",
        "conn_stats_section_title_servers",
        "network_status",
        "SubStatusRow(",
        "SwitchAddressButton(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/group/GroupMemberInfoView.kt" to listOf(
        "popopx_e2e_encryption_row_label",
        "conn_stats_section_title_servers",
        "network_status",
        "SubStatusRow(",
        "SwitchAddressButton(",
        "popopxSanitizeUserFacingText(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatItemInfoView.kt" to listOf(
        "status.statusInto",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ComposeView.kt" to listOf(
        "popopxDisplayServerHost(",
        "popopxSanitizeUserFacingText(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/group/ChannelWebPageView.kt" to listOf(
        "POPOPX_MASKED_SERVER",
        "PopopxRevealRow(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ServersSummaryView.kt" to listOf(
        "popopxSettingsServerDisplay(",
        "PopopxRevealRow(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/newchat/AddChannelView.kt" to listOf(
        "popopxSanitizeUserFacingText(",
        "popopxDisplayServerHost(",
        "popopxDisplayServerAddress(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/onboarding/PopopxOnboardingNetworkV2.kt" to listOf(
        "popopx_e2e_encryption_row_label",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/remote/ConnectDesktopView.kt" to listOf(
        "popopxSanitizeUserFacingText(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/RTCServers.kt" to listOf(
        "maskIceServers(",
        "PopopxRevealRow(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/NetworkAndServers.kt" to listOf(
        "popopxSanitizeUserFacingText(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/ProtocolServersView.kt" to listOf(
        "popopxSettingsServerDisplay(",
        "popopxSanitizeUserFacingText(",
        "PopopxRevealRow(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/ProtocolServerView.kt" to listOf(
        "popopxSettingsServerDisplay(",
        "popopxSanitizeUserFacingText(",
        "PopopxRevealRow(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/ChatRelayView.kt" to listOf(
        "popopxSettingsServerAddress(",
        "popopxSettingsServerHost(",
        "popopxSanitizeUserFacingText(",
        "PopopxRevealRow(",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/OperatorView.kt" to listOf(
        "PopopxRevealRow(",
        "revealed = revealServers",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/NewServerView.kt" to listOf(
        "PopopxRevealRow(",
        "popopxSanitizeUserFacingText(",
      ),
    )
    for ((path, markers) in required) {
      val source = sources(path)
      for (marker in markers) {
        assertTrue(source.contains(marker), "$path no longer contains $marker")
      }
    }

    val forbidden = mapOf(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatInfoView.kt" to listOf(
        "receiving_via",
        "sending_via",
        "PopopxServers",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/group/GroupMemberInfoView.kt" to listOf(
        "receiving_via",
        "sending_via",
        "PopopxServers",
        "ShareRelayAddressButton",
        "info_row_relay_link",
        "info_row_relay_address",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatItemInfoView.kt" to listOf(
        "share_text_file_servers",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/newchat/ConnectPlan.kt" to listOf(
        "linkText",
      ),
      "common/src/commonMain/kotlin/chat/popopx/common/views/onboarding/PopopxOnboardingNetworkV2.kt" to listOf(
        "serverDomains.firstOrNull",
      ),
    )
    for ((path, markers) in forbidden) {
      val source = sources(path)
      for (marker in markers) {
        assertFalse(source.contains(marker), "$path exposes a forbidden server surface: $marker")
      }
    }
  }

  private fun sources(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate.readText()
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }
}
