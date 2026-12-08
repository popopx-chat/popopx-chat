package chat.popopx.common.views.chatlist

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.onRightClick
import chat.popopx.common.ui.theme.LocalPopopxMacMessagesStyle
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

object NoIndication : IndicationNodeFactory {
  // Should be as a class, not an object. Otherwise, crash
  private class NoIndicationInstance : Modifier.Node(), DrawModifierNode {
    override fun ContentDrawScope.draw() { drawContent() }
  }
  override fun create(interactionSource: InteractionSource): DelegatableNode = NoIndicationInstance()
  override fun hashCode(): Int = -1
  override fun equals(other: Any?) = other === this
}

@Composable
actual fun ChatListNavLinkLayout(
  chatLinkPreview: @Composable () -> Unit,
  click: () -> Unit,
  dropdownMenuItems: (@Composable () -> Unit)?,
  showMenu: MutableState<Boolean>,
  disabled: Boolean,
  selectedChat: State<Boolean>,
  nextChatSelected: State<Boolean>,
) {
  // Hover is the pointer's version of the long press: the row takes a faint wash and a More key
  // appears, and the key opens the same menu the right click does.
  val interaction = remember { MutableInteractionSource() }
  val hovered by interaction.collectIsHoveredAsState()
  val ios = LocalPopopxMacMessagesStyle.current
  var modifier = Modifier.fillMaxWidth()
  if (!disabled) modifier = modifier
    .combinedClickable(
      interactionSource = interaction,
      indication = LocalIndication.current,
      onClick = click,
      onLongClick = { showMenu.value = true }
    )
    .onRightClick { showMenu.value = true }
  CompositionLocalProvider(
    LocalIndication provides if (selectedChat.value && !disabled) NoIndication else LocalIndication.current
  ) {
    Box(modifier) {
      if (hovered && !selectedChat.value && !disabled) {
        Box(Modifier.matchParentSize().background(MaterialTheme.colors.onBackground.copy(0.035f)))
      }
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(
            start = if (ios) 16.dp else 8.dp,
            top = if (ios) 10.dp else 8.dp,
            end = if (ios) 16.dp else 12.dp,
            bottom = if (ios) 10.dp else 8.dp,
          ),
        verticalAlignment = Alignment.Top
      ) {
        chatLinkPreview()
      }
      if (selectedChat.value) {
        Box(Modifier.matchParentSize().background(MaterialTheme.colors.onBackground.copy(0.05f)))
      }
      if (hovered && !disabled && dropdownMenuItems != null) {
        Box(Modifier.align(Alignment.CenterEnd).padding(end = 6.dp)) {
          IconButton(onClick = { showMenu.value = true }, modifier = Modifier.size(26.dp)) {
            Icon(
              painterResource(MR.images.ic_more_horiz),
              stringResource(MR.strings.icon_descr_more_button),
              modifier = Modifier.size(18.dp),
              tint = MaterialTheme.colors.secondary
            )
          }
        }
      }
      if (dropdownMenuItems != null) {
        DefaultDropdownMenu(showMenu, dropdownMenuItems = dropdownMenuItems)
      }
    }
  }
  if (selectedChat.value || nextChatSelected.value) {
    if (ios) Divider(thickness = PopopxSize.hairline, color = PopopxSeparator) else Divider()
  } else {
    if (ios) Divider(Modifier.padding(start = 16.dp), thickness = PopopxSize.hairline, color = PopopxSeparator)
    else Divider(Modifier.padding(horizontal = 8.dp))
  }
}
