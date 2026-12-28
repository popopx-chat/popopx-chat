package chat.popopx.meshtastic.hardware

import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom

object PopopxHardwareMeshErrors {
  const val OK = 0
  const val ARG = -1
  const val BUFFER = -2
  const val FORMAT = -3
  const val RANGE = -4
  const val STATE = -5
  const val NOT_FOUND = -6
  const val NOMEM = -7
}

class PopopxHardwareMeshException(val code: Int, message: String) : Exception(message)

private fun meshFail(code: Int, message: String): Nothing =
  throw PopopxHardwareMeshException(code, message)

object PopopxHardwareMeshLimits {
  const val PACKET_VERSION = 1
  const val HEADER_BYTES = 14
  const val SENDER_BYTES = 8
  const val RECIPIENT_BYTES = 8
  const val SIGNATURE_BYTES = 64
  const val PACKET_ID_BYTES = 16
  const val MAX_PAYLOAD = 65535
  const val FLAG_RECIPIENT = 0x01
  const val FLAG_SIGNATURE = 0x02
  const val HOP_TTL_MIN = 1
  const val HOP_TTL_MAX = 7
  const val HOP_TTL_DEFAULT = 5
  const val DEFAULT_MTU = 512
  const val DEFAULT_FRAGMENT_SIZE = 469
  const val FRAGMENT_HEADER_BYTES = 13
  const val FRAGMENT_ID_BYTES = 8
  const val FRAGMENT_MAX_TOTAL = 10000
  const val DEFAULT_FRAGMENT_LIFETIME_MS = 30000L
  const val DEFAULT_MAX_IN_FLIGHT = 128
  const val DEFAULT_MAX_REASSEMBLED_BYTES = 2048
  const val CONTROL_MAX_ACK_ARG = 128
  const val CONTROL_MAX_REG_ARG = 8192
  const val CONTROL_MAX_GRANT_ARG = 4096
  const val CONTROL_MAX_NACK_ARG = 1024

  const val BRIDGE_VERSION = 0x01
  const val BRIDGE_KEY_BYTES = 32
  const val BRIDGE_NONCE_BYTES = 12
  const val BRIDGE_TAG_BYTES = 16
  const val BRIDGE_OVERHEAD = 61
  const val BRIDGE_MAX_CIPHERTEXT = 2048
  const val BRIDGE_MAX_PLAINTEXT = 2048 - 61
  const val BRIDGE_MAX_MESSAGE_ID = 128
  const val BRIDGE_MAX_RAW_MESSAGE_ID = 256
  const val BRIDGE_MAX_CIPHERTEXT_TEXT = 4096
  const val BRIDGE_DOMAIN = "popopx.mesh.bridge.v1"

  const val GATT_SERVICE_UUID = "D3A6F5A1-2C4E-4B9A-8F7D-1E2C3B4A5960"
  const val GATT_CHARACTERISTIC_UUID = "B7C1D4E2-5A6F-4B3C-9D8E-0F1A2B3C4D5E"
  const val ADVERTISED_NAME = "POPOPX"
  const val GAP_NAME = "POPOPX-RELAY"
  const val BLE_MAX_ATT_MTU = 517
  // Android GATT attribute writes are capped at 512 bytes even when ATT MTU is larger.
  const val BLE_MAX_FRAME = 512
  const val BLE_DEFAULT_USABLE_FRAME = 20
  const val NODE_SENDER_ID = "ESP32S3!"
}

enum class PopopxHardwareMeshType(val wireValue: Int) {
  ANNOUNCE(0x01),
  MESSAGE(0x02),
  LEAVE(0x03),
  NOISE_HANDSHAKE(0x10),
  NOISE_ENCRYPTED(0x11),
  FRAGMENT(0x20),
  PING(0x26),
  PONG(0x27),
  PAIRING_REQUEST(0x30),
  PAIRING_ACK(0x31),
  DELIVERY_ACK(0x32),
  BRIDGED_ACK(0x33),
  REVERSE_BEACON_REGISTRATION(0x34),
  REVERSE_BEACON_GRANT(0x35),
  REVERSE_BEACON_NACK(0x36),
  MESH_IDENTITY(0x37),
  GROUP_STATE(0x40),
  GROUP_MESSAGE(0x41),
  MESH_BRIDGE(0x42),
  ;

  companion object {
    fun of(value: Int): PopopxHardwareMeshType? = entries.firstOrNull { it.wireValue == value }
  }
}

private fun ByteArray.putU16Be(offset: Int, value: Int) {
  this[offset] = ((value ushr 8) and 0xff).toByte()
  this[offset + 1] = (value and 0xff).toByte()
}

private fun ByteArray.putU64Be(offset: Int, value: Long) {
  var v = value
  for (i in 7 downTo 0) {
    this[offset + i] = (v and 0xff).toByte()
    v = v ushr 8
  }
}

private fun ByteArray.u16Be(offset: Int): Int =
  ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)

private fun ByteArray.u64Be(offset: Int): Long {
  var v = 0L
  for (i in 0 until 8) v = (v shl 8) or (this[offset + i].toLong() and 0xff)
  return v
}

