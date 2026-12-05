package chat.popopx.common.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import chat.popopx.common.model.ChatController
import java.util.Locale

/**
 * The desktop's language set, exactly the 21 localisations the iOS app ships
 * (`apps/ios/<locale>.lproj`): ar, bg, cs, de, en, es, fi, fr, hu, it, ja, ko, nl, pl, pt-BR,
 * ru, th, tr, uk, zh-Hans, zh-Hant. The stored tag is the iOS folder name; the JVM locale
 * is the variant moko's `ResourceBundle` lookup actually finds (`zh-Hans` → `zh_CN`,
 * `zh-Hant` → `zh_TW`, at the same time the one date/number formatting should follow).
 */
data class DesktopLanguage(
  val tag: String,
  val nativeName: String,
  val englishName: String,
  val locale: Locale,
) {
  /** "简体中文 — Chinese (Simplified)", as the picker rows show it. */
  val displayName: String get() = if (nativeName == englishName) nativeName else "$nativeName — $englishName"
}

val desktopLanguages: List<DesktopLanguage> = listOf(
  DesktopLanguage("ar", "العربية", "Arabic", Locale("ar")),
  DesktopLanguage("bg", "Български", "Bulgarian", Locale("bg")),
  DesktopLanguage("zh-Hans", "简体中文", "Chinese (Simplified)", Locale("zh", "CN")),
  DesktopLanguage("zh-Hant", "繁體中文", "Chinese (Traditional)", Locale("zh", "TW")),
  DesktopLanguage("cs", "Čeština", "Czech", Locale("cs")),
  DesktopLanguage("nl", "Nederlands", "Dutch", Locale("nl")),
  DesktopLanguage("en", "English", "English", Locale.ENGLISH),
  DesktopLanguage("fi", "Suomi", "Finnish", Locale("fi")),
  DesktopLanguage("fr", "Français", "French", Locale("fr")),
  DesktopLanguage("de", "Deutsch", "German", Locale("de")),
  DesktopLanguage("hu", "Magyar", "Hungarian", Locale("hu")),
  DesktopLanguage("it", "Italiano", "Italian", Locale("it")),
  DesktopLanguage("ja", "日本語", "Japanese", Locale("ja")),
  DesktopLanguage("ko", "한국어", "Korean", Locale("ko")),
  DesktopLanguage("pl", "Polski", "Polish", Locale("pl")),
  DesktopLanguage("pt-BR", "Português (Brasil)", "Portuguese (Brazil)", Locale("pt", "BR")),
  DesktopLanguage("ru", "Русский", "Russian", Locale("ru")),
  DesktopLanguage("es", "Español", "Spanish", Locale("es")),
  DesktopLanguage("th", "ภาษาไทย", "Thai", Locale("th")),
  DesktopLanguage("tr", "Türkçe", "Turkish", Locale("tr")),
  DesktopLanguage("uk", "Українська", "Ukrainian", Locale("uk")),
)

fun desktopLanguageForTag(tag: String?): DesktopLanguage = when (tag) {
  // Tags the pre-21-list selector could have stored for the two Chinese scripts.
  "zh-CN" -> desktopLanguageForTag("zh-Hans")
  "zh-TW" -> desktopLanguageForTag("zh-Hant")
  else -> desktopLanguages.firstOrNull { it.tag == tag } ?: desktopLanguages.first { it.tag == "en" }
}

/** First launch has no stored preference and must start in English, whatever macOS is set to. */
fun currentDesktopLanguage(): DesktopLanguage =
  desktopLanguageForTag(ChatController.appPrefs.appLanguage.get())

/** Persists the user's explicit choice and switches the resource lookup for the whole process. */
fun applyDesktopLanguage(tag: String) {
  val language = desktopLanguageForTag(tag)
  ChatController.appPrefs.appLanguage.set(language.tag)
  Locale.setDefault(language.locale)
}

/**
 * The current tag as composition state: reading it makes any composable re-resolve its strings
 * when the preference changes (the window root also keys on `appLanguage.state`, so menus and
 * every window refresh together).
 */
@Composable
fun rememberDesktopLanguageTag(): String {
  val state: State<String?> = ChatController.appPrefs.appLanguage.state
  return desktopLanguageForTag(state.value).tag
}
