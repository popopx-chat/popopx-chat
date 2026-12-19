package chat.popopx.app.profile

import chat.popopx.common.profile.PopopxProfileBlock
import chat.popopx.common.profile.PopopxProfileDelivery
import chat.popopx.common.profile.PopopxProfileError
import chat.popopx.common.profile.PopopxProfileException
import chat.popopx.common.profile.PopopxProfileLimits
import chat.popopx.common.profile.PopopxProfileManifest
import chat.popopx.common.profile.PopopxProfileMedia
import chat.popopx.common.profile.PopopxProfileMediaKind
import chat.popopx.common.profile.PopopxProfilePayload
import chat.popopx.common.profile.PopopxProfileSendMode
import chat.popopx.common.profile.popopxProfileDecodeJson
import chat.popopx.common.profile.popopxProfileEncodeJson
import chat.popopx.common.profile.popopxProfileGraphemeCount
import chat.popopx.common.profile.popopxProfileOneLine
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The wire contract of an encrypted profile, pinned against `apps/ios/.../PersonalProfileModel.swift` and the
// Swift JSONEncoder oracle. The two fixtures below were printed by that oracle verbatim: they are what the iOS
// side actually writes, not what its source suggests it should.

private const val FULL_JSON =
  """{"blocks":[{"text":{"_0":"Hello there"}},{"image":{"_0":{"bytes":1024,"caption":"cap","kind":"image","mediaId":"img-1"}}},{"video":{"_0":{"bytes":2048,"durationSeconds":12,"kind":"video","mediaId":"vid-1"}}}],"deliveryMode":"fullMedia","enableAntiSpyCamera":true,"omittedMediaCount":0,"profileId":"0123abcd-0000-4000-8000-00000000abcd","profileVersion":"popopx_profile_v1","sendMode":"ephemeral","subtitle":"Backend \/ photography","title":"Zhang San","ttlSeconds":300,"unlockCredits":20,"updatedAt":1754894553.5}"""

private const val MINIMAL_JSON =
  """{"blocks":[{"text":{"_0":""}}],"deliveryMode":"meshTextOnly","enableAntiSpyCamera":false,"omittedMediaCount":3,"profileId":"ffffffff-0000-4000-8000-000000000000","profileVersion":"popopx_profile_v1","sendMode":"standard","title":"","ttlSeconds":0,"updatedAt":0}"""

// The third oracle fixture: a payload shaped like ours (explicit nulls, scientific-notation double) that Swift's
// JSONDecoder accepted. Our decoder has to accept the same shapes.
private const val KOTLIN_STYLE_JSON =
  """{"profileVersion":"popopx_profile_v1","profileId":"9999abcd-0000-4000-8000-00000000abcd","title":"T","subtitle":null,"sendMode":"standard","ttlSeconds":0,"deliveryMode":"fullMedia","omittedMediaCount":0,"enableAntiSpyCamera":false,"updatedAt":1.7548945535E9,"blocks":[{"text":{"_0":"x"}}],"unlockCredits":null}"""

/** What our encoder must write for the full fixture: same shape, same sorted keys, `/` left unescaped. */
private const val FULL_KOTLIN_GOLDEN =
  """{"blocks":[{"text":{"_0":"Hello there"}},{"image":{"_0":{"bytes":1024,"caption":"cap","kind":"image","mediaId":"img-1"}}},{"video":{"_0":{"bytes":2048,"durationSeconds":12,"kind":"video","mediaId":"vid-1"}}}],"deliveryMode":"fullMedia","enableAntiSpyCamera":true,"omittedMediaCount":0,"profileId":"0123abcd-0000-4000-8000-00000000abcd","profileVersion":"popopx_profile_v1","sendMode":"ephemeral","subtitle":"Backend / photography","title":"Zhang San","ttlSeconds":300,"unlockCredits":20,"updatedAt":1.7548945535E9}"""

class PopopxProfileModelTest {

  private fun base(): PopopxProfileManifest = PopopxProfileManifest(
    profileVersion = PopopxProfileLimits.VERSION,
    profileId = "0123abcd-0000-4000-8000-00000000abcd",
    title = "Zhang San",
    subtitle = "Backend / photography",
    sendMode = PopopxProfileSendMode.EPHEMERAL,
    ttlSeconds = 300,
    deliveryMode = PopopxProfileDelivery.FULL_MEDIA,
    omittedMediaCount = 0,
    enableAntiSpyCamera = true,
    unlockCredits = 20,
    updatedAt = 1_754_894_553.5,
    blocks = listOf(
      PopopxProfileBlock.Text("Hello there"),
      PopopxProfileBlock.Image(
        PopopxProfileMedia("img-1", PopopxProfileMediaKind.IMAGE, 1024, caption = "cap")
      ),
      PopopxProfileBlock.Video(
        PopopxProfileMedia("vid-1", PopopxProfileMediaKind.VIDEO, 2048, durationSeconds = 12)
      ),
    ),
  )

