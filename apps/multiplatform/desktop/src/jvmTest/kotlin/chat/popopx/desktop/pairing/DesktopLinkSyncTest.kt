package chat.popopx.desktop.pairing

import chat.popopx.common.model.ConditionsAcceptance
import chat.popopx.common.model.ServerOperator
import chat.popopx.common.model.ServerRoles
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.desktop.pairing.DesktopLinkSync.Stage
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLinkSyncTest {
  @AfterTest
  fun resetSync() {
    DesktopLinkSync.reset()
  }

  private fun operator(id: Long, enabled: Boolean = true, smp: ServerRoles = ServerRoles(false, false, false), xftp: ServerRoles = ServerRoles(false, false, false)) =
    ServerOperator(
      operatorId = id,
      operatorTag = null,
      tradeName = "op$id",
      legalName = null,
      serverDomains = emptyList(),
      conditionsAcceptance = ConditionsAcceptance.Accepted(null, false),
      enabled = enabled,
      smpRoles = smp,
      xftpRoles = xftp,
    )

  @Test
  fun progressPercentagesMatchTheScanCardSpec() {
    assertEquals(0, Stage.Idle.percent)
    assertEquals(25, Stage.Tunnel.percent)
    assertEquals(50, Stage.Profile.percent)
    assertEquals(85, Stage.Directory.percent)
    assertEquals(100, Stage.Done.percent)
  }

  @Test
  fun handshakeStartsAtTunnelAndProgressNeverRegresses() {
    DesktopLinkSync.begin("Pixel")
    assertEquals(Stage.Tunnel, DesktopLinkSync.stage)
    assertEquals("Pixel", DesktopLinkSync.phoneName)
    DesktopLinkSync.advanceTo(Stage.Profile)
    assertEquals(Stage.Profile, DesktopLinkSync.stage)
    DesktopLinkSync.advanceTo(Stage.Tunnel)
    assertEquals(Stage.Profile, DesktopLinkSync.stage)
    DesktopLinkSync.finish()
    assertEquals(Stage.Done, DesktopLinkSync.stage)
    DesktopLinkSync.advanceTo(Stage.Directory)
    assertEquals(Stage.Done, DesktopLinkSync.stage)
  }

  @Test
  fun profileSnapshotEnvelopeAdvancesToFiftyPercent() {
    DesktopLinkSync.begin("Pixel")
    DesktopLinkSync.noteEnvelope(PopopxDeviceSync.Kind.REVOKE)
    assertEquals(Stage.Tunnel, DesktopLinkSync.stage)
    DesktopLinkSync.noteEnvelope(PopopxDeviceSync.Kind.PROFILE_SNAPSHOT)
    assertEquals(Stage.Profile, DesktopLinkSync.stage)
  }

  @Test
  fun entitlementAndRevokeEnvelopesNeverAdvanceTheImportStage() {
    DesktopLinkSync.begin("Pixel")
    DesktopLinkSync.noteEnvelope(PopopxDeviceSync.Kind.ENTITLEMENT_SNAPSHOT)
    assertEquals(Stage.Tunnel, DesktopLinkSync.stage)
    DesktopLinkSync.noteEnvelope(PopopxDeviceSync.Kind.REVOKE)
    assertEquals(Stage.Tunnel, DesktopLinkSync.stage)
  }

  @Test
  fun anyDirectoryEnvelopeAdvancesToEightyFivePercent() {
    val directoryKinds = listOf(
      PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
      PopopxDeviceSync.Kind.GROUPS_SNAPSHOT,
      PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT,
      PopopxDeviceSync.Kind.SERVICE_ACCOUNTS_SNAPSHOT,
      PopopxDeviceSync.Kind.MESSAGE,
      PopopxDeviceSync.Kind.READ_RECEIPT,
      PopopxDeviceSync.Kind.RECALL,
      PopopxDeviceSync.Kind.HISTORY_SNAPSHOT,
    )
    directoryKinds.forEach { kind ->
      DesktopLinkSync.begin("Pixel")
      DesktopLinkSync.noteEnvelope(kind)
      assertEquals(Stage.Directory, DesktopLinkSync.stage, "kind $kind")
    }
  }

  @Test
  fun storedSnapshotIsExposedForCompletionAndHotUpdate() {
    val snap = DesktopLinkSync.PhoneProfileSnapshot("Alice", "Alice Chen", "hi", null)
    DesktopLinkSync.begin("Pixel")
    DesktopLinkSync.noteSnapshot(snap)
    assertEquals(snap, DesktopLinkSync.snapshot)
    assertEquals(Stage.Profile, DesktopLinkSync.stage)
    DesktopLinkSync.begin("Pixel")
    assertNull(DesktopLinkSync.snapshot)
    assertEquals(Stage.Tunnel, DesktopLinkSync.stage)
  }

  @Test
  fun completionPrefersSnapshotThenPhoneNameThenFallback() {
    val snap = DesktopLinkSync.PhoneProfileSnapshot("Alice", "Alice Chen", "bio", "aGVsbG8=")
    val fromSnapshot = DesktopLinkSync.planLinkCompletion("Pixel", snap)
    assertEquals(DesktopLinkSync.Source.Snapshot, fromSnapshot.source)
    assertEquals("Alice", fromSnapshot.displayName)
    assertEquals("Alice Chen", fromSnapshot.fullName)
    assertEquals("bio", fromSnapshot.shortDescr)
    assertEquals("aGVsbG8=", fromSnapshot.image)

    val fromPhone = DesktopLinkSync.planLinkCompletion("  Pixel 7  ", null)
    assertEquals(DesktopLinkSync.Source.PhoneName, fromPhone.source)
    assertEquals("Pixel 7", fromPhone.displayName)

    val fromBlank = DesktopLinkSync.planLinkCompletion("   ", null)
    assertEquals(DesktopLinkSync.Source.Fallback, fromBlank.source)
    assertEquals(DesktopLinkSync.FALLBACK_DISPLAY_NAME, fromBlank.displayName)

    // A blank snapshot name must not shadow the link datagram's phone name.
    val blankSnap = DesktopLinkSync.PhoneProfileSnapshot("   ")
    assertEquals(DesktopLinkSync.Source.PhoneName, DesktopLinkSync.planLinkCompletion("Pixel", blankSnap).source)
  }

  @Test
  fun scanLinkNeverRoutesToAWizardStage() {
    val wizardStages = setOf(
      OnboardingStage.Step2_CreateProfile,
      OnboardingStage.Step2_5_SetupDatabasePassphrase,
      OnboardingStage.Step3_ChooseServerOperators,
      OnboardingStage.Step4_NetworkCommitments,
    )
    val plans = listOf(
      DesktopLinkSync.planLinkCompletion("Pixel", DesktopLinkSync.PhoneProfileSnapshot("Alice")),
      DesktopLinkSync.planLinkCompletion("Pixel", null),
      DesktopLinkSync.planLinkCompletion("", null),
    )
    plans.forEach { plan ->
      assertEquals(OnboardingStage.OnboardingComplete, plan.targetStage)
      assertTrue(plan.targetStage !in wizardStages)
    }
  }

  @Test
  fun profilePayloadToleratesOptionalFields() {
    val minimal = DesktopLinkSync.PhoneProfileSnapshot.fromPayload(mapOf("displayName" to " Alice "))
    assertEquals("Alice", minimal?.displayName)
    assertEquals("", minimal?.fullName)
    assertNull(minimal?.shortDescr)
    assertNull(minimal?.image)

    assertNull(DesktopLinkSync.PhoneProfileSnapshot.fromPayload(mapOf("fullName" to "Alice Chen")))
    assertNull(DesktopLinkSync.PhoneProfileSnapshot.fromPayload(mapOf("displayName" to "   ")))
  }

  @Test
  fun profilePayloadAcceptsTheOlderBioAndAvatarAliases() {
    val snap = assertNotNull(
      DesktopLinkSync.PhoneProfileSnapshot.fromPayload(
        mapOf("displayName" to "Alice", "bio" to "building things", "avatar" to "aGVsbG8="),
      ),
    )
    assertEquals("building things", snap.shortDescr)
    assertEquals("aGVsbG8=", snap.image, "the avatar alias lands as the profile image")
  }

  @Test
  fun avatarSanitizerStripsDataUriPrefixesAndRepairsPadding() {
    val snap = DesktopLinkSync.PhoneProfileSnapshot
    // The transport wraps the image in a data: URI and the body lost its padding; both are repaired.
    assertEquals("aGVsbG8", snap.sanitizeAvatar("data:image/png;base64,aGVsbG8"))
    assertEquals("aGVsbG8=", snap.sanitizeAvatar("aGVsbG8=\n"))
    assertNull(snap.sanitizeAvatar("data:image/png;base64,"), "an empty body is no avatar")
    assertNull(snap.sanitizeAvatar("!!!not-base64!!!"), "an undecodable body is dropped")
  }

  @Test
  fun oversizedAvatarsAreDroppedAtTheCap() {
    val encoded = Base64.getEncoder().encodeToString(ByteArray(DesktopLinkSync.PhoneProfileSnapshot.MAX_AVATAR_BYTES + 1))
    assertNull(DesktopLinkSync.PhoneProfileSnapshot.sanitizeAvatar(encoded))
    // The control: a body right at the cap still lands.
    val atCap = Base64.getEncoder().encodeToString(ByteArray(DesktopLinkSync.PhoneProfileSnapshot.MAX_AVATAR_BYTES))
    assertNotNull(DesktopLinkSync.PhoneProfileSnapshot.sanitizeAvatar(atCap))
  }

  @Test
  fun aNamedAvatarHashMustMatchOrOnlyTheImageIsDropped() {
    val image = "aGVsbG8="
    val hash = MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(image))
      .joinToString("") { b -> "%02x".format(b) }

    val withHash = assertNotNull(
      DesktopLinkSync.PhoneProfileSnapshot.fromPayload(
        mapOf("displayName" to "Alice", "bio" to "b", "avatar" to image, "avatarHash" to hash.uppercase()),
      ),
    )
    assertEquals(image, withHash.image, "a matching hash (any case) keeps the avatar")

    val mismatch = assertNotNull(
      DesktopLinkSync.PhoneProfileSnapshot.fromPayload(
        mapOf("displayName" to "Alice", "bio" to "b", "image" to image, "imageHash" to "0".repeat(64)),
      ),
    )
    assertNull(mismatch.image, "a mismatched avatar is dropped…")
    assertEquals("Alice", mismatch.displayName, "…but the identity frame itself still lands")
    assertEquals("b", mismatch.shortDescr)
  }

  @Test
  fun operatorPlanKeepsSelectionAndFillsMissingRolesOnFirstEnabled() {
    val plan = DesktopLinkSync.planEnabledOperators(
      listOf(operator(1), operator(2), operator(3)),
      selected = setOf(2L),
    )!!
    assertEquals(listOf(false, true, false), plan.map { it.enabled })
    val picked = plan[1]
    assertTrue(picked.smpRoles.storage && picked.smpRoles.proxy)
    assertTrue(picked.xftpRoles.storage && picked.xftpRoles.proxy)

    assertNull(DesktopLinkSync.planEnabledOperators(listOf(operator(1)), emptySet()))
    assertNull(DesktopLinkSync.planEnabledOperators(emptyList(), setOf(1L)))
  }

  @Test
  fun operatorPlanLeavesFullyCoveredSelectionUnchanged() {
    val full = ServerRoles(true, true, false)
    val ops = listOf(operator(1, smp = full, xftp = full), operator(2))
    val plan = DesktopLinkSync.planEnabledOperators(ops, setOf(1L))!!
    assertEquals(ops.map { it.copy(enabled = it.operatorId == 1L) }, plan)
  }
}
