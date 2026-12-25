package chat.popopx.common.views.chatlist

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Person
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.platform.base64ToBitmap
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

internal val PopopxChatListAvatarSize = 48.dp

internal const val PopopxChatListAvatarContactImageTag = "chat_list_avatar_contact_image"
internal const val PopopxChatListAvatarContactFallbackTag = "chat_list_avatar_contact_default"
internal const val PopopxChatListAvatarGroupTag = "chat_list_avatar_group"
internal const val PopopxChatListAvatarChannelTag = "chat_list_avatar_channel"
internal const val PopopxChatListAvatarLocalTag = "chat_list_avatar_local"
internal const val PopopxChatListUnreadBadgeTag = "chat_list_unread_badge"
internal const val PopopxChatListUnreadBadgeTextTag = "chat_list_unread_badge_text"

internal val PopopxChatListUnreadBadgeLightFill = Color(0xFFFF3B30)
internal val PopopxChatListUnreadBadgeDarkFill = Color(0xFFFF453A)
internal val PopopxChatListUnreadBadgeTextColor = Color.White
internal val PopopxChatListUnreadBadgeLightOutline = Color.White
internal val PopopxChatListUnreadBadgeDarkOutline = Color(0xFF1C1C1E)
internal val PopopxChatListUnreadBadgeBorderWidth = 2.dp
internal val PopopxChatListUnreadBadgeSize = 18.dp

internal const val PopopxChatListCachedBitmapCapacity = 64

private val PopopxChatListAvatarContactLightStyle = PopopxChatListAvatarStyle(
  container = Color(0xFFE5E5EA),
  icon = Color(0xFF636366),
)
private val PopopxChatListAvatarContactDarkStyle = PopopxChatListAvatarStyle(
  container = Color(0xFF3A3A3C),
  icon = Color(0xFFC7C7CC),
)
private val PopopxChatListAvatarGroupLightStyle = PopopxChatListAvatarStyle(
  container = Color(0xFF248A3D),
  icon = Color.White,
)
private val PopopxChatListAvatarGroupDarkStyle = PopopxChatListAvatarStyle(
  container = Color(0xFF30A14E),
  icon = Color.White,
)
private val PopopxChatListAvatarChannelLightStyle = PopopxChatListAvatarStyle(
  container = Color(0xFFB25000),
  icon = Color.White,
)
private val PopopxChatListAvatarChannelDarkStyle = PopopxChatListAvatarStyle(
  container = Color(0xFFD9730D),
  icon = Color.White,
)
private val PopopxChatListAvatarLocalLightStyle = PopopxChatListAvatarStyle(
  container = Color(0xFF5856D6),
  icon = Color.White,
)
private val PopopxChatListAvatarLocalDarkStyle = PopopxChatListAvatarStyle(
  container = Color(0xFF7D7AFF),
  icon = Color.White,
)

private val PopopxChatListAvatarPersonIcon = Icons.Rounded.Person
private val PopopxChatListAvatarGroupIcon = Icons.Rounded.Groups
private val PopopxChatListAvatarChannelIcon = Icons.Rounded.Campaign
private val PopopxChatListAvatarLocalFolderIcon = Icons.Rounded.Folder
private val PopopxChatListAvatarDefaultIconModifier = Modifier.size(PopopxChatListAvatarSize * 0.56f)

private val PopopxChatListUnreadBadgeCapsuleShape: Shape = RoundedCornerShape(percent = 50)
private val PopopxChatListUnreadBadgeLightStyle = PopopxChatListUnreadBadgeStyle(
  fill = PopopxChatListUnreadBadgeLightFill,
  text = PopopxChatListUnreadBadgeTextColor,
  outline = PopopxChatListUnreadBadgeLightOutline,
  borderWidth = PopopxChatListUnreadBadgeBorderWidth,
  fontWeight = FontWeight.Bold,
)
private val PopopxChatListUnreadBadgeDarkStyle = PopopxChatListUnreadBadgeStyle(
  fill = PopopxChatListUnreadBadgeDarkFill,
  text = PopopxChatListUnreadBadgeTextColor,
  outline = PopopxChatListUnreadBadgeDarkOutline,
  borderWidth = PopopxChatListUnreadBadgeBorderWidth,
  fontWeight = FontWeight.Bold,
)
private val PopopxChatListUnreadBadgeCircleSizeModifier = Modifier.size(PopopxChatListUnreadBadgeSize)
private val PopopxChatListUnreadBadgeCapsuleSizeModifier =
  Modifier.height(PopopxChatListUnreadBadgeSize).widthIn(min = PopopxChatListUnreadBadgeSize)
