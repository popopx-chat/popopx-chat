package chat.popopx.common.views.commerce

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCreditRedeemEnvelope
import chat.popopx.common.commerce.PopopxCreditsCopy
import chat.popopx.common.commerce.PopopxCreditsEntry
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxInheritedEntitlement
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxRedeemCode
import chat.popopx.common.commerce.PopopxRedeemEnvelope
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.cfgsec.PopopxSmpTablePinRepair
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.PopopxOpsLog
import chat.popopx.common.signal.PopopxRedemptionOutcome
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.helpers.generalGetString
import CARD_PADDING
import SectionBottomSpacer
import SectionSpacer
import SectionView
import chat.popopx.common.views.newchat.QRCode
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

// The one screen behind the header pill and the Me page badge row: state, the three activation loops the user asked
// for (phone inheritance is displayed here, credit checkout and code redemption run here), the credits ledger, and
// gift-card minting with a copyable code + QR. The phone's own snapshot is written by the ENTITLEMENT_SNAPSHOT
// envelope handler, never by this file; this file only reads the inherited row.

private sealed class EntRedeemState {
  object Idle : EntRedeemState()
  data class Waiting(val voucherId: String, val credit: Boolean) : EntRedeemState()
  data class Done(val credit: Boolean) : EntRedeemState()
  object Invalid : EntRedeemState()
  object Failed : EntRedeemState()
}

