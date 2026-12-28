package chat.popopx.common.hardware

import chat.popopx.common.cfgsec.PopopxBootstrapRoster
import chat.popopx.common.cfgsec.PopopxPresetNodes
import chat.popopx.common.cfgsec.PopopxPresetUris
import chat.popopx.common.cfgsec.PopopxServerConfigHostTransport
import chat.popopx.meshtastic.hardware.PopopxPairErrors
import chat.popopx.meshtastic.hardware.PopopxPairException
import chat.popopx.meshtastic.hardware.PopopxPairLimits
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairProvision
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import chat.popopx.meshtastic.hardware.PopopxPairSmpConfig
import chat.popopx.meshtastic.hardware.PopopxPairXftpConfig
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

enum class PopopxHardwareRelayKind(val wire: String) {
  SMP("smp"),
  XFTP("xftp"),
}

data class PopopxHardwareRelayEndpoint(
  val kind: PopopxHardwareRelayKind,
  val relayAddress: String,
  val host: String,
  val port: Int,
  val queueId: String,
) {
  val id: String get() = "${kind.wire}|$relayAddress|$queueId"
}

/**
 * Maps `smp://` / `xftp://` relay addresses and contact links onto the PPV1 provisioning payload.
 * Parity with iOS `PopopxHardwareProvisioning.swift`; all parsed values stay in memory and are
 * never logged.
 */
object PopopxHardwareProvisionMapping {
  const val DEFAULT_PORT: Int = 443
  private const val HOST_MAX_BYTES = PopopxPairLimits.SMP_HOST_MAX
  private const val RELAY_MAX_BYTES = PopopxPairLimits.RELAY_MAX
  private const val QUEUE_MAX_BYTES = PopopxPairLimits.QUEUE_MAX
  private const val FINGERPRINT_MAX_BYTES = PopopxPairLimits.RECIPIENT_FP_MAX

  /** Extracts the percent-decoded `smp=` or `xftp=` parameter from an address/contact link. */
  fun addressParameter(named: String, contactLink: String): String? {
    val link = contactLink.trim()
    val marker = "$named="
    val markerIndex = link.indexOf(marker)
    if (markerIndex < 0) return null
    val remainder = link.substring(markerIndex + marker.length)
    val end = remainder.indexOfFirst { it == '&' || it == '#' }
    val encoded = if (end >= 0) remainder.substring(0, end) else remainder
    val decoded = percentDecode(encoded)?.trim() ?: return null
    if (decoded.isEmpty()) return null
    return decoded
  }

  fun parseEndpoint(
    rawAddress: String,
    expectedKind: PopopxHardwareRelayKind? = null,
    defaultPort: Int = DEFAULT_PORT,
  ): PopopxHardwareRelayEndpoint? {
    val endpoint = parseBaseEndpoint(rawAddress, expectedKind, defaultPort) ?: return null
    if (endpoint.kind == PopopxHardwareRelayKind.SMP && endpoint.queueId.isEmpty()) return null
    return endpoint
  }

  fun parseBaseEndpoint(
    rawAddress: String,
    expectedKind: PopopxHardwareRelayKind? = null,
    defaultPort: Int = DEFAULT_PORT,
  ): PopopxHardwareRelayEndpoint? {
    val trimmed = rawAddress.trim()
    if (trimmed.isEmpty() || '\u0000' in trimmed || trimmed.encodeToByteArray().size > RELAY_MAX_BYTES) {
      return null
    }
    val kind: PopopxHardwareRelayKind
    val scheme: String
    when {
      trimmed.startsWith("smp://") -> {
        kind = PopopxHardwareRelayKind.SMP
        scheme = "smp://"
      }
      trimmed.startsWith("xftp://") -> {
        kind = PopopxHardwareRelayKind.XFTP
        scheme = "xftp://"
      }
      else -> return null
    }
    if (expectedKind != null && expectedKind != kind) return null
    val parsed = parseAuthorityAndPath(trimmed, scheme, defaultPort) ?: return null
    if (parsed.host.encodeToByteArray().size > HOST_MAX_BYTES) return null
    return PopopxHardwareRelayEndpoint(
      kind = kind,
      relayAddress = trimmed,
      host = parsed.host,
      port = parsed.port,
      queueId = parsed.queueId,
    )
  }

  fun fingerprint(queueId: String): String {
    val bytes = queueId.encodeToByteArray()
    if (bytes.isNotEmpty() && bytes.size <= FINGERPRINT_MAX_BYTES) return queueId
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return PopopxHardwareCodec.hex(digest.copyOfRange(0, 16))
  }

