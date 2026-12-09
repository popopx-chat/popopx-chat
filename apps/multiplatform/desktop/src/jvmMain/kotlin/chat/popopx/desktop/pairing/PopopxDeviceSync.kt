package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxInheritedEntitlement
import chat.popopx.common.eco.PopopxEcoSessionStore
import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDeleted
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.GroupMember
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
  }

  data class Envelope(val kind: Kind, val id: String, val payload: Map<String, String>)

  /** The phone's address-book families. */
  fun Kind.isRoster(): Boolean = this == Kind.CONTACTS_SNAPSHOT || this == Kind.GROUPS_SNAPSHOT ||
    this == Kind.CHANNELS_SNAPSHOT || this == Kind.SERVICE_ACCOUNTS_SNAPSHOT

  /** Chat content: held by the same phase-two gate, so nothing is mirrored before the session lands. */
  fun Kind.isChatPlane(): Boolean = this == Kind.MESSAGE || this == Kind.READ_RECEIPT ||
    this == Kind.RECALL || this == Kind.HISTORY_SNAPSHOT

  /**
   * Everything the initial authorization must not import: rosters and chat content. Identity
   * ([Kind.PROFILE_SNAPSHOT]) still lands during phase one, and commerce/health/revoke frames are
   * not chat data — they stay on the live path.
   */
  fun Kind.isGatedByPhaseTwo(): Boolean = isRoster() || isChatPlane()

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
    if (envelope.kind.isGatedByPhaseTwo() && !DesktopLinkSync.sessionSyncReady) {
      DesktopLinkSync.holdFrame(envelope)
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
    val remoteId = envelope.payload["id"]?.toLongOrNull()
    val local = remoteId != null && chatModel.chats.value.any { it.chatInfo.apiId == remoteId }
    DesktopSyncJournal.bumpRoster(remote = !local)
    // The row is durable from here on: merged by (kind, id) into desktop-linked-roster.json, so a
    // Mac restart still lists the phone's roster and the lists observing it refresh this frame.
    val imported = PopopxLinkedRoster.ingest(envelope.kind, envelope.payload)
    val presence = generalGetString(if (local) MR.strings.shell_ds_roster_present else MR.strings.shell_ds_roster_missing)
    return generalGetString(
      if (imported) MR.strings.shell_ds_roster_note_imported else MR.strings.shell_ds_roster_note
    ).format(kindLabel, envelope.payload["name"] ?: envelope.id, presence)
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
    val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId }
      ?: return@withContext generalGetString(MR.strings.shell_ds_msg_no_chat_item)
    if (chatItemKnown(chat, msgId)) return@withContext generalGetString(MR.strings.shell_ds_msg_duplicate)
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
            ?: return@withContext generalGetString(MR.strings.shell_ds_msg_bad_member)
          CIDirection.GroupRcv(author)
        }
      }
      else -> return@withContext generalGetString(MR.strings.shell_ds_msg_unsupported)
    }
    insertChatItem(info, direction, msgId, ts, text, sent)
    DesktopSyncJournal.noteMessageApplied()
    generalGetString(MR.strings.shell_ds_msg_mirrored).format(chat.chatInfo.chatViewName)
  }

  private suspend fun applyReceipt(envelope: Envelope): String = withContext(Dispatchers.Main) {
    val chatId = envelope.payload["chat"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_rcpt_no_chat)
    val msgId = envelope.payload["msg"]?.toLongOrNull() ?: return@withContext generalGetString(MR.strings.shell_ds_rcpt_no_msg)
    val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId }
      ?: return@withContext generalGetString(MR.strings.shell_ds_rcpt_no_chat_item)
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
    val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId }
      ?: return@withContext generalGetString(MR.strings.shell_ds_recall_no_chat_item)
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
        val chat = chatModel.chats.value.firstOrNull { it.chatInfo.apiId == chatId } ?: return@forEach
        if (chatItemKnown(chat, msgId)) return@forEach
        // Never let an old history row replace a newer chat-list preview.
        val previewTs = chat.chatItems.lastOrNull()?.meta?.itemTs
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
        insertChatItem(info, direction, msgId, ts, text, sent)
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
    val plain = openSnapshot(data, iv, token) ?: return generalGetString(MR.strings.shell_ds_hist_bad_auth)
    val obj = runCatching { json.parseToJsonElement(String(plain, StandardCharsets.UTF_8)) as? JsonObject }.getOrNull()
      ?: return generalGetString(MR.strings.shell_ds_hist_bad_json)
    val incoming = parseInheritedEntitlement(obj) ?: return generalGetString(MR.strings.shell_ds_hist_bad_json)
    val accepted = withContext(Dispatchers.Main) { PopopxBadgeManager.shared.inheritEntitlement(incoming) }
    if (!accepted) return generalGetString(MR.strings.shell_ds_ent_stale)
    PopopxCreditsManager.shared.reconcileInheritedBalance(
      incoming.creditsBalance,
      incoming.updatedAtMs,
      generalGetString(MR.strings.shell_ds_ent_credits_note),
    )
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
    val plain = openSnapshot(data, iv, token) ?: return generalGetString(MR.strings.shell_ds_hist_bad_auth)
    val snapshot = PopopxHealthSnapshot.fromJson(String(plain, StandardCharsets.UTF_8))
      ?: return generalGetString(MR.strings.shell_ds_health_bad_json)
    if (!PopopxHealthBriefStore.accept(snapshot)) return generalGetString(MR.strings.shell_ds_health_stale)
    DesktopSyncJournal.bumpHealth()
    return generalGetString(MR.strings.shell_ds_health_received).format(snapshot.day)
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
    // The phone's entitlement dies with the link. This Mac's own badge record is NOT the phone's and stays.
    withContext(Dispatchers.Main) {
      PopopxBadgeManager.shared.clearInherited()
      PopopxCreditsManager.shared.clearInheritanceWatermark()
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
