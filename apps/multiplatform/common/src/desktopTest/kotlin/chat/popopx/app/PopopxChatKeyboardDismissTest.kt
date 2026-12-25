package com.popopxchat.popopx

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import chat.popopx.common.views.chat.popopxChatImeDismissOnTap
import chat.popopx.common.views.chat.rememberPopopxChatImeDismiss
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private object ChatKeyboardInstantMotion : MotionDurationScale {
  override val scaleFactor = 0f
}

private fun scene(width: Int = 400, height: Int = 400, content: @Composable () -> Unit): ImageComposeScene =
  ImageComposeScene(
    width = width,
    height = height,
    density = Density(1f),
    coroutineContext = Dispatchers.Unconfined + ChatKeyboardInstantMotion,
    content = content,
  )

private fun ImageComposeScene.tap(x: Float, y: Float) {
  sendPointerEvent(PointerEventType.Press, Offset(x, y), type = PointerType.Touch)
  sendPointerEvent(PointerEventType.Release, Offset(x, y), type = PointerType.Touch)
  render(1_000_000_000L)
}

// The chat list contract: unconsumed taps in the message area dismiss the IME; taps a child
// handles itself (links, voice playback, the order card's pay button) keep the keyboard and run
// the child action; scrolling is a drag and never trips the detector; arriving messages neither
// dismiss the keyboard nor steal composer focus.
class PopopxChatKeyboardDismissTest {
  @Test
  fun blankAreaTapDismissesAndChildControlsKeepTheirClicks() {
    var dismissals = 0
    var childClicks = 0
    scene {
      MaterialTheme {
        Box(Modifier.fillMaxSize().popopxChatImeDismissOnTap({ dismissals++ })) {
          Box(
            Modifier
              .padding(start = 16.dp, top = 16.dp)
              .size(120.dp, 48.dp)
              .background(Color.LightGray)
              .clickable { childClicks++ }
          )
          Text("plain message", Modifier.align(Alignment.Center))
        }
      }
    }.use { scene ->
      scene.render(0)
      scene.tap(300f, 350f)
      assertEquals(1, dismissals, "a tap on the blank list area dismisses the keyboard")
      assertEquals(0, childClicks)
      scene.tap(60f, 36f)
      assertEquals(1, dismissals, "a tap consumed by a child control must not reach the list detector")
      assertEquals(1, childClicks, "the child control still runs its own click")
      scene.tap(200f, 200f)
      assertEquals(2, dismissals, "a tap on plain message text dismisses the keyboard")
    }
  }

  @Test
  fun draggingTheMessageListDoesNotDismiss() {
    var dismissals = 0
    scene {
      MaterialTheme {
        LazyColumn(Modifier.fillMaxSize().popopxChatImeDismissOnTap({ dismissals++ })) {
          items((1..80).toList()) { i -> Text("message $i", Modifier.fillMaxWidth().padding(8.dp)) }
        }
      }
    }.use { scene ->
      scene.render(0)
      scene.sendPointerEvent(PointerEventType.Press, Offset(200f, 350f), type = PointerType.Touch)
      for (y in listOf(340f, 320f, 290f, 250f, 200f, 150f, 100f)) {
        scene.sendPointerEvent(PointerEventType.Move, Offset(200f, y), type = PointerType.Touch)
      }
      scene.sendPointerEvent(PointerEventType.Release, Offset(200f, 100f), type = PointerType.Touch)
      scene.render(2_000_000_000L)
      assertEquals(0, dismissals, "scrolling the list drags, so the tap detector must stay quiet")
    }
  }