private val PopopxChatListUnreadBadgeCapsulePaddingModifier = Modifier.padding(horizontal = 5.dp)
private val PopopxChatListUnreadBadgeTextModifier = Modifier.testTag(PopopxChatListUnreadBadgeTextTag)

private val PopopxChatListCachedBitmapLock = Any()
private val PopopxChatListCachedBitmap = LinkedHashMap<String, ImageBitmap>()

internal fun popopxChatListCachedImageBitmap(
  image: String,
  decode: (String) -> ImageBitmap? = { runCatching { base64ToBitmap(it) }.getOrNull() },
): ImageBitmap? = synchronized(PopopxChatListCachedBitmapLock) {
  val cache = PopopxChatListCachedBitmap
  if (cache.containsKey(image)) {
    val cached = cache.remove(image)
    if (cached != null) cache[image] = cached
    return@synchronized cached
  }
  val decoded = decode(image) ?: return@synchronized null
  if (cache.size >= PopopxChatListCachedBitmapCapacity) {
    cache.keys.firstOrNull()?.let { cache.remove(it) }
  }
  cache[image] = decoded
  decoded
}

internal enum class PopopxChatListAvatarKind {
  ContactImage,
  ContactFallback,
  Group,
  Channel,
  LocalFolder,
}

internal fun popopxChatListAvatarKind(chatInfo: ChatInfo): PopopxChatListAvatarKind = when (chatInfo) {
  is ChatInfo.Direct ->
    if (!chatInfo.image.isNullOrBlank()) PopopxChatListAvatarKind.ContactImage
    else PopopxChatListAvatarKind.ContactFallback
  is ChatInfo.Group ->
    if (chatInfo.groupInfo.isChannel || chatInfo.groupInfo.useRelays) PopopxChatListAvatarKind.Channel
    else PopopxChatListAvatarKind.Group
  is ChatInfo.Local -> PopopxChatListAvatarKind.LocalFolder
  else -> PopopxChatListAvatarKind.ContactFallback
}

internal fun popopxChatListAvatarTag(kind: PopopxChatListAvatarKind): String = when (kind) {
  PopopxChatListAvatarKind.ContactImage -> PopopxChatListAvatarContactImageTag
  PopopxChatListAvatarKind.ContactFallback -> PopopxChatListAvatarContactFallbackTag
  PopopxChatListAvatarKind.Group -> PopopxChatListAvatarGroupTag
  PopopxChatListAvatarKind.Channel -> PopopxChatListAvatarChannelTag
  PopopxChatListAvatarKind.LocalFolder -> PopopxChatListAvatarLocalTag
}

internal data class PopopxChatListAvatarStyle(
  val container: Color,
  val icon: Color,
)

internal fun popopxChatListAvatarStyle(kind: PopopxChatListAvatarKind, isDark: Boolean): PopopxChatListAvatarStyle =
  when (kind) {
    PopopxChatListAvatarKind.ContactImage,
    PopopxChatListAvatarKind.ContactFallback ->
      if (isDark) PopopxChatListAvatarContactDarkStyle else PopopxChatListAvatarContactLightStyle
    PopopxChatListAvatarKind.Group ->
      if (isDark) PopopxChatListAvatarGroupDarkStyle else PopopxChatListAvatarGroupLightStyle
    PopopxChatListAvatarKind.Channel ->
      if (isDark) PopopxChatListAvatarChannelDarkStyle else PopopxChatListAvatarChannelLightStyle
    PopopxChatListAvatarKind.LocalFolder ->
      if (isDark) PopopxChatListAvatarLocalDarkStyle else PopopxChatListAvatarLocalLightStyle
  }

internal fun popopxChatListUnreadBadgeText(unreadCount: Int): String? = when {
  unreadCount <= 0 -> null
  unreadCount > 99 -> "99+"
  else -> unreadCount.toString()
}

internal fun popopxChatListUnreadBadgeShape(text: String): Shape =
  if (text.length == 1) CircleShape else PopopxChatListUnreadBadgeCapsuleShape

internal data class PopopxChatListUnreadBadgeStyle(
  val fill: Color,
  val text: Color,
  val outline: Color,
  val borderWidth: Dp,
  val fontWeight: FontWeight,
)

internal fun popopxChatListUnreadBadgeStyle(isDark: Boolean): PopopxChatListUnreadBadgeStyle =
  if (isDark) PopopxChatListUnreadBadgeDarkStyle else PopopxChatListUnreadBadgeLightStyle

