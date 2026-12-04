package chat.popopx.common.secure

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.model.CIDeleteMode
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.BackHandler
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.platform
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.ui.theme.popopxReducedMotion
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.usersettings.doWithAuth
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The list card and the full-screen window of [top-secret view-once], ported from
 * `apps/ios/Shared/Features/SecureEphemeral/PopopxSecureSheetView.swift`. The card's colours and inks must be the same
 * constants on both platforms (that file's `PopopxSecureSurface`): this screen is the only security surface in the app,
 * and a colour that flips with the theme would hand the top-secret content a different contrast than the one that was
 * verified. So the fixed values are repeated here on purpose — `PopopxSecureSurface.ink` on iOS is `Color.popopx(0xF4F4F6)`,
 * the non-flipping overload, and the Compose theme's ink tokens all follow `colorScheme`.
 *
 * The window keeps the iOS subset Android can honour without the capture-detection stack: the spotlight and line-by-line
 * reading modes, the 1 s countdown that turns red in the last 5 seconds, and "close means burn". The anti-rephoto
 * vibration, the blind watermark, camera guard, extend-window purchase and the deletion receipt are not ported; each is
 * named in the 1:1 audit with its reason.
 */
private object SecureSurface {
  val ink = Color(0xFFF4F4F6)
  val inkSecondary = Color(0xFFA6A6B0)
  val inkTertiary = Color(0xFF8A8A94)
  val spotlightRadius = 45.dp
  val blurRadius = 14.dp

  val cardFill: Color @Composable get() = if (isInDarkTheme()) Color(0xFF140C26) else Color(0xFF1A1030)
  val cardBubbleFill: Color @Composable get() = if (isInDarkTheme()) Color(0xFF1B1132) else Color(0xFF241640)
}

private val SecureEmphasis = PopopxTypeScale.body.copy(fontWeight = FontWeight.SemiBold)

enum class PopopxSecureCardState { LOCKED, DAMAGED, UNLOCATED }

/**
 * The top-secret card in the conversation list: same rows, inks and chevron as `PopopxSecureCardBubble`. `unlocated`
 * borrows the question-mark glyph (iOS borrows `questionmark.folder` for the same reason: a missing origin is not a
 * security event, so it does not mint a third shield).
 */
@Composable
fun PopopxSecureCard(
  state: PopopxSecureCardState,
  ttlText: String,
  incoming: Boolean,
  onOpen: () -> Unit,
) {
  val title = when (state) {
    PopopxSecureCardState.LOCKED -> stringResource(MR.strings.popopx_secure_card_title)
    PopopxSecureCardState.DAMAGED -> stringResource(MR.strings.popopx_secure_damaged_title)
    PopopxSecureCardState.UNLOCATED -> stringResource(MR.strings.popopx_secure_unlocated_title)
  }
  val subtitle = when (state) {
    PopopxSecureCardState.LOCKED -> stringResource(MR.strings.popopx_secure_card_locked_hint) + " · " + ttlText
    PopopxSecureCardState.DAMAGED -> stringResource(MR.strings.popopx_secure_damaged_subtitle)
    PopopxSecureCardState.UNLOCATED -> stringResource(MR.strings.popopx_secure_unlocated_subtitle)
  }
  val accessibility = when (state) {
    PopopxSecureCardState.LOCKED ->
      String.format(stringResource(MR.strings.popopx_secure_a11y_locked), ttlText)
    PopopxSecureCardState.DAMAGED -> stringResource(MR.strings.popopx_secure_a11y_damaged)
    PopopxSecureCardState.UNLOCATED -> stringResource(MR.strings.popopx_secure_a11y_unlocated)
  }
  val symbol = when (state) {
    PopopxSecureCardState.LOCKED -> MR.images.ic_secure_shield_lock
    PopopxSecureCardState.DAMAGED -> MR.images.ic_secure_shield_warning
    PopopxSecureCardState.UNLOCATED -> MR.images.ic_question_mark
  }
  val symbolTint = if (state == PopopxSecureCardState.DAMAGED) PopopxDangerFill else PopopxBrand
  val titleInk = if (state == PopopxSecureCardState.UNLOCATED) SecureSurface.inkTertiary else SecureSurface.ink

  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(16.dp))
      .background(SecureSurface.cardBubbleFill)
      .clickable(enabled = state == PopopxSecureCardState.LOCKED, onClick = onOpen)
      .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s)
      .semantics(mergeDescendants = true) { contentDescription = accessibility },
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.width(36.dp)) {
      Icon(painterResource(symbol), null, Modifier.size(18.dp), tint = symbolTint)
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      Text(title, style = SecureEmphasis, color = titleInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text(
        subtitle,
        style = PopopxTypeScale.subheadline,
        color = SecureSurface.inkSecondary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    if (state == PopopxSecureCardState.LOCKED) {
      Spacer(Modifier.width(PopopxSpace.s))
      Icon(
        painterResource(MR.images.ic_chevron_right), null, Modifier.size(12.dp),
        tint = SecureSurface.inkTertiary,
      )
    }
  }
}

/**
 * The card's live half: it owns the state transitions the iOS bubble mount owns (`PopopxSecureBubbleMount`).
 *
 * `damaged` is only ever set when the payload itself fails to open *after* verification passed — a cancelled biometric
 * round must not turn a readable message into a grey dead block, which is exactly the rule `marksCardDamaged` states on
 * iOS. Opening the window happens only for a `locked` card; the window itself enforces FLAG_SECURE and burns the row
 * through `apiDeleteChatItems(..., cidmInternal)` on every exit.
 */
@Composable
fun PopopxSecureCardMount(
  payload: PopopxSecurePayload,
  chat: Chat,
  ci: ChatItem,
) {
  // A live dummy has no row in the database yet, so there is no record a burn could ever delete — the same "origin
  // missing" condition the iOS card calls `unlocated`.
  val canLocate = chat.chatInfo.apiId > 0 && ci.id > 0 && !ci.isLiveDummy
  var state by remember(payload, canLocate) {
    mutableStateOf(if (canLocate) PopopxSecureCardState.LOCKED else PopopxSecureCardState.UNLOCATED)
  }
  val authReason = stringResource(MR.strings.popopx_secure_biometric_reason)
  val authDescription = stringResource(MR.strings.popopx_secure_card_locked_hint)
  val damagedTitle = stringResource(MR.strings.popopx_secure_damaged_title)
  val damagedText = stringResource(MR.strings.popopx_secure_card_damaged)
  PopopxSecureCard(
    state = state,
    ttlText = popopxSecureDuration(payload.ttlSeconds),
    incoming = !ci.chatDir.sent,
  ) {
    if (state != PopopxSecureCardState.LOCKED) return@PopopxSecureCard
    doWithAuth(authReason, authDescription) {
      val plaintext = payload.openText()
      if (plaintext == null) {
        state = PopopxSecureCardState.DAMAGED
        AlertManager.shared.showAlertMsg(title = damagedTitle, text = damagedText)
        return@doWithAuth
      }
      ModalManager.fullscreen.showCustomModal { close ->
        PopopxSecureViewer(
          text = plaintext,
          totalSeconds = payload.ttlSeconds,
          onBurn = { deleteSecureRecord(chat, ci) },
          close = close,
        )
      }
    }
  }
}

private suspend fun deleteSecureRecord(chat: Chat, ci: ChatItem): Boolean {
  val info = chat.chatInfo
  val deletions = ChatModel.controller.apiDeleteChatItems(
    rh = chat.remoteHostId,
    type = info.chatType,
    id = info.apiId,
    scope = info.groupChatScope(),
    itemIds = listOf(ci.id),
    mode = CIDeleteMode.cidmInternal,
  ) ?: return false
  for (deletion in deletions) {
    val toChatItem = deletion.toChatItem
    if (toChatItem != null) {
      ChatModel.chatsContext.upsertChatItem(chat.remoteHostId, toChatItem.chatInfo, toChatItem.chatItem)
    } else {
      ChatModel.chatsContext.removeChatItem(
        chat.remoteHostId, deletion.deletedChatItem.chatInfo, deletion.deletedChatItem.chatItem,
      )
    }
  }
  return true
}

private enum class SecureReadMode { SPOTLIGHT, LINE }
private enum class SecureViewerPhase { READING, BURNED }

/**
 * The security window. Every exit — the destructive button, the system back gesture, the countdown reaching zero — runs
 * the same burn (`requestClose` on iOS): "the burn of view-once is not decided by the user". The deletion result decides
 * which footnote the mask shows, so a record that could not be located says so instead of quietly claiming success.
 */
@Composable
private fun PopopxSecureViewer(
  text: String,
  totalSeconds: Int,
  onBurn: suspend () -> Boolean,
  close: () -> Unit,
) {
  val total = remember(totalSeconds) { totalSeconds.coerceAtLeast(1) }
  var remaining by remember(total) { mutableStateOf(total) }
  var phase by remember { mutableStateOf(SecureViewerPhase.READING) }
  var deleted by remember { mutableStateOf(false) }
  var burning by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val appPrefs = chatModel.controller.appPrefs

  val burn: () -> Unit = {
    if (!burning && phase == SecureViewerPhase.READING) {
      burning = true
      scope.launch {
        deleted = try {
          onBurn()
        } catch (e: Exception) {
          false
        }
        phase = SecureViewerPhase.BURNED
        burning = false
      }
    }
  }

  LaunchedEffect(phase) {
    if (phase != SecureViewerPhase.READING) return@LaunchedEffect
    while (remaining > 0) {
      delay(1_000)
      if (phase == SecureViewerPhase.READING) remaining -= 1
    }
    if (phase == SecureViewerPhase.READING && remaining <= 0) burn()
  }

  // The window is a security surface while it is open, whatever the setting says: the plaintext is on screen, so the
  // recents thumbnail and the screenshot channel must both be blank. The user's own preference comes back on dispose.
  DisposableEffect(Unit) {
    val restore = appPrefs.privacyProtectScreen.get()
    platform.androidApplyScreenProtection(true)
    onDispose { platform.androidApplyScreenProtection(restore) }
  }

  BackHandler {
    if (phase == SecureViewerPhase.BURNED) close() else burn()
  }

  Box(Modifier.fillMaxSize().background(Color.Black)) {
    when (phase) {
      SecureViewerPhase.READING ->
        SecureReading(text = text, total = total, remaining = remaining, onClose = burn)
      SecureViewerPhase.BURNED ->
        SecureMask(
          text = stringResource(MR.strings.popopx_secure_card_destroyed),
          footnote = stringResource(
            if (deleted) MR.strings.popopx_secure_burnt_quietly else MR.strings.popopx_secure_burnt_without_deletion
          ),
          onDismiss = close,
        )
    }
  }
}

@Composable
private fun SecureReading(
  text: String,
  total: Int,
  remaining: Int,
  onClose: () -> Unit,
) {
  var mode by remember { mutableStateOf(SecureReadMode.SPOTLIGHT) }
  Column(
    Modifier
      .fillMaxSize()
      .systemBarsPadding()
      .padding(horizontal = PopopxSpace.gutter)
      .padding(top = PopopxSpace.l, bottom = PopopxSpace.m),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
  ) {
    SecureHeader(total = total, remaining = remaining)
    Box(
      Modifier
        .fillMaxWidth()
        .weight(1f)
        .clip(RoundedCornerShape(16.dp)),
    ) {
      when (mode) {
        SecureReadMode.SPOTLIGHT -> SpotlightReader(text, Modifier.fillMaxSize())
        SecureReadMode.LINE -> LineReader(text, Modifier.fillMaxSize())
      }
    }
    Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
      ReadModeControl(mode) { mode = it }
      Text(
        stringResource(
          if (mode == SecureReadMode.SPOTLIGHT) MR.strings.popopx_secure_hold_hint
          else MR.strings.popopx_secure_line_hint_multi
        ),
        style = PopopxTypeScale.caption,
        color = SecureSurface.inkTertiary,
        modifier = Modifier.fillMaxWidth(),
      )
      Text(
        stringResource(MR.strings.popopx_secure_accessibility_note),
        style = PopopxTypeScale.caption,
        color = SecureSurface.inkTertiary,
        modifier = Modifier.fillMaxWidth(),
      )
      SecureActionButton(
        text = stringResource(MR.strings.popopx_secure_close_destroy),
        icon = MR.images.ic_lock_filled,
        destructive = true,
        onClick = onClose,
        modifier = Modifier.padding(top = PopopxSpace.xxs),
      )
    }
  }
}

