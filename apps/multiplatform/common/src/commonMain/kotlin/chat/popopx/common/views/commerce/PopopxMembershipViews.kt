package chat.popopx.common.views.commerce

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.commerce.PopopxBadgeCapsuleState
import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxBillingChannel
import chat.popopx.common.commerce.PopopxBillingGateway
import chat.popopx.common.commerce.PopopxBillingKind
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxRedeemCode
import chat.popopx.common.commerce.PopopxStoreEntitlements
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.settings
import chat.popopx.common.platform.showToast
import chat.popopx.common.signal.PopopxRedemptionOutcome
import chat.popopx.common.signal.PopopxSilentSignalingRouter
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
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnMesh
import chat.popopx.common.ui.theme.PopopxOnSuccess
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.popopxReducedMotion
import chat.popopx.common.views.helpers.AppBarHeight
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.helpers.fontSizeSqrtMultiplier
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.openUriCatching
import chat.popopx.common.views.onboarding.PopopxOnboardingTextField
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The Android reading of four iOS surfaces (`apps/ios/Shared/Features/BadgeCredits/`):
// `PopopxBadgeCapsuleView.swift` (top-bar capsule), `PopopxBadgePaywallView.swift` (paywall),
// `PopopxTrialWelcomeModal.swift` (pioneer trial claim) and `PopopxVoucherRedeemSheet.swift`
// (redemption entry). The commerce core (`PopopxBadgeManager`, `PopopxMembershipGate`,
// `PopopxBillingGateway`, `PopopxStoreEntitlements`) already carries the wire contract; this file is
// presentation only and adds no second entitlement rule.
//
// Measured deviations from the iOS information architecture, all deliberate:
//  * One page with all seven SKUs (2 subscriptions + 2 gifts + 3 credit packs), as the Phase 1b
//    brief requires; iOS splits badges and compute credits onto two pages.
//  * The gift rows render title/note/price from `sku-map.json` but the buy action is disabled: the
//    giver-side voucher mint/share UI is not ported in this build, and selling a SKU whose goods
//    cannot be handed over would strand the purchase. The receiver-side redemption is fully wired.
//  * No "save %" badge on the annual card: both stores hand the bridge a formatted price string,
//    not a numeric one, so a percentage cannot be computed honestly.
//  * No manage-subscription deep link (Play owns that surface) and no credits balance block on
//    this page.
//  * No badge *detail* panel exists on Android yet, so the active capsule opens the paywall and
//    the trial panel's "already claimed" branch closes instead of navigating to details.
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
) {
  var now by remember { mutableStateOf(commerceNowMs()) }
  LaunchedEffect(phaseOverride) {
    if (phaseOverride != null) return@LaunchedEffect
    while (true) {
      delay(30_000)
      now = commerceNowMs()
    }
  }
  val phase = phaseOverride ?: remember(now) { PopopxBadgeManager.shared.phase(now) }
  val state = phase.capsuleState
  val lit = phase.isLit
  val reduced = popopxReducedMotion()

  // Symbol-level decorations only (`:193-221`): breathing for the trial, rotation for the lit
  // route. Both sit inside the disc; the capsule container itself never moves.
  val breath = if (state == PopopxBadgeCapsuleState.TRIAL_PULSING && !reduced) {
    val transition = rememberInfiniteTransition(label = "popopx-capsule-breath")
    transition.animateFloat(
      initialValue = 1f,
      targetValue = 0.45f,
      animationSpec = infiniteRepeatable(tween(1200, easing = FastOutSlowInEasing), RepeatMode.Reverse),
      label = "popopx-capsule-breath-alpha"
    ).value
  } else 1f
  val spin = if (state == PopopxBadgeCapsuleState.ACTIVE_LIT && !reduced) {
    val transition = rememberInfiniteTransition(label = "popopx-capsule-spin")
    transition.animateFloat(
      initialValue = 0f,
      targetValue = 360f,
      animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
      label = "popopx-capsule-spin-angle"
    ).value
  } else 0f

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
  val symbol: ImageResource = when (state) {
    PopopxBadgeCapsuleState.TRIAL_PULSING -> MR.images.ic_star
    PopopxBadgeCapsuleState.ACTIVE_LIT -> MR.images.ic_refresh
    PopopxBadgeCapsuleState.DORMANT -> MR.images.ic_circle
  }
  val remaining = phase.remainingSeconds(now)
  val a11y = when (val current = phase) {
    is PopopxBadgePhase.Trial -> stringResource(MR.strings.popopx_capsule_a11y_trial, popopxCapsuleClock(current.remainingSeconds(now)))
    is PopopxBadgePhase.Active -> stringResource(MR.strings.popopx_capsule_a11y_active, popopxCapsuleClock(current.remainingSeconds(now)))
    PopopxBadgePhase.Dormant -> stringResource(MR.strings.popopx_capsule_a11y_dormant)
  }
  val daysLabel = if (lit) stringResource(MR.strings.popopx_capsule_clock_days, popopxCapsuleDays(remaining)) else null

  PopopxGlassSurface(
    tier = PopopxGlassTier.Status,
    cornerRadius = PopopxSize.pill / 2,
    backdrop = null,
    backdropOrigin = Offset.Unspecified,
    modifier = modifier.height(PopopxSize.pill),
  ) {
    Row(
      Modifier
        .fillMaxHeight()
        .then(
          if (onClick != null) Modifier
            .clip(RoundedCornerShape(PopopxSize.pill / 2))
            .clickable(onClick = onClick)
          else Modifier
        )
        .semantics(mergeDescendants = true) {
          contentDescription = a11y
          role = Role.Button
        }
        .padding(horizontal = if (lit) PopopxSpace.xs else 6.dp),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        Modifier
          .size(20.dp)
          .background(chipFill, CircleShape),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          painterResource(symbol),
          null,
          Modifier
            .size(PopopxSize.iconXs)
            .graphicsLayer {
              alpha = breath
              rotationZ = spin
            },
          tint = chipInk,
        )
      }
      if (daysLabel != null) {
        Text(daysLabel, style = PopopxTypeScale.metricSmall, color = labelColor, maxLines = 1)
      }
    }
  }
}

