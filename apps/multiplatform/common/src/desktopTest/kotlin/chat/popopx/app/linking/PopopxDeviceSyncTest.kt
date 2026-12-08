package chat.popopx.app.linking

import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.linking.PopopxAuthorizeResult
import chat.popopx.common.linking.PopopxDeviceSyncOps
import chat.popopx.common.linking.PopopxDeviceSyncWire
import chat.popopx.common.linking.PopopxEntitlementSnapshot
import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.linking.PopopxLinkedDesktop
import chat.popopx.common.linking.PopopxLinkedDeviceStore
import chat.popopx.common.linking.PopopxPhoneSync
import chat.popopx.common.linking.PopopxSyncChannel
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The phone half of the PPXSYNC1 wire (`feat/macos-client` .../pairing/PopopxDeviceSync.kt is the
// producer contract): `PPXSYNC1|<kind>|<id>|urlencoded(payload)` for all ten kinds, the AES-GCM
// history snapshot keyed by SHA-256(token), the ENTITLEMENT_SNAPSHOT sealed under the same key, and
// the `PPX-REVOKE 1 <token>` line. The loopback test below drives the real socket, not a mock.
private const val TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 24 zero bytes, unpadded base64url

class PopopxDeviceSyncTest {
  @Test
  fun everyKindRoundTripsThroughTheCodec() {
    assertEquals(10, PopopxDeviceSyncWire.Kind.values().size)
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
  fun theEntitlementMappingCarriesTheWireFields() {
    // Dormant carries no tier and no expiry — 0 is "no deadline", never 1970 on the desktop.
    assertEquals(
      Triple("dormant", "", 0L),
      PopopxDeviceSyncOps.entitlementFields(PopopxBadgePhase.Dormant, PopopxNodeBadgePeriod.MONTHLY),
    )
    assertEquals(
      Triple("trial", "monthly", 1_795_614_944_123L),
      PopopxDeviceSyncOps.entitlementFields(PopopxBadgePhase.Trial(1_795_614_944_123), PopopxNodeBadgePeriod.MONTHLY),
    )
    assertEquals(
      Triple("trial", "", 7L),
      PopopxDeviceSyncOps.entitlementFields(PopopxBadgePhase.Trial(7L), null),
    )
    assertEquals(
      Triple("active", "annual", 9L),
      PopopxDeviceSyncOps.entitlementFields(PopopxBadgePhase.Active(PopopxBadgeSource.STORE_PASS, 9L), PopopxNodeBadgePeriod.ANNUAL),
    )
  }

  @Test
  fun theEntitlementSnapshotSealsTheFiveFieldsForTheDesktop() {
    val snapshot = PopopxEntitlementSnapshot("active", "annual", 1_795_614_944_123, 500, 1_795_615_000_000)
    val envelope = assertNotNull(PopopxDeviceSyncOps.entitlementEnvelope(snapshot, TOKEN))
    assertEquals(PopopxDeviceSyncWire.Kind.ENTITLEMENT_SNAPSHOT, envelope.kind)
    assertEquals("ent-1795615000000", envelope.id)
    assertEquals(listOf("alg", "iv", "data"), envelope.payload.keys.toList())
    assertEquals("AES-GCM", envelope.payload.getValue("alg"))

    val decoded = assertNotNull(PopopxDeviceSyncWire.decode(PopopxDeviceSyncWire.encode(envelope)))
    val b64 = Base64.getUrlDecoder()
    val plain = assertNotNull(
      PopopxDeviceSyncWire.openSnapshot(
        b64.decode(decoded.payload.getValue("data")),
        b64.decode(decoded.payload.getValue("iv")),
        TOKEN,
      ),
    )
    // Byte-identical to the iOS `JSONEncoder.sortedKeys` output: alphabetical keys, no whitespace.
    assertEquals(
      "{\"creditsBalance\":500,\"expiresAtMs\":1795614944123,\"phase\":\"active\"," +
        "\"tier\":\"annual\",\"updatedAtMs\":1795615000000}",
      String(plain, Charsets.UTF_8),
    )
    val obj = Json.parseToJsonElement(String(plain, Charsets.UTF_8)).jsonObject
    assertEquals("active", obj.getValue("phase").jsonPrimitive.content)
    assertEquals("annual", obj.getValue("tier").jsonPrimitive.content)
    assertEquals(1_795_614_944_123L, obj.getValue("expiresAtMs").jsonPrimitive.long)
    assertEquals(500, obj.getValue("creditsBalance").jsonPrimitive.int)
    assertEquals(1_795_615_000_000L, obj.getValue("updatedAtMs").jsonPrimitive.long)

    // An empty token means the link is half-gone; never seal under the SHA-256 of nothing.
    assertNull(PopopxDeviceSyncOps.entitlementEnvelope(snapshot, ""))
  }

  @Test
  fun theEntitlementSnapshotFailsClosedOnTamperAndForeignKeys() {
    val snapshot = PopopxEntitlementSnapshot("trial", "monthly", 2L, 3, 4L)
    val envelope = assertNotNull(PopopxDeviceSyncOps.entitlementEnvelope(snapshot, TOKEN))
    val b64 = Base64.getUrlDecoder()
    val data = b64.decode(envelope.payload.getValue("data"))
    val iv = b64.decode(envelope.payload.getValue("iv"))
    assertNotNull(PopopxDeviceSyncWire.openSnapshot(data, iv, TOKEN))
    // Flipped ciphertext byte, foreign token and swapped nonce are all refused by GCM.
    assertNull(
      PopopxDeviceSyncWire.openSnapshot(
        data.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }, iv, TOKEN,
      ),
    )
    assertNull(PopopxDeviceSyncWire.openSnapshot(data, iv, "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"))
    assertNull(
      PopopxDeviceSyncWire.openSnapshot(
        data, iv.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }, TOKEN,
      ),
    )
  }

  @Test
  fun theEntitlementSignatureTracksTheFourMutableFields() {
    val base = PopopxEntitlementSnapshot("active", "monthly", 10L, 20, 30L)
    // updatedAtMs changes on every snapshot and must not trigger a mirror send by itself.
    assertEquals(
      PopopxDeviceSyncOps.entitlementSignature(base),
      PopopxDeviceSyncOps.entitlementSignature(base.copy(updatedAtMs = 99L)),
    )
    assertNotEquals(
      PopopxDeviceSyncOps.entitlementSignature(base),
      PopopxDeviceSyncOps.entitlementSignature(base.copy(phase = "trial")),
    )
    assertNotEquals(
      PopopxDeviceSyncOps.entitlementSignature(base),
      PopopxDeviceSyncOps.entitlementSignature(base.copy(tier = "annual")),
    )
    assertNotEquals(
      PopopxDeviceSyncOps.entitlementSignature(base),
      PopopxDeviceSyncOps.entitlementSignature(base.copy(expiresAtMs = 11L)),
    )
    assertNotEquals(
      PopopxDeviceSyncOps.entitlementSignature(base),
      PopopxDeviceSyncOps.entitlementSignature(base.copy(creditsBalance = 21)),
    )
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

  // The authorize contract: bytes leaving the phone are not a link — only the Mac's PPX-LINK-ACK
  // is. These drive the real singleton over loopback UDP, with persistence and the ACK window
  // shortened through the internal test seams.

  private fun linkOffer(lan: String, port: Int): PopopxLinkOffer = assertNotNull(
    PopopxLinkOffer.parse(
      "popopx://link-device?v=1&device=pub&did=mac-1&token=$TOKEN" +
        "&name=Mac+Studio&lan=$lan&port=$port&sync=${port + 1}&exp=${Long.MAX_VALUE}",
    ),
  )

  @Test
  fun authorizeLinksOnlyAfterTheMacAcknowledges() = runBlocking {
    DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { mac ->
      mac.soTimeout = 5_000
      val offer = linkOffer("127.0.0.1", mac.localPort)
      val prior = PopopxPhoneSync.persistOnAuthorize
      PopopxPhoneSync.persistOnAuthorize = false
      try {
        val authorized = async(Dispatchers.IO) { PopopxPhoneSync.authorize(offer, "test phone", syncHistory = false) }
        val seen = ArrayList<Pair<String, Int>>()
        repeat(3) {
          val packet = DatagramPacket(ByteArray(1024), 1024)
          mac.receive(packet)
          seen += String(packet.data, 0, packet.length, Charsets.UTF_8) to packet.port
        }
        // Three identical handshakes from the one socket the phone keeps listening on; that
        // source port is where the Mac's ACK has to land.
        assertTrue(seen.all { it.first.startsWith("PPX-LINK 1 $TOKEN ") })
        assertEquals(1, seen.map { it.second }.toSet().size)
        // No ACK yet: authorize must still be waiting, not already reporting a link.
        assertTrue(authorized.isActive)
        val ack = "PPX-LINK-ACK 1 mac-xyz".toByteArray(Charsets.UTF_8)
        mac.send(DatagramPacket(ack, ack.size, InetAddress.getLoopbackAddress(), seen.first().second))
        assertEquals(PopopxAuthorizeResult.Linked("mac-xyz"), withTimeout(10_000) { authorized.await() })
      } finally {
        PopopxPhoneSync.persistOnAuthorize = prior
        PopopxPhoneSync.stop()
      }
    }
  }

  @Test
  fun authorizeReportsNoAckWhenTheMacStaysSilent() = runBlocking {
    DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { mac ->
      mac.soTimeout = 5_000
      val offer = linkOffer("127.0.0.1", mac.localPort)
      val priorPersist = PopopxPhoneSync.persistOnAuthorize
      val priorTimeout = PopopxPhoneSync.ackTimeoutMs
      val recordBefore = PopopxLinkedDeviceStore.record
      PopopxPhoneSync.persistOnAuthorize = false
      PopopxPhoneSync.ackTimeoutMs = 700
      try {
        val authorized = async(Dispatchers.IO) { PopopxPhoneSync.authorize(offer, null, syncHistory = false) }
        repeat(3) { mac.receive(DatagramPacket(ByteArray(1024), 1024)) }
        assertEquals(PopopxAuthorizeResult.NoAck, withTimeout(10_000) { authorized.await() })
        // A silent network must not leave a persisted "linked" record behind.
        assertEquals(recordBefore, PopopxLinkedDeviceStore.record)
      } finally {
        PopopxPhoneSync.persistOnAuthorize = priorPersist
        PopopxPhoneSync.ackTimeoutMs = priorTimeout
        PopopxPhoneSync.stop()
      }
    }
  }

  @Test
  fun authorizeReportsSendFailureWhenTheAddressCannotResolve() = runBlocking {
    // Bracketed garbage is refused by InetAddress without any DNS round trip, so the send loop
    // never runs. The offer is constructed directly: parse would refuse this address, and the
    // contract under test is the authorize outcome, not the parser.
    val offer = PopopxLinkOffer(
      token = TOKEN,
      lanAddress = "[zzz]",
      port = 9,
      expiresAtMs = Long.MAX_VALUE,
      macName = null,
      deviceId = null,
      rawUri = "test",
    )
    val prior = PopopxPhoneSync.persistOnAuthorize
    PopopxPhoneSync.persistOnAuthorize = false
    try {
      assertEquals(PopopxAuthorizeResult.SendFailed, PopopxPhoneSync.authorize(offer, null, syncHistory = false))
    } finally {
      PopopxPhoneSync.persistOnAuthorize = prior
      PopopxPhoneSync.stop()
    }
  }

  @Test
  fun aSecondAuthorizeWhileOneIsInFlightReturnsBusyAndSendsNothing() = runBlocking {
    // The card locks its button on tap; this is the engine-level lock behind it. A second submit
    // while the first waits for the ACK must be refused outright — no second handshake burst on
    // the wire, and the first call's own outcome unchanged.
    DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { mac ->
      mac.soTimeout = 5_000
      val offer = linkOffer("127.0.0.1", mac.localPort)
      val priorPersist = PopopxPhoneSync.persistOnAuthorize
      val priorTimeout = PopopxPhoneSync.ackTimeoutMs
      PopopxPhoneSync.persistOnAuthorize = false
      PopopxPhoneSync.ackTimeoutMs = 700
      try {
        val first = async(Dispatchers.IO) { PopopxPhoneSync.authorize(offer, null, syncHistory = false) }
        repeat(3) { mac.receive(DatagramPacket(ByteArray(1024), 1024)) }
        // The first call is now parked in its ACK window; a duplicate submit is refused at once.
        assertEquals(
          PopopxAuthorizeResult.Busy,
          withTimeout(5_000) { PopopxPhoneSync.authorize(offer, null, syncHistory = false) },
        )
        // Nothing new reached the wire: the refused call must not replay the handshake.
        mac.soTimeout = 400
        assertFailsWith<SocketTimeoutException> { mac.receive(DatagramPacket(ByteArray(1024), 1024)) }
        // The first call still owns the outcome: a silent Mac is NoAck, never a fake link.
        assertEquals(PopopxAuthorizeResult.NoAck, withTimeout(10_000) { first.await() })
      } finally {
        PopopxPhoneSync.persistOnAuthorize = priorPersist
        PopopxPhoneSync.ackTimeoutMs = priorTimeout
        PopopxPhoneSync.stop()
      }
    }
  }

  @Test
  fun theAuthorizationPayloadIsTheRosterPlusTheSealedEntitlementDays() {
    // What the Mac receives the moment a link exists: every roster row (the contacts snapshot)
    // followed by the sealed entitlement, whose expiresAtMs IS the remaining-days source the
    // desktop renders (e.g. a 30-day badge). Driven through the recording sender, so the test
    // composes the real envelopes without a socket or the host's journal file.
    val seen = ArrayList<String>()
    val priorRoster = PopopxPhoneSync.rosterSource
    val priorChats = PopopxPhoneSync.chatSource
    val priorEnt = PopopxPhoneSync.entitlementSource
    val priorSender = PopopxPhoneSync.envelopeSender
    val expiry = 1_795_614_944_123L
    PopopxPhoneSync.rosterSource = {
      listOf(
        PopopxDeviceSyncWire.Envelope(
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT, "c1", mapOf("id" to "1", "name" to "Alice"),
        ),
        PopopxDeviceSyncWire.Envelope(
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT, "c2", mapOf("id" to "2", "name" to "Bob"),
        ),
      )
    }
    PopopxPhoneSync.chatSource = { emptyList() }
    PopopxPhoneSync.entitlementSource = {
      PopopxEntitlementSnapshot("active", "monthly", expiry, 42, 1_795_615_000_000)
    }
    PopopxPhoneSync.envelopeSender = { _, text ->
      seen += text
      true
    }
    try {
      val record = PopopxLinkedDesktop(
        deviceId = "mac-1",
        macName = "Mac Studio",
        lanAddress = "127.0.0.1",
        handshakePort = 9,
        syncPort = 9,
        token = TOKEN,
        linkedAtMs = 0,
        syncHistory = false,
      )
      PopopxPhoneSync.pushAuthorizationPayload(record)
      assertEquals(3, seen.size)
      val decoded = seen.map { assertNotNull(PopopxDeviceSyncWire.decode(it)) }
      assertEquals(
        listOf(
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.ENTITLEMENT_SNAPSHOT,
        ),
        decoded.map { it.kind },
      )
      assertEquals(listOf("c1", "c2"), decoded.take(2).map { it.id })
      // The entitlement is sealed under the pairing token; opening it is exactly what the Mac does.
      val ent = decoded[2]
      val b64 = Base64.getUrlDecoder()
      val plain = assertNotNull(
        PopopxDeviceSyncWire.openSnapshot(
          b64.decode(ent.payload.getValue("data")),
          b64.decode(ent.payload.getValue("iv")),
          TOKEN,
        ),
      )
      val obj = Json.parseToJsonElement(String(plain, Charsets.UTF_8)).jsonObject
      assertEquals("active", obj.getValue("phase").jsonPrimitive.content)
      assertEquals("monthly", obj.getValue("tier").jsonPrimitive.content)
      assertEquals(expiry, obj.getValue("expiresAtMs").jsonPrimitive.long)
      assertEquals(42, obj.getValue("creditsBalance").jsonPrimitive.int)
    } finally {
      PopopxPhoneSync.rosterSource = priorRoster
      PopopxPhoneSync.chatSource = priorChats
      PopopxPhoneSync.entitlementSource = priorEnt
      PopopxPhoneSync.envelopeSender = priorSender
    }
  }

  @Test
  fun authorizeShipsThePayloadBeforeItReportsLinked() {
    // The ordering the Mac relies on: "authorized" on this phone must imply "the Mac already has
    // the contacts and the paid state". Census the engine source: the payload push sits inside
    // the persisted authorize path, after the journal reset and before the final Linked return.
    val src = sources("common/src/commonMain/kotlin/chat/popopx/common/linking/PopopxDeviceSync.kt")
    assertTrue(src.contains("authorizeLock.tryLock()"), "the engine-level re-entry lock is gone")
    assertTrue(src.contains("PopopxAuthorizeResult.Busy"), "the duplicate submit must surface as Busy")
    val persistGate = src.indexOf("if (!persistOnAuthorize)")
    val push = src.indexOf("runCatching { pushAuthorizationPayload(record) }")
    val linked = src.lastIndexOf("PopopxAuthorizeResult.Linked(did)")
    assertTrue(persistGate in 1 until push, "payload push must stay inside the persisted path")
    assertTrue(push in persistGate until linked, "payload must leave before Linked is reported")
  }

  private fun sources(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate.readText()
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }
}
