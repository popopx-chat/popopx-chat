package chat.popopx.common.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnMesh
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

// The in-bubble card for an encrypted profile, ported from `ProfileCardBubbleView.swift`. The card reports only
// "which tier this profile is in right now": the title and one status line, never a word of the body.
//
// The clock is never decided here — the storage layer owns the criteria (wall clock, rewind tolerance, rounding
// up). This file layers the two presentation rules the storage layer cannot know:
//
//   1. the 24-hour unread fallback (`unreadAutoBurnAfter`): a privacy card sent but never opened is shown as
//      already expired instead of keeping a door that can be pushed open forever;
//   2. the in-process burn ledger: the burn path calls `forgetRead`, after which `readState` answers Unread
//      again — without the ledger the card would grow its "not opened yet" door back within the session.
//
// While counting the clock is asked every second, unread every two seconds; the persistent tier and the
// outgoing tier never ask it at all (their clock lives on the peer's device). A destroyed card deletes its
// originals once — the displayed "burned" state must be real, not a drawing.

private enum class PopopxProfileCardPhase { PENDING, SEALED, COUNTING, DESTROYED, UNLOCATED }

private val PopopxProfileFillLight = Color(0xFF2A1B4C)
private val PopopxProfileFillDark = Color(0xFF1B1132)
private val PopopxProfileInk = Color(0xFFF4F4F6)
private val PopopxProfileInkSecondary = Color(0xFFA6A6B0)
private val PopopxProfileInkTertiary = Color(0xFF8A8A94)
private val PopopxProfileDangerInk = Color(0xFFFF453A)

private const val POPOPX_PROFILE_UNREAD_FALLBACK_MILLIS = 86_400_000L

