package chat.popopx.desktop.pairing

import chat.popopx.common.views.onboarding.OnboardingStage

/**
 * The launch-time decision of the scan gate.
 *
 * The scan gate is mandatory, and no real link survives a relaunch as a live session: step one
 * (the device binding) is durable — the record keeps the Mac recognized, and its Ed25519 key is
 * never dropped here — but the phone's "Use from desktop" session is per-process. Every cold
 * start re-gates a real record, which the launch code resolves by re-locking the session (the
 * gate then parks at step two and its blocking per-account QR), or re-enters step one when no
 * record exists at all. Only the Mock self-test and simulated records skip the gate.
 */
internal object DesktopGatePolicy {
  fun mustRegate(stage: OnboardingStage, record: DesktopLinkRecord?, mockEnabled: Boolean): Boolean {
    if (stage != OnboardingStage.OnboardingComplete) return false
    if (mockEnabled) return false
    return record == null || !record.simulated
  }
}
