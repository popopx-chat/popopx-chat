package chat.popopx.common.views.me

import SectionBottomSpacer
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import chat.popopx.common.AppLock
import chat.popopx.common.commerce.PopopxBadgeCapsuleState
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxVoucherState
import chat.popopx.common.antitheft.PopopxAntiTheftMotionGuard
import chat.popopx.common.business.PopopxBusinessStore
import chat.popopx.common.business.showMyBusinessPage
import chat.popopx.common.embedded.PopopxEmbeddedDeviceStore
import chat.popopx.common.linking.PopopxLinkedDeviceStore
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.model.*
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.base64ToBitmap
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.platform
import chat.popopx.common.platform.ColumnWithScrollBarNoAppBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.profile.PopopxProfileBuilderScreen
import chat.popopx.common.profile.PopopxProfileStore
import chat.popopx.common.profile.popopxProfileOneLine
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPickerRow
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxToggleRow
import chat.popopx.common.ui.glass.LocalPopopxTabBarReserve
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.CreateProfile
import chat.popopx.common.views.commerce.PopopxGiftBadgeCardSheet
import chat.popopx.common.views.commerce.PopopxVoucherRedeemSheet
import chat.popopx.common.views.commerce.showPopopxBadgePanel
import chat.popopx.common.views.commerce.showPopopxCreditsCenter

import chat.popopx.common.views.chatlist.unreadCountStr
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.embedded.PopopxEmbeddedDevicesView
import chat.popopx.common.views.linking.PopopxLinkedDevicesSheet
import chat.popopx.common.views.localauth.PopopxPanicWipeConfirm
import chat.popopx.common.views.localauth.PopopxPanicWipeUiState
import chat.popopx.common.views.usersettings.HelpAndSupportView
import chat.popopx.common.views.usersettings.showAntiTheftSettingsPage
import chat.popopx.common.views.usersettings.PrivacySettingsView
import chat.popopx.common.views.usersettings.SettingsView
import chat.popopx.common.views.usersettings.showPopopxMyAddress
import chat.popopx.common.views.usersettings.UserProfileView
import chat.popopx.common.views.usersettings.UserProfilesView
import chat.popopx.common.views.usersettings.doWithAuth
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlin.math.ceil
import kotlin.math.max

// The Me page, ported card for card from `apps/ios/Shared/Features/Me/PopopxMeView.swift`:
// identity header, assets and node benefits, encrypted profile and card vault, preferences, privacy
// defences (with the triple-tap mesh wipe last) and the help card. Reached only through
// `PopopxTab.ME`, which the tab bar shows on Android alone, so the desktop tree and its snapshot
// baselines never compose this file.
//
// Rows draw the iOS solid icon square (`PopopxIconTint`): a filled 32dp tile whose glyph takes the
// ink that clears AA on that fill, neutral rows on the separator grey. The avatar falls back to the
// purple brand mark (`popopx_app_icon`), never to a placeholder figure (iOS ruling 5).
//
// One row of the iOS page has no destination on this tree and is deliberately honest rather than
// faked: the encrypted personal home page (no ProfileBuilder/ProfileStorageManager port, so the
// row says "Not created yet" and its sheet says the editor is not part of this build). The card
// vault row now carries both iOS choices ("Gift a badge card" / "Redeem a code") since the giver
// sheet (`PopopxGiftBadgeCardSheet`) was ported.
//
// The iOS push pages (`UserProfilesView`, `PrivacySettings`, `PopopxHelpView`) exist here as
// modals already, so the row actions mount those same modals instead of inventing Android pages.

