package chat.popopx.app.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.lightColors
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.views.chat.CheckboxMark
import chat.popopx.common.views.chat.PopopxEditorChip
import chat.popopx.common.views.chat.PopopxMediaAccentButton
import com.popopxchat.popopx.Placed
import com.popopxchat.popopx.record
import com.popopxchat.popopx.renderScene
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The preview/editor chrome always sits on the fixed dark media canvas, so even in light app
// theme its glass panels must resolve dark and the green action must draw dark ink on green.
class PopopxMediaEditorChromeContrastTest {
  private data class Stats(val total: Int, val white: Int, val dark: Int, val green: Int)

  private fun Image.interiorStats(area: Placed, inset: Int = 3): Stats {
    val bitmap = Bitmap.makeFromImage(this)
    var total = 0
    var white = 0
    var dark = 0
    var green = 0
    val left = area.x + inset
    val top = area.y + inset
    val right = area.x + area.width - inset
    val bottom = area.y + area.height - inset
    for (y in top until bottom) {
      for (x in left until right) {
        val color = Color(bitmap.getColor(x, y))
        val lum = color.luminance()
        total++
        if (lum > 0.65f) white++
        if (lum < 0.25f) dark++
        if (color.green > color.red * 1.5f && color.green > color.blue * 1.3f && lum > 0.3f) green++
      }
    }
    return Stats(total, white, dark, green)
  }

  @Test
  fun lightThemeBottomPanelKeepsWhiteChipTextAndDarkInkAccentReadable() {
    val placed = mutableMapOf<String, Placed>()
    val image = renderScene(width = 390, height = 280, frames = 2) {
      MaterialTheme(colors = lightColors()) {
        Box(Modifier.fillMaxSize().background(Color.White)) {
          LiquidGlassSurface(
            modifier = Modifier.fillMaxWidth().padding(12.dp).record(placed, "panel"),
            cornerRadius = 24.dp,
            darkOverride = true,
            contentPadding = PaddingValues(12.dp),
          ) {
            Column(Modifier.fillMaxWidth()) {
              Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                PopopxEditorChip(
                  text = "Doodle",
                  selected = true,
                  onClick = {},
                  modifier = Modifier.weight(1f).record(placed, "chipSelected"),
                )
                PopopxEditorChip(
                  text = "Text",
                  selected = false,
                  onClick = {},
                  modifier = Modifier.weight(1f).record(placed, "chipIdle"),
                )
              }
              Spacer(Modifier.fillMaxWidth().height(8.dp).record(placed, "gap"))
              Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Row(
                  Modifier.weight(1f),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  CheckboxMark(checked = true)
                  Spacer(Modifier.width(6.dp))
                  Text(
                    text = "Full Image",
                    modifier = Modifier.record(placed, "fullLabel"),
                    color = Color.White,
                  )
                }
                PopopxMediaAccentButton(
                  text = "Done",
                  onClick = {},
                  modifier = Modifier.width(100.dp).record(placed, "done"),
                )
              }
            }
          }
        }
      }
    }

    val panel = placed.getValue("panel")
    val gap = placed.getValue("gap")
    assertTrue(panel.width > 300 && panel.height > 100, "bottom panel should fill the scene: $panel")
    val gapPixel = Color(Bitmap.makeFromImage(image).getColor(gap.x + gap.width / 2, gap.y + gap.height / 2))
    assertTrue(gapPixel.luminance() < 0.2f, "panel backdrop behind bottom controls must stay dark, was $gapPixel")

    val selected = image.interiorStats(placed.getValue("chipSelected"))
    val idle = image.interiorStats(placed.getValue("chipIdle"))
    assertTrue(selected.white >= 5, "selected chip needs bright glyph pixels: $selected")
    assertTrue(selected.dark > selected.total / 2, "selected chip body must stay dark: $selected")
    assertTrue(idle.white >= 5, "unselected chip needs bright glyph pixels: $idle")
    assertTrue(idle.dark > idle.total / 2, "unselected chip body must stay dark: $idle")

    val fullLabel = image.interiorStats(placed.getValue("fullLabel"), inset = 0)
    assertTrue(fullLabel.white >= 3, "Full Image label must stay bright on the dark panel: $fullLabel")
    assertTrue(fullLabel.dark > fullLabel.total / 2, "Full Image label sits on a dark panel: $fullLabel")

    val done = image.interiorStats(placed.getValue("done"))
    assertTrue(done.green > done.total * 2 / 5, "Done must keep a solid green fill, not white glass: $done")
    assertTrue(done.dark >= 10, "Done needs dark ink glyph pixels on the green fill: $done")
    assertTrue(done.white < done.total / 5, "Done must not fall back to white-on-white: $done")
  }

  @Test
  fun doneGreenFillIsActuallyPainted() {
    val placed = mutableMapOf<String, Placed>()
    val image = renderScene(width = 200, height = 120, frames = 2) {
      MaterialTheme(colors = lightColors()) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
          PopopxMediaAccentButton(
            text = "Done",
            onClick = {},
            modifier = Modifier.padding(16.dp).width(120.dp).record(placed, "done"),
          )
        }
      }
    }
    val done = placed.getValue("done")
    val bitmap = Bitmap.makeFromImage(image)
    val edge = Color(bitmap.getColor(done.x + 10, done.y + done.height / 2))
    assertEquals(true, edge.green > edge.red * 1.5f && edge.green > edge.blue * 1.3f, "button edge should be green, was $edge")
    assertTrue(edge.luminance() > 0.4f, "green primary must stay visibly bright: $edge")
  }
}