@Composable
private fun SecureHeader(total: Int, remaining: Int) {
  val remainingInk = if (remaining <= 5) PopopxDangerFill else SecureSurface.ink
  val secondsRemainingFormat = stringResource(MR.strings.popopx_secure_seconds_remaining)
  Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Icon(
        painterResource(MR.images.ic_secure_shield_lock), null, Modifier.size(17.dp),
        tint = PopopxBrand,
      )
      Spacer(Modifier.width(PopopxSpace.s))
      Text(
        stringResource(MR.strings.popopx_secure_card_title),
        style = PopopxTypeScale.headline,
        color = SecureSurface.ink,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      Spacer(Modifier.width(PopopxSpace.s))
      Text(
        popopxSecureDuration(remaining),
        style = PopopxTypeScale.metric,
        color = remainingInk,
        modifier = Modifier.semantics {
          contentDescription = String.format(secondsRemainingFormat, remaining)
        },
      )
    }
    val target = remaining.toFloat() / total
    val animated by animateFloatAsState(target, label = "secure-progress")
    val reduced = popopxReducedMotion()
    val fraction = if (reduced) target else animated
    Box(
      Modifier
        .fillMaxWidth()
        .height(4.dp)
        .clip(RoundedCornerShape(2.dp))
        .background(SecureSurface.ink.copy(alpha = 0.16f)),
    ) {
      Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(remainingInk))
    }
  }
}

