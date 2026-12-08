package chat.popopx.common.views.usersettings

import SectionBottomSpacer
import itemHPadding
import SectionItemView
import SectionDividerSpaced
import SectionTextFooter
import SectionView
import TextIconSpaced
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import chat.popopx.common.BuildConfigCommon
import chat.popopx.common.model.*
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.platform.*
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.badges.currentShownBadge
import chat.popopx.common.views.commerce.showPopopxBadgePanel
import chat.popopx.common.views.database.DatabaseView
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.migration.MigrateFromDeviceView
import chat.popopx.common.views.onboarding.POPOPXInfo
import chat.popopx.common.views.onboarding.PopopxLegalDocument
import chat.popopx.common.views.onboarding.PopopxOnboardingLegalModal
import chat.popopx.common.views.onboarding.WhatsNewView
import chat.popopx.common.views.usersettings.networkAndServers.NetworkAndServersView
import chat.popopx.res.*

@Composable
fun SettingsView(chatModel: ChatModel, setPerformLA: (Boolean) -> Unit, close: () -> Unit) {
  val stopped = chatModel.chatRunning.value == false
  val showSettingsModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit) = { modalView -> { ModalManager.start.showModal(settings = true, cardScreen = true) { modalView(chatModel) } } }
  SettingsLayout(
    stopped,
    chatModel.chatDbEncrypted.value == true,
    remember { chatModel.controller.appPrefs.storeDBPassphrase.state }.value,
    setPerformLA = setPerformLA,
    showModal = { modalView -> { ModalManager.start.showModal { modalView(chatModel) } } },
    showSettingsModal = showSettingsModal,
    showSettingsModalWithSearch = { modalView ->
      ModalManager.start.showCustomModal { close ->
        val search = rememberSaveable { mutableStateOf("") }
        ModalView(
          { close() },
          cardScreen = true,
          showSearch = true,
          searchAlwaysVisible = true,
          onSearchValueChanged = { search.value = it },
          content = { modalView(chatModel, search) })
      }
    },
    showCustomModal = { modalView -> { ModalManager.start.showCustomModal { close -> modalView(chatModel, close) } } },
    showVersion = {
      ModalManager.start.showModal(cardScreen = true) { VersionInfoView(showSettingsModal, ::doWithAuth) }
    },
    withAuth = ::doWithAuth,
  )
  KeyChangeEffect(chatModel.updatingProgress.value != null) {
    close()
  }
}

// The POPOPX support contact, the same address iOS carries as `popopxTeamURL` (SettingsView.swift:23-31).
// A production build bakes in the operator's real address the way iOS does: `POPOPX_TEAM_URL` lives in
// the git-ignored apps/ios/Local.xcconfig and reaches Android through
// `scripts/android/build-local-prod-apks.sh` -> `-Ppopopx.team.uri` -> `BuildConfigCommon.POPOPX_TEAM_URI`.
// A clone and CI compile only the sanitized placeholder below, so the operator's address never enters
// the repository. "Send questions and ideas" (chat_with_the_founder) and
// you_can_connect_to_popopx_chat_founder reach this fork's own account.
val popopxTeamUri: String = BuildConfigCommon.POPOPX_TEAM_URI.ifEmpty {
  "https://smp1.example.invalid/a#SsLIdDvTvQtPg4_956_5FngpRhnvmlo1cDvm6NPpcOg?c=zOIk60-dMJuscX-njppYeszOxpHOtqMt7m8EUF2d4OY"
}

