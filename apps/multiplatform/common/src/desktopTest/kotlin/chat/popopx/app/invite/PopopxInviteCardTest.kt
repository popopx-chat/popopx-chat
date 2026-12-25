package chat.popopx.app.invite

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import chat.popopx.common.invite.PopopxInviteCard
import chat.popopx.common.invite.PopopxLinkCardInfo
import chat.popopx.common.invite.PopopxOpaqueInviteCodec
import chat.popopx.common.invite.popopxLinkCardInfo
import chat.popopx.common.invite.popopxLinkCardSecondLine
import chat.popopx.common.views.invite.PopopxInviteCardView
import com.popopxchat.popopx.Placed
import com.popopxchat.popopx.record
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val INVITATION_SHORT_KEY = "A".repeat(43)
private val INVITATION_LINK_ID = "bGluay1pZA"
private val INVITATION_SHORT = "https://relay.example.invalid/i#$INVITATION_LINK_ID/$INVITATION_SHORT_KEY"
private val INVITATION_SHORT_QUERY =
  "popopx:/i#$INVITATION_LINK_ID/$INVITATION_SHORT_KEY?h=relay.example.invalid,backup.example.invalid"
private const val INVITATION_FULL =
  "https://relay.example.invalid/invitation#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq&e2e=v%3D2-7%26x3dh%3DAA%2CBB"
private const val INVITATION_FULL_POPOPX =
  "popopx:/invitation#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq&e2e=v%3D2-7%26x3dh%3DAA%2CBB"
private const val CONTACT_FULL =
  "https://relay.example.invalid/contact#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq"

private val sealedNonce = ByteArray(PopopxOpaqueInviteCodec.NONCE_BYTES) { (it + 17).toByte() }

private fun sealed(link: String): String =
  checkNotNull(PopopxOpaqueInviteCodec.linkFor(link, sealedNonce))

private object InviteCardInstantMotion : MotionDurationScale {
  override val scaleFactor = 0f
}

private fun inviteScene(content: @Composable () -> Unit): ImageComposeScene =
  ImageComposeScene(
    width = 400,
    height = 500,
    density = Density(1f),
    coroutineContext = Dispatchers.Unconfined + InviteCardInstantMotion,
    content = content,
  )

