package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.SecureValueStore
import chat.popopx.common.platform.preferencesDir
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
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
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Collections

private const val LINK_SCHEME = "popopx://link-device"
private const val OFFER_LIFETIME_MS = 5 * 60_000L

/**
 * How long the handshake socket stays open after linking. The phone retransmits its PPX-LINK
 * (it gives up after three sends) and waits 3 s for the ACK; a receipt lost in that window used
 * to strand the phone on the authorize page, so retransmits are re-answered from the cached
 * receipt for a generous multiple of the phone's timeout.
 */
private const val RECEIPT_LINGER_MS = 30_000L

/** One interface address as enumerated on this machine, reduced to what LAN selection needs. */
internal data class LanCandidate(
  val name: String,
  val isUp: Boolean,
  val isLoopback: Boolean,
  val address: String,
)

// Interfaces that exist only inside this machine (VPN tunnels, VM/container bridges, Apple
// peer-to-peer links). A phone on the Wi-Fi cannot route to any address behind them.
private val VIRTUAL_INTERFACE_PREFIXES = listOf(
  "utun", "ipsec", "tun", "tap", "bridge", "docker", "vmnet", "vnic", "veth",
  "gif", "stf", "awdl", "llw", "nan", "p2p", "lxc", "tailscale", "zt", "wg",
)

private fun isVirtualInterface(name: String): Boolean {
  val n = name.lowercase()
  return VIRTUAL_INTERFACE_PREFIXES.any { n.startsWith(it) } || Regex("^ap\\d+$").matches(n)
}

private fun parseIPv4(text: String): IntArray? {
  val parts = text.split('.')
  if (parts.size != 4) return null
  val octets = IntArray(4)
  for (i in 0..3) {
    val p = parts[i]
    if (p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' }) return null
    octets[i] = p.toInt()
    if (octets[i] > 255) return null
  }
  return octets
}

private fun isLoopbackV4(o: IntArray) = o[0] == 127
private fun isLinkLocalV4(o: IntArray) = o[0] == 169 && o[1] == 254
private fun isSiteLocalV4(o: IntArray) =
  o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168)

/**
 * Picks the IPv4 a phone on the same network can route to. Loopback, link-local and
 * virtual-interface addresses are never eligible; the active Wi-Fi NIC (`en0`) wins, then any
 * other physical NIC carrying a site-local address, then any remaining physical address.
 * Returns null when this machine has no reachable LAN address at all — the caller must surface
 * that instead of printing a QR with 127.0.0.1.
 */
internal fun selectLanAddress(candidates: List<LanCandidate>): String? {
  val usable = candidates.mapNotNull { c ->
    if (!c.isUp || c.isLoopback) return@mapNotNull null
    val o = parseIPv4(c.address) ?: return@mapNotNull null
    if (isLoopbackV4(o) || isLinkLocalV4(o)) return@mapNotNull null
    if (isVirtualInterface(c.name)) return@mapNotNull null
    Triple(c.name, isSiteLocalV4(o), c.address)
  }
  return usable.firstOrNull { it.first == "en0" && it.second }?.third
    ?: usable.firstOrNull { it.second }?.third
    ?: usable.firstOrNull { it.first == "en0" }?.third
    ?: usable.firstOrNull()?.third
}

internal fun probeLanCandidates(): List<LanCandidate> = runCatching {
  Collections.list(NetworkInterface.getNetworkInterfaces()).flatMap { nif ->
    val up = runCatching { nif.isUp }.getOrDefault(false)
    val loop = runCatching { nif.isLoopback }.getOrDefault(false)
    Collections.list(nif.inetAddresses).filterIsInstance<Inet4Address>().map { addr ->
      LanCandidate(nif.name ?: "", up, loop, addr.hostAddress ?: "")
    }
  }
}.getOrDefault(emptyList())

/** A pairing offer as printed on screen. `uri` is the only thing a phone needs. */
data class LinkOffer(
  val uri: String,
  val token: String,
  val lanAddress: String,
  val port: Int,
  val syncPort: Int,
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
  /** The phone's "Use from desktop" session connected at least once for this link. */
  val sessionConfirmed: Boolean = false,
) {
  val displayName: String get() = phoneName.ifBlank { "Primary phone" }
}

enum class LinkPhase { Idle, Waiting, Linked, Locked, Error }

/**
 * Side effects of a completed handshake. Production writes the pairing store and talks to the
 * sync listener; tests substitute a recorder so the state machine runs without touching this
 * machine's real pairing files, Keychain, or sync socket.
 */
