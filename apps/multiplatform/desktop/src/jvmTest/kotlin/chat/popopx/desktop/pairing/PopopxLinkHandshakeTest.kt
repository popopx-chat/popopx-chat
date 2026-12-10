package chat.popopx.desktop.pairing

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Transport-level proof of the LAN pairing handshake inside this machine's real network stack:
// a wildcard-bound session socket must receive a PPX-LINK datagram addressed to the machine's
// LAN IPv4 (not 127.0.0.1), answer with the complete receipt FROM THE OFFER PORT, flip to Linked,
// and hand the sync listener the roster target. Effects are recorded, so the test never touches
// the real pairing store, Keychain, or sync socket.

class PopopxLinkHandshakeTest {
  private class Recorder : LinkSessionEffects {
    val saved = mutableListOf<Pair<DesktopLinkRecord, String>>()
    val rosters = mutableListOf<Pair<String, Int>>()
    val order = mutableListOf<String>()

    override fun syncListenerPort(): Int = 47_100
    override fun persistLink(record: DesktopLinkRecord, token: String) {
      saved += record to token
      order += "save"
    }

    override fun clearLink(locked: Boolean) = Unit
    override fun ensureSyncListener() {
      order += "listener"
    }

    override fun sendRoster(host: String, toPort: Int): Int {
      rosters += host to toPort
      order += "roster"
      return 2
    }
  }

  private val identity = DesktopDeviceIdentity("testdevice000001", "test-pub", null, null)
  private var session: PopopxLinkDeviceSession? = null

  @AfterTest
  fun stop() {
    session?.stop()
  }

  private fun receive(socket: DatagramSocket, bufferSize: Int = 512): String {
    val buf = ByteArray(bufferSize)
    val packet = DatagramPacket(buf, buf.size)
    socket.receive(packet)
    return String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
  }

  private fun parseReceipt(ackText: String): JsonObject {
    // "PPX-LINK-ACK 1 <deviceId> <urlencoded-json>": an older phone reads token 2 and stops,
    // a newer one can decode the status body; both must see this same prefix.
    val parts = ackText.split(' ')
    assertEquals(4, parts.size, "receipt must keep the 3-token ACK prefix plus the JSON body")
    assertEquals("PPX-LINK-ACK", parts[0])
    assertEquals("1", parts[1])
    val decoded = URLDecoder.decode(parts[3], StandardCharsets.UTF_8)
    return Json.parseToJsonElement(decoded).jsonObject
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
      val ackBuf = ByteArray(512)
      val ack = DatagramPacket(ackBuf, ackBuf.size)
      sender.receive(ack)
      assertEquals(offer.port, ack.port, "the receipt must come from the port the phone offered")
      val ackText = String(ack.data, 0, ack.length, StandardCharsets.UTF_8)

      // The complete authorization receipt: status, Mac device id, sync port and roster summary.
      assertTrue(ackText.startsWith("PPX-LINK-ACK 1 ${identity.deviceId} "), "ACK prefix changed: $ackText")
      val body = parseReceipt(ackText)
      assertEquals("authorized", body["status"]?.jsonPrimitive?.contentOrNull)
      assertEquals(identity.deviceId, body["deviceId"]?.jsonPrimitive?.contentOrNull)
      assertEquals(offer.syncPort, body["sync"]?.jsonPrimitive?.intOrNull)
      assertEquals(2, body["roster"]?.jsonPrimitive?.intOrNull, "receipt must carry the rows the Mac actually sent")
      assertTrue((body["linkedAtMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L) > 0L)

      // A phone that missed the first datagram retransmits; the Mac must re-answer the same
      // receipt without persisting or re-sending the roster again.
      sender.send(DatagramPacket(payload, payload.size, InetAddress.getByName(offer.lanAddress), offer.port))
      val again = receive(sender)
      assertEquals(ackText, again, "a retransmitted handshake must receive the identical receipt")

      // The roster goes back to the exact socket the phone linked from, not the offer port.
      senderPort = sender.localPort
    }
    withTimeout(5_000) {
      while (s.phase != LinkPhase.Linked) delay(25)
    }
    // Persist and listener handover happen BEFORE the receipt leaves, so "authorized" can
    // never describe a Mac that dropped the link.
    assertEquals(listOf("save", "listener", "roster"), effects.order)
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

  // ---------------------------------------------------------------- host lifetime (step transition)

  @Test
  fun retransmitsSurviveTheStepTransitionReacquire() = runBlocking {
    // The field failure: a successful PPX-LINK advances the gate, the scan page unmounts, and the
    // view's dispose-time stop closed the socket while the phone was still retransmitting (three
    // sends, seconds apart) — the phone then reported "the Mac did not confirm this link". The
    // host keeps the same live session across the unmount/remount, so the retransmit is re-ACKed.
    val effects = Recorder()
    PopopxLinkDeviceHost.factoryForTest = { PopopxLinkDeviceSession(it, effects) }
    try {
      val first = PopopxLinkDeviceHost.acquire(identity)
      val offer = first.offer ?: return@runBlocking
      val encoded = Base64.getUrlEncoder().withoutPadding()
        .encodeToString("Pixel-9".toByteArray(StandardCharsets.UTF_8))
      val payload = "PPX-LINK 1 ${offer.token} $encoded".toByteArray(StandardCharsets.UTF_8)
      DatagramSocket().use { sender ->
        sender.soTimeout = 4_000
        sender.send(DatagramPacket(payload, payload.size, InetAddress.getByName(offer.lanAddress), offer.port))
        val ack1 = receive(sender)

        // The record persisted and the gate advanced to step two; the page unmounts and the next
        // composition re-acquires — it must be the same live instance with the same token.
        assertSame(first, PopopxLinkDeviceHost.acquire(identity), "a remount must reuse the live session")

        sender.send(DatagramPacket(payload, payload.size, InetAddress.getByName(offer.lanAddress), offer.port))
        assertEquals(ack1, receive(sender), "a retransmit after the step transition must still be re-ACKed")
      }
      assertEquals(1, effects.saved.size, "the retransmit re-ACKs from the cache, it does not re-persist")
    } finally {
      PopopxLinkDeviceHost.factoryForTest = null
      PopopxLinkDeviceHost.stop()
    }
  }

  @Test
  fun aNewIdentityOrStopReplacesAndEndsTheHostedSession() {
    val effects = Recorder()
    PopopxLinkDeviceHost.factoryForTest = { PopopxLinkDeviceSession(it, effects) }
    try {
      val first = PopopxLinkDeviceHost.acquire(identity)
      val other = PopopxLinkDeviceHost.acquire(DesktopDeviceIdentity("testdevice000002", "test-pub-2", null, null))
      assertTrue(first !== other, "a different device identity replaces the hosted session")
      assertEquals(LinkPhase.Idle, first.phase, "the replaced session is stopped")
      PopopxLinkDeviceHost.stop()
      assertEquals(LinkPhase.Idle, other.phase, "stop() ends the hosted session")
      assertNull(PopopxLinkDeviceHost.current())
    } finally {
      PopopxLinkDeviceHost.factoryForTest = null
      PopopxLinkDeviceHost.stop()
    }
  }
}
