package chat.popopx.common.copilot

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.autoreply.PopopxAutoReplyDraft
import chat.popopx.common.autoreply.PopopxAutoReplyMode
import chat.popopx.common.autoreply.PopopxAutoReplySettings
import chat.popopx.common.autoreply.PopopxReplyPersonaSettings
import chat.popopx.common.autoreply.PopopxReplyPreset
import chat.popopx.common.autoreply.PopopxReplyRoleBinding
import chat.popopx.common.autoreply.popopxAutoReplyModeLabel
import chat.popopx.common.autoreply.popopxReplyPresetLabel
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.glass.GlisseGlassCard
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.DefaultSwitch
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.localai.showPopopxAutoReplySettings
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch

/**
 * The Private Whisper Bar.
 *
 * It sits below the user's own message input, and it is not a second way to talk to the contact. The
 * signature proves it: this composable takes a **local state key** (`sessionKey`, which is a chat id
 * or the string "discover"), the draft text as a value, and a function that reads recent message
 * text. There is no `Chat`, no `ChatRef`, no `apiSendMessages` and no `ChatModel` in scope. The one
 * thing that can reach a peer is the staged 「发给某人」 card, and it sends only through
 * [PopopxEcoSession.sendStagedMessage] after the user tap — the same confirmed pipeline as the
 * composer, never a side effect of the assistant answering.
 *
 * Three things are separate and stay separate:
 * - the bar's own text, which is always processed (it is the user typing to the phone, and
 *   [PopopxEcoAssistantState.contextWindow] returns only it while the observer is `OFF`),
 * - the summon, which is `@助理` or a slash token in the **normal** input and buys exactly one turn
 *   with the last five messages,
 * - the per-session real-time assist, which is the only thing that keeps reading after a turn.
 *
 * The bar is a follower, not a switch: the layout mirrors the iOS `PopopxWhisperBar` — a card with
 * the live pill on top (display + 「关闭」 only), then sparkles + plain field + circle-arrow send.
 * The only place the real-time mode is *turned on* is [PopopxEcoObserverControls] in
 * [PopopxEcoAssistantSheet], exactly like the iOS `PopopxCopilotAssistantView`.
 *
 * On a platform that installed no glue, [PopopxEcoAssistantHost.session] is null and this renders
 * nothing at all — desktop, and an apk without calendar access, show no bar rather than a dead one.
 */