  private fun wireOf(manifest: PopopxProfileManifest): String = PopopxProfilePayload.make(manifest).wireString

  private fun rejection(block: () -> Unit): PopopxProfileError? = try {
    block()
    null
  } catch (e: PopopxProfileException) {
    e.error
  }

  // MARK: - oracle fixtures

  @Test
  fun swiftFixtureDecodesFieldByField() {
    val manifest = assertNotNull(popopxProfileDecodeJson(FULL_JSON.encodeToByteArray()))
    assertEquals(FULL_JSON_LIKE_MANIFEST, manifest)
  }

  @Test
  fun swiftMinimalFixtureOmitsNilFieldsAndDowngradesMedia() {
    val manifest = assertNotNull(popopxProfileDecodeJson(MINIMAL_JSON.encodeToByteArray()))
    assertEquals(PopopxProfileLimits.VERSION, manifest.profileVersion)
    assertEquals(PopopxProfileSendMode.STANDARD, manifest.sendMode)
    assertEquals(PopopxProfileDelivery.MESH_TEXT_ONLY, manifest.deliveryMode)
    assertEquals(0, manifest.ttlSeconds)
    assertEquals(3, manifest.omittedMediaCount)
    assertNull(manifest.subtitle)
    assertNull(manifest.unlockCredits)
    assertEquals(listOf(PopopxProfileBlock.Text("")), manifest.blocks)
  }

  @Test
  fun ourEncoderWritesTheSameShapeAndSortedKeys() {
    val manifest = assertNotNull(popopxProfileDecodeJson(FULL_JSON.encodeToByteArray()))
    assertEquals(FULL_KOTLIN_GOLDEN, popopxProfileEncodeJson(manifest).decodeToString())
    assertEquals(manifest, popopxProfileDecodeJson(popopxProfileEncodeJson(manifest)))
  }

  @Test
  fun explicitNullsAndScientificDoublesDecode() {
    val manifest = assertNotNull(popopxProfileDecodeJson(KOTLIN_STYLE_JSON.encodeToByteArray()))
    assertEquals("T", manifest.title)
    assertNull(manifest.subtitle)
    assertNull(manifest.unlockCredits)
    assertEquals(1_754_894_553.5, manifest.updatedAt)
    assertEquals(PopopxProfileDelivery.FULL_MEDIA, manifest.deliveryMode)
    assertEquals(listOf(PopopxProfileBlock.Text("x")), manifest.blocks)
  }

