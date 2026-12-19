package chat.popopx.common.embedded

import chat.popopx.common.crypto.ED25519_PUBLIC_BYTES
import chat.popopx.common.crypto.ED25519_SIGNATURE_BYTES
import chat.popopx.common.crypto.chacha20Poly1305Open
import chat.popopx.common.crypto.chacha20Poly1305Seal
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxNoiseXXHandshake

/**
 * The phone-initiated PECS session, a port of the embedded SDK's initiator arm
 * (`core/session.c` + `core/popopx.c`). The Mobile Profile pins the phone as the Noise initiator;
 * the device is the responder that answers and never starts a rekey.
 *
 * Wire notes that make this interoperable and are not stylistic choices:
 *
 * - The C SDK bootstraps Noise with `h = SHA-256(protocol_name)` unconditionally
 *   (`session_bootstrap`), the dialect its own Python reference validates
 *   (`scripts/gen_constants.py`), so the handshake below runs with `hashProtocolName = true`;
 * - every handshake step and the identity bind travel as unencrypted CONTROL frames
 *   (`kind 1`, TTL 16, seq 0), while messages are DATA frames sealed with the split keys under
 *   `nonce = 4 zero bytes || u64 LE seq` and the header with its TTL byte zeroed as AAD;
 * - the bind packet is `0xB7 | ed_pub(32) | sig(64)` over
 *   `label32("POPOPX-PECS-BIND-v1") || handshake_hash || ed_pub`, and the session static X25519 key
 *   must equal the birational map of the bound Ed25519 key;
 * - both sides present a binary PC credential once established; the device's must be
 *   `issuer = owner anchor, subject = device key, caps ⊇ MESSAGE`.
 */
class PopopxPecsSessionError(message: String) : Exception(message)

enum class PopopxPecsSessionPhase {
  HANDSHAKING,
  BINDING,
  AWAITING_CREDENTIAL,
  ACTIVE,
  FAILED,
}

/** One decrypted DATA frame: `topic_len(1) || topic || payload` inside the sealed plaintext. */
class PopopxPecsMessage(val topic: String, val payload: ByteArray)

internal object PopopxPecsWire {
  const val HEADER_BYTES = 34
  const val TYPE_DATA = 1
  const val TYPE_CONTROL = 2
  const val FLAG_ENCRYPTED = 0x01
  const val TTL = 16
  const val MAX_FRAME_BYTES = 1024
  const val MIN_FRAME_BYTES = HEADER_BYTES
  const val TOPIC_MAX = 32
  const val KIND_HANDSHAKE = 0x01
  const val KIND_CREDENTIAL = 0x02

  class Frame(
    val type: Int,
    val flags: Int,
    val ttl: Int,
    val src: Long,
    val dst: Long,
    val seq: Long,
    val payload: ByteArray,
  )

  fun header(type: Int, flags: Int, src: Long, dst: Long, seq: Long, payloadBytes: Int): ByteArray {
    val out = ByteArray(HEADER_BYTES)
    out[0] = 'P'.code.toByte()
    out[1] = 'X'.code.toByte()
    out[2] = 1
    out[3] = type.toByte()
    out[4] = flags.toByte()
    out[5] = TTL.toByte()
    out[6] = 0
    out[7] = 0
    for (i in 0 until 8) out[8 + i] = (src ushr (8 * i)).toByte()
    for (i in 0 until 8) out[16 + i] = (dst ushr (8 * i)).toByte()
    for (i in 0 until 8) out[24 + i] = (seq ushr (8 * i)).toByte()
    out[32] = (payloadBytes and 0xFF).toByte()
    out[33] = ((payloadBytes ushr 8) and 0xFF).toByte()
    return out
  }

  fun parse(frame: ByteArray): Frame? {
    if (frame.size < MIN_FRAME_BYTES || frame.size > MAX_FRAME_BYTES) return null
    if (frame[0] != 'P'.code.toByte() || frame[1] != 'X'.code.toByte() || frame[2].toInt() != 1) return null
    val type = frame[3].toInt() and 0xFF
    if (type != TYPE_DATA && type != TYPE_CONTROL) return null
    val payloadLength = (frame[32].toInt() and 0xFF) or ((frame[33].toInt() and 0xFF) shl 8)
    if (payloadLength != frame.size - HEADER_BYTES) return null
    fun le64(offset: Int): Long {
      var value = 0L
      for (i in 0 until 8) value = value or ((frame[offset + i].toLong() and 0xFF) shl (8 * i))
      return value
    }
    return Frame(
      type = type,
      flags = frame[4].toInt() and 0xFF,
      ttl = frame[5].toInt() and 0xFF,
      src = le64(8),
      dst = le64(16),
      seq = le64(24),
      payload = frame.copyOfRange(HEADER_BYTES, frame.size),
    )
  }

