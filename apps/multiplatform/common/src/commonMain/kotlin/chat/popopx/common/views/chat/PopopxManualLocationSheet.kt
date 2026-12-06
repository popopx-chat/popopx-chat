package chat.popopx.common.views.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import chat.popopx.common.location.PopopxLocationPayload
import chat.popopx.res.*
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.ui.theme.PopopxSpace
import dev.icerock.moko.resources.compose.stringResource

/**
 * The manual twin of `PopopxLocationPickerSheet` (iOS): this build has no map canvas on either
 * target (no MapKit on the JVM, no osmdroid dependency in this tree), so the sheet keeps the part
 * of the flow that is the feature itself — the user states where they are and the message carries
 * one addressable location — and drops the map surface. Coordinates are typed or
 * pasted ("22.54, 114.06" also parses), the label is optional, and everything is validated against
 * the same table the payload enforces before the Send button lights up. No placeholder branch: the
 * sheet either sends a real `popopx://loc` payload or the button stays disabled with the reason
 * visible.
 */
@Composable
fun PopopxManualLocationSheet(
  onDismiss: () -> Unit,
  onSend: (PopopxLocationPayload) -> Unit,
) {
  var latitude by remember { mutableStateOf("") }
  var longitude by remember { mutableStateOf("") }
  var name by remember { mutableStateOf("") }
  var pasted by remember { mutableStateOf("") }

  // One tolerant splitter for the common paste shapes: "22.54, 114.06", "22.54 114.06", or the two
  // values typed into the dedicated fields.
  fun applyPasted(raw: String) {
    pasted = raw
    val parts = raw.split(',', ' ', '\t').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.size >= 2) {
      latitude = parts[0]
      longitude = parts[1]
    }
  }

  val lat = latitude.trim().toDoubleOrNull()
  val lon = longitude.trim().toDoubleOrNull()
  val valid = lat != null && lon != null &&
    lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
  val preview = if (valid) {
    PopopxLocationPayload(lat!!, lon!!, name = name.trim().ifEmpty { null })
  } else null

  Dialog(onDismissRequest = onDismiss) {
    androidx.compose.material.Surface(shape = MaterialTheme.shapes.medium) {
      Column(
        Modifier.width(420.dp).padding(PopopxSpace.m),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.s),
      ) {
        Text(stringResource(MR.strings.location_send), style = MaterialTheme.typography.h6)
        Text(
          stringResource(MR.strings.desktop_location_manual_note),
          style = MaterialTheme.typography.body2,
          color = MaterialTheme.colors.secondary,
        )
        OutlinedTextField(
          value = pasted,
          onValueChange = ::applyPasted,
          modifier = Modifier.fillMaxWidth(),
          singleLine = true,
          label = { Text(stringResource(MR.strings.desktop_location_paste)) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          OutlinedTextField(
            value = latitude,
            onValueChange = { latitude = it },
            modifier = Modifier.weight(1f),
            singleLine = true,
            label = { Text(stringResource(MR.strings.desktop_location_latitude)) },
          )
          OutlinedTextField(
            value = longitude,
            onValueChange = { longitude = it },
            modifier = Modifier.weight(1f),
            singleLine = true,
            label = { Text(stringResource(MR.strings.desktop_location_longitude)) },
          )
        }
        OutlinedTextField(
          value = name,
          onValueChange = { name = it },
          modifier = Modifier.fillMaxWidth(),
          singleLine = true,
          label = { Text(stringResource(MR.strings.desktop_location_name)) },
        )
        if (!valid && (latitude.isNotBlank() || longitude.isNotBlank())) {
          Text(
            stringResource(MR.strings.desktop_location_invalid),
            style = MaterialTheme.typography.caption,
            color = MaterialTheme.colors.error,
          )
        } else if (preview != null) {
          Text(
            preview.messageContent.lineSequence().first(),
            style = MaterialTheme.typography.body2,
          )
        }
        Row(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          TextButton(onClick = onDismiss) {
            Text(generalGetString(MR.strings.cancel_verb))
          }
          TextButton(enabled = preview != null, onClick = { preview?.let(onSend) }) {
            Text(stringResource(MR.strings.location_send))
          }
        }
      }
    }
  }
}
