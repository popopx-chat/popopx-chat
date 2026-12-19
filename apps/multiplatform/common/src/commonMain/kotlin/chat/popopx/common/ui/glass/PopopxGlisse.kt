package chat.popopx.common.ui.glass

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxSurfaceRaised
import chat.popopx.common.ui.theme.PopopxTypeScale
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource

/**
 * Glisse Liquid Glass building blocks shared by the Android screens: a translucent glass card with
 * a 1dp specular hairline and soft layered shadow, a commerce plate, a pill badge and an action
 * button. Android resolves the full material in [PopopxGlassTier.style]; desktop keeps the legacy
 * surface constants so its snapshot baselines stay byte-identical.
 */
@Composable
fun GlisseGlassCard(
  modifier: Modifier = Modifier,
  cornerRadius: Dp = PopopxRadiusCard,
  tier: PopopxGlassTier = PopopxGlassTier.Regular,
  tint: Color = PopopxBrand,
  contentPadding: PaddingValues = PaddingValues(horizontal = 15.dp, vertical = 14.dp),
  content: @Composable ColumnScope.() -> Unit,
) {
  PopopxGlassSurface(
    tier = tier,
    cornerRadius = cornerRadius,
    backdrop = null,
    backdropOrigin = androidx.compose.ui.geometry.Offset.Unspecified,
    modifier = modifier,
    tint = tint,
  ) {
    Column(
      Modifier.fillMaxWidth().padding(contentPadding),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.s),
      content = content,
    )
  }
}

/** Native plate for business and BTCPay cards: glass card, 16dp radius, 15dp padding in, 12dp gap. */
@Composable
fun CommerceSurface(
  modifier: Modifier = Modifier,
  content: @Composable ColumnScope.() -> Unit,
) {
  GlisseGlassCard(
    modifier = modifier,
    cornerRadius = PopopxRadiusCard,
    tier = PopopxGlassTier.Regular,
    contentPadding = PaddingValues(15.dp),
    content = content,
  )
}

@Composable
fun GlissePillBadge(
  text: String,
  modifier: Modifier = Modifier,
  tint: Color = PopopxBrand,
) {
  val shape = RoundedCornerShape(50)
  Text(
    text = text,
    style = PopopxTypeScale.metricSmall,
    fontWeight = FontWeight.SemiBold,
    color = tint,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
    modifier = modifier
      .clip(shape)
      .background(tint.copy(alpha = 0.14f))
      .border(BorderStroke(1.dp, tint.copy(alpha = 0.24f)), shape)
      .padding(horizontal = 10.dp, vertical = 4.dp),
  )
}

@Composable
fun GlisseActionButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageResource? = null,
  enabled: Boolean = true,
  loading: Boolean = false,
  loadingText: String? = null,
  primary: Boolean = true,
  destructive: Boolean = false,
) {
  val active = enabled && !loading
  val shape = RoundedCornerShape(PopopxRadiusControl)
  val fill = when {
    destructive -> Color(0xFFB3261E)
    primary -> PopopxBrand.copy(alpha = if (enabled) 1f else 0.42f)
    else -> PopopxSurfaceRaised.copy(alpha = if (enabled) 0.78f else 0.46f)
  }
  val ink = when {
    destructive -> Color.White
    primary -> PopopxOnBrand.copy(alpha = if (enabled) 1f else 0.72f)
    else -> MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else 0.55f)
  }
  PopopxPressable(
    onClick = onClick,
    enabled = active,
    modifier = modifier,
    haptic = primary || destructive,
  ) {
    Surface(
      modifier = Modifier.fillMaxWidth().heightIn(min = PopopxSize.hitTarget),
      shape = shape,
      color = fill,
      border = if (primary || destructive) null else BorderStroke(1.dp, PopopxHairlineStrong),
    ) {
      Row(
        Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (loading) {
          CircularProgressIndicator(Modifier.size(18.dp), color = ink, strokeWidth = 2.dp)
          if (!loadingText.isNullOrEmpty()) Spacer(Modifier.width(PopopxSpace.xs))
        } else if (icon != null) {
          Icon(painterResource(icon), contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
          Spacer(Modifier.width(PopopxSpace.xs))
        }
        Text(
          text = if (loading) loadingText ?: text else text,
          style = PopopxTypeScale.headline,
          fontWeight = FontWeight.SemiBold,
          color = ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

/** Public alias kept alongside [PopopxGlassCard] so new screens share one material entry point. */
@Composable
fun PopopxGlisseGlassCard(
  modifier: Modifier = Modifier,
  cornerRadius: Dp = PopopxRadiusCard,
  contentPadding: PaddingValues = PaddingValues(horizontal = 15.dp, vertical = 14.dp),
  content: @Composable ColumnScope.() -> Unit,
) {
  GlisseGlassCard(
    modifier = modifier,
    cornerRadius = cornerRadius,
    tint = PopopxBrand,
    contentPadding = contentPadding,
    content = content,
  )
}

/** Frost fallback fill for callers that paint their own surface (sheets, dialogs). */
@Composable
fun glisseOpaqueSurface(tier: PopopxGlassTier = PopopxGlassTier.Regular): Color =
  tier.style().opaqueFill

@Suppress("unused")
private val glissePaddingGuard: Dp = 14.dp.also { require(it.value == 14f) }
