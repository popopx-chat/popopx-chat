package chat.popopx.common.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf

// iOS visual language for the shared Messages tree, enabled only by the macOS workbench. It stays off
// for previews and tests so the committed snapshot baselines remain byte-identical.
val LocalPopopxMacMessagesStyle = staticCompositionLocalOf { false }
