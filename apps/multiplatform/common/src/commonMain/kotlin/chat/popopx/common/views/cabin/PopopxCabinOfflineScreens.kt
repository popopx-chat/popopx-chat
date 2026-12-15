package chat.popopx.common.views.cabin

import androidx.compose.foundation.layout.*
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxMeshContactBinding
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxPendingForwardInfo
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

fun showPopopxCabinBindings() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxCabinBindingsView(close)
  }
}

@Composable
private fun PopopxCabinBindingsView(close: () -> Unit) {
  val store = PopopxCabinStore.shared
  val fuse = PopopxMeshKillSwitch.shared
  val uiScope = rememberCoroutineScope()
  val bindings by store.bindings.collectAsState()
  val peers by store.peers.collectAsState()
  var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
  var editingKey by remember { mutableStateOf<String?>(null) }
  val editDraft = remember { mutableStateOf(TextFieldValue("")) }

  LaunchedEffect(Unit) {
    fuse.engine()?.let { runCatching { store.seed(it) } }
    while (true) {
      delay(2_000)
      nowMillis = System.currentTimeMillis()
      fuse.engine()?.let { runCatching { store.seed(it) } }
    }
  }

  AppBarTitle(stringResource(MR.strings.cabin_bindings_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 48.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Text(
        stringResource(MR.strings.cabin_bindings_footnote),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      if (bindings.isEmpty()) {
        PopopxSection(title = stringResource(MR.strings.cabin_bindings_title)) {
          Text(
            stringResource(MR.strings.cabin_bindings_empty),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
      } else {
        bindings.forEach { binding ->
          val live = peers.firstOrNull { it.meshPublicKey?.let { key -> key.joinToString("") { "%02x".format(it) } } == binding.meshPublicKeyHex }
          val lastSeen = maxOf(binding.lastSeenAtMillis, live?.lastSeenAtMillis ?: 0L)
          PopopxSection(
            title = binding.nickname.ifEmpty { binding.fingerprint },
            footnote = stringResource(
              MR.strings.cabin_bindings_last_seen,
              cabinSince(lastSeen, nowMillis),
            ),
          ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
              Column(Modifier.weight(1f)) {
                Text(stringResource(MR.strings.cabin_bindings_fingerprint), style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary))
                Text(binding.fingerprint, style = PopopxTypeScale.metric)
                Spacer(Modifier.height(4.dp))
                Text(
                  stringResource(MR.strings.cabin_bindings_trust) + ": " +
                    stringResource(
                      if (binding.trustState == PopopxMeshContactBinding.TRUST_VERIFIED) MR.strings.cabin_bindings_trust_verified
                      else MR.strings.cabin_bindings_trust_pending
                    ),
                  style = PopopxTypeScale.subheadline,
                  color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
                )
              }
              if (live != null) {
                Text(
                  stringResource(MR.strings.cabin_bindings_online),
                  style = PopopxTypeScale.caption,
                  color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
                )
              }
            }
            Spacer(Modifier.height(8.dp))
            if (editingKey == binding.meshPublicKeyHex) {
              DefaultBasicTextField(
                modifier = Modifier.fillMaxWidth(),
                state = editDraft,
                placeholder = { Text(stringResource(MR.strings.cabin_bindings_rename_hint)) },
                onValueChange = { editDraft.value = it },
              )
              Spacer(Modifier.height(6.dp))
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopopxPrimaryButton(
                  text = stringResource(MR.strings.cabin_bindings_rename_save),
                  modifier = Modifier.weight(1f),
                  onClick = {
                    val name = editDraft.value.text.trim()
                    if (name.isEmpty()) return@PopopxPrimaryButton
                    uiScope.launch {
                      val ok = fuse.engine()?.renameBoundContact(binding.meshPublicKeyHex, name) == true
                      if (ok) {
                        editingKey = null
                        fuse.engine()?.let { runCatching { store.seed(it) } }
                        showToast(generalGetString(MR.strings.cabin_bindings_saved))
                      }
                    }
                  },
                )
                PopopxSecondaryButton(
                  text = stringResource(MR.strings.cabin_close),
                  modifier = Modifier.weight(1f),
                  onClick = { editingKey = null },
                )
              }
            } else {
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PopopxSecondaryButton(
                  text = stringResource(MR.strings.cabin_bindings_rename),
                  modifier = Modifier.weight(1f),
                  onClick = {
                    editingKey = binding.meshPublicKeyHex
                    editDraft.value = TextFieldValue(binding.nickname)
                  },
                )
                PopopxSecondaryButton(
                  text = stringResource(MR.strings.cabin_bindings_unbind),
                  modifier = Modifier.weight(1f),
                  onClick = {
                    AlertManager.shared.showAlertDialog(
                      title = generalGetString(MR.strings.cabin_bindings_unbind_confirm_title),
                      text = generalGetString(MR.strings.cabin_bindings_unbind_confirm),
                      confirmText = generalGetString(MR.strings.cabin_bindings_unbind),
                      destructive = true,
                      onConfirm = {
                        uiScope.launch {
                          fuse.engine()?.unbindOfflineContact(binding.meshPublicKeyHex)
                          fuse.engine()?.let { runCatching { store.seed(it) } }
                        }
                      },
                    )
                  },
                )
              }
            }
          }
        }
      }
      PopopxSecondaryButton(
        text = stringResource(MR.strings.cabin_close),
        modifier = Modifier.fillMaxWidth(),
        onClick = close,
      )
    }
  }
}

