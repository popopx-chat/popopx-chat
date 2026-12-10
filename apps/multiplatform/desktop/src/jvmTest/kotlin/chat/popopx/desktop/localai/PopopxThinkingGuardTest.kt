package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxDigestWindow
import chat.popopx.common.localai.PopopxLocalAiRouteKind
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The Qwen3 thinking-mode guard on the desktop pipeline, driven through the REAL HTTP seam: a
 * loopback server that speaks the Ollama dialect answers `probe()` and `generate()`, so the
 * router, the probe's payload and the sanitizer are exercised together, without mocking any of
 * them. The contract under test:
 *
 *  - every request carries the soft switch (`/no_think` in the prompt, `"think": false` in the
 *    JSON), so the model is asked not to think in the first place;
 *  - a response whose thinking block is followed by an answer ships only the answer;
 *  - a response that is pure thinking cleans to nothing and the router falls back to extraction
 *    or to "no model spoke" — the monologue is never shown as the answer.
 */
class PopopxThinkingGuardTest {
  private var server: FakeOllama? = null

  @AfterTest
  fun stopServer() {
    server?.stop()
    server = null
  }

  /** A fake Ollama on loopback: /api/tags lists one qwen3 model, /api/generate replays [reply]. */
  private class FakeOllama(var reply: String) {
    @Volatile var lastBody: String? = null
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
      http.createContext("/api/tags") { exchange ->
        respond(exchange, """{"models":[{"name":"qwen3:8b"}]}""")
      }
      http.createContext("/api/generate") { exchange ->
        lastBody = exchange.requestBody.bufferedReader().use { it.readText() }
        respond(exchange, buildJsonObject { put("response", JsonPrimitive(reply)) }.toString())
      }
      http.start()
    }

    val port: Int get() = http.address.port

    fun stop() = http.stop(0)

    private fun respond(exchange: HttpExchange, body: String) {
      val bytes = body.toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
  }

  private fun fakeOllama(reply: String): FakeOllama = FakeOllama(reply).also { server = it }

  private fun routerFor(port: Int): PopopxInferenceRouter {
    val emptyModels = kotlin.io.path.createTempDirectory("popopx-no-models").toFile()
    emptyModels.deleteOnExit()
    return PopopxInferenceRouter(
      installer = PopopxModelInstaller(emptyModels),
      ollama = PopopxOllamaProbe(port = port),
      mnn = PopopxMnnEngine(),
      // Hermetic: the real default reads the user's persisted tier; this suite tests the guard.
      preference = { PopopxLocalAiPreference.AUTO },
    )
  }

  private fun window() = PopopxDigestWindow(listOf("Alice: lunch at 12?", "Bob: works for me"), droppedMessages = 0)

  @Test
  fun aThinkingBlockNeverReachesTheSummaryAndTheRequestAsksItNotToThink() {
    val fake = fakeOllama(
      "<think>The user asks for a summary.\nLet me analyze the conversation first.</think>\n" +
        "Key points:\n- lunch at 12 is agreed",
    )

    val result = runBlocking { routerFor(fake.port).summarizeChat(window(), chinese = false) }

    assertEquals(PopopxLocalAiRouteKind.Ollama, result.route.kind, "the fake engine did answer")
    assertEquals("Key points:\n- lunch at 12 is agreed", result.text, "only the answer ships, never the monologue")
    val body = assertNotNull(fake.lastBody, "the request body must be captured")
    assertTrue(body.contains("\"think\":false"), "the payload must disable thinking explicitly: $body")
    assertTrue(body.contains("/no_think"), "the prompt must carry the Qwen3 soft switch: $body")
  }

  @Test
  fun aThinkingOnlyAnswerCountsAsNoModelSpokeAndFallsBackToExtraction() {
    val fake = fakeOllama("<think>still reasoning when the token budget ran out")

    val result = runBlocking { routerFor(fake.port).summarizeChat(window(), chinese = false) }

    assertEquals(PopopxLocalAiRouteKind.Extractive, result.route.kind, "a pure-thinking turn is not an answer")
    assertTrue(result.text.contains("• Alice"), "the extractive fallback keeps the summary useful")
  }