@Composable
fun PopopxMeView() {
  val user = remember { chatModel.currentUser }.value
  val startModalCount = ModalManager.start.modalCount.value
  val panic = remember { PopopxPanicWipeUiState() }
  val fuseOn by remember { PopopxMeshKillSwitch.shared.isEnabled }.collectAsState()

  Box(Modifier.fillMaxSize()) {
    ColumnWithScrollBarNoAppBar {
      Column(
        Modifier
          .statusBarsPadding()
          .padding(horizontal = PopopxSpace.m)
          .padding(top = PopopxSpace.l, bottom = PopopxSpace.xxl + LocalPopopxTabBarReserve.current),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.l)
      ) {
        if (user == null) {
          MeEmptyIdentityCard()
        } else {
          MeIdentityCard(user)
        }
        MeAssetsCard()
        MeSpaceCard(startModalCount)
        MeGeneralCard()
        MeSecurityCard(panic, fuseOn, startModalCount)
        MeHelpCard()
      }
    }
    PopopxPanicWipeConfirm(panic)
  }
}

// MARK: - avatar

/**
 * iOS `PopopxMeAvatar`: base64 avatars keep `ProfileImage`; without one the purple brand mark is
 * drawn, clipped to the 8dp avatar radius. A placeholder figure would read as a real avatar.
 */
@Composable
private fun MeAvatar(image: String?, side: Dp) {
  val hasImage = remember(image) {
    !image.isNullOrEmpty() && runCatching { base64ToBitmap(image) }.isSuccess
  }
  if (hasImage) {
    ProfileImage(side, image, color = MaterialTheme.colors.secondaryVariant)
  } else {
    Image(
      painterResource(MR.images.popopx_app_icon),
      null,
      Modifier
        .size(side)
        .clip(RoundedCornerShape(PopopxRadiusAvatar)),
      contentScale = ContentScale.Fit
    )
  }
}

// MARK: - identity header

@Composable
private fun MeIdentityCard(user: User) {
  val clipboard = LocalClipboardManager.current
  val others = chatModel.users
    .filter { !it.user.hidden && it.user.userId != user.userId }
    .sortedByDescending { it.user.activeOrder }
  val lockedCount = chatModel.users.count { it.user.hidden }
  var busyUserId by remember { mutableStateOf<Long?>(null) }

  PopopxSection(footnote = meFootnote(others.size, lockedCount)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Row(
        Modifier
          .weight(1f)
          .heightIn(min = PopopxSize.hitTarget)
          .clickable { showManageIdentities() }
          .padding(vertical = PopopxSpace.xxs),
        verticalAlignment = Alignment.CenterVertically
      ) {
        MeAvatar(user.profile.image, 64.dp)
        Spacer(Modifier.width(PopopxSpace.s))
        Column(Modifier.weight(1f)) {
          Text(
            user.displayName,
            style = PopopxTypeScale.headline,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
          )
          if (user.fullName.isNotEmpty() && user.fullName != user.displayName) {
            Text(
              user.fullName,
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
          Spacer(Modifier.height(PopopxSpace.xxs))
          MeStatusCapsule()
        }
      }
      // The QR micro-badge is a sibling of the name row, never nested inside it: a nested tap target
      // only lets the outer one win, and then this button would never open.
      Box(
        Modifier
          .size(PopopxSize.hitTarget)
          .clickable { showProfileQR() },
        contentAlignment = Alignment.Center
      ) {
        Icon(painterResource(MR.images.ic_qr_code), null, Modifier.size(22.dp), tint = PopopxBrand)
      }
      AutoMirroredIcon(
        painterResource(MR.images.ic_chevron_right),
        null,
        Modifier.size(PopopxSize.iconS),
        tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.hint)
      )
    }
    PopopxDivider()
    Row(
      Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xxs),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(
        stringResource(MR.strings.me_identity_number),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
      )
      Spacer(Modifier.width(PopopxSpace.xs))
      Text("${user.userId}", style = PopopxTypeScale.metric)
      Spacer(Modifier.weight(1f))
      // The iOS ghost button: the words plus the copy glyph, both brand-coloured (doc.on.doc).
      Row(
        Modifier
          .heightIn(min = PopopxSize.hitTarget)
          .clickable {
            clipboard.setText(AnnotatedString("${user.userId}"))
            showToast(generalGetString(MR.strings.me_identity_number_copied))
          }
          .padding(vertical = PopopxSpace.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        Text(
          stringResource(MR.strings.me_copy_number),
          style = PopopxTypeScale.callout,
          fontWeight = FontWeight.SemiBold,
          color = PopopxBrand
        )
        Icon(painterResource(MR.images.ic_content_copy), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
      }
    }
    if (others.isNotEmpty()) {
      PopopxDivider()
      Column(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xxs)) {
        Text(
          stringResource(MR.strings.me_other_identities),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
        )
        LazyRow(
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
          contentPadding = PaddingValues(vertical = PopopxSpace.xs)
        ) {
          items(others, key = { it.user.userId }) { info ->
            MeIdentityChip(
              info = info,
              busy = busyUserId == info.user.userId,
              blocked = busyUserId != null && busyUserId != info.user.userId,
            ) {
              busyUserId = info.user.userId
              withBGApi {
                try {
                  chatModel.controller.changeActiveUser_(info.user.remoteHostId, info.user.userId, null)
                  showToast(generalGetString(MR.strings.me_switch_done))
                } catch (e: Exception) {
                  showToast(generalGetString(MR.strings.me_switch_failed))
                } finally {
                  busyUserId = null
                }
              }
            }
          }
        }
      }
    }
    PopopxDivider()
    // iOS `addIdentityRow`: the shortcut hugs the right end as an intrinsic secondary pill.
    Row(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xxs)) {
      Spacer(Modifier.weight(1f))
      PopopxSecondaryButton(
        stringResource(MR.strings.me_create_identity),
        onClick = {
          doWithAuth(
            generalGetString(MR.strings.auth_open_chat_profiles),
            generalGetString(MR.strings.auth_log_in_using_credential)
          ) {
            ModalManager.start.showModalCloseable(cardScreen = true) { close -> CreateProfile(chatModel, close) }
          }
        },
        modifier = Modifier.width(IntrinsicSize.Max)
      )
    }
  }
}

