package chat.popopx.app.usersettings

import chat.popopx.common.BuildConfigCommon
import chat.popopx.common.views.usersettings.popopxTeamUri
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The support-contact address every "connect to POPOPX" entry opens (Discover guide, Settings founder
 * row, help text). A production build bakes in the operator's real value the way iOS does — the
 * git-ignored `POPOPX_TEAM_URL` from apps/ios/Local.xcconfig, passed by
 * `scripts/android/build-local-prod-apks.sh` as `-Ppopopx.team.uri`. This desktop build carries no
 * such property, so what is pinned here is the sanitized fallback a clone and CI compile.
 *
 * Exact equality is deliberate: the point is that the tracked value can never become a real host,
 * and that the fallback stays reachable only by its absence from `BuildConfigCommon`. Like the
 * CHANNEL_URI placeholder pin in PopopxServerConfigHandlerTest, running this suite with the
 * production `-P` injection changes the premise.
 */
class PopopxTeamAddressTest {
  private val sanitized =
    "https://smp1.example.invalid/a#SsLIdDvTvQtPg4_956_5FngpRhnvmlo1cDvm6NPpcOg?c=zOIk60-dMJuscX-njppYeszOxpHOtqMt7m8EUF2d4OY"

  @Test
  fun theTrackedSupportAddressIsTheSanitizedPlaceholder() {
    assertEquals("", BuildConfigCommon.POPOPX_TEAM_URI, "desktopTest is built without -Ppopopx.team.uri")
    assertEquals(sanitized, popopxTeamUri)
  }
}
