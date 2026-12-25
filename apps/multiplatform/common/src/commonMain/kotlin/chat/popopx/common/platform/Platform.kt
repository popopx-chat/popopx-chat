package chat.popopx.common.platform

import androidx.compose.animation.core.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import chat.popopx.common.model.ChatId
import chat.popopx.common.commerce.PopopxBillingChannel
import chat.popopx.common.commerce.PopopxBillingProduct
import chat.popopx.common.commerce.PopopxBillingRestoreResult
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.model.NotificationsMode
import chat.popopx.common.ui.theme.CurrentColors
import chat.popopx.common.views.badges.BadgeProduct
import chat.popopx.common.views.badges.BadgePurchaseOutcome
import chat.popopx.common.views.badges.BadgeStoreError
import chat.popopx.common.views.badges.BadgeStoreProductId
import chat.popopx.common.views.badges.BadgeStoreReceipt
import kotlinx.coroutines.Job
import java.io.Closeable

interface PlatformInterface {
  suspend fun androidServiceStart() {}
  fun androidServiceSafeStop() {}
  fun androidCallServiceSafeStop() {}
  fun androidNotificationsModeChanged(mode: NotificationsMode) {}
  fun androidChatStartedAfterBeingOff() {}
  fun androidChatStopped() {}
  fun androidChatInitializedAndStarted() {}
  fun androidIsBackgroundCallAllowed(): Boolean = true
  fun androidSetNightModeIfSupported() {}
  // Applies (or clears) FLAG_SECURE on the live window, so the screen-protection toggle takes effect
  // the moment it is switched — iOS redacts immediately too, not on the next launch.
  fun androidApplyScreenProtection(on: Boolean) {}
  // The app's own display language; null follows the system. The Android activity saves the choice
  // and recreates itself so the whole tree re-reads resources; other platforms keep this no-op.
  fun androidApplyAppLanguage(languageCode: String?) {}
  fun androidSetStatusAndNavigationBarAppearance(isLightStatusBar: Boolean, isLightNavBar: Boolean, blackNavBar: Boolean = false, themeBackgroundColor: Color = CurrentColors.value.colors.background) {}
  fun androidStartCallActivity(acceptCall: Boolean, remoteHostId: Long? = null, chatId: ChatId? = null) {}
  fun androidPictureInPictureAllowed(): Boolean = true
  fun androidCallEnded() {}
  fun androidRestartNetworkObserver() {}
  fun androidCreateActiveCallState(): Closeable = Closeable { }
  fun androidIsXiaomiDevice(): Boolean = false
  // Requests the Google Play account country into [androidPlayStoreCountry]
  fun androidLoadPlayStoreCountry() {}
  // Play Billing, only implemented in the play flavor
  // Desktop and foss pay through the voucher/BTCPay lane instead of a platform store.
  val androidHasPlatformStore: Boolean get() = false
  suspend fun androidLoadBadgeProducts(oneTimeIds: List<BadgeStoreProductId>, subscriptionIds: List<BadgeStoreProductId>): List<BadgeProduct> {
    Log.w(TAG, "androidLoadBadgeProducts: no store on this platform")
    return emptyList()
  }
  suspend fun androidPurchaseBadge(id: BadgeStoreProductId, invoiceId: String): BadgePurchaseOutcome = throw BadgeStoreError.StoreUnavailable
  suspend fun androidAcknowledgeBadgePurchase(receipt: BadgeStoreReceipt) {}
  suspend fun androidFinishBadgePurchase(receipt: BadgeStoreReceipt) {}
  suspend fun androidUnfinishedBadgePurchases(): List<BadgePurchaseOutcome> = emptyList()
  fun androidManageBadgeSubscription(productId: String) {}
  // The POPOPX seven-SKU lane (D-C). The play flavor implements these over Play Billing; the foss flavor answers
  // the voucher channel and sells nothing through a store, so every default here is its correct behaviour too.
  val androidPopopxBillingChannel: PopopxBillingChannel get() = PopopxBillingChannel.VOUCHER
  fun androidPopopxBillingReady(): Boolean = false
  // The real availability handshake behind androidPopopxBillingReady (package + Play services + BillingClient).
  suspend fun androidPopopxProbeStoreReadiness(): Boolean = false
  suspend fun androidPopopxLoadCatalog(): List<PopopxBillingProduct> = emptyList()
  suspend fun androidPopopxPurchase(sku: PopopxBillingSku): PopopxBillingResult = PopopxBillingResult.StoreUnavailable
  suspend fun androidPopopxFinishPurchase(purchase: PopopxBillingResult.Purchased) {}
  suspend fun androidPopopxUnfinishedPurchases(): List<PopopxBillingResult.Purchased> = emptyList()
  suspend fun androidPopopxRestorePurchases(): PopopxBillingRestoreResult = PopopxBillingRestoreResult.StoreUnavailable
  // The user-triggered on-device health sync (`popopx://health/sync`, the launcher shortcut, a
  // scanned code). The Android lane performs ONE Health Connect read and saves it to the sealed
  // ledger; the default answers false so desktop and any non-Android host stay no-ops. There is
  // deliberately no background variant of this call — nothing may read health data on its own.
  fun androidPopopxRequestHealthSync(): Boolean = false
  val androidApiLevel: Int? get() = null
  // The Cabin settings centre's "Open Settings" cell, shown only while Bluetooth is off or not allowed.
  // No-op off Android: there is no per-app settings page to open elsewhere.
  fun androidOpenAppSettings() {}
  // The build distributed via Google Play, which has to follow its policies
  val androidIsPlayStoreBuild: Boolean get() = false
  @Composable fun androidLockPortraitOrientation() {}
  suspend fun androidAskToAllowBackgroundCalls(): Boolean = true
  @Composable fun desktopShowAppUpdateNotice() {}
  // FOSS dual-channel updater. No-op on desktop and the Play flavor; the Android FOSS implementation
  // checks version.json first and falls back to the latest GitHub release.
  fun androidStartupAppUpdateCheck() {}
  fun androidCheckForAppUpdate(manual: Boolean) {}
  fun androidMeshKeepAliveEnabled(): Boolean = false
  fun androidSetMeshKeepAliveEnabled(enabled: Boolean) {}
  fun androidIsIgnoringBatteryOptimizations(): Boolean = true
  fun androidRequestIgnoreBatteryOptimizations() {}
  fun androidNetworkRestored() {}
}
/**
 * Multiplatform project has separate directories per platform + common directory that contains directories per platform + common for all of them.
 * This means that we can not call code from `android` directory via code from `common/androidMain` directory. So this is a way to do it:
 * - we specify interface that should be implemented by platforms
 * - platforms made its implementation by assigning it to this variable at runtime
 * - common code calls this variable and everything works as expected.
 *
 * Functions that expected to be used on only one platform, should be prefixed with platform name, like androidSomething. It helps
 * to identify it's use-case. Easy to understand that it is only needed on one specific platform. Functions without prefixes are used on
 * more than one platform.
 *
 * See [PopopxApp] and [AppCommon.desktop] for re-assigning of this var
 * */
var platform: PlatformInterface = object : PlatformInterface {}
