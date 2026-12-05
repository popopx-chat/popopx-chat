package chat.popopx.desktop.settings

import SectionBottomSpacer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appVersionInfo
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.onboarding.POPOPXInfo
import chat.popopx.common.views.onboarding.PopopxLegalDocument
import chat.popopx.common.views.onboarding.PopopxOnboardingLegalModal
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.awt.Desktop
import java.net.URI

// The iOS Help page (`PopopxHelpView`, PopopxSettingsViews.swift:671-787) rebuilt for macOS: one card,
// seven rows in the same order — About popopx, Version and updates (a read-only reading), Rate the
// app, Source code (with its copy key), Support, Appeals and complaints, and the offline privacy
// policy. The addresses and the repository URL are facts, not copy, and never enter a translation.

private const val REPOSITORY_URL = "https://github.com/popopx-chat/popopx-chat"
private const val SITE_URL = "https://popopx.chat"
private const val SUPPORT_ADDRESS = "chat@popopx.chat"

@Composable
fun PopopxDesktopHelpView() {
  val clipboard = LocalClipboardManager.current
  val (version, build) = appVersionInfo

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.me_help_row))
    PopopxSection {
      SettingsRow(
        label = stringResource(MR.strings.about_popopx),
        icon = MR.images.ic_info,
        onClick = {
          ModalManager.start.showModal(settings = true, cardScreen = true) {
            POPOPXInfo(chatModel, onboarding = false)
          }
        }
      )
      PopopxDivider()
      // A read-only reading, not an entry: the installed version is a fact this page can state in
      // place (iOS `PopopxSettingsRowLabel`, showsChevron: false).
      ReadOnlyRow(
        label = stringResource(MR.strings.help_version_updates),
        icon = MR.images.ic_settings_backup_restore,
        value = if (build != null) "v$version ($build)" else "v$version"
      )
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.help_rate_app),
        icon = MR.images.ic_star,
        note = stringResource(MR.strings.help_rate_note),
        chevron = false,
        onClick = { openExternal(SITE_URL) }
      )
      PopopxDivider()
      RepositoryRow { text -> clipboard.setText(AnnotatedString(text)) }
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.help_support),
        icon = MR.images.ic_help,
        note = stringResource(MR.strings.help_support_note),
        chevron = false,
        onClick = { openExternal("mailto:$SUPPORT_ADDRESS?subject=Support") }
      )
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.help_appeals),
        icon = MR.images.ic_notification_important,
        note = stringResource(MR.strings.help_appeals_note),
        chevron = false,
        onClick = { openExternal("mailto:$SUPPORT_ADDRESS?subject=Appeal") }
      )
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.onboarding_v2_privacy_policy),
        icon = MR.images.ic_lock,
        note = stringResource(MR.strings.help_privacy_note),
        chevron = false,
        onClick = {
          ModalManager.start.showCustomModal { close ->
            PopopxOnboardingLegalModal(PopopxLegalDocument.PRIVACY, close)
          }
        }
      )
    }
    SectionBottomSpacer()
  }
}

@Composable
private fun ReadOnlyRow(label: String, icon: ImageResource, value: String) {
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.control)
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    SettingsIconTile(icon)
    Spacer(Modifier.width(PopopxSpace.s))
    Text(
      label,
      style = PopopxTypeScale.body,
      color = MaterialTheme.colors.onSurface,
      modifier = Modifier.weight(1f)
    )
    Spacer(Modifier.width(PopopxSpace.xs))
    Text(
      value,
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      maxLines = 2
    )
  }
}

/** Source code row: the whole row opens the browser; the copy key at the right end is a sibling. */
@Composable
private fun RepositoryRow(copy: (String) -> Unit) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.weight(1f)) {
      SettingsRow(
        label = stringResource(MR.strings.help_source_code),
        icon = MR.images.ic_code,
        value = REPOSITORY_URL,
        chevron = false,
        onClick = { openExternal(REPOSITORY_URL) }
      )
    }
    Box(
      Modifier
        .heightIn(min = PopopxSize.control)
        .clickable(role = Role.Button) {
          copy(REPOSITORY_URL)
          showToast(generalGetString(MR.strings.help_address_copied))
        }
        .padding(horizontal = 8.dp),
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painterResource(MR.images.ic_content_copy),
        stringResource(MR.strings.help_copy_address),
        Modifier.size(PopopxSize.iconM),
        tint = PopopxLabelHint
      )
    }
  }
}

private fun openExternal(url: String) {
  runCatching { Desktop.getDesktop().browse(URI(url)) }
}
