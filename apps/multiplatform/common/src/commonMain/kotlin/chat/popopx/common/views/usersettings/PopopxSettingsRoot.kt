package chat.popopx.common.views.usersettings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.popopx.common.media.PopopxImageQualityPreset
import chat.popopx.common.media.PopopxMediaSettings
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.model.NotificationsMode
import chat.popopx.common.model.UserNetworkInfo
import chat.popopx.common.model.UserNetworkType
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.LocalMultiplatformView
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.hideKeyboard
import chat.popopx.common.platform.platform
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPickerRow
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxToggleRow
import chat.popopx.common.ui.theme.DefaultTheme
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnMesh
import chat.popopx.common.ui.theme.PopopxPageContent
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.database.DatabaseView
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalData
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.migration.MigrateFromDeviceView
import chat.popopx.common.views.usersettings.networkAndServers.AdvancedNetworkSettingsView
import chat.popopx.common.views.usersettings.networkAndServers.NetworkAndServersView
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

// The iOS settings root (`PopopxSettingsViews.swift` `settingsTree`): the brand header card, then
// "Appearance and language", "Notifications and calls", "Network and advanced", "Data and migration"
// and the local-media-compression section — same order, same sentences, same solid 32dp icon bases.
// Every destination is the page the legacy Android tree already had; the legacy rows were not left
// behind but folded into the iOS groups, and "Your privacy"/"Help and support" now live on the Me tab
// only, as they do on iOS.