private fun ImageComposeScene.tap(x: Float, y: Float) {
  sendPointerEvent(PointerEventType.Press, Offset(x, y), type = PointerType.Touch)
  sendPointerEvent(PointerEventType.Release, Offset(x, y), type = PointerType.Touch)
  render(1_000_000_000L)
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

private fun stripKotlinComments(text: String): String = text
  .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
  .replace(Regex("//[^\n]*"), " ")

private fun percentEncode(value: String): String {
  val allowed = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
  val hex = "0123456789ABCDEF"
  return buildString {
    for (byte in value.encodeToByteArray()) {
      val code = byte.toInt() and 0xFF
      val char = code.toChar()
      if (char in allowed) {
        append(char)
      } else {
        append('%').append(hex[code shr 4]).append(hex[code and 0x0F])
      }
    }
  }
}

private fun fullInvitationWithData(json: String): String =
  "https://relay.example.invalid/invitation#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq" +
    "&e2e=v%3D2-7%26x3dh%3DAA%2CBB&data=${percentEncode(json)}"

private fun fullContactWithData(json: String): String =
  "https://relay.example.invalid/contact#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq" +
    "&data=${percentEncode(json)}"

class PopopxInviteCardTest {
  @Test
  fun recognizesStrictFullInvitationLinksInBothSpellings() {
    val https = assertNotNull(PopopxInviteCard.detect(INVITATION_FULL))
    assertEquals(INVITATION_FULL, https.link)
    assertEquals("0FF1-81CA", https.summary)

    val popopx = assertNotNull(PopopxInviteCard.detect(INVITATION_FULL_POPOPX))
    assertEquals(INVITATION_FULL_POPOPX, popopx.link)
    assertTrue(Regex("^[0-9A-F]{4}-[0-9A-F]{4}$").matches(popopx.summary))
  }

  @Test
  fun recognizesStrictInvitationShortLinks() {
    val https = assertNotNull(PopopxInviteCard.detect(INVITATION_SHORT))
    assertEquals(INVITATION_SHORT, https.link)
    assertEquals("8F76-8D7D", https.summary)
    assertFalse(https.summary.contains("relay", ignoreCase = true))
    assertFalse(https.summary.contains("example", ignoreCase = true))
    assertFalse(https.summary.contains(INVITATION_LINK_ID))
    assertFalse(https.summary.contains(INVITATION_SHORT_KEY))

    val query = assertNotNull(PopopxInviteCard.detect(INVITATION_SHORT_QUERY))
    assertEquals(INVITATION_SHORT_QUERY, query.link)
    assertTrue(Regex("^[0-9A-F]{4}-[0-9A-F]{4}$").matches(query.summary))
  }

  @Test
  fun recognizesSealedInvitationLinksAndKeepsTheOriginalShare() {
    val sealedFull = sealed(INVITATION_FULL)
    val fullCard = assertNotNull(PopopxInviteCard.detect(sealedFull))
    assertEquals(sealedFull, fullCard.link, "the share keeps its sealed envelope for the connect funnel")
    assertTrue(Regex("^[0-9A-F]{4}-[0-9A-F]{4}$").matches(fullCard.summary))
    assertFalse(fullCard.summary.contains("relay", ignoreCase = true))
    assertFalse(fullCard.summary.contains("example", ignoreCase = true))

    val sealedShort = sealed(INVITATION_SHORT)
    val shortCard = assertNotNull(PopopxInviteCard.detect(sealedShort))
    assertEquals(sealedShort, shortCard.link)

    val sealedQuery = sealed(INVITATION_SHORT_QUERY)
    val queryCard = assertNotNull(PopopxInviteCard.detect(sealedQuery))
    assertEquals(sealedQuery, queryCard.link)
  }

  @Test
  fun trimsSurroundingWhitespaceButRejectsProseAndNonAscii() {
    val wrapped = assertNotNull(PopopxInviteCard.detect("  \n$INVITATION_FULL\t "))
    assertEquals(INVITATION_FULL, wrapped.link)
    assertEquals("0FF1-81CA", wrapped.summary)

    val rejected = listOf(
      "join $INVITATION_FULL",
      "Invitation: $INVITATION_FULL",
      "$INVITATION_FULL extra",
      "$INVITATION_FULL\nsecond line",
      "${INVITATION_FULL}\u00A0tail",
      "${INVITATION_FULL}中",
      "https://relay.example.invalid/" + "a".repeat(9_000),
    )
    for (text in rejected) {
      assertNull(PopopxInviteCard.detect(text), "must stay plain text: $text")
    }
  }

  @Test
  fun rejectsContactLinksMalformedEnvelopesAndOrdinaryUrls() {
    val rejected = listOf(
      "",
      "   ",
      "hello",
      "https://relay.example.invalid/path",
      CONTACT_FULL,
      "https://relay.example.invalid/c#$INVITATION_SHORT_KEY",
      "https://relay.example.invalid/a#$INVITATION_SHORT_KEY",
      "popopx:/c#$INVITATION_SHORT_KEY?h=relay.example.invalid",
      "https://relay.example.invalid/i#$INVITATION_SHORT_KEY",
      "https://relay.example.invalid/i#/$INVITATION_SHORT_KEY",
      "https://relay.example.invalid/i#$INVITATION_LINK_ID/",
      "https://relay.example.invalid/i#$INVITATION_LINK_ID/${"A".repeat(42)}",
      "https://relay.example.invalid/i#$INVITATION_LINK_ID/$INVITATION_SHORT_KEY/more",
      "https://relay.example.invalid/i#${INVITATION_LINK_ID}=/$INVITATION_SHORT_KEY",
      "https://relay.example.invalid/i#$INVITATION_LINK_ID/${"A".repeat(42)}+",
      "https://relay.example.invalid/i#A1b2C3d4E5f6G7h8I9j0",
      INVITATION_FULL.substringBefore("&e2e="),
      "https://relay.example.invalid/bogus#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq&e2e=v%3D2-7%26x3dh%3DAA%2CBB",
      "http://relay.example.invalid/invitation#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq&e2e=v%3D2-7%26x3dh%3DAA%2CBB",
    )
    for (text in rejected) {
      assertNull(PopopxInviteCard.detect(text), "must not render a card for: $text")
    }

    assertNull(PopopxInviteCard.detect(null))
    assertNull(PopopxInviteCard.detect(sealed(CONTACT_FULL)), "a sealed contact link is not an invitation")
    assertNull(PopopxInviteCard.detect(sealed("https://relay.example.invalid/c#$INVITATION_SHORT_KEY")))
  }

  @Test
  fun damagedSealedInvitationIsNotACard() {
    val sealed = sealed(INVITATION_FULL)
    val prefix = PopopxOpaqueInviteCodec.LINK_PREFIX
    assertTrue(sealed.startsWith(prefix))
    val first = sealed[prefix.length]
    val flipped = (if (first == 'A') 'B' else 'A')
    val tampered = prefix + flipped + sealed.substring(prefix.length + 1)
    assertNull(PopopxInviteCard.detect(tampered), "a tampered envelope must stay plain text")
    assertNull(PopopxInviteCard.detect(sealed.dropLast(1)), "a truncated envelope must stay plain text")
  }

  @Test
  fun tappingHeaderAndConnectButtonRoutesTheOriginalLinkOnceEach() {
    val card = assertNotNull(PopopxInviteCard.detect(sealed(INVITATION_FULL)))
    val clicked = mutableListOf<String>()
    val bounds = mutableMapOf<String, Placed>()
    inviteScene {
      MaterialTheme {
        Box(Modifier.fillMaxSize().background(Color.White)) {
          PopopxInviteCardView(
            card,
            Modifier.padding(16.dp).record(bounds, "card"),
          ) { clicked += it }
        }
      }
    }.use { scene ->
      scene.render(0)
      scene.render(1_000_000_000L)
      val placed = bounds.getValue("card")
      assertTrue(placed.width >= 48, "invite card width ${placed.width} must meet the 48dp touch target")
      assertTrue(placed.height >= 48, "invite card height ${placed.height} must meet the 48dp touch target")

      scene.tap(placed.x + 24f, placed.y + 24f)
      assertEquals(listOf(card.link), clicked, "a tap on the header area connects with the card link")

      scene.tap(placed.x + placed.width / 2f, placed.y + placed.height - 40f)
      assertEquals(listOf(card.link, card.link), clicked, "a tap on the Connect button connects with the card link")
    }
  }

  @Test
  fun extractsEmbeddedNicknameFromLinkDataAndPrefersItOverTheLinkedContact() {
    val invitation = fullInvitationWithData(
      """{"profile":{"displayName":"Alice Smith","fullName":"Alice S"}}"""
    )
    val card = assertNotNull(PopopxInviteCard.detect(invitation, "Linked Contact"))
    assertEquals("Alice Smith", card.displayName)

    val sealedCard = assertNotNull(PopopxInviteCard.detect(sealed(invitation), "Linked Contact"))
    assertEquals("Alice Smith", sealedCard.displayName)

    assertEquals(
      PopopxLinkCardInfo(isConnectLink = true, displayName = "Alice Smith"),
      popopxLinkCardInfo(invitation, "Linked Contact"),
    )

    val contact = fullContactWithData("""{"profile":{"displayName":"Bob 中村"}}""")
    assertEquals(PopopxLinkCardInfo(isConnectLink = true, displayName = "Bob 中村"), popopxLinkCardInfo(contact))
    assertNull(PopopxInviteCard.detect(contact), "a contact link is still not an invitation card")

    val relay = fullInvitationWithData("""{"relayProfile":{"displayName":"Relay Alice"}}""")
    assertEquals("Relay Alice", popopxLinkCardInfo(relay).displayName)

    val group = fullInvitationWithData("""{"groupProfile":{"displayName":"Team"}}""")
    assertEquals("Team", popopxLinkCardInfo(group).displayName)
  }

  @Test
  fun fallsBackToLinkedContactNameOrFriendlyHintAndKeepsOrdinaryUrls() {
    val friendly = "Encrypted connection invitation · Tap to connect"
    val shortInfo = popopxLinkCardInfo(INVITATION_SHORT, "Alex")
    assertEquals(PopopxLinkCardInfo(isConnectLink = true, displayName = "Alex"), shortInfo)
    assertNull(PopopxInviteCard.detect(INVITATION_SHORT)?.displayName)
    assertEquals("Alex", PopopxInviteCard.detect(INVITATION_SHORT, "Alex")?.displayName)

    val sealedShort = sealed(INVITATION_SHORT)
    assertEquals(PopopxLinkCardInfo(isConnectLink = true, displayName = "Alex"), popopxLinkCardInfo(sealedShort, "Alex"))

    val contactShort = "https://relay.example.invalid/c#$INVITATION_SHORT_KEY"
    assertEquals(PopopxLinkCardInfo(isConnectLink = true, displayName = "Alex"), popopxLinkCardInfo(contactShort, "Alex"))
    assertEquals(PopopxLinkCardInfo(isConnectLink = false, displayName = null), popopxLinkCardInfo("https://example.com/notes", "Alex"))

    assertEquals("Alex", popopxLinkCardSecondLine(INVITATION_SHORT, "Alex", friendly))
    assertEquals(friendly, popopxLinkCardSecondLine(INVITATION_SHORT, null, friendly))
    assertEquals(friendly, popopxLinkCardSecondLine(INVITATION_SHORT, "   ", friendly))
    assertEquals(friendly, popopxLinkCardSecondLine(CONTACT_FULL, null, friendly))
    assertEquals("https://example.com/notes", popopxLinkCardSecondLine("https://example.com/notes", "Alex", friendly))
    assertEquals("Alex", popopxLinkCardSecondLine(CONTACT_FULL, "Alex", friendly))

    val malformed = fullInvitationWithData("{not json")
    val malformedCard = assertNotNull(PopopxInviteCard.detect(malformed))
    assertNull(malformedCard.displayName)
    assertEquals("Fallback", popopxLinkCardSecondLine(malformed, "Fallback", friendly))
    assertEquals(friendly, popopxLinkCardSecondLine(malformed, null, friendly))

    val blankName = fullInvitationWithData("""{"profile":{"displayName":"   "}}""")
    assertNull(assertNotNull(PopopxInviteCard.detect(blankName)).displayName)
  }

  @Test
  fun chatRowAndListPreviewAreWiredToTheInviteCard() {
    fun stripped(relative: String): String = stripKotlinComments(repoFile(relative).readText())
    val framed = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chat/item/FramedItemView.kt")
    assertNotNull(Regex("val linkedDisplayName = \\(chatInfo as\\? ChatInfo\\.Direct\\)\\?\\.contact\\?\\.displayName").find(framed))
    assertNotNull(Regex("val inviteCard = if \\(appPlatform\\.isAndroid\\)\\s*remember\\(text, linkedDisplayName\\) \\{ PopopxInviteCard\\.detect\\(text, linkedDisplayName\\) \\} else null").find(framed))
    assertNotNull(
      Regex("PopopxInviteCardView\\(inviteCard\\) \\{ link ->\\s*withBGApi \\{ planAndConnect\\(chat\\.remoteHostId, link, close = null\\) \\}").find(framed),
      "the invite card tap must route through the existing connect confirmation funnel",
    )
    assertTrue(framed.indexOf("PopopxInviteCardView(inviteCard)") > framed.indexOf("PopopxNodeResultCardView(nodeResultCard)"))

    val preview = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ChatPreviewView.kt")
    assertTrue("PopopxInviteCard.detect(it)" in preview)
    assertTrue("MR.strings.popopx_invite_card_chat_preview" in preview)

    val linkPreviews = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/helpers/LinkPreviews.kt")
    assertTrue("popopxLinkCardSecondLine(linkPreview.uri, linkedDisplayName, connectHint)" in linkPreviews)
    assertTrue("MR.strings.popopx_invite_card_chat_preview" in linkPreviews)
    assertFalse(
      Regex("Text\\(\\s*linkPreview\\.uri").containsMatchIn(linkPreviews),
      "the link preview cards must never render the raw URI as their second line",
    )
    assertTrue("ChatItemLinkView(mc.preview, showMenu, linkedDisplayName = linkedDisplayName" in framed)
  }
}
