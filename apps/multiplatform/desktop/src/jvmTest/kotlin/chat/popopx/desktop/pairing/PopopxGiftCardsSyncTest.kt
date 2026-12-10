package chat.popopx.desktop.pairing

import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxVoucherState
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

// The phone's `GIFT_CARDS_SNAPSHOT` frame: card parsing, the phase-two gate covering the kind,
// and the sealed-frame plumbing. The vault-side merge rules live in PopopxVoucherMirrorTest; these
// tests only prove the wire seam cannot bypass the gate and cannot misattribute a decrypt failure.

class PopopxGiftCardsSyncTest {
  private val scratch: File = Files.createTempDirectory("popopx-gifts").toFile()
  private lateinit var previousStore: PopopxLinkedRosterStore

  @BeforeTest
  fun setUp() {
    previousStore = PopopxLinkedRoster.store
    PopopxLinkedRoster.store = PopopxLinkedRosterStore(File(scratch, "roster.json"))
    DesktopSyncJournal.fileOverride = File(scratch, "sync.json")
    DesktopPairingStore.fileOverride = File(scratch, "link.json")
    DesktopPairingStore.replaceRecordForTest(
      DesktopLinkRecord(deviceId = "dev-test", phoneName = "Pixel", linkedAtMs = 0, simulated = false),
    )
    DesktopLinkSync.reset()
  }

  @AfterTest
  fun tearDown() {
    DesktopLinkSync.reset()
    DesktopPairingStore.replaceRecordForTest(null)
    DesktopPairingStore.fileOverride = null
    DesktopSyncJournal.fileOverride = null
    PopopxLinkedRoster.store = previousStore
    scratch.deleteRecursively()
  }

  private fun giftText() = PopopxDeviceSync.encode(
    PopopxDeviceSync.Envelope(
      PopopxDeviceSync.Kind.GIFT_CARDS_SNAPSHOT, "gift-1",
      mapOf("alg" to "AES-GCM", "iv" to "AAAA", "data" to "AAAA"),
    ),
  )

  @Test
  fun giftCardFramesAreHeldUntilThePhoneSessionConnects() = runBlocking<Unit> {
    val vaultBefore = PopopxP2PVoucherVault.shared.vouchers().size
    PopopxDeviceSync.apply(giftText())
    assertEquals(1, DesktopLinkSync.heldFrameCount, "the gift ledger is phase-two material")
    assertFalse(DesktopLinkSync.sessionSyncReady)

    PopopxDeviceSync.authorizeDeviceSession()
    assertEquals(0, DesktopLinkSync.heldFrameCount)
    assertTrue(DesktopSyncJournal.lastNote.isNotEmpty(), "the replay dispatched through the live gift path")
    // The frame was sealed with a fabricated token, so it cannot open here — and a frame that
    // cannot open must never reach the vault.
    assertEquals(vaultBefore, PopopxP2PVoucherVault.shared.vouchers().size)
  }

  @Test
  fun thePhaseGateCoversEveryPayloadFrameButNeverRevoke() = with(PopopxDeviceSync) {
    // Step one of the three-step authorization binds the Mac only: every frame that would carry
    // data into the app — roster, chat plane, identity, ledger and gift cards — waits for the
    // phone's "Use from desktop" session. PROFILE moved into the gate with the step-two selector:
    // a locally created profile must not pick up the phone's identity before step three.
    listOf(
      PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
      PopopxDeviceSync.Kind.GROUPS_SNAPSHOT,
      PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT,
      PopopxDeviceSync.Kind.SERVICE_ACCOUNTS_SNAPSHOT,
      PopopxDeviceSync.Kind.MESSAGE,
      PopopxDeviceSync.Kind.READ_RECEIPT,
      PopopxDeviceSync.Kind.RECALL,
      PopopxDeviceSync.Kind.HISTORY_SNAPSHOT,
      PopopxDeviceSync.Kind.GIFT_CARDS_SNAPSHOT,
      PopopxDeviceSync.Kind.PROFILE_SNAPSHOT,
      PopopxDeviceSync.Kind.ENTITLEMENT_SNAPSHOT,
      PopopxDeviceSync.Kind.HEALTH_SNAPSHOT,
    ).forEach { assertTrue(it.isGatedByPhaseTwo(), "$it must stay phase-two gated") }
    // REVOKE is a security action: holding it until a session connects would leave a revoked
    // phone with a window of access, so it must always apply immediately.
    assertFalse(PopopxDeviceSync.Kind.REVOKE.isGatedByPhaseTwo(), "REVOKE must never be held")
  }

  @Test
  fun giftCardEnvelopesRoundTripThroughTheWireCodec() {
    val decoded = assertNotNull(PopopxDeviceSync.decode(giftText()))
    assertEquals(PopopxDeviceSync.Kind.GIFT_CARDS_SNAPSHOT, decoded.kind)
    assertEquals("gift-1", decoded.id)
    assertEquals("AES-GCM", decoded.payload["alg"])
    assertEquals("AAAA", decoded.payload["data"])
  }

  private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

  @Test
  fun theIosSnapshotRootParsesEveryVoucherRow() {
    // The exact root the iOS sender seals (PopopxGiftCardsSnapshot): vouchers + watermarkMs + updatedAtMs.
    val text = """{"updatedAtMs":1700000000000,"watermarkMs":1600000000000,"vouchers":[
      {"id":"card.a","kind":"badge","state":"unused","period":"monthly","credits":600,"mintedAtMs":1500},
      {"id":"card.b","kind":"credits","state":"redeemed","credits":100,"mintedAtMs":1400,"redeemedAtMs":1600}
    ]}"""
    val (updatedAtMs, cards) = assertNotNull(PopopxDeviceSync.parseGiftSnapshot(text))
    assertEquals(1_700_000_000_000L, updatedAtMs)
    assertEquals(2, cards.size)
    assertEquals(30, cards[0].periodDays)
    assertEquals(600, cards[0].creditsAmount)
    assertEquals(PopopxVoucherState.REDEEMED, cards[1].state)
  }

