package chat.popopx.desktop.settings

import SectionBottomSpacer
import SectionDividerSpaced
import SectionView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.media.PopopxImageQualityPreset
import chat.popopx.common.media.PopopxMediaSettings
import chat.popopx.common.model.*
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appVersionInfo
import chat.popopx.common.platform.applyDesktopLanguage
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.desktopLanguages
import chat.popopx.common.platform.rememberDesktopLanguageTag
import chat.popopx.common.quitPopopx
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxSwitch
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.migration.MigrateFromDeviceView
import chat.popopx.common.views.usersettings.AppearanceView
import chat.popopx.common.views.usersettings.CallSettingsView
import chat.popopx.common.views.usersettings.NotificationsSettingsView
import chat.popopx.common.views.usersettings.PreferencesView
import chat.popopx.common.views.usersettings.doWithAuth
import chat.popopx.common.views.usersettings.networkAndServers.NetworkAndServersView
import chat.popopx.common.views.database.DatabaseView
import chat.popopx.desktop.devices.PopopxEmbeddedDevicesPanel
import chat.popopx.desktop.pairing.DesktopSignOut
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay

// The iOS settings tree (`PopopxSettingsViews.swift`, 54-362) rebuilt for the macOS host: header card
// with the version and the two lane chips, then Appearance and language, Notifications and calls,
// Network and advanced, Data and migration and Local media compression, in that order. Every row is
// a solid indigo 8pt tile, a title, an optional note and a right-hand value, matching the iOS atom.
// The destinations are the shared pages this tree already ships; no page is invented here.

private val SettingsTileIndigo = Color(0xFF5856D6)