  fun smpConfig(endpoint: PopopxHardwareRelayEndpoint, recipientKey: ByteArray): PopopxPairSmpConfig {
    if (endpoint.kind != PopopxHardwareRelayKind.SMP || endpoint.queueId.isEmpty()) {
      failFormat()
    }
    val config = PopopxPairSmpConfig(
      host = endpoint.host,
      port = endpoint.port,
      relayAddress = endpoint.relayAddress,
      queueId = endpoint.queueId,
      recipientFp = fingerprint(endpoint.queueId),
      recipientKey = recipientKey,
    )
    if (!validKey(recipientKey) ||
      config.host.encodeToByteArray().let { it.isEmpty() || it.size > HOST_MAX_BYTES || 0.toByte() in it } ||
      config.relayAddress.encodeToByteArray().let { it.isEmpty() || it.size > RELAY_MAX_BYTES || 0.toByte() in it } ||
      config.queueId.encodeToByteArray().let { it.size > QUEUE_MAX_BYTES || 0.toByte() in it } ||
      config.recipientFp.encodeToByteArray().let { it.size > FINGERPRINT_MAX_BYTES || 0.toByte() in it } ||
      config.port !in 0..0xffff
    ) {
      failFormat()
    }
    return config
  }

  fun xftpConfig(endpoint: PopopxHardwareRelayEndpoint, recipientKey: ByteArray): PopopxPairXftpConfig {
    if (endpoint.kind != PopopxHardwareRelayKind.XFTP) failFormat()
    val config = PopopxPairXftpConfig(
      relayAddress = endpoint.relayAddress,
      queueId = endpoint.queueId,
      recipientKey = recipientKey,
    )
    if (!validKey(recipientKey) ||
      config.relayAddress.encodeToByteArray().let { it.isEmpty() || it.size > RELAY_MAX_BYTES || 0.toByte() in it } ||
      config.queueId.encodeToByteArray().let { it.size > QUEUE_MAX_BYTES || 0.toByte() in it }
    ) {
      failFormat()
    }
    return config
  }

  fun smpConfig(fromContactLink: String, recipientKey: ByteArray): PopopxPairSmpConfig? {
    val address = addressParameter("smp", fromContactLink) ?: return null
    val endpoint = parseEndpoint(address, PopopxHardwareRelayKind.SMP) ?: return null
    if (endpoint.queueId.isEmpty()) return null
    return smpConfig(endpoint, recipientKey)
  }

  fun xftpConfig(fromContactLink: String, recipientKey: ByteArray): PopopxPairXftpConfig? {
    val address = addressParameter("xftp", fromContactLink) ?: return null
    val endpoint = parseEndpoint(address, PopopxHardwareRelayKind.XFTP) ?: return null
    return xftpConfig(endpoint, recipientKey)
  }

  fun provision(fromContactLink: String, recipientKey: ByteArray): PopopxPairProvision? {
    val smp = smpConfig(fromContactLink, recipientKey)
    val xftp = xftpConfig(fromContactLink, recipientKey)
    if (smp == null && xftp == null) return null
    return PopopxPairProvision(smp = smp, xftp = xftp)
  }

  fun buildProvision(smp: PopopxPairSmpConfig?, xftp: PopopxPairXftpConfig?): PopopxPairProvision {
    val provision = PopopxPairProvision(smp = smp, xftp = xftp)
    PopopxPairProtocol.provisionEncode(provision)
    return provision
  }

  private fun validKey(key: ByteArray): Boolean =
    key.size == PopopxHardwareCodec.KEY_BYTES && !PopopxHardwareCodec.isZero(key)

  private fun failFormat(): Nothing =
    throw PopopxPairException(PopopxPairErrors.FORMAT, "invalid hardware relay config")

  private data class ParsedAuthority(val host: String, val port: Int, val queueId: String)

