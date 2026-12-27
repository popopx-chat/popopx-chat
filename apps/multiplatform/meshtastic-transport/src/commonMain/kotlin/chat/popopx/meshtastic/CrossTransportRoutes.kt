package chat.popopx.meshtastic

import java.io.File
import java.util.concurrent.locks.ReentrantLock

interface CrossTransportRouteStorage {
  fun read(name: String): ByteArray?
  fun write(name: String, data: ByteArray): Boolean
}

class InMemoryCrossTransportRouteStorage : CrossTransportRouteStorage {
  private val lock = ReentrantLock()
  private val values = LinkedHashMap<String, ByteArray>()

  override fun read(name: String): ByteArray? {
    lock.lock()
    try {
      return values[name]?.copyOf()
    } finally {
      lock.unlock()
    }
  }

  override fun write(name: String, data: ByteArray): Boolean {
    lock.lock()
    try {
      values[name] = data.copyOf()
      return true
    } finally {
      lock.unlock()
    }
  }

  fun snapshot(): Map<String, ByteArray> {
    lock.lock()
    try {
      return values.mapValues { it.value.copyOf() }
    } finally {
      lock.unlock()
    }
  }
}

class FileCrossTransportRouteStorage(private val directory: File) : CrossTransportRouteStorage {
  override fun read(name: String): ByteArray? {
    return try {
      val file = File(directory, safeName(name))
      if (!file.isFile) null else file.readBytes()
    } catch (_: Exception) {
      null
    }
  }

  override fun write(name: String, data: ByteArray): Boolean {
    return try {
      if (!directory.isDirectory && !directory.mkdirs()) return false
      val target = File(directory, safeName(name))
      val temp = File(directory, safeName(name) + ".tmp")
      temp.writeBytes(data)
      if (target.exists() && !target.delete()) {
        temp.delete()
        return false
      }
      if (!temp.renameTo(target)) {
        temp.delete()
        return false
      }
      true
    } catch (_: Exception) {
      false
    }
  }

  private fun safeName(name: String): String =
    name.replace(Regex("[^A-Za-z0-9._-]"), "_")
}

data class BleBridgeRouteEntry(
  val aEphemeralTagHex: String,
  val cabinBleIdentity: String,
  val lastMsgUuidHex: String,
  val refreshedAtMs: Long,
)