@Composable
fun PopopxProfileCardMount(payload: PopopxProfilePayload, chat: Chat, ci: ChatItem) {
  val manifest = payload.manifest
  val store = remember { PopopxProfileStore.shared }
  val incoming = !ci.chatDir.sent
  // Neither the persistent tier nor the outgoing tier asks this clock at all.
  val asksClock = payload.isEphemeral && incoming
  val canLocate = chat.chatInfo.apiId > 0 && ci.id > 0 && !ci.isLiveDummy
  val key = remember(chat.chatInfo.apiId, ci.id) { PopopxProfileReadKey(chat.chatInfo.apiId, ci.id) }
  val scope = rememberCoroutineScope()
  val createdMs = remember(ci.meta.createdAt) { ci.meta.createdAt.toEpochMilliseconds() }

  var phase by remember(payload, canLocate) {
    mutableStateOf(if (canLocate) PopopxProfileCardPhase.PENDING else PopopxProfileCardPhase.UNLOCATED)
  }
  var remaining by remember { mutableIntStateOf(manifest.ttlSeconds) }
  var refusal by remember(payload) { mutableStateOf<String?>(null) }
  var didRemoveMedia by remember(payload) { mutableStateOf(false) }
  var unlockedNow by remember(payload, key) { mutableStateOf(false) }

  val price = manifest.unlockCredits ?: 0
  val unlocked = unlockedNow || (price > 0 && canLocate &&
    PopopxCreditsManager.shared.hasUnlocked(manifest.profileId, chat.chatInfo.apiId, ci.id))
  val unlockRequired = price > 0 && canLocate && !unlocked

  fun settleDestroyed() {
    phase = PopopxProfileCardPhase.DESTROYED
    if (!didRemoveMedia) {
      didRemoveMedia = true
      scope.launch { withContext(Dispatchers.IO) { store.removeAllMedia(manifest.profileId) } }
    }
  }

  LaunchedEffect(payload, canLocate, asksClock) {
    if (!canLocate) {
      phase = PopopxProfileCardPhase.UNLOCATED
      return@LaunchedEffect
    }
    if (!asksClock) {
      phase = PopopxProfileCardPhase.SEALED
      return@LaunchedEffect
    }
    while (true) {
      if (PopopxProfileBurnLedger.isBurned(chat.chatInfo.apiId, ci.id)) {
        settleDestroyed()
        return@LaunchedEffect
      }
      val nowMs = Clock.System.now().toEpochMilliseconds()
      val state = withContext(Dispatchers.IO) { store.readState(key, manifest.ttlSeconds, nowMs) }
      when (state) {
        is PopopxProfileReadState.Unread -> {
          if (nowMs - createdMs > POPOPX_PROFILE_UNREAD_FALLBACK_MILLIS) {
            settleDestroyed()
            return@LaunchedEffect
          }
          phase = PopopxProfileCardPhase.SEALED
        }
        is PopopxProfileReadState.Counting -> {
          if (state.remainingSeconds <= 0) {
            settleDestroyed()
            return@LaunchedEffect
          }
          remaining = state.remainingSeconds
          phase = PopopxProfileCardPhase.COUNTING
        }
        is PopopxProfileReadState.Expired, is PopopxProfileReadState.ClockRewound -> {
          settleDestroyed()
          return@LaunchedEffect
        }
      }
      delay(if (phase == PopopxProfileCardPhase.COUNTING) 1_000L else 2_000L)
    }
  }

  fun openReader(firstOpenedAtSeconds: Double?, initialRemaining: Int) {
    PopopxProfileReaderSession.isPresented = true
    ModalManager.fullscreen.showCustomModal { close ->
      PopopxProfileReader(
        payload = payload,
        chat = chat,
        ci = ci,
        privacyRead = asksClock,
        firstOpenedAtSeconds = firstOpenedAtSeconds,
        initialRemainingSeconds = initialRemaining,
        close = close,
      )
    }
  }

  // The opening clock, iOS `openingClock`: bind the ttl, refuse an expired or rewound window, start the
  // countdown on the first open, and re-read after marking so the remaining seconds handed to the reader are
  // the settled ones (on a cold record `markFirstOpened`'s own return cannot carry them).
  fun beginOpen() {
    refusal = null
    if (PopopxProfileReaderSession.isPresented) {
      refusal = generalGetString(MR.strings.profile_reader_session_open)
      return
    }
    val hasTitle = manifest.title.trim().isNotEmpty()
    val hasBody = manifest.blocks.any { block ->
      when (block) {
        is PopopxProfileBlock.Text -> block.text.trim().isNotEmpty()
        is PopopxProfileBlock.Image, is PopopxProfileBlock.Video -> true
      }
    }
    if (!hasTitle && !hasBody) {
      refusal = generalGetString(MR.strings.profile_reader_empty_profile)
      return
    }
    if (!asksClock) {
      openReader(null, manifest.ttlSeconds)
      return
    }
    scope.launch {
      if (PopopxProfileBurnLedger.isBurned(chat.chatInfo.apiId, ci.id)) {
        settleDestroyed()
        refusal = generalGetString(MR.strings.profile_reader_expired_refusal)
        return@launch
      }
      val nowMs = Clock.System.now().toEpochMilliseconds()
      val state = withContext(Dispatchers.IO) { store.readState(key, manifest.ttlSeconds, nowMs) }
      when (state) {
        is PopopxProfileReadState.Unread -> {
          if (nowMs - createdMs > POPOPX_PROFILE_UNREAD_FALLBACK_MILLIS) {
            settleDestroyed()
            refusal = generalGetString(MR.strings.profile_reader_expired_refusal)
            return@launch
          }
          withContext(Dispatchers.IO) { store.markFirstOpened(key, nowMs) }
          val settled = withContext(Dispatchers.IO) { store.readState(key, manifest.ttlSeconds, nowMs) }
          when (settled) {
            is PopopxProfileReadState.Counting ->
              if (settled.remainingSeconds > 0) {
                openReader(settled.firstOpenedAt, settled.remainingSeconds)
              } else {
                settleDestroyed()
                refusal = generalGetString(MR.strings.profile_reader_expired_refusal)
              }
            is PopopxProfileReadState.Unread ->
              // Just marked yet still unread: a local write failure. Starting from this moment is the honest
              // answer — refusing would tell the user the feature is broken.
              openReader(nowMs / 1_000.0, manifest.ttlSeconds)
            is PopopxProfileReadState.Expired, is PopopxProfileReadState.ClockRewound -> {
              settleDestroyed()
              refusal = generalGetString(MR.strings.profile_reader_expired_refusal)
            }
          }
        }
        is PopopxProfileReadState.Counting -> {
          if (state.remainingSeconds <= 0) {
            settleDestroyed()
            refusal = generalGetString(MR.strings.profile_reader_expired_refusal)
          } else {
            openReader(state.firstOpenedAt, state.remainingSeconds)
          }
        }
        is PopopxProfileReadState.Expired, is PopopxProfileReadState.ClockRewound -> {
          settleDestroyed()
          refusal = generalGetString(MR.strings.profile_reader_expired_refusal)
        }
      }
    }
  }

  fun confirmUnlockThenOpen() {
    scope.launch {
      try {
        withContext(Dispatchers.Default) {
          PopopxCreditsManager.shared.unlockProfile(
            manifest.profileId, chat.chatInfo.apiId, ci.id, price,
            generalGetString(MR.strings.profile_card_unlock_title),
          )
        }
      } catch (e: Exception) {
        // Open only after the charge succeeded: the reverse is "money paid, content never seen".
        refusal = String.format(generalGetString(MR.strings.profile_card_unlock_failed), e.message.orEmpty())
        return@launch
      }
      unlockedNow = true
      beginOpen()
      if (incoming && chat.chatInfo is ChatInfo.Direct) {
        try {
          withContext(Dispatchers.Default) {
            PopopxSilentSignalingRouter.shared.sendProfileUnlockReceipt(manifest.profileId, chat.chatInfo.apiId)
          }
        } catch (e: Exception) {
          // Best effort, as on iOS: the unlock is local and stays; a failed receipt must not undo it.
        }
      }
    }
  }

  fun onTap() {
    when (phase) {
      PopopxProfileCardPhase.SEALED, PopopxProfileCardPhase.COUNTING -> {
        if (unlockRequired) {
          refusal = null
          AlertManager.shared.showAlertDialog(
            title = generalGetString(MR.strings.profile_card_unlock_title),
            text = String.format(
              generalGetString(MR.strings.profile_card_unlock_message),
              price,
              PopopxCreditsManager.shared.balance,
            ),
            confirmText = String.format(generalGetString(MR.strings.profile_card_unlock_confirm), price),
            onConfirm = { confirmUnlockThenOpen() },
            dismissText = generalGetString(MR.strings.cancel_verb),
          )
        } else {
          beginOpen()
        }
      }
      PopopxProfileCardPhase.PENDING, PopopxProfileCardPhase.DESTROYED, PopopxProfileCardPhase.UNLOCATED -> Unit
    }
  }

  val ephemeralLook = payload.isEphemeral
  val fill = if (ephemeralLook) {
    if (isInDarkTheme()) PopopxProfileFillDark else PopopxProfileFillLight
  } else {
    PopopxSurface
  }
  val ink = if (ephemeralLook) PopopxProfileInk else MaterialTheme.colors.onBackground
  val inkSecondary = if (ephemeralLook) PopopxProfileInkSecondary
  else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
  val inkTertiary = if (ephemeralLook) PopopxProfileInkTertiary
  else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary * 0.8f)
  val openable = phase == PopopxProfileCardPhase.SEALED || phase == PopopxProfileCardPhase.COUNTING

  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusCard))
      .background(fill)
      .border(1.dp, PopopxSeparator, RoundedCornerShape(PopopxRadiusCard))
      .clickable(enabled = openable, onClick = ::onTap)
      .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
      val mark = when {
        phase == PopopxProfileCardPhase.DESTROYED -> MR.images.ic_delete_forever_filled
        phase == PopopxProfileCardPhase.UNLOCATED -> MR.images.ic_question_mark
        ephemeralLook -> MR.images.ic_lock_filled
        else -> MR.images.ic_id_card
      }
      val markInk = when {
        phase == PopopxProfileCardPhase.DESTROYED -> inkTertiary
        ephemeralLook -> PopopxBrand
        else -> inkSecondary
      }
      Icon(painterResource(mark), null, Modifier.size(18.dp), tint = markInk)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
        Text(
          popopxProfileOneLine(manifest.title),
          style = PopopxTypeScale.headline,
          color = ink,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
        ProfileBadge(payload = payload, phase = phase, ephemeralLook = ephemeralLook)
      }
      if (openable) {
        Spacer(Modifier.width(PopopxSpace.xxs))
        Icon(painterResource(MR.images.ic_chevron_right), null, Modifier.size(12.dp), tint = inkSecondary)
      }
    }
    val statusText: String? = when (phase) {
      PopopxProfileCardPhase.PENDING -> generalGetString(MR.strings.profile_card_loading)
      PopopxProfileCardPhase.UNLOCATED -> generalGetString(MR.strings.profile_card_unlocated)
      PopopxProfileCardPhase.SEALED ->
        if (payload.isEphemeral) String.format(generalGetString(MR.strings.profile_card_sealed_hint), payload.ttlText)
        else generalGetString(MR.strings.profile_card_standard_hint)
      PopopxProfileCardPhase.COUNTING ->
        String.format(generalGetString(MR.strings.profile_card_seconds_left), remaining)
      PopopxProfileCardPhase.DESTROYED -> generalGetString(MR.strings.profile_card_destroyed)
    }
    statusText?.let {
      Text(
        it,
        style = PopopxTypeScale.caption,
        color = if (phase == PopopxProfileCardPhase.COUNTING && remaining <= 5) PopopxProfileDangerInk
        else inkSecondary,
      )
    }
    if (unlockRequired && (phase == PopopxProfileCardPhase.SEALED || phase == PopopxProfileCardPhase.COUNTING)) {
      Text(
        String.format(generalGetString(MR.strings.profile_card_price), price),
        style = PopopxTypeScale.caption,
        color = PopopxBrand,
      )
    }
    refusal?.let {
      Text(it, style = PopopxTypeScale.caption, color = PopopxProfileDangerInk)
    }
  }
}

