package chat.popopx.common.platform

import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop cryptor: AES-256-GCM under a per-alias key held by [SecureValueStore] — the login
 * Keychain on macOS, a DPAPI-sealed blob on Windows, the Secret Service (or a 0600 file when no
 * keyring answers) on Linux. The key never lives in settings and always exists in one place, so
 * the caller does not choose a backend.
 *
 * Legacy rows written by the old plaintext stub (iv == data) still decode, so an existing desktop
 * database keeps opening; the next write re-encrypts with AES-GCM.
 */
actual val cryptor: CryptorInterface =
  if (System.getProperty("popopx.cryptor.backend") == "memory") InMemoryCryptor() else KeychainCryptor()

/**
 * The test backend for [cryptor], selected with `-Dpopopx.cryptor.backend=memory` (wired to the
 * `desktopTest` task in build.gradle.kts). It exists because the Keychain backend is per-PROCESS custody
 * around a per-USER store: a desktop test JVM shares the developer's login Keychain with the running app,
 * so any test that deletes an alias' key deletes the real one. On 2026-12-10 the commerce suite's
 * `wipeAll()` did exactly that and left the production wallet, signing key, badge and trial rows
 * unopenable. With this backend a test's keys die with the JVM and the tripwire test beside the commerce
 * fixtures fails loudly if the switch ever goes missing.
 */
internal class InMemoryCryptor : CryptorInterface {
  private val keys = ConcurrentHashMap<String, SecretKey>()

  override fun decryptData(data: ByteArray, iv: ByteArray, alias: String): String? {
    if (iv.contentEquals(data)) return String(data, StandardCharsets.UTF_8)
    val key = keys[alias] ?: return null
    return try {
      val cipher = Cipher.getInstance(AES_GCM)
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
      cipher.updateAAD(alias.toByteArray(StandardCharsets.UTF_8))
      String(cipher.doFinal(data), StandardCharsets.UTF_8)
    } catch (e: Throwable) {
      null
    }
  }

  override fun encryptText(text: String, alias: String): Pair<ByteArray, ByteArray> {
    val key = keys.computeIfAbsent(alias) {
      SecretKeySpec(ByteArray(AES_KEY_SIZE).also { bytes -> SecureRandom().nextBytes(bytes) }, "AES")
    }
    val cipher = Cipher.getInstance(AES_GCM)
    cipher.init(Cipher.ENCRYPT_MODE, key)
    cipher.updateAAD(alias.toByteArray(StandardCharsets.UTF_8))
    return cipher.doFinal(text.toByteArray(StandardCharsets.UTF_8)) to cipher.iv
  }

  override fun deleteKey(alias: String) {
    keys.remove(alias)
  }

  override fun keyStorage(alias: String): String? =
    if (keys.containsKey(alias)) "in-memory (test backend)" else null
}

private const val AES_GCM = "AES/GCM/NoPadding"
private const val AES_KEY_SIZE = 32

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
    SecureValueStore.delete(SERVICE, alias, keyFile(alias).toFile())
  }

  override fun keyStorage(alias: String): String? {
    readKey(alias) ?: return null
    return "${SecureValueStore.backend(SERVICE, alias, keyFile(alias).toFile())} (AES-256-GCM)"
  }

  private fun storageKind(alias: String) =
    "${SecureValueStore.backend(SERVICE, alias, keyFile(alias).toFile())}:$SERVICE:$alias"

  private fun getOrCreateKey(alias: String): SecretKey =
    cache[alias] ?: readKey(alias)?.also { cache[alias] = it } ?: createKey(alias)

  private fun readKey(alias: String): SecretKey? =
    cache[alias] ?: loadKeyBytes(alias)?.let { SecretKeySpec(it, "AES") }?.also { cache[alias] = it }

  private fun loadKeyBytes(alias: String): ByteArray? {
    val encoded = SecureValueStore.read(SERVICE, alias, keyFile(alias).toFile()) ?: return null
    return runCatching { Base64.getDecoder().decode(encoded) }
      .getOrNull()
      ?.takeIf { it.size == KEY_SIZE }
  }

  private fun createKey(alias: String): SecretKey {
    val bytes = ByteArray(KEY_SIZE).also { SecureRandom().nextBytes(it) }
    val encoded = Base64.getEncoder().encodeToString(bytes)
    if (!SecureValueStore.write(SERVICE, alias, keyFile(alias).toFile(), encoded)) {
      throw IllegalStateException("Could not store the desktop encryption key for $alias")
    }
    return SecretKeySpec(bytes, "AES").also { cache[alias] = it }
  }

  private fun keyFile(alias: String): Path {
    val safe = alias.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")
    return Path.of(System.getProperty("user.home"), ".config", "popopx", "securestore", "$safe.key")
  }

  companion object {
    private const val SERVICE = "chat.popopx.desktop.cryptor"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEY_SIZE = 32
  }
}