  private fun parseAuthorityAndPath(raw: String, scheme: String, defaultPort: Int): ParsedAuthority? {
    val afterScheme = raw.substring(scheme.length)
    val endOfAuthority = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
      .let { if (it < 0) afterScheme.length else it }
    val authority = afterScheme.substring(0, endOfAuthority)
    if (authority.isEmpty()) return null
    val at = authority.lastIndexOf('@')
    val hostPort = if (at >= 0) authority.substring(at + 1) else authority
    if (hostPort.isEmpty()) return null
    val host: String
    val port: Int
    if (hostPort.startsWith("[")) {
      val close = hostPort.indexOf(']')
      if (close < 0) return null
      val inside = hostPort.substring(1, close)
      if (inside.isEmpty()) return null
      host = inside
      val rest = hostPort.substring(close + 1)
      if (rest.isEmpty()) {
        port = defaultPort
      } else {
        if (!rest.startsWith(":")) return null
        val parsed = parsePort(rest.substring(1)) ?: return null
        if (parsed <= 0) return null
        port = parsed
      }
    } else {
      val parts = hostPort.split(':')
      if (parts.size != 1 && parts.size != 2) return null
      host = parts[0]
      if (parts.size == 2) {
        val parsed = parsePort(parts[1]) ?: return null
        if (parsed <= 0) return null
        port = parsed
      } else {
        port = defaultPort
      }
    }
    if (host.isEmpty() || host.any { it.isWhitespace() }) return null
    val withoutFragment = raw.substringBefore('#')
    val withoutQuery = withoutFragment.substringBefore('?')
    var queueId = ""
    val schemeIndex = withoutQuery.indexOf(scheme)
    if (schemeIndex >= 0) {
      val afterSchemePath = withoutQuery.substring(schemeIndex + scheme.length)
      val slash = afterSchemePath.indexOf('/')
      if (slash >= 0) {
        val path = afterSchemePath.substring(slash + 1)
        val last = path.split('/').lastOrNull { it.isNotEmpty() }
        if (last != null) {
          queueId = percentDecode(last)?.trim() ?: ""
        }
      }
    }
    if (queueId.encodeToByteArray().size > QUEUE_MAX_BYTES || '\u0000' in queueId) return null
    return ParsedAuthority(host, port, queueId)
  }

  private fun parsePort(text: String): Int? {
    if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
    val value = text.toIntOrNull() ?: return null
    if (value !in 0..65535) return null
    return value
  }

  private fun percentDecode(input: String): String? {
    if ('%' !in input) return input
    val out = ByteArrayOutputStream(input.length)
    var index = 0
    while (index < input.length) {
      val pct = input.indexOf('%', index)
      if (pct != index) {
        val end = if (pct < 0) input.length else pct
        out.write(input.substring(index, end).encodeToByteArray())
        index = end
        if (pct < 0) break
        continue
      }
      if (index + 2 >= input.length) return null
      val hi = percentHex(input[index + 1])
      val lo = percentHex(input[index + 2])
      if (hi < 0 || lo < 0) return null
      out.write((hi shl 4) or lo)
      index += 3
    }
    val bytes = out.toByteArray()
    return try {
      Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
    } catch (_: Exception) {
      null
    }
  }

  private fun percentHex(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
  }
}

data class PopopxHardwareActiveRelayConfig(
  val smpServers: List<String>,
  val xftpServers: List<String>,
)

fun interface PopopxHardwareActiveRelayProvider {
  suspend fun load(): PopopxHardwareActiveRelayConfig
}

object PopopxHardwareProductionRelayProvider : PopopxHardwareActiveRelayProvider {
  override suspend fun load(): PopopxHardwareActiveRelayConfig {
    val table = runCatching { PopopxServerConfigHostTransport.serverTable() }.getOrNull().orEmpty()
    var smp = table.flatMap { it.smpServers }
      .filter { it.enabled && !it.deleted }
      .map { it.server }
      .filter { usable(it, PopopxHardwareRelayKind.SMP) }
      .distinct()
    var xftp = table.flatMap { it.xftpServers }
      .filter { it.enabled && !it.deleted }
      .map { it.server }
      .filter { usable(it, PopopxHardwareRelayKind.XFTP) }
      .distinct()
    if (smp.isEmpty()) {
      val links = runCatching {
        listOf(PopopxPresetUris.channelUri, PopopxPresetUris.botUri, PopopxPresetUris.teamUri)
      }.getOrDefault(emptyList())
      smp = PopopxBootstrapRoster.serverRows(links)
        .filter { usable(it, PopopxHardwareRelayKind.SMP) }
        .distinct()
    }
    if (smp.isEmpty()) {
      smp = runCatching { PopopxPresetNodes.hosts(PopopxPresetNodes.Kind.SMP) }
        .getOrDefault(emptyList())
        .map { "smp://$it" }
        .filter { usable(it, PopopxHardwareRelayKind.SMP) }
        .distinct()
    }
    if (xftp.isEmpty()) {
      xftp = runCatching { PopopxPresetNodes.hosts(PopopxPresetNodes.Kind.XFTP) }
        .getOrDefault(emptyList())
        .map { "xftp://$it" }
        .filter { usable(it, PopopxHardwareRelayKind.XFTP) }
        .distinct()
    }
    return PopopxHardwareActiveRelayConfig(smpServers = smp, xftpServers = xftp)
  }

