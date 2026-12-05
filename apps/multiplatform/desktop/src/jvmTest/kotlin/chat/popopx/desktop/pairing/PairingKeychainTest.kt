package chat.popopx.desktop.pairing

import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairingKeychainTest {
  private val account = "jvmtest-${UUID.randomUUID()}"

  @AfterTest
  fun cleanup() {
    PairingKeychain.delete(account)
  }

  // Values here mirror what production writes: base64url keys and sync tokens. Measured limits of
  // `security -i` on macOS: a value containing whitespace is split at the first space, and a
  // non-ASCII value is stored as its hex encoding. Neither can occur for key material (ASCII only).
  @Test
  fun writeReadDeleteRoundTrip() {
    val secret = "s3cret-AZaz09_-|&=ok"
    assertTrue(PairingKeychain.write(account, secret))
    assertEquals(secret, PairingKeychain.read(account))
    PairingKeychain.delete(account)
    assertNull(PairingKeychain.read(account))
  }

  @Test
  fun base64UrlTokenSurvivesRoundTrip() {
    val token = "dGhpcy1pcy1hLXRva2VuX3dpdGgtMzYwLWJpdHM"
    assertTrue(PairingKeychain.write(account, token))
    assertEquals(token, PairingKeychain.read(account))
  }

  @Test
  fun overwriteReplacesValue() {
    assertTrue(PairingKeychain.write(account, "first"))
    assertTrue(PairingKeychain.write(account, "second"))
    assertEquals("second", PairingKeychain.read(account))
  }

  @Test
  fun readMissingAccountIsNull() {
    assertNull(PairingKeychain.read("jvmtest-missing-${UUID.randomUUID()}"))
  }

  @Test
  fun deleteIsIdempotent() {
    PairingKeychain.delete(account)
    PairingKeychain.delete(account)
  }
}
