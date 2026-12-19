package chat.popopx.common.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.unit.dp
import chat.popopx.common.secure.popopxSecureDuration
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxRadiusSheet
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

// The Android half of the iOS send sheet (`ProfileSendSheet`): the saved draft is shown as "Current profile";
// the two settings below it belong to this send only and are never written back to `manifest.json`. The card
// leaves only after `PopopxProfilePayload.make` accepted it — the same gate the wire would apply.

@Composable
fun PopopxProfileSendSheet(
  onDismiss: () -> Unit,
  onSend: (PopopxProfilePayload) -> Unit,
) {
  var loading by remember { mutableStateOf(true) }
  var manifest by remember { mutableStateOf<PopopxProfileManifest?>(null) }
  var sendMode by remember { mutableStateOf(PopopxProfileSendMode.STANDARD) }
  var ttlSeconds by remember { mutableStateOf(300) }
  var errorText by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(Unit) {
    val draft = withContext(Dispatchers.IO) { PopopxProfileStore.shared.loadEditable() }
    manifest = draft
    if (draft != null) {
      sendMode = draft.sendMode
      ttlSeconds = if (draft.sendMode == PopopxProfileSendMode.EPHEMERAL) draft.ttlSeconds else 300
    }
    loading = false
  }

  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(topStart = PopopxRadiusSheet, topEnd = PopopxRadiusSheet))
      .background(PopopxSurface)
      .padding(horizontal = PopopxSpace.m)
      .padding(top = PopopxSpace.xs, bottom = PopopxSpace.m),
  ) {
    Box(
      Modifier
        .align(Alignment.CenterHorizontally)
        .padding(vertical = PopopxSpace.xs)
        .size(width = 36.dp, height = 4.dp)
        .clip(RoundedCornerShape(2.dp))
        .background(MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary * 0.5f))
    )
    Spacer(Modifier.height(PopopxSpace.xs))
    Text(
      stringResource(MR.strings.profile_send_title),
      style = PopopxTypeScale.title2,
      color = MaterialTheme.colors.onBackground,
    )
    Text(
      stringResource(MR.strings.profile_send_subtitle),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xxs),
    )
    Column(
      Modifier
        .padding(top = PopopxSpace.s)
        .heightIn(max = 320.dp)
        .verticalScroll(rememberScrollState()),
    ) {
      when {
        loading -> Text(
          stringResource(MR.strings.profile_builder_loading),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.padding(vertical = PopopxSpace.s),
        )
        manifest == null -> Text(
          stringResource(MR.strings.profile_send_missing),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.padding(vertical = PopopxSpace.s),
        )
        else -> {
          val current = manifest ?: return@Column
          CurrentProfileSummary(current)
          Spacer(Modifier.height(PopopxSpace.s))
          ThisSendSection(sendMode, ttlSeconds, onMode = { sendMode = it }, onTtl = { ttlSeconds = it })
          if (current.blocks.isEmpty()) {
            Text(
              stringResource(MR.strings.profile_send_empty),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.error,
              modifier = Modifier.padding(top = PopopxSpace.s),
            )
          }
          errorText?.let {
            Text(
              it,
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.error,
              modifier = Modifier.padding(top = PopopxSpace.s),
            )
          }
        }
      }
    }
    Spacer(Modifier.height(PopopxSpace.m))
    PopopxPrimaryButton(
      text = stringResource(MR.strings.profile_send_action),
      icon = MR.images.ic_send,
      enabled = !loading && manifest != null && manifest?.blocks?.isNotEmpty() == true,
      onClick = {
        val current = manifest ?: return@PopopxPrimaryButton
        val updated = current.copy(
          sendMode = sendMode,
          ttlSeconds = if (sendMode == PopopxProfileSendMode.EPHEMERAL) ttlSeconds else 0,
          updatedAt = Clock.System.now().toEpochMilliseconds() / 1_000.0,
        )
        try {
          val payload = PopopxProfilePayload.make(updated)
          onSend(payload)
          onDismiss()
        } catch (e: PopopxProfileException) {
          errorText = String.format(
            generalGetString(MR.strings.profile_send_failed),
            e.error.reasonText(),
          )
        }
      },
    )
    Spacer(Modifier.height(PopopxSpace.xs))
    PopopxSecondaryButton(
      text = stringResource(MR.strings.cancel_verb),
      onClick = onDismiss,
    )
  }
}

@Composable
private fun CurrentProfileSummary(manifest: PopopxProfileManifest) {
  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxFieldSurface)
      .padding(PopopxSpace.s),
  ) {
    Text(
      stringResource(MR.strings.profile_send_current),
      style = PopopxTypeScale.caption,
      color = PopopxLabelHint,
    )
    Text(
      popopxProfileOneLine(manifest.title),
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.padding(top = PopopxSpace.xxs),
    )
    val images = manifest.blocks.count { it is PopopxProfileBlock.Image }
    val videos = manifest.blocks.count { it is PopopxProfileBlock.Video }
    Text(
      String.format(
        generalGetString(MR.strings.profile_send_blocks),
        manifest.blocks.size,
        images,
        videos,
      ),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xxs),
    )
    Text(
      popopxProfileSendModeLabel(manifest.sendMode) + " · " + when (manifest.sendMode) {
        PopopxProfileSendMode.STANDARD -> generalGetString(MR.strings.profile_ttl_none)
        PopopxProfileSendMode.EPHEMERAL -> String.format(
          generalGetString(MR.strings.profile_ttl_counted),
          popopxSecureDuration(manifest.ttlSeconds),
        )
      },
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xxs),
    )
  }
}

@Composable
private fun ThisSendSection(
  sendMode: PopopxProfileSendMode,
  ttlSeconds: Int,
  onMode: (PopopxProfileSendMode) -> Unit,
  onTtl: (Int) -> Unit,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxFieldSurface)
      .padding(PopopxSpace.s),
  ) {
    Text(
      stringResource(MR.strings.profile_send_this_send),
      style = PopopxTypeScale.caption,
      color = PopopxLabelHint,
    )
    Row(
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
      modifier = Modifier.padding(top = PopopxSpace.xs),
    ) {
      PopopxChip(
        text = stringResource(MR.strings.profile_card_label_ephemeral),
        selected = sendMode == PopopxProfileSendMode.EPHEMERAL,
        onClick = { onMode(PopopxProfileSendMode.EPHEMERAL) },
      )
      PopopxChip(
        text = stringResource(MR.strings.profile_card_label_standard),
        selected = sendMode == PopopxProfileSendMode.STANDARD,
        onClick = { onMode(PopopxProfileSendMode.STANDARD) },
      )
    }
    if (sendMode == PopopxProfileSendMode.EPHEMERAL) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
        modifier = Modifier.padding(top = PopopxSpace.xs),
      ) {
        for (option in PopopxProfileLimits.TTL_OPTIONS) {
          PopopxChip(
            text = popopxSecureDuration(option),
            selected = ttlSeconds == option,
            onClick = { onTtl(option) },
          )
        }
      }
    }
  }
}
