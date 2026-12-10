package chat.popopx.common.platform

import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.DatabaseUtils
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.withLongRunningApi
import chat.popopx.res.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime self-heal for `ErrorNotADatabase` surfacing AFTER the stores were opened.
 *
 * The open-time heal in [openDatabases] cannot see a pair that becomes unreadable while a
 * controller is live: the failed `sqlite3_step` travels up as a raw store error and the UI
 * pops up its text verbatim. This object turns that popup into one recovery attempt per
 * process: the live controller is closed first (an open store keeps serving from the unlinked
 * file), the unreadable files are renamed aside (`.corrupt.bak`, never deleted), and the
 * normal init pipeline rebuilds the pair — minting a fresh key when the stored one is gone,
 * exactly like a failed open.
 *
 * A second failure in the same process shows the raw error instead of looping; a failed heal
 * also ends in the raw error, never in silence.
 */
object PopopxDatabaseSelfHeal {
  private const val TAG = "PopopxDatabaseSelfHeal"

  // One recovery attempt per process; after that the raw error must stay visible.
  private val attempted = AtomicBoolean(false)
  private val recovering = AtomicBoolean(false)

  internal fun isNotADatabaseFailure(text: String?): Boolean =
    text != null && (text.contains("ErrorNotADatabase") || text.contains("file is not a database"))

  internal fun shouldSelfHeal(
    text: String?,
    isDesktop: Boolean,
    databaseBackend: String,
    storeDBPassphrase: Boolean,
  ): Boolean = isNotADatabaseFailure(text) && isDesktop && databaseBackend != "postgres" && storeDBPassphrase

  /**
   * True when the error was consumed by the self-heal — the caller must not show the raw dialog.
   * Called from the single dialog funnel ([AlertManager.showAlertMsg]) so every call site that
   * ever surfaced this error is covered.
   */
  fun intercept(title: String?, text: String?): Boolean {
    val haystack = "${title ?: ""}\n${text ?: ""}"
    if (!shouldSelfHeal(haystack, appPlatform.isDesktop, databaseBackend, appPrefs.storeDBPassphrase.get())) return false
    if (recovering.get()) return true
    if (!attempted.compareAndSet(false, true)) return false
    Log.w(TAG, "ErrorNotADatabase surfaced after open; attempting one runtime self-heal")
    withLongRunningApi {
      recovering.set(true)
      var failure: Throwable? = null
      try {
        closeLiveStoreBeforeDeletion()
        ChatController.setChatCtrl(null)
        val moved = DatabaseUtils.backupUnreadableDatabases(dataDir.absolutePath)
        Log.w(TAG, "Moved ${moved.size} unreadable database file(s) aside; rebuilding")
        initChatController()
        // A heal that did not leave a usable controller is a failure, not a rebuild: the notice
        // below must not claim success when the store still cannot be opened.
        if (!ChatController.hasChatCtrl()) {
          failure = IllegalStateException("Chat controller is unavailable after the rebuild")
        }
      } catch (e: Throwable) {
        failure = e
        Log.e(TAG, "Runtime self-heal failed: " + e.stackTraceToString())
      } finally {
        recovering.set(false)
      }
      withContext(Dispatchers.Main) {
        val error = failure
        if (error == null) {
          AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.database_error),
            text = generalGetString(MR.strings.database_rebuilt_after_error),
          )
        } else {
          AlertManager.shared.showAlertMsg(generalGetString(MR.strings.database_error), error.stackTraceToString())
        }
      }
    }
    return true
  }
}
