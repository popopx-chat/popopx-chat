package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxInheritedEntitlement
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxSyncedVoucher
import chat.popopx.common.commerce.PopopxVoucherState
import chat.popopx.common.eco.PopopxEcoSessionStore
import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDeleted
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactAddressPlan
import chat.popopx.common.model.ConnectionPlan
import chat.popopx.common.model.CreatedConnLink
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.GroupLinkPlan
import chat.popopx.common.model.GroupMember
import chat.popopx.common.model.GroupMemberCategory
import chat.popopx.common.model.GroupMemberRole
import chat.popopx.common.model.GroupMemberSettings
import chat.popopx.common.model.GroupMemberStatus
import chat.popopx.common.model.InvitationLinkPlan
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.PlanResolveMode
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.preferencesDir
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.desktop.health.PopopxHealthBriefStore
import chat.popopx.res.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * PPXSYNC1 device-sync engine.
 *
 * Envelopes are `PPXSYNC1|<kind>|<id>|urlencoded(k=v&…)`. The phone sends them to the Mac's sync
 * UDP port (announced as `sync=` in the link offer); the Mac answers roster snapshots in the same
 * format to the socket the phone linked from. Roster-like kinds are journaled and diffed against
 * the local address book — the Mac's rosters are server-authoritative, so importing a phone row
 * never rewrites a chat. Chat-plane kinds (MESSAGE / READ_RECEIPT / RECALL) are applied through the
 * same ChatsContext entry points the SMP receive path uses. HISTORY_SNAPSHOT is AES-GCM sealed with
 * the one-time pairing token (persisted in the login Keychain) and is applied message-by-message.
 *
 * The iOS client has no PPXSYNC1 sender yet; the transport is exercised here by the loopback
 * self-test and by any future phone that speaks this document.
 */
object PopopxDeviceSync {
  /** How long the bounded wait watches for the chat an `apiConnect` answered with (see [connectAndBind]). */
  private const val AUTO_LINK_WAIT_MS = 5_000L

  enum class Kind {
    CONTACTS_SNAPSHOT,
    GROUPS_SNAPSHOT,
    CHANNELS_SNAPSHOT,
    SERVICE_ACCOUNTS_SNAPSHOT,
    PROFILE_SNAPSHOT,
    MESSAGE,
    READ_RECEIPT,
    RECALL,
    HISTORY_SNAPSHOT,

    /**
     * The phone's commerce entitlement, sealed with the pairing token: `phase`, `tier`, `expiresAtMs`,
     * `creditsBalance`, `updatedAtMs`. Kept after [HISTORY_SNAPSHOT] rather than next to the profile so the
     * envelope order of every older kind is untouched.
     */
    ENTITLEMENT_SNAPSHOT,
    REVOKE,

    /**
     * The phone's daily health brief, sealed like [ENTITLEMENT_SNAPSHOT]: `day`, `steps`,
     * `restingHeartRate`, `sleepMinutes`, `updatedAtMs`. Appended after [REVOKE] so every older
     * envelope keeps its position.
     */
    HEALTH_SNAPSHOT,

    /**
     * The phone's gift-card ledger, sealed like [ENTITLEMENT_SNAPSHOT]: `updatedAtMs` and a `cards`
     * array of `{id, period|credits, state, mintedAtMs, transactionId?, redeemedAtMs?}`. Appended at
     * the end so every older kind keeps its wire position. Held by the phase-two gate: gift cards are
     * the phone's account assets, and the initial authorization must not import them.
     */
    GIFT_CARDS_SNAPSHOT,
  }

  data class Envelope(val kind: Kind, val id: String, val payload: Map<String, String>)

  /** The phone's address-book families. */
  fun Kind.isRoster(): Boolean = this == Kind.CONTACTS_SNAPSHOT || this == Kind.GROUPS_SNAPSHOT ||
    this == Kind.CHANNELS_SNAPSHOT || this == Kind.SERVICE_ACCOUNTS_SNAPSHOT

  /** Chat content: held by the same phase-two gate, so nothing is mirrored before the session lands. */
  fun Kind.isChatPlane(): Boolean = this == Kind.MESSAGE || this == Kind.READ_RECEIPT ||
    this == Kind.RECALL || this == Kind.HISTORY_SNAPSHOT

  /**
   * Everything the three-step gate must not import before the phone session connects: rosters,
   * chat content, the phone's gift-card ledger (account assets) and — since the gate became a
   * user-selection flow — the identity, commerce and health frames too. The step-one scan binds
   * the Mac only; even the profile lands at step three, after the account is picked, so it can
   * hot-update the profile the selector created. [Kind.REVOKE] alone stays on the live path: an
   * access revocation is a security action, not imported data.
   */
  fun Kind.isGatedByPhaseTwo(): Boolean = isRoster() || isChatPlane() ||
    this == Kind.PROFILE_SNAPSHOT || this == Kind.ENTITLEMENT_SNAPSHOT ||
    this == Kind.HEALTH_SNAPSHOT || this == Kind.GIFT_CARDS_SNAPSHOT

  private val json = Json { ignoreUnknownKeys = true }

  fun encode(envelope: Envelope): String {
    fun q(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)
    val body = envelope.payload.entries.joinToString("&") { "${q(it.key)}=${q(it.value)}" }
    return "PPXSYNC1|${envelope.kind.name}|${q(envelope.id)}|$body"
  }

