package chat.popopx.common.linking

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxNodeVoucher
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.eco.PopopxEcoSessionStore
import chat.popopx.common.health.PopopxHealthBrief
import chat.popopx.common.health.PopopxHealthBriefs
import chat.popopx.common.health.popopxHealthIsStrictDate
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDeleted
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIFileStatus
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.ConnStatus
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.GroupMember
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.preferencesDir
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * PPXSYNC1 device-sync wire, phone side. The Mac engine is the contract and lives on
 * `feat/macos-client` (`apps/multiplatform/desktop/.../pairing/PopopxDeviceSync.kt`):
 *
 * ```text
 * envelope:  PPXSYNC1|<kind>|<id>|urlencoded(k=v&…)
 * kinds:     CONTACTS_SNAPSHOT GROUPS_SNAPSHOT CHANNELS_SNAPSHOT SERVICE_ACCOUNTS_SNAPSHOT
 *            MESSAGE READ_RECEIPT RECALL HISTORY_SNAPSHOT ENTITLEMENT_SNAPSHOT PROFILE_SNAPSHOT
 *            GIFT_CARDS_SNAPSHOT HEALTH_SNAPSHOT REVOKE
 * roster:    contact rows add conn / agentConn / connStatus / connLevel / viaGroup / verified / link
 *            (the connection's routing identifiers and the contact link); group rows add member /
 *            role / members / channel / relays / active / relayLink / businessType. Unknown keys are
 *            ignored by the Mac's map reader, so the old row shape stays readable.
 * history:   HISTORY_SNAPSHOT payload = alg=AES-GCM&iv=<b64url>&data=<b64url sealed JSON>. Rows are
 *            {chat,msg,ts,text,dir} plus type, status, author, quote{…}, file{…} (name/size/proto/
 *            status/expires/path/key/nonce — the encrypted XFTP pointer lives in path/key/nonce) and
 *            preview (image/video cover). A recalled item exports as a tombstone row with `deleted`
 *            (ts) and NO `text`: a receiver that cannot place tombstones skips the row instead of
 *            resurrecting the message.
 * entitlement: ENTITLEMENT_SNAPSHOT payload = alg=AES-GCM&iv=<b64url>&data=<b64url sealed JSON>
 *              (phase / tier / expiresAtMs / creditsBalance / updatedAtMs, keys sorted, same
 *              SHA-256(token) AES-GCM rule as history; phone → desktop only)
 * profile:   PROFILE_SNAPSHOT payload = displayName (required) / fullName / shortDescr / description /
 *            image (the base64 the model stores). Plaintext by contract: the Mac applies it outside
 *            its phase-two gate.
 * giftcards: GIFT_CARDS_SNAPSHOT payload = alg=AES-GCM&iv=<b64url>&data=<b64url sealed JSON>
 *            {"count","updatedAtMs","vouchers":[{codeDigest?,creditsAmount?,family,mintedAtMs,
 *            period?,redeemedAtMs?,state,voucherId}]}, keys sorted, rows ordered by mintedAtMs then
 *            voucherId. `period` uses the tier spelling (`monthly`/`annual`, like the entitlement
 *            `tier`), never the URI letter; `family` is `badge` or `credits`. The Mac lane has no
 *            reader for this kind yet — it logs "envelope unparsable" until that side ships, which
 *            is tolerated by design.
 * health:    HEALTH_SNAPSHOT payload = alg=AES-GCM&iv=<b64url>&data=<b64url sealed JSON> — the
 *            newest local briefing in the Mac's `PopopxHealthSnapshot` shape: day (yyyy-MM-dd),
 *            optional steps / restingHeartRate / sleepMinutes (Mac ranges: 0…200000 / 20…220 /
 *            0…1440; out-of-range fields are dropped here, never repaired there) and updatedAtMs.
 *            Replays are safe: the Mac keeps the newest reading per day and refuses older ones.
 * revoke:    PPX-REVOKE 1 <token>            (either side, to the other side's sync port)
 * ```
 *
 * Phase discipline (mirrors the Mac's three-step gate): the link datagram (Step 1) binds the
 * DEVICE and nothing else — no roster, no entitlement, no history. Every kind above is gated on
 * the user's Step-3 `Use from desktop` session: when this phone connects to the desktop's
 * remote-control invitation, [PopopxPhoneSync.confirmSession] releases the full payload and starts
 * the live mirror; the Mac unlocks its held-frame gate on the same session.
 *
 * The phone sends every envelope to `<lan>:<syncPort>` from the offer. The Mac answers the
 * handshake datagram with `PPX-LINK-ACK 1 <did>` and its own roster on the same socket the phone
 * linked from — so the phone must keep that socket open and listening after Authorize.
 *
 * The history snapshot is keyed by SHA-256(token), the same HKDF-lite rule the Mac uses, so a
 * snapshot sealed here opens there and vice versa. The token lives in the app-private prefs file
 * (`popopx-linked-device.json`): it is needed after a restart to key snapshots and to authenticate
 * a later PPX-REVOKE, and it never appears in any log line.
 */
object PopopxDeviceSyncWire {
  enum class Kind {
    CONTACTS_SNAPSHOT,
    GROUPS_SNAPSHOT,
    CHANNELS_SNAPSHOT,
    SERVICE_ACCOUNTS_SNAPSHOT,
    MESSAGE,
    READ_RECEIPT,
    RECALL,
    HISTORY_SNAPSHOT,
    ENTITLEMENT_SNAPSHOT,
    PROFILE_SNAPSHOT,
    GIFT_CARDS_SNAPSHOT,
    HEALTH_SNAPSHOT,
    REVOKE,
  }

  data class Envelope(val kind: Kind, val id: String, val payload: Map<String, String>)

  const val MAX_DATAGRAM = 65_507

  fun encode(envelope: Envelope): String {
    // The String-charset overloads only: the Charset variants are Java 10+ and are missing from
    // Android runtimes below API 33, where calling them is a NoSuchMethodError crash.
    fun q(s: String) = URLEncoder.encode(s, "UTF-8")
    val body = envelope.payload.entries.joinToString("&") { "${q(it.key)}=${q(it.value)}" }
    return "PPXSYNC1|${envelope.kind.name}|${q(envelope.id)}|$body"
  }

  fun decode(text: String): Envelope? {
    val parts = text.split('|', limit = 4)
    if (parts.size != 4 || parts[0] != "PPXSYNC1") return null
    val kind = runCatching { Kind.valueOf(parts[1]) }.getOrNull() ?: return null
    val id = runCatching { URLDecoder.decode(parts[2], "UTF-8") }.getOrNull() ?: return null
    val payload = parts[3].split('&').filter { it.isNotEmpty() }.mapNotNull { pair ->
      val kv = pair.split('=', limit = 2)
      if (kv.size != 2) null
      else runCatching {
        URLDecoder.decode(kv[0], "UTF-8") to URLDecoder.decode(kv[1], "UTF-8")
      }.getOrNull()
    }.toMap()
    return Envelope(kind, id, payload)
  }

  /** HKDF-lite: SHA-256 of the single-use pairing token; only used for the history snapshot. */
  fun snapshotKey(token: String): SecretKey =
    SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(StandardCharsets.UTF_8)), "AES")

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

/** What a completed link leaves on this phone. */
data class PopopxLinkedDesktop(
  val deviceId: String?,
  val macName: String?,
  val lanAddress: String,
  val handshakePort: Int,
  val syncPort: Int,
  val token: String,
  val linkedAtMs: Long,
) {
  val displayName: String
    get() = macName?.takeIf { it.isNotBlank() }
      ?: deviceId?.takeIf { it.isNotBlank() }
      ?: "POPOPX Mac"

  val endpoint: String get() = "$lanAddress:$syncPort"
}

/**
 * What [PopopxPhoneSync.authorize] returns. The card renders one message per outcome and only
 * [Linked] may dismiss as a success — UDP drops silently, so "bytes left the phone" is not a link.
 */
sealed class PopopxAuthorizeResult {
  /**
   * The Mac answered `PPX-LINK-ACK` on the linking socket; the device link is persisted and its
   * listener stays attached. Nothing is synced yet — data leaves only after the user's
   * `Use from desktop` session connects ([PopopxPhoneSync.confirmSession]).
   */
  data class Linked(val desktopDeviceId: String?) : PopopxAuthorizeResult()

  /** Handshake datagrams left the phone, but no ACK arrived within the window; nothing persisted. */
  object NoAck : PopopxAuthorizeResult()

  /** The handshake socket could not be opened or no datagram could be sent at all. */
  object SendFailed : PopopxAuthorizeResult()

  /**
   * Another authorize is still in flight; this call sent nothing and changed nothing. The card
   * locks its button while sending, so this can only surface when two entry surfaces submit at
   * once — exactly the re-submission the lock exists to refuse.
   */
  object Busy : PopopxAuthorizeResult()
}

/**
 * The single linked desktop, persisted so「我 → 已关联设备」can show it and revoke it after a
 * restart. This app has one primary phone per Mac in v1, so one record is the whole state.
 */
object PopopxLinkedDeviceStore {
  private val json = Json { ignoreUnknownKeys = true }
  private val file = File(preferencesDir, "popopx-linked-device.json")

  var record by mutableStateOf(load())
    private set

  fun save(linked: PopopxLinkedDesktop) {
    record = linked
    write()
  }

  fun clear() {
    record = null
    write()
  }

  private fun write() {
    runCatching {
      preferencesDir.mkdirs()
      val obj = buildJsonObject {
        record?.let {
          put("deviceId", JsonPrimitive(it.deviceId ?: ""))
          put("macName", JsonPrimitive(it.macName ?: ""))
          put("lan", JsonPrimitive(it.lanAddress))
          put("port", JsonPrimitive(it.handshakePort))
          put("syncPort", JsonPrimitive(it.syncPort))
          put("token", JsonPrimitive(it.token))
          put("linkedAtMs", JsonPrimitive(it.linkedAtMs))
        }
      }
      file.writeText(obj.toString())
    }
  }

