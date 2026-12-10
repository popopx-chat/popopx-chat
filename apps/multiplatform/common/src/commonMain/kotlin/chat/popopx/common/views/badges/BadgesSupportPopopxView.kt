package chat.popopx.common.views.badges

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import chat.popopx.common.BuildConfigCommon
import chat.popopx.common.platform.*
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.newchat.darkStops
import chat.popopx.common.views.newchat.gradientPoints
import chat.popopx.common.views.newchat.lightStops
import chat.popopx.common.views.newchat.planAndConnect
import chat.popopx.common.views.onboarding.HowItWorks
import chat.popopx.common.views.onboarding.OnboardingActionButton
import chat.popopx.common.views.onboarding.TextButtonBelowOnboardingButton
import chat.popopx.res.*

@Composable
fun BadgesSupportPopopxView(modalManager: ModalManager, unwindToDepth: Int) {
  ColumnWithScrollBar(
    Modifier.background(MaterialTheme.colors.background).padding(horizontal = 25.dp).padding(top = 8.dp, bottom = 20.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    maxIntrinsicSize = true,
  ) {
    Text(
      stringResource(MR.strings.badges_support_popopx_title),
      style = MaterialTheme.typography.h1,
      fontWeight = FontWeight.Bold,
      color = MaterialTheme.colors.primary,
      textAlign = TextAlign.Center,
      modifier = Modifier.fillMaxWidth()
    )

    Text(
      stringResource(MR.strings.badges_support_popopx_body),
      style = MaterialTheme.typography.body1,
      textAlign = TextAlign.Center,
      modifier = Modifier.fillMaxWidth()
    )

    HowItWorksButton(modalManager)

    Spacer(Modifier.weight(1f))

    PhoneSupporterHero(Modifier.fillMaxWidth(0.55f))

    Spacer(Modifier.weight(1f))

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      if (appPlatform.isDesktop) {
        // Desktop sells nothing and redeems nothing: no choose-level shop, no browser checkout,
        // no code redemption, no store restore. Purchase, renewal and redemption live on the
        // phone apps; the hint is the whole footer on desktop.
        Text(
          stringResource(MR.strings.ent_plan_mobile_only_hint),
          style = MaterialTheme.typography.body2,
          color = MaterialTheme.colors.secondary,
          textAlign = TextAlign.Center
        )
      } else if (badgeStoreAvailable) {
        ChooseLevelButton(modalManager, unwindToDepth)
        if (badgeBrowserAllowed()) {
          BuyInBrowserTextButton()
        } else {
          RedeemCodeButton(modalManager, unwindToDepth)
        }
        RestorePurchasesRows()
      } else {
        BuyInBrowserButton(modalManager, unwindToDepth)
        RedeemCodeButton(modalManager, unwindToDepth)
      }
      LegalLinksRow()
    }
  }
}

/** The dual legal links every store review asks of a purchase screen; plain text, opens in the browser. */
@Composable
private fun LegalLinksRow() {
  val uriHandler = LocalUriHandler.current
  Row(
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    verticalAlignment = Alignment.CenterVertically
  ) {
    TextButton({ uriHandler.openUriCatching("https://popopx.chat/privacy") }) {
      Text(stringResource(MR.strings.legal_privacy_policy), style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
    }
    TextButton({ uriHandler.openUriCatching("https://popopx.chat/terms") }) {
      Text(stringResource(MR.strings.legal_terms_of_use), style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
    }
  }
}

@Composable
fun RestorePurchasesRows(enabled: Boolean = true) {
  RestorePurchasesButton(enabled)
  Text(
    stringResource(MR.strings.badges_restore_purchases_footnote),
    Modifier.padding(top = DEFAULT_PADDING_HALF),
    style = MaterialTheme.typography.body2,
    color = MaterialTheme.colors.secondary,
    textAlign = TextAlign.Center
  )
}

@Composable
private fun ChooseLevelButton(modalManager: ModalManager, unwindToDepth: Int) {
  OnboardingActionButton(
    modifier = if (appPlatform.isAndroid) Modifier.padding(horizontal = DEFAULT_ONBOARDING_HORIZONTAL_PADDING).fillMaxWidth() else Modifier.widthIn(min = 300.dp),
    labelId = MR.strings.badges_choose_your_badge_title,
    onboarding = null,
    enabled = BadgeStore.canBuy(chatModel.currentUser.value?.userId),
    onclick = {
      modalManager.showModal { BadgesChooseBadgeView(modalManager, unwindToDepth) }
    }
  )
}

@Composable
private fun WhyBuiltButton(modalManager: ModalManager) {
  val primary = MaterialTheme.colors.primary
  TextButton({
    modalManager.showModal { HowItWorks(user = chatModel.currentUser.value, onboardingStage = null, titleColor = primary) }
  }) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Icon(painterResource(MR.images.ic_info), null, tint = MaterialTheme.colors.primary)
      Text(stringResource(MR.strings.badges_why_popopx_is_built), color = MaterialTheme.colors.primary, fontWeight = FontWeight.Medium)
    }
  }
}

