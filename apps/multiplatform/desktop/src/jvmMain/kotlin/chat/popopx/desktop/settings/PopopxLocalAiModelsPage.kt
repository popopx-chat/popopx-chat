package chat.popopx.desktop.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.Button
import androidx.compose.material.Icon
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.autoreply.PopopxAutoReplySettings
import chat.popopx.common.autoreply.popopxAutoReplyModeLabel
import chat.popopx.common.localai.PopopxLocalAiSummaryView
import chat.popopx.common.localai.PopopxLocalAiTier
import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.localai.PopopxLocalModelBadge
import chat.popopx.common.localai.PopopxLocalModelCatalog
import chat.popopx.common.model.ChatPagination
import chat.popopx.common.platform.ColumnWithScrollBarNoAppBar
import chat.popopx.common.platform.chatModel
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.localai.showPopopxAutoReplySettings
import chat.popopx.common.views.tabs.popopxLocalAiTierLabel
import chat.popopx.desktop.health.PopopxHealthBriefPanel
import chat.popopx.desktop.localai.PopopxLocalAiManager
import chat.popopx.desktop.localai.PopopxLocalAiPreference
import chat.popopx.desktop.localai.PopopxLocalAiSettings
import chat.popopx.desktop.localai.PopopxLocalAiStatus
import chat.popopx.desktop.localai.PopopxModelInstallFailure
import chat.popopx.desktop.localai.PopopxModelUiState
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The on-device AI engine panel: the active inference tier with a re-probe, the preferred-tier
 * selector, the built-in model manager, and the two local-summary entries (health brief, chat
 * summary). Opened from the Discover card and from Settings; [close] is null on the Settings route,
 * where the panel replaces itself when an entry opens another modal.
 */
@Composable
fun PopopxLocalAiModelsPage(close: (() -> Unit)? = null) {
  var status by remember { mutableStateOf<PopopxLocalAiStatus?>(null) }
  var tier by remember { mutableStateOf<PopopxLocalAiTier?>(null) }
  var probeTick by remember { mutableStateOf(0) }
  LaunchedEffect(probeTick) {
    tier = null
    val (probedStatus, probedTier) = withContext(Dispatchers.IO) {
      PopopxLocalAiManager.status() to PopopxLocalAiManager.activeTier()
    }
    status = probedStatus
    tier = probedTier
  }

  ColumnWithScrollBarNoAppBar(Modifier.fillMaxSize().padding(2.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(stringResource(MR.strings.local_ai_portal_title), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
      Spacer(Modifier.weight(1f))
      if (close != null) {
        TextButton(onClick = close) { Text(stringResource(MR.strings.pecs_close), fontSize = 12.sp) }
      }
    }
    Spacer(Modifier.height(6.dp))
    Text(stringResource(MR.strings.local_ai_settings_note), fontSize = 11.sp, color = desktopSecondaryInk())
    Spacer(Modifier.height(12.dp))

    TierPanel(tier = tier, onRefresh = { probeTick += 1 })
    Spacer(Modifier.height(12.dp))

    PreferencePanel()
    Spacer(Modifier.height(16.dp))

    Text(stringResource(MR.strings.local_ai_summaries_section), fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Spacer(Modifier.height(6.dp))
    SummariesPanel(close)
    Spacer(Modifier.height(16.dp))

    Text(stringResource(MR.strings.local_ai_models_title), fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Spacer(Modifier.height(4.dp))
    Text(stringResource(MR.strings.local_ai_models_note), fontSize = 11.sp, color = desktopSecondaryInk())
    Spacer(Modifier.height(10.dp))

    EnginePanel(status)

    PopopxLocalModelCatalog.all.forEach { model ->
      ModelCard(model)
      Spacer(Modifier.height(12.dp))
    }

    AutoReplyEntry()
    Spacer(Modifier.height(12.dp))

    Text(stringResource(MR.strings.local_ai_privacy), fontSize = 10.sp, color = desktopSecondaryInk())
  }
}

private val MaterialError = androidx.compose.ui.graphics.Color(0xFFFF453A)

/** The tier that would answer the next request, with the re-probe action. */
@Composable
private fun TierPanel(tier: PopopxLocalAiTier?, onRefresh: () -> Unit) {
  Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(
        if (tier == null) {
          stringResource(MR.strings.local_ai_tier_checking)
        } else {
          stringResource(MR.strings.local_ai_tier_current_format, stringResource(popopxLocalAiTierLabel(tier)))
        },
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.weight(1f),
      )
      TextButton(onClick = onRefresh) { Text(stringResource(MR.strings.local_ai_refresh_action), fontSize = 12.sp) }
    }
  }
}

/** Preference for the inference tier; the router reads the same singleton on every request. */
@Composable
private fun PreferencePanel() {
  Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
    Text(stringResource(MR.strings.local_ai_preference_section), fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Spacer(Modifier.height(6.dp))
    PopopxLocalAiPreference.entries.forEach { option ->
      PreferenceRow(
        label = when (option) {
          PopopxLocalAiPreference.AUTO -> stringResource(MR.strings.local_ai_preference_auto)
          PopopxLocalAiPreference.BUILTIN_FIRST -> stringResource(MR.strings.local_ai_preference_builtin)
          PopopxLocalAiPreference.RULES_ONLY -> stringResource(MR.strings.local_ai_preference_rules)
        },
        selected = PopopxLocalAiSettings.preference == option,
        onClick = { PopopxLocalAiSettings.update(option) },
      )
    }
    Spacer(Modifier.height(4.dp))
    Text(stringResource(MR.strings.local_ai_preference_note), fontSize = 10.sp, color = desktopSecondaryInk())
  }
}

@Composable
private fun PreferenceRow(label: String, selected: Boolean, onClick: () -> Unit) {
  Row(
    Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
      .clickable { onClick() }.padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier.size(15.dp).clip(CircleShape)
        .border(1.5.dp, if (selected) PopopxBrand else desktopSecondaryInk(), CircleShape),
      contentAlignment = Alignment.Center,
    ) {
      if (selected) Box(Modifier.size(7.dp).clip(CircleShape).background(PopopxBrand))
    }
    Spacer(Modifier.width(10.dp))
    Text(label, fontSize = 12.sp)
  }
}