  private fun load(): PopopxLinkedDesktop? = runCatching {
    if (!file.exists()) return@runCatching null
    val obj = json.parseToJsonElement(file.readText()) as? JsonObject ?: return@runCatching null
    val lan = obj["lan"]?.primitive()?.contentOrNull ?: return@runCatching null
    val token = obj["token"]?.primitive()?.contentOrNull ?: return@runCatching null
    PopopxLinkedDesktop(
      deviceId = obj["deviceId"]?.primitive()?.contentOrNull?.takeIf { it.isNotEmpty() },
      macName = obj["macName"]?.primitive()?.contentOrNull?.takeIf { it.isNotEmpty() },
      lanAddress = lan,
      handshakePort = obj["port"]?.primitive()?.contentOrNull?.toIntOrNull() ?: 0,
      syncPort = obj["syncPort"]?.primitive()?.contentOrNull?.toIntOrNull()
        ?: obj["syncPort"]?.primitive()?.longOrNull?.toInt() ?: 0,
      token = token,
      linkedAtMs = obj["linkedAtMs"]?.primitive()?.longOrNull ?: 0L,
    )
  }.getOrNull()
}

/** Counters shown in「已关联设备」. Persisted so the sheet stays honest across restarts. */
object PopopxSyncJournal {
  private val json = Json { ignoreUnknownKeys = true }
  private val file = File(preferencesDir, "popopx-sync-journal.json")

  var envelopesOut by mutableStateOf(0)
    private set
  var envelopesIn by mutableStateOf(0)
    private set
  var rosterRowsOut by mutableStateOf(0)
    private set
  var messagesOut by mutableStateOf(0)
    private set
  var receiptsOut by mutableStateOf(0)
    private set
  var recallsOut by mutableStateOf(0)
    private set
  var historyMessagesOut by mutableStateOf(0)
    private set
  var remoteRosterRows by mutableStateOf(0)
    private set
  var lastAtMs by mutableStateOf(0L)
    private set
  var lastNote by mutableStateOf("")
    private set

  init {
    runCatching {
      if (!file.exists()) return@runCatching
      val obj = json.parseToJsonElement(file.readText()) as? JsonObject ?: return@runCatching
      fun n(key: String) = obj[key]?.primitive()?.longOrNull?.toInt() ?: 0
      envelopesOut = n("envelopesOut")
      envelopesIn = n("envelopesIn")
      rosterRowsOut = n("rosterRowsOut")
      messagesOut = n("messagesOut")
      receiptsOut = n("receiptsOut")
      recallsOut = n("recallsOut")
      historyMessagesOut = n("historyMessagesOut")
      remoteRosterRows = n("remoteRosterRows")
      lastAtMs = obj["lastAtMs"]?.primitive()?.longOrNull ?: 0L
      lastNote = obj["lastNote"]?.primitive()?.contentOrNull ?: ""
    }
  }

  internal fun sent(note: String) {
    envelopesOut += 1
    lastAtMs = System.currentTimeMillis()
    lastNote = note
    save()
  }

  internal fun received() { envelopesIn += 1; save() }
  internal fun bumpRosterOut() { rosterRowsOut += 1; save() }
  internal fun bumpMessageOut() { messagesOut += 1; save() }
  internal fun bumpReceiptOut() { receiptsOut += 1; save() }
  internal fun bumpRecallOut() { recallsOut += 1; save() }
  internal fun bumpHistoryOut(n: Int) { historyMessagesOut += n; save() }
  internal fun bumpRemoteRoster(n: Int = 1) { remoteRosterRows += n; save() }

  internal fun reset() {
    envelopesOut = 0
    envelopesIn = 0
    rosterRowsOut = 0
    messagesOut = 0
    receiptsOut = 0
    recallsOut = 0
    historyMessagesOut = 0
    remoteRosterRows = 0
    lastAtMs = 0L
    lastNote = ""
    save()
  }

  private fun save() {
    runCatching {
      preferencesDir.mkdirs()
      file.writeText(buildJsonObject {
        put("envelopesOut", JsonPrimitive(envelopesOut))
        put("envelopesIn", JsonPrimitive(envelopesIn))
        put("rosterRowsOut", JsonPrimitive(rosterRowsOut))
        put("messagesOut", JsonPrimitive(messagesOut))
        put("receiptsOut", JsonPrimitive(receiptsOut))
        put("recallsOut", JsonPrimitive(recallsOut))
        put("historyMessagesOut", JsonPrimitive(historyMessagesOut))
        put("remoteRosterRows", JsonPrimitive(remoteRosterRows))
        put("lastAtMs", JsonPrimitive(lastAtMs))
        put("lastNote", JsonPrimitive(lastNote))
      }.toString())
    }
  }
}

/**
 * The UDP channel the phone keeps open after Authorize. Kept as its own class so the loopback
 * tests drive the real socket code, not a mock.
 */
class PopopxSyncChannel {
  @Volatile private var socket: DatagramSocket? = null

  val isOpen: Boolean get() = socket?.isClosed == false
  val localPort: Int get() = socket?.localPort ?: 0

  fun open(): Boolean = runCatching {
    close()
    socket = DatagramSocket()
    true
  }.getOrDefault(false)

  fun close() {
    val active = socket
    socket = null
    runCatching { active?.close() }
  }

  fun send(host: String, port: Int, text: String): Boolean = runCatching {
    val payload = text.toByteArray(StandardCharsets.UTF_8)
    if (payload.size > PopopxDeviceSyncWire.MAX_DATAGRAM) return false
    sendBytes(InetAddress.getByName(host), port, payload)
  }.getOrDefault(false)

  /** Raw datagram send on the channel socket; the PPX-LINK handshake is not an envelope. */
  fun sendBytes(address: InetAddress, port: Int, payload: ByteArray): Boolean = runCatching {
    val active = socket ?: return false
    if (payload.size > PopopxDeviceSyncWire.MAX_DATAGRAM) return false
    active.send(DatagramPacket(payload, payload.size, address, port))
    true
  }.getOrDefault(false)

  /** Starts the receive loop; returns the job so tests can join/cancel it. */
  fun startReceiving(scope: CoroutineScope, onText: (String) -> Unit): Job = scope.launch {
    val buffer = ByteArray(PopopxDeviceSyncWire.MAX_DATAGRAM)
    while (isActive) {
      val active = socket ?: break
      val packet = DatagramPacket(buffer, buffer.size)
      val ok = runCatching { active.receive(packet) }.isSuccess
      if (!ok) break
      onText(String(packet.data, 0, packet.length, StandardCharsets.UTF_8))
    }
  }
}

/**
 * What the linked desktop mirrors about this phone's paid state: the badge phase, the tier it rides on,
 * its expiry, and the compute-credits balance. Sealed under the pairing token exactly like the history
 * snapshot — phase/tier/balance never travel as plaintext on the LAN. Field set and JSON key order match
 * the iOS sender (`PopopxEntitlementSnapshot`, feat/ios-dev `6a5e93db2`) and the desktop reader.
 */
data class PopopxEntitlementSnapshot(
  val phase: String,
  val tier: String,
  val expiresAtMs: Long,
  val creditsBalance: Int,
  val updatedAtMs: Long,
)

/**
 * The user's own profile as the Mac's `PhoneProfileSnapshot.fromPayload` reads it: `displayName` is
 * required (blank = nothing to send), the rest optional. `image` is the base64 the phone model
 * stores and the Mac's `apiUpdateProfile` accepts, so no file transfer is involved.
 */
data class PopopxProfileSnapshot(
  val displayName: String,
  val fullName: String,
  val shortDescr: String?,
  val description: String?,
  val image: String?,
)

/**
 * The gift-card table the deskop mirrors: every voucher row (badge and credits family) ordered by
 * minting time, plus a timestamp watermark — the newest mint/redemption in the table. The
 * signature that drives the mirror diff deliberately excludes the watermark, like the entitlement
 * signature excludes `updatedAtMs`.
 */
data class PopopxGiftCardsSnapshot(
  val vouchers: List<PopopxNodeVoucher>,
  val updatedAtMs: Long,
)

/**
 * Everything between the model and the wire: roster/history export, inbound apply, and the live
 * mirror diff. No sockets here — [PopopxPhoneSync] owns the channel — so each piece is direct to
 * test.
 */
object PopopxDeviceSyncOps {
  private val json = Json { ignoreUnknownKeys = true }

  // One-shot suppression of echo-back: every item this side applies from the desktop is in the
  // model like any local change, and the mirror diff below would otherwise ship it straight back
  // (applied rcv message → MESSAGE, applied receipt flip → READ_RECEIPT, applied tombstone →
  // RECALL). Each entry is consumed by the first matching diff, so a genuine later change to the
  // same item still mirrors. Nothing survives a restart, which is fine: after a restart every
  // pre-existing item is older than the mirror's start and is gated out anyway.
  private val appliedRemote = LinkedHashMap<String, String>()
  private const val APPLIED_REMOTE_CAP = 4096

  private fun markAppliedRemote(apiId: Long, msgId: Long, kind: PopopxDeviceSyncWire.Kind) {
    synchronized(appliedRemote) {
      appliedRemote["$apiId:$msgId"] = kind.name
      while (appliedRemote.size > APPLIED_REMOTE_CAP) {
        val eldest = appliedRemote.keys.iterator()
        if (!eldest.hasNext()) break
        eldest.next()
        eldest.remove()
      }
    }
  }

  fun consumeAppliedRemote(apiId: Long, msgId: Long, kind: PopopxDeviceSyncWire.Kind): Boolean =
    synchronized(appliedRemote) {
      val key = "$apiId:$msgId"
      if (appliedRemote[key] == kind.name) {
        appliedRemote.remove(key)
        true
      } else {
        false
      }
    }