@Composable
private fun HowItWorksButton(modalManager: ModalManager) {
  TextButton({
    modalManager.showModal { BadgesHowItWorksView() }
  }) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Icon(painterResource(MR.images.ic_info), null, tint = MaterialTheme.colors.primary)
      Text(stringResource(MR.strings.badges_how_it_works_button), color = MaterialTheme.colors.primary, fontWeight = FontWeight.Medium)
    }
  }
}

@Composable
fun RedeemCodeButton(modalManager: ModalManager, unwindToDepth: Int) {
  TextButtonBelowOnboardingButton(
    text = stringResource(MR.strings.badges_redeem_code_button),
    onClick = { modalManager.showModal { BadgesRedeemCodeView(modalManager, unwindToDepth) } }
  )
}

@Composable
private fun BuyInBrowserTextButton() {
  val uriHandler = LocalUriHandler.current
  TextButtonBelowOnboardingButton(
    text = stringResource(MR.strings.badges_buy_in_browser),
    onClick = { uriHandler.openUriCatching(badgePageUrl(appLinkSchemeRegistered())) }
  )
}

@Composable
private fun BuyInBrowserButton(modalManager: ModalManager, unwindToDepth: Int) {
  val uriHandler = LocalUriHandler.current
  val foss = androidFossPaymentLane()
  OnboardingActionButton(
    modifier = if (appPlatform.isAndroid) Modifier.padding(horizontal = DEFAULT_ONBOARDING_HORIZONTAL_PADDING).fillMaxWidth() else Modifier.widthIn(min = 300.dp),
    labelId = if (foss && fossPaymentIsCheckout()) MR.strings.badges_pay_with_tokens else MR.strings.badges_buy_in_browser,
    onboarding = null,
    onclick = {
      val linkReturns = appLinkSchemeRegistered()
      if (foss && fossPaymentIsOpaqueBotLink()) {
        // A contact address, not a page. The sealed share goes to the funnel that pasted, scanned and
        // tapped links already meet, which opens it and plans the connection; nothing is handed to an
        // intent resolver, so no browser and no assetlinks verification stands between the tap and the bot.
        withBGApi {
          planAndConnect(
            chatModel.remoteHostId(),
            ANDROID_FOSS_PAYMENT_URL,
            close = { ModalManager.closeAllModalsEverywhere() },
          )
        }
      } else {
        uriHandler.openUriCatching(badgePaymentUrl(linkReturns, foss))
      }
      // with no scheme to bring the code back, the code is pasted into this screen, opened beside the browser
      if (!linkReturns && !modalManager.hasModalOpen(ModalViewId.BADGE_REDEEM_CODE)) {
        modalManager.showModal(id = ModalViewId.BADGE_REDEEM_CODE) { BadgesRedeemCodeView(modalManager, unwindToDepth) }
      }
    }
  )
}

@Composable
fun PhoneSupporterHero(modifier: Modifier = Modifier) {
  val isDark = isInDarkTheme()
  if (BuildConfigCommon.POPOPX_ASSETS) {
    Image(
      painterResource(if (isDark) MR.images.phone_supporter_light else MR.images.phone_supporter),
      contentDescription = null,
      contentScale = ContentScale.Fit,
      modifier = modifier.fillMaxWidth()
    )
  } else {
    var size by remember { mutableStateOf(IntSize.Zero) }
    val stops = if (isDark) darkStops else lightStops
    val scale = if (isDark) 1.5f else 1.2f
    val brush = remember(size, isDark) {
      if (size.width > 0 && size.height > 0) {
        val aspect = size.height.toFloat() / size.width.toFloat()
        val gp = gradientPoints(aspect, scale)
        Brush.linearGradient(
          colorStops = stops,
          start = Offset(gp.startX * size.width, gp.startY * size.height),
          end = Offset(gp.endX * size.width, gp.endY * size.height)
        )
      } else {
        Brush.linearGradient(colorStops = stops)
      }
    }
    Box(
      modifier
        .fillMaxWidth()
        .aspectRatio(1f)
        .clip(RoundedCornerShape(24.dp))
        .background(brush)
        .onSizeChanged { size = it },
      contentAlignment = Alignment.Center
    ) {
      Image(
        painterResource(MR.images.badge_supporter),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier.size(96.dp)
      )
    }
  }
}
