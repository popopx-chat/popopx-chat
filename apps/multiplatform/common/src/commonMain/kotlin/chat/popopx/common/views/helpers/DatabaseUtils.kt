package chat.popopx.common.views.helpers

import chat.popopx.common.model.*
import chat.popopx.common.platform.*
import chat.popopx.res.*
import kotlinx.serialization.*
import java.io.File
import java.security.SecureRandom

object DatabaseUtils {
  private val appPreferences: AppPreferences = ChatController.appPrefs

  private const val DATABASE_PASSWORD_ALIAS: String = "databasePassword"
  private const val APP_PASSWORD_ALIAS: String = "appPassword"
  private const val SELF_DESTRUCT_PASSWORD_ALIAS: String = "selfDestructPassword"

  val ksDatabasePassword = KeyStoreItem(DATABASE_PASSWORD_ALIAS, appPreferences.encryptedDBPassphrase, appPreferences.initializationVectorDBPassphrase)
  val ksAppPassword = KeyStoreItem(APP_PASSWORD_ALIAS, appPreferences.encryptedAppPassphrase, appPreferences.initializationVectorAppPassphrase)
  val ksSelfDestructPassword = KeyStoreItem(SELF_DESTRUCT_PASSWORD_ALIAS, appPreferences.encryptedSelfDestructPassphrase, appPreferences.initializationVectorSelfDestructPassphrase)

  class KeyStoreItem(private val alias: String, val passphrase: SharedPreference<String?>, val initVector: SharedPreference<String?>) {
    fun get(): String? {
      return cryptor.decryptData(
        passphrase.get()?.toByteArrayFromBase64ForPassphrase() ?: return null,
        initVector.get()?.toByteArrayFromBase64ForPassphrase() ?: return null,
        alias,
      )
    }

    fun set(key: String) {
      val data = cryptor.encryptText(key, alias)
      passphrase.set(data.first.toBase64StringForPassphrase())
      initVector.set(data.second.toBase64StringForPassphrase())
    }

    fun remove() {
      cryptor.deleteKey(alias)
      passphrase.set(null)
      initVector.set(null)
    }

    fun storage(): String? = cryptor.keyStorage(alias)
  }

  fun hasAtLeastOneDatabase(rootDir: String): Boolean =
    File(rootDir + File.separator + chatDatabaseFileName).exists() || File(rootDir + File.separator + agentDatabaseFileName).exists()

  fun hasOnlyOneDatabase(rootDir: String): Boolean =
    File(rootDir + File.separator + chatDatabaseFileName).exists() != File(rootDir + File.separator + agentDatabaseFileName).exists()

  fun useDatabaseKey(): String {
    Log.d(TAG, "useDatabaseKey ${appPreferences.storeDBPassphrase.get()}")
    var dbKey = ""
    val useKeychain = appPreferences.storeDBPassphrase.get()
    if (useKeychain) {
      if (!hasAtLeastOneDatabase(dataDir.absolutePath)) {
        dbKey = randomDatabasePassword()
        ksDatabasePassword.set(dbKey)
        appPreferences.initialRandomDBPassphrase.set(true)
      } else {
        dbKey = ksDatabasePassword.get() ?: ""
      }
    } else if (appPlatform.isDesktop && !hasAtLeastOneDatabase(dataDir.absolutePath)) {
      // In case of database was deleted by hand
      dbKey = randomDatabasePassword()
      ksDatabasePassword.set(dbKey)
      appPreferences.initialRandomDBPassphrase.set(true)
      appPreferences.storeDBPassphrase.set(true)
    }
    return dbKey
  }

  fun randomDatabasePassword(): String {
    val s = ByteArray(32)
    SecureRandom().nextBytes(s)
    return s.toBase64StringForPassphrase().replace("\n", "")
  }

  // The exact 16-byte header SQLite writes to a plaintext database file. SQLCipher encrypts page 1
  // (including these bytes) with the key-derived pages, so an encrypted file never starts with them.
  private val sqlitePlaintextHeader = byteArrayOf(
    0x53, 0x51, 0x4C, 0x69, 0x74, 0x65, 0x20, 0x66, 0x6F, 0x72, 0x6D, 0x61, 0x74, 0x20, 0x33, 0x00,
  )

  fun isPlaintextSqliteHeader(header: ByteArray): Boolean =
    header.size >= sqlitePlaintextHeader.size && sqlitePlaintextHeader.indices.all { header[it] == sqlitePlaintextHeader[it] }