  /**
   * Real roster rows from the live model: contacts, groups, channels and service accounts. Contact
   * rows carry the connection's routing identifiers (connId/agentConnId/level/status, the contact
   * link) and group rows carry the caller's membership and relay routing, so the desktop can
   * address the same connection the phone talks over instead of holding a name-only row. Every
   * added key derives from the model, so the mirror's payload diff stays stable between ticks.
   */
  fun exportRoster(chats: List<Chat>): List<PopopxDeviceSyncWire.Envelope> {
    val out = ArrayList<PopopxDeviceSyncWire.Envelope>()
    chats.forEach { chat ->
      when (val info = chat.chatInfo) {
        is ChatInfo.Direct -> {
          val contact = info.contact
          if (contact.isContactCard) return@forEach
          val kind = if (PopopxEcoSessionStore.hasSession(contact.contactId)) {
            PopopxDeviceSyncWire.Kind.SERVICE_ACCOUNTS_SNAPSHOT
          } else {
            PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT
          }
          out.add(
            PopopxDeviceSyncWire.Envelope(kind, "c${contact.contactId}", buildMap {
              put("id", contact.contactId.toString())
              put("name", contact.localDisplayName)
              put("full", contact.profile.fullName)
              put("active", contact.active.toString())
              put("deleted", contact.chatDeleted.toString())
              contact.activeConn?.let { conn ->
                put("conn", conn.connId.toString())
                put("agentConn", conn.agentConnId)
                put("connStatus", connStatusWire(conn.connStatus))
                put("connLevel", conn.connLevel.toString())
                put("viaGroup", conn.viaGroupLink.toString())
              }
              if (contact.verified) put("verified", "true")
              contact.profile.contactLink?.takeIf { it.isNotBlank() }?.let { put("link", it) }
            })
          )
        }
        is ChatInfo.Group -> {
          val g = info.groupInfo
          val kind = if (g.isChannel) {
            PopopxDeviceSyncWire.Kind.CHANNELS_SNAPSHOT
          } else {
            PopopxDeviceSyncWire.Kind.GROUPS_SNAPSHOT
          }
          val m = g.membership
          out.add(
            PopopxDeviceSyncWire.Envelope(kind, "g${g.groupId}", buildMap {
              put("id", g.groupId.toString())
              put("name", g.localDisplayName)
              put("business", (g.businessChat != null).toString())
              put("deleted", info.chatDeleted.toString())
              put("member", m.memberId)
              put("role", m.memberRole.memberRole)
              put("members", g.groupSummary.currentMembers.toString())
              put("channel", g.isChannel.toString())
              put("relays", g.useRelays.toString())
              put("active", m.memberActive.toString())
              m.relayLink?.takeIf { it.isNotBlank() }?.let { put("relayLink", it) }
              g.businessChat?.let { put("businessType", it.chatType.name.lowercase()) }
            })
          )
        }
        else -> Unit
      }
    }
    return out
  }

  private fun connStatusWire(status: ConnStatus): String = when (status) {
    is ConnStatus.New -> "new"
    is ConnStatus.Prepared -> "prepared"
    is ConnStatus.Joined -> "joined"
    is ConnStatus.Requested -> "requested"
    is ConnStatus.Accepted -> "accepted"
    is ConnStatus.SndReady -> "sndReady"
    is ConnStatus.Ready -> "ready"
    is ConnStatus.Deleted -> "deleted"
    is ConnStatus.Failed -> "failed"
  }

  /**
   * History snapshot sealed with the pairing token. Only locally cached items are exported, and a
   * recalled item is exported as a tombstone row (its `deleted` timestamp, no text) so importing
   * never resurrects it. Rows carry the media metadata — including the encrypted-file pointer
   * (path/key/nonce from [chat.popopx.common.model.CryptoFile]) and the image/video preview — plus
   * the quote association and the read/delivery status.
   * A single UDP datagram must carry the envelope, so the caller may retry with a smaller limit;
   * the largest fit is what reaches the Mac.
   */
  fun exportHistory(chats: List<Chat>, token: String, perChatLimit: Int): PopopxDeviceSyncWire.Envelope? {
    var exported = 0
    val messages = buildJsonArray {
      chats.forEach { chat ->
        val apiId = chat.chatInfo.apiId ?: return@forEach
        chat.chatItems.take(perChatLimit).forEach { item ->
          val row = historyRow(apiId, item) ?: return@forEach
          exported++
          add(row)
        }
      }
    }
    if (exported == 0) return null
    val wrapped = buildJsonObject { put("messages", messages) }.toString().toByteArray(StandardCharsets.UTF_8)
    val (sealed, iv) = PopopxDeviceSyncWire.sealSnapshot(wrapped, token)
    val b64 = Base64.getUrlEncoder().withoutPadding()
    return PopopxDeviceSyncWire.Envelope(
      PopopxDeviceSyncWire.Kind.HISTORY_SNAPSHOT,
      "history-${Clock.System.now().toEpochMilliseconds()}",
      mapOf(
        "alg" to "AES-GCM",
        "count" to exported.toString(),
        "iv" to b64.encodeToString(iv),
        "data" to b64.encodeToString(sealed),
      ),
    )
  }

  private fun historyRow(apiId: Long, item: ChatItem): JsonObject? {
    val mc = (item.content as? CIContent.SndMsgContent)?.msgContent
      ?: (item.content as? CIContent.RcvMsgContent)?.msgContent
      ?: return null
    return buildJsonObject {
      put("chat", JsonPrimitive(apiId))
      put("msg", JsonPrimitive(item.id))
      put("ts", JsonPrimitive(item.meta.itemTs.toEpochMilliseconds()))
      put("dir", JsonPrimitive(if (item.chatDir.sent) "snd" else "rcv"))
      put("type", JsonPrimitive(msgTypeWire(mc)))
      put("status", JsonPrimitive(statusWire(item.meta.itemStatus)))
      val deleted = item.meta.itemDeleted
      if (deleted != null) {
        // No text on a tombstone: a receiver that does not understand `deleted` must skip the row
        // (it has nothing to insert) instead of importing the recalled content as a live message.
        put("deleted", JsonPrimitive(deletedTs(deleted) ?: item.meta.updatedAt.toEpochMilliseconds()))
      } else {
        put("text", JsonPrimitive(mc.text))
      }
      (item.chatDir as? CIDirection.GroupRcv)?.groupMember?.memberId?.let { put("author", JsonPrimitive(it)) }
      item.quotedItem?.let { quote ->
        put("quote", buildJsonObject {
          quote.itemId?.let { put("id", JsonPrimitive(it)) }
          quote.sharedMsgId?.let { put("shared", JsonPrimitive(it)) }
          put("ts", JsonPrimitive(quote.sentAt.toEpochMilliseconds()))
          put("dir", JsonPrimitive(if (quote.chatDir?.sent == true) "snd" else "rcv"))
          put("type", JsonPrimitive(msgTypeWire(quote.content)))
          put("text", JsonPrimitive(quote.content.text))
        })
      }
      item.file?.let { file ->
        put("file", buildJsonObject {
          put("name", JsonPrimitive(file.fileName))
          put("size", JsonPrimitive(file.fileSize))
          put("proto", JsonPrimitive(file.fileProtocol.name.lowercase()))
          put("status", JsonPrimitive(fileStatusWire(file.fileStatus)))
          file.fileExpires?.let { put("expires", JsonPrimitive(it.toEpochMilliseconds())) }
          file.fileSource?.let { src ->
            put("path", JsonPrimitive(src.filePath))
            src.cryptoArgs?.let { args ->
              put("key", JsonPrimitive(args.fileKey))
              put("nonce", JsonPrimitive(args.fileNonce))
            }
          }
        })
      }
      when (mc) {
        is MsgContent.MCImage -> put("preview", JsonPrimitive(mc.image))
        is MsgContent.MCVideo -> {
          put("preview", JsonPrimitive(mc.image))
          put("duration", JsonPrimitive(mc.duration))
        }
        is MsgContent.MCVoice -> put("duration", JsonPrimitive(mc.duration))
        else -> Unit
      }
    }
  }

  private fun msgTypeWire(mc: MsgContent): String = when (mc) {
    is MsgContent.MCText -> "text"
    is MsgContent.MCLink -> "link"
    is MsgContent.MCImage -> "image"
    is MsgContent.MCVideo -> "video"
    is MsgContent.MCVoice -> "voice"
    is MsgContent.MCFile -> "file"
    is MsgContent.MCReport -> "report"
    is MsgContent.MCChat -> "chat"
    is MsgContent.MCUnknown -> "unknown"
  }

  private fun statusWire(status: CIStatus): String = when (status) {
    is CIStatus.SndNew -> "sndNew"
    is CIStatus.SndQueued -> "sndQueued"
    is CIStatus.SndSent -> "sndSent"
    is CIStatus.SndRcvd -> "sndRcvd"
    is CIStatus.SndErrorAuth -> "sndError"
    is CIStatus.CISSndError -> "sndError"
    is CIStatus.SndWarning -> "sndWarning"
    is CIStatus.RcvNew -> "rcvNew"
    is CIStatus.RcvRead -> "rcvRead"
    is CIStatus.Invalid -> "invalid"
  }

  private fun fileStatusWire(status: CIFileStatus): String = when (status) {
    is CIFileStatus.SndStored -> "sndStored"
    is CIFileStatus.SndTransfer -> "sndTransfer"
    is CIFileStatus.SndComplete -> "sndComplete"
    is CIFileStatus.SndCancelled -> "sndCancelled"
    is CIFileStatus.SndError -> "sndError"
    is CIFileStatus.SndWarning -> "sndWarning"
    is CIFileStatus.RcvInvitation -> "rcvInvitation"
    is CIFileStatus.RcvAccepted -> "rcvAccepted"
    is CIFileStatus.RcvTransfer -> "rcvTransfer"
    is CIFileStatus.RcvAborted -> "rcvAborted"
    is CIFileStatus.RcvComplete -> "rcvComplete"
    is CIFileStatus.RcvCancelled -> "rcvCancelled"
    is CIFileStatus.RcvError -> "rcvError"
    is CIFileStatus.RcvWarning -> "rcvWarning"
    is CIFileStatus.Invalid -> "invalid"
  }

  private fun deletedTs(deleted: CIDeleted): Long? = when (deleted) {
    is CIDeleted.Deleted -> deleted.deletedTs?.toEpochMilliseconds()
    is CIDeleted.Blocked -> deleted.deletedTs?.toEpochMilliseconds()
    is CIDeleted.BlockedByAdmin -> deleted.deletedTs?.toEpochMilliseconds()
    is CIDeleted.Moderated -> deleted.deletedTs?.toEpochMilliseconds()
  }

  /**
   * The wire's four state fields, derived from the one phase source of truth. Dormant carries no tier
   * and no expiry (0 is "no deadline", never 1970 — the desktop must not render a countdown from it);
   * trial/active carry the expiry of the phase and the badge period they ride on. The tier string is
   * the iOS `PopopxNodeBadgePeriod` raw value (`monthly` / `annual`), never the URI letter.
   */
  fun entitlementFields(
    phase: PopopxBadgePhase,
    tier: PopopxNodeBadgePeriod?,
  ): Triple<String, String, Long> = when (phase) {
    is PopopxBadgePhase.Dormant -> Triple("dormant", "", 0L)
    is PopopxBadgePhase.Trial -> Triple("trial", tier?.name?.lowercase() ?: "", phase.expiresAtMs)
    is PopopxBadgePhase.Active -> Triple("active", tier?.name?.lowercase() ?: "", phase.expiresAtMs)
  }