@Composable
fun PopopxIosSettingsRoot(
  stopped: Boolean,
  encrypted: Boolean,
  showModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit),
  showSettingsModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit),
  showCustomModal: (@Composable ModalData.(ChatModel, () -> Unit) -> Unit) -> (() -> Unit),
  withAuth: (title: String, desc: String, block: () -> Unit) -> Unit,
  versionInfo: Pair<String, Int?>,
) {
  val view = LocalMultiplatformView()
  LaunchedEffect(Unit) {
    hideKeyboard(view)
  }
  val notificationsMode = remember { appPrefs.notificationsMode }
  val currentTheme = remember { appPrefs.currentTheme }
  val relayCalls = remember { appPrefs.webrtcPolicyRelay }
  val user = chatModel.currentUser.value

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.settings_page_title))
    PopopxPageContent(
      Modifier
        .padding(horizontal = 16.dp)
        .padding(top = 8.dp, bottom = 32.dp),
      verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
      SettingsHeaderCard(versionInfo)

      if (appPlatform.isAndroid) {
        val keepAlive = remember { appPrefs.meshKeepAliveEnabled }
        val keepAliveEnabled = keepAlive.state.value
        var batteryIgnoring by remember { mutableStateOf(platform.androidIsIgnoringBatteryOptimizations()) }
        LaunchedEffect(keepAliveEnabled) {
          batteryIgnoring = platform.androidIsIgnoringBatteryOptimizations()
        }
        PopopxSection(
          title = stringResource(MR.strings.popopx_keepalive_title),
          footnote = stringResource(MR.strings.popopx_keepalive_note),
        ) {
          PopopxToggleRow(
            title = stringResource(MR.strings.popopx_keepalive_title),
            note = stringResource(MR.strings.popopx_keepalive_note),
            icon = MR.images.ic_bolt,
            tint = PopopxSeparator,
            solidIcon = true,
            checked = keepAliveEnabled,
            onCheckedChange = { checked ->
              platform.androidSetMeshKeepAliveEnabled(checked)
              batteryIgnoring = platform.androidIsIgnoringBatteryOptimizations()
            },
          )
          if (keepAliveEnabled) {
            PopopxDivider()
            PopopxPickerRow(
              label = stringResource(MR.strings.popopx_keepalive_battery_title),
              value = stringResource(
                if (batteryIgnoring) MR.strings.popopx_keepalive_battery_unrestricted
                else MR.strings.popopx_keepalive_battery_optimized
              ),
              note = stringResource(MR.strings.popopx_keepalive_battery_note),
              icon = MR.images.ic_bolt,
              tint = PopopxSeparator,
              solidIcon = true,
              onClick = {
                platform.androidRequestIgnoreBatteryOptimizations()
                batteryIgnoring = platform.androidIsIgnoringBatteryOptimizations()
              },
            )
          }
        }
        if (!platform.androidIsPlayStoreBuild) {
          PopopxSection {
            PopopxPickerRow(
              label = stringResource(MR.strings.app_check_for_updates),
              value = null,
              icon = MR.images.ic_refresh,
              tint = PopopxSeparator,
              solidIcon = true,
              onClick = { platform.androidCheckForAppUpdate(manual = true) },
            )
          }
        }
      }

      PopopxSection(title = stringResource(MR.strings.settings_group_appearance)) {
        PopopxPickerRow(
          label = stringResource(MR.strings.settings_appearance_row),
          value = settingsThemeWord(currentTheme.state.value),
          icon = MR.images.ic_light_mode,
          tint = PopopxSeparator,
          solidIcon = true,
          enabled = !stopped,
          onClick = showSettingsModal { AppearanceView(it) },
        )
        PopopxDivider()
        // The language page needs no running session: it changes this app's own resources.
        // iOS draws no trailing value here (`PopopxSettingsRowLink(languageRow, systemImage:)`), so
        // neither does this row — the current language is stated inside the page.
        PopopxPickerRow(
          label = stringResource(MR.strings.settings_language_row),
          value = null,
          icon = MR.images.ic_translate,
          tint = PopopxSeparator,
          solidIcon = true,
          onClick = showSettingsModal { PopopxDisplayLanguageView() },
        )
      }

      PopopxSection(title = stringResource(MR.strings.settings_group_calls)) {
        if (user != null) {
          PopopxPickerRow(
            label = stringResource(MR.strings.settings_chat_pref_row),
            value = stringResource(if (user.showNtfs) MR.strings.settings_notify_on else MR.strings.settings_notify_off),
            icon = MR.images.ic_filter_list,
            tint = PopopxSeparator,
            solidIcon = true,
            onClick = {
              showCustomModal { m, close -> m.currentUser.value?.let { PreferencesView(m, it, close) } }()
            },
          )
          PopopxDivider()
        }
        PopopxPickerRow(
          label = stringResource(MR.strings.notifications),
          value = when (notificationsMode.state.value) {
            NotificationsMode.OFF -> stringResource(MR.strings.settings_ntfs_off)
            NotificationsMode.PERIODIC -> stringResource(MR.strings.settings_ntfs_periodic)
            NotificationsMode.SERVICE -> stringResource(MR.strings.settings_ntfs_instant)
          },
          icon = when (notificationsMode.state.value) {
            NotificationsMode.OFF -> MR.images.ic_bolt_off
            NotificationsMode.PERIODIC -> MR.images.ic_timer
            NotificationsMode.SERVICE -> MR.images.ic_bolt
          },
          tint = PopopxSeparator,
          solidIcon = true,
          enabled = !stopped,
          onClick = showSettingsModal { NotificationsSettingsView(it) },
        )
        PopopxDivider()
        PopopxPickerRow(
          label = stringResource(MR.strings.settings_calls_row),
          value = null,
          icon = MR.images.ic_videocam,
          tint = PopopxSeparator,
          solidIcon = true,
          enabled = !stopped,
          onClick = showSettingsModal { CallSettingsView(it, showModal) },
        )
        PopopxDivider()
        PopopxToggleRow(
          title = stringResource(MR.strings.settings_relay_row),
          note = stringResource(if (relayCalls.state.value) MR.strings.settings_relay_note_on else MR.strings.settings_relay_note_off),
          icon = MR.images.ic_public,
          tint = PopopxSeparator,
          solidIcon = true,
          checked = relayCalls.state.value,
          onCheckedChange = { relayCalls.set(it) },
        )
      }

      // No group heading on iOS for this card: one row with its own footnote. The row opens the
      // intermediate page (`PopopxNetworkAdvancedView`), which carries the three low-frequency
      // destinations and the read-only connection reading.
      PopopxSection {
        PopopxPickerRow(
          label = stringResource(MR.strings.network_and_advanced),
          value = null,
          note = stringResource(MR.strings.settings_network_note),
          icon = MR.images.ic_public,
          tint = PopopxBrand,
          solidIcon = true,
          // showSettingsModal wraps the content in a ModalView; showCustomModal does not, and this
          // page owns no ModalView of its own — rendered through showCustomModal it had no back
          // button and no BackHandler, so system back left the app instead of the page.
          onClick = showSettingsModal { PopopxNetworkAdvancedPage() },
        )
      }

      PopopxSection(
        title = stringResource(MR.strings.settings_group_data),
        footnote = stringResource(MR.strings.settings_data_footnote),
      ) {
        PopopxPickerRow(
          label = stringResource(MR.strings.chat_data),
          value = null,
          icon = if (encrypted) MR.images.ic_database else MR.images.ic_warning_filled,
          tint = if (encrypted) PopopxSeparator else PopopxDangerFill,
          solidIcon = true,
          onClick = showSettingsModal { DatabaseView() },
        )
        PopopxDivider()
        PopopxPickerRow(
          label = stringResource(MR.strings.migrate_from_device_to_another_device),
          value = null,
          // iOS `dataCard`: the row states `Copy.migrateRunning` under its title while the transfer
          // is in flight (`showProgress` is the migration state this model holds).
          note = if (chatModel.migrationState.value != null) stringResource(MR.strings.settings_migrate_running) else null,
          icon = MR.images.ic_ios_share,
          tint = PopopxSeparator,
          solidIcon = true,
          onClick = {
            withAuth(
              generalGetString(MR.strings.auth_open_migration_to_another_device),
              generalGetString(MR.strings.auth_log_in_using_credential),
            ) {
              ModalManager.fullscreen.showCustomModal { close -> MigrateFromDeviceView(close) }
            }
          },
        )
      }

      SettingsMediaSection()
    }
  }
}

