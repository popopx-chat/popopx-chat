package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxCreditsEntry
import chat.popopx.common.commerce.PopopxCreditsEntryKind
import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.platform.InMemoryCryptor
import chat.popopx.common.platform.cryptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The recovery contract for the 2026-12-10 Mac incident: the commerce suite ran wipeAll() against the REAL
// login Keychain (the platform cryptor is per-process custody around a per-user store, and a test JVM shares
// the developer's), which left the wallet, signing key, badge and trial rows undecryptable under freshly
// minted items. Two gates keep that class from returning: the desktopTest JVM must run the in-memory
// backend, and a wallet that no longer opens must rebuild its balance from the complete ledger instead of
// reading as zero.

class DesktopCreditsWalletRepairTest {
  @Test
  fun theDesktopTestJvmRunsTheMemoryCryptorBackend() {
    assertTrue(
      cryptor is InMemoryCryptor,
      "desktopTest must run with -Dpopopx.cryptor.backend=memory (see common/build.gradle.kts); without it " +
        "a test that deletes a slot's key deletes the developer's real Keychain item",
    )
  }

  @Test
  fun anUnreadableWalletRowIsRebuiltFromTheCompleteLedger() {
    val fixture = CommerceFixture()
    val store = PopopxCommerceStore(fixture.defaults)
    store.writeList(
      PopopxCreditsEntry.serializer(),
      PopopxCommerceKeys.LEDGER,
      listOf(
        PopopxCreditsEntry("entry.1", 100, PopopxCreditsEntryKind.ADJUSTMENT, "fabricated", CommerceFixture.START_MS, 100),
        PopopxCreditsEntry("entry.2", -40, PopopxCreditsEntryKind.GIFT_VOUCHER_EXCHANGE, "fabricated", CommerceFixture.START_MS + 1_000, 60),
      ),
    )
    // A fabricated ciphertext/IV pair that opens under no key — the shape the platform wipe left behind.
    fixture.defaults.putString("popopx.eco.kc.popopx.commerce.wallet.ct", base64Encode(ByteArray(80)))
    fixture.defaults.putString("popopx.eco.kc.popopx.commerce.wallet.iv", base64Encode(ByteArray(12)))
    assertTrue(
      store.hasStoredSecretRow(PopopxCommerceKeys.WALLET),
      "the repair must see the row it is replacing, so 'did the wallet ever exist' is answerable without decrypting",
    )

    val relaunched = fixture.reopened()
    assertEquals(60, relaunched.balance, "an unopenable wallet rebuilds from the complete ledger, it never reads as zero")
    assertEquals(60, store.readWallet()?.balance, "the rebuilt wallet is persisted")
    assertEquals(60, fixture.reopened().balance, "a second relaunch reads the rebuilt row back")
  }
}