  /**
   * The change detector the mirror tick compares: every field that can move without the user touching
   * the link. `updatedAtMs` is deliberately absent — it changes on every snapshot.
   */
  fun entitlementSignature(snapshot: PopopxEntitlementSnapshot): String =
    "${snapshot.phase}|${snapshot.tier}|${snapshot.expiresAtMs}|${snapshot.creditsBalance}"

  /**
   * Seals one snapshot under the pairing token (AES-GCM, `SHA-256(token)` key, `ciphertext||tag` plus
   * the 12-byte nonce beside it). Same envelope shape as the history snapshot: `alg` / `iv` / `data`,
   * everything else inside the ciphertext. Keys are inserted in sorted order so the plaintext is
   * byte-identical to the iOS `JSONEncoder.sortedKeys` output.
   */
  fun entitlementEnvelope(snapshot: PopopxEntitlementSnapshot, token: String): PopopxDeviceSyncWire.Envelope? {
    if (token.isEmpty()) return null
    val plain = buildJsonObject {
      put("creditsBalance", JsonPrimitive(snapshot.creditsBalance))
      put("expiresAtMs", JsonPrimitive(snapshot.expiresAtMs))
      put("phase", JsonPrimitive(snapshot.phase))
      put("tier", JsonPrimitive(snapshot.tier))
      put("updatedAtMs", JsonPrimitive(snapshot.updatedAtMs))
    }.toString().toByteArray(StandardCharsets.UTF_8)
    val sealed = runCatching { PopopxDeviceSyncWire.sealSnapshot(plain, token) }.getOrNull() ?: return null
    val b64 = Base64.getUrlEncoder().withoutPadding()
    return PopopxDeviceSyncWire.Envelope(
      PopopxDeviceSyncWire.Kind.ENTITLEMENT_SNAPSHOT,
      "ent-${snapshot.updatedAtMs}",
      mapOf(
        "alg" to "AES-GCM",
        "iv" to b64.encodeToString(sealed.second),
        "data" to b64.encodeToString(sealed.first),
      ),
    )
  }

  /**
   * The live state: badge phase (subscription priority already folded in by the phase derivation), the
   * period the entitlement rides on, and the credits wallet. Reads only published values, so the
   * desktop always sees what this phone displays.
   */
  fun currentEntitlementSnapshot(nowMs: Long = System.currentTimeMillis()): PopopxEntitlementSnapshot {
    val badge = PopopxBadgeManager.shared
    val phase = badge.phase(nowMs)
    // A live subscription rides on its own entitlement row, not on whatever record lit the badge last, so its
    // period is the tier the desktop must show (iOS `f8f1a2530`); every other source reads through the record.
    val tier = if (phase.isLit) badge.activeSubscription(nowMs)?.period ?: badge.record()?.period else null
    val (phaseWire, tierWire, expiresAtMs) = entitlementFields(phase, tier)
    return PopopxEntitlementSnapshot(
      phase = phaseWire,
      tier = tierWire,
      expiresAtMs = expiresAtMs,
      creditsBalance = PopopxCreditsManager.shared.balance,
      updatedAtMs = nowMs,
    )
  }

  // MARK: - Profile snapshot (F)

  fun profileSnapshot(profile: LocalProfile): PopopxProfileSnapshot? {
    val name = profile.displayName.trim().takeIf { it.isNotEmpty() } ?: return null
    return PopopxProfileSnapshot(
      displayName = name,
      fullName = profile.fullName,
      shortDescr = profile.shortDescr?.trim()?.takeIf { it.isNotEmpty() },
      description = profile.description?.trim()?.takeIf { it.isNotEmpty() },
      image = profile.image?.takeIf { it.isNotBlank() },
    )
  }

  fun currentProfileSnapshot(): PopopxProfileSnapshot? =
    chatModel.currentUser.value?.profile?.let { profileSnapshot(it) }

  /**
   * Plaintext by contract: the Mac's reader applies PROFILE_SNAPSHOT outside its phase-two gate
   * (the profile is what the desktop renders as the linked phone), and `image` is the base64 the
   * model already stores. `description` is an extra the current Mac decoder ignores.
   */
  fun profileEnvelope(snapshot: PopopxProfileSnapshot): PopopxDeviceSyncWire.Envelope =
    PopopxDeviceSyncWire.Envelope(
      PopopxDeviceSyncWire.Kind.PROFILE_SNAPSHOT,
      "profile",
      buildMap {
        put("displayName", snapshot.displayName)
        put("fullName", snapshot.fullName)
        snapshot.shortDescr?.let { put("shortDescr", it) }
        snapshot.description?.let { put("description", it) }
        snapshot.image?.let { put("image", it) }
      },
    )

  fun profileSignature(snapshot: PopopxProfileSnapshot): String =
    "${snapshot.displayName}|${snapshot.fullName}|${snapshot.shortDescr ?: ""}|" +
      "${snapshot.description ?: ""}|${snapshot.image?.length ?: 0}:${snapshot.image?.hashCode() ?: 0}"

  // MARK: - Gift cards snapshot (F)

  fun giftCardsSnapshot(vouchers: List<PopopxNodeVoucher>): PopopxGiftCardsSnapshot {
    val sorted = vouchers.sortedWith(compareBy({ it.mintedAtMs }, { it.voucherId }))
    val watermark = sorted.maxOfOrNull { it.redeemedAtMs ?: it.mintedAtMs } ?: 0L
    return PopopxGiftCardsSnapshot(sorted, watermark)
  }

  fun currentGiftCardsSnapshot(): PopopxGiftCardsSnapshot =
    giftCardsSnapshot(PopopxP2PVoucherVault.shared.vouchers())

  /**
   * Sealed under the pairing token exactly like the entitlement. Per-voucher keys are inserted in
   * sorted order and rows are ordered by minting time, so the plaintext is deterministic. The
   * store transaction id and the receipt digest stay off the wire: the redemption record the
   * desktop needs is `state` + `redeemedAtMs`, and a digest of a purchase receipt is nothing it
   * could act on.
   */
  fun giftCardsEnvelope(snapshot: PopopxGiftCardsSnapshot, token: String): PopopxDeviceSyncWire.Envelope? {
    if (token.isEmpty()) return null
    val vouchers = buildJsonArray {
      snapshot.vouchers.forEach { v ->
        add(buildJsonObject {
          v.codeDigest?.let { put("codeDigest", JsonPrimitive(it)) }
          v.creditsAmount?.let { put("creditsAmount", JsonPrimitive(it)) }
          put("family", JsonPrimitive(if (v.isCreditVoucher) "credits" else "badge"))
          put("mintedAtMs", JsonPrimitive(v.mintedAtMs))
          v.period?.let { put("period", JsonPrimitive(it.name.lowercase())) }
          v.redeemedAtMs?.let { put("redeemedAtMs", JsonPrimitive(it)) }
          put("state", JsonPrimitive(v.state.name.lowercase()))
          put("voucherId", JsonPrimitive(v.voucherId))
        })
      }
    }
    val plain = buildJsonObject {
      put("count", JsonPrimitive(snapshot.vouchers.size))
      put("updatedAtMs", JsonPrimitive(snapshot.updatedAtMs))
      put("vouchers", vouchers)
    }.toString().toByteArray(StandardCharsets.UTF_8)
    val sealed = runCatching { PopopxDeviceSyncWire.sealSnapshot(plain, token) }.getOrNull() ?: return null
    val b64 = Base64.getUrlEncoder().withoutPadding()
    return PopopxDeviceSyncWire.Envelope(
      PopopxDeviceSyncWire.Kind.GIFT_CARDS_SNAPSHOT,
      "gift-${snapshot.updatedAtMs}",
      mapOf(
        "alg" to "AES-GCM",
        "iv" to b64.encodeToString(sealed.second),
        "data" to b64.encodeToString(sealed.first),
      ),
    )
  }

  fun giftCardsSignature(snapshot: PopopxGiftCardsSnapshot): String =
    snapshot.vouchers.joinToString("|") {
      "${it.voucherId},${it.state.name},${it.mintedAtMs},${it.redeemedAtMs ?: 0}," +
        "${it.creditsAmount ?: 0},${it.period?.name ?: ""}"
    }

  // MARK: - Health snapshot (phone→desktop only)

  /**
   * The newest briefing re-labelled into the Mac's `PopopxHealthSnapshot` field names (`day`, `steps`,
   * `restingHeartRate`, `sleepMinutes`, `updatedAtMs`). Fields outside the Mac's ranges are dropped
   * here, never repaired there — this ledger accepts a resting HR up to 250, the Mac only 220 — and a
   * row with no surviving metric ships nothing at all. Keys are inserted in sorted order like the
   * other sealed snapshots.
   */
  fun healthEnvelope(brief: PopopxHealthBrief?, token: String): PopopxDeviceSyncWire.Envelope? {
    if (token.isEmpty() || brief == null) return null
    if (!popopxHealthIsStrictDate(brief.date)) return null
    val steps = brief.steps?.takeIf { it in 0..200_000 }
    val hr = brief.restingHrBpm?.takeIf { it in 20..220 }
    val sleep = brief.sleepMinutes?.takeIf { it in 0..1_440 }
    if (steps == null && hr == null && sleep == null) return null
    val plain = buildJsonObject {
      put("day", JsonPrimitive(brief.date))
      hr?.let { put("restingHeartRate", JsonPrimitive(it)) }
      sleep?.let { put("sleepMinutes", JsonPrimitive(it)) }
      steps?.let { put("steps", JsonPrimitive(it)) }
      put("updatedAtMs", JsonPrimitive(brief.importedAtMs))
    }.toString().toByteArray(StandardCharsets.UTF_8)
    val sealed = runCatching { PopopxDeviceSyncWire.sealSnapshot(plain, token) }.getOrNull() ?: return null
    val b64 = Base64.getUrlEncoder().withoutPadding()
    return PopopxDeviceSyncWire.Envelope(
      PopopxDeviceSyncWire.Kind.HEALTH_SNAPSHOT,
      "health-${brief.importedAtMs}",
      mapOf(
        "alg" to "AES-GCM",
        "iv" to b64.encodeToString(sealed.second),
        "data" to b64.encodeToString(sealed.first),
      ),
    )
  }

  fun healthSignature(brief: PopopxHealthBrief?): String =
    brief?.let { "${it.date}|${it.steps ?: -1}|${it.restingHrBpm ?: -1}|${it.sleepMinutes ?: -1}|${it.importedAtMs}" }
      ?: ""