@Composable
fun PopopxEcoWhisperBar(
  sessionKey: String,
  draftText: String,
  history: () -> List<String> = { emptyList() },
  /**
   * The 1:1 contact whose auto-reply mode this bar may switch, or null outside a direct chat. The id
   * is a setting key, never a recipient: the only path to the peer stays the confirmed cards.
   */
  autoReplyContactId: Long? = null,
  composerFocusSignal: Int = 0,
) {
  val session = remember(sessionKey) { PopopxEcoAssistantHost.session(sessionKey) } ?: return
  // Folded state is per session and saveable; it starts folded and folds again when the writer
  // focuses the composer input, so a late reply or a recomposition cannot reopen the box.
  val collapse = rememberSaveable(sessionKey, saver = PopopxWhisperBarCollapse.Saver) { PopopxWhisperBarCollapse() }
  LaunchedEffect(composerFocusSignal) {
    if (composerFocusSignal > 0) collapse.onComposerFocus()
  }
  val scope = rememberCoroutineScope()
  val text = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
  // One summon per distinct draft. Without this, every keystroke after "@助理" would start a new turn
  // and re-read the window, which is a busy loop over a live calendar.
  val lastSummoned = remember { mutableStateOf<String?>(null) }

  // The permission state is read once per appearance rather than polled: `ask` refreshes it too, and a
  // grant from the system dialog arrives through the platform slot's callback.
  LaunchedEffect(session) { session.refreshPermissions() }

  LaunchedEffect(draftText) {
    val summoned = PopopxEcoCommand.isSummon(draftText) || PopopxEcoCommand.parse(draftText) != null ||
      PopopxEcoMessageIntents.parse(draftText) != null
    if (summoned && lastSummoned.value != draftText) {
      lastSummoned.value = draftText
      session.summon()
      session.ask(draftText, history())
    }
  }

  val submit = {
    val typed = text.value.text
    if (typed.isNotBlank() && !session.working) {
      text.value = TextFieldValue("")
      scope.launch { session.ask(typed, history()) }
    }
  }

  GlisseGlassCard(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = DEFAULT_PADDING_HALF, vertical = 4.dp)
      .animateContentSize(),
    cornerRadius = PopopxRadiusControl,
    tier = PopopxGlassTier.Regular,
    contentPadding = PaddingValues(
      horizontal = DEFAULT_PADDING_HALF,
      vertical = if (collapse.collapsed) 0.dp else 8.dp,
    ),
  ) {
    if (collapse.collapsed) {
      PopopxEcoWhisperBarFoldedRow(onExpand = { collapse.expand() })
      return@GlisseGlassCard
    }
    if (session.liveIndicator) {
      PopopxEcoLiveIndicator(onTurnOff = { session.turnOff() })
      Spacer(Modifier.height(6.dp))
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Icon(
        painterResource(MR.images.ic_auto_awesome),
        contentDescription = null,
        tint = MaterialTheme.colors.secondary,
        modifier = Modifier.size(18.dp)
      )
      Spacer(Modifier.width(8.dp))
      DefaultBasicTextField(
        modifier = Modifier.weight(1f),
        state = text,
        placeholder = {
          Text(
            stringResource(MR.strings.copilot_bar_placeholder),
            color = PopopxLabelHint,
            style = PopopxTypeScale.callout,
          )
        },
        textStyle = PopopxTypeScale.callout,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
        keyboardActions = KeyboardActions(onSend = { submit() }),
        onValueChange = { text.value = it },
      )
      Spacer(Modifier.width(8.dp))
      Box(
        Modifier
          .size(48.dp)
          .clip(CircleShape)
          .clickable(enabled = !session.working) { submit() },
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painterResource(if (session.working) MR.images.ic_hourglass else MR.images.ic_arrow_circle_up),
          contentDescription = stringResource(if (session.working) MR.strings.copilot_working else MR.strings.copilot_ask),
          tint = if (session.working) PopopxLabelHint else PopopxBrand,
          modifier = Modifier.size(24.dp)
        )
      }
      // The fold control: a full 48dp hit area holding the small chevron, so the arrow the eye
      // sees is a target the thumb can actually land on at the card's right edge.
      Box(
        Modifier
          .size(48.dp)
          .clip(RoundedCornerShape(PopopxRadiusChip))
          .clickable(onClick = { collapse.collapse() }),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painterResource(MR.images.ic_chevron_down),
          contentDescription = stringResource(MR.strings.copilot_collapse),
          tint = MaterialTheme.colors.secondary,
          modifier = Modifier.size(18.dp)
        )
      }
    }
    // An availability answer renders its localized schedule summary from the structured fields; every
    // other answer keeps its engine text. 「今天有什么安排」 must read 「今天没有安排」 in the user's own
    // language, not an English sentence about "the next 24 hours".
    session.reply?.schedule?.let { schedule ->
      val labels = PopopxEcoScheduleLabels(
        today = stringResource(MR.strings.copilot_schedule_today),
        tomorrow = stringResource(MR.strings.copilot_schedule_tomorrow),
        free = stringResource(MR.strings.copilot_schedule_free),
        busy = stringResource(MR.strings.copilot_schedule_busy),
        joiner = stringResource(MR.strings.copilot_schedule_joiner),
      )
      Text(
        popopxEcoScheduleSummary(schedule, labels),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 6.dp)
      )
    } ?: session.reply?.text?.takeIf { it.isNotBlank() }?.let { answer ->
      Text(
        answer,
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 6.dp)
      )
    }
    if (session.reply?.permissionsNeeded == true) {
      Text(
        stringResource(MR.strings.copilot_permission_needed_note),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 6.dp)
      )
    }
    session.notice?.let { notice ->
      Text(
        notice,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 2.dp)
      )
    }
    session.cards.forEach { pending ->
      PopopxEcoConfirmCard(
        pending = pending,
        onConfirm = { scope.launch { session.confirm(pending.id) } },
        onCancel = { session.dismiss(pending.id) },
      )
    }
    session.stagedMessage?.let { staged ->
      PopopxEcoMessageCard(
        staged = staged,
        failure = session.messageFailure,
        working = session.working,
        onSend = { scope.launch { session.sendStagedMessage() } },
        onCancel = { session.dismissStagedMessage() },
      )
    }
    session.messageSentTo?.let { recipient ->
      Text(
        stringResource(MR.strings.copilot_message_sent_format, recipient),
        style = PopopxTypeScale.callout,
        color = PopopxSuccessInk,
        modifier = Modifier.padding(top = 6.dp)
      )
    }
    session.autoReplyDraft?.let { draft ->
      PopopxEcoAutoReplyCard(
        draft = draft,
        failure = session.autoReplyFailure,
        working = session.working,
        onSend = { scope.launch { session.sendAutoReplyDraft() } },
        onIgnore = { session.dismissAutoReplyDraft() },
      )
    }
    if (session.reply == null && session.cards.isEmpty() && session.stagedMessage == null && session.autoReplyDraft == null) {
      Text(
        stringResource(MR.strings.copilot_summon_hint),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
        modifier = Modifier.padding(top = 6.dp)
      )
    }
    Text(
      stringResource(MR.strings.copilot_local_only_note),
      style = PopopxTypeScale.caption,
      color = PopopxLabelHint,
      modifier = Modifier.padding(top = 4.dp)
    )
    session.PermissionAffordance()
    autoReplyContactId?.let { contactId ->
      PopopxEcoAutoReplySwitchRow(contactId)
      PopopxEcoReplyRoleRow(contactId)
    }
  }
}

