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

/**
 * Native window bottom layer: an NSVisualEffectView pinned to the content view behind Compose.
 *
 * The Compose surface above it is translucent (Window(transparent = true)), so the macOS material
 * shows through the window wash. All calls are best-effort: a reflection-free JNA bridge that fails
 * leaves the app with its own gradient background rather than breaking startup.
 *
 * Two platform facts shape this bridge, both measured on macOS 27 / JDK 21:
 *
 * - `Native.getWindowPointer` returns 0 even for a visible window (reproduced with a plain JFrame),
 *   so the NSWindow is resolved through `NSApp.windows` — it is the `AWTWindow_Normal` titled
 *   "POPOPX". The peer only exists after the first composition, hence the bounded retry.
 * - AppKit's Auto Layout asserts (`NSInternalInconsistencyException`) unless it runs on the Cocoa
 *   main thread, and that thread is neither the EDT nor any Swing timer; libdispatch's symbols are
 *   not resolvable on this OS at all. So a helper class is allocated at runtime whose `run` IMP is
 *   a JNA callback, and AppKit work is delivered with `performSelectorOnMainThread:` from there.
 *   The same selector re-fires through `performSelector:withObject:afterDelay:` while retrying.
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
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Long, c: Pointer?): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Pointer?, c: Long): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Pointer?, c: Double): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, objects: Pointer, count: Long): Pointer
    fun objc_msgSend(
      receiver: Pointer,
      selector: Pointer,
      item: Pointer,
      attribute: Long,
      relatedBy: Long,
      toItem: Pointer,
      toAttribute: Long,
      multiplier: Double,
      constant: Double,
    ): Pointer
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
    val lib = objc ?: return
    runCatching {
      window.isTransparent = true
      window.background = java.awt.Color(0, 0, 0, 0)
      runCatching {
        (window.contentPane as? javax.swing.JComponent)?.isOpaque = false
        window.contentPane.background = java.awt.Color(0, 0, 0, 0)
      }
    }.onFailure { Log.e(TAG, "MacVibrancy: ${it.message}") }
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
    val success = runCatching { tryAttach(lib) }
      .onFailure { Log.e(TAG, "MacVibrancy: ${it.message}") }
      .getOrDefault(false)
    if (success) {
      attached = true
      Log.d(TAG, "MacVibrancy: NSVisualEffectView attached")
      return
    }
    attemptsLeft--
    if (attemptsLeft <= 0) {
      Log.e(TAG, "MacVibrancy: no AWT window became available; vibrancy not attached")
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

  private fun tryAttach(lib: Objc): Boolean {
    val nsWindow = findAwtWindow(lib) ?: return false
    val contentView = lib.objc_msgSend(nsWindow, sel(lib, "contentView")) ?: return false
    lib.objc_msgSend(nsWindow, sel(lib, "setOpaque:"), false)
    clearColor(lib)?.let { lib.objc_msgSend(nsWindow, sel(lib, "setBackgroundColor:"), it) }
    val effectView = lib.objc_msgSend(lib.objc_getClass("NSVisualEffectView"), sel(lib, "new"))
      ?: return false
    // NSVisualEffectMaterialUnderWindowBackground = 21, blending behind window, state active.
    lib.objc_msgSend(effectView, sel(lib, "setMaterial:"), 21L)
    lib.objc_msgSend(effectView, sel(lib, "setBlendingMode:"), 0L)
    lib.objc_msgSend(effectView, sel(lib, "setState:"), 1L)
    lib.objc_msgSend(effectView, sel(lib, "setTranslatesAutoresizingMaskIntoConstraints:"), false)
    // Pointer.NULL is Java null in JNA 5.14 — null goes through the nullable slot.
    lib.objc_msgSend(contentView, sel(lib, "addSubview:positioned:relativeTo:"), effectView, -1L, null)
    // NSLayoutAttribute: top 3, bottom 4, leading 5, trailing 6; relation equal 0.
    val attributes = listOf(3L to 3L, 4L to 4L, 5L to 5L, 6L to 6L)
    val constraints = attributes.mapNotNull { (a1, a2) ->
      lib.objc_msgSend(
        lib.objc_getClass("NSLayoutConstraint"),
        sel(lib, "constraintWithItem:attribute:relatedBy:toItem:attribute:multiplier:constant:"),
        effectView, a1, 0L, contentView, a2, 1.0, 0.0,
      )
    }
    if (constraints.size == attributes.size) addConstraints(lib, contentView, constraints)
    return true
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

  private fun clearColor(lib: Objc): Pointer? =
    lib.objc_msgSend(lib.objc_getClass("NSColor"), sel(lib, "clearColor"))

  private fun describe(lib: Objc, obj: Pointer): String? = runCatching {
    val description = lib.objc_msgSend(obj, sel(lib, "description")) ?: return@runCatching null
    lib.objc_msgSend(description, sel(lib, "UTF8String"))?.getString(0)
  }.getOrNull()

  private fun addConstraints(lib: Objc, view: Pointer, constraints: List<Pointer>) {
    if (constraints.isEmpty()) return
    val memory = Memory(constraints.size.toLong() * Native.POINTER_SIZE)
    constraints.forEachIndexed { index, pointer ->
      memory.setPointer(index.toLong() * Native.POINTER_SIZE, pointer)
    }
    val array = lib.objc_msgSend(
      lib.objc_getClass("NSArray"),
      sel(lib, "arrayWithObjects:count:"),
      memory,
      constraints.size.toLong(),
    ) ?: return
    lib.objc_msgSend(view, sel(lib, "addConstraints:"), array)
  }
}
