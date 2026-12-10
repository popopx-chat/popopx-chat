package chat.popopx.common.copilot

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.autoreply.PopopxReplyPersonaSettings
import chat.popopx.common.autoreply.PopopxReplyPreset
import chat.popopx.common.autoreply.PopopxReplyRoleBinding
import chat.popopx.common.autoreply.PopopxReplyRoleTemplate
import chat.popopx.common.autoreply.popopxReplyPresetLabel
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

/**
 * The reply-role picker for one 1:1 chat — the sheet behind the whisper bar's role capsule.
 *
 * Three things live here and all of them are local: the eleven built-in presets (one tap binds the
 * chat), the user's custom templates (add / edit / delete / copy-from-preset), and a free-text
 * field for requirements typed on the spot for this one contact. Every action writes through
 * [PopopxReplyPersonaSettings], whose bindings are keyed by contact, so a change here takes effect
 * for this chat's next draft and touches no other chat. Nothing on this surface has a network path.
 */
@Composable
fun PopopxReplyPersonaSheet(contactId: Long, close: () -> Unit) {
  val templates = PopopxReplyPersonaSettings.templates
  val binding = PopopxReplyPersonaSettings.bindingFor(contactId)
  var editing by remember { mutableStateOf<PopopxReplyTemplateEditor?>(null) }
  val requirement = rememberSaveable(stateSaver = TextFieldValue.Saver) {
    mutableStateOf(TextFieldValue((binding as? PopopxReplyRoleBinding.CustomText)?.text.orEmpty()))
  }

  ColumnWithScrollBar {
    AppBarTitle(generalGetString(MR.strings.autoreply_role_sheet_title))
    Column(Modifier.padding(horizontal = DEFAULT_PADDING)) {
      Text(
        stringResource(MR.strings.autoreply_role_sheet_note),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
      )
      Spacer(Modifier.height(8.dp))
      val editor = editing
      if (editor != null) {
        PopopxReplyTemplateEditorForm(
          initial = editor,
          onCancel = { editing = null },
          onSave = { name, instruction ->
            val saved = editor.editing?.let { existing ->
              existing.copy(name = name, instruction = instruction)
                .also { PopopxReplyPersonaSettings.updateTemplate(it) }
            } ?: PopopxReplyPersonaSettings.addTemplate(name, instruction)
            PopopxReplyPersonaSettings.setBinding(contactId, PopopxReplyRoleBinding.Template(saved.id))
            editing = null
            close()
          },
        )
        return@Column
      }
      PopopxReplyPreset.entries.forEach { preset ->
        PopopxReplyRoleRow(
          name = stringResource(popopxReplyPresetLabel(preset)),
          selected = (binding as? PopopxReplyRoleBinding.Preset)?.preset == preset,
          onClick = {
            PopopxReplyPersonaSettings.setBinding(contactId, PopopxReplyRoleBinding.Preset(preset))
            close()
          },
        )
      }
      if (binding != null) {
        PopopxReplyRoleRow(
          name = stringResource(MR.strings.autoreply_role_follow_default),
          selected = false,
          onClick = {
            PopopxReplyPersonaSettings.setBinding(contactId, null)
            close()
          },
        )
      }
      Spacer(Modifier.height(10.dp))
      Text(
        generalGetString(MR.strings.autoreply_role_custom_section),
        fontSize = 13.sp,
        color = MaterialTheme.colors.secondary,
      )
      templates.forEach { template ->
        PopopxReplyRoleRow(
          name = template.name,
          selected = (binding as? PopopxReplyRoleBinding.Template)?.templateId == template.id,
          onClick = {
            PopopxReplyPersonaSettings.setBinding(contactId, PopopxReplyRoleBinding.Template(template.id))
            close()
          },
          actions = {
            val editLabel = generalGetString(MR.strings.autoreply_role_edit)
            val deleteLabel = generalGetString(MR.strings.autoreply_role_delete)
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(
                editLabel,
                fontSize = 12.sp,
                color = MaterialTheme.colors.secondary,
                modifier = Modifier
                  .clip(RoundedCornerShape(PopopxRadiusChip))
                  .clickable {
                    editing = PopopxReplyTemplateEditor(
                      editing = template,
                      name = template.name,
                      instruction = template.instruction,
                    )
                  }
                  .padding(horizontal = 8.dp, vertical = 4.dp),
              )
              Spacer(Modifier.width(4.dp))
              Text(
                deleteLabel,
                fontSize = 12.sp,
                color = MaterialTheme.colors.secondary,
                modifier = Modifier
                  .clip(RoundedCornerShape(PopopxRadiusChip))
                  .clickable { PopopxReplyPersonaSettings.deleteTemplate(template.id) }
                  .padding(horizontal = 8.dp, vertical = 4.dp),
              )
            }
          },
        )
      }
      PopopxReplyRoleRow(
        name = stringResource(MR.strings.autoreply_role_new_template),
        selected = false,
        onClick = { editing = PopopxReplyTemplateEditor(editing = null) },
      )
      Spacer(Modifier.height(10.dp))
      Text(
        generalGetString(MR.strings.autoreply_role_chat_requirement_label),
        fontSize = 13.sp,
        color = MaterialTheme.colors.secondary,
      )
      Text(
        stringResource(MR.strings.autoreply_role_chat_requirement_hint),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
        modifier = Modifier.padding(top = 2.dp),
      )
      DefaultBasicTextField(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        state = requirement,
        placeholder = {
          Text(
            stringResource(MR.strings.autoreply_role_chat_requirement_hint),
            color = PopopxLabelHint,
            style = PopopxTypeScale.callout,
          )
        },
        textStyle = PopopxTypeScale.callout,
        onValueChange = { requirement.value = it },
      )
      val saveLabel = generalGetString(MR.strings.autoreply_role_save)
      val canSave = requirement.value.text.isNotBlank()
      Box(
        Modifier
          .padding(top = 8.dp)
          .fillMaxWidth()
          .clip(RoundedCornerShape(8.dp))
          .background(MaterialTheme.colors.background)
          .clickable(enabled = canSave) {
            PopopxReplyPersonaSettings.setBinding(
              contactId,
              PopopxReplyRoleBinding.CustomText(requirement.value.text.trim()),
            )
            close()
          }
          .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text(saveLabel, fontSize = 13.sp, color = if (canSave) MaterialTheme.colors.primary else PopopxLabelHint)
      }
      Spacer(Modifier.height(DEFAULT_PADDING))
      Text(
        generalGetString(MR.strings.copilot_sheet_done),
        fontSize = 14.sp,
        color = MaterialTheme.colors.primary,
        modifier = Modifier.clickable { close() }.padding(vertical = 8.dp),
      )
    }
  }
}