data class PopopxHardwareMeshPacket(
  val version: Int = PopopxHardwareMeshLimits.PACKET_VERSION,
  val type: Int,
  val ttl: Int,
  val timestamp: Long,
  val senderId: ByteArray,
  val recipientId: ByteArray? = null,
  val payload: ByteArray,
  val signature: ByteArray? = null,
) {
  val isBroadcast: Boolean
    get() {
      val recipient = recipientId ?: return true
      return recipient.size == PopopxHardwareMeshLimits.RECIPIENT_BYTES &&
        recipient.all { it == 0xff.toByte() }
    }

  val packetId: ByteArray
    get() {
      val stamp = ByteArray(8)
      stamp.putU64Be(0, timestamp)
      val input = ByteArray(1 + senderId.size + 8 + payload.size)
      input[0] = type.toByte()
      senderId.copyInto(input, 1)
      stamp.copyInto(input, 1 + senderId.size)
      payload.copyInto(input, 1 + senderId.size + 8)
      return PopopxPairBytes.sha256(input).copyOfRange(0, PopopxHardwareMeshLimits.PACKET_ID_BYTES)
    }

  fun encode(padded: Boolean = false): ByteArray {
    if (version != PopopxHardwareMeshLimits.PACKET_VERSION) {
      meshFail(PopopxHardwareMeshErrors.FORMAT, "mesh packet version")
    }
    if (payload.size > PopopxHardwareMeshLimits.MAX_PAYLOAD) {
      meshFail(PopopxHardwareMeshErrors.RANGE, "mesh payload too large")
    }
    if (senderId.size != PopopxHardwareMeshLimits.SENDER_BYTES) {
      meshFail(PopopxHardwareMeshErrors.FORMAT, "mesh sender length")
    }
    if (recipientId != null && recipientId.size != PopopxHardwareMeshLimits.RECIPIENT_BYTES) {
      meshFail(PopopxHardwareMeshErrors.FORMAT, "mesh recipient length")
    }
    if (signature != null && signature.size != PopopxHardwareMeshLimits.SIGNATURE_BYTES) {
      meshFail(PopopxHardwareMeshErrors.FORMAT, "mesh signature length")
    }
    var flags = 0
    if (recipientId != null) flags = flags or PopopxHardwareMeshLimits.FLAG_RECIPIENT
    if (signature != null) flags = flags or PopopxHardwareMeshLimits.FLAG_SIGNATURE
    var rawLen = PopopxHardwareMeshLimits.HEADER_BYTES +
      PopopxHardwareMeshLimits.SENDER_BYTES + payload.size
    if (recipientId != null) rawLen += PopopxHardwareMeshLimits.RECIPIENT_BYTES
    if (signature != null) rawLen += PopopxHardwareMeshLimits.SIGNATURE_BYTES
    val padLen = if (padded) {
      val target = optimalBlockSize(rawLen)
      if (rawLen < target && target - rawLen <= 255) target - rawLen else 0
    } else 0
    val out = ByteArray(rawLen + padLen)
    var off = 0
    out[off++] = version.toByte()
    out[off++] = type.toByte()
    out[off++] = (ttl and 0xff).toByte()
    out.putU64Be(off, timestamp)
    off += 8
    out[off++] = flags.toByte()
    out.putU16Be(off, payload.size)
    off += 2
    senderId.copyInto(out, off)
    off += PopopxHardwareMeshLimits.SENDER_BYTES
    if (recipientId != null) {
      recipientId.copyInto(out, off)
      off += PopopxHardwareMeshLimits.RECIPIENT_BYTES
    }
    payload.copyInto(out, off)
    off += payload.size
    if (signature != null) {
      signature.copyInto(out, off)
      off += PopopxHardwareMeshLimits.SIGNATURE_BYTES
    }
    if (padLen > 0) {
      for (i in 0 until padLen) out[off + i] = padLen.toByte()
    }
    return out
  }

  override fun equals(other: Any?): Boolean =
    other is PopopxHardwareMeshPacket &&
      version == other.version && type == other.type && ttl == other.ttl &&
      timestamp == other.timestamp && senderId.contentEquals(other.senderId) &&
      ((recipientId == null && other.recipientId == null) ||
        (recipientId != null && other.recipientId != null && recipientId.contentEquals(other.recipientId))) &&
      payload.contentEquals(other.payload) &&
      ((signature == null && other.signature == null) ||
        (signature != null && other.signature != null && signature.contentEquals(other.signature)))

  override fun hashCode(): Int {
    var result = version
    result = 31 * result + type
    result = 31 * result + ttl
    result = 31 * result + timestamp.hashCode()
    result = 31 * result + senderId.contentHashCode()
    result = 31 * result + (recipientId?.contentHashCode() ?: 0)
    result = 31 * result + payload.contentHashCode()
    result = 31 * result + (signature?.contentHashCode() ?: 0)
    return result
  }

  companion object {
    fun optimalBlockSize(size: Int): Int {
      for (block in intArrayOf(256, 512, 1024, 2048)) if (size <= block) return block
      return size
    }

    fun unpadLen(data: ByteArray): Int {
      if (data.isEmpty()) return 0
      val padLen = data[data.lastIndex].toInt() and 0xff
      if (padLen == 0 || padLen > data.size) return data.size
      for (i in data.size - padLen until data.size) {
        if ((data[i].toInt() and 0xff) != padLen) return data.size
      }
      return data.size - padLen
    }

    fun decodeExact(data: ByteArray): PopopxHardwareMeshPacket? {
      if (data.size < PopopxHardwareMeshLimits.HEADER_BYTES + PopopxHardwareMeshLimits.SENDER_BYTES) {
        return null
      }
      if ((data[0].toInt() and 0xff) != PopopxHardwareMeshLimits.PACKET_VERSION) return null
      val type = data[1].toInt() and 0xff
      val ttl = data[2].toInt() and 0xff
      val timestamp = data.u64Be(3)
      val flags = data[11].toInt() and 0xff
      val payloadLen = data.u16Be(12)
      var off = PopopxHardwareMeshLimits.HEADER_BYTES
      if (data.size < off + PopopxHardwareMeshLimits.SENDER_BYTES) return null
      val sender = data.copyOfRange(off, off + PopopxHardwareMeshLimits.SENDER_BYTES)
      off += PopopxHardwareMeshLimits.SENDER_BYTES
      var recipient: ByteArray? = null
      if ((flags and PopopxHardwareMeshLimits.FLAG_RECIPIENT) != 0) {
        if (data.size < off + PopopxHardwareMeshLimits.RECIPIENT_BYTES) return null
        recipient = data.copyOfRange(off, off + PopopxHardwareMeshLimits.RECIPIENT_BYTES)
        off += PopopxHardwareMeshLimits.RECIPIENT_BYTES
      }
      if (data.size < off + payloadLen) return null
      val payload = data.copyOfRange(off, off + payloadLen)
      off += payloadLen
      var signature: ByteArray? = null
      if ((flags and PopopxHardwareMeshLimits.FLAG_SIGNATURE) != 0) {
        if (data.size < off + PopopxHardwareMeshLimits.SIGNATURE_BYTES) return null
        signature = data.copyOfRange(off, off + PopopxHardwareMeshLimits.SIGNATURE_BYTES)
        off += PopopxHardwareMeshLimits.SIGNATURE_BYTES
      }
      return PopopxHardwareMeshPacket(
        version = PopopxHardwareMeshLimits.PACKET_VERSION,
        type = type,
        ttl = ttl,
        timestamp = timestamp,
        senderId = sender,
        recipientId = recipient,
        payload = payload,
        signature = signature,
      )
    }

    fun decode(data: ByteArray): PopopxHardwareMeshPacket? =
      decodeExact(data) ?: decodeExact(data.copyOfRange(0, unpadLen(data)))
  }
}

