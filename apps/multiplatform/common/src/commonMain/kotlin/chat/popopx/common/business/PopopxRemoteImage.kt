package chat.popopx.common.business

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale

/**
 * A bounded http(s) remote image for card covers. The Android actual decodes it into an `ImageBitmap`
 * off the UI thread; the desktop actual draws nothing (no network image stack on the test host).
 */
@Composable
expect fun PopopxRemoteImage(
  url: String,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
)
