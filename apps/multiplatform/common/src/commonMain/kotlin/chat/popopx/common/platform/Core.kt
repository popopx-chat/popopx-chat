package chat.popopx.common.platform

import chat.popopx.common.model.*
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.model.ChatModel.controller
import chat.popopx.common.model.ChatModel.currentUser
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.helpers.DatabaseUtils.ksDatabasePassword
import chat.popopx.common.views.helpers.DatabaseUtils.randomDatabasePassword
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.res.*
import kotlinx.coroutines.*
import java.io.File
import java.nio.ByteBuffer

// ghc's rts
// Spec: spec/architecture.md#initHS
external fun initHS()
// android-support
external fun pipeStdOutToSocket(socketName: String) : Int

// POPOPX API
typealias ChatCtrl = Long
// Spec: spec/architecture.md#chatMigrateInit
external fun chatMigrateInit(dbPath: String, dbKey: String, confirm: String): Array<Any>
external fun chatCloseStore(ctrl: ChatCtrl): String
external fun chatSendCmdRetry(ctrl: ChatCtrl, msg: String, retryNum: Int): String
external fun chatSendRemoteCmdRetry(ctrl: ChatCtrl, rhId: Int, msg: String, retryNum: Int): String
external fun chatRecvMsg(ctrl: ChatCtrl): String
external fun chatRecvMsgWait(ctrl: ChatCtrl, timeout: Int): String
external fun chatParseMarkdown(str: String): String
external fun chatParseServer(str: String): String
// {"smp":[...],"xftp":[...]} decoded by the Haskell core through the native tables; empty
// lists mean the anti-debug guard refused the process or the native image was unreachable.
external fun chatPresetNodes(): String
external fun chatParseUri(str: String, safe: Int): String
external fun chatPasswordHash(pwd: String, salt: String): String
external fun chatValidName(name: String): String
external fun chatParseBadgeCode(code: String): String
external fun chatJsonLength(str: String): Int
external fun chatWriteFile(ctrl: ChatCtrl, path: String, buffer: ByteBuffer): String
external fun chatReadFile(path: String, key: String, nonce: String): Array<Any>
external fun chatEncryptFile(ctrl: ChatCtrl, fromPath: String, toPath: String): String
external fun chatDecryptFile(fromPath: String, key: String, nonce: String, toPath: String): String
external fun chatResizeImageUri(buffer: ByteBuffer, maxSize: Int): String
external fun chatResizeImage(buffer: ByteBuffer, maxSize: Int, png: Int): String
external fun chatResizeImageFileUri(path: String, maxSize: Int): String
external fun chatResizeImageFile(path: String, maxSize: Int, png: Int): String
external fun chatResizeImageFdUri(fd: Int, maxSize: Int): String
external fun chatResizeImageFd(fd: Int, maxSize: Int, png: Int): String

// the code in core's canonical form (prefix and 20 characters, no separators), or null when core rejects it.
// The check character is verified by core via FFI, not re-implemented here, so the two cannot disagree.
fun parseBadgeCode(s: String): String? {
  val canonical = chatParseBadgeCode(s)
  return if (canonical.isEmpty()) null else canonical
}

fun ByteArray.toDirectBuffer(): ByteBuffer {
  val buffer = ByteBuffer.allocateDirect(size)
  buffer.put(this)
  buffer.rewind()
  return buffer
}

val chatModel: ChatModel
  get() = chatController.chatModel

val appPreferences: AppPreferences
  get() = chatController.appPrefs

val chatController: ChatController = ChatController

// Spec: spec/architecture.md#initChatControllerOnStart
fun initChatControllerOnStart() {
  withLongRunningApi {
    if (appPreferences.chatStopped.get() && appPreferences.storeDBPassphrase.get() && ksDatabasePassword.get() != null) {
      initChatController(startChat = ::showStartChatAfterRestartAlert)
    } else {
      initChatController()
    }
  }
}

/** One open of the database pair, as [openDatabases] reports it. */
internal data class DatabaseOpen(
  val result: DBMigrationResult,
  val ctrl: ChatCtrl?,
  /** The key the pair was actually opened with — after a heal this is the freshly generated one. */
  val key: String,
  /** The pair on disk is plaintext and must be exported under [key] before the app may use it. */
  val migratePlaintext: Boolean = false,
)

