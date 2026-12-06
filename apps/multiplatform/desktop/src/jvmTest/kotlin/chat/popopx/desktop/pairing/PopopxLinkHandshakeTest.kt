package chat.popopx.desktop.pairing

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// Transport-level proof of the LAN pairing handshake inside this machine's real network stack:
// a wildcard-bound session socket must receive a PPX-LINK datagram addressed to the machine's
// LAN IPv4 (not 127.0.0.1), ACK the sender, flip to Linked on the main thread, and hand the sync
// listener the roster target. Effects are recorded, so the test never touches the real pairing
// store, Keychain, or sync socket.

class PopopxLinkHandshakeTest {
  private class Recorder : LinkSessionEffects {
    val saved = mutableListOf<Pair<DesktopLinkRecord, String>>()
    val rosters = mutableListOf<Pair<String, Int>>()

    override fun syncListenerPort(): Int = 47_100
    override fun persistLink(record: DesktopLinkRecord, token: String) {
      saved += record to token
    }

    override fun clearLink(locked: Boolean) = Unit
    override fun ensureSyncListener() = Unit
    override fun sendRoster(host: String, toPort: Int) {
      rosters += host to toPort
    }
  }

  private val identity = DesktopDeviceIdentity("testdevice000001", "test-pub", null, null)
  private var session: PopopxLinkDeviceSession? = null

  @AfterTest
  fun stop() {
    session?.stop()
  }

  @Test
  fun lanAddressedHandshakeLinksAcksAndFeedsRoster() = runBlocking {
    val effects = Recorder()
    val s = PopopxLinkDeviceSession(identity, effects)
    session = s
    s.start()
    val offer = s.offer
    if (offer == null) {
      // A host without any physical LAN address must fail loudly instead of advertising loopback.
      assertEquals(LinkPhase.Error, s.phase)
      assertTrue(s.error?.isNotBlank() == true)
      return@runBlocking
    }
    assertNotNull(selectLanAddress(probeLanCandidates()))
    assertTrue("&lan=${offer.lanAddress}" in offer.uri, "QR must carry the selected LAN IPv4")
    assertTrue(!offer.lanAddress.startsWith("127."), "a real LAN address must never be loopback")

    val phoneName = "Pixel-9"
    val encoded = Base64.getUrlEncoder().withoutPadding()
      .encodeToString(phoneName.toByteArray(StandardCharsets.UTF_8))
    val payload = "PPX-LINK 1 ${offer.token} $encoded".toByteArray(StandardCharsets.UTF_8)
    var senderPort = -1

    DatagramSocket().use { sender ->
      sender.soTimeout = 4_000
      sender.send(DatagramPacket(payload, payload.size, InetAddress.getByName(offer.lanAddress), offer.port))
      val ackBuf = ByteArray(256)
      val ack = DatagramPacket(ackBuf, ackBuf.size)
      sender.receive(ack)
      val ackText = String(ack.data, 0, ack.length, StandardCharsets.UTF_8)
      assertEquals("PPX-LINK-ACK 1 ${identity.deviceId}", ackText)
      // The roster goes back to the exact socket the phone linked from, not the offer port.
      senderPort = sender.localPort
    }
    withTimeout(5_000) {
      while (s.phase != LinkPhase.Linked) delay(25)
    }
    assertEquals("Pixel-9", s.linkedRecord?.phoneName)
    assertEquals(1, effects.saved.size)
    assertEquals(offer.token, effects.saved.single().second)
    assertEquals(offer.lanAddress to senderPort, effects.rosters.single())
  }

  @Test
  fun wrongTokenIsIgnoredAndSessionStaysWaiting() = runBlocking {
    val effects = Recorder()
    val s = PopopxLinkDeviceSession(identity, effects)
    session = s
    s.start()
    val offer = s.offer ?: return@runBlocking
    val payload = "PPX-LINK 1 not-the-token Zm9v".toByteArray(StandardCharsets.UTF_8)
    DatagramSocket().use { sender ->
      sender.send(DatagramPacket(payload, payload.size, InetAddress.getByName(offer.lanAddress), offer.port))
    }
    delay(600)
    assertEquals(LinkPhase.Waiting, s.phase)
    assertTrue(effects.saved.isEmpty())
  }
}
