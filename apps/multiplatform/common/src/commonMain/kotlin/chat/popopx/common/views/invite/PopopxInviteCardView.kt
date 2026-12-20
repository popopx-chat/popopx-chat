package chat.popopx.common.views.invite

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import chat.popopx.common.invite.PopopxInviteCard
import chat.popopx.common.ui.glass.PopopxGlassCard
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxPressScale
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSnappySpring
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

/**
 * Invitation business card shown in place of a message that is one Popopx invitation link. The whole
 * card is the hit target: a tap hands [PopopxInviteCard.link] to [onConnect], which opens the normal
 * connect confirmation flow instead of asking the user to copy and paste the URL.
 */
@Composable
fun PopopxInviteCardView(
  card: PopopxInviteCard,
  modifier: Modifier = Modifier,
  onConnect: (String) -> Unit,
) {
  val connectLabel = stringResource(MR.strings.popopx_invite_card_connect)
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()
  val scale by animateFloatAsState(
    targetValue = if (pressed) PopopxPressScale else 1f,
    animationSpec = PopopxSnappySpring,
    label = "invite-card-press"
  )
  val shape = RoundedCornerShape(PopopxRadiusCard)
  PopopxGlassCard(
    modifier
      .fillMaxWidth()
      .clip(shape)
      .border(PopopxSize.stroke, PopopxBrand.copy(alpha = 0.35f), shape)
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
      }
      .clickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        role = Role.Button,
        onClickLabel = connectLabel,
      ) { onConnect(card.link) }
  ) {
    Column(
      Modifier.fillMaxWidth().padding(PopopxSpace.m),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Box(
          Modifier
            .size(PopopxSize.iconBadge)
            .clip(RoundedCornerShape(PopopxRadiusChip))
            .background(PopopxBrand.copy(alpha = PopopxAlpha.wash)),
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painterResource(MR.images.ic_secure_shield_lock),
            contentDescription = null,
            modifier = Modifier.size(PopopxSize.iconL),
            tint = PopopxBrand
          )
        }
        Column(
          Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
        ) {
          Text(
            stringResource(MR.strings.popopx_invite_card_title),
            style = PopopxTypeScale.headline,
            color = MaterialTheme.colors.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
          )
          Text(
            String.format(generalGetString(MR.strings.popopx_invite_card_summary_format), card.summary),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
      Row(
        Modifier
          .fillMaxWidth()
          .heightIn(min = PopopxSize.hitTarget)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(PopopxBrand)
          .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(
          painterResource(MR.images.ic_add_link),
          contentDescription = null,
          modifier = Modifier.size(PopopxSize.iconM),
          tint = PopopxOnBrand
        )
        Spacer(Modifier.width(PopopxSpace.xs))
        Text(
          connectLabel,
          style = PopopxTypeScale.headline,
          color = PopopxOnBrand,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
  }
}
