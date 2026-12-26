package chat.popopx.common.views.agent

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.agent.PopopxAgentReceipt
import chat.popopx.common.agent.PopopxAgentReceiptWire
import chat.popopx.common.agent.PopopxAgentTask
import chat.popopx.common.agent.PopopxAgentTaskWire
import chat.popopx.common.eco.PopopxEcoSecrets
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.tmpDir
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxHairlineInner
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.components.POPOPX_ASYNC_ACTION_TIMEOUT_MS
import chat.popopx.common.ui.glass.PopopxGlassCard
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxWarningFill
import chat.popopx.common.ui.theme.PopopxWarningInk
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import java.io.File
import kotlin.random.Random

// The Android half of the `popopx.agent.task.v1` family, ported from
// apps/ios/Shared/Features/ServiceAccount/ServiceCardBubbleView.swift (`PopopxAgentTaskCard`).
//
// One frame for the four kinds on purpose: an agent moves a task from progress to approval to result under
// the same task id, and the user should recognise "the same card, one step on" rather than meet four
// unrelated widgets. Same three rules as the node update card:
// - the receipt bytes are minted here (`PopopxAgentReceiptSigner`) and handed to the router verbatim;
// - a decision is journalled only AFTER a successful send, and read back on every appearance;
// - the reply goes to the card's own conversation contact; with none the card renders read-only.

/** One `popopx.agent.task.v1` card, rendered in place of the text line that carried it. */
@Composable
fun PopopxAgentTaskCardView(task: PopopxAgentTask, incoming: Boolean, contactId: Long?) {
  val scope = rememberCoroutineScope()
  var recorded by remember(task.taskId) { mutableStateOf(PopopxAgentReceiptJournal.record(task.taskId)) }
  var sending by remember(task.taskId) { mutableStateOf(false) }
  var sendingDecision by remember(task.taskId) { mutableStateOf<PopopxAgentReceiptWire.Decision?>(null) }
  var sendFailed by remember(task.taskId) { mutableStateOf(false) }
  var detailExpanded by remember(task.taskId) { mutableStateOf(false) }
  var stepsExpanded by remember(task.taskId) { mutableStateOf(false) }

  // One place decides what the card may offer (`offersActions`), so the state line and the buttons
  // cannot disagree about whether this task is still answerable.
  val offersActions = incoming && contactId != null && contactId > 0 && task.isActive && recorded == null

  fun answer(decision: PopopxAgentReceiptWire.Decision, choiceId: String = "") {
    val target = contactId
    if (!offersActions || sending || target == null) return
    // The claim happens at the tap, not inside the coroutine: a second tap in the same frame
    // must not get past this guard. The finally releases every exit and the 15 s ceiling
    // matches iOS's `PopopxAsyncActionGate`; a timed-out send has no verdict, so it neither
    // records a receipt nor claims a failure.
    sendFailed = false
    sending = true
    sendingDecision = decision
    scope.launch {
      try {
        val delivered = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
          PopopxAgentReceiptResponder.send(task.taskId, decision, choiceId, target)
        }
        if (delivered == true) {
          val line = PopopxAgentReceiptJournal.line(decision, choiceId)
          PopopxAgentReceiptJournal.put(line, task.taskId)
          recorded = line
        } else if (delivered == false) {
          sendFailed = true
        }
      } finally {
        sending = false
        sendingDecision = null
      }
    }
  }

  // The tap is the user's confirmation; the cleanup is local and never leaves this device.
  fun closeAndErase() {
    if (!task.offersRetentionCleanup || recorded != null) return
    PopopxAgentRetentionCleanup.close(task.taskId)
    recorded = PopopxAgentReceiptJournal.CLOSED
  }

  PopopxGlassCard(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      header(task)
      if (task.retentionMode.showsPrivacyBadge) {
        retentionLine(task.retentionMode)
      }
      // A closed zero-retention card keeps its header and the line that says what was erased, but
      // stops drawing the content it promised to erase. Same 12dp rhythm as the outer column.
      if (recorded != PopopxAgentReceiptJournal.CLOSED) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
          task.detail?.takeIf { it.isNotEmpty() }?.let { detail ->
            val foldable = detail.split("\n").size > 6 || detail.length > 240
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text(
                detail,
                fontSize = 15.sp,
                color = MaterialTheme.colors.secondary,
                maxLines = if (!foldable || detailExpanded) Int.MAX_VALUE else 6,
                overflow = TextOverflow.Ellipsis
              )
              if (foldable) {
                FoldText(if (detailExpanded) MR.strings.show_less else MR.strings.show_more) {
                  detailExpanded = !detailExpanded
                }
              }
            }
          }
          if (task.kind == PopopxAgentTask.Kind.APPROVAL && task.permissions.isNotEmpty()) {
            permissionsBlock(task.permissions)
          }
          task.percent?.let { percentBlock(it) }
          if (task.steps.isNotEmpty()) {
            stepsBlock(task, stepsExpanded) { stepsExpanded = !stepsExpanded }
          }
          if (task.kind == PopopxAgentTask.Kind.CHOICE && task.choices.isNotEmpty()) {
            choicesBlock(task, offersActions, recorded, sending) { choice -> answer(PopopxAgentReceiptWire.Decision.CHOOSE, choice.id) }
          }
          task.result?.takeIf { it.isNotEmpty() }?.let { resultBlock(it) }
        }
      }
      statusLine(task, sending, sendFailed, recorded)
      if (task.kind == PopopxAgentTask.Kind.APPROVAL && offersActions) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AgentActionButton(
            generalGetString(MR.strings.agent_task_approve),
            filled = true,
            enabled = !sending,
            loading = sending && sendingDecision == PopopxAgentReceiptWire.Decision.APPROVE,
            modifier = Modifier.weight(1f)
          ) { answer(PopopxAgentReceiptWire.Decision.APPROVE) }
          AgentActionButton(
            generalGetString(MR.strings.agent_task_deny),
            filled = false,
            enabled = !sending,
            loading = sending && sendingDecision == PopopxAgentReceiptWire.Decision.DENY,
            modifier = Modifier.weight(1f)
          ) { answer(PopopxAgentReceiptWire.Decision.DENY) }
        }
      }
      if (task.offersRetentionCleanup && recorded == null) {
        AgentActionButton(
          generalGetString(MR.strings.agent_task_close_and_erase),
          filled = false,
          enabled = true
        ) { closeAndErase() }
      }
    }
  }
}

