package chat.popopx.common.embedded

import chat.popopx.common.crypto.sha256

/**
 * The Mobile Profile v0.3 provisioning wire formats: CRL fragmentation on `5ec50006` and the binary
 * status header on `5ec50005`. Both live here as pure byte builders and parsers so the desktop tests
 * can pin the profile's examples without a radio; the Android GATT client only adds the transport.
 */

/** `PECS_CRL_MAX_SIZE`: 56-byte header + 16 40-byte entries + 64-byte signature. */
const val POPOPX_PECS_CRL_MAX_SIZE = 760

/** `PECS_CRL_MIN_SIZE`: a header plus a signature, zero entries. */
const val POPOPX_PECS_CRL_MIN_SIZE = 120

/** Entries that fit the profile's 760-byte ceiling; the in-memory 64-entry cap is larger. */
const val POPOPX_PECS_CRL_MAX_ENTRIES = (POPOPX_PECS_CRL_MAX_SIZE - 56 - 64) / 40

/**
 * Split one signed CRL into the physical writes characteristic `5ec50006` accepts.
 *
 * A CRL that fits one write goes out as the legacy whole-CRL form — the bytes verbatim, first byte
 * `'P'` — so firmware that predates v0.3 keeps working. A longer one (up to the profile's 760-byte
 * ceiling) becomes one BEGIN sequence, ordered CHUNKs and a COMPLETE, all under one [txId]:
 *
 * ```
 * BEGIN    'B' | tx_id | part | payload slice   (payload: total u16 LE | epoch u32 LE | SHA-256(32))
 * CHUNK    'K' | tx_id | seq u16 LE | offset u16 LE | data
 * COMPLETE 'E' | tx_id
 * ```
 *
 * Every frame stays at or below [capacity] (the negotiated `ATT MTU - 3`), because the profile
 * rules out GATT long writes: the device would see a non-zero offset and reject it.
 */
object PopopxPecsCrlFragmenter {
  const val OPCODE_LEGACY = 'P'.code.toByte()
  const val OPCODE_BEGIN = 'B'.code.toByte()
  const val OPCODE_CHUNK = 'K'.code.toByte()
  const val OPCODE_COMPLETE = 'E'.code.toByte()

  /** Declared total (2) | epoch (4) | whole-CRL SHA-256 (32). */
  const val BEGIN_PAYLOAD_BYTES = 38

  private const val BEGIN_HEADER_BYTES = 3
  private const val CHUNK_HEADER_BYTES = 6
  private const val MAX_BEGIN_PARTS = 3

  /**
   * The frames for one CRL push, or null when the document is outside the profile window
   * (120..760 bytes, u32 epoch) or [capacity] cannot carry the BEGIN payload in three parts.
   */
  fun frames(encoded: ByteArray, epoch: Long, txId: Byte, capacity: Int): List<ByteArray>? {
    if (encoded.size !in POPOPX_PECS_CRL_MIN_SIZE..POPOPX_PECS_CRL_MAX_SIZE) return null
    if (epoch !in 0..0xFFFFFFFFL) return null
    if (encoded.size <= capacity) return listOf(encoded.copyOf())

    val beginSlice = capacity - BEGIN_HEADER_BYTES
    if (beginSlice < 1 || beginSlice * MAX_BEGIN_PARTS < BEGIN_PAYLOAD_BYTES) return null
    val dataSlice = capacity - CHUNK_HEADER_BYTES
    if (dataSlice < 1) return null

    val frames = ArrayList<ByteArray>()
    val begin = ByteArray(BEGIN_PAYLOAD_BYTES)
    begin[0] = (encoded.size and 0xFF).toByte()
    begin[1] = ((encoded.size ushr 8) and 0xFF).toByte()
    for (i in 0 until 4) begin[2 + i] = ((epoch ushr (8 * i)) and 0xFF).toByte()
    sha256(encoded).copyInto(begin, 6)
    var offset = 0
    var part = 0
    while (offset < begin.size) {
      val end = minOf(offset + beginSlice, begin.size)
      frames.add(byteArrayOf(OPCODE_BEGIN, txId, part.toByte()) + begin.copyOfRange(offset, end))
      offset = end
      part++
    }

    var seq = 0
    offset = 0
    while (offset < encoded.size) {
      val end = minOf(offset + dataSlice, encoded.size)
      frames.add(
        byteArrayOf(
          OPCODE_CHUNK,
          txId,
          (seq and 0xFF).toByte(),
          ((seq ushr 8) and 0xFF).toByte(),
          (offset and 0xFF).toByte(),
          ((offset ushr 8) and 0xFF).toByte(),
        ) + encoded.copyOfRange(offset, end),
      )
      offset = end
      seq++
    }
    frames.add(byteArrayOf(OPCODE_COMPLETE, txId))
    return frames
  }
}

/**
 * The `5ec50005` status byte, Mobile Profile v0.3: IDLE → RECEIVED → VERIFYING → STORED → APPLIED,
 * or FAILED with the applying `POPOPX_ERR_*` code in the reason byte.
 */
enum class PopopxPecsAuthState(val wire: Int) {
  IDLE(0),
  RECEIVED(1),
  VERIFYING(2),
  STORED(3),
  APPLIED(4),
  FAILED(5);

  companion object {
    fun fromWire(value: Int): PopopxPecsAuthState? = entries.firstOrNull { it.wire == value }
  }
}

/**
 * The Auth characteristic's read value: `state (1) | reason (1) | UTF-8 text` with no terminator.
 * [state] is null when the byte names a state this client does not know yet (a newer firmware); the
 * raw byte is kept so the UI can still say something factual.
 */
class PopopxPecsAuthStatus(
  val state: PopopxPecsAuthState?,
  val stateByte: Int,
  val reason: Int,
  val text: String,
) {
  /** APPLIED or FAILED are the two states the device does not leave on its own. */
  val isTerminal: Boolean
    get() = state == PopopxPecsAuthState.APPLIED || state == PopopxPecsAuthState.FAILED

  companion object {
    fun decode(value: ByteArray): PopopxPecsAuthStatus? {
      if (value.size < 2) return null
      val stateByte = value[0].toInt() and 0xFF
      return PopopxPecsAuthStatus(
        state = PopopxPecsAuthState.fromWire(stateByte),
        stateByte = stateByte,
        reason = value[1].toInt() and 0xFF,
        text = value.copyOfRange(2, value.size).decodeToString(throwOnInvalidSequence = false),
      )
    }
  }
}