@Composable
private fun popopxChatListAvatarDescription(chatInfo: ChatInfo, kind: PopopxChatListAvatarKind): String {
  val typeDescription = when (kind) {
    PopopxChatListAvatarKind.ContactImage -> stringResource(MR.strings.image_descr_profile_image)
    PopopxChatListAvatarKind.ContactFallback -> stringResource(MR.strings.icon_descr_profile_image_placeholder)
    PopopxChatListAvatarKind.Group -> stringResource(MR.strings.info_row_group)
    PopopxChatListAvatarKind.Channel -> stringResource(MR.strings.info_row_channel)
    PopopxChatListAvatarKind.LocalFolder -> stringResource(MR.strings.note_folder_local_display_name)
  }
  val name = chatInfo.chatViewName.trim()
  return remember(kind, name, typeDescription) {
    if (name.isEmpty()) typeDescription else "$name, $typeDescription"
  }
}

@Composable
private fun PopopxChatListAvatarIcon(
  icon: ImageVector,
  style: PopopxChatListAvatarStyle,
  size: Dp,
) {
  Icon(
    imageVector = icon,
    contentDescription = null,
    tint = style.icon,
    modifier = if (size == PopopxChatListAvatarSize) {
      PopopxChatListAvatarDefaultIconModifier
    } else {
      Modifier.size(size * 0.56f)
    },
  )
}

@Composable
internal fun PopopxChatListAvatar(
  chatInfo: ChatInfo,
  modifier: Modifier = Modifier,
  size: Dp = PopopxChatListAvatarSize,
  isDark: Boolean = isInDarkTheme(),
) {
  val kind = popopxChatListAvatarKind(chatInfo)
  val style = popopxChatListAvatarStyle(kind, isDark)
  val description = popopxChatListAvatarDescription(chatInfo, kind)
  val accessibilityModifier = remember(description) {
    Modifier.semantics { contentDescription = description }
  }
  Box(
    modifier = modifier
      .size(size)
      .clip(CircleShape)
      .background(style.container, CircleShape)
      .testTag(popopxChatListAvatarTag(kind))
      .then(accessibilityModifier),
    contentAlignment = Alignment.Center,
  ) {
    when (kind) {
      PopopxChatListAvatarKind.ContactImage -> {
        val image = (chatInfo as? ChatInfo.Direct)?.image
        val bitmap = remember(image) { image?.let { popopxChatListCachedImageBitmap(it) } }
        if (bitmap != null) {
          Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
          )
        } else {
          PopopxChatListAvatarIcon(PopopxChatListAvatarPersonIcon, style, size)
        }
      }
      PopopxChatListAvatarKind.ContactFallback ->
        PopopxChatListAvatarIcon(PopopxChatListAvatarPersonIcon, style, size)
      PopopxChatListAvatarKind.Group ->
        PopopxChatListAvatarIcon(PopopxChatListAvatarGroupIcon, style, size)
      PopopxChatListAvatarKind.Channel ->
        PopopxChatListAvatarIcon(PopopxChatListAvatarChannelIcon, style, size)
      PopopxChatListAvatarKind.LocalFolder ->
        PopopxChatListAvatarIcon(PopopxChatListAvatarLocalFolderIcon, style, size)
    }
  }
}

@Composable
internal fun PopopxChatListUnreadBadge(
  unreadCount: Int,
  modifier: Modifier = Modifier,
  isDark: Boolean = isInDarkTheme(),
) {
  val text = popopxChatListUnreadBadgeText(unreadCount) ?: return
  val style = popopxChatListUnreadBadgeStyle(isDark)
  val singleDigit = text.length == 1
  val shape = popopxChatListUnreadBadgeShape(text)
  val textStyle = remember(style) {
    TextStyle(
      color = style.text,
      fontSize = 10.sp,
      lineHeight = 10.sp,
      fontWeight = style.fontWeight,
      textAlign = TextAlign.Center,
    )
  }
  Box(
    modifier = modifier
      .then(
        if (singleDigit) PopopxChatListUnreadBadgeCircleSizeModifier
        else PopopxChatListUnreadBadgeCapsuleSizeModifier
      )
      .testTag(PopopxChatListUnreadBadgeTag)
      .background(style.fill, shape)
      .border(style.borderWidth, style.outline, shape)
      .then(if (singleDigit) Modifier else PopopxChatListUnreadBadgeCapsulePaddingModifier),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = text,
      style = textStyle,
      maxLines = 1,
      softWrap = false,
      modifier = PopopxChatListUnreadBadgeTextModifier,
    )
  }
}