private fun meFootnote(others: Int, locked: Int): String? =
  when {
    others == 0 && locked > 0 -> generalGetString(MR.strings.me_locked_only_note).format(locked)
    others == 0 -> null
    locked > 0 -> generalGetString(MR.strings.me_switch_note_with_locked).format(locked)
    else -> generalGetString(MR.strings.me_switch_note)
  }

@Composable
private fun MeEmptyIdentityCard() {
  PopopxSection(footnote = stringResource(MR.strings.me_empty_footnote)) {
    Row(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xxs)) {
      MeAvatar(null, 32.dp)
      Spacer(Modifier.width(PopopxSpace.s))
      Column(Modifier.weight(1f)) {
        Text(stringResource(MR.strings.me_empty_title), style = PopopxTypeScale.headline)
        Spacer(Modifier.height(PopopxSpace.xxs))
        Text(
          stringResource(MR.strings.me_empty_note),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
        )
      }
    }
    PopopxDivider()
    PopopxPickerRow(
      label = stringResource(MR.strings.me_create_identity),
      value = null,
      icon = MR.images.ic_person_add,
      tint = PopopxBrand,
      solidIcon = true,
      onClick = {
        doWithAuth(
          generalGetString(MR.strings.auth_open_chat_profiles),
          generalGetString(MR.strings.auth_log_in_using_credential)
        ) {
          ModalManager.start.showModalCloseable(cardScreen = true) { close -> CreateProfile(chatModel, close) }
        }
      }
    )
  }
}

