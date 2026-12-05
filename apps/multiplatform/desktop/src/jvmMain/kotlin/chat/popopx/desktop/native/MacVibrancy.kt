package chat.popopx.desktop.native

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposeWindow
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.desktopPlatform
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.awt.SystemColor

/** An NSRect crossing into AppKit by value (arg to `initWithFrame:`). */
@Structure.FieldOrder("x", "y", "width", "height")
class NsRectByValue : Structure(), Structure.ByValue {
  @JvmField var x = 0.0
  @JvmField var y = 0.0
  @JvmField var width = 0.0
  @JvmField var height = 0.0
}

fun nsRect(x: Double, y: Double, width: Double, height: Double): NsRectByValue =
  NsRectByValue().apply {
    this.x = x
    this.y = y
    this.width = width
    this.height = height
  }

/**
 * The macOS Liquid Glass backdrop: an NSVisualEffectView behind the Compose surface.
 *
 * Placement is the whole trick, and it is not where AppKit apps usually put it. The AWT window's
 * Compose content lives in a Metal layer hosted by the content view's own backing layer, and AppKit
 * composites every *subview* above that layer regardless of ordering (measured previously: an
 * effect view added with NSWindowOrderingModeBelow covered the entire UI). An effect view added to
 * the content view is therefore a white pane, not a backdrop. The working construction puts the
 * glass in the theme frame — the content view's superview — ordered below the content view, so the
 * two are ordinary view siblings. It only shows if the content view renders with alpha, which is
 * why the window is created with `transparent = true` (ComposeWindow keeps the Skia layer
 * transparent) and the shell paints translucent glass over it.
 *
 * The two platform facts that shaped the bridge remain: `Native.getWindowPointer` returns 0 even
 * for a visible window, so the NSWindow is resolved through `NSApp.windows` (the `AWTWindow_Normal`
 * titled "POPOPX", retried until the peer exists); and AppKit work must run on the Cocoa main
 * thread, which is neither the EDT nor any Swing timer, so a helper class is allocated at runtime
 * whose `run` IMP is a JNA callback delivered via `performSelectorOnMainThread:`.
 *
 * [active] mirrors success: the shell reads it and only drops the opaque wash when the native
 * backdrop is really installed, so every failure path keeps the fully opaque rendering.
 */
object MacVibrancy {
  /** True after the effect view is installed behind a transparent window; drives the shell glass. */
  var active by mutableStateOf(false)
    private set

  private interface Objc : Library {
    fun objc_getClass(name: String): Pointer
    fun sel_registerName(name: String): Pointer
    fun objc_allocateClassPair(superclass: Pointer, name: String, extra: Long): Pointer
    fun objc_registerClassPair(cls: Pointer)
    fun class_addMethod(cls: Pointer, sel: Pointer, imp: Pointer, types: String): Boolean