// MARK: - Header card

@Composable
private fun SettingsHeaderCard(versionInfo: Pair<String, Int?>) {
  PopopxCard {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Image(
        painterResource(if (isInDarkTheme()) MR.images.logo_light else MR.images.logo),
        null,
        Modifier.height(20.dp),
        contentScale = ContentScale.Fit,
      )
      Spacer(Modifier.weight(1f))
      // iOS header: `"v\(versionText ?? "?") (\(appBuild ?? "?"))"` — the build slot never disappears.
      Text(
        "v" + versionInfo.first + " (" + (versionInfo.second?.toString() ?: "?") + ")",
        style = PopopxTypeScale.metricSmall,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }
    PopopxDivider()
    LegendChip(
      MR.images.ic_secure_shield_lock,
      stringResource(MR.strings.settings_legend_online),
      fill = PopopxBrand,
      ink = PopopxOnBrand,
    )
    Spacer(Modifier.height(PopopxSpace.xs))
    LegendChip(
      MR.images.ic_wifi_tethering,
      stringResource(MR.strings.settings_legend_mesh),
      fill = PopopxMesh,
      ink = PopopxOnMesh,
    )
    Spacer(Modifier.height(PopopxSpace.xs))
    Text(
      stringResource(MR.strings.settings_legend_note),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

/** A 24dp rounded square in the lane's colour, the glyph in that colour's ink. */
@Composable
private fun LegendChip(icon: ImageResource, title: String, fill: Color, ink: Color) {
  Row(
    Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    Box(
      Modifier
        .size(24.dp)
        .background(fill, RoundedCornerShape(PopopxRadiusChip)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconS), tint = ink)
    }
    Text(title, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.onSurface)
  }
}

// MARK: - Local media compression

@Composable
private fun SettingsMediaSection() {
  val media = remember { PopopxMediaSettings.shared }
  var engine by remember { mutableStateOf(media.isEngineEnabled) }
  var strictGroup by remember { mutableStateOf(media.isStrictGroupCompressionEnabled) }
  var quality by remember { mutableStateOf(media.imageQualityPreset) }

  PopopxSection(
    title = stringResource(MR.strings.media_setting_title),
    footnote = stringResource(MR.strings.media_setting_footnote),
  ) {
    PopopxToggleRow(
      title = stringResource(MR.strings.media_setting_title),
      checked = engine,
      onCheckedChange = {
        engine = it
        media.isEngineEnabled = it
      },
    )
    PopopxToggleRow(
      title = stringResource(MR.strings.media_strict_group),
      note = stringResource(MR.strings.media_strict_note),
      enabled = engine,
      checked = strictGroup,
      onCheckedChange = {
        strictGroup = it
        media.isStrictGroupCompressionEnabled = it
      },
    )
    Column(Modifier.fillMaxWidth().padding(top = PopopxSpace.xxs)) {
      Text(
        stringResource(MR.strings.media_quality_row),
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface.copy(alpha = if (engine) 1f else PopopxAlpha.secondary),
      )
      Spacer(Modifier.height(PopopxSpace.xs))
      SettingsSegmented(
        options = listOf(
          stringResource(MR.strings.media_quality_data_saver),
          stringResource(MR.strings.media_quality_standard_hd),
        ),
        selected = if (quality == PopopxImageQualityPreset.DATA_SAVER) 0 else 1,
        enabled = engine,
      ) { index ->
        quality = if (index == 0) PopopxImageQualityPreset.DATA_SAVER else PopopxImageQualityPreset.STANDARD_HD
        media.imageQualityPreset = quality
      }
    }
  }
}

/** The iOS segmented control: a grey track with the selected segment on a white card. */
@Composable
private fun SettingsSegmented(options: List<String>, selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 36.dp)
      .background(PopopxFieldSurface, RoundedCornerShape(PopopxRadiusChip))
      .padding(2.dp),
    horizontalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    options.forEachIndexed { index, label ->
      val isSelected = index == selected
      val shape = RoundedCornerShape(PopopxRadiusChip)
      Box(
        Modifier
          .weight(1f)
          .heightIn(min = 32.dp)
          .clip(shape)
          .background(if (isSelected) PopopxSurface else Color.Transparent)
          .then(if (isSelected) Modifier.border(PopopxSize.hairline, PopopxHairlineStrong, shape) else Modifier)
          .clickable(enabled = enabled) { onSelect(index) },
        contentAlignment = Alignment.Center,
      ) {
        Text(
          label,
          style = PopopxTypeScale.callout,
          fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
          color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary),
        )
      }
    }
  }
}

