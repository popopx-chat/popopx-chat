package chat.popopx.common.embedded

/**
 * The `popopx-embedded` Mobile Profile framing, verbatim from `docs/en/mobile-profile.md`:
 *
 * ```
 * u16 LE length | one complete PECS D2D frame (length in [34, 1024])
 * ```
 *
 * The prefix is the frame length only. There is no trailer: the profile's readers reject a unit
 * shorter than 34 or longer than 1024 and resynchronise on the next prefix. The iOS lane frames the
 * same characteristics with a CRC32 trailer of its own; that trailer is not part of the profile and
 * must not be exchanged with firmware built from this SDK.
 */
object PopopxPecsBleFraming {
  const val MIN_FRAME_BYTES = 34
  const val MAX_FRAME_BYTES = 1024
  const val PREFIX_BYTES = 2

  /** `u16 LE length | frame`, or null when the frame length is outside the profile's window. */
  fun encode(frame: ByteArray): ByteArray? {
    if (frame.size !in MIN_FRAME_BYTES..MAX_FRAME_BYTES) return null
    return byteArrayOf(
      (frame.size and 0xFF).toByte(),
      ((frame.size ushr 8) and 0xFF).toByte(),
    ) + frame
  }

  /**
   * Split one profile unit into chunks no larger than [chunkSize] (the adapter's `ATT MTU - 3`).
   * For RX the profile uses the GATT long write, which the platform performs when a value exceeds
   * the MTU; chunking here is for stacks that expose only plain writes.
   */
  fun split(unit: ByteArray, chunkSize: Int): List<ByteArray>? {
    if (chunkSize < 1) return null
    if (unit.isEmpty()) return listOf()
    if (unit.size <= chunkSize) return listOf(unit.copyOf())
    val chunks = ArrayList<ByteArray>((unit.size + chunkSize - 1) / chunkSize)
    var offset = 0
    while (offset < unit.size) {
      val end = minOf(offset + chunkSize, unit.size)
      chunks.add(unit.copyOfRange(offset, end))
      offset = end
    }
    return chunks
  }

  /**
   * TX reassembly: notifications concatenate into the stream and each completed unit comes back as
   * one frame. A bad length prefix discards the buffer; the profile reader "resynchronises on the
   * next length prefix", which the next notification supplies.
   */
  class Reassembler {
    private var buffer = ByteArray(0)
    var expectedFrameBytes: Int = -1
      private set

    /** How many times a bad length prefix discarded the buffer (the profile reader resynchronises). */
    var invalidPrefixResets: Int = 0
      private set

    /** True while a unit is partially received — a disconnect here drops a fragment. */
    fun hasPartialUnit(): Boolean = expectedFrameBytes >= 0 || buffer.isNotEmpty()

    fun reset() {
      buffer = ByteArray(0)
      expectedFrameBytes = -1
    }

    fun offer(chunk: ByteArray): List<ByteArray> {
      if (chunk.isEmpty()) return emptyList()
      buffer = if (buffer.isEmpty()) chunk.copyOf() else buffer + chunk
      val frames = ArrayList<ByteArray>(1)
      while (true) {
        if (expectedFrameBytes < 0) {
          if (buffer.size < PREFIX_BYTES) break
          val length = (buffer[0].toInt() and 0xFF) or ((buffer[1].toInt() and 0xFF) shl 8)
          if (length !in MIN_FRAME_BYTES..MAX_FRAME_BYTES) {
            invalidPrefixResets++
            reset()
            break
          }
          expectedFrameBytes = length
        }
        if (buffer.size < PREFIX_BYTES + expectedFrameBytes) break
        frames.add(buffer.copyOfRange(PREFIX_BYTES, PREFIX_BYTES + expectedFrameBytes))
        buffer = buffer.copyOfRange(PREFIX_BYTES + expectedFrameBytes, buffer.size)
        expectedFrameBytes = -1
      }
      return frames
    }
  }
}