    fun objc_msgSend(receiver: Pointer, selector: Pointer): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: Pointer): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: Long): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: String): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: Boolean): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, rect: NsRectByValue): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Long, c: Pointer?): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Pointer?, c: Long): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Pointer?, c: Double): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Long, b: Long): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, rect: NsRectByValue, mask: Long, backing: Long, defer: Boolean): Pointer
  }

  /** IMP for the generated `run` method: `void run(void)` in ObjC is `v@:` — receiver + _cmd. */
  private interface RunCallback : Callback {
    fun invoke(self: Pointer, cmd: Pointer)
  }

  private val objc: Objc? = runCatching { Native.load("objc", Objc::class.java) }.getOrNull()

  /** Kept for the process lifetime: JNA invalidates a function pointer whose callback is collected. */
  private var runCallback: RunCallback? = null
  private var runner: Pointer? = null
  private var runnerBuilt = false

  @Volatile private var attemptsLeft = 0
  @Volatile private var attached = false
  @Volatile internal var lastFailure: String? = null
  @Volatile private var awtWindow: ComposeWindow? = null

  fun attach(window: ComposeWindow) {
    if (!desktopPlatform.isMac()) return
    // QA override: skip the native backdrop so the opaque indigo canvas that Windows and Linux
    // always use can be exercised on a Mac (PPX_NO_VIBRANCY=1).
    if (System.getenv("PPX_NO_VIBRANCY") == "1") {
      Log.w(TAG, "MacVibrancy disabled by PPX_NO_VIBRANCY")
      return
    }
    awtWindow = window
    // Compose creates the macOS window with `transparent = true`. Without per-pixel alpha the
    // effect view stays invisible behind an opaque surface, so fall back to the old opaque wash.
    if (!runCatching { window.isTransparent }.getOrDefault(false)) {
      runCatching { window.background = SystemColor.window }
        .onFailure { Log.e(TAG, "MacVibrancy: ${it.message}") }
      Log.e(TAG, "MacVibrancy: window is not transparent; keeping the opaque wash")
      return
    }
    val lib = objc ?: return
    val r = ensureRunner(lib) ?: return
    attached = false
    attemptsLeft = 600
    // Foundation API, safe from any thread; the callback itself lands on the AppKit main thread.
    lib.objc_msgSend(
      r,
      sel(lib, "performSelectorOnMainThread:withObject:waitUntilDone:"),
      sel(lib, "run"),
      null,
      0L,
    )
  }

  private fun ensureRunner(lib: Objc): Pointer? {
    if (runnerBuilt) return runner
    runnerBuilt = true
    runner = runCatching {
      val cls = lib.objc_allocateClassPair(lib.objc_getClass("NSObject"), "PopopxMainRunner", 0)
        ?: return@runCatching null
      val imp = object : RunCallback {
        override fun invoke(self: Pointer, cmd: Pointer) = onMainThread()
      }
      if (!lib.class_addMethod(cls, sel(lib, "run"), CallbackReference.getFunctionPointer(imp), "v@:")) {
        return@runCatching null
      }
      lib.objc_registerClassPair(cls)
      runCallback = imp
      val instance = lib.objc_msgSend(
        lib.objc_msgSend(lib.objc_getClass("PopopxMainRunner"), sel(lib, "alloc")),
        sel(lib, "init"),
      )
      instance
    }.getOrElse {
      Log.e(TAG, "MacVibrancy: ${it.message}")
      null
    }
    return runner
  }

  /** Runs on the AppKit main thread. */
  private fun onMainThread() {
    val lib = objc ?: return
    if (attached) return
    val nsWindow = runCatching { applyBackdrop(lib) }
      .onFailure { Log.e(TAG, "MacVibrancy: ${it.message}") }
      .getOrNull()
    if (nsWindow != null) {
      // QA-only checkerboard backdrop needs on-screen AWT geometry; retry until it exists.
      if (!maybeAddTestBackdrop(lib, nsWindow)) {
        attemptsLeft--
        if (attemptsLeft > 0) {
          val r = runner
          if (r != null) {
            lib.objc_msgSend(r, sel(lib, "performSelector:withObject:afterDelay:"), sel(lib, "run"), null, 0.2)
          }
        }
        return
      }
      attached = true
      active = true
      lastFailure = null
      Log.d(TAG, "MacVibrancy: liquid glass applied (material=underWindowBackground, blending=behindWindow)")
      return
    }
    attemptsLeft--
    if (attemptsLeft <= 0) {
      Log.e(TAG, "MacVibrancy: no AWT window became available; opaque wash stays in place")
      return
    }
    val r = runner ?: return
    // We are already on the main thread, so this timer belongs to the main run loop.
    lib.objc_msgSend(
      r,
      sel(lib, "performSelector:withObject:afterDelay:"),
      sel(lib, "run"),
      null,
      0.2,
    )
  }

  private fun applyBackdrop(lib: Objc): Pointer? {
    val nsWindow = findAwtWindow(lib) ?: run { lastFailure = "no AWT window"; return null }
    val contentView = lib.objc_msgSend(nsWindow, sel(lib, "contentView"))
      ?: run { lastFailure = "no contentView"; return null }
    // The effect view samples the desktop behind the window as a plain view sibling of the
    // content view in the theme frame (verified in isolation with AppKit). Inside the content
    // view subtree it would composite above the AWT Metal layer and cover the UI.
    val themeFrame = lib.objc_msgSend(contentView, sel(lib, "superview"))
      ?: run { lastFailure = "contentView has no superview"; return null }
    removeVibrancyOverlays(lib, themeFrame)
    removeVibrancyOverlays(lib, contentView)

    // The window itself must stop painting an opaque background; Compose draws with alpha.
    lib.objc_msgSend(nsWindow, sel(lib, "setOpaque:"), false)
    val clear = lib.objc_msgSend(lib.objc_getClass("NSColor"), sel(lib, "clearColor"))
    clear?.let { lib.objc_msgSend(nsWindow, sel(lib, "setBackgroundColor:"), it) }

    // The java launcher forces the process onto the Aqua (light) appearance, which makes the
    // material render its light variant — a near-white pane — under the dark shell. Read the
    // system's own style preference and pin the window to match the shell's appearance.
    val nsApp = lib.objc_msgSend(lib.objc_getClass("NSApplication"), sel(lib, "sharedApplication"))
    val appName = nsApp?.let { appearanceName(lib, lib.objc_msgSend(it, sel(lib, "effectiveAppearance"))) }
    val prefersDark = systemPrefersDark(lib)
    Log.e(TAG, "MacVibrancy: appearance app=$appName systemDark=$prefersDark " +
      "contentSubviews=${describeSubviews(lib, contentView)}")
    val want = if (prefersDark) "NSAppearanceNameDarkAqua" else "NSAppearanceNameAqua"
    val nsName = lib.objc_msgSend(lib.objc_getClass("NSString"), sel(lib, "stringWithUTF8String:"), want)
    val appearance = nsName?.let {
      lib.objc_msgSend(lib.objc_getClass("NSAppearance"), sel(lib, "appearanceNamed:"), it)
    }
    appearance?.let { lib.objc_msgSend(nsWindow, sel(lib, "setAppearance:"), it) }

    val viewClass = lib.objc_getClass("NSVisualEffectView")
      ?: run { lastFailure = "no NSVisualEffectView class"; return null }
    // A generous fixed frame (theme-frame origin is 0,0) plus both-sizable autoresizing keeps
    // the glass covering the window. Reading the theme frame's `bounds` through JNA is
    // unreliable, and at attach time the window may not have its final size yet — a 0x0 effect
    // view renders nothing.
    val view = lib.objc_msgSend(
      lib.objc_msgSend(viewClass, sel(lib, "alloc")),
      sel(lib, "initWithFrame:"),
      nsRect(0.0, 0.0, 20_000.0, 20_000.0),
    ) ?: run { lastFailure = "initWithFrame returned null"; return null }

    // NSVisualEffectMaterialUnderWindowBackground = 21, NSVisualEffectBlendingModeBehindWindow = 0,
    // NSVisualEffectStateActive = 1, NSViewWidthSizable | NSViewHeightSizable = 18.
    lib.objc_msgSend(view, sel(lib, "setMaterial:"), 21L)
    lib.objc_msgSend(view, sel(lib, "setBlendingMode:"), 0L)
    lib.objc_msgSend(view, sel(lib, "setState:"), 1L)
    lib.objc_msgSend(view, sel(lib, "setAutoresizingMask:"), 18L)
    // NSWindowBelow = -1: the glass is an ordinary view sibling of the content view.
    lib.objc_msgSend(themeFrame, sel(lib, "addSubview:positioned:relativeTo:"), view, -1L, contentView)
    return nsWindow
  }

  /** The user's system-wide appearance preference, independent of the Aqua-pinned NSApp. */
  private fun systemPrefersDark(lib: Objc): Boolean = runCatching {
    val defaults = lib.objc_msgSend(lib.objc_getClass("NSUserDefaults"), sel(lib, "standardUserDefaults"))
    val key = lib.objc_msgSend(lib.objc_getClass("NSString"), sel(lib, "stringWithUTF8String:"), "AppleInterfaceStyle")
    val value = defaults?.let { lib.objc_msgSend(it, sel(lib, "stringForKey:"), key) }
    val text = value?.let { lib.objc_msgSend(it, sel(lib, "UTF8String"))?.getString(0) }
    text == "Dark"
  }.getOrDefault(false)

  /**
   * QA-only: PPX_GLASS_TEST_BACKDROP=<png> opens a second own-process window directly behind the
   * main one, filled with that image. The pixel probe's screen composite shows the main window's
   * chrome over this high-contrast pattern; a crisp pattern means plain transparency, a smeared
   * one proves the NSVisualEffectView material is live.
   *
   * Returns false while the AWT window has no on-screen geometry yet (caller retries).
   */
  private fun maybeAddTestBackdrop(lib: Objc, mainWindow: Pointer): Boolean {
    val path = System.getenv("PPX_GLASS_TEST_BACKDROP")?.takeIf { it.isNotBlank() } ?: return true
    val w = awtWindow?.takeIf { it.isShowing } ?: return false
    var step = "start"
    runCatching {
      step = "nsstring"
      val nsPath = lib.objc_msgSend(lib.objc_getClass("NSString"), sel(lib, "stringWithUTF8String:"), path)
        ?: run { Log.e(TAG, "MacVibrancy: backdrop abort@nsstring"); return@runCatching }
      step = "nsimage"
      val image = lib.objc_msgSend(
        lib.objc_msgSend(lib.objc_getClass("NSImage"), sel(lib, "alloc")),
        sel(lib, "initWithContentsOfFile:"),
        nsPath,
      ) ?: run { Log.e(TAG, "MacVibrancy: backdrop abort@nsimage"); return@runCatching }
      step = "frame"
      // AWT owns the authoritative on-screen geometry; ObjC struct returns through JNA are not
      // trusted for this. Cocoa global coordinates are bottom-left origin.
      val screenH = java.awt.Toolkit.getDefaultToolkit().screenSize.height.toDouble()
      val fx = w.locationOnScreen.x.toDouble()
      val fy = screenH - w.locationOnScreen.y - w.height
      val fw = w.width.toDouble()
      val fh = w.height.toDouble()
      val rect = nsRect(fx, fy, fw, fh)
      step = "imageview"
      val imageView = lib.objc_msgSend(
        lib.objc_msgSend(lib.objc_getClass("NSImageView"), sel(lib, "alloc")),
        sel(lib, "initWithFrame:"),
        nsRect(0.0, 0.0, fw, fh),
      ) ?: run { Log.e(TAG, "MacVibrancy: backdrop abort@imageview"); return@runCatching }
      lib.objc_msgSend(imageView, sel(lib, "setImage:"), image)
      // NSImageScaleAxesIndependently = 1.
      lib.objc_msgSend(imageView, sel(lib, "setImageScaling:"), 1L)
      step = "window"
      // styleMask 0 (borderless), NSBackingStoreBuffered = 2, defer = false.
      val backdrop = lib.objc_msgSend(
        lib.objc_msgSend(lib.objc_getClass("NSWindow"), sel(lib, "alloc")),
        sel(lib, "initWithContentRect:styleMask:backing:defer:"),
        rect, 0L, 2L, false,
      ) ?: run { Log.e(TAG, "MacVibrancy: backdrop abort@window"); return@runCatching }
      step = "content"
      lib.objc_msgSend(backdrop, sel(lib, "setContentView:"), imageView)
      step = "order"
      val mainNumber = lib.objc_msgSend(mainWindow, sel(lib, "windowNumber"))
      // NSWindowBelow = -1, relative to the main window's number.
      lib.objc_msgSend(
        backdrop,
        sel(lib, "orderWindow:relativeTo:"),
        -1L,
        Pointer.nativeValue(mainNumber),
      )
      step = "done"
      val visible = lib.objc_msgSend(backdrop, sel(lib, "isVisible"))
      Log.e(TAG, "MacVibrancy: backdrop ordered ${describe(lib, backdrop)?.take(48)} " +
        "visible=${visible != null && Pointer.nativeValue(visible) != 0L} rect=${fx},${fy} ${fw}x${fh}")
    }.onFailure {
      Log.e(TAG, "MacVibrancy: backdrop test[$step]: ${it.javaClass.simpleName} ${it.message}")
      if (step == "frame" && it is java.awt.IllegalComponentStateException) return false
    }
    return true
  }

  /** Defensive: an effect view inside the theme frame is the white-pane construction. */
  private fun removeVibrancyOverlays(lib: Objc, parent: Pointer) {
    val subviews = lib.objc_msgSend(parent, sel(lib, "subviews")) ?: return
    val countPointer = lib.objc_msgSend(subviews, sel(lib, "count")) ?: return
    val count = Pointer.nativeValue(countPointer)
    for (i in (0 until count).reversed()) {
      val view = lib.objc_msgSend(subviews, sel(lib, "objectAtIndex:"), i) ?: continue
      if (describe(lib, view)?.contains("NSVisualEffectView") == true) {
        lib.objc_msgSend(view, sel(lib, "removeFromSuperview"))
      }
    }
  }

  /** Diagnostic snapshot for the pixel probe: why the backdrop did or did not install. */
  fun audit(): String {
    val lib = objc ?: return "active=$active attempts=$attemptsLeft last=no objc lib"
    val nsWindow = findAwtWindow(lib)
    val contentView = nsWindow?.let { lib.objc_msgSend(it, sel(lib, "contentView")) }
    val themeFrame = contentView?.let { lib.objc_msgSend(it, sel(lib, "superview")) }
    var subviews = "?"
    if (themeFrame != null) {
      val arr = lib.objc_msgSend(themeFrame, sel(lib, "subviews"))
      val count = arr?.let { Pointer.nativeValue(lib.objc_msgSend(it, sel(lib, "count"))) } ?: -1
      subviews = buildString {
        append(count)
        for (i in 0 until count.coerceAtMost(6L)) {
          val v = arr?.let { lib.objc_msgSend(it, sel(lib, "objectAtIndex:"), i) } ?: continue
          append(";").append(describe(lib, v)?.take(60))
        }
      }
    }
    val contentSubviews = contentView?.let { describeSubviews(lib, it) } ?: "?"
    var windowCount = -1L
    runCatching {
      val app = lib.objc_msgSend(lib.objc_getClass("NSApplication"), sel(lib, "sharedApplication"))
      val wins = app?.let { lib.objc_msgSend(it, sel(lib, "windows")) }
      windowCount = wins?.let { Pointer.nativeValue(lib.objc_msgSend(it, sel(lib, "count"))) } ?: -2L
    }
    return "active=$active attempts=$attemptsLeft last=${lastFailure ?: "none"} " +
      "window=${describe(lib, nsWindow ?: Pointer.NULL)?.take(60)} " +
      "content=${describe(lib, contentView ?: Pointer.NULL)?.take(60)} " +
      "theme=${describe(lib, themeFrame ?: Pointer.NULL)?.take(60)} subviews=$subviews " +
      "contentsubs=$contentSubviews nsappWindows=$windowCount"
  }

  /** The POPOPX main window's CGWindowID (0 when unavailable); used by the window pixel probe. */
  fun windowNumber(): Long {
    val lib = objc ?: return 0
    val nsWindow = findAwtWindow(lib) ?: return 0
    val number = runCatching { lib.objc_msgSend(nsWindow, sel(lib, "windowNumber")) }.getOrNull() ?: return 0
    return Pointer.nativeValue(number)
  }

  /** The POPOPX main window: an AWTWindow_Normal titled "POPOPX", else any AWT window. */
  private fun findAwtWindow(lib: Objc): Pointer? {
    val nsApp = lib.objc_msgSend(lib.objc_getClass("NSApplication"), sel(lib, "sharedApplication"))
      ?: return null
    val windows = lib.objc_msgSend(nsApp, sel(lib, "windows")) ?: return null
    val countPointer = lib.objc_msgSend(windows, sel(lib, "count")) ?: return null
    val count = Pointer.nativeValue(countPointer)
    var fallback: Pointer? = null
    for (i in 0 until count) {
      val w = lib.objc_msgSend(windows, sel(lib, "objectAtIndex:"), i) ?: continue
      if (!(describe(lib, w)?.contains("AWTWindow") ?: false)) continue
      if (fallback == null) fallback = w
      val title = lib.objc_msgSend(w, sel(lib, "title")) ?: continue
      val text = lib.objc_msgSend(title, sel(lib, "UTF8String"))?.getString(0)
      if (text == "POPOPX") return w
    }
    return fallback
  }

  private fun sel(lib: Objc, name: String): Pointer = lib.sel_registerName(name)

  /** `[NSAppearance name]` as a Kotlin string, e.g. `NSAppearanceNameDarkAqua`. */
  private fun appearanceName(lib: Objc, appearance: Pointer?): String? = runCatching {
    val nameObj = lib.objc_msgSend(appearance ?: return@runCatching null, sel(lib, "name"))
    lib.objc_msgSend(nameObj, sel(lib, "UTF8String"))?.getString(0)
  }.getOrNull()

  private fun describeSubviews(lib: Objc, parent: Pointer): String = runCatching {
    val arr = lib.objc_msgSend(parent, sel(lib, "subviews")) ?: return@runCatching "?"
    val count = Pointer.nativeValue(lib.objc_msgSend(arr, sel(lib, "count")))
    (0 until count).joinToString(";") { i ->
      val v = lib.objc_msgSend(arr, sel(lib, "objectAtIndex:"), i) ?: return@joinToString "?"
      describe(lib, v)?.substringBefore(":") ?: "?"
    }
  }.getOrDefault("?")

  private fun describe(lib: Objc, obj: Pointer): String? = runCatching {
    val description = lib.objc_msgSend(obj, sel(lib, "description")) ?: return@runCatching null
    lib.objc_msgSend(description, sel(lib, "UTF8String"))?.getString(0)
  }.getOrNull()
}
