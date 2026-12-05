package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.desktopPlatform
import chat.popopx.common.platform.preferencesDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val LINK_SCHEME = "popopx://link-device"
private const val OFFER_LIFETIME_MS = 5 * 60_000L

/** A pairing offer as printed on screen. `uri` is the only thing a phone needs. */
data class LinkOffer(
  val uri: String,
  val token: String,
  val lanAddress: String,
  val port: Int,
  val issuedAtMs: Long,
  val expiresAtMs: Long,
) {
  fun isLive(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < expiresAtMs
}

/** What a completed (or locally simulated) link leaves on this Mac. */
data class DesktopLinkRecord(
  val deviceId: String,
  val phoneName: String,
  val linkedAtMs: Long,
  val simulated: Boolean,
) {
  val displayName: String get() = phoneName.ifBlank { "Primary phone" }
}

enum class LinkPhase { Idle, Waiting, Linked, Locked, Error }

/**
 * First-run link-a-device session.
 *
 * Wire (v1, platform-agnostic):
 *   offer:  popopx://link-device?v=1&device=<raw-ed25519-pub-b64url>&did=<short-id>
 *                          &token=<one-time-b64url>&name=<mac-name>&lan=<ip>&port=<udp>
 *                          &exp=<epoch-ms>&sig=<ed25519(token)>
 *   phone -> mac (UDP):  "PPX-LINK 1 <token> <phone-name-b64url>"
 *   mac -> phone (UDP):  "PPX-LINK-ACK 1 <desktop-device-id>"
 *   phone -> mac (UDP):  "PPX-REVOKE 1 <token>"
 *
 * The token is single-use and expires with the offer. No central service is contacted: the first
 * attempt is LAN-only over UDP; a self-hosted relay is the documented fallback for networks where
 * the two devices cannot see each other (the relay envelope is the same one, carried in an SMP
 * message by a future client).
 */
class PopopxLinkDeviceSession(
  val identity: DesktopDeviceIdentity,
) {
  var phase by mutableStateOf(LinkPhase.Idle)
    private set
  var offer by mutableStateOf<LinkOffer?>(null)
    private set
  var linkedRecord by mutableStateOf<DesktopLinkRecord?>(null)
    private set
  var error by mutableStateOf<String?>(null)
    private set

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val random = SecureRandom()
  @Volatile private var socket: DatagramSocket? = null
  @Volatile private var currentToken: String? = null

  fun start() {
    stopSocket()
    error = null
    val token = randomToken()
    currentToken = token
    val sock = try {
      DatagramSocket(InetSocketAddress(0))
    } catch (e: Throwable) {
      phase = LinkPhase.Error
      error = "无法打开局域网端口: ${e.message}"
      return
    }
    socket = sock
    val host = bestLanAddress()
    val port = sock.localPort
    val now = System.currentTimeMillis()
    val issued = now
    val expires = now + OFFER_LIFETIME_MS
    val signature = identity.sign(token.toByteArray(StandardCharsets.UTF_8))
    offer = LinkOffer(
      uri = buildUri(token, host, port, issued, expires, signature),
      token = token,
      lanAddress = host,
      port = port,
      issuedAtMs = issued,
      expiresAtMs = expires,
    )
    phase = LinkPhase.Waiting
    scope.launch {
      val buffer = ByteArray(4096)
      while (isActive) {
        val active = socket ?: break
        val packet = DatagramPacket(buffer, buffer.size)
        try {
          active.receive(packet)
        } catch (e: Throwable) {
          if (isActive) Log.e(TAG, "link-device receive: ${e.message}")
          break
        }
        handle(String(packet.data, 0, packet.length, StandardCharsets.UTF_8))
      }
    }
  }

  fun stop() {
    stopSocket()
    scope.cancel()
    phase = LinkPhase.Idle
  }

  /** Re-binds the socket and rotates the one-time token; the QR on screen must be reprinted. */
  fun refresh() {
    start()
  }

  /**
   * Loopback self-test of the handshake state machine. It sends the exact datagram a phone would,
   * so the UI can prove the listener and token check work without a second device. The record is
   * marked `simulated` and never pretends a phone was involved.
   */
  fun simulateHandshake() {
    val active = offer ?: return
    val token = currentToken ?: return
    val name = Base64.getUrlEncoder().withoutPadding()
      .encodeToString("本机模拟".toByteArray(StandardCharsets.UTF_8))
    val payload = "PPX-LINK 1 $token $name test".toByteArray(StandardCharsets.UTF_8)
    scope.launch {
      try {
        DatagramSocket().use { sender ->
          sender.send(DatagramPacket(payload, payload.size, InetAddress.getLoopbackAddress(), active.port))
        }
      } catch (e: Throwable) {
        Log.e(TAG, "link-device self-test: ${e.message}")
      }
    }
  }

  private fun handle(text: String) {
    val parts = text.trim().split(' ')
    val token = currentToken ?: return
    if (offer?.isLive() != true) {
      error = "二维码已过期，请刷新后重试。"
      phase = LinkPhase.Error
      return
    }
    when {
      parts.size >= 3 && parts[0] == "PPX-LINK" && parts[2] == token -> {
        val record = DesktopLinkRecord(
          deviceId = identity.deviceId,
          phoneName = decodeName(parts.getOrNull(3)) + if (parts.getOrNull(4) == "test") "（本机模拟）" else "",
          linkedAtMs = System.currentTimeMillis(),
          simulated = parts.getOrNull(4) == "test",
        )
        linkedRecord = record
        phase = LinkPhase.Linked
        DesktopPairingStore.save(record)
        ack(record.deviceId)
        stopSocket()
      }
      parts.size >= 3 && parts[0] == "PPX-REVOKE" && parts[2] == token -> {
        linkedRecord = null
        DesktopPairingStore.clear(locked = true)
        phase = LinkPhase.Locked
        stopSocket()
      }
      else -> Log.w(TAG, "link-device: ignored datagram with ${parts.firstOrNull() ?: "empty"} op")
    }
  }

  private fun ack(deviceId: String) {
    val active = offer ?: return
    val payload = "PPX-LINK-ACK 1 $deviceId".toByteArray(StandardCharsets.UTF_8)
    runCatching {
      DatagramSocket().use { sender ->
        sender.send(DatagramPacket(payload, payload.size, InetAddress.getLoopbackAddress(), active.port))
      }
    }
  }

  private fun decodeName(encoded: String?): String =
    encoded?.let {
      runCatching { String(Base64.getUrlDecoder().decode(it), StandardCharsets.UTF_8) }.getOrNull()
    } ?: "Primary phone"

  private fun buildUri(token: String, host: String, port: Int, issued: Long, expires: Long, signature: String?): String {
    fun q(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)
    val base = "$LINK_SCHEME?v=1" +
      "&device=${q(identity.publicKeyBase64URL)}" +
      "&did=${q(identity.deviceId)}" +
      "&token=${q(token)}" +
      "&name=${q(hostName)}" +
      "&lan=${q(host)}" +
      "&port=$port" +
      "&iat=$issued&exp=$expires"
    return if (signature != null) "$base&sig=${q(signature)}" else base
  }

  private fun stopSocket() {
    runCatching {
      socket?.close()
    }
    socket = null
    currentToken = null
  }

  private fun randomToken(): String {
    val bytes = ByteArray(24).also { random.nextBytes(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  private fun bestLanAddress(): String {
    val candidates = runCatching {
      Collections.list(NetworkInterface.getNetworkInterfaces())
        .flatMap { Collections.list(it.inetAddresses) }
    }.getOrDefault(emptyList())
    return candidates
      .filterIsInstance<Inet4Address>()
      .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
      ?: candidates.filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }?.hostAddress
      ?: "127.0.0.1"
  }

  private val hostName: String
    get() = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("POPOPX-Mac")
}

/** Ed25519 identity of this Mac. The private half lives in the login Keychain. */
class DesktopDeviceIdentity private constructor(
  val deviceId: String,
  val publicKeyBase64URL: String,
  private val privateKey: PrivateKey?,
  val storageNote: String?,
) {
  fun sign(data: ByteArray): String? {
    val key = privateKey ?: return null
    return runCatching {
      val sig = Signature.getInstance("Ed25519")
      sig.initSign(key)
      sig.update(data)
      Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign())
    }.getOrNull()
  }

  companion object {
    private val json = Json { ignoreUnknownKeys = true }
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun load(): DesktopDeviceIdentity {
      val publicFile = File(preferencesDir, "desktop-device.json")
      val meta = runCatching {
        if (publicFile.exists()) json.parseToJsonElement(publicFile.readText()) as? JsonObject else null
      }.getOrNull()
      val savedPublic = meta?.get("publicKey")?.jsonPrimitive?.contentOrNull
      val savedId = meta?.get("deviceId")?.jsonPrimitive?.contentOrNull
      val privateEncoded = PairingKeychain.read(KEY_ACCOUNT)
      if (savedPublic != null && savedId != null && privateEncoded != null) {
        val privateKey = runCatching {
          KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateEncoded)))
        }.getOrNull()
        if (privateKey != null) {
          return DesktopDeviceIdentity(savedId, savedPublic, privateKey, null)
        }
      }
      return create(publicFile)
    }

    private fun create(publicFile: File): DesktopDeviceIdentity {
      val generator = KeyPairGenerator.getInstance("Ed25519")
      val pair = generator.generateKeyPair()
      val privateEncoded = Base64.getEncoder().encodeToString(pair.private.encoded)
      val rawPublic = pair.public.encoded.takeLast(32).toByteArray()
      val publicB64 = encoder.encodeToString(rawPublic)
      val id = sha256Hex(rawPublic).take(16)
      val stored = PairingKeychain.write(KEY_ACCOUNT, privateEncoded)
      val note = if (stored) null else "设备私钥未能写入登录钥匙串，本次会话的配对签名仅在内存中有效。"
      runCatching {
        preferencesDir.mkdirs()
        publicFile.writeText(buildJsonObject {
          put("deviceId", JsonPrimitive(id))
          put("publicKey", JsonPrimitive(publicB64))
          put("createdAtMs", JsonPrimitive(System.currentTimeMillis()))
        }.toString())
      }
      val privateKey = if (stored) pair.private else runCatching {
        KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateEncoded)))
      }.getOrNull()
      return DesktopDeviceIdentity(id, publicB64, privateKey, note)
    }

    private const val KEY_ACCOUNT = "device-key"
  }
}

