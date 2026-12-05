package chat.popopx.common.views.newchat

import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.platform.PopopxDesktopMedia
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.platform.rememberFileChooserLauncher
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch
import java.io.File

@Composable
actual fun QRCodeScanner(
  showQRCodeScanner: MutableState<Boolean>,
  padding: PaddingValues,
  onBarcode: suspend (String) -> Boolean
) {
  val scope = rememberCoroutineScope()
  var busy by remember { mutableStateOf(false) }
  var note by remember { mutableStateOf<String?>(null) }
  val launcher = rememberFileChooserLauncher(getContent = true, rememberedValue = Unit) { uri ->
    val file = uri?.let { File(it) } ?: return@rememberFileChooserLauncher
    scope.launch {
      busy = true
      val payloads = PopopxDesktopMedia.scanQr(file)
      busy = false
      val payload = payloads.firstOrNull()
      if (payload == null) {
        note = generalGetString(MR.strings.qr_image_not_recognized)
      } else {
        note = null
        if (onBarcode(payload)) showQRCodeScanner.value = false
      }
    }
  }
  Column(
    Modifier.fillMaxWidth().padding(padding),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Button(onClick = { scope.launch { launcher.launch("image/*") } }, enabled = !busy) {
      Icon(painterResource(MR.images.ic_qr_code), contentDescription = null, modifier = Modifier.size(18.dp))
      Spacer(Modifier.width(6.dp))
      Text(stringResource(MR.strings.qr_from_image_file), fontSize = 13.sp)
    }
    note?.let {
      Spacer(Modifier.height(4.dp))
      Text(it, fontSize = 12.sp, color = MaterialTheme.colors.error)
    }
  }
}
