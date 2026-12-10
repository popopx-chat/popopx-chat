package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.model.User

/**
 * The three-step gate machine: scan (device binding only) → pick an account → scan that account's
 * "Use from desktop" code → workbench.
 *
 * The step is derived from durable state, not from an event counter: the link record decides
 * whether step one still applies, and [selectedUser] decides between the selector and the
 * per-account QR. A process restart drops the selection (and the launch policy regates an
 * unconfirmed link), so nothing can fast-forward across a relaunch.
 */
object PopopxDesktopGateFlow {
  enum class Step { Scan, ChooseUser, Connect }

  /** The account picked in step two; step three shows this user's devices QR. */
  var selectedUser by mutableStateOf<User?>(null)
    private set

  fun select(user: User) {
    selectedUser = user
  }

  /**
   * Applies the outcome of a row activation (an existing account or a freshly created one): a user
   * arms step three, null means the attempt failed and the picker must stay retryable where it is.
   */
  fun applyPick(user: User?): Boolean {
    if (user == null) return false
    select(user)
    return true
  }

  fun backToUsers() {
    selectedUser = null
  }

  fun reset() {
    selectedUser = null
  }

  fun step(record: DesktopLinkRecord?): Step = when {
    record == null || record.simulated || record.sessionConfirmed -> Step.Scan
    selectedUser == null -> Step.ChooseUser
    else -> Step.Connect
  }
}