class BleBridgeRouteTable(
  private val storage: CrossTransportRouteStorage? = null,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val ttlMs: Long = CrossTransportLimits.ROUTE_TTL_MS,
) {
  private val lock = ReentrantLock()
  private val entries = LinkedHashMap<String, BleBridgeRouteEntry>()
  private val msgUuidIndex = LinkedHashMap<String, String>()

  init {
    reload(nowMillis())
  }

  fun record(
    aEphemeralTag: ByteArray,
    cabinBleIdentity: String,
    msgUuidHex: String,
    nowMs: Long = nowMillis(),
  ): Boolean = locked {
    if (aEphemeralTag.isEmpty() || cabinBleIdentity.isBlank()) return@locked false
    prune(nowMs)
    val tagHex = MeshtasticBytes.bytesToHex(aEphemeralTag)
    val normalizedUuid = msgUuidHex.trim().lowercase()
    entries[tagHex] = BleBridgeRouteEntry(tagHex, cabinBleIdentity.trim(), normalizedUuid, nowMs)
    if (normalizedUuid.isNotEmpty()) msgUuidIndex[normalizedUuid] = tagHex
    persist()
    true
  }

  fun lookupByTag(tagHex: String, nowMs: Long = nowMillis()): String? = locked {
    prune(nowMs)
    entries[normalizeHex(tagHex)]?.cabinBleIdentity
  }

  fun lookupByMsgUuid(msgUuidHex: String, nowMs: Long = nowMillis()): String? = locked {
    prune(nowMs)
    val tag = msgUuidIndex[msgUuidHex.trim().lowercase()] ?: return@locked null
    entries[tag]?.cabinBleIdentity
  }

  fun lookup(
    aEphemeralTag: ByteArray,
    msgUuidHex: String,
    nowMs: Long = nowMillis(),
  ): String? {
    val tagHex = MeshtasticBytes.bytesToHex(aEphemeralTag)
    return lookupByTag(tagHex, nowMs) ?: lookupByMsgUuid(msgUuidHex, nowMs)
  }

  fun entry(aEphemeralTagHex: String, nowMs: Long = nowMillis()): BleBridgeRouteEntry? = locked {
    prune(nowMs)
    entries[normalizeHex(aEphemeralTagHex)]
  }

  fun snapshot(nowMs: Long = nowMillis()): Map<String, BleBridgeRouteEntry> = locked {
    prune(nowMs)
    entries.toMap()
  }

  fun size(nowMs: Long = nowMillis()): Int = locked {
    prune(nowMs)
    entries.size
  }

  fun reload(nowMs: Long = nowMillis()) = locked {
    entries.clear()
    msgUuidIndex.clear()
    val raw = storage?.read(STORAGE_NAME) ?: return@locked
    decodeLines(raw).forEach { parts ->
      if (parts.size < 4) return@forEach
      val tagHex = normalizeHex(parts[0])
      if (tagHex.length != 16) return@forEach
      val identity = decodeText(parts[1]) ?: return@forEach
      val uuidHex = parts[2].trim().lowercase()
      val refreshedAt = parts[3].trim().toLongOrNull() ?: return@forEach
      entries[tagHex] = BleBridgeRouteEntry(tagHex, identity, uuidHex, refreshedAt)
      if (uuidHex.isNotEmpty()) msgUuidIndex[uuidHex] = tagHex
    }
    if (prune(nowMs)) persist()
  }

  fun clear() = locked {
    entries.clear()
    msgUuidIndex.clear()
    storage?.write(STORAGE_NAME, ByteArray(0))
  }

  private fun prune(nowMs: Long): Boolean {
    var changed = false
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next().value
      if (nowMs - entry.refreshedAtMs >= ttlMs || nowMs < entry.refreshedAtMs) {
        iterator.remove()
        if (entry.lastMsgUuidHex.isNotEmpty()) msgUuidIndex.remove(entry.lastMsgUuidHex)
        changed = true
      }
    }
    val indexIterator = msgUuidIndex.entries.iterator()
    while (indexIterator.hasNext()) {
      if (!entries.containsKey(indexIterator.next().value)) indexIterator.remove()
    }
    return changed
  }

  private fun persist() {
    val store = storage ?: return
    val lines = entries.values.map { entry ->
      "${entry.aEphemeralTagHex}\t${encodeText(entry.cabinBleIdentity)}\t${entry.lastMsgUuidHex}\t${entry.refreshedAtMs}"
    }
    val payload = buildString {
      append("V1\n")
      append("BleBridgeRouteTable\n")
      append(lines.size).append('\n')
      lines.forEach { append(it).append('\n') }
    }
    store.write(STORAGE_NAME, payload.encodeToByteArray())
  }

  companion object {
    const val STORAGE_NAME: String = "ble_bridge_routes_v1"

    private fun normalizeHex(value: String): String = value.trim().lowercase()
    private fun encodeText(value: String): String = MeshtasticBytes.bytesToHex(value.encodeToByteArray())

    private fun decodeText(value: String): String? {
      val bytes = MeshtasticBytes.hexToBytesOrNull(value) ?: return null
      return try {
        bytes.decodeToString(throwOnInvalidSequence = true)
      } catch (_: Exception) {
        null
      }
    }

    internal fun decodeLines(raw: ByteArray): List<List<String>> {
      if (raw.isEmpty()) return emptyList()
      val text = try {
        raw.decodeToString(throwOnInvalidSequence = true)
      } catch (_: Exception) {
        return emptyList()
      }
      val lines = text.split('\n').map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
      if (lines.size >= 3 && lines[0].startsWith("V1")) {
        val count = lines[2].toIntOrNull() ?: return emptyList()
        return lines.drop(3).take(count).map { it.split('\t') }
      }
      return lines.map { it.split('\t') }
    }
  }

  private fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}

data class SmpGatewayRouteEntry(
  val aEphemeralTagHex: String,
  val gatewayNodeId: Long,
  val returnRouteHashHex: String,
  val lastMsgUuidHex: String,
  val refreshedAtMs: Long,
)

