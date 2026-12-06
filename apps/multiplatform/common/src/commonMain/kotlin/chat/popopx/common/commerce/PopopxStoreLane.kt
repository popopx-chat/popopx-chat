package chat.popopx.common.commerce

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The paywall's live store admission for one sheet session. iOS can answer `canPurchase` from a
 * synchronous capability flag; Android's store sits behind Play Billing, whose true state is only
 * known after a connection handshake — a device can keep the `com.android.vending` package (Huawei
 * ROM residue) while `BillingClient` answers `BILLING_UNAVAILABLE`. So the lane starts from the
 * package probe, is tightened by the real handshake, and an unavailable purchase verdict demotes it
 * to the external checkout/voucher lane for the rest of the session — no dead "store unavailable"
 * CTA is ever left on the page.
 */
class PopopxStoreAdmission(
  private val channel: PopopxBillingChannel,
  packagePresent: Boolean,
) {
  var storeReady by mutableStateOf(channel == PopopxBillingChannel.GOOGLE_PLAY && packagePresent)
    private set

  private var demoted = false

  val externalLane: Boolean get() = !storeReady

  /** The async handshake's verdict: only the Play channel can ever be ready, and a demotion is final. */
  fun applyProbe(ready: Boolean) {
    if (demoted) return
    storeReady = channel == PopopxBillingChannel.GOOGLE_PLAY && ready
  }

  /** A settled purchase verdict: an unavailable store moves the session to the external lane for good. */
  fun applyOutcome(outcome: PopopxBillingResult) {
    if (outcome == PopopxBillingResult.StoreUnavailable) {
      demoted = true
      storeReady = false
    }
  }
}