@Composable
fun PopopxEntitlementView(close: () -> Unit) {
  val badgeManager = PopopxBadgeManager.shared
  val credits = PopopxCreditsManager.shared
  val router = PopopxSilentSignalingRouter.shared
  val vault = PopopxP2PVoucherVault.shared
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current

  // The managers' phase is Compose state; the balance and the ledger are plain getters, so this counter is what
  // makes a purchase or a mint repaint them in the same frame.
  var creditsVersion by remember { mutableStateOf(0) }
  var nowMs by remember { mutableStateOf(commerceNowMs()) }
  LaunchedEffect(Unit) {
    badgeManager.loadIfNeeded()
    credits.loadIfNeeded()
    while (true) {
      badgeManager.recompute()
      nowMs = commerceNowMs()
      delay(30_000)
    }
  }

  val phase = badgeManager.phase
  val inherited = badgeManager.inherited
  val permanent = badgeManager.effectivePermanent(nowMs)
  val balance = remember(creditsVersion) { credits.balance }
  val entries = remember(creditsVersion) { credits.recentEntries }

  var confirmPeriod by remember { mutableStateOf<PopopxNodeBadgePeriod?>(null) }
  var purchasing by remember { mutableStateOf<PopopxNodeBadgePeriod?>(null) }
  var purchaseError by remember { mutableStateOf<PopopxBadgeCreditsError?>(null) }

  var redeemInput by remember { mutableStateOf("") }
  var redeemState by remember { mutableStateOf<EntRedeemState>(EntRedeemState.Idle) }

  var mintingAction by remember { mutableStateOf<String?>(null) }
  var mintedCode by remember { mutableStateOf<String?>(null) }
  var mintError by remember { mutableStateOf<PopopxBadgeCreditsError?>(null) }
  var copied by remember { mutableStateOf(false) }
  var copyJob by remember { mutableStateOf<Job?>(null) }

  fun purchase(period: PopopxNodeBadgePeriod) {
    if (purchasing != null) return
    scope.launch {
      purchasing = period
      purchaseError = null
      try {
        withContext(Dispatchers.Default) {
          credits.purchaseBadge(period, "Desktop checkout · ${period.days}-day privacy node badge")
        }
        badgeManager.recompute()
        creditsVersion += 1
        confirmPeriod = null
      } catch (e: PopopxBadgeCreditsError) {
        purchaseError = e
      } finally {
        purchasing = null
      }
    }
  }

  fun mintBadge(period: PopopxNodeBadgePeriod) {
    if (mintingAction != null) return
    val note = PopopxCreditsCopy.voucherExchange(period, 1)
    scope.launch {
      mintingAction = note
      mintError = null
      mintedCode = null
      try {
        val signing = PopopxCommerceSignature.shared
        // Read-or-mint, the same contract every other signer call site uses: a device whose stored
        // key row went unreadable repairs itself here — pre-guarding on hasSigningKey() would refuse
        // forever, because the guard never mints and the row never starts decrypting.
        val publicKey = signing.localPublicKeyBase64URL()
        if (publicKey.isEmpty()) throw PopopxBadgeCreditsError.KeychainUnavailable
        // A new queue trusts the pin the server table holds for its host; a row written before a pin
        // rotation fails the handshake while open sockets keep working. Align first; the durable log
        // carries the counts, so a later failure is attributable without a debugger.
        PopopxOpsLog.log("mint badge(${period.days}d): pin preflight ${PopopxSmpTablePinRepair.align()}")
        val invite = router.createEphemeralInvite() ?: throw PopopxBadgeCreditsError.ConnectionUnavailable.also {
          PopopxOpsLog.log("mint badge(${period.days}d): queue invite leg produced no link")
        }
        val voucher = withContext(Dispatchers.Default) {
          credits.exchangeCreditsForVoucher(period, 1, note).first()
        }
        val nonce = base64UrlEncode(randomBytes(16))
        val signature = signing.signatureBase64URL(
          PopopxCommerceSignature.canonicalCode(voucher.voucherId, period, voucher.mintedAtMs, nonce, invite.connFullLink),
        ) ?: throw PopopxBadgeCreditsError.KeychainUnavailable
        val code = PopopxRedeemCode.encode(
          PopopxRedeemEnvelope(
            inviteLink = invite.connFullLink,
            voucherId = voucher.voucherId,
            period = period,
            mintedAtMs = voucher.mintedAtMs,
            nonce = nonce,
            giverPublicKey = publicKey,
            signature = signature,
          ),
        ) ?: throw PopopxBadgeCreditsError.SignalRejected
        vault.recordCodeDigest(PopopxCommerceSignature.shortDigest(code), voucher.voucherId)
        mintedCode = code
        creditsVersion += 1
      } catch (e: PopopxBadgeCreditsError) {
        PopopxOpsLog.log("mint badge(${period.days}d) failed: ${e::class.simpleName}")
        mintError = e
      } finally {
        mintingAction = null
      }
    }
  }

  fun mintCredit(amount: Int) {
    if (mintingAction != null) return
    val note = PopopxCreditsCopy.creditVoucherExchange(amount, 1)
    scope.launch {
      mintingAction = note
      mintError = null
      mintedCode = null
      try {
        val signing = PopopxCommerceSignature.shared
        // Read-or-mint (see mintBadge): the repair for an unreadable stored key happens here, not
        // behind a non-minting hasSigningKey() guard that would refuse forever.
        val publicKey = signing.localPublicKeyBase64URL()
        if (publicKey.isEmpty()) throw PopopxBadgeCreditsError.KeychainUnavailable
        PopopxOpsLog.log("mint credits($amount): pin preflight ${PopopxSmpTablePinRepair.align()}")
        val invite = router.createEphemeralInvite() ?: throw PopopxBadgeCreditsError.ConnectionUnavailable.also {
          PopopxOpsLog.log("mint credits($amount): queue invite leg produced no link")
        }
        val voucher = withContext(Dispatchers.Default) {
          credits.exchangeCreditsForCreditVoucher(amount, 1, note).first()
        }
        val nonce = base64UrlEncode(randomBytes(16))
        val signature = signing.signatureBase64URL(
          PopopxCommerceSignature.canonicalCreditCode(
            voucher.voucherId, amount, voucher.mintedAtMs, nonce, invite.connFullLink,
          ),
        ) ?: throw PopopxBadgeCreditsError.KeychainUnavailable
        val code = PopopxRedeemCode.encodeCredit(
          PopopxCreditRedeemEnvelope(
            inviteLink = invite.connFullLink,
            voucherId = voucher.voucherId,
            creditsAmount = amount,
            mintedAtMs = voucher.mintedAtMs,
            nonce = nonce,
            giverPublicKey = publicKey,
            signature = signature,
          ),
        ) ?: throw PopopxBadgeCreditsError.SignalRejected
        vault.recordCodeDigest(PopopxCommerceSignature.shortDigest(code), voucher.voucherId)
        mintedCode = code
        creditsVersion += 1
      } catch (e: PopopxBadgeCreditsError) {
        PopopxOpsLog.log("mint credits($amount) failed: ${e::class.simpleName}")
        mintError = e
      } finally {
        mintingAction = null
      }
    }
  }

  fun redeemCurrentInput() {
    if (redeemState is EntRedeemState.Waiting) return
    val normalized = PopopxRedeemCode.normalized(redeemInput)
    if (normalized.isEmpty()) return
    val badgeEnvelope =
      if (PopopxRedeemCode.prefixOf(normalized) == PopopxRedeemCode.PREFIX) PopopxRedeemCode.decode(normalized) else null
    val creditEnvelope =
      if (PopopxRedeemCode.prefixOf(normalized) == PopopxRedeemCode.CREDIT_PREFIX) {
        PopopxRedeemCode.decodeCredit(normalized)
      } else {
        null
      }
    when {
      badgeEnvelope != null && badgeEnvelope.isSignatureValid -> scope.launch {
        redeemState = EntRedeemState.Waiting(badgeEnvelope.voucherId, credit = false)
        val outcome = router.startExternalRedeem(badgeEnvelope.voucherId, badgeEnvelope.inviteLink)
        if (outcome is PopopxRedemptionOutcome.Failed) redeemState = EntRedeemState.Failed
      }
      creditEnvelope != null && creditEnvelope.isSignatureValid -> scope.launch {
        redeemState = EntRedeemState.Waiting(creditEnvelope.voucherId, credit = true)
        val outcome = router.startExternalCreditRedeem(creditEnvelope.voucherId, creditEnvelope.inviteLink)
        if (outcome is PopopxRedemptionOutcome.Failed) redeemState = EntRedeemState.Failed
      }
      else -> redeemState = EntRedeemState.Invalid
    }
  }

  // The terminal state arrives with the giver's ACK, several envelopes later; the map is Compose state, so the
  // screen follows it without polling. Badge lighting is this screen's job — the gate records and settles, the
  // badge manager activates (the gap PopopxCommerceCards.kt once documented).
  val waiting = redeemState as? EntRedeemState.Waiting
  LaunchedEffect(waiting?.voucherId) {
    val current = waiting ?: return@LaunchedEffect
    snapshotFlow { router.outcomesByVoucher[current.voucherId] }
      .filterNotNull()
      .collect { outcome ->
        when (outcome) {
          is PopopxRedemptionOutcome.Completed -> {
            if (!current.credit) {
              try {
                vault.grant(current.voucherId)?.let { badgeManager.activate(it) }
              } catch (_: PopopxBadgeCreditsError) {
              }
              badgeManager.recompute()
            }
            creditsVersion += 1
            redeemState = EntRedeemState.Done(current.credit)
          }
          is PopopxRedemptionOutcome.Failed -> redeemState = EntRedeemState.Failed
          else -> Unit
        }
      }
  }

  ModalView(close, cardScreen = true) {
    ColumnWithScrollBar {
      AppBarTitle(stringResource(MR.strings.ent_title))

      SectionView(null) {
        EntStateCard(phase, permanent, nowMs, inherited)
      }
      SectionSpacer()

      SectionView(stringResource(MR.strings.ent_benefit_title)) {
        EntBenefit(stringResource(MR.strings.ent_benefit_route))
        EntBenefit(stringResource(MR.strings.ent_benefit_badge))
        EntBenefit(stringResource(MR.strings.ent_benefit_priority))
      }
      SectionSpacer()

      // Purchase and renewal live on the phone apps only. The desktop build keeps the balance,
      // redeem and mint below, but this section is read-only: no plan button, no confirm row and
      // no checkout call exists to reach — the hint is the whole section on desktop.
      SectionView(stringResource(MR.strings.ent_plan_title)) {
        if (!entPlanPurchaseAllowed()) {
          Text(
            stringResource(MR.strings.ent_plan_mobile_only_hint),
            fontSize = 13.sp,
            color = PopopxLabelHint,
            modifier = Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 12.dp),
          )
        } else {
          val lit = phase.isLit
          for (period in listOf(PopopxNodeBadgePeriod.MONTHLY, PopopxNodeBadgePeriod.ANNUAL)) {
            EntPlan(
              name = when (period) {
                PopopxNodeBadgePeriod.MONTHLY -> stringResource(MR.strings.ent_plan_monthly)
                PopopxNodeBadgePeriod.ANNUAL -> stringResource(MR.strings.ent_plan_annual)
              },
              period = period,
              lit = lit,
              best = period == PopopxNodeBadgePeriod.ANNUAL,
              confirming = confirmPeriod == period,
              purchasing = purchasing == period,
              forecastDay = entDay(badgeManager.stackedExpiryMs(period, nowMs)),
              onLight = { confirmPeriod = period },
              onCancel = { confirmPeriod = null },
              onConfirm = { purchase(period) },
            )
          }
          purchaseError?.let { error ->
            EntErrorLine(
              when (error) {
                is PopopxBadgeCreditsError.InsufficientCredits -> stringResource(MR.strings.ent_error_insufficient)
                else -> stringResource(MR.strings.ent_error_generic)
              },
            )
          }
        }
      }
      SectionSpacer()

      SectionView(stringResource(MR.strings.ent_credits_title)) {
        Row(
          Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 12.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(painterResource(MR.images.ic_wallet), null, Modifier.size(18.dp), tint = PopopxBrand)
          Text(
            stringResource(MR.strings.ent_credits_balance),
            fontSize = 15.sp,
            modifier = Modifier.padding(start = 8.dp).weight(1f),
          )
          Text("$balance", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = PopopxBrand)
        }
        EntSubHeader(stringResource(MR.strings.ent_ledger_title))
        if (entries.isEmpty()) {
          Text(
            stringResource(MR.strings.ent_ledger_empty),
            fontSize = 13.sp,
            color = PopopxLabelHint,
            modifier = Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 12.dp),
          )
        } else {
          for (entry in entries.take(8)) {
            EntLedgerRow(entry)
          }
        }
      }
      SectionSpacer()

      SectionView(stringResource(MR.strings.ent_sync_title)) {
        EntSyncRow(inherited)
      }
      SectionSpacer()

      SectionView(stringResource(MR.strings.ent_redeem_title)) {
        Text(
          stringResource(MR.strings.ent_redeem_hint),
          fontSize = 13.sp,
          color = PopopxLabelHint,
          modifier = Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING).padding(top = 12.dp),
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 8.dp)) {
          OutlinedTextField(
            value = redeemInput,
            onValueChange = { redeemInput = it },
            placeholder = { Text(stringResource(MR.strings.ent_redeem_placeholder), fontSize = 13.sp) },
            singleLine = true,
            enabled = redeemState !is EntRedeemState.Waiting,
            modifier = Modifier.fillMaxWidth(),
          )
          PopopxPrimaryButton(
            text = stringResource(MR.strings.ent_redeem_action),
            onClick = { redeemCurrentInput() },
            modifier = Modifier.padding(top = 8.dp),
            enabled = redeemInput.isNotBlank() && redeemState !is EntRedeemState.Waiting,
            loading = redeemState is EntRedeemState.Waiting,
          )
        }
        EntRedeemStatus(redeemState)
      }
      SectionSpacer()

      SectionView(stringResource(MR.strings.ent_mint_title)) {
        Text(
          stringResource(MR.strings.ent_mint_hint),
          fontSize = 13.sp,
          color = PopopxLabelHint,
          modifier = Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING).padding(top = 12.dp),
        )
        Column(
          Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 8.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          val monthlyLabel = stringResource(
            MR.strings.ent_mint_badge_monthly, PopopxNodeBadgePeriod.MONTHLY.creditsCost,
          )
          val annualLabel = stringResource(
            MR.strings.ent_mint_badge_annual, PopopxNodeBadgePeriod.ANNUAL.creditsCost,
          )
          PopopxSecondaryButton(
            text = monthlyLabel,
            onClick = { mintBadge(PopopxNodeBadgePeriod.MONTHLY) },
            enabled = mintingAction == null,
            loading = mintingAction == PopopxCreditsCopy.voucherExchange(PopopxNodeBadgePeriod.MONTHLY, 1),
            icon = MR.images.ic_qr_code,
          )
          PopopxSecondaryButton(
            text = annualLabel,
            onClick = { mintBadge(PopopxNodeBadgePeriod.ANNUAL) },
            enabled = mintingAction == null,
            loading = mintingAction == PopopxCreditsCopy.voucherExchange(PopopxNodeBadgePeriod.ANNUAL, 1),
            icon = MR.images.ic_qr_code,
          )
          for (amount in PopopxCommerceLimits.CREDIT_GIFT_AMOUNTS) {
            PopopxSecondaryButton(
              text = stringResource(MR.strings.ent_mint_credit_amount, amount, amount),
              onClick = { mintCredit(amount) },
              enabled = mintingAction == null,
              loading = mintingAction == PopopxCreditsCopy.creditVoucherExchange(amount, 1),
              icon = MR.images.ic_bolt,
            )
          }
        }
        mintError?.let { error ->
          EntErrorLine(
            when (error) {
              is PopopxBadgeCreditsError.InsufficientCredits -> stringResource(MR.strings.ent_mint_insufficient)
              // The queue could not be opened: network, TLS verification, or the server refusing the
              // invitation. Distinct from the generic line so "nothing was charged" stops hiding the
              // leg that failed; the durable log carries the exact stage.
              is PopopxBadgeCreditsError.ConnectionUnavailable -> stringResource(MR.strings.ent_mint_error_connection)
              is PopopxBadgeCreditsError.KeychainUnavailable -> stringResource(MR.strings.ent_mint_error_keychain)
              else -> stringResource(MR.strings.ent_error_generic)
            },
          )
        }
        mintedCode?.let { code ->
          EntMintedPanel(
            code = code,
            copied = copied,
            onCopy = {
              clipboard.setText(AnnotatedString(PopopxRedeemCode.clipboardValue(code)))
              copied = true
              copyJob?.cancel()
              copyJob = scope.launch {
                delay(2_000)
                copied = false
              }
            },
          )
        }
      }
      SectionBottomSpacer()
    }
  }
}

