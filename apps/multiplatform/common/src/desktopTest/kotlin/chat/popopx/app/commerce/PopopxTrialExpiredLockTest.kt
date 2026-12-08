package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxMembershipAction
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.popopxComposeSendLocked
import chat.popopx.common.commerce.popopxMembershipAllowsSend
import chat.popopx.common.commerce.popopxTrialExpiredHomeBadgeVisible
import chat.popopx.common.model.ChatType
import com.russhwolf.settings.PropertiesSettings
import com.russhwolf.settings.Settings
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The trial-expired round's boundary tests: TRIAL_ACTIVE must send and render nothing expired,
// TRIAL_EXPIRED must show the home badge/banner state AND refuse every message path at the
// predicate the API guards call, with private notes exempt. Everything is constructed over
// `PropertiesSettings(Properties()) { }` so nothing touches the developer's real preferences
// (same reason as PopopxCommerceFixtures).
class PopopxTrialExpiredLockTest {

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

  /** Writes the write-once trial anchor with the given age, as a launch [ageMs] ago would have. */
  private fun Env.seedTrialAnchor(ageMs: Long) {
    assertTrue(
      store.writeSecret(
        (now - ageMs).toString().encodeToByteArray(),
        PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED,
      )
    )
  }

  @Test
  fun activeTrialSendsAndShowsNoExpiredState() {
    val env = env()
    env.seedTrialAnchor(hourMs)
    assertTrue(env.gate.isTrialActive())
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, env.gate.phase())
    assertTrue(env.gate.isMember())
    assertTrue(env.gate.allows(PopopxMembershipAction.SEND_MESSAGE))
    assertFalse(env.gate.paywallRequested.value)
    assertTrue(popopxMembershipAllowsSend(ChatType.Direct, env.gate))
    assertFalse(popopxComposeSendLocked(ChatType.Direct, env.gate.phase(), android = true))
    assertFalse(popopxTrialExpiredHomeBadgeVisible(env.gate.phase(), android = true))
  }

  @Test
  fun expiredTrialBlocksEveryMessagePathAndRaisesThePaywall() {
    val env = env()
    env.seedTrialAnchor(73 * hourMs)
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, env.gate.phase())
    assertFalse(env.gate.isMember())
    // The predicate behind apiSendMessages / forward / edit / share answers the error state ...
    assertFalse(env.gate.allows(PopopxMembershipAction.SEND_MESSAGE))
    // ... and the refusal is visible: the paywall has been requested.
    assertTrue(env.gate.paywallRequested.value)
    assertFalse(popopxMembershipAllowsSend(ChatType.Direct, env.gate))
    assertFalse(popopxMembershipAllowsSend(ChatType.Group, env.gate))
    // The UI layer: composer locked and home badge visible on Android, untouched elsewhere.
    assertTrue(popopxComposeSendLocked(ChatType.Direct, env.gate.phase(), android = true))
    assertTrue(popopxComposeSendLocked(ChatType.Group, env.gate.phase(), android = true))
    assertFalse(popopxComposeSendLocked(ChatType.Direct, env.gate.phase(), android = false))
    assertTrue(popopxTrialExpiredHomeBadgeVisible(env.gate.phase(), android = true))
    assertFalse(popopxTrialExpiredHomeBadgeVisible(env.gate.phase(), android = false))
  }

  @Test
  fun expiredTrialKeepsPrivateNotesWritableAndQuiet() {
    val env = env()
    env.seedTrialAnchor(73 * hourMs)
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, env.gate.phase())
    // Private notes never reach SMP; the guard stays out of that path entirely.
    assertTrue(popopxMembershipAllowsSend(ChatType.Local, env.gate))
    assertFalse(popopxComposeSendLocked(ChatType.Local, env.gate.phase(), android = true))
    // And the local path did not smear the paywall into a read-only flow.
    assertFalse(env.gate.paywallRequested.value)
  }

  @Test
  fun aLiveSubscriptionOutranksTheExpiredTrial() {
    val env = env()
    env.seedTrialAnchor(73 * hourMs)
    assertTrue(
      env.badge.noteSubscriptionEntitlement(
        PopopxNodeBadgePeriod.MONTHLY,
        env.now + 30L * 24 * hourMs,
        receiptDigest = "test-receipt",
      )
    )
    assertEquals(PopopxMembershipPhase.MEMBER, env.gate.phase())
    assertTrue(env.gate.allows(PopopxMembershipAction.SEND_MESSAGE))
    assertFalse(popopxComposeSendLocked(ChatType.Direct, env.gate.phase(), android = true))
    assertFalse(popopxTrialExpiredHomeBadgeVisible(env.gate.phase(), android = true))
  }

  @Test
  fun thePhaseFlipsWhenTheTrialWindowEnds() {
    val env = env()
    env.seedTrialAnchor(hourMs)
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, env.gate.phase())
    env.now += PopopxCommerceLimits.TRIAL_SECONDS * 1_000L
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, env.gate.phase())
    assertFalse(env.gate.allows(PopopxMembershipAction.SEND_MESSAGE))
    assertTrue(popopxComposeSendLocked(ChatType.Direct, env.gate.phase(), android = true))
  }

  @Test
  fun anUnreadableAnchorFailsOpen() {
    val env = env()
    // Present but unparseable: storage hiccups must never lock a user out of chat.
    assertTrue(
      env.store.writeSecret(
        "not-a-number".encodeToByteArray(),
        PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED,
      )
    )
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, env.gate.phase())
    assertTrue(env.gate.allows(PopopxMembershipAction.SEND_MESSAGE))
  }

  @Test
  fun theGateStaysOpenWhereItIsNotEnforced() {
    val env = env()
    env.seedTrialAnchor(73 * hourMs)
    val unenforced = PopopxMembershipGate(env.defaults, env.store, env.badge, { env.now }, enforced = false)
    // Desktop answers the same phase but never blocks a send.
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, unenforced.phase())
    assertTrue(unenforced.allows(PopopxMembershipAction.SEND_MESSAGE))
  }
}