private fun decodeMigrationResult(migrated: Array<Any>): DBMigrationResult = runCatching {
  json.decodeFromString<DBMigrationResult>(migrated[0] as String)
}.getOrElse { DBMigrationResult.Unknown(migrated[0] as String) }

/**
 * The common low-level open wrapper every app-managed database path goes through.
 *
 * `chat.db` and `agent.db` are opened by ONE `chatMigrateInit(prefix, key)` call, so the pair can
 * never end up on two different keys — the key strategy is shared by construction, not by
 * convention.
 *
 * `ErrorNotADatabase` self-heal (desktop, app-managed key only): the stored master key no longer
 * opens the files — a lost Keychain entry after "Unlink and lock", a key generated for another
 * file, or a leftover plain database. No UI can recover that key, so the unreadable set is renamed
 * aside (`.corrupt.bak`, never deleted), a fresh random key is generated and stored, and the open
 * is retried once. A caller-supplied [useKey] is never grounds to rename files: that passphrase may
 * simply be wrong, and wiping a database the user still holds the key for would destroy it — the
 * error returns untouched for the passphrase UI to ask again.
 *
 * Zero-byte self-heal: SQLite reads an empty file as a brand-new database, so a chat/agent file
 * truncated to 0 bytes would open silently as an empty store next to its intact pair. The same
 * gate above applies before the first open — any existing zero-byte main database file renames the
 * pair aside and rebuilds on a fresh key, exactly like NOTADB.
 */
private fun openDatabases(useKey: String?, confirm: MigrationConfirmation): DatabaseOpen {
  val appManaged = useKey == null && appPlatform.isDesktop && databaseBackend != "postgres"
  var key: String
  var migratePlaintext = false
  if (appManaged) {
    // Fail-closed key preparation: an encrypted pair without a readable Keychain key refuses to open
    // (never `""`), a plaintext pair opens with `""` only to be exported under a real key right after,
    // and a fresh pair is created under a minted, read-back-verified key.
    when (val readiness = DatabaseUtils.prepareDesktopDatabaseKey()) {
      is DesktopDatabaseKeyReadiness.MissingKey -> {
        Log.e(TAG, "Database pair is encrypted but the keychain key is unavailable; refusing to open")
        return DatabaseOpen(DBMigrationResult.ErrorKeychain, null, "")
      }
      is DesktopDatabaseKeyReadiness.Ready -> {
        key = readiness.key
        migratePlaintext = readiness.migratePlaintext
      }
    }
  } else {
    key = useKey ?: DatabaseUtils.useDatabaseKey()
  }
  fun attempt(): Array<Any> = if (databaseBackend == "postgres") {
    chatMigrateInit("popopx_v1", "postgresql://popopx@/popopx_v1", confirm.value)
  } else {
    chatMigrateInit(dbAbsolutePrefixPath, if (migratePlaintext) "" else key, confirm.value)
  }
  if (appManaged) {
    val truncated = DatabaseUtils.truncatedDatabaseFiles(dataDir.absolutePath)
    if (truncated.isNotEmpty()) {
      val moved = DatabaseUtils.backupUnreadableDatabases(dataDir.absolutePath)
      Log.w(TAG, "Truncated database file(s) ${truncated.joinToString { it.name }}: moved ${moved.size} file(s) aside, re-opening with a fresh key")
      // The prepared key still applies: it was read back from the keychain (or freshly minted and
      // stored) before the truncated files were moved, and the retry creates a new encrypted pair.
      migratePlaintext = false
    }
  }
  var migrated = attempt()
  var result = decodeMigrationResult(migrated)
  if (result is DBMigrationResult.ErrorNotADatabase && appManaged) {
    val moved = DatabaseUtils.backupUnreadableDatabases(dataDir.absolutePath)
    Log.w(TAG, "ErrorNotADatabase: moved ${moved.size} unreadable database file(s) aside, re-opening with a fresh key")
    // The files just moved away and the pair is recreated under the prepared key; there is no
    // plaintext left to export.
    migratePlaintext = false
    migrated = attempt()
    result = decodeMigrationResult(migrated)
  }
  val ctrl = if (result is DBMigrationResult.OK) migrated[1] as Long else null
  return DatabaseOpen(result, ctrl, key, migratePlaintext)
}

