package chat.popopx.common.views.usersettings.networkAndServers

import SectionBottomSpacer
import SectionCustomFooter
import SectionDividerSpaced
import SectionItemView
import SectionTextFooter
import SectionView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import chat.popopx.common.ui.components.POPOPX_ASYNC_ACTION_TIMEOUT_MS
import chat.popopx.common.ui.theme.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import chat.popopx.common.model.ServerAddress.Companion.parseServerAddress
import chat.popopx.common.views.helpers.*
import chat.popopx.common.model.*
import chat.popopx.common.network.PopopxRelayProbe
import chat.popopx.common.platform.*
import chat.popopx.common.views.usersettings.SettingsActionItem
import chat.popopx.res.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun ModalData.YourServersView(
  userServers: MutableState<List<UserOperatorServers>>,
  serverErrors: MutableState<List<UserServersError>>,
  serverWarnings: MutableState<List<UserServersWarning>>,
  operatorIndex: Int,
  rhId: Long?
) {
  val testing = remember { mutableStateOf(false) }
  var revealServers by remember { mutableStateOf(false) }
  // The last relay latency round, held here so every SMP row and the re-test row read one answer
  // rather than each starting a probe. PopopxRelayLatency keeps at most one round in flight, so two
  // screens opened at once cannot double-probe the same relays.
  val latencyProbes = remember { stateGetOrPut("latencyProbes") { emptyMap<String, PopopxRelayProbe>() } }
  val latencyProbing = remember { stateGetOrPut("latencyProbing") { false } }
  val currentUser = remember { chatModel.currentUser }.value
  val scope = rememberCoroutineScope()

  LaunchedEffect(userServers) {
    snapshotFlow { userServers.value }
      .collect { updatedServers ->
        validateServers_(rhId = rhId, userServersToValidate = updatedServers, serverErrors = serverErrors, serverWarnings = serverWarnings)
      }
  }

  Box {
    ColumnWithScrollBar {
      AppBarTitle(stringResource(MR.strings.your_servers))
      PopopxRevealRow(revealed = revealServers, onToggle = { revealServers = !revealServers })
      YourServersViewLayout(
        scope,
        userServers,
        serverErrors,
        serverWarnings,
        operatorIndex,
        navigateToProtocolView = { serverIndex, server, protocol ->
          navigateToProtocolView(userServers, serverErrors, serverWarnings, operatorIndex, rhId, serverIndex, server, protocol)
        },
        currentUser,
        rhId,
        testing,
        latencyProbes,
        latencyProbing,
        revealServers
      )
    }

    if (testing.value) {
      DefaultProgressView(null)
    }
  }
}

