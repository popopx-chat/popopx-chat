package chat.popopx.common.location

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import dev.icerock.moko.resources.compose.painterResource
import chat.popopx.res.*

/**
 * Desktop keeps the placeholder block: this card mounts only under `appPlatform.isAndroid`, the
 * same gate as every other wire card (FramedItemView), so the desktop twin exists to satisfy the
 * expect and is never shown. The placeholder is the real fallback design, not a stub.
 */
@Composable
actual fun PopopxLocationThumbnail(payload: PopopxLocationPayload) {
  Box(
    Modifier
      .fillMaxWidth()
      .height(POPOPX_LOCATION_CARD_THUMB_HEIGHT)
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxBrand.copy(alpha = 0.08f)),
  ) {
    Icon(
      painterResource(MR.images.ic_location_on),
      contentDescription = null,
      modifier = Modifier.size(PopopxSize.iconXl).align(Alignment.Center),
      tint = PopopxBrand,
    )
  }
}

/** iOS hands this to Apple Maps; the card never mounts on desktop, so there is nothing to open. */
actual fun popopxOpenLocationNavigation(latitude: Double, longitude: Double, label: String) {
}
