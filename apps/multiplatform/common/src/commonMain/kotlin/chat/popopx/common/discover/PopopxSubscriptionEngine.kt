package chat.popopx.common.discover

import chat.popopx.common.channels.PopopxChannelsApply
import chat.popopx.common.channels.PopopxChannelsCatalog
import chat.popopx.common.channels.PopopxChannelsSnapshot
import chat.popopx.common.channels.PopopxChannelsWire
import chat.popopx.common.eco.PopopxEcoSecrets
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.settings
import chat.popopx.common.tips.PopopxComputeTicket
import chat.popopx.common.tips.PopopxCreatorManifest
import chat.popopx.common.tips.PopopxTipsApply
import chat.popopx.common.tips.PopopxTipsCatalog
import chat.popopx.common.tips.PopopxTipsSnapshot
import chat.popopx.common.tips.PopopxTipsWire
import com.russhwolf.settings.Settings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The 30-day cycle engine, its persistence and its one-time notices
 * (DiscoverSubscriptionManager.swift:157-573, plus the sheet's paste path in
 * MacNodePairingSheet.swift:179-198).
 *
 * Three MEASURED properties of the Swift, each kept because it is the security or money story:
 *
 *  1. THE TRIGGERS ARE ONLY FOREGROUND AND PULL-TO-REFRESH. iOS has no timer, no push, no
 *     background task for this engine: `sweep` runs from `onSceneActive`
 *     (DiscoverSubscriptionManager.swift:199-202, called from MainTabView's `.task` and every
 *     `scenePhase == .active`) and from the plaza's `.refreshable` (PopopxDiscoverView.swift:79).
 *     This port exposes exactly [onForeground] and [onPullToRefresh]; a scheduler wired elsewhere
 *     would let the cycle renew itself without the user ever opening the app, which is the thing
 *     the file's comment about "a renewal Apple did not approve" (:392-393) is guarding.
 *  2. THE CHARGE COMMITS BEFORE THE STATE WRITE, AND A FAILED STATE WRITE DOES NOT ROLL BACK THE
 *     CHARGE. [activate] pays the ledger first; if the keystore then refuses the activation row,
 *     the iOS code logs the loss (:295) and throws `persistenceFailed` while KEEPING the row in
 *     memory for the session (:291-297) — the debit stands, because this layer does not own the
 *     wallet and a blind second debit later would be worse. The identical ordering and non-rollback
 *     is ported; [PopopxActivationResult.PersistenceFailed] is that branch, and
 *     `chargeCommittedBeforeFailedStateWrite` pins it.
 *  3. RENEWALS NEVER BILL BACKWARDS: `expiresAtMs = max(existing expiry, now) + cycle` (:365). A
 *     device that slept through two cycles pays for one and keeps the time it already bought.
 *
 * PERSISTENCE DEVIATION, deliberate: iOS keeps subscriptions, the binding AND the inbox in the
 * Keychain (:184-186). Here the first two go through the app's shared keystore
 * ([PopopxEcoSecrets] — no second keystore), but the INBOX is stored as plain settings text,
 * because a full 10×40-card history can exceed that keystore's 4096-byte-per-secret ceiling
 * (PopopxEcoSecrets.kt:41) and a silently-failing write would lose receipts. Result cards are
 * display data produced by a renderer, not a credential (see [PopopxNodeResultCard]), so plaintext
 * at rest costs nothing the model does not already leak to the screen.
 */
