package chat.popopx.app.relay

import chat.popopx.common.model.POPOPX_OFFICIAL_RELAY_DOMAINS
import chat.popopx.common.model.popopxDisplayServer
import chat.popopx.common.model.popopxDisplayServerAddress
import chat.popopx.common.model.popopxDisplayServerHost
import chat.popopx.common.model.popopxIsOfficialRelay
import chat.popopx.common.model.popopxOfficialFileRelaysOnly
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
  fun thirdPartyRelaysStillAskWithTheirOwnNamesAndNeverThePopopxName() {
    // A genuinely unknown third-party relay is the user's decision to make — the prompt survives.
    assertFalse(popopxOfficialFileRelaysOnly(listOf(thirdParty)))
    assertFalse(popopxOfficialFileRelaysOnly(listOf(officialXftp, thirdParty)))

    // In that prompt the official entries collapse to the neutral label while the third party
    // keeps its own hostname: the text can never contain a POPOPX node name.
    val entries = listOf(officialXftp, thirdParty).map { popopxDisplayServer(it, NEUTRAL) }
    assertEquals(listOf(NEUTRAL, "relay.example.org"), entries)
    assertTrue(entries.none { it.contains("popopx.") }, entries.toString())
  }

  @Test
  fun lookalikeDomainsAreNeitherTrustedNorSilenced() {
    val expected = mapOf(
      "xftp://k@$officialDomain.evil.com:443" to "$officialDomain.evil.com",
      "xftp://k@not$officialDomain:443" to "not$officialDomain",
      "xftp://k@my$officialDomain:443" to "my$officialDomain",
      "xftp://k@${officialDomain}mit:443" to "${officialDomain}mit",
    )
    for ((lookalike, host) in expected) {
      assertFalse(popopxIsOfficialRelay(lookalike), lookalike)
      assertEquals(host, popopxDisplayServer(lookalike, NEUTRAL), lookalike)
    }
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
    assertEquals("node.example.org", popopxDisplayServerHost("node.example.org", NEUTRAL))
  }

  @Test
  fun emptyOrMangledRelayListsNeverSilenceTheApproval() {
    assertFalse(popopxOfficialFileRelaysOnly(emptyList()))
    assertFalse(popopxOfficialFileRelaysOnly(listOf("")))
    assertFalse(popopxOfficialFileRelaysOnly(listOf("   ")))
    assertFalse(popopxIsOfficialRelay("[::1]:5223"))
    // A pasted web URL is not a relay address; falling back to it verbatim beats mangling it.
    assertEquals("https://$officialDomain/x", popopxDisplayServerAddress("https://$officialDomain/x", NEUTRAL))
    assertEquals(NEUTRAL, popopxDisplayServerAddress(officialXftp, NEUTRAL))
  }

  @Test
  fun everySweptSurfaceUsesTheMaskAndTheReceivePathUsesTheSilentPredicate() {
    val api = sources("common/src/commonMain/kotlin/chat/popopx/common/model/PopopxAPI.kt")
    // The silent branch is wired to the strict predicate, and no prompt formats a raw hostname.
    assertTrue(api.contains("popopxOfficialFileRelaysOnly(maybeChatError.unknownServers)"), "silent approval branch missing")
    assertFalse(api.contains("serverHostname("), "a raw hostname formatter is back in the prompts")
    assertTrue(Regex("""popopxDisplayServer\(""").findAll(api).count() >= 17, "error prompts stopped masking")

    val swept = mapOf(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatInfoView.kt" to "popopxIsOfficialRelay(",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatItemInfoView.kt" to "popopxDisplayServer(",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ServersSummaryView.kt" to "popopxDisplayServer(",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ComposeView.kt" to "popopxDisplayServerHost(",
    )
    for ((path, marker) in swept) {
      val source = sources(path)
      assertTrue(source.contains(marker), "$path no longer consults the relay mask")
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