internal interface LinkSessionEffects {
  fun syncListenerPort(): Int
  fun persistLink(record: DesktopLinkRecord, token: String)
  fun clearLink(locked: Boolean)
  fun ensureSyncListener()

  /** Number of roster envelopes actually sent; it is reported back to the phone in the receipt. */
  fun sendRoster(host: String, toPort: Int): Int
}

private object LiveLinkSessionEffects : LinkSessionEffects {
  override fun syncListenerPort(): Int {
    DesktopSyncListener.ensureStarted()
    return DesktopSyncListener.port
  }

  override fun persistLink(record: DesktopLinkRecord, token: String) =
    DesktopPairingStore.save(record, syncToken = token)

  override fun clearLink(locked: Boolean) = DesktopPairingStore.clear(locked)

  override fun ensureSyncListener() = DesktopSyncListener.ensureStarted()

  override fun sendRoster(host: String, toPort: Int): Int =
    DesktopSyncListener.sendRoster(host, toPort)
}

/**
 * First-run link-a-device session.
 *
 * Wire (v1, platform-agnostic):
 *   offer:  popopx://link-device?v=1&device=<raw-ed25519-pub-b64url>&did=<short-id>
 *                          &token=<one-time-b64url>&name=<mac-name>&lan=<ip>&port=<udp>
 *                          &sync=<sync-udp-port>&exp=<epoch-ms>&sig=<ed25519(token)>
 *   phone -> mac (UDP):  "PPX-LINK 1 <token> <phone-name-b64url>"   (from the socket it will sync with)
 *   mac -> phone (UDP):  "PPX-LINK-ACK 1 <desktop-device-id> <urlencoded-json-receipt>"
 *                        receipt: {"status":"authorized","deviceId":…,"sync":<port>,"roster":<rows>,…}
 *   both ways (sync port): PPXSYNC1 envelopes and "PPX-REVOKE 1 <token>"
 *
 * The token is single-use and expires with the offer. No central service is contacted: the first
 * attempt is LAN-only over UDP; a self-hosted relay is the documented fallback for networks where
 * the two devices cannot see each other (the relay envelope is the same one, carried in an SMP
 * message by a future client). After linking, the handshake socket closes and the Mac answers on
 * the sync port announced in the offer; the same pairing token is kept in the per-user secret store to
 * authenticate revokes and to key the encrypted history snapshot.
 */