/** Small wrapper over `/usr/bin/security`; stdin keeps the private key out of the process list. */
internal object PairingKeychain {
  private const val SECURITY = "/usr/bin/security"
  private const val SERVICE = "chat.popopx.desktop.link"

  fun read(account: String): String? {
    if (!desktopPlatform.isMac()) return readFallback(account)
    return runCatching {
      val process = ProcessBuilder(listOf(SECURITY, "find-generic-password", "-s", SERVICE, "-a", account, "-w"))
        .redirectErrorStream(false).start()
      val text = process.inputStream.bufferedReader().use { it.readText() }
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return@runCatching null
      }
      if (process.exitValue() == 0) text.trim().ifEmpty { null } else null
    }.getOrNull()
  }

  fun write(account: String, value: String): Boolean {
    if (!desktopPlatform.isMac()) return writeFallback(account, value)
    return runCatching {
      val process = ProcessBuilder(listOf(SECURITY, "-i")).redirectErrorStream(true).start()
      process.outputStream.use { stream ->
        stream.write("add-generic-password -U -s $SERVICE -a $account -w $value\n".toByteArray(StandardCharsets.UTF_8))
      }
      process.inputStream.bufferedReader().use { it.readText() }
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return@runCatching false
      }
      process.exitValue() == 0
    }.getOrDefault(false)
  }

  fun delete(account: String) {
    if (!desktopPlatform.isMac()) {
      runCatching { fallbackFile(account).delete() }
      return
    }
    runCatching {
      val process = ProcessBuilder(listOf(SECURITY, "delete-generic-password", "-s", SERVICE, "-a", account))
        .redirectErrorStream(true).start()
      if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
    }
  }

  private fun fallbackFile(account: String) = File(preferencesDir, "desktop-$account.key")
  private fun readFallback(account: String): String? =
    runCatching { fallbackFile(account).readText().trim().ifEmpty { null } }.getOrNull()
  private fun writeFallback(account: String, value: String): Boolean = runCatching {
    preferencesDir.mkdirs()
    val file = fallbackFile(account)
    file.writeText(value)
    runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
    true
  }.getOrDefault(false)
}

