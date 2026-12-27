package chat.popopx.meshtastic

import java.io.ByteArrayOutputStream

data class MeshtasticData(
  val portnum: Int = 0,
  val payload: ByteArray = ByteArray(0),
  val wantResponse: Boolean = false,
  val dest: Long = 0L,
  val source: Long = 0L,
  val requestId: Long = 0L,
  val replyId: Long = 0L,
) {
  override fun equals(other: Any?): Boolean =
    other is MeshtasticData && portnum == other.portnum && payload.contentEquals(other.payload) &&
      wantResponse == other.wantResponse && dest == other.dest && source == other.source &&
      requestId == other.requestId && replyId == other.replyId

  override fun hashCode(): Int {
    var result = portnum
    result = 31 * result + payload.contentHashCode()
    result = 31 * result + wantResponse.hashCode()
    result = 31 * result + dest.hashCode()
    result = 31 * result + source.hashCode()
    result = 31 * result + requestId.hashCode()
    result = 31 * result + replyId.hashCode()
    return result
  }
}

data class MeshtasticMeshPacket(
  val from: Long = 0L,
  val to: Long = 0L,
  val channel: Int = 0,
  val decoded: MeshtasticData? = null,
  val encrypted: ByteArray? = null,
  val id: Long = 0L,
  val rxTime: Long? = null,
  val rxSnr: Float? = null,
  val hopLimit: Int? = null,
  val wantAck: Boolean = false,
  val priority: Int? = null,
  val publicKey: ByteArray? = null,
  val pkiEncrypted: Boolean = false,
) {
  override fun equals(other: Any?): Boolean =
    other is MeshtasticMeshPacket && from == other.from && to == other.to && channel == other.channel &&
      decoded == other.decoded && encrypted.contentEqualsNullable(other.encrypted) && id == other.id &&
      rxTime == other.rxTime && rxSnr == other.rxSnr && hopLimit == other.hopLimit &&
      wantAck == other.wantAck && priority == other.priority &&
      publicKey.contentEqualsNullable(other.publicKey) && pkiEncrypted == other.pkiEncrypted

  override fun hashCode(): Int {
    var result = from.hashCode()
    result = 31 * result + to.hashCode()
    result = 31 * result + channel
    result = 31 * result + (decoded?.hashCode() ?: 0)
    result = 31 * result + (encrypted?.contentHashCode() ?: 0)
    result = 31 * result + id.hashCode()
    result = 31 * result + (rxTime?.hashCode() ?: 0)
    result = 31 * result + (rxSnr?.hashCode() ?: 0)
    result = 31 * result + (hopLimit ?: 0)
    result = 31 * result + wantAck.hashCode()
    result = 31 * result + (priority ?: 0)
    result = 31 * result + (publicKey?.contentHashCode() ?: 0)
    result = 31 * result + pkiEncrypted.hashCode()
    return result
  }
}

data class MeshtasticUser(
  val id: String = "",
  val longName: String = "",
  val shortName: String = "",
  val hwModel: Int? = null,
  val isLicensed: Boolean = false,
  val role: Int? = null,
  val publicKey: ByteArray? = null,
) {
  override fun equals(other: Any?): Boolean =
    other is MeshtasticUser && id == other.id && longName == other.longName && shortName == other.shortName &&
      hwModel == other.hwModel && isLicensed == other.isLicensed && role == other.role &&
      publicKey.contentEqualsNullable(other.publicKey)

  override fun hashCode(): Int {
    var result = id.hashCode()
    result = 31 * result + longName.hashCode()
    result = 31 * result + shortName.hashCode()
    result = 31 * result + (hwModel ?: 0)
    result = 31 * result + isLicensed.hashCode()
    result = 31 * result + (role ?: 0)
    result = 31 * result + (publicKey?.contentHashCode() ?: 0)
    return result
  }
}

data class MeshtasticDeviceMetrics(
  val batteryLevel: Int? = null,
  val voltage: Float? = null,
  val channelUtilization: Float? = null,
  val airUtilTx: Float? = null,
  val uptimeSeconds: Long? = null,
)

data class MeshtasticNodeInfo(
  val num: Long = 0L,
  val user: MeshtasticUser? = null,
  val snr: Float? = null,
  val lastHeard: Long? = null,
  val deviceMetrics: MeshtasticDeviceMetrics? = null,
)

data class MeshtasticTelemetry(
  val time: Long? = null,
  val deviceMetrics: MeshtasticDeviceMetrics? = null,
)