/**
 * The bar after the chevron-down tap or composer focus: the whole assistant box — live pill, answers,
 * cards, the ask field — folds into one row that keeps its name. The row is the single way back;
 * nothing else reopens it. The draft text survives the fold because it lives in `rememberSaveable`
 * above this branch, not inside it.
 */
@Composable
private fun PopopxEcoWhisperBarFoldedRow(onExpand: () -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 48.dp)
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .clickable(onClick = onExpand)
      .padding(horizontal = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(
      painterResource(MR.images.ic_auto_awesome),
      contentDescription = null,
      tint = MaterialTheme.colors.secondary,
      modifier = Modifier.size(18.dp)
    )
    Spacer(Modifier.width(8.dp))
    Text(
      stringResource(MR.strings.copilot_bar_placeholder),
      style = PopopxTypeScale.callout,
      color = PopopxLabelHint,
      modifier = Modifier.weight(1f)
    )
    Icon(
      painterResource(MR.images.ic_chevron_up),
      contentDescription = stringResource(MR.strings.expand_verb),
      tint = MaterialTheme.colors.secondary,
      modifier = Modifier.size(18.dp)
    )
  }
}

/**
 * The per-chat 「自动应答」 switch — 「单个一对一会话可独立开关自动应答，覆盖全局状态」.
 *
 * Checked means the chat's *effective* mode is not OFF; the caption names that mode so a whitelist
 * chat is distinguishable from a draft one. Turning it off writes an OFF override for this chat
 * only; turning it back on removes the override (following the global mode) unless the global mode
 * itself is OFF, in which case this chat opts into drafts.
 */
@Composable
private fun PopopxEcoAutoReplySwitchRow(contactId: Long) {
  val config = PopopxAutoReplySettings.config
  val effective = config.modeFor(contactId)
  val toggle = {
    PopopxAutoReplySettings.update { current ->
      when {
        current.modeFor(contactId) != PopopxAutoReplyMode.OFF -> current.withChatOverride(contactId, PopopxAutoReplyMode.OFF)
        current.mode == PopopxAutoReplyMode.OFF -> current.withChatOverride(contactId, PopopxAutoReplyMode.DRAFT)
        else -> current.withChatOverride(contactId, null)
      }
    }
  }
  Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
      Text(
        stringResource(MR.strings.copilot_autoreply_row_label),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onBackground
      )
      Text(
        stringResource(popopxAutoReplyModeLabel(effective)),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
        modifier = Modifier.padding(top = 2.dp)
      )
    }
    Spacer(Modifier.width(DEFAULT_PADDING_HALF))
    DefaultSwitch(
      checked = effective != PopopxAutoReplyMode.OFF,
      onCheckedChange = { toggle() },
    )
  }
}

