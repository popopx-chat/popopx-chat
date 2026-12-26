package chat.popopx.common.signal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.commerce.PopopxCommerceSignalGate
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCreditRedeemEnvelope
import chat.popopx.common.commerce.PopopxNodeVoucher
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxRedeemCode
import chat.popopx.common.commerce.PopopxRedeemEnvelope
import chat.popopx.common.commerce.PopopxVoucherState
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

// Ported from apps/ios/Shared/Features/BadgeCredits/PopopxSilentSignalingRouter.swift.
//
// The single entry and exit for invisible signalling. Invisibility is achieved by three layers
// (router header:6-21), and this package owns two of them: the after-landing deletion (transport
// INTERNAL delete) and the machine-line bookkeeping. Render suppression lives in the UI layer,
// which must consult `PopopxSysMarker.isSignalText` at the three sites the header names — the
// conversation row, the chat-list preview, and the notification banner (the banner needs its own
// gate because it fires synchronously before the delete, header:13).
//
// The third honest leftover, ported rather than polished away (header:17-21): INTERNAL delete only
// removes THIS device's copy — the peer keeps the message — and a side running a different client
// does not recognise `::popopx_sys::` and shows it as ordinary text. Fixing that is a host-protocol
// change, out of scope here.
//
// What is NOT ported into this class, by deliberate seam rather than omission:
// * grant encode/decode and signature verification (router:727-757) — commerce, reached through
//   [PopopxSignalPayloadGate];
// * redeem-code decode (`PPX1-`/`PPXC1-`, router:416-455) — commerce; the entry points here
//   ([startExternalRedeem], [startExternalCreditRedeem]) take what the decoded envelope already
//   holds, because a code that fails its signature check must never reach the transport. The
//   GIVER-side mint ([mintCode], [mintCreditCode], router:471-522) IS here: its first step is this
//   class's own one-time connection ([createEphemeralInvite]), and the envelope, signature and code
//   text it wraps are the commerce package's;
// * the card human-lines (`PopopxCommerceCardText`, router:786-818) — commerce, passed in as text.
//   [sendGiftCard]/[sendCreditGiftCard] therefore take the finished card, not the payload.

/** What the router did with one inbound frame, named at every decision point of router:188-253. */
sealed class PopopxInboundVerdict {
  /** Router:190 — notes, contact requests, channels-as-such carry no signalling at all. */
  data object NotAConversation : PopopxInboundVerdict()

  /** Router:191 — hostile or non-signalling text; every parse rejection names its own reason. */
  data class NotASignal(val reason: PopopxSignalParseResult.NotSignal) : PopopxInboundVerdict()

  /** Router:192 — a legal frame of a kind that has no business in a group, dropped before dispatch. */
  data class RefusedInGroup(val kind: PopopxSignalKind) : PopopxInboundVerdict()

  /** Router:318-321, :353-356 — an ACK with no matching initiation: dropped, and NOT deleted. */
  data class AckWithoutInitiation(val kind: PopopxSignalKind, val voucherId: String) : PopopxInboundVerdict()

  /** Router:244-251 family: the gate said "drop the whole thing", row included or not by its own rule. */
  data class Dropped(val kind: PopopxSignalKind) : PopopxInboundVerdict()

  data class Handled(
    val kind: PopopxSignalKind,
    val disposition: PopopxSignalDisposition,
    /** Whether the INTERNAL delete of this device's row was accepted by the host. */
    val rowDeleted: Boolean,
    /** Only set by [PopopxSignalDisposition.AnswerRequest]: whether the grant ACK went out. */
    val ackDelivered: Boolean? = null,
    /** Only set by [PopopxSignalDisposition.SettleAck]: whether the one-time contact was removed. */
    val contactDeleted: Boolean = false,
  ) : PopopxInboundVerdict()
}

