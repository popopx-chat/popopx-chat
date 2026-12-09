package chat.popopx.desktop.pairing

import chat.popopx.common.views.onboarding.OnboardingStage

/**
 * The launch-time decision of the scan gate.
 *
 * The scan gate is mandatory: a completed onboarding without a link record re-enters it, and a
 * record only counts once the phone's "Use from desktop" session confirmed it. A record that was
 * written by the initial scan but never confirmed (the app quit between phase one and phase two)
 * must send the user back to the gate to scan the authorization QR again.
 */
internal object DesktopGatePolicy {
  fun mustRegate(stage: OnboardingStage, record: DesktopLinkRecord?, mockEnabled: Boolean): Boolean {
    if (stage != OnboardingStage.OnboardingComplete) return false
    if (mockEnabled) return false
    if (record == null) return true
    return !record.simulated && !record.sessionConfirmed
  }
}