// `stringResource` is @Composable and `semantics` is not, so the format string is resolved one step earlier.
@Composable
private fun ReadModeControl(selected: SecureReadMode, onSelect: (SecureReadMode) -> Unit) {
  Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    SecureReadMode.entries.forEach { mode ->
      val isSelected = mode == selected
      Box(
        Modifier
          .weight(1f)
          .heightIn(min = PopopxSpace.xl)
          .clip(RoundedCornerShape(8.dp))
          .background(if (isSelected) PopopxBrand else Color.Transparent)
          .clickable { if (!isSelected) onSelect(mode) },
        contentAlignment = Alignment.Center,
      ) {
        Text(
          stringResource(
            if (mode == SecureReadMode.SPOTLIGHT) MR.strings.popopx_secure_read_spotlight
            else MR.strings.popopx_secure_read_line
          ),
          style = SecureEmphasis,
          color = if (isSelected) PopopxOnBrand else SecureSurface.inkSecondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

/**
 * Spotlight: two identical text layers, the bottom one blurred 14 dp, the top one masked by a feathered circle under the
 * finger. `Modifier.blur` is a no-op below API 31, so on those devices the bottom layer is drawn transparent instead —
 * drawing it sharp would hand the whole message to a plain screenshot, which is the one thing this mode exists to stop.
 */
@Composable
private fun SpotlightReader(text: String, modifier: Modifier = Modifier) {
  var center by remember { mutableStateOf<Offset?>(null) }
  val radiusPx = with(LocalDensity.current) { SecureSurface.spotlightRadius.toPx() }
  val animatedRadius by animateFloatAsState(
    targetValue = if (center != null) radiusPx else 0f,
    label = "secure-spotlight",
  )
  val reduced = popopxReducedMotion()
  val canBlur = (platform.androidApiLevel ?: 0) >= 31

  Box(
    modifier.pointerInput(Unit) {
      awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        center = down.position
        down.consume()
        var pressed = true
        while (pressed) {
          val event = awaitPointerEvent()
          val change = event.changes.firstOrNull { it.id == down.id }
          if (change == null) {
            pressed = false
          } else {
            center = change.position
            change.consume()
            pressed = change.pressed
          }
        }
        center = null
      }
    },
  ) {
    SecureBodyText(
      text,
      Modifier
        .fillMaxSize()
        .then(if (canBlur) Modifier.blur(SecureSurface.blurRadius) else Modifier.alpha(0f)),
    )
    SecureBodyText(
      text,
      Modifier
        .fillMaxSize()
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
          val finger = center
          val radius = if (reduced) {
            if (finger != null) radiusPx else 0f
          } else {
            animatedRadius
          }
          if (finger == null || radius <= 0f) return@drawWithContent
          drawContent()
          // SwiftUI's three-stop gradient spans `startRadius = 0.55r .. endRadius = r`; the first black stop holds to
          // 0.55r, the clear stop lands on r, and the middle black stop sits halfway between them.
          drawCircle(
            brush = Brush.radialGradient(
              colorStops = arrayOf(
                0f to Color.Black,
                0.55f to Color.Black,
                0.775f to Color.Black.copy(alpha = 0.5f),
                1f to Color.Transparent,
              ),
              center = finger,
              radius = radius,
            ),
            radius = radius,
            center = finger,
            blendMode = BlendMode.DstIn,
          )
        },
    )
  }
}

/**
 * Line by line: one logical line at a time. A full 44 dp of vertical drag moves one line, and a release freezes the line
 * the drag reached — `towardZero` rounding, so half a step never skips one.
 */
@Composable
private fun LineReader(text: String, modifier: Modifier = Modifier) {
  val lines = remember(text) { PopopxReadingLines.lines(text) }
  var committed by remember(lines) { mutableStateOf(0) }
  var drag by remember(lines) { mutableStateOf(0f) }
  val perLinePx = with(LocalDensity.current) { 44.dp.toPx() }
  val maxIndex = (lines.size - 1).coerceAtLeast(0)
  val displayed = if (lines.isEmpty()) -1 else (committed - (drag / perLinePx).toInt()).coerceIn(0, maxIndex)

  Column(
    modifier.pointerInput(lines) {
      detectDragGestures(
        onDragStart = { drag = 0f },
        onDrag = { change, amount ->
          drag += amount.y
          change.consume()
        },
        onDragEnd = {
          if (lines.isNotEmpty()) {
            committed = (committed - (drag / perLinePx).toInt()).coerceIn(0, maxIndex)
          }
          drag = 0f
        },
        onDragCancel = { drag = 0f },
      )
    },
  ) {
    Text(
      if (displayed < 0) text else lines[displayed],
      style = PopopxTypeScale.body,
      color = SecureSurface.ink,
      modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.weight(1f))
    Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      val progress = when {
        lines.size > 1 -> displayed.toFloat() / (lines.size - 1)
        lines.isEmpty() -> 0f
        else -> 1f
      }
      Box(
        Modifier
          .fillMaxWidth()
          .height(4.dp)
          .clip(RoundedCornerShape(2.dp))
          .background(SecureSurface.ink.copy(alpha = 0.16f)),
      ) {
        Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(PopopxBrand))
      }
      Row {
        Text(
          stringResource(
            if (lines.size > 1) MR.strings.popopx_secure_line_hint_multi
            else MR.strings.popopx_secure_line_hint_none
          ),
          style = PopopxTypeScale.caption,
          color = SecureSurface.inkTertiary,
          modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(PopopxSpace.xs))
        Text(
          if (lines.isEmpty()) "0 / 0" else "${displayed + 1} / ${lines.size}",
          style = PopopxTypeScale.metricSmall,
          color = SecureSurface.inkTertiary,
        )
      }
    }
  }
}