@Composable
fun PopopxDesktopSettingsView() {
  val appPrefs = chatModel.controller.appPrefs
  val stopped = chatModel.chatRunning.value == false
  val currentTheme by CurrentColors.collectAsState()
  val notificationsMode = remember { appPrefs.notificationsMode.state }
  val relayCalls = remember { appPrefs.webrtcPolicyRelay.state }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.me_settings))

    SettingsHeaderCard()

    SectionDividerSpaced()
    PopopxSection(title = stringResource(MR.strings.settings_group_appearance)) {
      SettingsRow(
        label = stringResource(MR.strings.settings_row_appearance),
        icon = MR.images.ic_light_mode,
        value = themeLabel(currentTheme.base),
        onClick = { showSettingsPage { AppearanceView(chatModel) } }
      )
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.settings_row_language),
        icon = MR.images.ic_translate,
        value = rememberDesktopLanguageTag().let { tag ->
          desktopLanguages.firstOrNull { it.tag == tag }?.displayName ?: tag
        },
        onClick = { showSettingsPage { PopopxDesktopDisplayLanguagePage() } }
      )
    }

    SectionDividerSpaced()
    PopopxSection(title = stringResource(MR.strings.settings_group_calls)) {
      val user = chatModel.currentUser.value
      SettingsRow(
        label = stringResource(MR.strings.settings_chat_preferences),
        icon = MR.images.ic_chat_person,
        value = stringResource(
          if (user?.showNtfs == true) MR.strings.settings_notify_on else MR.strings.settings_notify_off
        ),
        onClick = {
          if (user != null) {
            ModalManager.start.showCustomModal { close -> PreferencesView(chatModel, user, close) }
          }
        },
        enabled = user != null
      )
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.notifications),
        icon = when (notificationsMode.value) {
          NotificationsMode.OFF -> MR.images.ic_notifications_off
          NotificationsMode.PERIODIC -> MR.images.ic_timer
          NotificationsMode.SERVICE -> MR.images.ic_bolt_filled
        },
        value = stringResource(
          when (notificationsMode.value) {
            NotificationsMode.OFF -> MR.strings.settings_ntfs_off
            NotificationsMode.PERIODIC -> MR.strings.settings_ntfs_periodic
            NotificationsMode.SERVICE -> MR.strings.settings_ntfs_instant
          }
        ),
        onClick = { showSettingsPage { NotificationsSettingsView(chatModel) } },
        enabled = !stopped
      )
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.settings_row_calls),
        icon = MR.images.ic_call,
        onClick = {
          showSettingsPage {
            CallSettingsView(chatModel, showModal = { modalView -> { ModalManager.start.showModal { modalView(chatModel) } } })
          }
        },
        enabled = !stopped
      )
      PopopxDivider()
      SettingsToggleRow(
        label = stringResource(MR.strings.settings_relay_calls),
        icon = MR.images.ic_wifi_tethering,
        note = stringResource(
          if (relayCalls.value) MR.strings.settings_relay_note_on else MR.strings.settings_relay_note_off
        ),
        checked = relayCalls.value,
        onCheckedChange = { appPrefs.webrtcPolicyRelay.set(it) },
        enabled = !stopped
      )
    }

    SectionDividerSpaced()
    PopopxSection {
      SettingsRow(
        label = stringResource(MR.strings.network_and_advanced),
        icon = MR.images.ic_settings_ethernet,
        note = stringResource(MR.strings.settings_network_note),
        onClick = { ModalManager.start.showCustomModal { close -> NetworkAndServersView(close) } },
        enabled = !stopped
      )
    }

    SectionDividerSpaced()
    PopopxSection(
      title = stringResource(MR.strings.settings_group_data),
      footnote = stringResource(MR.strings.settings_data_note)
    ) {
      SettingsRow(
        label = stringResource(MR.strings.chat_data),
        icon = MR.images.ic_database,
        onClick = { showSettingsPage { DatabaseView() } },
        enabled = !stopped
      )
      PopopxDivider()
      SettingsRow(
        label = stringResource(MR.strings.migrate_from_device_to_another_device),
        icon = MR.images.ic_settings_backup_restore,
        value = if (chatModel.updatingProgress.value != null) stringResource(MR.strings.settings_migrate_running) else null,
        onClick = {
          doWithAuth(
            generalGetString(MR.strings.auth_open_migration_to_another_device),
            generalGetString(MR.strings.auth_log_in_using_credential)
          ) {
            ModalManager.fullscreen.showCustomModal { close -> MigrateFromDeviceView(close) }
          }
        },
        enabled = !stopped
      )
    }

    SectionDividerSpaced()
    PopopxSection(title = stringResource(MR.strings.pecs_settings_group)) {
      SettingsRow(
        label = stringResource(MR.strings.pecs_title),
        icon = MR.images.ic_usb,
        note = stringResource(MR.strings.pecs_settings_note),
        onClick = { showSettingsPage { PopopxEmbeddedDevicesPanel() } }
      )
    }

    SectionDividerSpaced()
    PopopxSection(title = stringResource(MR.strings.local_ai_group)) {
      SettingsRow(
        label = stringResource(MR.strings.local_ai_portal_title),
        icon = MR.images.ic_bolt,
        note = stringResource(MR.strings.local_ai_settings_note),
        onClick = { showSettingsPage { PopopxLocalAiModelsPage() } }
      )
    }

    SectionDividerSpaced()
    MediaCompressionSection()

    // Signing out ends the session on this Mac and returns to the scan gate; the local profile and
    // its data stay (the phone is the primary), so the same phone can authorize this Mac again.
    // The action runs on its own scope because it closes the Settings modal it was invoked from.
    SectionDividerSpaced()
    PopopxSection {
      SettingsRow(
        label = stringResource(MR.strings.shell_sign_out),
        icon = MR.images.ic_logout,
        note = stringResource(MR.strings.shell_sign_out_note),
        onClick = {
          AlertManager.shared.showAlertDialog(
            title = generalGetString(MR.strings.shell_sign_out_confirm_title),
            text = generalGetString(MR.strings.shell_sign_out_confirm_msg),
            confirmText = generalGetString(MR.strings.shell_sign_out),
            destructive = true,
            onConfirm = { DesktopSignOut.requestSignOut() },
          )
        },
        enabled = chatModel.currentUser.value != null,
        chevron = false,
      )
    }

    // Same quit path as the app menu's ⌘Q, the tray item and macOS's native Quit request: one seam
    // that ends the application and releases the single-instance lock, sockets and core threads
    // with the process.
    SectionDividerSpaced()
    PopopxSection {
      SettingsRow(
        label = stringResource(MR.strings.tray_quit),
        icon = MR.images.ic_power_settings_new,
        onClick = { quitPopopx() },
        chevron = false,
      )
    }

    SectionBottomSpacer()
  }
}