/**
 * The two local-summary entries. Both replace this panel with the target modal (close-then-open is
 * the modal manager's documented sequence); a failed or empty chat load reports in the row itself.
 */
@Composable
private fun SummariesPanel(close: (() -> Unit)?) {
  val scope = rememberCoroutineScope()
  var summaryBusy by remember { mutableStateOf(false) }
  var summaryFailed by remember { mutableStateOf(false) }
  val latestChat = chatModel.chats.value.firstOrNull()

  Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
    EntryRow(
      title = stringResource(MR.strings.local_ai_health_title),
      note = stringResource(MR.strings.local_ai_health_entry_note),
    ) {
      if (close != null) close() else ModalManager.start.closeModals()
      ModalManager.start.showModalCloseable(cardScreen = true) { c -> PopopxHealthBriefPanel(c) }
    }
    Spacer(Modifier.height(10.dp))
    val summaryNote = when {
      summaryBusy -> stringResource(MR.strings.local_ai_summary_loading)
      summaryFailed -> stringResource(MR.strings.local_ai_summary_failed)
      latestChat == null -> stringResource(MR.strings.local_ai_summary_entry_empty)
      else -> stringResource(MR.strings.local_ai_summary_entry_note_format, latestChat.chatInfo.chatViewName)
    }
    EntryRow(title = stringResource(MR.strings.local_ai_summary_title), note = summaryNote) {
      val target = latestChat ?: return@EntryRow
      if (summaryBusy) return@EntryRow
      summaryBusy = true
      summaryFailed = false
      scope.launch {
        val texts = withContext(Dispatchers.IO) {
          runCatching {
            val info = target.chatInfo
            chatModel.controller.apiGetChat(
              target.remoteHostId, info.chatType, info.apiId, scope = null, contentTag = null,
              ChatPagination.Last(ChatPagination.INITIAL_COUNT), "",
            )?.first?.chatItems.orEmpty()
              .filter { it.meta.itemDeleted == null && it.content.msgContent != null }
              .map { it.text }
              .filter { it.isNotBlank() }
          }.getOrNull()
        }
        summaryBusy = false
        if (texts.isNullOrEmpty()) {
          summaryFailed = true
          return@launch
        }
        if (close != null) close() else ModalManager.start.closeModals()
        ModalManager.start.showModalCloseable(cardScreen = true) { _ -> PopopxLocalAiSummaryView(texts) }
      }
    }
  }
}