  /** `4 zero bytes || u64 LE counter`, the ChaCha nonce every PECS frame uses. */
  fun nonce(seq: Long): ByteArray {
    val out = ByteArray(12)
    for (i in 0 until 8) out[4 + i] = (seq ushr (8 * i)).toByte()
    return out
  }
}

/**
 * The 64-frame anti-replay window of `core/replay.c`, bit 0 = the highest sequence seen. A set bit
 * means "this sequence was already accepted": [check] answers `false` (replay) for it, exactly like
 * `popopx_replay_check()` returning 0. A frame older than the window or already set is a replay.
 */
internal class PopopxPecsReplayWindow(private val size: Int = 64) {
  private var initialized = false
  private var latest = 0L
  private var bitmap = 0L

  fun check(seq: Long): Boolean {
    if (!initialized || seq > latest) return true
    val diff = latest - seq
    if (diff >= size) return false
    return (bitmap ushr diff.toInt()) and 1L == 0L
  }

  fun commit(seq: Long) {
    if (!initialized || seq > latest) {
      val diff = if (initialized) seq - latest else size.toLong()
      bitmap = if (diff >= size) 0L else bitmap shl diff.toInt()
      bitmap = bitmap or 1L
      latest = seq
      initialized = true
      return
    }
    val diff = latest - seq
    if (diff < size) bitmap = bitmap or (1L shl diff.toInt())
  }
}