@Composable
fun YourServersViewLayout(
  scope: CoroutineScope,
  userServers: MutableState<List<UserOperatorServers>>,
  serverErrors: MutableState<List<UserServersError>>,
  serverWarnings: MutableState<List<UserServersWarning>>,
  operatorIndex: Int,
  navigateToProtocolView: (Int, UserServer, ServerProtocol) -> Unit,
  currentUser: User?,
  rhId: Long?,
  testing: MutableState<Boolean>,
  latencyProbes: MutableState<Map<String, PopopxRelayProbe>>,
  latencyProbing: MutableState<Boolean>,
  revealServers: Boolean = false
) {
  val duplicateHosts = findDuplicateHosts(serverErrors.value)

  Column {
    if (userServers.value[operatorIndex].chatRelays.any { !it.deleted }) {
      val duplicateRelayAddresses = findDuplicateRelayAddresses(serverErrors.value)
      SectionView(generalGetString(MR.strings.chat_relays)) {
        userServers.value[operatorIndex].chatRelays.forEachIndexed { i, relay ->
          if (relay.deleted) return@forEachIndexed
          ChatRelayViewLink(relay, duplicateRelayAddresses, revealed = revealServers) {
            navigateToChatRelayView(userServers, serverErrors, serverWarnings, operatorIndex, i, relay, rhId)
          }
        }
      }
      SectionTextFooter(generalGetString(MR.strings.chat_relays_forward_messages_in_channels))
    }

    if (userServers.value[operatorIndex].smpServers.any { !it.deleted }) {
      SectionDividerSpaced()
      SectionView(generalGetString(MR.strings.message_servers)) {
        userServers.value[operatorIndex].smpServers.forEachIndexed { i, server  ->
          if (server.deleted) return@forEachIndexed
          SectionItemView({ navigateToProtocolView(i, server, ServerProtocol.SMP) }) {
            ProtocolServerViewLink(
              srv = server,
              serverProtocol = ServerProtocol.SMP,
              duplicateHosts = duplicateHosts,
              probes = latencyProbes.value,
              revealed = revealServers
            )
          }
        }
      }
      val smpErr = globalSMPServersError(serverErrors.value)
      if (smpErr != null) {
        SectionCustomFooter {
          ServersErrorFooter(smpErr)
        }
      } else {
        SectionTextFooter(
          remember(currentUser?.displayName) {
            buildAnnotatedString {
              append(generalGetString(MR.strings.smp_servers_per_user) + " ")
              withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                append(currentUser?.displayName ?: "")
              }
              append(".")
            }
          }
        )
      }
    }

    if (userServers.value[operatorIndex].xftpServers.any { !it.deleted }) {
      SectionDividerSpaced()
      SectionView(generalGetString(MR.strings.media_and_file_servers)) {
        userServers.value[operatorIndex].xftpServers.forEachIndexed { i, server ->
          if (server.deleted) return@forEachIndexed
          SectionItemView({ navigateToProtocolView(i, server, ServerProtocol.XFTP) }) {
            ProtocolServerViewLink(
              srv = server,
              serverProtocol = ServerProtocol.XFTP,
              duplicateHosts = duplicateHosts,
              revealed = revealServers
            )
          }
        }
      }
      val xftpErr = globalXFTPServersError(serverErrors.value)
      if (xftpErr != null) {
        SectionCustomFooter {
          ServersErrorFooter(xftpErr)
        }
      } else {
        SectionTextFooter(
          remember(currentUser?.displayName) {
            buildAnnotatedString {
              append(generalGetString(MR.strings.xftp_servers_per_user) + " ")
              withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                append(currentUser?.displayName ?: "")
              }
              append(".")
            }
          }
        )
      }
    }

    if (
      userServers.value[operatorIndex].smpServers.any { !it.deleted } ||
      userServers.value[operatorIndex].xftpServers.any { !it.deleted } ||
      userServers.value[operatorIndex].chatRelays.any { !it.deleted }
      ) {
      SectionDividerSpaced()
    }

    SectionView {
      SettingsActionItem(
        painterResource(MR.images.ic_add),
        stringResource(MR.strings.smp_servers_add),
        click = { showAddServerDialog(scope, userServers, serverErrors, serverWarnings, rhId) },
        disabled = testing.value,
        textColor = if (testing.value) MaterialTheme.colors.secondary else MaterialTheme.colors.primary,
        iconColor = if (testing.value) MaterialTheme.colors.secondary else MaterialTheme.colors.primary
      )
    }
    globalServersErrors(serverErrors.value).forEach { err ->
      SectionCustomFooter {
        ServersErrorFooter(err)
      }
    }
    globalServersWarnings(serverWarnings.value).forEach { warn ->
      SectionCustomFooter {
        ServersWarningFooter(warn)
      }
    }
    SectionDividerSpaced()

    SectionView {
      TestServersButton(
        testing = testing,
        smpServers = userServers.value[operatorIndex].smpServers,
        xftpServers = userServers.value[operatorIndex].xftpServers,
        chatRelays = userServers.value[operatorIndex].chatRelays,
        onUpdate = { p, l ->
          when (p) {
            ServerProtocol.XFTP -> userServers.value = userServers.value.toMutableList().apply {
              this[operatorIndex] = this[operatorIndex].copy(
                xftpServers = l
              )
            }

            ServerProtocol.SMP -> userServers.value = userServers.value.toMutableList().apply {
              this[operatorIndex] = this[operatorIndex].copy(
                smpServers = l
              )
            }
          }
        },
        onUpdateRelays = { relays ->
          userServers.value = userServers.value.toMutableList().apply {
            this[operatorIndex] = this[operatorIndex].copy(
              chatRelays = relays
            )
          }
        }
      )

      RelayLatencyRow(
        smpServers = userServers.value[operatorIndex].smpServers,
        probes = latencyProbes,
        probing = latencyProbing
      )

      HowToButton()
    }
    SectionBottomSpacer()
  }
}