data class PopopxHardwareFragmentHeader(
  val sender: Long,
  val fragmentId: Long,
  val index: Int,
  val total: Int,
  val originalType: Int,
  val data: ByteArray,
  val isBroadcast: Boolean,
) {
  val fragmentIdBytes: ByteArray
    get() = ByteArray(8).also { it.putU64Be(0, fragmentId) }

  companion object {
    fun parse(packet: PopopxHardwareMeshPacket): PopopxHardwareFragmentHeader? {
      if (packet.payload.size < PopopxHardwareMeshLimits.FRAGMENT_HEADER_BYTES) return null
      if (packet.senderId.size != PopopxHardwareMeshLimits.SENDER_BYTES) return null
      val index = packet.payload.u16Be(8)
      val total = packet.payload.u16Be(10)
      if (total == 0 || total > PopopxHardwareMeshLimits.FRAGMENT_MAX_TOTAL || index >= total) return null
      return PopopxHardwareFragmentHeader(
        sender = packet.senderId.u64Be(0),
        fragmentId = packet.payload.u64Be(0),
        index = index,
        total = total,
        originalType = packet.payload[12].toInt() and 0xff,
        data = packet.payload.copyOfRange(PopopxHardwareMeshLimits.FRAGMENT_HEADER_BYTES, packet.payload.size),
        isBroadcast = packet.isBroadcast,
      )
    }
  }
}

object PopopxHardwareMeshFragmenter {
  private val random = SecureRandom()

  fun randomFragmentId(): ByteArray = ByteArray(PopopxHardwareMeshLimits.FRAGMENT_ID_BYTES).also { random.nextBytes(it) }

  fun fragment(
    source: PopopxHardwareMeshPacket,
    maxPayloadBytes: Int,
    fragmentId: ByteArray = randomFragmentId(),
  ): List<PopopxHardwareMeshPacket>? {
    if (fragmentId.size != PopopxHardwareMeshLimits.FRAGMENT_ID_BYTES) return null
    if (source.type == PopopxHardwareMeshType.FRAGMENT.wireValue) return null
    if (source.payload.isEmpty()) return null
    if (maxPayloadBytes <= PopopxHardwareMeshLimits.FRAGMENT_HEADER_BYTES) return null
    val chunkSize = maxPayloadBytes - PopopxHardwareMeshLimits.FRAGMENT_HEADER_BYTES
    val count = (source.payload.size + chunkSize - 1) / chunkSize
    if (count > PopopxHardwareMeshLimits.FRAGMENT_MAX_TOTAL) return null
    val out = ArrayList<PopopxHardwareMeshPacket>(count)
    var offset = 0
    for (index in 0 until count) {
      val end = minOf(offset + chunkSize, source.payload.size)
      val chunk = source.payload.copyOfRange(offset, end)
      val payload = ByteArray(PopopxHardwareMeshLimits.FRAGMENT_HEADER_BYTES + chunk.size)
      fragmentId.copyInto(payload, 0)
      payload.putU16Be(8, index)
      payload.putU16Be(10, count)
      payload[12] = source.type.toByte()
      chunk.copyInto(payload, PopopxHardwareMeshLimits.FRAGMENT_HEADER_BYTES)
      out.add(
        PopopxHardwareMeshPacket(
          version = source.version,
          type = PopopxHardwareMeshType.FRAGMENT.wireValue,
          ttl = source.ttl,
          timestamp = source.timestamp,
          senderId = source.senderId.copyOf(),
          recipientId = source.recipientId?.copyOf(),
          payload = payload,
          signature = source.signature?.copyOf(),
        )
      )
      offset = end
    }
    return out
  }
}

enum class PopopxHardwareAppendKind { NOT_FRAGMENT, STORED, COMPLETE, REJECTED }

enum class PopopxHardwareRejection {
  NONE,
  MALFORMED_HEADER,
  TOO_MANY_IN_FLIGHT,
  OVERSIZED,
  EXPIRED,
}

data class PopopxHardwareAssemblerOutcome(
  val kind: PopopxHardwareAppendKind,
  val rejection: PopopxHardwareRejection = PopopxHardwareRejection.NONE,
  val projectedBytes: Int = 0,
  val limitBytes: Int = 0,
  val sender: Long = 0,
  val fragmentId: Long = 0,
  val originalType: Int = 0,
  val data: ByteArray? = null,
) {
  val dataLen: Int get() = data?.size ?: 0
}