@Composable
private fun header(task: PopopxAgentTask) {
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    val (fill, ink) = when (task.status) {
      PopopxAgentTask.Status.COMPLETED -> PopopxSuccess.copy(alpha = 0.12f) to PopopxSuccessInk
      PopopxAgentTask.Status.FAILED -> MaterialTheme.colors.error.copy(alpha = 0.12f) to MaterialTheme.colors.error
      PopopxAgentTask.Status.CANCELLED -> MaterialTheme.colors.secondary.copy(alpha = 0.12f) to MaterialTheme.colors.secondary
      else -> PopopxBrand.copy(alpha = 0.12f) to PopopxBrand
    }
    Box(
      Modifier.size(32.dp).clip(RoundedCornerShape(PopopxRadiusChip)).background(fill),
      contentAlignment = Alignment.Center
    ) {
      Icon(painterResource(symbol(task.kind)), null, Modifier.size(17.dp), tint = ink)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        task.agent ?: generalGetString(MR.strings.agent_task_spoken),
        fontSize = 12.sp,
        color = MaterialTheme.colors.secondary
      )
      Text(task.title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onBackground)
      if (task.retentionMode.showsPrivacyBadge) {
        retentionBadge(task.retentionMode)
      }
    }
    task.percent?.let {
      Text("$it%", fontSize = 13.sp, color = MaterialTheme.colors.secondary)
    }
  }
}

private fun symbol(kind: PopopxAgentTask.Kind): ImageResource = when (kind) {
  PopopxAgentTask.Kind.PROGRESS -> MR.images.ic_bolt
  PopopxAgentTask.Kind.APPROVAL -> MR.images.ic_back_hand
  PopopxAgentTask.Kind.CHOICE -> MR.images.ic_checklist
  PopopxAgentTask.Kind.RESULT -> MR.images.ic_check_circle_filled
}