@Composable
fun SettingsLayout(
  stopped: Boolean,
  encrypted: Boolean,
  passphraseSaved: Boolean,
  setPerformLA: (Boolean) -> Unit,
  showModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit),
  showSettingsModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit),
  showSettingsModalWithSearch: (@Composable (ChatModel, MutableState<String>) -> Unit) -> Unit,
  showCustomModal: (@Composable ModalData.(ChatModel, () -> Unit) -> Unit) -> (() -> Unit),
  showVersion: () -> Unit,
  withAuth: (title: String, desc: String, block: () -> Unit) -> Unit,
  versionInfo: Pair<String, Int?> = appVersionInfo,
) {
  val view = LocalMultiplatformView()
  LaunchedEffect(Unit) {
    hideKeyboard(view)
  }
  if (appPlatform.isAndroid) {
    // The iOS settings tree (2026-12-05 parity ruling, D-14): the legacy SimpleX list is replaced on
    // Android only; the desktop tree below keeps rendering the rows it was baselined with.
    PopopxIosSettingsRoot(
      stopped = stopped,
      encrypted = encrypted,
      showModal = showModal,
      showSettingsModal = showSettingsModal,
      showCustomModal = showCustomModal,
      withAuth = withAuth,
      versionInfo = versionInfo,
    )
    return
  }
  val notificationsMode = remember { chatModel.controller.appPrefs.notificationsMode.state }
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.your_settings))

    SectionView {
      SettingsActionItem(painterResource(MR.images.ic_light_mode), stringResource(MR.strings.appearance_settings), showSettingsModal { AppearanceView(it) })
      SettingsActionItem(painterResource(MR.images.ic_lock), stringResource(MR.strings.your_privacy), showSettingsModal { PrivacySettingsView(it, showSettingsModal, setPerformLA) }, disabled = stopped)
      SettingsActionItem(painterResource(MR.images.ic_help), stringResource(MR.strings.help_and_support), showSettingsModal { HelpAndSupportView(it, showModal, showCustomModal) })
      DatabaseItem(encrypted, passphraseSaved, showSettingsModal { DatabaseView() }, stopped)
      SettingsActionItem(painterResource(MR.images.ic_ios_share), stringResource(MR.strings.migrate_from_device_to_another_device), { withAuth(generalGetString(MR.strings.auth_open_migration_to_another_device), generalGetString(MR.strings.auth_log_in_using_credential)) { ModalManager.fullscreen.showCustomModal { close -> MigrateFromDeviceView(close) } } }, disabled = stopped)
    }
    SectionDividerSpaced()

    val (badgeLabel, badgeBenefits) = when (currentShownBadge()?.badgeType) {
      null -> MR.strings.badges_support_popopx_title to MR.strings.v7_1_supporter_badge_descr
      is BadgeType.Legend -> MR.strings.badges_your_legend_badge to MR.strings.badges_legend_benefits
      is BadgeType.Supporter, is BadgeType.Investor, is BadgeType.Unknown -> MR.strings.badges_your_badge to MR.strings.badges_supporter_benefits
    }
    SectionView {
      // Unified entry: the same 7-SKU paywall / badge detail / redeem panel the top-bar capsule and
      // the Me page open. The legacy badge store screen is no longer reachable from Settings.
      SectionItemView(click = { showPopopxBadgePanel() }) {
        val badgeType = chatModel.currentUser.value?.profile?.localBadge?.badge?.badgeType ?: BadgeType.Supporter
        Image(painterResource(badgeImage(badgeType)), stringResource(badgeLabel), Modifier.size(24.dp))
        TextIconSpaced()
        Text(stringResource(badgeLabel))
      }
    }
    SectionTextFooter(stringResource(badgeBenefits))
    SectionDividerSpaced()

    SectionView(stringResource(MR.strings.advanced_settings)) {
      SettingsActionItem(painterResource(MR.images.ic_wifi_tethering), stringResource(MR.strings.network_and_advanced), showCustomModal { _, close -> NetworkAndServersView(close) }, disabled = stopped)
      if (appPlatform == AppPlatform.ANDROID) {
        // iOS parity (PopopxSettingsViews.swift callsAndNtfsCard, :208-228): chat preferences is a
        // navigation row directly above Notifications.
        ChatPreferencesItem(showCustomModal, stopped)
        SettingsActionItem(painterResource(if (notificationsMode.value == NotificationsMode.OFF) MR.images.ic_bolt_off else MR.images.ic_bolt), stringResource(MR.strings.notifications), showSettingsModal { NotificationsSettingsView(it) }, disabled = stopped)
      }
      SettingsActionItem(painterResource(MR.images.ic_videocam), stringResource(MR.strings.settings_audio_video_calls), showSettingsModal { CallSettingsView(it, showModal) }, disabled = stopped)
      AppShutdownItem()
      AppVersionItem(showVersion, versionInfo)
    }

    SectionBottomSpacer()
  }
}

