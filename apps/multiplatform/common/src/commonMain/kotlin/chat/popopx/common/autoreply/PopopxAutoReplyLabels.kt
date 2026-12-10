package chat.popopx.common.autoreply

import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource

/** The localized name of a trust tier, shared by the whisper-bar row and the settings page. */
fun popopxAutoReplyModeLabel(mode: PopopxAutoReplyMode): StringResource = when (mode) {
  PopopxAutoReplyMode.OFF -> MR.strings.autoreply_mode_off
  PopopxAutoReplyMode.DRAFT -> MR.strings.autoreply_mode_draft
  PopopxAutoReplyMode.WHITELIST -> MR.strings.autoreply_mode_whitelist
}

/** The localized display name of a built-in relationship preset (custom templates carry their own). */
fun popopxReplyPresetLabel(preset: PopopxReplyPreset): StringResource = when (preset) {
  PopopxReplyPreset.GENERAL -> MR.strings.autoreply_role_general
  PopopxReplyPreset.LEADER -> MR.strings.autoreply_role_leader
  PopopxReplyPreset.COLLEAGUE -> MR.strings.autoreply_role_colleague
  PopopxReplyPreset.CLASSMATE -> MR.strings.autoreply_role_classmate
  PopopxReplyPreset.FRIEND -> MR.strings.autoreply_role_friend
  PopopxReplyPreset.FAMILY -> MR.strings.autoreply_role_family
  PopopxReplyPreset.BOYFRIEND -> MR.strings.autoreply_role_boyfriend
  PopopxReplyPreset.GIRLFRIEND -> MR.strings.autoreply_role_girlfriend
  PopopxReplyPreset.CLIENT -> MR.strings.autoreply_role_client
  PopopxReplyPreset.AGENT -> MR.strings.autoreply_role_agent
  PopopxReplyPreset.MERCHANT -> MR.strings.autoreply_role_merchant
}
