package chat.popopx.app.embedded

import chat.popopx.common.crypto.chacha20Poly1305Open
import chat.popopx.common.crypto.chacha20Poly1305Seal
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.embedded.POPOPX_PECS_BIND_BYTES
import chat.popopx.common.embedded.POPOPX_PECS_BIND_LABEL
import chat.popopx.common.embedded.POPOPX_PECS_BIND_MAGIC
import chat.popopx.common.embedded.PopopxPecsBleSession
import chat.popopx.common.embedded.PopopxPecsCaps
import chat.popopx.common.embedded.popopxPecsEd25519ToX25519Public
import chat.popopx.common.embedded.popopxPecsEd25519ToX25519Seed
import chat.popopx.common.embedded.popopxPecsIssueCredential
import chat.popopx.common.embedded.PopopxPecsPairOffer
import chat.popopx.common.embedded.PopopxPecsReplayWindow
import chat.popopx.common.embedded.PopopxPecsSessionError
import chat.popopx.common.embedded.PopopxPecsSessionPhase
import chat.popopx.common.embedded.PopopxPecsWire
import chat.popopx.common.embedded.popopxPecsLabel32
import chat.popopx.common.embedded.popopxPecsNodeId
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxNoiseTransportKeys
import chat.popopx.common.mesh.PopopxNoiseXXHandshake
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The initiator arm against the embedded SDK's own transcript pins (`tests/test_session.c`):
 * seeds id 0x00..0x1f, idr 0x20..0x3f, eph_i 0x40..0x5f, eph_r 0x60..0x7f — the same vectors the
 * C SDK validates against its independent Python reference. The `popopx-embedded` dialect differs
 * from standard Noise in one observable way: an empty handshake payload omits the AEAD field
 * entirely (`if (payload_len)` in `write_msg3`), which is why M2 is 80 bytes and M3 is 48.
 */
class PopopxPecsSessionTest {
  private val ownerSeed: ByteArray = ByteArray(32) { it.toByte() }
  private val ownerPublic: ByteArray = requireNotNull(ed25519PublicKey(ownerSeed))
  private val deviceSeed: ByteArray = ByteArray(32) { (0x20 + it).toByte() }
  private val devicePublic: ByteArray = requireNotNull(ed25519PublicKey(deviceSeed))
  private val initiatorEphemeral: ByteArray = ByteArray(32) { (0x40 + it).toByte() }
  private val responderEphemeral: ByteArray = ByteArray(32) { (0x60 + it).toByte() }
  private val nonce: ByteArray = ByteArray(16) { it.toByte() }
  private val clockSeconds = 1767225700L

  // MARK: - pinned transcript (popopx-embedded tests/test_session.c)

  private val pinnedM1 = "79a631eede1bf9c98f12032cdeadd0e7a079398fc786b88cc846ec89af85a51a"
  private val pinnedM2 =
    "675dd574ed7789310b3d2e7681f3790b466c773b1521fecf36577958371ea52f" +
      "ccede1248f6ef0d862f3a5028b6587f1d54814401e345a7a732c192b6d8c26ec" +
      "ad98cf9836698193f8ad153245512f3b"
  private val pinnedM3 =
    "f926aeae328fce7068bce767ffe250f3e03cd745a73f97e4e7fea90f7e574b90" +
      "e0ac34bd40b7c0bfbda27b58fe8bab99"
  private val pinnedHandshakeHash = "5502591eaa31d35e1f4166bbd4419bbefe077b71c5117ed0f0b570f3c9d8b06c"
  private val pinnedBindInitiator =
    "b703a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8" +
      "1f7d11601144d6793665fedb78e92444f6a0b34dc865acc4beff4841c34bb7f5" +
      "9eed8afa13d58d162e0ceaa614cc52196d0a3caefb92dd651ee7a1e2858c600d"
  private val pinnedBindResponder =
    "b729acbae141bccaf0b22e1a94d34d0bc7361e526d0bfe12c89794bc9322966d" +
      "d7bdd931d2544c4a7b37ac7865b41785ece8929469c4390f04ea86941ef1a9d7" +
      "12d2be9032105027afadaabaea37184056cc550cb0004bfd61a9f3ec6403222505"

  private fun deviceXIdentity(): PopopxMeshIdentity = requireNotNull(
    PopopxMeshIdentity.of(
      requireNotNull(popopxPecsEd25519ToX25519Seed(deviceSeed)),
      requireNotNull(popopxPecsEd25519ToX25519Public(devicePublic)),
    )
  )

