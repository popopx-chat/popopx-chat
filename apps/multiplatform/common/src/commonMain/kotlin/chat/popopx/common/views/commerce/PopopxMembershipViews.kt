package chat.popopx.common.views.commerce

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.popopx.common.commerce.PopopxBadgeCapsuleState
import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeRecord
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxBillingChannel
import chat.popopx.common.commerce.PopopxBillingGateway
import chat.popopx.common.commerce.PopopxBillingKind
import chat.popopx.common.commerce.PopopxBillingProduct
import chat.popopx.common.commerce.PopopxBillingRestoreResult
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.commerce.PopopxBotSku
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCreditsEntry
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxRedeemCode
import chat.popopx.common.commerce.PopopxStoreAdmission
import chat.popopx.common.commerce.PopopxStoreEntitlements
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appLinkSchemeRegistered
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.platform
import chat.popopx.common.platform.settings
import chat.popopx.common.platform.showToast
import chat.popopx.common.signal.PopopxRedemptionOutcome
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.glass.PopopxGlassSurface
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnMesh
import chat.popopx.common.ui.theme.PopopxOnSuccess
import chat.popopx.common.ui.theme.PopopxPageContent
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.popopxReducedMotion
import chat.popopx.common.views.badges.ANDROID_FOSS_PAYMENT_URL
import chat.popopx.common.views.badges.badgePaymentUrl
import chat.popopx.common.views.badges.fossPaymentIsOpaqueBotLink
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.showPopopxLocalLegalDocument
import chat.popopx.common.views.helpers.openUriCatching
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.common.views.newchat.openChat_
import chat.popopx.common.views.newchat.planAndConnect
import chat.popopx.common.views.onboarding.PopopxLegalDocument
import chat.popopx.common.views.onboarding.PopopxOnboardingTextField
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

// The Android reading of four iOS surfaces (`apps/ios/Shared/Features/BadgeCredits/`):
// `PopopxBadgeCapsuleView.swift` (top-bar capsule), `PopopxBadgePaywallView.swift` (paywall),
// `PopopxTrialWelcomeModal.swift` (pioneer trial claim) and `PopopxVoucherRedeemSheet.swift`
// (redemption entry). The commerce core (`PopopxBadgeManager`, `PopopxMembershipGate`,
// `PopopxBillingGateway`, `PopopxStoreEntitlements`) already carries the wire contract; this file is
// presentation only and adds no second entitlement rule.
//
// Measured deviations from the iOS information architecture, all deliberate:
//  * The paywall follows iOS's split (device round 8 · task three): the badge page carries the two
//    subscriptions and the two gift vouchers, and the three credit packs live on their own
//    `PopopxCreditsCenterSheet`, opened from the paywall footer and the Me tab. All seven SKUs of
//    the Phase 1b inventory stay purchasable in the play flavor.
//  * The gift cards are 1:1 with iOS (`Buy gift voucher`, 30/365-day) and purchasable since the
//    giver-side share screen (`PopopxGiftBadgeCardSheet`) was ported: `GiftVoucherMinted` lands in
//    the vault, and the Me row's "Gift a badge card" mints and shares the code from there.
//  * iOS pairs the redeem entry with "Exchange with Compute Credits"; this build has no
//    credits→badge exchange lane (`exchangeCreditsForBadge` was excluded from the port by ruling),
//    so the footer draws the redeem entry alone instead of a button that cannot run.
//  * "Save %" is computed from the store's numeric micros (`PopopxBillingProduct.priceAmountMicros`),
//    never parsed out of the formatted string: the play flavor fills the pair from Play's pricing
//    phases, so the badge shows there; the voucher channel has no live store prices, so it has none
//    at all (iOS: missing rather than false).
//  * Manage-subscription goes through Play: a subscription tap while the device already holds a
//    live store subscription explains that Google Play owns the switch and deep-links Play's
//    management page (iOS's `manageHint` path), and the same entry stands under the subscription
//    section whenever such a record exists. The voucher channel has no subscriptions, so no entry.
//  * The two onboarding toasts are sequenced (Android shows one Toast at a time; a second call
//    replaces the first), see `PopopxOnboardingCommitmentsV2.finishAfterToasts`.

private const val TRIAL_WELCOME_ASKED_KEY = "popopx.commerce.trialWelcomeAsked"
private const val DAY_SECONDS = 86_400L

// MARK: - Capsule copy helpers (`PopopxBadgeCapsuleView.swift:495-513`)

/** `clock()`: the two largest units, one complete phrase per combination; minutes rounded up. */
internal fun popopxCapsuleClock(remainingSeconds: Long): String {
  val minutes = maxOf(1L, (maxOf(0L, remainingSeconds) + 59) / 60)
  val days = minutes / 1_440
  val hours = minutes % 1_440 / 60
  val mins = minutes % 60
  return when {
    days > 0 ->
      if (hours > 0) generalGetString(MR.strings.popopx_capsule_clock_days_hours).format(days, hours)
      else generalGetString(MR.strings.popopx_capsule_clock_days).format(days)
    hours > 0 ->
      if (mins > 0) generalGetString(MR.strings.popopx_capsule_clock_hours_minutes).format(hours, mins)
      else generalGetString(MR.strings.popopx_capsule_clock_hours).format(hours)
    else -> generalGetString(MR.strings.popopx_capsule_clock_minutes).format(mins)
  }
}

/** `daysClock()`: rounded up, because "0 days left" reads as already expired (`:259-261`). */
internal fun popopxCapsuleDays(remainingSeconds: Long): Long =
  maxOf(1L, (maxOf(0L, remainingSeconds) + DAY_SECONDS - 1) / DAY_SECONDS)

// MARK: - Top-bar capsule

/**
 * The compact tier of `PopopxBadgeCapsule`: symbol inside a solid state disc plus the days count
 * when lit, symbol only when dormant (`PopopxBadgeCapsuleView.swift:196-277`, the `compact: true,
 * showsDays: true` configuration the iPhone top bar runs). Trial breathes, active spins, dormant
 * stays still; reduced-motion stops both.
 */
@Composable
fun PopopxBadgeCapsule(
  onClick: (() -> Unit)? = null,
  phaseOverride: PopopxBadgePhase? = null,
  modifier: Modifier = Modifier,
  animated: Boolean = true,
) {
  var now by remember { mutableStateOf(commerceNowMs()) }
  LaunchedEffect(phaseOverride, animated) {
    if (phaseOverride != null || !animated) return@LaunchedEffect
    while (true) {
      delay(30_000)
      now = commerceNowMs()
    }
  }
  // Subscribed to the commerce revision cell rather than remembered: a purchase or expiry while this
  // capsule is on screen must repaint the disc, not wait for the next 30-second clock tick.
  val phase = phaseOverride ?: PopopxBadgeManager.shared.observablePhase(now)
  val state = phase.capsuleState
  val lit = phase.isLit
  val reduced = popopxReducedMotion()

  // Symbol-level decorations only (`:193-221`): breathing for the trial, rotation for the lit
  // route. Both sit inside the disc; the capsule container itself never moves. The animated values
  // stay as State and are read inside graphicsLayer, so each animation frame invalidates only the
  // layer draw instead of recomposing the capsule.
  val breath: State<Float> = if (animated && state == PopopxBadgeCapsuleState.TRIAL_PULSING && !reduced) {
    val transition = rememberInfiniteTransition(label = "popopx-capsule-breath")
    transition.animateFloat(
      initialValue = 1f,
      targetValue = 0.45f,
      animationSpec = infiniteRepeatable(tween(1200, easing = FastOutSlowInEasing), RepeatMode.Reverse),
      label = "popopx-capsule-breath-alpha"
    )
  } else remember { mutableStateOf(1f) }
  val spin: State<Float> = if (animated && state == PopopxBadgeCapsuleState.ACTIVE_LIT && !reduced) {
    val transition = rememberInfiniteTransition(label = "popopx-capsule-spin")
    transition.animateFloat(
      initialValue = 0f,
      targetValue = 360f,
      animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
      label = "popopx-capsule-spin-angle"
    )
  } else remember { mutableStateOf(0f) }

  val secondary = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
  val chipFill = when (state) {
    PopopxBadgeCapsuleState.TRIAL_PULSING -> PopopxMesh
    PopopxBadgeCapsuleState.ACTIVE_LIT -> PopopxSuccess
    PopopxBadgeCapsuleState.DORMANT -> Color.Transparent
  }
  val chipInk = when (state) {
    PopopxBadgeCapsuleState.TRIAL_PULSING -> PopopxOnMesh
    PopopxBadgeCapsuleState.ACTIVE_LIT -> PopopxOnSuccess
    PopopxBadgeCapsuleState.DORMANT -> secondary
  }
  val labelColor = when (state) {
    PopopxBadgeCapsuleState.TRIAL_PULSING -> PopopxMeshInk
    PopopxBadgeCapsuleState.ACTIVE_LIT -> PopopxSuccessInk
    PopopxBadgeCapsuleState.DORMANT -> secondary
  }
  // Dormant is the bare `circle.dashed` of the iPhone capsule (`:208`): a dashed ring, no disc. A
  // hairline solid icon vanished against the glass on device; an Android vector drawable cannot carry
  // stroke dashes, so the ring is drawn here instead of shipping a flattened asset.
  val symbol: ImageResource? = when (state) {
    PopopxBadgeCapsuleState.TRIAL_PULSING -> MR.images.ic_star
    PopopxBadgeCapsuleState.ACTIVE_LIT -> MR.images.ic_refresh
    PopopxBadgeCapsuleState.DORMANT -> null
  }
  val remaining = phase.remainingSeconds(now)
  val a11y = when (val current = phase) {
    is PopopxBadgePhase.Trial -> stringResource(MR.strings.popopx_capsule_a11y_trial, popopxCapsuleClock(current.remainingSeconds(now)))
    is PopopxBadgePhase.Active -> stringResource(MR.strings.popopx_capsule_a11y_active, popopxCapsuleClock(current.remainingSeconds(now)))
    PopopxBadgePhase.Dormant -> stringResource(MR.strings.popopx_capsule_a11y_dormant)
  }
  val daysLabel = if (lit) stringResource(MR.strings.popopx_capsule_clock_days, popopxCapsuleDays(remaining)) else null

  PopopxGlassSurface(
    tier = PopopxGlassTier.Clear,
    cornerRadius = PopopxSize.hitTarget / 2,
    backdrop = null,
    backdropOrigin = Offset.Unspecified,
    modifier = modifier.height(PopopxSize.hitTarget),
  ) {
    Row(
      Modifier
        .fillMaxHeight()
        .defaultMinSize(minWidth = PopopxSize.hitTarget)
        .then(
          if (onClick != null) Modifier
            .clip(RoundedCornerShape(PopopxSize.hitTarget / 2))
            .clickable(onClick = onClick)
          else Modifier
        )
        .semantics(mergeDescendants = true) {
          contentDescription = a11y
          role = Role.Button
        }
        .padding(horizontal = PopopxSpace.s),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        Modifier
          .size(PopopxSize.iconXl)
          .background(chipFill, CircleShape),
        contentAlignment = Alignment.Center,
      ) {
        if (symbol != null) {
          Icon(
            painterResource(symbol),
            null,
            Modifier
              .size(PopopxSize.iconXs)
              .graphicsLayer {
                alpha = breath.value
                rotationZ = spin.value
              },
            tint = chipInk,
          )
        } else {
          Canvas(Modifier.size(PopopxSize.iconXs)) {
            val strokeWidth = 1.4.dp.toPx()
            drawCircle(
              color = chipInk,
              radius = (size.minDimension - strokeWidth) / 2f,
              style = Stroke(
                width = strokeWidth,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.2.dp.toPx(), 2.0.dp.toPx())),
              ),
            )
          }
        }
      }
      if (daysLabel != null) {
        Text(daysLabel, style = PopopxTypeScale.metricSmall, color = labelColor, maxLines = 1)
      }
    }
  }
}