class PopopxHardwareMeshAssembler(
  lifetimeMs: Long = PopopxHardwareMeshLimits.DEFAULT_FRAGMENT_LIFETIME_MS,
  maxInFlight: Int = PopopxHardwareMeshLimits.DEFAULT_MAX_IN_FLIGHT,
  maxReassembledBytes: Int = PopopxHardwareMeshLimits.DEFAULT_MAX_REASSEMBLED_BYTES,
) {
  private data class Key(val sender: Long, val fragmentId: Long)

  private class Stream(
    val total: Int,
    val originalType: Int,
    val startedMs: Long,
    var heldBytes: Int = 0,
    val chunks: HashMap<Int, ByteArray> = HashMap(),
  )

  private val lifetime = if (lifetimeMs != 0L) lifetimeMs else PopopxHardwareMeshLimits.DEFAULT_FRAGMENT_LIFETIME_MS
  private val maxStreams = when {
    maxInFlight <= 0 -> PopopxHardwareMeshLimits.DEFAULT_MAX_IN_FLIGHT
    maxInFlight > PopopxHardwareMeshLimits.DEFAULT_MAX_IN_FLIGHT -> PopopxHardwareMeshLimits.DEFAULT_MAX_IN_FLIGHT
    else -> maxInFlight
  }
  private val byteLimit = if (maxReassembledBytes > 0) maxReassembledBytes else PopopxHardwareMeshLimits.DEFAULT_MAX_REASSEMBLED_BYTES
  private val streams = HashMap<Key, Stream>()

  val inFlightCount: Int
    get() = synchronized(streams) { streams.size }

  private fun elapsed(started: Long, now: Long): Long = if (now >= started) now - started else 0L

  fun append(packet: PopopxHardwareMeshPacket, nowMs: Long): PopopxHardwareAssemblerOutcome {
    if (packet.type != PopopxHardwareMeshType.FRAGMENT.wireValue) {
      return PopopxHardwareAssemblerOutcome(PopopxHardwareAppendKind.NOT_FRAGMENT)
    }
    val header = PopopxHardwareFragmentHeader.parse(packet)
    if (header == null) {
      return PopopxHardwareAssemblerOutcome(
        kind = PopopxHardwareAppendKind.REJECTED,
        rejection = PopopxHardwareRejection.MALFORMED_HEADER,
      )
    }
    return synchronized(streams) {
      val key = Key(header.sender, header.fragmentId)
      var stream = streams[key]
      var replaced = 0
      if (stream != null) {
        if (elapsed(stream.startedMs, nowMs) > lifetime) {
          streams.remove(key)
          return@synchronized PopopxHardwareAssemblerOutcome(
            kind = PopopxHardwareAppendKind.REJECTED,
            rejection = PopopxHardwareRejection.EXPIRED,
            sender = header.sender,
            fragmentId = header.fragmentId,
            originalType = header.originalType,
            limitBytes = byteLimit,
          )
        }
        if (stream.total != header.total || stream.originalType != header.originalType) {
          streams.remove(key)
          return@synchronized PopopxHardwareAssemblerOutcome(
            kind = PopopxHardwareAppendKind.REJECTED,
            rejection = PopopxHardwareRejection.MALFORMED_HEADER,
            sender = header.sender,
            fragmentId = header.fragmentId,
            originalType = header.originalType,
            limitBytes = byteLimit,
          )
        }
        replaced = stream.chunks[header.index]?.size ?: 0
      }
      val projected = (stream?.heldBytes ?: 0) - replaced + header.data.size
      if (projected > byteLimit) {
        if (stream != null) streams.remove(key)
        return@synchronized PopopxHardwareAssemblerOutcome(
          kind = PopopxHardwareAppendKind.REJECTED,
          rejection = PopopxHardwareRejection.OVERSIZED,
          projectedBytes = projected,
          limitBytes = byteLimit,
          sender = header.sender,
          fragmentId = header.fragmentId,
          originalType = header.originalType,
        )
      }
      if (stream == null) {
        if (streams.size >= maxStreams) {
          return@synchronized PopopxHardwareAssemblerOutcome(
            kind = PopopxHardwareAppendKind.REJECTED,
            rejection = PopopxHardwareRejection.TOO_MANY_IN_FLIGHT,
            projectedBytes = projected,
            limitBytes = byteLimit,
            sender = header.sender,
            fragmentId = header.fragmentId,
            originalType = header.originalType,
          )
        }
        stream = Stream(total = header.total, originalType = header.originalType, startedMs = nowMs)
      }
      stream.chunks[header.index] = header.data
      stream.heldBytes = projected
      if (stream.chunks.size < header.total) {
        streams[key] = stream
        return@synchronized PopopxHardwareAssemblerOutcome(
          kind = PopopxHardwareAppendKind.STORED,
          projectedBytes = projected,
          limitBytes = byteLimit,
          sender = header.sender,
          fragmentId = header.fragmentId,
          originalType = header.originalType,
        )
      }
      val complete = ByteArray(projected)
      var outOffset = 0
      for (index in 0 until header.total) {
        val chunk = stream.chunks[index] ?: continue
        chunk.copyInto(complete, outOffset)
        outOffset += chunk.size
      }
      streams.remove(key)
      PopopxHardwareAssemblerOutcome(
        kind = PopopxHardwareAppendKind.COMPLETE,
        projectedBytes = projected,
        limitBytes = byteLimit,
        sender = header.sender,
        fragmentId = header.fragmentId,
        originalType = header.originalType,
        data = complete.copyOf(outOffset),
      )
    }
  }

  fun prune(nowMs: Long): Int {
    return synchronized(streams) {
      val expired = ArrayList<Key>()
      for ((key, stream) in streams) {
        if (elapsed(stream.startedMs, nowMs) > lifetime) expired.add(key)
      }
      for (key in expired) streams.remove(key)
      expired.size
    }
  }
}

enum class PopopxHardwareControlKind(val messageType: Int) {
  NONE(0),
  PAIRING_REQUEST(PopopxHardwareMeshType.PAIRING_REQUEST.wireValue),
  PAIRING_ACK(PopopxHardwareMeshType.PAIRING_ACK.wireValue),
  DELIVERY_ACK(PopopxHardwareMeshType.DELIVERY_ACK.wireValue),
  BRIDGED_ACK(PopopxHardwareMeshType.BRIDGED_ACK.wireValue),
  REVERSE_BEACON_REGISTRATION(PopopxHardwareMeshType.REVERSE_BEACON_REGISTRATION.wireValue),
  REVERSE_BEACON_GRANT(PopopxHardwareMeshType.REVERSE_BEACON_GRANT.wireValue),
  REVERSE_BEACON_NACK(PopopxHardwareMeshType.REVERSE_BEACON_NACK.wireValue),
  MESH_IDENTITY(PopopxHardwareMeshType.MESH_IDENTITY.wireValue),
}

data class PopopxHardwareControlFrame(
  val kind: PopopxHardwareControlKind,
  val messageType: Int,
  val argument: ByteArray,
  val canonical: String = "",
) {
  val argumentText: String get() = argument.toString(Charsets.UTF_8)
}

object PopopxHardwareControl {
  private fun ascii(value: String): ByteArray = value.encodeToByteArray()

  private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
    if (data.size < prefix.size) return false
    for (i in prefix.indices) if (data[i] != prefix[i]) return false
    return true
  }

  private fun isHexDigit(c: Int): Boolean =
    c in '0'.code..'9'.code || c in 'a'.code..'f'.code || c in 'A'.code..'F'.code

  private fun isHex64(data: ByteArray, offset: Int, len: Int): Boolean {
    if (len != 64) return false
    for (i in 0 until len) if (!isHexDigit(data[offset + i].toInt() and 0xff)) return false
    return true
  }

  private fun longArg(data: ByteArray, prefix: String, max: Int): ByteArray? {
    val p = ascii(prefix)
    if (!startsWith(data, p)) return null
    val len = data.size - p.size
    if (len <= 0 || len > max) return null
    return data.copyOfRange(p.size, data.size)
  }

  fun parse(text: ByteArray): PopopxHardwareControlFrame? {
    val pairingReq = ascii("SYS_POPOPX_REQ:")
    if (startsWith(text, pairingReq)) {
      if (text.size <= pairingReq.size) return null
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.PAIRING_REQUEST,
        PopopxHardwareMeshType.PAIRING_REQUEST.wireValue,
        text.copyOfRange(pairingReq.size, text.size),
      )
    }
    val pairingAck = ascii("SYS_POPOPX_ACK:")
    if (startsWith(text, pairingAck)) {
      val alen = text.size - pairingAck.size
      if (!isHex64(text, pairingAck.size, alen)) return null
      val arg = text.copyOfRange(pairingAck.size, text.size)
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.PAIRING_ACK,
        PopopxHardwareMeshType.PAIRING_ACK.wireValue,
        arg,
        canonical = arg.toString(Charsets.US_ASCII),
      )
    }
    longArg(text, "BLE_ACK:", PopopxHardwareMeshLimits.CONTROL_MAX_ACK_ARG)?.let {
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.DELIVERY_ACK,
        PopopxHardwareMeshType.DELIVERY_ACK.wireValue,
        it,
      )
    }
    longArg(text, "BRIDGED_ACK:", PopopxHardwareMeshLimits.CONTROL_MAX_ACK_ARG)?.let {
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.BRIDGED_ACK,
        PopopxHardwareMeshType.BRIDGED_ACK.wireValue,
        it,
      )
    }
    longArg(text, "PPXREV1_REG:", PopopxHardwareMeshLimits.CONTROL_MAX_REG_ARG)?.let {
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.REVERSE_BEACON_REGISTRATION,
        PopopxHardwareMeshType.REVERSE_BEACON_REGISTRATION.wireValue,
        it,
      )
    }
    longArg(text, "PPXREV1_REG_ACK:", PopopxHardwareMeshLimits.CONTROL_MAX_GRANT_ARG)?.let {
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.REVERSE_BEACON_GRANT,
        PopopxHardwareMeshType.REVERSE_BEACON_GRANT.wireValue,
        it,
      )
    }
    longArg(text, "PPXREV1_REG_NACK:", PopopxHardwareMeshLimits.CONTROL_MAX_NACK_ARG)?.let {
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.REVERSE_BEACON_NACK,
        PopopxHardwareMeshType.REVERSE_BEACON_NACK.wireValue,
        it,
      )
    }
    val ppxid = ascii("PPXID1:")
    if (startsWith(text, ppxid)) {
      val alen = text.size - ppxid.size
      if (!isHex64(text, ppxid.size, alen)) return null
      val arg = text.copyOfRange(ppxid.size, text.size)
      val canonical = arg.toString(Charsets.US_ASCII).lowercase()
      return PopopxHardwareControlFrame(
        PopopxHardwareControlKind.MESH_IDENTITY,
        PopopxHardwareMeshType.MESH_IDENTITY.wireValue,
        arg,
        canonical = canonical,
      )
    }
    return null
  }
}