class SmpGatewayRouteTable(
  private val storage: CrossTransportRouteStorage? = null,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val ttlMs: Long = CrossTransportLimits.ROUTE_TTL_MS,
) {
  private val lock = ReentrantLock()
  private val entries = LinkedHashMap<String, SmpGatewayRouteEntry>()

  init {
    reload(nowMillis())
  }

  fun record(
    aEphemeralTag: ByteArray,
    gatewayNodeId: Long,
    returnRouteHashHex: String,
    msgUuidHex: String,
    nowMs: Long = nowMillis(),
    replaceReturnRoute: Boolean = true,
  ): Boolean = locked {
    if (aEphemeralTag.isEmpty() || gatewayNodeId == 0L) return@locked false
    prune(nowMs)
    val tagHex = MeshtasticBytes.bytesToHex(aEphemeralTag)
    val normalizedRoute = returnRouteHashHex.trim().lowercase()
    val normalizedUuid = msgUuidHex.trim().lowercase()
    val previous = entries[tagHex]
    val route = if (!replaceReturnRoute && !previous?.returnRouteHashHex.isNullOrEmpty()) {
      previous?.returnRouteHashHex.orEmpty()
    } else {
      normalizedRoute.ifEmpty { previous?.returnRouteHashHex.orEmpty() }
    }
    entries[tagHex] = SmpGatewayRouteEntry(tagHex, gatewayNodeId, route, normalizedUuid, nowMs)
    persist()
    true
  }

  fun lookup(tagHex: String, nowMs: Long = nowMillis()): SmpGatewayRouteEntry? = locked {
    prune(nowMs)
    entries[normalizeHex(tagHex)]
  }

  fun lookupByTag(tagHex: String, nowMs: Long = nowMillis()): Long? = lookup(tagHex, nowMs)?.gatewayNodeId

  fun entryForRouteHash(routeHashHex: String, nowMs: Long = nowMillis()): SmpGatewayRouteEntry? = locked {
    prune(nowMs)
    val normalized = normalizeHex(routeHashHex)
    entries.values.firstOrNull { it.returnRouteHashHex == normalized }
  }

  fun snapshot(nowMs: Long = nowMillis()): Map<String, SmpGatewayRouteEntry> = locked {
    prune(nowMs)
    entries.toMap()
  }

  fun size(nowMs: Long = nowMillis()): Int = locked {
    prune(nowMs)
    entries.size
  }

  fun reload(nowMs: Long = nowMillis()) = locked {
    entries.clear()
    val raw = storage?.read(STORAGE_NAME) ?: return@locked
    BleBridgeRouteTable.decodeLines(raw).forEach { parts ->
      if (parts.size < 5) return@forEach
      val tagHex = normalizeHex(parts[0])
      if (tagHex.length != 16) return@forEach
      val nodeId = parts[1].trim().toLongOrNull() ?: return@forEach
      val routeHash = normalizeHex(parts[2])
      val uuidHex = parts[3].trim().lowercase()
      val refreshedAt = parts[4].trim().toLongOrNull() ?: return@forEach
      entries[tagHex] = SmpGatewayRouteEntry(tagHex, nodeId, routeHash, uuidHex, refreshedAt)
    }
    if (prune(nowMs)) persist()
  }

  fun clear() = locked {
    entries.clear()
    storage?.write(STORAGE_NAME, ByteArray(0))
  }

  private fun prune(nowMs: Long): Boolean {
    var changed = false
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next().value
      if (nowMs - entry.refreshedAtMs >= ttlMs || nowMs < entry.refreshedAtMs) {
        iterator.remove()
        changed = true
      }
    }
    return changed
  }

  private fun persist() {
    val store = storage ?: return
    val lines = entries.values.map { entry ->
      "${entry.aEphemeralTagHex}\t${entry.gatewayNodeId}\t${entry.returnRouteHashHex}\t${entry.lastMsgUuidHex}\t${entry.refreshedAtMs}"
    }
    val payload = buildString {
      append("V1\n")
      append("SmpGatewayRouteTable\n")
      append(lines.size).append('\n')
      lines.forEach { append(it).append('\n') }
    }
    store.write(STORAGE_NAME, payload.encodeToByteArray())
  }

  companion object {
    const val STORAGE_NAME: String = "smp_gateway_routes_v1"
    private fun normalizeHex(value: String): String = value.trim().lowercase()
  }

  private fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}