  /** Entry point for inbound datagrams. Safe to call from any dispatcher. */
  suspend fun apply(text: String, token: String?): String {
    val envelope = PopopxDeviceSyncWire.decode(text) ?: return "envelope unparsable"
    if (PopopxLinkedDeviceStore.record == null) return "not linked, envelope ignored"
    return try {
      when (envelope.kind) {
        PopopxDeviceSyncWire.Kind.CONTACTS_SNAPSHOT,
        PopopxDeviceSyncWire.Kind.GROUPS_SNAPSHOT,
        PopopxDeviceSyncWire.Kind.CHANNELS_SNAPSHOT,
        PopopxDeviceSyncWire.Kind.SERVICE_ACCOUNTS_SNAPSHOT -> applyRoster(envelope)
        PopopxDeviceSyncWire.Kind.MESSAGE -> applyMessage(envelope)
        PopopxDeviceSyncWire.Kind.READ_RECEIPT -> applyReceipt(envelope)
        PopopxDeviceSyncWire.Kind.RECALL -> applyRecall(envelope)
        PopopxDeviceSyncWire.Kind.HISTORY_SNAPSHOT -> applyHistory(envelope, token)
        PopopxDeviceSyncWire.Kind.ENTITLEMENT_SNAPSHOT -> "entitlement snapshot is phone-to-desktop only"
        PopopxDeviceSyncWire.Kind.PROFILE_SNAPSHOT -> "profile snapshot is phone-to-desktop only"
        PopopxDeviceSyncWire.Kind.GIFT_CARDS_SNAPSHOT -> "gift cards snapshot is phone-to-desktop only"
        PopopxDeviceSyncWire.Kind.HEALTH_SNAPSHOT -> "health snapshot is phone-to-desktop only"
        PopopxDeviceSyncWire.Kind.REVOKE -> "revoke envelope is not expected on the phone"
      }
    } catch (e: Throwable) {
      Log.e(TAG, "device sync apply ${envelope.kind}: ${e.message}")
      "apply failed: ${e.message}"
    }.also { note -> Log.d(TAG, "device sync: $note") }
  }

  private fun applyRoster(envelope: PopopxDeviceSyncWire.Envelope): String {
    PopopxSyncJournal.bumpRemoteRoster()
    return "desktop roster row: ${envelope.payload["name"] ?: envelope.id}"
  }

  private suspend fun applyMessage(envelope: PopopxDeviceSyncWire.Envelope): String = withContext(Dispatchers.Main) {
    val chatId = envelope.payload["chat"]?.toLongOrNull() ?: return@withContext "message missing chat"
    val msgId = envelope.payload["msg"]?.toLongOrNull() ?: return@withContext "message missing msg"
    val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId }
      ?: return@withContext "no local chat, message ignored"
    if (chatItemKnown(chat, msgId)) return@withContext "message already known"
    val sent = envelope.payload["dir"] == "snd"
    val ts = envelope.payload["ts"]?.toLongOrNull() ?: Clock.System.now().toEpochMilliseconds()
    val text = envelope.payload["text"] ?: ""
    val info = chat.chatInfo
    val direction = when (info) {
      is ChatInfo.Direct -> if (sent) CIDirection.DirectSnd() else CIDirection.DirectRcv()
      is ChatInfo.Group -> when {
        info.groupInfo.isChannel -> if (sent) CIDirection.GroupSnd() else CIDirection.ChannelRcv()
        sent -> CIDirection.GroupSnd()
        else -> {
          val author = resolveMember(info.groupInfo, envelope.payload["author"])
            ?: return@withContext "group member unknown, message ignored"
          CIDirection.GroupRcv(author)
        }
      }
      else -> return@withContext "unsupported chat kind"
    }
    // The mark lands before the model mutation: the mirror reads chatItems from another thread
    // and must never observe a fresh remote item without its suppression already in place.
    markAppliedRemote(chatId, msgId, PopopxDeviceSyncWire.Kind.MESSAGE)
    insertChatItem(info, direction, msgId, ts, text, sent)
    "mirrored message in ${chat.chatInfo.chatViewName}"
  }

  private suspend fun applyReceipt(envelope: PopopxDeviceSyncWire.Envelope): String = withContext(Dispatchers.Main) {
    val chatId = envelope.payload["chat"]?.toLongOrNull() ?: return@withContext "receipt missing chat"
    val msgId = envelope.payload["msg"]?.toLongOrNull() ?: return@withContext "receipt missing msg"
    val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId }
      ?: return@withContext "no local chat, receipt ignored"
    val item = findItem(chat, msgId) ?: return@withContext "receipt target not cached"
    val updated = item.copy(
      meta = item.meta.copy(
        itemStatus = if (item.chatDir.sent) {
          CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
        } else {
          CIStatus.RcvRead()
        }
      )
    )
    markAppliedRemote(chatId, msgId, PopopxDeviceSyncWire.Kind.READ_RECEIPT)
    chatModel.chatsContext.upsertChatItem(null, chat.chatInfo, updated)
    "read receipt in ${chat.chatInfo.chatViewName}"
  }

  private suspend fun applyRecall(envelope: PopopxDeviceSyncWire.Envelope): String = withContext(Dispatchers.Main) {
    val chatId = envelope.payload["chat"]?.toLongOrNull() ?: return@withContext "recall missing chat"
    val msgId = envelope.payload["msg"]?.toLongOrNull() ?: return@withContext "recall missing msg"
    val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId }
      ?: return@withContext "no local chat, recall ignored"
    val item = findItem(chat, msgId) ?: return@withContext "recall target not cached"
    val ts = envelope.payload["ts"]?.toLongOrNull() ?: Clock.System.now().toEpochMilliseconds()
    val updated = item.copy(
      meta = item.meta.copy(itemDeleted = CIDeleted.Deleted(Instant.fromEpochMilliseconds(ts)))
    )
    markAppliedRemote(chatId, msgId, PopopxDeviceSyncWire.Kind.RECALL)
    chatModel.chatsContext.upsertChatItem(null, chat.chatInfo, updated)
    "recall in ${chat.chatInfo.chatViewName}"
  }

  private suspend fun applyHistory(envelope: PopopxDeviceSyncWire.Envelope, token: String?): String {
    if (token.isNullOrEmpty()) return "no pairing key for history snapshot"
    val b64 = Base64.getUrlDecoder()
    val data = envelope.payload["data"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return "history snapshot missing data"
    val iv = envelope.payload["iv"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return "history snapshot missing IV"
    val plain = PopopxDeviceSyncWire.openSnapshot(data, iv, token) ?: return "history snapshot failed to open"
    val obj = runCatching {
      json.parseToJsonElement(String(plain, StandardCharsets.UTF_8)) as? JsonObject
    }.getOrNull() ?: return "history snapshot JSON invalid"
    val messages = obj["messages"] as? JsonArray ?: return "history snapshot has no messages"
    var applied = 0
    withContext(Dispatchers.Main) {
      messages.forEach { element ->
        val m = element as? JsonObject ?: return@forEach
        val chatId = m["chat"]?.jsonPrimitiveSafe()?.longOrNull ?: return@forEach
        val msgId = m["msg"]?.jsonPrimitiveSafe()?.longOrNull ?: return@forEach
        val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId } ?: return@forEach
        if (chatItemKnown(chat, msgId)) return@forEach
        // Never let an old history row replace a newer chat-list preview.
        val previewTs = chat.chatItems.firstOrNull()?.meta?.itemTs
        val ts = m["ts"]?.jsonPrimitiveSafe()?.longOrNull ?: Clock.System.now().toEpochMilliseconds()
        if (previewTs != null && Instant.fromEpochMilliseconds(ts) < previewTs) return@forEach
        val sent = m["dir"]?.jsonPrimitiveSafe()?.contentOrNull == "snd"
        val text = m["text"]?.jsonPrimitiveSafe()?.contentOrNull ?: return@forEach
        val info = chat.chatInfo
        val direction = when (info) {
          is ChatInfo.Direct -> if (sent) CIDirection.DirectSnd() else CIDirection.DirectRcv()
          is ChatInfo.Group -> when {
            info.groupInfo.isChannel -> if (sent) CIDirection.GroupSnd() else CIDirection.ChannelRcv()
            sent -> CIDirection.GroupSnd()
            else -> return@forEach
          }
          else -> return@forEach
        }
        markAppliedRemote(chatId, msgId, PopopxDeviceSyncWire.Kind.MESSAGE)
        insertChatItem(info, direction, msgId, ts, text, sent)
        applied++
      }
    }
    return "history snapshot imported $applied rows"
  }

  private suspend fun insertChatItem(info: ChatInfo, direction: CIDirection, msgId: Long, ts: Long, text: String, sent: Boolean) {
    val status: CIStatus = if (sent) CIStatus.SndSent(SndCIStatusProgress.Complete) else CIStatus.RcvRead()
    val item = ChatItem(
      chatDir = direction,
      meta = CIMeta.getSample(msgId, Instant.fromEpochMilliseconds(ts), text, status, deletable = false, editable = false),
      content = if (sent) CIContent.SndMsgContent(MsgContent.MCText(text)) else CIContent.RcvMsgContent(MsgContent.MCText(text)),
      reactions = emptyList(),
    )
    chatModel.chatsContext.addChatItem(null, info, item)
  }

  private fun chatItemKnown(chat: Chat, msgId: Long): Boolean =
    chat.chatItems.any { it.id == msgId } ||
      (chatModel.chatId.value == chat.id && chatModel.chatsContext.chatItems.value.any { it.id == msgId })

  private fun findItem(chat: Chat, msgId: Long): ChatItem? =
    (if (chatModel.chatId.value == chat.id) chatModel.chatsContext.chatItems.value.firstOrNull { it.id == msgId } else null)
      ?: chat.chatItems.firstOrNull { it.id == msgId }

  private val memberCache = HashMap<Long, List<GroupMember>>()

  private suspend fun resolveMember(groupInfo: GroupInfo, authorMemberId: String?): GroupMember? {
    val want = authorMemberId ?: return null
    fun pick(list: List<GroupMember>?) = list?.firstOrNull { it.memberId == want }
    pick(memberCache[groupInfo.groupId])?.let { return it }
    val members = runCatching { chatModel.controller.apiListMembers(null, groupInfo.groupId) }.getOrDefault(emptyList())
    if (members.isNotEmpty()) memberCache[groupInfo.groupId] = members
    return pick(members)
  }

  private fun kotlinx.serialization.json.JsonElement?.jsonPrimitiveSafe(): JsonPrimitive? =
    if (this is JsonPrimitive) this else null
}