object PopopxHardwareBase64 {
  private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

  private fun b64Val(c: Int): Int = when (c) {
    in 'A'.code..'Z'.code -> c - 'A'.code
    in 'a'.code..'z'.code -> c - 'a'.code + 26
    in '0'.code..'9'.code -> c - '0'.code + 52
    '+'.code -> 62
    '/'.code -> 63
    else -> -1
  }

  fun encode(input: ByteArray): String {
    val out = StringBuilder(((input.size + 2) / 3) * 4)
    var i = 0
    while (i + 3 <= input.size) {
      val v = ((input[i].toInt() and 0xff) shl 16) or
        ((input[i + 1].toInt() and 0xff) shl 8) or
        (input[i + 2].toInt() and 0xff)
      out.append(ALPHABET[(v ushr 18) and 0x3f])
      out.append(ALPHABET[(v ushr 12) and 0x3f])
      out.append(ALPHABET[(v ushr 6) and 0x3f])
      out.append(ALPHABET[v and 0x3f])
      i += 3
    }
    if (i < input.size) {
      var v = (input[i].toInt() and 0xff) shl 16
      val rem = input.size - i
      if (rem == 2) v = v or ((input[i + 1].toInt() and 0xff) shl 8)
      out.append(ALPHABET[(v ushr 18) and 0x3f])
      out.append(ALPHABET[(v ushr 12) and 0x3f])
      out.append(if (rem == 2) ALPHABET[(v ushr 6) and 0x3f] else '=')
      out.append('=')
    }
    return out.toString()
  }

  fun decode(input: ByteArray, maxOut: Int = Int.MAX_VALUE): ByteArray? {
    val len = input.size
    if (len == 0) return ByteArray(0)
    if (len % 4 == 1) return null
    val out = java.io.ByteArrayOutputStream(minOf(len, maxOut.coerceAtMost(len)))
    fun emit(b: Int): Boolean {
      if (out.size() >= maxOut) return false
      out.write(b)
      return true
    }
    var i = 0
    loop@ while (i < len) {
      val chunk = minOf(4, len - i)
      if (input[i].toInt() == '='.code) return null
      val v0 = b64Val(input[i].toInt() and 0xff)
      if (v0 < 0) return null
      if (i + 1 >= len) return null
      val v1 = b64Val(input[i + 1].toInt() and 0xff)
      if (v1 < 0) return null
      if (chunk == 2) {
        if ((v1 and 0x0f) != 0) return null
        if (!emit((v0 shl 2) or (v1 shr 4))) return null
        i += 2
        break@loop
      }
      if (input[i + 2].toInt() == '='.code) {
        if (chunk != 4 || input[i + 3].toInt() != '='.code) return null
        if (!emit((v0 shl 2) or (v1 shr 4))) return null
        i += 4
        break@loop
      }
      val v2 = b64Val(input[i + 2].toInt() and 0xff)
      if (v2 < 0) return null
      if (chunk == 3) {
        if ((v2 and 0x03) != 0) return null
        if (!emit((v0 shl 2) or (v1 shr 4))) return null
        if (!emit(((v1 and 0x0f) shl 4) or (v2 shr 2))) return null
        i += 3
        break@loop
      }
      if (input[i + 3].toInt() == '='.code) {
        if ((v2 and 0x03) != 0) return null
        if (!emit((v0 shl 2) or (v1 shr 4))) return null
        if (!emit(((v1 and 0x0f) shl 4) or (v2 shr 2))) return null
        i += 4
        break@loop
      }
      val v3 = b64Val(input[i + 3].toInt() and 0xff)
      if (v3 < 0) return null
      if (!emit((v0 shl 2) or (v1 shr 4))) return null
      if (!emit(((v1 and 0x0f) shl 4) or (v2 shr 2))) return null
      if (!emit(((v2 and 0x03) shl 6) or v3)) return null
      i += 4
    }
    if (i < len) return null
    return out.toByteArray()
  }

  fun decode(input: String, maxOut: Int = Int.MAX_VALUE): ByteArray? =
    decode(input.encodeToByteArray(), maxOut)
}

object PopopxHardwareBridgeErrors {
  const val OK = 0
  const val ARG = -1
  const val BUFFER = -2
  const val CRYPTO = -3
  const val AUTH = -4
  const val FORMAT = -5
  const val TOO_LARGE = -6
}

class PopopxHardwareBridgeException(val code: Int, message: String) : Exception(message)

private fun bridgeFail(code: Int, message: String): Nothing =
  throw PopopxHardwareBridgeException(code, message)

data class PopopxHardwareBridgeOpened(
  val plaintext: ByteArray,
  val senderPublicKey: ByteArray,
) {
  val text: String get() = plaintext.decodeToString()
}

data class PopopxHardwareBridgeJsonPayload(
  val rawMessageId: ByteArray,
  val ciphertext: ByteArray,
)

