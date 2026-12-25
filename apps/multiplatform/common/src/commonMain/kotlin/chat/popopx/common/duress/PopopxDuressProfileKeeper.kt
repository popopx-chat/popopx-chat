package chat.popopx.common.duress

import chat.popopx.common.antitheft.PopopxAntiTheftState
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshWipe
import chat.popopx.common.model.ChatController
import chat.popopx.common.platform.tmpDir

/**
 * The executor of [chat.popopx.common.antitheft.PopopxDuressRetentionStrategy.RetainExistingProfile].
 *
 * A port of `PopopxDuressProfileKeeper.retain` (`PopopxDuressAuthManager.swift:1000-1057`). This is the one
 * self-destruct path that **does not delete the database** — it keeps one chosen identity and physically removes
 * every other one — and each step below carries the reason it is ordered where it is:
 *
 * 1. The list is read from the controller, never from `ChatModel.users`: the model copy dates from launch, and
 *    here "one identity too few deleted" and "one identity too many deleted" are both incidents.
 * 2. The identity to keep is made active **before** the others are deleted. The reverse order ends with the
 *    underlying layer refusing to delete the active user, having already deleted all the others.
 * 3. A hidden identity can only be switched to with its view passphrase (`NewChatView.swift:464` on iOS); the
 *    owner's app passcode is tried once as that fallback. It is not guaranteed to equal the entry code — that is
 *    the honest boundary iOS states on its own keeper, and a failure here degrades to the full rebuild, which is
 *    the more thorough direction.
 * 4. Deleting the remaining identities does **not abort on a per-user failure**: aborting downgrades to a full
 *    rebuild that wipes the very identity the owner named to keep, which betrays the choice more than leaving one
 *    secondary identity behind.
 * 5. The mesh half: iOS runs `PopopxMeshIdentityWiper.wipe()` = the panic wipe with `termination: nil` and
 *    `includeApplicationDatabase: false`. Android has no termination on this path and the panic host stops the
 *    chat session (which the retain path must not do, it has just switched users), so the same effect set is
 *    reached through [PopopxMeshWipe] directly, plus the sandbox overwrite that the panic wipe's step 4 does.
 *    Reasons are logged, never thrown — the panic wipe never throws either.
 * 6. `PopopxAntiTheftSwitches.eraseAllTraces()` becomes [PopopxAntiTheftState.eraseAllTraces], which flips both
 *    guards off **first** and then removes the eleven keys (the order is load-bearing, see its KDoc).
 *
 * The return value is the failure stage or null for success; the caller logs the stage and degrades, it never
 * shows it — the overlay must learn nothing from this path.
 */
object PopopxDuressProfileKeeper {
  suspend fun retain(
    profileId: Long,
    /** Read fresh from the keystore by the caller; only ever used as the `viewPwd` fallback. */
    appPasscode: String?,
    log: (String) -> Unit = { },
  ): String? {
    val users = try {
      ChatController.listUsers(null)
    } catch (e: Exception) {
      log("duress retain: listUsers failed ${e.message ?: e.javaClass.simpleName}")
      return "listUsers"
    }
    if (users.none { it.user.userId == profileId }) {
      // The target is already gone: the caller safely degrades to the simulated-smokescreen rebuild.
      return "profileMissing"
    }
    try {
      ChatController.changeActiveUser_(null, profileId, null)
    } catch (e: Exception) {
      if (appPasscode.isNullOrEmpty()) {
        log("duress retain: setActiveUser failed, no viewPwd to retry with")
        return "setActiveUser"
      }
      try {
        ChatController.changeActiveUser_(null, profileId, appPasscode)
      } catch (e2: Exception) {
        log("duress retain: setActiveUser failed with viewPwd too")
        return "setActiveUserRetry"
      }
    }
    for (user in users) {
      if (user.user.userId == profileId) continue
      try {
        // `delSMPQueues: true` also deletes the server-side queues: deleting only locally leaves "this identity
        // existed" on the relay, which is not what "keep the chosen nickname" means to narrow.
        ChatController.apiDeleteUser(user.user, true, appPasscode)
      } catch (e: Exception) {
        log("duress retain: cannot delete user ${user.user.userId}")
      }
    }
    wipeMeshIdentity(log)
    PopopxAntiTheftState.eraseAllTraces()
    return null
  }

  private suspend fun wipeMeshIdentity(log: (String) -> Unit) {
    val engine = PopopxMeshEngine.current
    val reasons = mutableListOf<String>()
    reasons += PopopxMeshWipe.stopRadio(engine)
    reasons += PopopxMeshWipe.burnKeys(engine)
    reasons += PopopxMeshWipe.eraseMappings()
    try {
      PopopxSecureDeleter().eraseDirectory(PopopxMeshWipe.sandboxDirectory(tmpDir))
    } catch (e: PopopxSecureDeleter.Failure) {
      reasons.add("mesh sandbox: ${e.underlying}")
    }
    for (reason in reasons) log("duress retain: $reason")
  }
}
