package chat.popopx.app.commerce

import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import chat.popopx.common.commerce.PopopxBotSku
import chat.popopx.common.views.commerce.PopopxBotCreditPacks
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private object CreditsPricingInstantMotion : MotionDurationScale {
  override val scaleFactor = 0f
}

// ImageComposeScene keeps its CanvasLayersComposeSceneImpl private; reflection reaches the real
// semantics owner on this Compose 1.8.2 test surface without adding an androidTest dependency.
private fun ImageComposeScene.semanticsNodes(): List<SemanticsNode> {
  val scene = ImageComposeScene::class.java.getDeclaredField("scene").apply { isAccessible = true }.get(this)
  val owner = scene.javaClass.getDeclaredField("mainOwner").apply { isAccessible = true }.get(scene)
  val semanticsOwner = owner.javaClass.getMethod("getSemanticsOwner").invoke(owner) as SemanticsOwner
  return semanticsOwner.getAllSemanticsNodes(false)
}

private fun SemanticsNode.texts(): List<String> =
  config.getOrElseNullable(SemanticsProperties.Text) { emptyList() }.orEmpty().map { it.text }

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

class PopopxCreditsPricingUiTest {
  @Test
  fun creditPackCardsRenderOfficialUsdPricesWithNoQuoteOnlyPlaceholder() {
    val placed = mutableListOf<PopopxBotSku>()
    val texts = mutableListOf<String>()
    val actionCount = ImageComposeScene(
      width = 420,
      height = 1_400,
      density = Density(1f),
      coroutineContext = Dispatchers.Unconfined + CreditsPricingInstantMotion,
    ) {
      MaterialTheme {
        PopopxBotCreditPacks(botBusy = mutableStateOf(null), place = { placed += it })
      }
    }.use { scene ->
      scene.render(0L)
      val nodes = scene.semanticsNodes()
      texts += nodes.flatMap { it.texts() }
      val actions = nodes.mapNotNull { it.config.getOrElseNullable(SemanticsActions.OnClick) { null } }
      actions.forEach { action -> assertTrue(action.action?.invoke() == true) }
      actions.size
    }

    assertEquals(3, actionCount, "each credit pack keeps its own Open the payment bot action")
    for (price in listOf("$1.99", "$8.99", "$29.99")) {
      assertTrue(price in texts, "the rendered credit cards must print the official USD price $price")
    }
    assertFalse(texts.any { it.contains("quote", ignoreCase = true) }, "quote-only placeholder leaked: $texts")
    assertFalse(texts.any { it.contains("报价") || it.contains("机器人在聊") }, "quote-only placeholder leaked: $texts")
    assertEquals(PopopxBotSku.creditPacks.toSet(), placed.toSet(), "each tap must carry its own tier into the order callback")
    assertEquals(3, placed.size)
  }

  @Test
  fun theCreditPackCtaStaysWiredToTheStructuredBotOrder() {
    val source = repoFile("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxMembershipViews.kt").readText()
    assertTrue("PopopxBotCreditPacks(botBusy = botBusy, place = { launchPopopxBotOrder(botBusy, it) })" in source)
    assertTrue("onBuy = { place(botSku) }" in source)
    assertTrue("val result = PopopxBotPay.placeOrder(botSku, 1)" in source)
  }
}