data class MeshtasticRouting(val errorReason: Int = 0)
data class MeshtasticMyNodeInfo(val myNodeNum: Long = 0L)
data class MeshtasticDeviceConfig(
  val type: String = "",
  val raw: ByteArray = ByteArray(0),
  val deviceRole: Int? = null,
  val loraRegion: Int? = null,
  val loraHopLimit: Int? = null,
) {
  override fun equals(other: Any?): Boolean =
    other is MeshtasticDeviceConfig && type == other.type && raw.contentEquals(other.raw) &&
      deviceRole == other.deviceRole && loraRegion == other.loraRegion && loraHopLimit == other.loraHopLimit

  override fun hashCode(): Int {
    var result = type.hashCode()
    result = 31 * result + raw.contentHashCode()
    result = 31 * result + (deviceRole ?: 0)
    result = 31 * result + (loraRegion ?: 0)
    result = 31 * result + (loraHopLimit ?: 0)
    return result
  }
}

data class MeshtasticDeviceMetadata(
  val firmwareVersion: String = "",
  val deviceStateVersion: Long? = null,
  val hwModel: Int? = null,
)

data class MeshtasticFromRadio(
  val id: Long? = null,
  val packet: MeshtasticMeshPacket? = null,
  val myInfo: MeshtasticMyNodeInfo? = null,
  val nodeInfo: MeshtasticNodeInfo? = null,
  val config: MeshtasticDeviceConfig? = null,
  val logRecord: ByteArray? = null,
  val configCompleteId: Long? = null,
  val rebooted: Boolean = false,
  val moduleConfig: ByteArray? = null,
  val channel: ByteArray? = null,
  val queueStatus: Int? = null,
  val metadata: MeshtasticDeviceMetadata? = null,
)

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
  this == null && other == null -> true
  this == null || other == null -> false
  else -> contentEquals(other)
}

internal class ProtoWriter {
  private val out = ByteArrayOutputStream()

  fun toByteArray(): ByteArray = out.toByteArray()

  private fun writeRawVarint(value: Long) {
    var v = value
    while (true) {
      if ((v and 0x7FL.inv()) == 0L) {
        out.write(v.toInt())
        return
      }
      out.write(((v and 0x7FL) or 0x80L).toInt())
      v = v ushr 7
    }
  }

  private fun writeTag(field: Int, wireType: Int) {
    writeRawVarint(((field shl 3) or wireType).toLong())
  }

  fun varint(field: Int, value: Long): ProtoWriter {
    writeTag(field, 0)
    writeRawVarint(value)
    return this
  }

  fun bool(field: Int, value: Boolean): ProtoWriter = varint(field, if (value) 1L else 0L)

  fun fixed32(field: Int, value: Long): ProtoWriter {
    writeTag(field, 5)
    val v = value.toInt()
    out.write(v and 0xFF)
    out.write((v ushr 8) and 0xFF)
    out.write((v ushr 16) and 0xFF)
    out.write((v ushr 24) and 0xFF)
    return this
  }

  fun float(field: Int, value: Float): ProtoWriter = fixed32(field, value.toRawBits().toLong())

  fun bytes(field: Int, value: ByteArray): ProtoWriter {
    writeTag(field, 2)
    writeRawVarint(value.size.toLong())
    out.write(value)
    return this
  }

  fun string(field: Int, value: String): ProtoWriter = bytes(field, value.encodeToByteArray())
}

private class ProtoReader(private val data: ByteArray) {
  var pos: Int = 0
    private set

  val hasMore: Boolean get() = pos < data.size

  fun readVarint(): Long {
    var result = 0L
    var shift = 0
    while (shift < 70) {
      if (pos >= data.size) throw IllegalArgumentException("truncated varint")
      val b = data[pos++].toInt() and 0xFF
      result = result or ((b and 0x7F).toLong() shl shift)
      if ((b and 0x80) == 0) return result
      shift += 7
    }
    throw IllegalArgumentException("varint too long")
  }

  fun readTag(): Int {
    if (pos >= data.size) return -1
    val tag = readVarint()
    if (tag > Int.MAX_VALUE) throw IllegalArgumentException("tag overflow")
    return tag.toInt()
  }

  fun readFixed32(): Long {
    if (pos + 4 > data.size) throw IllegalArgumentException("truncated fixed32")
    val b0 = data[pos++].toLong() and 0xFF
    val b1 = data[pos++].toLong() and 0xFF
    val b2 = data[pos++].toLong() and 0xFF
    val b3 = data[pos++].toLong() and 0xFF
    return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
  }

  fun readFloat(): Float = Float.fromBits(readFixed32().toInt())