fun showPopopxCabinQueue() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxCabinQueueView(close)
  }
}

@Composable
private fun PopopxCabinQueueView(close: () -> Unit) {
  val store = PopopxCabinStore.shared
  val fuse = PopopxMeshKillSwitch.shared
  val uiScope = rememberCoroutineScope()
  val entries by store.pendingForwardEntries.collectAsState()
  var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

  LaunchedEffect(Unit) {
    fuse.engine()?.let { runCatching { store.seed(it) } }
    while (true) {
      delay(1_000)
      nowMillis = System.currentTimeMillis()
      fuse.engine()?.let { runCatching { store.seed(it) } }
    }
  }

  AppBarTitle(stringResource(MR.strings.cabin_queue_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 48.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Text(
        stringResource(MR.strings.cabin_queue_footnote),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      if (entries.isEmpty()) {
        PopopxSection(title = stringResource(MR.strings.cabin_queue_title)) {
          Text(
            stringResource(MR.strings.cabin_queue_empty),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
      } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          PopopxPrimaryButton(
            text = stringResource(MR.strings.cabin_queue_flush),
            modifier = Modifier.weight(1f),
            onClick = {
              uiScope.launch {
                fuse.engine()?.flushPendingForwardsNow()
                fuse.engine()?.let { runCatching { store.seed(it) } }
              }
            },
          )
          PopopxSecondaryButton(
            text = stringResource(MR.strings.cabin_queue_discard_all),
            modifier = Modifier.weight(1f),
            onClick = {
              AlertManager.shared.showAlertDialog(
                title = generalGetString(MR.strings.cabin_queue_discard_all),
                text = generalGetString(MR.strings.cabin_queue_discard_all_confirm),
                confirmText = generalGetString(MR.strings.cabin_queue_discard_all),
                destructive = true,
                onConfirm = {
                  uiScope.launch {
                    fuse.engine()?.discardAllPendingForwards()
                    fuse.engine()?.let { runCatching { store.seed(it) } }
                  }
                },
              )
            },
          )
        }
        entries.forEach { entry ->
          QueueEntryCard(
            entry = entry,
            nowMillis = nowMillis,
            onDiscard = {
              uiScope.launch {
                fuse.engine()?.discardPendingForward(entry.messageId)
                fuse.engine()?.let { runCatching { store.seed(it) } }
              }
            },
          )
        }
      }
      PopopxSecondaryButton(
        text = stringResource(MR.strings.cabin_close),
        modifier = Modifier.fillMaxWidth(),
        onClick = close,
      )
    }
  }
}

@Composable
private fun QueueEntryCard(entry: PopopxPendingForwardInfo, nowMillis: Long, onDiscard: () -> Unit) {
  val target = entry.groupName
    ?: entry.peerMeshPublicKeyHex
    ?: entry.recipientPeerIDHex
    ?: stringResource(MR.strings.cabin_queue_broadcast_target)
  PopopxSection(
    title = stringResource(
      when (entry.kind) {
        "group" -> MR.strings.cabin_queue_kind_group
        "direct" -> MR.strings.cabin_queue_kind_direct
        "groupState" -> MR.strings.cabin_queue_kind_group_state
        else -> MR.strings.cabin_queue_kind_broadcast
      }
    ),
    footnote = stringResource(MR.strings.cabin_queue_queued, cabinSince(entry.queuedAtMillis, nowMillis)),
  ) {
    Text(stringResource(MR.strings.cabin_queue_target, target), style = PopopxTypeScale.body)
    Spacer(Modifier.height(2.dp))
    Text(
      stringResource(MR.strings.cabin_queue_meta, entry.attempts, entry.payloadBytes),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Spacer(Modifier.height(8.dp))
    PopopxSecondaryButton(
      text = stringResource(MR.strings.cabin_queue_discard),
      modifier = Modifier.fillMaxWidth(),
      onClick = onDiscard,
    )
  }
}