/**
 * The per-chat 「回复角色」 capsule, right under the auto-reply switch — 「当前回复角色胶囊，点击可
 * 一键切换」. It is a follower of [PopopxReplyPersonaSettings]: the label is resolved here with the
 * same fallback the drafter applies (a dangling template id shows the default role, because
 * `resolveInstruction` also falls back to it), and the whole row is the entry to the picker sheet.
 */
@Composable
private fun PopopxEcoReplyRoleRow(contactId: Long) {
  val templates = PopopxReplyPersonaSettings.templates
  val binding = PopopxReplyPersonaSettings.bindingFor(contactId)
  val defaultName = stringResource(popopxReplyPresetLabel(PopopxReplyPreset.GENERAL))
  val roleName = when (binding) {
    is PopopxReplyRoleBinding.Preset -> stringResource(popopxReplyPresetLabel(binding.preset))
    is PopopxReplyRoleBinding.Template -> templates.firstOrNull { it.id == binding.templateId }?.name ?: defaultName
    is PopopxReplyRoleBinding.CustomText -> stringResource(MR.strings.autoreply_role_custom_text_badge)
    null -> defaultName
  }
  Row(
    Modifier
      .fillMaxWidth()
      .padding(top = 2.dp)
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .clickable { showPopopxReplyPersonaSheet(contactId) }
      .padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Text(
      stringResource(MR.strings.autoreply_role_row_label),
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.weight(1f)
    )
    Box(
      Modifier
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxFieldSurface)
        .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
      Text(roleName, style = PopopxTypeScale.caption, color = PopopxBrand)
    }
  }
}

/**
 * The live mode, as a follower shows it: a success dot, the promise sentence, and the only action the
 * chat surface offers — turn it off. There is deliberately no way to turn it *on* from here; that
 * lives in [PopopxEcoObserverControls] on the assistant screen, mirroring iOS.
 */
@Composable
private fun PopopxEcoLiveIndicator(onTurnOff: () -> Unit) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(8.dp).clip(CircleShape).background(PopopxSuccess))
    Spacer(Modifier.width(6.dp))
    Text(
      stringResource(MR.strings.copilot_live_on),
      style = PopopxTypeScale.caption,
      color = PopopxLabelHint,
      modifier = Modifier.weight(1f)
    )
    Spacer(Modifier.width(8.dp))
    Box(
      Modifier
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxSuccess.copy(alpha = 0.16f))
        .clickable(onClick = onTurnOff)
        .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
      Text(
        stringResource(MR.strings.copilot_turn_off),
        style = PopopxTypeScale.caption,
        color = PopopxSuccessInk
      )
    }
  }
}

/**
 * The two explicit controls, and the only code path in this feature that changes the observer mode.
 *
 * The switch is labelled with what it actually is — 「本机助理实时协助中 · 数据不出设备」 — and it
 * is the same toggle as [PopopxEcoAssistantState.toggleRealtime]. This is the only place the mode can
 * be switched on, the iOS `PopopxCopilotAssistantView` parity; the chat bar can only show it and
 * turn it off. Nothing else in the app calls either function.
 */
@Composable
private fun PopopxEcoObserverControls(session: PopopxEcoSession) {
  Row(
    Modifier
      .fillMaxWidth()
      .clickable { session.toggleRealtime() }
      .padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Column(Modifier.weight(1f)) {
      Text(
        stringResource(if (session.liveIndicator) MR.strings.copilot_live_on else MR.strings.copilot_live_off),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onBackground
      )
      Text(
        stringResource(if (session.liveIndicator) MR.strings.copilot_live_tap_stop else MR.strings.copilot_summon_hint),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
        modifier = Modifier.padding(top = 2.dp)
      )
    }
    Spacer(Modifier.width(DEFAULT_PADDING_HALF))
    DefaultSwitch(
      checked = session.liveIndicator,
      onCheckedChange = { session.toggleRealtime() },
    )
  }
}

/**
 * The card, and the only way to a calendar write.
 *
 * [PopopxEcoProposal.description] and `whenText` are all the card is given, which is what keeps the
 * privacy promise visible: a reschedule or cancel proposal describes itself as "Move event 41" with
 * the store id, because the sanitizer dropped the title before the proposal existed. The confirm tap
 * calls [PopopxEcoAssistant.confirm] and nothing else; there is no path from this file to a calendar
 * insert that does not go through the gate's return value.
 */
