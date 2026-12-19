package chat.popopx.common.localai

import chat.popopx.common.platform.filesDir
import chat.popopx.common.crypto.randomBytes
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * Desktop lane: a 0600 key file next to (not inside) the model root, so the purge can erase the
 * sealed weights and burn the key as two independent steps exactly as the phone does.
 */
private class PopopxMnnSecretsDesktop : PopopxMnnSecrets {
  private val lock = Any()
  private val keyFile = File(filesDir, ".popopx-models-key")

  override fun acquireKey(): ByteArray? = synchronized(lock) {
    if (keyFile.isFile) {
      val existing = keyFile.readBytes()
      if (existing.size == KEY_BYTES) return existing
      keyFile.delete()
    }
    val fresh = randomBytes(KEY_BYTES)
    keyFile.parentFile?.mkdirs()
    keyFile.writeBytes(fresh)
    runCatching {
      Files.setPosixFilePermissions(keyFile.toPath(), PosixFilePermissions.fromString("rw-------"))
    }
    fresh
  }

  override fun burnKey() {
    synchronized(lock) {
      if (keyFile.exists()) keyFile.delete()
    }
  }

  private companion object {
    const val KEY_BYTES = 32
  }
}

private val desktopMnnSecrets: PopopxMnnSecrets by lazy { PopopxMnnSecretsDesktop() }

actual fun popopxMnnSecrets(): PopopxMnnSecrets = desktopMnnSecrets
