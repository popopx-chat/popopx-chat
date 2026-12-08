package chat.popopx.common.autoreply

import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource

/** The localized name of a trust tier, shared by the whisper-bar row and the settings page. */
fun popopxAutoReplyModeLabel(mode: PopopxAutoReplyMode): StringResource = when (mode) {
  PopopxAutoReplyMode.OFF -> MR.strings.autoreply_mode_off
  PopopxAutoReplyMode.DRAFT -> MR.strings.autoreply_mode_draft
  PopopxAutoReplyMode.WHITELIST -> MR.strings.autoreply_mode_whitelist
}
