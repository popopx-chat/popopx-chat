package chat.popopx.common.views.cabin

import androidx.compose.foundation.layout.*
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxMeshGroup
import chat.popopx.common.mesh.PopopxMeshGroupEvent
import chat.popopx.common.mesh.PopopxMeshGroupMember
import chat.popopx.common.mesh.PopopxMeshGroupMessage
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshSendFailure
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.shareText
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPickerRow
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.newchat.PopopxCardActionRow
import chat.popopx.common.views.newchat.QRCode
import chat.popopx.common.views.newchat.QRCodeScanner
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

fun showPopopxCabinGroups() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxCabinGroupsView(close)
  }
}

@Composable
private fun PopopxCabinGroupsView(close: () -> Unit) {
  val store = PopopxCabinStore.shared
  val fuse = PopopxMeshKillSwitch.shared
  val uiScope = rememberCoroutineScope()

  val enabled by fuse.isEnabled.collectAsState()
  val groups by store.groups.collectAsState()
  val allMessages by store.groupMessages.collectAsState()
  val clipboard = LocalClipboardManager.current

  var selectedId by remember { mutableStateOf<String?>(null) }
  val nameDraft = remember { mutableStateOf(TextFieldValue("")) }
  val draft = remember { mutableStateOf(TextFieldValue("")) }
  var credential by remember { mutableStateOf<String?>(null) }
  var credentialFor by remember { mutableStateOf<PopopxMeshGroup?>(null) }
  var scanning by remember { mutableStateOf(false) }
  var candidates by remember { mutableStateOf<List<PopopxMeshGroupMember>>(emptyList()) }
  var sending by remember { mutableStateOf(false) }
  var failure by remember { mutableStateOf<PopopxMeshSendFailure?>(null) }
  var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

  LaunchedEffect(Unit) {
    fuse.engine()?.let { store.seed(it) }
    while (true) {
      delay(2_000)
      nowMillis = System.currentTimeMillis()
      fuse.engine()?.let { runCatching { store.seed(it) } }
    }
  }

  LaunchedEffect(selectedId, groups) {
    val id = selectedId ?: groups.firstOrNull()?.idHex?.also { selectedId = it }
    val engine = fuse.engine()
    candidates = if (id != null && engine != null) {
      runCatching { engine.invitableMeshGroupPeers(id) }.getOrDefault(emptyList())
    } else emptyList()
  }

  val selected = groups.firstOrNull { it.idHex == selectedId } ?: groups.firstOrNull()
  val messages = selected?.let { allMessages[it.idHex].orEmpty() }.orEmpty()
  val localKey = remember { mutableStateOf("") }
  LaunchedEffect(selected, enabled) {
    localKey.value = fuse.engine()?.localMeshPublicKeyHex ?: ""
  }

  if (scanning) {
    QRCodeScanner(showQRCodeScanner = remember { mutableStateOf(true) }, showFailureAlert = false) { raw ->
      val engine = fuse.engine()
      val ok = engine != null && runCatching { engine.importMeshGroupCredential(raw) }.getOrDefault(false)
      if (ok) {
        fuse.engine()?.let { runCatching { store.seed(it) } }
        showToast(generalGetString(MR.strings.cabin_groups_credential_imported))
        scanning = false
      } else {
        showToast(generalGetString(MR.strings.cabin_groups_credential_invalid))
      }
      ok
    }
  }

  AppBarTitle(stringResource(MR.strings.cabin_groups_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 48.dp),
      verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
      Text(
        stringResource(MR.strings.cabin_groups_footnote),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )

      PopopxSection(title = stringResource(MR.strings.cabin_groups_create_title)) {
        DefaultBasicTextField(
          modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
          state = nameDraft,
          placeholder = { Text(stringResource(MR.strings.cabin_groups_new_placeholder)) },
          onValueChange = { nameDraft.value = it },
        )
        PopopxPrimaryButton(
          text = stringResource(MR.strings.cabin_groups_create),
          modifier = Modifier.fillMaxWidth(),
          enabled = enabled && nameDraft.value.text.isNotBlank(),
          onClick = {
            val engine = fuse.engine() ?: return@PopopxPrimaryButton
            uiScope.launch {
              runCatching { engine.createMeshGroup(nameDraft.value.text) }
                .onSuccess { created ->
                  nameDraft.value = TextFieldValue("")
                  selectedId = created.idHex
                }
                .onFailure { showToast(generalGetString(MR.strings.cabin_groups_action_failed)) }
            }
          },
        )
      }

      PopopxSection(
        title = stringResource(MR.strings.cabin_groups_list_title, groups.size),
      ) {
        if (groups.isEmpty()) {
          Text(
            stringResource(MR.strings.cabin_groups_empty),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        } else {
          groups.forEachIndexed { index, group ->
            PopopxPickerRow(
              label = group.name,
              value = stringResource(MR.strings.cabin_groups_member_count, group.memberCount),
              icon = MR.images.ic_group_filled,
              onClick = {
                selectedId = group.idHex
                credential = null
                credentialFor = null
              },
              tint = PopopxMesh,
            )
            if (index < groups.size - 1) PopopxDivider()
          }
        }
        PopopxDivider()
        PopopxSecondaryButton(
          text = stringResource(MR.strings.cabin_groups_credential_scan),
          modifier = Modifier.fillMaxWidth(),
          enabled = enabled,
          onClick = { scanning = true },
        )
      }

      if (selected != null) {
        val isCreator = selected.isCreator(localKey.value)
        PopopxSection(
          title = selected.name,
          footnote = stringResource(MR.strings.cabin_groups_epoch, selected.epoch),
        ) {
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PopopxSecondaryButton(
              text = stringResource(MR.strings.cabin_groups_credential_show),
              modifier = Modifier.weight(1f),
              onClick = {
                uiScope.launch {
                  val token = fuse.engine()?.let { runCatching { it.meshGroupCredential(selected.idHex) }.getOrNull() }
                  if (token == null) {
                    showToast(generalGetString(MR.strings.cabin_groups_action_failed))
                  } else {
                    credential = token
                    credentialFor = selected
                  }
                }
              },
            )
            if (isCreator) {
              PopopxSecondaryButton(
                text = stringResource(MR.strings.cabin_groups_invite_title),
                modifier = Modifier.weight(1f),
                onClick = {
                  selectedId = selected.idHex
                  uiScope.launch {
                    candidates = fuse.engine()?.let { runCatching { it.invitableMeshGroupPeers(selected.idHex) }.getOrDefault(emptyList()) }.orEmpty()
                  }
                },
              )
            }
          }
          if (selected.members.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            selected.members.forEach { member ->
              Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Column(Modifier.weight(1f)) {
                  Text(
                    member.nickname.ifEmpty { member.meshPublicKeyHex.take(8) } +
                      if (selected.isCreator(member.meshPublicKeyHex)) " · " + stringResource(MR.strings.cabin_groups_creator_badge) else "",
                    style = PopopxTypeScale.body,
                  )
                  Text(
                    member.fingerprint,
                    style = PopopxTypeScale.caption,
                    color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
                  )
                }
                if (isCreator && member.meshPublicKeyHex != localKey.value) {
                  PopopxSecondaryButton(
                    text = stringResource(MR.strings.cabin_groups_member_remove),
                    onClick = {
                      uiScope.launch {
                        runCatching { fuse.engine()?.removeMeshGroupMember(selected.idHex, member.meshPublicKeyHex) }
                          .onFailure { showToast(generalGetString(MR.strings.cabin_groups_action_failed)) }
                      }
                    },
                  )
                }
              }
            }
          }
          if (isCreator && candidates.isNotEmpty()) {
            PopopxDivider()
            Text(
              stringResource(MR.strings.cabin_groups_invite_candidates),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
            candidates.forEach { candidate ->
              Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Column(Modifier.weight(1f)) {
                  Text(candidate.nickname.ifEmpty { candidate.meshPublicKeyHex.take(8) }, style = PopopxTypeScale.body)
                  Text(candidate.fingerprint, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary))
                }
                PopopxSecondaryButton(
                  text = stringResource(MR.strings.cabin_groups_invite_action),
                  onClick = {
                    uiScope.launch {
                      runCatching { fuse.engine()?.inviteMeshGroupMember(selected.idHex, candidate.meshPublicKeyHex) }
                        .onSuccess {
                          candidates = fuse.engine()?.let { runCatching { it.invitableMeshGroupPeers(selected.idHex) }.getOrDefault(emptyList()) }.orEmpty()
                        }
                        .onFailure { showToast(generalGetString(MR.strings.cabin_groups_action_failed)) }
                    }
                  },
                )
              }
            }
          }
        }

        if (credential != null && credentialFor?.idHex == selected.idHex) {
          PopopxSection(title = stringResource(MR.strings.cabin_groups_credential_title)) {
            QRCode(credential!!, small = false, withLogo = false)
            PopopxCardActionRow(credential!!)
            PopopxSecondaryButton(
              text = stringResource(MR.strings.cabin_close),
              modifier = Modifier.fillMaxWidth(),
              onClick = { credential = null; credentialFor = null },
            )
          }
        }

        PopopxSection(
          title = stringResource(MR.strings.cabin_groups_timeline_title),
        ) {
          if (messages.isEmpty()) {
            Text(
              stringResource(MR.strings.cabin_groups_timeline_empty),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            )
          } else {
            messages.forEach { message ->
              GroupMessageRow(message, nowMillis)
            }
          }
          failure?.let { reason ->
            Text(
              cabinFailureWords(reason),
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.error,
            )
          }
          CabinSendRow(
            value = draft,
            fieldLabel = stringResource(MR.strings.cabin_groups_composer_field),
            placeholder = stringResource(MR.strings.cabin_groups_composer_placeholder),
            action = stringResource(MR.strings.cabin_groups_send),
            enabled = enabled && draft.value.text.isNotBlank() && !sending,
            actionIcon = MR.images.ic_send,
            onSubmit = {
              val text = draft.value.text.trim()
              if (text.isEmpty() || sending) return@CabinSendRow
              val engine = fuse.engine() ?: return@CabinSendRow
              sending = true
              uiScope.launch {
                try {
                  draft.value = TextFieldValue("")
                  engine.sendMeshGroupMessage(selected.idHex, text)
                  failure = null
                } catch (e: Throwable) {
                  val error = e as? chat.popopx.common.mesh.PopopxMeshSendError
                  failure = error?.failure ?: PopopxMeshSendFailure.NoLinkToPeer
                  if (error?.failure is PopopxMeshSendFailure.PendingForward) failure = null
                  if (error == null) showToast(generalGetString(MR.strings.cabin_groups_action_failed))
                } finally {
                  sending = false
                }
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
private fun GroupMessageRow(message: PopopxMeshGroupMessage, nowMillis: Long) {
  Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        message.senderNickname.ifEmpty { message.senderMeshPublicKeyHex.take(8) },
        style = PopopxTypeScale.caption,
        color = PopopxMesh,
        modifier = Modifier.weight(1f),
      )
      Text(
        cabinSince(message.sentAtMillis, nowMillis),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }
    Spacer(Modifier.height(2.dp))
    Text(message.text, style = PopopxTypeScale.body)
  }
}