private fun kotlinx.serialization.json.JsonElement?.primitive(): JsonPrimitive? =
  if (this is JsonPrimitive) this else null

/**
 * The live sync loop behind the Mac's three-step gate. One channel, one listener, one mirror ticker:
 *
 *  - Step 1 — [authorize] sends `PPX-LINK` from the socket the phone keeps listening on and waits
 *    for the Mac's `PPX-LINK-ACK`; only then is the record persisted and the listener attached.
 *    Nothing else leaves: no roster, no entitlement, no history — the Mac's gate still holds every
 *    kind, so「Mac 未确认此次关联」 cannot be contradicted by data that arrived too early.
 *  - Step 3 — [confirmSession] fires when this phone's `Use from desktop` session with the Mac
 *    connects ([installSessionObserver]): the full authorization payload (roster, entitlement,
 *    profile, gift cards, health) and the sealed history backfill go out, and the mirror starts.
 *    The Mac unlocks its held frames on the same session.
 *  - Every [MIRROR_INTERVAL_MS] the model is diffed: new text items become MESSAGE, sent items
 *    that turn into SndRcvd become READ_RECEIPT, deleted items become RECALL, and roster changes
 *    become snapshot rows (a removed row is sent once with `deleted=true`). Entitlement, profile,
 *    gift cards and the newest health briefing move by signature.
 *  - Inbound PPXSYNC1 envelopes go through [PopopxDeviceSyncOps.apply]; `PPX-REVOKE 1 <token>`
 *    from the Mac locks this phone's link too.
 */
object PopopxPhoneSync {
  private const val MIRROR_INTERVAL_MS = 1_500L
  private const val INITIAL_SYNC_DELAY_MS = 900L
  private const val HISTORY_DATAGRAM_BUDGET = 60_000
  private const val HANDSHAKE_ATTEMPTS = 3
  private const val ACK_TIMEOUT_MS = 3_000L

  // Test seams: the loopback tests shorten the ACK window and switch persistence off so they never
  // write the real config dir. Production always runs with these defaults.
  internal var ackTimeoutMs: Long = ACK_TIMEOUT_MS
  internal var persistOnAuthorize: Boolean = true
  internal var initialSyncDelayMs: Long = INITIAL_SYNC_DELAY_MS

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val channel = PopopxSyncChannel()

  /** One authorize at a time: a second submit while the first is in flight is refused, not interleaved. */
  private val authorizeLock = Mutex()

  @Volatile private var listenJob: Job? = null
  @Volatile private var mirrorJob: Job? = null
  @Volatile private var target: PopopxLinkedDesktop? = null

  /**
   * Step-3 latch, one per link-run: the session payload left the phone and the mirror is live.
   * [stop] clears it, so a revoked or re-paired link must pass through a new `Use from desktop`
   * session before any data travels again. Atomic so the observer and the foreground catch-up
   * cannot both release the payload.
   */
  private val sessionLatch = AtomicReference(false)
  private val sessionSyncConfirmed: Boolean get() = sessionLatch.get()

  /** Installed once by [installSessionObserver]; survives [stop] so a reconnect is still seen. */
  @Volatile private var sessionObserverJob: Job? = null

  /** Last entitlement signature the desktop was sent; null = this link-run has not sent one yet. */
  @Volatile private var entitlementSignature: String? = null

  /** Same bookkeeping for the profile, the gift-card table and the health briefing. */
  @Volatile private var profileSignature: String? = null
  @Volatile private var giftCardsSignature: String? = null
  @Volatile private var healthSignature: String? = null

  var running by mutableStateOf(false)
    private set

  /** Seams for the loopback tests; production reads the live model. */
  internal var rosterSource: (List<Chat>) -> List<PopopxDeviceSyncWire.Envelope> = { PopopxDeviceSyncOps.exportRoster(it) }
  internal var historySource: (List<Chat>, String, Int) -> PopopxDeviceSyncWire.Envelope? =
    { chats, token, limit -> PopopxDeviceSyncOps.exportHistory(chats, token, limit) }
  internal var chatSource: () -> List<Chat> = { chatModel.chats.value }

  /** Test seam for the authorized payload: production reads the live badge/credits state. */
  internal var entitlementSource: () -> PopopxEntitlementSnapshot = {
    PopopxDeviceSyncOps.currentEntitlementSnapshot()
  }

  /** Test seams for the F payloads: production reads the live user profile, vault and health ledger. */
  internal var profileSource: () -> PopopxProfileSnapshot? = {
    PopopxDeviceSyncOps.currentProfileSnapshot()
  }
  internal var giftCardsSource: () -> PopopxGiftCardsSnapshot = {
    PopopxDeviceSyncOps.currentGiftCardsSnapshot()
  }
  internal var healthSource: () -> PopopxHealthBrief? = {
    PopopxHealthBriefs.state.firstOrNull()
  }

  /** Test seam for the Step-3 predicate; production asks the live chat model. */
  internal var sessionConnected: () -> Boolean = { chatModel.connectedToRemote() }

  /** Test seam: a recording sender replaces the socket (and the host's journal file) under test. */
  internal var envelopeSender: ((PopopxLinkedDesktop, String) -> Boolean)? = null

  /**
   * Step 1 of the Mac's three-step gate: authorizes a scanned offer the honest way — up to
   * [HANDSHAKE_ATTEMPTS] handshake datagrams [POPOPX_LINK_ATTEMPT_GAP_MS] apart from the
   * long-lived socket, then a bounded wait for the Mac's `PPX-LINK-ACK` on that same socket. Only
   * [PopopxAuthorizeResult.Linked] means the Mac actually answered; a network that silently drops
   * the datagrams surfaces as [PopopxAuthorizeResult.NoAck] (endpoint in the log) and persists
   * nothing, so the card can show where it tried instead of pretending success.
   *
   * Binding sends no data. The record is persisted and the listener stays attached, but every
   * kind stays withheld until the user's `Use from desktop` session connects and
   * [confirmSession] releases the payload — the same session the Mac's frame gate unlocks on.
   */
  suspend fun authorize(offer: PopopxLinkOffer, phoneName: String?): PopopxAuthorizeResult =
    withContext(Dispatchers.IO) {
      if (!authorizeLock.tryLock()) {
        Log.w(TAG, "phone sync: authorize already in flight, duplicate submit refused")
        return@withContext PopopxAuthorizeResult.Busy
      }
      try {
        // Re-pairing must not cost an existing link: a scan that times out leaves the phone unlinked
        // at runtime until the next app start, so the old record is restored on every failure below.
        val prior = PopopxLinkedDeviceStore.record
      stop()
      if (!channel.open()) {
        Log.e(TAG, "phone sync: handshake socket could not be opened (${offer.endpoint})")
        restorePrior(prior)
        return@withContext PopopxAuthorizeResult.SendFailed
      }
      val record = PopopxLinkedDesktop(
        deviceId = offer.deviceId,
        macName = offer.macName,
        lanAddress = offer.lanAddress,
        handshakePort = offer.port,
        syncPort = offer.syncPort ?: offer.port,
        token = offer.token,
        linkedAtMs = System.currentTimeMillis(),
      )
      // The listener must already be receiving before the first datagram leaves: the Mac answers
      // within milliseconds and its ACK (plus roster) has to land on this socket.
      val ack = CompletableDeferred<Unit>()
      val ackDid = AtomicReference<String?>(null)
      listenJob = channel.startReceiving(scope) { handlePacket(it, record, ack, ackDid) }
      listenJob?.invokeOnCompletion { if (channel.isOpen.not()) running = false }
      val datagram = popopxLinkDatagram(offer, phoneName).toByteArray(StandardCharsets.UTF_8)
      val address = runCatching { InetAddress.getByName(offer.lanAddress) }.getOrNull()
      var sent = 0
      if (address != null) {
        repeat(HANDSHAKE_ATTEMPTS) { attempt ->
          if (channel.sendBytes(address, offer.port, datagram)) sent++
          if (attempt < HANDSHAKE_ATTEMPTS - 1) delay(POPOPX_LINK_ATTEMPT_GAP_MS)
        }
      }
      if (sent == 0) {
        stop()
        Log.e(TAG, "phone sync: handshake datagram could not be sent (${offer.endpoint})")
        restorePrior(prior)
        return@withContext PopopxAuthorizeResult.SendFailed
      }
      val acked = withTimeoutOrNull(ackTimeoutMs) { ack.await(); true } ?: false
      if (!acked) {
        stop()
        // Endpoint, never token: the same address is on the card, and it is the number the user
        // needs when the two devices cannot see each other.
        Log.w(TAG, "phone sync: no PPX-LINK-ACK from ${offer.endpoint} ($sent handshake datagrams sent)")
        restorePrior(prior)
        return@withContext PopopxAuthorizeResult.NoAck
      }
      val did = ackDid.get()
      Log.d(TAG, "phone sync: linked, desktop acknowledged (${offer.endpoint}, did=${did?.take(16) ?: "unknown"})")
      if (!persistOnAuthorize) {
        stop()
        return@withContext PopopxAuthorizeResult.Linked(did)
      }
      target = record
      PopopxLinkedDeviceStore.save(record)
      PopopxSyncJournal.reset()
      // Step 1 is a device bind, not a sync: the listener stays attached so the Mac can reach this
      // socket, but nothing is pushed and no mirror runs. A Step-3 session that is already live
      // (re-pair while connected) releases the payload now; otherwise the observer fires later.
      startListening(record)
      if (sessionConnected()) confirmSession(record)
      PopopxAuthorizeResult.Linked(did)
      } finally {
        authorizeLock.unlock()
      }
    }

  /**
   * Puts a previously linked desktop back in service after a failed re-pair attempt. The record was
   * never overwritten, so this is the same restart [resume] performs, from memory instead of disk:
   * listener only — the payload still waits for a Step-3 session. The test seam skips it: loopback
   * tests must not attach to whatever real record exists on the host.
   */
  private fun restorePrior(prior: PopopxLinkedDesktop?) {
    if (!persistOnAuthorize || prior == null) return
    if (!channel.open()) {
      Log.w(TAG, "phone sync: could not restore the previous link (socket closed)")
      return
    }
    target = prior
    startListening(prior)
    if (sessionConnected()) confirmSession(prior)
    Log.d(TAG, "phone sync: previous link restored after a failed authorize (${prior.lanAddress}:${prior.syncPort})")
  }

