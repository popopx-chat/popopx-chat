package chat.popopx.common.views.localai

import SectionBottomSpacer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import chat.popopx.common.autoreply.PopopxAutoReplyMode
import chat.popopx.common.autoreply.PopopxAutoReplyPersona
import chat.popopx.common.autoreply.PopopxAutoReplySettings
import chat.popopx.common.autoreply.PopopxAutoReplyStore
import chat.popopx.common.autoreply.popopxAutoReplyModeLabel
import chat.popopx.common.copilot.PopopxEcoRecipient
import chat.popopx.common.copilot.popopxEcoRecipientDirectory
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.DefaultSwitch
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

/**
 * 「设置 → 端侧 AI 引擎 → 自动应答」 — the whole three-tier trust surface in one page.
 *
 * Everything here persists immediately through [PopopxAutoReplySettings], so closing the page can
 * never lose a change and the whisper-bar switch reads the same value. The safety rules the brief
 * pins (money/codes/schedules always downgrade to drafts, the loop breaker, quiet hours) are not
 * switches the user can disable from here: they live in the decider, and the note at the bottom
 * says so instead of offering a control that could turn them off.
 */
@Composable
fun PopopxAutoReplySettingsPage(close: () -> Unit) {
  val config = PopopxAutoReplySettings.config
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.autoreply_title))
    Text(
      stringResource(MR.strings.autoreply_subtitle),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
      modifier = Modifier.padding(bottom = PopopxSpace.s),
    )

    PopopxSection(title = stringResource(MR.strings.autoreply_mode_section)) {
      PopopxAutoReplyChoiceRow(
        title = stringResource(popopxAutoReplyModeLabel(PopopxAutoReplyMode.OFF)),
        note = stringResource(MR.strings.autoreply_mode_off_note),
        selected = config.mode == PopopxAutoReplyMode.OFF,
      ) { PopopxAutoReplySettings.update { it.copy(mode = PopopxAutoReplyMode.OFF) } }
      PopopxDivider()
      PopopxAutoReplyChoiceRow(
        title = stringResource(popopxAutoReplyModeLabel(PopopxAutoReplyMode.DRAFT)),
        note = stringResource(MR.strings.autoreply_mode_draft_note),
        selected = config.mode == PopopxAutoReplyMode.DRAFT,
      ) { PopopxAutoReplySettings.update { it.copy(mode = PopopxAutoReplyMode.DRAFT) } }
      PopopxDivider()
      PopopxAutoReplyChoiceRow(
        title = stringResource(popopxAutoReplyModeLabel(PopopxAutoReplyMode.WHITELIST)),
        note = stringResource(MR.strings.autoreply_mode_whitelist_note),
        selected = config.mode == PopopxAutoReplyMode.WHITELIST,
      ) { PopopxAutoReplySettings.update { it.copy(mode = PopopxAutoReplyMode.WHITELIST) } }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    PopopxSection(
      title = stringResource(MR.strings.autoreply_whitelist_section),
      footnote = stringResource(MR.strings.autoreply_whitelist_note),
    ) {
      val recipients = popopxEcoRecipientDirectory()
      if (recipients.isEmpty()) {
        Text(
          stringResource(MR.strings.autoreply_whitelist_empty),
          style = PopopxTypeScale.callout,
          color = PopopxLabelHint,
        )
      } else {
        for ((index, recipient) in recipients.withIndex()) {
          if (index > 0) PopopxDivider()
          PopopxWhitelistRow(
            recipient = recipient,
            checked = recipient.contactId in config.whitelist,
            onCheckedChange = { checked ->
              PopopxAutoReplySettings.update {
                it.copy(whitelist = if (checked) it.whitelist + recipient.contactId else it.whitelist - recipient.contactId)
              }
            },
          )
        }
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    PopopxSection(title = stringResource(MR.strings.autoreply_persona_section)) {
      for ((index, persona) in PopopxAutoReplyPersona.entries.withIndex()) {
        if (index > 0) PopopxDivider()
        PopopxAutoReplyChoiceRow(
          title = stringResource(popopxAutoReplyPersonaLabel(persona)),
          selected = config.persona == persona,
        ) { PopopxAutoReplySettings.update { it.copy(persona = persona) } }
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    val promptState = remember { mutableStateOf(TextFieldValue(config.customPrompt)) }
    PopopxSection(title = stringResource(MR.strings.autoreply_custom_prompt_label)) {
      DefaultBasicTextField(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        state = promptState,
        textStyle = PopopxTypeScale.callout,
        onValueChange = { value ->
          promptState.value = value
          PopopxAutoReplySettings.update { it.copy(customPrompt = value.text.take(600)) }
        },
      )
    }

    Spacer(Modifier.height(PopopxSpace.m))
    val guidelinesState = remember { mutableStateOf(TextFieldValue(config.guidelines.joinToString("\n"))) }
    PopopxSection(title = stringResource(MR.strings.autoreply_guidelines_section)) {
      DefaultBasicTextField(
        modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
        state = guidelinesState,
        textStyle = PopopxTypeScale.callout,
        onValueChange = { value ->
          guidelinesState.value = value
          val lines = value.text.split('\n')
            .map { it.trim().take(PopopxAutoReplyStore.MAX_GUIDELINE_CHARS) }
            .filter { it.isNotEmpty() }
            .take(PopopxAutoReplyStore.MAX_GUIDELINES)
          PopopxAutoReplySettings.update { it.copy(guidelines = lines) }
        },
      )
    }

    Spacer(Modifier.height(PopopxSpace.m))
    val quietStartState = remember { mutableStateOf(TextFieldValue(formatPopopxHhMm(config.quietStartMinute))) }
    val quietEndState = remember { mutableStateOf(TextFieldValue(formatPopopxHhMm(config.quietEndMinute))) }
    PopopxSection(title = stringResource(MR.strings.autoreply_quiet_section)) {
      Row(
        Modifier.fillMaxWidth().clickable {
          PopopxAutoReplySettings.update { it.copy(quietEnabled = !it.quietEnabled) }
        }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          stringResource(MR.strings.autoreply_quiet_label),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onBackground,
          modifier = Modifier.weight(1f),
        )
        DefaultSwitch(
          checked = config.quietEnabled,
          onCheckedChange = { checked -> PopopxAutoReplySettings.update { it.copy(quietEnabled = checked) } },
        )
      }
      if (config.quietEnabled) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
          Text(
            stringResource(MR.strings.autoreply_quiet_start),
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onBackground,
            modifier = Modifier.weight(1f),
          )
          PopopxTextCell(quietStartState) { text ->
            parsePopopxHhMm(text)?.let { minute -> PopopxAutoReplySettings.update { it.copy(quietStartMinute = minute) } }
          }
          Spacer(Modifier.width(PopopxSpace.s))
          Text(
            stringResource(MR.strings.autoreply_quiet_end),
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onBackground,
          )
          Spacer(Modifier.width(PopopxSpace.s))
          PopopxTextCell(quietEndState) { text ->
            parsePopopxHhMm(text)?.let { minute -> PopopxAutoReplySettings.update { it.copy(quietEndMinute = minute) } }
          }
        }
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    val capState = remember { mutableStateOf(TextFieldValue(config.dailyCap.toString())) }
    PopopxSection(title = stringResource(MR.strings.autoreply_limits_section)) {
      Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
          stringResource(MR.strings.autoreply_daily_cap_label),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onBackground,
          modifier = Modifier.weight(1f),
        )
        PopopxTextCell(capState, keyboardType = KeyboardType.Number) { text ->
          text.trim().toIntOrNull()?.let { cap ->
            if (cap in 0..200) PopopxAutoReplySettings.update { it.copy(dailyCap = cap) }
          }
        }
      }
      PopopxDivider()
      Row(
        Modifier.fillMaxWidth().clickable {
          PopopxAutoReplySettings.update { it.copy(markerEnabled = !it.markerEnabled) }
        }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          stringResource(MR.strings.autoreply_marker_label),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onBackground,
          modifier = Modifier.weight(1f),
        )
        DefaultSwitch(
          checked = config.markerEnabled,
          onCheckedChange = { checked -> PopopxAutoReplySettings.update { it.copy(markerEnabled = checked) } },
        )
      }
    }

    Spacer(Modifier.height(PopopxSpace.m))
    Text(
      stringResource(MR.strings.autoreply_safety_note),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Spacer(Modifier.height(PopopxSpace.s))
    SectionBottomSpacer()
  }
}