@Composable
fun PopopxEcoConfirmCard(
  pending: PopopxEcoConfirmGate.Pending,
  onConfirm: () -> Unit,
  onCancel: () -> Unit,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp)
      .clip(RoundedCornerShape(10.dp))
      .background(PopopxSurface)
      .padding(10.dp)
  ) {
    Text(
      generalGetString(MR.strings.copilot_confirm_title),
      fontSize = 11.sp,
      color = MaterialTheme.colors.secondary,
    )
    Text(
      pending.proposal.description,
      style = MaterialTheme.typography.body1,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.padding(top = 2.dp)
    )
    if (pending.proposal.whenText.isNotBlank()) {
      Text(
        pending.proposal.whenText,
        fontSize = 12.sp,
        color = MaterialTheme.colors.primary,
        modifier = Modifier.padding(top = 2.dp)
      )
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      CardAction(
        text = generalGetString(MR.strings.copilot_confirm_write),
        color = MaterialTheme.colors.primary,
        modifier = Modifier.weight(1f),
        onClick = onConfirm,
      )
      Spacer(Modifier.width(8.dp))
      CardAction(
        text = generalGetString(MR.strings.copilot_cancel),
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.weight(1f),
        onClick = onCancel,
      )
    }
  }
}

/**
 * The staging card for 「发给某人」 — the brief's 暂存确认卡.
 *
 * It shows the recipient as the user typed it and the exact body that was parsed, and both taps are
 * dead while [working]: the same lock that serializes model turns also covers the send, so a double
 * tap cannot deliver twice. The failure line is a typed reason mapped to the user's language here,
 * never an English machine string.
 */
@Composable
private fun PopopxEcoMessageCard(
  staged: PopopxEcoMessageIntent,
  failure: PopopxEcoMessageFailure?,
  working: Boolean,
  onSend: () -> Unit,
  onCancel: () -> Unit,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp)
      .clip(RoundedCornerShape(10.dp))
      .background(PopopxSurface)
      .padding(10.dp)
  ) {
    Text(
      stringResource(MR.strings.copilot_message_stage_title),
      fontSize = 11.sp,
      color = MaterialTheme.colors.secondary,
    )
    Text(
      stringResource(MR.strings.copilot_message_recipient_format, staged.recipient),
      style = MaterialTheme.typography.body1,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.padding(top = 2.dp)
    )
    Text(
      staged.body,
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.padding(top = 2.dp)
    )
    failure?.let {
      Text(
        stringResource(messageFailureText(it)),
        fontSize = 11.sp,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 4.dp)
      )
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      CardAction(
        text = stringResource(MR.strings.copilot_message_send),
        color = if (working) PopopxLabelHint else MaterialTheme.colors.primary,
        enabled = !working,
        modifier = Modifier.weight(1f),
        onClick = onSend,
      )
      Spacer(Modifier.width(8.dp))
      CardAction(
        text = generalGetString(MR.strings.copilot_cancel),
        color = MaterialTheme.colors.secondary,
        enabled = !working,
        modifier = Modifier.weight(1f),
        onClick = onCancel,
      )
    }
  }
}

private fun messageFailureText(failure: PopopxEcoMessageFailure) = when (failure) {
  PopopxEcoMessageFailure.RECIPIENT_NOT_FOUND -> MR.strings.copilot_message_failed_recipient
  PopopxEcoMessageFailure.AMBIGUOUS_RECIPIENT -> MR.strings.copilot_message_failed_ambiguous
  PopopxEcoMessageFailure.NO_ACTIVE_CHAT -> MR.strings.copilot_message_failed_nochat
  PopopxEcoMessageFailure.SEND_DISABLED -> MR.strings.copilot_message_failed_disabled
  PopopxEcoMessageFailure.MEMBER_REQUIRED -> MR.strings.copilot_message_failed_member
  PopopxEcoMessageFailure.SEND_REFUSED -> MR.strings.copilot_message_failed_refused
}