/** The privacy badge in the header: which retention promise this card is drawn under. */
@Composable
private fun retentionBadge(mode: PopopxAgentTask.RetentionMode) {
  Row(
    Modifier
      .clip(CircleShape)
      .background(PopopxMesh.copy(alpha = 0.12f))
      .padding(horizontal = 8.dp, vertical = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(2.dp)
  ) {
    Icon(
      painterResource(if (mode == PopopxAgentTask.RetentionMode.EPHEMERAL) MR.images.ic_timer else MR.images.ic_lock_filled),
      null,
      Modifier.size(9.dp),
      tint = PopopxMeshInk
    )
    Text(PopopxAgentCopy.retentionBadge(mode), fontSize = 12.sp, color = PopopxMeshInk, maxLines = 1)
  }
}

@Composable
private fun retentionLine(mode: PopopxAgentTask.RetentionMode) {
  Row(
    Modifier
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(PopopxMesh.copy(alpha = 0.12f))
      .padding(horizontal = 8.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(4.dp)
  ) {
    Icon(
      painterResource(if (mode == PopopxAgentTask.RetentionMode.EPHEMERAL) MR.images.ic_timer else MR.images.ic_lock_filled),
      null,
      Modifier.size(12.dp),
      tint = PopopxMeshInk
    )
    Text(
      PopopxAgentCopy.retentionLine(mode),
      fontSize = 13.sp,
      color = PopopxMeshInk
    )
  }
}

@Composable
private fun permissionsBlock(permissions: List<String>) {
  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxCanvas)
      .padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Text(
      generalGetString(MR.strings.agent_task_permissions_requested),
      fontSize = 12.sp,
      color = MaterialTheme.colors.secondary
    )
    permissions.forEach { permission ->
      Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(painterResource(MR.images.ic_shield), null, Modifier.size(14.dp), tint = PopopxBrand)
        Text(permission, fontSize = 15.sp, color = MaterialTheme.colors.onBackground)
      }
    }
  }
}

@Composable
private fun percentBlock(percent: Int) {
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Box(
      Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(PopopxSeparator)
    ) {
      Box(
        Modifier
          .fillMaxWidth(percent.coerceIn(0, 100) / 100f)
          .height(6.dp)
          .clip(CircleShape)
          .background(PopopxBrand)
      )
    }
    Text(
      // The percent sign lives here, not in the resource: the moko build's placeholder scanner rejects a
      // literal "%" in any <string> value, so the value stops at the number.
      String.format(generalGetString(MR.strings.agent_task_progress_format), percent) + "%",
      fontSize = 12.sp,
      color = MaterialTheme.colors.secondary
    )
  }
}

@Composable
private fun stepsBlock(task: PopopxAgentTask, expanded: Boolean, onToggle: () -> Unit) {
  val done = task.steps.count { it.state == PopopxAgentTask.Step.State.DONE }
  val foldable = task.steps.size > 4
  val visible = if (!foldable || expanded) task.steps else task.steps.take(4)
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    visible.forEach { step ->
      val (icon, ink) = when (step.state) {
        PopopxAgentTask.Step.State.PENDING -> MR.images.ic_circle to PopopxLabelHint
        PopopxAgentTask.Step.State.ACTIVE -> MR.images.ic_circle_filled to PopopxBrand
        PopopxAgentTask.Step.State.DONE -> MR.images.ic_check_circle_filled to PopopxSuccessInk
        PopopxAgentTask.Step.State.FAILED -> MR.images.ic_error_filled to MaterialTheme.colors.error
      }
      Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(painterResource(icon), null, Modifier.size(14.dp), tint = ink)
        Text(
          step.label,
          fontSize = 15.sp,
          color = if (step.state == PopopxAgentTask.Step.State.PENDING) MaterialTheme.colors.secondary else MaterialTheme.colors.onBackground
        )
      }
    }
    if (foldable) {
      FoldText(if (expanded) MR.strings.show_less else MR.strings.show_more_steps, onToggle)
    }
    Text(
      String.format(generalGetString(MR.strings.agent_task_steps_format), done, task.steps.size),
      fontSize = 12.sp,
      color = MaterialTheme.colors.secondary
    )
  }
}

@Composable
private fun FoldText(text: dev.icerock.moko.resources.StringResource, onToggle: () -> Unit) {
  Text(
    stringResource(text),
    fontSize = 13.sp,
    fontWeight = FontWeight.Medium,
    color = PopopxBrand,
    modifier = Modifier.clickable(onClick = onToggle)
  )
}

@Composable
private fun choicesBlock(
  task: PopopxAgentTask,
  offersActions: Boolean,
  recorded: String?,
  sending: Boolean,
  choose: (PopopxAgentTask.Choice) -> Unit
) {
  val spent = recorded != null || !task.isActive || !offersActions
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(
      generalGetString(MR.strings.agent_task_choose_one),
      fontSize = 12.sp,
      color = MaterialTheme.colors.secondary
    )
    task.choices.forEach { choice ->
      val shape = RoundedCornerShape(PopopxRadiusControl)
      Surface(
        shape = shape,
        color = PopopxSurface,
        border = BorderStroke(1.dp, PopopxBrand.copy(alpha = if (spent) 0.3f else 0.8f)),
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .clickable(enabled = !spent && !sending) { choose(choice) }
      ) {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
          Text(
            choice.label,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = PopopxBrand.copy(alpha = if (spent) 0.55f else 1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
    }
  }
}

@Composable
private fun resultBlock(result: String) {
  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxCanvas)
      .padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp)
  ) {
    Text(
      generalGetString(MR.strings.agent_task_result),
      fontSize = 12.sp,
      color = MaterialTheme.colors.secondary
    )
    Text(result, fontSize = 15.sp, color = MaterialTheme.colors.onBackground)
  }
}

