package chat.popopx.desktop.native

import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.desktopPlatform
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pins the Dock icon to the brand mark at runtime via `NSApplication.setApplicationIconImage:`.
 *
 * The bundle already ships a valid POPOPX.icns named by CFBundleIconFile, but LaunchServices can
 * keep serving the generic exec placeholder from its icon cache after an overwrite-install
 * (measured: correct bundle, stale Dock bitmap). Setting the image on the shared application
 * object makes the running process render the brand mark regardless of LaunchServices state —
 * the same thing `jpackage`-built apps that never touch this code rely on the cache for.
 *
 * AppKit work must run on the Cocoa main thread, so the image load is dispatched through a
 * generated runner object exactly like [MacVibrancy] does.
 */
object MacAppIcon {
  private interface Objc : Library {
    fun objc_getClass(name: String): Pointer
    fun sel_registerName(name: String): Pointer
    fun objc_allocateClassPair(superclass: Pointer, name: String, extra: Long): Pointer
    fun objc_registerClassPair(cls: Pointer)
    fun class_addMethod(cls: Pointer, sel: Pointer, imp: Pointer, types: String): Boolean

    fun objc_msgSend(receiver: Pointer, selector: Pointer): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: Pointer): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, arg: String): Pointer
    fun objc_msgSend(receiver: Pointer, selector: Pointer, a: Pointer?, b: Pointer?, c: Long): Pointer
  }

  private interface RunCallback : Callback {
    fun invoke(self: Pointer, cmd: Pointer)
  }

  private val objc: Objc? = runCatching { Native.load("objc", Objc::class.java) }.getOrNull()

  /** Kept for the process lifetime: JNA invalidates a function pointer whose callback is collected. */
  private var runCallback: RunCallback? = null

  private val installed = AtomicBoolean(false)
  private val applied = AtomicBoolean(false)

  @Volatile private var iconPath: String? = null

  fun install() {
    if (!desktopPlatform.isMac()) return
    if (!installed.compareAndSet(false, true)) return
    val lib = objc ?: run { Log.w(TAG, "MacAppIcon: libobjc unavailable"); return }
    val png = runCatching { materializeBrandIcon() }.getOrElse {
      Log.e(TAG, "MacAppIcon: ${it.message}")
      return
    }
    iconPath = png.absolutePath
    val runner = runCatching { buildRunner(lib) }.getOrElse {
      Log.e(TAG, "MacAppIcon: ${it.message}")
      return
    }
    lib.objc_msgSend(
      runner,
      sel(lib, "performSelectorOnMainThread:withObject:waitUntilDone:"),
      sel(lib, "run"),
      null,
      0L,
    )
  }

  private fun sel(lib: Objc, name: String): Pointer = lib.sel_registerName(name)

  private fun materializeBrandIcon(): File {
    val bytes = checkNotNull(MacAppIcon::class.java.getResourceAsStream("/brand/popopx_appicon.png")) {
      "brand/popopx_appicon.png missing from jar"
    }.use { it.readBytes() }
    val file = File(File(System.getProperty("java.io.tmpdir"), "popopx-run"), "brand-appicon.png")
    file.parentFile?.mkdirs()
    if (!file.exists() || file.length() != bytes.size.toLong()) file.writeBytes(bytes)
    return file
  }

  private fun buildRunner(lib: Objc): Pointer {
    val cls = lib.objc_allocateClassPair(lib.objc_getClass("NSObject"), "PopopxIconRunner", 0)
    checkNotNull(cls) { "objc_allocateClassPair returned null" }
    val imp = object : RunCallback {
      override fun invoke(self: Pointer, cmd: Pointer) = applyOnMainThread()
    }
    check(lib.class_addMethod(cls, sel(lib, "run"), CallbackReference.getFunctionPointer(imp), "v@:")) {
      "class_addMethod failed"
    }
    lib.objc_registerClassPair(cls)
    runCallback = imp
    val instance = lib.objc_msgSend(
      lib.objc_msgSend(lib.objc_getClass("PopopxIconRunner"), sel(lib, "alloc")),
      sel(lib, "init"),
    )
    // The runner lives for the process lifetime; release would invalidate the callback frame.
    return checkNotNull(instance) { "runner alloc/init returned null" }
  }

  /** Runs on the AppKit main thread. */
  private fun applyOnMainThread() {
    if (applied.get()) return
    val lib = objc ?: return
    val path = iconPath ?: return
    runCatching {
      // The String overload hands objc_msgSend a char*; initWithContentsOfFile: takes an NSString
      // object, so the C string must be boxed first (a char* sent as an id segfaults the AppKit thread).
      val nsPath = lib.objc_msgSend(lib.objc_getClass("NSString"), sel(lib, "stringWithUTF8String:"), path)
      val image = lib.objc_msgSend(
        lib.objc_msgSend(lib.objc_getClass("NSImage"), sel(lib, "alloc")),
        sel(lib, "initWithContentsOfFile:"),
        nsPath,
      )
      if (image == null) {
        Log.w(TAG, "MacAppIcon: NSImage could not read $path")
        return
      }
      val app = lib.objc_msgSend(lib.objc_getClass("NSApplication"), sel(lib, "sharedApplication"))
      if (app == null) {
        Log.w(TAG, "MacAppIcon: NSApplication unavailable")
        return
      }
      lib.objc_msgSend(app, sel(lib, "setApplicationIconImage:"), image)
      applied.set(true)
      Log.d(TAG, "MacAppIcon: Dock icon pinned from brand/popopx_appicon.png")
    }.onFailure { Log.e(TAG, "MacAppIcon: ${it.message} ${it.stackTraceToString().take(300)}") }
  }
}
