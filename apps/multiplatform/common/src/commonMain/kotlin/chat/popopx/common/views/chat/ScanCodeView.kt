package chat.popopx.common.views.chat

import SectionBottomSpacer
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.components.PopopxScanGate
import chat.popopx.common.ui.theme.DEFAULT_PADDING
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.newchat.QRCodeScanner
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

@Composable
fun ScanCodeView(verifyCode: suspend (String?) -> Boolean, close: () -> Unit) {
  // The gate is taken synchronously at the frame that recognizes a code (`PopopxScanGate`): one
  // verify in flight, one attempt per code, spent on success — the three locks `ScanCodeView.swift`
  // holds, so video frames cannot trigger a second verify or a second alert behind this one.
  val gate = remember { PopopxScanGate() }
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.scan_code))
    QRCodeScanner(showFailureAlert = false) { text ->
      if (!gate.begin(text)) {
        false
      } else {
        var success = false
        try {
          success = verifyCode(text)
        } finally {
          gate.finish(success)
        }
        if (success) {
          close()
        } else {
          AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.incorrect_code)
          )
        }
        success
      }
    }
    Text(stringResource(MR.strings.scan_code_from_contacts_app), Modifier.padding(horizontal = DEFAULT_PADDING))
    SectionBottomSpacer()
  }
}