@Composable
fun HelpAndSupportView(
  chatModel: ChatModel,
  showModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit),
  showCustomModal: (@Composable ModalData.(ChatModel, () -> Unit) -> Unit) -> (() -> Unit),
) {
  val uriHandler = LocalUriHandler.current
  val stopped = chatModel.chatRunning.value == false
  val userDisplayName = chatModel.currentUser.value?.displayName ?: ""
  if (appPlatform.isAndroid) {
    // `PopopxHelpView` (PopopxSettingsViews.swift:671-766): ONE untitled card, seven rows in this
    // order — About popopx (pushed), Version and updates (a read-only reading, no chevron), Rate the
    // app, Source code (row opens the browser, trailing key copies), Support, Appeals and complaints,
    // POPOPX Privacy Policy (offline sheet). The legacy How-to / What's-new / founder / email /
    // project-support rows were deleted from the iOS tree and are no longer rendered here.
    ColumnWithScrollBar {
      AppBarTitle(stringResource(MR.strings.help_and_support))
      SectionView {
        SettingsActionItem(painterResource(MR.images.ic_info), stringResource(MR.strings.about_popopx_chat), showModal { POPOPXInfo(it, onboarding = false) })
        SettingsActionItemWithContent(painterResource(MR.images.ic_tag), stringResource(MR.strings.help_version_row), click = null) {
          Text("v" + appVersionInfo.first, color = MaterialTheme.colors.secondary)
        }
        PopopxHelpActionRow(
          MR.images.ic_star,
          stringResource(MR.strings.rate_the_app),
          stringResource(MR.strings.help_rate_note)
        ) {
          runCatching { uriHandler.openUriCatching("market://details?id=com.popopxchat.popopx") }
            .onFailure { uriHandler.openUriCatching("https://play.google.com/store/apps/details?id=com.popopxchat.popopx") }
        }
        PopopxHelpSourceRow()
        PopopxHelpActionRow(
          MR.images.ic_contact_support,
          stringResource(MR.strings.help_support_row),
          stringResource(MR.strings.help_support_note)
        ) { showPopopxHelpSupportSheet() }
        PopopxHelpActionRow(
          MR.images.ic_report,
          stringResource(MR.strings.help_appeals_row),
          stringResource(MR.strings.help_appeals_note)
        ) { showPopopxHelpAppealsSheet() }
        PopopxHelpActionRow(
          MR.images.ic_article,
          stringResource(MR.strings.onboarding_v2_privacy_policy),
          stringResource(MR.strings.help_privacy_note)
        ) {
          ModalManager.start.showModalCloseable(cardScreen = true) { close ->
            PopopxOnboardingLegalModal(PopopxLegalDocument.PRIVACY, close)
          }
        }
      }
      SectionBottomSpacer()
    }
    return
  }
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.help_and_support))

    SectionView(stringResource(MR.strings.settings_section_title_help)) {
      SettingsActionItem(painterResource(MR.images.ic_help), stringResource(MR.strings.how_to_use_popopx_chat), showModal { HelpView(userDisplayName) }, disabled = stopped)
      SettingsActionItem(painterResource(MR.images.ic_add), stringResource(MR.strings.whats_new), showCustomModal { _, close -> WhatsNewView(viaSettings = true, close = close) }, disabled = stopped)
      SettingsActionItem(painterResource(MR.images.ic_info), stringResource(MR.strings.about_popopx_chat), showModal { POPOPXInfo(it, onboarding = false) })
    }
    SectionDividerSpaced()

    SectionView(stringResource(MR.strings.settings_section_title_contact)) {
      if (!chatModel.desktopNoUserNoRemote) {
        SettingsActionItem(painterResource(MR.images.ic_tag), stringResource(MR.strings.chat_with_the_founder), { uriHandler.openVerifiedPopopxUri(popopxTeamUri) }, textColor = MaterialTheme.colors.primary, disabled = stopped)
      }
      SettingsActionItem(painterResource(MR.images.ic_mail), stringResource(MR.strings.send_us_an_email), { uriHandler.openUriCatching("mailto:chat@popopx.chat") }, textColor = MaterialTheme.colors.primary)
    }
    SectionDividerSpaced()

    SectionView(stringResource(MR.strings.settings_section_title_support_project)) {
      if (!platform.androidIsPlayStoreBuild) {
        ContributeItem(uriHandler)
      }
      StarOnGithubItem(uriHandler)
    }
    SectionBottomSpacer()
  }
}

@Composable
expect fun AdvancedSettingsAppSection(
  showSettingsModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit),
  withAuth: (title: String, desc: String, block: () -> Unit) -> Unit,
)

// Shutdown is only available on Android; on desktop the app is closed via the window.
@Composable
expect fun AppShutdownItem()