  @Test
  fun theDrafterCompletionIsCleanedAndAnEmptyCleanMeansNoModelSpoke() {
    val fake = fakeOllama("<think>drafting the reply now. The user wants confirmation.</think>Sure, eight works.")
    val router = routerFor(fake.port)
    assertEquals("Sure, eight works.", router.complete("Draft one short reply."))

    fake.reply = "<think>monologue only, no answer"
    assertNull(router.complete("Draft one short reply."), "a thinking-only draft must use the templates")
  }

  @Test
  fun theMnnEngineCleansThroughTheSharedSanitizer() {
    assertEquals("Final answer.", PopopxMnnEngine.cleanModelText("<think>monologue</think>Final answer."))
    assertEquals(
      "Partial answer.",
      PopopxMnnEngine.cleanModelText("Partial answer.<think>cut off mid-thought"),
      "an unclosed block must lose its tail, not the answer before it",
    )
    assertEquals(
      "",
      PopopxMnnEngine.cleanModelText("<think>only reasoning, budget exhausted"),
      "a thinking-only turn must clean to empty so generate() returns null",
    )
  }

  @Test
  fun bothRequestPathsAndTheSingleGuardStayWiredInSource() {
    val router = codeOnly(source("chat/popopx/desktop/localai/PopopxInferenceRouter.kt"))
    val completeStart = router.indexOf("fun complete(prompt: String")
    val routeStart = router.indexOf("private fun route(")
    val ollamaStart = router.indexOf("private fun tryOllama(")
    val builtinStart = router.indexOf("private fun tryBuiltin(")
    assertTrue(
      completeStart > 0 && routeStart > completeStart && ollamaStart > routeStart && builtinStart > ollamaStart,
      "both entry points and their two engine helpers exist, in order",
    )
    for ((label, start) in listOf("complete" to completeStart, "route" to routeStart)) {
      val nextStart = if (label == "complete") routeStart else ollamaStart
      val body = router.substring(start, nextStart)
      assertTrue(
        body.contains("PopopxLocalAiSanitizer.noThinkPrompt(prompt)"),
        "$label must send the /no_think soft switch",
      )
      assertTrue(
        body.contains("for (engine in engineOrder())"),
        "$label must walk the user's tier order",
      )
    }
    for ((label, start) in listOf("tryOllama" to ollamaStart, "tryBuiltin" to builtinStart)) {
      val nextStart = if (label == "tryOllama") builtinStart else router.length
      assertTrue(
        router.substring(start, nextStart).contains("PopopxLocalAiSanitizer.usableAnswer("),
        "$label must run every engine answer through the acceptance gate",
      )
    }
    assertEquals(
      2,
      Regex(Regex.escape("PopopxLocalAiSanitizer.usableAnswer(")).findAll(router).count(),
      "exactly the two engine helpers gate answers; no path may bypass them",
    )
    assertTrue(
      !router.contains("generate(prompt"),
      "no engine may ever receive the raw prompt",
    )

    val engine = codeOnly(source("chat/popopx/desktop/localai/PopopxMnnJni.kt"))
    assertTrue(
      engine.contains("PopopxLocalAiSanitizer.noThinkPrompt(prompt)"),
      "the MNN engine appends the marker for direct callers too",
    )
    assertTrue(
      engine.contains("fun cleanModelText(raw: String): String = PopopxLocalAiSanitizer.stripThinkingContent(raw)"),
      "the engine cleaner must be the shared sanitizer, not a private regex",
    )

    val probe = codeOnly(source("chat/popopx/desktop/localai/PopopxOllamaProbe.kt"))
    assertTrue(probe.contains("put(\"think\", JsonPrimitive(false))"), "the Ollama payload must disable thinking")

    val bridge = codeOnly(source("../common/src/commonMain/cpp/desktop/mnn/popopx_mnn_jni.cpp"))
    assertTrue(
      bridge.contains("\\\"jinja\\\":{\\\"context\\\":{\\\"enable_thinking\\\":false}}"),
      "the MNN config must take the template's disabled-thinking branch at load time",
    )
    assertEquals(
      2,
      Regex(Regex.escape("tokenizerEntry + thinkingGuardEntry")).findAll(bridge).count(),
      "both the metal and the cpu backend configs must carry the jinja guard",
    )
  }

  private fun source(moduleRelative: String): String {
    val candidates = listOf(
      File("src/jvmMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/desktop/src/jvmMain/kotlin/$moduleRelative"),
      File(moduleRelative),
      File("apps/multiplatform/" + moduleRelative.removePrefix("../")),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")
}
