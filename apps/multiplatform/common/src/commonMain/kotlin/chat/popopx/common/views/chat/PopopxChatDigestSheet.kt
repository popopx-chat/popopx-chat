package chat.popopx.common.views.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.AlertDialog
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.localai.PopopxLocalAIPrompts
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.MsgContent
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.commerce.popopxCommerceSummary
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * The offline summary of the conversation currently open behind this sheet: the rules tier
 * extracts a deterministic excerpt first (so there is always an answer while the model thinks),
 * and the MNN tier — when a model is installed and allowed by the memory gate — replaces it with
 * a written summary. Everything is read from [chatsCtx]'s loaded items and computed on this
 * phone; nothing here touches the network.
 */
@Composable
fun PopopxChatDigestSheet(chatsCtx: ChatModel.ChatsContext, close: () -> Unit) {
  val items = chatsCtx.chatItems.value
  val lines = items.mapNotNull { item ->
    if (item.isLiveDummy) return@mapNotNull null
    val content = item.content.msgContent
    if (content is MsgContent.MCText) {
      (popopxCommerceSummary(item.text) ?: item.text.trim()).takeIf { it.isNotEmpty() }
    } else null
  }
  val localeTag = remember { Locale.getDefault().toLanguageTag() }
  var answer by remember { mutableStateOf<String?>(null) }
  var running by remember { mutableStateOf(true) }

  LaunchedEffect(lines.size) {
    if (lines.size < 2) {
      answer = null
      running = false
      return@LaunchedEffect
    }
    running = true
    answer = withContext(Dispatchers.IO) {
      PopopxAIRuntime.chatDigest(lines.joinToString("\n"), localeTag)
    }
    running = false
  }

  val rulesDraft = PopopxLocalAIPrompts.extractiveDigest(lines)

  AlertDialog(
    onDismissRequest = close,
    title = { Text(stringResource(MR.strings.chat_summary_title), style = PopopxTypeScale.headline) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
        when {
          lines.size < 2 -> Text(
            stringResource(MR.strings.chat_summary_empty),
            style = PopopxTypeScale.callout,
          )
          answer != null -> {
            Text(answer!!, style = PopopxTypeScale.callout)
            Text(
              stringResource(MR.strings.chat_summary_model_note),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          }
          else -> {
            for (line in rulesDraft) {
              Text("• $line", style = PopopxTypeScale.callout)
            }
            if (running) {
              LinearProgressIndicator(Modifier.fillMaxWidth())
              Text(
                stringResource(MR.strings.chat_summary_generating),
                style = PopopxTypeScale.caption,
                color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
              )
            } else {
              Text(
                stringResource(MR.strings.chat_summary_rules_note),
                style = PopopxTypeScale.caption,
                color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
              )
            }
          }
        }
        Text(
          stringResource(MR.strings.chat_summary_local_note),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.55f),
        )
      }
    },
    confirmButton = {
      TextButton(onClick = close) {
        Text(stringResource(MR.strings.chat_summary_close))
      }
    },
  )
}
