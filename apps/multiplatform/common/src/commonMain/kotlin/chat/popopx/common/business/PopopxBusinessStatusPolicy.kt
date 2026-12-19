package chat.popopx.common.business

/**
 * The Android counterpart of iOS `PopopxSuiteCardStatusPolicy`. A local status line ("Order confirmed",
 * …) belongs to the card content it was earned on: a refreshed card whose semantic content is unchanged
 * (same merchant, fields and actions — the gateway re-signs with a fresh `card_id`/`issued_at_ms`) keeps
 * the status, while a real content change (e.g. `processing` → `fulfilled`) clears it. While an action
 * is in flight the status is never cleared out from under the user.
 */
internal object PopopxBusinessCardStatusPolicy {
  fun clearsStatusOnRemoteCardChange(
    previous: PopopxBusinessCard?,
    updated: PopopxBusinessCard,
    busy: Boolean,
  ): Boolean {
    if (busy || previous == null) return false
    return !sameContent(previous, updated)
  }

  private fun sameContent(a: PopopxBusinessCard, b: PopopxBusinessCard): Boolean {
    if (a.cardType != b.cardType) return false
    if (a.merchant.serviceId != b.merchant.serviceId) return false
    if (a.merchant.displayName != b.merchant.displayName) return false
    if (a.merchant.fingerprint != b.merchant.fingerprint) return false
    if (!PopopxBusinessJson.canonicalBytes(a.fields).contentEquals(PopopxBusinessJson.canonicalBytes(b.fields))) {
      return false
    }
    if (a.actions.size != b.actions.size) return false
    return a.actions.zip(b.actions).all { (left, right) ->
      left.actionId == right.actionId &&
        left.label == right.label &&
        left.endpoint == right.endpoint &&
        left.requiresConfirmation == right.requiresConfirmation
    }
  }
}
