package chat.popopx.app.db

import chat.popopx.common.platform.chatDatabaseFileName
import chat.popopx.common.platform.agentDatabaseFileName
import chat.popopx.common.views.helpers.DatabaseFileEncryption
import chat.popopx.common.views.helpers.DatabaseUtils
import chat.popopx.common.views.helpers.DesktopDatabaseKeyPlan
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Fail-closed encryption contract for the desktop database pair.
//
// The UI promises the store is "held in the keychain". These tests pin the two halves of that
// promise that can regress silently: the header probe that tells a SQLCipher file from a plaintext
// one, and the key strategy that refuses to open an encrypted pair without its key instead of
// downgrading to `""`.

class PopopxDatabaseEncryptionGateTest {
  private fun withTempDir(block: (File) -> Unit) {
    val dir = Files.createTempDirectory("popopx-encryption-gate").toFile()
    try {
      block(dir)
    } finally {
      dir.deleteRecursively()
    }
  }

  private val plaintextHeader = "SQLite format 3\u0000".encodeToByteArray()

  private fun randomLookingBytes(size: Int, seed: Int = 7): ByteArray =
    ByteArray(size) { i -> ((i * 131 + seed) % 251).toByte() }

  @Test
  fun plaintextHeaderIsRecognisedExactly() {
    assertTrue(DatabaseUtils.isPlaintextSqliteHeader(plaintextHeader))
    assertTrue(DatabaseUtils.isPlaintextSqliteHeader(plaintextHeader + randomLookingBytes(64)))

    val flipped = plaintextHeader.copyOf().also { it[15] = 1 }
    assertFalse(DatabaseUtils.isPlaintextSqliteHeader(flipped))
    assertFalse(DatabaseUtils.isPlaintextSqliteHeader(randomLookingBytes(16)))
    assertFalse(DatabaseUtils.isPlaintextSqliteHeader(randomLookingBytes(8)))
  }

  @Test
  fun missingFileIsAbsentNotPlaintext() = withTempDir { dir ->
    assertEquals(DatabaseFileEncryption.Absent, DatabaseUtils.databaseFileEncryption(File(dir, chatDatabaseFileName)))
  }

  @Test
  fun zeroByteFileIsAbsentNotPlaintext() = withTempDir { dir ->
    val file = File(dir, agentDatabaseFileName).also { it.writeBytes(ByteArray(0)) }
    // A zero-byte main file is truncation (handled by its own pre-gate), never evidence of plaintext.
    assertEquals(DatabaseFileEncryption.Absent, DatabaseUtils.databaseFileEncryption(file))
  }

  @Test
  fun shortFileIsAbsent() = withTempDir { dir ->
    val file = File(dir, chatDatabaseFileName).also { it.writeBytes(plaintextHeader.copyOf(10)) }
    assertEquals(DatabaseFileEncryption.Absent, DatabaseUtils.databaseFileEncryption(file))
  }

  @Test
  fun plaintextDatabaseIsDetected() = withTempDir { dir ->
    val file = File(dir, chatDatabaseFileName).also { it.writeBytes(plaintextHeader + randomLookingBytes(4096)) }
    assertEquals(DatabaseFileEncryption.Plaintext, DatabaseUtils.databaseFileEncryption(file))
  }

  @Test
  fun encryptedDatabaseIsDetected() = withTempDir { dir ->
    val file = File(dir, chatDatabaseFileName).also { it.writeBytes(randomLookingBytes(4112, seed = 11)) }
    assertEquals(DatabaseFileEncryption.Encrypted, DatabaseUtils.databaseFileEncryption(file))
  }

  @Test
  fun plaintextMainDatabaseFilesReportsOnlyPlaintextMains() = withTempDir { dir ->
    File(dir, chatDatabaseFileName).writeBytes(plaintextHeader + randomLookingBytes(4096))
    File(dir, agentDatabaseFileName).writeBytes(randomLookingBytes(4112, seed = 3))
    File(dir, "$chatDatabaseFileName-wal").writeBytes(ByteArray(0))

    assertEquals(
      listOf(chatDatabaseFileName),
      DatabaseUtils.plaintextMainDatabaseFiles(dir.absolutePath).map { it.name },
    )
  }

  // The full key-strategy matrix. Encrypted-without-key must never produce an open (no `""`
  // downgrade, no rename — the keychain may still recover that key).
  @Test
  fun encryptedPairWithStoredKeyOpensWithoutMigration() {
    assertEquals(
      DesktopDatabaseKeyPlan.Open(migratePlaintext = false),
      DatabaseUtils.desktopDatabaseKeyPlan(hasEncrypted = true, hasPlaintext = false, hasStoredKey = true),
    )
  }

  @Test
  fun encryptedPairWithoutKeyIsMissingKeyEvenWithPlaintextSibling() {
    assertEquals(
      DesktopDatabaseKeyPlan.MissingKey,
      DatabaseUtils.desktopDatabaseKeyPlan(hasEncrypted = true, hasPlaintext = false, hasStoredKey = false),
    )
    assertEquals(
      DesktopDatabaseKeyPlan.MissingKey,
      DatabaseUtils.desktopDatabaseKeyPlan(hasEncrypted = true, hasPlaintext = true, hasStoredKey = false),
    )
  }

  @Test
  fun plaintextPairOpensForMigrationUnderStoredOrFreshKey() {
    assertEquals(
      DesktopDatabaseKeyPlan.Open(migratePlaintext = true),
      DatabaseUtils.desktopDatabaseKeyPlan(hasEncrypted = false, hasPlaintext = true, hasStoredKey = true),
    )
    assertEquals(
      DesktopDatabaseKeyPlan.Mint(migratePlaintext = true),
      DatabaseUtils.desktopDatabaseKeyPlan(hasEncrypted = false, hasPlaintext = true, hasStoredKey = false),
    )
  }

  @Test
  fun freshPairIsCreatedUnderStoredOrMintedKey() {
    assertEquals(
      DesktopDatabaseKeyPlan.Open(migratePlaintext = false),
      DatabaseUtils.desktopDatabaseKeyPlan(hasEncrypted = false, hasPlaintext = false, hasStoredKey = true),
    )
    assertEquals(
      DesktopDatabaseKeyPlan.Mint(migratePlaintext = false),
      DatabaseUtils.desktopDatabaseKeyPlan(hasEncrypted = false, hasPlaintext = false, hasStoredKey = false),
    )
  }
}