  @Test
  fun dismissActionClearsComposerFocus() {
    var dismiss: (() -> Unit)? = null
    var composerFocused = false
    val requester = FocusRequester()
    val text = mutableStateOf("")
    scene {
      MaterialTheme {
        Column {
          BasicTextField(
            value = text.value,
            onValueChange = { text.value = it },
            modifier = Modifier
              .focusRequester(requester)
              .onFocusChanged { composerFocused = it.isFocused }
              .size(300.dp, 48.dp)
              .background(Color.LightGray)
          )
          val action = rememberPopopxChatImeDismiss()
          SideEffect { dismiss = action }
        }
        LaunchedEffect(Unit) { requester.requestFocus() }
      }
    }.use { scene ->
      scene.render(0)
      scene.render(1_000_000_000L)
      assertTrue(composerFocused, "the composer holds focus before the message-area action")
      dismiss!!.invoke()
      scene.render(2_000_000_000L)
      assertEquals(false, composerFocused, "the message-area action drops composer focus")
    }
  }

  @Test
  fun newInboundItemsNeitherDismissNorStealFocus() {
    var dismissals = 0
    var composerFocused = false
    val requester = FocusRequester()
    val text = mutableStateOf("")
    val messages = mutableStateListOf("existing message")
    scene {
      MaterialTheme {
        Column {
          LazyColumn(Modifier.weight(1f).fillMaxWidth().popopxChatImeDismissOnTap({ dismissals++ })) {
            items(messages.toList()) { m -> Text(m, Modifier.fillMaxWidth().padding(8.dp)) }
          }
          BasicTextField(
            value = text.value,
            onValueChange = { text.value = it },
            modifier = Modifier
              .focusRequester(requester)
              .onFocusChanged { composerFocused = it.isFocused }
              .fillMaxWidth()
              .height(48.dp)
              .background(Color.LightGray)
          )
        }
        LaunchedEffect(Unit) { requester.requestFocus() }
      }
    }.use { scene ->
      scene.render(0)
      scene.render(1_000_000_000L)
      assertTrue(composerFocused)
      messages.add("inbound message 1")
      messages.add("inbound message 2")
      scene.render(2_000_000_000L)
      assertTrue(composerFocused, "arriving messages must not steal composer focus")
      assertEquals(0, dismissals, "arriving messages must not dismiss the keyboard")
    }
  }

  // The whisper bar and the gaps around it sit below the message list, so their blank parts are
  // outside the list detector. With the keyboard up they cover most of the phone screen; blank
  // taps there must dismiss too, while the bar's own controls (fields, keys) keep their taps.
  @Test
  fun composerSurroundingsDismissOnlyOnUnconsumedTaps() {
    var dismissals = 0
    var fieldFocused = false
    var buttonClicks = 0
    val text = mutableStateOf("")
    scene {
      MaterialTheme {
        Column(Modifier.fillMaxSize()) {
          Box(Modifier.weight(1f).fillMaxWidth().background(Color.White))
          Column(Modifier.fillMaxWidth().popopxChatImeDismissOnTap({ dismissals++ })) {
            Box(Modifier.fillMaxWidth().height(40.dp)) // blank band inside the bar card
            BasicTextField(
              value = text.value,
              onValueChange = { text.value = it },
              modifier = Modifier
                .onFocusChanged { fieldFocused = it.isFocused }
                .fillMaxWidth()
                .height(48.dp)
                .background(Color.LightGray)
            )
            Box(Modifier.fillMaxWidth().height(48.dp).background(Color.Blue).clickable { buttonClicks++ })
          }
        }
      }
    }.use { scene ->
      scene.render(0)
      scene.tap(200f, 280f)
      assertEquals(1, dismissals, "a blank band inside the bar dismisses the keyboard")
      assertEquals(0, buttonClicks)
      assertEquals(false, fieldFocused)
      scene.tap(200f, 328f)
      scene.render(2_000_000_000L)
      assertEquals(1, dismissals, "a tap the bar's field handles must not reach the detector")
      assertTrue(fieldFocused, "the bar's field takes the tap and the focus itself")
      scene.tap(200f, 376f)
      assertEquals(1, dismissals, "a tap on a bar key must not reach the detector")
      assertEquals(1, buttonClicks, "the bar key still runs its own action")
    }
  }
}