@Composable
private fun MeStatusCapsule() {
  // Observable: a badge or credits purchase completed in a chat repaints this pill immediately.
  val phase = PopopxBadgeManager.shared.observablePhase()
  val tint = if (phase.isLit) PopopxSuccess else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
  // iOS capsules wording: dormant only says "Not activated"; trial and active each name their own
  // short day count, so the 24h trial never reads as a paid "Routing" period. The permanent tier
  // has no countdown to name: "36525 days" would be a number, not a sentence.
  val badgeWords = when (phase.capsuleState) {
    PopopxBadgeCapsuleState.DORMANT -> stringResource(MR.strings.me_badge_dormant)
    PopopxBadgeCapsuleState.TRIAL_PULSING -> stringResource(MR.strings.me_badge_trial_short).format(meDaysLeft(phase))
    PopopxBadgeCapsuleState.ACTIVE_LIT ->
      if (meIsLifetime(phase)) stringResource(MR.strings.me_badge_lifetime_short)
      else stringResource(MR.strings.me_badge_routing).format(meDaysLeft(phase))
  }
  Row(
    Modifier
      .heightIn(min = 22.dp)
      .background(PopopxBrand.copy(alpha = PopopxAlpha.wash), CircleShape)
      .border(PopopxSize.hairline, tint.copy(alpha = PopopxAlpha.hint), CircleShape)
      .padding(horizontal = 10.dp, vertical = PopopxSpace.xxs),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
  ) {
    Icon(painterResource(MR.images.ic_lock_filled), null, Modifier.size(10.dp), tint = tint)
    Text(
      "${stringResource(MR.strings.me_smp_encrypted)} · $badgeWords",
      style = PopopxTypeScale.overline,
      color = tint,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis
    )
  }
}

@Composable
private fun MeIdentityChip(info: UserInfo, busy: Boolean, blocked: Boolean, action: () -> Unit) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Row(
    Modifier
      .heightIn(min = PopopxSize.hitTarget)
      .background(PopopxFieldSurface, shape)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .clickable(enabled = !busy && !blocked, onClick = action)
      .padding(horizontal = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp)
  ) {
    if (busy) {
      CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = PopopxBrand)
    } else {
      MeAvatar(info.user.profile.image, 32.dp)
    }
    Text(info.user.displayName, style = PopopxTypeScale.callout, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (info.unreadCount > 0) {
      Box(
        Modifier
          .background(PopopxBrand, CircleShape)
          .padding(horizontal = 6.dp, vertical = 1.dp)
      ) {
        Text(unreadCountStr(info.unreadCount), style = PopopxTypeScale.metricSmall, color = PopopxOnBrand)
      }
    }
  }
}

private fun showManageIdentities() {
  ModalManager.start.showCustomModal(keyboardCoversBar = false) { close ->
    val search = rememberSaveable { mutableStateOf("") }
    val profileHidden = rememberSaveable { mutableStateOf(false) }
    val authorized = remember { stateGetOrPut("authorized") { false } }
    ModalView(
      { close() },
      showSearch = true,
      searchAlwaysVisible = true,
      onSearchValueChanged = { search.value = it },
      content = {
        UserProfilesView(chatModel, search, profileHidden) { block ->
          if (authorized.value) {
            block()
          } else {
            doWithAuth(
              generalGetString(MR.strings.auth_open_chat_profiles),
              generalGetString(MR.strings.auth_log_in_using_credential)
            ) {
              authorized.value = true
              block()
            }
          }
        }
      }
    )
  }
}

private fun showProfileQR() {
  // The full-screen profile card: mints a fresh one-time address on open and shows it in the iOS
  // pass-card layout. The address page stays reachable from the "Your POPOPX address" row below.
  showPopopxProfileQRCodeSheet()
}

// MARK: - group 1: assets and node benefits

