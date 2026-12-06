package chat.popopx.app.db

import chat.popopx.common.platform.agentDatabaseFileName
import chat.popopx.common.platform.chatDatabaseFileName
import chat.popopx.common.views.helpers.DatabaseUtils
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The zero-byte probe in front of the shared database open (Core.kt `openDatabases`).
//
// SQLite does not report an empty file as damage — it reads as a brand-new database — so an agent
// store truncated to 0 bytes would otherwise come up silently empty beside an intact chat store.
// These tests pin the probe's file-level contract: main database files only; a zero-byte sidecar
// is a legitimate post-checkpoint state; a missing file is creation, not truncation.

class PopopxDatabaseTruncationProbeTest {
  private fun withTempDir(block: (File) -> Unit) {
    val dir = Files.createTempDirectory("popopx-truncation-probe").toFile()
    try {
      block(dir)
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun emptyDirectoryIsNotTruncation() = withTempDir { dir ->
    assertTrue(DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).isEmpty())
  }

  @Test
  fun completePairIsNotTruncation() = withTempDir { dir ->
    File(dir, chatDatabaseFileName).writeBytes(ByteArray(4096))
    File(dir, agentDatabaseFileName).writeBytes(ByteArray(4096))
    assertTrue(DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).isEmpty())
  }

  @Test
  fun zeroByteAgentIsReportedAlone() = withTempDir { dir ->
    File(dir, chatDatabaseFileName).writeBytes(ByteArray(4096))
    File(dir, agentDatabaseFileName).writeBytes(ByteArray(0))
    assertEquals(
      listOf(agentDatabaseFileName),
      DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).map { it.name },
    )
  }

  @Test
  fun zeroByteChatIsReportedAlone() = withTempDir { dir ->
    File(dir, chatDatabaseFileName).writeBytes(ByteArray(0))
    File(dir, agentDatabaseFileName).writeBytes(ByteArray(4096))
    assertEquals(
      listOf(chatDatabaseFileName),
      DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).map { it.name },
    )
  }

  @Test
  fun bothTruncatedAreReported() = withTempDir { dir ->
    File(dir, chatDatabaseFileName).writeBytes(ByteArray(0))
    File(dir, agentDatabaseFileName).writeBytes(ByteArray(0))
    assertEquals(
      setOf(chatDatabaseFileName, agentDatabaseFileName),
      DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).map { it.name }.toSet(),
    )
  }

  @Test
  fun zeroByteSidecarsAreNotDamage() = withTempDir { dir ->
    File(dir, chatDatabaseFileName).writeBytes(ByteArray(4096))
    File(dir, agentDatabaseFileName).writeBytes(ByteArray(4096))
    File(dir, "$chatDatabaseFileName-wal").writeBytes(ByteArray(0))
    File(dir, "$agentDatabaseFileName-shm").writeBytes(ByteArray(0))
    File(dir, "$agentDatabaseFileName-journal").writeBytes(ByteArray(0))
    assertTrue(DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).isEmpty())
  }

  @Test
  fun missingAgentIsCreationNotTruncation() = withTempDir { dir ->
    File(dir, chatDatabaseFileName).writeBytes(ByteArray(4096))
    assertTrue(DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).isEmpty())
  }

  @Test
  fun directoriesNamedLikeDatabasesAreNotFiles() = withTempDir { dir ->
    File(dir, agentDatabaseFileName).mkdirs()
    File(dir, chatDatabaseFileName).writeBytes(ByteArray(4096))
    assertTrue(DatabaseUtils.truncatedDatabaseFiles(dir.absolutePath).isEmpty())
  }
}