// MARK: - Display language

/** The row-end reading of the theme, the same six words the iOS settings page writes. */
@Composable
private fun settingsThemeWord(theme: String?): String = when (theme) {
  DefaultTheme.SYSTEM_THEME_NAME -> stringResource(MR.strings.theme_follow_system)
  DefaultTheme.LIGHT.themeName -> stringResource(MR.strings.theme_light)
  DefaultTheme.DARK.themeName -> stringResource(MR.strings.theme_dark)
  DefaultTheme.POPOPX.themeName -> stringResource(MR.strings.theme_popopx)
  DefaultTheme.BLACK.themeName -> stringResource(MR.strings.theme_black)
  else -> stringResource(MR.strings.theme_custom)
}

/**
 * The iOS "Display language" page, in the one form Android can honour: the same list the Appearance
 * page offers, applied in place. Choosing a language recreates the activity (`saveAppLocale`), so every
 * screen re-reads its resources at once; the fold-back page is gone when it returns.
 */
@Composable
fun PopopxDisplayLanguageView() {
  val pref = remember { appPrefs.appLanguage }
  val current = pref.state.value
  val languages = remember { popopxSupportedLanguages() }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.settings_language_row))
    Column(
      Modifier
        .padding(horizontal = 16.dp)
        .padding(top = 8.dp, bottom = 32.dp),
    ) {
      PopopxSection(footnote = stringResource(MR.strings.settings_language_footnote)) {
        languages.forEachIndexed { index, (code, name) ->
          val selected =
            if (code == "system") current == null || current == "system" else current == code
          Row(
            Modifier
              .fillMaxWidth()
              .heightIn(min = PopopxSize.hitTarget)
              .clickable {
                platform.androidApplyAppLanguage(if (code == "system") null else code)
              }
              .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              name,
              style = PopopxTypeScale.body,
              color = MaterialTheme.colors.onSurface,
              modifier = Modifier.weight(1f),
            )
            if (selected) {
              Icon(
                painterResource(MR.images.ic_check),
                null,
                Modifier.size(PopopxSize.iconL),
                tint = PopopxBrand,
              )
            }
          }
          if (index < languages.size - 1) PopopxDivider()
        }
      }
    }
  }
}