  private fun offer(): PopopxPecsPairOffer = requireNotNull(PopopxPecsPairOffer.fromRecord(devicePublic, nonce, 0L))

  private fun newSession(clock: Long = clockSeconds): PopopxPecsBleSession = requireNotNull(
    PopopxPecsBleSession.create(
      ownerSeed = ownerSeed,
      ownerPublicKey = ownerPublic,
      offer = offer(),
      ephemeralSeed = initiatorEphemeral,
      clockSeconds = { clock },
    )
  )

  private fun newResponder(): PopopxNoiseXXHandshake = PopopxNoiseXXHandshake.create(
    role = PopopxNoiseXXHandshake.Role.RESPONDER,
    localIdentity = deviceXIdentity(),
    ephemeralSeed = responderEphemeral,
    hashProtocolName = true,
    omitEmptyPayloadField = true,
  )

  private fun controlFrame(kind: Int, body: ByteArray, flags: Int = 0): ByteArray =
    PopopxPecsWire.header(
      type = PopopxPecsWire.TYPE_CONTROL,
      flags = flags,
      src = popopxPecsNodeId(devicePublic),
      dst = popopxPecsNodeId(ownerPublic),
      seq = 0,
      payloadBytes = 1 + body.size,
    ) + byteArrayOf(kind.toByte()) + body

  private fun controlBody(frame: ByteArray): ByteArray {
    val parsed = requireNotNull(PopopxPecsWire.parse(frame))
    assertEquals(PopopxPecsWire.TYPE_CONTROL, parsed.type)
    assertEquals(PopopxPecsWire.KIND_HANDSHAKE, parsed.payload[0].toInt())
    return parsed.payload.copyOfRange(1, parsed.payload.size)
  }

  private fun deviceBind(hash: ByteArray): ByteArray {
    val signature = requireNotNull(
      ed25519Sign(deviceSeed, popopxPecsLabel32(POPOPX_PECS_BIND_LABEL) + hash + devicePublic)
    )
    return byteArrayOf(POPOPX_PECS_BIND_MAGIC.toByte()) + devicePublic + signature
  }

  private fun deviceCredential(
    capabilities: Int = PopopxPecsCaps.MESSAGE,
    notBefore: Long = 0L,
    notAfter: Long = 0L,
    subject: ByteArray = devicePublic,
  ) = requireNotNull(
    popopxPecsIssueCredential(
      issuerSeed = ownerSeed,
      issuerPublicKey = ownerPublic,
      subjectPublicKey = subject,
      capabilities = capabilities,
      serial = 42L,
      notBeforeSeconds = notBefore,
      notAfterSeconds = notAfter,
      label = "device".encodeToByteArray(),
    )
  )

  private fun dataFrame(
    key: ByteArray,
    seq: Long,
    topic: String,
    payload: ByteArray,
    flags: Int = PopopxPecsWire.FLAG_ENCRYPTED,
  ): ByteArray {
    val topicBytes = topic.encodeToByteArray()
    val plaintext = byteArrayOf(topicBytes.size.toByte()) + topicBytes + payload
    val header = PopopxPecsWire.header(
      type = PopopxPecsWire.TYPE_DATA,
      flags = flags,
      src = popopxPecsNodeId(devicePublic),
      dst = popopxPecsNodeId(ownerPublic),
      seq = seq,
      payloadBytes = plaintext.size + 16,
    )
    val aad = header.copyOf().also { it[5] = 0 }
    val sealed = requireNotNull(chacha20Poly1305Seal(key, PopopxPecsWire.nonce(seq), plaintext, aad))
    return header + sealed
  }

  private class Established(
    val session: PopopxPecsBleSession,
    val responderKeys: PopopxNoiseTransportKeys,
    val handshakeHash: ByteArray,
  )

