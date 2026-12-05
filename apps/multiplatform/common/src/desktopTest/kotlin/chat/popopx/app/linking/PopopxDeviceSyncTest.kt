package chat.popopx.app.linking

import chat.popopx.common.linking.PopopxDeviceSyncWire
import chat.popopx.common.linking.PopopxSyncChannel
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The phone half of the PPXSYNC1 wire (`feat/macos-client` .../pairing/PopopxDeviceSync.kt is the
// producer contract): `PPXSYNC1|<kind>|<id>|urlencoded(payload)` for all nine kinds, the AES-GCM
// history snapshot keyed by SHA-256(token), and the `PPX-REVOKE 1 <token>` line. The loopback test
// below drives the real socket, not a mock.
private const val TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 24 zero bytes, unpadded base64url

class PopopxDeviceSyncTest {
  @Test
  fun everyKindRoundTripsThroughTheCodec() {
    val payload = mapOf(
      "text" to "a b&c=d|e",
      "name" to "Zoë 東京",
      "empty" to "",
      "url" to "https://popopx.chat/a#x?c=1",
    )
    PopopxDeviceSyncWire.Kind.values().forEach { kind ->
      val envelope = PopopxDeviceSyncWire.Envelope(kind, "id-${kind.name}", payload)
      assertEquals(envelope, PopopxDeviceSyncWire.decode(PopopxDeviceSyncWire.encode(envelope)))
    }
  }

  @Test
  fun theEnvelopeLiteralIsTheMacParserShape() {
    val envelope = PopopxDeviceSyncWire.Envelope(
      PopopxDeviceSyncWire.Kind.MESSAGE, "m7-8",
      mapOf("chat" to "7", "msg" to "8", "text" to "a b&c=d|e", "dir" to "snd"),
    )
    assertEquals(
      "PPXSYNC1|MESSAGE|m7-8|chat=7&msg=8&text=a+b%26c%3Dd%7Ce&dir=snd",
      PopopxDeviceSyncWire.encode(envelope),
    )
    assertEquals(
      envelope,
      PopopxDeviceSyncWire.decode("PPXSYNC1|MESSAGE|m7-8|chat=7&msg=8&text=a+b%26c%3Dd%7Ce&dir=snd"),
    )
  }

  @Test
  fun foreignOrBrokenTextNeverDecodes() {
    assertNull(PopopxDeviceSyncWire.decode("PPX-LINK 1 $TOKEN abc"))
    assertNull(PopopxDeviceSyncWire.decode("PPX-SYNC1|MESSAGE|id|chat=7"))
    assertNull(PopopxDeviceSyncWire.decode("PPXSYNC1|NOPE|id|chat=7"))
    assertNull(PopopxDeviceSyncWire.decode("PPXSYNC1|MESSAGE|only-three-parts"))
    // A malformed pair is dropped, never guessed.
    val decoded = assertNotNull(PopopxDeviceSyncWire.decode("PPXSYNC1|MESSAGE|id|k=%zz&ok=1"))
    assertEquals(mapOf("ok" to "1"), decoded.payload)
  }

  @Test
  fun theSealedHistorySnapshotSurvivesTheWire() {
    val plain = "{\"messages\":[{\"chat\":1,\"msg\":2,\"ts\":3,\"text\":\"hé|&= \",\"dir\":\"snd\"}]}"
      .toByteArray(Charsets.UTF_8)
    val (sealed, iv) = PopopxDeviceSyncWire.sealSnapshot(plain, TOKEN)
    val b64 = Base64.getUrlEncoder().withoutPadding()
    val b64In = Base64.getUrlDecoder()
    val envelope = PopopxDeviceSyncWire.Envelope(
      PopopxDeviceSyncWire.Kind.HISTORY_SNAPSHOT,
      "history-1",
      mapOf(
        "alg" to "AES-GCM",
        "count" to "1",
        "iv" to b64.encodeToString(iv),
        "data" to b64.encodeToString(sealed),
      ),
    )
    val decoded = assertNotNull(PopopxDeviceSyncWire.decode(PopopxDeviceSyncWire.encode(envelope)))
    val data = b64In.decode(decoded.payload.getValue("data"))
    val ivBack = b64In.decode(decoded.payload.getValue("iv"))
    val opened = PopopxDeviceSyncWire.openSnapshot(data, ivBack, TOKEN)
    assertEquals(String(plain, Charsets.UTF_8), String(assertNotNull(opened), Charsets.UTF_8))
    // The key is the token, exactly: a different token cannot open it, and tampering fails GCM.
    assertNull(PopopxDeviceSyncWire.openSnapshot(data, ivBack, "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"))
    val tampered = data.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
    assertNull(PopopxDeviceSyncWire.openSnapshot(tampered, ivBack, TOKEN))
  }

  @Test
  fun theRevokeLineIsTheMacSplitShape() {
    val line = "PPX-REVOKE 1 $TOKEN"
    val parts = line.split(' ')
    assertEquals(3, parts.size)
    assertEquals("PPX-REVOKE", parts[0])
    assertEquals("1", parts[1])
    assertEquals(TOKEN, parts[2])
  }

  @Test
  fun theHandshakeAndEnvelopeTravelOverRealUdp() = runBlocking {
    DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { mac ->
      mac.soTimeout = 5_000
      val channel = PopopxSyncChannel()
      assertTrue(channel.open())
      try {
        // Phone -> Mac: the handshake leaves from the socket the phone keeps listening on.
        val handshake = "PPX-LINK 1 $TOKEN cGhvbmU".toByteArray(Charsets.UTF_8)
        assertTrue(channel.sendBytes(InetAddress.getLoopbackAddress(), mac.localPort, handshake))
        val received = DatagramPacket(ByteArray(1024), 1024)
        mac.receive(received)
        assertEquals("PPX-LINK 1 $TOKEN cGhvbmU", String(received.data, 0, received.length, Charsets.UTF_8))
        assertEquals(channel.localPort, received.port)

        // The phone's receive loop starts before the Mac answers. It needs a real multi-thread
        // dispatcher: the loop parks in a blocking DatagramSocket.receive(), which would hold
        // runBlocking's single event-loop thread hostage and silence even the withTimeout below.
        val inbox = Channel<String>(10)
        val listenerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val listener = channel.startReceiving(listenerScope) { inbox.trySend(it) }

        // Mac -> phone: the ACK goes to the sender socket, exactly what the phone must hear.
        val ack = "PPX-LINK-ACK 1 mac-1".toByteArray(Charsets.UTF_8)
        mac.send(DatagramPacket(ack, ack.size, received.address, received.port))
        val ackText = withTimeout(5_000) { inbox.receive() }
        assertEquals("PPX-LINK-ACK 1 mac-1", ackText)

        // Phone -> Mac, sync port: a PPXSYNC1 envelope arrives byte-identical after decode.
        val envelope = PopopxDeviceSyncWire.Envelope(
          PopopxDeviceSyncWire.Kind.READ_RECEIPT, "rc7-8", mapOf("chat" to "7", "msg" to "8"),
        )
        assertTrue(channel.send("127.0.0.1", mac.localPort, PopopxDeviceSyncWire.encode(envelope)))
        val envelopePacket = DatagramPacket(ByteArray(4096), 4096)
        mac.receive(envelopePacket)
        val envelopeText = String(envelopePacket.data, 0, envelopePacket.length, Charsets.UTF_8)
        assertEquals(envelope, PopopxDeviceSyncWire.decode(envelopeText))

        listener.cancel()
        listenerScope.cancel()
      } finally {
        channel.close()
      }
    }
  }
}