@Composable
fun TestServersButton(
  smpServers: List<UserServer>,
  xftpServers: List<UserServer>,
  chatRelays: List<UserChatRelay> = emptyList(),
  testing: MutableState<Boolean>,
  onUpdate: (ServerProtocol, List<UserServer>) -> Unit,
  onUpdateRelays: ((List<UserChatRelay>) -> Unit)? = null
) {
  val scope = rememberCoroutineScope()
  val disabled = derivedStateOf {
    (smpServers.none { it.enabled } && xftpServers.none { it.enabled } && chatRelays.filter { !it.deleted }.none { it.enabled }) || testing.value
  }

  SectionItemView(
    {
      // The row's disable follows the tap by a frame; claim synchronously so a same-frame
      // second tap cannot start a second scan, and release on every exit including a failing
      // probe. The 15 s ceiling releases the UI even if a server hangs.
      if (!testing.value) {
        testing.value = true
        scope.launch {
          try {
            withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
              testServers(smpServers, xftpServers, chatRelays, chatModel, onUpdate, onUpdateRelays)
            }
          } finally {
            testing.value = false
          }
        }
      }
    },
    disabled = disabled.value
  ) {
    Text(stringResource(MR.strings.smp_servers_test_servers), color = if (!disabled.value) MaterialTheme.colors.onBackground else MaterialTheme.colors.secondary)
  }
}

