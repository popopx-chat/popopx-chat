package chat.popopx.common.profile

import SectionBottomSpacer
import androidx.compose.foundation.layout.Column
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

@Composable
actual fun PopopxProfileBuilderScreen(close: () -> Unit) {
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.me_profile_page))
    PopopxSection {
      Text(
        stringResource(MR.strings.me_profile_unavailable),
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
      )
    }
    SectionBottomSpacer()
  }
}
