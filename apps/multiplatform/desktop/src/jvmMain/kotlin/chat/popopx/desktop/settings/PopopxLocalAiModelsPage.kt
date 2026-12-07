package chat.popopx.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.Button
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.localai.PopopxLocalModelCatalog
import chat.popopx.common.platform.ColumnWithScrollBarNoAppBar
import chat.popopx.desktop.localai.PopopxLocalAiManager
import chat.popopx.desktop.localai.PopopxLocalAiStatus
import chat.popopx.desktop.localai.PopopxModelUiState
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The built-in-model manager: engine status on top, one card per pinned model below with
 * download / cancel / verify / uninstall. Installs are resumable and digest-gated by
 * [chat.popopx.desktop.localai.PopopxModelInstaller]; this page only renders
 * [PopopxLocalAiManager]'s state.
 */
@Composable
fun PopopxLocalAiModelsPage() {
  var status by remember { mutableStateOf<PopopxLocalAiStatus?>(null) }
  LaunchedEffect(Unit) {
    status = withContext(Dispatchers.IO) { PopopxLocalAiManager.status() }
  }

  ColumnWithScrollBarNoAppBar(Modifier.fillMaxSize().padding(2.dp)) {
    Text(stringResource(MR.strings.local_ai_models_title), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
    Spacer(Modifier.height(6.dp))
    Text(stringResource(MR.strings.local_ai_models_note), fontSize = 11.sp, color = desktopSecondaryInk())
    Spacer(Modifier.height(12.dp))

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
    Spacer(Modifier.height(16.dp))

    PopopxLocalModelCatalog.all.forEach { model ->
      ModelCard(model)
      Spacer(Modifier.height(12.dp))
    }

    Text(stringResource(MR.strings.local_ai_privacy), fontSize = 10.sp, color = desktopSecondaryInk())
  }
}

private val MaterialError = androidx.compose.ui.graphics.Color(0xFFFF453A)

@Composable
private fun ModelCard(model: PopopxLocalModel) {
  val state = PopopxLocalAiManager.stateOf(model)
  Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(model.displayName, fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.weight(1f))
      Text(
        PopopxLocalModelCatalog.formatBytes(model.totalBytes),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
    }
    Text(model.parameters, fontSize = 10.sp, color = desktopSecondaryInk())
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
        Text(state.reason, fontSize = 10.sp, color = desktopSecondaryInk())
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
