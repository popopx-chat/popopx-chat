package chat.popopx.app.commerce

import chat.popopx.app.signal.RecordingTransport
import chat.popopx.app.signal.signalWire
import chat.popopx.common.commerce.PopopxBadgeGrant
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxCommerceGrants
import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceSignalGate
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.popopxComposeSendLocked
import chat.popopx.common.commerce.popopxMembershipAllowsSend
import chat.popopx.common.commerce.popopxExpiredHomeBadgeVisible
import chat.popopx.common.discover.PopopxSubscriptionEngine
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.ConnStatus
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactStatus
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.PendingContactConnection
import chat.popopx.common.signal.PopopxInboundVerdict
import chat.popopx.common.signal.PopopxRedemptionOutcome
import chat.popopx.common.signal.PopopxSignalChatKind
import chat.popopx.common.signal.PopopxSignalFailure
import chat.popopx.common.signal.PopopxSignalKeys
import chat.popopx.common.signal.PopopxSignalKind
import chat.popopx.common.signal.PopopxSilentChatMask
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.signal.PopopxSysMarker
import chat.popopx.common.signal.popopxHidesSilentChat
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The 2026-12-08 cross-device round's three defects, pinned at the layers that decide them:
//
//  ① a pasted code runs the one-time leg with EVERY row it creates masked out of every list, and
//    every terminal leg (success, failure, timeout) removes the temp contact + pending connection
//    and clears the masks — no visible conversation, before or after;
//  ② the ACK the leg finally gets lights the badge through the REAL commerce gate, flipping
//    TRIAL_EXPIRED to MEMBER in the same pass — home badge gone, composer unlocked, days increased;
//  ③ under TRIAL_EXPIRED the badge card's tap and its REQ/ACK machine lines go through the send
//    predicate while everything the user types stays blocked.
//
// The router is driven through its production inbound path (`observeIncoming`) and the production
// `PopopxCommerceSignalGate`, so the "silent" claim is witnessed by the transport calls and the
// "unlocked" claim by the same predicates the UI and `apiSendMessages` read.

private const val DAY_MS = 86_400_000L
private const val HOUR_MS = 3_600_000L

class PopopxRedemptionSilentFlowTest {

  private class Env {
    val fixture = CommerceFixture()
    val transport = RecordingTransport()
    val badge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() }
    lateinit var router: PopopxSilentSignalingRouter
    // The lambda resolves `router` when a frame arrives, not while this initializer runs — the same
    // late-binding the shared companion uses.
    val commerceGate = PopopxCommerceSignalGate(
      vault = fixture.vault,
      credits = fixture.manager,
      badge = badge,
      engine = PopopxSubscriptionEngine(fixture.defaults, nowMs = { fixture.nowMs() }),
      awaitingVoucherId = { chatId -> router.awaitingVoucherId(chatId) },
    )
    val membership = PopopxMembershipGate(fixture.defaults, fixture.store, badge, { fixture.nowMs() }, enforced = true)

    init {
      router = PopopxSilentSignalingRouter(transport, commerceGate, fixture.defaults, nowMs = { fixture.nowMs() })
    }

    fun seedTrialAnchor(ageMs: Long) {
      assertTrue(
        fixture.store.writeSecret(
          (fixture.nowMs() - ageMs).toString().encodeToByteArray(),
          PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED,
        )
      )
    }

    fun signedBadgeGrant(voucherId: String, expiresAtMs: Long): PopopxBadgeGrant {
      val canonical = PopopxCommerceSignature.canonicalGrant(
        voucherId, PopopxNodeBadgePeriod.MONTHLY, fixture.nowMs(), expiresAtMs,
      )
      val signature = assertNotNull(fixture.signature.signatureBase64URL(canonical))
      return PopopxBadgeGrant(
        voucherId, PopopxNodeBadgePeriod.MONTHLY, fixture.nowMs(), expiresAtMs,
        fixture.signature.localPublicKeyBase64URL(), signature,
      )
    }

