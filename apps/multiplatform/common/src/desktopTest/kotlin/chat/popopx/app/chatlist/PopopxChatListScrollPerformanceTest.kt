package chat.popopx.app.chatlist

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun repoFile(relative: String): File {
  var dir: File? = File(System.getProperty("user.dir")).absoluteFile
  while (dir != null) {
    for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
      if (candidate.isFile) return candidate
    }
    dir = dir.parentFile
  }
  error("$relative not found walking up from ${System.getProperty("user.dir")}")
}

private fun stripped(relative: String): String =
  repoFile(relative).readText()
    .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
    .replace(Regex("//[^\\n]*"), " ")

class PopopxChatListScrollPerformanceTest {
  @Test
  fun chatListScrollDirectionDoesNotRecomposeOnEveryScrollOffset() {
    val source = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ChatListView.kt")
    assertFalse(
      "LaunchedEffect(listState.firstVisibleItemIndex" in source,
      "scroll offset state must not be read as a composition key: it recomposes the whole chat list on every scroll tick",
    )
    assertTrue(
      "snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }" in source,
      "scroll direction must be tracked from snapshotFlow so scroll state stays out of composition",
    )
    assertTrue(
      ".collect { (currentIndex, currentScrollOffset) ->" in source,
      "scroll direction collector must consume the snapshotFlow pair",
    )
  }

  @Test
  fun chatListBreathingAnimationsOnlyInvalidateDrawLayers() {
    val membership = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxMembershipViews.kt")
    for (token in listOf(
      "val breath: State<Float>",
      "val spin: State<Float>",
      "alpha = breath.value",
      "rotationZ = spin.value",
    )) {
      assertTrue(token in membership, "membership capsule animation must read state in graphicsLayer: missing $token")
    }
    val header = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/PopopxMessagesHeader.kt")
    for (token in listOf(
      "val dim: State<Float>",
      "graphicsLayer { alpha = dim.value }",
    )) {
      assertTrue(token in header, "status capsule breathing must read state in graphicsLayer: missing $token")
    }
  }

  @Test
  fun chatListSwipePanelsOnlyExistForTheRevealedSide() {
    val source = stripped("common/src/androidMain/kotlin/chat/popopx/common/views/chatlist/ChatListNavLinkView.android.kt")
    assertFalse("BoxWithConstraints" in source, "each row must avoid the subcomposition BoxWithConstraints adds")
    for (token in listOf(
      "val revealSide by remember(offset)",
      "if (value > 0f) 1 else if (value < 0f) -1 else 0",
      "val showLeading = revealSide > 0 && leadingCount > 0",
      "val showTrailing = revealSide < 0 && trailingCount > 0",
    )) {
      assertTrue(token in source, "swipe panels must be side-gated so the hidden side never ghost through the card corners: missing $token")
    }
  }
}