class PopopxSilentSignalingRouter(
  private val transport: PopopxSilentTransport = PopopxSilentTransportAdapter(),
  private val payloadGate: PopopxSignalPayloadGate = PopopxSignalUnboundGate(),
  private val defaults: Settings = settings,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
  /**
   * The publish right of router:581-583, which on iOS reads `ChatModel`. This layer must not, so
   * the app layer answers "is this device's member record really an ACTIVE admin or above in that
   * channel" by computing [PopopxSilentSignalGate.mayPublishChannelThreshold] over its own model.
   * Unbound means "nobody may publish", the refusing direction.
   */
  private val channelAdminAt: (groupId: Long) -> Boolean = { false },
  /**
   * How long a pending REQ may wait for `contactConnected` before the leg counts as dead and is cleaned
   * up. iOS has no such timer (it leaves the pending connection to the host); the 2026-12-08 ruling
   * requires "完成或失败后清理", and a peer that never accepts is a failure with no event — this timer
   * is the only thing that ends it. Generous by design: the peer has to come online and accept.
   */
  private val connectTimeoutMs: Long = PopopxSilentSignalTimeouts.CONNECT_TIMEOUT_MS,
  /** The same bound for a REQ that went out and whose ACK never arrives. */
  private val ackTimeoutMs: Long = PopopxSilentSignalTimeouts.ACK_TIMEOUT_MS,
  /** The dispatcher the two timers run on; injected so a test can drive them deterministically. */
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
  /** The most recent redemption result, for the redemption panel to subscribe to (router:117-119). */
  var lastOutcome: PopopxRedemptionOutcome? = null
    private set

  /**
   * One-shot terminal listener for the silent external legs (the paste-a-code sheet installs it):
   * fires on completion, failure AND timeout with `isCredit` telling the two code families apart,
   * and clears itself so a second toast is impossible. In-conversation redemptions do not fire it —
   * their card reads `outcomesByVoucher`, and deleting a friend's chat is not part of that flow.
   */
  var onRedemptionSettled: ((voucherId: String, outcome: PopopxRedemptionOutcome, isCredit: Boolean) -> Unit)? = null

  /**
   * voucherId → that gift card's result, for the bubbles to subscribe to. Relying on [lastOutcome]
   * alone would cross wires: with one voucher in each of two chats, the later terminal state would
   * light up both cards at once (router:121-124). Not persisted, exactly as iOS.
   */
  var outcomesByVoucher: Map<String, PopopxRedemptionOutcome> by mutableStateOf(emptyMap())
    private set

  /** connId → the REQ waiting to be sent, persisted so a killed process can still run the flow (router:139-142). */
  private val pendingRequests = LinkedHashMap<Long, PopopxPendingRedeem>()

  /** contactId → the entry whose REQ went out and is waiting for its ACK; in memory only (router:143-145). */
  private val awaitingAcks = LinkedHashMap<Long, PopopxInflightRedeem>()

  /**
   * Guards every structural mutation of the two maps above. The timeout coroutines (added 2026-12-08)
   * make genuinely concurrent mutation possible for the first time — the send legs and the inbound
   * pipeline already ran from different contexts before that. [publishSnapshots] republishes the
   * immutable copies the non-suspend readers use, so a `LinkedHashMap` never crosses a thread boundary.
   */
  private val stateLock = Mutex()

  @Volatile private var pendingSnapshot: Map<Long, PopopxPendingRedeem> = emptyMap()
  @Volatile private var awaitingSnapshot: Map<Long, PopopxInflightRedeem> = emptyMap()

  /** Caller must hold [stateLock] or be on the single-threaded start-up path (see [loadIfNeeded]). */
  private fun publishSnapshots() {
    pendingSnapshot = pendingRequests.toMap()
    awaitingSnapshot = awaitingAcks.toMap()
  }

  /**
   * The voucher this device is waiting an ACK for in that chat, if any. Read by
   * [chat.popopx.common.commerce.PopopxCommerceSignalGate] BEFORE it spends a vault row: iOS matches the
   * initiation at router:318-321 before it records the grant, and the split between router and gate here would
   * otherwise let a third party's ACK flip this device's voucher before the router got to say it was nobody's.
   */
  fun awaitingVoucherId(chatId: Long): String? = awaitingSnapshot[chatId]?.voucherId

  /**
   * The pre-check the app layer's `contactConnected` handler runs BEFORE it inserts the contact row: a
   * connection that belongs to a pending redemption REQ answers true with both ids masked first, so the
   * temp contact row never flashes into the list even for one frame.
   */
  fun maskSilentConnectIfPending(connectionId: Long, contactId: Long): Boolean {
    loadIfNeeded()
    if (!pendingSnapshot.containsKey(connectionId)) return false
    PopopxSilentChatMask.maskConnection(connectionId)
    PopopxSilentChatMask.maskContact(contactId)
    return true
  }

  private val pendingStore = PopopxSignalPendingStore(defaults)
  private val tombstoneStore = PopopxSignalTombstoneStore(defaults)

  /**
   * Consumed ids, oldest first, capped at [PopopxSignalLimits.MAXIMUM_TOMBSTONES] by dropping from
   * the front. Written by [retireSilentIds] only (under [stateLock]); [loadIfNeeded] seeds them.
   */
  private val retiredContacts = LinkedHashSet<Long>()
  private val retiredConnections = LinkedHashSet<Long>()
  private var loaded = false
  private val loadLock = Any()
  private val tombstoneLock = Any()

  /**
   * Restore the persisted pending table once. Start-up only: the one non-suspend writer, justified
   * because every leg calls this before scheduling a timer, and no timer exists before a leg starts.
   * Restored connections are masked too — a process killed mid-leg must not show its pending row
   * after relaunch. The retired table is restored in the same pass, so a row a previous session
   * consumed stays hidden from the first frame of this one.
   */
  fun loadIfNeeded() {
    synchronized(loadLock) {
      if (loaded) return
      loaded = true
      pendingRequests.clear()
      pendingRequests.putAll(pendingStore.load())
      publishSnapshots()
      for (connectionId in pendingRequests.keys) PopopxSilentChatMask.maskConnection(connectionId)
      synchronized(tombstoneLock) {
        retiredContacts.clear()
        retiredContacts.addAll(tombstoneStore.loadContactIds())
        retiredConnections.clear()
        retiredConnections.addAll(tombstoneStore.loadConnectionIds())
        PopopxSilentChatMask.setRetired(retiredContacts.toSet(), retiredConnections.toSet())
      }
    }
  }

  /**
   * Persists anonymous blind-relay ids as tombstones immediately, even while a lease is still live.
   * The host mints/observes these ids off the UI thread and a process kill must not bring their rows
   * back on the next launch; the synchronous variant lets non-suspend host entry points retire ids
   * before returning.
   */
  fun retireAnonymousRelayIds(contactId: Long? = null, connectionId: Long? = null) {
    loadIfNeeded()
    retireSilentIdsSync(contactId, connectionId)
  }

  private fun savePendingRequests() = pendingStore.save(pendingSnapshot)

  /** Router:126-137. Both copies must be written in the same pass, or the panel and the card tell different stories. */
  private fun record(outcome: PopopxRedemptionOutcome, voucherId: String?) {
    lastOutcome = outcome
    if (voucherId == null) return
    // The ceiling exists only to stop unbounded growth. Anything still waiting for an ACK must
    // NEVER be cleared — those are the only entries that can still change. The filtered map is
    // then re-grown by the insert below, which is also how iOS behaves once the ceiling bites.
    if (outcomesByVoucher.size >= PopopxSignalLimits.MAXIMUM_OUTCOME_HISTORY) {
      val inflight = awaitingAcks.values.mapTo(HashSet()) { it.voucherId }
      outcomesByVoucher = outcomesByVoucher.filterKeys { it in inflight }
    }
    outcomesByVoucher = outcomesByVoucher + (voucherId to outcome)
  }

  // MARK: Mount point 1 · the recipient's connection is established (router:164-180)

  /**
   * Called from the app layer's `contactConnected` event for a connection this device may have a
   * pending REQ on. The event is precisely the signal that "the other side has already accepted":
   * before it, this side only has a PendingContactConnection that cannot carry a message
   * (router header:23-28), which is why the REQ hangs here and not at [startExternalRedeem].
   */
  suspend fun contactConnected(connectionId: Long, contactId: Long) {
    loadIfNeeded()
    val pending = stateLock.withLock {
      pendingRequests.remove(connectionId)?.also { publishSnapshots() }
    } ?: return
    savePendingRequests()
    // Masked at the earliest suspend-free moment of this leg; idempotent with the pre-check the CR
    // handler runs, and the reason an ordinary contact's event costs two map lookups and nothing else.
    PopopxSilentChatMask.maskConnection(connectionId)
    PopopxSilentChatMask.maskContact(contactId)
    // The two EXT REQ kinds are the only wires that can be pending here; the credit family answers
    // with a different ACK, and the settle listener needs to know which one this was.
    val isCredit = PopopxSysMarker.parse(pending.signalWire)?.kind == PopopxSignalKind.CREDIT_EXT_REDEEM_REQ
    stateLock.withLock {
      awaitingAcks[contactId] = PopopxInflightRedeem(
        pending.voucherId,
        deletesContactAfterAck = true,
        isCredit = isCredit,
        connectionId = connectionId,
      )
      publishSnapshots()
    }
    // The stored wire is replayed byte-for-byte and never re-assembled (router:762-767): these two
    // must be identical, and the voucher digest the giver checks is a digest of THIS string.
    val delivered = transport.send(
      contactId,
      isGroup = false,
      pending.signalWire,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
      ttlSeconds = PopopxSignalLimits.DEFAULT_TTL_SECONDS,
    )
    if (!delivered) {
      val owned = stateLock.withLock {
        awaitingAcks.remove(contactId)?.also { publishSnapshots() }
      }
      if (owned != null) {
        // Failure ends the leg: the temp contact and its pending row go, the ids unmask, and — per the
        // 2026-12-08 ruling that a failed redemption leaves no trace — the settle listener hears it.
        cleanupSilentLeg(contactId, owned)
        val outcome = PopopxRedemptionOutcome.Failed(PopopxSignalFailure.CONNECTION_UNAVAILABLE)
        record(outcome, pending.voucherId)
        notifySettled(owned, outcome)
      }
    } else {
      scheduleTimeout(ackTimeoutMs) { onAckTimeout(contactId) }
    }
  }

  // MARK: Mount point 2 · a message arrived (router:182-253)

  /**
   * The inbound pipeline: gate, then dispatch, then delete. Never throws on any input — every
   * hostile shape ends as a named verdict, and the payload gate is a consumer of already-parsed
   * text, not another parser. `memberId` only exists on group messages (router:188-189).
   */
  suspend fun observeIncoming(
    chatKind: PopopxSignalChatKind,
    chatId: Long,
    itemId: Long,
    text: String,
    memberId: Long? = null,
  ): PopopxInboundVerdict {
    val signal = when (val decision = PopopxSilentSignalGate.allowReceive(chatKind, text)) {
      is PopopxReceiveDecision.Allowed -> decision.signal
      PopopxReceiveDecision.NotAConversation -> return PopopxInboundVerdict.NotAConversation
      is PopopxReceiveDecision.RefusedInGroup -> return PopopxInboundVerdict.RefusedInGroup(decision.kind)
      is PopopxReceiveDecision.NotASignal -> return PopopxInboundVerdict.NotASignal(decision.reason)
    }
    // The parse instant is taken here, once, before any consumer sees the frame — see
    // [PopopxSignalInbound.receivedAtMs] for why that is the receipt's only timestamp.
    val inbound = PopopxSignalInbound(signal, chatId, itemId, memberId, chatKind, nowMs())
    return when (val disposition = payloadGate.consume(inbound)) {
      is PopopxSignalDisposition.DeleteRow ->
        PopopxInboundVerdict.Handled(signal.kind, disposition, rowDeleted = deleteRow(chatId, itemId))

      is PopopxSignalDisposition.AnswerRequest -> {
        // A REQ that reached here from a group was already refused by the receive gate, so this
        // answer always goes back to the direct chat (router:272-274, :300-302). The REQ row is
        // deleted only when the ACK went out: if it did not, the request stays visible to nobody
        // but its sender, and the voucher's state is the payload owner's to unwind.
        val ackDelivered = sendSignal(disposition.ackSignal, PopopxSignalTarget.Contact(chatId))
        PopopxInboundVerdict.Handled(
          signal.kind, disposition,
          rowDeleted = ackDelivered && deleteRow(chatId, itemId),
          ackDelivered = ackDelivered,
        )
      }

      is PopopxSignalDisposition.SettleAck -> {
        // Match-and-remove under the state lock; a mismatch (someone else's ACK) leaves the real entry
        // exactly where it was for its own ACK to find (router:318-321).
        val inflight = stateLock.withLock {
          val entry = awaitingAcks[chatId]
          if (entry == null || entry.voucherId != disposition.voucherId) {
            null
          } else {
            awaitingAcks.remove(chatId)
            publishSnapshots()
            entry
          }
        }
        if (inflight == null) {
          // Router:318-321: the whole thing is dropped and not even deleted — we do not clean up
          // somebody else's timeline. The entry that DOES exist stays untouched for its real ACK.
          return PopopxInboundVerdict.AckWithoutInitiation(signal.kind, disposition.voucherId)
        }
        record(disposition.outcome, disposition.voucherId)
        notifySettled(inflight, disposition.outcome)
        if (disposition.outcome is PopopxRedemptionOutcome.Failed) {
          // Router:323-326, :333-336, :370-373: a failed settle deletes nothing. Divergence stated
          // (2026-12-08 ruling "无论成功或失败…清理"): for the one-time leg the temp CONTACT is still
          // removed — it is this device's own leg, invisible to nobody, and leaving it behind is the
          // defect being fixed. The friend of an in-chat card is never touched.
          val contactDeleted = if (inflight.deletesContactAfterAck) {
            cleanupSilentLeg(chatId, inflight)
          } else {
            false
          }
          return PopopxInboundVerdict.Handled(signal.kind, disposition, rowDeleted = false, contactDeleted = contactDeleted)
        }
        // Order ported as measured (router:337-342, :375-378): delete the row, THEN drop the
        // one-time contact, and never notify — the peer already has the ACK, and "so-and-so
        // deleted you" would write this transaction back into both timelines.
        val rowDeleted = deleteRow(chatId, itemId)
        val contactDeleted = if (inflight.deletesContactAfterAck) {
          cleanupSilentLeg(chatId, inflight)
        } else {
          false
        }
        PopopxInboundVerdict.Handled(
          signal.kind, disposition,
          rowDeleted = rowDeleted,
          contactDeleted = contactDeleted,
        )
      }

      is PopopxSignalDisposition.DropWithoutDeleting -> PopopxInboundVerdict.Dropped(signal.kind)
    }
  }

  // MARK: Outbound · the redemption legs (router:381-522)

  /**
   * A one-time redemption through a `PPX1-…` code, once the commerce package has decoded and
   * signature-checked the envelope (the two guards at router:389-390 belong to the caller; nothing
   * reaches this method that already failed them). The connection is made `incognito = true`
   * (router:392) and the REQ is stored under the new connection id, awaiting `contactConnected`.
   */
  suspend fun startExternalRedeem(voucherId: String, inviteLink: String): PopopxRedemptionOutcome =
    startExternalLeg(voucherId, inviteLink, PopopxSignalKind.EXTERNAL_REDEEM_REQ)

  /** The `CREDIT_EXT_REDEEM_REQ` mirror (router:459-474). The two code families never cross. */
  suspend fun startExternalCreditRedeem(voucherId: String, inviteLink: String): PopopxRedemptionOutcome =
    startExternalLeg(voucherId, inviteLink, PopopxSignalKind.CREDIT_EXT_REDEEM_REQ)

  private suspend fun startExternalLeg(
    voucherId: String,
    inviteLink: String,
    kind: PopopxSignalKind,
  ): PopopxRedemptionOutcome {
    loadIfNeeded()
    val connectionId = transport.connect(incognito = true, connFullLink = inviteLink)
      ?: return failed(PopopxSignalFailure.CONNECTION_UNAVAILABLE)
    // The transport masks before it inserts its pending row; repeating it here keeps the desktop
    // transports (and the tests that drive them) on the same masking contract.
    PopopxSilentChatMask.maskConnection(connectionId)
    stateLock.withLock {
      pendingRequests[connectionId] = PopopxPendingRedeem(voucherId, PopopxSysMarker.wireString(kind, voucherId))
      publishSnapshots()
    }
    savePendingRequests()
    record(PopopxRedemptionOutcome.Initiated, voucherId)
    scheduleTimeout(connectTimeoutMs) { onConnectTimeout(connectionId) }
    return PopopxRedemptionOutcome.Initiated
  }

  /**
   * An in-conversation gift card (router:405-414): the contact already exists, the REQ goes
   * straight out, and after the ACK arrives the contact is NOT deleted — that is the friend itself.
   * Returning `Initiated` is not a successful redemption; the terminal state arrives with the ACK.
   */
  suspend fun redeemInChat(voucherId: String, contactId: Long): PopopxRedemptionOutcome =
    redeemInChatLeg(voucherId, contactId, PopopxSignalKind.CHAT_REDEEM_REQ)

  /** The `CREDIT_CHAT_REDEEM_REQ` mirror (router:477-486). */
  suspend fun redeemCreditInChat(voucherId: String, contactId: Long): PopopxRedemptionOutcome =
    redeemInChatLeg(voucherId, contactId, PopopxSignalKind.CREDIT_CHAT_REDEEM_REQ)

  private suspend fun redeemInChatLeg(voucherId: String, contactId: Long, kind: PopopxSignalKind): PopopxRedemptionOutcome {
    val target = PopopxSignalTarget.Contact(contactId)
    if (!sendSignal(PopopxSignal(kind, voucherId), target)) {
      return failed(PopopxSignalFailure.CONNECTION_UNAVAILABLE)
    }
    val isCredit = kind == PopopxSignalKind.CREDIT_CHAT_REDEEM_REQ
    stateLock.withLock {
      awaitingAcks[contactId] = PopopxInflightRedeem(voucherId, deletesContactAfterAck = false, isCredit = isCredit)
      publishSnapshots()
    }
    record(PopopxRedemptionOutcome.Initiated, voucherId)
    // An in-chat card whose ACK never arrives stops waiting too; its cleanup removes a book entry
    // only — the friend's contact is never deleted on this leg.
    scheduleTimeout(ackTimeoutMs) { onAckTimeout(contactId) }
    return PopopxRedemptionOutcome.Initiated
  }

  /**
   * Opens the fresh one-time connection a code mint needs (router:419-426, :492-495). Every mint
   * calls this: a link can only be accepted once, and reusing one opens the double-spend window
   * the vault's serial check exists to close. The envelope, signature and code text built on the
   * returned link are the commerce package's.
   */
  suspend fun createEphemeralInvite(): PopopxSignalInvite? = transport.addContact(incognito = true)

  // MARK: The giver-side mint and gift send (router:471-522, :536-541)

  /**
   * Mints one `PPX1-…` code for a badge voucher (router:471-504): a one-time SMP invite link + the
   * voucher number + the giver's signature + checksum. The only precondition is that the voucher is
   * already in the local vault — every mint, credit or Apple, writes it there first.
   *
   * Every call opens a fresh one-time connection, and that cost is necessary rather than decorative:
   * a link can only be accepted once, and reusing it reopens the double-spend window of "the second
   * person scans while the first has not redeemed". So regenerating a code yields a new nonce and a
   * new link, and the old code is void — the vault's `codeDigest` keeps only the newest copy.
   *
   * Returns null on every refusal and never throws: the sheet prints one sentence for all of them
   * (router:507-509).
   */
  suspend fun mintCode(voucher: PopopxNodeVoucher): String? {
    // A badge code signs a `period`, so a row without one has no business here: a compute-credit
    // card is minted by [mintCreditCode], and the two families (`PPX1-` / `PPXC1-`) never cross.
    if (voucher.state != PopopxVoucherState.UNUSED) return null
    val period = voucher.period ?: return null
    val link = createEphemeralInvite() ?: return null
    val publicKey = PopopxCommerceSignature.shared.localPublicKeyBase64URL()
    if (publicKey.isEmpty()) return null
    val seed = PopopxRedeemEnvelope(
      inviteLink = link.connFullLink,
      voucherId = voucher.voucherId,
      period = period,
      mintedAtMs = voucher.mintedAtMs,
      // 16 random bytes, so two codes for the same voucher are told apart (Models:270); it goes into
      // a public code text, never into key material.
      nonce = base64UrlEncode(randomBytes(16)),
      giverPublicKey = publicKey,
      signature = "",
    )
    // `canonicalBytes` does not cover the signature field, so signing the seed signs the final
    // envelope's preimage (`Models:275-276`).
    val signature = PopopxCommerceSignature.shared.signatureBase64URL(seed.canonicalBytes()) ?: return null
    val envelope = seed.copy(signature = signature)
    // One self-check before handing it out: verifying once now is cheaper than the other side
    // scanning and getting "signalling rejected", and the private key may have been swapped by the
    // clearing flow between two lines (router:496-502).
    if (!envelope.isSignatureValid) return null
    val code = PopopxRedeemCode.encode(envelope) ?: return null
    PopopxP2PVoucherVault.shared.recordCodeDigest(
      PopopxCommerceSignature.shortDigest(code),
      voucher.voucherId,
    )
    return code
  }

  /**
   * Mints one `PPXC1-…` code for a compute-credit gift card (router:520-571). Mirror of [mintCode]
   * one field apart: the credit envelope signs a `creditsAmount` instead of a `period`, so a badge
   * row (no amount) has no business here and returns null.
   */
  suspend fun mintCreditCode(voucher: PopopxNodeVoucher): String? {
    if (voucher.state != PopopxVoucherState.UNUSED) return null
    val creditsAmount = voucher.creditsAmount ?: return null
    val link = createEphemeralInvite() ?: return null
    val publicKey = PopopxCommerceSignature.shared.localPublicKeyBase64URL()
    if (publicKey.isEmpty()) return null
    val seed = PopopxCreditRedeemEnvelope(
      inviteLink = link.connFullLink,
      voucherId = voucher.voucherId,
      creditsAmount = creditsAmount,
      mintedAtMs = voucher.mintedAtMs,
      nonce = base64UrlEncode(randomBytes(16)),
      giverPublicKey = publicKey,
      signature = "",
    )
    val signature = PopopxCommerceSignature.shared.signatureBase64URL(seed.canonicalBytes()) ?: return null
    val envelope = seed.copy(signature = signature)
    if (!envelope.isSignatureValid) return null
    val code = PopopxRedeemCode.encodeCredit(envelope) ?: return null
    PopopxP2PVoucherVault.shared.recordCodeDigest(
      PopopxCommerceSignature.shortDigest(code),
      voucher.voucherId,
    )
    return code
  }

  /**
   * Sends a credit gift card into an existing conversation (router:576-580). The line the recipient
   * reads comes from the payload and from nowhere else: `note` is part of the signed bytes, so a
   * second copy supplied alongside is a sentence that can disagree with the signature — hence
   * [cardText] is built by the commerce seam and passed in whole, like the red packet and the
   * channel threshold above. Non-live, null TTL: a gift card is a normal chat row.
   */
  suspend fun sendCreditGiftCard(cardText: String, contactId: Long): Boolean =
    sendCreditGiftCardTracked(cardText, contactId) != null

  /** [sendCreditGiftCard] with the local row id, so the sender's sheet can scroll back to it. */
  suspend fun sendCreditGiftCardTracked(cardText: String, contactId: Long): PopopxSilentSendOutcome? =
    transport.sendTracked(
      contactId,
      isGroup = false,
      cardText,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
    )

  /**
   * Sends a gift card — a human line + a machine line (router:588-591). This is the origin of the
   * card rendered inside the bubble; same rule as the credit twin above.
   */
  suspend fun sendGiftCard(cardText: String, contactId: Long): Boolean =
    sendGiftCardTracked(cardText, contactId) != null

  /** [sendGiftCard] with the local row id, so the sender's sheet can scroll back to it. */
  suspend fun sendGiftCardTracked(cardText: String, contactId: Long): PopopxSilentSendOutcome? =
    transport.sendTracked(
      contactId,
      isGroup = false,
      cardText,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
    )

  // MARK: Outbound · the receipt and node legs (router:544-652)

  /**
   * The receipt sent back after claiming a red packet (router:552-557). It follows the CARD, not
   * "the sender as a person", so it takes the same landing point as the packet itself — and this is
   * one of the three kinds a group may carry.
   */
  suspend fun sendRedPacketReceipt(packetId: String, target: PopopxSignalTarget): Boolean =
    sendSignal(PopopxSignal(PopopxSignalKind.REDPACKET_CLAIMED, packetId), target)

  /**
   * The profile unlock receipt (router:565-572). The payload carries ONLY the profile id: "who
   * opened it" comes from the connection itself and "how much was paid" only means something in
   * the paying device's ledger, so not one extra character is carried (router:559-561).
   * [contactId] must be a 1:1 chat contact — a group row number used as a contact id would send the
   * receipt to a completely unrelated person (router:563-564).
   */
  suspend fun sendProfileUnlockReceipt(profileId: String, contactId: Long): Boolean =
    sendSignal(
      PopopxSignal(PopopxSignalKind.PROFILE_UNLOCKED, profileId),
      PopopxSignalTarget.Contact(contactId),
    )

  /**
   * The member's subscription receipt (router:603-615). Payload `{chatInfoId}::{expiresAtMs}`,
   * joined here and split by the consumer on the LAST `::` pair (Models:1101-1103).
   * Best effort by ruling (router:599-602): the ticket is already written when this is called, and
   * a receipt that cannot be sent never rolls back that deduction and never errors at the user.
   */
  suspend fun sendChannelSubscriptionAck(chatInfoId: String, expiresAtMs: Long, target: PopopxSignalTarget): Boolean =
    sendSignal(PopopxSignal(PopopxSignalKind.CHANNEL_SUB_ACK, "$chatInfoId::$expiresAtMs"), target)

  /**
   * The payment receipt member → channel owner (router:619-632). Wire format
   * `{channelId}:{credits}:{txHash}` (Models:1365-1367), and note what is NOT here: the sender's
   * `paidAtMs` is dropped by the encoder (router:620 vs Models:1360, see
   * [PopopxSignalInbound.receivedAtMs]). The txHash is the owner's replay key — enforced in the
   * owner's ledger by the commerce package, not on this wire.
   */
  suspend fun sendChannelPaymentReceipt(channelId: Long, credits: Int, txHash: String, target: PopopxSignalTarget): Boolean =
    sendSignal(PopopxSignal(PopopxSignalKind.CHANNEL_PAY_RCPT, "$channelId:$credits:$txHash"), target)

  /**
   * Sends one Mac node command whose payload already carries the host's three-part shape
   * `{serviceId}::{action}::{payload}` (router:643-652). This is the ONLY way a `NODE_CMD` leaves:
   * routing around it puts a second outbound path in the app, which is the path by which a control
   * signal ends up visible in a bubble (router:636-639). The Bool means "accepted by SMP", never
   * "done on the Mac" (router:641-642).
   */
  suspend fun sendNodeCommand(commandPayload: String, contactId: Long): Boolean =
    sendSignal(
      PopopxSignal(PopopxSignalKind.NODE_CMD, commandPayload),
      PopopxSignalTarget.Contact(contactId),
    )

  /**
   * Verbatim delivery of a command string the NODE authored, for the one payload class this app may not
   * rebuild: the `::popopx_sys::NODE_CMD::updates::approve::{"rcp":…}` / `…snooze::…` receipts inside an
   * `::POPOPX_UPD::v1` card. `sendNodeCommand` above takes the three-part payload and writes the marker
   * itself; feeding it an already-complete wire string would produce a doubled marker, and the host's parser
   * would read serviceId `""` and drop it.
   *
   * The receipt is single-use and minted node-side (`UpdateCenter.swift:219-228`: an HMAC this device cannot
   * compute), so byte-for-byte echo is the whole requirement — hence this method takes a `String` and not a
   * model. Same non-live, no-TTL shape as every other control frame; the row is left visible-invisible by the
   * same `isSignalText` whole-string gate that hid it inbound, so no deletion is issued here.
   */
  suspend fun sendNodeText(text: String, contactId: Long): Boolean =
    transport.send(
      contactId,
      isGroup = false,
      text,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
    )

  /**
   * One `popopx.agent.receipt.v1` envelope minted by the agent card. The card signs the canonical
   * six-key body itself and hands the finished wire line here, because rebuilding the envelope in the
   * router would put the signature's own bytes out of reach of the verifier; delivery is the router's
   * only job. Same non-live, no-TTL shape as every other control frame, and the row is hidden by the
   * `popopxEcoSuppressesText` union rather than deleted.
   */
  suspend fun sendAgentReceipt(text: String, contactId: Long): Boolean =
    transport.send(
      contactId,
      isGroup = false,
      text,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
    )

  /**
   * One `popopx.schedule.receipt.v1` envelope minted by the schedule card. Same rule as the agent
   * receipt one screen up: the card signs the canonical body and hands the finished wire line here,
   * because a body rebuilt inside the router would no longer be the bytes the peer verifies.
   */
  suspend fun sendScheduleReceipt(text: String, contactId: Long): Boolean =
    transport.send(
      contactId,
      isGroup = false,
      text,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
    )

  /**
   * One `popopx.schedule.negotiate.v1` card. Unsigned by design — a proposal is display data; only
   * the agreement is signed — and non-live so the card is a normal chat row the renderer replaces.
   */
  suspend fun sendScheduleProposal(text: String, contactId: Long): Boolean =
    transport.send(
      contactId,
      isGroup = false,
      text,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
    )

  /**
   * The bond-time pairing probe.
   *
   * DIVERGENCE, ported as measured rather than as documented (task item 6): the requirement names
   * `NODE_CMD::system::pair_ack`, but the host's own parser rejects any serviceId that is not one
   * of its ten engines (`NodeWire.parseCommand`, MacNodeModels.swift:127-128, recorded at
   * DiscoverCatalogModels.swift:30-33), so `system` could never be acknowledged. What iOS actually
   * emits is a real, engine-known, model-free command — `edge_compute_mesh::status`, routed to
   * `meshStatusResult(commandID:)`, which takes no payload
   * (DiscoverSubscriptionManager.swift:502-514, host TenBusinessEngines.swift:2253-2254).
   * The `{"probe":"pairing"}` body survives because it is the requirement's own fingerprint, not
   * because the engine reads it.
   */
  suspend fun sendPairingProbe(contactId: Long): Boolean =
    sendNodeCommand("edge_compute_mesh::status::{\"probe\":\"pairing\"}", contactId)

  /**
   * The channel owner's threshold card (router:589-595). Two rules, both ported:
   * 1. the landing point is ONLY the group/channel branch, and only when [channelAdminAt] says this
   *    device's member record really is an active admin — the interface and the exit share that
   *    one criterion (router:574-583);
   * 2. whatever goes out here is NEVER deleted or hidden: it is the members' only source of the
   *    price list, and hiding it means making members pay for a number they cannot see
   *    (router:585-588). [cardText] is the human line + machine line built by the commerce package.
   */
  suspend fun sendChannelThreshold(cardText: String, groupId: Long): Boolean {
    val target = PopopxSignalTarget.Group(groupId)
    if (!channelAdminAt(groupId)) return false
    return transport.send(
      target.chatId,
      isGroup = true,
      cardText,
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
      ttlSeconds = PopopxSignalLimits.DEFAULT_TTL_SECONDS,
    )
  }

  // MARK: Send / delete primitives (router:654-721)

  /**
   * The one gate and the one exit for machine lines (router:660-688): group refusal first, then
   * `live = false` and the measured null TTL. "Chat not found" on iOS (router:666-669) is now the
   * transport's `false` — a bound adapter resolves the chat and says whether the host accepted.
   * Internal so the group refusal is testable for every kind, not only the ones a public builder
   * happens to take a target for.
   */
  internal suspend fun sendSignal(signal: PopopxSignal, target: PopopxSignalTarget): Boolean {
    if (PopopxSilentSignalGate.allowSend(signal.kind, target) is PopopxSendDecision.Refused) return false
    return transport.send(
      target.chatId,
      target.isGroup,
      PopopxSysMarker.wireString(signal),
      live = PopopxSignalLimits.SIGNAL_IS_NEVER_LIVE,
      ttlSeconds = PopopxSignalLimits.DEFAULT_TTL_SECONDS,
    )
  }

  /** INTERNAL and nothing else (router:694-721); a failed delete leaves the row suppressed but present. */
  private suspend fun deleteRow(chatId: Long, itemId: Long): Boolean =
    transport.delete(chatId, listOf(itemId), PopopxSilentDeleteMode.INTERNAL)

  /**
   * Ends a one-time leg by removing everything it created: the temp contact (`notify = false` — the
   * peer already has its ACK, and "so-and-so deleted you" would write this transaction into both
   * timelines, router:338-342), the pending connection row, and then RETIRES both ids — they move
   * from the live masks into the persisted tombstone table instead of being forgotten, so a chat
   * row or async event still naming them (the `Deleted`-status contact record the host re-sends,
   * a list reload from the pre-delete snapshot, an event racing the removal) can never surface the
   * leg again. Best effort on the wire; the retirement happens regardless of what the host answered,
   * because a delete the host refused still leaves a row with nothing on its way to explain it.
   */
  private suspend fun cleanupSilentLeg(contactId: Long, inflight: PopopxInflightRedeem): Boolean {
    val contactDeleted = transport.deleteContact(contactId, notifyPeer = false)
    inflight.connectionId?.let { connectionId ->
      transport.deleteConnection(connectionId)
    }
    retireSilentIds(contactId, inflight.connectionId)
    return contactDeleted
  }

  /**
   * Moves consumed ids out of the live masks into the retired table and persists it. The mutation,
   * settings write and mask push share [tombstoneLock]: the host now retires live anonymous ids from
   * non-suspend event callbacks while the inbound pump and a leg timer can settle concurrently, and
   * a stale snapshot must never overwrite a newer tombstone table.
   */
  private suspend fun retireSilentIds(contactId: Long?, connectionId: Long?) {
    retireSilentIdsSync(contactId, connectionId)
  }

  private fun retireSilentIdsSync(contactId: Long?, connectionId: Long?) {
    val normalizedContact = contactId?.takeIf { it > 0L }
    val normalizedConnection = connectionId?.takeIf { it > 0L }
    if (normalizedContact == null && normalizedConnection == null) return
    synchronized(tombstoneLock) {
      normalizedContact?.let {
        retiredContacts.remove(it)
        retiredContacts.add(it)
      }
      normalizedConnection?.let {
        retiredConnections.remove(it)
        retiredConnections.add(it)
      }
      while (retiredContacts.size > PopopxSignalLimits.MAXIMUM_TOMBSTONES) retiredContacts.remove(retiredContacts.first())
      while (retiredConnections.size > PopopxSignalLimits.MAXIMUM_TOMBSTONES) retiredConnections.remove(retiredConnections.first())
      val contacts = retiredContacts.toSet()
      val connections = retiredConnections.toSet()
      tombstoneStore.save(contacts, connections)
      PopopxSilentChatMask.setRetired(contacts, connections)
      normalizedContact?.let { PopopxSilentChatMask.unmaskContact(it) }
      normalizedConnection?.let { PopopxSilentChatMask.unmaskConnection(it) }
    }
  }

  /**
   * One-shot terminal notification for the paste-a-code sheet. Cleared BEFORE the callback runs, so
   * a listener that throws or re-enters cannot produce a second toast, and only the one-time legs
   * fire it — an in-chat card's ACK must never consume a sheet's waiting listener.
   */
  private fun notifySettled(voucherId: String, outcome: PopopxRedemptionOutcome, isCredit: Boolean) {
    val listener = onRedemptionSettled ?: return
    onRedemptionSettled = null
    listener(voucherId, outcome, isCredit)
  }

  private fun notifySettled(inflight: PopopxInflightRedeem, outcome: PopopxRedemptionOutcome) {
    if (!inflight.deletesContactAfterAck) return
    notifySettled(inflight.voucherId, outcome, inflight.isCredit)
  }

  /** Fire-and-forget leg timer: a late fire finds its map entry already gone and does nothing. */
  private fun scheduleTimeout(millis: Long, block: suspend () -> Unit) {
    scope.launch {
      delay(millis)
      try {
        block()
      } catch (e: Exception) {
        Log.e(TAG, "silent signalling timeout: ${e.message}")
      }
    }
  }

  /**
   * The peer never accepted the one-time link within [PopopxSilentSignalTimeouts.CONNECT_TIMEOUT_MS].
   * The pending row is removed under the state lock first, so a `contactConnected` that lands in the
   * same instant either already took the entry (and this method finds nothing) or finds nothing
   * (and is a no-op) — the two paths cannot both clean up.
   */
  internal suspend fun onConnectTimeout(connectionId: Long) {
    val owned = stateLock.withLock {
      pendingRequests.remove(connectionId)?.also { publishSnapshots() }
    } ?: return
    savePendingRequests()
    transport.deleteConnection(connectionId)
    // The link never became a contact, so only the connection id is retired: any late row naming
    // this pending connection stays invisible, and the id is remembered across restarts.
    retireSilentIds(contactId = null, connectionId = connectionId)
    val outcome = failed(PopopxSignalFailure.CONNECTION_UNAVAILABLE)
    record(outcome, owned.voucherId)
    val isCredit = PopopxSysMarker.parse(owned.signalWire)?.kind == PopopxSignalKind.CREDIT_EXT_REDEEM_REQ
    notifySettled(owned.voucherId, outcome, isCredit)
  }

  /**
   * The ACK never arrived within [PopopxSilentSignalTimeouts.ACK_TIMEOUT_MS]. Same remove-first
   * discipline as [onConnectTimeout]; a one-time leg additionally runs [cleanupSilentLeg], an
   * in-chat leg only forgets its book entry (the friend is never deleted by a timeout).
   */
  internal suspend fun onAckTimeout(contactId: Long) {
    val owned = stateLock.withLock {
      awaitingAcks.remove(contactId)?.also { publishSnapshots() }
    } ?: return
    if (owned.deletesContactAfterAck) cleanupSilentLeg(contactId, owned)
    val outcome = failed(PopopxSignalFailure.CONNECTION_UNAVAILABLE)
    record(outcome, owned.voucherId)
    notifySettled(owned, outcome)
  }

  private fun failed(reason: PopopxSignalFailure): PopopxRedemptionOutcome =
    PopopxRedemptionOutcome.Failed(reason)

  companion object {
    /**
     * The bound, application-wide router. It is ONE instance because the state below is wrong twice over if
     * there are two: [awaitingAcks] is what an ACK is matched against, so a second router would let a card's
     * own redemption be answered by an instance that never asked, and [outcomesByVoucher] is what the cards
     * read their terminal line from.
     *
     * `PopopxEcoRuntime.signaling` delegates here rather than constructing its own, so the inbound mount and
     * the card UI cannot end up on different routers.
     */
    val shared: PopopxSilentSignalingRouter by lazy {
      PopopxSilentSignalingRouter(
        transport = PopopxSilentHostTransport(),
        // The lambda resolves `shared` when an ACK arrives, not while this initializer runs.
        payloadGate = PopopxCommerceSignalGate(awaitingVoucherId = { chatId -> shared.awaitingVoucherId(chatId) }),
        channelAdminAt = { groupId -> PopopxSilentSignalHost.channelAdminAt(groupId) },
      )
    }
  }
}