  private fun usable(uri: String, kind: PopopxHardwareRelayKind): Boolean {
    val endpoint = PopopxHardwareProvisionMapping.parseBaseEndpoint(uri, kind) ?: return false
    val host = endpoint.host.lowercase()
    return host != "localhost" && !host.endsWith(".example.invalid") && !host.endsWith(".onion")
  }
}

object PopopxHardwareOneTapProvisioning {
  private const val QUEUE_BYTES = 12
  private const val KEY_BYTES = PopopxHardwareCodec.KEY_BYTES

  fun generate(
    nodeId: String,
    active: PopopxHardwareActiveRelayConfig,
    random: PopopxPairRandom,
  ): PopopxPairProvision? {
    val nodePart = nodeId.trim().filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(16)
    val smpQueue = queueId(nodePart, random)
    val xftpQueue = queueId(nodePart, random)
    val smpBase = active.smpServers.asSequence()
      .mapNotNull { PopopxHardwareProvisionMapping.parseBaseEndpoint(it, PopopxHardwareRelayKind.SMP) }
      .firstOrNull { relayAddressWithQueue(it, smpQueue) != null }
    val xftpBase = active.xftpServers.asSequence()
      .mapNotNull { PopopxHardwareProvisionMapping.parseBaseEndpoint(it, PopopxHardwareRelayKind.XFTP) }
      .firstOrNull { relayAddressWithQueue(it, xftpQueue) != null }
    if (smpBase == null && xftpBase == null) return null
    val key = random.nextBytes(KEY_BYTES)
    if (PopopxHardwareCodec.isZero(key)) key[0] = 1
    var smp: PopopxPairSmpConfig? = null
    var xftp: PopopxPairXftpConfig? = null
    return try {
      if (smpBase != null) {
        val address = relayAddressWithQueue(smpBase, smpQueue)
        val endpoint = address?.let {
          PopopxHardwareProvisionMapping.parseEndpoint(it, PopopxHardwareRelayKind.SMP)
        } ?: run {
          key.fill(0)
          return null
        }
        smp = PopopxHardwareProvisionMapping.smpConfig(endpoint, key)
      }
      if (xftpBase != null) {
        val address = relayAddressWithQueue(xftpBase, xftpQueue)
        val endpoint = address?.let {
          PopopxHardwareProvisionMapping.parseEndpoint(it, PopopxHardwareRelayKind.XFTP)
        } ?: run {
          smp?.recipientKey?.fill(0)
          key.fill(0)
          return null
        }
        xftp = PopopxHardwareProvisionMapping.xftpConfig(endpoint, key)
      }
      val provision = PopopxPairProvision(smp = smp, xftp = xftp)
      PopopxPairProtocol.provisionEncode(provision).fill(0)
      provision
    } catch (_: Throwable) {
      smp?.recipientKey?.fill(0)
      xftp?.recipientKey?.fill(0)
      key.fill(0)
      null
    }
  }

  fun wipe(provision: PopopxPairProvision?) {
    provision?.smp?.recipientKey?.fill(0)
    provision?.xftp?.recipientKey?.fill(0)
  }

  private fun queueId(nodePart: String, random: PopopxPairRandom): String {
    val token = PopopxHardwareCodec.hex(random.nextBytes(QUEUE_BYTES))
    return if (nodePart.isEmpty()) "hw-$token" else "hw-$nodePart-$token"
  }

  private fun relayAddressWithQueue(
    base: PopopxHardwareRelayEndpoint,
    queueId: String,
  ): String? {
    val scheme = "${base.kind.wire}://"
    val raw = base.relayAddress
    if (!raw.startsWith(scheme, ignoreCase = true)) return null
    val afterScheme = raw.substring(scheme.length)
    val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
      .let { if (it < 0) afterScheme.length else it }
    val authority = afterScheme.substring(0, authorityEnd)
    if (authority.isEmpty()) return null
    val built = scheme + authority + "/" + queueId
    val endpoint = PopopxHardwareProvisionMapping.parseEndpoint(built, base.kind) ?: return null
    if (endpoint.queueId != queueId) return null
    return built
  }
}
