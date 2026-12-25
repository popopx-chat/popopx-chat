package chat.popopx.app.chatlist

import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.Contact
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.GroupProfile
import chat.popopx.common.model.GroupType
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.NoteFolder
import chat.popopx.common.model.PublicGroupProfile
import chat.popopx.common.platform.base64ToBitmap
import chat.popopx.common.views.chatlist.PopopxChatListAvatar
import chat.popopx.common.views.chatlist.PopopxChatListAvatarChannelTag
import chat.popopx.common.views.chatlist.PopopxChatListAvatarContactFallbackTag
import chat.popopx.common.views.chatlist.PopopxChatListAvatarContactImageTag
import chat.popopx.common.views.chatlist.PopopxChatListAvatarGroupTag
import chat.popopx.common.views.chatlist.PopopxChatListAvatarKind
import chat.popopx.common.views.chatlist.PopopxChatListCachedBitmapCapacity
import chat.popopx.common.views.chatlist.PopopxChatListAvatarLocalTag
import chat.popopx.common.views.chatlist.PopopxChatListAvatarSize
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadge
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadgeDarkFill
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadgeDarkOutline
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadgeLightFill
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadgeLightOutline
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadgeSize
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadgeTag
import chat.popopx.common.views.chatlist.PopopxChatListUnreadBadgeTextTag
import chat.popopx.common.views.chatlist.popopxChatListAvatarKind
import chat.popopx.common.views.chatlist.popopxChatListAvatarStyle
import chat.popopx.common.views.chatlist.popopxChatListAvatarTag
import chat.popopx.common.views.chatlist.popopxChatListCachedImageBitmap
import chat.popopx.common.views.chatlist.popopxChatListUnreadBadgeShape
import chat.popopx.common.views.chatlist.popopxChatListUnreadBadgeStyle
import chat.popopx.common.views.chatlist.popopxChatListUnreadBadgeText
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private object AvatarBadgeInstantMotion : MotionDurationScale {
  override val scaleFactor = 0f
}

private fun ImageComposeScene.semanticsNodes(): List<SemanticsNode> {
  val scene = ImageComposeScene::class.java.getDeclaredField("scene").apply { isAccessible = true }.get(this)
  val owner = scene.javaClass.getDeclaredField("mainOwner").apply { isAccessible = true }.get(scene)
  val semanticsOwner = owner.javaClass.getMethod("getSemanticsOwner").invoke(owner) as SemanticsOwner
  return semanticsOwner.getAllSemanticsNodes(false)
}

private fun SemanticsNode.tag(): String? =
  config.getOrElseNullable(SemanticsProperties.TestTag) { null }

private fun SemanticsNode.texts(): List<String> =
  config.getOrElseNullable(SemanticsProperties.Text) { emptyList() }.orEmpty().map { it.text }

private fun SemanticsNode.descriptions(): List<String> =
  config.getOrElseNullable(SemanticsProperties.ContentDescription) { emptyList() }.orEmpty()

private fun List<SemanticsNode>.tagged(tag: String): SemanticsNode =
  single { it.tag() == tag }

private fun renderNodes(content: @Composable () -> Unit): List<SemanticsNode> =
  ImageComposeScene(
    width = 160,
    height = 160,
    density = Density(1f),
    coroutineContext = Dispatchers.Unconfined + AvatarBadgeInstantMotion,
  ) {
    MaterialTheme { content() }
  }.use { scene ->
    scene.render(0L)
    scene.semanticsNodes()
  }

private fun repoFile(relative: String): File {
  var dir: File? = File(System.getProperty("user.dir")).absoluteFile
  while (dir != null) {
    for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
      if (candidate.isFile) return candidate
    }
    dir = dir.parentFile
  }
  error("$relative not found walking up from ${System.getProperty("user.dir")}")
}

class PopopxChatListAvatarBadgeTest {
  private val avatarPngBase64 =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"

  private fun contactInfo(image: String? = null, name: String = "Alice"): ChatInfo.Direct {
    val profile = LocalProfile.sampleData.copy(
      profileId = 1,
      displayName = name,
      fullName = name,
      image = image,
    )
    val contact = Contact.sampleData.copy(
      contactId = 1,
      localDisplayName = name,
      profile = profile,
    )
    return ChatInfo.Direct(contact)
  }