@Composable
private fun EntStateCard(
  phase: PopopxBadgePhase,
  permanent: Boolean,
  nowMs: Long,
  inherited: PopopxInheritedEntitlement?,
) {
  val seconds = phase.remainingSeconds(nowMs)
  val hours = ((seconds + 3_599) / 3_600).toInt()
  val days = ((seconds + 86_399) / 86_400).toInt()
  val stateLine = when (phase) {
    is PopopxBadgePhase.Trial -> stringResource(MR.strings.ent_state_trial, hours)
    is PopopxBadgePhase.Active ->
      if (permanent) stringResource(MR.strings.ent_state_permanent)
      else stringResource(MR.strings.ent_state_active, days)
    PopopxBadgePhase.Dormant -> stringResource(MR.strings.ent_state_dormant)
  }
  val expiry = phase.expiresAtMs?.takeUnless { permanent }
  Column(
    Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 14.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Icon(
        painterResource(MR.images.ic_shield),
        null,
        Modifier.size(20.dp),
        tint = if (phase.isLit) PopopxBrand else PopopxLabelHint,
      )
      Text(
        stateLine,
        fontSize = 17.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (phase.isLit) PopopxBrand else MaterialTheme.colors.onSurface,
        modifier = Modifier.padding(start = 8.dp),
      )
    }
    if (expiry != null) {
      Text(entDay(expiry), fontSize = 12.sp, color = PopopxLabelHint)
    }
    if (!phase.isLit) {
      Text(
        stringResource(MR.strings.ent_subtitle),
        fontSize = 13.sp,
        color = PopopxLabelHint,
        modifier = Modifier.padding(top = 2.dp),
      )
    }
    if (inherited != null && inherited.isLit) {
      Text(
        stringResource(MR.strings.ent_sync_linked, entSyncCaption(inherited)),
        fontSize = 12.sp,
        color = PopopxLabelHint,
        modifier = Modifier.padding(top = 2.dp),
      )
    }
  }
}