@Composable
private fun statusLine(task: PopopxAgentTask, sending: Boolean, sendFailed: Boolean, recorded: String?) {
  val text: String
  val icon: ImageResource
  val ink: Color
  when {
    sending -> {
      text = generalGetString(MR.strings.agent_task_sending_answer)
      icon = MR.images.ic_arrow_upward
      ink = MaterialTheme.colors.secondary
    }
    sendFailed -> {
      text = generalGetString(MR.strings.agent_task_send_failed)
      icon = MR.images.ic_warning
      ink = MaterialTheme.colors.error
    }
    recorded != null -> {
      text = PopopxAgentCopy.recordLine(recorded)
      icon = MR.images.ic_check_circle_filled
      ink = PopopxSuccessInk
    }
    task.status == PopopxAgentTask.Status.COMPLETED -> {
      text = PopopxAgentCopy.status(task.status)
      icon = MR.images.ic_check_circle_filled
      ink = PopopxSuccessInk
    }
    task.status == PopopxAgentTask.Status.FAILED -> {
      text = PopopxAgentCopy.status(task.status)
      icon = MR.images.ic_error_filled
      ink = MaterialTheme.colors.error
    }
    task.status == PopopxAgentTask.Status.CANCELLED -> {
      text = PopopxAgentCopy.status(task.status)
      icon = MR.images.ic_do_not_disturb_on
      ink = MaterialTheme.colors.secondary
    }
    else -> return
  }
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    Icon(painterResource(icon), null, Modifier.size(13.dp), tint = ink)
    Text(text, fontSize = 13.sp, color = ink)
  }
}

/**
 * The card's answers, with the node update card's press idiom: equal width, 44dp floor,
 * `radiusControl`, brand fill versus a card face outlined in `labelHint`.
 */
