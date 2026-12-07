package chat.popopx.common.localai

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.ColumnWithScrollBarNoAppBar
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

/**
 * 「本地隐私摘要」 — the dialog the chat overflow menu opens.
 *
 * It reads the already-loaded items of the one chat the user is in, bounds them with
 * [PopopxLocalAiPrompts.window], and asks [PopopxLocalAiPortal] for a summary. The route line is not
 * decoration: it says which engine actually answered, so a user who installed no model sees
 * 「离线提取」 rather than believing an INT4 model ran.
 */
@Composable
fun PopopxLocalAiSummaryView(messages: List<String>) {
  val chinese = Locale.current.language.startsWith("zh")
  val window = remember(messages) { PopopxLocalAiPrompts.window(messages) }
  var result by remember(window) { mutableStateOf<PopopxLocalAiResult?>(null) }

  LaunchedEffect(window) {
    result = PopopxLocalAiPortal.summarizeChat(window, chinese)
  }

  ColumnWithScrollBarNoAppBar(Modifier.fillMaxSize()) {
    Column(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp)
        .padding(top = 8.dp, bottom = 24.dp)
    ) {
      Text(
        stringResource(MR.strings.local_ai_summary_title),
        style = PopopxTypeScale.headline,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface
      )
      Spacer(Modifier.height(4.dp))
      Text(
        stringResource(MR.strings.local_ai_summary_note),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f)
      )
      Spacer(Modifier.height(16.dp))
      val current = result
      if (current == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
          Spacer(Modifier.width(10.dp))
          Text(
            stringResource(MR.strings.local_ai_summary_running),
            style = PopopxTypeScale.body,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f)
          )
        }
      } else {
        Text(
          routeLabel(current.route),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
          modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .padding(vertical = 2.dp)
        )
        Spacer(Modifier.height(10.dp))
        Text(
          current.text,
          style = PopopxTypeScale.body,
          color = MaterialTheme.colors.onSurface
        )
        if (current.truncated) {
          Spacer(Modifier.height(10.dp))
          Text(
            stringResource(MR.strings.local_ai_summary_truncated),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f)
          )
        }
      }
    }
  }
}

private fun routeLabel(route: PopopxLocalAiRoute): String = when (route.kind) {
  PopopxLocalAiRouteKind.Ollama -> generalGetString(MR.strings.local_ai_route_ollama).format(route.label)
  PopopxLocalAiRouteKind.Builtin -> generalGetString(MR.strings.local_ai_route_builtin).format(route.label)
  PopopxLocalAiRouteKind.Extractive -> generalGetString(MR.strings.local_ai_route_extractive)
}
