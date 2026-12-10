package chat.popopx.common.views.chatlist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.commerce.popopxMembershipCopy
import chat.popopx.common.commerce.rememberPopopxMembershipPhase
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.commerce.PopopxEntitlementView
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalViewId
import chat.popopx.common.views.helpers.fontSizeSqrtMultiplier
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

/** Height the chat list must reserve under the header while the membership-expiry strip is shown. */
internal val PopopxMembershipBannerHeight = 52.dp

/**
 * The macOS membership-expiry strip: one line under the Messages nav head with the one-click route
 * to the entitlement page (Android draws the same fact as a capsule + banner on its home screen).
 * Trial and subscription expiries share the strip but not the sentence — [popopxMembershipCopy]
 * picks the flavour. The banner itself performs no blocking — the gate lives in the composer and
 * the send/create APIs.
 */
@Composable
internal fun PopopxMembershipBanner() {
  val phase = rememberPopopxMembershipPhase()
  if (!phase.isExpired) return
  val copy = popopxMembershipCopy(phase)
  Row(
    Modifier
      .fillMaxWidth()
      .height(PopopxMembershipBannerHeight * fontSizeSqrtMultiplier)
      .background(MaterialTheme.colors.error.copy(alpha = 0.10f))
      .padding(horizontal = PopopxSpace.m),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Icon(
      painterResource(MR.images.ic_warning_filled),
      contentDescription = null,
      Modifier.size(16.dp),
      tint = MaterialTheme.colors.error
    )
    Column(Modifier.weight(1f)) {
      Text(
        stringResource(copy.bannerTitle),
        style = PopopxTypeScale.subheadline,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.error,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
      Text(
        stringResource(copy.bannerDesc),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
    TextButton(onClick = {
      ModalManager.start.showCustomModal(id = ModalViewId.ENTITLEMENT) { close -> PopopxEntitlementView(close) }
    }, contentPadding = PaddingValues(horizontal = PopopxSpace.xs)) {
      Text(
        // desktop cannot renew here: the strip leads to the read-only page, so it must not offer "Renew"
        stringResource(MR.strings.ent_title),
        style = PopopxTypeScale.subheadline,
        fontWeight = FontWeight.SemiBold,
        color = PopopxBrand
      )
    }
  }
}
