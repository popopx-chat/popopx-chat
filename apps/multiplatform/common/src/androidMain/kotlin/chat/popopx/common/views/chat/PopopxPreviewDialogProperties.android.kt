package chat.popopx.common.views.chat

import androidx.compose.ui.window.DialogProperties

actual fun popopxFullScreenPreviewDialogProperties(): DialogProperties =
  DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