  private fun groupInfo(channel: Boolean, useRelays: Boolean = false, name: String = "Team"): ChatInfo.Group {
    val publicGroup = if (channel) {
      PublicGroupProfile(
        groupType = GroupType.Channel,
        groupLink = "channel-link",
        publicGroupId = "channel-1",
      )
    } else {
      null
    }
    val profile = GroupProfile.sampleData.copy(
      displayName = name,
      fullName = name,
      publicGroup = publicGroup,
    )
    val info = GroupInfo.sampleData.copy(
      groupId = 7,
      localDisplayName = name,
      groupProfile = profile,
      useRelays = useRelays,
    )
    return ChatInfo.Group(info, groupChatScope = null)
  }

  private fun localInfo(): ChatInfo.Local = ChatInfo.Local(NoteFolder.sampleData)

  private fun renderAvatar(chatInfo: ChatInfo): List<SemanticsNode> =
    renderNodes { PopopxChatListAvatar(chatInfo, isDark = false) }

  @Test
  fun avatarKindPrioritizesContactImageAndSeparatesGroupFromChannel() {
    assertEquals(PopopxChatListAvatarKind.ContactImage, popopxChatListAvatarKind(contactInfo(avatarPngBase64)))
    assertEquals(PopopxChatListAvatarKind.ContactFallback, popopxChatListAvatarKind(contactInfo(null)))
    assertEquals(PopopxChatListAvatarKind.ContactFallback, popopxChatListAvatarKind(contactInfo("  ")))
    assertEquals(PopopxChatListAvatarKind.Group, popopxChatListAvatarKind(groupInfo(channel = false)))
    assertEquals(PopopxChatListAvatarKind.Channel, popopxChatListAvatarKind(groupInfo(channel = true)))
    assertEquals(PopopxChatListAvatarKind.Channel, popopxChatListAvatarKind(groupInfo(channel = false, useRelays = true)))
    assertEquals(PopopxChatListAvatarKind.LocalFolder, popopxChatListAvatarKind(localInfo()))
    assertEquals(PopopxChatListAvatarContactImageTag, popopxChatListAvatarTag(PopopxChatListAvatarKind.ContactImage))
    assertEquals(PopopxChatListAvatarContactFallbackTag, popopxChatListAvatarTag(PopopxChatListAvatarKind.ContactFallback))
    assertEquals(PopopxChatListAvatarGroupTag, popopxChatListAvatarTag(PopopxChatListAvatarKind.Group))
    assertEquals(PopopxChatListAvatarChannelTag, popopxChatListAvatarTag(PopopxChatListAvatarKind.Channel))
    assertEquals(PopopxChatListAvatarLocalTag, popopxChatListAvatarTag(PopopxChatListAvatarKind.LocalFolder))
  }

  @Test
  fun avatarRenderUsesUnifiedSizeDistinctTagsAndAccessibleDescriptions() {
    val contactImage = renderAvatar(contactInfo(avatarPngBase64))
    val contactImageNode = contactImage.tagged(PopopxChatListAvatarContactImageTag)
    assertEquals(PopopxChatListAvatarSize.value, contactImageNode.size.width.toFloat(), 0.01f)
    assertEquals(PopopxChatListAvatarSize.value, contactImageNode.size.height.toFloat(), 0.01f)
    assertTrue(contactImageNode.descriptions().any { it.contains(generalGetString(MR.strings.image_descr_profile_image)) })

    val contactFallback = renderAvatar(contactInfo(null))
    val contactFallbackNode = contactFallback.tagged(PopopxChatListAvatarContactFallbackTag)
    assertEquals(48, contactFallbackNode.size.width)
    assertEquals(48, contactFallbackNode.size.height)
    assertTrue(contactFallbackNode.descriptions().any { it.contains(generalGetString(MR.strings.icon_descr_profile_image_placeholder)) })

    val group = renderAvatar(groupInfo(channel = false))
    val groupNode = group.tagged(PopopxChatListAvatarGroupTag)
    assertEquals(48, groupNode.size.width)
    assertEquals(48, groupNode.size.height)
    assertTrue(groupNode.descriptions().any { it.contains(generalGetString(MR.strings.info_row_group)) })
    assertTrue(group.none { it.tag() == PopopxChatListAvatarChannelTag })

    val channel = renderAvatar(groupInfo(channel = true))
    val channelNode = channel.tagged(PopopxChatListAvatarChannelTag)
    assertEquals(48, channelNode.size.width)
    assertEquals(48, channelNode.size.height)
    assertTrue(channelNode.descriptions().any { it.contains(generalGetString(MR.strings.info_row_channel)) })
    assertTrue(channel.none { it.tag() == PopopxChatListAvatarGroupTag })

    val local = renderAvatar(localInfo())
    val localNode = local.tagged(PopopxChatListAvatarLocalTag)
    assertEquals(48, localNode.size.width)
    assertEquals(48, localNode.size.height)
    assertTrue(localNode.descriptions().any { it.contains(generalGetString(MR.strings.note_folder_local_display_name)) })
  }