// MARK: - Panel entries

/**
 * One entry, iOS's `PopopxBadgeSheet.entry(for:)` (`PopopxBadgeCapsuleView.swift:376`): the trial
 * state opens the pioneer panel, the lit state opens the badge detail, dormant opens the paywall.
 * The criterion is `phase` alone, in one place, so no entry can contradict the capsule it came from.
 */
fun showPopopxBadgePanel() {
  when (PopopxBadgeManager.shared.phase()) {
    is PopopxBadgePhase.Trial -> showPopopxTrialWelcome()
    is PopopxBadgePhase.Active -> showPopopxBadgeDetail()
    PopopxBadgePhase.Dormant -> showPopopxBadgePaywall(notice = false)
  }
}

fun showPopopxBadgePaywall(notice: Boolean = false) {
  ModalManager.fullscreen.showCustomModal { close ->
    PopopxBadgePaywallSheet(notice = notice, close = close)
  }
}

fun showPopopxTrialWelcome() {
  ModalManager.fullscreen.showCustomModal { close ->
    PopopxTrialWelcomeSheet(close = close)
  }
}

fun showPopopxBadgeDetail() {
  ModalManager.fullscreen.showCustomModal { close ->
    PopopxBadgeDetailSheet(
      close = close,
      onOpenPaywall = {
        close()
        showPopopxBadgePaywall(notice = false)
      },
    )
  }
}

/**
 * The host of `PopopxMembershipGate.paywallRequested` (`:562-564`): a blocked send/connect/group/
 * channel/call raises the flag, this composable drains it into the paywall sheet and acknowledges
 * before presenting, so a stale request cannot re-open the sheet on the next recomposition.
 */
@Composable
fun PopopxBadgePaywallHost() {
  val requested by PopopxMembershipGate.shared.paywallRequested.collectAsState()
  LaunchedEffect(requested) {
    if (requested) {
      PopopxMembershipGate.shared.acknowledgePaywall()
      showPopopxBadgePaywall(notice = true)
    }
  }
}

// MARK: - Paywall (`PopopxBadgePaywallView.swift`, device round 8 · task three)

/** The paywall's two segments (`PopopxPaywallTab`): badges for this device, gift vouchers for others. */
private enum class PopopxPaywallTab { BADGE, GIFT }

/**
 * `PopopxBadgePaywallSheet`: iOS's segmented paywall read down its own structure — segment control,
 * membership card, one group of gradient tier cards per tab, the "After you light it up" strip, and
 * the fixed footer the screenshot shows (redeem entry, legal links, restore / compute-credits /
 * close). The three credit packs no longer sit on this page (iOS moved them to the compute-credits
 * centre); the footer's `POPOPX Compute Credits` entry opens that half of the seven-SKU lane, so no
 * SKU left the inventory.
 */
