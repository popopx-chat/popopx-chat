package chat.popopx.common.copilot

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue

/**
 * The whisper bar's folded flag. The box starts folded and folds again when the writer focuses the
 * composer field; only the user's two taps may expand it (expand() from the folded row, collapse()
 * from the chevron-down in the open bar). Nothing in the assistant's state machine (a new reply, a
 * confirm card, the live indicator) touches it, so a running turn or a recomposition cannot spring
 * the box back open behind the user's back.
 */
internal class PopopxWhisperBarCollapse(initialCollapsed: Boolean = true) {
  var collapsed by mutableStateOf(initialCollapsed)
    private set

  fun collapse() {
    collapsed = true
  }

  fun onComposerFocus() {
    collapsed = true
  }

  fun expand() {
    collapsed = false
  }

  companion object {
    val Saver: Saver<PopopxWhisperBarCollapse, Boolean> = Saver(
      save = { it.collapsed },
      restore = { PopopxWhisperBarCollapse(it) },
    )
  }
}