class PopopxLinkDeviceSession internal constructor(
  val identity: DesktopDeviceIdentity,
  private val effects: LinkSessionEffects = LiveLinkSessionEffects,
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
  @Volatile private var linkedReceipt: String? = null

  fun start() {
    stopSocket()
    error = null
    val syncPort = effects.syncListenerPort()
    val token = randomToken()
    currentToken = token
    val sock = try {
      DatagramSocket(InetSocketAddress(0))
    } catch (e: Throwable) {
      phase = LinkPhase.Error
      error = generalGetString(MR.strings.shell_ds_offer_failed).format(e.message ?: "")
      return
    }
    socket = sock
    val host = selectLanAddress(probeLanCandidates())
    if (host == null) {
      stopSocket()
      phase = LinkPhase.Error
      error = generalGetString(MR.strings.shell_link_no_lan)
      return
    }
    val port = sock.localPort
    val now = System.currentTimeMillis()
    val issued = now
    val expires = now + OFFER_LIFETIME_MS
    val signature = identity.sign(token.toByteArray(StandardCharsets.UTF_8))
    val built = LinkOffer(
      uri = buildUri(token, host, port, syncPort, issued, expires, signature),
      token = token,
      lanAddress = host,
      port = port,
      syncPort = syncPort,
      issuedAtMs = issued,
      expiresAtMs = expires,
    )
    offer = built
    phase = LinkPhase.Waiting
    writeQaOffer(built)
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
        val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
        handle(text, packet.address, packet.port)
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
      .encodeToString(generalGetString(MR.strings.shell_ds_mock_phone).toByteArray(StandardCharsets.UTF_8))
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

  private fun handle(text: String, fromAddress: InetAddress, fromPort: Int) {
    val parts = text.trim().split(' ')
    val token = currentToken ?: return
    val receipt = linkedReceipt
    if (receipt != null && parts.size >= 3 && parts[0] == "PPX-LINK" && parts[2] == token) {
      // Retransmit of a handshake that already completed (the phone lost our receipt). Answer
      // again from the cache instead of touching the store or flipping the phase to Error.
      Log.i(TAG, "link-device: re-sending receipt to ${fromAddress.hostAddress}:$fromPort")
      deliver(receipt, fromAddress, fromPort)
      return
    }
    if (offer?.isLive() != true) {
      onMain {
        error = generalGetString(MR.strings.shell_ds_qr_expired_retry)
        phase = LinkPhase.Error
      }
      return
    }
    when {
      parts.size >= 3 && parts[0] == "PPX-LINK" && parts[2] == token -> acceptLink(parts, token, fromAddress, fromPort)
      parts.size >= 3 && parts[0] == "PPX-REVOKE" && parts[2] == token -> {
        effects.clearLink(locked = true)
        stopSocket()
        onMain {
          linkedRecord = null
          phase = LinkPhase.Locked
        }
      }
      else -> Log.w(TAG, "link-device: ignored datagram with ${parts.firstOrNull() ?: "empty"} op")
    }
  }

  private fun acceptLink(parts: List<String>, token: String, fromAddress: InetAddress, fromPort: Int) {
    val record = DesktopLinkRecord(
      deviceId = identity.deviceId,
      phoneName = decodeName(parts.getOrNull(3)) + if (parts.getOrNull(4) == "test") generalGetString(MR.strings.shell_ds_mock_suffix) else "",
      linkedAtMs = System.currentTimeMillis(),
      simulated = parts.getOrNull(4) == "test",
    )
    Log.i(TAG, "link-device: handshake accepted from ${fromAddress.hostAddress}:$fromPort")
    // Order matters: persist the link and hand over the roster BEFORE the receipt leaves, so the
    // phone's "authorized" confirmation can never describe a Mac that failed to store the link.
    effects.persistLink(record, token)
    // A fresh handshake re-locks the sync gate and drops any account picked for a previous link:
    // the gate's step two decides which account this phone session will fill.
    DesktopLinkSync.begin(record.displayName)
    onMain {
      linkedRecord = record
      phase = LinkPhase.Linked
    }
    effects.ensureSyncListener()
    val host = fromAddress.hostAddress ?: "127.0.0.1"
    val rosterRows = runCatching { effects.sendRoster(host, fromPort) }.getOrDefault(0)
    val receipt = buildReceipt(record, rosterRows, offer?.syncPort ?: 0)
    linkedReceipt = receipt
    deliver(receipt, fromAddress, fromPort)
    // Keep the socket open briefly so retransmitted handshakes (phone-side timeout) are re-ACKed
    // from the cache; closing it immediately is what stranded the phone before. The guard keeps
    // a linger from a previous session from closing a freshly bound socket after a refresh.
    val lingerFor = socket
    scope.launch {
      kotlinx.coroutines.delay(RECEIPT_LINGER_MS)
      if (socket === lingerFor) stopSocket()
    }
  }

  private fun onMain(block: () -> Unit) {
    javax.swing.SwingUtilities.invokeLater(block)
  }

  /**
   * The complete link receipt. The first three tokens keep the v1 ACK shape the phone already
   * parses (`PPX-LINK-ACK 1 <deviceId>`); the fourth token is a URL-encoded JSON body so the
   * phone can show "authorized", name the Mac, and display how many roster rows arrived.
   */
  private fun buildReceipt(record: DesktopLinkRecord, rosterRows: Int, syncPort: Int): String {
    val body = buildJsonObject {
      put("status", JsonPrimitive("authorized"))
      put("deviceId", JsonPrimitive(record.deviceId))
      put("name", JsonPrimitive(hostName))
      put("sync", JsonPrimitive(syncPort))
      put("roster", JsonPrimitive(rosterRows))
      put("linkedAtMs", JsonPrimitive(record.linkedAtMs))
    }.toString()
    return "PPX-LINK-ACK 1 ${record.deviceId} " + URLEncoder.encode(body, StandardCharsets.UTF_8)
  }

  /** Sends from the pairing socket itself so the phone sees the ACK from the port it offered. */
  private fun deliver(text: String, toAddress: InetAddress, toPort: Int) {
    val payload = text.toByteArray(StandardCharsets.UTF_8)
    runCatching {
      val active = socket ?: return
      active.send(DatagramPacket(payload, payload.size, toAddress, toPort))
    }
  }

  private fun decodeName(encoded: String?): String =
    encoded?.let {
      runCatching { String(Base64.getUrlDecoder().decode(it), StandardCharsets.UTF_8) }.getOrNull()
    } ?: "Primary phone"

  private fun buildUri(token: String, host: String, port: Int, syncPort: Int, issued: Long, expires: Long, signature: String?): String {
    fun q(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)
    val base = "$LINK_SCHEME?v=1" +
      "&device=${q(identity.publicKeyBase64URL)}" +
      "&did=${q(identity.deviceId)}" +
      "&token=${q(token)}" +
      "&name=${q(hostName)}" +
      "&lan=${q(host)}" +
      "&port=$port" +
      "&sync=$syncPort" +
      "&iat=$issued&exp=$expires"
    return if (signature != null) "$base&sig=${q(signature)}" else base
  }

  private fun stopSocket() {
    runCatching {
      socket?.close()
    }
    socket = null
    currentToken = null
    linkedReceipt = null
  }

  private fun randomToken(): String {
    val bytes = ByteArray(24).also { random.nextBytes(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  private val hostName: String
    get() = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("POPOPX-Mac")
}

/**
 * Process-wide owner of the first-step handshake session.
 *
 * The scan page used to construct the session in composition and stop it in `onDispose`. A
 * successful PPX-LINK persists the link record, the gate advances to step two and the scan page
 * unmounts — which cancelled the coroutine that was delivering the receipt and closed the socket
 * the phone retransmits to. The phone (three sends, seconds apart) then heard silence and told its
 * user "the Mac did not confirm this link". The session therefore outlives the page: it is
 * stopped only when the link is cleared/signed out ([DesktopPairingStore.clear]) or when a
 * different device identity replaces it. The QR offer and receipt stay valid across the step
 * transition; the 30 s linger after a completed handshake then frees the socket as before.
 */
object PopopxLinkDeviceHost {
  private var sessionKey: String? = null
  private var session: PopopxLinkDeviceSession? = null

  /** Test seam: build sessions with recorded effects instead of the live store/listener. */
  internal var factoryForTest: ((DesktopDeviceIdentity) -> PopopxLinkDeviceSession)? = null

  @Synchronized
  fun acquire(identity: DesktopDeviceIdentity): PopopxLinkDeviceSession {
    val key = identity.deviceId
    val existing = session
    if (existing != null && sessionKey == key) return existing
    existing?.stop()
    val fresh = (factoryForTest ?: { PopopxLinkDeviceSession(it) })(identity)
    session = fresh
    sessionKey = key
    fresh.start()
    return fresh
  }

  internal fun current(): PopopxLinkDeviceSession? = session

  @Synchronized
  fun stop() {
    session?.stop()
    session = null
    sessionKey = null
  }
}

/** Ed25519 identity of this device. The private half lives in the per-user secret store. */
class DesktopDeviceIdentity internal constructor(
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
      val note = if (stored) null else generalGetString(MR.strings.shell_ds_keychain_note)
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

/**
 * Device identity and sync tokens sealed by [SecureValueStore]: login Keychain on macOS, DPAPI on
 * Windows, Secret Service / 0600 file on Linux. The account name is the Keychain account and the
 * file stem, so old macOS entries and old plaintext fallback files keep resolving.
 */
internal object PairingKeychain {
  private const val SERVICE = "chat.popopx.desktop.link"

  fun read(account: String): String? =
    SecureValueStore.read(SERVICE, account, file(account))

  fun write(account: String, value: String): Boolean =
    SecureValueStore.write(SERVICE, account, file(account), value)

  fun delete(account: String) =
    SecureValueStore.delete(SERVICE, account, file(account))

  private fun file(account: String) = File(preferencesDir, "desktop-$account.key")
}

/** Persisted link state, sync port, Mock switch and "locked by primary" flag. */
object DesktopPairingStore {
  internal const val SYNC_TOKEN_ACCOUNT = "sync-token"

  private val json = Json { ignoreUnknownKeys = true }
  private val stateFile = File(preferencesDir, "desktop-link.json")

  var record by mutableStateOf(loadRecord())
    private set
  var mockEnabled by mutableStateOf(loadFlag("mockEnabled"))
    private set
  var lockedByPrimary by mutableStateOf(loadFlag("lockedByPrimary"))
    private set
  var syncPort by mutableStateOf(loadSyncPort())
    private set

  /** Test seam: installs a link record without the state file, Keychain or sync listener. */
  internal fun replaceRecordForTest(linked: DesktopLinkRecord?) {
    record = linked
  }

  /** Test seam: every write goes to this file instead of the real state file. */
  internal var fileOverride: File? = null

  /**
   * The phone's "Use from desktop" session is the second half of the authorization: only a record
   * confirmed this way is a completed link in this process run. A relaunch withdraws the
   * confirmation ([lockSessionForRelaunch]) so the phone's scan is always fresh.
   */
  fun markSessionConfirmed() {
    val linked = record ?: return
    if (linked.sessionConfirmed) return
    record = linked.copy(sessionConfirmed = true)
    write(record, mockEnabled, lockedByPrimary)
  }

  /**
   * Cold-start re-lock: the phone's "Use from desktop" session is per-process, so a confirmation
   * written by a previous run is not a live session. The launch gate parks at step two instead of
   * step one — the record and its Ed25519 key stay (the phone still recognizes this Mac) — and the
   * confirmation is withdrawn until the phone scans that account's QR again. Phase-two frames are
   * held meanwhile, so a cold start never leaks data before the scan.
   */
  fun lockSessionForRelaunch() {
    val linked = record ?: return
    if (linked.simulated || !linked.sessionConfirmed) return
    record = linked.copy(sessionConfirmed = false)
    DesktopLinkSync.lockSessionSync()
    write(record, mockEnabled, lockedByPrimary)
  }

  fun save(linked: DesktopLinkRecord, syncToken: String? = null) {
    record = linked
    lockedByPrimary = false
    syncToken?.let { PairingKeychain.write(SYNC_TOKEN_ACCOUNT, it) }
    write(linked, mockEnabled, false)
    DesktopSyncListener.ensureStarted()
  }

  fun clear(locked: Boolean) {
    DesktopSyncListener.stop()
    // Sign-out, unlink and revoke all end the phone's authorization of this Mac: the first-step
    // handshake socket (and its cached receipt) must not keep answering after that.
    PopopxLinkDeviceHost.stop()
    record = null
    lockedByPrimary = locked
    write(null, mockEnabled, locked)
    // A locked or unlinked Mac must not keep the phone's roster names around.
    PopopxLinkedRoster.clear()
    // The next link starts locked again: roster import waits for the phone's devices-QR session.
    DesktopLinkSync.lockSessionSync()
    // An account picked in the gate's step two belonged to the cleared link.
    PopopxDesktopGateFlow.reset()
    if (locked) PairingKeychain.delete("device-key")
    PairingKeychain.delete(SYNC_TOKEN_ACCOUNT)
  }

  fun setMock(enabled: Boolean) {
    mockEnabled = enabled
    write(record, enabled, lockedByPrimary)
  }

  internal fun setSyncPort(port: Int) {
    if (syncPort == port) return
    syncPort = port
    write(record, mockEnabled, lockedByPrimary)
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
          put("sessionConfirmed", JsonPrimitive(it.sessionConfirmed))
        }
        put("mockEnabled", JsonPrimitive(mock))
        put("lockedByPrimary", JsonPrimitive(locked))
        put("syncPort", JsonPrimitive(syncPort))
      }
      (fileOverride ?: stateFile).writeText(obj.toString())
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
      sessionConfirmed = obj["sessionConfirmed"]?.jsonPrimitive?.booleanOrNull ?: false,
    )
  }.getOrNull()

  private fun loadFlag(name: String): Boolean = runCatching {
    if (!stateFile.exists()) return@runCatching false
    val obj = json.parseToJsonElement(stateFile.readText()) as? JsonObject ?: return@runCatching false
    (obj[name]?.jsonPrimitive?.contentOrNull ?: obj[name]?.jsonPrimitive?.booleanOrNull)?.toString()?.toBooleanStrictOrNull()
      ?: false
  }.getOrDefault(false)

  private fun loadSyncPort(): Int = runCatching {
    if (!stateFile.exists()) return@runCatching 0
    val obj = json.parseToJsonElement(stateFile.readText()) as? JsonObject ?: return@runCatching 0
    obj["syncPort"]?.jsonPrimitive?.longOrNull?.toInt()?.takeIf { it in 1..65535 } ?: 0
  }.getOrDefault(0)
}

/**
 * QA hook: when PPX_LINK_OFFER_FILE names a path, the live offer (including the one-time token)
 * is mirrored there so an automated harness can pair a second device without reading pixels.
 * Off by default; the file is created owner-only and deleted by the harness after pairing.
 */
private fun writeQaOffer(offer: LinkOffer) {
  val path = System.getenv("PPX_LINK_OFFER_FILE")?.takeIf { it.isNotBlank() } ?: return
  runCatching {
    val file = File(path)
    file.writeText(
      buildString {
        appendLine("uri=${offer.uri}")
        appendLine("lan=${offer.lanAddress}")
        appendLine("port=${offer.port}")
        appendLine("sync=${offer.syncPort}")
        appendLine("exp=${offer.expiresAtMs}")
      }
    )
    runCatching {
      java.nio.file.Files.setPosixFilePermissions(
        file.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
      )
    }
  }
}

private fun sha256Hex(bytes: ByteArray): String =
  java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