@Composable
fun PopopxBadgePaywallSheet(notice: Boolean = false, close: () -> Unit) {
  val scope = rememberCoroutineScope()
  val channel = PopopxBillingGateway.channel
  // The store lane is provisional until the handshake answers: a device can carry a Play package that
  // cannot serve BillingClient (Huawei ROM residue). On the voucher channel that verdict hands the page
  // to the external lane; on the Play channel it leaves the store cards inert (see `externalLane`).
  val admission = remember { PopopxStoreAdmission(channel, PopopxBillingGateway.isStoreReady()) }
  var catalog by remember { mutableStateOf(mapOf<PopopxBillingSku, PopopxBillingProduct>()) }
  var busySku by remember { mutableStateOf<PopopxBillingSku?>(null) }
  var restoring by remember { mutableStateOf(false) }
  var tab by remember { mutableStateOf(PopopxPaywallTab.BADGE) }
  // The BTCPay lane's one latch: the tier cards read it for their spinner, and it is claimed
  // synchronously at the tap (the same anti-double-tap rule as `busySku`).
  val botBusy = remember { mutableStateOf<PopopxBotSku?>(null) }

  LaunchedEffect(Unit) {
    if (channel == PopopxBillingChannel.GOOGLE_PLAY) {
      admission.applyProbe(PopopxBillingGateway.probeStoreReadiness())
    }
  }
  LaunchedEffect(admission.storeReady) {
    if (admission.storeReady) {
      catalog = try {
        PopopxBillingGateway.loadCatalog().associateBy { it.sku }
      } catch (e: Exception) {
        emptyMap()
      }
    }
  }

  // The live subscription this device already holds (record source = the store tier) — the guard
  // for "buy again while subscribed" and the product the manage entry deep-links.
  val liveSubSku = remember { popopxLiveSubscriptionSku() }
  // The annual tier's save badge, from the two live numeric prices only (`percentSaved`).
  val saveTag = popopxSavedPercent(
    catalog[PopopxBillingSku.SUBSCRIPTION_MONTHLY],
    catalog[PopopxBillingSku.SUBSCRIPTION_ANNUAL],
  )
  val canPurchase = admission.storeReady

  // The external checkout lane belongs to the voucher channel alone (the foss build): the checkout page or
  // the sealed bot funnel, whose web side answers an activation code this sheet's redeem entry takes. A Play
  // build strictly hides every external entry — a store that demoted mid-session leaves inert cards rather
  // than handing a purchase tap to a lane that build is not allowed to offer.
  val externalLane = admission.externalLane && channel == PopopxBillingChannel.VOUCHER
  val uriHandler = LocalUriHandler.current
  val openRedeem: () -> Unit = {
    ModalManager.fullscreen.showCustomModal { closeRedeem ->
      PopopxVoucherRedeemSheet(close = closeRedeem)
    }
  }
  val openCheckout: () -> Unit = {
    val linkReturns = appLinkSchemeRegistered()
    if (fossPaymentIsOpaqueBotLink()) {
      // The sealed billing share is a contact address, not a page: the single funnel opens it and plans the
      // connection, so no intent resolver sits between the tap and the bot (`BadgesSupportPopopxView`).
      withBGApi {
        planAndConnect(
          chatModel.remoteHostId(),
          ANDROID_FOSS_PAYMENT_URL,
          close = { ModalManager.closeAllModalsEverywhere() },
        )
      }
    } else {
      uriHandler.openUriCatching(badgePaymentUrl(linkReturns, androidFoss = true))
    }
    // Without a scheme to bring the code back, the code is pasted into this device — open the entry beside it.
    if (!linkReturns) openRedeem()
  }

  val buy: (PopopxBillingSku) -> Unit = { sku ->
    if (busySku == null && !restoring) {
      if (sku.isSubscription && liveSubSku != null) {
        // iOS's `buy()` (`PopopxBadgePaywallView.swift:500-505`): one live subscription closes the
        // group to a second purchase — switching tiers is the store's step, not a second order.
        showToast(generalGetString(MR.strings.popopx_paywall_manage_hint))
        platform.androidManageBadgeSubscription(liveSubSku.productId)
      } else {
        // Claimed synchronously, before the coroutine is dispatched: the card's `loading` only
        // re-attaches after recomposition, so a same-frame second tap would start a second
        // billing flow on top of the one already launching.
        busySku = sku
        scope.launch {
          try {
            // An unavailable verdict demotes this session to the external lane, so the page the
            // user is looking at becomes the checkout/code one instead of repeating a dead toast.
            admission.applyOutcome(popopxSettleStorePurchase(sku))
          } finally {
            busySku = null
          }
        }
      }
    }
  }

  val restore: () -> Unit = {
    if (!restoring && busySku == null) {
      restoring = true
      scope.launch {
        try {
          when (val outcome = PopopxStoreEntitlements.shared.restore()) {
            is PopopxStoreEntitlements.RestoreOutcome.Restored -> showToast(generalGetString(MR.strings.popopx_paywall_restored))
            PopopxStoreEntitlements.RestoreOutcome.NothingToRestore -> showToast(generalGetString(MR.strings.popopx_paywall_nothing_to_restore))
            // "The store did not answer at all" demotes the page to the external lane (same as a
            // purchase verdict would); only a genuine sweep failure keeps the toast sentence.
            PopopxStoreEntitlements.RestoreOutcome.StoreUnavailable -> admission.applyOutcome(PopopxBillingResult.StoreUnavailable)
            PopopxStoreEntitlements.RestoreOutcome.Failed -> showToast(generalGetString(MR.strings.popopx_paywall_store_unavailable))
          }
        } finally {
          restoring = false
        }
      }
    }
  }

  ModalView(close = close) {
    Column(Modifier.fillMaxSize()) {
      // One scroll region: `ColumnWithScrollBar` already offsets its content by the app bar
      // (status bar + bar height), so the header must live INSIDE it. Keeping the header outside
      // and dropping the list into a weighted scroll column stacked a second app-bar spacer above
      // the segmented control — the 2026-12-08 blank that pushed the tier cards off the first
      // screen.
      ColumnWithScrollBar(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
        PopopxPageContent(
          Modifier
            .fillMaxWidth()
            .padding(horizontal = PopopxSpace.m)
            .padding(top = PopopxSpace.xs, bottom = PopopxSpace.l),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
        ) {
          // Title block: the app-bar spacer ends right above it, so only the tight xs pad sits
          // between the back arrow and the large title (the second 2026-12-08 measurement).
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(MR.strings.popopx_paywall_title), style = PopopxTypeScale.title2, color = MaterialTheme.colors.onBackground)
            Text(
              stringResource(MR.strings.popopx_paywall_subtitle),
              style = PopopxTypeScale.callout,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
          }

          // Subtitle → segmented: the 16 dp item spacing of this column, nothing else in between.
          PopopxPaywallSegmented(selected = tab) { tab = it }

          if (notice) {
            Row(
              Modifier
                .fillMaxWidth()
                .background(PopopxMesh.copy(alpha = PopopxAlpha.wash), RoundedCornerShape(PopopxRadiusControl))
                .padding(PopopxSpace.s),
              horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
              verticalAlignment = Alignment.Top,
            ) {
              Icon(painterResource(MR.images.ic_info), null, Modifier.size(PopopxSize.iconM), tint = PopopxMeshInk)
              Text(
                stringResource(MR.strings.popopx_membership_trial_ended_notice),
                style = PopopxTypeScale.subheadline,
                color = MaterialTheme.colors.onBackground
              )
            }
          }

          if (tab == PopopxPaywallTab.BADGE) {
            // The membership card (glass Card stratum): what a lit badge is worth and which
            // boundary the three trial days draw. The detail panel reads the same composable.
            PopopxMembershipCard()
          }

          if (externalLane && tab == PopopxPaywallTab.GIFT) {
            // Gift vouchers are store SKUs; the bot sells badge time and credits only. Where this build has no
            // store and no web page (the sealed-funnel foss build) the bot tier group below is the badge lane,
            // and the code entry sits in the footer.
            PopopxExternalCheckoutCard(onCheckout = openCheckout, onEnterCode = openRedeem)
          }

          when (tab) {
            PopopxPaywallTab.BADGE -> {
              // Play's auto-renewing subscriptions exist exactly where Play does; without a store the four
              // bot tiers are the badge lane, so no "Buy on web" card repeats the bot's job.
              if (canPurchase) {
                PopopxPaywallGroupHeader(stringResource(MR.strings.popopx_paywall_subs_group))
                PopopxTierCard(
                  title = stringResource(MR.strings.popopx_paywall_sub_monthly),
                  note = null,
                  badge = null,
                  priceText = catalog[PopopxBillingSku.SUBSCRIPTION_MONTHLY]?.priceText
                    ?: PopopxBillingSku.SUBSCRIPTION_MONTHLY.fallbackPriceText,
                  priceSuffix = stringResource(MR.strings.popopx_paywall_price_month),
                  actionText = stringResource(if (canPurchase) MR.strings.popopx_paywall_light_up else MR.strings.popopx_paywall_buy_on_web),
                  enabled = true,
                  loading = busySku == PopopxBillingSku.SUBSCRIPTION_MONTHLY,
                  statement = if (canPurchase) stringResource(MR.strings.popopx_paywall_renewal_statement) else null,
                  onBuy = { if (canPurchase) buy(PopopxBillingSku.SUBSCRIPTION_MONTHLY) else openCheckout() },
                )
                PopopxTierCard(
                  title = stringResource(MR.strings.popopx_paywall_sub_annual),
                  note = stringResource(MR.strings.popopx_paywall_sub_annual_note),
                  badge = saveTag?.let { stringResource(MR.strings.popopx_paywall_save_percent, "$it%") },
                  priceText = catalog[PopopxBillingSku.SUBSCRIPTION_ANNUAL]?.priceText
                    ?: PopopxBillingSku.SUBSCRIPTION_ANNUAL.fallbackPriceText,
                  priceSuffix = stringResource(MR.strings.popopx_paywall_price_year),
                  actionText = stringResource(if (canPurchase) MR.strings.popopx_paywall_light_up else MR.strings.popopx_paywall_buy_on_web),
                  enabled = true,
                  loading = busySku == PopopxBillingSku.SUBSCRIPTION_ANNUAL,
                  statement = if (canPurchase) stringResource(MR.strings.popopx_paywall_renewal_statement) else null,
                  onBuy = { if (canPurchase) buy(PopopxBillingSku.SUBSCRIPTION_ANNUAL) else openCheckout() },
                )
                if (channel == PopopxBillingChannel.GOOGLE_PLAY && liveSubSku != null) {
                  // The standing exit to Play's management page while a subscription is live:
                  // cancelling or switching tiers happens on the store's surface.
                  PopopxSecondaryButton(
                    text = stringResource(MR.strings.popopx_badge_detail_manage),
                    icon = MR.images.ic_id_card,
                    onClick = { platform.androidManageBadgeSubscription(liveSubSku.productId) },
                  )
                }
              }

              // The BTCPay lane exists only on the voucher channel: primary where Play is absent (foss),
              // and absent entirely from the Play build. Each tap sends ONE structured order and lands in
              // the bot chat; a tier with no local price says so instead of printing a number nobody verified.
              if (externalLane) {
                PopopxPaywallGroupHeader(stringResource(MR.strings.commerce_bot_section_title))
                Text(
                  stringResource(MR.strings.commerce_bot_section_caption),
                  style = PopopxTypeScale.subheadline,
                  color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
                )
                PopopxBotTierCards(botBusy = botBusy, place = { launchPopopxBotOrder(botBusy, it) })
              }
            }

            PopopxPaywallTab.GIFT -> {
              // The giver-side share screen (`PopopxGiftBadgeCardSheet`, ported this round) mints a
              // redemption code from a voucher in the vault, so a bought voucher no longer strands:
              // the two tiers settle through the same `popopxSettleStorePurchase` lane as the
              // subscriptions (`GiftVoucherMinted` advances the vault).
              PopopxTierCard(
                title = stringResource(MR.strings.popopx_paywall_gift_monthly),
                note = stringResource(MR.strings.popopx_paywall_gift_monthly_note),
                badge = null,
                priceText = catalog[PopopxBillingSku.GIFT_MONTHLY]?.priceText
                  ?: PopopxBillingSku.GIFT_MONTHLY.fallbackPriceText,
                priceSuffix = null,
                actionText = stringResource(
                  when {
                    canPurchase -> MR.strings.popopx_paywall_buy_gift_voucher
                    externalLane -> MR.strings.popopx_paywall_buy_on_web
                    else -> MR.strings.popopx_paywall_buy_gift_voucher
                  }
                ),
                enabled = canPurchase || externalLane,
                loading = busySku == PopopxBillingSku.GIFT_MONTHLY,
                statement = null,
                onBuy = {
                  when {
                    canPurchase -> buy(PopopxBillingSku.GIFT_MONTHLY)
                    externalLane -> openCheckout()
                  }
                },
              )
              PopopxTierCard(
                title = stringResource(MR.strings.popopx_paywall_gift_annual),
                note = stringResource(MR.strings.popopx_paywall_gift_annual_note),
                badge = null,
                priceText = catalog[PopopxBillingSku.GIFT_ANNUAL]?.priceText
                  ?: PopopxBillingSku.GIFT_ANNUAL.fallbackPriceText,
                priceSuffix = null,
                actionText = stringResource(
                  when {
                    canPurchase -> MR.strings.popopx_paywall_buy_gift_voucher
                    externalLane -> MR.strings.popopx_paywall_buy_on_web
                    else -> MR.strings.popopx_paywall_buy_gift_voucher
                  }
                ),
                enabled = canPurchase || externalLane,
                loading = busySku == PopopxBillingSku.GIFT_ANNUAL,
                statement = null,
                onBuy = {
                  when {
                    canPurchase -> buy(PopopxBillingSku.GIFT_ANNUAL)
                    externalLane -> openCheckout()
                  }
                },
              )
            }
          }

          PopopxPaywallBenefits()
        }
      }
      PopopxPaywallFooter(
        showStoreActions = canPurchase,
        restoring = restoring,
        onRestore = restore,
        onRedeem = openRedeem,
        onCredits = { showPopopxCreditsCenter() },
        onClose = close,
      )
    }
  }
}

/**
 * One store purchase and its settlement (`PopopxBadgePaywallView.swift` `settle`, `:516-559`):
 * the entitlement is activated first and the transaction finished second, so a failed activation
 * leaves the purchase recoverable; every branch says exactly what was booked.
 */
private suspend fun popopxSettleStorePurchase(sku: PopopxBillingSku): PopopxBillingResult {
  val result = try {
    PopopxBillingGateway.purchase(sku)
  } catch (e: Exception) {
    PopopxBillingResult.Failed(e.message)
  }
  when (result) {
    is PopopxBillingResult.Purchased -> {
      // iOS order (`BadgeManager:238-253` + caller): activate first, finish the store transaction
      // second — a failed activation leaves the purchase recoverable.
      val outcome = PopopxStoreEntitlements.shared.apply(result)
      if (outcome !is PopopxStoreEntitlements.Outcome.Failed) {
        try {
          PopopxBillingGateway.finishPurchase(result)
        } catch (e: Exception) {
          // The entitlement is durable; the sweep is retried by recoverUnfinished().
        }
      }
      when (outcome) {
        is PopopxStoreEntitlements.Outcome.BadgeLit -> {
          val days = popopxCapsuleDays((outcome.record.expiresAtMs - commerceNowMs()) / 1_000)
          showToast(generalGetString(MR.strings.popopx_paywall_badge_lit).format(days))
        }
        is PopopxStoreEntitlements.Outcome.GiftVoucherMinted ->
          showToast(generalGetString(MR.strings.popopx_paywall_gift_created))
        is PopopxStoreEntitlements.Outcome.CreditsCredited ->
          showToast(generalGetString(MR.strings.popopx_paywall_credits_added).format(sku.creditAmount ?: 0))
        PopopxStoreEntitlements.Outcome.AlreadyApplied -> Unit
        is PopopxStoreEntitlements.Outcome.Failed ->
          showToast(
            generalGetString(
              if (outcome.error == PopopxBadgeCreditsError.KeychainUnavailable) MR.strings.popopx_paywall_secure_storage_unavailable
              else MR.strings.popopx_paywall_activation_failed
            )
          )
      }
    }
    PopopxBillingResult.Pending -> showToast(generalGetString(MR.strings.popopx_paywall_pending))
    PopopxBillingResult.Cancelled -> showToast(generalGetString(MR.strings.popopx_paywall_cancelled))
    // No "store unavailable" toast: the caller feeds this verdict into its lane admission, and the
    // page itself switches to the external checkout / redeem entry — a prompt on top of a page that
    // already changed would just be the old dead end in words.
    PopopxBillingResult.StoreUnavailable -> Unit
    is PopopxBillingResult.Failed ->
      showToast(generalGetString(MR.strings.popopx_paywall_failed).format(result.reason ?: ""))
  }
  return result
}