  @Test
  fun damagedJsonShapesAreRefusedWhole() {
    assertNull(popopxProfileDecodeJson(byteArrayOf()))
    assertNull(popopxProfileDecodeJson(byteArrayOf(0xC3.toByte(), 0x28)))
    assertNull(popopxProfileDecodeJson("[]".encodeToByteArray()))
    assertNull(popopxProfileDecodeJson("{}".encodeToByteArray()))
    // A block with two cases is ambiguous to Swift's synthesized decoder and is refused here as well.
    val twoKeys = FULL_JSON.replace(
      """{"text":{"_0":"Hello there"}}""",
      """{"text":{"_0":"Hello there"},"image":{"_0":{"bytes":1,"kind":"image","mediaId":"m"}}}""",
    )
    assertNull(popopxProfileDecodeJson(twoKeys.encodeToByteArray()))
    assertNull(popopxProfileDecodeJson(FULL_JSON.replace(""""kind":"image"""", """"kind":"png"""").encodeToByteArray()))
    assertNull(popopxProfileDecodeJson(FULL_JSON.replace(""""ttlSeconds":300""", """"ttlSeconds":-1""").encodeToByteArray()))
    assertNull(
      popopxProfileDecodeJson(
        FULL_JSON.replace("popopx_profile_v1", "popopx_profile_v2").encodeToByteArray()
      )
    )
    assertNull(
      popopxProfileDecodeJson(
        FULL_JSON.replace(""""title":"Zhang San"""", """"title":"${"a".repeat(41)}"""").encodeToByteArray()
      )
    )
  }

  @Test
  fun decodeCapsMatchTheIosBudgets() {
    val tooManyBlocks = base().copy(blocks = List(25) { PopopxProfileBlock.Text("x") })
    assertNull(popopxProfileDecodeJson(popopxProfileEncodeJson(tooManyBlocks)))
    val huge = base().copy(blocks = listOf(PopopxProfileBlock.Text("a".repeat(6_100))), unlockCredits = null)
    assertNull(popopxProfileDecodeJson(popopxProfileEncodeJson(huge)))
  }

  // MARK: - make

  @Test
  fun makeValidatesBeforeNormalizing() {
    assertTrue(rejection { PopopxProfilePayload.make(base().copy(profileVersion = "v2")) } is PopopxProfileError.UnknownVersion)
    assertTrue(
      rejection { PopopxProfilePayload.make(base().copy(blocks = List(25) { PopopxProfileBlock.Text("x") })) }
        is PopopxProfileError.TooManyBlocks
    )
    assertEquals(
      PopopxProfileError.OversizedTitle(41),
      rejection { PopopxProfilePayload.make(base().copy(title = "a".repeat(41))) },
    )
    assertEquals(
      PopopxProfileError.InvalidTTL(300),
      rejection { PopopxProfilePayload.make(base().copy(sendMode = PopopxProfileSendMode.STANDARD)) },
    )
    for (ttl in listOf(0, -1, 3_601)) {
      assertTrue(
        rejection { PopopxProfilePayload.make(base().copy(ttlSeconds = ttl)) } is PopopxProfileError.InvalidTTL
      )
    }
    assertNull(rejection { PopopxProfilePayload.make(base().copy(ttlSeconds = 1)) })
    assertNull(rejection { PopopxProfilePayload.make(base().copy(ttlSeconds = 3_600)) })
    val oversizedBytes = (rejection {
      PopopxProfilePayload.make(base().copy(blocks = listOf(PopopxProfileBlock.Text("a".repeat(6_100)))))
    } as? PopopxProfileError.OversizedJSON)?.bytes ?: 0
    assertTrue(oversizedBytes > PopopxProfileLimits.MAXIMUM_JSON_BYTES)
  }

  @Test
  fun titleCapCountsGraphemeClusters() {
    val family = "👨\u200D👩\u200D👧\u200D👦"
    assertEquals(40, popopxProfileGraphemeCount(family.repeat(40)))
    assertNull(rejection { PopopxProfilePayload.make(base().copy(title = family.repeat(40))) })
    assertEquals(
      PopopxProfileError.OversizedTitle(41),
      rejection { PopopxProfilePayload.make(base().copy(title = family.repeat(41))) },
    )
  }

  @Test
  fun graphemeVectorsMatchSwiftStringCount() {
    assertEquals(0, popopxProfileGraphemeCount(""))
    assertEquals(1, popopxProfileGraphemeCount("a"))
    assertEquals(2, popopxProfileGraphemeCount("ab"))
    assertEquals(1, popopxProfileGraphemeCount("👨\u200D👩\u200D👧\u200D👦"))
    assertEquals(1, popopxProfileGraphemeCount("🏳\uFE0F\u200D🌈"))
    assertEquals(1, popopxProfileGraphemeCount("👍🏽"))
    assertEquals(1, popopxProfileGraphemeCount("🇨🇳"))
    assertEquals(1, popopxProfileGraphemeCount("e\u0301"))
    assertEquals(2, popopxProfileGraphemeCount("👍🏽🇨🇳"))
  }

  @Test
  fun normalizationStopsTheContradictoryCombinations() {
    assertEquals(3_600, base().copy(ttlSeconds = 5_000).normalized().ttlSeconds)
    val standard = base().copy(sendMode = PopopxProfileSendMode.STANDARD, omittedMediaCount = 5)
    assertEquals(0, standard.normalized().ttlSeconds)
    assertEquals(0, standard.normalized().omittedMediaCount)
    val mesh = base().copy(deliveryMode = PopopxProfileDelivery.MESH_TEXT_ONLY, omittedMediaCount = 3)
    val meshNorm = mesh.normalized()
    assertEquals(3, meshNorm.omittedMediaCount)
    assertTrue(meshNorm.blocks.all { it is PopopxProfileBlock.Text })
    assertEquals(2, base().mediaCount)
  }

  @Test
  fun textOnlyRecordsTheDropAndIsIdempotent() {
    val downgraded = base().textOnly()
    assertEquals(PopopxProfileDelivery.MESH_TEXT_ONLY, downgraded.deliveryMode)
    assertEquals(2, downgraded.omittedMediaCount)
    assertEquals(listOf(PopopxProfileBlock.Text("Hello there")), downgraded.blocks)
    assertEquals(downgraded, downgraded.textOnly())
    val kept = downgraded.copy(omittedMediaCount = 5)
    assertEquals(5, kept.textOnly().omittedMediaCount)
  }

  // MARK: - wire

  @Test
  fun wireStringCarriesTheEnvelopeAndTheBody() {
    val payload = PopopxProfilePayload.make(base())
    assertEquals(1_754_894_553.5, payload.manifest.updatedAt)
    assertTrue(payload.wireString.startsWith("popopx://profile?mode=ephemeral&ttl=300&delivery=full&credits=20&data="))
    assertFalse(payload.wireString.contains("\n"))
    assertFalse(payload.wireString.contains(" "))
    assertTrue(payload.isEphemeral)
    assertTrue(payload.messageContent.split('\n').size == 2)
    assertEquals(payload.wireString, payload.messageContent.substringAfter("\n"))
    val free = PopopxProfilePayload.make(base().copy(unlockCredits = null))
    assertFalse(free.wireString.contains("credits="))
    val zero = PopopxProfilePayload.make(base().copy(unlockCredits = 0))
    assertFalse(zero.wireString.contains("credits="))
    val standard = PopopxProfilePayload.make(
      base().copy(sendMode = PopopxProfileSendMode.STANDARD, ttlSeconds = 0, unlockCredits = null)
    )
    assertTrue(standard.wireString.contains("mode=standard&ttl=0&delivery=full&data="))
    assertFalse(standard.isEphemeral)
  }

  @Test
  fun roundTripThroughParseKeepsTheManifest() {
    val payload = PopopxProfilePayload.make(base())
    assertEquals(payload.manifest, PopopxProfilePayload.parse(payload.wireString)?.manifest)
    val wrapped = "Some title (Burn after reading)\n" + payload.wireString
    assertEquals(payload.manifest, PopopxProfilePayload.parse(wrapped)?.manifest)
    assertEquals(payload.manifest, PopopxProfilePayload.parseToken(payload.wireString)?.manifest)
  }

  @Test
  fun lastTokenWinsSoTheLineAfterTheTitleIsTheOneRead() {
    val decoy = wireOf(
      base().copy(profileId = "deadbeef-0000-4000-8000-00000000dead", title = "Decoy", unlockCredits = null)
    )
    val real = wireOf(base())
    assertEquals("Zhang San", PopopxProfilePayload.parse("$decoy $real")?.manifest?.title)
  }

  @Test
  fun parseTokenRefusesWhatTheEnvelopeCannotSpell() {
    val wire = wireOf(base())
    assertNull(PopopxProfilePayload.parseToken(wire.replace("popopx://", "popopx2://")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("://profile", "://profiles")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("ttl=300", "ttl=+300")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("ttl=300", "ttl=03000")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("ttl=300", "ttl=")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("ttl=300", "ttl=３００")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("mode=ephemeral", "mode=%FF")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("mode=ephemeral", "mode=standard")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("delivery=full", "delivery=mesh")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("ttl=300", "ttl=3600")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("&data=", "&d%61ta=")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("&data=", "&data=!")))
    assertNull(PopopxProfilePayload.parseToken(wire.replace("&data=", "&data=" + "A".repeat(8_193))))
    assertNull(PopopxProfilePayload.parseToken("popopx://profile?mode=ephemeral"))
  }

  @Test
  fun parseTokenAcceptsTheLegalFormsOfEachField() {
    val wire = wireOf(base())
    // Leading zeros: four number characters, value 300 — Swift's Int("0300") and the envelope agreement both pass.
    val paddedTtl = PopopxProfilePayload.parseToken(wire.replace("ttl=300", "ttl=0300"))
    assertEquals(300, paddedTtl?.manifest?.ttlSeconds)
    // An unknown field is not a veto, a repeated one follows the last-wins dictionary rule.
    assertNotNull(PopopxProfilePayload.parseToken(wire.replace("&data=", "&foo=bar&data=")))
    assertNotNull(PopopxProfilePayload.parseToken(wire.replace("mode=ephemeral", "mode=standard&mode=ephemeral")))
    // Base64url padding is tolerated; find a body whose length needs it.
    var probe = base().copy(blocks = emptyList(), unlockCredits = 20)
    var padded: PopopxProfilePayload? = null
    for (extra in 0..8) {
      val candidate = wireOf(probe.copy(blocks = List(extra) { PopopxProfileBlock.Text("x") }))
      val data = candidate.substringAfter("&data=")
      val remainder = data.length % 4
      if (remainder == 2 || remainder == 3) {
        val pad = if (remainder == 2) "==" else "="
        padded = PopopxProfilePayload.parseToken(candidate + pad)
        break
      }
    }
    assertNotNull(padded, "no fixture needed padding; the walk itself is the assertion")
  }

  @Test
  fun creditsSlotKeepsTheIosIntSemantics() {
    val paid = wireOf(base())
    assertNull(PopopxProfilePayload.parseToken(paid.replace("&credits=20", "&credits=")))
    assertNull(PopopxProfilePayload.parseToken(paid.replace("&credits=20", "&credits=019")))
    assertNull(PopopxProfilePayload.parseToken(paid.replace("&credits=20", "&credits=0000020")))
    assertEquals(20, PopopxProfilePayload.parseToken(paid.replace("&credits=20", "&credits=020"))?.manifest?.unlockCredits)
    // Full-width digits are Nd to the gate but not to Swift's Int, so they carry no value at the slot.
    assertNull(PopopxProfilePayload.parseToken(paid.replace("&credits=20", "&credits=１２")))
    // Absent credits spells zero: the empty slot on a free profile is the Int("") == 0 quirk, not a rejection.
    val free = wireOf(base().copy(unlockCredits = null))
    val emptySlot = PopopxProfilePayload.parseToken(free.replace("&data=", "&credits=&data="))
    assertNotNull(emptySlot)
    assertNull(emptySlot.manifest.unlockCredits)
    val zeroSlot = PopopxProfilePayload.parseToken(free.replace("&data=", "&credits=０&data="))
    assertNotNull(zeroSlot)
    assertNull(PopopxProfilePayload.parseToken(free.replace("&data=", "&credits=5&data=")))
  }

  @Test
  fun copyHelpersResolveOnDesktop() {
    // The row copy and error lines go through the shipped moko bundle; the desktop runtime has to carry it.
    assertEquals(true, generalGetString(MR.strings.profile_unnamed).isNotBlank())
    assertEquals(true, generalGetString(MR.strings.profile_card_label_ephemeral).isNotBlank())
    assertEquals(true, PopopxProfileError.DamagedJSON.reasonText().isNotBlank())
    assertEquals(
      "👤 " + generalGetString(MR.strings.profile_degrade_tag) + " Zhang San X (" +
        generalGetString(MR.strings.profile_card_label_ephemeral) + ")",
      PopopxProfilePayload.make(base().copy(title = "Zhang  San\u3000X")).degradeLine,
    )
    assertEquals("a b c", popopxProfileOneLine("  a\u3000b\nc "))
    assertEquals(generalGetString(MR.strings.profile_unnamed), popopxProfileOneLine(" \u00A0 "))
    assertEquals(
      generalGetString(MR.strings.profile_ttl_none),
      PopopxProfilePayload.make(base().copy(sendMode = PopopxProfileSendMode.STANDARD, ttlSeconds = 0)).ttlText,
    )
  }

  companion object {
    private val FULL_JSON_LIKE_MANIFEST = PopopxProfileManifest(
      profileVersion = PopopxProfileLimits.VERSION,
      profileId = "0123abcd-0000-4000-8000-00000000abcd",
      title = "Zhang San",
      subtitle = "Backend / photography",
      sendMode = PopopxProfileSendMode.EPHEMERAL,
      ttlSeconds = 300,
      deliveryMode = PopopxProfileDelivery.FULL_MEDIA,
      omittedMediaCount = 0,
      enableAntiSpyCamera = true,
      unlockCredits = 20,
      updatedAt = 1_754_894_553.5,
      blocks = listOf(
        PopopxProfileBlock.Text("Hello there"),
        PopopxProfileBlock.Image(PopopxProfileMedia("img-1", PopopxProfileMediaKind.IMAGE, 1024, caption = "cap")),
        PopopxProfileBlock.Video(
          PopopxProfileMedia("vid-1", PopopxProfileMediaKind.VIDEO, 2048, durationSeconds = 12)
        ),
      ),
    )
  }
}