  /**
   * What a database file's first 16 bytes say about encryption. A file shorter than the header is
   * [DatabaseFileEncryption.Absent]: either it does not exist, or it is a zero-byte leftover — page 1
   * may still be sitting in the `-wal` sidecar, so no byte-level verdict is possible until the next
   * checkpoint. The open wrapper treats Absent as "no evidence", never as "known plaintext".
   */
  fun databaseFileEncryption(file: File): DatabaseFileEncryption {
    if (!file.isFile || file.length() < sqlitePlaintextHeader.size) return DatabaseFileEncryption.Absent
    val header = ByteArray(sqlitePlaintextHeader.size)
    val read = file.inputStream().use { input ->
      var total = 0
      while (total < header.size) {
        val n = input.read(header, total, header.size - total)
        if (n <= 0) break
        total += n
      }
      total
    }
    return if (read < header.size || !isPlaintextSqliteHeader(header)) DatabaseFileEncryption.Encrypted
    else DatabaseFileEncryption.Plaintext
  }

  fun plaintextMainDatabaseFiles(rootDir: String): List<File> =
    listOf(chatDatabaseFileName, agentDatabaseFileName)
      .map { File(rootDir, it) }
      .filter { databaseFileEncryption(it) == DatabaseFileEncryption.Plaintext }

  /**
   * Fail-closed key strategy for the desktop app-managed pair (the "held in the keychain" promise).
   *
   * An encrypted pair without a readable Keychain key is [DesktopDatabaseKeyPlan.MissingKey] — never a
   * silent `""` that would downgrade the store to plaintext, and never the NOTADB self-heal (renaming
   * an encrypted pair aside would destroy data the keychain may still recover). A plaintext pair is
   * opened with the empty key and must be exported under a real key right after the open; a pair that
   * does not exist yet is created with a key. Pure so the whole matrix is unit-testable.
   */
  fun desktopDatabaseKeyPlan(hasEncrypted: Boolean, hasPlaintext: Boolean, hasStoredKey: Boolean): DesktopDatabaseKeyPlan =
    when {
      hasEncrypted -> if (hasStoredKey) DesktopDatabaseKeyPlan.Open(migratePlaintext = false) else DesktopDatabaseKeyPlan.MissingKey
      hasPlaintext -> if (hasStoredKey) DesktopDatabaseKeyPlan.Open(migratePlaintext = true) else DesktopDatabaseKeyPlan.Mint(migratePlaintext = true)
      else -> if (hasStoredKey) DesktopDatabaseKeyPlan.Open(migratePlaintext = false) else DesktopDatabaseKeyPlan.Mint(migratePlaintext = false)
    }

  /** The live form of [desktopDatabaseKeyPlan]: probes the pair on disk and reads the Keychain slot. */
  fun prepareDesktopDatabaseKey(): DesktopDatabaseKeyReadiness {
    val rootDir = dataDir.absolutePath
    val states = listOf(chatDatabaseFileName, agentDatabaseFileName).map { databaseFileEncryption(File(rootDir, it)) }
    val storedKey = runCatching { ksDatabasePassword.get() }.getOrNull()
    val plan = desktopDatabaseKeyPlan(
      hasEncrypted = states.contains(DatabaseFileEncryption.Encrypted),
      hasPlaintext = states.contains(DatabaseFileEncryption.Plaintext),
      hasStoredKey = storedKey != null,
    )
    return when (plan) {
      DesktopDatabaseKeyPlan.MissingKey -> DesktopDatabaseKeyReadiness.MissingKey
      is DesktopDatabaseKeyPlan.Open -> DesktopDatabaseKeyReadiness.Ready(storedKey!!, plan.migratePlaintext)
      is DesktopDatabaseKeyPlan.Mint -> {
        val freshKey = mintDatabaseKey()
        if (freshKey != null) DesktopDatabaseKeyReadiness.Ready(freshKey, plan.migratePlaintext)
        else DesktopDatabaseKeyReadiness.MissingKey
      }
    }
  }

  /**
   * Mint a random master key, store it in the Keychain and prove it reads back before returning it.
   * A key that cannot be read back is as good as lost: opening a fresh pair with it would write a
   * database nothing can ever open again, so the caller must fail closed instead.
   */
  private fun mintDatabaseKey(): String? {
    val dbKey = randomDatabasePassword()
    return try {
      ksDatabasePassword.set(dbKey)
      if (ksDatabasePassword.get() == dbKey) {
        appPreferences.initialRandomDBPassphrase.set(true)
        appPreferences.storeDBPassphrase.set(true)
        dbKey
      } else {
        Log.e(TAG, "Database key was written but does not read back from the keychain; refusing to open")
        null
      }
    } catch (e: Exception) {
      Log.e(TAG, "Unable to store the database key in the keychain: ${e.message}")
      null
    }
  }