/** The Badge / Gift segments (`PopopxSegmentedControl`): a bordered track, the selection brand-filled. */
@Composable
private fun PopopxPaywallSegmented(selected: PopopxPaywallTab, onSelect: (PopopxPaywallTab) -> Unit) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 48.dp)
      .background(PopopxSurface, shape)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .padding(2.dp),
    horizontalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    PopopxPaywallTab.entries.forEach { tab ->
      val isSelected = tab == selected
      Box(
        Modifier
          .weight(1f)
          .heightIn(min = 48.dp)
          .clip(shape)
          .background(if (isSelected) PopopxBrand else Color.Transparent)
          .clickable { onSelect(tab) },
        contentAlignment = Alignment.Center,
      ) {
        Text(
          stringResource(if (tab == PopopxPaywallTab.BADGE) MR.strings.popopx_paywall_tab_badge else MR.strings.popopx_paywall_tab_gift),
          style = PopopxTypeScale.callout,
          fontWeight = FontWeight.SemiBold,
          color = if (isSelected) PopopxOnBrand else MaterialTheme.colors.onSurface,
        )
      }
    }
  }
}

/** `groupHeader`: the "Auto-renewing subscriptions" heading above the subscription cards. */
@Composable
private fun PopopxPaywallGroupHeader(title: String) {
  Text(
    title,
    style = PopopxTypeScale.headline,
    color = MaterialTheme.colors.onBackground,
    modifier = Modifier.padding(top = PopopxSpace.xxs),
  )
}

/**
 * The no-store exit (`androidFossPaymentLane` builds and google builds the store has not answered in):
 * instead of dimming every CTA, the page names the two working routes — the official checkout page,
 * which hands back an activation code, and the code entry right beside it. Nothing here fails on tap:
 * both buttons open a surface that can complete the purchase.
 */
@Composable
private fun PopopxExternalCheckoutCard(onCheckout: () -> Unit, onEnterCode: () -> Unit) {
  CommerceSurface {
    Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs), verticalAlignment = Alignment.CenterVertically) {
      Icon(painterResource(MR.images.ic_secure_shield_lock), null, Modifier.size(PopopxSize.iconM), tint = PopopxLabelHint)
      Text(
        stringResource(MR.strings.popopx_paywall_external_title),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
      )
    }
    Text(
      stringResource(MR.strings.popopx_paywall_external_body),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
    )
    PopopxPrimaryButton(
      text = stringResource(MR.strings.popopx_paywall_open_checkout),
      onClick = onCheckout,
      icon = MR.images.ic_cart,
    )
    PopopxSecondaryButton(
      text = stringResource(MR.strings.popopx_paywall_redeem),
      icon = MR.images.ic_redeem,
      onClick = onEnterCode,
    )
  }
}

/**
 * The BTCPay channel's own price list: exactly two plans, 1 month (`1m`, 30 days, $6.99) and 12 months
 * (`12m`, 365 days, $49.99), each one tap away from a structured order in the official bot chat. Retired
 * tiers keep parsing for old orders but are not offered here. A tier without a locally verified price prints
 * the "quoted in chat" sentence rather than a number nobody checked (`PopopxBotSku.fallbackPriceText`).
 */
@Composable
private fun PopopxBotTierCards(botBusy: MutableState<PopopxBotSku?>, place: (PopopxBotSku) -> Unit) {
  PopopxBotSku.badgeTiers.forEach { botSku ->
    val period = botSku.period
    PopopxTierCard(
      title = when (botSku) {
        PopopxBotSku.BADGE_MONTHLY -> stringResource(MR.strings.commerce_bot_tier_one_month)
        PopopxBotSku.BADGE_ANNUAL -> stringResource(MR.strings.commerce_bot_tier_twelve_months)
        else -> if (period != null) stringResource(MR.strings.commerce_bot_tier_days, period.days) else botSku.productId
      },
      note = null,
      badge = null,
      priceText = botSku.fallbackPriceText ?: stringResource(MR.strings.commerce_bot_quote_only),
      priceSuffix = when (botSku) {
        PopopxBotSku.BADGE_MONTHLY -> stringResource(MR.strings.popopx_paywall_price_month)
        PopopxBotSku.BADGE_ANNUAL -> stringResource(MR.strings.popopx_paywall_price_year)
        else -> null
      },
      actionText = stringResource(MR.strings.commerce_bot_open),
      enabled = botBusy.value == null,
      loading = botBusy.value == botSku,
      statement = stringResource(MR.strings.commerce_bot_tier_statement),
      stackAction = true,
      onBuy = { place(botSku) },
    )
  }
}

/**
 * The three credit packs on the bot channel; they credit the local wallet the moment the receipt is activated.
 * Each card prints its published USD price (`$1.99`, `$8.99`, `$29.99`) rather than the quote-only fallback, and
 * its CTA opens the payment bot with that pack's order request.
 */
@Composable
internal fun PopopxBotCreditPacks(botBusy: MutableState<PopopxBotSku?>, place: (PopopxBotSku) -> Unit) {
  PopopxBotSku.creditPacks.forEach { botSku ->
    PopopxTierCard(
      title = stringResource(MR.strings.popopx_paywall_credits_amount, botSku.creditsAmount ?: 0),
      note = null,
      badge = null,
      priceText = botSku.fallbackPriceText ?: stringResource(MR.strings.commerce_bot_quote_only),
      priceSuffix = null,
      actionText = stringResource(MR.strings.commerce_bot_open),
      enabled = botBusy.value == null,
      loading = botBusy.value == botSku,
      statement = null,
      stackAction = true,
      onBuy = { place(botSku) },
    )
  }
}

/**
 * One tap, one order: the latch is claimed before any coroutine starts (the tier card's spinner only
 * re-attaches after recomposition, so a same-frame second tap would otherwise send a second order),
 * then the no-dialog opener plans the bot contact, sends the structured order and hands the user to
 * the bot chat where the signed receipt will arrive. Failures speak in toasts and leave the page alive.
 */
private fun launchPopopxBotOrder(busy: MutableState<PopopxBotSku?>, botSku: PopopxBotSku) {
  // Defense in depth: the Play build has no bot lane at all, so even a stray call must not send an order.
  if (PopopxBillingGateway.channel != PopopxBillingChannel.VOUCHER) return
  if (busy.value != null) return
  busy.value = botSku
  withBGApi {
    val result = PopopxBotPay.placeOrder(botSku, 1)
    withContext(Dispatchers.Main) {
      busy.value = null
      when (result) {
        is PopopxBotOrderResult.Sent -> {
          val chat = chatModel.getContactChat(result.contactId)
          if (chat != null) {
            openChat_(chatModel, chatModel.remoteHostId(), close = { ModalManager.closeAllModalsEverywhere() }, chat)
          } else {
            showToast(generalGetString(MR.strings.commerce_bot_order_failed))
          }
        }
        PopopxBotOrderResult.NoBotAddress -> showToast(generalGetString(MR.strings.commerce_bot_missing))
        PopopxBotOrderResult.ConnectFailed,
        PopopxBotOrderResult.BotUnreachable -> showToast(generalGetString(MR.strings.commerce_bot_unavailable))
        // The row is written, the message is not out: nothing reached the bot, so nothing was charged.
        PopopxBotOrderResult.LedgerUnavailable,
        PopopxBotOrderResult.SendFailed -> showToast(generalGetString(MR.strings.commerce_bot_order_failed))
      }
    }
  }
}

/**
 * `tierCard`: the brand-gradient card the price list is made of — title and note in the brand ink,
 * the save-% capsule riding the header, the price with its period suffix, the white pill CTA, and
 * one slot for "does this tier charge again" (`renewalStatement`), so the two subscription cards
 * differ from a gift card only in that sentence.
 */
@Composable
private fun PopopxTierCard(
  title: String,
  note: String?,
  badge: String?,
  priceText: String,
  priceSuffix: String?,
  actionText: String,
  enabled: Boolean,
  loading: Boolean,
  statement: String?,
  stackAction: Boolean = false,
  onBuy: () -> Unit,
) {
  val shape = RoundedCornerShape(PopopxRadiusCard)
  Column(
    Modifier
      .fillMaxWidth()
      .clip(shape)
      .background(Brush.verticalGradient(listOf(PopopxBrand, lerp(PopopxBrand, Color.Black, 0.18f))), shape)
      .padding(PopopxSpace.m),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.s),
  ) {
    Row(
      Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
      verticalAlignment = Alignment.Top,
    ) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = PopopxTypeScale.title2, color = PopopxOnBrand)
        if (note != null) Text(note, style = PopopxTypeScale.caption, color = PopopxOnBrand.copy(alpha = 0.85f))
      }
      if (badge != null) {
        Text(
          badge,
          style = PopopxTypeScale.metricSmall,
          color = PopopxOnBrand,
          maxLines = 1,
          modifier = Modifier
            .background(PopopxOnBrand.copy(alpha = 0.18f), RoundedCornerShape(PopopxRadiusChip))
            .padding(horizontal = PopopxSpace.xs, vertical = 2.dp),
        )
      }
    }
    if (stackAction) {
      TierPriceRow(priceText, priceSuffix, Modifier.fillMaxWidth())
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TierAction(actionText, enabled, loading, onBuy)
      }
    } else {
      Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        TierPriceRow(priceText, priceSuffix, Modifier.weight(1f))
        TierAction(actionText, enabled, loading, onBuy)
      }
    }
    if (statement != null) {
      Text(statement, style = PopopxTypeScale.caption, color = PopopxOnBrand.copy(alpha = 0.8f))
    }
  }
}

@Composable
private fun TierPriceRow(priceText: String, priceSuffix: String?, modifier: Modifier = Modifier) {
  Row(modifier, verticalAlignment = Alignment.Bottom) {
    Text(priceText, style = PopopxTypeScale.display, color = PopopxOnBrand, maxLines = 1)
    if (priceSuffix != null) {
      Text(
        "\u00A0$priceSuffix",
        style = PopopxTypeScale.callout,
        color = PopopxOnBrand.copy(alpha = 0.9f),
        maxLines = 1,
        modifier = Modifier.padding(bottom = 5.dp),
      )
    }
  }
}

@Composable
private fun TierAction(actionText: String, enabled: Boolean, loading: Boolean, onBuy: () -> Unit) {
  PopopxPressable(onClick = onBuy, enabled = enabled && !loading, haptic = true) {
    Row(
      Modifier
        .alpha(if (enabled) 1f else 0.5f)
        .background(PopopxSurface, RoundedCornerShape(PopopxRadiusChip))
        .heightIn(min = PopopxSpace.xxl)
        .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (loading) {
        CircularProgressIndicator(Modifier.size(14.dp), color = PopopxBrand, strokeWidth = 1.5.dp)
      } else {
        Text(actionText, style = PopopxTypeScale.headline, color = PopopxBrand, maxLines = 1)
      }
    }
  }
}