private fun themeLabel(theme: DefaultTheme): String = generalGetString(
  when (theme) {
    DefaultTheme.LIGHT -> MR.strings.theme_light
    DefaultTheme.DARK -> MR.strings.theme_dark
    DefaultTheme.POPOPX -> MR.strings.theme_popopx
    DefaultTheme.BLACK -> MR.strings.theme_black
  }
)

private fun showSettingsPage(content: @Composable () -> Unit) {
  ModalManager.start.showModal(settings = true, cardScreen = true) { content() }
}

@Composable
private fun SettingsHeaderCard() {
  val (version, build) = appVersionInfo
  PopopxSection {
    Column(Modifier.padding(vertical = 4.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Image(
          painterResource(if (isInDarkTheme()) MR.images.logo_light else MR.images.logo),
          "POPOPX",
          Modifier.size(width = 96.dp, height = 16.dp),
          contentScale = ContentScale.Fit
        )
        Spacer(Modifier.weight(1f))
        Text(
          if (build != null) "v$version ($build)" else "v$version",
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
        )
      }
      Spacer(Modifier.height(PopopxSpace.s))
      PopopxDivider()
      Spacer(Modifier.height(PopopxSpace.s))
      Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
        LegendChip(SettingsTileIndigo, MR.images.ic_lock_filled, stringResource(MR.strings.settings_legend_online))
        LegendChip(PopopxMesh, MR.images.ic_wifi_tethering, stringResource(MR.strings.settings_legend_mesh))
      }
      Spacer(Modifier.height(PopopxSpace.xs))
      Text(
        stringResource(MR.strings.settings_legend_note),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
      )
    }
  }
}

@Composable
private fun LegendChip(color: Color, icon: ImageResource, text: String) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Box(
      Modifier
        .size(16.dp)
        .clip(RoundedCornerShape(4.dp))
        .background(color),
      contentAlignment = Alignment.Center
    ) {
      Icon(painterResource(icon), null, Modifier.size(10.dp), tint = Color.White)
    }
    Spacer(Modifier.width(6.dp))
    Text(text, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
  }
}

@Composable
private fun MediaCompressionSection() {
  var engine by remember { mutableStateOf(PopopxMediaSettings.shared.isEngineEnabled) }
  var strict by remember { mutableStateOf(PopopxMediaSettings.shared.isStrictGroupCompressionEnabled) }
  var preset by remember { mutableStateOf(PopopxMediaSettings.shared.imageQualityPreset) }

  PopopxSection(
    title = stringResource(MR.strings.settings_media_title),
    footnote = stringResource(MR.strings.settings_media_footnote)
  ) {
    SettingsToggleRow(
      label = stringResource(MR.strings.settings_media_title),
      icon = MR.images.ic_image,
      checked = engine,
      onCheckedChange = {
        engine = it
        PopopxMediaSettings.shared.isEngineEnabled = it
      }
    )
    PopopxDivider()
    SettingsToggleRow(
      label = stringResource(MR.strings.settings_media_strict_group),
      icon = MR.images.ic_bolt,
      note = stringResource(MR.strings.settings_media_strict_group_note),
      checked = strict,
      onCheckedChange = {
        strict = it
        PopopxMediaSettings.shared.isStrictGroupCompressionEnabled = it
      },
      enabled = engine
    )
    PopopxDivider()
    Column(Modifier.padding(vertical = 6.dp)) {
      Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
          stringResource(MR.strings.settings_media_quality),
          style = PopopxTypeScale.body,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.onSurface.copy(alpha = if (engine) 1f else PopopxAlpha.secondary),
          modifier = Modifier.weight(1f)
        )
      }
      Spacer(Modifier.height(PopopxSpace.xs))
      QualitySegmented(
        selected = preset,
        enabled = engine,
        onSelect = {
          preset = it
          PopopxMediaSettings.shared.imageQualityPreset = it
        }
      )
    }
  }
}

