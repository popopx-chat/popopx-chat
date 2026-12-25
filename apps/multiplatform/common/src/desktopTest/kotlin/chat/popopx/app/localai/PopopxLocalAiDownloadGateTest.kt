package chat.popopx.app.localai

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.localai.PopopxLocalAIDownloadGate
import chat.popopx.common.localai.popopxLocalAiDownloadGate
import com.russhwolf.settings.PropertiesSettings
import com.russhwolf.settings.Settings
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Round E pins the Local AI download button's entitlement rule at the seam that decides it: the
// 2026-12-08 iOS defect greyed the button for anyone without an active *subscription*, so a trial
// user or a member holding remaining purchased days could not download models. The rule is the
// send gate's own phase: MEMBER or TRIAL_ACTIVE taps straight into a download; an expired phase
// keeps the button tappable and routes the tap to the explicit expiry prompt with its one-tap
// activate/renew jump instead of a silent grey-out. Everything runs over PropertiesSettings so
// nothing touches the developer's real preferences (same pattern as PopopxTrialExpiredLockTest).
class PopopxLocalAiDownloadGateTest {

  private val startMs = 1_750_000_000_000L
  private val hourMs = 60L * 60L * 1_000L

  private class Env(startMs: Long) {
    var now: Long = startMs
    val defaults: Settings = PropertiesSettings(Properties()) { }
    val store = PopopxCommerceStore(defaults)
    val badge = PopopxBadgeManager(defaults, PopopxCommerceStore(defaults), { now })
    val gate = PopopxMembershipGate(defaults, store, badge, { now }, enforced = true)
  }

  private fun env() = Env(startMs)

  private fun Env.seedTrialAnchor(ageMs: Long) {
    assertTrue(
      store.writeSecret(
        (now - ageMs).toString().encodeToByteArray(),
        PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED,
      )
    )
  }

  @Test
  fun aMemberHoldingThirtyRemainingDaysTapsDownloadDirectly() {
    val env = env()
    // The brief's "remainingDays > 0" user: a paid/subscription/redeemed record all land in this
    // same lit shape, here exactly 30 days out.
    env.badge.activate(
      PopopxNodeBadgePeriod.MONTHLY,
      PopopxBadgeSource.STORE_PASS,
      env.now + PopopxNodeBadgePeriod.MONTHLY.days * PopopxCommerceLimits.DAY_MILLIS,
      receiptDigest = null,
      now = env.now,
    )
    assertEquals(PopopxMembershipPhase.MEMBER, env.gate.phase())
    assertEquals(PopopxLocalAIDownloadGate.START, popopxLocalAiDownloadGate(env.gate.phase(), android = true))
  }

  @Test
  fun aTrialActiveUserTapsDownloadDirectly() {
    val env = env()
    env.seedTrialAnchor(hourMs)
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, env.gate.phase())
    assertEquals(PopopxLocalAIDownloadGate.START, popopxLocalAiDownloadGate(env.gate.phase(), android = true))
  }

  @Test
  fun bothExpiredPhasesRouteTheTapToTheRenewPromptNotASilentGrey() {
    // Never paid, past the trial: TRIAL_EXPIRED.
    val trial = env()
    trial.seedTrialAnchor(PopopxCommerceLimits.TRIAL_SECONDS * 1_000 + hourMs)
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, trial.gate.phase())
    assertEquals(PopopxLocalAIDownloadGate.ASK_TO_RENEW, popopxLocalAiDownloadGate(trial.gate.phase(), android = true))

    // Held a paid credential that ran out: SUBSCRIPTION_EXPIRED — same prompt, different history.
    val paid = env()
    assertTrue(paid.store.writeSecret("1".encodeToByteArray(), PopopxCommerceKeys.MEMBERSHIP_EVER_ENTITLED))
    paid.seedTrialAnchor(PopopxCommerceLimits.TRIAL_SECONDS * 1_000 + hourMs)
    assertEquals(PopopxMembershipPhase.SUBSCRIPTION_EXPIRED, paid.gate.phase())
    assertEquals(PopopxLocalAIDownloadGate.ASK_TO_RENEW, popopxLocalAiDownloadGate(paid.gate.phase(), android = true))
  }

  @Test
  fun desktopNeverGatesTheDownload() {
    for (phase in PopopxMembershipPhase.entries) {
      assertEquals(PopopxLocalAIDownloadGate.START, popopxLocalAiDownloadGate(phase, android = false))
    }
  }

  @Test
  fun theEngineViewKeepsTheButtonTappableAndWiresTheExpiredTapToThePrompt() {
    val src = sources("common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt")
    // No entitlement condition may reach the button's enabled state — it stays busy-only gated,
    // which is what "never silently grey out" means mechanically.
    assertTrue("enabled = !anyBusy," in src, "the download button's enabled condition changed shape")
    assertTrue("popopxLocalAiDownloadGate(membershipPhase)" in src, "the download tap no longer asks the entitlement gate")
    assertTrue("PopopxLocalAIDownloadGate.ASK_TO_RENEW -> expiredPrompt = true" in src, "expired taps no longer raise the prompt")
    assertTrue("showPopopxBadgePaywall(notice = true)" in src, "the prompt's CTA no longer jumps to the paywall")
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