/** `benefitStrip`: five lines, each one something this device actually ships. */
@Composable
private fun PopopxPaywallBenefits() {
  PopopxSection(title = stringResource(MR.strings.popopx_paywall_benefits_title)) {
    Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
      PopopxBullet(MR.images.ic_verified_filled, stringResource(MR.strings.popopx_paywall_benefit_badge), tint = PopopxBrand)
      PopopxBullet(MR.images.ic_bar_chart, stringResource(MR.strings.popopx_paywall_benefit_status), tint = PopopxBrand)
      PopopxBullet(MR.images.ic_qr_code, stringResource(MR.strings.popopx_paywall_benefit_cards), tint = PopopxBrand)
      PopopxBullet(MR.images.ic_secure_shield_lock, stringResource(MR.strings.popopx_paywall_benefit_no_read), tint = PopopxBrand)
      PopopxBullet(MR.images.ic_group_off, stringResource(MR.strings.popopx_paywall_benefit_no_account), tint = PopopxBrand)
    }
  }
}

/**
 * The fixed footer (`PopopxBadgePaywallView.swift` `footer`, `:449-492`): the redeem entry, the two
 * legal links, and the restore / compute-credits / close row. Restore is a store action, so the
 * voucher channel (no store) does not draw it.
 */
@Composable
private fun PopopxPaywallFooter(
  showStoreActions: Boolean,
  restoring: Boolean,
  onRestore: () -> Unit,
  onRedeem: () -> Unit,
  onCredits: () -> Unit,
  onClose: () -> Unit,
) {
  val secondary = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
  Column(
    Modifier
      .fillMaxWidth()
      .background(MaterialTheme.colors.background)
      .navigationBarsPadding()
      .padding(horizontal = PopopxSpace.m)
      .padding(top = PopopxSpace.xs, bottom = PopopxSpace.m + PopopxSpace.l),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    PopopxSecondaryButton(
      text = stringResource(MR.strings.popopx_paywall_redeem),
      icon = MR.images.ic_redeem,
      onClick = onRedeem,
    )
    Row(
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.l),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      PopopxFooterLink(stringResource(MR.strings.onboarding_v2_privacy_policy), secondary) {
        showPopopxLocalLegalDocument(PopopxLegalDocument.PRIVACY)
      }
      PopopxFooterLink(stringResource(MR.strings.onboarding_v2_terms_of_use), secondary) {
        showPopopxLocalLegalDocument(PopopxLegalDocument.TERMS)
      }
    }
    Row(
      Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (showStoreActions) {
        PopopxFooterAction(
          text = stringResource(MR.strings.popopx_paywall_restore),
          color = PopopxBrand,
          enabled = !restoring,
          busy = restoring,
          modifier = Modifier.weight(1f),
          onClick = onRestore,
        )
      }
      PopopxFooterAction(
        text = stringResource(MR.strings.popopx_paywall_credits_name),
        color = PopopxBrand,
        modifier = Modifier.weight(1f),
        onClick = onCredits,
      )
      PopopxFooterAction(
        text = stringResource(MR.strings.popopx_paywall_close),
        color = PopopxBrand,
        modifier = Modifier.weight(1f),
        onClick = onClose,
      )
    }
  }
}

/** A caption text action with a real 48dp touch target; iOS draws these without button chrome. */
@Composable
private fun PopopxFooterAction(
  text: String,
  color: Color,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  busy: Boolean = false,
  onClick: () -> Unit,
) {
  Row(
    modifier
      .heightIn(min = 48.dp)
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .clickable(enabled = enabled, onClick = onClick),
    horizontalArrangement = Arrangement.Center,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (busy) {
      CircularProgressIndicator(
        Modifier.size(12.dp).padding(end = PopopxSpace.xxs),
        color = PopopxBrand,
        strokeWidth = 1.5.dp
      )
    }
    Text(text, style = PopopxTypeScale.caption, color = color, maxLines = 1)
  }
}

/** A caption-sized text link with its own hit padding; iOS draws these without button chrome. */
@Composable
private fun PopopxFooterLink(
  text: String,
  color: Color,
  enabled: Boolean = true,
  onClick: () -> Unit,
) {
  Box(
    Modifier
      .heightIn(min = 48.dp)
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .clickable(enabled = enabled, onClick = onClick)
      .padding(horizontal = PopopxSpace.xs),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text,
      style = PopopxTypeScale.caption,
      color = color,
      maxLines = 1,
    )
  }
}

// MARK: - Compute-credits centre (`PopopxCreditsStoreView.swift`, top-up half)

/**
 * The `POPOPX Compute Credits` page the paywall footer and the Me tab open: this device's balance
 * and the three credit packs. Cash prices come from the store catalog when the google channel
 * answers, and the published USD list prices stand in while it has not — missing rather than
 * invented. On the voucher channel the bot packs print those same published prices and route each
 * tap to the payment bot instead of drawing dead Play buy buttons.
 */
@Composable
fun PopopxCreditsCenterSheet(close: () -> Unit) {
  val scope = rememberCoroutineScope()
  val channel = PopopxBillingGateway.channel
  // Same admission as the paywall: start from the cheap package check, tighten with the real
  // GMS + BillingClient handshake, and demote for good if a purchase attempt says the store
  // is not actually there.
  val admission = remember { PopopxStoreAdmission(channel, PopopxBillingGateway.isStoreReady()) }
  var catalog by remember { mutableStateOf(mapOf<PopopxBillingSku, PopopxBillingProduct>()) }
  var busySku by remember { mutableStateOf<PopopxBillingSku?>(null) }
  val botBusy = remember { mutableStateOf<PopopxBotSku?>(null) }
  // The wallet's observed balance: every write in this process (store purchase, code, bot receipt, red
  // packet) bumps the ledger's revision cell, so this page never shows a pre-purchase number again.
  val balance = PopopxCreditsManager.shared.observableBalance

  LaunchedEffect(Unit) {
    if (channel == PopopxBillingChannel.GOOGLE_PLAY) {
      admission.applyProbe(PopopxBillingGateway.probeStoreReadiness())
    }
  }
  LaunchedEffect(admission.storeReady) {
    if (admission.storeReady) {
      catalog = try {
        PopopxBillingGateway.loadCatalog().associateBy { it.sku }
      } catch (e: Exception) {
        emptyMap()
      }
    }
  }
  val canPurchase = admission.storeReady
  // Same rule as the paywall: the bot / web checkout lane exists only on the voucher channel, so the
  // Play build shows no bot pack and no external checkout, even after a mid-session demotion.
  val externalLane = admission.externalLane && channel == PopopxBillingChannel.VOUCHER
  val uriHandler = LocalUriHandler.current
  // The code entry: a redeemed code lands through the credits ledger, whose revision the balance above
  // already subscribes to — closing the sheet is all this callback still has to do.
  val openRedeem: () -> Unit = {
    ModalManager.fullscreen.showCustomModal { closeRedeem ->
      PopopxVoucherRedeemSheet(close = closeRedeem)
    }
  }
  val openCheckout: () -> Unit = {
    val linkReturns = appLinkSchemeRegistered()
    if (fossPaymentIsOpaqueBotLink()) {
      withBGApi {
        planAndConnect(
          chatModel.remoteHostId(),
          ANDROID_FOSS_PAYMENT_URL,
          close = { ModalManager.closeAllModalsEverywhere() },
        )
      }
    } else {
      uriHandler.openUriCatching(badgePaymentUrl(linkReturns, androidFoss = true))
    }
    if (!linkReturns) openRedeem()
  }
  val buy: (PopopxBillingSku) -> Unit = { sku ->
    if (busySku == null) {
      // Claimed synchronously (see the paywall's `buy`): a same-frame second tap must not start
      // a second billing flow before the card's `loading` re-attaches.
      busySku = sku
      scope.launch {
        try {
          admission.applyOutcome(popopxSettleStorePurchase(sku))
        } finally {
          busySku = null
        }
      }
    }
  }

  ModalView(close = close) {
    Column(Modifier.fillMaxSize()) {
      // Same single-scroll shape as the paywall: the header rides inside `ColumnWithScrollBar`
      // (its app-bar spacer), so the balance card opens right under the subtitle instead of under
      // a duplicated 56 dp blank.
      ColumnWithScrollBar(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
        PopopxPageContent(
          Modifier
            .fillMaxWidth()
            .padding(horizontal = PopopxSpace.m)
            .padding(top = PopopxSpace.xs, bottom = PopopxSpace.l),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(MR.strings.popopx_paywall_credits_name), style = PopopxTypeScale.title2, color = MaterialTheme.colors.onBackground)
            Text(
              stringResource(MR.strings.popopx_paywall_subtitle),
              style = PopopxTypeScale.callout,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
          }
          CommerceSurface {
            Row(
              Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                stringResource(MR.strings.discover_credits_balance),
                style = PopopxTypeScale.caption,
                color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
                modifier = Modifier.weight(1f)
              )
              Text(
                stringResource(MR.strings.popopx_paywall_credits_amount).format(balance),
                style = PopopxTypeScale.title2,
                color = MaterialTheme.colors.onBackground,
              )
            }
          }
          PopopxPaywallGroupHeader(stringResource(MR.strings.popopx_credits_top_up_title))
          if (canPurchase) {
            PopopxBillingSku.entries.filter { it.kind == PopopxBillingKind.CREDITS }
              .forEach { sku ->
                PopopxTierCard(
                  title = stringResource(MR.strings.popopx_paywall_credits_amount).format(sku.creditAmount ?: 0),
                  note = null,
                  badge = null,
                  priceText = catalog[sku]?.priceText ?: sku.fallbackPriceText,
                  priceSuffix = null,
                  actionText = stringResource(MR.strings.popopx_paywall_buy),
                  enabled = true,
                  loading = busySku == sku,
                  statement = null,
                  onBuy = { buy(sku) },
                )
              }
            Text(
              stringResource(MR.strings.popopx_paywall_no_bonus),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
          }

          // The BTCPay lane exists only on the voucher channel: primary where Play Billing is absent
          // (foss), and absent entirely from the Play build.
          if (externalLane) {
            PopopxPaywallGroupHeader(stringResource(MR.strings.commerce_bot_section_title))
            Text(
              stringResource(MR.strings.commerce_bot_credits_caption),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            )
            PopopxBotCreditPacks(botBusy = botBusy, place = { launchPopopxBotOrder(botBusy, it) })

            if (!fossPaymentIsOpaqueBotLink()) {
              // A voucher-channel build whose sealed billing target is a real checkout page keeps that page
              // as the web exit; the sealed-funnel build has no page at all, so the bot packs are its whole lane.
              PopopxExternalCheckoutCard(onCheckout = openCheckout, onEnterCode = openRedeem)
            }
          }

          // The ledger is the account's own history: sealed at rest (`PopopxCommerceStore`) and shown newest first,
          // with the running balance each row recorded, so "where did these credits go" is answered on this page.
          PopopxPaywallGroupHeader(stringResource(MR.strings.popopx_credits_ledger_title))
          PopopxCreditsLedger(entries = PopopxCreditsManager.shared.recentEntries)
        }
      }
      Column(
        Modifier
          .fillMaxWidth()
          .background(MaterialTheme.colors.background)
          .navigationBarsPadding()
          .padding(horizontal = PopopxSpace.m)
          .padding(top = PopopxSpace.xs, bottom = PopopxSpace.m + PopopxSpace.l),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        PopopxSecondaryButton(
          text = stringResource(MR.strings.popopx_paywall_redeem),
          icon = MR.images.ic_redeem,
          onClick = openRedeem,
        )
        PopopxFooterAction(
          text = stringResource(MR.strings.popopx_paywall_close),
          color = PopopxBrand,
          modifier = Modifier.fillMaxWidth(),
          onClick = close,
        )
      }
    }
  }
}

