package chat.popopx.desktop.pairing

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxCreditsManager
import com.russhwolf.settings.PropertiesSettings
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The phone -> Mac entitlement seam of `ENTITLEMENT_SNAPSHOT`: the phone's sealed JSON is decoded by
// `PopopxDeviceSync.parseInheritedEntitlement` and adopted by the badge manager, then the credits
// wallet, both on the UI thread in that order. These tests drive that exact seam over an isolated
// in-memory store (never the shared singletons, which would touch the real login Keychain) and pin
// the source shape of the Main-thread adoption, because the whole point of the round is that a
// balance or badge-day change on the phone repaints an open desktop page without a relaunch.

class DesktopEntitlementSnapshotSeamTest {
  private val dayMs = PopopxCommerceLimits.DAY_MILLIS
  private val startMs = 1_700_000_000_000L

  private class Isolated(nowMs: () -> Long) {
    val defaults = PropertiesSettings(Properties()) {}
    val store = PopopxCommerceStore(defaults)
    val badge = PopopxBadgeManager(defaults, store, nowMs)
    val credits = PopopxCreditsManager(defaults, store, nowMs = nowMs)
  }

  private fun snapshotJson(
    phase: String,
    expiresAtMs: Long,
    creditsBalance: Int,
    updatedAtMs: Long,
    tier: String = "m",
  ) = buildJsonObject {
    put("phase", phase)
    put("tier", tier)
    put("expiresAtMs", expiresAtMs)
    put("creditsBalance", creditsBalance)
    put("updatedAtMs", updatedAtMs)
  }

  @Test
  fun aNewerSnapshotMovesTheBalanceAndTheBadgeDaysInOneAdoption() {
    val world = Isolated { startMs }
    val expiry = startMs + 30 * dayMs
    val incoming = PopopxDeviceSync.parseInheritedEntitlement(
      snapshotJson("active", expiry, 500, 2_000),
    )
    assertTrue(incoming != null, "the phone's JSON shape must decode")

    // The exact adoption order applyEntitlement runs on the UI thread: badge first, credits second.
    assertTrue(world.badge.inheritEntitlement(incoming!!, startMs), "a fresh snapshot must be accepted")
    val balanceBefore = world.credits.revision
    assertTrue(
      world.credits.reconcileInheritedBalance(incoming.creditsBalance, incoming.updatedAtMs, "inherited from phone"),
      "the accepted snapshot's balance must land in the wallet",
    )

    assertEquals(500, world.credits.balance, "the phone's absolute balance arrives as this wallet's balance")
    assertIs<PopopxBadgePhase.Active>(world.badge.effectivePhase(startMs), "the badge lights from the phone's row")
    assertEquals(expiry, (world.badge.effectivePhase(startMs) as PopopxBadgePhase.Active).expiresAtMs)
    assertTrue(world.credits.revision > balanceBefore, "the wallet's observable revision must bump so open pages repaint")

    // The phone spends 200 points and extends its badge: a strictly newer frame moves both again.
    val newer = PopopxDeviceSync.parseInheritedEntitlement(
      snapshotJson("active", startMs + 60 * dayMs, 300, 3_000),
    )!!
    val afterFirst = world.credits.revision
    assertTrue(world.badge.inheritEntitlement(newer, startMs))
    assertTrue(world.credits.reconcileInheritedBalance(newer.creditsBalance, newer.updatedAtMs, "inherited from phone"))
    assertEquals(300, world.credits.balance)
    assertEquals(startMs + 60 * dayMs, (world.badge.effectivePhase(startMs) as PopopxBadgePhase.Active).expiresAtMs)
    assertTrue(world.credits.revision > afterFirst, "every accepted move must repaint")

    // A re-ordered datagram (older stamp) is refused by both legs: no roll-back, no repaint.
    val stale = PopopxDeviceSync.parseInheritedEntitlement(
      snapshotJson("active", startMs + 30 * dayMs, 900, 2_500),
    )!!
    assertFalse(world.badge.inheritEntitlement(stale, startMs), "an older entitlement must not resurrect")
    val afterNewer = world.credits.revision
    assertFalse(world.credits.reconcileInheritedBalance(stale.creditsBalance, stale.updatedAtMs, "inherited from phone"))
    assertEquals(300, world.credits.balance, "a stale frame must never move the wallet")
    assertEquals(afterNewer, world.credits.revision, "a refused frame must not repaint")
  }

  @Test
  fun thePhoneGoingDormantClearsTheBadgeButNotTheCharge() {
    val world = Isolated { startMs }
    world.badge.inheritEntitlement(
      PopopxDeviceSync.parseInheritedEntitlement(snapshotJson("active", startMs + 30 * dayMs, 500, 2_000))!!,
      startMs,
    )
    // The phone's subscription lapses: a dormant statement clears the lit state and keeps the wallet.
    assertTrue(
      world.badge.inheritEntitlement(
        PopopxDeviceSync.parseInheritedEntitlement(snapshotJson("dormant", 0, 500, 3_000))!!,
        startMs,
      ),
    )
    assertIs<PopopxBadgePhase.Dormant>(world.badge.effectivePhase(startMs))
    assertTrue(
      world.credits.reconcileInheritedBalance(500, 3_000, "inherited from phone"),
      "a same-balance dormant frame is still accepted",
    )
    assertEquals(500, world.credits.balance, "dormant is not a refund: the balance stays")
  }

  @Test
  fun theAdoptionComesFromTheUIThreadInAcceptanceOrder() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/PopopxDeviceSync.kt"))
    val main = code.indexOf("val accepted = withContext(Dispatchers.Main) {")
    assertTrue(main > 0, "the entitlement adoption must run on the UI thread (Compose state writes)")
    val badge = code.indexOf("PopopxBadgeManager.shared.inheritEntitlement(incoming)", main)
    val credits = code.indexOf("PopopxCreditsManager.shared.reconcileInheritedBalance(", main)
    assertTrue(badge > main, "the badge row is adopted inside the Main block")
    assertTrue(credits > badge, "the wallet is adopted only after the badge accepted, same block")
    val gifts = code.indexOf("private suspend fun applyGiftCards(envelope: Envelope)")
    assertTrue(gifts > 0, "the gift snapshot importer must be suspend so it can hop threads")
    val giftMain = code.indexOf("val changed = withContext(Dispatchers.Main) {", gifts)
    val importAt = code.indexOf("PopopxP2PVoucherVault.shared.importInherited(cards, updatedAtMs)", giftMain)
    assertTrue(giftMain > gifts && importAt > giftMain, "the vault import must run on the UI thread too")
  }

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
}