@Composable private fun DatabaseItem(encrypted: Boolean, saved: Boolean, openDatabaseView: () -> Unit, stopped: Boolean) {
  SectionItemView(openDatabaseView) {
    Row(
      Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
        Icon(
          painterResource(MR.images.ic_database),
          contentDescription = stringResource(MR.strings.chat_data),
          tint = if (encrypted && (appPlatform.isAndroid || !saved)) MaterialTheme.colors.secondary else WarningOrange,
        )
        TextIconSpaced(false)
        Text(stringResource(MR.strings.chat_data))
      }
      if (stopped) {
        Icon(
          painterResource(MR.images.ic_report_filled),
          contentDescription = stringResource(MR.strings.chat_is_stopped),
          tint = Color.Red,
          modifier = Modifier.padding(end = 6.dp)
        )
      }
    }
  }
}

@Composable fun ChatPreferencesItem(showCustomModal: ((@Composable ModalData.(ChatModel, () -> Unit) -> Unit) -> (() -> Unit)), stopped: Boolean) {
  SettingsActionItem(
    painterResource(MR.images.ic_toggle_on),
    stringResource(MR.strings.chat_preferences),
    click = if (stopped) null else ({
      showCustomModal { m, close ->
        PreferencesView(m, m.currentUser.value ?: return@showCustomModal, close)
      }()
    }),
    disabled = stopped
  )
}

@Composable
fun ChatLockItem(
  showSettingsModal: (@Composable (ChatModel) -> Unit) -> (() -> Unit),
  setPerformLA: (Boolean) -> Unit
) {
  val performLA = remember { appPrefs.performLA.state }
  val currentLAMode = remember { ChatModel.controller.appPrefs.laMode }
  SettingsActionItemWithContent(
    click = showSettingsModal { PopopxLockView(ChatModel, currentLAMode, setPerformLA) },
    icon = if (performLA.value) painterResource(MR.images.ic_lock_filled) else painterResource(MR.images.ic_lock),
    text = stringResource(MR.strings.chat_lock),
    iconColor = if (performLA.value) PopopxGreen else MaterialTheme.colors.secondary
  ) {
    Text(if (performLA.value) remember { currentLAMode.state }.value.text else generalGetString(MR.strings.la_mode_off), color = MaterialTheme.colors.secondary)
  }
}

@Composable fun ContributeItem(uriHandler: UriHandler) {
  SectionItemView({ uriHandler.openExternalLink("https://github.com/popopx-chat/popopx-chat#contribute") }) {
    Icon(
      painterResource(MR.images.ic_keyboard),
      contentDescription = "GitHub",
      tint = MaterialTheme.colors.secondary,
    )
    TextIconSpaced()
    Text(generalGetString(MR.strings.contribute), color = MaterialTheme.colors.primary)
  }
}

@Composable fun RateAppItem(uriHandler: UriHandler) {
  SectionItemView({
    runCatching { uriHandler.openUriCatching("market://details?id=com.popopxchat.popopx") }
      .onFailure { uriHandler.openUriCatching("https://play.google.com/store/apps/details?id=com.popopxchat.popopx") }
  }
  ) {
    Icon(
      painterResource(MR.images.ic_star),
      contentDescription = "Google Play",
      tint = MaterialTheme.colors.secondary,
    )
    TextIconSpaced()
    Text(generalGetString(MR.strings.rate_the_app), color = MaterialTheme.colors.primary)
  }
}

@Composable fun StarOnGithubItem(uriHandler: UriHandler) {
  SectionItemView({ uriHandler.openExternalLink("https://github.com/popopx-chat/popopx-chat") }) {
    Icon(
      painter = painterResource(MR.images.ic_github),
      contentDescription = "GitHub",
      tint = MaterialTheme.colors.secondary,
    )
    TextIconSpaced()
    Text(generalGetString(MR.strings.star_on_github), color = MaterialTheme.colors.primary)
  }
}

@Composable fun ChatConsoleItem(showTerminal: () -> Unit) {
  SectionItemView(showTerminal) {
    Icon(
      painter = painterResource(MR.images.ic_outline_terminal),
      contentDescription = stringResource(MR.strings.chat_console),
      tint = MaterialTheme.colors.secondary,
    )
    TextIconSpaced()
    Text(stringResource(MR.strings.chat_console))
  }
}