@Composable
private fun AgentActionButton(
  title: String,
  filled: Boolean,
  enabled: Boolean,
  loading: Boolean = false,
  modifier: Modifier = Modifier,
  click: () -> Unit
) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Surface(
    shape = shape,
    color = if (filled) PopopxBrand else PopopxSurface,
    border = if (filled) null else BorderStroke(1.dp, PopopxLabelHint),
    modifier = modifier
      .heightIn(min = 48.dp)
      .clickable(enabled = enabled, onClick = click)
  ) {
    Row(
      Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      if (loading) {
        CircularProgressIndicator(
          modifier = Modifier.size(14.dp),
          strokeWidth = 2.dp,
          color = if (filled) PopopxOnBrand else PopopxBrand
        )
      }
      Text(
        if (loading) generalGetString(MR.strings.loading_signing_sending) else title,
        fontSize = 17.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (filled) PopopxOnBrand else MaterialTheme.colors.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

// MARK: - Wording

/** The card, pill and bar sentences, one table so the three surfaces cannot disagree. */
object PopopxAgentCopy {
  fun spokenPrefix(): String = generalGetString(MR.strings.agent_task_spoken)
  fun zeroRetention(): String = generalGetString(MR.strings.agent_task_zero_retention)
  fun ephemeral(): String = generalGetString(MR.strings.agent_task_ephemeral_retention)
  fun closeAndErase(): String = generalGetString(MR.strings.agent_task_close_and_erase)
  fun awaitingCount(count: Int): String = String.format(generalGetString(MR.strings.agent_task_awaiting_count_format), count)
  fun workingPercent(percent: Int): String =
    String.format(generalGetString(MR.strings.agent_task_working_percent_format), percent) + "%"
  fun working(): String = generalGetString(MR.strings.agent_task_working)
  fun groupRunning(): String = generalGetString(MR.strings.agent_task_group_running)
  fun allSettled(): String = generalGetString(MR.strings.agent_task_all_settled)

  /** The short capsule label for a card that is not drawn under the default policy. */
  fun retentionBadge(mode: PopopxAgentTask.RetentionMode): String =
    if (mode == PopopxAgentTask.RetentionMode.EPHEMERAL) ephemeral() else zeroRetention()

  /** The full sentence under the header — what the mode promises, not just its name. */
  fun retentionLine(mode: PopopxAgentTask.RetentionMode): String =
    generalGetString(
      if (mode == PopopxAgentTask.RetentionMode.EPHEMERAL) {
        MR.strings.agent_task_ephemeral_retention_line
      } else {
        MR.strings.agent_task_zero_retention_line
      }
    )

  fun status(status: PopopxAgentTask.Status): String = when (status) {
    PopopxAgentTask.Status.RUNNING -> generalGetString(MR.strings.agent_task_status_running)
    PopopxAgentTask.Status.AWAITING_APPROVAL -> generalGetString(MR.strings.agent_task_status_awaiting)
    PopopxAgentTask.Status.COMPLETED -> generalGetString(MR.strings.agent_task_status_completed)
    PopopxAgentTask.Status.FAILED -> generalGetString(MR.strings.agent_task_status_failed)
    PopopxAgentTask.Status.CANCELLED -> generalGetString(MR.strings.agent_task_status_cancelled)
  }

  fun recordLine(record: String): String = when (record) {
    PopopxAgentReceiptJournal.CLOSED -> generalGetString(MR.strings.agent_task_closed_erased)
    "approve" -> generalGetString(MR.strings.agent_task_approval_sent)
    "deny" -> generalGetString(MR.strings.agent_task_denial_sent)
    "cancel" -> generalGetString(MR.strings.agent_task_stop_sent)
    else -> generalGetString(MR.strings.agent_task_choice_sent)
  }
}

// MARK: - Status capsule

/**
 * The status capsule the messages home shows for a chat with an agent task: amber `Awaiting approval`, a
 * brand capsule with a breathing dot for `Running…`, green `Completed` — plus the `Zero retention` micro
 * badge beside it when the task claims it. One component for the chat row, the preview and the active bar.
 */
@Composable
fun PopopxAgentStatusPill(task: PopopxAgentTask, showsRetention: Boolean = false) {
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    Row(
      Modifier
        .clip(CircleShape)
        .background(pillFill(task))
        .padding(horizontal = 8.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      if (task.status == PopopxAgentTask.Status.RUNNING) {
        val transition = rememberInfiniteTransition(label = "popopx-agent-breathing")
        val alpha: State<Float> = transition.animateFloat(
          initialValue = 1f,
          targetValue = 0.35f,
          animationSpec = infiniteRepeatable(tween(1100, easing = FastOutSlowInEasing), RepeatMode.Reverse),
          label = "popopx-agent-breathing-alpha"
        )
        Box(
          Modifier
            .size(6.dp)
            .clip(CircleShape)
            .graphicsLayer { this.alpha = alpha.value }
            .background(PopopxBrand)
        )
      }
      Text(PopopxAgentCopy.status(task.status), fontSize = 12.sp, color = pillInk(task), maxLines = 1)
    }
    if (showsRetention && task.retentionMode.showsPrivacyBadge) {
      Row(
        Modifier
          .clip(CircleShape)
          .background(PopopxSeparator)
          .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
      ) {
        Icon(
          painterResource(if (task.retentionMode == PopopxAgentTask.RetentionMode.EPHEMERAL) MR.images.ic_timer else MR.images.ic_lock_filled),
          null,
          Modifier.size(9.dp),
          tint = MaterialTheme.colors.secondary
        )
        Text(PopopxAgentCopy.retentionBadge(task.retentionMode), fontSize = 12.sp, color = MaterialTheme.colors.secondary, maxLines = 1)
      }
    }
  }
}

@Composable
private fun pillFill(task: PopopxAgentTask): Color = when (task.status) {
  PopopxAgentTask.Status.AWAITING_APPROVAL -> PopopxWarningFill
  PopopxAgentTask.Status.RUNNING -> PopopxBrand.copy(alpha = 0.12f)
  PopopxAgentTask.Status.COMPLETED -> PopopxSuccess.copy(alpha = 0.14f)
  PopopxAgentTask.Status.FAILED -> MaterialTheme.colors.error.copy(alpha = 0.12f)
  PopopxAgentTask.Status.CANCELLED -> PopopxSeparator
}

@Composable
private fun pillInk(task: PopopxAgentTask): Color = when (task.status) {
  PopopxAgentTask.Status.AWAITING_APPROVAL -> PopopxWarningInk
  PopopxAgentTask.Status.RUNNING -> PopopxBrand
  PopopxAgentTask.Status.COMPLETED -> PopopxSuccessInk
  PopopxAgentTask.Status.FAILED -> MaterialTheme.colors.error
  PopopxAgentTask.Status.CANCELLED -> MaterialTheme.colors.secondary
}

// MARK: - Derivation

/** One chat with a live agent task, as the messages home needs it. */
data class PopopxAgentChatTask(val chat: Chat, val task: PopopxAgentTask)

/**
 * Derives task state from the chats the model already holds. Both the active-tasks bar and the
 * row pill read through here, so the two places that answer "is this chat busy" cannot disagree
 * about which message counts.
 *
 * The messages list model keeps only the newest preview message per chat (`ChatModel` replaces
 * `chatItems` wholesale on every update), so scanning the preview alone forgets a live card the
 * moment any other message — a signed receipt included — lands behind it. Remember the last
 * parsed live task per chat and fall back to it; keyed by user so profiles cannot collide.
 */
object PopopxAgentTaskScan {
  private val remembered = mutableMapOf<String, PopopxAgentTask>()

  /**
   * The newest task card in a chat: the preview item when it is a card, otherwise the last live
   * task seen in that chat. A finished card clears the memory, so a completed task only shows for
   * as long as its own card is the preview and never lingers behind later messages.
   */
  fun latestTask(chat: Chat): PopopxAgentTask? {
    val items = chat.chatItems
    for (index in items.indices.reversed()) {
      val text = items[index].content.msgContent?.text ?: continue
      if (!text.contains(PopopxAgentTaskWire.MARKER)) continue
      val task = PopopxAgentTaskWire.parseVisibleCard(text) ?: continue
      if (task.isActive) remembered[key(chat)] = task else remembered.remove(key(chat))
      return task
    }
    return remembered[key(chat)]
  }

  /** What the chat row's capsule shows; a failed or cancelled task is not "alive", so it gets none. */
  fun pillTask(chat: Chat): PopopxAgentTask? {
    val task = latestTask(chat) ?: return null
    if (answered(task)) return null
    return when (task.status) {
      PopopxAgentTask.Status.RUNNING,
      PopopxAgentTask.Status.AWAITING_APPROVAL,
      PopopxAgentTask.Status.COMPLETED -> task
      else -> null
    }
  }

  /** Chats with work in flight, in list order, for the bar above the conversations. */
  fun activeTasks(chats: List<Chat>): List<PopopxAgentChatTask> = chats.mapNotNull { chat ->
    val task = latestTask(chat) ?: return@mapNotNull null
    if (!task.isActive || answered(task)) null else PopopxAgentChatTask(chat, task)
  }

  /**
   * An awaiting task the user has already answered is no longer waiting on them, even though the
   * card keeps saying `awaiting_approval` until the agent sends its next update.
   */
  internal fun answered(task: PopopxAgentTask): Boolean =
    task.status == PopopxAgentTask.Status.AWAITING_APPROVAL &&
      PopopxAgentReceiptJournal.record(task.taskId) != null

  /**
   * A closed zero-retention task must stop being redrawable from memory — otherwise the card
   * reappears on the next list update even though its content was erased from disk.
   */
  fun forget(taskId: String) {
    remembered.entries.removeAll { it.value.taskId == taskId }
  }

  private fun key(chat: Chat): String =
    "${ChatModel.currentUser.value?.userId ?: 0L}:${chat.id}"
}

/**
 * The local side of `zero_retention`: when the user confirms a result card, everything this device
 * cached for that task goes.
 *
 * The card itself is a message; erasing the *message* is not this component's call (the transcript
 * belongs to the user, and the sender's copy is the sender's). What the card promised is narrower
 * and fully local: the task-scoped temporary attachments directory, the in-memory scan that would
 * redraw the card from a stale parse, and the "what happened on tap" record. The caller writes
 * `PopopxAgentReceiptJournal.CLOSED` afterwards so the closed state is what history shows.
 */
internal object PopopxAgentRetentionCleanup {
  /** `<tmp>/agent_tasks/<taskId>/` — where a received task card's attachments are unpacked. */
  fun directory(taskId: String): File = File(File(tmpDir, "agent_tasks"), taskId)

  fun close(taskId: String) {
    directory(taskId).deleteRecursively()
    PopopxAgentTaskScan.forget(taskId)
  }
}

// MARK: - Agent task store

/**
 * The task centre's index: the newest agent task of every chat, grouped by what the user can do
 * about it. Running first (work is moving), then awaiting approval (the user's turn), then
 * completed (receipts). Failed and cancelled tasks are not work, so they are not indexed.
 */
data class PopopxAgentTaskIndex(
  val running: List<PopopxAgentChatTask> = emptyList(),
  val awaiting: List<PopopxAgentChatTask> = emptyList(),
  val completed: List<PopopxAgentChatTask> = emptyList(),
) {
  val isEmpty: Boolean get() = running.isEmpty() && awaiting.isEmpty() && completed.isEmpty()
}

/**
 * A separate lightweight store rather than more surface on `ChatModel`: it owns the global task
 * index derived from the chats the model already publishes. The derivation is pure, so the list
 * can call it during composition exactly the way the previous active-only scan was called,
 * without a second copy of task state that could fall out of date.
 */
object PopopxAgentTaskStore {
  fun index(chats: List<Chat>): PopopxAgentTaskIndex {
    val running = mutableListOf<PopopxAgentChatTask>()
    val awaiting = mutableListOf<PopopxAgentChatTask>()
    val completed = mutableListOf<PopopxAgentChatTask>()
    chats.forEach { chat ->
      val task = PopopxAgentTaskScan.latestTask(chat) ?: return@forEach
      val entry = PopopxAgentChatTask(chat, task)
      when (task.status) {
        PopopxAgentTask.Status.RUNNING -> running += entry
        // An answered card is the agent's turn again, not the user's.
        PopopxAgentTask.Status.AWAITING_APPROVAL ->
          if (PopopxAgentTaskScan.answered(task)) running += entry else awaiting += entry
        PopopxAgentTask.Status.COMPLETED -> completed += entry
        else -> Unit
      }
    }
    return PopopxAgentTaskIndex(running, awaiting, completed)
  }
}

// MARK: - Receipt signer and journal

/**
 * Mints one `popopx.agent.receipt.v1` envelope for a tap on an agent card. The seed lives in the eco
 * secret store beside the other device-only secrets, so the emergency wipe removes it with the journal.
 * A seed that cannot be persisted yields no receipt at all: a key that changes every launch would turn
 * "approved" into "unknown signer" with no visible symptom here.
 */
internal object PopopxAgentReceiptSigner {
  private const val ACCOUNT = "agent.receipt.key"
  private const val SEED_BYTES = 32

  fun make(
    taskId: String,
    decision: PopopxAgentReceiptWire.Decision,
    choiceId: String = ""
  ): PopopxAgentReceipt? {
    val seed = seed() ?: return null
    // ISO 8601 UTC at second precision (`2026-11-28T10:00:00Z`) — the shape the wire documents, and the
    // shape `Instant.toString()` prints when the fraction is zero.
    val at = Instant.fromEpochSeconds(Clock.System.now().epochSeconds).toString()
    return PopopxAgentReceiptWire.make(taskId, decision, choiceId, at, seed)
  }

  private fun seed(): ByteArray? {
    PopopxEcoSecrets.read(ACCOUNT)?.takeIf { it.size == SEED_BYTES }?.let { return it }
    val fresh = Random.nextBytes(SEED_BYTES)
    return if (PopopxEcoSecrets.write(fresh, ACCOUNT)) fresh else null
  }
}

/**
 * The one answer per task id, persisted so a card re-read from history shows the same spent state.
 * Values are `approve`, `deny`, or `choose:<id>`; bounded to 200 entries, oldest evicted first (which
 * only makes an ancient card answerable again in the UI — the agent side refuses a second receipt for
 * the same task anyway).
 */
internal object PopopxAgentReceiptJournal {
  private const val ACCOUNT = "agent.receipt.journal"
  private const val LIMIT = 200

  /**
   * Not a receipt: the marker a closed zero-retention card persists in place of one, so the erased
   * state survives relaunch the same way a sent answer does.
   */
  const val CLOSED = "closed"

  fun record(taskId: String): String? = map()[taskId]

  fun put(line: String, taskId: String) {
    val all = LinkedHashMap(map())
    all.remove(taskId)
    all[taskId] = line
    while (all.size > LIMIT) {
      all.remove(all.keys.first())
    }
    val text = all.entries.joinToString("\n") { "${it.key}\t${it.value}" }
    PopopxEcoSecrets.write(text.encodeToByteArray(), ACCOUNT)
  }

  fun line(decision: PopopxAgentReceiptWire.Decision, choiceId: String): String = when (decision) {
    PopopxAgentReceiptWire.Decision.APPROVE -> "approve"
    PopopxAgentReceiptWire.Decision.DENY -> "deny"
    PopopxAgentReceiptWire.Decision.CHOOSE -> "choose:$choiceId"
    PopopxAgentReceiptWire.Decision.CANCEL -> "cancel"
  }

  private fun map(): Map<String, String> {
    val text = PopopxEcoSecrets.read(ACCOUNT)?.decodeToString() ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (line in text.lineSequence()) {
      val tab = line.indexOf('\t')
      if (tab <= 0 || tab == line.length - 1) continue
      result[line.substring(0, tab)] = line.substring(tab + 1)
    }
    return result
  }
}

/** Signs and sends one answer through the single outbound gate. */
object PopopxAgentReceiptResponder {
  suspend fun send(
    taskId: String,
    decision: PopopxAgentReceiptWire.Decision,
    choiceId: String,
    contactId: Long
  ): Boolean {
    val receipt = PopopxAgentReceiptSigner.make(taskId, decision, choiceId) ?: return false
    return PopopxSilentSignalingRouter.shared.sendAgentReceipt(PopopxAgentReceiptWire.wireText(receipt), contactId)
  }
}

// MARK: - Active agent bar

/**
 * The collapsible bar above the conversation list. Collapsed it states the most urgent fact — how many
 * tasks wait on the user, how far the running one has got, or that everything is settled; expanded it is
 * the task centre: every indexed task in three groups, and each row opens that conversation, where the
 * full card offers its buttons. Hidden entirely when the index is empty.
 */
@Composable
fun PopopxActiveAgentBar(index: PopopxAgentTaskIndex, onOpen: (Chat) -> Unit) {
  var expanded by remember { mutableStateOf(false) }
  val shape = RoundedCornerShape(PopopxRadiusCard)
  Column(
    Modifier
      .fillMaxWidth()
      .clip(shape)
      .background(PopopxSurface)
      .border(0.5.dp, PopopxHairlineInner, shape)
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
        .clickable { expanded = !expanded }
        .padding(horizontal = 16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Icon(painterResource(MR.images.ic_bolt_filled), null, Modifier.size(14.dp), tint = PopopxBrand)
      Text(
        summary(index),
        fontSize = 13.sp,
        color = MaterialTheme.colors.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f)
      )
      Icon(
        painterResource(if (expanded) MR.images.ic_arrow_drop_up else MR.images.ic_arrow_drop_down),
        null,
        Modifier.size(18.dp),
        tint = MaterialTheme.colors.secondary
      )
    }
    if (expanded) {
      agentBarGroup(PopopxAgentCopy.groupRunning(), index.running, onOpen)
      agentBarGroup(PopopxAgentCopy.status(PopopxAgentTask.Status.AWAITING_APPROVAL), index.awaiting, onOpen)
      agentBarGroup(PopopxAgentCopy.status(PopopxAgentTask.Status.COMPLETED), index.completed, onOpen)
    }
  }
}

/** One group of the expanded task centre. An empty group draws nothing — a heading over no rows
 * would read as a section that failed to load. */
@Composable
private fun agentBarGroup(title: String, entries: List<PopopxAgentChatTask>, onOpen: (Chat) -> Unit) {
  if (entries.isEmpty()) return
  Divider(color = PopopxSeparator, thickness = 0.5.dp)
  Row(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp)
      .padding(top = 8.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Text(
      title.uppercase(),
      fontSize = 11.sp,
      color = MaterialTheme.colors.secondary,
      maxLines = 1,
      modifier = Modifier.weight(1f)
    )
    Text("${entries.size}", fontSize = 11.sp, color = MaterialTheme.colors.secondary)
  }
  entries.forEach { entry ->
    Row(
      Modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
        .clickable { onOpen(entry.chat) }
        .padding(horizontal = 16.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          entry.chat.chatInfo.displayName,
          fontSize = 13.sp,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        Text(
          entry.task.title,
          fontSize = 12.sp,
          color = MaterialTheme.colors.secondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }
      PopopxAgentStatusPill(entry.task)
      Icon(
        painterResource(MR.images.ic_arrow_forward_ios),
        null,
        Modifier.size(12.dp),
        tint = MaterialTheme.colors.secondary
      )
    }
  }
}

/** One line, most urgent fact first: approvals outrank a percentage, because a task waiting on the user
 * is the only one that cannot finish without them. With nothing in flight the bar still reports the
 * centre is there — it is now the entry to completed receipts too. */
private fun summary(index: PopopxAgentTaskIndex): String {
  val awaiting = index.awaiting.size
  if (awaiting == 1) return PopopxAgentCopy.status(PopopxAgentTask.Status.AWAITING_APPROVAL)
  if (awaiting > 1) return PopopxAgentCopy.awaitingCount(awaiting)
  index.running.firstNotNullOfOrNull { it.task.percent }?.let { return PopopxAgentCopy.workingPercent(it) }
  if (index.running.isNotEmpty()) return PopopxAgentCopy.working()
  return PopopxAgentCopy.allSettled()
}