    fun ackWire(voucherId: String, expiresAtMs: Long): String =
      signalWire(
        PopopxSignalKind.EXTERNAL_REDEEM_ACK,
        assertNotNull(PopopxCommerceGrants.encodeBadge(signedBadgeGrant(voucherId, expiresAtMs))),
      )
  }

  @BeforeTest
  fun clearSilentMasks() = PopopxSilentChatMask.clear()

  @Test
  fun aPastedCodeRunsTheOneTimeLegSilentlyAndCleansUpAfterItself() = runBlocking<Unit> {
    val env = Env()
    var settled: Triple<String, PopopxRedemptionOutcome, Boolean>? = null
    env.router.onRedemptionSettled = { voucherId, outcome, isCredit -> settled = Triple(voucherId, outcome, isCredit) }

    assertIs<PopopxRedemptionOutcome.Initiated>(env.router.startExternalRedeem("voucher.silent", "popopx://invite/one-time"))
    // The pending connection row exists in the model but is masked from every list surface.
    assertTrue(PopopxSilentChatMask.hidesConnection(88L))
    assertFalse(popopxHidesSilentChat(ChatInfo.Direct(Contact.sampleData)), "an unrelated contact is never hidden")

    env.router.contactConnected(88L, 500L)
    assertEquals(
      signalWire(PopopxSignalKind.EXTERNAL_REDEEM_REQ, "voucher.silent"),
      env.transport.sent.single().text,
    )
    // The temp contact row: hidden through the same predicate the chat list, contacts tab and home
    // surface all consult — by contact id AND by its active connection id.
    assertTrue(PopopxSilentChatMask.hidesContact(500L))
    assertTrue(popopxHidesSilentChat(ChatInfo.Direct(Contact.sampleData.copy(contactId = 500L))))
    // The ContactConnection branch of the predicate: mask the sample row's own connection id, so the
    // mapping object itself is what is being checked.
    PopopxSilentChatMask.maskConnection(1L)
    assertTrue(popopxHidesSilentChat(ChatInfo.ContactConnection.getSampleData()))
    PopopxSilentChatMask.unmaskConnection(1L)

    // The peer's ACK arrives and verifies; the leg settles and everything it created disappears.
    val expiresAt = env.fixture.nowMs() + 30 * DAY_MS
    val verdict = env.router.observeIncoming(
      PopopxSignalChatKind.DIRECT, 500L, 61L, env.ackWire("voucher.silent", expiresAt),
    )
    val handled = assertIs<PopopxInboundVerdict.Handled>(verdict)
    assertTrue(handled.rowDeleted)
    assertTrue(handled.contactDeleted)
    // Temp contact deleted without notifying, pending connection deleted, live masks cleared — the
    // ids move into the persisted tombstone table instead of being forgotten (2026-12-08 P0), so
    // they still answer "hidden" here; the restart behaviour is pinned by the ghost-row test below.
    assertEquals(listOf(RecordingTransport.ContactDeleted(500L, false)), env.transport.contactsDeleted)
    assertEquals(listOf(88L), env.transport.connectionsDeleted)
    assertTrue(PopopxSilentChatMask.hidesConnection(88L))
    assertTrue(PopopxSilentChatMask.hidesContact(500L))
    // The sheet's one-shot listener got exactly one terminal line, and cleared itself.
    assertEquals(Triple("voucher.silent", PopopxRedemptionOutcome.Completed("voucher.silent"), false), settled)
    assertNull(env.router.onRedemptionSettled)
  }

  @Test
  fun aLegWhoseAckNeverArrivesCleansUpAndReportsFailure() = runBlocking<Unit> {
    val env = Env()
    var settled: Pair<PopopxRedemptionOutcome, Boolean>? = null
    env.router.onRedemptionSettled = { _, outcome, isCredit -> settled = outcome to isCredit }

    env.router.startExternalRedeem("voucher.late", "popopx://invite/one-time")
    env.router.contactConnected(88L, 500L)
    // The same block the 180 s timer runs, driven directly.
    env.router.onAckTimeout(500L)

    val failure = assertIs<PopopxRedemptionOutcome.Failed>(settled?.first)
    assertEquals(PopopxSignalFailure.CONNECTION_UNAVAILABLE, failure.reason)
    assertFalse(settled?.second ?: true)
    assertEquals(listOf(RecordingTransport.ContactDeleted(500L, false)), env.transport.contactsDeleted)
    assertEquals(listOf(88L), env.transport.connectionsDeleted)
    assertTrue(env.transport.deleted.isEmpty(), "a timeout deletes no timeline row")
    // Same retirement as the success leg: no longer live-masked, still permanently hidden.
    assertTrue(PopopxSilentChatMask.hidesConnection(88L))
    assertTrue(PopopxSilentChatMask.hidesContact(500L))
    // The entry is gone: a second fire (a racing timer) must not settle or clean up twice.
    env.router.onAckTimeout(500L)
    assertEquals(1, env.transport.contactsDeleted.size)
  }

  @Test
  fun anAckUnderTrialExpiredLightsTheBadgeAndUnlocksSendingImmediately() = runBlocking<Unit> {
    val env = Env()
    env.seedTrialAnchor(73 * HOUR_MS)
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, env.membership.phase())
    assertFalse(popopxMembershipAllowsSend(ChatType.Direct, env.membership))
    assertTrue(popopxComposeSendLocked(ChatType.Direct, env.membership.phase(), android = true))
    assertTrue(popopxExpiredHomeBadgeVisible(env.membership.phase(), android = true))
    // The blocked send above asked for the paywall; the user dismissed it, and the redemption runs
    // from the paywall's own entry — dismissal must not change anything that follows.
    env.membership.acknowledgePaywall()

    // The iOS-gifted code pasted here: connect, REQ, ACK — the ② replay over the real gate.
    assertIs<PopopxRedemptionOutcome.Initiated>(env.router.startExternalRedeem("voucher.exp", "popopx://invite/x"))
    env.router.contactConnected(88L, 500L)
    val expiresAt = env.fixture.nowMs() + PopopxNodeBadgePeriod.MONTHLY.days * DAY_MS
    env.router.observeIncoming(PopopxSignalChatKind.DIRECT, 500L, 61L, env.ackWire("voucher.exp", expiresAt))

    // Remaining days increased by the full period, written atomically by the activation.
    val record = assertNotNull(env.badge.record())
    assertEquals(expiresAt, record.expiresAtMs)
    assertEquals(PopopxNodeBadgePeriod.MONTHLY.days, ((record.expiresAtMs - env.fixture.nowMs()) / DAY_MS).toInt())

    // The unlock is immediate and visible at every surface the brief names: phase, composer, home
    // badge, and the send predicate every outbound path funnels through.
    assertEquals(PopopxMembershipPhase.MEMBER, env.membership.phase())
    assertFalse(popopxComposeSendLocked(ChatType.Direct, env.membership.phase(), android = true))
    assertFalse(popopxExpiredHomeBadgeVisible(env.membership.phase(), android = true))
    assertFalse(env.membership.paywallRequested.value)
    assertTrue(popopxMembershipAllowsSend(ChatType.Direct, env.membership))
  }

  @Test
  fun underTrialExpiredOnlyUserTextIsBlockedTheBadgeCardAndItsProtocolLinesGoThrough() = runBlocking<Unit> {
    val env = Env()
    env.seedTrialAnchor(73 * HOUR_MS)
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, env.membership.phase())
    assertTrue(popopxComposeSendLocked(ChatType.Direct, env.membership.phase(), android = true))

    fun send(vararg texts: String) = popopxMembershipAllowsSend(
      ChatType.Direct, env.membership,
      composedMessages = texts.map { ComposedMessage(null, null, MsgContent.MCText(it), emptyMap()) },
    )

    // Everything the user types — text (and, same predicate, voice/image/file rows) — is blocked.
    assertFalse(send("hello, anyone there?"))
    assertTrue(env.membership.paywallRequested.value)
    env.membership.acknowledgePaywall()

    // The card's REQ and the peer's ACK are machine lines: exempt, and they request no paywall.
    val req = signalWire(PopopxSignalKind.CHAT_REDEEM_REQ, "voucher.card")
    assertTrue(PopopxSysMarker.isSignalText(req))
    assertTrue(send(req), "the card's redemption REQ must not be blocked by the trial lock")
    assertTrue(send(signalWire(PopopxSignalKind.EXTERNAL_REDEEM_ACK, "grant-b64url")))
    assertTrue(send(signalWire(PopopxSignalKind.CREDIT_CHAT_REDEEM_REQ, "credit-voucher")))
    assertFalse(env.membership.paywallRequested.value)
    // A mixed send is a user speaking: one ordinary line drags the whole send back to the gate.
    assertFalse(send(req, "and here is a note for you"))

    // The card tap itself runs: the router dispatches the REQ frame to the host.
    assertIs<PopopxRedemptionOutcome.Initiated>(env.router.redeemInChat("voucher.card", 7L))
    assertEquals(signalWire(PopopxSignalKind.CHAT_REDEEM_REQ, "voucher.card"), env.transport.sent.single().text)
  }

  @Test
  fun aFinishedLegNeverLeavesAGhostRowEvenAfterALateDeletedEventAndARestart() = runBlocking<Unit> {
    val env = Env()
    env.router.startExternalRedeem("voucher.ghost", "popopx://invite/one-time")
    env.router.contactConnected(88L, 500L)
    val expiresAt = env.fixture.nowMs() + 30 * DAY_MS
    env.router.observeIncoming(
      PopopxSignalChatKind.DIRECT, 500L, 61L, env.ackWire("voucher.ghost", expiresAt),
    )
    assertEquals(listOf(RecordingTransport.ContactDeleted(500L, false)), env.transport.contactsDeleted)

    // The host's async "Deleted" update — the exact row shape `updateContact(addMissing =
    // directOrUsed)` used to push back into the home list: status Deleted, activeConn already null,
    // so `directOrUsed` is true and a naive re-add resurrects the conversation. The retired-id
    // predicate must filter it on sight, in every row shape the list can hand us.
    val ghostContact = ChatInfo.Direct(
      Contact.sampleData.copy(contactId = 500L, activeConn = null, contactStatus = ContactStatus.Deleted)
    )
    val pendingSample = PendingContactConnection.getSampleData()
    val ghostConnection = ChatInfo.ContactConnection(
      PendingContactConnection(
        pccConnId = 88L,
        pccAgentConnId = pendingSample.pccAgentConnId,
        pccConnStatus = ConnStatus.Deleted,
        viaContactUri = false,
        localAlias = "",
        createdAt = pendingSample.createdAt,
        updatedAt = pendingSample.updatedAt,
      )
    )
    assertTrue(popopxHidesSilentChat(ghostContact))
    assertTrue(popopxHidesSilentChat(ghostConnection))

    // A process restart: every in-memory mask is gone, and with it the live hide ...
    PopopxSilentChatMask.clear()
    assertFalse(
      popopxHidesSilentChat(ghostContact),
      "control: memory-only masking is exactly how the ghost reappeared after a restart",
    )
    // ... but the persisted tombstone table is rehydrated at start-up, so a reload from the
    // pre-delete snapshot (or any late event naming these ids) still renders nothing.
    val restarted = PopopxSilentSignalingRouter(
      RecordingTransport(), env.commerceGate, env.fixture.defaults, nowMs = { env.fixture.nowMs() },
    )
    restarted.loadIfNeeded()
    assertTrue(popopxHidesSilentChat(ghostContact))
    assertTrue(popopxHidesSilentChat(ghostConnection))
    // And the ids really are on disk, not only in memory.
    val persisted = assertNotNull(env.fixture.defaults.getStringOrNull(PopopxSignalKeys.TOMBSTONES))
    assertTrue(persisted.contains("500"), persisted)
    assertTrue(persisted.contains("88"), persisted)
  }

  @Test
  fun aRedeemedThirtyDayBadgeThatRanOutReadsSubscriptionExpiredNotTrialExpired() = runBlocking<Unit> {
    val env = Env()
    env.seedTrialAnchor(73 * HOUR_MS)
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, env.membership.phase())
    assertFalse(env.membership.hasEverBeenEntitled())

    assertIs<PopopxRedemptionOutcome.Initiated>(env.router.startExternalRedeem("voucher.split", "popopx://invite/z"))
    env.router.contactConnected(88L, 500L)
    val expiresAt = env.fixture.nowMs() + 30 * DAY_MS
    env.router.observeIncoming(PopopxSignalChatKind.DIRECT, 500L, 61L, env.ackWire("voucher.split", expiresAt))
    assertEquals(PopopxMembershipPhase.MEMBER, env.membership.phase())

    // Thirty days pass and the redeemed record demotes. This install DID once hold an entitlement,
    // so the copy must say "subscription expired" — not the "trial expired" line reserved for a
    // user who never paid or redeemed anything.
    env.fixture.advanceMs(30 * DAY_MS + 1_000L)
    assertEquals(PopopxMembershipPhase.SUBSCRIPTION_EXPIRED, env.membership.phase())
    assertTrue(env.membership.hasEverBeenEntitled())
    assertFalse(env.membership.isMember())
    // Both expired phases lock the same doors; only the words differ.
    assertTrue(popopxComposeSendLocked(ChatType.Direct, env.membership.phase(), android = true))
    assertTrue(popopxExpiredHomeBadgeVisible(env.membership.phase(), android = true))
    assertFalse(popopxMembershipAllowsSend(ChatType.Direct, env.membership))

    // Control: the same 72-hour story with no entitlement ever lights stays on TRIAL_EXPIRED.
    val control = Env()
    control.seedTrialAnchor(73 * HOUR_MS)
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, control.membership.phase())
    assertFalse(control.membership.hasEverBeenEntitled())
  }
}
