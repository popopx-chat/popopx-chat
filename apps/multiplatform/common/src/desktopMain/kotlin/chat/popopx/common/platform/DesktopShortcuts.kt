package chat.popopx.common.platform

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut

/**
 * Primary-modifier shortcuts. Compose's `meta` maps to Cmd on macOS but to the Super key on
 * Windows and Linux, so every menu binding goes through here instead of setting `meta` by hand.
 */
fun primaryShortcut(key: Key, shift: Boolean = false, alt: Boolean = false): KeyShortcut =
  if (desktopPlatform.isMac()) KeyShortcut(key, meta = true, shift = shift, alt = alt)
  else KeyShortcut(key, ctrl = true, shift = shift, alt = alt)

/** Shortcut chip text: ⌘K on macOS, Ctrl+K elsewhere. [suffix] carries no space ("K", ",", "S"). */
fun shortcutLabel(suffix: String): String =
  if (desktopPlatform.isMac()) "⌘$suffix" else "Ctrl+$suffix"

/** Range form for the tab chords: ⌘1 – ⌘5 / Ctrl+1 – Ctrl+5. */
fun shortcutRangeLabel(from: String, to: String): String =
  if (desktopPlatform.isMac()) "⌘$from – ⌘$to" else "Ctrl+$from – Ctrl+$to"

/** The OS name used in brand copy: "POPOPX for Mac / Windows / Linux". */
val desktopOsDisplayName: String
  get() = when {
    desktopPlatform.isMac() -> "Mac"
    desktopPlatform.isWindows() -> "Windows"
    else -> "Linux"
  }
