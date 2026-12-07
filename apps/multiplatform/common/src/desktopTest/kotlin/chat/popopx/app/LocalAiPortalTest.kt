package chat.popopx.app

import chat.popopx.common.localai.PopopxDigestWindow
import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.localai.PopopxLocalAiPortal
import chat.popopx.common.localai.PopopxLocalAiRouteKind
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The portal seam on the JVM: with nothing installed it must still answer, by extraction. */
class LocalAiPortalTest {
  @Test
  fun withoutAGlueEveryCallFallsBackToExtraction() {
    val window = PopopxDigestWindow(listOf("one", "two"), droppedMessages = 0)
    val chat = runBlocking { PopopxLocalAiPortal.summarizeChat(window, chinese = false) }
    assertEquals(PopopxLocalAiRouteKind.Extractive, chat.route.kind)
    assertTrue(chat.text.contains("• one"))
    assertTrue(chat.text.contains("• two"))

    val health = runBlocking {
      PopopxLocalAiPortal.analyzeHealth(
        "brief text",
        PopopxHealthSnapshot(day = "2026-12-07", steps = 8000),
        chinese = false,
      )
    }
    assertEquals(PopopxLocalAiRouteKind.Extractive, health.route.kind)
    assertEquals("brief text", health.text)
  }
}
