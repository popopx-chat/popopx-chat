package chat.popopx.app.call

import chat.popopx.common.views.call.iceServersFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The relay-configuration seam behind getIceServers(): settings first, then the build's injected
 * STUN/TURN record list, and null - not a placeholder - when neither exists. This is the Android
 * half of the 2026-12-13 cross-end defect D2: a call must never start gathering against a reserved
 * domain; call.js turns the empty list into an explicit failed call.
 */
internal class PopopxIceServersForTest {
  private val injected =
    "\t\tstun:stun1.example.org:443 stun:stun2.example.org:443\n" +
      "alice\ts3cret\tturn:turn.example.org:443?transport=tcp turns:turn.example.org:443?transport=tcp"

  @Test
  fun settingsServersOutrankTheInjectedConfiguration() {
    val servers = iceServersFor("stun:stun9.example.net:3478", injected)
    assertEquals(1, servers?.size, "the settings entry replaces the injected list entirely")
    assertEquals(listOf("stun:stun9.example.net:3478"), servers?.first()?.urls)
  }

  @Test
  fun settingsCredentialsAreParsedBackOutOfTheUrl() {
    val servers = iceServersFor("turn:alice:s3cret@turn.example.net:443?transport=tcp", "")
    assertEquals("alice", servers?.first()?.username)
    assertEquals("s3cret", servers?.first()?.credential)
  }

  @Test
  fun aBlankSettingsValueFallsBackToTheInjectedConfiguration() {
    for (blank in listOf("", "   ", "\n \n")) {
      val servers = iceServersFor(blank, injected)
      assertEquals(2, servers?.size, "blank settings must not mask the injected relay configuration")
    }
    assertEquals(2, iceServersFor(null, injected)?.size)
  }

  @Test
  fun aMalformedSettingsValueIsTreatedAsUnset() {
    val servers = iceServersFor("this is not a server", injected)
    assertEquals(2, servers?.size, "an unparseable settings value falls through to the injected list")
  }

  @Test
  fun theInjectedPayloadDecodesIntoStunAndCredentialedTurnEntries() {
    val servers = iceServersFor(null, injected)
    assertEquals(2, servers?.size)
    val stun = servers!![0]
    assertEquals(
      listOf("stun:stun1.example.org:443", "stun:stun2.example.org:443"),
      stun.urls
    )
    assertNull(stun.username, "the stun record carries no credential pair")
    assertNull(stun.credential)
    val turn = servers[1]
    assertEquals(
      listOf("turn:turn.example.org:443?transport=tcp", "turns:turn.example.org:443?transport=tcp"),
      turn.urls
    )
    assertEquals("alice", turn.username)
    assertEquals("s3cret", turn.credential)
  }

  @Test
  fun aMalformedInjectedRecordIsDroppedWhole() {
    val payload = "only-one-field\n" + "alice\ts3cret\n" +
      "bob\thunter2\tturn:ok.example.org:443?transport=tcp\n" +
      "\t\tstun:ok.example.org:443"
    val servers = iceServersFor(null, payload)
    assertEquals(2, servers?.size, "only the two three-field records survive")
    assertEquals("bob", servers!![0].username)
    assertNull(servers[1].username)
  }

  @Test
  fun anEmptyInjectedPayloadYieldsNoServers() {
    assertNull(iceServersFor(null, ""), "an unconfigured build must answer null, never a placeholder")
    assertNull(iceServersFor(null, "\n"))
    assertNull(iceServersFor("", "   "), "blank settings plus blank payload stay empty")
  }
}