@Composable fun TerminalAlwaysVisibleItem(pref: SharedPreference<Boolean>, onChange: (Boolean) -> Unit) {
  SettingsActionItemWithContent(painterResource(MR.images.ic_engineering), stringResource(MR.strings.terminal_always_visible)) {
    DefaultSwitch(
      checked = remember { pref.state }.value,
      onCheckedChange = onChange,
    )
  }
}

@Composable fun InstallTerminalAppItem(uriHandler: UriHandler) {
  SectionItemView({ uriHandler.openExternalLink("https://github.com/popopx-chat/popopx-chat") }) {
    Icon(
      painter = painterResource(MR.images.ic_github),
      contentDescription = "GitHub",
      tint = MaterialTheme.colors.secondary,
    )
    TextIconSpaced()
    Text(generalGetString(MR.strings.install_popopx_chat_for_terminal), color = MaterialTheme.colors.primary)
  }
}

@Composable fun ResetHintsItem(unchangedHints: MutableState<Boolean>) {
  SectionItemView({
    resetHintPreferences()
    unchangedHints.value = true
  }, disabled = unchangedHints.value) {
    Icon(
      painter = painterResource(MR.images.ic_lightbulb),
      contentDescription = "Lightbulb",
      tint = MaterialTheme.colors.secondary,
    )
    TextIconSpaced()
    Text(generalGetString(MR.strings.reset_all_hints), color = if (unchangedHints.value) MaterialTheme.colors.secondary else MaterialTheme.colors.primary)
  }
}

private fun resetHintPreferences() {
  appPreferences.hintPreferences.forEach { it.reset() }
}

fun unchangedHintPreferences(): Boolean = appPreferences.hintPreferences.all { it.isUnchanged() }

@Composable
fun AppVersionItem(showVersion: () -> Unit, versionInfo: Pair<String, Int?> = appVersionInfo) {
  SectionItemView(showVersion) { AppVersionText(versionInfo) }
}

@Composable fun AppVersionText(versionInfo: Pair<String, Int?> = appVersionInfo) {
  Text(versionInfo.first + (if (versionInfo.second != null) " (" + versionInfo.second + ")" else ""))
}