/**
 * Export a legacy plaintext pair into SQLCipher under [key] (`sqlcipher_export` on the core side:
 * backup, export to `.exported`, reopen-test with the key, then rename over the original). The core
 * cannot tell an inert `PRAGMA key` from a working one when it verifies the exported file, so the
 * result is re-proven here by the file header; only an encrypted pair returns true.
 */
private suspend fun encryptLegacyPlaintextDatabases(key: String): Boolean {
  val error = runCatching { chatController.apiStorageEncryption(currentKey = "", newKey = key) }
    .getOrElse { e -> Log.e(TAG, "Plaintext database export failed: ${e.message}"); return false }
  val stillPlaintext = DatabaseUtils.plaintextMainDatabaseFiles(dataDir.absolutePath)
  if (error != null || stillPlaintext.isNotEmpty()) {
    Log.e(TAG, "Plaintext database still plaintext after export (${error ?: stillPlaintext.joinToString { it.name }}); refusing to continue")
    return false
  }
  Log.i(TAG, "Plaintext database migrated to SQLCipher under the keychain key")
  return true
}

// Spec: spec/architecture.md#initChatController
suspend fun initChatController(useKey: String? = null, confirmMigrations: MigrationConfirmation? = null, startChat: () -> CompletableDeferred<Boolean> = { CompletableDeferred(true) }) {
  Log.d(TAG, "initChatController")
  try {
    if (chatModel.ctrlInitInProgress.value) return
    chatModel.ctrlInitInProgress.value = true
    if (!appPrefs.storeDBPassphrase.get() && !appPrefs.initialRandomDBPassphrase.get()) {
      ksDatabasePassword.remove()
    }
    val confirm = confirmMigrations ?: if (appPreferences.developerTools.get() && appPreferences.confirmDBUpgrades.get()) MigrationConfirmation.Error else MigrationConfirmation.YesUp
    var open = openDatabases(useKey, MigrationConfirmation.Error)
    val rerunMigration = open.result is DBMigrationResult.ErrorMigration && when ((open.result as DBMigrationResult.ErrorMigration).migrationError) {
      // we don't allow to run down migrations without confirmation in UI, so currently it won't be YesUpDown
      is MigrationError.Upgrade -> confirm == MigrationConfirmation.YesUp || confirm == MigrationConfirmation.YesUpDown
      is MigrationError.Downgrade ->  confirm == MigrationConfirmation.YesUpDown
      is MigrationError.Error -> false
    }
    if (rerunMigration) {
      chatModel.dbMigrationInProgress.value = true
      open = openDatabases(useKey, confirm)
    }
    chatController.setChatCtrl(open.ctrl)
    chatModel.chatDbEncrypted.value = open.key != ""
    chatModel.chatDbStatus.value = open.result
    // Fail-closed encryption gate. The UI promises the database is held in the keychain, so a pair
    // that is readable in plaintext must never reach the chat screens: a legacy plaintext pair is
    // exported under the keychain key right here, and either path verifies the file header afterwards
    // (a SQLCipher build without a crypto provider accepts `PRAGMA key` and still writes plaintext).
    if (open.result is DBMigrationResult.OK && open.key != "" && appPlatform.isDesktop && databaseBackend != "postgres" && useKey == null) {
      val encrypted = if (open.migratePlaintext) encryptLegacyPlaintextDatabases(open.key)
      else DatabaseUtils.plaintextMainDatabaseFiles(dataDir.absolutePath).also {
        if (it.isNotEmpty()) Log.e(TAG, "Opened under a key but ${it.joinToString { f -> f.name }} is still plaintext")
      }.isEmpty()
      if (!encrypted) {
        chatModel.chatDbEncrypted.value = false
        chatModel.chatDbStatus.value = DBMigrationResult.ErrorEncryption
        Log.e(TAG, "Refusing to run on a plaintext database while a keychain key is configured")
        return
      }
    }
    if (open.result != DBMigrationResult.OK) {
      Log.d(TAG, "Unable to migrate successfully: ${open.result}")
      if (!appPrefs.newDatabaseInitialized.get() && DatabaseUtils.hasOnlyOneDatabase(dataDir.absolutePath)) {
        if (chatModel.incompleteInitializedDbRemoved.value) {
          Log.d(TAG, "Incomplete initialized databases were removed but after repeated migration only one database exists again, not trying to remove again")
        } else {
          val dbPath = dbAbsolutePrefixPath
          File(dbPath + "_chat.db").delete()
          File(dbPath + "_agent.db").delete()
          chatModel.incompleteInitializedDbRemoved.value = true
          Log.d(TAG, "Incomplete initialized databases were removed for the first time, repeating migration")
          chatModel.ctrlInitInProgress.value = false
          initChatController(useKey = useKey, confirmMigrations = confirmMigrations, startChat = startChat)
        }
      }
      return
    }
    appPrefs.newDatabaseInitialized.set(true)
    chatModel.incompleteInitializedDbRemoved.value = false
    platform.androidRestartNetworkObserver()
    val ctrl = open.ctrl!!
    controller.apiSetAppFilePaths(
      appFilesDir.absolutePath,
      coreTmpDir.absolutePath,
      wallpapersDir.parentFile.absolutePath,
      remoteHostsDir.absolutePath,
      ctrl
    )
    controller.apiSetEncryptLocalFiles(controller.appPrefs.privacyEncryptLocalFiles.get())
    // If we migrated successfully means previous re-encryption process on database level finished successfully too
    if (appPreferences.encryptionStartedAt.get() != null) appPreferences.encryptionStartedAt.set(null)
    val user = chatController.apiGetActiveUser(null)
    chatModel.currentUser.value = user
    chatModel.conditions.value = chatController.getServerOperators(null) ?: ServerOperatorConditionsDetail.empty
    if (appPrefs.shouldImportAppSettings.get()) {
      try {
        val appSettings = controller.apiGetAppSettings(AppSettings.current.prepareForExport())
        appSettings.importIntoApp()
        appPrefs.shouldImportAppSettings.set(false)
      } catch (e: Exception) {
        Log.e(TAG, "Error while importing app settings: " + e.stackTraceToString())
      }
    }
    if (user == null) {
      chatModel.controller.appPrefs.privacyDeliveryReceiptsSet.set(true)
      chatModel.currentUser.value = null
      chatModel.users.clear()
      if (appPlatform.isDesktop) {
        /**
         * Setting it here to null because otherwise the screen will flash in [MainScreen] after the first start
         * because of default value of [OnboardingStage.OnboardingComplete]
         * */
        chatModel.localUserCreated.value = null
        if (chatController.listRemoteHosts()?.isEmpty() == true) {
          chatController.appPrefs.onboardingStage.set(OnboardingStage.Step1_POPOPXInfo)
        }
        chatController.startChatWithoutUser()
      } else {
        chatController.appPrefs.onboardingStage.set(OnboardingStage.Step1_POPOPXInfo)
      }
    } else if (appPlatform.isDesktop && appPreferences.onboardingStage.get() == OnboardingStage.LinkAMobile) {
      // A desktop waiting at the scan-authorization gate does not run the messaging session: sign-out
      // keeps the local profile but stops chat, and the next authorization restarts it through
      // DesktopLinkSync.completeLinkSilently. Skipping the startChat() deferred also skips the
      // "start chat?" restart alert for a Mac that was signed out on purpose.
      chatController.getUserChatData(null)
      chatModel.localUserCreated.value = currentUser.value != null
      chatModel.chatRunning.value = false
    } else if (startChat().await()) {
      val savedOnboardingStage = appPreferences.onboardingStage.get()
      // Advance the wizard only; never write a stage back from a stale snapshot. The launch gate
      // (DesktopGatePolicy) may have moved the stage to LinkAMobile while startChat() ran, and
      // restoring savedOnboardingStage would resurrect OnboardingComplete over the scan gate.
      if (
        listOf(OnboardingStage.Step1_POPOPXInfo, OnboardingStage.Step2_CreateProfile).contains(savedOnboardingStage) &&
        chatModel.users.size == 1 &&
        appPreferences.onboardingStage.get() == savedOnboardingStage
      ) {
        appPreferences.onboardingStage.set(OnboardingStage.Step4_NetworkCommitments)
      }
      chatController.startChat(user)
      platform.androidChatInitializedAndStarted()
    } else {
      chatController.getUserChatData(null)
      chatModel.localUserCreated.value = currentUser.value != null
      chatModel.chatRunning.value = false
    }
  } finally {
    chatModel.ctrlInitInProgress.value = false
    chatModel.dbMigrationInProgress.value = false
  }
}