@Composable
private fun MeAssetsCard() {
  // Unified on the commerce state (PopopxBadgeManager), exactly like the top-bar capsule and the
  // Settings row: one badge truth, one entry. The legacy badge store no longer answers here, and the
  // phase/balance are observed rather than remembered so a purchase repaints this card on the spot.
  val phase = PopopxBadgeManager.shared.observablePhase()
  // iOS writes the row's own sentence per tier: dormant does not say "0 days", the trial does
  // not borrow the paid "Running" wording, and the permanent tier has no countdown to state.
  val value = when (phase.capsuleState) {
    PopopxBadgeCapsuleState.DORMANT -> stringResource(MR.strings.me_badge_dormant)
    PopopxBadgeCapsuleState.TRIAL_PULSING -> stringResource(MR.strings.me_badge_trial).format(meDaysLeft(phase))
    PopopxBadgeCapsuleState.ACTIVE_LIT ->
      if (meIsLifetime(phase)) stringResource(MR.strings.me_badge_lifetime)
      else stringResource(MR.strings.me_badge_running).format(meDaysLeft(phase))
  }
  // The ledger, not a purchase callback: the credits manager's revision cell is read through
  // `observableBalance`, so a bot receipt activated in any chat shows here immediately.
  val creditsBalance = PopopxCreditsManager.shared.observableBalance

  PopopxSection(
    title = stringResource(MR.strings.me_group_assets),
    footnote = stringResource(MR.strings.me_badge_footnote)
  ) {
    // Stacked: "Compute Credits wallet" keeps its full first line and the balance sits below it
    // (the side-by-side row broke the title into one word per line).
    PopopxPickerRow(
      label = stringResource(MR.strings.me_credits_wallet),
      value = stringResource(MR.strings.popopx_paywall_credits_amount, creditsBalance),
      icon = MR.images.ic_wallet,
      tint = PopopxBrand,
      stacked = true,
      solidIcon = true,
      onClick = { showPopopxCreditsCenter() }
    )
    // The caption that keeps "badge" and "balance" from reading as the same concept
    // (PopopxMeView.swift:287 assetCaption(Copy.creditsCaption)).
    Text(
      stringResource(MR.strings.me_credits_caption),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(start = PopopxSpace.xxs, top = PopopxSpace.xxs, end = PopopxSpace.xxs)
    )
    Spacer(Modifier.height(PopopxSpace.xs))
    PopopxDivider()
    PopopxPickerRow(
      label = stringResource(MR.strings.me_badge_row),
      value = value,
      icon = MR.images.ic_shield,
      tint = if (phase.isLit) PopopxSuccess else PopopxSeparator,
      solidIcon = true,
      onClick = { showPopopxBadgePanel() }
    )
    // The caption that keeps "badge" and "balance" from reading as the same concept
    // (PopopxMeView.swift:293, badgeCaption).
    Text(
      stringResource(MR.strings.me_badge_caption),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(start = PopopxSpace.xxs, top = PopopxSpace.xxs, end = PopopxSpace.xxs)
    )
    // iOS `badgeActionTitle`: only the paid tier deserves "Renew"; the trial and the dormant state
    // say "Buy", because no subscription exists yet to renew.
    Row(Modifier.fillMaxWidth().padding(top = PopopxSpace.s)) {
      Spacer(Modifier.weight(1f))
      PopopxPrimaryButton(
        stringResource(
          if (phase.capsuleState == PopopxBadgeCapsuleState.ACTIVE_LIT) MR.strings.me_badge_renew else MR.strings.me_badge_buy
        ),
        onClick = { showPopopxBadgePanel() },
        modifier = Modifier.width(IntrinsicSize.Max)
      )
    }
    PopopxDivider()
    // The unconditional entry ({PopopxMeView.swift:311} purchaseCredits): it opens the commerce
    // panel whatever the badge state, so this row never depends on the phase above.
    PopopxPickerRow(
      label = stringResource(MR.strings.me_purchase_credits),
      value = null,
      icon = MR.images.ic_cart,
      tint = PopopxBrand,
      solidIcon = true,
      onClick = { showPopopxCreditsCenter() }
    )
  }
}

private fun meDaysLeft(phase: PopopxBadgePhase): Int {
  val expires = phase.expiresAtMs ?: return 1
  val ms = expires - Clock.System.now().toEpochMilliseconds()
  return max(1, ceil(ms / 86_400_000.0).toInt())
}

/**
 * The permanent tier is stored as 100 years of runway (`PopopxNodeBadgePeriod.LIFETIME`), so its
 * day count is technically a number and a useless one. Half of that span separates it from every
 * finite tier (the longest is 365 days) without a second sentinel.
 */
private fun meIsLifetime(phase: PopopxBadgePhase): Boolean {
  val expires = phase.expiresAtMs ?: return false
  return expires - Clock.System.now().toEpochMilliseconds() >= PopopxNodeBadgePeriod.LIFETIME.days * 86_400_000L / 2
}

