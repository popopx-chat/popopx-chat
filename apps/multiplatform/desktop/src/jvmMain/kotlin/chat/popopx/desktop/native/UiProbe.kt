package chat.popopx.desktop.native

import androidx.compose.ui.awt.ComposeWindow
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.desktopPlatform
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/**
 * Environment-gated in-process pixel probe. `PPX_UI_PROBE=<png path>` captures the Compose surface
 * straight from the Skia layer after startup and writes the PNG plus a stats sidecar
 * (`<path>.txt`: sample count, share of white pixels, distinct colors, mean luma). The QA host
 * denies ScreenCaptureKit/screencapture via TCC, so this renders exactly the pixels Skia presents
 * without going through the window server. Inert unless the variable is set.
 */
object UiProbe {
  fun maybeAttach(window: ComposeWindow) {
    if (!desktopPlatform.isMac()) return
    val target = System.getenv("PPX_UI_PROBE")?.takeIf { it.isNotBlank() } ?: return
    val delay = System.getenv("PPX_UI_PROBE_DELAY")?.toLongOrNull() ?: 12L
    Log.e(TAG, "UiProbe: armed target=$target delay=${delay}s")
    Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "ppx-ui-probe").apply { isDaemon = true }
    }.schedule({
      runCatching { SwingUtilities.invokeAndWait { capture(window, File(target)) } }
        .onFailure { Log.e(TAG, "UiProbe: ${it.message} ${it.stackTraceToString().take(400)}") }
    }, delay, TimeUnit.SECONDS)
  }

  private fun isSkiaLayer(c: java.awt.Component): Boolean {
    var k: Class<*>? = c.javaClass
    while (k != null) {
      if (k.name == "org.jetbrains.skiko.SkiaLayer") return true
      k = k.superclass
    }
    return false
  }

  private fun capture(window: ComposeWindow, png: File) {
    var layer: java.awt.Component? = null
    fun walk(c: java.awt.Component) {
      if (layer != null) return
      if (isSkiaLayer(c)) {
        layer = c
        return
      }
      (c as? java.awt.Container)?.components?.forEach { walk(it) }
    }
    walk(window.contentPane)
    val skia = layer
    if (skia == null) {
      Log.e(TAG, "UiProbe: no SkiaLayer; contentPane children=${window.contentPane.components.joinToString { it.javaClass.name }}")
      return
    }
    val bitmap = skia.javaClass.getMethod("screenshot").invoke(skia) as? Bitmap
    if (bitmap == null) {
      Log.e(TAG, "UiProbe: screenshot returned null")
      return
    }
    val data = Image.makeFromBitmap(bitmap).encodeToData(EncodedImageFormat.PNG, 100)
    if (data == null) {
      Log.e(TAG, "UiProbe: encode returned null")
      return
    }
    png.parentFile?.mkdirs()
    png.writeBytes(data.bytes)
    val stats = computeStats(png)
    File(png.path + ".txt").writeText(stats)
    Log.e(TAG, "UiProbe: wrote ${png.path} $stats")
  }

  private fun computeStats(png: File): String {
    val img = ImageIO.read(png) ?: return "unreadable"
    val w = img.width
    val h = img.height
    var white = 0
    var total = 0
    var luma = 0L
    val colors = HashSet<Int>()
    var y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val rgb = img.getRGB(x, y) and 0xFFFFFF
        if (colors.size < 5000) colors.add(rgb)
        val r = (rgb shr 16) and 255
        val g = (rgb shr 8) and 255
        val b = rgb and 255
        if (r >= 248 && g >= 248 && b >= 248) white++
        luma += (r * 299 + g * 587 + b * 114) / 1000
        total++
        x += 8
      }
      y += 8
    }
    val whitePct = if (total == 0) 100.0 else white * 100.0 / total
    return "size=${w}x${h} samples=$total whitePct=${"%.1f".format(whitePct)} " +
      "distinctColors=${colors.size} meanLuma=${luma / total.coerceAtLeast(1)}"
  }
}
