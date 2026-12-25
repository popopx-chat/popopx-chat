package chat.popopx.common.views.helpers

import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.DEFAULT_PADDING
import chat.popopx.common.ui.theme.DEFAULT_PADDING_HALF

@Composable
fun DefaultProgressView(description: String?, detail: String? = null) {
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      CircularProgressIndicator(
        Modifier
          .padding(bottom = if (description != null) DEFAULT_PADDING else 0.dp)
          .size(30.dp),
        color = MaterialTheme.colors.secondary,
        strokeWidth = 2.5.dp
      )
      if (description != null) {
        Text(description, textAlign = TextAlign.Center)
      }
      if (detail != null) {
        Text(
          detail,
          modifier = Modifier.padding(top = DEFAULT_PADDING_HALF),
          textAlign = TextAlign.Center,
          color = MaterialTheme.colors.secondary
        )
      }
    }
  }
}
