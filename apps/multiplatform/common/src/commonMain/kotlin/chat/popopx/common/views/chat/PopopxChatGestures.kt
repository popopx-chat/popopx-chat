package chat.popopx.common.views.chat

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController

// Taps that no descendant consumed (blank list area, plain message text) drop composer focus and
// hide the IME. A child that handles the tap itself (links, voice playback, the order card's pay
// button) consumes the pointer in the main pass, so this detector never runs for those and their
// actions are not interfered with.
fun Modifier.popopxChatImeDismissOnTap(onDismiss: () -> Unit, enabled: Boolean = true): Modifier =
  if (enabled) this.pointerInput(onDismiss) { detectTapGestures(onTap = { onDismiss() }) } else this

// Stable action for surfaces that consume their own taps (message bubbles); the keyboard only
// closes when one of them invokes it, never on message arrival or recomposition.
@Composable
fun rememberPopopxChatImeDismiss(): () -> Unit {
  val focusManager = LocalFocusManager.current
  val keyboard = LocalSoftwareKeyboardController.current
  return remember(focusManager, keyboard) {
    {
      focusManager.clearFocus()
      keyboard?.hide()
    }
  }
}