// MARK: - group 2: encrypted profile and card vault

@Composable
private fun MeSpaceCard(startModalCount: Int) {
  val voucherCount = remember(startModalCount) {
    PopopxP2PVoucherVault.shared.badgeVouchers(PopopxVoucherState.UNUSED).count()
  }
  var showGiftMenu by remember { mutableStateOf(false) }
  // iOS `spaceEntries` opens the encrypted home page builder. The row's value reads the archived draft
  // (`manifest.json` title) once per sheet close, so a save is reflected without leaving Me.
  var profileReload by remember { mutableStateOf(0) }
  val profileDraft by produceState<String?>(null, startModalCount, profileReload) {
    value = if (!appPlatform.isAndroid) null else withContext(Dispatchers.IO) {
      PopopxProfileStore.shared.loadEditable()?.let { popopxProfileOneLine(it.title) }
    }
  }
  PopopxSection(title = stringResource(MR.strings.me_group_space)) {
    PopopxPickerRow(
      label = stringResource(MR.strings.me_profile_page),
      value = profileDraft ?: stringResource(MR.strings.me_profile_not_created),
      icon = MR.images.ic_id_card,
      tint = PopopxBrand,
      stacked = true,
      solidIcon = true,
      onClick = {
        ModalManager.start.showModalCloseable(cardScreen = true) { close ->
          PopopxProfileBuilderScreen {
            close()
            profileReload += 1
          }
        }
      }
    )
    PopopxDivider()
    PopopxPickerRow(
      label = stringResource(MR.strings.me_my_profile),
      value = null,
      icon = MR.images.ic_person,
      tint = PopopxBrand,
      solidIcon = true,
      onClick = {
        ModalManager.start.showCustomModal { close -> UserProfileView(chatModel, close) }
      }
    )
    PopopxDivider()
    PopopxPickerRow(
      label = stringResource(MR.strings.your_popopx_contact_address),
      value = null,
      icon = MR.images.ic_qr_code,
      tint = PopopxBrand,
      solidIcon = true,
      onClick = { showPopopxMyAddress(chatModel) }
    )
    PopopxDivider()
    // iOS's `giftVaultRow` menu (`PopopxMeView.swift:399-421`): "Gift a badge card" opens the giver
    // sheet standalone (no `contactId`, so only copy/share — `PopopxGiftBadgeCardSheet.swift`), and
    // "Redeem a code" opens the ported `PopopxVoucherRedeemSheet`, the same sheet the paywall
    // footer carries. The legacy `BadgesRedeemCodeView` entry is gone with this port.
    PopopxPickerRow(
      label = stringResource(MR.strings.me_gift_vault),
      value = if (voucherCount > 0) stringResource(MR.strings.me_vouchers_available).format(voucherCount) else null,
      icon = MR.images.ic_redeem,
      tint = PopopxSeparator,
      solidIcon = true,
      onClick = { showGiftMenu = true }
    )
    if (showGiftMenu) {
      PopopxGiftVaultMenu(
        onGift = {
          showGiftMenu = false
          ModalManager.fullscreen.showCustomModal { close -> PopopxGiftBadgeCardSheet(close = close) }
        },
        onRedeem = {
          showGiftMenu = false
          ModalManager.fullscreen.showCustomModal { close -> PopopxVoucherRedeemSheet(close = close) }
        },
        onDismiss = { showGiftMenu = false },
      )
    }
  }
}

/** iOS's `Menu` on the vault row, drawn as a dialog: the same two choices, in the same order, plus Cancel. */
@Composable
private fun PopopxGiftVaultMenu(onGift: () -> Unit, onRedeem: () -> Unit, onDismiss: () -> Unit) {
  Dialog(onDismissRequest = onDismiss) {
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colors.surface) {
      Column(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.s)) {
        MenuRow(stringResource(MR.strings.me_gift_a_badge_card), MaterialTheme.colors.onSurface, onGift)
        MenuRow(stringResource(MR.strings.me_redeem_a_code), MaterialTheme.colors.onSurface, onRedeem)
        MenuRow(stringResource(MR.strings.cancel_verb), MaterialTheme.colors.onSurface.copy(alpha = 0.6f), onDismiss)
      }
    }
  }
}

