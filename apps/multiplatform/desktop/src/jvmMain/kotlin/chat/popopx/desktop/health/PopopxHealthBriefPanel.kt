package chat.popopx.desktop.health

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.Button
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.localai.PopopxHealthBriefComposer
import chat.popopx.common.localai.PopopxLocalAiPortal
import chat.popopx.common.localai.PopopxLocalAiResult
import chat.popopx.common.localai.PopopxLocalAiRoute
import chat.popopx.common.localai.PopopxLocalAiRouteKind
import chat.popopx.common.platform.ColumnWithScrollBarNoAppBar
import chat.popopx.common.platform.rememberDesktopLanguageTag
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch

/**
 * The Me page's health-brief panel: the newest reading the phone synced, the deterministic brief
 * composed from it, and the local model's deeper analysis when the user asks for one.
 *
 * Everything here is read from [PopopxHealthBriefStore]; the analysis is one [PopopxLocalAiPortal]
 * call whose route is shown next to the text, so an extraction is never passed off as a model run.
 */
@Composable
fun PopopxHealthBriefPanel(close: (() -> Unit)? = null) {
  val chinese = rememberDesktopLanguageTag().startsWith("zh")
  val latest = PopopxHealthBriefStore.latest
  val analysis = PopopxHealthBriefStore.analysisFor(latest?.day)
  val scope = rememberCoroutineScope()
  var running by remember { mutableStateOf(false) }
  var lastRun by remember { mutableStateOf<PopopxLocalAiResult?>(null) }

  ColumnWithScrollBarNoAppBar(Modifier.fillMaxSize().padding(2.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(stringResource(MR.strings.local_ai_health_title), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
      Spacer(Modifier.weight(1f))
      if (close != null) {
        TextButton(onClick = close) { Text(stringResource(MR.strings.pecs_close), fontSize = 12.sp) }
      }
    }
    Spacer(Modifier.height(6.dp))
    Text(
      stringResource(MR.strings.local_ai_health_privacy),
      fontSize = 11.sp,
      color = desktopSecondaryInk(),
    )
    Spacer(Modifier.height(12.dp))
    if (latest == null) {
      Text(stringResource(MR.strings.local_ai_health_empty), fontSize = 12.sp, color = desktopSecondaryInk())
      return@ColumnWithScrollBarNoAppBar
    }

    Column(Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)) {
      HealthRow(stringResource(MR.strings.local_ai_health_day), latest.day)
      latest.steps?.let { HealthRow(stringResource(MR.strings.local_ai_health_steps), it.toString()) }
      latest.restingHeartRate?.let { HealthRow(stringResource(MR.strings.local_ai_health_hr), "$it bpm") }
      latest.sleepMinutes?.let {
        HealthRow(stringResource(MR.strings.local_ai_health_sleep), PopopxHealthBriefComposer.sleepText(it, chinese))
      }
    }
    Spacer(Modifier.height(12.dp))

    val brief = PopopxHealthBriefComposer.compose(latest, chinese)
    Text(brief, fontSize = 13.sp, lineHeight = 19.sp)
    Spacer(Modifier.height(16.dp))

    val shown = lastRun ?: analysis?.let {
      PopopxLocalAiResult(it.text, routeFromStored(it.routeKind, it.routeLabel))
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      Button(
        onClick = {
          if (running) return@Button
          running = true
          scope.launch {
            val result = PopopxLocalAiPortal.analyzeHealth(brief, latest, chinese)
            PopopxHealthBriefStore.recordAnalysis(latest.day, result)
            lastRun = result
            running = false
          }
        },
        enabled = !running,
      ) {
        Text(stringResource(MR.strings.local_ai_health_analyze), fontSize = 12.sp)
      }
      if (running) {
        CircularProgressIndicator(Modifier.width(16.dp).height(16.dp), strokeWidth = 2.dp)
        Text(stringResource(MR.strings.local_ai_health_analyzing), fontSize = 11.sp, color = desktopSecondaryInk())
      }
    }
    if (shown != null) {
      Spacer(Modifier.height(12.dp))
      Text(routeText(shown.route), fontSize = 11.sp, color = desktopSecondaryInk())
      Spacer(Modifier.height(6.dp))
      Text(shown.text, fontSize = 13.sp, lineHeight = 19.sp)
    }
    Spacer(Modifier.height(20.dp))
    OutlinedButton(onClick = { PopopxHealthBriefStore.clear() }) {
      Text(stringResource(MR.strings.local_ai_health_clear), fontSize = 12.sp)
    }
  }
}

@Composable
private fun HealthRow(label: String, value: String) {
  Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
    Text(label, fontSize = 12.sp, color = desktopSecondaryInk(), modifier = Modifier.weight(1f))
    Text(value, fontSize = 12.sp, fontWeight = FontWeight.Medium)
  }
}

private fun routeFromStored(kind: String, label: String): PopopxLocalAiRoute {
  val parsed = runCatching { PopopxLocalAiRouteKind.valueOf(kind) }.getOrDefault(PopopxLocalAiRouteKind.Extractive)
  return PopopxLocalAiRoute(parsed, label)
}

private fun routeText(route: PopopxLocalAiRoute): String = when (route.kind) {
  PopopxLocalAiRouteKind.Ollama -> generalGetString(MR.strings.local_ai_route_ollama).format(route.label)
  PopopxLocalAiRouteKind.Builtin -> generalGetString(MR.strings.local_ai_route_builtin).format(route.label)
  PopopxLocalAiRouteKind.Extractive -> generalGetString(MR.strings.local_ai_route_extractive)
}