  /** Restarts the listener for an already-linked phone; called once per app run from App(). */
  fun resume() {
    if (running) return
    val record = PopopxLinkedDeviceStore.record ?: return
    if (!channel.open()) return
    target = record
    startListening(record)
    // A session that outlived the process (the Mac pings ahead of us) still releases the payload;
    // otherwise the gate waits for the next `Use from desktop` connect.
    if (sessionConnected()) confirmSession(record)
    // The Mac keeps no phone endpoint across runs in v1, so no handshake is replayed: the
    // listener waits for anything the Mac sends to this socket's port, and outbound traffic needs
    // no invitation.
  }

  /**
   * Watches for the Step-3 session and confirms it when it comes up. [ChatModel.connectedToRemote]
   * is the phone-side counterpart of the Mac's `currentRemoteHost` gate: it is raised both by a
   * known host's reconnect and by a fresh `Use from desktop` connect. Installed once; safe across
   * [stop] so a reconnect after a revoke→re-pair is still seen.
   */
  fun installSessionObserver() {
    if (sessionObserverJob?.isActive == true) return
    sessionObserverJob = scope.launch {
      snapshotFlow { chatModel.connectedToRemote() }
        .distinctUntilChanged()
        .collect { connected ->
          if (connected && !sessionSyncConfirmed) {
            target?.let { record -> runCatching { confirmSessionNow(record) }
              .onFailure { Log.e(TAG, "phone sync session confirm: ${it.message}") } }
          }
        }
    }
  }

  /**
   * Step 3 of the Mac's three-step gate: the user picked an account on the Mac and scanned its
   * `Use from desktop` code, so the phone-side session is up. The work runs on [scope] — the
   * connector must not block its caller — and [confirmSessionNow] is the one-shot release itself.
   */
  internal fun confirmSession(record: PopopxLinkedDesktop?) {
    scope.launch {
      runCatching { confirmSessionNow(record) }
        .onFailure { Log.e(TAG, "phone sync confirm session: ${it.message}") }
    }
  }

  /**
   * The one-shot Step-3 release: latch, attach the listener, start the mirror, push the full
   * authorization payload, then the sealed history backfill after a short beat. Idempotent per
   * link-run via [sessionLatch] — a second observer tick or a resume cannot replay the payload; a
   * [stop] (revoke, re-pair) requires a fresh `Use from desktop` session before data flows again.
   */
  internal suspend fun confirmSessionNow(record: PopopxLinkedDesktop?) {
    withContext(Dispatchers.IO) {
      val rec = record ?: target ?: return@withContext
      if (!sessionLatch.compareAndSet(false, true)) return@withContext
      target = rec
      if (!channel.isOpen && !channel.open()) {
        // Nothing left the phone; give the latch back so the next session can try again.
        sessionLatch.set(false)
        Log.w(TAG, "phone sync confirm session: socket unavailable (${rec.lanAddress}:${rec.syncPort})")
        return@withContext
      }
      startListening(rec)
      startMirror(rec)
      // The payload is the Mac's held-frame set: roster first, then the sealed entitlement (badge
      // expiry — the Mac renders the remaining days from it), the profile, the gift cards and the
      // health briefing. Best-effort like every UDP send: a drop is retried by the mirror diff.
      runCatching { pushAuthorizationPayload(rec) }
        .onFailure { Log.e(TAG, "phone sync session payload: ${it.message}") }
      delay(initialSyncDelayMs)
      // An uncaught throw in this scope kills the process (no CoroutineExceptionHandler), and the
      // history push is best-effort like every UDP send.
      runCatching { pushHistory(rec) }
        .onFailure { Log.e(TAG, "phone sync initial history: ${it.message}") }
    }
  }

  /**
   * Catch-up when the app returns to the foreground (the iOS `resume()` pattern): the paid state,
   * the profile, the gift-card table and the health briefing, each in one datagram. A no-op while
   * the Step-3 session has not been confirmed or no desktop is linked — nothing may travel before
   * the user's `Use from desktop` authorization.
   */
  fun catchUpEntitlement() {
    val record = target ?: return
    if (!running) return
    if (!sessionSyncConfirmed) {
      // Belt and braces: a live session that the observer has not seen yet still releases.
      if (sessionConnected()) confirmSession(record)
      return
    }
    scope.launch {
      runCatching { pushEntitlement(record) }
        .onFailure { Log.e(TAG, "phone sync foreground entitlement: ${it.message}") }
      runCatching { pushProfile(record) }
        .onFailure { Log.e(TAG, "phone sync foreground profile: ${it.message}") }
      runCatching { pushGiftCards(record) }
        .onFailure { Log.e(TAG, "phone sync foreground gift cards: ${it.message}") }
      runCatching { pushHealth(record) }
        .onFailure { Log.e(TAG, "phone sync foreground health: ${it.message}") }
    }
  }

  fun stop() {
    listenJob?.cancel()
    listenJob = null
    mirrorJob?.cancel()
    mirrorJob = null
    channel.close()
    target = null
    running = false
    sessionLatch.set(false)
    entitlementSignature = null
    profileSignature = null
    giftCardsSignature = null
    healthSignature = null
  }

  /** Sends `PPX-REVOKE 1 <token>` to the Mac, then forgets the link locally. */
  fun revoke() {
    val record = target ?: PopopxLinkedDeviceStore.record ?: return
    scope.launch {
      val line = "PPX-REVOKE 1 ${record.token}"
      val hadSocket = channel.isOpen
      if (!hadSocket && !channel.open()) {
        Log.e(TAG, "phone sync: revoke could not open a socket")
      }
      repeat(3) { attempt ->
        channel.send(record.lanAddress, record.syncPort, line)
        if (attempt < 2) delay(120)
      }
      PopopxLinkedDeviceStore.clear()
      PopopxSyncJournal.reset()
      stop()
    }
  }

  /** Attaches the inbound listener (idempotent); Step 1 ends here, data waits for Step 3. */
  private fun startListening(record: PopopxLinkedDesktop) {
    running = true
    if (listenJob?.isActive == true) return
    listenJob = channel.startReceiving(scope) { handlePacket(it, record, null, null) }
    listenJob?.invokeOnCompletion {
      if (channel.isOpen.not()) running = false
    }
  }

  /** One dispatcher for every inbound line; the ACK signal is non-null only during authorize. */
  private fun handlePacket(
    text: String,
    record: PopopxLinkedDesktop,
    ack: CompletableDeferred<Unit>?,
    ackDid: AtomicReference<String?>?,
  ) {
    when {
      text.startsWith("PPXSYNC1|") -> {
        PopopxSyncJournal.received()
        scope.launch { PopopxDeviceSyncOps.apply(text, record.token) }
      }
      text.startsWith("PPX-LINK-ACK ") -> {
        val did = text.trim().split(' ').getOrNull(2)
        ackDid?.set(did)
        ack?.complete(Unit)
        Log.d(TAG, "phone sync: desktop acknowledged (${did?.take(16) ?: "unknown"})")
      }
      text.startsWith("PPX-REVOKE ") -> handleInboundRevoke(text, record)
      else -> Unit
    }
  }

  private fun startMirror(record: PopopxLinkedDesktop) {
    mirrorJob = scope.launch {
      val mirror = Mirror(rosterSource, chatSource)
      mirror.seed()
      while (isActive) {
        delay(MIRROR_INTERVAL_MS)
        runCatching { mirror.tick(record) }
          .onFailure { Log.e(TAG, "phone sync mirror: ${it.message}") }
        // Purchases, voucher redemptions and credits changes all land in the badge phase / credits
        // wallet; the four-field signature on the existing tick catches them without teaching every
        // commerce call site about the sync layer. The same tick carries the two F diffs: a profile
        // edit and any voucher mint/redeem move their signatures.
        runCatching { diffEntitlement(record) }
          .onFailure { Log.e(TAG, "phone sync entitlement diff: ${it.message}") }
        runCatching { diffProfile(record) }
          .onFailure { Log.e(TAG, "phone sync profile diff: ${it.message}") }
        runCatching { diffGiftCards(record) }
          .onFailure { Log.e(TAG, "phone sync gift cards diff: ${it.message}") }
        runCatching { diffHealth(record) }
          .onFailure { Log.e(TAG, "phone sync health diff: ${it.message}") }
      }
    }
  }

  /**
   * The Step-3 payload the Mac's frame gate has been holding: the contacts snapshot, the sealed
   * entitlement, the profile frame, the sealed gift-card table and the sealed health briefing.
   * [confirmSessionNow] runs this when the `Use from desktop` session connects; the mirror diff
   * and the foreground catch-up retry it if a datagram dropped.
   */
  internal fun pushAuthorizationPayload(record: PopopxLinkedDesktop) {
    var rosterSent = 0
    rosterSource(chatSource()).forEach { envelope ->
      if (sendEnvelope(record, envelope)) {
        rosterSent++
        PopopxSyncJournal.bumpRosterOut()
      }
    }
    Log.d(TAG, "phone sync: roster pushed ($rosterSent rows)")
    pushEntitlement(record)
    pushProfile(record)
    pushGiftCards(record)
    pushHealth(record)
  }

  /** The sealed history backfill, sent after the payload so the link is usable first. */
  private suspend fun pushHistory(record: PopopxLinkedDesktop) {
    if (target?.token != record.token) return
    if (record.token.isEmpty()) return
    var limit = 200
    while (limit >= 10) {
      val envelope = historySource(chatSource(), record.token, limit) ?: return
      val text = PopopxDeviceSyncWire.encode(envelope)
      if (text.toByteArray(StandardCharsets.UTF_8).size <= HISTORY_DATAGRAM_BUDGET) {
        if (sendEnvelope(record, envelope)) {
          PopopxSyncJournal.bumpHistoryOut(envelope.payload["count"]?.toIntOrNull() ?: 0)
        }
        return
      }
      limit /= 2
    }
    Log.w(TAG, "phone sync: history snapshot too large for one datagram, skipped")
  }

  private fun sendEnvelope(record: PopopxLinkedDesktop, envelope: PopopxDeviceSyncWire.Envelope): Boolean {
    val text = PopopxDeviceSyncWire.encode(envelope)
    // Test seam: a recording sender proves the payload composition without a socket or the
    // host's journal file. Production runs with the seam null.
    envelopeSender?.let { sender -> return sender(record, text) }
    val ok = channel.send(record.lanAddress, record.syncPort, text)
    if (ok) PopopxSyncJournal.sent(envelope.kind.name)
    return ok
  }