@Composable
private fun MenuRow(text: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
  TextButton(
    modifier = Modifier.fillMaxWidth(),
    onClick = onClick,
    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = PopopxSpace.m),
  ) {
    Text(text, modifier = Modifier.fillMaxWidth(), color = color)
  }
}

// MARK: - group 3: preferences

@Composable
private fun MeGeneralCard() {
  PopopxSection(title = stringResource(MR.strings.me_group_general)) {
    PopopxPickerRow(
      label = stringResource(MR.strings.me_settings),
      value = null,
      icon = MR.images.ic_settings,
      tint = PopopxSeparator,
      solidIcon = true,
      onClick = {
        ModalManager.start.showModalCloseable(cardScreen = true) { close ->
          SettingsView(chatModel, AppLock::setPerformLA, close)
        }
      }
    )
    PopopxDivider()
    // The linked desktop (PPXSYNC1): the row is always present — with no link it opens the sheet
    // that says so — so the revoke entry is not buried behind a state the user cannot see.
    PopopxPickerRow(
      label = stringResource(MR.strings.me_linked_devices),
      value = PopopxLinkedDeviceStore.record?.displayName,
      icon = MR.images.ic_desktop,
      tint = PopopxSeparator,
      solidIcon = true,
      onClick = {
        ModalManager.start.showModalCloseable(cardScreen = true) { close ->
          PopopxLinkedDevicesSheet(close)
        }
      }
    )
    PopopxDivider()
    // The PECS v1.0 embedded wallet: grants are signed by the owner key on this phone, so the row
    // carries the count of live authorizations and opens the only screen that can mint or revoke one.
    PopopxPickerRow(
      label = stringResource(MR.strings.me_embedded_devices),
      value = PopopxEmbeddedDeviceStore.state.devices.count { !it.isRevoked }.takeIf { it > 0 }?.toString(),
      icon = MR.images.ic_smartphone,
      tint = PopopxSeparator,
      solidIcon = true,
      note = stringResource(MR.strings.me_embedded_devices_note),
      onClick = {
        ModalManager.start.showModalCloseable(cardScreen = true) { close ->
          PopopxEmbeddedDevicesView(close)
        }
      }
    )
    PopopxDivider()
    // My business services: verified merchant identity cards over pairwise anonymous sessions.
    // The value is the live connection count; the page behind it can disconnect (destroy the
    // local record and keystore-sealed token) without leaving this screen.
    PopopxPickerRow(
      label = stringResource(MR.strings.biz_me_entry),
      value = PopopxBusinessStore.connections.size.takeIf { it > 0 }?.toString(),
      icon = MR.images.ic_card_giftcard_outline,
      tint = PopopxSeparator,
      solidIcon = true,
      onClick = { showMyBusinessPage() }
    )
  }
}

// MARK: - group 4: privacy and security defences