@Composable
private fun EntBenefit(text: String) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 11.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(painterResource(MR.images.ic_check), null, Modifier.size(16.dp), tint = PopopxSuccessInk)
    Text(text, fontSize = 14.sp, modifier = Modifier.padding(start = 8.dp))
  }
}

@Composable
private fun EntSubHeader(text: String) {
  Text(
    text,
    fontSize = 12.sp,
    color = PopopxLabelHint,
    modifier = Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING).padding(top = 10.dp, bottom = 2.dp),
  )
}

@Composable
private fun EntLedgerRow(entry: PopopxCreditsEntry) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        entry.note,
        fontSize = 14.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(entDay(entry.timestampMs), fontSize = 11.sp, color = PopopxLabelHint)
    }
    Text(
      "%+d".format(entry.amount),
      fontSize = 14.sp,
      fontWeight = FontWeight.SemiBold,
      color = if (entry.amount > 0) PopopxSuccessInk else MaterialTheme.colors.onSurface,
    )
  }
}

@Composable
private fun EntSyncRow(inherited: PopopxInheritedEntitlement?) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(painterResource(MR.images.ic_smartphone), null, Modifier.size(18.dp), tint = PopopxLabelHint)
    Text(
      if (inherited != null) {
        stringResource(MR.strings.ent_sync_linked, entSyncCaption(inherited))
      } else {
        stringResource(MR.strings.ent_sync_none)
      },
      fontSize = 13.sp,
      color = if (inherited != null) MaterialTheme.colors.onSurface else PopopxLabelHint,
      modifier = Modifier.padding(start = 8.dp).weight(1f),
    )
  }
}

