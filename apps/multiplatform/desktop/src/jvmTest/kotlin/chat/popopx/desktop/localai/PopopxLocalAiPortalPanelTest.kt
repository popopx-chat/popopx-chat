package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxDigestWindow
import chat.popopx.common.localai.PopopxHealthSnapshot
import chat.popopx.common.localai.PopopxLocalAiGlue
import chat.popopx.common.localai.PopopxLocalAiPortal
import chat.popopx.common.localai.PopopxLocalAiResult
import chat.popopx.common.localai.PopopxLocalAiRoute
import chat.popopx.common.localai.PopopxLocalAiRouteKind
import chat.popopx.common.localai.PopopxLocalAiTier
import com.russhwolf.settings.PropertiesSettings
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The Discover entry's two seams: the router honors the persisted tier preference, and the portal
 * opens the engine panel / reports the active tier through `installPanel`. The router half runs
 * against a real loopback Ollama dialect (no mocked HTTP), so "rules only made no engine call" is
 * proven by the fake's request counters, not by reading the source.
 */
class PopopxLocalAiPortalPanelTest {
  private var server: FakeOllama? = null

  @AfterTest
  fun stopServer() {
    server?.stop()
    server = null
  }

  /** A fake Ollama on loopback. `tagsHits` counts the availability probe, `generateHits` the work. */
  private class FakeOllama(var reply: String) {
    @Volatile var lastBody: String? = null
    val tagsHits = AtomicInteger(0)
    val generateHits = AtomicInteger(0)
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
      http.createContext("/api/tags") { exchange ->
        tagsHits.incrementAndGet()
        respond(exchange, """{"models":[{"name":"qwen3:8b"}]}""")
      }
      http.createContext("/api/generate") { exchange ->
        generateHits.incrementAndGet()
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

  private fun routerFor(port: Int, preference: () -> PopopxLocalAiPreference): PopopxInferenceRouter {
    val emptyModels = kotlin.io.path.createTempDirectory("popopx-no-models").toFile()
    emptyModels.deleteOnExit()
    return PopopxInferenceRouter(
      installer = PopopxModelInstaller(emptyModels),
      ollama = PopopxOllamaProbe(port = port),
      mnn = PopopxMnnEngine(),
      preference = preference,
    )
  }

  private fun window() = PopopxDigestWindow(listOf("Alice: lunch at 12?", "Bob: works for me"), droppedMessages = 0)

  private class FakeGlue : PopopxLocalAiGlue {
    override suspend fun summarizeChat(window: PopopxDigestWindow, chinese: Boolean): PopopxLocalAiResult =
      PopopxLocalAiResult("glue summary", PopopxLocalAiRoute(PopopxLocalAiRouteKind.Extractive, "extractive"))

    override suspend fun analyzeHealth(brief: String, metrics: PopopxHealthSnapshot, chinese: Boolean): PopopxLocalAiResult =
      PopopxLocalAiResult(brief, PopopxLocalAiRoute(PopopxLocalAiRouteKind.Extractive, "extractive"))
  }

  @Test
  fun thePortalPanelOpensAndReportsTheProbedTier() {
    var opened = 0
    PopopxLocalAiPortal.install(FakeGlue())
    PopopxLocalAiPortal.installPanel({ opened += 1 }, { PopopxLocalAiTier.Builtin })

    assertTrue(PopopxLocalAiPortal.panelAvailable, "a host that installed both halves exposes the panel")
    assertTrue(PopopxLocalAiPortal.openPanel(), "openPanel must report that the opener ran")
    assertEquals(1, opened, "the opener is exactly what openPanel invokes")
    assertEquals(PopopxLocalAiTier.Builtin, runBlocking { PopopxLocalAiPortal.activeTier() })
  }

  @Test
  fun aFailingTierProbeReportsRulesInsteadOfThrowing() {
    PopopxLocalAiPortal.install(FakeGlue())
    PopopxLocalAiPortal.installPanel({}, { error("probe blew up") })

    assertEquals(
      PopopxLocalAiTier.Rules,
      runBlocking { PopopxLocalAiPortal.activeTier() },
      "a failed probe must fall back to the extraction tier, never crash the card",
    )
  }

  @Test
  fun rulesOnlyNeverTouchesAnEngineAndFallsBackToExtraction() {
    val fake = fakeOllama("must never be generated")

    val result = runBlocking {
      routerFor(fake.port) { PopopxLocalAiPreference.RULES_ONLY }.summarizeChat(window(), chinese = false)
    }

    assertEquals(PopopxLocalAiRouteKind.Extractive, result.route.kind, "rules-only answers with extraction")
    assertEquals(0, fake.tagsHits.get(), "rules-only must not even probe the engine's availability")
    assertEquals(0, fake.generateHits.get(), "rules-only must not send a generation request")
    assertNull(fake.lastBody)
  }

  @Test
  fun builtinFirstWithoutInstalledModelsStillAnswersThroughOllama() {
    val fake = fakeOllama("answer from ollama")

    val result = runBlocking {
      routerFor(fake.port) { PopopxLocalAiPreference.BUILTIN_FIRST }.summarizeChat(window(), chinese = false)
    }

    assertEquals(PopopxLocalAiRouteKind.Ollama, result.route.kind, "with no built-in model installed the fallback tier answers")
    assertEquals("answer from ollama", result.text)
  }

  @Test
  fun autoKeepsTheShippedOllamaFirstOrder() {
    val fake = fakeOllama("auto answer")

    val result = runBlocking {
      routerFor(fake.port) { PopopxLocalAiPreference.AUTO }.summarizeChat(window(), chinese = false)
    }

    assertEquals(PopopxLocalAiRouteKind.Ollama, result.route.kind)
    assertEquals("auto answer", result.text)
    assertTrue(fake.generateHits.get() >= 1)
  }

  @Test
  fun thePreferenceRoundTripsThroughTheStoreAndRejectsGarbage() {
    val store = PopopxLocalAiPreferenceStore(PropertiesSettings(java.util.Properties()) { })
    assertEquals(PopopxLocalAiPreference.AUTO, store.load(), "an empty store means the shipped order")

    store.save(PopopxLocalAiPreference.RULES_ONLY)
    assertEquals(PopopxLocalAiPreference.RULES_ONLY, store.load())

    store.save(PopopxLocalAiPreference.BUILTIN_FIRST)
    assertEquals(PopopxLocalAiPreference.BUILTIN_FIRST, store.load())

    assertEquals(PopopxLocalAiPreference.AUTO, PopopxLocalAiPreference.parse(null))
    assertEquals(PopopxLocalAiPreference.AUTO, PopopxLocalAiPreference.parse("nonsense"))
    assertEquals(PopopxLocalAiPreference.RULES_ONLY, PopopxLocalAiPreference.parse("rules"))
  }

  @Test
  fun theDiscoverCardAndThePanelStayWiredInSource() {
    val discover = codeOnly(source("chat/popopx/common/views/tabs/PopopxDiscoverTabView.kt"))
    assertTrue(discover.contains("item(key = \"tier3.localai\")"), "the Discover list must emit the local-AI card")
    assertTrue(
      discover.contains("if (!PopopxLocalAiPortal.panelAvailable) return"),
      "the card is gated on the panel seam, so it never leads to a panel that cannot open",
    )
    assertTrue(
      discover.contains("clickable { PopopxLocalAiPortal.openPanel() }"),
      "tapping the card opens the engine panel through the portal",
    )
    assertTrue(discover.contains("local_ai_tier_current_format"), "the card shows the active tier")

    val manager = codeOnly(source("chat/popopx/desktop/localai/PopopxLocalAiManager.kt"))
    assertTrue(manager.contains("PopopxLocalAiPortal.installPanel("), "the Mac host installs the panel seam")
    assertTrue(manager.contains("PopopxLocalAiModelsPage(close)"), "the opener shows the engine page")
    assertTrue(manager.contains("PopopxLocalAiTier.Rules"), "the tier probe can report the extraction tier")

    val page = codeOnly(source("chat/popopx/desktop/settings/PopopxLocalAiModelsPage.kt"))
    assertTrue(page.contains("PopopxLocalAiSettings.update(option)"), "the preference selector writes the singleton")
    assertTrue(page.contains("PopopxLocalAiSummaryView(texts)"), "the chat-summary entry opens the shared summary view")
    assertTrue(page.contains("PopopxHealthBriefPanel(c)"), "the health entry opens the health brief panel")

    val settings = codeOnly(source("chat/popopx/desktop/settings/PopopxDesktopSettingsView.kt"))
    assertTrue(settings.contains("local_ai_portal_title"), "the settings row is named like the panel")
  }

  private fun source(moduleRelative: String): String {
    val candidates = listOf(
      File("src/jvmMain/kotlin/$moduleRelative"),
      File("../common/src/commonMain/kotlin/$moduleRelative"),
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