@Composable
private fun QualitySegmented(
  selected: PopopxImageQualityPreset,
  enabled: Boolean,
  onSelect: (PopopxImageQualityPreset) -> Unit,
) {
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(8.dp))
      .background(MaterialTheme.colors.onSurface.copy(alpha = 0.06f))
      .padding(2.dp)
  ) {
    listOf(
      PopopxImageQualityPreset.DATA_SAVER to MR.strings.settings_media_quality_data_saver,
      PopopxImageQualityPreset.STANDARD_HD to MR.strings.settings_media_quality_standard,
    ).forEach { (value, label) ->
      val active = selected == value
      Box(
        Modifier
          .weight(1f)
          .clip(RoundedCornerShape(7.dp))
          .background(if (active) MaterialTheme.colors.surface else Color.Transparent)
          .clickable(enabled = enabled, role = Role.Button) { onSelect(value) }
          .padding(vertical = 7.dp),
        contentAlignment = Alignment.Center
      ) {
        Text(
          stringResource(label),
          style = PopopxTypeScale.subheadline,
          fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
          color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary),
          maxLines = 1
        )
      }
    }
  }
}

/** Solid indigo 30dp tile with a white glyph — the iOS settings-row base (`PopopxSettingsViews.swift`). */
@Composable
internal fun SettingsIconTile(icon: ImageResource, dimmed: Boolean = false) {
  Box(
    Modifier
      .size(30.dp)
      .clip(RoundedCornerShape(8.dp))
      .background(if (dimmed) PopopxLabelHint else SettingsTileIndigo),
    contentAlignment = Alignment.Center
  ) {
    Icon(painterResource(icon), null, Modifier.size(17.dp), tint = Color.White)
  }
}

@Composable
internal fun SettingsRow(
  label: String,
  icon: ImageResource,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  value: String? = null,
  note: String? = null,
  enabled: Boolean = true,
  chevron: Boolean = true,
) {
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.control)
      .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    SettingsIconTile(icon, dimmed = !enabled)
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f)) {
      Text(
        label,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
      if (note != null) {
        Text(
          note,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.padding(top = 2.dp)
        )
      }
    }
    if (value != null) {
      Spacer(Modifier.width(PopopxSpace.xs))
      Text(
        value,
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.End,
        modifier = Modifier.weight(1f)
      )
    }
    if (chevron) {
      Spacer(Modifier.width(6.dp))
      AutoMirroredIcon(
        painterResource(MR.images.ic_chevron_right),
        null,
        Modifier.size(PopopxSize.iconL),
        tint = PopopxLabelHint
      )
    }
  }
}

@Composable
private fun SettingsToggleRow(
  label: String,
  icon: ImageResource,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
  note: String? = null,
  enabled: Boolean = true,
) {
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.control)
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    SettingsIconTile(icon, dimmed = !enabled)
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f)) {
      Text(
        label,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary)
      )
      if (note != null) {
        Text(
          note,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.padding(top = 2.dp)
        )
      }
    }
    Spacer(Modifier.width(PopopxSpace.xs))
    PopopxSwitch(checked, if (enabled) onCheckedChange else null)
  }
}

// MARK: - Display language (the iOS explainer page opens a real 21-language picker here)

@Composable
fun PopopxDesktopDisplayLanguagePage() {
  val current = rememberDesktopLanguageTag()
  var selected by remember { mutableStateOf(current) }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.settings_row_language))
    SectionView(contentPadding = PaddingValues()) {
      desktopLanguages.forEachIndexed { index, language ->
        if (index > 0) PopopxDivider()
        Row(
          Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clickable(role = Role.Button) {
              selected = language.tag
              withApi {
                delay(120)
                applyDesktopLanguage(language.tag)
              }
            }
            .padding(horizontal = PopopxSpace.m, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            language.displayName,
            style = PopopxTypeScale.body,
            color = MaterialTheme.colors.onSurface,
            modifier = Modifier.weight(1f)
          )
          if (selected == language.tag) {
            Icon(painterResource(MR.images.ic_check), null, Modifier.size(PopopxSize.iconM), tint = PopopxBrand)
          }
        }
      }
    }
    SectionBottomSpacer()
  }
}