/** The Me tab's "Compute Credits wallet" / "Purchase credits" rows land here (iOS `showsCreditsStore`). */
fun showPopopxCreditsCenter() {
  ModalManager.fullscreen.showCustomModal { close ->
    PopopxCreditsCenterSheet(close = close)
  }
}

/**
 * The ledger half of the credits page: newest first, each row a signed amount, the note the writer
 * recorded, its timestamp, and the balance the row left behind (hidden on pre-field rows, `:1264`).
 * A spend is drawn in the page's ordinary ink and an income in the success ink — the sign already
 * carries the direction for a screen reader, the colour only repeats it.
 */
@Composable
private fun PopopxCreditsLedger(entries: List<PopopxCreditsEntry>) {
  if (entries.isEmpty()) {
    Text(
      stringResource(MR.strings.popopx_credits_ledger_empty),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
    )
    return
  }
  val secondary = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
  Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
    entries.take(50).forEach { entry ->
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
          Text(entry.note, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.onBackground, maxLines = 2)
          Text(
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(entry.timestampMs)),
            style = PopopxTypeScale.caption,
            color = secondary,
          )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(1.dp)) {
          Text(
            if (entry.amount > 0) "+${entry.amount}" else "${entry.amount}",
            style = PopopxTypeScale.headline,
            color = if (entry.amount > 0) PopopxSuccessInk else MaterialTheme.colors.onBackground,
          )
          entry.balanceAfter?.let {
            Text(
              stringResource(MR.strings.popopx_credits_ledger_balance_after_format).format(it),
              style = PopopxTypeScale.caption,
              color = secondary,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun PopopxDivider() {
  Box(
    Modifier
      .fillMaxWidth()
      .padding(vertical = PopopxSpace.xs)
      .height(PopopxSize.hairline)
      .background(MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.separator))
  )
}

/** One tinted-glyph bullet of a section card; text wraps, glyph stays top-aligned. */
@Composable
private fun PopopxBullet(icon: ImageResource, text: String, tint: Color = PopopxMeshInk) {
  Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
    verticalAlignment = Alignment.Top,
  ) {
    Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconM), tint = tint)
    Text(text, style = PopopxTypeScale.callout, color = MaterialTheme.colors.onBackground, modifier = Modifier.weight(1f))
  }
}

/**
 * The membership card, shared by the paywall and the badge detail panel (iOS's `membershipCard`,
 * `PopopxBadgePaywallView.swift`): what a lit badge is worth and which boundary the three trial
 * days draw. One composable, so the two pages cannot disagree about the product.
 */
@Composable
private fun PopopxMembershipCard() {
  PopopxGlassSurface(
    tier = PopopxGlassTier.Tinted,
    cornerRadius = PopopxRadiusCard,
    backdrop = null,
    backdropOrigin = Offset.Unspecified,
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      Text(stringResource(MR.strings.popopx_membership_name), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      PopopxBullet(MR.images.ic_shield, stringResource(MR.strings.popopx_membership_benefit_network))
      PopopxBullet(MR.images.ic_star, stringResource(MR.strings.popopx_membership_benefit_badge))
      Text(
        stringResource(MR.strings.popopx_membership_trial_statement),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
      )
    }
  }
}

// MARK: - Trial welcome

/**
 * `PopopxTrialWelcomeModal`: eligibility first, then the claim. The footer never places a button
 * that can only report an error — without [PopopxBadgeManager.canClaimPioneerTrial] it explains
 * instead of offering the claim (`PopopxTrialWelcomeModal.swift:146-178`).
 */
@Composable
fun PopopxTrialWelcomeSheet(close: () -> Unit) {
  val scope = rememberCoroutineScope()
  val badge = PopopxBadgeManager.shared
  val record = remember { badge.record() }
  val canClaim = remember { badge.canClaimPioneerTrial() }
  val pioneer = record?.source == PopopxBadgeSource.PIONEER_TRIAL
  val trialDays = (PopopxCommerceLimits.TRIAL_SECONDS / DAY_SECONDS).toInt()
  var claiming by remember { mutableStateOf(false) }
  var failure by remember { mutableStateOf<String?>(null) }

  val claim: () -> Unit = {
    if (!claiming) {
      claiming = true
      scope.launch {
        if (badge.issuePioneerTrialIfNeeded() != null) {
          showToast(generalGetString(MR.strings.popopx_trial_toast_claimed))
          delay(600)
          close()
        } else {
          // Guard already written under concurrency, or the one secure-storage write failed —
          // both collapse into the single honest sentence, with no retry loop.
          failure = generalGetString(MR.strings.popopx_trial_claim_failed)
        }
        claiming = false
      }
    }
  }

  ModalView(close = close) {
    // One scroll region (see the paywall): `ColumnWithScrollBar` owns the app-bar offset, so the
    // title sits xs under the back arrow instead of a duplicated 56 dp spacer below it.
    ColumnWithScrollBar(Modifier.fillMaxSize(), horizontalAlignment = Alignment.Start) {
      PopopxPageContent(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = PopopxSpace.m)
          .padding(top = PopopxSpace.xs, bottom = PopopxSpace.l),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
          Text(stringResource(MR.strings.popopx_trial_title), style = PopopxTypeScale.title2, color = MaterialTheme.colors.onBackground)
          Text(
            stringResource(MR.strings.popopx_trial_subtitle),
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
          )
        }

        // Hero: the enlarged capsule preview, so the top bar's new inhabitant is seen before
        // the claim (`:79-94`).
        Column(
          Modifier
            .fillMaxWidth()
            .background(PopopxMeshInk.copy(alpha = 0.10f), RoundedCornerShape(PopopxRadiusCard))
            .padding(PopopxSpace.m),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
        ) {
          PopopxBadgeCapsule(
            onClick = null,
            phaseOverride = if (pioneer) null else PopopxBadgePhase.Trial(commerceNowMs() + PopopxCommerceLimits.TRIAL_SECONDS * 1_000),
          )
          Text(
            stringResource(MR.strings.popopx_trial_hero_note, trialDays),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
          )
        }

        PopopxSection(title = stringResource(MR.strings.popopx_trial_benefits_title)) {
          Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
            PopopxBullet(MR.images.ic_lock, stringResource(MR.strings.popopx_trial_benefit_route))
            PopopxBullet(MR.images.ic_refresh, stringResource(MR.strings.popopx_trial_benefit_fallback, trialDays))
            PopopxBullet(MR.images.ic_history, stringResource(MR.strings.popopx_trial_benefit_history))
          }
        }

        if (canClaim || pioneer) {
          PopopxSection(
            title = stringResource(MR.strings.popopx_trial_boundary_title),
            footnote = stringResource(MR.strings.popopx_trial_boundary_footnote),
          ) {
            Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
              PopopxBullet(MR.images.ic_id_card, stringResource(MR.strings.popopx_trial_boundary_device))
              PopopxBullet(MR.images.ic_person_off, stringResource(MR.strings.popopx_trial_boundary_no_account))
              PopopxBullet(MR.images.ic_redeem, stringResource(MR.strings.popopx_trial_boundary_one_time))
            }
          }
        }

        failure?.let {
          Row(
            Modifier
              .fillMaxWidth()
              .background(MaterialTheme.colors.error.copy(alpha = 0.10f), RoundedCornerShape(PopopxRadiusControl))
              .padding(PopopxSpace.s),
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
            verticalAlignment = Alignment.Top,
          ) {
            Icon(painterResource(MR.images.ic_error), null, Modifier.size(PopopxSize.iconM), tint = MaterialTheme.colors.error)
            Text(it, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onBackground)
          }
        }

        when {
          // A claimed pioneer trial is a lit badge with a detail page of its own
          // (`PopopxTrialWelcomeModal.swift:221`: "See badge details"), not only a dead end.
          pioneer -> PopopxSecondaryButton(
            text = stringResource(MR.strings.popopx_badge_detail_view),
            icon = MR.images.ic_visibility,
            onClick = {
              close()
              showPopopxBadgeDetail()
            }
          )
          canClaim -> PopopxPrimaryButton(
            text = stringResource(MR.strings.popopx_trial_claim, trialDays),
            onClick = claim,
            icon = MR.images.ic_star,
            loading = claiming,
          )
          else -> PopopxSecondaryButton(text = stringResource(MR.strings.popopx_trial_close), onClick = close)
        }
        // The paid exit stays below the free step in every state (`:168-177`).
        PopopxSecondaryButton(
          text = stringResource(MR.strings.popopx_paywall_choose_plan),
          icon = MR.images.ic_id_card,
          onClick = {
            close()
            showPopopxBadgePaywall(notice = false)
          }
        )
      }
    }
  }
}

/**
 * The chat list's one first-launch notice (`ChatsListView.swift:816-824`): asked once per install,
 * only while the trial is still claimable. After a successful onboarding claim this is a no-op —
 * exactly the iOS contract, where the flag persists independently of the Keychain guard.
 */
@Composable
fun PopopxTrialWelcomeTrigger() {
  LaunchedEffect(Unit) {
    if (!appPlatform.isAndroid) return@LaunchedEffect
    if (settings.getBooleanOrNull(TRIAL_WELCOME_ASKED_KEY) == true) return@LaunchedEffect
    if (!PopopxBadgeManager.shared.canClaimPioneerTrial()) return@LaunchedEffect
    settings.putBoolean(TRIAL_WELCOME_ASKED_KEY, true)
    showPopopxTrialWelcome()
  }
}

// MARK: - Voucher redemption

private data class PopopxRedeemTerminal(val message: String, val isError: Boolean)

private suspend fun popopxRedemptionTerminal(call: suspend () -> PopopxRedemptionOutcome): PopopxRedeemTerminal =
  try {
    when (call()) {
      is PopopxRedemptionOutcome.Initiated -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_initiated), false)
      is PopopxRedemptionOutcome.Completed -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_done), false)
      is PopopxRedemptionOutcome.Failed -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_failed), true)
    }
  } catch (e: Exception) {
    PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_failed), true)
  }