@Composable
private fun SecureBodyText(text: String, modifier: Modifier) {
  Text(
    text,
    modifier = modifier,
    style = PopopxTypeScale.body,
    color = SecureSurface.ink,
  )
}

/** The locked/burned overlay: one sentence, one action — no decoration beyond the shield. */
@Composable
private fun SecureMask(text: String, footnote: String, onDismiss: () -> Unit) {
  Box(
    Modifier
      .fillMaxSize()
      .systemBarsPadding()
      .padding(PopopxSpace.m),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(20.dp))
        .background(SecureSurface.cardFill)
        .padding(PopopxSpace.xl),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m),
    ) {
      Icon(
        painterResource(MR.images.ic_secure_shield_lock), null, Modifier.size(40.dp),
        tint = PopopxBrand,
      )
      Text(
        text,
        style = PopopxTypeScale.title2,
        color = SecureSurface.ink,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
      )
      Text(
        footnote,
        style = PopopxTypeScale.callout,
        color = SecureSurface.inkSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
      )
      SecureActionButton(
        text = stringResource(MR.strings.ok),
        icon = null,
        destructive = false,
        onClick = onDismiss,
        modifier = Modifier.padding(top = PopopxSpace.xxs),
        fullWidth = false,
      )
    }
  }
}

@Composable
private fun SecureActionButton(
  text: String,
  icon: ImageResource?,
  destructive: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  fullWidth: Boolean = true,
) {
  val shape = RoundedCornerShape(12.dp)
  val ink = if (destructive) Color.White else SecureSurface.ink
  Row(
    modifier
      .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
      .heightIn(min = 48.dp)
      .clip(shape)
      // The secondary role's fill is the dark card colour iOS already uses on this surface; the component tokens flip
      // with the theme, so the fixed value is spelled here next to the other security-surface constants.
      .background(if (destructive) PopopxDangerFill else Color(0xFF1C1C1E))
      .then(if (destructive) Modifier else Modifier.border(1.dp, Color.White.copy(alpha = 0.4f), shape))
      .clickable(onClick = onClick)
      .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs, Alignment.CenterHorizontally),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null) {
      Icon(painterResource(icon), null, Modifier.size(18.dp), tint = ink)
    }
    Text(text, style = SecureEmphasis, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
  }
}