class PopopxSubscriptionEngine(
  private val defaults: Settings = settings,
  /**
   * The commerce wallet, behind a seam: this module never owns a ledger. It is a `var` because the app installs it
   * at startup — [shared] is built before the commerce singleton is reachable from here, and an unwired engine
   * charges nothing, which is the honest behaviour of a build with no wallet.
   */
  var ledger: PopopxDiscoverLedger = PopopxDiscoverLedger.UNPAID,
  /**
   * Read once, never requested (DiscoverSubscriptionManager.swift:172-174): posting a notice must
   * not be the reason a permission dialog appears the first time a cycle lapses. The default says
   * "not authorised", so an un-wired build degrades to the in-app badge only.
   */
  private val notificationsAuthorised: () -> Boolean = { false },
  /** The `UNUserNotificationCenter.add` leg (:426-431). Returning false is the "could not be posted" error path. */
  private val shortfallPoster: (PopopxShortfallNotice) -> Boolean = { false },
  /**
   * `PopopxSilentSignalingRouter.sendNodeCommand(_:toContactId:)` (:496, :510). The seam is
   * synchronous here because this module holds no coroutine scope; the app-side router port makes
   * it suspending and adapts. Returning true is "delivered", which is what confirms the handshake.
   */
  private val nodeCommandSender: (command: PopopxNodeCommand, contactId: Long) -> Boolean = { _, _ -> false },
  /**
   * `PopopxEcoDeepLinkHandler.handle` (MacNodePairingSheet.swift:184-188): pasted pairing text is
   * offered to the eco protocol FIRST, because that lane is another agent's package and this one
   * must not import it. Default false = nothing else claimed the text.
   */
  private val ecoLinkConsumed: (String) -> Boolean = { false },
  /** TIME SEAM: every clock read in this class goes through it, in milliseconds like the stored model. */
  private val nowMs: () -> Long = { System.currentTimeMillis() },
  /** The `os.Logger` lines (subsystem "com.popopxchat.popopx", category "discover"); no-op by default. */
  private val logger: (String) -> Unit = {},
) {
  companion object {
    /**
     * The module's own `shared`, as on iOS (:158), wired to the platform defaults and the real
     * logger. Tests must NOT use it: the desktop `settings`/`Log` actuals touch the user's own
     * preference store, so a test constructs its own engine over `PropertiesSettings`.
     */
    val shared: PopopxSubscriptionEngine = PopopxSubscriptionEngine(logger = { Log.i(TAG, it) })
  }

  // MARK: State

  private var subscriptionRows: MutableList<PopopxDiscoverSubscription> = ArrayList()
  private var bindingRecord: PopopxMacNodeBinding? = null
  private val inboxRows: LinkedHashMap<String, MutableList<PopopxNodeResultCard>> = LinkedHashMap()
  /**
   * The last feed this device ACCEPTED, or null = the panel's default content. Doubles as the TOFU pin:
   * [PopopxNodeFeedWire.ingest] reads `current.publicKey`, so pinning happens by storing the first verified
   * envelope and nothing else, and a rotated key can only ever be refused.
   */
  private var feedSnapshotRecord: PopopxNodeFeedSnapshot? = null

  /**
   * The channels catalog this device last ACCEPTED, with the key that signed it. A separate pin from the
   * feed's on purpose: coupling the two would make one artifact's refusal erase the other's content on a
   * key rotation, and the catalog is what the player's shard source trusts.
   */
  private var channelsSnapshotRecord: PopopxChannelsSnapshot? = null

  /**
   * The tips manifest this device last ACCEPTED, with its own pin (third TOFU slot). Same separation rule
   * as the channels catalog: three artifacts, three pins, one bad rotation cannot erase the others.
   */
  private var tipsSnapshotRecord: PopopxTipsSnapshot? = null

  /**
   * MEASURED: session-only on iOS too (:169, and `loadIfNeeded` never decodes it) — the set is
   * what makes an expired row read as `awaitingBalance` instead of plain `expired` until the app
   * is relaunched. It is deliberately NOT persisted, so a restart re-derives it from silence.
   */
  private val awaitingBalance: MutableSet<PopopxNodeServiceId> = LinkedHashSet()

  private var loaded = false
  var lastSweepAtMs: Long? = null
    private set

  /** `subscriptions` (:160). A copy: iOS's is `private(set)` and views must not append to it. */
  val subscriptions: List<PopopxDiscoverSubscription>
    get() {
      loadIfNeeded()
      return subscriptionRows.toList()
    }

  /** `binding` (:161): the one Mac this device remembers, or null. */
  val binding: PopopxMacNodeBinding?
    get() {
      loadIfNeeded()
      return bindingRecord
    }

  /** `nodeContactId` (:477-480): the contact the node answers on, when this device knows it. */
  val nodeContactId: Long?
    get() {
      loadIfNeeded()
      return bindingRecord?.contactId
    }

  /** `pinnedFeedPublicKey` + `feedItems` (DiscoverSubscriptionManager.swift): one slot holds both, because a
   * feed without the key that signed it cannot be re-verified after a restart. */
  val nodeFeed: PopopxNodeFeedSnapshot?
    get() {
      loadIfNeeded()
      return feedSnapshotRecord
    }

  /** The last verified channels catalog (see [ingestNodeChannels]); mirrored into [PopopxChannelsCatalog]. */
  val nodeChannels: PopopxChannelsSnapshot?
    get() {
      loadIfNeeded()
      return channelsSnapshotRecord
    }

  /** The last verified payment profile (see [ingestNodeManifest]); mirrored into [PopopxTipsCatalog]. */
  val tipsManifest: PopopxCreatorManifest?
    get() {
      loadIfNeeded()
      return tipsSnapshotRecord?.manifest
    }

  /** The compute-tip duty switch — a persisted user preference, plain settings like `privacyAcceptImages`. */
  var computeTipEnabled: Boolean
    get() {
      loadIfNeeded()
      return defaults.getBooleanOrNull(PopopxDiscoverStore.KEY_TIPS_COMPUTE_ENABLED) ?: false
    }
    set(value) {
      loadIfNeeded()
      defaults.putBoolean(PopopxDiscoverStore.KEY_TIPS_COMPUTE_ENABLED, value)
    }

  /** Bytes relayed under compute tipping, across sessions — the local half of the ledger. */
  val relayedBytesTotal: Long
    get() {
      loadIfNeeded()
      return readRelayLedger().first
    }

  val relayedSecondsTotal: Long
    get() {
      loadIfNeeded()
      return readRelayLedger().second
    }

  val servicesAwaitingBalance: Set<PopopxNodeServiceId>
    get() {
      loadIfNeeded()
      return awaitingBalance.toSet()
    }

  // MARK: Loading

  /** `loadIfNeeded` (:181-188), minus `refreshNotificationAuthorization` — that is the host's job behind [notificationsAuthorised]. */
  private fun loadIfNeeded() {
    if (loaded) return
    loaded = true
    subscriptionRows = readSubscriptionRows()
    bindingRecord = readBinding()
    readInboxInto(inboxRows)
    feedSnapshotRecord = readFeed()
    channelsSnapshotRecord = readChannels()
    PopopxChannelsCatalog.loadPhoneEntriesIfNeeded()
    PopopxChannelsCatalog.publish(channelsSnapshotRecord)
    tipsSnapshotRecord = readTips()
    PopopxTipsCatalog.publish(tipsSnapshotRecord)
  }

  /**
   * `save` (:204-211) mirrored item for item: an empty subscription list REMOVES its keystore
   * account rather than writing "[]", the binding lives in its own slot via [saveBinding], and the
   * inbox is rewritten whole. Return value is whether the subscription write succeeded, which only
   * [activate] consults (deviation, KDoc at [activate]: iOS ignores every save failure except
   * activate's, and so does this — but it has to be returned to be ignored honestly).
   */
  private fun save(): Boolean {
    val subscriptionsOk =
      if (subscriptionRows.isEmpty()) {
        PopopxEcoSecrets.remove(PopopxDiscoverStore.ACCOUNT_SUBSCRIPTIONS, defaults)
        true
      } else {
        writeSecret(subscriptionText().encodeToByteArray(), PopopxDiscoverStore.ACCOUNT_SUBSCRIPTIONS)
      }
    writeInboxPlain()
    return subscriptionsOk
  }

  /** `saveBinding` (:213-219). iOS ignores the write result (`_ = encode`); this returns it so [bond] can be honest. */
  private fun saveBinding(): Boolean {
    val record = bindingRecord
    if (record == null) {
      PopopxEcoSecrets.remove(PopopxDiscoverStore.ACCOUNT_NODE_BINDING, defaults)
      return true
    }
    return writeSecret(popopxJsonEncode(PopopxMacNodeBinding.toJson(record)).encodeToByteArray(), PopopxDiscoverStore.ACCOUNT_NODE_BINDING)
  }

  private fun writeSecret(data: ByteArray, account: String): Boolean = PopopxEcoSecrets.write(data, account, defaults)

  // MARK: Reading state

  fun subscriptionFor(serviceId: PopopxNodeServiceId): PopopxDiscoverSubscription? {
    loadIfNeeded()
    return subscriptionRows.firstOrNull { it.serviceId == serviceId }
  }

  /** `status(for:now:)` (:228-243), labels and usability included. */
  fun statusFor(serviceId: PopopxNodeServiceId, now: Long = nowMs()): PopopxDiscoverServiceStatus {
    loadIfNeeded()
    val row = subscriptionRows.firstOrNull { it.serviceId == serviceId }
      ?: return if (serviceId.cycleCost.isRenewable) PopopxDiscoverServiceStatus.NotActivated else PopopxDiscoverServiceStatus.Metered
    if (row.isActive(now)) {
      val soon = row.millisecondsRemaining(now) <= PopopxDiscoverLimits.RENEWAL_WINDOW_MILLIS
      return if (soon) {
        PopopxDiscoverServiceStatus.ExpiringToday(row.autoRenew)
      } else {
        PopopxDiscoverServiceStatus.Active(row.autoRenew)
      }
    }
    // Past expiry, "I stopped it" and "it could not pay" are not one message (:237-239), and only
    // the second may nag about balance (:142-150). `awaitingBalance` exists only while this
    // session remembers a failed sweep for that service.
    if (!row.autoRenew || row.serviceId.cycleCost.renewalCredits == null) return PopopxDiscoverServiceStatus.Expired
    if (serviceId in awaitingBalance) {
      val overdueDays = (-row.millisecondsRemaining(now)).coerceAtLeast(0L) / 1_000L / PopopxDiscoverLimits.SECONDS_PER_DAY
      return PopopxDiscoverServiceStatus.AwaitingBalance(overdueDays.toInt())
    }
    return PopopxDiscoverServiceStatus.Expired
  }

  /** `activeCount` (:245-248). */
  val activeCount: Int
    get() {
      loadIfNeeded()
      val now = nowMs()
      return subscriptionRows.count { it.isActive(now) }
    }

  /**
   * `activeCountByFilter` (:255-265): a filter with nothing live gets NO entry, not a zero — the
   * chip shows nothing rather than a number a glance already sees.
   */
  fun activeCountByFilter(): Map<PopopxDiscoverFilter, Int> {
    loadIfNeeded()
    val now = nowMs()
    val live = subscriptionRows.filter { it.isActive(now) }.map { it.serviceId }
    if (live.isEmpty()) return emptyMap()
    val counts = LinkedHashMap<PopopxDiscoverFilter, Int>()
    counts[PopopxDiscoverFilter.ALL] = live.size
    for (filter in listOf(PopopxDiscoverFilter.PRODUCTIVITY, PopopxDiscoverFilter.COMPUTE, PopopxDiscoverFilter.SANCTUARY)) {
      val matching = live.count { filter.matches(it.section) }
      if (matching > 0) counts[filter] = matching
    }
    return counts
  }

  // MARK: Activating

  /**
   * `activate(_:now:)` (:273-299). The debit happens FIRST and the row write SECOND, and a write
   * that fails does not undo the debit (class KDoc item 2): the row stays in this session's memory,
   * the log line is kept verbatim in spirit, and [PopopxActivationResult.PersistenceFailed] is
   * returned where iOS threw `persistenceFailed`. `ledger` owns the wallet; this module cannot and
   * does not pretend to roll it back.
   */
  fun activate(serviceId: PopopxNodeServiceId, now: Long = nowMs()): PopopxActivationResult {
    loadIfNeeded()
    if (subscriptionRows.any { it.serviceId == serviceId }) return PopopxActivationResult.AlreadyActive(serviceId)
    val credits = serviceId.cycleCost.renewalCredits
      ?: // A metered service has no cycle to buy; a nominal figure would print a price nothing
      // charges and a balance nothing debits (:276-281).
      return PopopxActivationResult.ActivationNotSupported(serviceId)
    val charged =
      try {
        ledger.payForService(credits, PopopxDiscoverCopy.ledgerActivationNote(serviceId.title, PopopxDiscoverLimits.CYCLE_DAYS))
      } catch (_: Exception) {
        false
      }
    if (!charged) return PopopxActivationResult.ChargeRefused(serviceId, credits, ledger.balance)
    val rows = ArrayList(subscriptionRows.filter { it.serviceId != serviceId })
    rows.add(PopopxDiscoverSubscription.new(serviceId, now))
    subscriptionRows = rows
    awaitingBalance.remove(serviceId)
    if (!save()) {
      logger("discover: activation row for ${serviceId.rawValue} could not reach the keychain")
      return PopopxActivationResult.PersistenceFailed(serviceId, credits)
    }
    logger("discover: activated ${serviceId.rawValue} for $credits credits")
    return PopopxActivationResult.Charged(serviceId, credits, rows.last().expiresAtMs)
  }

  /** `setAutoRenew(_:for:)` (:301-307). Turning renewals back ON clears the notice marker, so the next lapse may warn once. */
  fun setAutoRenew(enabled: Boolean, serviceId: PopopxNodeServiceId) {
    loadIfNeeded()
    val index = subscriptionRows.indexOfFirst { it.serviceId == serviceId }
    if (index < 0) return
    val row = subscriptionRows[index]
    subscriptionRows[index] =
      if (enabled) row.copy(autoRenew = true, shortfallNoticeExpiresAtMs = null) else row.copy(autoRenew = false)
    save()
  }

  /** `stop(_:)` (:311-316): the row goes, the inbox STAYS — a cancelled service's results are still the user's proof the Mac ran. */
  fun stop(serviceId: PopopxNodeServiceId) {
    loadIfNeeded()
    subscriptionRows = ArrayList(subscriptionRows.filterNot { it.serviceId == serviceId })
    awaitingBalance.remove(serviceId)
    save()
  }

  // MARK: The cycle sweep

  /**
   * `sweep(now:)` (:326-380): per-row outcomes, never an abort — one unpaid balance must not stop
   * the other nine rows (:105-106). A charge refusal (Swift's `payForService` throw) records
   * `balanceShort` WITHOUT a notice (:355-362): the money layer said no, which the user already
   * sees as the badge; only the balance-preflight short posts (:347).
   *
   * Renewal math is `max(existingExpiry, now) + cycle` (:365, class KDoc item 3): no back-billing
   * for time the user already paid for, whatever the device was doing meanwhile.
   */
  fun sweep(now: Long = nowMs()): List<PopopxDiscoverRenewalOutcome> {
    loadIfNeeded()
    lastSweepAtMs = now
    val outcomes = ArrayList<PopopxDiscoverRenewalOutcome>()
    val rows = ArrayList(subscriptionRows)
    var changed = false
    for (index in rows.indices) {
      val row = rows[index]
      val serviceId = row.serviceId
      val credits = serviceId.cycleCost.renewalCredits
      if (credits == null) {
        outcomes.add(PopopxDiscoverRenewalOutcome.NotRenewable(serviceId))
        continue
      }
      if (!row.renewalWindowOpen(now)) {
        outcomes.add(PopopxDiscoverRenewalOutcome.NotDue(serviceId))
        continue
      }
      val balance = ledger.balance
      if (balance < credits) {
        outcomes.add(PopopxDiscoverRenewalOutcome.BalanceShort(serviceId, credits, balance))
        awaitingBalance.add(serviceId)
        changed = true
        rows[index] = postShortfallNotice(row, credits, balance)
        continue
      }
      val paid =
        try {
          ledger.payForService(credits, PopopxDiscoverCopy.ledgerRenewalNote(serviceId.title, PopopxDiscoverLimits.CYCLE_DAYS))
        } catch (_: Exception) {
          false
        }
      if (!paid) {
        // The wallet re-checked and refused. Same visible outcome as a short balance, reached by a
        // different route, recorded as one — and no notice (:356-362). The balance is RE-READ for
        // the outcome because the refusal may have moved it.
        outcomes.add(PopopxDiscoverRenewalOutcome.BalanceShort(serviceId, credits, ledger.balance))
        awaitingBalance.add(serviceId)
        changed = true
        continue
      }
      val renewed =
        row.copy(
          expiresAtMs = maxOf(row.expiresAtMs, now) + PopopxDiscoverLimits.CYCLE_MILLIS,
          lastRenewalAtMs = now,
          cyclesPaid = row.cyclesPaid + 1,
          shortfallNoticeExpiresAtMs = null,
        )
      rows[index] = renewed
      awaitingBalance.remove(serviceId)
      changed = true
      outcomes.add(PopopxDiscoverRenewalOutcome.Renewed(serviceId, credits, renewed.expiresAtMs))
      logger("discover: renewed ${serviceId.rawValue}, cycle ${renewed.cyclesPaid}")
    }
    if (changed) {
      subscriptionRows = rows
      save()
    }
    return outcomes
  }

  /** `start()`/`onSceneActive(now:)` (:190-202) — trigger 1 of 2. See the class KDoc. */
  fun onForeground(now: Long = nowMs()): List<PopopxDiscoverRenewalOutcome> {
    loadIfNeeded()
    return sweep(now)
  }

  /** The plaza's `.refreshable { data.sweep() }` (PopopxDiscoverView.swift:79) — trigger 2 of 2. */
  fun onPullToRefresh(now: Long = nowMs()): List<PopopxDiscoverRenewalOutcome> {
    loadIfNeeded()
    return sweep(now)
  }

  /**
   * `postShortfallNotice` (:394-432): ONE notice per lapse, keyed to the expiry the notice was
   * posted for — a service that stays unpaid for a week must not grow the notification list on
   * every launch (:391-393, :400). The marker is set even when notifications are unauthorised, so
   * permission arriving later does not retroactively spam the same lapse; the in-app badge carries
   * the truth meanwhile. Returns the row with its marker updated.
   */
  private fun postShortfallNotice(row: PopopxDiscoverSubscription, required: Int, balance: Int): PopopxDiscoverSubscription {
    if (row.shortfallNoticeExpiresAtMs == row.expiresAtMs) return row
    val serviceId = row.serviceId
    awaitingBalance.add(serviceId)
    if (!notificationsAuthorised()) {
      logger("discover: shortfall notice suppressed for ${serviceId.rawValue}, notifications not authorised")
      return row.copy(shortfallNoticeExpiresAtMs = row.expiresAtMs)
    }
    val notice =
      PopopxShortfallNotice(
        serviceId = serviceId,
        title = PopopxDiscoverCopy.SHORTFALL_TITLE,
        body = PopopxDiscoverCopy.shortfallBody(serviceId.title, required, balance),
        // The delivery identity, spelled as iOS builds it (:418-419): one request per expiry.
        requestIdentifier = "popopx.discover.shortfall.${serviceId.rawValue}.${row.expiresAtMs}",
        channelId = PopopxDiscoverLimits.SHORTFALL_CHANNEL_ID,
      )
    if (!shortfallPoster(notice)) {
      // A notice this device could not post is not retried forever and not reported as posted
      // (:426-431) — the marker above already stands, which IS the no-retry rule.
      logger("discover: shortfall notice could not be posted")
    }
    return row.copy(shortfallNoticeExpiresAtMs = row.expiresAtMs)
  }

  // MARK: Inbox

  /**
   * `recordInbound(text:fromPairedNode:now:)` (:443-447).
   *
   * The caller supplies `fromPairedNode`, and this engine NEVER infers it: an unpaired text that
   * looks like a result card returns null here, which on iOS means the bubble renders exactly as
   * it arrived — the result card is a renderer, not a filter ([PopopxNodeResultCard] KDoc).
   */
  fun recordInboundText(text: String, fromPairedNode: Boolean, now: Long = nowMs()): PopopxNodeResultCard? {
    loadIfNeeded()
    val card = PopopxNodeResultCard.detect(text, fromPairedNode, now) ?: return null
    return storeCard(card)
  }

  /** `recordInbound(command:now:)` (:453-456): a marked NODE_CMD that came back — the inbox is the only place it can be read. */
  fun recordInboundCommand(command: PopopxNodeCommand, now: Long = nowMs()): PopopxNodeResultCard {
    loadIfNeeded()
    return storeCard(PopopxNodeResultCard.decodeCommand(command, now))
  }

  /** `store(_:)` (:458-467): newest first, capped at [PopopxDiscoverLimits.MAXIMUM_INBOX_ROWS] per service. */
  private fun storeCard(card: PopopxNodeResultCard): PopopxNodeResultCard {
    val rows = inboxRows.getOrPut(card.serviceId.rawValue) { ArrayList() }
    rows.add(0, card)
    if (rows.size > PopopxDiscoverLimits.MAXIMUM_INBOX_ROWS) {
      repeat(rows.size - PopopxDiscoverLimits.MAXIMUM_INBOX_ROWS) { rows.removeAt(rows.size - 1) }
    }
    save()
    return card
  }

  /** `results(for:)` (:469-472), newest first. */
  fun resultsFor(serviceId: PopopxNodeServiceId): List<PopopxNodeResultCard> {
    loadIfNeeded()
    return inboxRows[serviceId.rawValue]?.toList() ?: emptyList()
  }

  // MARK: Pairing and bonding

  /**
   * The sheet's paste-accept path (MacNodePairingSheet.swift:179-198), in the iOS order:
   * trimmed text, empty means ignore (not even a notice), the eco protocol gets first refusal on
   * anything that is its own deep link, and ONLY THEN the pairing decode. Every pairing failure
   * collapses to [PopopxPairingAccept.Rejected], whose only user-visible content is the one
   * generic sentence — the typed reason stays inside [PopopxNodePairing.evaluate].
   */
  fun acceptPastedCode(text: String, now: Long = nowMs()): PopopxPairingAccept {
    val trimmed = text.trim { it.isWhitespace() }
    if (trimmed.isEmpty()) return PopopxPairingAccept.Ignored
    if (ecoLinkConsumed(trimmed)) return PopopxPairingAccept.HandledByAnotherProtocol
    return when (val verdict = PopopxNodePairing.evaluate(trimmed, now)) {
      is PopopxPairingVerdict.Accepted -> PopopxPairingAccept.Pending(verdict.offer)
      is PopopxPairingVerdict.Rejected -> PopopxPairingAccept.Rejected
    }
  }

  /**
   * `bond(_:now:)` (:520-525): the pending record every accepted offer leaves, even before a chat
   * exists — `canAttemptHandshake` needs it. iOS ignores the keystore result here (`_ = encode`,
   * :523 via :213-219); this returns it so a caller CAN say "bonded, but not yet saved" instead of
   * guessing (deviation, reported).
   */
  fun bond(offer: PopopxNodePairingOffer, now: Long = nowMs()): Boolean {
    loadIfNeeded()
    bindingRecord = PopopxMacNodeBinding.of(offer, now)
    logger("discover: bonded node ${offer.nodeId.take(8)}")
    return saveBinding()
  }

  /**
   * `attach(contactId:displayName:)` (:531-538): the conversation the user just opened with the
   * node, recorded EXPLICITLY — nothing on this device can tell "the chat for the Mac" from "the
   * chat for a person", and a wrong guess sends control signals into someone's private thread.
   */
  fun attach(contactId: Long, displayName: String) {
    loadIfNeeded()
    val record = bindingRecord ?: return
    bindingRecord = record.copy(contactId = contactId, contactDisplayName = displayName)
    saveBinding()
  }

  fun renameBinding(label: String) {
    loadIfNeeded()
    val record = bindingRecord ?: return
    bindingRecord = record.copy(deviceLabel = label)
    saveBinding()
  }

  /** `confirmHandshake()` (:548-554): once confirmed it is never re-written. */
  fun confirmHandshake() {
    loadIfNeeded()
    val record = bindingRecord ?: return
    if (record.handshakeConfirmed) return
    bindingRecord = record.copy(handshakeConfirmed = true)
    saveBinding()
  }

  /**
   * `unbind()` (:556-560): forgets the node, keeps subscriptions, inbox and credits untouched. The
   * FEED goes with the node, unlike the inbox: an inbox row is the user's own proof that a service ran, while
   * a feed is content only that node's key can vouch for, and leaving it on screen after unbinding would say
   * "your Mac" to a Mac this device no longer trusts. Also unpins the TOFU key, so a later re-pairing re-pins.
   */
  fun unbind() {
    loadIfNeeded()
    bindingRecord = null
    feedSnapshotRecord = null
    channelsSnapshotRecord = null
    tipsSnapshotRecord = null
    writeFeed()
    writeChannels()
    writeTips()
    saveBinding()
  }

  /**
   * `eraseLocalState()` (:565-572) — the non-duress "clear my data" path; the emergency wipe on iOS
   * reaches the same slots through `PopopxCommerceKeychain.removeAll()`. Note the iOS ordering
   * quirk kept: memory is cleared BEFORE the saves, which is what makes `save()` write the empty
   * list — and an empty list REMOVES the account (:205-206), which is why removal works here.
   */
  fun eraseLocalState() {
    subscriptionRows = ArrayList()
    inboxRows.clear()
    bindingRecord = null
    feedSnapshotRecord = null
    channelsSnapshotRecord = null
    tipsSnapshotRecord = null
    awaitingBalance.clear()
    loaded = true
    save()
    saveBinding()
    writeFeed()
    writeChannels()
    writeTips()
    defaults.remove(PopopxDiscoverStore.KEY_UPDATE_DECISIONS)
  }

  // MARK: Node command path

  /**
   * `dispatch(_:now:)` (:489-499). The refusal order is the Swift's, and each guard is load-bearing:
   * `isAcceptedByNode` first because a command the host's own parser rejects is a bug the user
   * would discover by reading a card in another language (:485-488); the contact next; and a
   * RENEWABLE service only while its status `isUsable` — a metered service has no cycle status to
   * gate on and dispatches freely. Delivery confirms the handshake (:497).
   */
  fun dispatch(action: PopopxNodeMenuAction, now: Long = nowMs()): Boolean {
    loadIfNeeded()
    val command = action.command
    val contactId = nodeContactId
    if (!command.isAcceptedByNode || contactId == null) return false
    if (action.serviceId.cycleCost.renewalCredits != null && !statusFor(action.serviceId, now).isUsable) return false
    val delivered =
      try {
        nodeCommandSender(command, contactId)
      } catch (_: Exception) {
        false
      }
    if (delivered) confirmHandshake()
    return delivered
  }

  /**
   * The same dispatch for callers that own an async transport. `shared` leaves [nodeCommandSender]
   * at its refusing default (it is a constructor seam only tests and hosts can install), so on a
   * device the sync form can only ever answer false; the room UI injects
   * `PopopxSilentSignalingRouter.sendNodeCommand` here instead of hard-wiring a second outbound
   * path into this module. Guard order and the confirm-on-delivery rule are identical to the sync
   * form; the Bool still means "accepted by SMP", never "done on the Mac".
   */
  suspend fun dispatch(
    action: PopopxNodeMenuAction,
    send: suspend (commandPayload: String, contactId: Long) -> Boolean,
  ): Boolean {
    loadIfNeeded()
    val command = action.command
    val contactId = nodeContactId
    if (!command.isAcceptedByNode || contactId == null) return false
    if (action.serviceId.cycleCost.renewalCredits != null && !statusFor(action.serviceId).isUsable) return false
    val payload = command.encode() ?: return false
    val delivered =
      try {
        send(payload, contactId)
      } catch (_: Exception) {
        false
      }
    if (delivered) confirmHandshake()
    return delivered
  }

  /**
   * `sendHandshake(now:)` (:507-516). MEASURED, and it contradicts the feature's own name file:
   * the handshake does NOT use a `system::pair_ack` form — the host's parser rejects any serviceId
   * outside its ten engines (`NodeWire.parseCommand`, MacNodeModels.swift:127-128, cited at
   * :502-506), so `edge_compute_mesh::status` with a pairing probe is the real shape: engine-known,
   * model-free, argument-free.
   */
  fun sendHandshake(now: Long = nowMs()): Boolean {
    loadIfNeeded()
    val contactId = nodeContactId ?: return false
    val command = PopopxNodeCommand(PopopxNodeServiceId.EdgeComputeMesh, "status", "{\"probe\":\"pairing\"}")
    val delivered =
      try {
        nodeCommandSender(command, contactId)
      } catch (_: Exception) {
        false
      }
    if (delivered) confirmHandshake()
    return delivered
  }

  // MARK: Discover feed ingest

  /**
   * The one place a `feed.json` becomes stored state. Every decision — structure, per-item digest, per-item
   * signature, envelope signature, TOFU key, strict recency, the 60-row ceiling — is
   * [PopopxNodeFeedWire.ingest]'s and is tested there against the pinned vectors; this method only adds the
   * persistence half and the rule that a REFUSAL CAN STILL WRITE.
   *
   * That rule is not sloppiness: on a key mismatch the returned state carries `keyChangedAtMs`, and dropping
   * that write would lose the one fact the panel needs in order to tell the user its content stopped updating
   * instead of quietly showing a week-old feed as if it were live.
   */
  fun ingestNodeFeed(data: ByteArray, now: Long = nowMs()): PopopxNodeFeedApply {
    loadIfNeeded()
    val apply = PopopxNodeFeedWire.ingest(data, feedSnapshotRecord, now)
    when (apply) {
      is PopopxNodeFeedApply.Stored -> {
        feedSnapshotRecord = apply.snapshot
        writeFeed()
      }
      is PopopxNodeFeedApply.Refused -> {
        // Identity compares by value, so this guard is about not re-writing an untouched snapshot.
        val warned = apply.state
        if (warned != null && warned != feedSnapshotRecord && warned.keyChangedAtMs != null) {
          feedSnapshotRecord = warned
          writeFeed()
        }
      }
    }
    val outcome = when (apply) {
      is PopopxNodeFeedApply.Stored -> "stored"
      is PopopxNodeFeedApply.Refused -> "refused: ${apply.reason}"
    }
    logger("discover: feed ingest $outcome")
    return apply
  }

  /**
   * The one place a `channels.json` becomes stored state; same split of duties as [ingestNodeFeed] — all
   * cryptography is [PopopxChannelsWire.ingest]'s, this method persists, republishes to
   * [PopopxChannelsCatalog] (the player's trust anchor), and keeps the rule that a REFUSAL CAN STILL WRITE
   * (the key-changed stamp must survive).
   */
  fun ingestNodeChannels(data: ByteArray, now: Long = nowMs()): PopopxChannelsApply {
    loadIfNeeded()
    val apply = PopopxChannelsWire.ingest(data, channelsSnapshotRecord, now)
    when (apply) {
      is PopopxChannelsApply.Stored -> {
        channelsSnapshotRecord = apply.snapshot
        writeChannels()
      }
      is PopopxChannelsApply.Refused -> {
        val warned = apply.state
        if (warned != null && warned != channelsSnapshotRecord && warned.keyChangedAtMs != null) {
          channelsSnapshotRecord = warned
          writeChannels()
        }
      }
    }
    PopopxChannelsCatalog.publish(channelsSnapshotRecord)
    val outcome = when (apply) {
      is PopopxChannelsApply.Stored -> "stored"
      is PopopxChannelsApply.Refused -> "refused: ${apply.reason}"
    }
    logger("discover: channels ingest $outcome")
    return apply
  }

  /**
   * The one place a `manifest.json` becomes stored state; same split of duties as [ingestNodeChannels].
   * All signature and shape decisions are [PopopxTipsWire.ingest]'s; this persists, republishes to
   * [PopopxTipsCatalog], and keeps the rule that a REFUSAL CAN STILL WRITE (the key-changed stamp).
   */
  fun ingestNodeManifest(data: ByteArray, now: Long = nowMs()): PopopxTipsApply {
    loadIfNeeded()
    val apply = PopopxTipsWire.ingest(data, tipsSnapshotRecord, now)
    when (apply) {
      is PopopxTipsApply.Stored -> {
        tipsSnapshotRecord = apply.snapshot
        writeTips()
      }
      is PopopxTipsApply.Refused -> {
        val warned = apply.state
        if (warned != null && warned != tipsSnapshotRecord && warned.keyChangedAtMs != null) {
          tipsSnapshotRecord = warned
          writeTips()
        }
      }
    }
    PopopxTipsCatalog.publish(tipsSnapshotRecord)
    val outcome = when (apply) {
      is PopopxTipsApply.Stored -> "stored"
      is PopopxTipsApply.Refused -> "refused: ${apply.reason}"
    }
    logger("discover: tips manifest ingest $outcome")
    return apply
  }

  /**
   * The seam the P2P relay round calls at the end of a duty window: accumulate the local ledger and hand
   * back the ticket when the work crossed [PopopxTipsWire.MINIMUM_TICKET_BYTES]. Sending the ticket is the
   * caller's job (it owns the E2E session); this method only refuses to lie about work that did not happen.
   *
   * The round feeding this seam is Relay-First by hard rule: cross-network shards go blind through the
   * POPOPX encrypted relay only, never via public DHT or unauthenticated direct connections (direct only
   * on same-Wi-Fi Cabin discovery or the user's explicit "allow public direct" setting); mirroring is
   * scoped to followed members of the same channel, never a cross-channel subscription broadcast;
   * relay-cached shards are ciphertext with LRU + TTL cleanup.
   */
  fun recordRelaySession(bytes: Long, seconds: Long, now: Long = nowMs()): PopopxComputeTicket? {
    loadIfNeeded()
    if (bytes <= 0L || seconds <= 0L) return null
    val totals = readRelayLedger()
    writeRelayLedger(totals.first + bytes, totals.second + seconds)
    return PopopxTipsWire.relayTicket(bytes, seconds, now)
  }

  // MARK: Update card decisions

  /**
   * Which answer this device already sent for one `::POPOPX_UPD::v1` receipt, or null.
   *
   * [receiptKey] is a digest of the node's own single-use HMAC command, not of the version: re-answering a
   * spent receipt would not install anything twice, it would ask the node to make a second decision it has
   * already made, and a card that silently re-sends is worse than one that looks inert.
   *
   * One blob, not one settings key per receipt, because the emergency wipe has to be able to empty it: with
   * prefix keys there is no index to clear and `eraseLocalState` would leave the answers behind while iOS's
   * `PopopxCommerceKeychain.remove(.discoverUpdateDecisions)` removes the same record outright. A torn blob
   * reads as "nothing answered", which lets a card send once — the node still refuses a spent receipt, so
   * losing this record costs a message, not an install.
   */
  fun nodeUpdateDecision(receiptKey: String): String? = readUpdateDecisions()[receiptKey]

  fun recordNodeUpdateDecision(receiptKey: String, decision: PopopxNodeUpdateDecision) {
    val decisions = readUpdateDecisions()
    decisions[receiptKey] = decision.rawValue
    writeUpdateDecisions(decisions)
  }

  // MARK: Storage plumbing

  private fun subscriptionText(): String =
    popopxJsonArrayText(subscriptionRows.map { PopopxDiscoverSubscription.toJson(it) })

  private fun readSubscriptionRows(): MutableList<PopopxDiscoverSubscription> {
    val bytes = PopopxEcoSecrets.read(PopopxDiscoverStore.ACCOUNT_SUBSCRIPTIONS, defaults) ?: return ArrayList()
    val parsed = popopxJsonDecode(bytes.decodeToString()) as? JsonArray ?: return ArrayList()
    val rows = ArrayList<PopopxDiscoverSubscription>()
    for (element in parsed) {
      val obj = element as? JsonObject ?: continue
      val row = PopopxDiscoverSubscription.fromJson(obj) ?: continue
      rows.add(row)
    }
    return rows
  }

  private fun readBinding(): PopopxMacNodeBinding? {
    val bytes = PopopxEcoSecrets.read(PopopxDiscoverStore.ACCOUNT_NODE_BINDING, defaults) ?: return null
    val obj = popopxJsonDecode(bytes.decodeToString()) as? JsonObject ?: return null
    return PopopxMacNodeBinding.fromJson(obj)
  }

  private fun readInboxInto(target: LinkedHashMap<String, MutableList<PopopxNodeResultCard>>) {
    val text = defaults.getStringOrNull(PopopxDiscoverStore.KEY_INBOX) ?: return
    val obj = popopxJsonDecode(text) as? JsonObject ?: return
    for ((key, element) in obj) {
      val serviceId = PopopxNodeServiceId.from(key) ?: continue // an unknown service id drops its rows, as an unknown Codable enum key would
      val array = element as? JsonArray ?: continue
      val cards = ArrayList<PopopxNodeResultCard>()
      for (item in array) {
        val card = PopopxNodeResultCard.fromJson(item as? JsonObject ?: continue) ?: continue
        cards.add(card)
      }
      if (cards.isNotEmpty()) target[key] = cards
    }
  }

  private fun writeInboxPlain() {
    val members = LinkedHashMap<String, JsonElement>()
    for ((key, cards) in inboxRows) {
      members[key] = JsonArray(cards.map { PopopxNodeResultCard.toJson(it) })
    }
    defaults.putString(PopopxDiscoverStore.KEY_INBOX, JsonObject(members).toString())
  }

  /**
   * Plain settings, not the keystore, for the same reason the inbox is: this is display data the node signed,
   * already public to anyone holding the phone, and the 60-row ceiling exists partly to keep it inside what one
   * settings write can carry. A torn or hand-edited blob reads as "no feed", which is the panel's default.
   */
  private fun readFeed(): PopopxNodeFeedSnapshot? {
    val text = defaults.getStringOrNull(PopopxDiscoverStore.KEY_FEED) ?: return null
    return PopopxNodeFeedSnapshot.fromJson(popopxJsonDecode(text))
  }

  private fun writeFeed() {
    val snapshot = feedSnapshotRecord
    if (snapshot == null) {
      defaults.remove(PopopxDiscoverStore.KEY_FEED)
    } else {
      defaults.putString(PopopxDiscoverStore.KEY_FEED, PopopxNodeFeedSnapshot.toJson(snapshot).toString())
    }
  }

  /** Same slot class as [readFeed]: signed display data, plain settings, torn blob reads as "no catalog". */
  private fun readChannels(): PopopxChannelsSnapshot? {
    val text = defaults.getStringOrNull(PopopxDiscoverStore.KEY_CHANNELS) ?: return null
    return PopopxChannelsSnapshot.fromJson(popopxJsonDecode(text))
  }

  private fun writeChannels() {
    val snapshot = channelsSnapshotRecord
    if (snapshot == null) {
      defaults.remove(PopopxDiscoverStore.KEY_CHANNELS)
    } else {
      defaults.putString(PopopxDiscoverStore.KEY_CHANNELS, PopopxChannelsSnapshot.toJson(snapshot).toString())
    }
  }

  /** Same slot class as [readChannels]: signed display data, plain settings, torn blob reads as "no manifest". */
  private fun readTips(): PopopxTipsSnapshot? {
    val text = defaults.getStringOrNull(PopopxDiscoverStore.KEY_TIPS_MANIFEST) ?: return null
    return PopopxTipsSnapshot.fromJson(popopxJsonDecode(text))
  }

  private fun writeTips() {
    val snapshot = tipsSnapshotRecord
    if (snapshot == null) {
      defaults.remove(PopopxDiscoverStore.KEY_TIPS_MANIFEST)
    } else {
      defaults.putString(PopopxDiscoverStore.KEY_TIPS_MANIFEST, PopopxTipsSnapshot.toJson(snapshot).toString())
    }
  }

  /** Cumulative relay bytes/seconds; a torn blob reads as (0, 0) — losing totals costs a ledger line, not work. */
  private fun readRelayLedger(): Pair<Long, Long> {
    val text = defaults.getStringOrNull(PopopxDiscoverStore.KEY_TIPS_RELAY_LEDGER) ?: return 0L to 0L
    val obj = popopxJsonDecode(text) as? JsonObject ?: return 0L to 0L
    fun strict(key: String): Long? {
      val primitive = obj[key] as? JsonPrimitive ?: return null
      if (primitive.isString) return null
      return primitive.content.toLongOrNull()
    }
    return (strict("bytes") ?: 0L).coerceAtLeast(0L) to (strict("seconds") ?: 0L).coerceAtLeast(0L)
  }

  private fun writeRelayLedger(bytes: Long, seconds: Long) {
    val members = LinkedHashMap<String, JsonElement>()
    members["bytes"] = JsonPrimitive(bytes)
    members["seconds"] = JsonPrimitive(seconds)
    defaults.putString(PopopxDiscoverStore.KEY_TIPS_RELAY_LEDGER, JsonObject(members).toString())
  }

  private fun readUpdateDecisions(): MutableMap<String, String> {
    val text = defaults.getStringOrNull(PopopxDiscoverStore.KEY_UPDATE_DECISIONS) ?: return mutableMapOf()
    val obj = popopxJsonDecode(text) as? JsonObject ?: return mutableMapOf()
    val decisions = mutableMapOf<String, String>()
    for ((key, element) in obj) {
      val value = (element as? JsonPrimitive)?.contentOrNull ?: continue
      if (PopopxNodeUpdateDecision.from(value) != null) decisions[key] = value
    }
    return decisions
  }

  private fun writeUpdateDecisions(decisions: Map<String, String>) {
    if (decisions.isEmpty()) {
      defaults.remove(PopopxDiscoverStore.KEY_UPDATE_DECISIONS)
      return
    }
    val members = LinkedHashMap<String, JsonElement>(decisions.size)
    decisions.forEach { (key, value) -> members[key] = JsonPrimitive(value) }
    defaults.putString(PopopxDiscoverStore.KEY_UPDATE_DECISIONS, JsonObject(members).toString())
  }
}