  @Test
  fun groupAndChannelUseIndependentContainerPalettes() {
    val fallback = popopxChatListAvatarStyle(PopopxChatListAvatarKind.ContactFallback, isDark = false)
    val group = popopxChatListAvatarStyle(PopopxChatListAvatarKind.Group, isDark = false)
    val channel = popopxChatListAvatarStyle(PopopxChatListAvatarKind.Channel, isDark = false)
    assertNotEquals(group.container, channel.container)
    assertNotEquals(group.container, fallback.container)
    assertNotEquals(channel.container, fallback.container)
    assertNotEquals(group.icon, fallback.icon)
    assertNotEquals(channel.icon, fallback.icon)
    assertNotEquals(
      popopxChatListAvatarStyle(PopopxChatListAvatarKind.Group, isDark = false).container,
      popopxChatListAvatarStyle(PopopxChatListAvatarKind.Group, isDark = true).container,
    )
    assertNotEquals(
      popopxChatListAvatarStyle(PopopxChatListAvatarKind.Channel, isDark = false).container,
      popopxChatListAvatarStyle(PopopxChatListAvatarKind.Channel, isDark = true).container,
    )
    for (kind in PopopxChatListAvatarKind.entries) {
      for (dark in listOf(false, true)) {
        assertSame(
          popopxChatListAvatarStyle(kind, dark),
          popopxChatListAvatarStyle(kind, dark),
          "avatar style must be a cached object for $kind dark=$dark",
        )
      }
    }
  }

  @Test
  fun unreadBadgeTextHidesNonPositiveAndCapsAbove99() {
    assertNull(popopxChatListUnreadBadgeText(0))
    assertNull(popopxChatListUnreadBadgeText(-3))
    assertEquals("1", popopxChatListUnreadBadgeText(1))
    assertEquals("9", popopxChatListUnreadBadgeText(9))
    assertEquals("12", popopxChatListUnreadBadgeText(12))
    assertEquals("99", popopxChatListUnreadBadgeText(99))
    assertEquals("99+", popopxChatListUnreadBadgeText(100))
    assertEquals("99+", popopxChatListUnreadBadgeText(4_321))
    assertEquals(androidx.compose.foundation.shape.CircleShape, popopxChatListUnreadBadgeShape("1"))
    assertEquals(
      androidx.compose.foundation.shape.RoundedCornerShape(percent = 50),
      popopxChatListUnreadBadgeShape("12"),
    )
  }

  @Test
  fun unreadBadgeStyleUsesAlertRedWhiteBoldAndThemeSpecificOutline() {
    val light = popopxChatListUnreadBadgeStyle(isDark = false)
    val dark = popopxChatListUnreadBadgeStyle(isDark = true)
    assertEquals(Color(0xFFFF3B30), light.fill)
    assertEquals(Color(0xFFFF453A), dark.fill)
    assertEquals(PopopxChatListUnreadBadgeLightFill, light.fill)
    assertEquals(PopopxChatListUnreadBadgeDarkFill, dark.fill)
    assertEquals(Color.White, light.text)
    assertEquals(Color.White, dark.text)
    assertEquals(FontWeight.Bold, light.fontWeight)
    assertEquals(FontWeight.Bold, dark.fontWeight)
    assertTrue(light.borderWidth >= 1.5.dp && light.borderWidth <= 2.dp)
    assertTrue(dark.borderWidth >= 1.5.dp && dark.borderWidth <= 2.dp)
    assertEquals(PopopxChatListUnreadBadgeLightOutline, light.outline)
    assertEquals(PopopxChatListUnreadBadgeDarkOutline, dark.outline)
    assertNotEquals(light.fill, dark.fill)
    assertNotEquals(light.outline, dark.outline)
    assertSame(light, popopxChatListUnreadBadgeStyle(isDark = false))
    assertSame(dark, popopxChatListUnreadBadgeStyle(isDark = true))
    assertSame(
      popopxChatListUnreadBadgeShape("12"),
      popopxChatListUnreadBadgeShape("99+"),
      "multi-digit badges must share the cached capsule shape",
    )
  }