  /** Runs the whole handshake + credential exchange against a faithful responder. */
  private fun establish(): Established {
    val session = newSession()
    val responder = newResponder()
    val m1 = controlBody(session.start())
    responder.consume(m1)
    val m2 = responder.nextMessage(ByteArray(0))
    val out = session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, m2))
    assertEquals(2, out.size)
    responder.consume(controlBody(out[0]))
    val result = responder.finalize()
    session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, deviceBind(result.handshakeHash)))
    assertEquals(PopopxPecsSessionPhase.AWAITING_CREDENTIAL, session.phase)
    session.receive(controlFrame(PopopxPecsWire.KIND_CREDENTIAL, deviceCredential().encoded))
    assertEquals(PopopxPecsSessionPhase.ACTIVE, session.phase)
    return Established(session, result.transportKeys, result.handshakeHash)
  }

  // MARK: - transcript pins

  @Test
  fun theHandshakeTranscriptMatchesTheCReference() {
    val session = newSession()
    val responder = newResponder()

    val m1Frame = session.start()
    val parsedM1 = requireNotNull(PopopxPecsWire.parse(m1Frame))
    assertEquals(PopopxPecsWire.TYPE_CONTROL, parsedM1.type)
    assertEquals(popopxPecsNodeId(ownerPublic), parsedM1.src)
    assertEquals(popopxPecsNodeId(devicePublic), parsedM1.dst)
    val m1 = parsedM1.payload.copyOfRange(1, parsedM1.payload.size)
    assertEquals(32, m1.size)
    assertEquals(pinnedM1, hexEncode(m1))

    responder.consume(m1)
    val m2 = responder.nextMessage(ByteArray(0))
    assertEquals(80, m2.size)
    assertEquals(pinnedM2, hexEncode(m2))

    val out = session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, m2))
    assertEquals(2, out.size)
    val m3 = controlBody(out[0])
    assertEquals(48, m3.size)
    assertEquals(pinnedM3, hexEncode(m3))
    val initiatorBind = controlBody(out[1])
    assertEquals(POPOPX_PECS_BIND_BYTES, initiatorBind.size)
    assertEquals(pinnedBindInitiator, hexEncode(initiatorBind))
    assertEquals(pinnedHandshakeHash, hexEncode(requireNotNull(session.handshakeHash)))

    responder.consume(m3)
    val result = responder.finalize()
    assertEquals(pinnedHandshakeHash, hexEncode(result.handshakeHash))
    // The responder's bind packet, built with the shared primitives, is the SDK's second pin.
    assertEquals(pinnedBindResponder, hexEncode(deviceBind(result.handshakeHash)))
    assertEquals(PopopxPecsSessionPhase.BINDING, session.phase)
  }

  @Test
  fun theOwnerCredentialIsPresentedAfterTheDeviceBind() {
    val session = newSession()
    val responder = newResponder()
    responder.consume(controlBody(session.start()))
    val m2 = responder.nextMessage(ByteArray(0))
    val out = session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, m2))
    responder.consume(controlBody(out[0]))
    val hash = responder.finalize().handshakeHash

    val frames = session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, deviceBind(hash)))
    assertEquals(1, frames.size)
    val parsed = requireNotNull(PopopxPecsWire.parse(frames[0]))
    assertEquals(PopopxPecsWire.TYPE_CONTROL, parsed.type)
    assertEquals(PopopxPecsWire.KIND_CREDENTIAL, parsed.payload[0].toInt())
    val credential = requireNotNull(
      chat.popopx.common.embedded.PopopxPecsCredential.decode(
        parsed.payload.copyOfRange(1, parsed.payload.size)
      )
    )
    assertTrue(credential.isSelfIssued)
    assertArrayEquals(ownerPublic, credential.issuer)
    assertArrayEquals(ownerPublic, credential.subject)
    assertEquals(PopopxPecsCaps.MESSAGE, credential.capabilities)
    assertEquals("owner", credential.label.decodeToString())
    assertNull(chat.popopx.common.embedded.popopxPecsVerifyCredential(credential, ownerPublic, clockSeconds))
    assertEquals(PopopxPecsSessionPhase.AWAITING_CREDENTIAL, session.phase)
  }

  // MARK: - data plane

  @Test
  fun theD2dHeaderAndAadAreWhatTheSealUses() {
    val header = PopopxPecsWire.header(
      type = PopopxPecsWire.TYPE_DATA,
      flags = PopopxPecsWire.FLAG_ENCRYPTED,
      src = 0x1122334455667788L,
      dst = 0x99AABBCCDDEEFF00uL.toLong(),
      seq = 0x0102030405060708L,
      payloadBytes = 26,
    )
    assertEquals(34, header.size)
    assertEquals('P'.code.toByte(), header[0])
    assertEquals('X'.code.toByte(), header[1])
    assertEquals(1, header[2].toInt())
    assertEquals(PopopxPecsWire.TYPE_DATA, header[3].toInt())
    assertEquals(PopopxPecsWire.FLAG_ENCRYPTED, header[4].toInt())
    assertEquals(16, header[5].toInt())
    assertEquals(0, header[6].toInt())
    assertEquals(0, header[7].toInt())
    assertEquals("8877665544332211", hexEncode(header.copyOfRange(8, 16)))
    assertEquals("00ffeeddccbbaa99", hexEncode(header.copyOfRange(16, 24)))
    assertEquals("0807060504030201", hexEncode(header.copyOfRange(24, 32)))
    assertEquals(26, (header[32].toInt() and 0xFF) or ((header[33].toInt() and 0xFF) shl 8))

    // parse() insists the declared payload length matches the bytes present.
    val carried = requireNotNull(PopopxPecsWire.parse(header + ByteArray(26)))
    assertEquals(PopopxPecsWire.TYPE_DATA, carried.type)
    assertEquals(0x1122334455667788L, carried.src)
    assertEquals(0x99AABBCCDDEEFF00uL.toLong(), carried.dst)
    assertEquals(0x0102030405060708L, carried.seq)
    assertEquals(26, carried.payload.size)

    assertEquals(
      "000000000807060504030201",
      hexEncode(PopopxPecsWire.nonce(0x0102030405060708L)),
    )

    assertNull("short", PopopxPecsWire.parse(ByteArray(33)))
    assertNull("long", PopopxPecsWire.parse(ByteArray(1025)))
    assertNull("magic", PopopxPecsWire.parse(header.copyOf().also { it[0] = 'Q'.code.toByte() }))
    assertNull("version", PopopxPecsWire.parse(header.copyOf().also { it[2] = 2.toByte() }))
    assertNull("type", PopopxPecsWire.parse(header.copyOf().also { it[3] = 9.toByte() }))
    assertNull("length", PopopxPecsWire.parse(header.copyOf().also { it[32] = 1.toByte() }))
  }

  @Test
  fun dataTravelsBothWaysUnderTheSplitKeys() {
    val established = establish()
    val sealedFrame = established.session.sealMessage("telemetry", ByteArray(0))
    val parsed = requireNotNull(PopopxPecsWire.parse(sealedFrame))
    assertEquals(PopopxPecsWire.TYPE_DATA, parsed.type)
    assertEquals(PopopxPecsWire.FLAG_ENCRYPTED, parsed.flags)
    assertEquals(popopxPecsNodeId(ownerPublic), parsed.src)
    assertEquals(popopxPecsNodeId(devicePublic), parsed.dst)
    assertEquals(0L, parsed.seq)
    assertEquals(1 + "telemetry".length + 16, parsed.payload.size)
    val aad = sealedFrame.copyOfRange(0, PopopxPecsWire.HEADER_BYTES).also { it[5] = 0 }
    val plaintext = requireNotNull(
      chacha20Poly1305Open(established.responderKeys.receiveKey, PopopxPecsWire.nonce(0), parsed.payload, aad)
    )
    assertEquals("telemetry", plaintext.copyOfRange(1, plaintext.size).decodeToString())
    assertEquals("telemetry".length, plaintext[0].toInt())

    // Device -> phone, including the topic length prefix.
    val reply = dataFrame(established.responderKeys.sendKey, 0L, "state", byteArrayOf(0x0A, 0x0B))
    assertTrue(established.session.receive(reply).isEmpty())
    val message = requireNotNull(established.session.pollMessage())
    assertEquals("state", message.topic)
    assertArrayEquals(byteArrayOf(0x0A, 0x0B), message.payload)
    assertNull(established.session.pollMessage())

    // The exact same frame again is a replay: dropped silently, the session stays usable.
    assertTrue(established.session.receive(reply).isEmpty())
    assertNull(established.session.pollMessage())
    assertEquals(PopopxPecsSessionPhase.ACTIVE, established.session.phase)

    // The next sequence number flows again.
    assertTrue(established.session.receive(dataFrame(established.responderKeys.sendKey, 1L, "state", byteArrayOf(1))).isEmpty())
    assertEquals("state", requireNotNull(established.session.pollMessage()).topic)
  }

  @Test
  fun outOfOrderAndStaleSequencesFollowTheWindow() {
    val established = establish()
    val key = established.responderKeys.sendKey
    // Accept 5 first; 3 then arrives inside the window.
    established.session.receive(dataFrame(key, 5L, "t", byteArrayOf(5)))
    established.session.receive(dataFrame(key, 3L, "t", byteArrayOf(3)))
    assertEquals(5, requireNotNull(established.session.pollMessage()).payload[0].toInt())
    assertEquals(3, requireNotNull(established.session.pollMessage()).payload[0].toInt())
    // A duplicate of 3 is dropped.
    established.session.receive(dataFrame(key, 3L, "t", byteArrayOf(9)))
    assertNull(established.session.pollMessage())
    // A frame 65 behind the latest is outside the window and dropped too.
    established.session.receive(dataFrame(key, 70L, "t", ByteArray(0)))
    requireNotNull(established.session.pollMessage())
    established.session.receive(dataFrame(key, 5L, "t", byteArrayOf(9)))
    assertNull(established.session.pollMessage())
    assertEquals(PopopxPecsSessionPhase.ACTIVE, established.session.phase)
  }

  // MARK: - failure boundaries

  private fun assertFails(block: () -> Unit, why: String) {
    try {
      block()
      fail(why)
    } catch (expected: PopopxPecsSessionError) {
      // the refusal is the assertion
    }
  }

  @Test
  fun dataBeforeActivePoisonsTheSession() {
    val session = newSession()
    val fakeKey = ByteArray(32) { 7 }
    assertFails({ session.receive(dataFrame(fakeKey, 0L, "t", ByteArray(0))) }, "data before active")
    assertEquals(PopopxPecsSessionPhase.FAILED, session.phase)
    assertFails({ session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, ByteArray(80))) }, "failure is sticky")
    assertFails({ session.sealMessage("t", ByteArray(0)) }, "a failed session cannot send")
  }

  @Test
  fun aPlaintextDataFrameIsRefused() {
    val established = establish()
    assertFails(
      { established.session.receive(dataFrame(established.responderKeys.sendKey, 0L, "t", ByteArray(0), flags = 0)) },
      "plaintext data frame",
    )
    assertEquals(PopopxPecsSessionPhase.FAILED, established.session.phase)
  }

  @Test
  fun aTamperedDataFrameIsRefused() {
    val established = establish()
    val frame = dataFrame(established.responderKeys.sendKey, 0L, "t", byteArrayOf(1))
    frame[frame.size - 1] = (frame[frame.size - 1].toInt() xor 1).toByte()
    assertFails({ established.session.receive(frame) }, "tampered tag")
    assertEquals(PopopxPecsSessionPhase.FAILED, established.session.phase)
  }

  @Test
  fun framesFromAnotherPeerAreRefused() {
    val established = establish()
    val frame = dataFrame(established.responderKeys.sendKey, 0L, "t", ByteArray(0))
    frame[8] = (frame[8].toInt() xor 1).toByte() // src node id
    assertFails({ established.session.receive(frame) }, "wrong source")
  }

  @Test
  fun malformedAndOutOfOrderControlsAreRefused() {
    val session = newSession()
    assertFails({ session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, ByteArray(79))) }, "79-byte msg2")
    assertEquals(PopopxPecsSessionPhase.FAILED, session.phase)

    val encryptedControl = newSession()
    assertFails(
      { encryptedControl.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, ByteArray(80), flags = 1)) },
      "encrypted control",
    )

    val unknownKind = newSession()
    assertFails({ unknownKind.receive(controlFrame(9, ByteArray(1))) }, "unknown control kind")

    val emptyControl = newSession()
    val empty = PopopxPecsWire.header(
      type = PopopxPecsWire.TYPE_CONTROL,
      flags = 0,
      src = popopxPecsNodeId(devicePublic),
      dst = popopxPecsNodeId(ownerPublic),
      seq = 0,
      payloadBytes = 0,
    )
    assertFails({ emptyControl.receive(empty) }, "empty control")
  }

  @Test
  fun aBadBindPacketIsRefused() {
    val session = newSession()
    val responder = newResponder()
    responder.consume(controlBody(session.start()))
    val m2 = responder.nextMessage(ByteArray(0))
    val out = session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, m2))
    responder.consume(controlBody(out[0]))

    val bind = deviceBind(responder.finalize().handshakeHash)
    val tampered = bind.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
    assertFails({ session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, tampered)) }, "bad bind signature")
    assertEquals(PopopxPecsSessionPhase.FAILED, session.phase)
  }

  @Test
  fun aBindClaimingAnotherIdentityIsRefused() {
    val session = newSession()
    val responder = newResponder()
    responder.consume(controlBody(session.start()))
    val m2 = responder.nextMessage(ByteArray(0))
    val out = session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, m2))
    responder.consume(controlBody(out[0]))
    val hash = responder.finalize().handshakeHash
    // A signature that verifies but over the owner identity: correct maths, wrong device.
    val signature = requireNotNull(ed25519Sign(ownerSeed, popopxPecsLabel32(POPOPX_PECS_BIND_LABEL) + hash + ownerPublic))
    val forged = byteArrayOf(POPOPX_PECS_BIND_MAGIC.toByte()) + ownerPublic + signature
    assertFails({ session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, forged)) }, "foreign bind identity")
  }

  @Test
  fun deviceCredentialsAreVerifiedFieldByField() {
    fun advanceToAwaiting(): PopopxPecsBleSession {
      val session = newSession()
      val responder = newResponder()
      responder.consume(controlBody(session.start()))
      val m2 = responder.nextMessage(ByteArray(0))
      val out = session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, m2))
      responder.consume(controlBody(out[0]))
      session.receive(controlFrame(PopopxPecsWire.KIND_HANDSHAKE, deviceBind(responder.finalize().handshakeHash)))
      return session
    }

    val wrongSubject = advanceToAwaiting()
    assertFails(
      { wrongSubject.receive(controlFrame(PopopxPecsWire.KIND_CREDENTIAL, deviceCredential(subject = ownerPublic).encoded)) },
      "credential for another subject",
    )

    val noMessageCap = advanceToAwaiting()
    assertFails(
      { noMessageCap.receive(controlFrame(PopopxPecsWire.KIND_CREDENTIAL, deviceCredential(capabilities = 0).encoded)) },
      "credential without MESSAGE",
    )

    val futureWindow = advanceToAwaiting()
    assertFails(
      {
        futureWindow.receive(
          controlFrame(PopopxPecsWire.KIND_CREDENTIAL, deviceCredential(notBefore = clockSeconds + 100).encoded)
        )
      },
      "credential not yet valid",
    )

    val expired = advanceToAwaiting()
    assertFails(
      {
        expired.receive(
          controlFrame(PopopxPecsWire.KIND_CREDENTIAL, deviceCredential(notAfter = clockSeconds - 1).encoded)
        )
      },
      "credential expired",
    )

    val malformed = advanceToAwaiting()
    assertFails({ malformed.receive(controlFrame(PopopxPecsWire.KIND_CREDENTIAL, ByteArray(10))) }, "malformed credential")

    val good = advanceToAwaiting()
    assertTrue(good.receive(controlFrame(PopopxPecsWire.KIND_CREDENTIAL, deviceCredential().encoded)).isEmpty())
    assertEquals(PopopxPecsSessionPhase.ACTIVE, good.phase)
  }

  @Test
  fun topicsAreBoundedByTheWireField() {
    // A rejected seal poisons the session, so each boundary gets a fresh one.
    val exact = establish()
    val longest = exact.session.sealMessage("y".repeat(PopopxPecsWire.TOPIC_MAX), ByteArray(0))
    assertNotNull(PopopxPecsWire.parse(longest))
    val empty = establish()
    assertFails({ empty.session.sealMessage("", ByteArray(0)) }, "empty topic")
    val long = establish()
    assertFails(
      { long.session.sealMessage("x".repeat(PopopxPecsWire.TOPIC_MAX + 1), ByteArray(0)) },
      "long topic",
    )
  }

  // MARK: - replay window (the `core/replay.c` port)

  @Test
  fun theReplayWindowRejectsCommittedAndStaleSequences() {
    val window = PopopxPecsReplayWindow()
    assertTrue("fresh session accepts anything", window.check(0))
    window.commit(0)
    assertFalse("the committed sequence itself is a replay", window.check(0))
    assertTrue("the next sequence is free", window.check(1))
    assertTrue("unsigned wrap keeps a huge sequence ahead of the window", window.check(-1))
    window.commit(1)
    assertFalse(window.check(1))
    assertFalse(window.check(0))
  }

  @Test
  fun jumpsResetTheWindowBitmap() {
    val window = PopopxPecsReplayWindow()
    window.commit(0)
    window.commit(100)
    assertFalse("latest is committed", window.check(100))
    assertTrue("inside the window and unseen", window.check(99))
    assertTrue("63 behind is still inside", window.check(37))
    assertFalse("64 behind has fallen out", window.check(36))
    window.commit(99)
    assertFalse(window.check(99))
    assertTrue(window.check(98))
  }
}