/** Where this module's data rests on the device. Account names mirror iOS's Keychain slots (:26-29, `PopopxCommerceKeychainItem`). */
object PopopxDiscoverStore {
  /** keystore: `[PopopxDiscoverSubscription]` JSON — a paid entitlement list, secret by meaning. */
  const val ACCOUNT_SUBSCRIPTIONS = "popopx.discover.subscriptions"

  /** keystore: the one `PopopxMacNodeBinding` JSON — it names the node's key, same class of data. */
  const val ACCOUNT_NODE_BINDING = "popopx.discover.node.binding"

  /** plain settings: the whole inbox as one JSON object (class KDoc explains the split). */
  const val KEY_INBOX = "popopx.discover.inbox"

  /** plain settings: the last accepted `feed.json`, with the key that signed it (see [readFeed]). */
  const val KEY_FEED = "popopx.discover.feed.items"

  /** plain settings: the last accepted `channels.json`, with its own pinned key (see [readChannels]). */
  const val KEY_CHANNELS = "popopx.discover.channels.items"

  /** plain settings: the last accepted `manifest.json`, with its own pinned key (see [readTips]). */
  const val KEY_TIPS_MANIFEST = "popopx.discover.tips.manifest"

  /** plain settings: the compute-tip duty switch the user flipped (not a secret, not account state). */
  const val KEY_TIPS_COMPUTE_ENABLED = "popopx.tips.compute.enabled"