/** Persisted link state, Mock switch and "locked by primary" flag. */
object DesktopPairingStore {
  private val json = Json { ignoreUnknownKeys = true }
  private val stateFile = File(preferencesDir, "desktop-link.json")

  var record by mutableStateOf(loadRecord())
    private set
  var mockEnabled by mutableStateOf(loadFlag("mockEnabled"))
    private set
  var lockedByPrimary by mutableStateOf(loadFlag("lockedByPrimary"))
    private set

  fun save(linked: DesktopLinkRecord) {
    record = linked
    lockedByPrimary = false
    write(linked, mockEnabled, false)
  }

  fun clear(locked: Boolean) {
    record = null
    lockedByPrimary = locked
    write(null, mockEnabled, locked)
    if (locked) PairingKeychain.delete("device-key")
  }

  fun setMock(enabled: Boolean) {
    mockEnabled = enabled
    write(record, enabled, lockedByPrimary)
  }

  private fun write(record: DesktopLinkRecord?, mock: Boolean, locked: Boolean) {
    runCatching {
      preferencesDir.mkdirs()
      val obj = buildJsonObject {
        record?.let {
          put("deviceId", JsonPrimitive(it.deviceId))
          put("phoneName", JsonPrimitive(it.phoneName))
          put("linkedAtMs", JsonPrimitive(it.linkedAtMs))
          put("simulated", JsonPrimitive(it.simulated))
        }
        put("mockEnabled", JsonPrimitive(mock))
        put("lockedByPrimary", JsonPrimitive(locked))
      }
      stateFile.writeText(obj.toString())
    }
  }