  fun decode(text: String): Envelope? {
    val parts = text.split('|', limit = 4)
    if (parts.size != 4 || parts[0] != "PPXSYNC1") return null
    val kind = runCatching { Kind.valueOf(parts[1]) }.getOrNull() ?: return null
    val id = runCatching { URLDecoder.decode(parts[2], StandardCharsets.UTF_8) }.getOrNull() ?: return null
    val payload = parts[3].split('&').filter { it.isNotEmpty() }.mapNotNull { pair ->
      val kv = pair.split('=', limit = 2)
      if (kv.size != 2) null
      else runCatching {
        URLDecoder.decode(kv[0], StandardCharsets.UTF_8) to URLDecoder.decode(kv[1], StandardCharsets.UTF_8)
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

  // ---------------------------------------------------------------- export

  /** Real roster rows from the live model: contacts, groups, channels and service accounts. */
  fun exportRoster(): List<Envelope> {
    val out = ArrayList<Envelope>()
    chatModel.chats.value.forEach { chat ->
      when (val info = chat.chatInfo) {
        is ChatInfo.Direct -> {
          val contact = info.contact
          if (contact.isContactCard) return@forEach
          val kind = if (PopopxEcoSessionStore.hasSession(contact.contactId)) {
            Kind.SERVICE_ACCOUNTS_SNAPSHOT
          } else {
            Kind.CONTACTS_SNAPSHOT
          }
          out.add(
            Envelope(kind, "c${contact.contactId}", mapOf(
              "id" to contact.contactId.toString(),
              "name" to contact.localDisplayName,
              "full" to contact.profile.fullName,
              "active" to contact.active.toString(),
              "deleted" to contact.chatDeleted.toString(),
            ))
          )
        }
        is ChatInfo.Group -> {
          val g = info.groupInfo
          val kind = if (g.isChannel) Kind.CHANNELS_SNAPSHOT else Kind.GROUPS_SNAPSHOT
          out.add(
            Envelope(kind, "g${g.groupId}", mapOf(
              "id" to g.groupId.toString(),
              "name" to g.localDisplayName,
              "business" to (g.businessChat != null).toString(),
              "deleted" to info.chatDeleted.toString(),
            ))
          )
        }
        else -> Unit
      }
    }
    return out
  }

  /**
   * Text-message snapshot sealed with the pairing token. Only locally cached items are exported —
   * the desktop does not page every chat just to mirror it back.
   */
  fun exportHistory(token: String, perChatLimit: Int = 200): Envelope? {
    val messages = buildJsonArray {
      chatModel.chats.value.forEach { chat ->
        val apiId = chat.chatInfo.apiId ?: return@forEach
        chat.chatItems.asReversed().take(perChatLimit).forEach { item ->
          val text = (item.content as? CIContent.SndMsgContent)?.msgContent?.text
            ?: (item.content as? CIContent.RcvMsgContent)?.msgContent?.text
            ?: return@forEach
          add(buildJsonObject {
            put("chat", JsonPrimitive(apiId))
            put("msg", JsonPrimitive(item.id))
            put("ts", JsonPrimitive(item.meta.itemTs.toEpochMilliseconds()))
            put("text", JsonPrimitive(text))
            put("dir", JsonPrimitive(if (item.chatDir.sent) "snd" else "rcv"))
          })
        }
      }
    }
    if (messages.isEmpty()) return null
    val wrapped = buildJsonObject { put("messages", messages) }.toString().toByteArray(StandardCharsets.UTF_8)
    val (sealed, iv) = sealSnapshot(wrapped, token)
    val b64 = Base64.getUrlEncoder().withoutPadding()
    return Envelope(Kind.HISTORY_SNAPSHOT, "history-${Clock.System.now().toEpochMilliseconds()}", mapOf(
      "alg" to "AES-GCM",
      "iv" to b64.encodeToString(iv),
      "data" to b64.encodeToString(sealed),
    ))
  }

  // ---------------------------------------------------------------- import

  /** Entry point used by the listener. Safe to call from any dispatcher. */
  suspend fun apply(text: String): String {
    val envelope = decode(text) ?: return generalGetString(MR.strings.shell_ds_bad_envelope)
    if (DesktopPairingStore.record == null) return generalGetString(MR.strings.shell_ds_not_linked)
    // Phase-one gate: the initial scan only binds this Mac to the phone. Roster and chat-plane
    // frames wait for the phone's devices-QR session ("Use from desktop"); held frames reach
    // neither the stores nor the journal's counters until [authorizeDeviceSession] replays them.
    // holdFrame answers atomically: true = held, false = the session is already authorized and
    // the frame must go live (a check-then-hold here could strand it unreplayed).
    if (envelope.kind.isGatedByPhaseTwo() && DesktopLinkSync.holdFrame(envelope)) {
      val held = generalGetString(MR.strings.shell_ds_sync_held)
      DesktopSyncJournal.record(held)
      return held
    }
    return applyEnvelope(envelope)
  }

  /** One frame through the live path: stage note, dispatch, journal record. */
  private suspend fun applyEnvelope(envelope: Envelope): String {
    DesktopLinkSync.noteEnvelope(envelope.kind)
    val note = try {
      dispatch(envelope)
    } catch (e: Throwable) {
      Log.e(TAG, "device sync apply ${envelope.kind}: ${e.message}")
      generalGetString(MR.strings.shell_ds_apply_failed).format(e.message ?: "")
    }
    DesktopSyncJournal.record(note)
    return note
  }

  private suspend fun dispatch(envelope: Envelope): String = when (envelope.kind) {
    Kind.CONTACTS_SNAPSHOT, Kind.GROUPS_SNAPSHOT, Kind.CHANNELS_SNAPSHOT, Kind.SERVICE_ACCOUNTS_SNAPSHOT ->
      applyRoster(envelope)
    Kind.PROFILE_SNAPSHOT -> applyProfile(envelope)
    Kind.MESSAGE -> applyMessage(envelope)
    Kind.READ_RECEIPT -> applyReceipt(envelope)
    Kind.RECALL -> applyRecall(envelope)
    Kind.HISTORY_SNAPSHOT -> applyHistory(envelope)
    Kind.ENTITLEMENT_SNAPSHOT -> applyEntitlement(envelope)
    Kind.HEALTH_SNAPSHOT -> applyHealth(envelope)
    Kind.GIFT_CARDS_SNAPSHOT -> applyGiftCards(envelope)
    Kind.REVOKE -> {
      // Same authentication as the PPX-REVOKE datagram: an unauthenticated LAN peer must not
      // be able to lock this Mac. The token is the one-time pairing secret in the login Keychain.
      val stored = PairingKeychain.read(DesktopPairingStore.SYNC_TOKEN_ACCOUNT)
      if (stored == null || envelope.payload["token"] != stored) {
        generalGetString(MR.strings.shell_ds_recall_token)
      } else {
        DesktopPairingStore.clear(locked = true)
        withContext(Dispatchers.Main) {
          PopopxBadgeManager.shared.clearInherited()
          PopopxCreditsManager.shared.clearInheritanceWatermark()
          // The phone's gift cards die with the link; rows this Mac minted are its own and stay.
          PopopxP2PVoucherVault.shared.clearInherited()
        }
        DesktopSyncListener.stop()
        generalGetString(MR.strings.shell_ds_locked)
      }
    }
  }

  /**
   * The phone authorized a desktop session — it scanned this Mac's Devices QR and "Use from
   * desktop" connected ([chatModel].currentRemoteHost). Everything held during phase one is
   * replayed through the live path now, roster and chat-plane frames alike; frames landing from
   * here on apply directly. Live frames may overtake the flush for the same `(kind, id)`; the
   * phone's next push merges over the stale row.
   */
  suspend fun authorizeDeviceSession() {
    val held = DesktopLinkSync.authorizeSession()
    // The confirmation survives restarts: a relaunch after the phone's "Use from desktop" session
    // goes straight to the workbench, while an unconfirmed record sends the user back to the gate.
    DesktopPairingStore.markSessionConfirmed()
    held.forEach { envelope -> applyEnvelope(envelope) }
    Log.i(TAG, "device sync: phase-two session authorized, released ${held.size} held frame(s)")
  }

  private fun applyRoster(envelope: Envelope): String {
    val kindLabel = when (envelope.kind) {
      Kind.CONTACTS_SNAPSHOT -> generalGetString(MR.strings.chat_list_contacts)
      Kind.GROUPS_SNAPSHOT -> generalGetString(MR.strings.chat_list_groups)
      Kind.CHANNELS_SNAPSHOT -> generalGetString(MR.strings.chat_list_channels)
      else -> generalGetString(MR.strings.shell_ds_kind_services)
    }
    val payload = envelope.payload + routePayloadFields(envelope.payload)
    val remoteId = payload["id"]?.toLongOrNull()
    val local = remoteId != null && chatModel.chats.value.any { it.chatInfo.apiId == remoteId }
    DesktopSyncJournal.bumpRoster(remote = !local)
    // The row is durable from here on: merged by (kind, id) into desktop-linked-roster.json, so a
    // Mac restart still lists the phone's roster and the lists observing it refresh this frame.
    val imported = PopopxLinkedRoster.ingest(envelope.kind, payload)
    if (imported) scheduleAutoLink(envelope.kind, payload["id"].orEmpty())
    val presence = generalGetString(if (local) MR.strings.shell_ds_roster_present else MR.strings.shell_ds_roster_missing)
    return generalGetString(
      if (imported) MR.strings.shell_ds_roster_note_imported else MR.strings.shell_ds_roster_note
    ).format(kindLabel, payload["name"] ?: envelope.id, presence)
  }

  /**
   * The extended roster contract seals routing under `route`: a JSON-string wrapper of `alg`/`iv`/`data`,
   * AES-GCM under the pairing token — the same key and layout every snapshot uses. `data` opens to
   * `{"link"/"glink", "agent", "connid", …, "members":[…]}`. The row store consumes plain `address`
   * and `members`, so an openable blob is folded into the payload here; a blob this Mac cannot open
   * (older sender, locked Mac, rotated token) leaves the row exactly as its base keys sent it.
   */
  internal fun routePayloadFields(payload: Map<String, String>): Map<String, String> {
    val wrapper = payload["route"]?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
    val token = PairingKeychain.read(DesktopPairingStore.SYNC_TOKEN_ACCOUNT) ?: return emptyMap()
    val parsed = runCatching { json.parseToJsonElement(wrapper) as? JsonObject }.getOrNull() ?: return emptyMap()
    val b64 = Base64.getUrlDecoder()
    val data = parsed["data"]?.jsonPrimitiveSafe()?.contentOrNull?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return emptyMap()
    val iv = parsed["iv"]?.jsonPrimitiveSafe()?.contentOrNull?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return emptyMap()
    val plain = openSnapshot(data, iv, token) ?: return emptyMap()
    val route = runCatching { json.parseToJsonElement(String(plain, StandardCharsets.UTF_8)) as? JsonObject }
      .getOrNull() ?: return emptyMap()
    return routeFieldsFromJson(route)
  }

  /**
   * The store-facing fields of an opened route blob. `link` is a contact's one-way queue address,
   * `glink` a group's; members are reduced to the id/name pair the roster display reads — their
   * own routing links stay out of this Mac's roster file. Pure so tests drive the phone's shapes.
   */
  internal fun routeFieldsFromJson(route: JsonObject): Map<String, String> {
    fun s(key: String): String? =
      route[key]?.jsonPrimitiveSafe()?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val members = (route["members"] as? JsonArray)?.mapNotNull { element ->
      val member = element as? JsonObject ?: return@mapNotNull null
      val id = member["id"]?.jsonPrimitiveSafe()?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: return@mapNotNull null
      buildJsonObject {
        put("id", JsonPrimitive(id))
        member["name"]?.jsonPrimitiveSafe()?.contentOrNull?.takeIf { it.isNotBlank() }
          ?.let { put("name", JsonPrimitive(it)) }
      }
    }?.takeIf { it.isNotEmpty() }
    return buildMap {
      (s("link") ?: s("glink"))?.let { put("address", it) }
      members?.let { put("members", JsonArray(it).toString()) }
    }
  }

  /**
   * The phone's identity snapshot: stored for the silent completion (first run) and applied as a
   * hot update when the Mac is already signed in. A bare name is enough — avatar and bio are
   * optional so older senders keep working.
   */
  private suspend fun applyProfile(envelope: Envelope): String = withContext(Dispatchers.Main) {
    val snap = DesktopLinkSync.PhoneProfileSnapshot.fromPayload(envelope.payload)
      ?: return@withContext generalGetString(MR.strings.shell_ds_bad_envelope)
    DesktopLinkSync.noteSnapshot(snap)
    DesktopLinkSync.applySnapshotToCurrentUser(snap)
    generalGetString(MR.strings.shell_sync_profile_imported).format(snap.displayName)
  }

  private suspend fun applyMessage(envelope: Envelope): String = withContext(Dispatchers.Main) {
    val chatId = envelope.payload["chat"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_msg_no_chat)
    val msgId = envelope.payload["msg"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_msg_no_msg)
    // The row rides the extended contract (media metadata, quotes, receipts, tombstones); a sender that
    // only ever speaks the original text shape still parses, as a plain text row.
    val row = SyncMessageRow.fromPayload(envelope.payload)
      ?: return@withContext generalGetString(MR.strings.shell_ds_msg_no_msg)
    val chat = resolveSyncedChat(chatId) ?: return@withContext generalGetString(MR.strings.shell_ds_msg_no_chat_item)
    if (chatItemKnown(chat, msgId)) return@withContext generalGetString(MR.strings.shell_ds_msg_duplicate)
    val info = chat.chatInfo
    val direction = when (info) {
      is ChatInfo.Direct -> if (row.sent) CIDirection.DirectSnd() else CIDirection.DirectRcv()
      is ChatInfo.Group -> when {
        info.groupInfo.isChannel -> if (row.sent) CIDirection.GroupSnd() else CIDirection.ChannelRcv()
        row.sent -> CIDirection.GroupSnd()
        else -> {
          val author = resolveGroupAuthor(info.groupInfo, chat, envelope.payload["author"])
            ?: return@withContext generalGetString(MR.strings.shell_ds_msg_bad_member)
          CIDirection.GroupRcv(author)
        }
      }
      else -> return@withContext generalGetString(MR.strings.shell_ds_msg_unsupported)
    }
    chatModel.chatsContext.addChatItem(null, info, buildSyncedChatItem(row, direction))
    DesktopSyncJournal.noteMessageApplied()
    generalGetString(MR.strings.shell_ds_msg_mirrored).format(chat.chatInfo.chatViewName)
  }

  private suspend fun applyReceipt(envelope: Envelope): String = withContext(Dispatchers.Main) {
    val chatId = envelope.payload["chat"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_rcpt_no_chat)
    val msgId = envelope.payload["msg"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_rcpt_no_msg)
    val chat = resolveSyncedChat(chatId) ?: return@withContext generalGetString(MR.strings.shell_ds_rcpt_no_chat_item)
    val item = findItem(chat, msgId) ?: return@withContext generalGetString(MR.strings.shell_ds_rcpt_no_item)
    val updated = item.copy(
      meta = item.meta.copy(
        itemStatus = if (item.chatDir.sent) {
          CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
        } else {
          CIStatus.RcvRead()
        }
      )
    )
    chatModel.chatsContext.upsertChatItem(null, chat.chatInfo, updated)
    DesktopSyncJournal.bumpReceipt()
    generalGetString(MR.strings.shell_ds_receipt).format(chat.chatInfo.chatViewName)
  }

  private suspend fun applyRecall(envelope: Envelope): String = withContext(Dispatchers.Main) {
    val chatId = envelope.payload["chat"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_recall_no_chat)
    val msgId = envelope.payload["msg"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_recall_no_msg)
    val chat = resolveSyncedChat(chatId) ?: return@withContext generalGetString(MR.strings.shell_ds_recall_no_chat_item)
    val item = findItem(chat, msgId) ?: return@withContext generalGetString(MR.strings.shell_ds_recall_no_item)
    val ts = envelope.payload["ts"]?.toLongOrNull() ?: Clock.System.now().toEpochMilliseconds()
    val updated = item.copy(meta = item.meta.copy(itemDeleted = CIDeleted.Deleted(Instant.fromEpochMilliseconds(ts))))
    chatModel.chatsContext.upsertChatItem(null, chat.chatInfo, updated)
    DesktopSyncJournal.bumpRecall()
    generalGetString(MR.strings.shell_ds_recall).format(chat.chatInfo.chatViewName)
  }

  private suspend fun applyHistory(envelope: Envelope): String {
    val token = PairingKeychain.read(DesktopPairingStore.SYNC_TOKEN_ACCOUNT)
      ?: return generalGetString(MR.strings.shell_ds_hist_no_key)
    val b64 = Base64.getUrlDecoder()
    val data = envelope.payload["data"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_data)
    val iv = envelope.payload["iv"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_iv)
    val plain = openSnapshot(data, iv, token) ?: return generalGetString(MR.strings.shell_ds_hist_bad_auth)
    val obj = runCatching { json.parseToJsonElement(String(plain, StandardCharsets.UTF_8)) as? JsonObject }.getOrNull()
      ?: return generalGetString(MR.strings.shell_ds_hist_bad_json)
    val messages = obj["messages"] as? JsonArray ?: return generalGetString(MR.strings.shell_ds_hist_empty)
    var applied = 0
    withContext(Dispatchers.Main) {
      messages.forEach { element ->
        val m = element as? JsonObject ?: return@forEach
        val chatId = m["chat"]?.jsonPrimitiveSafe()?.longOrNull ?: return@forEach
        val msgId = m["msg"]?.jsonPrimitiveSafe()?.longOrNull ?: return@forEach
        // Full row contract: text, media metadata, quote excerpt, receipt and tombstone (a recalled row
        // lands as a tombstone and its plaintext is never re-exposed — buildSyncedChatItem drops it).
        val row = SyncMessageRow.fromJson(m) ?: return@forEach
        val chat = resolveSyncedChat(chatId) ?: return@forEach
        if (chatItemKnown(chat, msgId)) return@forEach
        // Never let an old history row replace a newer chat-list preview.
        val previewTs = chat.chatItems.lastOrNull()?.meta?.itemTs
        if (previewTs != null && Instant.fromEpochMilliseconds(row.ts) < previewTs) return@forEach
        val info = chat.chatInfo
        val direction = when (info) {
          is ChatInfo.Direct -> if (row.sent) CIDirection.DirectSnd() else CIDirection.DirectRcv()
          is ChatInfo.Group -> when {
            info.groupInfo.isChannel -> if (row.sent) CIDirection.GroupSnd() else CIDirection.ChannelRcv()
            row.sent -> CIDirection.GroupSnd()
            else -> {
              val author = resolveGroupAuthor(info.groupInfo, chat, m["author"]?.jsonPrimitiveSafe()?.contentOrNull)
                ?: return@forEach
              CIDirection.GroupRcv(author)
            }
          }
          else -> return@forEach
        }
        chatModel.chatsContext.addChatItem(null, info, buildSyncedChatItem(row, direction))
        applied++
      }
    }
    DesktopSyncJournal.bumpHistory(applied)
    return generalGetString(MR.strings.shell_ds_hist_imported).format(applied)
  }

  /**
   * The phone's sealed commerce entitlement (`PopopxDeviceSyncOps.swift:370-409`): same `alg`/`iv`/`data` shape
   * and the same SHA-256(token) AES-GCM key as the history snapshot, so the payload never travels plaintext.
   *
   * Acceptance is owned by [PopopxBadgeManager.inheritEntitlement] (strictly newer `updatedAtMs` wins), and the
   * credits balance is adopted only after that acceptance, with the same timestamp as its watermark. A dormant
   * frame is a real statement — it carries no expiry and clears the phone's lit state without touching this Mac's
   * own record.
   */
  private suspend fun applyEntitlement(envelope: Envelope): String {
    val token = PairingKeychain.read(DesktopPairingStore.SYNC_TOKEN_ACCOUNT)
      ?: return generalGetString(MR.strings.shell_ds_hist_no_key)
    val b64 = Base64.getUrlDecoder()
    val data = envelope.payload["data"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_data)
    val iv = envelope.payload["iv"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_iv)
    val plain = openSnapshot(data, iv, token) ?: return generalGetString(MR.strings.shell_ds_ent_bad_auth)
    val obj = runCatching { json.parseToJsonElement(String(plain, StandardCharsets.UTF_8)) as? JsonObject }.getOrNull()
      ?: return generalGetString(MR.strings.shell_ds_hist_bad_json)
    val incoming = parseInheritedEntitlement(obj) ?: return generalGetString(MR.strings.shell_ds_hist_bad_json)
    // Both adoptions run on the UI thread, in acceptance order: the badge row and the wallet row are
    // Compose state written here, and a snapshot must repaint an open status bar / Me page / wallet
    // detail in the same frame it arrives — no relaunch and no waiting for the next heartbeat.
    val accepted = withContext(Dispatchers.Main) {
      val ok = PopopxBadgeManager.shared.inheritEntitlement(incoming)
      if (ok) {
        PopopxCreditsManager.shared.reconcileInheritedBalance(
          incoming.creditsBalance,
          incoming.updatedAtMs,
          generalGetString(MR.strings.shell_ds_ent_credits_note),
        )
      }
      ok
    }
    if (!accepted) return generalGetString(MR.strings.shell_ds_ent_stale)
    val state = when {
      incoming.isActive -> generalGetString(MR.strings.shell_ds_ent_state_active)
      incoming.isTrial -> generalGetString(MR.strings.shell_ds_ent_state_trial)
      else -> generalGetString(MR.strings.shell_ds_ent_state_dormant)
    }
    return generalGetString(MR.strings.shell_ds_ent_inherited).format(state, incoming.creditsBalance)
  }

  /**
   * The phone's sealed entitlement payload, decoded. Pure so tests can drive the exact object the
   * phone seals into [PopopxInheritedEntitlement] without a Keychain token.
   */
  internal fun parseInheritedEntitlement(obj: JsonObject): PopopxInheritedEntitlement? {
    val phase = obj["phase"]?.jsonPrimitiveSafe()?.contentOrNull?.lowercase() ?: return null
    val tier = obj["tier"]?.jsonPrimitiveSafe()?.contentOrNull.orEmpty()
    val expiresAtMs = obj["expiresAtMs"]?.jsonPrimitiveSafe()?.longOrNull ?: 0L
    val creditsBalance = obj["creditsBalance"]?.jsonPrimitiveSafe()?.contentOrNull?.toIntOrNull() ?: 0
    val updatedAtMs = obj["updatedAtMs"]?.jsonPrimitiveSafe()?.longOrNull ?: return null
    return PopopxInheritedEntitlement(
      phaseWire = phase,
      tierWire = tier.takeIf { it.isNotEmpty() },
      expiresAtMs = expiresAtMs,
      creditsBalance = creditsBalance,
      updatedAtMs = updatedAtMs,
    )
  }

  /**
   * The phone's sealed daily health brief, same `alg`/`iv`/`data` shape and key as [applyEntitlement].
   * Metrics are filtered one field at a time by [PopopxHealthSnapshot.normalized]; the accepted day
   * is kept in [PopopxHealthBriefStore], which never leaves this Mac.
   */
  private fun applyHealth(envelope: Envelope): String {
    val token = PairingKeychain.read(DesktopPairingStore.SYNC_TOKEN_ACCOUNT)
      ?: return generalGetString(MR.strings.shell_ds_hist_no_key)
    val b64 = Base64.getUrlDecoder()
    val data = envelope.payload["data"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_data)
    val iv = envelope.payload["iv"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_iv)
    val plain = openSnapshot(data, iv, token) ?: return generalGetString(MR.strings.shell_ds_health_bad_auth)
    val snapshot = PopopxHealthSnapshot.fromJson(String(plain, StandardCharsets.UTF_8))
      ?: return generalGetString(MR.strings.shell_ds_health_bad_json)
    if (!PopopxHealthBriefStore.accept(snapshot)) return generalGetString(MR.strings.shell_ds_health_stale)
    DesktopSyncJournal.bumpHealth()
    return generalGetString(MR.strings.shell_ds_health_received).format(snapshot.day)
  }

  /**
   * The phone's sealed gift-card ledger, same `alg`/`iv`/`data` shape and SHA-256(token) key as
   * [applyEntitlement]. The v18 vault mirrors the rows as `imported = true`: display and state follow
   * the snapshot, but nothing here mints codes or flips a card — the code secret stayed on the phone.
   */
  private suspend fun applyGiftCards(envelope: Envelope): String {
    val token = PairingKeychain.read(DesktopPairingStore.SYNC_TOKEN_ACCOUNT)
      ?: return generalGetString(MR.strings.shell_ds_hist_no_key)
    val b64 = Base64.getUrlDecoder()
    val data = envelope.payload["data"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_data)
    val iv = envelope.payload["iv"]?.let { runCatching { b64.decode(it) }.getOrNull() }
      ?: return generalGetString(MR.strings.shell_ds_hist_no_iv)
    val plain = openSnapshot(data, iv, token) ?: return generalGetString(MR.strings.shell_ds_gifts_bad_auth)
    val (updatedAtMs, cards) = parseGiftSnapshot(String(plain, StandardCharsets.UTF_8))
      ?: return generalGetString(MR.strings.shell_ds_gifts_bad_json)
    // The import bumps the vault's observable revision on the UI thread, so a read-only card list
    // that is already open repaints in the same frame the phone's snapshot lands.
    val changed = withContext(Dispatchers.Main) {
      PopopxP2PVoucherVault.shared.importInherited(cards, updatedAtMs)
    }
    return when (changed) {
      null -> generalGetString(MR.strings.shell_ds_gifts_stale)
      -1 -> {
        Log.e(TAG, "device sync: gift-card snapshot could not be persisted")
        generalGetString(MR.strings.shell_ds_gifts_stale)
      }
      else -> generalGetString(MR.strings.shell_ds_gifts_imported).format(changed)
    }
  }

  /**
   * Root of the phone's sealed gift ledger. The iOS sender writes `{"updatedAtMs":…, "watermarkMs":…,
   * "vouchers":[…]}` (PopopxGiftCardsSnapshot); `cards` stays as the alias for senders built against
   * the earlier draft shape. A missing watermark or row array is a broken frame, not an empty wallet.
   */
  internal fun parseGiftSnapshot(text: String): Pair<Long, List<PopopxSyncedVoucher>>? {
    val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
    val updatedAtMs = obj["updatedAtMs"]?.jsonPrimitiveSafe()?.longOrNull ?: return null
    val rows = (obj["vouchers"] as? JsonArray) ?: (obj["cards"] as? JsonArray) ?: return null
    return updatedAtMs to rows.mapNotNull { (it as? JsonObject)?.let(::parseSyncedVoucher) }
  }

  /**
   * One card of the phone's snapshot. Pure so tests drive the exact object the phone seals. Field
   * aliases mirror the older senders that never had this frame; an unknown `state` drops the row
   * rather than guessing a lifecycle position.
   */
  internal fun parseSyncedVoucher(obj: JsonObject): PopopxSyncedVoucher? {
    fun s(key: String): String? = obj[key]?.jsonPrimitiveSafe()?.contentOrNull
    fun l(key: String): Long? = obj[key]?.jsonPrimitiveSafe()?.longOrNull
    val id = (s("id") ?: s("voucherId"))?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return null
    val state = when (s("state")?.lowercase()?.takeIf { it.isNotEmpty() }) {
      null, "unused" -> PopopxVoucherState.UNUSED
      "redeemed" -> PopopxVoucherState.REDEEMED
      "consumed" -> PopopxVoucherState.CONSUMED
      else -> return null
    }
    val periodDays = when (val period = s("period")?.lowercase()?.takeIf { it.isNotEmpty() }) {
      null -> l("periodDays")?.toInt()
      "m", "month", "monthly" -> 30
      "y", "year", "annual" -> 365
      else -> period.toIntOrNull()?.takeIf { it > 0 }
    }
    val credits = l("credits")?.toInt()
      ?: l("creditsAmount")?.toInt()
      ?: s("credits")?.toIntOrNull()
      ?: s("creditsAmount")?.toIntOrNull()
    return PopopxSyncedVoucher(
      voucherId = id,
      periodDays = periodDays,
      creditsAmount = credits,
      state = state,
      mintedAtMs = l("mintedAtMs") ?: 0L,
      transactionId = s("transactionId")?.takeIf { it.isNotBlank() },
      redeemedAtMs = l("redeemedAtMs"),
    )
  }

  /**
   * The local chat a phone-side chat id resolves to. Binding first: the auto-link bound the phone's
   * roster row to the local chat it created/joined, and after that binding the phone's database ids
   * and this Mac's ids are two different namespaces. The same-apiId match stays as the fallback for
   * rows that arrived before the extended contract (shared vaults hand out identical ids).
   */
  private fun resolveSyncedChat(phoneChatId: Long): Chat? {
    val bound = PopopxLinkedRoster.localChatIdFor(phoneChatId)
    if (bound != null) {
      chatModel.chats.value.firstOrNull { it.chatInfo.apiId == bound }?.let { return it }
    }
    return chatModel.chats.value.firstOrNull { it.chatInfo.apiId == phoneChatId }
  }

  /**
   * The author of a received group row: the real member when this Mac can list the group, otherwise
   * a display-only member synthesised from the phone roster's `members` map. The fallback keeps a
   * mirrored group row readable on a Mac that joined the group but has not yet received its member
   * list; it is never used to send or to resolve receipts (rendering reads only the profile fields).
   */
  private suspend fun resolveGroupAuthor(groupInfo: GroupInfo, chat: Chat, authorMemberId: String?): GroupMember? {
    resolveMember(groupInfo, authorMemberId)?.let { return it }
    val authorId = authorMemberId?.takeIf { it.isNotBlank() } ?: return null
    val roster = PopopxLinkedRoster.rows.firstOrNull {
      it.localChatId == groupInfo.apiId || (it.localChatId == null && it.id == groupInfo.apiId.toString())
    } ?: return null
    val name = roster.memberNames()[authorId]?.takeIf { it.isNotBlank() } ?: return null
    return groupInfo.membership.copy(
      memberId = authorId,
      memberRole = GroupMemberRole.Member,
      memberCategory = GroupMemberCategory.UserMember,
      memberStatus = GroupMemberStatus.MemConnected,
      memberSettings = GroupMemberSettings(showMessages = false),
      blockedByAdmin = false,
      localDisplayName = name,
      memberProfile = groupInfo.membership.memberProfile.copy(
        displayName = name,
        fullName = "",
        shortDescr = null,
        description = null,
        image = null,
        localAlias = "",
        contactLink = null,
      ),
      memberContactId = null,
      activeConn = null,
      supportChat = null,
      memberVerifiedCode = null,
    )
  }

  // ---------------------------------------------------------------- auto-link (extended roster)

  /** One auto-link at a time: a roster burst is a queue, not a stampede, and connecting is a core round-trip. */
  private val autoLinkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val autoLinkGate = Mutex()

  /**
   * Runs the phone-roster auto-connect at most once per row: only extended rows that carry a
   * connection address, are still listed, and have no binding yet. The address must look like a
   * real link; anything else is left to the click path so a malformed payload cannot spam dialogs.
   */
  private fun scheduleAutoLink(kind: Kind, id: String) {
    if (id.isBlank() || kind == Kind.SERVICE_ACCOUNTS_SNAPSHOT) return
    val row = PopopxLinkedRoster.rowFor(kind, id) ?: return
    if (!row.listed || row.localChatId != null || row.linkAttempted) return
    val address = row.address?.trim()?.takeIf { it.isNotEmpty() } ?: return
    if (!address.startsWith("simplex:/") && !address.startsWith("https://")) return
    autoLinkScope.launch {
      autoLinkGate.withLock { runAutoLink(kind, id, address) }
    }
  }

  private suspend fun runAutoLink(kind: Kind, id: String, address: String) {
    val row = PopopxLinkedRoster.rowFor(kind, id) ?: return
    val bound = try {
      withContext(Dispatchers.Main) { autoLinkOnce(kind, row, address) }
    } catch (e: Throwable) {
      Log.e(TAG, "auto-link $kind '$id': ${e.message}")
      false
    } finally {
      PopopxLinkedRoster.markLinkAttempted(kind, id)
    }
    DesktopSyncJournal.note(
      generalGetString(
        if (bound) MR.strings.shell_ds_autolink_connected else MR.strings.shell_ds_autolink_failed
      ).format(row.name)
    )
  }

  /**
   * One attempt. The connect plan answers "is this link already ours?" before any dialing, which is
   * also what keeps the shared-vault case quiet: a contact/group this Mac already has is bound, not
   * re-dialed, and [chatModel.controller.apiConnect]'s own alert paths are never reached for it.
   */
  private suspend fun autoLinkOnce(kind: Kind, row: PopopxLinkedRosterRow, address: String): Boolean {
    val plan = chatModel.controller.apiConnectPlan(
      null, address, PlanResolveMode.PRMUnknown, null, mutableStateOf(false),
    )?.connectionPlan
    return when (plan) {
      is ConnectionPlan.ContactAddress -> when (val p = plan.contactAddressPlan) {
        is ContactAddressPlan.Known -> bindContactChat(kind, row, p.contact)
        is ContactAddressPlan.ContactViaAddress -> bindContactChat(kind, row, p.contact)
        is ContactAddressPlan.ConnectingProhibit -> bindContactChat(kind, row, p.contact)
        is ContactAddressPlan.Ok -> connectAndBind(kind, row, address)
        else -> false
      }
      is ConnectionPlan.GroupLink -> when (val p = plan.groupLinkPlan) {
        is GroupLinkPlan.Known -> bindGroupChat(kind, row, p.groupInfo)
        is GroupLinkPlan.ConnectingProhibit -> p.groupInfo_?.let { bindGroupChat(kind, row, it) } ?: false
        is GroupLinkPlan.Ok -> connectAndBind(kind, row, address)
        else -> false
      }
      is ConnectionPlan.InvitationLink -> when (val p = plan.invitationLinkPlan) {
        is InvitationLinkPlan.Known -> bindContactChat(kind, row, p.contact)
        is InvitationLinkPlan.Connecting -> p.contact_?.let { bindContactChat(kind, row, it) } ?: false
        is InvitationLinkPlan.Ok -> connectAndBind(kind, row, address)
        else -> false
      }
      // A link the plan could not classify still gets the ordinary connect attempt below; every
      // long-form address the phone forwards classifies, so this is the short-link residue.
      null -> connectAndBind(kind, row, address)
      else -> false
    }
  }

  private suspend fun bindContactChat(kind: Kind, row: PopopxLinkedRosterRow, contact: Contact): Boolean {
    if (contact.isContactCard) return false
    if (chatModel.getContactChat(contact.contactId) == null) {
      chatModel.chatsContext.addChat(
        Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList())
      )
    }
    PopopxLinkedRoster.bindLocalChat(kind, row.id, contact.contactId)
    return true
  }

  private suspend fun bindGroupChat(kind: Kind, row: PopopxLinkedRosterRow, groupInfo: GroupInfo): Boolean {
    if (chatModel.getGroupChat(groupInfo.groupId) == null) {
      chatModel.chatsContext.addChat(
        Chat(remoteHostId = null, chatInfo = ChatInfo.Group(groupInfo, groupChatScope = null), chatItems = emptyList())
      )
    }
    PopopxLinkedRoster.bindLocalChat(kind, row.id, groupInfo.groupId)
    return true
  }

  /**
   * Dials the address and binds the chat that appears in answer. A contact address ends in a Direct
   * chat once the peer accepts (possibly minutes later — the bounded wait below only catches the
   * fast case; a slow acceptance stays unbound and the frame journal says "missing chat"), a group
   * link ends in a Group chat as soon as the relay answers. The diff against [before] is how the new
   * entity is identified: the core chooses the ids, not this file.
   */
  private suspend fun connectAndBind(kind: Kind, row: PopopxLinkedRosterRow, address: String): Boolean {
    val before = chatModel.chats.value.mapNotNull { it.chatInfo.apiId }.toSet()
    val pcc = chatModel.controller.apiConnect(null, incognito = false, CreatedConnLink(address, null))
    if (pcc != null) chatModel.chatsContext.updateContactConnection(null, pcc)
    val deadline = Clock.System.now().toEpochMilliseconds() + AUTO_LINK_WAIT_MS
    while (Clock.System.now().toEpochMilliseconds() < deadline) {
      val fresh = chatModel.chats.value.firstOrNull { chat ->
        val info = chat.chatInfo
        val apiId = info.apiId ?: return@firstOrNull false
        apiId !in before && when (info) {
          is ChatInfo.Direct -> !info.contact.isContactCard
          is ChatInfo.Group -> true
          else -> false
        }
      }
      val apiId = fresh?.chatInfo?.apiId
      if (apiId != null) {
        PopopxLinkedRoster.bindLocalChat(kind, row.id, apiId)
        return true
      }
      delay(250)
    }
    return false
  }

  private fun chatItemKnown(chat: Chat, msgId: Long): Boolean =    chat.chatItems.any { it.id == msgId } ||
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
}

/** What the sync channel has imported so far, surviving restarts in desktop-sync.json. */
object DesktopSyncJournal {
  /** Test seam: redirects reads/writes away from the live journal file. */
  internal var fileOverride: File? = null
  private val file: File get() = fileOverride ?: File(preferencesDir, "desktop-sync.json")
  private val json = Json { ignoreUnknownKeys = true }

  var envelopes by mutableStateOf(0)
    private set
  var rosterRows by mutableStateOf(0)
    private set
  var missingRosterRows by mutableStateOf(0)
    private set
  var appliedMessages by mutableStateOf(0)
    private set
  var appliedReceipts by mutableStateOf(0)
    private set
  var appliedRecalls by mutableStateOf(0)
    private set
  var historyMessages by mutableStateOf(0)
    private set
  var healthBriefs by mutableStateOf(0)
    private set
  var lastEnvelopeAtMs by mutableStateOf(0L)
    private set
  var lastNote by mutableStateOf("")
    private set

  init {
    runCatching {
      if (!file.exists()) return@runCatching
      val obj = json.parseToJsonElement(file.readText()) as? JsonObject ?: return@runCatching
      fun n(key: String) = obj[key]?.jsonPrimitiveSafe()?.contentOrNull?.toIntOrNull() ?: 0
      envelopes = n("envelopes")
      rosterRows = n("rosterRows")
      missingRosterRows = n("missingRosterRows")
      appliedMessages = n("appliedMessages")
      appliedReceipts = n("appliedReceipts")
      appliedRecalls = n("appliedRecalls")
      historyMessages = n("historyMessages")
      healthBriefs = n("healthBriefs")
      lastEnvelopeAtMs = obj["lastEnvelopeAtMs"]?.jsonPrimitiveSafe()?.longOrNull ?: 0L
      lastNote = obj["lastNote"]?.jsonPrimitiveSafe()?.contentOrNull ?: lastNote
    }
  }

  internal fun record(note: String) {
    envelopes += 1
    lastEnvelopeAtMs = System.currentTimeMillis()
    lastNote = note
    save()
  }

  /** A note about work that followed a frame (auto-link): it is not an envelope and must not bump the count. */
  internal fun note(text: String) {
    lastNote = text
    save()
  }

  internal fun bumpRoster(remote: Boolean) {
    rosterRows += 1
    if (remote) missingRosterRows += 1
    save()
  }

  internal fun bumpReceipt() { appliedReceipts += 1; save() }
  internal fun bumpRecall() { appliedRecalls += 1; save() }
  internal fun bumpHistory(applied: Int) { historyMessages += applied; save() }

  internal fun bumpHealth() { healthBriefs += 1; save() }

  internal fun noteMessageApplied() { appliedMessages += 1; save() }

  private fun save() {
    runCatching {
      preferencesDir.mkdirs()
      file.writeText(buildJsonObject {
        put("envelopes", JsonPrimitive(envelopes))
        put("rosterRows", JsonPrimitive(rosterRows))
        put("missingRosterRows", JsonPrimitive(missingRosterRows))
        put("appliedMessages", JsonPrimitive(appliedMessages))
        put("appliedReceipts", JsonPrimitive(appliedReceipts))
        put("appliedRecalls", JsonPrimitive(appliedRecalls))
        put("historyMessages", JsonPrimitive(historyMessages))
        put("healthBriefs", JsonPrimitive(healthBriefs))
        put("lastEnvelopeAtMs", JsonPrimitive(lastEnvelopeAtMs))
        put("lastNote", JsonPrimitive(lastNote))
      }.toString())
    }
  }
}

/**
 * The persistent LAN channel the phone talks to after linking. It binds once per app run on the
 * port announced in the link offer and accepts PPXSYNC1 envelopes and PPX-REVOKE datagrams.
 */
object DesktopSyncListener {
  private const val MAX_DATAGRAM = 65_507

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  @Volatile private var socket: DatagramSocket? = null
  @Volatile private var loop: Job? = null

  var running by mutableStateOf(false)
    private set
  var port by mutableStateOf(0)
    private set

  fun ensureStarted() {
    if (socket != null) return
    val desired = DesktopPairingStore.syncPort
    val bound = bind(desired) ?: bind(0) ?: run {
      DesktopSyncJournal.record(generalGetString(MR.strings.shell_ds_bind_failed))
      return
    }
    socket = bound
    port = bound.localPort
    DesktopPairingStore.setSyncPort(port)
    running = true
    loop = scope.launch {
      val buffer = ByteArray(MAX_DATAGRAM)
      while (isActive) {
        val active = socket ?: break
        val packet = DatagramPacket(buffer, buffer.size)
        try {
          active.receive(packet)
        } catch (e: Throwable) {
          if (isActive) Log.e(TAG, "sync listener receive: ${e.message}")
          break
        }
        val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
        when {
          text.startsWith("PPXSYNC1|") -> scope.launch { PopopxDeviceSync.apply(text) }
          text.startsWith("PPX-REVOKE ") -> handleRevoke(text)
          else -> Unit
        }
      }
    }
  }

  fun stop() {
    loop?.cancel()
    loop = null
    runCatching { socket?.close() }
    socket = null
    running = false
  }

  fun send(host: String, toPort: Int, text: String): Boolean = runCatching {
    val active = socket ?: return false
    val payload = text.toByteArray(StandardCharsets.UTF_8)
    if (payload.size > MAX_DATAGRAM) return false
    active.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), toPort))
    true
  }.getOrDefault(false)

  /** Pushes the local roster to the phone socket that just linked. */
  fun sendRoster(host: String, toPort: Int): Int {
    var sent = 0
    PopopxDeviceSync.exportRoster().forEach { envelope ->
      if (send(host, toPort, PopopxDeviceSync.encode(envelope))) sent++
    }
    return sent
  }

  /**
   * Loopback proof of the whole channel: one synthetic roster envelope travels UDP → decode →
   * journal. Roster rows are journal-only, so the self-test never touches a real chat.
   */
  fun runSelfTest(): Boolean {
    ensureStarted()
    if (!running || port == 0) return false
    val envelope = PopopxDeviceSync.Envelope(
      PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
      "selftest-${System.currentTimeMillis()}",
      mapOf("id" to "0", "name" to generalGetString(MR.strings.shell_ds_self_test_name), "active" to "true", "deleted" to "false"),
    )
    return send("127.0.0.1", port, PopopxDeviceSync.encode(envelope))
  }

  private suspend fun handleRevoke(text: String) {
    val parts = text.trim().split(' ')
    val token = parts.getOrNull(2) ?: return
    val stored = PairingKeychain.read(DesktopPairingStore.SYNC_TOKEN_ACCOUNT) ?: return
    if (token != stored) {
      DesktopSyncJournal.record(generalGetString(MR.strings.shell_ds_recall_channel_mismatch))
      return
    }
    DesktopPairingStore.clear(locked = true)
    // The phone's entitlement and gift cards die with the link. This Mac's own badge record and its
    // locally minted cards are NOT the phone's and stay.
    withContext(Dispatchers.Main) {
      PopopxBadgeManager.shared.clearInherited()
      PopopxCreditsManager.shared.clearInheritanceWatermark()
      PopopxP2PVoucherVault.shared.clearInherited()
    }
    stop()
    DesktopSyncJournal.record(generalGetString(MR.strings.shell_ds_recall_channel))
  }

  private fun bind(port: Int): DatagramSocket? = runCatching {
    DatagramSocket(port).apply { soTimeout = 0 }
  }.getOrNull()
}

private fun kotlinx.serialization.json.JsonElement?.jsonPrimitiveSafe(): JsonPrimitive? =
  if (this is JsonPrimitive) this else null