@Composable
private fun MeSecurityCard(panic: PopopxPanicWipeUiState, fuseOn: Boolean, startModalCount: Int) {
  val appPrefs = chatModel.controller.appPrefs
  var protectScreen by remember(startModalCount) { mutableStateOf(appPrefs.privacyProtectScreen.get()) }
  var sanitizeLinks by remember(startModalCount) { mutableStateOf(appPrefs.privacySanitizeLinks.get()) }
  // iOS reads the motion guard's own switch (`PopopxMeView.swift:520`); the duress code's
  // configured-ness is a different fact and would say "Turned on" with the lock itself off.
  val antiTheftOn = PopopxAntiTheftMotionGuard.shared.enabled
  // Taps one and two leave the arming machine's countable state changing without touching a
  // Compose snapshot, so this counter is what makes the row's own value line honest.
  var tapSignal by remember { mutableStateOf(0) }

  PopopxSection(title = stringResource(MR.strings.me_group_security)) {
    PopopxPickerRow(
      label = stringResource(MR.strings.me_privacy_settings),
      value = null,
      icon = MR.images.ic_secure_shield_lock,
      tint = PopopxBrand,
      solidIcon = true,
      onClick = {
        ModalManager.start.showModal(settings = true, cardScreen = true) {
          PrivacySettingsView(
            chatModel,
            { modalView -> { ModalManager.start.showModal(settings = true, cardScreen = true) { modalView(chatModel) } } },
            AppLock::setPerformLA
          )
        }
      }
    )
    PopopxDivider()
    PopopxToggleRow(
      title = stringResource(MR.strings.protect_app_screen),
      checked = protectScreen,
      note = stringResource(MR.strings.me_protect_note),
      icon = MR.images.ic_visibility_off,
      tint = PopopxSeparator,
      solidIcon = true,
      onCheckedChange = {
        appPrefs.privacyProtectScreen.set(it)
        protectScreen = it
        platform.androidApplyScreenProtection(it)
      }
    )
    PopopxDivider()
    PopopxToggleRow(
      title = stringResource(MR.strings.sanitize_links_toggle),
      checked = sanitizeLinks,
      note = stringResource(MR.strings.me_sanitize_note),
      icon = MR.images.ic_link,
      tint = PopopxSeparator,
      solidIcon = true,
      onCheckedChange = {
        appPrefs.privacySanitizeLinks.set(it)
        sanitizeLinks = it
      }
    )
    PopopxDivider()
    PopopxPickerRow(
      label = stringResource(MR.strings.me_anti_theft),
      value = stringResource(if (antiTheftOn) MR.strings.me_turned_on else MR.strings.me_turned_off),
      icon = MR.images.ic_secure_shield_warning,
      tint = PopopxBrand,
      solidIcon = true,
      onClick = { showAntiTheftSettingsPage() }
    )
    PopopxDivider()
    Column(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xxs)) {
      val panicValue = when {
        panic.isConfirming.value -> stringResource(MR.strings.me_panic_awaiting)
        !fuseOn -> stringResource(MR.strings.me_panic_disabled)
        tapSignal > 0 && panic.arming.tapCount > 0 ->
          stringResource(MR.strings.me_panic_taps).format(panic.arming.tapCount)
        else -> stringResource(MR.strings.me_panic_ready)
      }
      // iOS hand-assembles this row so the 33-character title keeps a leading column and the state
      // line sits under it; `stacked` reproduces exactly that shape with the shared atoms.
      PopopxPickerRow(
        label = stringResource(MR.strings.me_panic_row),
        value = panicValue,
        icon = MR.images.ic_warning_filled,
        tint = PopopxDangerFill,
        stacked = true,
        solidIcon = true,
        enabled = fuseOn,
        onClick = {
          if (fuseOn) {
            panic.tap()
            tapSignal++
          }
        }
      )
      Text(
        stringResource(MR.strings.me_panic_note),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(horizontal = PopopxSpace.xxs)
      )
      Spacer(Modifier.height(PopopxSpace.xxs))
      Text(
        stringResource(MR.strings.me_panic_scope),
        style = PopopxTypeScale.overline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(horizontal = PopopxSpace.xxs)
      )
    }
  }
}

// MARK: - group 5: help and about

@Composable
private fun MeHelpCard() {
  PopopxSection {
    PopopxPickerRow(
      label = stringResource(MR.strings.me_help_row),
      value = null,
      icon = MR.images.ic_help,
      tint = PopopxSeparator,
      solidIcon = true,
      onClick = {
        ModalManager.start.showModal(cardScreen = true) {
          HelpAndSupportView(
            chatModel,
            { modalView -> { ModalManager.start.showModal { modalView(chatModel) } } },
            { modalView -> { ModalManager.start.showCustomModal { close -> modalView(chatModel, close) } } }
          )
        }
      }
    )
  }
}
