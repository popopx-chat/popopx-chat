package chat.popopx.app.onboarding

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

private fun stripped(relative: String): String = stripKotlinComments(repoFile(relative).readText())

private const val ONBOARDING_DIR = "common/src/commonMain/kotlin/chat/popopx/common/views/onboarding"

class PopopxOnboardingSpacingTest {
  @Test
  fun sharedScrollColumnReservesStatusBarOnceAndAppBarOnlyWhenUnderIt() {
    val v2 = stripped("$ONBOARDING_DIR/PopopxOnboardingV2.kt")
    assertTrue("fun PopopxOnboardingScrollColumn(" in v2)
    assertTrue(Regex("fun PopopxOnboardingScrollColumn\\([\\s\\S]*?\\.statusBarsPadding\\(\\)").containsMatchIn(v2))
    assertTrue(Regex("fun PopopxOnboardingScrollColumn\\([\\s\\S]*?topPadding: Dp = PopopxSpace\\.m").containsMatchIn(v2))
    assertTrue(
      Regex("fun PopopxOnboardingScrollColumn\\([\\s\\S]*?if \\(underAppBar\\) Modifier\\.padding\\(top = AppBarHeight \\* fontSizeSqrtMultiplier\\) else Modifier[\\s\\S]*?\\.verticalScroll\\(scrollState\\)[\\s\\S]*?\\.padding\\(top = topPadding\\)")
        .containsMatchIn(v2),
      "the helper must apply one status-bar inset, one optional app-bar offset and a compact content gap",
    )
    assertTrue("fun PopopxOnboardingScrollColumn" in v2)

    val helperStart = v2.indexOf("fun PopopxOnboardingScrollColumn")
    val helperEnd = v2.indexOf("fun PopopxOnboardingBottomBar")
    val helper = v2.substring(helperStart, helperEnd)
    assertTrue(Regex("\\.statusBarsPadding\\(\\)").findAll(helper).count() == 1)
    assertTrue(".imePadding()" in helper)
    assertTrue(".verticalScroll(scrollState)" in helper)

    val bottomBar = v2.substring(helperEnd, v2.indexOf("fun PopopxOnboardingFeatureRow"))
    assertTrue(".navigationBarsPadding()" in bottomBar, "the bottom action bar must clear the navigation bar")
  }

  @Test
  fun fourOnboardingStepsUseTheSharedScrollColumnWithoutSystemBarOrAppBarDoubling() {
    val welcome = stripped("$ONBOARDING_DIR/PopopxOnboardingWelcomeV2.kt")
    val profile = stripped("$ONBOARDING_DIR/PopopxOnboardingCreateProfileV2.kt")
    val network = stripped("$ONBOARDING_DIR/PopopxOnboardingNetworkV2.kt")
    val commitments = stripped("$ONBOARDING_DIR/PopopxOnboardingCommitmentsV2.kt")

    val screens = mapOf(
      "welcome" to welcome,
      "profile" to profile,
      "network" to network,
      "commitments" to commitments,
    )
    for ((name, source) in screens) {
      assertTrue("PopopxOnboardingScrollColumn(" in source, "$name must use the shared scroll column")
      assertFalse("ColumnWithScrollBar" in source, "$name must not use the old app-bar inset column")
      assertFalse("systemBarsPadding" in source, "$name must not add a second system-bars inset")
      assertFalse("AppBarHeight" in source, "$name must not add a second app-bar offset itself")
    }

    assertTrue("topPadding = if (compact) PopopxSpace.m else PopopxSpace.l" in welcome)
    assertFalse("PopopxSpace.xl" in welcome, "the hero must not add a tall top gap")
    assertTrue("topPadding = if (compact) PopopxSpace.m else PopopxSpace.l" in network)
    assertTrue("topPadding = if (compact) PopopxSpace.m else PopopxSpace.l" in commitments)
    assertTrue("underAppBar = true" in profile, "CreateProfile shows a ModalView app bar and keeps one offset")
    assertTrue("topPadding = PopopxSpace.m" in profile)
    assertTrue(".navigationBarsPadding()" in profile)
    assertTrue("underAppBar = true" in commitments, "the legal modal keeps one app-bar offset")
    assertTrue(Regex("\\.navigationBarsPadding\\(\\)").containsMatchIn(commitments))
  }

  @Test
  fun sourceScannerStripsCommentsBeforeCheckingForbiddenInsets() {
    assertFalse(stripKotlinComments("// .systemBarsPadding()\nval x = 1").contains("systemBarsPadding"))
    assertFalse(stripKotlinComments("/* ColumnWithScrollBar */\nval x = 1").contains("ColumnWithScrollBar"))
    assertTrue(stripKotlinComments("val x = Modifier.statusBarsPadding()").contains("statusBarsPadding"))
  }
}