  fun readLengthDelimited(): ByteArray {
    val len = readVarint()
    if (len < 0L || len > (data.size - pos).toLong()) throw IllegalArgumentException("bad length")
    val length = len.toInt()
    val result = data.copyOfRange(pos, pos + length)
    pos += length
    return result
  }

  fun skip(wireType: Int) {
    when (wireType) {
      0 -> readVarint()
      1 -> {
        if (pos + 8 > data.size) throw IllegalArgumentException("truncated fixed64")
        pos += 8
      }
      2 -> readLengthDelimited()
      5 -> readFixed32()
      else -> throw IllegalArgumentException("unsupported wire type $wireType")
    }
  }
}

object MeshtasticWireCodec {
  private fun wireType(tag: Int): Int = tag and 0x7
  private fun fieldNumber(tag: Int): Int = tag ushr 3

  fun encodeData(data: MeshtasticData): ByteArray {
    val w = ProtoWriter()
    if (data.portnum != 0) w.varint(1, data.portnum.toLong())
    if (data.payload.isNotEmpty()) w.bytes(2, data.payload)
    if (data.wantResponse) w.bool(3, true)
    if (data.dest != 0L) w.fixed32(4, data.dest)
    if (data.source != 0L) w.fixed32(5, data.source)
    if (data.requestId != 0L) w.fixed32(6, data.requestId)
    if (data.replyId != 0L) w.fixed32(7, data.replyId)
    return w.toByteArray()
  }

  fun decodeData(bytes: ByteArray): MeshtasticData {
    var portnum = 0
    var payload = ByteArray(0)
    var wantResponse = false
    var dest = 0L
    var source = 0L
    var requestId = 0L
    var replyId = 0L
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> portnum = r.readVarint().toInt()
        2 -> payload = r.readLengthDelimited()
        3 -> wantResponse = r.readVarint() != 0L
        4 -> dest = r.readFixed32() and 0xFFFFFFFFL
        5 -> source = r.readFixed32() and 0xFFFFFFFFL
        6 -> requestId = r.readFixed32() and 0xFFFFFFFFL
        7 -> replyId = r.readFixed32() and 0xFFFFFFFFL
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticData(portnum, payload, wantResponse, dest, source, requestId, replyId)
  }

  fun encodeMeshPacket(packet: MeshtasticMeshPacket): ByteArray {
    val w = ProtoWriter()
    if (packet.from != 0L) w.fixed32(1, packet.from)
    if (packet.to != 0L) w.fixed32(2, packet.to)
    if (packet.channel != 0) w.varint(3, packet.channel.toLong())
    packet.decoded?.let { w.bytes(4, encodeData(it)) }
    packet.encrypted?.let { w.bytes(5, it) }
    if (packet.id != 0L) w.fixed32(6, packet.id)
    packet.rxTime?.let { w.fixed32(7, it) }
    packet.rxSnr?.let { w.float(8, it) }
    packet.hopLimit?.let { w.varint(9, it.toLong()) }
    if (packet.wantAck) w.bool(10, true)
    packet.priority?.let { w.varint(11, it.toLong()) }
    packet.publicKey?.let { w.bytes(16, it) }
    if (packet.pkiEncrypted) w.bool(17, true)
    return w.toByteArray()
  }

  fun decodeMeshPacket(bytes: ByteArray): MeshtasticMeshPacket {
    var from = 0L
    var to = 0L
    var channel = 0
    var decoded: MeshtasticData? = null
    var encrypted: ByteArray? = null
    var id = 0L
    var rxTime: Long? = null
    var rxSnr: Float? = null
    var hopLimit: Int? = null
    var wantAck = false
    var priority: Int? = null
    var publicKey: ByteArray? = null
    var pkiEncrypted = false
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> from = r.readFixed32() and 0xFFFFFFFFL
        2 -> to = r.readFixed32() and 0xFFFFFFFFL
        3 -> channel = r.readVarint().toInt()
        4 -> decoded = decodeData(r.readLengthDelimited())
        5 -> encrypted = r.readLengthDelimited()
        6 -> id = r.readFixed32() and 0xFFFFFFFFL
        7 -> rxTime = r.readFixed32() and 0xFFFFFFFFL
        8 -> rxSnr = r.readFloat()
        9 -> hopLimit = r.readVarint().toInt()
        10 -> wantAck = r.readVarint() != 0L
        11 -> priority = r.readVarint().toInt()
        16 -> publicKey = r.readLengthDelimited()
        17 -> pkiEncrypted = r.readVarint() != 0L
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticMeshPacket(from, to, channel, decoded, encrypted, id, rxTime, rxSnr, hopLimit, wantAck, priority, publicKey, pkiEncrypted)
  }