/**
 * The draft a level-1 or downgraded level-2 turn left in this chat. Sending is the same confirmed
 * ladder as the staged message (a draft send can itself be refused by the membership gate or the
 * chat's send switch, and the typed failure line says which); 忽略 drops it and nothing was sent.
 */
@Composable
private fun PopopxEcoAutoReplyCard(
  draft: PopopxAutoReplyDraft,
  failure: PopopxEcoMessageFailure?,
  working: Boolean,
  onSend: () -> Unit,
  onIgnore: () -> Unit,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .padding(top = 6.dp)
      .clip(RoundedCornerShape(10.dp))
      .background(PopopxSurface)
      .padding(10.dp)
  ) {
    Text(
      stringResource(MR.strings.copilot_autoreply_draft_title),
      fontSize = 11.sp,
      color = MaterialTheme.colors.secondary,
    )
    Text(
      draft.text,
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.padding(top = 2.dp)
    )
    failure?.let {
      Text(
        stringResource(messageFailureText(it)),
        fontSize = 11.sp,
        color = MaterialTheme.colors.secondary,
        modifier = Modifier.padding(top = 4.dp)
      )
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      CardAction(
        text = stringResource(MR.strings.copilot_message_send),
        color = if (working) PopopxLabelHint else MaterialTheme.colors.primary,
        enabled = !working,
        modifier = Modifier.weight(1f),
        onClick = onSend,
      )
      Spacer(Modifier.width(8.dp))
      CardAction(
        text = stringResource(MR.strings.copilot_autoreply_ignore),
        color = MaterialTheme.colors.secondary,
        enabled = !working,
        modifier = Modifier.weight(1f),
        onClick = onIgnore,
      )
    }
  }
}

@Composable
private fun CardAction(
  text: String,
  color: Color,
  enabled: Boolean = true,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  Box(
    modifier
      .clip(RoundedCornerShape(8.dp))
      .background(MaterialTheme.colors.background)
      .clickable(enabled = enabled, onClick = onClick)
      .padding(vertical = 8.dp),
    contentAlignment = Alignment.Center
  ) {
    Text(text, fontSize = 13.sp, color = color)
  }
}

/**
 * The Discover surface: 「发现 → 我的私人助理」.
 *
 * Same session machinery, no chat. `history` is the default reader, which returns nothing, so ambient
 * messages are not even reachable from here — the sheet only ever processes what is typed into it.
 * The real-time switch sits on this screen, above the ask row, mirroring the iOS assistant view where
 * the mode is switched on.
 */
@Composable
fun PopopxEcoAssistantSheet(close: () -> Unit) {
  val session = remember { PopopxEcoAssistantHost.session(DISCOVER_SESSION_KEY) }
  ColumnWithScrollBar {
    AppBarTitle(generalGetString(MR.strings.copilot_sheet_title))
    Column(Modifier.padding(horizontal = DEFAULT_PADDING)) {
      Text(
        generalGetString(MR.strings.copilot_sheet_note),
        style = MaterialTheme.typography.body2,
        color = MaterialTheme.colors.secondary
      )
      if (session != null) {
        Spacer(Modifier.height(DEFAULT_PADDING_HALF))
        PopopxEcoObserverControls(session)
      }
      PopopxEcoWhisperBar(sessionKey = DISCOVER_SESSION_KEY, draftText = "")
      Spacer(Modifier.height(DEFAULT_PADDING_HALF))
      Text(
        generalGetString(MR.strings.autoreply_title),
        fontSize = 14.sp,
        color = MaterialTheme.colors.primary,
        modifier = Modifier.clickable { showPopopxAutoReplySettings() }.padding(vertical = 8.dp)
      )
      Spacer(Modifier.height(DEFAULT_PADDING))
      Text(
        generalGetString(MR.strings.copilot_sheet_done),
        fontSize = 14.sp,
        color = MaterialTheme.colors.primary,
        modifier = Modifier.clickable { close() }.padding(vertical = 8.dp)
      )
    }
  }
}

/** Opens the assistant surface the same way the Discover service tiles open their sheet. */
fun showPopopxEcoAssistantSheet() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxEcoAssistantSheet(close)
  }
}

/** The key for the discover-tab session: a local state name, not a chat and not a recipient. */
const val DISCOVER_SESSION_KEY = "discover.private-assistant"