// MARK: - Panel entries

/** Dormant/lit both land on the paywall; the trial state lands on its claim panel (`:297-306`). */
fun showPopopxBadgePanel() {
  when (PopopxBadgeManager.shared.phase()) {
    is PopopxBadgePhase.Trial -> showPopopxTrialWelcome()
    else -> showPopopxBadgePaywall(notice = false)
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

// MARK: - Paywall

@Composable
fun PopopxBadgePaywallSheet(notice: Boolean = false, close: () -> Unit) {
  val scope = rememberCoroutineScope()
  val channel = PopopxBillingGateway.channel
  val storeReady = PopopxBillingGateway.isStoreReady()
  var catalog by remember { mutableStateOf(mapOf<PopopxBillingSku, String>()) }
  var busySku by remember { mutableStateOf<PopopxBillingSku?>(null) }
  var restoring by remember { mutableStateOf(false) }

  LaunchedEffect(storeReady) {
    if (storeReady) {
      catalog = try {
        PopopxBillingGateway.loadCatalog().associate { it.sku to it.priceText }
      } catch (e: Exception) {
        emptyMap()
      }
    }
  }

  val buy: (PopopxBillingSku) -> Unit = { sku ->
    if (busySku == null && !restoring) {
      scope.launch {
        busySku = sku
        val result = try {
          PopopxBillingGateway.purchase(sku)
        } catch (e: Exception) {
          PopopxBillingResult.Failed(e.message)
        }
        when (result) {
          is PopopxBillingResult.Purchased -> {
            // iOS order (`BadgeManager:238-253` + caller): activate first, finish the store
            // transaction second — a failed activation leaves the purchase recoverable.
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
          PopopxBillingResult.StoreUnavailable -> showToast(generalGetString(MR.strings.popopx_paywall_store_unavailable))
          is PopopxBillingResult.Failed ->
            showToast(generalGetString(MR.strings.popopx_paywall_failed).format(result.reason ?: ""))
        }
        busySku = null
      }
    }
  }

  val restore: () -> Unit = {
    if (!restoring && busySku == null) {
      scope.launch {
        restoring = true
        val message = when (PopopxStoreEntitlements.shared.restore()) {
          is PopopxStoreEntitlements.RestoreOutcome.Restored -> generalGetString(MR.strings.popopx_paywall_restored)
          PopopxStoreEntitlements.RestoreOutcome.NothingToRestore -> generalGetString(MR.strings.popopx_paywall_nothing_to_restore)
          // A restore sweep failure and an unavailable store both mean "the store did not answer" —
          // the only honest sentence this page owns for it.
          PopopxStoreEntitlements.RestoreOutcome.StoreUnavailable,
          PopopxStoreEntitlements.RestoreOutcome.Failed -> generalGetString(MR.strings.popopx_paywall_store_unavailable)
        }
        showToast(message)
        restoring = false
      }
    }
  }

  ModalView(close = close) {
    Column(Modifier.fillMaxSize().padding(top = AppBarHeight * fontSizeSqrtMultiplier)) {
      ColumnWithScrollBar(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
        Column(
          Modifier
            .fillMaxWidth()
            .padding(horizontal = PopopxSpace.m)
            .padding(top = PopopxSpace.m, bottom = PopopxSpace.l),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
            Text(stringResource(MR.strings.popopx_paywall_title), style = PopopxTypeScale.title2, color = MaterialTheme.colors.onBackground)
            Text(
              stringResource(MR.strings.popopx_paywall_subtitle),
              style = PopopxTypeScale.callout,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
          }

          // The membership card (glass Card stratum): what a lit badge is worth and which
          // boundary the three trial days draw (`PopopxBadgePaywallView.swift` membershipCard).
          PopopxGlassSurface(
            tier = PopopxGlassTier.Card,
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

          PopopxSection(
            title = stringResource(MR.strings.popopx_paywall_subs_group),
            footnote = if (channel == PopopxBillingChannel.GOOGLE_PLAY) stringResource(MR.strings.popopx_paywall_renewal_statement) else null,
          ) {
            PopopxSkuRow(
              title = stringResource(MR.strings.popopx_paywall_sub_monthly),
              note = null,
              priceText = catalog[PopopxBillingSku.SUBSCRIPTION_MONTHLY] ?: PopopxBillingSku.SUBSCRIPTION_MONTHLY.fallbackPriceText,
              priceSuffix = stringResource(MR.strings.popopx_paywall_price_month),
              actionText = stringResource(MR.strings.popopx_paywall_buy),
              enabled = channel == PopopxBillingChannel.GOOGLE_PLAY,
              loading = busySku == PopopxBillingSku.SUBSCRIPTION_MONTHLY,
            ) { buy(PopopxBillingSku.SUBSCRIPTION_MONTHLY) }
            PopopxDivider()
            PopopxSkuRow(
              title = stringResource(MR.strings.popopx_paywall_sub_annual),
              note = stringResource(MR.strings.popopx_paywall_sub_annual_note),
              priceText = catalog[PopopxBillingSku.SUBSCRIPTION_ANNUAL] ?: PopopxBillingSku.SUBSCRIPTION_ANNUAL.fallbackPriceText,
              priceSuffix = stringResource(MR.strings.popopx_paywall_price_year),
              actionText = stringResource(MR.strings.popopx_paywall_buy),
              enabled = channel == PopopxBillingChannel.GOOGLE_PLAY,
              loading = busySku == PopopxBillingSku.SUBSCRIPTION_ANNUAL,
            ) { buy(PopopxBillingSku.SUBSCRIPTION_ANNUAL) }
          }

          // Gift badges: rows and prices align with sku-map.json, but the giver-side voucher
          // mint/share UI is not in this build, so the purchase action stays disabled and the
          // footnote says so (an entry whose capability is not wired is never left tappable).
          PopopxSection(
            title = stringResource(MR.strings.popopx_paywall_gifts_group),
            footnote = stringResource(MR.strings.popopx_paywall_gift_unavailable),
          ) {
            PopopxSkuRow(
              title = stringResource(MR.strings.popopx_paywall_gift_monthly),
              note = stringResource(MR.strings.popopx_paywall_gift_monthly_note),
              priceText = catalog[PopopxBillingSku.GIFT_MONTHLY] ?: PopopxBillingSku.GIFT_MONTHLY.fallbackPriceText,
              priceSuffix = null,
              actionText = stringResource(MR.strings.popopx_paywall_buy),
              enabled = false,
              loading = false,
            ) { }
            PopopxDivider()
            PopopxSkuRow(
              title = stringResource(MR.strings.popopx_paywall_gift_annual),
              note = stringResource(MR.strings.popopx_paywall_gift_annual_note),
              priceText = catalog[PopopxBillingSku.GIFT_ANNUAL] ?: PopopxBillingSku.GIFT_ANNUAL.fallbackPriceText,
              priceSuffix = null,
              actionText = stringResource(MR.strings.popopx_paywall_buy),
              enabled = false,
              loading = false,
            ) { }
          }

          PopopxSection(
            title = stringResource(MR.strings.popopx_paywall_credits_group),
            footnote = stringResource(MR.strings.popopx_paywall_no_bonus),
          ) {
            PopopxBillingSku.entries.filter { it.kind == PopopxBillingKind.CREDITS }
              .forEachIndexed { index, sku ->
                if (index > 0) PopopxDivider()
                PopopxSkuRow(
                  title = stringResource(MR.strings.popopx_paywall_credits_amount, sku.creditAmount ?: 0),
                  note = null,
                  priceText = catalog[sku] ?: sku.fallbackPriceText,
                  priceSuffix = null,
                  actionText = stringResource(MR.strings.popopx_paywall_buy),
                  enabled = channel == PopopxBillingChannel.GOOGLE_PLAY,
                  loading = busySku == sku,
                ) { buy(sku) }
              }
          }

          if (channel == PopopxBillingChannel.VOUCHER) {
            Text(
              stringResource(MR.strings.popopx_paywall_voucher_only),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
          }

          PopopxSecondaryButton(
            text = stringResource(MR.strings.popopx_paywall_redeem),
            icon = MR.images.ic_redeem,
            onClick = {
              ModalManager.fullscreen.showCustomModal { closeRedeem ->
                PopopxVoucherRedeemSheet(close = closeRedeem)
              }
            }
          )
          if (channel == PopopxBillingChannel.GOOGLE_PLAY) {
            PopopxSecondaryButton(
              text = stringResource(MR.strings.popopx_paywall_restore),
              icon = MR.images.ic_history,
              loading = restoring,
              onClick = restore,
            )
          }

          val uriHandler = LocalUriHandler.current
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            TextButton({ uriHandler.openUriCatching("https://popopx.chat/privacy") }) {
              Text(stringResource(MR.strings.onboarding_v2_privacy_policy), style = PopopxTypeScale.subheadline, color = PopopxBrand)
            }
            TextButton({ uriHandler.openUriCatching("https://popopx.chat/terms") }) {
              Text(stringResource(MR.strings.onboarding_v2_terms_of_use), style = PopopxTypeScale.subheadline, color = PopopxBrand)
            }
          }

          PopopxGhostButton(text = stringResource(MR.strings.popopx_paywall_close), onClick = close)
        }
      }
    }
  }
}

@Composable
private fun PopopxSkuRow(
  title: String,
  note: String?,
  priceText: String,
  priceSuffix: String?,
  actionText: String,
  enabled: Boolean,
  loading: Boolean,
  onBuy: () -> Unit,
) {
  val secondary = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
  Row(
    Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      if (note != null) Text(note, style = PopopxTypeScale.caption, color = secondary)
    }
    Column(horizontalAlignment = Alignment.End) {
      Text(priceText, style = PopopxTypeScale.metric, color = MaterialTheme.colors.onBackground)
      if (priceSuffix != null) Text(priceSuffix, style = PopopxTypeScale.caption, color = secondary)
    }
    Spacer(Modifier.width(PopopxSpace.s))
    PopopxPressable(onClick = onBuy, enabled = enabled && !loading, haptic = true) {
      Row(
        Modifier
          .background(
            if (enabled) PopopxBrand else PopopxBrand.copy(alpha = PopopxAlpha.disabled),
            RoundedCornerShape(PopopxRadiusChip)
          )
          .heightIn(min = 28.dp)
          .padding(horizontal = PopopxSpace.s, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (loading) {
          CircularProgressIndicator(Modifier.size(12.dp), color = PopopxOnBrand, strokeWidth = 1.5.dp)
        } else {
          Text(
            actionText,
            style = PopopxTypeScale.caption.copy(fontWeight = FontWeight.SemiBold),
            color = PopopxOnBrand,
            maxLines = 1
          )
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
private fun PopopxBullet(icon: ImageResource, text: String) {
  Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
    verticalAlignment = Alignment.Top,
  ) {
    Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconM), tint = PopopxMeshInk)
    Text(text, style = PopopxTypeScale.callout, color = MaterialTheme.colors.onBackground, modifier = Modifier.weight(1f))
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
    Column(Modifier.fillMaxSize().padding(top = AppBarHeight * fontSizeSqrtMultiplier)) {
      ColumnWithScrollBar(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
        Column(
          Modifier
            .fillMaxWidth()
            .padding(horizontal = PopopxSpace.m)
            .padding(top = PopopxSpace.m, bottom = PopopxSpace.l),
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
            pioneer -> PopopxSecondaryButton(text = stringResource(MR.strings.popopx_trial_close), onClick = close)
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
      val normalized = PopopxRedeemCode.normalized(value.value)
      val prefix = PopopxRedeemCode.prefixOf(normalized)
      scope.launch {
        submitting = true
        terminal = null
        val result = when (prefix) {
          PopopxRedeemCode.PREFIX -> {
            val envelope = PopopxRedeemCode.decode(normalized)
            when {
              envelope == null -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_invalid), true)
              PopopxP2PVoucherVault.shared.grant(envelope.voucherId) != null ->
                PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_already), true)
              else -> popopxRedemptionTerminal {
                PopopxSilentSignalingRouter.shared.startExternalRedeem(envelope.voucherId, envelope.inviteLink)
              }
            }
          }
          PopopxRedeemCode.CREDIT_PREFIX -> {
            val envelope = PopopxRedeemCode.decodeCredit(normalized)
            when {
              envelope == null -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_invalid), true)
              PopopxP2PVoucherVault.shared.creditGrant(envelope.voucherId) != null ->
                PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_already), true)
              else -> popopxRedemptionTerminal {
                PopopxSilentSignalingRouter.shared.startExternalCreditRedeem(envelope.voucherId, envelope.inviteLink)
              }
            }
          }
          else -> PopopxRedeemTerminal(generalGetString(MR.strings.popopx_redeem_invalid), true)
        }
        terminal = result
        showToast(result.message)
        submitting = false
      }
    }
  }

  ModalView(close = close) {
    Column(Modifier.fillMaxSize().padding(top = AppBarHeight * fontSizeSqrtMultiplier)) {
      ColumnWithScrollBar(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
        Column(
          Modifier
            .fillMaxWidth()
            .padding(horizontal = PopopxSpace.m)
            .padding(top = PopopxSpace.m, bottom = PopopxSpace.l),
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
}