@Composable
private fun EntryRow(title: String, note: String, onClick: () -> Unit) {
  Row(
    Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
      .clickable { onClick() }.padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Text(title, fontWeight = FontWeight.Medium, fontSize = 13.sp)
      Text(note, fontSize = 11.sp, color = desktopSecondaryInk())
    }
    Icon(
      painterResource(MR.images.ic_chevron_right),
      null,
      Modifier.size(14.dp),
      tint = desktopSecondaryInk(),
    )
  }
}

/** Engine wiring status: Ollama probe result and whether the MNN library loaded. */
@Composable
private fun EnginePanel(status: PopopxLocalAiStatus?) {
  Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
    val current = status
    if (current == null) {
      Text(stringResource(MR.strings.local_ai_engine_probing), fontSize = 12.sp, color = desktopSecondaryInk())
    } else {
      Text(
        when {
          !current.ollama.running -> stringResource(MR.strings.local_ai_engine_ollama_off)
          current.ollama.models.isEmpty() -> stringResource(MR.strings.local_ai_engine_ollama_empty)
          else -> stringResource(MR.strings.local_ai_engine_ollama_on, current.ollama.models.joinToString(", "))
        },
        fontSize = 12.sp,
      )
      Spacer(Modifier.height(6.dp))
      Text(
        current.mnnLibraryError?.let { stringResource(MR.strings.local_ai_engine_mnn_error, it) }
          ?: stringResource(MR.strings.local_ai_engine_mnn_ok),
        fontSize = 12.sp,
        color = if (current.mnnLibraryError == null) desktopSecondaryInk() else MaterialError,
      )
    }
  }
  Spacer(Modifier.height(12.dp))
}

/** Typed download failures, mirroring the iOS taxonomy: network, HTTP status, disk, integrity, write. */
@Composable
private fun failureText(cause: PopopxModelInstallFailure): String = when (cause) {
  PopopxModelInstallFailure.Network -> stringResource(MR.strings.local_ai_failure_network)
  is PopopxModelInstallFailure.Http -> stringResource(MR.strings.local_ai_failure_http, cause.status)
  PopopxModelInstallFailure.NotEnoughSpace -> stringResource(MR.strings.local_ai_failure_disk)
  PopopxModelInstallFailure.Integrity -> stringResource(MR.strings.local_ai_failure_integrity)
  PopopxModelInstallFailure.SaveFailed -> stringResource(MR.strings.local_ai_failure_write)
  PopopxModelInstallFailure.Unexpected -> stringResource(MR.strings.local_ai_failure_unexpected)
}

/** The auto-reply entry the Android engines page hosts; the Mac page hosts the same one. */
@Composable
private fun AutoReplyEntry() {
  Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
    Text(stringResource(MR.strings.autoreply_title), fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Spacer(Modifier.height(6.dp))
    Row(
      Modifier.fillMaxWidth().clickable { showPopopxAutoReplySettings() },
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        stringResource(MR.strings.autoreply_entry_note),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
        modifier = Modifier.weight(1f),
      )
      Spacer(Modifier.width(8.dp))
      Text(
        stringResource(popopxAutoReplyModeLabel(PopopxAutoReplySettings.config.mode)),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
    }
  }
}