  /** plain settings: cumulative relay bytes/seconds for the local ledger line (see [readRelayLedger]). */
  const val KEY_TIPS_RELAY_LEDGER = "popopx.tips.relay.ledger"

  /**
   * plain settings, one JSON object of `receipt digest -> approved|snoozed`: the `::POPOPX_UPD::v1` cards'
   * local memory that a single-use receipt was already echoed. One blob rather than one key per receipt so
   * `eraseLocalState` can remove all of it, which is what iOS's Keychain slot makes possible there.
   */
  const val KEY_UPDATE_DECISIONS = "popopx.discover.node.update.decisions"
}

/**
 * The wallet, as the Discover module needs it (Swift: `PopopxCreditsManager.shared.balance` and
 * `.payForService(amount:note:)`, :282, :342-351). `chat.popopx.common.commerce` is another
 * agent's lane; the app wires this seam to it. [balance] is read PER ROW during a sweep (:342),
 * because the first renewal may debit the wallet the second row is about to ask.
 */
interface PopopxDiscoverLedger {
  val balance: Int

  /** True = charged. False mirrors a thrown `payForService` (insufficient balance, closed wallet). */
  fun payForService(amount: Int, note: String): Boolean

  companion object {
    /** An unwired wallet: nothing held, nothing chargeable. A fresh build behaves like an empty account. */
    val UNPAID: PopopxDiscoverLedger =
      object : PopopxDiscoverLedger {
        override val balance: Int get() = 0

        override fun payForService(amount: Int, note: String): Boolean = false
      }
  }
}