// Spec: spec/architecture.md#chatInitTemporaryDatabase
fun chatInitTemporaryDatabase(dbPath: String, key: String? = null, confirmation: MigrationConfirmation = MigrationConfirmation.Error): Pair<DBMigrationResult, ChatCtrl?> {
  val dbKey = key ?: randomDatabasePassword()
  Log.d(TAG, "chatInitTemporaryDatabase path: $dbPath")
  val migrated = chatMigrateInit(dbPath, dbKey, confirmation.value)
  val res = runCatching {
    json.decodeFromString<DBMigrationResult>(migrated[0] as String)
  }.getOrElse { DBMigrationResult.Unknown(migrated[0] as String) }

  return res to migrated[1] as ChatCtrl
}

/**
 * Every deleter must close the live store BEFORE unlinking its files. An open SQLite connection
 * keeps serving from the unlinked inode, so a delete-without-close leaves a "ghost" store whose
 * next step can fail with `ErrorNotADatabase` (field incident 2026-12-10, Round D). Kept as a
 * free function with injectable collaborators so the ordering is unit-testable without FFI.
 *
 * Best effort by design: several callers already closed the store (a stale handle makes
 * [close] return an error string, which is ignored), and a close failure must never abort the
 * deletion the caller asked for.
 */
internal fun closeLiveStoreBeforeDeletion(
  getCtrl: () -> ChatCtrl? = ChatController::getChatCtrl,
  close: (ChatCtrl) -> Unit = { chatCloseStore(it) },
) {
  val ctrl = getCtrl() ?: return
  if (ctrl == -1L) return
  runCatching { close(ctrl) }.onFailure { Log.w(TAG, "chatCloseStore before deletion failed: ${it.message}") }
}