class PopopxPecsBleSession private constructor(
  private val ownerSeed: ByteArray,
  private val ownerPublicKey: ByteArray,
  private val devicePublicKey: ByteArray,
  private val localNodeId: Long,
  private val remoteNodeId: Long,
  private val clockSeconds: () -> Long,
  private val handshake: PopopxNoiseXXHandshake,
) {
  var phase: PopopxPecsSessionPhase = PopopxPecsSessionPhase.HANDSHAKING
    private set

  /** The post-handshake binding hash both sides can show; null until message 3 is written. */
  var handshakeHash: ByteArray? = null
    private set

  var remoteEdPublicKey: ByteArray? = null
    private set

  private var txKey: ByteArray? = null
  private var rxKey: ByteArray? = null
  private var peerStaticKey: ByteArray? = null
  private var txSeq = 0L
  private var credentialSent = false
  private val replay = PopopxPecsReplayWindow()
  private val inbox = ArrayDeque<PopopxPecsMessage>()

  val isActive: Boolean get() = phase == PopopxPecsSessionPhase.ACTIVE

  /** Message 1, as one CONTROL frame: the first thing written to the device. */
  fun start(): ByteArray {
    if (phase != PopopxPecsSessionPhase.HANDSHAKING) fail("start out of phase")
    return controlFrame(PopopxPecsWire.KIND_HANDSHAKE, handshake.nextMessage(ByteArray(0)))
  }

  /**
   * Feed one complete D2D frame from the device. Returns the frames to write back, in order.
   *
   * DATA frames are opened, checked against the replay window and queued for [pollMessage]; a
   * replay is dropped the way `open_record()` returns `POPOPX_ERR_REPLAY`, while an authentication
   * failure poisons the session.
   */
  fun receive(frame: ByteArray): List<ByteArray> {
    if (phase == PopopxPecsSessionPhase.FAILED) throw PopopxPecsSessionError("session failed")
    val parsed = PopopxPecsWire.parse(frame) ?: fail("malformed frame")
    if (parsed.src != remoteNodeId || parsed.dst != localNodeId) {
      fail("frame from unexpected peer")
    }
    return when (parsed.type) {
      PopopxPecsWire.TYPE_CONTROL -> onControl(parsed)
      else -> {
        openData(parsed, frame)
        emptyList()
      }
    }
  }

  fun pollMessage(): PopopxPecsMessage? = inbox.removeFirstOrNull()

  /** `popopx_publish()`: seal `topic_len || topic || payload` into one DATA frame. */
  fun sealMessage(topic: String, payload: ByteArray): ByteArray {
    if (phase != PopopxPecsSessionPhase.ACTIVE) fail("session not active")
    val topicBytes = topic.encodeToByteArray()
    if (topicBytes.isEmpty() || topicBytes.size > PopopxPecsWire.TOPIC_MAX) fail("topic rejected")
    val sendKey = txKey ?: fail("no transport key")
    val plaintext = byteArrayOf(topicBytes.size.toByte()) + topicBytes + payload
    val seq = txSeq
    val header = PopopxPecsWire.header(
      type = PopopxPecsWire.TYPE_DATA,
      flags = PopopxPecsWire.FLAG_ENCRYPTED,
      src = localNodeId,
      dst = remoteNodeId,
      seq = seq,
      payloadBytes = plaintext.size + 16,
    )
    val aad = header.copyOf().also { it[5] = 0 }
    val sealed = chacha20Poly1305Seal(sendKey, PopopxPecsWire.nonce(seq), plaintext, aad)
      ?: fail("seal failed")
    txSeq += 1
    return header + sealed
  }

  // MARK: - control dispatch

  private fun onControl(parsed: PopopxPecsWire.Frame): List<ByteArray> {
    if (parsed.flags and PopopxPecsWire.FLAG_ENCRYPTED != 0) fail("encrypted control frame")
    val kind = parsed.payload.firstOrNull()?.toInt()?.and(0xFF) ?: fail("empty control frame")
    val body = parsed.payload.copyOfRange(1, parsed.payload.size)
    return when (kind) {
      PopopxPecsWire.KIND_HANDSHAKE -> onHandshakeBody(body)
      PopopxPecsWire.KIND_CREDENTIAL -> onCredentialBody(body)
      else -> fail("unsupported control kind $kind")
    }
  }

  private fun onHandshakeBody(body: ByteArray): List<ByteArray> = when (phase) {
    PopopxPecsSessionPhase.HANDSHAKING -> {
      if (body.size != 80) fail("handshake message 2 has ${body.size} bytes")
      handshake.consume(body)
      val msg3 = handshake.nextMessage(ByteArray(0))
      val result = handshake.finalize()
      handshakeHash = result.handshakeHash
      txKey = result.transportKeys.sendKey
      rxKey = result.transportKeys.receiveKey
      peerStaticKey = result.peerStaticPublicKey
      val bind = signBind(result.handshakeHash)
      phase = PopopxPecsSessionPhase.BINDING
      listOf(
        controlFrame(PopopxPecsWire.KIND_HANDSHAKE, msg3),
        controlFrame(PopopxPecsWire.KIND_HANDSHAKE, bind),
      )
    }

    PopopxPecsSessionPhase.BINDING -> {
      verifyBind(body)
      phase = PopopxPecsSessionPhase.AWAITING_CREDENTIAL
      listOfNotNull(presentCredential())
    }

    else -> fail("handshake body out of phase")
  }

  private fun signBind(bindingHash: ByteArray): ByteArray {
    // Strategy 2 signer gate: never emit a bind signature for an ineligible identity
    // (`popopx_signer_sign_checked()` semantics).
    if (popopxPecsIdentityEligible(ownerPublicKey) !is PopopxPecsIdentityVerdict.Eligible) {
      fail("bind identity ineligible")
    }
    val message = popopxPecsLabel32(POPOPX_PECS_BIND_LABEL) + bindingHash + ownerPublicKey
    val signature = ed25519Sign(ownerSeed, message) ?: fail("bind signature failed")
    return byteArrayOf(POPOPX_PECS_BIND_MAGIC.toByte()) + ownerPublicKey + signature
  }

  private fun verifyBind(body: ByteArray) {
    val bindingHash = handshakeHash ?: fail("no binding hash")
    if (body.size != POPOPX_PECS_BIND_BYTES || body[0] != POPOPX_PECS_BIND_MAGIC.toByte()) {
      fail("bind packet malformed")
    }
    val peerEd = body.copyOfRange(1, 1 + ED25519_PUBLIC_BYTES)
    // Strategy 2 receiver gate before any signature work — `verify_bind()` order in session.c.
    if (popopxPecsIdentityEligible(peerEd) !is PopopxPecsIdentityVerdict.Eligible) {
      fail("bind identity ineligible")
    }
    val signature = body.copyOfRange(1 + ED25519_PUBLIC_BYTES, POPOPX_PECS_BIND_BYTES)
    val message = popopxPecsLabel32(POPOPX_PECS_BIND_LABEL) + bindingHash + peerEd
    // Shared-core verifier; an unreachable core fails closed exactly like a bad signature.
    if (popopxPecsEd25519Verify(peerEd, message, signature) != PopopxPecsVerifyVerdict.Valid) {
      fail("bind signature invalid")
    }
    if (!peerEd.contentEquals(devicePublicKey)) fail("bind identity is not the offer's device")
    val mapped = popopxPecsEd25519ToX25519Public(peerEd) ?: fail("bind key unusable")
    if (!mapped.contentEquals(peerStaticKey)) {
      fail("bind key disagrees with the session static key")
    }
    remoteEdPublicKey = peerEd
  }

  private fun presentCredential(): ByteArray? {
    if (credentialSent) return null
    val credential = popopxPecsIssueCredential(
      issuerSeed = ownerSeed,
      issuerPublicKey = ownerPublicKey,
      subjectPublicKey = ownerPublicKey,
      capabilities = PopopxPecsCaps.MESSAGE,
      serial = 0,
      notBeforeSeconds = 0,
      notAfterSeconds = 0,
      label = "owner".encodeToByteArray(),
    ) ?: fail("owner credential could not be issued")
    credentialSent = true
    return controlFrame(PopopxPecsWire.KIND_CREDENTIAL, credential.encoded)
  }

  private fun onCredentialBody(body: ByteArray): List<ByteArray> {
    if (phase != PopopxPecsSessionPhase.AWAITING_CREDENTIAL) fail("credential out of phase")
    val credential = PopopxPecsCredential.decode(body) ?: fail("device credential malformed")
    val failure = popopxPecsVerifyCredential(credential, ownerPublicKey, clockSeconds())
    if (failure != null) fail("device credential rejected: $failure")
    if (!credential.subject.contentEquals(devicePublicKey)) {
      fail("device credential is for another subject")
    }
    if (credential.capabilities and PopopxPecsCaps.MESSAGE == 0) {
      fail("device credential lacks the message capability")
    }
    phase = PopopxPecsSessionPhase.ACTIVE
    return emptyList()
  }

  // MARK: - data plane

  private fun openData(parsed: PopopxPecsWire.Frame, raw: ByteArray) {
    if (phase != PopopxPecsSessionPhase.ACTIVE) fail("data before session active")
    if (parsed.flags and PopopxPecsWire.FLAG_ENCRYPTED == 0) fail("plaintext data frame")
    if (!replay.check(parsed.seq)) return
    val receiveKey = rxKey ?: fail("no transport key")
    val aad = raw.copyOfRange(0, PopopxPecsWire.HEADER_BYTES).also { it[5] = 0 }
    val plaintext = chacha20Poly1305Open(
      receiveKey,
      PopopxPecsWire.nonce(parsed.seq),
      parsed.payload,
      aad,
    ) ?: fail("data frame authentication failed")
    replay.commit(parsed.seq)
    if (plaintext.isEmpty()) return
    val topicLength = plaintext[0].toInt() and 0xFF
    if (topicLength == 0 || topicLength > PopopxPecsWire.TOPIC_MAX) return
    if (1 + topicLength > plaintext.size) return
    val topic = plaintext.copyOfRange(1, 1 + topicLength).decodeToString()
    inbox.addLast(PopopxPecsMessage(topic, plaintext.copyOfRange(1 + topicLength, plaintext.size)))
  }

  private fun controlFrame(kind: Int, body: ByteArray): ByteArray {
    val payload = byteArrayOf(kind.toByte()) + body
    return PopopxPecsWire.header(
      type = PopopxPecsWire.TYPE_CONTROL,
      flags = 0,
      src = localNodeId,
      dst = remoteNodeId,
      seq = 0,
      payloadBytes = payload.size,
    ) + payload
  }

  private fun fail(reason: String): Nothing {
    phase = PopopxPecsSessionPhase.FAILED
    throw PopopxPecsSessionError(reason)
  }

  companion object {
    /**
     * Arm an initiator against a verified offer. The phone's session identity is the PECS owner
     * key converted to X25519, which is what lets both sides pin one anchor; null on any key that
     * does not derive.
     */
    fun create(
      ownerSeed: ByteArray,
      ownerPublicKey: ByteArray,
      offer: PopopxPecsPairOffer,
      ephemeralSeed: ByteArray? = null,
      clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    ): PopopxPecsBleSession? {
      if (ownerSeed.size != 32 || ownerPublicKey.size != ED25519_PUBLIC_BYTES) return null
      val xSeed = popopxPecsEd25519ToX25519Seed(ownerSeed) ?: return null
      val xPublic = popopxPecsEd25519ToX25519Public(ownerPublicKey) ?: return null
      val identity = PopopxMeshIdentity.of(xSeed, xPublic) ?: return null
      val handshake = try {
        PopopxNoiseXXHandshake.create(
          role = PopopxNoiseXXHandshake.Role.INITIATOR,
          localIdentity = identity,
          ephemeralSeed = ephemeralSeed,
          hashProtocolName = true,
          omitEmptyPayloadField = true,
        )
      } catch (e: Exception) {
        return null
      }
      return PopopxPecsBleSession(
        ownerSeed = ownerSeed.copyOf(),
        ownerPublicKey = ownerPublicKey.copyOf(),
        devicePublicKey = offer.devicePublicKey.copyOf(),
        localNodeId = popopxPecsNodeId(ownerPublicKey),
        remoteNodeId = popopxPecsNodeId(offer.devicePublicKey),
        clockSeconds = clockSeconds,
        handshake = handshake,
      )
    }
  }
}

const val POPOPX_PECS_BIND_MAGIC = 0xB7
const val POPOPX_PECS_BIND_LABEL = "POPOPX-PECS-BIND-v1"
const val POPOPX_PECS_BIND_BYTES = 1 + ED25519_PUBLIC_BYTES + ED25519_SIGNATURE_BYTES