@Composable
private fun ModelCard(model: PopopxLocalModel) {
  val state = PopopxLocalAiManager.stateOf(model)
  Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
        Text(model.displayName, fontWeight = FontWeight.Medium, fontSize = 13.sp)
        model.badge?.let { badge ->
          Spacer(Modifier.width(8.dp))
          BadgeChip(badge)
        }
      }
      Text(
        model.sizeLabel ?: PopopxLocalModelCatalog.formatBytes(model.totalBytes),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
    }
    Text(model.parameters, fontSize = 10.sp, color = desktopSecondaryInk())
    model.badge?.let { badge ->
      Spacer(Modifier.height(2.dp))
      Text(badgeNote(badge), fontSize = 10.sp, color = desktopSecondaryInk())
    }
    Spacer(Modifier.height(10.dp))
    when (state) {
      PopopxModelUiState.NotInstalled -> {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          Text(stringResource(MR.strings.local_ai_model_not_installed), fontSize = 11.sp, color = desktopSecondaryInk())
          Button(onClick = { PopopxLocalAiManager.install(model) }) {
            Text(stringResource(MR.strings.local_ai_model_download), fontSize = 12.sp)
          }
        }
      }
      is PopopxModelUiState.Downloading -> {
        val fraction = if (state.total > 0) (state.received.toFloat() / state.total).coerceIn(0f, 1f) else 0f
        LinearProgressIndicator(progress = fraction, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            "${PopopxLocalModelCatalog.formatBytes(state.received)} / ${PopopxLocalModelCatalog.formatBytes(state.total)} · ${(fraction * 100).toInt()}%",
            fontSize = 11.sp,
            color = desktopSecondaryInk(),
            modifier = Modifier.weight(1f),
          )
          TextButton(onClick = { PopopxLocalAiManager.cancel(model) }) {
            Text(stringResource(MR.strings.local_ai_model_cancel), fontSize = 12.sp)
          }
        }
      }
      PopopxModelUiState.Verifying -> {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          androidx.compose.material.CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
          Text(stringResource(MR.strings.local_ai_model_verifying), fontSize = 11.sp, color = desktopSecondaryInk())
        }
      }
      PopopxModelUiState.Installed -> {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(stringResource(MR.strings.local_ai_model_installed), fontSize = 11.sp, color = desktopSecondaryInk())
          Spacer(Modifier.weight(1f))
          OutlinedButton(onClick = { PopopxLocalAiManager.verify(model) }) {
            Text(stringResource(MR.strings.local_ai_model_verify), fontSize = 12.sp)
          }
          TextButton(onClick = { PopopxLocalAiManager.uninstall(model) }) {
            Text(stringResource(MR.strings.local_ai_model_uninstall), fontSize = 12.sp)
          }
        }
      }
      is PopopxModelUiState.Failed -> {
        Text(stringResource(MR.strings.local_ai_model_failed), fontSize = 11.sp, color = MaterialError)
        Text(failureText(state.cause), fontSize = 10.sp, color = desktopSecondaryInk())
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Button(onClick = { PopopxLocalAiManager.install(model) }) {
            Text(stringResource(MR.strings.local_ai_model_download), fontSize = 12.sp)
          }
          TextButton(onClick = { PopopxLocalAiManager.uninstall(model) }) {
            Text(stringResource(MR.strings.local_ai_model_uninstall), fontSize = 12.sp)
          }
        }
      }
    }
  }
}

/** The localized recommendation chip next to a model name; the copy lives in `MR.strings`. */
@Composable
private fun BadgeChip(badge: PopopxLocalModelBadge) {
  val label = when (badge) {
    PopopxLocalModelBadge.FASTEST_LIGHTWEIGHT -> stringResource(MR.strings.local_ai_model_badge_fast_lightweight)
  }
  Box(
    Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
      .background(PopopxBrand.copy(alpha = 0.16f))
      .padding(horizontal = 6.dp, vertical = 2.dp),
  ) {
    Text(label, fontSize = 9.sp, color = PopopxBrand, fontWeight = FontWeight.Medium)
  }
}

/** The one-line description under the parameters line for a badge-carrying model. */
@Composable
private fun badgeNote(badge: PopopxLocalModelBadge): String = when (badge) {
  PopopxLocalModelBadge.FASTEST_LIGHTWEIGHT -> stringResource(MR.strings.local_ai_model_pocket_note)
}