@Composable fun ProfilePreview(profileOf: NamedChat, size: Dp = 60.dp, iconColor: Color = MaterialTheme.colors.secondaryVariant, textColor: Color = MaterialTheme.colors.onBackground, stopped: Boolean = false, badge: LocalBadge? = null) {
  ProfileImage(size = size, image = profileOf.image, color = iconColor)
  Spacer(Modifier.padding(horizontal = 8.dp))
  Column(Modifier.height(size), verticalArrangement = Arrangement.Center) {
    NameWithBadge(
      profileOf.displayName,
      badge,
      style = MaterialTheme.typography.caption,
      fontWeight = FontWeight.Bold,
      color = if (stopped) MaterialTheme.colors.secondary else textColor,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
    if (profileOf.fullName.isNotEmpty() && profileOf.fullName != profileOf.displayName) {
      Text(
        profileOf.fullName,
        Modifier.padding(vertical = 5.dp),
        color = if (stopped) MaterialTheme.colors.secondary else textColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

@Composable
fun SettingsActionItem(icon: Painter, text: String, click: (() -> Unit)? = null, textColor: Color = Color.Unspecified, iconColor: Color = MaterialTheme.colors.secondary, disabled: Boolean = false, extraPadding: Boolean = false) {
  SectionItemView(click, disabled = disabled, extraPadding = extraPadding) {
    Icon(icon, text, tint = if (disabled) MaterialTheme.colors.secondary else iconColor)
    TextIconSpaced(extraPadding)
    Text(text, color = if (disabled) MaterialTheme.colors.secondary else textColor)
  }
}

@Composable
fun SettingsActionItemWithContent(icon: Painter?, text: String? = null, click: (() -> Unit)? = null, iconColor: Color = MaterialTheme.colors.secondary, textColor: Color = MaterialTheme.colors.onBackground, disabled: Boolean = false, extraPadding: Boolean = false, iconMirrorInRtl: Boolean = false, content: @Composable RowScope.() -> Unit) {
  SectionItemView(
    click,
    extraPadding = extraPadding,
    padding = if (extraPadding && icon != null)
      PaddingValues(start = DEFAULT_PADDING * 1.7f, end = itemHPadding)
    else
      PaddingValues(horizontal = itemHPadding),
    disabled = disabled
  ) {
    if (icon != null) {
      if (iconMirrorInRtl) {
        AutoMirroredIcon(icon, text, Modifier, tint = if (disabled) MaterialTheme.colors.secondary else iconColor)
      } else {
        Icon(icon, text, Modifier, tint = if (disabled) MaterialTheme.colors.secondary else iconColor)
      }
      TextIconSpaced(extraPadding)
    }
    if (text != null) {
      val padding = with(LocalDensity.current) { 6.sp.toDp() }
      Text(text, Modifier.weight(1f).padding(vertical = padding), color = if (disabled) MaterialTheme.colors.secondary else textColor)
      Spacer(Modifier.width(DEFAULT_PADDING))
      Row(Modifier.widthIn(max = (windowWidth() - DEFAULT_PADDING * 2) / 2)) {
        content()
      }
    } else {
      Row {
        content()
      }
    }
  }
}

@Composable
fun SettingsPreferenceItem(
  icon: Painter?,
  text: String,
  pref: SharedPreference<Boolean>,
  iconColor: Color = MaterialTheme.colors.secondary,
  enabled: Boolean = true,
  iconMirrorInRtl: Boolean = false,
  onChange: ((Boolean) -> Unit)? = null,
) {
  SettingsActionItemWithContent(icon, text, iconColor = iconColor, iconMirrorInRtl = iconMirrorInRtl) {
    SharedPreferenceToggle(pref, enabled, onChange)
  }
}

@Composable
fun PreferenceToggle(
  text: String,
  disabled: Boolean = false,
  checked: Boolean,
  onChange: (Boolean) -> Unit = {},
) {
  SettingsActionItemWithContent(null, text, disabled = disabled) {
    DefaultSwitch(
      checked = checked,
      onCheckedChange = onChange,
      enabled = !disabled
    )
  }
}

@Composable
fun PreferenceToggleWithIcon(
  text: String,
  icon: Painter? = null,
  iconColor: Color? = MaterialTheme.colors.secondary,
  disabled: Boolean = false,
  checked: Boolean,
  extraPadding: Boolean = false,
  onChange: (Boolean) -> Unit = {},
) {
  SettingsActionItemWithContent(icon, text, iconColor = iconColor ?: MaterialTheme.colors.secondary, extraPadding = extraPadding) {
    DefaultSwitch(
      checked = checked,
      onCheckedChange = {
        onChange(it)
      },
      enabled = !disabled
    )
  }
}

fun doWithAuth(title: String, desc: String, block: () -> Unit) {
  val requireAuth = chatModel.controller.appPrefs.performLA.get()
  if (!requireAuth) {
    block()
  } else {
    var autoShow = true
    ModalManager.fullscreen.showModalCloseable { close ->
      val onFinishAuth = { success: Boolean ->
        if (success) {
          close()
          block()
        }
      }

      LaunchedEffect(Unit) {
        if (autoShow) {
          autoShow = false
          runAuth(title, desc, onFinishAuth)
        }
      }
      Surface(color = MaterialTheme.colors.background.copy(1f), contentColor = LocalContentColor.current) {
        Box(
          Modifier.fillMaxSize(),
          contentAlignment = Alignment.Center
        ) {
          SimpleButton(
            stringResource(MR.strings.auth_unlock),
            icon = painterResource(MR.images.ic_lock),
            click = {
              runAuth(title, desc, onFinishAuth)
            }
          )
        }
      }
    }
  }
}

private fun runAuth(title: String, desc: String, onFinish: (success: Boolean) -> Unit) {
  authenticate(
    title,
    desc,
    oneTime = true,
    completed = { laResult ->
      onFinish(laResult == LAResult.Success || laResult is LAResult.Unavailable)
    }
  )
}

@Preview/*(
  uiMode = Configuration.UI_MODE_NIGHT_YES,
  showBackground = true,
  name = "Dark Mode"
)*/
@Composable
fun PreviewSettingsLayout() {
  POPOPXTheme {
    SettingsLayout(
      stopped = false,
      encrypted = false,
      passphraseSaved = false,
      setPerformLA = { _ -> },
      showModal = { {} },
      showSettingsModal = { {} },
      showSettingsModalWithSearch = { },
      showCustomModal = { {} },
      showVersion = {},
      withAuth = { _, _, _ -> },
      versionInfo = "7.1" to 172,
    )
  }
}
