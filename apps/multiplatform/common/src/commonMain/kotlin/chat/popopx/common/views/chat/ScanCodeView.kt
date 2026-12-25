package chat.popopx.common.views.chat

import SectionBottomSpacer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.components.PopopxScanGate
import chat.popopx.common.ui.theme.DEFAULT_PADDING
import chat.popopx.common.ui.theme.PopopxTypeScale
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
    Box {
      QRCodeScanner { text ->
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
      if (gate.verifying) {
        Row(
          Modifier
            .align(Alignment.Center)
            .background(MaterialTheme.colors.surface.copy(alpha = 0.92f), RoundedCornerShape(percent = 50))
            .padding(horizontal = 16.dp, vertical = 10.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colors.primary)
          Text(
            stringResource(MR.strings.popopx_scan_verifying),
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onSurface,
          )
        }
      }
    }
    Text(stringResource(MR.strings.scan_code_from_contacts_app), Modifier.padding(horizontal = DEFAULT_PADDING))
    SectionBottomSpacer()
  }
}
