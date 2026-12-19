package chat.popopx.common.health

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

actual fun popopxHealthSeal(alias: String): PopopxHealthSeal = PopopxHealthSealAndroid(alias)

/**
 * AES-256-GCM with the key held by the AndroidKeyStore. The shared `cryptor` key spec leaves the
 * size to the platform default; this round's promise is specifically 256-bit, so the size is
 * pinned here and this alias is separate from everything else the app seals.
 */
private class PopopxHealthSealAndroid(private val alias: String) : PopopxHealthSeal {
  override fun encrypt(plain: String): Pair<ByteArray, ByteArray>? = try {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key())
    // One call: Conscrypt's GCM emits ciphertext from update(), so discarding update()'s return
    // would leave only the 16-byte tag on disk (device-observed silent data loss on cold start).
    cipher.doFinal(plain.toByteArray(Charsets.UTF_8)) to cipher.iv
  } catch (e: Exception) {
    null
  }

  override fun decrypt(cipherText: ByteArray, iv: ByteArray): String? = try {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
    String(cipher.doFinal(cipherText), Charsets.UTF_8)
  } catch (e: Exception) {
    null
  }

  override fun deleteKey() {
    try {
      keyStore().deleteEntry(alias)
    } catch (e: Exception) {
      // The alias may never have been created; the settings slots are the part that must go.
    }
  }

  private fun key(): SecretKey {
    (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
    val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .build()
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(spec)
    return generator.generateKey()
  }

  private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
}