private data class PopopxReplyTemplateEditor(
  val editing: PopopxReplyRoleTemplate?,
  val name: String = "",
  val instruction: String = "",
)

@Composable
private fun PopopxReplyTemplateEditorForm(
  initial: PopopxReplyTemplateEditor,
  onCancel: () -> Unit,
  onSave: (name: String, instruction: String) -> Unit,
) {
  val name = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(initial.name)) }
  val instruction = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(initial.instruction)) }
  val fieldShape = RoundedCornerShape(PopopxRadiusChip)

  Text(
    stringResource(
      if (initial.editing == null) MR.strings.autoreply_role_new_template else MR.strings.autoreply_role_edit_template
    ),
    fontSize = 13.sp,
    color = MaterialTheme.colors.secondary,
  )
  Text(
    stringResource(MR.strings.autoreply_role_name_label),
    style = PopopxTypeScale.caption,
    color = PopopxLabelHint,
    modifier = Modifier.padding(top = 8.dp),
  )
  DefaultBasicTextField(
    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
    state = name,
    textStyle = PopopxTypeScale.callout,
    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
    onValueChange = { name.value = it },
  )
  Text(
    stringResource(MR.strings.autoreply_role_instruction_label),
    style = PopopxTypeScale.caption,
    color = PopopxLabelHint,
    modifier = Modifier.padding(top = 8.dp),
  )
  BasicTextField(
    value = instruction.value,
    onValueChange = { instruction.value = it },
    modifier = Modifier
      .fillMaxWidth()
      .padding(top = 2.dp)
      .heightIn(min = 72.dp)
      .background(PopopxFieldSurface, fieldShape)
      .padding(10.dp),
    textStyle = PopopxTypeScale.callout.copy(color = MaterialTheme.colors.onBackground),
  )
  Text(
    stringResource(MR.strings.autoreply_role_copy_from_preset),
    style = PopopxTypeScale.caption,
    color = PopopxLabelHint,
    modifier = Modifier.padding(top = 8.dp),
  )
  val presetLabels = PopopxReplyPreset.entries.map { stringResource(popopxReplyPresetLabel(it)) }
  Row(
    Modifier
      .fillMaxWidth()
      .padding(top = 2.dp)
      .horizontalScroll(rememberScrollState()),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    PopopxReplyPreset.entries.forEachIndexed { index, preset ->
      Text(
        presetLabels[index],
        fontSize = 12.sp,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier
          .padding(end = 6.dp)
          .clip(RoundedCornerShape(PopopxRadiusChip))
          .background(PopopxFieldSurface)
          .clickable {
            instruction.value = TextFieldValue(preset.instruction)
            if (name.value.text.isBlank()) name.value = TextFieldValue(presetLabels[index])
          }
          .padding(horizontal = 10.dp, vertical = 5.dp),
      )
    }
  }
  val saveLabel = generalGetString(MR.strings.autoreply_role_save)
  val cancelLabel = generalGetString(MR.strings.copilot_cancel)
  val canSave = instruction.value.text.isNotBlank()
  Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(
      Modifier
        .weight(1f)
        .clip(RoundedCornerShape(8.dp))
        .background(MaterialTheme.colors.background)
        .clickable(enabled = canSave) { onSave(name.value.text.trim(), instruction.value.text.trim()) }
        .padding(vertical = 8.dp),
      contentAlignment = Alignment.Center,
    ) {
      Text(saveLabel, fontSize = 13.sp, color = if (canSave) MaterialTheme.colors.primary else PopopxLabelHint)
    }
    Spacer(Modifier.width(8.dp))
    Box(
      Modifier
        .weight(1f)
        .clip(RoundedCornerShape(8.dp))
        .background(MaterialTheme.colors.background)
        .clickable(onClick = onCancel)
        .padding(vertical = 8.dp),
      contentAlignment = Alignment.Center,
    ) {
      Text(cancelLabel, fontSize = 13.sp, color = MaterialTheme.colors.secondary)
    }
  }
}

@Composable
private fun PopopxReplyRoleRow(
  name: String,
  selected: Boolean,
  onClick: () -> Unit,
  actions: (@Composable () -> Unit)? = null,
) {
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .clickable(onClick = onClick)
      .padding(horizontal = 6.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      name,
      style = PopopxTypeScale.callout,
      color = if (selected) PopopxBrand else MaterialTheme.colors.onBackground,
      modifier = Modifier.weight(1f),
    )
    actions?.invoke()
    if (selected) {
      Spacer(Modifier.width(6.dp))
      Box(Modifier.size(8.dp).clip(CircleShape).background(PopopxBrand))
    }
  }
}

fun showPopopxReplyPersonaSheet(contactId: Long) {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxReplyPersonaSheet(contactId, close)
  }
}
