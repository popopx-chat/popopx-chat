package chat.popopx.common.platform

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop cryptor backed by the macOS login Keychain. The per-alias AES-256 key never lives in
 * settings: `security` stores it as a generic password and each encrypt/decrypt reads it back.
 * A Linux desktop (same source set) falls back to a 0600 key file under ~/.config/popopx.
 *
 * Legacy rows written by the old plaintext stub (iv == data) still decode, so an existing desktop
 * database keeps opening; the next write re-encrypts with AES-GCM.
 */
actual val cryptor: CryptorInterface = KeychainCryptor()

private class KeychainCryptor : CryptorInterface {
  private val cache = ConcurrentHashMap<String, SecretKey>()

  override fun decryptData(data: ByteArray, iv: ByteArray, alias: String): String? {
    // Old stub: encryptText returned (text.toByteArray(), text.toByteArray()).
    if (iv.contentEquals(data)) return String(data, StandardCharsets.UTF_8)
    val key = readKey(alias) ?: return null
    return try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
      cipher.updateAAD(alias.toByteArray(StandardCharsets.UTF_8))
      String(cipher.doFinal(data), StandardCharsets.UTF_8)
    } catch (e: Throwable) {
      Log.e(TAG, "KeychainCryptor.decryptData(${storageKind(alias)}): ${e.message}")
      null
    }
  }

  override fun encryptText(text: String, alias: String): Pair<ByteArray, ByteArray> {
    val key = getOrCreateKey(alias)
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key)
    cipher.updateAAD(alias.toByteArray(StandardCharsets.UTF_8))
    return cipher.doFinal(text.toByteArray(StandardCharsets.UTF_8)) to cipher.iv
  }

  override fun deleteKey(alias: String) {
    cache.remove(alias)
    if (desktopPlatform.isMac()) {
      runSecurity(listOf("delete-generic-password", "-s", SERVICE, "-a", alias))
    } else {
      runCatching { Files.deleteIfExists(keyFile(alias)) }
    }
  }

  override fun keyStorage(alias: String): String? {
    val key = readKey(alias) ?: return null
    key.encoded ?: return null
    return if (desktopPlatform.isMac()) "macOS Keychain (AES-256-GCM)" else "Local key file (AES-256-GCM)"
  }

  private fun storageKind(alias: String) = if (desktopPlatform.isMac()) "keychain:$SERVICE:$alias" else keyFile(alias).toString()

  private fun getOrCreateKey(alias: String): SecretKey =
    cache[alias] ?: readKey(alias)?.also { cache[alias] = it } ?: createKey(alias)

  private fun readKey(alias: String): SecretKey? =
    cache[alias] ?: loadKeyBytes(alias)?.let { SecretKeySpec(it, "AES") }?.also { cache[alias] = it }

  private fun loadKeyBytes(alias: String): ByteArray? {
    val encoded = if (desktopPlatform.isMac()) readKeychain(alias) else readKeyFile(alias) ?: return null
    return runCatching { Base64.getDecoder().decode(encoded) }
      .getOrNull()
      ?.takeIf { it.size == KEY_SIZE }
  }

  private fun createKey(alias: String): SecretKey {
    val bytes = ByteArray(KEY_SIZE).also { SecureRandom().nextBytes(it) }
    val encoded = Base64.getEncoder().encodeToString(bytes)
    if (desktopPlatform.isMac()) {
      val exit = runSecurity(listOf("-i"), stdin = "add-generic-password -U -s $SERVICE -a $alias -w $encoded\n")
      if (exit != 0) throw IllegalStateException("macOS Keychain rejected the key for $alias")
    } else {
      val file = keyFile(alias)
      Files.createDirectories(file.parent)
      Files.write(file, encoded.toByteArray(StandardCharsets.US_ASCII), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
      runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
    }
    return SecretKeySpec(bytes, "AES").also { cache[alias] = it }
  }

  private fun readKeychain(alias: String): String? {
    val out = runSecurityCapture(listOf("find-generic-password", "-s", SERVICE, "-a", alias, "-w")) ?: return null
    return out.trim().ifEmpty { null }
  }

  private fun keyFile(alias: String): Path {
    val safe = alias.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")
    return Path.of(System.getProperty("user.home"), ".config", "popopx", "securestore", "$safe.key")
  }

  private fun readKeyFile(alias: String): String? =
    runCatching { Files.readString(keyFile(alias), StandardCharsets.US_ASCII).trim() }.getOrNull()?.ifEmpty { null }

  private fun runSecurity(args: List<String>, stdin: String? = null): Int =
    runCatching {
      val process = ProcessBuilder(listOf(SECURITY) + args).redirectErrorStream(true).start()
      stdin?.let { process.outputStream.use { stream -> stream.write(it.toByteArray(StandardCharsets.UTF_8)) } }
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return@runCatching -1
      }
      process.exitValue()
    }.getOrDefault(-1)

  private fun runSecurityCapture(args: List<String>): String? =
    runCatching {
      val process = ProcessBuilder(listOf(SECURITY) + args).redirectErrorStream(false).start()
      val text = process.inputStream.bufferedReader().use { it.readText() }
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return@runCatching null
      }
      if (process.exitValue() == 0) text else null
    }.getOrNull()

  companion object {
    private const val SERVICE = "chat.popopx.desktop.cryptor"
    private const val SECURITY = "/usr/bin/security"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEY_SIZE = 32
  }
}