/**
 * Whether the badge plan section may offer purchase / renewal. Desktop is display-only: buying
 * and renewing happen in the phone apps, and no checkout path exists on a Mac. Android keeps the
 * full flow. A named predicate so the test can pin the rule instead of grepping a branch.
 */
internal fun entPlanPurchaseAllowed(): Boolean = !appPlatform.isDesktop

@Composable
private fun EntPlan(
  name: String,
  period: PopopxNodeBadgePeriod,
  lit: Boolean,
  best: Boolean,
  confirming: Boolean,
  purchasing: Boolean,
  forecastDay: String,
  onLight: () -> Unit,
  onCancel: () -> Unit,
  onConfirm: () -> Unit,
) {
  Column(
    Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
      if (best) {
        Text(
          stringResource(MR.strings.ent_plan_best),
          fontSize = 11.sp,
          color = PopopxBrand,
          modifier = Modifier.padding(end = 8.dp),
        )
      }
      Text(stringResource(MR.strings.ent_plan_cost, period.creditsCost), fontSize = 13.sp, color = PopopxLabelHint)
    }
    Text(stringResource(MR.strings.ent_plan_days, period.days), fontSize = 12.sp, color = PopopxLabelHint)
    if (confirming) {
      Text(
        stringResource(MR.strings.ent_plan_days, period.days) + " → " + forecastDay,
        fontSize = 12.sp,
        color = PopopxLabelHint,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PopopxSecondaryButton(
          text = stringResource(MR.strings.cancel_verb),
          onClick = onCancel,
          modifier = Modifier.weight(1f),
          enabled = !purchasing,
        )
        PopopxPrimaryButton(
          text = stringResource(if (lit) MR.strings.ent_action_extend else MR.strings.ent_action_light),
          onClick = onConfirm,
          modifier = Modifier.weight(1f),
          loading = purchasing,
        )
      }
    } else {
      PopopxSecondaryButton(
        text = stringResource(if (lit) MR.strings.ent_action_extend else MR.strings.ent_action_light),
        onClick = onLight,
        icon = MR.images.ic_bolt,
      )
    }
  }
}