/**
 * The REAL terminal line of a pasted code arrives long after this sheet's first toast: the leg ends
 * when the peer's ACK lands (or a leg timer fires), which is when the badge actually lights up. The
 * router's one-shot listener is installed here so that moment produces one toast — success with the
 * days the code added, or the failure sentence — and then clears itself.
 *
 * The listener runs from the signalling pump, not from the UI: `Toast` there would have no Looper on
 * Android, so the toast hop to Main is explicit and per-event (the sheet may already be closed; the
 * listener outlives it on purpose).
 */
private fun popopxInstallRedemptionToast() {
  PopopxSilentSignalingRouter.shared.onRedemptionSettled = { _, outcome, isCredit ->
    val message = when (outcome) {
      is PopopxRedemptionOutcome.Completed ->
        if (isCredit) {
          generalGetString(MR.strings.popopx_redeem_done)
        } else {
          // The commerce gate activated the grant before this fires, so `record()` is the row that
          // just landed. Its period is "how many days this code adds" — the amount asked for.
          val days = PopopxBadgeManager.shared.record()?.period?.days
          if (days != null) String.format(generalGetString(MR.strings.popopx_redeem_success_days), days)
          else generalGetString(MR.strings.popopx_redeem_done)
        }
      is PopopxRedemptionOutcome.Failed -> generalGetString(MR.strings.popopx_redeem_failed)
      is PopopxRedemptionOutcome.Initiated -> generalGetString(MR.strings.popopx_redeem_initiated)
    }
    CoroutineScope(Dispatchers.Main).launch { showToast(message) }
  }
}

/**
 * `PopopxVoucherRedeemSheet`: paste a `PPX1-` badge code or `PPXC1-` credit code, verify it
 * locally, then hand the voucher identity to the silent signaling router — the code text itself
 * never leaves this screen (`PopopxVoucherRedeemSheet.swift:220-300`).
 */
@Composable
fun PopopxVoucherRedeemSheet(close: () -> Unit) {
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current
  val value = remember { mutableStateOf("") }
  var submitting by remember { mutableStateOf(false) }
  var terminal by remember { mutableStateOf<PopopxRedeemTerminal?>(null) }

  val submit: () -> Unit = {
    if (!submitting) {
      // Claimed HERE, synchronously, and before the coroutine is dispatched: setting it inside the
      // launch left a window where a double tap started two one-shot redemptions (the iOS round's
      // first real finding, `PopopxVoucherRedeemSheet.submit()`).
      submitting = true
      terminal = null
      val normalized = PopopxRedeemCode.normalized(value.value)
      val prefix = PopopxRedeemCode.prefixOf(normalized)
      scope.launch {
        try {
          val result = when (prefix) {
          PopopxRedeemCode.PREFIX -> {
            val envelope = PopopxRedeemCode.decode(normalized)
            when {
              envelope == null -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_invalid), true)
              PopopxP2PVoucherVault.shared.grant(envelope.voucherId) != null ->
                PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_already), true)
              else -> {
                popopxInstallRedemptionToast()
                popopxRedemptionTerminal {
                  PopopxSilentSignalingRouter.shared.startExternalRedeem(envelope.voucherId, envelope.inviteLink)
                }
              }
            }
          }
          PopopxRedeemCode.CREDIT_PREFIX -> {
            val envelope = PopopxRedeemCode.decodeCredit(normalized)
            when {
              envelope == null -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_invalid), true)
              PopopxP2PVoucherVault.shared.creditGrant(envelope.voucherId) != null ->
                PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_already), true)
              else -> {
                popopxInstallRedemptionToast()
                popopxRedemptionTerminal {
                  PopopxSilentSignalingRouter.shared.startExternalCreditRedeem(envelope.voucherId, envelope.inviteLink)
                }
              }
            }
          }
          else -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_invalid), true)
          }
          terminal = result
          showToast(result.message)
        } finally {
          // Runs on every exit — completion, refusal AND an exception — so the button never stays
          // locked with no way back (a failed redemption may simply be retried after fixing the code).
          submitting = false
        }
      }
    }
  }

  ModalView(close = close) {
    // One scroll region (see the paywall): the redeem title sits xs under the back arrow, and the
    // input field follows the title at the column's own 16 dp rhythm.
    ColumnWithScrollBar(Modifier.fillMaxSize(), horizontalAlignment = Alignment.Start) {
      PopopxPageContent(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = PopopxSpace.m)
          .padding(top = PopopxSpace.xs, bottom = PopopxSpace.l),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
      ) {
        Text(stringResource(MR.strings.popopx_redeem_title), style = PopopxTypeScale.title2, color = MaterialTheme.colors.onBackground)
        PopopxOnboardingTextField(
          prompt = stringResource(MR.strings.popopx_redeem_hint),
          value = value,
          icon = MR.images.ic_redeem,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          PopopxGhostButton(
            text = stringResource(MR.strings.popopx_redeem_paste),
            modifier = Modifier.weight(1f),
            onClick = {
              val text = clipboard.getText()?.text
              if (text.isNullOrBlank()) showToast(generalGetString(MR.strings.popopx_redeem_clipboard_empty))
              else value.value = text
            }
          )
          PopopxPrimaryButton(
            text = stringResource(MR.strings.popopx_redeem_action),
            onClick = submit,
            modifier = Modifier.weight(1f),
            enabled = value.value.isNotBlank(),
            loading = submitting,
            loadingText = stringResource(MR.strings.commerce_sending),
          )
        }
        terminal?.let {
          Text(
            it.message,
            style = PopopxTypeScale.subheadline,
            color = if (it.isError) MaterialTheme.colors.error else PopopxSuccessInk
          )
        }
      }
    }
  }
}

// MARK: - Badge detail (`PopopxBadgeDetailSheet.swift`)

/**
 * The badge detail panel the capsule, the trial sheet and the paywall all promise: which source
 * the current badge came from, when it runs out, how often the node route rotates, and — for a
 * store subscription — what Google Play will do next. The store half is read once through the
 * gateway's restore sweep, which is a query in the Play lane; when the store cannot answer the
 * rows say "not readable" instead of guessing (iOS's `statusUnavailable`, missing rather than
 * false). Nothing on this page contacts a POPOPX server.
 */
@Composable
fun PopopxBadgeDetailSheet(close: () -> Unit, onOpenPaywall: () -> Unit) {
  val badge = PopopxBadgeManager.shared
  // Observed, not remembered: activating a receipt in the chat behind this sheet must repaint every
  // provenance row here without a reopen.
  val record = badge.observableRecord()
  val phase = badge.observablePhase()
  var now by remember { mutableStateOf(commerceNowMs()) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(30_000)
      now = commerceNowMs()
    }
  }
  val remaining = phase.remainingSeconds(now)
  val subscriptionSource = record?.source == PopopxBadgeSource.APPLE_SUBSCRIPTION

  // One read of what the store itself holds. null = the store did not answer (or the read is
  // still in flight), which every row below renders as "not readable", never as a state.
  var storePurchases by remember { mutableStateOf<List<PopopxBillingResult.Purchased>?>(null) }
  LaunchedEffect(subscriptionSource) {
    if (!subscriptionSource) return@LaunchedEffect
    storePurchases = when (
      val result = try {
        PopopxBillingGateway.restorePurchases()
      } catch (e: Exception) {
        PopopxBillingRestoreResult.StoreUnavailable
      }
    ) {
      is PopopxBillingRestoreResult.Purchases -> result.purchases
      PopopxBillingRestoreResult.StoreUnavailable -> null
    }
  }
  val storeSubscription = storePurchases?.firstOrNull { it.sku.isSubscription }
  val autoRenew = storeSubscription?.autoRenewing

  val secondary = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)

  ModalView(close = close) {
    // One scroll region (see the paywall): the status card opens directly under the app bar, so
    // the capsule and the provenance rows are on the first screen instead of under a duplicated
    // 56 dp spacer.
    ColumnWithScrollBar(Modifier.fillMaxSize(), horizontalAlignment = Alignment.Start) {
      PopopxPageContent(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = PopopxSpace.m)
          .padding(top = PopopxSpace.xs, bottom = PopopxSpace.l),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
      ) {
        // Status card: the capsule itself, the state's name, and the sentence the capsule
        // compresses into a pill.
        PopopxGlassSurface(
          tier = PopopxGlassTier.Tinted,
          cornerRadius = PopopxRadiusCard,
          backdrop = null,
          backdropOrigin = Offset.Unspecified,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
            PopopxBadgeCapsule(onClick = null)
            Text(
              when (phase) {
                is PopopxBadgePhase.Trial -> stringResource(MR.strings.popopx_badge_detail_state_trial)
                is PopopxBadgePhase.Active -> stringResource(MR.strings.popopx_badge_detail_state_active)
                PopopxBadgePhase.Dormant -> stringResource(MR.strings.popopx_badge_detail_state_dormant)
              },
              style = PopopxTypeScale.headline,
              color = MaterialTheme.colors.onBackground
            )
            Text(
              when (phase) {
                is PopopxBadgePhase.Trial ->
                  stringResource(MR.strings.popopx_badge_detail_remaining_trial, popopxCapsuleClock(remaining))
                is PopopxBadgePhase.Active -> stringResource(
                  MR.strings.popopx_badge_detail_remaining_active,
                  popopxDetailDate(phase.expiresAtMs),
                  popopxCapsuleClock(remaining),
                )
                PopopxBadgePhase.Dormant ->
                  stringResource(MR.strings.popopx_badge_detail_dormant_subtitle)
              },
              style = PopopxTypeScale.subheadline,
              color = secondary
            )
          }
        }

        PopopxMembershipCard()

        if (record != null) {
          PopopxSection(title = stringResource(MR.strings.popopx_badge_detail_provenance_title)) {
            Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
              PopopxDetailRow(stringResource(MR.strings.popopx_badge_detail_source), popopxBadgeSourceName(record.source))
              PopopxDetailRow(stringResource(MR.strings.popopx_badge_detail_plan), popopxPlanValue(record))
              PopopxDetailRow(stringResource(MR.strings.popopx_badge_detail_issued), popopxDetailDate(record.issuedAtMs))
              PopopxDetailRow(stringResource(MR.strings.popopx_badge_detail_expires), popopxDetailDate(record.expiresAtMs))
              val digest = record.receiptDigest
              if (!digest.isNullOrBlank()) {
                PopopxDetailRow(stringResource(MR.strings.popopx_badge_detail_digest), digest, monospaced = true)
              }
            }
          }
        }

        if (subscriptionSource) {
          PopopxSection(
            title = stringResource(MR.strings.popopx_badge_detail_subscription_title),
            footnote = stringResource(MR.strings.popopx_paywall_renewal_statement),
          ) {
            Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
              PopopxDetailRow(
                stringResource(MR.strings.popopx_badge_detail_renewal_state),
                when (autoRenew) {
                  true -> stringResource(MR.strings.popopx_badge_detail_renewing)
                  false -> stringResource(MR.strings.popopx_badge_detail_cancelled)
                  null -> stringResource(MR.strings.popopx_badge_detail_unknown)
                },
              )
              if (autoRenew != null) {
                PopopxDetailRow(
                  stringResource(MR.strings.popopx_badge_detail_auto_renew),
                  stringResource(
                    if (autoRenew) MR.strings.popopx_badge_detail_on
                    else MR.strings.popopx_badge_detail_off
                  ),
                )
              }
              if (record != null) {
                PopopxDetailRow(stringResource(MR.strings.popopx_badge_detail_next), popopxDetailDate(record.expiresAtMs))
              }
              if (autoRenew == null) {
                Text(
                  stringResource(MR.strings.popopx_badge_detail_status_unavailable),
                  style = PopopxTypeScale.caption,
                  color = secondary
                )
              }
            }
          }
        }

        PopopxSection(
          title = stringResource(MR.strings.popopx_badge_detail_rotation_title),
          footnote = stringResource(MR.strings.popopx_badge_detail_rotation_footnote),
        ) {
          Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
            PopopxDetailRow(
              stringResource(MR.strings.popopx_badge_detail_rotation_count_label),
              (record?.rotationIndex ?: 0).toString(),
            )
            PopopxDetailRow(
              stringResource(MR.strings.popopx_badge_detail_rotation_interval_label),
              stringResource(MR.strings.popopx_badge_detail_interval_value, PopopxCommerceLimits.NODE_ROTATION_SECONDS),
            )
          }
        }

        PopopxSection(title = stringResource(MR.strings.popopx_badge_detail_boundary_title)) {
          Column(Modifier.padding(PopopxSpace.m), verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
            PopopxBullet(MR.images.ic_check_circle_filled, stringResource(MR.strings.popopx_badge_detail_boundary_local), tint = PopopxSuccessInk)
            PopopxBullet(MR.images.ic_check_circle_filled, stringResource(MR.strings.popopx_badge_detail_boundary_fallback), tint = PopopxSuccessInk)
            PopopxBullet(MR.images.ic_check_circle_filled, stringResource(MR.strings.popopx_badge_detail_boundary_no_probe), tint = PopopxSuccessInk)
          }
        }

        PopopxPrimaryButton(
          text = stringResource(MR.strings.popopx_badge_detail_renew),
          icon = MR.images.ic_refresh,
          onClick = onOpenPaywall,
        )
        val manageSku = if (subscriptionSource) popopxLiveSubscriptionSku() else null
        if (manageSku != null) {
          PopopxSecondaryButton(
            text = stringResource(MR.strings.popopx_badge_detail_manage),
            icon = MR.images.ic_id_card,
            onClick = { platform.androidManageBadgeSubscription(manageSku.productId) },
          )
        } else {
          PopopxGhostButton(text = stringResource(MR.strings.popopx_paywall_close), onClick = close)
        }
      }
    }
  }
}