/**
 * `PopopxReadingLines` from the iOS anti-photo renderer: paragraphs first (every newline spelling, CRLF as one), then
 * a greedy 24-character window cut at a space in the window's second half, else hard-cut (the right answer for CJK).
 * The identity is that only newlines are added and only whitespace is removed.
 */
internal object PopopxReadingLines {
  const val CHARACTERS_PER_LINE = 24

  fun lines(from: String, limit: Int = CHARACTERS_PER_LINE): List<String> {
    if (limit <= 0) return if (from.isEmpty()) emptyList() else listOf(from)
    val result = mutableListOf<String>()
    var start = 0
    var index = 0
    val length = from.length
    while (index <= length) {
      var boundary = index == length
      var step = 1
      if (!boundary && isNewline(from[index])) {
        boundary = true
        if (from[index] == '\r' && index + 1 < length && from[index + 1] == '\n') step = 2
      }
      if (boundary) {
        appendWrapped(from, start, index, limit, result)
        start = index + step
        index += step
      } else {
        index += 1
      }
    }
    return result
  }

  // Every spelling iOS's `Character.isNewline` recognises. Kotlin's Char is a UTF-16 code unit, so a surrogate-pair
  // grapheme counts as two against the budget; 24 is a conservative estimate and erring short only adds a line.
  private fun isNewline(c: Char): Boolean =
    c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' || c == '\u0085' || c == '\u2028' || c == '\u2029'

  private fun appendWrapped(
    characters: String,
    start: Int,
    end: Int,
    limit: Int,
    result: MutableList<String>,
  ) {
    var cursor = start
    while (cursor < end && characters[cursor].isWhitespace()) cursor += 1
    var paragraphEnd = end
    while (paragraphEnd > cursor && characters[paragraphEnd - 1].isWhitespace()) paragraphEnd -= 1
    while (cursor < paragraphEnd) {
      val windowEnd = minOf(cursor + limit, paragraphEnd)
      var cut = windowEnd
      if (windowEnd < paragraphEnd) {
        var probe = windowEnd - 1
        val floor = cursor + (windowEnd - cursor) / 2
        while (probe > cursor) {
          if (characters[probe].isWhitespace() && probe >= floor) {
            cut = probe
            break
          }
          probe -= 1
        }
      }
      if (cut > cursor) result.add(characters.substring(cursor, cut))
      cursor = cut
      while (cursor < paragraphEnd && characters[cursor].isWhitespace()) cursor += 1
    }
  }
}