/** Opens the page the same way the engine page opens from Discover. */
fun showPopopxAutoReplySettings() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxAutoReplySettingsPage(close)
  }
}

private fun popopxAutoReplyPersonaLabel(persona: PopopxAutoReplyPersona) = when (persona) {
  PopopxAutoReplyPersona.PROFESSIONAL -> MR.strings.autoreply_persona_professional
  PopopxAutoReplyPersona.FRIENDLY -> MR.strings.autoreply_persona_friendly
  PopopxAutoReplyPersona.SUPPORT -> MR.strings.autoreply_persona_support
}

@Composable
private fun PopopxAutoReplyChoiceRow(
  title: String,
  note: String? = null,
  selected: Boolean,
  onClick: () -> Unit,
) {
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Column(Modifier.weight(1f)) {
      Text(title, style = PopopxTypeScale.callout, color = MaterialTheme.colors.onBackground)
      if (note != null) {
        Text(
          note,
          style = PopopxTypeScale.caption,
          color = PopopxLabelHint,
          modifier = Modifier.padding(top = 2.dp),
        )
      }
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Box(
      Modifier
        .size(20.dp)
        .border(1.5.dp, if (selected) PopopxBrand else PopopxHairlineStrong, CircleShape),
      contentAlignment = Alignment.Center
    ) {
      if (selected) {
        Box(Modifier.size(10.dp).background(PopopxBrand, CircleShape))
      }
    }
  }
}

