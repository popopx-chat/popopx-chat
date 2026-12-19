package chat.popopx.app.usersettings

import chat.popopx.common.cfgsec.PopopxPresetUris
import chat.popopx.common.views.usersettings.popopxTeamUri
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The support-contact address every "connect to POPOPX" entry opens (Discover guide, Settings founder
 * row, help text). A production build decodes the operator's real value at runtime from the native
 * preset table — `POPOPX_TEAM_URL` in the git-ignored apps/ios/Local.xcconfig feeds
 * `scripts/android/build-local-prod-apks.sh` -> popopx-presets-gen.py -> libapp-lib.so — so the dex
 * carries no address at all. This desktop build has no native library, so what is pinned here is the
 * sanitized fallback a clone and CI compile.
 *
 * Exact equality is deliberate: the point is that the tracked value can never become a real host, and
 * that the settings entry point answers exactly what the preset accessor answers, so the two cannot
 * drift apart. Like the CHANNEL_URI placeholder pin in PopopxServerConfigHandlerTest, running this
 * suite against a production-injected native table changes the premise.
 */
class PopopxTeamAddressTest {
  private val sanitized =
    "https://smp1.example.invalid/a#SsLIdDvTvQtPg4_956_5FngpRhnvmlo1cDvm6NPpcOg?c=zOIk60-dMJuscX-njppYeszOxpHOtqMt7m8EUF2d4OY"

  @Test
  fun theTrackedSupportAddressIsTheSanitizedPlaceholder() {
    assertEquals(sanitized, PopopxPresetUris.TEAM_PLACEHOLDER)
    assertEquals(sanitized, PopopxPresetUris.teamUri, "desktopTest has no native preset table, so the fallback answers")
    assertEquals(sanitized, popopxTeamUri)
  }
}