// Spec: spec/architecture.md#chatInitControllerRemovingDatabases
fun chatInitControllerRemovingDatabases() {
  val dbPath = dbAbsolutePrefixPath
  closeLiveStoreBeforeDeletion()
  // Remove previous databases, otherwise, can be .errorNotADatabase with null controller
  File(dbPath + "_chat.db").delete()
  File(dbPath + "_agent.db").delete()

  val dbKey = randomDatabasePassword()
  Log.d(TAG, "chatInitControllerRemovingDatabases path: $dbPath")
  val migrated = chatMigrateInit(dbPath, dbKey, MigrationConfirmation.Error.value)
  val res = runCatching {
    json.decodeFromString<DBMigrationResult>(migrated[0] as String)
  }.getOrElse { DBMigrationResult.Unknown(migrated[0] as String) }

  val ctrl = migrated[1] as Long
  chatController.setChatCtrl(ctrl)
  // We need only controller, not databases
  File(dbPath + "_chat.db").delete()
  File(dbPath + "_agent.db").delete()
}

fun showStartChatAfterRestartAlert(): CompletableDeferred<Boolean> {
  val deferred = CompletableDeferred<Boolean>()
  AlertManager.shared.showAlertDialog(
    title = generalGetString(MR.strings.start_chat_question),
    text = generalGetString(MR.strings.chat_is_stopped_you_should_transfer_database),
    onConfirm = { deferred.complete(true) },
    onDismiss = { deferred.complete(false) },
    onDismissRequest = { deferred.complete(false) }
  )
  return deferred
}