// MARK: - Network and advanced (secondary page)

/**
 * `PopopxNetworkAdvancedView` (PopopxSettingsViews.swift:592-650): the page one level under the
 * Settings home — Message relays (brand), Call connection servers (brand), Advanced network settings
 * (brand), then the read-only Network connection reading. All three entries write network
 * configuration and disable without a running session, the same rule the call card follows.
 */
@Composable
fun PopopxNetworkAdvancedPage() {
  val stopped = chatModel.chatRunning.value != true
  val showModal = { it: @Composable ModalData.() -> Unit -> ModalManager.start.showModal(content = it) }
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.network_and_advanced))
    Column(
      Modifier
        .padding(horizontal = 16.dp)
        .padding(top = 8.dp, bottom = 32.dp),
    ) {
      PopopxSection {
        PopopxPickerRow(
          label = stringResource(MR.strings.settings_servers_row),
          value = null,
          icon = MR.images.ic_dns,
          tint = PopopxBrand,
          solidIcon = true,
          enabled = !stopped,
          onClick = { ModalManager.start.showCustomModal { close -> NetworkAndServersView(close) } },
        )
        PopopxDivider()
        PopopxPickerRow(
          label = stringResource(MR.strings.settings_ice_row),
          value = null,
          icon = MR.images.ic_electrical_services,
          tint = PopopxBrand,
          solidIcon = true,
          enabled = !stopped,
          onClick = { ModalManager.start.showModal { RTCServersView(chatModel) } },
        )
        PopopxDivider()
        PopopxPickerRow(
          label = stringResource(MR.strings.network_settings),
          value = null,
          icon = MR.images.ic_cable,
          tint = PopopxBrand,
          solidIcon = true,
          enabled = !stopped,
          onClick = { ModalManager.start.showCustomModal { AdvancedNetworkSettingsView(showModal, it) } },
        )
        PopopxDivider()
        PopopxPickerRow(
          label = stringResource(MR.strings.popopx_meshtastic_settings_entry),
          value = null,
          icon = MR.images.ic_wifi_tethering,
          tint = PopopxBrand,
          solidIcon = true,
          enabled = !stopped,
          onClick = { showPopopxMeshtasticSettings() },
        )
        PopopxDivider()
        NetworkConnectionStatusRow(chatModel.networkInfo.value)
      }
    }
  }
}

/** `PopopxNetworkStatusRow` (:516-560): no navigation — one true reading plus a status dot. */
@Composable
private fun NetworkConnectionStatusRow(info: UserNetworkInfo) {
  val title = stringResource(MR.strings.settings_section_title_network_connection)
  val typeText = info.networkType.text
  val onlineWord = stringResource(if (info.online) MR.strings.status_online else MR.strings.status_offline)
  val icon = when (info.networkType) {
    UserNetworkType.WIFI -> MR.images.ic_wifi
    UserNetworkType.CELLULAR -> MR.images.ic_wifi_tethering
    UserNetworkType.ETHERNET -> MR.images.ic_settings_ethernet
    UserNetworkType.OTHER -> MR.images.ic_public
    UserNetworkType.NONE -> MR.images.ic_wifi_off
  }
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.control)
      .clearAndSetSemantics { contentDescription = "$title: $typeText · $onlineWord" },
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
  ) {
    Box(
      Modifier
        .size(32.dp)
        .background(PopopxSeparator, RoundedCornerShape(PopopxRadiusChip)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconS), tint = MaterialTheme.colors.onSurface)
    }
    Text(
      title,
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onSurface,
      modifier = Modifier.weight(1f),
    )
    Text(
      typeText,
      style = PopopxTypeScale.metricSmall,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Box(
      Modifier
        .size(PopopxSpace.xs)
        .background(if (info.online) PopopxSuccessInk else PopopxDangerFill, CircleShape),
    )
  }
}
