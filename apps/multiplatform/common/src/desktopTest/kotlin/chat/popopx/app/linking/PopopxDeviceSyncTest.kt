package chat.popopx.app.linking

import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxNodeVoucher
import chat.popopx.common.commerce.PopopxVoucherState
import chat.popopx.common.health.PopopxHealthBrief
import chat.popopx.common.linking.PopopxAuthorizeResult
import chat.popopx.common.linking.PopopxDeviceSyncOps
import chat.popopx.common.linking.PopopxDeviceSyncWire
import chat.popopx.common.linking.PopopxEntitlementSnapshot
import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.linking.PopopxLinkedDesktop
import chat.popopx.common.linking.PopopxLinkedDeviceStore
import chat.popopx.common.linking.PopopxPhoneSync
import chat.popopx.common.linking.PopopxProfileSnapshot
import chat.popopx.common.linking.PopopxSyncChannel
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDeleted
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIFile
import chat.popopx.common.model.CIFileStatus
import chat.popopx.common.model.CIQuote
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.Contact
import chat.popopx.common.model.CryptoFile
import chat.popopx.common.model.CryptoFileArgs
import chat.popopx.common.model.FileProtocol
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.GroupMember
import chat.popopx.common.model.GroupMemberRole
import chat.popopx.common.model.GroupSummary
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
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
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The phone half of the PPXSYNC1 wire (`feat/macos-client` .../pairing/PopopxDeviceSync.kt is the
// producer contract): `PPXSYNC1|<kind>|<id>|urlencoded(payload)` for all thirteen kinds (twelve data
// kinds plus REVOKE), the AES-GCM history snapshot keyed by SHA-256(token), the ENTITLEMENT /
// GIFT_CARDS / HEALTH snapshots sealed under the same key, the plaintext PROFILE_SNAPSHOT, and the
// `PPX-REVOKE 1 <token>` line. The loopback test below drives the real socket, not a mock.
private const val TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 24 zero bytes, unpadded base64url

class PopopxDeviceSyncTest {
  @Test
  fun everyKindRoundTripsThroughTheCodec() {
    assertEquals(13, PopopxDeviceSyncWire.Kind.values().size)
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
        val authorized = async(Dispatchers.IO) { PopopxPhoneSync.authorize(offer, "test phone") }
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
        val authorized = async(Dispatchers.IO) { PopopxPhoneSync.authorize(offer, null) }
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
      assertEquals(PopopxAuthorizeResult.SendFailed, PopopxPhoneSync.authorize(offer, null))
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
        val first = async(Dispatchers.IO) { PopopxPhoneSync.authorize(offer, null) }
        repeat(3) { mac.receive(DatagramPacket(ByteArray(1024), 1024)) }
        // The first call is now parked in its ACK window; a duplicate submit is refused at once.
        assertEquals(
          PopopxAuthorizeResult.Busy,
          withTimeout(5_000) { PopopxPhoneSync.authorize(offer, null) },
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
  fun theAuthorizationPayloadIsTheRosterPlusTheSealedSnapshots() {
    // What the Mac receives when the Step-3 session releases the gate: every roster row (the
    // contacts snapshot), the sealed entitlement (whose expiresAtMs IS the remaining-days source
    // the desktop renders), the profile frame (name/avatar/bio), the sealed gift-card table and
    // the sealed health briefing. Driven through the recording sender, so the test composes the
    // real envelopes without a socket or the host's journal file.
    val seen = ArrayList<String>()
    val priorRoster = PopopxPhoneSync.rosterSource
    val priorChats = PopopxPhoneSync.chatSource
    val priorEnt = PopopxPhoneSync.entitlementSource
    val priorProfile = PopopxPhoneSync.profileSource
    val priorGift = PopopxPhoneSync.giftCardsSource
    val priorHealth = PopopxPhoneSync.healthSource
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
    PopopxPhoneSync.profileSource = {
      PopopxProfileSnapshot("Alice", "Alice Example", "on the move", "about me", "QUJD")
    }
    PopopxPhoneSync.giftCardsSource = {
      PopopxDeviceSyncOps.giftCardsSnapshot(
        listOf(
          PopopxNodeVoucher(
            voucherId = "v1", creditsAmount = 5, state = PopopxVoucherState.UNUSED,
            mintedAtMs = 7, transactionId = "tx-1", jwsDigest = "jw-1",
          ),
        ),
      )
    }
    PopopxPhoneSync.healthSource = {
      PopopxHealthBrief(
        date = "2026-12-10", steps = 8_432, restingHrBpm = 62, sleepMinutes = 452,
        importedAtMs = 1_765_000_000_000,
      )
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
      )
      PopopxPhoneSync.pushAuthorizationPayload(record)
      assertEquals(6, seen.size)
      val decoded = seen.map { assertNotNull(PopopxDeviceSyncWire.decode(it)) }
      assertEquals(
        listOf(
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.ENTITLEMENT_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.PROFILE_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.GIFT_CARDS_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.HEALTH_SNAPSHOT,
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
      // The profile frame is plaintext on the wire: the Mac's PhoneProfileSnapshot.fromPayload
      // reads exactly these keys.
      val profile = decoded[3]
      assertEquals("profile", profile.id)
      assertEquals("Alice", profile.payload["displayName"])
      assertEquals("on the move", profile.payload["shortDescr"])
      assertEquals("QUJD", profile.payload["image"])
      // The gift-card table is sealed too, and the store-side identifiers stay off the wire.
      val gifts = decoded[4]
      assertEquals("gift-7", gifts.id)
      val giftsPlain = String(
        assertNotNull(
          PopopxDeviceSyncWire.openSnapshot(
            b64.decode(gifts.payload.getValue("data")),
            b64.decode(gifts.payload.getValue("iv")),
            TOKEN,
          ),
        ),
        Charsets.UTF_8,
      )
      assertEquals(
        "{\"count\":1,\"updatedAtMs\":7,\"vouchers\":[" +
          "{\"creditsAmount\":5,\"family\":\"credits\",\"mintedAtMs\":7,\"state\":\"unused\",\"voucherId\":\"v1\"}]}",
        giftsPlain,
      )
      assertFalse(giftsPlain.contains("tx-1"))
      assertFalse(giftsPlain.contains("jw-1"))
      // The health briefing rides the same payload, sealed, in the Mac's snapshot field names.
      val health = decoded[5]
      assertEquals("health-1765000000000", health.id)
      val healthPlain = String(
        assertNotNull(
          PopopxDeviceSyncWire.openSnapshot(
            b64.decode(health.payload.getValue("data")),
            b64.decode(health.payload.getValue("iv")),
            TOKEN,
          ),
        ),
        Charsets.UTF_8,
      )
      assertEquals(
        "{\"day\":\"2026-12-10\",\"restingHeartRate\":62,\"sleepMinutes\":452,\"steps\":8432," +
          "\"updatedAtMs\":1765000000000}",
        healthPlain,
      )
    } finally {
      PopopxPhoneSync.rosterSource = priorRoster
      PopopxPhoneSync.chatSource = priorChats
      PopopxPhoneSync.entitlementSource = priorEnt
      PopopxPhoneSync.profileSource = priorProfile
      PopopxPhoneSync.giftCardsSource = priorGift
      PopopxPhoneSync.healthSource = priorHealth
      PopopxPhoneSync.envelopeSender = priorSender
    }
  }

  // D/E/F serialization and desensitization. Fixtures are loopback/.invalid only: no real
  // production host ever enters a test file.

  private fun directChat(contact: Contact, items: List<ChatItem> = emptyList()): Chat =
    Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact), chatItems = items)

  private fun groupChat(group: GroupInfo, items: List<ChatItem> = emptyList()): Chat =
    Chat(remoteHostId = null, chatInfo = ChatInfo.Group(group, groupChatScope = null), chatItems = items)

  private fun openedJson(envelope: PopopxDeviceSyncWire.Envelope): JsonObject {
    val b64 = Base64.getUrlDecoder()
    val plain = assertNotNull(
      PopopxDeviceSyncWire.openSnapshot(
        b64.decode(envelope.payload.getValue("data")),
        b64.decode(envelope.payload.getValue("iv")),
        TOKEN,
      ),
    )
    return Json.parseToJsonElement(String(plain, Charsets.UTF_8)).jsonObject
  }

  private fun singleHistoryRow(chat: Chat): JsonObject {
    val envelope = assertNotNull(PopopxDeviceSyncOps.exportHistory(listOf(chat), TOKEN, 10))
    assertEquals("1", envelope.payload["count"])
    return openedJson(envelope).getValue("messages").jsonArray.single().jsonObject
  }

  @Test
  fun contactRosterRowsCarryTheRoutingIdentifiersTheDesktopNeeds() {
    // D: a name-only row gives the Mac nothing it can send over. The row carries the connection
    // the phone actually talks over (conn/agentConn/status/level/viaGroup) plus the contact link.
    val link = "smp://q-roster@127.0.0.1/abcd#/?v=1-7"
    val contact = Contact.sampleData.copy(
      contactId = 4242,
      profile = LocalProfile.sampleData.copy(contactLink = link),
    )
    val chats = listOf(directChat(contact))
    val row = assertNotNull(PopopxDeviceSyncOps.exportRoster(chats).singleOrNull())
    assertEquals(PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT, row.kind)
    assertEquals("4242", row.payload["id"])
    assertEquals("1", row.payload["conn"])
    assertEquals("abc", row.payload["agentConn"])
    assertEquals("ready", row.payload["connStatus"])
    assertEquals("0", row.payload["connLevel"])
    assertEquals("false", row.payload["viaGroup"])
    assertEquals(link, row.payload["link"])
    // Connection.sampleData has no connection code, so the optional verification flag stays off.
    assertNull(row.payload["verified"])
    // Two exports of the same model are identical: the mirror diffs full payloads, so a drifting
    // field would re-send the roster on every tick.
    assertEquals(row.payload, PopopxDeviceSyncOps.exportRoster(chats).single().payload)
    // A contact without an active connection routes nowhere: no half-empty conn keys.
    val disconnected = directChat(
      contact.copy(activeConn = null, profile = LocalProfile.sampleData),
    )
    val bare = assertNotNull(PopopxDeviceSyncOps.exportRoster(listOf(disconnected)).singleOrNull())
    assertNull(bare.payload["conn"])
    assertNull(bare.payload["agentConn"])
    assertNull(bare.payload["link"])
  }

  @Test
  fun groupRosterRowsCarryTheMembershipAndRelayRouting() {
    // D: group rows tell the Mac which member id to speak as, the caller's role, the membership
    // count, and whether the group routes over relays (with the relay link when it does).
    val relay = "relay://r-roster@127.0.0.1/rl"
    val group = GroupInfo.sampleData.copy(
      useRelays = true,
      membership = GroupMember.sampleData.copy(
        memberId = "m-rot",
        memberRole = GroupMemberRole.Admin,
        relayLink = relay,
      ),
      groupSummary = GroupSummary(currentMembers = 3),
    )
    val chats = listOf(groupChat(group))
    val row = assertNotNull(PopopxDeviceSyncOps.exportRoster(chats).singleOrNull())
    assertEquals(PopopxDeviceSyncWire.Kind.GROUPS_SNAPSHOT, row.kind)
    assertEquals("1", row.payload["id"])
    assertEquals("m-rot", row.payload["member"])
    assertEquals("admin", row.payload["role"])
    assertEquals("3", row.payload["members"])
    assertEquals("false", row.payload["channel"])
    assertEquals("true", row.payload["relays"])
    assertEquals("true", row.payload["active"])
    assertEquals(relay, row.payload["relayLink"])
    // Stable across exports, like the contact rows.
    assertEquals(row.payload, PopopxDeviceSyncOps.exportRoster(chats).single().payload)
  }

  @Test
  fun historyRowsCarryMediaQuoteAndReceiptState() {
    // E: a plain text row loses the picture and the thread it answers. The row carries the media
    // metadata (including the encrypted XFTP pointer: path/key/nonce from CryptoFile), the quote
    // association, the preview and the delivery/read status.
    val ts = Instant.fromEpochMilliseconds(1_795_600_000_000)
    val quotedAt = Instant.fromEpochMilliseconds(1_795_599_999_000)
    val preview = "file:///tmp/cover.invalid.jpg"
    val item = ChatItem(
      chatDir = CIDirection.DirectRcv(),
      meta = CIMeta.getSample(2, ts, "hello", CIStatus.RcvNew(), deletable = false, editable = false),
      content = CIContent.RcvMsgContent(MsgContent.MCImage("hello", preview)),
      quotedItem = CIQuote.getSample(9, quotedAt, "quoted line", CIDirection.DirectSnd()),
      reactions = emptyList(),
      file = CIFile(
        fileId = 1,
        fileName = "photo.jpg",
        fileSize = 123,
        fileSource = CryptoFile("xftp://127.0.0.1:1/abc", CryptoFileArgs("K0", "N0")),
        fileStatus = CIFileStatus.RcvComplete,
        fileProtocol = FileProtocol.XFTP,
      ),
    )
    val row = singleHistoryRow(directChat(Contact.sampleData, listOf(item)))
    assertEquals("1", row.getValue("chat").jsonPrimitive.content)
    assertEquals(2L, row.getValue("msg").jsonPrimitive.long)
    assertEquals(ts.toEpochMilliseconds(), row.getValue("ts").jsonPrimitive.long)
    assertEquals("rcv", row.getValue("dir").jsonPrimitive.content)
    assertEquals("image", row.getValue("type").jsonPrimitive.content)
    assertEquals("rcvNew", row.getValue("status").jsonPrimitive.content)
    assertEquals("hello", row.getValue("text").jsonPrimitive.content)
    assertEquals(preview, row.getValue("preview").jsonPrimitive.content)
    val quote = row.getValue("quote").jsonObject
    assertEquals(9L, quote.getValue("id").jsonPrimitive.long)
    assertEquals(quotedAt.toEpochMilliseconds(), quote.getValue("ts").jsonPrimitive.long)
    assertEquals("snd", quote.getValue("dir").jsonPrimitive.content)
    assertEquals("text", quote.getValue("type").jsonPrimitive.content)
    assertEquals("quoted line", quote.getValue("text").jsonPrimitive.content)
    val file = row.getValue("file").jsonObject
    assertEquals("photo.jpg", file.getValue("name").jsonPrimitive.content)
    assertEquals(123L, file.getValue("size").jsonPrimitive.long)
    assertEquals("xftp", file.getValue("proto").jsonPrimitive.content)
    assertEquals("rcvComplete", file.getValue("status").jsonPrimitive.content)
    assertEquals("xftp://127.0.0.1:1/abc", file.getValue("path").jsonPrimitive.content)
    assertEquals("K0", file.getValue("key").jsonPrimitive.content)
    assertEquals("N0", file.getValue("nonce").jsonPrimitive.content)
  }

  @Test
  fun groupHistoryRowsNameTheAuthorWithoutTheirProfile() {
    // E/groups: the Mac needs the author's member id to place a group row; the profile itself is
    // the roster's job, so a missing roster row still yields a placeable message.
    val ts = Instant.fromEpochMilliseconds(1_795_600_100_000)
    val member = GroupMember.sampleData.copy(memberId = "m-author")
    val item = ChatItem(
      chatDir = CIDirection.GroupRcv(member),
      meta = CIMeta.getSample(3, ts, "hi group", CIStatus.RcvNew(), deletable = false, editable = false),
      content = CIContent.RcvMsgContent(MsgContent.MCText("hi group")),
      reactions = emptyList(),
    )
    val row = singleHistoryRow(groupChat(GroupInfo.sampleData, listOf(item)))
    assertEquals("m-author", row.getValue("author").jsonPrimitive.content)
    assertEquals("hi group", row.getValue("text").jsonPrimitive.content)
    // A direct message carries no author key at all.
    val direct = ChatItem(
      chatDir = CIDirection.DirectRcv(),
      meta = CIMeta.getSample(4, ts, "dm", CIStatus.RcvNew(), deletable = false, editable = false),
      content = CIContent.RcvMsgContent(MsgContent.MCText("dm")),
      reactions = emptyList(),
    )
    assertNull(singleHistoryRow(directChat(Contact.sampleData, listOf(direct)))["author"])
  }

  @Test
  fun recalledHistoryRowsAreTombstonesAndWithholdTheText() {
    // E: a recalled message must not resurrect on the desktop. The row is a tombstone — the
    // deletion timestamp and NO text — so importers that cannot place tombstones skip it (the
    // current Mac history reader requires `text`), and the recalled content never leaves the phone
    // in the first place.
    val ts = Instant.fromEpochMilliseconds(1_795_600_200_000)
    val item = ChatItem(
      chatDir = CIDirection.DirectSnd(),
      meta = CIMeta.getSample(
        5, ts, "secret", CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete),
        itemDeleted = CIDeleted.Deleted(ts), deletable = false, editable = false,
      ),
      content = CIContent.SndMsgContent(MsgContent.MCText("secret")),
      reactions = emptyList(),
    )
    val row = singleHistoryRow(directChat(Contact.sampleData, listOf(item)))
    assertEquals(ts.toEpochMilliseconds(), row.getValue("deleted").jsonPrimitive.long)
    assertFalse("text" in row, "a tombstone row must not carry the recalled text")
    assertEquals("sndRcvd", row.getValue("status").jsonPrimitive.content)
  }

  @Test
  fun theProfileSnapshotUsesTheMacFieldNames() {
    // F: the Mac's PhoneProfileSnapshot.fromPayload reads exactly displayName/fullName/shortDescr/
    // image; description is an extra it ignores. The frame is plaintext by contract.
    val snapshot = PopopxProfileSnapshot("Zoë", "Zoë Example", "on the move", "about me", "QUJD")
    val envelope = PopopxDeviceSyncOps.profileEnvelope(snapshot)
    assertEquals(PopopxDeviceSyncWire.Kind.PROFILE_SNAPSHOT, envelope.kind)
    assertEquals("profile", envelope.id)
    assertEquals(
      setOf("displayName", "fullName", "shortDescr", "description", "image"),
      envelope.payload.keys,
    )
    assertEquals(snapshot, PopopxDeviceSyncWire.decode(PopopxDeviceSyncWire.encode(envelope))?.let {
      PopopxProfileSnapshot(
        displayName = it.payload.getValue("displayName"),
        fullName = it.payload.getValue("fullName"),
        shortDescr = it.payload["shortDescr"],
        description = it.payload["description"],
        image = it.payload["image"],
      )
    })
    // A blank display name never becomes a frame: the Mac reader requires it.
    assertNull(PopopxDeviceSyncOps.profileSnapshot(LocalProfile.sampleData.copy(displayName = "   ")))
    assertEquals(
      "alice",
      PopopxDeviceSyncOps.profileSnapshot(LocalProfile.sampleData)?.displayName,
    )
    // Optional fields that are blank collapse to absent keys, never to empty strings.
    val sparse = assertNotNull(
      PopopxDeviceSyncOps.profileSnapshot(
        LocalProfile.sampleData.copy(shortDescr = "  ", description = ""),
      ),
    )
    assertNull(sparse.shortDescr)
    assertNull(sparse.description)
    assertEquals(
      setOf("displayName", "fullName"),
      PopopxDeviceSyncOps.profileEnvelope(sparse).payload.keys,
    )
    // The signature moves with every field the Mac renders; a same-length image still differs.
    val sig = PopopxDeviceSyncOps.profileSignature(snapshot)
    assertEquals(sig, PopopxDeviceSyncOps.profileSignature(snapshot.copy()))
    assertNotEquals(sig, PopopxDeviceSyncOps.profileSignature(snapshot.copy(displayName = "Bob")))
    assertNotEquals(sig, PopopxDeviceSyncOps.profileSignature(snapshot.copy(image = "QUJE")))
    assertNotEquals(sig, PopopxDeviceSyncOps.profileSignature(snapshot.copy(shortDescr = null)))
  }

  @Test
  fun theGiftCardsSnapshotSealsSortedRowsAndAWatermark() {
    // F: rows are ordered by minting time, the watermark is the newest mint/redemption, and the
    // store-side identifiers (transaction id, receipt digest) never travel.
    val vouchers = listOf(
      PopopxNodeVoucher(
        voucherId = "b2",
        period = PopopxNodeBadgePeriod.MONTHLY,
        state = PopopxVoucherState.REDEEMED,
        mintedAtMs = 200,
        transactionId = "tx-b",
        jwsDigest = "jw-b",
        codeDigest = "cd-b",
        redeemedAtMs = 900,
      ),
      PopopxNodeVoucher(
        voucherId = "a1",
        creditsAmount = 50,
        state = PopopxVoucherState.UNUSED,
        mintedAtMs = 100,
        transactionId = "tx-a",
        jwsDigest = "jw-a",
      ),
    )
    val snapshot = PopopxDeviceSyncOps.giftCardsSnapshot(vouchers)
    assertEquals(900L, snapshot.updatedAtMs)
    assertEquals(listOf("a1", "b2"), snapshot.vouchers.map { it.voucherId })
    val envelope = assertNotNull(PopopxDeviceSyncOps.giftCardsEnvelope(snapshot, TOKEN))
    assertEquals(PopopxDeviceSyncWire.Kind.GIFT_CARDS_SNAPSHOT, envelope.kind)
    assertEquals("gift-900", envelope.id)
    assertEquals(listOf("alg", "iv", "data"), envelope.payload.keys.toList())
    val b64 = Base64.getUrlDecoder()
    val plain = String(
      assertNotNull(
        PopopxDeviceSyncWire.openSnapshot(
          b64.decode(envelope.payload.getValue("data")),
          b64.decode(envelope.payload.getValue("iv")),
          TOKEN,
        ),
      ),
      Charsets.UTF_8,
    )
    // Byte-identical to the sorted-keys contract; `period` is the tier spelling, not the URI letter.
    assertEquals(
      "{\"count\":2,\"updatedAtMs\":900,\"vouchers\":[" +
        "{\"creditsAmount\":50,\"family\":\"credits\",\"mintedAtMs\":100,\"state\":\"unused\",\"voucherId\":\"a1\"}," +
        "{\"codeDigest\":\"cd-b\",\"family\":\"badge\",\"mintedAtMs\":200,\"period\":\"monthly\"," +
        "\"redeemedAtMs\":900,\"state\":\"redeemed\",\"voucherId\":\"b2\"}]}",
      plain,
    )
    assertFalse(plain.contains("tx-"), "store transaction ids stay off the wire")
    assertFalse(plain.contains("jw-"), "receipt digests stay off the wire")
    // The watermark must not trigger a mirror send by itself; status and redemption must.
    val sig = PopopxDeviceSyncOps.giftCardsSignature(snapshot)
    assertEquals(sig, PopopxDeviceSyncOps.giftCardsSignature(snapshot.copy(updatedAtMs = 1L)))
    assertNotEquals(
      sig,
      PopopxDeviceSyncOps.giftCardsSignature(
        PopopxDeviceSyncOps.giftCardsSnapshot(
          vouchers.map {
            if (it.voucherId == "a1") {
              it.copy(state = PopopxVoucherState.REDEEMED, redeemedAtMs = 950)
            } else {
              it
            }
          },
        ),
      ),
    )
    // An empty token means the link is half-gone; never seal under the SHA-256 of nothing.
    assertNull(PopopxDeviceSyncOps.giftCardsEnvelope(snapshot, ""))
  }

  @Test
  fun theHealthSnapshotUsesTheMacFieldNames() {
    // Mac contract (desktop/.../pairing/PopopxDeviceSync.kt `applyHealth` + common
    // `PopopxHealthSnapshot`): day yyyy-MM-dd, optional steps/restingHeartRate/sleepMinutes,
    // updatedAtMs; ranges 0…200_000 / 20…220 / 0…1_440. Sealed under SHA-256(token) like the
    // entitlement and gift cards.
    val brief = PopopxHealthBrief(
      date = "2026-12-10", steps = 8_432, restingHrBpm = 62, sleepMinutes = 452,
      importedAtMs = 1_765_000_000_000,
    )
    val envelope = assertNotNull(PopopxDeviceSyncOps.healthEnvelope(brief, TOKEN))
    assertEquals(PopopxDeviceSyncWire.Kind.HEALTH_SNAPSHOT, envelope.kind)
    assertEquals("health-1765000000000", envelope.id)
    assertEquals(listOf("alg", "iv", "data"), envelope.payload.keys.toList())
    assertEquals("AES-GCM", envelope.payload.getValue("alg"))
    val b64 = Base64.getUrlDecoder()
    val plain = String(
      assertNotNull(
        PopopxDeviceSyncWire.openSnapshot(
          b64.decode(envelope.payload.getValue("data")),
          b64.decode(envelope.payload.getValue("iv")),
          TOKEN,
        ),
      ),
      Charsets.UTF_8,
    )
    // Sorted keys, no whitespace; every key is a Mac field name.
    assertEquals(
      "{\"day\":\"2026-12-10\",\"restingHeartRate\":62,\"sleepMinutes\":452,\"steps\":8432," +
        "\"updatedAtMs\":1765000000000}",
      plain,
    )
    val obj = Json.parseToJsonElement(plain).jsonObject
    assertEquals("2026-12-10", obj.getValue("day").jsonPrimitive.content)
    assertEquals(8_432, obj.getValue("steps").jsonPrimitive.int)
    assertEquals(62, obj.getValue("restingHeartRate").jsonPrimitive.int)
    assertEquals(452, obj.getValue("sleepMinutes").jsonPrimitive.int)
    assertEquals(1_765_000_000_000L, obj.getValue("updatedAtMs").jsonPrimitive.long)

    // This ledger accepts a resting HR up to 250; the Mac's reader only 220. Out-of-range fields
    // are dropped HERE, never sent for the Mac to repair or reject.
    val hot = openedJson(assertNotNull(PopopxDeviceSyncOps.healthEnvelope(brief.copy(restingHrBpm = 240), TOKEN)))
    assertFalse("restingHeartRate" in hot)
    assertEquals(8_432, hot.getValue("steps").jsonPrimitive.int)
    // Nothing inside the Mac's ranges survives ⇒ no frame at all.
    assertNull(
      PopopxDeviceSyncOps.healthEnvelope(
        brief.copy(steps = -1, restingHrBpm = 250, sleepMinutes = 1_441), TOKEN,
      ),
    )
    // No metric at all is silence, not an empty row.
    assertNull(PopopxDeviceSyncOps.healthEnvelope(brief.copy(steps = null, restingHrBpm = null, sleepMinutes = null), TOKEN))
    assertNull(PopopxDeviceSyncOps.healthEnvelope(null, TOKEN))
    // Empty token (half-gone link) and a non-calendar day never seal.
    assertNull(PopopxDeviceSyncOps.healthEnvelope(brief, ""))
    assertNull(PopopxDeviceSyncOps.healthEnvelope(brief.copy(date = "2026-02-30"), TOKEN))
    assertNull(PopopxDeviceSyncOps.healthEnvelope(brief.copy(date = "2026-2-3"), TOKEN))
    // The signature tracks every stored field; updatedAtMs distinguishes two same-day rows.
    val sig = PopopxDeviceSyncOps.healthSignature(brief)
    assertEquals(sig, PopopxDeviceSyncOps.healthSignature(brief.copy()))
    assertNotEquals(sig, PopopxDeviceSyncOps.healthSignature(brief.copy(steps = 1)))
    assertNotEquals(sig, PopopxDeviceSyncOps.healthSignature(brief.copy(importedAtMs = 1L)))
    assertEquals("", PopopxDeviceSyncOps.healthSignature(null))
    // Fail-closed crypto, like the other sealed snapshots.
    val data = b64.decode(envelope.payload.getValue("data"))
    val iv = b64.decode(envelope.payload.getValue("iv"))
    assertNull(PopopxDeviceSyncWire.openSnapshot(data, iv, "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"))
    assertNull(
      PopopxDeviceSyncWire.openSnapshot(
        data.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }, iv, TOKEN,
      ),
    )
  }

  @Test
  fun stepOneAuthorizeSendsNoPayloadAndNoMirror() {
    // The Mac's three-step gate: binding must not contradict 「Mac 未确认此次关联」 by shipping data
    // early. Census the engine source: authorize() ends at the listener; the payload and the
    // mirror live in confirmSessionNow(), which fires when the `Use from desktop` session is up —
    // the same session the Mac's held-frame gate unlocks on.
    val src = sources("common/src/commonMain/kotlin/chat/popopx/common/linking/PopopxDeviceSync.kt")
    assertTrue(src.contains("authorizeLock.tryLock()"), "the engine-level re-entry lock is gone")
    assertTrue(src.contains("PopopxAuthorizeResult.Busy"), "the duplicate submit must surface as Busy")
    // The old single-step switch is gone from the engine too, not just hidden in the UI.
    assertFalse("syncHistory" in src, "the bind-time history choice must not exist")

    val authorizeStart = src.indexOf("suspend fun authorize(")
    val restoreStart = src.indexOf("private fun restorePrior(")
    assertTrue(authorizeStart in 1 until restoreStart, "authorize body not found")
    val authorizeBody = src.substring(authorizeStart, restoreStart)
    // Positive control: the listener IS attached at bind time (the ACK and inbound frames land on it).
    assertTrue("startListening(record)" in authorizeBody, "Step 1 must attach the listener")
    assertTrue("sessionConnected()" in authorizeBody, "a live Step-3 session must be honoured at bind")
    for (forbidden in listOf(
      "pushAuthorizationPayload", "pushHistory", "startMirror",
      "pushEntitlement", "pushProfile", "pushGiftCards", "pushHealth",
    )) {
      assertFalse(forbidden in authorizeBody, "authorize must not '$forbidden': Step 1 binds the device only")
    }

    val confirmStart = src.indexOf("internal suspend fun confirmSessionNow(")
    val catchUpStart = src.indexOf("fun catchUpEntitlement(")
    assertTrue(confirmStart in 1 until catchUpStart, "confirmSessionNow body not found")
    val confirmBody = src.substring(confirmStart, catchUpStart)
    for (required in listOf(
      "sessionLatch.compareAndSet(false, true)", "startListening", "startMirror",
      "pushAuthorizationPayload", "pushHistory", "delay(initialSyncDelayMs)",
    )) {
      assertTrue(required in confirmBody, "the Step-3 release must contain '$required'")
    }

    val stopStart = src.indexOf("fun stop()")
    assertTrue(catchUpStart in 1 until stopStart, "catchUpEntitlement body not found")
    val catchUpBody = src.substring(catchUpStart, stopStart)
    assertTrue("sessionSyncConfirmed" in catchUpBody, "the foreground catch-up must gate on the Step-3 latch")
    // The observer is the phone-side counterpart of the Mac's currentRemoteHost gate.
    assertTrue("snapshotFlow" in src && "connectedToRemote" in src)
  }

  @Test
  fun confirmSessionReleasesTheHeldFrameSetExactlyOnce() = runBlocking {
    // What the Mac's gate unlocks on: the phone-side `Use from desktop` session. Driving the
    // real release with the recording sender proves composition and ordering (roster, sealed
    // snapshots, profile, then history) and the one-shot latch (observer + catch-up racing).
    val seen = java.util.Collections.synchronizedList(ArrayList<String>())
    val priorRoster = PopopxPhoneSync.rosterSource
    val priorChats = PopopxPhoneSync.chatSource
    val priorEnt = PopopxPhoneSync.entitlementSource
    val priorProfile = PopopxPhoneSync.profileSource
    val priorGift = PopopxPhoneSync.giftCardsSource
    val priorHealth = PopopxPhoneSync.healthSource
    val priorHistory = PopopxPhoneSync.historySource
    val priorDelay = PopopxPhoneSync.initialSyncDelayMs
    val priorSender = PopopxPhoneSync.envelopeSender
    PopopxPhoneSync.rosterSource = {
      listOf(
        PopopxDeviceSyncWire.Envelope(
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT, "c1", mapOf("id" to "1", "name" to "Alice"),
        ),
      )
    }
    PopopxPhoneSync.chatSource = { emptyList() }
    PopopxPhoneSync.entitlementSource = {
      PopopxEntitlementSnapshot("active", "monthly", 1_795_614_944_123L, 42, 1_795_615_000_000)
    }
    PopopxPhoneSync.profileSource = {
      PopopxProfileSnapshot("Alice", "Alice Example", null, null, null)
    }
    PopopxPhoneSync.giftCardsSource = { PopopxDeviceSyncOps.giftCardsSnapshot(emptyList()) }
    PopopxPhoneSync.healthSource = {
      PopopxHealthBrief(date = "2026-12-10", steps = 8_432, importedAtMs = 1_765_000_000_000)
    }
    PopopxPhoneSync.historySource = { _, _, _ ->
      PopopxDeviceSyncWire.Envelope(
        PopopxDeviceSyncWire.Kind.HISTORY_SNAPSHOT, "history-1",
        mapOf("alg" to "AES-GCM", "count" to "0"),
      )
    }
    PopopxPhoneSync.initialSyncDelayMs = 20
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
      )
      PopopxPhoneSync.confirmSessionNow(record)
      val decoded = seen.map { assertNotNull(PopopxDeviceSyncWire.decode(it)) }
      assertEquals(
        listOf(
          PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.ENTITLEMENT_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.PROFILE_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.GIFT_CARDS_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.HEALTH_SNAPSHOT,
          PopopxDeviceSyncWire.Kind.HISTORY_SNAPSHOT,
        ),
        decoded.map { it.kind },
      )
      // One-shot per link-run: the observer re-firing on the same session must not replay the set.
      val count = seen.size
      PopopxPhoneSync.confirmSessionNow(record)
      assertEquals(count, seen.size, "the Step-3 release must stay one-shot")
    } finally {
      PopopxPhoneSync.rosterSource = priorRoster
      PopopxPhoneSync.chatSource = priorChats
      PopopxPhoneSync.entitlementSource = priorEnt
      PopopxPhoneSync.profileSource = priorProfile
      PopopxPhoneSync.giftCardsSource = priorGift
      PopopxPhoneSync.healthSource = priorHealth
      PopopxPhoneSync.historySource = priorHistory
      PopopxPhoneSync.initialSyncDelayMs = priorDelay
      PopopxPhoneSync.envelopeSender = priorSender
      PopopxPhoneSync.stop()
    }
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
