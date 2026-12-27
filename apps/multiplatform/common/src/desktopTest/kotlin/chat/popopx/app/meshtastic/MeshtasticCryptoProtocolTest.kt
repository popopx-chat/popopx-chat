package chat.popopx.app.meshtastic

import chat.popopx.meshtastic.BridgeDirection
import chat.popopx.meshtastic.BridgeEnvelope
import chat.popopx.meshtastic.BridgeEnvelopeCodec
import chat.popopx.meshtastic.BridgeTargetRoute
import chat.popopx.meshtastic.MeshtasticBridgeAckCodec
import chat.popopx.meshtastic.MeshtasticBytes
import chat.popopx.meshtastic.MeshtasticCrypto
import chat.popopx.meshtastic.MeshtasticData
import chat.popopx.meshtastic.MeshtasticDirectMessageCodec
import chat.popopx.meshtastic.MeshtasticDeviceMetrics
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.meshtastic.MeshtasticLocalIdentity
import chat.popopx.meshtastic.MeshtasticMeshPacket
import chat.popopx.meshtastic.MeshtasticNearbyNode
import chat.popopx.meshtastic.MeshtasticNodeInfo
import chat.popopx.meshtastic.MeshtasticPortNum
import chat.popopx.meshtastic.MeshtasticRadio
import chat.popopx.meshtastic.MeshtasticRadioListener
import chat.popopx.meshtastic.MeshtasticRadioStatus
import chat.popopx.meshtastic.MeshtasticRouting
import chat.popopx.meshtastic.MeshtasticScanState
import chat.popopx.meshtastic.MeshtasticTelemetry
import chat.popopx.meshtastic.MeshtasticUser
import chat.popopx.meshtastic.MeshtasticUuids
import chat.popopx.meshtastic.MeshtasticWireCodec
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshtasticCryptoProtocolTest {
  private fun uuid(seed: Int = 1): ByteArray =
    ByteArray(16) { index -> ((seed * 37 + index * 11 + 5) and 0xFF).toByte() }

  private fun tamper(bytes: ByteArray, index: Int): ByteArray =
    bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }

  @Test
  fun constantsMatchTheMeshtasticBleAndLimitContract() {
    assertEquals("6ba1b218-15a8-461f-9fa8-5dcae273eafd", MeshtasticUuids.SERVICE)
    assertEquals("f75c76d2-129e-4dad-a1dd-7866124401e7", MeshtasticUuids.TO_RADIO)
    assertEquals("2c55e69e-4993-11ed-b878-0242ac120002", MeshtasticUuids.FROM_RADIO)
    assertEquals("ed9da18c-a800-4f66-a670-aa7547e34453", MeshtasticUuids.FROM_NUM)
    assertEquals("00002902-0000-1000-8000-00805f9b34fb", MeshtasticUuids.CCCD)
    assertEquals(180, MeshtasticLimits.MAX_TEXT_UTF8_BYTES)
    assertEquals(233, MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES)
    assertEquals(10_000L, MeshtasticLimits.SCAN_TIMEOUT_MS)
    assertEquals(10, MeshtasticLimits.BRIDGE_UPLINK_PER_MINUTE)
    assertEquals(20, MeshtasticLimits.BRIDGE_BATTERY_PAUSE_PERCENT)
    assertEquals(200L, MeshtasticLimits.BRIDGE_ACK_MIN_DELAY_MS)
    assertEquals(1_500L, MeshtasticLimits.BRIDGE_ACK_MAX_DELAY_MS)
    assertEquals(3_000L, MeshtasticLimits.ONLINE_STABILITY_MS)
    assertEquals(MeshtasticPortNum.UNKNOWN, MeshtasticPortNum.fromValue(999))
    assertEquals(MeshtasticPortNum.TEXT_MESSAGE_APP, MeshtasticPortNum.fromValue(1))
    assertEquals(MeshtasticPortNum.NODEINFO_APP, MeshtasticPortNum.fromValue(4))
    assertEquals(MeshtasticPortNum.ROUTING_APP, MeshtasticPortNum.fromValue(5))
    assertEquals(MeshtasticPortNum.TELEMETRY_APP, MeshtasticPortNum.fromValue(67))
  }

  @Test
  fun byteHelpersRoundTripAndMatchUuidSemantics() {
    val raw = byteArrayOf(0x00, 0x01, 0x7F, 0x80.toByte(), 0xAB.toByte(), 0xFF.toByte())
    val hex = MeshtasticBytes.bytesToHex(raw)
    assertEquals("00017f80abff", hex)
    assertTrue(MeshtasticBytes.hexToBytesOrNull(hex)!!.contentEquals(raw))
    assertTrue(MeshtasticBytes.hexToBytesOrNull(" 00017F80ABFF ")!!.contentEquals(raw))
    assertNull(MeshtasticBytes.hexToBytesOrNull("0"))
    assertNull(MeshtasticBytes.hexToBytesOrNull("zz"))

    val uuidString = "123e4567-e89b-12d3-a456-426614174000"
    val fromString = MeshtasticBytes.uuid16FromMessageId(uuidString)
    val expected = UUID.fromString(uuidString)
    val buffer = java.nio.ByteBuffer.allocate(16).putLong(expected.mostSignificantBits).putLong(expected.leastSignificantBits)
    assertTrue(fromString.contentEquals(buffer.array()))
    assertEquals(uuidString, MeshtasticBytes.uuidStringFromBytes16(fromString))
    assertNull(MeshtasticBytes.uuidStringFromBytes16(ByteArray(15)))

    val fallback = MeshtasticBytes.uuid16FromMessageId("not-a-uuid")
    val digest = MeshtasticCrypto.sha256("not-a-uuid".encodeToByteArray()).copyOf(16)
    assertTrue(fallback.contentEquals(digest))
    assertTrue(MeshtasticBytes.uuid16FromMessageId("not-a-uuid").contentEquals(fallback))

    val u32 = ByteArray(4)
    MeshtasticBytes.putUInt32BE(u32, 0, 0x01020304L)
    assertTrue(u32.contentEquals(byteArrayOf(1, 2, 3, 4)))
    assertEquals(0x01020304L, MeshtasticBytes.readUInt32BE(u32, 0))
    MeshtasticBytes.putUInt32BE(u32, 0, 0xFFFFFFFFL)
    assertEquals(0xFFFFFFFFL, MeshtasticBytes.readUInt32BE(u32, 0))

    val u64 = ByteArray(8)
    MeshtasticBytes.putUInt64BE(u64, 0, 0x1122334455667788L)
    assertTrue(u64.contentEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())))
    assertEquals(0x1122334455667788L, MeshtasticBytes.readUInt64BE(u64, 0))
  }

  @Test
  fun x25519DerivesTheSameSessionKeyOnBothSidesAndRejectsBadKeys() {
    val alice = MeshtasticLocalIdentity.generate()
    val bob = MeshtasticLocalIdentity.generate()
    val carol = MeshtasticLocalIdentity.generate()
    val fromAlice = assertNotNull(MeshtasticCrypto.deriveSessionKey(alice, bob.publicKey))
    val fromBob = assertNotNull(MeshtasticCrypto.deriveSessionKey(bob, alice.publicKey))
    assertEquals(32, fromAlice.size)
    assertTrue(fromAlice.contentEquals(fromBob))
    assertFalse(fromAlice.all { it == 0.toByte() })

    val fromAliceCarol = assertNotNull(MeshtasticCrypto.deriveSessionKey(alice, carol.publicKey))
    assertFalse(fromAlice.contentEquals(fromAliceCarol))

    assertNull(MeshtasticCrypto.deriveSessionKey(alice, ByteArray(31)))
    assertNull(MeshtasticCrypto.deriveSessionKey(alice, ByteArray(33)))
    assertNull(MeshtasticCrypto.deriveSessionKey(alice, ByteArray(32)))

    val restored = assertNotNull(MeshtasticLocalIdentity.fromPrivateKeyHex(alice.privateKeyHex))
    assertEquals(alice.privateKeyHex, restored.privateKeyHex)
    assertEquals(alice.publicKeyHex, restored.publicKeyHex)
    assertNull(MeshtasticLocalIdentity.fromPrivateKeyHex("zz"))
    assertNull(MeshtasticLocalIdentity.fromPrivateKeyHex("00"))
    assertNull(MeshtasticLocalIdentity.fromPrivateKeyHex("g".repeat(64)))

    assertEquals(
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
      MeshtasticBytes.bytesToHex(MeshtasticCrypto.sha256(ByteArray(0))),
    )
  }

  @Test
  fun aeadSealOpenRoundTripsAndDetectsTampering() {
    val alice = MeshtasticLocalIdentity.generate()
    val bob = MeshtasticLocalIdentity.generate()
    val carol = MeshtasticLocalIdentity.generate()
    val msgUuid = uuid(3)
    val aad = "header-aad".encodeToByteArray()
    val plaintext = "secret text 你好".encodeToByteArray()

    val sealed = assertNotNull(MeshtasticCrypto.seal(alice, bob.publicKey, msgUuid, aad, plaintext))
    assertEquals(plaintext.size + 16, sealed.size)
    assertFalse(sealed.contentEquals(plaintext))
    val opened = assertNotNull(MeshtasticCrypto.open(bob, alice.publicKey, msgUuid, aad, sealed))
    assertTrue(opened.contentEquals(plaintext))

    assertNull(MeshtasticCrypto.open(bob, carol.publicKey, msgUuid, aad, sealed))
    assertNull(MeshtasticCrypto.open(carol, alice.publicKey, msgUuid, aad, sealed))
    assertNull(MeshtasticCrypto.open(bob, alice.publicKey, msgUuid, "other-aad".encodeToByteArray(), sealed))
    assertNull(MeshtasticCrypto.open(bob, alice.publicKey, tamper(msgUuid, 0), aad, sealed))
    assertNull(MeshtasticCrypto.open(bob, alice.publicKey, msgUuid, aad, tamper(sealed, sealed.lastIndex)))
    assertNull(MeshtasticCrypto.open(bob, alice.publicKey, msgUuid, aad, sealed.copyOf(8)))

    assertNull(MeshtasticCrypto.seal(alice, bob.publicKey, ByteArray(15), aad, plaintext))
    assertEquals(12, MeshtasticCrypto.nonceFromUuid(msgUuid).size)
    assertTrue(MeshtasticCrypto.nonceFromUuid(msgUuid).contentEquals(msgUuid.copyOfRange(0, 12)))
    assertFailsWith<IllegalArgumentException> { MeshtasticCrypto.nonceFromUuid(ByteArray(11)) }
  }

  @Test
  fun directCodecEncryptsTheWholePayloadAndAuthenticatesHeaderFields() {
    val alice = MeshtasticLocalIdentity.generate()
    val bob = MeshtasticLocalIdentity.generate()
    val carol = MeshtasticLocalIdentity.generate()
    val msgUuid = uuid(11)
    val source = 0x01020304L
    val target = 0x0A0B0C0DL
    val text = "hello LoRa 🔒"

    val envelope = assertNotNull(
      MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, source, target, text)
    )
    assertEquals(MeshtasticDirectMessageCodec.HEADER_BYTES, 25)
    assertEquals(25 + text.encodeToByteArray().size + 16, envelope.size)
    assertEquals(MeshtasticDirectMessageCodec.MAGIC, envelope[0].toInt() and 0xFF)
    assertTrue(msgUuid.contentEquals(envelope.copyOfRange(1, 17)))
    assertEquals(source, MeshtasticBytes.readUInt32BE(envelope, 17))
    assertEquals(target, MeshtasticBytes.readUInt32BE(envelope, 21))
    assertFalse(String(envelope).contains(text))

    val decoded = assertNotNull(MeshtasticDirectMessageCodec.decode(bob, alice.publicKey, envelope))
    assertTrue(msgUuid.contentEquals(decoded.msgUuid))
    assertEquals(source, decoded.sourceNodeId)
    assertEquals(target, decoded.targetNodeId)
    assertEquals(text, decoded.plaintext)
    assertTrue(envelope.contentEquals(decoded.rawEnvelope))

    assertNull(MeshtasticDirectMessageCodec.decode(carol, alice.publicKey, envelope))
    assertNull(MeshtasticDirectMessageCodec.decode(bob, carol.publicKey, envelope))
    for (index in listOf(0, 1, 16, 17, 20, 21, 24, envelope.lastIndex)) {
      assertNull(
        MeshtasticDirectMessageCodec.decode(bob, alice.publicKey, tamper(envelope, index)),
        "tampering byte $index must fail authentication",
      )
    }
    assertNull(MeshtasticDirectMessageCodec.decode(bob, alice.publicKey, envelope.copyOf(40)))
    assertNull(MeshtasticDirectMessageCodec.decode(bob, alice.publicKey, envelope + ByteArray(233 - envelope.size + 1)))
    assertNull(MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, ByteArray(15), source, target, text))
    assertNull(MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, source, target, ""))
  }

  @Test
  fun directCodecEnforcesThe180Utf8ByteBoundary() {
    val alice = MeshtasticLocalIdentity.generate()
    val bob = MeshtasticLocalIdentity.generate()
    val msgUuid = uuid(12)

    val ascii180 = "a".repeat(180)
    assertEquals(180, ascii180.encodeToByteArray().size)
    val asciiEnvelope = assertNotNull(
      MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, ascii180)
    )
    assertEquals(25 + 180 + 16, asciiEnvelope.size)
    assertEquals(25 + 180 + 16, MeshtasticDirectMessageCodec.encryptedSizeForPlaintext(180))
    val asciiDecoded = assertNotNull(MeshtasticDirectMessageCodec.decode(bob, alice.publicKey, asciiEnvelope))
    assertEquals(ascii180, asciiDecoded.plaintext)
    assertNull(MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, "a".repeat(181)))

    val chinese60 = "中".repeat(60)
    assertEquals(180, chinese60.encodeToByteArray().size)
    val chineseEnvelope = assertNotNull(
      MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, chinese60)
    )
    assertEquals(chinese60, assertNotNull(MeshtasticDirectMessageCodec.decode(bob, alice.publicKey, chineseEnvelope)).plaintext)
    assertEquals(183, "中".repeat(61).encodeToByteArray().size)
    assertNull(MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, "中".repeat(61)))

    val emoji45 = "😀".repeat(45)
    assertEquals(180, emoji45.encodeToByteArray().size)
    val emojiEnvelope = assertNotNull(
      MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, emoji45)
    )
    assertEquals(emoji45, assertNotNull(MeshtasticDirectMessageCodec.decode(bob, alice.publicKey, emojiEnvelope)).plaintext)
    assertEquals(184, "😀".repeat(46).encodeToByteArray().size)
    assertNull(MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, "😀".repeat(46)))

    val mixed180 = "a".repeat(177) + "中"
    assertEquals(180, mixed180.encodeToByteArray().size)
    assertNotNull(MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, mixed180))
    val mixed181 = "a".repeat(178) + "中"
    assertEquals(181, mixed181.encodeToByteArray().size)
    assertNull(MeshtasticDirectMessageCodec.encode(alice, bob.publicKey, msgUuid, 1L, 2L, mixed181))
  }

  @Test
  fun radioSendTextDefaultEnforcesThe180Utf8ByteBoundary() {
    val radio = RecordingRadio()
    assertEquals(1L, radio.sendText(2002L, "a".repeat(180)))
    assertEquals(1, radio.attempts.size)
    assertEquals(2002L, radio.attempts.single().first)
    assertEquals(180, radio.attempts.single().second.size)

    assertNull(radio.sendText(2002L, "a".repeat(181)))
    assertEquals(1, radio.attempts.size)

    assertNotNull(radio.sendText(2002L, "中".repeat(60)))
    assertEquals(2, radio.attempts.size)
    assertEquals(180, radio.attempts.last().second.size)
    assertNull(radio.sendText(2002L, "中".repeat(61)))
    assertEquals(2, radio.attempts.size)

    assertNull(radio.sendText(2002L, ""))
    assertEquals(2, radio.attempts.size)
  }

  @Test
  fun bridgeEnvelopeCodecRoundTripsAllRoutesAndEnforcesPacketMtu() {
    val msgUuid = uuid(21)
    val cipher = ByteArray(17) { (it + 1).toByte() }
    val targets = listOf(
      BridgeTargetRoute.SmpContact(7L) to 30,
      BridgeTargetRoute.SmpGroup(555L) to 30,
      BridgeTargetRoute.LoraNode(1001L) to 26,
    )
    for ((target, headerBytes) in targets) {
      val envelope = BridgeEnvelope(BridgeDirection.UPLINK_TO_SMP, msgUuid, 1001L, target, cipher)
      val encoded = assertNotNull(BridgeEnvelopeCodec.encode(envelope))
      assertEquals(headerBytes + cipher.size, encoded.size)
      assertEquals(0x60, encoded[0].toInt() and 0xFF)
      assertEquals(1001L, MeshtasticBytes.readUInt32BE(encoded, 17))
      val decoded = assertNotNull(BridgeEnvelopeCodec.decode(encoded))
      assertEquals(envelope, decoded)
      val header = assertNotNull(BridgeEnvelopeCodec.header(envelope))
      assertEquals(headerBytes, header.size)
      assertTrue(encoded.copyOfRange(0, headerBytes).contentEquals(header))

      val downlink = envelope.copy(
        direction = BridgeDirection.DOWNLINK_TO_LORA,
        ciphertext = ByteArray(40) { (it * 3).toByte() },
      )
      val downlinkEncoded = assertNotNull(BridgeEnvelopeCodec.encode(downlink))
      assertEquals(0x61, downlinkEncoded[0].toInt() and 0xFF)
      assertEquals(downlink, BridgeEnvelopeCodec.decode(downlinkEncoded))
    }

    val base = BridgeEnvelope(BridgeDirection.UPLINK_TO_SMP, msgUuid, 1001L, BridgeTargetRoute.SmpContact(7L), cipher)
    assertNull(BridgeEnvelopeCodec.encode(base.copy(msgUuid = ByteArray(15))))
    assertNull(BridgeEnvelopeCodec.encode(base.copy(sourceNodeId = 0L)))
    assertNull(BridgeEnvelopeCodec.encode(base.copy(ciphertext = ByteArray(16))))
    assertNull(BridgeEnvelopeCodec.encode(base.copy(target = BridgeTargetRoute.SmpContact(0L))))
    assertNull(BridgeEnvelopeCodec.encode(base.copy(target = BridgeTargetRoute.SmpGroup(0L))))
    assertNull(BridgeEnvelopeCodec.encode(base.copy(target = BridgeTargetRoute.LoraNode(0L))))

    val contactMaxCipher = ByteArray(233 - 30)
    val contactMax = base.copy(ciphertext = contactMaxCipher)
    val encodedMax = assertNotNull(BridgeEnvelopeCodec.encode(contactMax))
    assertEquals(233, encodedMax.size)
    assertEquals(contactMax, BridgeEnvelopeCodec.decode(encodedMax))
    assertNull(BridgeEnvelopeCodec.encode(base.copy(ciphertext = ByteArray(204))))

    val loraBase = base.copy(target = BridgeTargetRoute.LoraNode(1001L))
    val loraMax = loraBase.copy(ciphertext = ByteArray(233 - 26))
    assertEquals(233, assertNotNull(BridgeEnvelopeCodec.encode(loraMax)).size)
    assertNull(BridgeEnvelopeCodec.encode(loraBase.copy(ciphertext = ByteArray(208))))

    assertNull(BridgeEnvelopeCodec.decode(ByteArray(0)))
    assertNull(BridgeEnvelopeCodec.decode(encodedMax.copyOf(30 + 16)))
    assertNull(BridgeEnvelopeCodec.decode(tamper(encodedMax, 0) { it + 2 }))
    assertNull(BridgeEnvelopeCodec.decode(encodedMax + ByteArray(1)))
    val zeroSource = encodedMax.copyOf().also { bytes ->
      MeshtasticBytes.putUInt32BE(bytes, 17, 0L)
    }
    assertNull(BridgeEnvelopeCodec.decode(zeroSource))
    val badRoute = encodedMax.copyOf().also { it[21] = 3 }
    assertNull(BridgeEnvelopeCodec.decode(badRoute))
    val zeroTarget = encodedMax.copyOf().also { bytes ->
      MeshtasticBytes.putUInt64BE(bytes, 22, 0L)
    }
    assertNull(BridgeEnvelopeCodec.decode(zeroTarget))
  }

  private fun tamper(bytes: ByteArray, index: Int, transform: (Int) -> Int): ByteArray =
    bytes.copyOf().also { it[index] = transform(it[index].toInt() and 0xFF).toByte() }

  @Test
  fun bridgeEnvelopeSealOpenRoundTripsAndEnforcesTextBoundary() {
    val alice = MeshtasticLocalIdentity.generate()
    val bob = MeshtasticLocalIdentity.generate()
    val carol = MeshtasticLocalIdentity.generate()
    val msgUuid = uuid(31)
    val routes = listOf(
      BridgeTargetRoute.SmpContact(77L),
      BridgeTargetRoute.SmpGroup(555L),
      BridgeTargetRoute.LoraNode(2002L),
    )
    for (route in routes) {
      val direction = if (route is BridgeTargetRoute.LoraNode) {
        BridgeDirection.DOWNLINK_TO_LORA
      } else {
        BridgeDirection.UPLINK_TO_SMP
      }
      val envelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          direction = direction,
          identity = alice,
          peerPublicKey = bob.publicKey,
          msgUuid = msgUuid,
          sourceNodeId = 1001L,
          target = route,
          plaintext = "bridge text 你好",
        )
      )
      assertFalse("bridge text 你好".encodeToByteArray().contentEquals(envelope.ciphertext))
      assertEquals("bridge text 你好", BridgeEnvelopeCodec.openEnvelope(bob, alice.publicKey, envelope))
      assertNull(BridgeEnvelopeCodec.openEnvelope(carol, alice.publicKey, envelope))
      assertNull(BridgeEnvelopeCodec.openEnvelope(bob, carol.publicKey, envelope))
      assertNull(
        BridgeEnvelopeCodec.openEnvelope(
          bob,
          alice.publicKey,
          envelope.copy(direction = if (direction == BridgeDirection.UPLINK_TO_SMP) BridgeDirection.DOWNLINK_TO_LORA else BridgeDirection.UPLINK_TO_SMP),
        ),
        "direction is authenticated by the envelope header",
      )
      assertNull(
        BridgeEnvelopeCodec.openEnvelope(
          bob,
          alice.publicKey,
          envelope.copy(ciphertext = envelope.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }),
        )
      )
      assertNull(
        BridgeEnvelopeCodec.openEnvelope(
          bob,
          alice.publicKey,
          envelope.copy(sourceNodeId = 4000L),
        )
      )
    }

    val loraRoute = BridgeTargetRoute.LoraNode(2002L)
    assertNotNull(
      BridgeEnvelopeCodec.sealEnvelope(
        BridgeDirection.DOWNLINK_TO_LORA, alice, bob.publicKey, msgUuid, 1001L, loraRoute, "a".repeat(180)
      )
    )
    assertNull(
      BridgeEnvelopeCodec.sealEnvelope(
        BridgeDirection.DOWNLINK_TO_LORA, alice, bob.publicKey, msgUuid, 1001L, loraRoute, "a".repeat(181)
      )
    )
    assertNotNull(
      BridgeEnvelopeCodec.sealEnvelope(
        BridgeDirection.UPLINK_TO_SMP, alice, bob.publicKey, msgUuid, 1001L, BridgeTargetRoute.SmpContact(7L), "中".repeat(60)
      )
    )
    assertNull(
      BridgeEnvelopeCodec.sealEnvelope(
        BridgeDirection.UPLINK_TO_SMP, alice, bob.publicKey, msgUuid, 1001L, BridgeTargetRoute.SmpContact(7L), "中".repeat(61)
      )
    )
    assertNull(
      BridgeEnvelopeCodec.sealEnvelope(
        BridgeDirection.UPLINK_TO_SMP, alice, bob.publicKey, msgUuid, 1001L, BridgeTargetRoute.SmpContact(7L), ""
      )
    )
    assertNull(
      BridgeEnvelopeCodec.sealEnvelope(
        BridgeDirection.UPLINK_TO_SMP, alice, bob.publicKey, ByteArray(15), 1001L, BridgeTargetRoute.SmpContact(7L), "hi"
      )
    )
  }

  @Test
  fun bridgeAckCodecEncodesAckAndNakExactly() {
    val msgUuid = uuid(41)
    val ack = assertNotNull(MeshtasticBridgeAckCodec.encode(msgUuid, MeshtasticBridgeAckCodec.STATUS_ACK))
    assertEquals(18, ack.size)
    assertEquals(MeshtasticBridgeAckCodec.MAGIC, ack[0].toInt() and 0xFF)
    assertEquals(0, ack[1].toInt())
    assertTrue(ack.copyOfRange(2, 18).contentEquals(msgUuid))
    assertTrue(MeshtasticBridgeAckCodec.isAckPacket(ack))
    val decodedAck = assertNotNull(MeshtasticBridgeAckCodec.decode(ack))
    assertEquals(MeshtasticBridgeAckCodec.STATUS_ACK, decodedAck.status)
    assertTrue(msgUuid.contentEquals(decodedAck.msgUuid))

    val nak = assertNotNull(MeshtasticBridgeAckCodec.encode(msgUuid, MeshtasticBridgeAckCodec.STATUS_NAK))
    assertEquals(1, nak[1].toInt())
    val decodedNak = assertNotNull(MeshtasticBridgeAckCodec.decode(nak))
    assertEquals(MeshtasticBridgeAckCodec.STATUS_NAK, decodedNak.status)

    val invalidStatus = assertNotNull(MeshtasticBridgeAckCodec.encode(msgUuid, 2))
    assertNull(MeshtasticBridgeAckCodec.decode(invalidStatus))
    assertNull(MeshtasticBridgeAckCodec.encode(ByteArray(15), MeshtasticBridgeAckCodec.STATUS_ACK))
    assertNull(MeshtasticBridgeAckCodec.decode(ack.copyOf(17)))
    assertNull(MeshtasticBridgeAckCodec.decode(ack + 0))
    assertNull(MeshtasticBridgeAckCodec.decode(tamper(ack, 0)))
    assertFalse(MeshtasticBridgeAckCodec.isAckPacket(ack.copyOf(17)))
    assertFalse(MeshtasticBridgeAckCodec.isAckPacket(tamper(ack, 0)))
  }

  private fun varintBytes(value: Long): ByteArray {
    val out = ArrayList<Byte>()
    var v = value
    while (true) {
      if ((v and 0x7FL.inv()) == 0L) {
        out.add(v.toByte())
        break
      }
      out.add(((v and 0x7FL) or 0x80L).toByte())
      v = v ushr 7
    }
    return out.toByteArray()
  }

  private fun tag(field: Int, wireType: Int): ByteArray = varintBytes(((field shl 3) or wireType).toLong())

  private fun fixed32Le(value: Long): ByteArray = ByteArray(4) { index ->
    ((value ushr (8 * index)) and 0xFF).toByte()
  }

  private fun pbVarint(field: Int, value: Long): ByteArray = tag(field, 0) + varintBytes(value)

  private fun pbFixed32(field: Int, value: Long): ByteArray = tag(field, 5) + fixed32Le(value)

  private fun pbFloat(field: Int, value: Float): ByteArray = pbFixed32(field, value.toRawBits().toLong())

  private fun pbBytes(field: Int, value: ByteArray): ByteArray =
    tag(field, 2) + varintBytes(value.size.toLong()) + value

  private fun pbString(field: Int, value: String): ByteArray = pbBytes(field, value.encodeToByteArray())

  @Test
  fun dataAndMeshPacketUseTheOfficialMeshtasticFieldNumbers() {
    val data = MeshtasticData(
      portnum = 1,
      payload = byteArrayOf(0xAA.toByte()),
      wantResponse = true,
      dest = 0x11223344L,
      source = 0x55667788L,
      requestId = 0x01020304L,
      replyId = 0x05060708L,
    )
    val expectedData = pbVarint(1, 1) +
      pbBytes(2, byteArrayOf(0xAA.toByte())) +
      pbVarint(3, 1) +
      pbFixed32(4, 0x11223344L) +
      pbFixed32(5, 0x55667788L) +
      pbFixed32(6, 0x01020304L) +
      pbFixed32(7, 0x05060708L)
    val encodedData = MeshtasticWireCodec.encodeData(data)
    assertTrue(encodedData.contentEquals(expectedData))
    assertEquals(data, MeshtasticWireCodec.decodeData(expectedData))
    assertEquals(0x3D.toByte(), encodedData[encodedData.size - 5], "reply_id is field 7 fixed32")
    assertEquals(data, MeshtasticWireCodec.decodeData(expectedData + pbVarint(9, 7)))

    val packet = MeshtasticMeshPacket(
      from = 0x11121314L,
      to = 0x21222324L,
      channel = 2,
      decoded = data,
      encrypted = byteArrayOf(9, 8, 7),
      id = 0x31323334L,
      rxTime = 0x41424344L,
      rxSnr = 1.5f,
      hopLimit = 3,
      wantAck = true,
      priority = 5,
      publicKey = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()),
      pkiEncrypted = true,
    )
    val expectedPacket = pbFixed32(1, packet.from) +
      pbFixed32(2, packet.to) +
      pbVarint(3, 2) +
      pbBytes(4, expectedData) +
      pbBytes(5, byteArrayOf(9, 8, 7)) +
      pbFixed32(6, packet.id) +
      pbFixed32(7, 0x41424344L) +
      pbFloat(8, 1.5f) +
      pbVarint(9, 3) +
      pbVarint(10, 1) +
      pbVarint(11, 5) +
      pbBytes(16, byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())) +
      pbVarint(17, 1)
    val encodedPacket = MeshtasticWireCodec.encodeMeshPacket(packet)
    assertTrue(encodedPacket.contentEquals(expectedPacket))
    assertEquals(packet, MeshtasticWireCodec.decodeMeshPacket(expectedPacket))
    assertTrue(
      encodedPacket.copyOfRange(encodedPacket.size - 9, encodedPacket.size).contentEquals(
        pbBytes(16, byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())) + pbVarint(17, 1)
      ),
      "public_key is field 16 and pki_encrypted is field 17",
    )

    val legacyUnknownFields = pbVarint(12, 42) + pbVarint(13, 1) + pbVarint(14, 0) + pbVarint(15, 3)
    assertEquals(packet, MeshtasticWireCodec.decodeMeshPacket(expectedPacket + legacyUnknownFields))
  }

  @Test
  fun userNodeMetricsRoutingAndTelemetryRoundTripOfficialFieldNumbers() {
    val user = MeshtasticUser(
      id = "!1234abcd",
      longName = "Popopx LoRa",
      shortName = "PX",
      hwModel = 7,
      isLicensed = true,
      role = 2,
      publicKey = byteArrayOf(1, 2, 3, 4),
    )
    val expectedUser = pbString(1, user.id) +
      pbString(2, user.longName) +
      pbString(3, user.shortName) +
      pbVarint(5, 7) +
      pbVarint(6, 1) +
      pbVarint(7, 2) +
      pbBytes(8, user.publicKey!!)
    val encodedUser = MeshtasticWireCodec.encodeUser(user)
    assertTrue(encodedUser.contentEquals(expectedUser))
    assertEquals(user, MeshtasticWireCodec.decodeUser(expectedUser))
    val legacyMacAddress = pbBytes(4, byteArrayOf(9, 9, 9, 9, 9, 9))
    assertEquals(user, MeshtasticWireCodec.decodeUser(legacyMacAddress + expectedUser))

    val metrics = MeshtasticDeviceMetrics(
      batteryLevel = 87,
      voltage = 4.25f,
      channelUtilization = 12.5f,
      airUtilTx = 1.75f,
      uptimeSeconds = 42_000L,
    )
    val expectedMetrics = pbVarint(1, 87) +
      pbFloat(2, 4.25f) +
      pbFloat(3, 12.5f) +
      pbFloat(4, 1.75f) +
      pbVarint(5, 42_000L)
    assertTrue(MeshtasticWireCodec.encodeDeviceMetrics(metrics).contentEquals(expectedMetrics))
    assertEquals(metrics, MeshtasticWireCodec.decodeDeviceMetrics(expectedMetrics))

    val nodeInfo = MeshtasticNodeInfo(
      num = 1001L,
      user = user,
      snr = -3.5f,
      lastHeard = 1_700_000_000L,
      deviceMetrics = metrics,
    )
    val expectedNodeInfo = pbVarint(1, 1001L) +
      pbBytes(2, expectedUser) +
      pbFloat(4, -3.5f) +
      pbFixed32(5, 1_700_000_000L) +
      pbBytes(6, expectedMetrics)
    val encodedNodeInfo = MeshtasticWireCodec.encodeNodeInfo(nodeInfo)
    assertTrue(encodedNodeInfo.contentEquals(expectedNodeInfo))
    assertEquals(nodeInfo, MeshtasticWireCodec.decodeNodeInfo(expectedNodeInfo))

    val telemetry = MeshtasticTelemetry(time = 1_800_000_000L, deviceMetrics = metrics)
    val expectedTelemetry = pbFixed32(1, 1_800_000_000L) + pbBytes(2, expectedMetrics)
    assertTrue(MeshtasticWireCodec.encodeTelemetry(telemetry).contentEquals(expectedTelemetry))
    assertEquals(telemetry, MeshtasticWireCodec.decodeTelemetry(expectedTelemetry))

    val routing = MeshtasticRouting(errorReason = 5)
    val expectedRouting = pbVarint(3, 5)
    assertTrue(MeshtasticWireCodec.encodeRouting(routing).contentEquals(expectedRouting))
    assertEquals(routing, MeshtasticWireCodec.decodeRouting(expectedRouting))
    assertTrue(MeshtasticWireCodec.encodeRouting(MeshtasticRouting()).isEmpty())
    assertEquals(MeshtasticRouting(0), MeshtasticWireCodec.decodeRouting(ByteArray(0)))
  }

  @Test
  fun toRadioAndFromRadioFramesDecodeConfigurationMetadataAndNodePayloads() {
    val packet = MeshtasticMeshPacket(
      from = 1001L,
      to = 2002L,
      channel = 0,
      decoded = MeshtasticData(portnum = 1, payload = "hi".encodeToByteArray()),
      id = 55L,
      wantAck = true,
    )
    val packetBytes = MeshtasticWireCodec.encodeMeshPacket(packet)
    assertTrue(MeshtasticWireCodec.encodeToRadioPacket(packet).contentEquals(pbBytes(1, packetBytes)))
    assertTrue(
      MeshtasticWireCodec.encodeToRadioWantConfig(0x01020304L)
        .contentEquals(pbVarint(3, 0x01020304L))
    )
    assertTrue(MeshtasticWireCodec.encodeToRadioDisconnect().contentEquals(pbVarint(4, 1)))

    val user = MeshtasticUser(id = "!1", longName = "Node", shortName = "N", publicKey = byteArrayOf(1, 2))
    val nodeInfo = MeshtasticNodeInfo(num = 1001L, user = user, snr = 5f)
    val nodeBytes = MeshtasticWireCodec.encodeNodeInfo(nodeInfo)
    val deviceConfig = pbBytes(5, pbBytes(1, pbVarint(1, 3)))
    val deviceDecoded = assertNotNull(MeshtasticWireCodec.decodeFromRadio(deviceConfig))
    assertEquals("device", deviceDecoded.config?.type)
    assertEquals(3, deviceDecoded.config?.deviceRole)
    assertNull(deviceDecoded.config?.loraRegion)
    assertTrue(deviceDecoded.config!!.raw.contentEquals(pbVarint(1, 3)))

    val loraConfigValue = pbVarint(7, 1) + pbVarint(8, 3)
    val loraConfig = pbBytes(5, pbBytes(6, loraConfigValue))
    val loraDecoded = assertNotNull(MeshtasticWireCodec.decodeFromRadio(loraConfig))
    assertEquals("lora", loraDecoded.config?.type)
    assertEquals(1, loraDecoded.config?.loraRegion)
    assertEquals(3, loraDecoded.config?.loraHopLimit)
    assertTrue(loraDecoded.config!!.raw.contentEquals(loraConfigValue))

    val metadataValue = pbString(1, "2.5.0") + pbVarint(2, 25) + pbVarint(9, 42)
    val fromRadio = pbVarint(1, 0x7FL) +
      pbBytes(2, packetBytes) +
      pbBytes(3, pbVarint(1, 0xAABBCCDDL)) +
      pbBytes(4, nodeBytes) +
      loraConfig +
      pbBytes(6, byteArrayOf(1, 2)) +
      pbVarint(7, 0x01020304L) +
      pbVarint(8, 1) +
      pbBytes(9, byteArrayOf(5, 6)) +
      pbBytes(10, byteArrayOf(7, 8)) +
      pbVarint(11, 4) +
      pbVarint(12, 9) +
      pbBytes(13, metadataValue)
    val decoded = assertNotNull(MeshtasticWireCodec.decodeFromRadio(fromRadio))
    assertEquals(0x7FL, decoded.id)
    assertEquals(packet, decoded.packet)
    assertEquals(0xAABBCCDDL, decoded.myInfo?.myNodeNum)
    assertEquals(nodeInfo, decoded.nodeInfo)
    assertEquals("lora", decoded.config?.type)
    assertEquals(1, decoded.config?.loraRegion)
    assertEquals(3, decoded.config?.loraHopLimit)
    assertTrue(decoded.logRecord!!.contentEquals(byteArrayOf(1, 2)))
    assertEquals(0x01020304L, decoded.configCompleteId)
    assertTrue(decoded.rebooted)
    assertTrue(decoded.moduleConfig!!.contentEquals(byteArrayOf(5, 6)))
    assertTrue(decoded.channel!!.contentEquals(byteArrayOf(7, 8)))
    assertEquals(4, decoded.queueStatus)
    assertEquals("2.5.0", decoded.metadata?.firmwareVersion)
    assertEquals(25L, decoded.metadata?.deviceStateVersion)
    assertEquals(42, decoded.metadata?.hwModel)

    assertNull(MeshtasticWireCodec.decodeFromRadio(ByteArray(0)))
    assertNull(MeshtasticWireCodec.decodeFromRadio(byteArrayOf(0x12, 0x7F, 0x01)))
    assertNull(MeshtasticWireCodec.decodeFromRadio(byteArrayOf(0x08, 0x80.toByte())))
    assertNull(MeshtasticWireCodec.decodeFromRadio(byteArrayOf(0x0B)))
    assertNull(
      MeshtasticWireCodec.decodeFromRadio(
        byteArrayOf(0x12, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F)
      )
    )
  }

  private class RecordingRadio : MeshtasticRadio {
    val attempts = ArrayList<Pair<Long, ByteArray>>()
    private var nextId = 1L
    private val _status = MutableStateFlow(MeshtasticRadioStatus())
    private val _nodes = MutableStateFlow<List<MeshtasticNearbyNode>>(emptyList())
    private val _scanState = MutableStateFlow(MeshtasticScanState())

    override val status: StateFlow<MeshtasticRadioStatus> = _status
    override val nodes: StateFlow<List<MeshtasticNearbyNode>> = _nodes
    override val scanState: StateFlow<MeshtasticScanState> = _scanState

    override fun scan(timeoutMs: Long) {}
    override fun stopScan() {}
    override fun connect(deviceAddress: String) {}
    override fun disconnect() {}

    override fun sendRawDataPacket(
      targetNodeId: Long,
      payload: ByteArray,
      wantAck: Boolean,
      channel: Int,
      hopLimit: Int,
    ): Long? {
      attempts.add(targetNodeId to payload.copyOf())
      return nextId++
    }

    override fun setListener(listener: MeshtasticRadioListener?) {}
    override fun close() {}
  }
}