@Composable
private fun EntRedeemStatus(state: EntRedeemState) {
  val (text, ink) = when (state) {
    is EntRedeemState.Idle -> return
    is EntRedeemState.Waiting -> stringResource(MR.strings.ent_redeem_waiting) to PopopxLabelHint
    is EntRedeemState.Done ->
      stringResource(
        if (state.credit) MR.strings.ent_redeem_done_credits else MR.strings.ent_redeem_done_badge,
      ) to PopopxSuccessInk
    is EntRedeemState.Invalid -> stringResource(MR.strings.ent_redeem_invalid) to MaterialTheme.colors.onSurface
    is EntRedeemState.Failed -> stringResource(MR.strings.ent_redeem_failed) to MaterialTheme.colors.onSurface
  }
  Row(
    Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING).padding(bottom = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (state is EntRedeemState.Waiting) {
      CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = PopopxLabelHint)
    }
    Text(text, fontSize = 13.sp, color = ink, modifier = Modifier.padding(start = if (state is EntRedeemState.Waiting) 8.dp else 0.dp))
  }
}

@Composable
private fun EntErrorLine(text: String) {
  Text(
    text,
    fontSize = 13.sp,
    color = MaterialTheme.colors.onSurface,
    modifier = Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING).padding(bottom = 12.dp),
  )
}

