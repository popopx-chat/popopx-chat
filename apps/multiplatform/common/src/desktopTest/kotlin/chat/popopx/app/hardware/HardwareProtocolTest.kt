package chat.popopx.app.hardware

import chat.popopx.meshtastic.hardware.PopopxHardwareAppendKind
import chat.popopx.meshtastic.hardware.PopopxHardwareBase64
import chat.popopx.meshtastic.hardware.PopopxHardwareBleFraming
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeCrypto
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeErrors
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeException
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeJson
import chat.popopx.meshtastic.hardware.PopopxHardwareControl
import chat.popopx.meshtastic.hardware.PopopxHardwareControlKind
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshAssembler
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshErrors
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshException
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshFragmenter
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshLimits
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshPacket
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshType
import chat.popopx.meshtastic.hardware.PopopxHardwarePairingFrames
import chat.popopx.meshtastic.hardware.PopopxHardwareRejection
import chat.popopx.meshtastic.hardware.PopopxPairErrors
import chat.popopx.meshtastic.hardware.PopopxPairException
import chat.popopx.meshtastic.hardware.PopopxPairLimits
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairProvision
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import chat.popopx.meshtastic.hardware.PopopxPairSmpConfig
import chat.popopx.meshtastic.hardware.PopopxPairXftpConfig
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HardwareProtocolTest {
  private fun randomBytes(count: Int, seed: Int = 1): ByteArray =
    ByteArray(count) { ((it * 37 + seed * 101 + 7) and 0xff).toByte() }

  private fun pairError(code: Int, block: () -> Unit) {
    val error = assertFailsWith<PopopxPairException> { block() }
    assertEquals(code, error.code, error.message)
  }

  private fun meshError(code: Int, block: () -> Unit) {
    val error = assertFailsWith<PopopxHardwareMeshException> { block() }
    assertEquals(code, error.code, error.message)
  }

  private fun bridgeError(code: Int, block: () -> Unit) {
    val error = assertFailsWith<PopopxHardwareBridgeException> { block() }
    assertEquals(code, error.code, error.message)
  }

  private fun identity(id: String): chat.popopx.meshtastic.hardware.PopopxPairIdentity {
    val random = PopopxPairRandom(SecureRandom())
    while (true) {
      val priv = random.nextBytes(32)
      if (!priv.all { it == 0.toByte() }) return PopopxPairProtocol.identityInit(id, priv, random)
    }
  }

  private fun qrFixture(
    node: chat.popopx.meshtastic.hardware.PopopxPairIdentity,
    code: Long = 123456,
    issued: ULong = 1_700_000_000_000UL,
    ttl: ULong = 300_000UL,
  ): chat.popopx.meshtastic.hardware.PopopxPairQr =
    PopopxPairProtocol.qrCreate(node, 0x07, code, issued, ttl)

  @Test
  fun qrRoundTripAndStrictBase64Url() {
    val node = identity("node-01")
    val qr = qrFixture(node)
    assertEquals(1, qr.version)
    assertEquals("node-01", qr.nodeId)
    assertEquals(7, qr.caps)
    val uri = PopopxPairProtocol.qrUri(qr)
    assertTrue(uri.startsWith("popopx://pair?v=1&p="))
    assertTrue(uri.substringAfter("&p=").let { '=' !in it && '+' !in it && '/' !in it })
    val parsed = PopopxPairProtocol.qrParse(uri)
    assertEquals(qr.version, parsed.version)
    assertEquals(qr.caps, parsed.caps)
    assertEquals(qr.nodeId, parsed.nodeId)
    assertEquals(qr.issuedMs, parsed.issuedMs)
    assertEquals(qr.expiresMs, parsed.expiresMs)
    assertEquals(qr.code, parsed.code)
    assertContentEquals(qr.nodeX25519, parsed.nodeX25519)
    assertContentEquals(qr.nodeEd25519, parsed.nodeEd25519)
    assertContentEquals(qr.nonce, parsed.nonce)
    assertContentEquals(qr.signature, parsed.signature)
    PopopxPairProtocol.qrVerify(parsed, 1_700_000_100_000UL)

    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrParse("popopx://pair?v=1&p=") }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrParse("popopx://pair?v=1&p=AAAA=") }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrParse("popopx://pair?v=1&p=" + "A".repeat(4 * 87) + "=") }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrParse(uri.replace("popopx://pair?v=1&p=", "popopx://pair?v=2&p=")) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrParse("https://example.invalid/x") }

    val encoded = uri.substringAfter("p=")
    val flipped = encoded.substring(0, 10) + if (encoded[10] == 'A') 'B' else 'A' + encoded.substring(11)
    val tampered = assertFailsWith<PopopxPairException> { PopopxPairProtocol.qrVerify(PopopxPairProtocol.qrParse("popopx://pair?v=1&p=$flipped"), 1_700_000_100_000UL) }
    assertTrue(tampered.code == PopopxPairErrors.AUTH || tampered.code == PopopxPairErrors.FORMAT)
  }

  @Test
  fun qrExpiryAndCodeFormatting() {
    val node = identity("node-exp")
    val qr = qrFixture(node, code = 42)
    pairError(PopopxPairErrors.EXPIRED) { PopopxPairProtocol.qrVerify(qr, 1_699_999_999_999UL) }
    pairError(PopopxPairErrors.EXPIRED) { PopopxPairProtocol.qrVerify(qr, 1_700_000_300_001UL) }
    PopopxPairProtocol.qrVerify(qr, 1_700_000_300_000UL)
    assertEquals("000042", PopopxPairProtocol.formatCode(42))
    assertEquals("999999", PopopxPairProtocol.formatCode(999_999))
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.formatCode(1_000_000) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.formatCode(-1) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrCreate(node, 0, 1, 1000UL, 1000UL) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrCreate(node, 8, 1, 1000UL, 1000UL) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrCreate(node, 7, 1_000_000, 1000UL, 1000UL) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.qrCreate(node, 7, 1, 1000UL, 0UL) }
  }

  @Test
  fun hexAndIdentityValidation() {
    assertTrue(PopopxPairProtocol.isValidId("node-01"))
    assertTrue(PopopxPairProtocol.isValidId("!"))
    assertTrue(!PopopxPairProtocol.isValidId(""))
    assertTrue(!PopopxPairProtocol.isValidId("bad id"))
    assertTrue(!PopopxPairProtocol.isValidId("x".repeat(65)))
    assertTrue(!PopopxPairProtocol.isValidId("é"))
    val node = identity("valid")
    assertTrue(node.isValid())
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.identityInit("bad id", randomBytes(32, 2)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.identityInit("ok", ByteArray(32)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.identityInit("ok", ByteArray(31)) }
    val code = PopopxPairProtocol.codeGenerate()
    assertTrue(code in 0 until 1_000_000)
  }

  @Test
  fun helloAckHandshakeAndCodeBinding() {
    val node = identity("node-02")
    val phone = identity("phone-02")
    val qr = qrFixture(node, code = 123456)
    val now = 1_700_000_050_000UL
    val helloPacket = PopopxPairProtocol.helloCreate(phone, qr, 123456, now)
    assertTrue(helloPacket.size in 179..320)
    val hello = PopopxPairProtocol.helloParse(helloPacket)
    assertEquals("phone-02", hello.phoneId)
    assertEquals(qr.nonce.toList(), hello.nodeNonce.toList())
    PopopxPairProtocol.helloVerify(hello, qr, now + 100UL)

    pairError(PopopxPairErrors.CODE) {
      val wrong = PopopxPairProtocol.helloParse(PopopxPairProtocol.helloCreate(phone, qr, 654321, now))
      PopopxPairProtocol.helloVerify(wrong, qr, now + 100UL)
    }
    val tamperedBytes = helloPacket.copyOf()
    tamperedBytes[tamperedBytes.size - 1] = ((tamperedBytes.last().toInt() xor 0x01)).toByte()
    val tamperedHello = PopopxPairProtocol.helloParse(tamperedBytes)
    pairError(PopopxPairErrors.AUTH) { PopopxPairProtocol.helloVerify(tamperedHello, qr, now + 100UL) }
    val badMagic = helloPacket.copyOf()
    badMagic[0] = 'X'.code.toByte()
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.helloParse(badMagic) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.helloParse(helloPacket.copyOf(helloPacket.size - 1)) }
    pairError(PopopxPairErrors.EXPIRED) { PopopxPairProtocol.helloVerify(hello, qr, 1_700_000_300_001UL) }

    val ack = PopopxPairProtocol.ackBuild(node, 0x07, qr.nonce, hello.phoneNonce, now + 500UL)
    assertTrue(ack.size in 176..320)
    PopopxPairProtocol.ackVerify(ack, qr, hello, now + 600UL)
    val tamperedAck = ack.copyOf().also { it[it.lastIndex] = ((it.last().toInt() xor 0x01)).toByte() }
    pairError(PopopxPairErrors.AUTH) { PopopxPairProtocol.ackVerify(tamperedAck, qr, hello, now + 600UL) }
    val otherHello = PopopxPairProtocol.helloParse(PopopxPairProtocol.helloCreate(phone, qr, 123456, now))
    pairError(PopopxPairErrors.AUTH) { PopopxPairProtocol.ackVerify(ack, qr, otherHello, now + 600UL) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.ackVerify(ack.copyOf(100), qr, hello, now + 600UL) }
  }

  @Test
  fun provisionEncodeDecodeAndLimits() {
    val smp = PopopxPairSmpConfig(
      host = "smp.example.invalid",
      port = 5223,
      relayAddress = "smp://relay-key@relay.example.invalid",
      queueId = "queue-one",
      recipientFp = "fp-one",
      recipientKey = randomBytes(32, 3),
    )
    val xftp = PopopxPairXftpConfig(
      relayAddress = "xftp://xftp-key@files.example.invalid",
      queueId = "xqueue-one",
      recipientKey = randomBytes(32, 4),
    )
    val both = PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp, xftp))
    assertTrue(both.copyOfRange(0, 4).contentEquals("PPV1".toByteArray()))
    assertEquals(1, both[4].toInt())
    assertEquals(3, both[5].toInt())
    val decoded = PopopxPairProtocol.provisionDecode(both)
    val decodedSmp = assertNotNull(decoded.smp)
    assertEquals(smp.host, decodedSmp.host)
    assertEquals(smp.port, decodedSmp.port)
    assertEquals(smp.relayAddress, decodedSmp.relayAddress)
    assertEquals(smp.queueId, decodedSmp.queueId)
    assertEquals(smp.recipientFp, decodedSmp.recipientFp)
    assertContentEquals(smp.recipientKey, decodedSmp.recipientKey)
    val decodedXftp = assertNotNull(decoded.xftp)
    assertEquals(xftp.relayAddress, decodedXftp.relayAddress)
    assertEquals(xftp.queueId, decodedXftp.queueId)
    assertContentEquals(xftp.recipientKey, decodedXftp.recipientKey)
    val smpOnly = PopopxPairProtocol.provisionDecode(PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp, null)))
    assertNotNull(smpOnly.smp)
    assertNull(smpOnly.xftp)
    val xftpOnly = PopopxPairProtocol.provisionDecode(PopopxPairProtocol.provisionEncode(PopopxPairProvision(null, xftp)))
    assertNull(xftpOnly.smp)
    assertNotNull(xftpOnly.xftp)

    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionEncode(PopopxPairProvision(null, null)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp.copy(host = ""), null)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp.copy(recipientKey = ByteArray(32)), null)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp.copy(host = "bad\u0000host"), null)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp.copy(host = "h".repeat(129)), null)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionEncode(PopopxPairProvision(null, xftp.copy(relayAddress = ""))) }
    val maxProvision = PopopxPairProtocol.provisionEncode(
      PopopxPairProvision(
        smp.copy(host = "h".repeat(128), relayAddress = "r".repeat(512), queueId = "q".repeat(512), recipientFp = "f".repeat(64)),
        xftp.copy(relayAddress = "x".repeat(512), queueId = "y".repeat(512)),
      )
    )
    assertTrue(maxProvision.size <= PopopxPairLimits.PROVISION_MAX)
    assertEquals("h".repeat(128), PopopxPairProtocol.provisionDecode(maxProvision).smp?.host)
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionDecode(both.copyOf(both.size + 1)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionDecode(ByteArray(2401)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionDecode(ByteArray(5)) }
    val badVersion = both.copyOf().also { it[4] = 2 }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionDecode(badVersion) }
    val badFlags = both.copyOf().also { it[5] = 0x08 }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionDecode(badFlags) }
    val zeroFlags = both.copyOf().also { it[5] = 0 }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionDecode(zeroFlags) }
    val nulField = PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp.copy(host = "ab"), null))
      .also { it[9] = 0 }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.provisionDecode(nulField) }
  }

  @Test
  fun pairChannel61BytesAndFriendStore() {
    val node = identity("node-03")
    val phone = identity("phone-03")
    val provision = PopopxPairProtocol.provisionEncode(
      PopopxPairProvision(
        PopopxPairSmpConfig("host", 443, "relay", "q", "fp", randomBytes(32, 5)),
        null,
      )
    )
    val nodeFriend = chat.popopx.meshtastic.hardware.PopopxPairFriend(
      friendId = phone.id,
      x25519Pub = phone.x25519Public,
      ed25519Pub = phone.ed25519Public,
      caps = 7,
      pairedAtMs = 1_700_000_000_000UL,
    )
    val blob = PopopxPairProtocol.channelSeal(phone.x25519Private, node.x25519Public, 2, provision)
    assertEquals(PopopxPairLimits.CHANNEL_OVERHEAD + provision.size, blob.size)
    assertEquals(1, blob[0].toInt())
    assertContentEquals(phone.x25519Public, blob.copyOfRange(1, 33))
    val opened = PopopxPairProtocol.channelOpen(node.x25519Private, 2, blob)
    assertContentEquals(provision, opened.plaintext)
    assertContentEquals(phone.x25519Public, opened.senderPublic)
    val forNode = PopopxPairProtocol.channelOpenForNode(node, listOf(nodeFriend), 2, blob)
    assertEquals("phone-03", forNode.first.friendId)
    assertContentEquals(provision, forNode.second)
    pairError(PopopxPairErrors.UNPAIRED) { PopopxPairProtocol.channelOpenForNode(node, emptyList(), 2, blob) }
    pairError(PopopxPairErrors.AUTH) { PopopxPairProtocol.channelOpen(node.x25519Private, 1, blob) }

    val reply = PopopxPairProtocol.channelSeal(node.x25519Private, phone.x25519Public, 2, "PROVISION_OK".toByteArray())
    val phoneOpened = PopopxPairProtocol.channelOpen(phone.x25519Private, 2, reply)
    assertEquals("PROVISION_OK", phoneOpened.plaintext.decodeToString())
    assertContentEquals(node.x25519Public, phoneOpened.senderPublic)

    val tampered = blob.copyOf().also { it[it.lastIndex] = ((it.last().toInt() xor 1)).toByte() }
    pairError(PopopxPairErrors.AUTH) { PopopxPairProtocol.channelOpen(node.x25519Private, 2, tampered) }
    pairError(PopopxPairErrors.AUTH) { PopopxPairProtocol.channelOpen(phone.x25519Private, 2, blob) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.channelSeal(phone.x25519Private, node.x25519Public, 0, byteArrayOf(1)) }
    pairError(PopopxPairErrors.BUFFER) { PopopxPairProtocol.channelSeal(phone.x25519Private, node.x25519Public, 1, ByteArray(4097)) }
    pairError(PopopxPairErrors.ARG) { PopopxPairProtocol.channelSeal(ByteArray(32), node.x25519Public, 1, byteArrayOf(1)) }
    pairError(PopopxPairErrors.ARG) { PopopxPairProtocol.channelSeal(phone.x25519Private, ByteArray(32), 1, byteArrayOf(1)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.channelOpen(node.x25519Private, 2, blob.copyOf(60)) }
    val maxBlob = PopopxPairProtocol.channelSeal(phone.x25519Private, node.x25519Public, 1, ByteArray(4096) { 0x41 })
    assertEquals(61 + 4096, maxBlob.size)
    assertContentEquals(ByteArray(4096) { 0x41 }, PopopxPairProtocol.channelOpen(node.x25519Private, 1, maxBlob).plaintext)

    val friends = List(8) { i ->
      val pub = randomBytes(32, 30 + i)
      chat.popopx.meshtastic.hardware.PopopxPairFriend(
        friendId = "friend-$i",
        x25519Pub = pub,
        ed25519Pub = randomBytes(32, 60 + i),
        caps = (i % 3) + 1,
        pairedAtMs = 1_700_000_000_000UL + i.toULong(),
      )
    }
    val store = PopopxPairProtocol.encodeFriendStore(friends)
    assertTrue(store.copyOfRange(0, 4).contentEquals("PPFS".toByteArray()))
    val decodedFriends = PopopxPairProtocol.decodeFriendStore(store)
    assertEquals(friends.size, decodedFriends.size)
    for (i in friends.indices) {
      val expected = friends[i]
      val actual = decodedFriends[i]
      assertEquals(expected.friendId, actual.friendId)
      assertEquals(expected.caps, actual.caps)
      assertEquals(expected.pairedAtMs, actual.pairedAtMs)
      assertContentEquals(expected.x25519Pub, actual.x25519Pub)
      assertContentEquals(expected.ed25519Pub, actual.ed25519Pub)
    }
    val tamperedStore = store.copyOf().also { it[it.size - 1] = ((it.last().toInt() xor 1)).toByte() }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.decodeFriendStore(tamperedStore) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.encodeFriendStore(friends.dropLast(1) + friends.first()) }
    pairError(PopopxPairErrors.BUFFER) { PopopxPairProtocol.encodeFriendStore(List(9) { friends[it % 8].copy(friendId = "f$it") }) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.decodeFriendStore(store.copyOf(9)) }
    pairError(PopopxPairErrors.FORMAT) { PopopxPairProtocol.decodeFriendStore(store + byteArrayOf(0)) }
  }

  @Test
  fun meshPacketEncodeDecodePaddingAndErrors() {
    val packet = PopopxHardwareMeshPacket(
      type = PopopxHardwareMeshType.MESSAGE.wireValue,
      ttl = 5,
      timestamp = 1_700_000_000L,
      senderId = "PHONEXYZ".toByteArray(),
      recipientId = "ESP32S3!".toByteArray(),
      payload = "hello".toByteArray(),
    )
    val raw = packet.encode()
    assertEquals(14 + 8 + 8 + 5, raw.size)
    assertEquals(packet, PopopxHardwareMeshPacket.decodeExact(raw))
    assertEquals(packet, PopopxHardwareMeshPacket.decode(raw))
    assertEquals(16, packet.packetId.size)
    assertEquals(false, packet.isBroadcast)
    val broadcast = packet.copy(recipientId = null)
    assertTrue(broadcast.isBroadcast)
    assertTrue(packet.copy(recipientId = ByteArray(8) { 0xff.toByte() }).isBroadcast)

    val padded = packet.encode(padded = true)
    assertEquals(256, padded.size)
    assertEquals(256 - raw.size, padded.last().toInt() and 0xff)
    assertEquals(packet, PopopxHardwareMeshPacket.decode(padded))
    assertEquals(packet, PopopxHardwareMeshPacket.decodeExact(padded.copyOfRange(0, raw.size)))
    assertEquals(256, PopopxHardwareMeshPacket.optimalBlockSize(1))
    assertEquals(256, PopopxHardwareMeshPacket.optimalBlockSize(256))
    assertEquals(512, PopopxHardwareMeshPacket.optimalBlockSize(257))
    assertEquals(2500, PopopxHardwareMeshPacket.optimalBlockSize(2500))
    assertEquals(raw.size, PopopxHardwareMeshPacket.unpadLen(padded))

    val signature = ByteArray(64) { it.toByte() }
    val signed = packet.copy(signature = signature).encode()
    assertEquals(packet.copy(signature = signature), PopopxHardwareMeshPacket.decodeExact(signed))
    meshError(PopopxHardwareMeshErrors.FORMAT) {
      packet.copy(version = 2).encode()
    }
    meshError(PopopxHardwareMeshErrors.FORMAT) { packet.copy(senderId = ByteArray(7)).encode() }
    meshError(PopopxHardwareMeshErrors.FORMAT) { packet.copy(recipientId = ByteArray(7)).encode() }
    meshError(PopopxHardwareMeshErrors.FORMAT) { packet.copy(signature = ByteArray(63)).encode() }
    assertNull(PopopxHardwareMeshPacket.decodeExact(ByteArray(10)))
    assertNull(PopopxHardwareMeshPacket.decodeExact(raw.copyOf(raw.size - 1)))
    assertNull(PopopxHardwareMeshPacket.decodeExact(raw.copyOf().also { it[0] = 2 }))
  }

  @Test
  fun fragmentsReassembleOutOfOrderAndEnforceBounds() {
    val payload = ByteArray(100) { (it + 1).toByte() }
    val packet = PopopxHardwareMeshPacket(
      type = PopopxHardwareMeshType.PAIRING_REQUEST.wireValue,
      ttl = 5,
      timestamp = 1234L,
      senderId = "PHONEXYZ".toByteArray(),
      recipientId = "ESP32S3!".toByteArray(),
      payload = payload,
    )
    val fragments = assertNotNull(PopopxHardwareMeshFragmenter.fragment(packet, 30, randomBytes(8, 2)))
    assertEquals(6, fragments.size)
    assertTrue(fragments.all { it.type == PopopxHardwareMeshType.FRAGMENT.wireValue && it.encode().size <= 14 + 8 + 8 + 30 })
    assertNull(PopopxHardwareMeshFragmenter.fragment(packet, 13))
    assertNull(PopopxHardwareMeshFragmenter.fragment(packet.copy(payload = ByteArray(0)), 30))
    assertNull(PopopxHardwareMeshFragmenter.fragment(fragments.first(), 30))
    assertEquals(8, PopopxHardwareMeshFragmenter.randomFragmentId().size)

    val assembler = PopopxHardwareMeshAssembler(lifetimeMs = 30_000L)
    val order = intArrayOf(5, 0, 4, 2, 3, 1)
    for ((step, index) in order.withIndex()) {
      val outcome = assembler.append(fragments[index], 1000L)
      assertEquals(PopopxHardwareMeshType.PAIRING_REQUEST.wireValue, outcome.originalType)
      if (step == order.lastIndex) {
        assertEquals(PopopxHardwareAppendKind.COMPLETE, outcome.kind)
        assertContentEquals(payload, outcome.data)
      } else {
        assertEquals(PopopxHardwareAppendKind.STORED, outcome.kind)
      }
    }
    assertEquals(0, assembler.inFlightCount)

    // duplicate replacement keeps byte accounting correct
    var dupOutcome: chat.popopx.meshtastic.hardware.PopopxHardwareAssemblerOutcome? = null
    for (n in 0 until 2) {
      for (fragment in fragments) {
        dupOutcome = assembler.append(fragment, 3000L)
        if (dupOutcome?.kind == PopopxHardwareAppendKind.COMPLETE) break
      }
    }
    assertEquals(PopopxHardwareAppendKind.COMPLETE, dupOutcome?.kind)
    assertContentEquals(payload, dupOutcome?.data)

    // oversized stream is rejected and removed
    val tightAssembler = PopopxHardwareMeshAssembler(maxReassembledBytes = 10)
    val first = tightAssembler.append(fragments[0], 1000L)
    assertEquals(PopopxHardwareAppendKind.REJECTED, first.kind)
    assertEquals(PopopxHardwareRejection.OVERSIZED, first.rejection)
    assertEquals(0, tightAssembler.inFlightCount)

    // expired stream rejection
    val expiring = PopopxHardwareMeshAssembler(lifetimeMs = 100)
    assertEquals(PopopxHardwareAppendKind.STORED, expiring.append(fragments[0], 1000L).kind)
    assertEquals(1, expiring.prune(1101L))
    assertEquals(0, expiring.inFlightCount)
    assertEquals(PopopxHardwareAppendKind.STORED, expiring.append(fragments[0], 2000L).kind)
    val expired = expiring.append(fragments[1], 2200L)
    assertEquals(PopopxHardwareAppendKind.REJECTED, expired.kind)
    assertEquals(PopopxHardwareRejection.EXPIRED, expired.rejection)
    assertEquals(0, expiring.inFlightCount)

    // malformed header & too-many-in-flight
    val malformed = fragments[0].copy(payload = fragments[0].payload.copyOf(12))
    assertEquals(PopopxHardwareRejection.MALFORMED_HEADER, PopopxHardwareMeshAssembler().append(malformed, 1L).rejection)
    val oneSlot = PopopxHardwareMeshAssembler(maxInFlight = 1)
    assertEquals(PopopxHardwareAppendKind.STORED, oneSlot.append(fragments[0], 1L).kind)
    val otherFragments = PopopxHardwareMeshFragmenter.fragment(packet, 30, randomBytes(8, 77))!!
    val tooMany = oneSlot.append(otherFragments[0], 2L)
    assertEquals(PopopxHardwareRejection.TOO_MANY_IN_FLIGHT, tooMany.rejection)
  }

  @Test
  fun controlFrameParsing() {
    val reg = PopopxHardwareControl.parse("SYS_POPOPX_REQ:abc:def".toByteArray())!!
    assertEquals(PopopxHardwareControlKind.PAIRING_REQUEST, reg.kind)
    assertEquals("abc:def", reg.argumentText)
    assertNull(PopopxHardwareControl.parse("SYS_POPOPX_REQ:".toByteArray()))

    val hex = "AbCdEf0123456789".repeat(4)
    val ack = PopopxHardwareControl.parse("SYS_POPOPX_ACK:$hex".toByteArray())!!
    assertEquals(PopopxHardwareControlKind.PAIRING_ACK, ack.kind)
    assertEquals(hex, ack.canonical)
    assertNull(PopopxHardwareControl.parse("SYS_POPOPX_ACK:abc".toByteArray()))
    assertNull(PopopxHardwareControl.parse("SYS_POPOPX_ACK:${hex}0".toByteArray()))

    assertEquals("id:1", PopopxHardwareControl.parse("BRIDGED_ACK:id:1".toByteArray())!!.argumentText)
    assertNull(PopopxHardwareControl.parse("BRIDGED_ACK:".toByteArray()))
    assertNull(PopopxHardwareControl.parse(("BRIDGED_ACK:" + "x".repeat(129)).toByteArray()))
    assertEquals("dir", PopopxHardwareControl.parse("BLE_ACK:dir".toByteArray())!!.argumentText)
    assertEquals("r", PopopxHardwareControl.parse("PPXREV1_REG:r".toByteArray())!!.argumentText)
    assertEquals("g", PopopxHardwareControl.parse("PPXREV1_REG_ACK:g".toByteArray())!!.argumentText)
    assertEquals("n", PopopxHardwareControl.parse("PPXREV1_REG_NACK:n".toByteArray())!!.argumentText)
    assertNull(PopopxHardwareControl.parse("PPXREV1_REG:".toByteArray()))
    assertNull(PopopxHardwareControl.parse(("PPXREV1_REG:" + "r".repeat(8193)).toByteArray()))
    assertNull(PopopxHardwareControl.parse("other".toByteArray()))

    val upper = hex.uppercase()
    val idFrame = PopopxHardwareControl.parse("PPXID1:$upper".toByteArray())!!
    assertEquals(PopopxHardwareControlKind.MESH_IDENTITY, idFrame.kind)
    assertEquals(upper, idFrame.argumentText)
    assertEquals(upper.lowercase(), idFrame.canonical)
    assertNull(PopopxHardwareControl.parse("PPXID1:xyz".toByteArray()))
  }

  @Test
  fun base64AndBridgeJsonAndNative61ByteCarrier() {
    for (text in listOf("", "f", "fo", "foo", "foob", "fooba", "foobar", "hello world")) {
      val encoded = PopopxHardwareBase64.encode(text.toByteArray())
      assertEquals(java.util.Base64.getEncoder().encodeToString(text.toByteArray()), encoded)
      assertContentEquals(text.toByteArray(), PopopxHardwareBase64.decode(encoded))
    }
    assertContentEquals("f".toByteArray(), PopopxHardwareBase64.decode("Zg=="))
    assertContentEquals("fo".toByteArray(), PopopxHardwareBase64.decode("Zm8="))
    assertContentEquals("fo".toByteArray(), PopopxHardwareBase64.decode("Zm8"))
    assertNull(PopopxHardwareBase64.decode("A"))
    assertNull(PopopxHardwareBase64.decode("A==="))
    assertNull(PopopxHardwareBase64.decode("AA=A"))
    assertContentEquals(byteArrayOf(1), PopopxHardwareBase64.decode("AR=="))
    assertNull(PopopxHardwareBase64.decode("AAAA="))
    assertNull(PopopxHardwareBase64.decode("Zm9!"))
    assertNull(PopopxHardwareBase64.decode("Zg==="))

    val nodePriv = randomBytes(32, 10)
    val nodePub = chat.popopx.meshtastic.hardware.PopopxPairProtocol.identityInit("node-bridge", nodePriv).x25519Public
    val phonePriv = randomBytes(32, 11)
    val phoneId = chat.popopx.meshtastic.hardware.PopopxPairProtocol.identityInit("phone-bridge", phonePriv)
    val rawId = "  msg-001\t"
    val normalized = PopopxHardwareBridgeCrypto.normalizeMessageId(rawId)!!
    assertEquals("msg-001", normalized.decodeToString())
    assertNull(PopopxHardwareBridgeCrypto.normalizeMessageId(" \t\r\n\u000b\u000c "))
    assertNull(PopopxHardwareBridgeCrypto.normalizeMessageId("m".repeat(129)))
    val plaintext = "bridge hello".toByteArray()
    val blob = PopopxHardwareBridgeCrypto.seal(phoneId.x25519Private, nodePub, rawId.toByteArray(), plaintext, nonceOverride = randomBytes(12, 13))
    assertEquals(61 + plaintext.size, blob.size)
    assertEquals(1, blob[0].toInt())
    val opened = PopopxHardwareBridgeCrypto.open(nodePriv, blob, rawId)
    assertContentEquals(plaintext, opened.plaintext)
    assertContentEquals(phoneId.x25519Public, opened.senderPublicKey)
    assertNotEquals(0, blob.copyOfRange(1, 33).sumOf { it.toInt() and 0xff })

    // JSON transport matches firmware top-level parser and base64
    val json = PopopxHardwareBridgeJson.encode(rawId, blob)
    val parsed = assertNotNull(PopopxHardwareBridgeJson.parse(json))
    assertContentEquals(rawId.toByteArray(), parsed.rawMessageId)
    assertContentEquals(blob, parsed.ciphertext)
    val parsedOpen = PopopxHardwareBridgeCrypto.open(nodePriv, parsed.ciphertext, parsed.rawMessageId)
    assertContentEquals(plaintext, parsedOpen.plaintext)
    val orderSwapped = "{\"ciphertext\":\"${PopopxHardwareBase64.encode(blob)}\",\"message_id\":\"msg-001\"}".toByteArray()
    val parsedSwapped = assertNotNull(PopopxHardwareBridgeJson.parse(orderSwapped))
    assertEquals("msg-001", parsedSwapped.rawMessageId.decodeToString())
    assertContentEquals(blob, parsedSwapped.ciphertext)
    assertNotNull(PopopxHardwareBridgeJson.parse("{\"message_id\":\"m\",\"ciphertext\":\"AAAA\",\"extra\":{\"a\":[1,true,null]}}".toByteArray()))
    assertNull(PopopxHardwareBridgeJson.parse("{\"message_id\":\"m\"}".toByteArray()))
    assertNull(PopopxHardwareBridgeJson.parse("{\"message_id\":\"\",\"ciphertext\":\"\"}".toByteArray()))
    assertNull(PopopxHardwareBridgeJson.parse("[]".toByteArray()))
    assertNull(PopopxHardwareBridgeJson.parse("{\"message_id\":\"\\u0000\",\"ciphertext\":\"\"}".toByteArray()))
    assertNull(PopopxHardwareBridgeJson.parse("{\"message_id\":\"\\u00e9\",\"ciphertext\":\"\"}".toByteArray()))

    // tamper and boundary checks on 61-byte carrier
    val bad = blob.copyOf().also { it[it.lastIndex] = ((it.last().toInt() xor 1)).toByte() }
    bridgeError(PopopxHardwareBridgeErrors.AUTH) { PopopxHardwareBridgeCrypto.open(nodePriv, bad, rawId) }
    bridgeError(PopopxHardwareBridgeErrors.AUTH) { PopopxHardwareBridgeCrypto.open(nodePriv, blob, "other-id") }
    bridgeError(PopopxHardwareBridgeErrors.FORMAT) { PopopxHardwareBridgeCrypto.open(nodePriv, blob.copyOf(60), rawId) }
    bridgeError(PopopxHardwareBridgeErrors.FORMAT) { PopopxHardwareBridgeCrypto.open(nodePriv, blob.copyOf() + ByteArray(0) + ByteArray(1988) { 0 }, rawId) }
    bridgeError(PopopxHardwareBridgeErrors.FORMAT) { PopopxHardwareBridgeCrypto.open(nodePriv, blob.copyOf().also { it[0] = 2 }, rawId) }
    bridgeError(PopopxHardwareBridgeErrors.ARG) { PopopxHardwareBridgeCrypto.open(ByteArray(32), blob, rawId) }
    bridgeError(PopopxHardwareBridgeErrors.ARG) { PopopxHardwareBridgeCrypto.seal(phoneId.x25519Private, nodePub, ByteArray(0), plaintext) }
    bridgeError(PopopxHardwareBridgeErrors.ARG) { PopopxHardwareBridgeCrypto.seal(phoneId.x25519Private, ByteArray(32), rawId.toByteArray(), plaintext) }
    bridgeError(PopopxHardwareBridgeErrors.TOO_LARGE) { PopopxHardwareBridgeCrypto.seal(phoneId.x25519Private, nodePub, rawId.toByteArray(), ByteArray(1988)) }
    val maxPlain = ByteArray(1987) { (it and 0x7f).toByte() }
    val maxBlob = PopopxHardwareBridgeCrypto.seal(phoneId.x25519Private, nodePub, rawId.toByteArray(), maxPlain, nonceOverride = randomBytes(12, 14))
    assertEquals(2048, maxBlob.size)
    assertContentEquals(maxPlain, PopopxHardwareBridgeCrypto.open(nodePriv, maxBlob, rawId).plaintext)
  }

  @Test
  fun pairFramesAndBleFragmentationFitNegotiatedMtu() {
    val phoneId = randomBytes(8, 20)
    val hello = PopopxHardwareMeshPacket(
      type = PopopxHardwareMeshType.PAIRING_REQUEST.wireValue,
      ttl = 5,
      timestamp = 100L,
      senderId = phoneId,
      recipientId = PopopxHardwarePairingFrames.NODE_SENDER_ID,
      payload = ByteArray(242) { 0x41 },
    )
    val directFrames = assertNotNull(PopopxHardwareBleFraming.framesForWrite(hello, 517))
    assertEquals(1, directFrames.size)
    assertEquals(14 + 8 + 8 + 242, directFrames[0].size)
    assertEquals(512, PopopxHardwareBleFraming.effectiveWriteFrameLimit(517))
    assertEquals(20, PopopxHardwareBleFraming.effectiveWriteFrameLimit(23))
    assertEquals(512, PopopxHardwareBleFraming.effectiveWriteFrameLimit(4096))

    val provisionPayload = PopopxHardwarePairingFrames.channelPayload(2, ByteArray(61 + 2000) { (it and 0x7f).toByte() })
    val packet = PopopxHardwarePairingFrames.pairingRequest(phoneId, provisionPayload, 100L)
    assertEquals(PopopxHardwareMeshLimits.HOP_TTL_MIN, packet.ttl)
    assertTrue(PopopxHardwareMeshPacket.decode(packet.encode())!!.senderId.contentEquals(phoneId))
    val frames = assertNotNull(PopopxHardwareBleFraming.framesForWrite(packet, 517))
    assertTrue(frames.size > 1)
    assertTrue(frames.all { it.size <= 512 })
    val assembler = PopopxHardwareMeshAssembler(lifetimeMs = 60_000L, maxInFlight = 16, maxReassembledBytes = 5120)
    var complete: chat.popopx.meshtastic.hardware.PopopxHardwareAssemblerOutcome? = null
    for (frame in frames) {
      val packetDecoded = assertNotNull(PopopxHardwareMeshPacket.decode(frame))
      assertEquals(PopopxHardwareMeshType.FRAGMENT.wireValue, packetDecoded.type)
      assertEquals(PopopxHardwareMeshLimits.HOP_TTL_MIN, packetDecoded.ttl)
      assertContentEquals(phoneId, packetDecoded.senderId)
      assertContentEquals(PopopxHardwarePairingFrames.NODE_SENDER_ID, packetDecoded.recipientId)
      val outcome = assembler.append(packetDecoded, 1000L)
      if (outcome.kind == PopopxHardwareAppendKind.COMPLETE) complete = outcome
    }
    assertEquals(PopopxHardwareAppendKind.COMPLETE, complete?.kind)
    assertEquals(PopopxHardwareMeshType.PAIRING_REQUEST.wireValue, complete?.originalType)
    assertContentEquals(provisionPayload, complete?.data)
    assertNull(PopopxHardwareBleFraming.framesForWrite(packet, 23))
    assertNull(PopopxHardwareBleFraming.framesForWrite(packet.copy(payload = ByteArray(0)), 23))
  }

  @Test
  fun pairingHelloAndProvisionRequestsUseDirectSingleHopTtl() {
    val phoneId = randomBytes(8, 22)
    val helloRequest = PopopxHardwarePairingFrames.pairingRequest(phoneId, ByteArray(32) { 1 }, 100L)
    val provisionRequest = PopopxHardwarePairingFrames.pairingRequest(
      phoneId,
      PopopxHardwarePairingFrames.channelPayload(2, ByteArray(61 + 32) { 2 }),
      100L,
    )
    for ((label, packet) in listOf("PAIR_HELLO" to helloRequest, "PAIR_PROV" to provisionRequest)) {
      assertEquals(PopopxHardwareMeshLimits.HOP_TTL_MIN, packet.ttl, "$label must be direct single-hop")
      val decoded = assertNotNull(PopopxHardwareMeshPacket.decode(packet.encode()))
      assertEquals(PopopxHardwareMeshLimits.HOP_TTL_MIN, decoded.ttl, "$label wire TTL")
      assertEquals(1, packet.encode()[2].toInt() and 0xff, "$label TTL byte")
    }
  }

  @Test
  fun pairingFramesRejectInvalidSenderAndChannelEnvelopeParsing() {
    val phoneId = randomBytes(8, 21)
    meshError(PopopxHardwareMeshErrors.FORMAT) {
      PopopxHardwarePairingFrames.pairingRequest(ByteArray(8), byteArrayOf(1), 1L)
    }
    meshError(PopopxHardwareMeshErrors.FORMAT) {
      PopopxHardwarePairingFrames.pairingRequest("ESP32S3!".toByteArray(), byteArrayOf(1), 1L)
    }
    meshError(PopopxHardwareMeshErrors.ARG) {
      PopopxHardwarePairingFrames.pairingRequest(phoneId, ByteArray(0), 1L)
    }
    meshError(PopopxHardwareMeshErrors.ARG) { PopopxHardwarePairingFrames.channelPayload(3, byteArrayOf(1)) }
    assertNull(PopopxHardwarePairingFrames.parseChannelPayload(byteArrayOf(2)))
    assertNull(PopopxHardwarePairingFrames.parseChannelPayload(byteArrayOf(9, 1)))
    val envelope = assertNotNull(PopopxHardwarePairingFrames.parseChannelPayload(byteArrayOf(1, 2, 3, 4)))
    assertEquals(1, envelope.kind)
    assertContentEquals(byteArrayOf(2, 3, 4), envelope.blob)
    val ackPacket = PopopxHardwarePairingFrames.pairingAckPacket(
      PopopxHardwarePairingFrames.NODE_SENDER_ID,
      phoneId,
      ByteArray(200) { 1 },
      55L,
    )
    val decodedAck = assertNotNull(PopopxHardwareMeshPacket.decode(ackPacket.encode()))
    assertEquals(PopopxHardwareMeshType.PAIRING_ACK.wireValue, decodedAck.type)
    assertTrue(PopopxHardwarePairingFrames.isNodeSender(decodedAck.senderId))
    assertTrue(PopopxHardwareMeshLimits.NODE_SENDER_ID == "ESP32S3!")
  }
}