  /**
   * Key/database mismatch self-heal: an unreadable database set is renamed aside (never deleted),
   * so a master key that no longer matches the files — lost Keychain entry, a key generated for
   * another file, or a leftover unencrypted database — does not leave the app stuck on SQLite
   * "file is not a database". The caller initializes a fresh encrypted database afterwards.
   */
  fun backupUnreadableDatabases(rootDir: String): List<File> {
    val moved = mutableListOf<File>()
    for (base in listOf(chatDatabaseFileName, agentDatabaseFileName)) {
      for (suffix in listOf("", "-wal", "-shm", "-journal")) {
        val file = File(rootDir, base + suffix)
        if (!file.exists()) continue
        var target = File(rootDir, base + suffix + ".corrupt.bak")
        if (target.exists()) {
          target = File(rootDir, base + suffix + ".${System.currentTimeMillis()}.corrupt.bak")
        }
        if (file.renameTo(target)) {
          moved.add(target)
        } else {
          Log.e(TAG, "Unable to move unreadable database aside: ${file.absolutePath}")
        }
      }
    }
    return moved
  }

  /**
   * Existing main database files with no content left. SQLite does not report these at open time —
   * an empty file simply becomes a brand-new database — so the open wrapper probes for them first;
   * only the two main files are inspected, a zero-byte `-wal`/`-shm` is a legitimate state after a
   * checkpoint, and a missing file is creation, not truncation.
   */
  fun truncatedDatabaseFiles(rootDir: String): List<File> =
    listOf(chatDatabaseFileName, agentDatabaseFileName)
      .map { File(rootDir, it) }
      .filter { it.isFile && it.length() == 0L }
}

/** What the first 16 bytes of a database file prove about at-rest encryption (see [DatabaseUtils.databaseFileEncryption]). */
enum class DatabaseFileEncryption { Absent, Plaintext, Encrypted }

/** The pure key-strategy outcome for the desktop app-managed database pair. */
sealed class DesktopDatabaseKeyPlan {
  /** Open with the prepared key; when [migratePlaintext] the on-disk pair is plaintext and must be exported under the key right after the open. */
  data class Open(val migratePlaintext: Boolean) : DesktopDatabaseKeyPlan()

  /** No stored key exists and the pair is absent or plaintext: mint and store one first. */
  data class Mint(val migratePlaintext: Boolean) : DesktopDatabaseKeyPlan()

  /** The pair is encrypted but the Keychain key is unreadable: refuse to open rather than downgrade. */
  object MissingKey : DesktopDatabaseKeyPlan()
}

/** What [DatabaseUtils.prepareDesktopDatabaseKey] found to open the pair with. */
sealed class DesktopDatabaseKeyReadiness {
  data class Ready(val key: String, val migratePlaintext: Boolean) : DesktopDatabaseKeyReadiness()
  object MissingKey : DesktopDatabaseKeyReadiness()
}

// Spec: spec/database.md#DBMigrationResult
@Serializable
sealed class DBMigrationResult {
  @Serializable @SerialName("ok") object OK: DBMigrationResult()
  @Serializable @SerialName("invalidConfirmation") object InvalidConfirmation: DBMigrationResult()
  @Serializable @SerialName("errorNotADatabase") data class ErrorNotADatabase(val dbFile: String): DBMigrationResult()
  @Serializable @SerialName("errorMigration") data class ErrorMigration(val dbFile: String, val migrationError: MigrationError): DBMigrationResult()
  @Serializable @SerialName("errorSQL") data class ErrorSQL(val dbFile: String, val migrationSQLError: String): DBMigrationResult()
  @Serializable @SerialName("errorKeychain") object ErrorKeychain: DBMigrationResult()
  @Serializable @SerialName("errorEncryption") object ErrorEncryption: DBMigrationResult()
  @Serializable @SerialName("unknown") data class Unknown(val json: String): DBMigrationResult()
}

enum class MigrationConfirmation(val value: String) {
  YesUp("yesUp"),
  YesUpDown ("yesUpDown"),
  Error("error")
}

fun defaultMigrationConfirmation(appPrefs: AppPreferences): MigrationConfirmation =
  if (appPrefs.developerTools.get() && appPrefs.confirmDBUpgrades.get()) MigrationConfirmation.Error else MigrationConfirmation.YesUp

@Serializable
sealed class MigrationError {
  @Serializable @SerialName("upgrade") class Upgrade(val upMigrations: List<UpMigration>): MigrationError()
  @Serializable @SerialName("downgrade") class Downgrade(val downMigrations: List<String>): MigrationError()
  @Serializable @SerialName("migrationError") class Error(val mtrError: MTRError): MigrationError()
}

@Serializable
data class UpMigration(
  val upName: String,
  // val withDown: Boolean
)

fun downMigrationWarnings(downMigrations: List<String>): List<String> {
  val warnings = listOf(
    "20260222_chat_relays" to MR.strings.down_migration_warning_chat_relays
  )
  return warnings.mapNotNull { (key, res) ->
    if (downMigrations.contains(key)) generalGetString(res) else null
  }
}

@Serializable
sealed class MTRError {
  @Serializable @SerialName("noDown") class NoDown(val dbMigrations: List<String>): MTRError()
  @Serializable @SerialName("different") class Different(val appMigration: String, val dbMigration: String): MTRError()
}
