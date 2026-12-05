package chat.popopx.desktop.native

import androidx.compose.ui.awt.ComposeWindow
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.desktopPlatform
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.awt.SystemColor

/**
 * Native window backdrop for the macOS shell: an opaque, appearance-adaptive surface behind Compose.
 *
 * It used to add an NSVisualEffectView under the (transparent) Compose surface. That construction is
 * a white pane in practice: on macOS 27 the AWT view draws Compose through its own Metal sublayer,
 * and AppKit composites *every* native subview above that layer content regardless of ordering, so a
 * full-window effect view hides the entire UI (measured with lldb on the packaged app: the effect
 * view was the content view's only subview at {{0,0},{1366,768}} with the Material layer beneath it).
 * The window therefore runs opaque and the shell paints its own wash; this helper only
 *
 *  - removes any NSVisualEffectView a previous construction may have left on the content view,
 *  - pins the NSWindow to an opaque, system-appearance-matched background so the single pre-paint
 *    frame is the neutral window color rather than white,
 *  - keeps the AWT background on `SystemColor.window`, which tracks the effective appearance.
 *
 * Two platform facts shape the bridge, both measured on macOS 27 / JDK 21:
 *
 * - `Native.getWindowPointer` returns 0 even for a visible window (reproduced with a plain JFrame),
 *   so the NSWindow is resolved through `NSApp.windows` — it is the `AWTWindow_Normal` titled
 *   "POPOPX". The peer only exists after the first composition, hence the bounded retry.
 * - AppKit's Auto Layout asserts (`NSInternalInconsistencyException`) unless it runs on the Cocoa
 *   main thread, and that thread is neither the EDT nor any Swing timer; libdispatch's symbols are
 *   not resolvable on this OS at all. So a helper class is allocated at runtime whose `run` IMP is
 *   a JNA callback, and AppKit work is delivered with `performSelectorOnMainThread:` from there.
 *   The same selector re-fires through `performSelector:withObject:afterDelay:` while retrying.
 *
 * All calls are best-effort: a failure leaves the plain opaque window, which still renders.
 */
object MacVibrancy {
  private interface Objc : Library {
    fun objc_getClass(name: String): Pointer
    fun sel_registerName(name: String): Pointer
    fun objc_allocateClassPair(superclass: Pointer, name: String, extra: Long): Pointer
    fun objc_registerClassPair(cls: Pointer)
    fun class_addMethod(cls: Pointer, sel: Pointer, imp: Pointer, types: String): Boolean

    fun objc_msgSend(receiver: Pointer, selector: Pointer): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: Pointer): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: Long): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: Boolean): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, r: Double, g: Double, b: Double, a: Double): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Pointer?, c: Long): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Pointer?, c: Double): Pointer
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

  fun attach(window: ComposeWindow) {
    if (!desktopPlatform.isMac()) return
    runCatching {
      // The one thing Compose cannot guarantee here: never leave a translucent AWT surface behind,
      // because translucency is what lets AppKit's backdrop construction hide the Metal content.
      if (window.isTransparent) {
        window.isTransparent = false
      }
      window.background = SystemColor.window
    }.onFailure { Log.e(TAG, "MacVibrancy: ${it.message}") }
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
    val success = runCatching { applyBackdrop(lib) }
      .onFailure { Log.e(TAG, "MacVibrancy: ${it.message}") }
      .getOrDefault(false)
    if (success) {
      attached = true
      Log.d(TAG, "MacVibrancy: opaque backdrop applied")
      return
    }
    attemptsLeft--
    if (attemptsLeft <= 0) {
      Log.e(TAG, "MacVibrancy: no AWT window became available; backdrop left as-is")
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

  private fun applyBackdrop(lib: Objc): Boolean {
    val nsWindow = findAwtWindow(lib) ?: return false
    val contentView = lib.objc_msgSend(nsWindow, sel(lib, "contentView")) ?: return false
    removeVibrancyOverlays(lib, contentView)
    lib.objc_msgSend(nsWindow, sel(lib, "setOpaque:"), true)
    val color = if (systemIsDark(lib)) srgb(lib, 11.0, 11.0, 18.0) else srgb(lib, 244.0, 244.0, 250.0)
    color?.let { lib.objc_msgSend(nsWindow, sel(lib, "setBackgroundColor:"), it) }
    return true
  }

  /** Defensive: a translucent effect view above the Metal layer is the white-pane construction. */
  private fun removeVibrancyOverlays(lib: Objc, contentView: Pointer) {
    val subviews = lib.objc_msgSend(contentView, sel(lib, "subviews")) ?: return
    val countPointer = lib.objc_msgSend(subviews, sel(lib, "count")) ?: return
    val count = Pointer.nativeValue(countPointer)
    for (i in (0 until count).reversed()) {
      val view = lib.objc_msgSend(subviews, sel(lib, "objectAtIndex:"), i) ?: continue
      if (describe(lib, view)?.contains("NSVisualEffectView") == true) {
        lib.objc_msgSend(view, sel(lib, "removeFromSuperview"))
      }
    }
  }

  private fun systemIsDark(lib: Objc): Boolean = runCatching {
    val nsApp = lib.objc_msgSend(lib.objc_getClass("NSApplication"), sel(lib, "sharedApplication"))
      ?: return@runCatching false
    val appearance = lib.objc_msgSend(nsApp, sel(lib, "effectiveAppearance"))
      ?: return@runCatching false
    val name = lib.objc_msgSend(appearance, sel(lib, "name"))
      ?: return@runCatching false
    val text = lib.objc_msgSend(name, sel(lib, "UTF8String"))?.getString(0)
      ?: return@runCatching false
    text.contains("Dark")
  }.getOrDefault(true)

  private fun srgb(lib: Objc, r: Double, g: Double, b: Double): Pointer? =
    lib.objc_msgSend(lib.objc_getClass("NSColor"), sel(lib, "colorWithSRGBRed:green:blue:alpha:"), r, g, b, 1.0)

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

  private fun describe(lib: Objc, obj: Pointer): String? = runCatching {
    val description = lib.objc_msgSend(obj, sel(lib, "description")) ?: return@runCatching null
    lib.objc_msgSend(description, sel(lib, "UTF8String"))?.getString(0)
  }.getOrNull()
}
