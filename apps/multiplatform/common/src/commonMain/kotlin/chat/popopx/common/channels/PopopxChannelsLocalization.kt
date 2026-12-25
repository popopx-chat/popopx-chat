package chat.popopx.common.channels

import chat.popopx.common.platform.localizedForLocale
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import java.util.Locale

enum class PopopxChannelCategory {
  OFFICIAL,
  PRIVACY,
  MESH,
  CREATORS,
}

enum class PopopxChannelLanguage(val resourceTag: String) {
  EN("en"),
  ZH_CN("zh-CN"),
  ZH_TW("zh-TW"),
  AR("ar"),
  KO("ko"),
  PT_BR("pt-BR"),
}

data class PopopxLocalizedChannelText(
  val title: String,
  val description: String,
)

data class PopopxChannelServerContent(
  val default: PopopxLocalizedChannelText? = null,
  val translations: Map<String, PopopxLocalizedChannelText> = emptyMap(),
)

data class PopopxChannelListing(
  val id: String,
  val category: PopopxChannelCategory,
  val serverContent: PopopxChannelServerContent? = null,
)

data class PopopxChannelCardContent(
  val id: String,
  val category: PopopxChannelCategory,
  val categoryLabel: String,
  val title: String,
  val description: String,
)

interface PopopxChannelLocalizationSource {
  fun channelText(channelId: String, language: PopopxChannelLanguage): PopopxLocalizedChannelText?
  fun categoryLabel(category: PopopxChannelCategory, language: PopopxChannelLanguage): String
}

object PopopxChannelLocalCatalog {
  val defaultChannels: List<PopopxChannelListing> = listOf(
    PopopxChannelListing("official_updates", PopopxChannelCategory.OFFICIAL),
    PopopxChannelListing("security_notes", PopopxChannelCategory.PRIVACY),
    PopopxChannelListing("privacy_basics", PopopxChannelCategory.PRIVACY),
    PopopxChannelListing("mesh_handbook", PopopxChannelCategory.MESH),
    PopopxChannelListing("creator_journal", PopopxChannelCategory.CREATORS),
  )

  fun localizedCards(
    localeTag: String,
    category: PopopxChannelCategory? = null,
    channels: List<PopopxChannelListing> = defaultChannels,
  ): List<PopopxChannelCardContent> = channels
    .filter { category == null || it.category == category }
    .map { popopxResolveChannelCardContent(it, localeTag) }
}

object PopopxDefaultChannelsLocalization : PopopxChannelLocalizationSource {
  override fun channelText(channelId: String, language: PopopxChannelLanguage): PopopxLocalizedChannelText? {
    val resources = popopxDefaultChannelResources(channelId) ?: return null
    return PopopxLocalizedChannelText(
      title = resources.first.localizedForLocale(language.resourceTag),
      description = resources.second.localizedForLocale(language.resourceTag),
    )
  }

  override fun categoryLabel(category: PopopxChannelCategory, language: PopopxChannelLanguage): String =
    popopxChannelCategoryResource(category).localizedForLocale(language.resourceTag)
}

fun popopxCurrentChannelLanguage(): PopopxChannelLanguage =
  popopxChannelLanguageForTag(Locale.getDefault().toLanguageTag())

fun popopxChannelLanguageForTag(localeTag: String): PopopxChannelLanguage {
  val subtags = localeTag.trim()
    .replace('_', '-')
    .split('-')
    .map { it.trim().lowercase() }
    .filter { it.isNotEmpty() }
  return when (subtags.firstOrNull()) {
    "zh" -> if (subtags.drop(1).any { it == "tw" || it == "hk" || it == "mo" || it == "hant" }) {
      PopopxChannelLanguage.ZH_TW
    } else {
      PopopxChannelLanguage.ZH_CN
    }
    "ar" -> PopopxChannelLanguage.AR
    "ko" -> PopopxChannelLanguage.KO
    "pt" -> PopopxChannelLanguage.PT_BR
    else -> PopopxChannelLanguage.EN
  }
}

fun popopxDefaultChannelCards(
  localeTag: String,
  category: PopopxChannelCategory? = null,
): List<PopopxChannelCardContent> = PopopxChannelLocalCatalog.localizedCards(localeTag, category)

fun popopxChannelCategoryLabel(category: PopopxChannelCategory, localeTag: String): String =
  PopopxDefaultChannelsLocalization.categoryLabel(category, popopxChannelLanguageForTag(localeTag))

