package chat.popopx.app.cfgsec

import chat.popopx.common.cfgsec.PopopxOfficialConfigLinks
import chat.popopx.common.cfgsec.PopopxPresetUris
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin side of the native preset table. On the desktop JVM there is no libapp-lib.so, so every
 * accessor takes its fallback branch — and that branch must answer exactly what a clone, CI and F-Droid
 * build answers in production, where the tracked default table decodes to the same placeholders. The
 * native roundtrip itself is pinned separately by the C `presets_roundtrip` ctest, so this suite covers
 * the fallback discipline and the two sides' shared values; an exact-equality pin on each is what makes
 * a drift between the C default table and Kotlin fallbacks fail instead of silently shipping.
 */
class PopopxPresetUrisTest {
  private val sanitizedChannel =
    "https://smp2.example.invalid/g#GmCDvbPE90WY_KZxXhN0Bo-CBvEceji7i3KCZyX4sg0?c=tSUX1_K10TEvTdFEIeaWIcwzkmduDBxbWZ6Wu6xagG0"
  private val sanitizedBot =
    "https://smp6.example.invalid/a#BLThX4F_pNo91hHeslnkxxoRvgCWFNLLakoZYGAaH4M?c=YS1wNI3JLDo2bDtGHCeQr1mqvJ2TWKipfg2x-e8k15k"
  private val sanitizedTeam =
    "https://smp1.example.invalid/a#SsLIdDvTvQtPg4_956_5FngpRhnvmlo1cDvm6NPpcOg?c=zOIk60-dMJuscX-njppYeszOxpHOtqMt7m8EUF2d4OY"

  @Test
  fun withoutANativeTableTheUriAccessorsAnswerTheShippedPlaceholders() {
    assertEquals(sanitizedChannel, PopopxPresetUris.channelUri)
    assertEquals(sanitizedBot, PopopxPresetUris.botUri)
    assertEquals(sanitizedTeam, PopopxPresetUris.teamUri)
    // The constants the fallback names are the same placeholders the official-links object documents,
    // so the two spellings of "the shipped address" cannot diverge.
    assertEquals(PopopxOfficialConfigLinks.DEFAULT_CHANNEL_URI, PopopxPresetUris.channelUri)
    assertEquals(PopopxOfficialConfigLinks.DEFAULT_BOT_URI, PopopxPresetUris.botUri)
  }

  @Test
  fun withoutANativeTableTheBootstrapListsAreEmpty() {
    // Empty is the whole safety property on sanitized builds: the SMP bootstrap insert does nothing,
    // and no XFTP row can land anywhere. A non-empty fallback would quietly point a clone at real hosts.
    assertEquals(emptyList(), PopopxPresetUris.smpServers)
    assertEquals(emptyList(), PopopxPresetUris.xftpServers)
  }

  @Test
  fun everyPlaceholderStaysInsideTheReservedInvalidDomain() {
    val uris = listOf(PopopxPresetUris.channelUri, PopopxPresetUris.botUri, PopopxPresetUris.teamUri)
    for (uri in uris) assertTrue(".example.invalid/" in uri, "a placeholder left the reserved domain")
  }

  @Test
  fun theAccessorsAreStableAcrossReads() {
    assertEquals(PopopxPresetUris.channelUri, PopopxPresetUris.channelUri)
    assertEquals(PopopxPresetUris.botUri, PopopxPresetUris.botUri)
    assertEquals(PopopxPresetUris.teamUri, PopopxPresetUris.teamUri)
    assertEquals(PopopxPresetUris.smpServers, PopopxPresetUris.smpServers)
    assertEquals(PopopxPresetUris.xftpServers, PopopxPresetUris.xftpServers)
  }
}