  @Test
  fun unreadBadgeComposableHidesAtZeroAndUsesCircleOrCapsuleByDigitCount() {
    val hidden = renderNodes {
      PopopxChatListUnreadBadge(unreadCount = 0, isDark = false)
    }
    assertTrue(hidden.none { it.tag() == PopopxChatListUnreadBadgeTag })
    assertTrue(hidden.none { it.tag() == PopopxChatListUnreadBadgeTextTag })

    val singleNodes = renderNodes {
      PopopxChatListUnreadBadge(unreadCount = 7, isDark = false)
    }
    val single = singleNodes.tagged(PopopxChatListUnreadBadgeTag)
    assertEquals(PopopxChatListUnreadBadgeSize.value.toInt(), single.size.width)
    assertEquals(PopopxChatListUnreadBadgeSize.value.toInt(), single.size.height)
    assertEquals(listOf("7"), singleNodes.tagged(PopopxChatListUnreadBadgeTextTag).texts())

    val twoDigitNodes = renderNodes {
      PopopxChatListUnreadBadge(unreadCount = 42, isDark = false)
    }
    val twoDigit = twoDigitNodes.tagged(PopopxChatListUnreadBadgeTag)
    assertEquals(18, twoDigit.size.height)
    assertTrue(twoDigit.size.width > twoDigit.size.height, "two digits must use a capsule wider than tall")
    assertEquals(listOf("42"), twoDigitNodes.tagged(PopopxChatListUnreadBadgeTextTag).texts())

    val cappedNodes = renderNodes {
      PopopxChatListUnreadBadge(unreadCount = 120, isDark = true)
    }
    val capped = cappedNodes.tagged(PopopxChatListUnreadBadgeTag)
    assertEquals(18, capped.size.height)
    assertTrue(capped.size.width > capped.size.height)
    assertEquals(listOf("99+"), cappedNodes.tagged(PopopxChatListUnreadBadgeTextTag).texts())
  }

  @Test
  fun avatarBitmapCacheDecodesOnceAndReusesTheBitmap() {
    val decodedBitmap = base64ToBitmap(avatarPngBase64)
    var decodes = 0
    val decode: (String) -> androidx.compose.ui.graphics.ImageBitmap? = {
      decodes += 1
      decodedBitmap
    }
    val key = "avatar-cache-hit-${System.nanoTime()}"
    assertSame(decodedBitmap, popopxChatListCachedImageBitmap(key, decode))
    assertSame(decodedBitmap, popopxChatListCachedImageBitmap(key, decode))
    assertEquals(1, decodes, "a cached avatar must not be decoded again on recomposition or row recycling")
  }

  @Test
  fun avatarBitmapCacheIsBoundedAndEvictsOldEntries() {
    val decodedBitmap = base64ToBitmap(avatarPngBase64)
    var decodes = 0
    val decode: (String) -> androidx.compose.ui.graphics.ImageBitmap? = {
      decodes += 1
      decodedBitmap
    }
    val prefix = "avatar-cache-evict-${System.nanoTime()}-"
    val keys = (0..PopopxChatListCachedBitmapCapacity).map { prefix + it }
    keys.forEach { key -> assertSame(decodedBitmap, popopxChatListCachedImageBitmap(key, decode)) }
    val fillDecodes = keys.size
    assertEquals(fillDecodes, decodes)
    assertSame(decodedBitmap, popopxChatListCachedImageBitmap(keys.first(), decode))
    assertEquals(fillDecodes + 1, decodes, "the oldest entry must be evicted once the cache is at capacity")
  }

  @Test
  fun chatPreviewWiresAndroidAvatarBadgeAndDropsTrailingNumericBadge() {
    fun stripped(relative: String): String = repoFile(relative).readText()
      .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
      .replace(Regex("//[^\\n]*"), " ")

    val preview = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ChatPreviewView.kt")
    for (token in listOf(
      "PopopxChatListAvatar(cInfo",
      "PopopxChatListUnreadBadge(",
      "Alignment.TopEnd",
      "offset(x = 4.dp, y = (-4).dp)",
      "else if (!appPlatform.isAndroid)",
      "popopxChatListCachedImageBitmap(mc.preview.image)",
      "popopxChatListCachedImageBitmap(image)",
    )) {
      assertTrue(token in preview, "ChatPreviewView must wire $token")
    }
    assertFalse("if (n > 99) \"99+\"" in preview, "Android numeric unread badge must not stay in the trailing slot")
    assertFalse("textColor = if (appPlatform.isAndroid)" in preview)

    val avatar = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/PopopxChatListAvatar.kt")
    for (token in listOf(
      "Icons.Rounded.Person",
      "Icons.Rounded.Groups",
      "Icons.Rounded.Campaign",
      "Icons.Rounded.Folder",
      "Color(0xFFFF3B30)",
      "Color(0xFFFF453A)",
      ".border(style.borderWidth, style.outline, shape)",
      "unreadCount <= 0 -> null",
      "unreadCount > 99 -> \"99+\"",
    )) {
      assertTrue(token in avatar, "PopopxChatListAvatar must contain $token")
    }
  }
}