object PopopxHardwareBridgeCrypto {
  private val random = SecureRandom()

  private fun isAsciiWs(c: Int): Boolean =
    c == ' '.code || c == '\t'.code || c == '\n'.code || c == '\r'.code ||
      c == 0x0b || c == 0x0c

  fun normalizeMessageId(messageId: ByteArray): ByteArray? {
    var start = 0
    var end = messageId.size
    while (start < end && isAsciiWs(messageId[start].toInt() and 0xff)) start++
    while (end > start && isAsciiWs(messageId[end - 1].toInt() and 0xff)) end--
    val len = end - start
    if (len == 0 || len > PopopxHardwareMeshLimits.BRIDGE_MAX_MESSAGE_ID) return null
    return messageId.copyOfRange(start, end)
  }

  fun normalizeMessageId(messageId: String): ByteArray? = normalizeMessageId(messageId.encodeToByteArray())

  private fun aad(normalizedId: ByteArray, senderPub: ByteArray, recipientPub: ByteArray): ByteArray {
    if (normalizedId.isEmpty() || normalizedId.size > PopopxHardwareMeshLimits.BRIDGE_MAX_MESSAGE_ID) {
      bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge message id")
    }
    if (senderPub.size != 32 || recipientPub.size != 32) {
      bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge key length")
    }
    val domain = PopopxHardwareMeshLimits.BRIDGE_DOMAIN.encodeToByteArray()
    val out = ByteArray(domain.size + 1 + normalizedId.size + 1 + 32 + 32)
    var pos = 0
    domain.copyInto(out, pos)
    pos += domain.size
    out[pos++] = 0
    normalizedId.copyInto(out, pos)
    pos += normalizedId.size
    out[pos++] = 0
    senderPub.copyInto(out, pos)
    pos += 32
    recipientPub.copyInto(out, pos)
    return out
  }

  private fun deriveKey(shared: ByteArray, aad: ByteArray): ByteArray {
    val prk = PopopxPairBytes.hmacedSha256(ByteArray(32), shared)
    val info = ByteArray(aad.size + 1)
    aad.copyInto(info)
    info[aad.size] = 1
    return PopopxPairBytes.hmacedSha256(prk, info)
  }

  private fun chachaSeal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray? {
    if (nonce.size != 12) return null
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
      val out = ByteArray(cipher.getOutputSize(plaintext.size))
      val written = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
      val total = written + cipher.doFinal(out, written)
      out.copyOf(total)
    } catch (_: Exception) {
      null
    }
  }

  private fun chachaOpen(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray? {
    if (nonce.size != 12 || sealed.size < 16) return null
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
      val out = ByteArray(cipher.getOutputSize(sealed.size))
      val written = cipher.processBytes(sealed, 0, sealed.size, out, 0)
      val total = written + cipher.doFinal(out, written)
      out.copyOf(total)
    } catch (_: Exception) {
      null
    }
  }

  fun seal(
    senderPrivate: ByteArray,
    recipientPublic: ByteArray,
    messageId: ByteArray,
    plaintext: ByteArray,
    nonceOverride: ByteArray? = null,
  ): ByteArray {
    if (senderPrivate.size != 32 || recipientPublic.size != 32) {
      bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge key length")
    }
    if (plaintext.size > PopopxHardwareMeshLimits.BRIDGE_MAX_PLAINTEXT) {
      bridgeFail(PopopxHardwareBridgeErrors.TOO_LARGE, "bridge plaintext too large")
    }
    val normalized = normalizeMessageId(messageId)
      ?: bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge message id")
    if (popopxPairIsZero(senderPrivate) || popopxPairIsZero(recipientPublic)) {
      bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge zero key")
    }
    val senderPub = PopopxPairBytes.x25519Public(senderPrivate)
    val shared = PopopxPairBytes.x25519Shared(senderPrivate, recipientPublic)
      ?: bridgeFail(PopopxHardwareBridgeErrors.AUTH, "bridge agreement failed")
    val aad = aad(normalized, senderPub, recipientPublic)
    val key = deriveKey(shared, aad)
    val nonce = nonceOverride?.copyOf() ?: ByteArray(12).also { random.nextBytes(it) }
    if (nonce.size != 12) bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge nonce")
    val sealed = chachaSeal(key, nonce, plaintext, aad)
      ?: bridgeFail(PopopxHardwareBridgeErrors.CRYPTO, "bridge seal failed")
    if (sealed.size != plaintext.size + 16) bridgeFail(PopopxHardwareBridgeErrors.CRYPTO, "bridge seal length")
    val out = ByteArray(PopopxHardwareMeshLimits.BRIDGE_OVERHEAD + plaintext.size)
    out[0] = PopopxHardwareMeshLimits.BRIDGE_VERSION.toByte()
    senderPub.copyInto(out, 1)
    nonce.copyInto(out, 33)
    sealed.copyInto(out, 45)
    return out
  }

  fun open(
    recipientPrivate: ByteArray,
    blob: ByteArray,
    messageId: ByteArray,
  ): PopopxHardwareBridgeOpened {
    if (recipientPrivate.size != 32) bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge recipient key")
    if (popopxPairIsZero(recipientPrivate)) bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge zero recipient")
    val normalized = normalizeMessageId(messageId)
      ?: bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge message id")
    if (blob.size < PopopxHardwareMeshLimits.BRIDGE_OVERHEAD ||
      blob.size > PopopxHardwareMeshLimits.BRIDGE_MAX_CIPHERTEXT
    ) {
      bridgeFail(PopopxHardwareBridgeErrors.FORMAT, "bridge carrier length")
    }
    if ((blob[0].toInt() and 0xff) != PopopxHardwareMeshLimits.BRIDGE_VERSION) {
      bridgeFail(PopopxHardwareBridgeErrors.FORMAT, "bridge carrier version")
    }
    val senderPub = blob.copyOfRange(1, 33)
    if (popopxPairIsZero(senderPub)) bridgeFail(PopopxHardwareBridgeErrors.FORMAT, "bridge sender key")
    val nonce = blob.copyOfRange(33, 45)
    val cipherAndTag = blob.copyOfRange(45, blob.size)
    val recipientPub = PopopxPairBytes.x25519Public(recipientPrivate)
    val shared = PopopxPairBytes.x25519Shared(recipientPrivate, senderPub)
      ?: bridgeFail(PopopxHardwareBridgeErrors.AUTH, "bridge agreement failed")
    val aad = aad(normalized, senderPub, recipientPub)
    val key = deriveKey(shared, aad)
    val plaintext = chachaOpen(key, nonce, cipherAndTag, aad)
      ?: bridgeFail(PopopxHardwareBridgeErrors.AUTH, "bridge auth failed")
    if (plaintext.size != blob.size - PopopxHardwareMeshLimits.BRIDGE_OVERHEAD) {
      bridgeFail(PopopxHardwareBridgeErrors.CRYPTO, "bridge open length")
    }
    return PopopxHardwareBridgeOpened(plaintext, senderPub)
  }

  fun open(
    recipientPrivate: ByteArray,
    blob: ByteArray,
    messageId: String,
  ): PopopxHardwareBridgeOpened =
    open(recipientPrivate, blob, messageId.encodeToByteArray())
}

