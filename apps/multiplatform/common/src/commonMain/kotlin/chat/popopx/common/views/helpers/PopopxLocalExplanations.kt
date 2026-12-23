package chat.popopx.common.views.helpers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.ui.theme.PopopxBlue
import chat.popopx.common.views.onboarding.PopopxLegalDocument
import chat.popopx.common.views.onboarding.PopopxOnboardingLegalModal
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource

enum class PopopxLocalInfoTopic(
  val titleRes: StringResource,
  val bodyRes: StringResource,
) {
  DOMAIN_SERVICE(MR.strings.popopx_local_domain_title, MR.strings.popopx_local_domain_body),
  CONNECTION_METHODS(MR.strings.popopx_local_connections_title, MR.strings.popopx_local_connections_body),
  INCOGNITO(MR.strings.popopx_local_incognito_title, MR.strings.popopx_local_incognito_body),
  CONNECT_FRIENDS(MR.strings.popopx_local_connect_friends_title, MR.strings.popopx_local_connect_friends_body),
  SERVER_GUIDE(MR.strings.popopx_local_server_guide_title, MR.strings.popopx_local_server_guide_body),
  RTC_GUIDE(MR.strings.popopx_local_rtc_guide_title, MR.strings.popopx_local_rtc_guide_body),
  CONTENT_MODERATION(MR.strings.popopx_local_content_moderation_title, MR.strings.popopx_local_content_moderation_body),
  HELP_SOURCE(MR.strings.popopx_local_source_title, MR.strings.popopx_local_source_body),
  HELP_SUPPORT_SITE(MR.strings.popopx_local_support_site_title, MR.strings.popopx_local_support_site_body),
  OPERATOR_CONDITIONS(MR.strings.popopx_local_conditions_title, MR.strings.popopx_local_conditions_body),
  OPERATOR_CHANGES(MR.strings.popopx_local_changes_title, MR.strings.popopx_local_changes_body),
  CONTRIBUTE(MR.strings.popopx_local_contribute_title, MR.strings.popopx_local_contribute_body),
  STAR_GITHUB(MR.strings.popopx_local_star_title, MR.strings.popopx_local_star_body),
  TERMINAL_APP(MR.strings.popopx_local_terminal_title, MR.strings.popopx_local_terminal_body),
  DISCOVER_GUIDE(MR.strings.popopx_local_discover_guide_title, MR.strings.popopx_local_discover_guide_body),
}

fun showPopopxLocalInfoAlert(topic: PopopxLocalInfoTopic) {
  showPopopxLocalInfoAlert(generalGetString(topic.titleRes), generalGetString(topic.bodyRes))
}

fun showPopopxLocalExternalUnavailableAlert() {
  showPopopxLocalInfoAlert(
    generalGetString(MR.strings.popopx_local_external_unavailable_title),
    generalGetString(MR.strings.popopx_local_external_unavailable_body),
  )
}

fun showPopopxLocalInfoAlert(title: String, body: String) {
  AlertManager.shared.showAlertMsg(title, body, shareText = false)
}

fun showPopopxLocalLegalDocument(document: PopopxLegalDocument) {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxOnboardingLegalModal(document, close)
  }
}

@Composable
fun PopopxLocalLinkText(
  stringResId: StringResource,
  topic: PopopxLocalInfoTopic,
  textAlign: TextAlign = TextAlign.Start,
  padding: PaddingValues = PaddingValues(bottom = 12.dp),
) {
  val annotated = annotatedStringResource(stringResId)
  val primary = MaterialTheme.colors.primary
  val newStyles = remember(stringResId) {
    val styles = ArrayList<AnnotatedString.Range<SpanStyle>>()
    annotated.spanStyles.forEach {
      if (it.item.color == PopopxBlue) {
        styles.add(it.copy(item = it.item.copy(primary)))
      } else {
        styles.add(it)
      }
    }
    styles
  }
  Text(
    AnnotatedString(annotated.text, newStyles),
    modifier = Modifier
      .padding(padding)
      .clickable { showPopopxLocalInfoAlert(topic) },
    textAlign = textAlign,
    lineHeight = 22.sp,
  )
}
