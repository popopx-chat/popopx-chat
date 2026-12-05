package chat.popopx.desktop.native

import androidx.compose.ui.awt.ComposeWindow
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.desktopPlatform
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/**
 * Environment-gated in-process pixel probes. Both are inert unless their variable is set.
 *
 * `PPX_UI_PROBE=<png>` captures the Compose surface straight from the Skia layer after startup and
 * writes the PNG plus a stats sidecar (`<path>.txt`: sample count, share of white pixels, distinct
 * colors, mean luma). The QA host denies ScreenCaptureKit/screencapture via TCC, so this renders
 * exactly the pixels Skia presents without going through the window server.
 *
 * `PPX_WINDOW_PROBE=<png>` captures the composed onscreen window (backdrop included) through
 * `CGWindowListCreateImage` of the app's own window — allowed without Screen Recording consent
 * because the window belongs to the calling process. It captures twice: at the base delay and ten
 * seconds later (`<name>-2.png`), so a test can move the window between shots; identical Skia
 * pixels but drifting window pixels across the two shots prove the glass really samples the
 * desktop behind the window rather than painting a flat fill.
 */
object UiProbe {
  fun maybeAttach(window: ComposeWindow) {
    if (!desktopPlatform.isMac()) return
    val uiTarget = System.getenv("PPX_UI_PROBE")?.takeIf { it.isNotBlank() }
    val windowTarget = System.getenv("PPX_WINDOW_PROBE")?.takeIf { it.isNotBlank() }
    val screenTarget = System.getenv("PPX_SCREEN_PROBE")?.takeIf { it.isNotBlank() }
    if (uiTarget == null && windowTarget == null && screenTarget == null) return
    val delay = System.getenv("PPX_UI_PROBE_DELAY")?.toLongOrNull() ?: 12L
    Log.e(TAG, "UiProbe: armed ui=$uiTarget window=$windowTarget delay=${delay}s")
    val executor = Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "ppx-ui-probe").apply { isDaemon = true }
    }
    if (uiTarget != null) {
      executor.schedule({
        runCatching { SwingUtilities.invokeAndWait { captureSkia(window, File(uiTarget)) } }
          .onFailure { Log.e(TAG, "UiProbe: ${it.message} ${it.stackTraceToString().take(400)}") }
      }, delay, TimeUnit.SECONDS)
    }
    if (windowTarget != null) {
      val first = File(windowTarget)
      executor.schedule({
        runCatching { SwingUtilities.invokeAndWait { captureWindow(first) } }
          .onFailure { Log.e(TAG, "UiProbe: window: ${it.message} ${it.stackTraceToString().take(400)}") }
      }, delay + 2, TimeUnit.SECONDS)
      val second = File(first.parentFile, first.nameWithoutExtension + "-2.png")
      executor.schedule({
        runCatching { SwingUtilities.invokeAndWait { captureWindow(second) } }
          .onFailure { Log.e(TAG, "UiProbe: window-2: ${it.message} ${it.stackTraceToString().take(400)}") }
      }, delay + 14, TimeUnit.SECONDS)
    }
    if (screenTarget != null) {
      executor.schedule({
        runCatching { SwingUtilities.invokeAndWait { captureScreen(File(screenTarget)) } }
          .onFailure { Log.e(TAG, "UiProbe: screen: ${it.message} ${it.stackTraceToString().take(400)}") }
      }, delay + 2, TimeUnit.SECONDS)
    }
  }

  private fun isSkiaLayer(c: java.awt.Component): Boolean {
    var k: Class<*>? = c.javaClass
    while (k != null) {
      if (k.name == "org.jetbrains.skiko.SkiaLayer") return true
      k = k.superclass
    }
    return false
  }

  private fun captureSkia(window: ComposeWindow, png: File) {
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

  private interface CoreGraphics : Library {
    fun CGWindowListCreateImage(screenBounds: NsRectByValue, options: Int, windowId: Int, imageOption: Int): Pointer?
    fun CFURLCreateFromFileSystemRepresentation(alloc: Pointer?, bytes: ByteArray, length: Long, isDirectory: Byte): Pointer?
    fun CFStringCreateWithCString(alloc: Pointer?, cStr: String, encoding: Int): Pointer?
    fun CFRelease(ref: Pointer?)
  }

  private interface CoreImageIO : Library {
    fun CGImageDestinationCreateWithURL(url: Pointer, type: Pointer, count: Long, options: Pointer?): Pointer?
    fun CGImageDestinationAddImage(dst: Pointer, image: Pointer, properties: Pointer?)
    fun CGImageDestinationFinalize(dst: Pointer): Byte
  }

  private val cg: CoreGraphics? = runCatching {
    Native.load("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics", CoreGraphics::class.java)
  }.getOrNull()

  private val cgIO: CoreImageIO? = runCatching {
    Native.load("/System/Library/Frameworks/ImageIO.framework/ImageIO", CoreImageIO::class.java)
  }.getOrNull()

  private fun captureWindow(png: File) {
    val lib = cg ?: return
    val dest = cgIO ?: return
    val windowId = MacVibrancy.windowNumber()
    Log.e(TAG, "UiProbe window: vibrancy ${MacVibrancy.audit()}")
    if (windowId == 0L) {
      Log.e(TAG, "UiProbe window: no AWT window number")
      return
    }
    // CGRectNull ({inf, inf, 0, 0}) with IncludingWindow means "the whole window".
    val nullRect = nsRect(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, 0.0, 0.0)
    val image = lib.CGWindowListCreateImage(nullRect, 8, windowId.toInt(), 1)
    if (image == null) {
      Log.e(TAG, "UiProbe window: CGWindowListCreateImage returned null (TCC?)")
      return
    }
    png.parentFile?.mkdirs()
    val path = png.absolutePath.toByteArray(Charsets.UTF_8)
    val url = lib.CFURLCreateFromFileSystemRepresentation(null, path, path.size.toLong(), 0)
    val pngType = lib.CFStringCreateWithCString(null, "public.png", 0x08000100)
    if (url == null || pngType == null) {
      Log.e(TAG, "UiProbe window: CFURL/CFString failed")
      return
    }
    val destination = dest.CGImageDestinationCreateWithURL(url, pngType, 1L, null)
    val ok = if (destination == null) {
      false
    } else {
      dest.CGImageDestinationAddImage(destination, image, null)
      dest.CGImageDestinationFinalize(destination) != 0.toByte()
    }
    lib.CFRelease(url)
    lib.CFRelease(pngType)
    if (!ok) {
      Log.e(TAG, "UiProbe window: PNG write failed")
      return
    }
    val stats = computeStats(png)
    File(png.path + ".txt").writeText(stats)
    Log.e(TAG, "UiProbe window: wrote ${png.path} id=$windowId $stats")
  }

  /**
   * Full-screen composite: the calling process's own windows stay visible (TCC exemption) while
   * other apps' windows are hidden, so this renders exactly how the window looks on screen over
   * the live desktop — the decisive check for the native glass backdrop.
   */
  private fun captureScreen(png: File) {
    val lib = cg ?: return
    val dest = cgIO ?: return
    Log.e(TAG, "UiProbe screen: vibrancy ${MacVibrancy.audit()}")
    val nullRect = nsRect(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, 0.0, 0.0)
    // OnScreenOnly = 1; kCGNullWindowID = 0; BoundsIgnoreFraming = 1.
    val image = lib.CGWindowListCreateImage(nullRect, 1, 0, 1)
    if (image == null) {
      Log.e(TAG, "UiProbe screen: CGWindowListCreateImage returned null")
      return
    }
    png.parentFile?.mkdirs()
    val path = png.absolutePath.toByteArray(Charsets.UTF_8)
    val url = lib.CFURLCreateFromFileSystemRepresentation(null, path, path.size.toLong(), 0)
    val pngType = lib.CFStringCreateWithCString(null, "public.png", 0x08000100)
    if (url == null || pngType == null) {
      Log.e(TAG, "UiProbe screen: CFURL/CFString failed")
      return
    }
    val destination = dest.CGImageDestinationCreateWithURL(url, pngType, 1L, null)
    val ok = if (destination == null) {
      false
    } else {
      dest.CGImageDestinationAddImage(destination, image, null)
      dest.CGImageDestinationFinalize(destination) != 0.toByte()
    }
    lib.CFRelease(url)
    lib.CFRelease(pngType)
    if (!ok) {
      Log.e(TAG, "UiProbe screen: PNG write failed")
      return
    }
    val stats = computeStats(png)
    File(png.path + ".txt").writeText(stats)
    Log.e(TAG, "UiProbe screen: wrote ${png.path} $stats")
  }

  private fun computeStats(png: File): String {
    val img = ImageIO.read(png) ?: return "unreadable"
    val w = img.width
    val h = img.height
    var white = 0
    var transparent = 0
    var total = 0
    var luma = 0L
    var alphaSum = 0L
    val colors = HashSet<Int>()
    var y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val argb = img.getRGB(x, y)
        val alpha = (argb ushr 24) and 255
        if (alpha < 8) transparent++
        val rgb = argb and 0xFFFFFF
        if (colors.size < 5000) colors.add(rgb)
        val r = (rgb shr 16) and 255
        val g = (rgb shr 8) and 255
        val b = rgb and 255
        if (r >= 248 && g >= 248 && b >= 248) white++
        luma += (r * 299 + g * 587 + b * 114) / 1000
        alphaSum += alpha
        total++
        x += 8
      }
      y += 8
    }
    val whitePct = if (total == 0) 100.0 else white * 100.0 / total
    val transparentPct = if (total == 0) 0.0 else transparent * 100.0 / total
    return "size=${w}x${h} samples=$total whitePct=${"%.1f".format(whitePct)} " +
      "transparentPct=${"%.1f".format(transparentPct)} distinctColors=${colors.size} " +
      "meanLuma=${luma / total.coerceAtLeast(1)} meanAlpha=${alphaSum / total.coerceAtLeast(1)}"
  }
}