object PopopxHardwareBridgeJson {
  private fun escapeJsonAscii(bytes: ByteArray): String? {
    val out = StringBuilder(bytes.size + 8)
    for (b in bytes) {
      val c = b.toInt() and 0xff
      if (c == 0) return null
      when {
        c == '"'.code -> out.append("\\\"")
        c == '\\'.code -> out.append("\\\\")
        c == '/'.code -> out.append("/")
        c == '\b'.code -> out.append("\\b")
        c == '\u000c'.code -> out.append("\\f")
        c == '\n'.code -> out.append("\\n")
        c == '\r'.code -> out.append("\\r")
        c == '\t'.code -> out.append("\\t")
        c < 0x20 -> out.append("\\u00").append(c.toString(16).padStart(2, '0'))
        else -> out.append(c.toChar())
      }
    }
    return out.toString()
  }

  fun encode(messageId: ByteArray, ciphertext: ByteArray): ByteArray {
    if (messageId.size > PopopxHardwareMeshLimits.BRIDGE_MAX_RAW_MESSAGE_ID) {
      bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge raw id too long")
    }
    if (ciphertext.size > PopopxHardwareMeshLimits.BRIDGE_MAX_CIPHERTEXT) {
      bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge ciphertext too long")
    }
    val id = escapeJsonAscii(messageId)
      ?: bridgeFail(PopopxHardwareBridgeErrors.ARG, "bridge raw id")
    val text = "{\"message_id\":\"$id\",\"ciphertext\":\"${PopopxHardwareBase64.encode(ciphertext)}\"}"
    return text.encodeToByteArray()
  }

  fun encode(messageId: String, ciphertext: ByteArray): ByteArray =
    encode(messageId.encodeToByteArray(), ciphertext)

  private fun isWs(b: Int): Boolean =
    b == ' '.code || b == '\t'.code || b == '\n'.code || b == '\r'.code

  private fun skipWs(data: ByteArray, pos: Int): Int {
    var p = pos
    while (p < data.size && isWs(data[p].toInt() and 0xff)) p++
    return p
  }

  private fun hex4(data: ByteArray, pos: Int): Int? {
    if (pos + 4 > data.size) return null
    var cp = 0
    for (i in 0 until 4) {
      val c = data[pos + i].toInt() and 0xff
      val v = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> return null
      }
      cp = (cp shl 4) or v
    }
    return cp
  }

  private class Cursor(var pos: Int)

  /** Mirrors router rjson_string: returns decoded bytes, null on malformed/overflow. */
  private fun parseString(data: ByteArray, cur: Cursor, maxOut: Int, capture: Boolean): ByteArray? {
    if (cur.pos >= data.size || data[cur.pos].toInt() != '"'.code) return null
    cur.pos++
    val out = if (capture) java.io.ByteArrayOutputStream() else null
    var count = 0
    while (cur.pos < data.size) {
      var c = data[cur.pos++].toInt() and 0xff
      if (c == '"'.code) {
        return if (out != null) out.toByteArray() else ByteArray(0)
      }
      if (c < 0x20) return null
      if (c == '\\'.code) {
        if (cur.pos >= data.size) return null
        val e = data[cur.pos++].toInt() and 0xff
        c = when (e) {
          '"'.code -> '"'.code
          '\\'.code -> '\\'.code
          '/'.code -> '/'.code
          'b'.code -> '\b'.code
          'f'.code -> 0x0c
          'n'.code -> '\n'.code
          'r'.code -> '\r'.code
          't'.code -> '\t'.code
          'u'.code -> {
            val cp = hex4(data, cur.pos) ?: return null
            cur.pos += 4
            if (cp == 0 || cp > 0x7f) return null
            cp
          }
          else -> return null
        }
      }
      count++
      if (capture) {
        if (count > maxOut) return null
        out!!.write(c)
      }
    }
    return null
  }

  private fun skipValue(data: ByteArray, cur: Cursor, depth: Int): Boolean {
    if (depth > 16) return false
    cur.pos = skipWs(data, cur.pos)
    if (cur.pos >= data.size) return false
    val c = data[cur.pos].toInt() and 0xff
    if (c == '"'.code) return parseString(data, cur, Int.MAX_VALUE, capture = false) != null
    if (c == '{'.code || c == '['.code) {
      val close = if (c == '{'.code) '}'.code else ']'.code
      cur.pos++
      cur.pos = skipWs(data, cur.pos)
      if (cur.pos < data.size && data[cur.pos].toInt() == close) {
        cur.pos++
        return true
      }
      while (true) {
        if (c == '{'.code) {
          cur.pos = skipWs(data, cur.pos)
          if (parseString(data, cur, Int.MAX_VALUE, capture = false) == null) return false
          cur.pos = skipWs(data, cur.pos)
          if (cur.pos >= data.size || data[cur.pos].toInt() != ':'.code) return false
          cur.pos++
        }
        if (!skipValue(data, cur, depth + 1)) return false
        cur.pos = skipWs(data, cur.pos)
        if (cur.pos >= data.size) return false
        val ch = data[cur.pos].toInt()
        if (ch == ','.code) {
          cur.pos++
          continue
        }
        if (ch == close) {
          cur.pos++
          return true
        }
        return false
      }
    }
    val start = cur.pos
    while (cur.pos < data.size) {
      val ch = data[cur.pos].toInt() and 0xff
      if (ch == ','.code || ch == '}'.code || ch == ']'.code || isWs(ch)) break
      cur.pos++
    }
    return cur.pos != start
  }

  /** Mirrors rjson_top_string: null on malformed, empty when absent, else raw decoded value bytes. */
  private fun topString(data: ByteArray, key: String, maxOut: Int): ByteArray? {
    val cur = Cursor(skipWs(data, 0))
    if (cur.pos >= data.size || data[cur.pos].toInt() != '{'.code) return null
    cur.pos++
    cur.pos = skipWs(data, cur.pos)
    if (cur.pos < data.size && data[cur.pos].toInt() == '}'.code) return null
    val keyBytes = key.encodeToByteArray()
    while (true) {
      cur.pos = skipWs(data, cur.pos)
      val k = parseString(data, cur, 47, capture = true) ?: return null
      cur.pos = skipWs(data, cur.pos)
      if (cur.pos >= data.size || data[cur.pos].toInt() != ':'.code) return null
      cur.pos++
      cur.pos = skipWs(data, cur.pos)
      if (k.contentEquals(keyBytes)) {
        return parseString(data, cur, maxOut, capture = true) ?: return null
      }
      if (!skipValue(data, cur, 1)) return null
      cur.pos = skipWs(data, cur.pos)
      if (cur.pos >= data.size) return null
      val ch = data[cur.pos].toInt()
      if (ch == ','.code) {
        cur.pos++
        continue
      }
      if (ch == '}'.code) return null
      return null
    }
  }

  fun parse(payload: ByteArray): PopopxHardwareBridgeJsonPayload? {
    val rawId = topString(payload, "message_id", PopopxHardwareMeshLimits.BRIDGE_MAX_RAW_MESSAGE_ID)
      ?: return null
    if (rawId.isEmpty() || rawId.size > PopopxHardwareMeshLimits.BRIDGE_MAX_RAW_MESSAGE_ID) return null
    val cipherText = topString(payload, "ciphertext", PopopxHardwareMeshLimits.BRIDGE_MAX_CIPHERTEXT_TEXT)
      ?: return null
    val decoded = PopopxHardwareBase64.decode(cipherText) ?: return null
    return PopopxHardwareBridgeJsonPayload(rawId, decoded)
  }
}

