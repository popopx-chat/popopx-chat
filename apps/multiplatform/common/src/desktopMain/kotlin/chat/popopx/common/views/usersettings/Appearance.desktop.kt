package chat.popopx.common.views.usersettings

import CARD_PADDING
import SectionBottomSpacer
import SectionDividerSpaced
import SectionTextFooter
import SectionView
import itemHPadding
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.CloseBehavior
import chat.popopx.common.model.SharedPreference
import chat.popopx.common.trayIsAvailable
import chat.popopx.common.platform.*
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
actual fun AppearanceView(m: ChatModel) {
  AppearanceScope.AppearanceLayout(
    m.controller.appPrefs.appLanguage,
    m.controller.appPrefs.systemDarkTheme,
  )
}

@Composable
fun AppearanceScope.AppearanceLayout(
  languagePref: SharedPreference<String?>,
  systemDarkTheme: SharedPreference<String?>,
) {
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.appearance_settings))
    SectionView(stringResource(MR.strings.settings_section_title_language), contentPadding = PaddingValues()) {
      // Desktop follows the iOS language set (21 languages, no "system"): first launch is English
      // and the stored tag is the only thing that decides, never the macOS UI language.
      val state = rememberSaveable { mutableStateOf(currentDesktopLanguage().tag) }
      DesktopLanguageRow(state) {
        state.value = it
        withApi {
          delay(200)
          applyDesktopLanguage(it)
        }
      }
      SettingsPreferenceItem(icon = null, stringResource(MR.strings.one_hand_ui), ChatModel.controller.appPrefs.oneHandUI)
      if (remember { appPrefs.oneHandUI.state }.value && !remember { appPrefs.chatBottomBar.state }.value) {
        SettingsPreferenceItem(icon = null, stringResource(MR.strings.chat_bottom_bar), ChatModel.controller.appPrefs.chatBottomBar)
      }
    }
    SectionDividerSpaced()
    ThemesSection(systemDarkTheme)

    if (trayIsAvailable) {
      SectionDividerSpaced()
      MinimizeToTraySection()
    }

    SectionDividerSpaced()
    AppToolbarsSection()

    SectionDividerSpaced()
    MessageShapeSection()

    SectionDividerSpaced()
    ProfileImageSection()

    SectionDividerSpaced()
    FontScaleSection()

    SectionDividerSpaced()
    DensityScaleSection()

    SectionBottomSpacer()
  }
}

@Composable
private fun DesktopLanguageRow(state: androidx.compose.runtime.State<String>, onSelected: (String) -> Unit) {
  val values = remember {
    desktopLanguages.map { it.tag to it.displayName }
  }
  ExposedDropDownSettingRow(
    stringResource(MR.strings.settings_section_title_language),
    values,
    state,
    icon = null,
    enabled = remember { mutableStateOf(true) },
    minWidth = 260.dp,
    maxWidth = 320.dp,
    onSelected = onSelected,
  )
}

@Composable
private fun MinimizeToTraySection() {
  val pref = remember { appPrefs.closeBehavior.state }
  val on = pref.value == CloseBehavior.MinimizeToTray
  SectionView {
    PreferenceToggle(
      stringResource(MR.strings.appearance_minimize_to_tray),
      checked = on,
    ) { checked ->
      appPrefs.closeBehavior.set(if (checked) CloseBehavior.MinimizeToTray else CloseBehavior.Quit)
    }
  }
  SectionTextFooter(stringResource(MR.strings.appearance_minimize_to_tray_desc))
}

@Composable
fun DensityScaleSection() {
  val localDensityScale = remember { mutableStateOf(appPrefs.densityScale.get()) }
  SectionView(stringResource(MR.strings.appearance_zoom), contentPadding = PaddingValues(horizontal = CARD_PADDING)) {
    Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.size(50.dp)
        .background(MaterialTheme.colors.surface, RoundedCornerShape(percent = 22))
        .clip(RoundedCornerShape(percent = 22))
        .clickable {
          localDensityScale.value = 1f
          appPrefs.densityScale.set(localDensityScale.value)
        },
        contentAlignment = Alignment.Center) {
        CompositionLocalProvider(
          LocalDensity provides Density(LocalDensity.current.density * localDensityScale.value, LocalDensity.current.fontScale)
        ) {
          Text("${localDensityScale.value}",
            color = if (localDensityScale.value == 1f) MaterialTheme.colors.primary else MaterialTheme.colors.onBackground,
            fontSize = 12.sp,
            maxLines = 1
          )
        }
      }
      Spacer(Modifier.width(15.dp))
      Slider(
        localDensityScale.value,
        valueRange = 1f..2f,
        steps = 11,
        onValueChange = {
          val diff = it % 0.1f
          localDensityScale.value = String.format(Locale.US, "%.1f", it + (if (diff >= 0.05f) -diff + 0.1f else -diff)).toFloatOrNull() ?: 1f
        },
        onValueChangeFinished = {
          appPrefs.densityScale.set(localDensityScale.value)
        },
        colors = SliderDefaults.colors(
          activeTickColor = Color.Transparent,
          inactiveTickColor = Color.Transparent,
        )
      )
    }
  }
}
