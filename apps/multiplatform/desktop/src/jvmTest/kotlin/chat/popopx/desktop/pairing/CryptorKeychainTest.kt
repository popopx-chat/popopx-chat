package chat.popopx.desktop.pairing

import chat.popopx.common.platform.cryptor
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The desktop cryptor is what protects DatabaseUtils.ksDatabasePassword (the database master
 * passphrase): every alias gets a random AES-256-GCM key stored in the login Keychain
 * (service chat.popopx.desktop.cryptor), never in settings.
 */
class CryptorKeychainTest {
  private val alias = "jvmtest-dbkey-${UUID.randomUUID()}"

  @AfterTest
  fun cleanup() {
    cryptor.deleteKey(alias)
  }

  @Test
  fun keychainKeyRoundTrip() {
    val secret = "db-passphrase-AZaz09_-|&="
    val (data, iv) = cryptor.encryptText(secret, alias)
    assertTrue(iv.isNotEmpty())
    assertEquals(secret, cryptor.decryptData(data, iv, alias))
    assertNotNull(cryptor.keyStorage(alias))
  }

  @Test
  fun keyIsReusedAcrossEncryptions() {
    val (first, firstIv) = cryptor.encryptText("one", alias)
    val (second, secondIv) = cryptor.encryptText("two", alias)
    assertFalse(firstIv.contentEquals(secondIv), "GCM IV must be fresh per encryption")
    assertEquals("one", cryptor.decryptData(first, firstIv, alias))
    assertEquals("two", cryptor.decryptData(second, secondIv, alias))
  }

  @Test
  fun tamperedCiphertextIsRejected() {
    val (data, iv) = cryptor.encryptText("secret", alias)
    val tampered = data.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
    assertNull(cryptor.decryptData(tampered, iv, alias))
  }

  @Test
  fun unknownAliasHasNoKey() {
    assertNull(cryptor.keyStorage("jvmtest-missing-${UUID.randomUUID()}"))
  }

  @Test
  fun deleteRemovesKey() {
    cryptor.encryptText("secret", alias)
    assertNotNull(cryptor.keyStorage(alias))
    cryptor.deleteKey(alias)
    assertNull(cryptor.keyStorage(alias))
  }

  @Test
  fun legacyPlaintextRowsStillDecode() {
    // The old stub wrote (text.toByteArray(), text.toByteArray()); those rows must keep opening.
    val legacy = "legacy-passphrase".toByteArray()
    assertEquals("legacy-passphrase", cryptor.decryptData(legacy, legacy, "jvmtest-legacy-${UUID.randomUUID()}"))
  }
}