object PopopxHardwarePairingFrames {
  val NODE_SENDER_ID: ByteArray = PopopxHardwareMeshLimits.NODE_SENDER_ID.encodeToByteArray()

  fun isNodeSender(senderId: ByteArray): Boolean = senderId.contentEquals(NODE_SENDER_ID)

  fun pairingRequest(
    senderId: ByteArray,
    payload: ByteArray,
    timestampSeconds: Long,
    recipientId: ByteArray? = NODE_SENDER_ID,
  ): PopopxHardwareMeshPacket {
    if (senderId.size != 8 || senderId.contentEquals(NODE_SENDER_ID) || senderId.all { it == 0.toByte() }) {
      meshFail(PopopxHardwareMeshErrors.FORMAT, "phone sender id")
    }
    if (payload.isEmpty()) meshFail(PopopxHardwareMeshErrors.ARG, "pairing payload")
    return PopopxHardwareMeshPacket(
      type = PopopxHardwareMeshType.PAIRING_REQUEST.wireValue,
      // PAIR_HELLO/PAIR_PROV are direct link control frames; TTL 1 stops relay flooding.
      ttl = PopopxHardwareMeshLimits.HOP_TTL_MIN,
      timestamp = timestampSeconds,
      senderId = senderId.copyOf(),
      recipientId = recipientId?.copyOf(),
      payload = payload.copyOf(),
    )
  }

  fun pairingAckPacket(
    senderId: ByteArray,
    recipientId: ByteArray?,
    payload: ByteArray,
    timestampSeconds: Long,
  ): PopopxHardwareMeshPacket {
    if (payload.isEmpty()) meshFail(PopopxHardwareMeshErrors.ARG, "pairing ack payload")
    return PopopxHardwareMeshPacket(
      type = PopopxHardwareMeshType.PAIRING_ACK.wireValue,
      ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
      timestamp = timestampSeconds,
      senderId = senderId.copyOf(),
      recipientId = recipientId?.copyOf(),
      payload = payload.copyOf(),
    )
  }

  /** [kind] 1 = MESSAGE, 2 = PROVISION; remaining bytes are the 61-byte pair channel blob. */
  fun channelPayload(kind: Int, blob: ByteArray): ByteArray {
    if (kind != 1 && kind != 2) meshFail(PopopxHardwareMeshErrors.ARG, "pair channel kind")
    val out = ByteArray(1 + blob.size)
    out[0] = kind.toByte()
    blob.copyInto(out, 1)
    return out
  }

  data class ChannelEnvelope(val kind: Int, val blob: ByteArray)

  fun parseChannelPayload(payload: ByteArray): ChannelEnvelope? {
    if (payload.isEmpty()) return null
    val kind = payload[0].toInt() and 0xff
    if (kind != 1 && kind != 2) return null
    if (payload.size <= 1) return null
    return ChannelEnvelope(kind, payload.copyOfRange(1, payload.size))
  }
}

object PopopxHardwareBleFraming {
  fun effectiveWriteFrameLimit(negotiatedMtu: Int): Int {
    val usable = if (negotiatedMtu > 3) negotiatedMtu - 3 else PopopxHardwareMeshLimits.BLE_DEFAULT_USABLE_FRAME
    return usable.coerceIn(PopopxHardwareMeshLimits.BLE_DEFAULT_USABLE_FRAME, PopopxHardwareMeshLimits.BLE_MAX_FRAME)
  }

  /**
   * One GATT write must carry one complete raw mesh frame (firmware treats write payload as opaque
   * frame and notifications are limited to MTU-3). Packets larger than the negotiated frame budget
   * are wrapped in FRAGMENT packets whose encoded frames also fit the same budget.
   */
  fun framesForWrite(
    packet: PopopxHardwareMeshPacket,
    negotiatedMtu: Int,
  ): List<ByteArray>? {
    val limit = effectiveWriteFrameLimit(negotiatedMtu)
    if (limit <= 0) return null
    val direct = packet.encode(padded = false)
    if (direct.size <= limit) return listOf(direct)
    if (packet.payload.isEmpty()) return null
    // Total fragment frame = 14 header + 8 sender + optional 8 recipient + optional 64 sig + payloadLen.
    val fragmentBudget = limit - PopopxHardwareMeshLimits.HEADER_BYTES -
      PopopxHardwareMeshLimits.SENDER_BYTES -
      (if (packet.recipientId != null) PopopxHardwareMeshLimits.RECIPIENT_BYTES else 0) -
      (if (packet.signature != null) PopopxHardwareMeshLimits.SIGNATURE_BYTES else 0)
    if (fragmentBudget <= PopopxHardwareMeshLimits.FRAGMENT_HEADER_BYTES) return null
    val fragments = PopopxHardwareMeshFragmenter.fragment(packet, fragmentBudget) ?: return null
    val out = ArrayList<ByteArray>(fragments.size)
    for (fragment in fragments) {
      val encoded = fragment.encode(padded = false)
      if (encoded.size > limit) return null
      out.add(encoded)
    }
    return out
  }
}