@Composable
private fun EntMintedPanel(code: String, copied: Boolean, onCopy: () -> Unit) {
  Column(
    Modifier.fillMaxWidth().padding(horizontal = CARD_PADDING, vertical = 12.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text(stringResource(MR.strings.ent_mint_result), fontSize = 13.sp, color = PopopxLabelHint, textAlign = TextAlign.Center)
    QRCode(connReq = code, modifier = Modifier.size(180.dp))
    Text(
      PopopxRedeemCode.grouped(code),
      fontSize = 11.sp,
      fontFamily = FontFamily.Monospace,
      textAlign = TextAlign.Center,
      maxLines = 3,
      overflow = TextOverflow.Ellipsis,
    )
    PopopxSecondaryButton(
      text = stringResource(if (copied) MR.strings.ent_copied else MR.strings.ent_copy_code),
      onClick = onCopy,
      icon = if (copied) MR.images.ic_check else MR.images.ic_content_copy,
    )
  }
}

private fun entDay(epochMs: Long): String {
  val local = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.currentSystemDefault()).date
  return "%04d-%02d-%02d".format(local.year, local.monthNumber, local.dayOfMonth)
}

// The phone's dormant frame carries expiresAtMs = 0 by contract ("no deadline", never 1970); rendering
// entDay(0) printed 1970-01-01, so a dormant or deadline-less snapshot shows the not-active caption instead.
internal fun entSyncCaption(inherited: PopopxInheritedEntitlement): String = when {
  !inherited.isLit -> generalGetString(MR.strings.ent_sync_not_active)
  inherited.isPermanent -> "∞"
  inherited.expiresAtMs > 0 -> entDay(inherited.expiresAtMs)
  else -> generalGetString(MR.strings.ent_sync_not_active)
}