/** One label/value line of the detail cards; values are end-aligned and wrap. */
@Composable
private fun PopopxDetailRow(label: String, value: String, monospaced: Boolean = false) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
    Text(
      label,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.weight(1f)
    )
    Text(
      value,
      style = if (monospaced) PopopxTypeScale.code else PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onBackground,
      textAlign = TextAlign.End,
      modifier = Modifier.weight(1.4f)
    )
  }
}

/** The same display names iOS prints; on Android the store tier reads Google Play, not App Store. */
@Composable
private fun popopxBadgeSourceName(source: PopopxBadgeSource): String = stringResource(
  when (source) {
    PopopxBadgeSource.PIONEER_TRIAL -> MR.strings.popopx_badge_source_pioneer
    PopopxBadgeSource.APPLE_SUBSCRIPTION -> MR.strings.popopx_badge_source_subscription
    PopopxBadgeSource.STORE_PASS -> MR.strings.popopx_badge_source_pass
    PopopxBadgeSource.CREDITS_EXCHANGE -> MR.strings.popopx_badge_source_credits
    PopopxBadgeSource.GIFTED_VOUCHER -> MR.strings.popopx_badge_source_voucher
  },
)

@Composable
private fun popopxPlanValue(record: PopopxBadgeRecord): String =
  when {
    record.source == PopopxBadgeSource.PIONEER_TRIAL ->
      stringResource(MR.strings.popopx_badge_detail_plan_trial, (PopopxCommerceLimits.TRIAL_SECONDS / DAY_SECONDS).toInt())
    record.period == PopopxNodeBadgePeriod.LIFETIME ->
      stringResource(MR.strings.popopx_badge_detail_plan_lifetime)
    else -> stringResource(MR.strings.popopx_badge_detail_plan_days, record.period.days)
  }

/**
 * The live subscription SKU this device's record maps to, or null when the record is not a store
 * subscription. Both platforms persist the store tier under the shared wire value
 * `appleSubscription`; Play is what that store is on this side of the port.
 */
private fun popopxLiveSubscriptionSku(): PopopxBillingSku? {
  val record = PopopxBadgeManager.shared.record() ?: return null
  if (record.source != PopopxBadgeSource.APPLE_SUBSCRIPTION) return null
  return if (record.period == PopopxNodeBadgePeriod.ANNUAL) PopopxBillingSku.SUBSCRIPTION_ANNUAL
  else PopopxBillingSku.SUBSCRIPTION_MONTHLY
}

/**
 * iOS's `percentSaved` (`PopopxBadgePaywallView.swift:358-370`): the discount the annual tier
 * carries against twelve months of the monthly tier, computed from the store's numeric micros
 * only. Missing whenever a real number cannot be had — different currencies, a non-positive
 * price, no saving, or a percent that rounds below 1 — rather than a guessed or false badge.
 */
private fun popopxSavedPercent(monthly: PopopxBillingProduct?, annual: PopopxBillingProduct?): Long? {
  val monthlyMicros = monthly?.priceAmountMicros ?: return null
  val annualMicros = annual?.priceAmountMicros ?: return null
  if (monthlyMicros <= 0 || annualMicros <= 0) return null
  val monthlyCurrency = monthly.currencyCode
  val annualCurrency = annual.currencyCode
  if (monthlyCurrency != null && annualCurrency != null && monthlyCurrency != annualCurrency) return null
  val full = monthlyMicros * 12
  val saved = full - annualMicros
  if (saved <= 0) return null
  val percent = (saved.toDouble() * 100.0 / full.toDouble()).roundToInt()
  return if (percent >= 1) percent.toLong() else null
}

/** iOS's `PopopxCommerceFormat.date` (abbreviated date, no time), in the device's locale. */
private fun popopxDetailDate(atMs: Long): String =
  SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(atMs))

/**
 * The membership phase with Compose observability: recomposes on any badge/subscription write (the
 * manager's revision cell) and re-derives every 30 seconds so the trial's end flips the home badge
 * and the composer lock without waiting for a process restart.
 */
@Composable
fun rememberPopopxMembershipPhase(): PopopxMembershipPhase {
  var now by remember { mutableStateOf(commerceNowMs()) }
  PopopxBadgeManager.shared.observablePhase(now)
  LaunchedEffect(Unit) {
    while (true) {
      delay(30_000)
      now = commerceNowMs()
    }
  }
  return PopopxMembershipGate.shared.phase(now)
}

/**
 * `PopopxMembershipExpiredBanner`: the high-contrast warning card the session list carries while
 * the membership is over — danger icon, title, the one-sentence rule, and the subscribe CTA. The
 * words follow [phase]: a never-paying install reads "trial expired", an install that once held a
 * paid or redeemed entitlement reads "subscription expired" (2026-12-08 split). Tapping anywhere
 * opens the paywall with the "ended" notice.
 */
@Composable
fun PopopxMembershipExpiredBanner(
  phase: PopopxMembershipPhase,
  onActivate: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val danger = PopopxDangerFill
  val subscription = phase == PopopxMembershipPhase.SUBSCRIPTION_EXPIRED
  PopopxPressable(onClick = onActivate, modifier = modifier) {
    PopopxCard(
      color = danger.copy(alpha = 0.10f),
      border = BorderStroke(PopopxSize.hairline, danger.copy(alpha = 0.45f)),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
      ) {
        Icon(
          painterResource(MR.images.ic_warning_filled),
          contentDescription = null,
          modifier = Modifier.size(PopopxSize.iconL),
          tint = danger
        )
        Column(
          Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
        ) {
          Text(
            stringResource(
              if (subscription) MR.strings.popopx_subscription_expired_badge
              else MR.strings.popopx_trial_expired_badge
            ),
            style = PopopxTypeScale.headline,
            color = danger
          )
          Text(
            stringResource(
              if (subscription) MR.strings.popopx_subscription_expired_banner_body
              else MR.strings.popopx_trial_expired_banner_body
            ),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
          )
        }
        Text(
          stringResource(MR.strings.commerce_channel_subscribe),
          style = PopopxTypeScale.headline,
          color = PopopxOnBrand,
          maxLines = 1,
          modifier = Modifier
            .clip(RoundedCornerShape(PopopxRadiusChip))
            .background(PopopxBrand)
            .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xxs)
        )
      }
    }
  }
}

/**
 * `PopopxMembershipExpiredComposeLock`: what the composer becomes once the membership is over — the
 * input field, attachment, voice and send keys are gone, replaced by the notice and the subscribe
 * CTA. History above the composer stays readable and scrollable; only sending is closed. As with the
 * banner, the words are the phase's (trial vs subscription).
 */
@Composable
fun PopopxMembershipExpiredComposeLock(
  phase: PopopxMembershipPhase,
  onActivate: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val danger = PopopxDangerFill
  val subscription = phase == PopopxMembershipPhase.SUBSCRIPTION_EXPIRED
  Column(
    modifier
      .fillMaxWidth()
      .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      Icon(
        painterResource(MR.images.ic_lock),
        contentDescription = null,
        modifier = Modifier.size(PopopxSize.iconM),
        tint = danger
      )
      Text(
        stringResource(
          if (subscription) MR.strings.popopx_subscription_expired_compose_title
          else MR.strings.popopx_trial_expired_compose_title
        ),
        style = PopopxTypeScale.subheadline,
        color = danger,
        textAlign = TextAlign.Center
      )
    }
    Text(
      stringResource(
        if (subscription) MR.strings.popopx_subscription_expired_compose_body
        else MR.strings.popopx_trial_expired_compose_body
      ),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      textAlign = TextAlign.Center
    )
    Text(
      stringResource(MR.strings.commerce_channel_subscribe),
      style = PopopxTypeScale.headline,
      color = PopopxOnBrand,
      maxLines = 1,
      modifier = Modifier
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxBrand)
        .clickable(onClick = onActivate)
        .padding(horizontal = PopopxSpace.l, vertical = PopopxSpace.xs)
    )
  }
}