  fun encodeUser(user: MeshtasticUser): ByteArray {
    val w = ProtoWriter()
    if (user.id.isNotEmpty()) w.string(1, user.id)
    if (user.longName.isNotEmpty()) w.string(2, user.longName)
    if (user.shortName.isNotEmpty()) w.string(3, user.shortName)
    user.hwModel?.let { w.varint(5, it.toLong()) }
    if (user.isLicensed) w.bool(6, true)
    user.role?.let { w.varint(7, it.toLong()) }
    user.publicKey?.let { w.bytes(8, it) }
    return w.toByteArray()
  }

  fun decodeUser(bytes: ByteArray): MeshtasticUser {
    var id = ""
    var longName = ""
    var shortName = ""
    var hwModel: Int? = null
    var isLicensed = false
    var role: Int? = null
    var publicKey: ByteArray? = null
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> id = r.readLengthDelimited().decodeToString()
        2 -> longName = r.readLengthDelimited().decodeToString()
        3 -> shortName = r.readLengthDelimited().decodeToString()
        5 -> hwModel = r.readVarint().toInt()
        6 -> isLicensed = r.readVarint() != 0L
        7 -> role = r.readVarint().toInt()
        8 -> publicKey = r.readLengthDelimited()
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticUser(id, longName, shortName, hwModel, isLicensed, role, publicKey)
  }

  fun encodeDeviceMetrics(metrics: MeshtasticDeviceMetrics): ByteArray {
    val w = ProtoWriter()
    metrics.batteryLevel?.let { w.varint(1, it.toLong()) }
    metrics.voltage?.let { w.float(2, it) }
    metrics.channelUtilization?.let { w.float(3, it) }
    metrics.airUtilTx?.let { w.float(4, it) }
    metrics.uptimeSeconds?.let { w.varint(5, it) }
    return w.toByteArray()
  }

  fun decodeDeviceMetrics(bytes: ByteArray): MeshtasticDeviceMetrics {
    var battery: Int? = null
    var voltage: Float? = null
    var channelUtil: Float? = null
    var airUtil: Float? = null
    var uptime: Long? = null
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> battery = r.readVarint().toInt()
        2 -> voltage = r.readFloat()
        3 -> channelUtil = r.readFloat()
        4 -> airUtil = r.readFloat()
        5 -> uptime = r.readVarint() and 0xFFFFFFFFL
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticDeviceMetrics(battery, voltage, channelUtil, airUtil, uptime)
  }

  fun encodeNodeInfo(info: MeshtasticNodeInfo): ByteArray {
    val w = ProtoWriter()
    if (info.num != 0L) w.varint(1, info.num)
    info.user?.let { w.bytes(2, encodeUser(it)) }
    info.snr?.let { w.float(4, it) }
    info.lastHeard?.let { w.fixed32(5, it) }
    info.deviceMetrics?.let { w.bytes(6, encodeDeviceMetrics(it)) }
    return w.toByteArray()
  }

  fun decodeNodeInfo(bytes: ByteArray): MeshtasticNodeInfo {
    var num = 0L
    var user: MeshtasticUser? = null
    var snr: Float? = null
    var lastHeard: Long? = null
    var metrics: MeshtasticDeviceMetrics? = null
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> num = r.readVarint() and 0xFFFFFFFFL
        2 -> user = decodeUser(r.readLengthDelimited())
        4 -> snr = r.readFloat()
        5 -> lastHeard = r.readFixed32() and 0xFFFFFFFFL
        6 -> metrics = decodeDeviceMetrics(r.readLengthDelimited())
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticNodeInfo(num, user, snr, lastHeard, metrics)
  }

  fun encodeTelemetry(telemetry: MeshtasticTelemetry): ByteArray {
    val w = ProtoWriter()
    telemetry.time?.let { w.fixed32(1, it) }
    telemetry.deviceMetrics?.let { w.bytes(2, encodeDeviceMetrics(it)) }
    return w.toByteArray()
  }

  fun decodeTelemetry(bytes: ByteArray): MeshtasticTelemetry {
    var time: Long? = null
    var metrics: MeshtasticDeviceMetrics? = null
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> time = r.readFixed32() and 0xFFFFFFFFL
        2 -> metrics = decodeDeviceMetrics(r.readLengthDelimited())
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticTelemetry(time, metrics)
  }

  fun encodeRouting(routing: MeshtasticRouting): ByteArray {
    val w = ProtoWriter()
    if (routing.errorReason != 0) w.varint(3, routing.errorReason.toLong())
    return w.toByteArray()
  }

