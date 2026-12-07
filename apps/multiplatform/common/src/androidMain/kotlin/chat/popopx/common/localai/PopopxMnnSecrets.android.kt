package chat.popopx.common.localai

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import chat.popopx.common.crypto.base64Decode
import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.platform.settings
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

actual fun popopxMnnSecrets(): PopopxMnnSecrets = PopopxMnnSecretsAndroid()

/**
 * A random 32-byte data key, generated once and stored only WRAPPED by an AndroidKeyStore KEK
 * (the iOS Keychain `popopx.models`/`weights-key` analogue). Bulk AES-GCM over a gigabyte of
 * weights runs in-process on the unwrapped copy: routing every chunk through the keystore daemon
 * caps throughput at tens of MB/s and would turn a multi-minute install into an hour.
 *
 * Deleting the KEK's alias and deleting the wrapped blob are both irreversible for the data key —
 * [burnKey] does both, and a crash between the two still leaves the sealed weights unopenable
 * (the alias alone is enough, the blob alone is not).
 */
private class PopopxMnnSecretsAndroid : PopopxMnnSecrets {
  private val lock = Any()

  override fun acquireKey(): ByteArray? = synchronized(lock) {
    unwrapStored()?.let { return it }
    val fresh = randomBytes(KEY_BYTES)
    if (!wrapAndStore(fresh)) return null
    fresh
  }

  override fun burnKey() {
    synchronized(lock) {
      runCatching { keyStore().deleteEntry(KEK_ALIAS) }
      settings.remove(SLOT_CT)
      settings.remove(SLOT_IV)
    }
  }

  private fun unwrapStored(): ByteArray? = try {
    val ct = settings.getStringOrNull(SLOT_CT) ?: return null
    val iv = settings.getStringOrNull(SLOT_IV) ?: return null
    val cipherBytes = base64Decode(ct) ?: return null
    val ivBytes = base64Decode(iv) ?: return null
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, kek(), GCMParameterSpec(128, ivBytes))
    cipher.doFinal(cipherBytes).takeIf { it.size == KEY_BYTES } ?: dropStaleSlots()
  } catch (e: Exception) {
    // A wiped alias (or a settings file that travelled between devices) reads as "no key"; the
    // stale wrapped blob is useless without the KEK, so drop it and mint a fresh pair.
    dropStaleSlots()
  }

  private fun dropStaleSlots(): ByteArray? {
    settings.remove(SLOT_CT)
    settings.remove(SLOT_IV)
    return null
  }

  private fun wrapAndStore(key: ByteArray): Boolean = try {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, kek())
    val wrapped = cipher.doFinal(key)
    settings.putString(SLOT_CT, base64Encode(wrapped))
    settings.putString(SLOT_IV, base64Encode(cipher.iv))
    true
  } catch (e: Exception) {
    false
  }

  private fun kek(): SecretKey {
    (keyStore().getEntry(KEK_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
    val spec = KeyGenParameterSpec.Builder(KEK_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .build()
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(spec)
    return generator.generateKey()
  }

  private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

  companion object {
    private const val KEK_ALIAS = "popopx.models.weights-kek"
    private const val SLOT_CT = "popopx.localai.models.key.ct"
    private const val SLOT_IV = "popopx.localai.models.key.iv"
    private const val KEY_BYTES = 32
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
  }
}