fun showAddServerDialog(
  scope: CoroutineScope,
  userServers: MutableState<List<UserOperatorServers>>,
  serverErrors: MutableState<List<UserServersError>>,
  serverWarnings: MutableState<List<UserServersWarning>>,
  rhId: Long?
) {
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = generalGetString(MR.strings.smp_servers_add),
    buttons = {
      Column {
        SectionItemView({
          AlertManager.shared.hideAlert()
          ModalManager.start.showCustomModal { close ->
            NewServerView(userServers, serverErrors, serverWarnings, rhId, close)
          }
        }) {
          Text(stringResource(MR.strings.smp_servers_enter_manually), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
        if (appPlatform.isAndroid) {
          SectionItemView({
            AlertManager.shared.hideAlert()
            ModalManager.start.showModalCloseable { close ->
              ScanProtocolServer(rhId) { server ->
                addServer(
                  scope,
                  server,
                  userServers,
                  serverErrors,
                  serverWarnings,
                  rhId,
                  close = close
                )
              }
            }
          }
          ) {
            Text(stringResource(MR.strings.smp_servers_scan_qr), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
          }
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
          ModalManager.start.showCustomModal { close ->
            NewChatRelayView(userServers, serverErrors, serverWarnings, rhId, close)
          }
        }) {
          Text(stringResource(MR.strings.chat_relay), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
      }
    }
  )
}

@Composable
fun ProtocolServerViewLink(
  serverProtocol: ServerProtocol,
  srv: UserServer,
  duplicateHosts: Set<String>,
  // null = this screen has no latency view for the row (the operator screens, xftp). An empty map is
  // different: it means there are no readings, which is what a closed proxy gate looks like, and the
  // row must still say 不可测 rather than say nothing.
  probes: Map<String, PopopxRelayProbe>? = null,
  revealed: Boolean = false
) {
  val address = parseServerAddress(srv.server)
  when {
    address == null || !address.valid || address.serverProtocol != serverProtocol || address.hostnames.any { it in duplicateHosts } -> InvalidServer()
    !srv.enabled -> Icon(painterResource(MR.images.ic_do_not_disturb_on), null, tint = MaterialTheme.colors.secondary)
    else -> ShowTestStatus(srv)
  }
  Spacer(Modifier.padding(horizontal = 4.dp))
  val text = popopxSettingsServerDisplay(srv.server, revealed)
  if (srv.enabled) {
    Text(text, color = MaterialTheme.colors.onBackground, maxLines = 1, style = TextStyle(textDirection = TextDirection.Ltr))
  } else {
    Text(text, maxLines = 1, color = MaterialTheme.colors.secondary, style = TextStyle(textDirection = TextDirection.Ltr))
  }
  // Only SMP rows carry a latency badge: the probe is defined on the SMP relay, and an xftp or relay
  // row showing a green pill would be a reading measured somewhere else.
  if (serverProtocol == ServerProtocol.SMP && probes != null) {
    val latency = relayLatency(srv.server, probes, enabled = srv.enabled, probingAllowed = relayLatencyProbingAllowed())
    if (latency != null) {
      Spacer(Modifier.padding(horizontal = 4.dp))
      RelayLatencyBadge(latency)
    }
  }
}

@Composable
private fun HowToButton() {
  SettingsActionItem(
    painterResource(MR.images.ic_info),
    stringResource(MR.strings.how_to_use_your_servers),
    { showPopopxLocalInfoAlert(PopopxLocalInfoTopic.SERVER_GUIDE) },
    textColor = MaterialTheme.colors.primary,
    iconColor = MaterialTheme.colors.primary
  )
}

@Composable
fun InvalidServer() {
  Icon(painterResource(MR.images.ic_error), null, tint = MaterialTheme.colors.error)
}

private suspend fun testServers(
  smpServers: List<UserServer>,
  xftpServers: List<UserServer>,
  chatRelays: List<UserChatRelay>,
  m: ChatModel,
  onUpdate: (ServerProtocol, List<UserServer>) -> Unit,
  onUpdateRelays: ((List<UserChatRelay>) -> Unit)?
) {
  val relaysResetStatus = resetRelayTestStatus(chatRelays)
  onUpdateRelays?.invoke(relaysResetStatus)
  val smpResetStatus = resetTestStatus(smpServers)
  onUpdate(ServerProtocol.SMP, smpResetStatus)
  val xftpResetStatus = resetTestStatus(xftpServers)
  onUpdate(ServerProtocol.XFTP, xftpResetStatus)
  val relayFailures = runRelaysTest(relaysResetStatus) { onUpdateRelays?.invoke(it) }
  val smpFailures = runServersTest(smpResetStatus, m) { onUpdate(ServerProtocol.SMP, it) }
  val xftpFailures = runServersTest(xftpResetStatus, m) { onUpdate(ServerProtocol.XFTP, it) }
  val failures = mutableListOf<String>()
  failures += relayFailures.map { (name, f) -> "$name: ${f.localizedDescription}" }
  failures += smpFailures.map { (srv, f) -> "$srv: ${f.localizedDescription}" }
  failures += xftpFailures.map { (srv, f) -> "$srv: ${f.localizedDescription}" }
  if (failures.isNotEmpty()) {
    val msg = failures.joinToString("\n")
    AlertManager.shared.showAlertMsg(
      title = generalGetString(MR.strings.smp_servers_test_failed),
      text = popopxSanitizeUserFacingText(generalGetString(MR.strings.smp_servers_test_some_failed) + "\n" + msg)
    )
  }
}

private fun resetTestStatus(servers: List<UserServer>): List<UserServer> {
  val copy = ArrayList(servers)
  for ((index, server) in servers.withIndex()) {
    if (server.enabled) {
      copy.removeAt(index)
      copy.add(index, server.copy(tested = null))
    }
  }
  return copy
}

private suspend fun runServersTest(servers: List<UserServer>, m: ChatModel, onUpdated: (List<UserServer>) -> Unit): Map<String, ProtocolTestFailure> {
  val fs: MutableMap<String, ProtocolTestFailure> = mutableMapOf()
  val updatedServers = ArrayList<UserServer>(servers)
  for ((index, server) in servers.withIndex()) {
    if (server.enabled) {
      interruptIfCancelled()
      val (updatedServer, f) = testServerConnection(server, m)
      updatedServers.removeAt(index)
      updatedServers.add(index, updatedServer)
      // toList() is important. Otherwise, Compose will not redraw the screen after first update
      onUpdated(updatedServers.toList())
      if (f != null) {
        fs[serverHostname(updatedServer.server)] = f
      }
    }
  }
  return fs
}

private fun resetRelayTestStatus(relays: List<UserChatRelay>): List<UserChatRelay> {
  val copy = ArrayList(relays)
  for ((index, relay) in relays.withIndex()) {
    if (relay.enabled && !relay.deleted) {
      copy.removeAt(index)
      copy.add(index, relay.copy(tested = null))
    }
  }
  return copy
}

private suspend fun runRelaysTest(relays: List<UserChatRelay>, onUpdated: (List<UserChatRelay>) -> Unit): Map<String, RelayTestFailure> {
  val fs: MutableMap<String, RelayTestFailure> = mutableMapOf()
  val updatedRelays = ArrayList<UserChatRelay>(relays)
  for ((index, relay) in relays.withIndex()) {
    if (relay.enabled && !relay.deleted) {
      interruptIfCancelled()
      val relayState = mutableStateOf(relay)
      val f = testRelayConnection(relayState)
      updatedRelays.removeAt(index)
      updatedRelays.add(index, relayState.value)
      onUpdated(updatedRelays.toList())
      if (f != null) {
        val name = relayState.value.displayName.ifEmpty { relayState.value.domains.firstOrNull() ?: relayState.value.address }
        fs[name] = f
      }
    }
  }
  return fs
}

fun deleteXFTPServer(
  userServers: MutableState<List<UserOperatorServers>>,
  operatorServersIndex: Int,
  serverIndex: Int
) {
  val serverIsSaved = userServers.value[operatorServersIndex].xftpServers[serverIndex].serverId != null

  if (serverIsSaved) {
    userServers.value = userServers.value.toMutableList().apply {
      this[operatorServersIndex] = this[operatorServersIndex].copy(
        xftpServers = this[operatorServersIndex].xftpServers.toMutableList().apply {
          this[serverIndex] = this[serverIndex].copy(deleted = true)
        }
      )
    }
  } else {
    userServers.value = userServers.value.toMutableList().apply {
      this[operatorServersIndex] = this[operatorServersIndex].copy(
        xftpServers = this[operatorServersIndex].xftpServers.toMutableList().apply {
          this.removeAt(serverIndex)
        }
      )
    }
  }
}

fun deleteSMPServer(
  userServers: MutableState<List<UserOperatorServers>>,
  operatorServersIndex: Int,
  serverIndex: Int
) {
  val serverIsSaved = userServers.value[operatorServersIndex].smpServers[serverIndex].serverId != null

  if (serverIsSaved) {
    userServers.value = userServers.value.toMutableList().apply {
      this[operatorServersIndex] = this[operatorServersIndex].copy(
        smpServers = this[operatorServersIndex].smpServers.toMutableList().apply {
          this[serverIndex] = this[serverIndex].copy(deleted = true)
        }
      )
    }
  } else {
    userServers.value = userServers.value.toMutableList().apply {
      this[operatorServersIndex] = this[operatorServersIndex].copy(
        smpServers = this[operatorServersIndex].smpServers.toMutableList().apply {
          this.removeAt(serverIndex)
        }
      )
    }
  }
}

fun deleteChatRelay(
  userServers: MutableState<List<UserOperatorServers>>,
  operatorServersIndex: Int,
  relayIndex: Int
) {
  val relay = userServers.value[operatorServersIndex].chatRelays[relayIndex]
  if (relay.chatRelayId == null) {
    userServers.value = userServers.value.toMutableList().apply {
      this[operatorServersIndex] = this[operatorServersIndex].copy(
        chatRelays = this[operatorServersIndex].chatRelays.toMutableList().apply {
          this.removeAt(relayIndex)
        }
      )
    }
  } else {
    userServers.value = userServers.value.toMutableList().apply {
      this[operatorServersIndex] = this[operatorServersIndex].copy(
        chatRelays = this[operatorServersIndex].chatRelays.toMutableList().apply {
          this[relayIndex] = this[relayIndex].copy(deleted = true)
        }
      )
    }
  }
}