  private fun loadRecord(): DesktopLinkRecord? = runCatching {
    if (!stateFile.exists()) return@runCatching null
    val obj = json.parseToJsonElement(stateFile.readText()) as? JsonObject ?: return@runCatching null
    val id = obj["deviceId"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
    DesktopLinkRecord(
      deviceId = id,
      phoneName = obj["phoneName"]?.jsonPrimitive?.contentOrNull ?: "",
      linkedAtMs = obj["linkedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
      simulated = obj["simulated"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
    )
  }.getOrNull()

  private fun loadFlag(name: String): Boolean = runCatching {
    if (!stateFile.exists()) return@runCatching false
    val obj = json.parseToJsonElement(stateFile.readText()) as? JsonObject ?: return@runCatching false
    (obj[name]?.jsonPrimitive?.contentOrNull ?: obj[name]?.jsonPrimitive?.booleanOrNull)?.toString()?.toBooleanStrictOrNull()
      ?: false
  }.getOrDefault(false)
}

/**
 * Device-sync envelope skeleton. The payload shapes are deliberately generic: each kind carries the
 * same URL-encoded key/value map, so a future client can fill them with the existing common models
 * (contacts, groups, channels, service accounts, chat items, receipts) without redefining the wire.
 */
object PopopxDeviceSyncSkeleton {
  enum class Kind {
    CONTACTS_SNAPSHOT,
    GROUPS_SNAPSHOT,
    CHANNELS_SNAPSHOT,
    SERVICE_ACCOUNTS_SNAPSHOT,
    MESSAGE,
    READ_RECEIPT,
    RECALL,
    HISTORY_SNAPSHOT,
    REVOKE,
  }

  data class Envelope(val kind: Kind, val id: String, val payload: Map<String, String>)

  fun encode(envelope: Envelope): String {
    fun q(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)
    val body = envelope.payload.entries.joinToString("&") { "${q(it.key)}=${q(it.value)}" }
    return "PPXSYNC1|${envelope.kind.name}|${q(envelope.id)}|$body"
  }

  fun decode(text: String): Envelope? {
    val parts = text.split('|', limit = 4)
    if (parts.size != 4 || parts[0] != "PPXSYNC1") return null
    val kind = runCatching { Kind.valueOf(parts[1]) }.getOrNull() ?: return null
    val id = runCatching { java.net.URLDecoder.decode(parts[2], StandardCharsets.UTF_8) }.getOrNull() ?: return null
    val payload = parts[3].split('&').filter { it.isNotEmpty() }.mapNotNull { pair ->
      val kv = pair.split('=', limit = 2)
      if (kv.size != 2) null
      else runCatching {
        java.net.URLDecoder.decode(kv[0], StandardCharsets.UTF_8) to
          java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8)
      }.getOrNull()
    }.toMap()
    return Envelope(kind, id, payload)
  }

  /** HKDF-lite: SHA-256 of the single-use pairing token; only used for the optional history snapshot. */
  fun snapshotKey(token: String): SecretKey =
    SecretKeySpec(java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray(StandardCharsets.UTF_8)), "AES")

  fun sealSnapshot(plain: ByteArray, token: String): Pair<ByteArray, ByteArray> {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, snapshotKey(token))
    return cipher.doFinal(plain) to cipher.iv
  }

  fun openSnapshot(data: ByteArray, iv: ByteArray, token: String): ByteArray? = runCatching {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, snapshotKey(token), GCMParameterSpec(128, iv))
    cipher.doFinal(data)
  }.getOrNull()
}

private fun sha256Hex(bytes: ByteArray): String =
  java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