  /**
   * One sealed entitlement datagram to the linked desktop. The signature only advances when the
   * datagram left the socket, so a failed send retries on the next mirror tick instead of being
   * swallowed as "already told".
   */
  private fun pushEntitlement(record: PopopxLinkedDesktop) {
    val snapshot = entitlementSource()
    val envelope = PopopxDeviceSyncOps.entitlementEnvelope(snapshot, record.token) ?: return
    if (sendEnvelope(record, envelope)) {
      entitlementSignature = PopopxDeviceSyncOps.entitlementSignature(snapshot)
    }
  }

  private fun diffEntitlement(record: PopopxLinkedDesktop) {
    // Compare the same source [pushEntitlement] sends: the live badge state in production, the
    // recording snapshot under test.
    if (PopopxDeviceSyncOps.entitlementSignature(entitlementSource()) != entitlementSignature) {
      pushEntitlement(record)
    }
  }

  /** Plaintext profile frame; the signature only advances when the datagram left the socket. */
  private fun pushProfile(record: PopopxLinkedDesktop) {
    val snapshot = profileSource() ?: return
    val envelope = PopopxDeviceSyncOps.profileEnvelope(snapshot)
    if (sendEnvelope(record, envelope)) {
      profileSignature = PopopxDeviceSyncOps.profileSignature(snapshot)
    }
  }

  private fun diffProfile(record: PopopxLinkedDesktop) {
    val snapshot = profileSource() ?: return
    if (PopopxDeviceSyncOps.profileSignature(snapshot) != profileSignature) {
      pushProfile(record)
    }
  }

  /** Sealed gift-card table; same at-least-once rule as the entitlement. */
  private fun pushGiftCards(record: PopopxLinkedDesktop) {
    val snapshot = giftCardsSource()
    val envelope = PopopxDeviceSyncOps.giftCardsEnvelope(snapshot, record.token) ?: return
    if (sendEnvelope(record, envelope)) {
      giftCardsSignature = PopopxDeviceSyncOps.giftCardsSignature(snapshot)
    }
  }

  private fun diffGiftCards(record: PopopxLinkedDesktop) {
    if (PopopxDeviceSyncOps.giftCardsSignature(giftCardsSource()) != giftCardsSignature) {
      pushGiftCards(record)
    }
  }

  /** Sealed health briefing (newest ledger row); same at-least-once rule as the entitlement. */
  private fun pushHealth(record: PopopxLinkedDesktop) {
    val brief = healthSource() ?: return
    val envelope = PopopxDeviceSyncOps.healthEnvelope(brief, record.token) ?: return
    if (sendEnvelope(record, envelope)) {
      healthSignature = PopopxDeviceSyncOps.healthSignature(brief)
    }
  }

  private fun diffHealth(record: PopopxLinkedDesktop) {
    if (PopopxDeviceSyncOps.healthSignature(healthSource()) != healthSignature) {
      pushHealth(record)
    }
  }

  private fun handleInboundRevoke(text: String, record: PopopxLinkedDesktop) {
    val token = text.trim().split(' ').getOrNull(2) ?: return
    if (token != record.token) {
      Log.w(TAG, "phone sync: revoke token mismatch, ignored")
      return
    }
    PopopxLinkedDeviceStore.clear()
    PopopxSyncJournal.reset()
    stop()
    Log.d(TAG, "phone sync: desktop revoked this link")
  }

  /**
   * Diffs the model against the last sent signature. The seed pass only records baselines, so
   * authorizing never replays history as live messages — the sealed snapshot covers backfill.
   */
  private class Mirror(
    private val rosterSource: (List<Chat>) -> List<PopopxDeviceSyncWire.Envelope>,
    private val chatSource: () -> List<Chat>,
  ) {
    private data class RosterEntry(val signature: String, val envelope: PopopxDeviceSyncWire.Envelope)

    private val roster = HashMap<String, RosterEntry>()
    private val itemSignatures = HashMap<String, HashMap<Long, String>>()
    private val maxItemIds = HashMap<String, Long>()

    // Real-time mirroring means activity from now on. Rows older than the moment the mirror
    // started are lazy-loaded DB backfill and must never be shipped as live messages — that is
    // what the sealed history snapshot is for. Measured on device: without this gate, every
    // cached row replayed on every app start.
    private val startedAtMs = System.currentTimeMillis()

    fun seed() {
      val chats = chatSource()
      roster.clear()
      rosterSource(chats).forEach { roster[it.id] = RosterEntry(signatureOf(it), it) }
      itemSignatures.clear()
      maxItemIds.clear()
      chats.forEach { chat ->
        val signatures = HashMap<Long, String>()
        chat.chatItems.take(SCAN_WINDOW).forEach { signatures[it.id] = signatureOf(it) }
        itemSignatures[chat.id] = signatures
        val maxId = chat.chatItems.maxOfOrNull { it.id } ?: 0L
        maxItemIds[chat.id] = maxId
      }
    }

    fun tick(record: PopopxLinkedDesktop) {
      val chats = chatSource()
      diffRoster(chats, record)
      chats.forEach { diffChat(it, record) }
    }

    private fun diffRoster(chats: List<Chat>, record: PopopxLinkedDesktop) {
      val current = rosterSource(chats).associateBy { it.id }
      current.forEach { (key, envelope) ->
        val signature = signatureOf(envelope)
        val previous = roster[key]
        if (previous?.signature != signature) {
          if (send(record, envelope)) {
            roster[key] = RosterEntry(signature, envelope)
            PopopxSyncJournal.bumpRosterOut()
          }
        }
      }
      val removed = roster.keys - current.keys
      removed.forEach { key ->
        val previous = roster[key] ?: return@forEach
        val tombstone = previous.envelope.copy(payload = previous.envelope.payload + ("deleted" to "true"))
        if (send(record, tombstone)) {
          roster.remove(key)
          PopopxSyncJournal.bumpRosterOut()
        }
      }
    }

    private fun diffChat(chat: Chat, record: PopopxLinkedDesktop) {
      val apiId = chat.chatInfo.apiId ?: return
      val signatures = itemSignatures.getOrPut(chat.id) { HashMap() }
      var maxId = maxItemIds[chat.id] ?: 0L
      chat.chatItems.take(SCAN_WINDOW).forEach { item ->
        val signature = signatureOf(item)
        val previous = signatures[item.id]
        when {
          previous == null && item.id > maxId &&
            item.meta.itemTs.toEpochMilliseconds() >= startedAtMs -> {
            val text = textOf(item) ?: return@forEach
            val envelope = PopopxDeviceSyncWire.Envelope(
              PopopxDeviceSyncWire.Kind.MESSAGE,
              "m${apiId}-${item.id}",
              buildMap {
                put("chat", apiId.toString())
                put("msg", item.id.toString())
                put("ts", item.meta.itemTs.toEpochMilliseconds().toString())
                put("text", text)
                put("dir", if (item.chatDir.sent) "snd" else "rcv")
                (item.chatDir as? CIDirection.GroupRcv)?.groupMember?.memberId?.let { put("author", it) }
              },
            )
            // An item that just arrived from the desktop is model state too; mirroring it back
            // would ping-pong the same message forever.
            if (!PopopxDeviceSyncOps.consumeAppliedRemote(apiId, item.id, PopopxDeviceSyncWire.Kind.MESSAGE) &&
              send(record, envelope)
            ) PopopxSyncJournal.bumpMessageOut()
          }
          previous != null && previous != signature -> {
            if (signature.startsWith("deleted|") && !previous.startsWith("deleted|")) {
              val envelope = PopopxDeviceSyncWire.Envelope(
                PopopxDeviceSyncWire.Kind.RECALL,
                "r${apiId}-${item.id}",
                mapOf(
                  "chat" to apiId.toString(),
                  "msg" to item.id.toString(),
                  "ts" to (
                    (item.meta.itemDeleted as? CIDeleted.Deleted)
                      ?.deletedTs?.toEpochMilliseconds()?.toString()
                      ?: Clock.System.now().toEpochMilliseconds().toString()
                    ),
                ),
              )
              if (!PopopxDeviceSyncOps.consumeAppliedRemote(apiId, item.id, PopopxDeviceSyncWire.Kind.RECALL) &&
                send(record, envelope)
              ) PopopxSyncJournal.bumpRecallOut()
            } else if (item.chatDir.sent && signature.startsWith("sndRcvd") && !previous.startsWith("sndRcvd")) {
              val envelope = PopopxDeviceSyncWire.Envelope(
                PopopxDeviceSyncWire.Kind.READ_RECEIPT,
                "rc${apiId}-${item.id}",
                mapOf("chat" to apiId.toString(), "msg" to item.id.toString()),
              )
              if (!PopopxDeviceSyncOps.consumeAppliedRemote(apiId, item.id, PopopxDeviceSyncWire.Kind.READ_RECEIPT) &&
                send(record, envelope)
              ) PopopxSyncJournal.bumpReceiptOut()
            }
          }
        }
        signatures[item.id] = signature
        if (item.id > maxId) maxId = item.id
      }
      maxItemIds[chat.id] = maxId
      if (signatures.size > SCAN_WINDOW * 2) {
        val newest = chat.chatItems.take(SCAN_WINDOW).map { it.id }.toHashSet()
        signatures.keys.retainAll(newest)
      }
    }

    private fun send(record: PopopxLinkedDesktop, envelope: PopopxDeviceSyncWire.Envelope): Boolean =
      PopopxPhoneSync.sendEnvelope(record, envelope)

    private fun signatureOf(envelope: PopopxDeviceSyncWire.Envelope): String =
      envelope.kind.name + "|" + envelope.payload.toSortedMap().entries.joinToString("|")

    private fun signatureOf(item: ChatItem): String {
      val receipt = when {
        item.meta.itemDeleted != null -> "deleted"
        item.chatDir.sent && item.meta.itemStatus is CIStatus.SndRcvd -> "sndRcvd"
        else -> "plain"
      }
      return "$receipt|${item.meta.itemTs.toEpochMilliseconds()}"
    }

    private fun textOf(item: ChatItem): String? =
      (item.content as? CIContent.SndMsgContent)?.msgContent?.text
        ?: (item.content as? CIContent.RcvMsgContent)?.msgContent?.text

    companion object {
      const val SCAN_WINDOW = 300
    }
  }
}

/** The confirmation bus: scanner/paste/deep-link land here and App() renders the card. */
object PopopxLinkDeviceRequests {
  var pending by mutableStateOf<PopopxLinkOffer?>(null)
}
