package chat.popopx.common.views.chatlist

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.onRightClick
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.glass.popopxGlassRim
import chat.popopx.common.ui.glass.popopxSpringPress
import chat.popopx.common.ui.glass.style
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val PopopxChatListRowShape = RoundedCornerShape(16.dp)
private val PopopxChatListRowSwipeSlotWidth = 64.dp
private val PopopxChatListRowGlassCornerRadius = 16.dp

// The row is a card, as on iOS (`PopopxChatRow` in ChatsListView.swift: card radius 16, 0.5 hairline,
// padding 12, gutter/space2XS insets). Long-press opens the dropdown menu; horizontal swipes reveal
// the same per-type action tables iOS attaches with `.swipeActions` (`PopopxChatRowSwipe`,
// ChatsListView.swift:1423+): the card slides aside over a tinted button panel, one tap runs the
// action and settles the row back.
@Composable
actual fun ChatListNavLinkLayout(
  chatLinkPreview: @Composable () -> Unit,
  click: () -> Unit,
  dropdownMenuItems: (@Composable () -> Unit)?,
  showMenu: MutableState<Boolean>,
  disabled: Boolean,
  selectedChat: State<Boolean>,
  nextChatSelected: State<Boolean>,
  leadingActions: List<PopopxSwipeAction>,
  trailingActions: List<PopopxSwipeAction>,
) {
  val shape = PopopxChatListRowShape
  val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
  val rtlSign = if (rtl) -1f else 1f
  val scope = rememberCoroutineScope()
  val offset = remember { Animatable(0f) }
  val pressSource = remember { MutableInteractionSource() }
  // Glisse Regular tone as a frost wash over the opaque card: the surface must stay opaque so the
  // swipe panels underneath cannot ghost through at rest, so the glass read comes from the wash,
  // the lit top rim and the outer hairline rather than from backdrop sampling.
  val cardGlass = PopopxGlassTier.Regular.style()
  val translationX = remember(offset, rtlSign) { { offset.value * rtlSign } }
  val settle: (Float) -> Unit = remember(scope, offset) {
    { target -> scope.launch { offset.animateTo(target, tween(160)) } }
  }
  val close = remember(settle) { { settle(0f) } }
  val swipable = !disabled && (leadingActions.isNotEmpty() || trailingActions.isNotEmpty())
  val leadingCount = leadingActions.size
  val trailingCount = trailingActions.size
  val revealSide by remember(offset) {
    derivedStateOf {
      val value = offset.value
      if (value > 0f) 1 else if (value < 0f) -1 else 0
    }
  }
  val showLeading = revealSide > 0 && leadingCount > 0
  val showTrailing = revealSide < 0 && trailingCount > 0

  Box(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 4.dp)
  ) {
    Layout(
      modifier = Modifier
        .fillMaxWidth()
        .clip(shape),
      content = {
        // Panels only enter composition while a swipe is revealed; at rest rows pay no extra
        // subcomposition or measurement for the action slots hidden behind the card.
        if (showLeading) {
          Row(Modifier.fillMaxHeight()) {
            leadingActions.forEach { action ->
              PopopxSwipeSlot(action, Modifier.weight(1f)) {
                close()
                action.onClick()
              }
            }
          }
        }
        if (showTrailing) {
          Row(Modifier.fillMaxHeight()) {
            trailingActions.forEach { action ->
              PopopxSwipeSlot(action, Modifier.weight(1f)) {
                close()
                action.onClick()
              }
            }
          }
        }
        Box(
          Modifier
            .popopxSpringPress(pressSource, translationX = translationX)
            .clip(shape)
            .then(
              if (!disabled) Modifier
                .combinedClickable(
                  interactionSource = pressSource,
                  indication = LocalIndication.current,
                  onClick = { if (offset.value != 0f) close() else click() },
                  onLongClick = { if (offset.value != 0f) close() else showMenu.value = true },
                )
                .onRightClick { showMenu.value = true }
              else Modifier
            )
            .then(
              if (swipable) Modifier.pointerInput(leadingCount, trailingCount, rtlSign) {
                fun panelBounds(): Pair<Float, Float> {
                  val maxPanel = size.width * 0.78f
                  val slotPx = PopopxChatListRowSwipeSlotWidth.toPx()
                  val leadingPx = if (leadingCount == 0) 0f else minOf(slotPx * leadingCount, maxPanel)
                  val trailingPx = if (trailingCount == 0) 0f else minOf(slotPx * trailingCount, maxPanel)
                  return leadingPx to trailingPx
                }
                detectHorizontalDragGestures(
                  onDragEnd = {
                    val (leadingPx, trailingPx) = panelBounds()
                    val target = when {
                      offset.value > leadingPx * 0.35f -> leadingPx
                      offset.value < -trailingPx * 0.35f -> -trailingPx
                      else -> 0f
                    }
                    scope.launch { offset.animateTo(target, tween(160)) }
                  },
                  onDragCancel = { scope.launch { offset.animateTo(0f, tween(160)) } },
                  onHorizontalDrag = { change, dragAmount ->
                    change.consume()
                    val (leadingPx, trailingPx) = panelBounds()
                    scope.launch { offset.snapTo((offset.value + dragAmount * rtlSign).coerceIn(-trailingPx, leadingPx)) }
                  }
                )
              } else Modifier
            )
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .background(MaterialTheme.colors.surface, shape)
              .background(cardGlass.fill, shape)
              .popopxGlassRim(
                cornerRadius = PopopxChatListRowGlassCornerRadius,
                shine = cardGlass.rimShine,
                edge = cardGlass.edge,
                topLit = cardGlass.topLitRim,
              )
              .padding(12.dp),
            verticalAlignment = Alignment.Top
          ) {
            chatLinkPreview()
          }
        }
      }
    ) { measurables, constraints ->
      val card = measurables.last().measure(constraints)
      val cardWidth = card.width
      val cardHeight = card.height
      val slotPx = PopopxChatListRowSwipeSlotWidth.roundToPx()
      val maxPanelPx = (cardWidth * 0.78f).roundToInt()
      var index = 0
      val leadingPlaceable = if (showLeading) {
        measurables[index++].measure(
          Constraints.fixed(minOf(slotPx * leadingCount, maxPanelPx), cardHeight)
        )
      } else {
        null
      }
      val trailingPlaceable = if (showTrailing) {
        measurables[index++].measure(
          Constraints.fixed(minOf(slotPx * trailingCount, maxPanelPx), cardHeight)
        )
      } else {
        null
      }
      layout(cardWidth, cardHeight) {
        leadingPlaceable?.placeRelative(0, 0)
        trailingPlaceable?.placeRelative(cardWidth - trailingPlaceable.width, 0)
        card.placeRelative(0, 0)
      }
    }
    if (dropdownMenuItems != null) {
      DefaultDropdownMenu(showMenu, dropdownMenuItems = dropdownMenuItems)
    }
  }
}

@Composable
private fun PopopxSwipeSlot(action: PopopxSwipeAction, modifier: Modifier = Modifier, onClick: () -> Unit) {
  Column(
    modifier
      .fillMaxHeight()
      .background(action.tint)
      .clickable(onClick = onClick)
      .padding(horizontal = PopopxSpace.xxs),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center
  ) {
    Icon(painterResource(action.icon), null, Modifier.size(PopopxSize.iconL), tint = action.ink)
    Spacer(Modifier.height(PopopxSpace.xxs))
    Text(
      action.label,
      style = PopopxTypeScale.micro,
      color = action.ink,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