  fun decodeRouting(bytes: ByteArray): MeshtasticRouting {
    var reason = 0
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        3 -> reason = r.readVarint().toInt()
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticRouting(reason)
  }

  fun encodeToRadioPacket(packet: MeshtasticMeshPacket): ByteArray =
    ProtoWriter().bytes(1, encodeMeshPacket(packet)).toByteArray()

  fun encodeToRadioWantConfig(configId: Long): ByteArray =
    ProtoWriter().varint(3, configId and 0xFFFFFFFFL).toByteArray()

  fun encodeToRadioDisconnect(): ByteArray = ProtoWriter().bool(4, true).toByteArray()

  fun decodeFromRadio(bytes: ByteArray): MeshtasticFromRadio? {
    if (bytes.isEmpty()) return null
    var result = MeshtasticFromRadio()
    try {
      val r = ProtoReader(bytes)
      while (r.hasMore) {
        val tag = r.readTag()
        if (tag == -1) break
        result = when (fieldNumber(tag)) {
          1 -> result.copy(id = r.readVarint() and 0xFFFFFFFFL)
          2 -> result.copy(packet = decodeMeshPacket(r.readLengthDelimited()))
          3 -> result.copy(myInfo = decodeMyNodeInfo(r.readLengthDelimited()))
          4 -> result.copy(nodeInfo = decodeNodeInfo(r.readLengthDelimited()))
          5 -> result.copy(config = decodeConfig(r.readLengthDelimited()))
          6 -> result.copy(logRecord = r.readLengthDelimited())
          7 -> result.copy(configCompleteId = r.readVarint() and 0xFFFFFFFFL)
          8 -> result.copy(rebooted = r.readVarint() != 0L)
          9 -> result.copy(moduleConfig = r.readLengthDelimited())
          10 -> result.copy(channel = r.readLengthDelimited())
          11 -> result.copy(queueStatus = r.readVarint().toInt())
          13 -> result.copy(metadata = decodeMetadata(r.readLengthDelimited()))
          else -> {
            r.skip(wireType(tag))
            result
          }
        }
      }
    } catch (_: Exception) {
      return null
    }
    return result
  }

  private fun decodeMyNodeInfo(bytes: ByteArray): MeshtasticMyNodeInfo {
    var num = 0L
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> num = r.readVarint() and 0xFFFFFFFFL
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticMyNodeInfo(num)
  }

  private fun decodeConfig(bytes: ByteArray): MeshtasticDeviceConfig {
    var type = "unknown"
    var raw = ByteArray(0)
    var deviceRole: Int? = null
    var loraRegion: Int? = null
    var loraHopLimit: Int? = null
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      val field = fieldNumber(tag)
      val value = r.readLengthDelimited()
      when (field) {
        1 -> {
          type = "device"
          raw = value
          val sub = ProtoReader(value)
          while (sub.hasMore) {
            val subTag = sub.readTag()
            if (subTag == -1) break
            when (fieldNumber(subTag)) {
              1 -> deviceRole = sub.readVarint().toInt()
              else -> sub.skip(wireType(subTag))
            }
          }
        }
        6 -> {
          type = "lora"
          raw = value
          val sub = ProtoReader(value)
          while (sub.hasMore) {
            val subTag = sub.readTag()
            if (subTag == -1) break
            when (fieldNumber(subTag)) {
              7 -> loraRegion = sub.readVarint().toInt()
              8 -> loraHopLimit = sub.readVarint().toInt()
              else -> sub.skip(wireType(subTag))
            }
          }
        }
        else -> {
          if (type == "unknown") {
            type = "field$field"
            raw = value
          }
        }
      }
    }
    return MeshtasticDeviceConfig(type, raw, deviceRole, loraRegion, loraHopLimit)
  }

  private fun decodeMetadata(bytes: ByteArray): MeshtasticDeviceMetadata {
    var firmware = ""
    var stateVersion: Long? = null
    var hwModel: Int? = null
    val r = ProtoReader(bytes)
    while (r.hasMore) {
      val tag = r.readTag()
      if (tag == -1) break
      when (fieldNumber(tag)) {
        1 -> firmware = r.readLengthDelimited().decodeToString()
        2 -> stateVersion = r.readVarint() and 0xFFFFFFFFL
        9 -> hwModel = r.readVarint().toInt()
        else -> r.skip(wireType(tag))
      }
    }
    return MeshtasticDeviceMetadata(firmware, stateVersion, hwModel)
  }
}