/** One activated service (DiscoverSubscriptionManager.swift:38-88). Keys are the iOS Codable member names. */
data class PopopxDiscoverSubscription(
  val serviceId: PopopxNodeServiceId,
  val activatedAtMs: Long,
  val expiresAtMs: Long,
  val autoRenew: Boolean,
  val cyclesPaid: Int,
  val lastRenewalAtMs: Long?,
  val shortfallNoticeExpiresAtMs: Long?,
) {
  val id: String get() = serviceId.rawValue

  /** `isActive(at:)` (:68-70): the expiry instant itself is already inactive. */
  fun isActive(nowMs: Long): Boolean = nowMs < expiresAtMs

  /** `millisecondsRemaining(at:)` (:72-74): negative once expired, and the sweep must not clamp it away. */
  fun millisecondsRemaining(nowMs: Long): Long = expiresAtMs - nowMs

  /** `daysRemaining(at:)` (:76-78): whole days left, floored at zero. */
  fun daysRemaining(nowMs: Long): Int = (millisecondsRemaining(nowMs).coerceAtLeast(0L) / 1_000L / PopopxDiscoverLimits.SECONDS_PER_DAY).toInt()

  /**
   * `renewalWindowOpen(at:)` (:83-88): auto-renew on, the cycle priced in credits, the row still
   * ACTIVE, and at most 24 h of validity left — the window refuses to take money for time the
   * user already bought (:80-82), and a row already past expiry is not renewed here at all: it
   * stays visible as `awaitingBalance`/`expired` until the user tops up and the next sweep… which,
   * MEASURED, still requires `isActive`, so a lapsed cycle is revived only by re-activating.
   */
  fun renewalWindowOpen(nowMs: Long): Boolean =
    autoRenew &&
      serviceId.cycleCost.renewalCredits != null &&
      isActive(nowMs) &&
      millisecondsRemaining(nowMs) <= PopopxDiscoverLimits.RENEWAL_WINDOW_MILLIS

  /** `init(serviceId:now:)` (:55-64). MEASURED: auto-renew starts ON — `autoRenew = true`, :60 —
   * even though the detail sheet's comment claims the default is off (DiscoverServiceDetailSheet.swift);
   * the row constructor is the behaviour, the comment is prose. Cycles paid starts at 1: the first
   * activation IS a paid cycle. */
  companion object {
    fun new(serviceId: PopopxNodeServiceId, nowMs: Long): PopopxDiscoverSubscription =
      PopopxDiscoverSubscription(
        serviceId = serviceId,
        activatedAtMs = nowMs,
        expiresAtMs = nowMs + PopopxDiscoverLimits.CYCLE_MILLIS,
        autoRenew = true,
        cyclesPaid = 1,
        lastRenewalAtMs = null,
        shortfallNoticeExpiresAtMs = null,
      )

    fun fromJson(json: JsonObject): PopopxDiscoverSubscription? {
      val serviceId =
        PopopxNodeServiceId.from((json["serviceId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null)
          ?: return null
      val activatedAtMs = json.longOf("activatedAtMs") ?: return null
      val expiresAtMs = json.longOf("expiresAtMs") ?: return null
      val autoRenew = json.booleanOf("autoRenew") ?: return null
      val cyclesPaid = json.intOf("cyclesPaid") ?: return null
      return PopopxDiscoverSubscription(
        serviceId = serviceId,
        activatedAtMs = activatedAtMs,
        expiresAtMs = expiresAtMs,
        autoRenew = autoRenew,
        cyclesPaid = cyclesPaid,
        lastRenewalAtMs = json.longOfOrNull("lastRenewalAtMs"),
        shortfallNoticeExpiresAtMs = json.longOfOrNull("shortfallNoticeExpiresAtMs"),
      )
    }

    private fun JsonObject.longOf(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()

    private fun JsonObject.intOf(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

    private fun JsonObject.booleanOf(key: String): Boolean? =
      (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.let { if (it == "true") true else if (it == "false") false else null }

    /** Absent OR JSON null reads as null (Codable's decodeIfPresent); a wrong type drops the row. */
    private fun JsonObject.longOfOrNull(key: String): Long? {
      val element = this[key] ?: return null
      val primitive = element as? JsonPrimitive ?: return null
      if (primitive is JsonNull || primitive.isString) return null
      return primitive.content.toLongOrNull()
    }

    fun toJson(row: PopopxDiscoverSubscription): JsonObject {
      val members = LinkedHashMap<String, JsonElement>()
      members["serviceId"] = JsonPrimitive(row.serviceId.rawValue)
      members["activatedAtMs"] = JsonPrimitive(row.activatedAtMs)
      members["expiresAtMs"] = JsonPrimitive(row.expiresAtMs)
      members["autoRenew"] = JsonPrimitive(row.autoRenew)
      members["cyclesPaid"] = JsonPrimitive(row.cyclesPaid)
      row.lastRenewalAtMs?.let { members["lastRenewalAtMs"] = JsonPrimitive(it) }
      row.shortfallNoticeExpiresAtMs?.let { members["shortfallNoticeExpiresAtMs"] = JsonPrimitive(it) }
      return JsonObject(members)
    }
  }
}

/** `PopopxDiscoverRenewalOutcome` (:107-118): what one row's renewal attempt reported, per row, never an abort. */
sealed class PopopxDiscoverRenewalOutcome {
  abstract val serviceId: PopopxNodeServiceId

  data class Renewed(override val serviceId: PopopxNodeServiceId, val credits: Int, val expiresAtMs: Long) : PopopxDiscoverRenewalOutcome()

  data class NotDue(override val serviceId: PopopxNodeServiceId) : PopopxDiscoverRenewalOutcome()

  data class BalanceShort(override val serviceId: PopopxNodeServiceId, val required: Int, val balance: Int) : PopopxDiscoverRenewalOutcome()

  data class NotRenewable(override val serviceId: PopopxNodeServiceId) : PopopxDiscoverRenewalOutcome()
}

/**
 * The badge both the plaza and the detail sheet read (:122-150), so "is this service running" has
 * one answer. [isUsable] is the gate [PopopxSubscriptionEngine.dispatch] obeys: `awaitingBalance`
 * LOOKS active to a badge but is never a free day of compute (:142-149).
 */
sealed class PopopxDiscoverServiceStatus {
  data object NotActivated : PopopxDiscoverServiceStatus()

  data class Active(val autoRenew: Boolean) : PopopxDiscoverServiceStatus()

  data class ExpiringToday(val autoRenew: Boolean) : PopopxDiscoverServiceStatus()

  data class AwaitingBalance(val daysOverdue: Int) : PopopxDiscoverServiceStatus()

  data object Expired : PopopxDiscoverServiceStatus()

  data object Metered : PopopxDiscoverServiceStatus()

  /** `label` (:130-140), spelled from the iOS localization keys — see the catalog file's header for why keys are the values here. */
  val label: String
    get() =
      when (this) {
        NotActivated -> PopopxDiscoverCopy.STATUS_NOT_SUBSCRIBED
        is Active -> if (autoRenew) PopopxDiscoverCopy.STATUS_RUNNING_AUTO_RENEW else PopopxDiscoverCopy.STATUS_RUNNING
        is ExpiringToday -> PopopxDiscoverCopy.STATUS_EXPIRING_SOON
        is AwaitingBalance -> PopopxDiscoverCopy.STATUS_NEEDS_BALANCE
        Expired -> PopopxDiscoverCopy.STATUS_PAUSED
        Metered -> PopopxDiscoverCopy.USAGE_BASED_PRICE
      }

  val isUsable: Boolean
    get() =
      when (this) {
        is Active, is ExpiringToday, Metered -> true
        NotActivated, is AwaitingBalance, Expired -> false
      }
}

/** What [PopopxSubscriptionEngine.activate] reports. iOS throws two of these and returns void for the rest; the sealed type says all five. */
sealed class PopopxActivationResult {
  data class Charged(val serviceId: PopopxNodeServiceId, val credits: Int, val expiresAtMs: Long) : PopopxActivationResult()

  /** `guard subscription(for:) == nil else { return }` (:275) — not an error, a no-op. */
  data class AlreadyActive(val serviceId: PopopxNodeServiceId) : PopopxActivationResult()

  /** `PopopxDiscoverError.activationNotSupported` (:276-281): the mesh node, priced per job. */
  data class ActivationNotSupported(val serviceId: PopopxNodeServiceId) : PopopxActivationResult() {
    val notice: String get() = PopopxDiscoverCopy.activationNotSupportedNotice(serviceId.title)
  }

  /** The wallet refused the debit: no row was written, no money moved that this call retries blindly. */
  data class ChargeRefused(val serviceId: PopopxNodeServiceId, val required: Int, val balance: Int) : PopopxActivationResult() {
    val notice: String get() = PopopxDiscoverCopy.insufficientCreditsNotice(serviceId.title, required, balance)
  }

  /**
   * `PopopxDiscoverError.persistenceFailed` (:290-296): the DEBIT IS COMMITTED and NOT rolled back,
   * the row lives in memory for this session, and the next launch re-reads the truth from the
   * keystore. Surfaced, never hidden — that is the point of the type existing.
   */
  data class PersistenceFailed(val serviceId: PopopxNodeServiceId, val creditsCharged: Int) : PopopxActivationResult() {
    val notice: String get() = PopopxDiscoverCopy.PERSISTENCE_FAILED_NOTICE
  }
}

/** The one notice the engine may post (Swift: an `UNNotificationRequest`, :407-425). All fields are wire-fixed strings. */
data class PopopxShortfallNotice(
  val serviceId: PopopxNodeServiceId,
  val title: String,
  val body: String,
  /** "popopx.discover.shortfall.<raw>.<expiresAtMs>" (:418-419): the dedupe identity, one request per expiry. */
  val requestIdentifier: String,
  /** [PopopxDiscoverLimits.SHORTFALL_CHANNEL_ID], the literal. */
  val channelId: String,
)

/** What the paste field does with a pasted string (MacNodePairingSheet.swift:179-198). */
sealed class PopopxPairingAccept {
  /** Empty paste: ignored without a notice — deleting the code you pasted is not worth an alert. */
  data object Ignored : PopopxPairingAccept()

  /** The text belonged to another protocol and that protocol took it (class seam KDoc). */
  data object HandledByAnotherProtocol : PopopxPairingAccept()

  /** Verified and live. The view decides whether to [PopopxSubscriptionEngine.bond]; pairing never auto-bonds. */
  data class Pending(val offer: PopopxNodePairingOffer) : PopopxPairingAccept()

  /**
   * Every other outcome — not a code, bad signature, stale, wrong type — collapsed into ONE public
   * value carrying only the generic sentence. That is the anti-oracle contract
   * (MacNodePairingSheet.swift:177-178): the caller structurally cannot tell "not a code" from
   * "forged code". Tests read the typed reason from [PopopxNodePairing.evaluate], not from here.
   */
  data object Rejected : PopopxPairingAccept() {
    val userNotice: String get() = PopopxDiscoverCopy.GENERIC_PAIRING_NOTICE
  }
}

/**
 * The copy this module's BEHAVIOUR depends on. Pairing notices, ledger remarks and the notice body
 * are stored or matched downstream, so they live here as constants, not in a resource layer
 * (rationale: PopopxDiscoverCatalog.kt header). Values are the iOS English keys, verbatim.
 */
object PopopxDiscoverCopy {
  /** `DiscoverCopy.pairingFailed` (DiscoverCatalogModels.swift:766): the ONLY public answer to any pairing failure. */
  const val GENERIC_PAIRING_NOTICE = "That code is not a current Mac pairing code"

  const val STATUS_RUNNING = "Running"
  const val STATUS_RUNNING_AUTO_RENEW = "Running · auto-renew"
  const val STATUS_PAUSED = "Paused"
  const val STATUS_EXPIRING_SOON = "Expires today"
  const val STATUS_NOT_SUBSCRIBED = "Not activated"
  const val STATUS_NEEDS_BALANCE = "Waiting for credits"
  const val USAGE_BASED_PRICE = "Pay per task"

  /** `PopopxDiscoverError.persistenceFailed` (DiscoverSubscriptionManager.swift:598). */
  const val PERSISTENCE_FAILED_NOTICE =
    "This device could not store the activation. The credits were not spent twice; reopen Discover."

  const val NO_NODE_BONDED_NOTICE = "No Mac is connected, so there is nothing to run this on."

  const val SHORTFALL_TITLE = "Compute credits are not enough"

  /** Frozen at the moment of the charge (:619-621): these two remarks are STORED DATA. */
  fun ledgerActivationNote(serviceTitle: String, days: Int): String = "Activated $serviceTitle for $days days"

  fun ledgerRenewalNote(serviceTitle: String, days: Int): String = "Renewed $serviceTitle for $days days from the credit balance"

  fun shortfallBody(serviceTitle: String, required: Int, balance: Int): String =
    "$serviceTitle renews in less than a day and costs $required credits. This wallet holds $balance."

  fun activationNotSupportedNotice(serviceTitle: String): String =
    "$serviceTitle is paid per task, so there is no 30-day plan to buy."

  fun insufficientCreditsNotice(serviceTitle: String, required: Int, balance: Int): String =
    "$serviceTitle costs $required Compute Credits and this wallet holds $balance."
}