@Composable
private fun PopopxWhitelistRow(
  recipient: PopopxEcoRecipient,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
) {
  Row(
    Modifier.fillMaxWidth().padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      recipient.displayName,
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.weight(1f),
    )
    DefaultSwitch(checked = checked, onCheckedChange = onCheckedChange)
  }
}

/** A compact text cell for HH:mm and numeric settings; commits only parses the caller accepts. */
@Composable
private fun PopopxTextCell(
  state: MutableState<TextFieldValue>,
  keyboardType: KeyboardType = KeyboardType.Text,
  onCommit: (String) -> Unit,
) {
  Box(Modifier.width(78.dp)) {
    DefaultBasicTextField(
      modifier = Modifier.fillMaxWidth(),
      state = state,
      textStyle = PopopxTypeScale.callout,
      keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done),
      onValueChange = { value ->
        state.value = value
        onCommit(value.text)
      },
    )
  }
}

/** `"22:00"` → 1320; accepts `HH:mm` / `H:m` with either colon; out-of-range is a rejection, not a clamp. */
internal fun parsePopopxHhMm(text: String): Int? {
  val match = Regex("^\\s*(\\d{1,2})\\s*[:：]\\s*(\\d{1,2})\\s*$").find(text) ?: return null
  val hour = match.groupValues[1].toIntOrNull() ?: return null
  val minute = match.groupValues[2].toIntOrNull() ?: return null
  if (hour !in 0..23 || minute !in 0..59) return null
  return hour * 60 + minute
}

internal fun formatPopopxHhMm(minute: Int): String {
  val hour = (minute / 60).toString().padStart(2, '0')
  val rest = (minute % 60).toString().padStart(2, '0')
  return "${hour}:${rest}"
}