  @Test
  fun theLegacyCardsRootStillParses() {
    val (updatedAtMs, cards) = assertNotNull(
      PopopxDeviceSync.parseGiftSnapshot("""{"updatedAtMs":5,"cards":[{"id":"card.c","state":"consumed"}]}"""),
    )
    assertEquals(5L, updatedAtMs)
    assertEquals(1, cards.size)
    assertEquals(PopopxVoucherState.CONSUMED, cards[0].state)
  }

  @Test
  fun aSnapshotRootWithoutWatermarkOrRowsIsBrokenNotEmpty() {
    assertNull(PopopxDeviceSync.parseGiftSnapshot("""{"vouchers":[]}"""), "no watermark")
    assertNull(PopopxDeviceSync.parseGiftSnapshot("""{"updatedAtMs":5}"""), "no row array")
    assertNull(PopopxDeviceSync.parseGiftSnapshot("not json"))
    // An empty wallet WITH the watermark is legitimate: it clears the mirror, it is not a broken frame.
    val (watermark, empty) = assertNotNull(PopopxDeviceSync.parseGiftSnapshot("""{"updatedAtMs":7,"vouchers":[]}"""))
    assertEquals(7L, watermark)
    assertTrue(empty.isEmpty())
  }

  @Test
  fun syncedVouchersParseEveryStateAndAlias() {
    val badge = assertNotNull(
      PopopxDeviceSync.parseSyncedVoucher(
        obj("""{"voucherId":"card.a","period":"monthly","state":"unused","mintedAtMs":500,"transactionId":"tx.a"}"""),
      ),
    )
    assertEquals("card.a", badge.voucherId)
    assertEquals(30, badge.periodDays)
    assertEquals(PopopxVoucherState.UNUSED, badge.state)
    assertEquals(500L, badge.mintedAtMs)
    assertEquals("tx.a", badge.transactionId)

    val redeemed = assertNotNull(
      PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"card.b","period":"y","state":"redeemed","redeemedAtMs":900}""")),
    )
    assertEquals(365, redeemed.periodDays)
    assertEquals(PopopxVoucherState.REDEEMED, redeemed.state)
    assertEquals(900L, redeemed.redeemedAtMs)

    val credits = assertNotNull(
      PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"card.c","credits":"100","state":"consumed"}""")),
    )
    assertEquals(100, credits.creditsAmount, "a string-typed face value still parses")
    assertEquals(PopopxVoucherState.CONSUMED, credits.state)
    assertNull(credits.periodDays)

    val numericPeriod = assertNotNull(PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"card.d","period":"45"}""")))
    assertEquals(45, numericPeriod.periodDays, "an unnamed numeric period is the last resort")

    val periodDaysFallback = assertNotNull(PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"card.e","periodDays":30}""")))
    assertEquals(30, periodDaysFallback.periodDays)

    assertEquals(PopopxVoucherState.UNUSED, assertNotNull(PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"card.f"}"""))).state)
  }

  @Test
  fun syncedVouchersRejectWhatTheyCannotDerive() {
    assertNull(PopopxDeviceSync.parseSyncedVoucher(obj("""{"state":"unused"}""")), "no id")
    assertNull(PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"   "}""")), "blank id")
    assertNull(PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"${"x".repeat(65)}"}""")), "an id beyond the 64-char cap")
    assertNull(PopopxDeviceSync.parseSyncedVoucher(obj("""{"id":"card.a","state":"melted"}""")), "an unknown lifecycle state is dropped, not guessed")
  }

  @Test
  fun noteEnvelopeTreatsGiftCardsAsALedgerFrameNotADirectoryFrame() {
    DesktopLinkSync.begin("Pixel")
    DesktopLinkSync.noteEnvelope(PopopxDeviceSync.Kind.GIFT_CARDS_SNAPSHOT)
    assertEquals(DesktopLinkSync.Stage.Tunnel, DesktopLinkSync.stage, "the ledger does not count as directory delivery")
  }

  // ---------------------------------------------------------------- source tripwires

  private fun source(moduleRelative: String): String {
    val candidates = listOf(
      File("src/jvmMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/desktop/src/jvmMain/kotlin/$moduleRelative"),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")

  @Test
  fun sealedOpenFailuresAreAttributedPerKind() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/PopopxDeviceSync.kt"))
    fun bodyOf(name: String): String {
      val start = code.indexOf("fun $name(")
      assertTrue(start >= 0, "$name must exist")
      val next = code.indexOf("\n  private ", start + 1).let { if (it < 0) code.length else it }
      return code.substring(start, next)
    }
    // Each sealed apply path names its own auth failure; the parse failure stays a separate key so
    // a broken frame and a wrong key can never read alike.
    mapOf(
      "applyHistory" to ("shell_ds_hist_bad_auth" to "shell_ds_hist_bad_json"),
      "applyEntitlement" to ("shell_ds_ent_bad_auth" to "shell_ds_hist_bad_json"),
      "applyHealth" to ("shell_ds_health_bad_auth" to "shell_ds_health_bad_json"),
      "applyGiftCards" to ("shell_ds_gifts_bad_auth" to "shell_ds_gifts_bad_json"),
    ).forEach { (funName, keys) ->
      val body = bodyOf(funName)
      assertTrue(keys.first in body, "$funName must attribute a failed open to ${keys.first}")
      assertTrue(keys.second in body, "$funName must keep the parse failure on ${keys.second}")
    }
  }
}