@Composable
private fun ProfileBadge(payload: PopopxProfilePayload, phase: PopopxProfileCardPhase, ephemeralLook: Boolean) {
  val destroyed = phase == PopopxProfileCardPhase.DESTROYED
  val text = when {
    destroyed -> generalGetString(MR.strings.profile_card_destroyed_badge)
    payload.isEphemeral -> generalGetString(MR.strings.profile_card_label_ephemeral)
    payload.manifest.deliveryMode == PopopxProfileDelivery.FULL_MEDIA ->
      generalGetString(MR.strings.profile_badge_full_media)
    else -> generalGetString(MR.strings.profile_badge_mesh_text_only)
  }
  val icon: ImageResource = when {
    payload.isEphemeral -> MR.images.ic_lock_filled
    payload.manifest.deliveryMode == PopopxProfileDelivery.FULL_MEDIA -> MR.images.ic_id_card
    else -> MR.images.ic_radiowaves_up_forward_4_bar
  }
  val badgeFill = when {
    destroyed -> Color.White.copy(alpha = 0.10f)
    payload.isEphemeral -> PopopxBrand
    payload.manifest.deliveryMode == PopopxProfileDelivery.FULL_MEDIA -> PopopxBrand
    else -> PopopxMesh
  }
  val badgeInk = when {
    destroyed -> if (ephemeralLook) PopopxProfileInkSecondary
    else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
    payload.isEphemeral -> PopopxOnBrand
    payload.manifest.deliveryMode == PopopxProfileDelivery.FULL_MEDIA -> PopopxOnBrand
    else -> PopopxOnMesh
  }
  Row(
    Modifier
      .clip(RoundedCornerShape(percent = 50))
      .background(badgeFill)
      .padding(vertical = 2.dp, horizontal = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    Icon(painterResource(icon), null, Modifier.size(10.dp), tint = badgeInk)
    Text(text, style = PopopxTypeScale.caption, color = badgeInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
  }
}
