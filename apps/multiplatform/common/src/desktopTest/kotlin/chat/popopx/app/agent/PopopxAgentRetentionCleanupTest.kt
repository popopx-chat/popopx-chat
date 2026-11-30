package chat.popopx.app.agent

//
//  PopopxAgentRetentionCleanupTest.kt
//  desktopTest
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The Kotlin half of "Close and erase": closing a zero-retention result card must remove the
//  task-scoped temporary directory and nothing else. The control directory that differs only in
//  its task id is what makes the deletion a measurement rather than a claim.
//

import chat.popopx.common.platform.tmpDir
import chat.popopx.common.views.agent.PopopxAgentRetentionCleanup
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxAgentRetentionCleanupTest {

  private fun freshId(): String = "task-cleanup-${Random.nextLong().toULong().toString(16)}"

  @Test
  fun closeErasesTheTaskDirectoryAndLeavesItsNeighbour() {
    val taskId = freshId()
    val neighbourId = freshId()
    val taskDir = PopopxAgentRetentionCleanup.directory(taskId)
    val neighbourDir = PopopxAgentRetentionCleanup.directory(neighbourId)
    val attachment = File(taskDir, "attachment.bin").apply {
      parentFile.mkdirs()
      writeBytes(ByteArray(64) { it.toByte() })
    }
    val neighbourFile = File(neighbourDir, "keep.txt").apply {
      parentFile.mkdirs()
      writeText("keep")
    }
    try {
      assertTrue(taskDir.exists())
      assertTrue(File(taskDir, "attachment.bin").exists())

      PopopxAgentRetentionCleanup.close(taskId)

      assertFalse(taskDir.exists())
      assertFalse(attachment.exists())
      assertTrue(neighbourDir.exists())
      assertTrue(neighbourFile.exists())
    } finally {
      taskDir.deleteRecursively()
      neighbourDir.deleteRecursively()
    }
  }

  @Test
  fun directoryLivesUnderThePlatformTempDirKeyedByTaskId() {
    val taskId = freshId()
    val dir = PopopxAgentRetentionCleanup.directory(taskId)
    assertTrue(dir.path.startsWith(File(tmpDir, "agent_tasks").path))
    assertTrue(dir.name == taskId)
  }
}