fun popopxResolveChannelCardContent(
  channel: PopopxChannelListing,
  localeTag: String,
  local: PopopxChannelLocalizationSource = PopopxDefaultChannelsLocalization,
): PopopxChannelCardContent {
  val language = popopxChannelLanguageForTag(localeTag)
  val server = channel.serverContent
  val serverLocalized = popopxServerLocalizedForLocale(server, localeTag, language)
  val localLocalized = local.channelText(channel.id, language)
  val serverDefault = popopxServerDefaultContent(server)
  val localDefault = if (language == PopopxChannelLanguage.EN) null else local.channelText(channel.id, PopopxChannelLanguage.EN)
  val title = firstNonBlank(
    serverLocalized?.title,
    localLocalized?.title,
    serverDefault?.title,
    localDefault?.title,
  ) ?: channel.id
  val description = firstNonBlank(
    serverLocalized?.description,
    localLocalized?.description,
    serverDefault?.description,
    localDefault?.description,
  ).orEmpty()
  return PopopxChannelCardContent(
    id = channel.id,
    category = channel.category,
    categoryLabel = local.categoryLabel(channel.category, language),
    title = title,
    description = description,
  )
}

fun popopxChannelLocalizedTitle(channelId: String, fallbackTitle: String, localeTag: String): String {
  val listing = PopopxChannelLocalCatalog.defaultChannels.firstOrNull { it.id == channelId } ?: return fallbackTitle
  return popopxResolveChannelCardContent(listing, localeTag).title.ifBlank { fallbackTitle }
}

private fun popopxServerLocalizedForLocale(
  server: PopopxChannelServerContent?,
  localeTag: String,
  language: PopopxChannelLanguage,
): PopopxLocalizedChannelText? {
  val entries = server?.translations ?: return null
  val canonical = popopxNormalizeServerLocale(language.resourceTag)
  val candidates = buildList {
    add(popopxNormalizeServerLocale(localeTag))
    add(canonical)
    add(canonical.substringBefore('-'))
    if (language == PopopxChannelLanguage.ZH_TW) {
      add("zh-hant")
      add("zh-tw")
    } else if (language == PopopxChannelLanguage.ZH_CN) {
      add("zh-hans")
      add("zh-cn")
    }
  }.filter { it.isNotBlank() }.distinct()
  for (candidate in candidates) {
    val match = entries.entries.firstOrNull { popopxNormalizeServerLocale(it.key) == candidate }?.value
    if (match != null) return match
  }
  return null
}

private fun popopxServerDefaultContent(server: PopopxChannelServerContent?): PopopxLocalizedChannelText? {
  server?.default?.let { if (it.title.isNotBlank() || it.description.isNotBlank()) return it }
  return server?.translations?.entries
    ?.firstOrNull { it.key.trim().lowercase() in setOf("default", "en") }
    ?.value
    ?.let { if (it.title.isNotBlank() || it.description.isNotBlank()) it else null }
}

private fun popopxNormalizeServerLocale(tag: String): String =
  tag.trim().replace('_', '-').lowercase()

private fun firstNonBlank(vararg values: String?): String? =
  values.firstOrNull { !it.isNullOrBlank() }

private fun popopxDefaultChannelResources(channelId: String): Pair<StringResource, StringResource>? = when (channelId) {
  "official_updates" -> MR.strings.channels_default_official_updates_title to
    MR.strings.channels_default_official_updates_description
  "security_notes" -> MR.strings.channels_default_security_notes_title to
    MR.strings.channels_default_security_notes_description
  "privacy_basics" -> MR.strings.channels_default_privacy_basics_title to
    MR.strings.channels_default_privacy_basics_description
  "mesh_handbook" -> MR.strings.channels_default_mesh_handbook_title to
    MR.strings.channels_default_mesh_handbook_description
  "creator_journal" -> MR.strings.channels_default_creator_journal_title to
    MR.strings.channels_default_creator_journal_description
  else -> null
}

private fun popopxChannelCategoryResource(category: PopopxChannelCategory): StringResource = when (category) {
  PopopxChannelCategory.OFFICIAL -> MR.strings.channels_category_official
  PopopxChannelCategory.PRIVACY -> MR.strings.channels_category_privacy
  PopopxChannelCategory.MESH -> MR.strings.channels_category_mesh
  PopopxChannelCategory.CREATORS -> MR.strings.channels_category_creators
}
