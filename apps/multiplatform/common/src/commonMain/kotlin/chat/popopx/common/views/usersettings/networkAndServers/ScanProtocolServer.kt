package chat.popopx.common.views.usersettings.networkAndServers

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.icerock.moko.resources.compose.stringResource
import chat.popopx.common.model.ServerAddress.Companion.parseServerAddress
import chat.popopx.common.model.UserServer
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.components.PopopxScanGate
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.newchat.QRCodeScanner
import chat.popopx.res.*

@Composable
expect fun ScanProtocolServer(rhId: Long?, onNext: (UserServer) -> Unit)

@Composable
fun ScanProtocolServerLayout(rhId: Long?, onNext: (UserServer) -> Unit) {
  // One attempt per code (same gate as the security-code scanner): the camera re-hands a frame it
  // did not accept once a second, so a non-address QR must not re-alert behind the dialog forever.
  val gate = remember { PopopxScanGate() }
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.smp_servers_scan_qr))
    QRCodeScanner(showFailureAlert = false) { text ->
      if (!gate.begin(text)) {
        false
      } else {
        val res = parseServerAddress(text)
        gate.finish(res != null)
        if (res != null) {
          onNext(UserServer(remoteHostId = rhId, null, text, false, null, false, false))
        } else {
          AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.smp_servers_invalid_address),
            text = generalGetString(MR.strings.smp_servers_check_address)
          )
        }
        res != null
      }
    }
  }
}
