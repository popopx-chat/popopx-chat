package chat.popopx.common.localai

import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.platform.appPlatform

/**
 * What a tap on the models list's Download button does for the current membership [phase].
 *
 * A member (an active subscription, a lit badge — so any remaining paid or redeemed days) and a
 * running trial download directly: the 2026-12-08 iOS defect was this button greyed by a
 * subscription-only condition while the user still held trial time or remaining days. This
 * predicate cannot reproduce that, because it asks the same [PopopxMembershipPhase] the send gate
 * uses. An expired membership keeps the button tappable and routes the tap to the explicit expiry
 * prompt with its one-tap activate/renew jump — never a silent grey-out. Desktop answers [START]
 * everywhere (mirrors `popopxComposeSendLocked`), so desktop baselines never see a gate.
 */
enum class PopopxLocalAIDownloadGate { START, ASK_TO_RENEW }

fun popopxLocalAiDownloadGate(
  phase: PopopxMembershipPhase,
  android: Boolean = appPlatform.isAndroid,
): PopopxLocalAIDownloadGate =
  if (android && phase.isExpired) PopopxLocalAIDownloadGate.ASK_TO_RENEW else PopopxLocalAIDownloadGate.START
