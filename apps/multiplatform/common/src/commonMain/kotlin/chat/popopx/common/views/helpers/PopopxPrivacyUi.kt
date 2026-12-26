package chat.popopx.common.views.helpers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

@Composable
fun PopopxRevealToggle(
  revealed: Boolean,
  onToggle: () -> Unit,
  modifier: Modifier = Modifier
) {
  SimpleButtonFrame(
    click = onToggle,
    modifier = modifier.heightIn(min = 48.dp)
  ) {
    Text(
      stringResource(if (revealed) MR.strings.hide_verb else MR.strings.reveal_verb),
      color = MaterialTheme.colors.primary
    )
  }
}

@Composable
fun PopopxRevealRow(
  revealed: Boolean,
  onToggle: () -> Unit,
  modifier: Modifier = Modifier
) {
  Row(
    modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
    horizontalArrangement = Arrangement.End,
    verticalAlignment = Alignment.CenterVertically
  ) {
    PopopxRevealToggle(revealed, onToggle)
  }
}
