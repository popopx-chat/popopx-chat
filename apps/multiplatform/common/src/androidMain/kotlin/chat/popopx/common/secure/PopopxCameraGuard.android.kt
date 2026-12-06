package chat.popopx.common.secure

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.FaceDetector
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * The device half of [PopopxCameraGuardSource], for `PopopxCameraGuardEngine.swift` parity:
 * CameraX front camera at the lowest sane setting + one serial analysis thread, judgement done with
 * [PopopxGlareDetector] (glare) and `android.media.FaceDetector` (headcount).
 *
 * Where the iOS file uses Vision + CoreML, this engine uses only the AOSP face detector: no ML runtime may
 * enter the FOSS flavor. The consequences are documented rather than hidden:
 * `FaceDetector` finds frontal faces only, so a profile view counts as "no face"; the primary-viewer grace
 * (0.5 s) plus the once-per-absence rule keep a turned head from producing an alert storm, and the window
 * only masks (never destroys) on this tier because the evidence is a sensor's guess.
 *
 * Camera ranges: CameraX exposes no full/video-range flag, and Android YUV output is commonly video-range
 * (top 235). The detector is told `videoRange = true`; the consequence for a full-range sensor is a lower
 * clipping line (227 instead of 245) — more sensitive, never a dead glare path. A dead path is the one
 * failure mode this class must not have: luma 245 is unreachable from video-range output.
 *
 * Lifecycle invariants (same contract as the iOS file):
 * - `install()`/`start()`/`stop()` are main-thread calls; frames are judged only on the session's serial
 *   executor, so the glare detector's non-thread-safe state is naturally confined to one thread.
 * - Stop order is fixed: clear the active flag first (frames already queued drop immediately), then unbind
 *   the analysis use case, then shut the executor down. Reversed, "stopped but still delivering" appears.
 * - Alerts are posted to the main thread and dropped when the session is no longer active, so a frame
 *   analysed while the window was closing can never resurrect the guard.
 */
object PopopxCameraGuardAndroid {
  private const val TARGET_BITMAP_WIDTH = 320
  private const val FRAME_INTERVAL_MS = 100L // 10 FPS, the iOS tier
  private const val PRIMARY_VIEWER_GRACE_MS = 500L
  private const val REPEAT_SUPPRESSION_MS = 1_500L
  private const val SECONDARY_FACE_COUNT = 2

  private var appContext: Context? = null
  private var session: Session? = null

  /** Safe to call any number of times; the seam is installed once, later calls only refresh the context. */
  fun install(context: Context) {
    appContext = context.applicationContext
    if (PopopxCameraGuardPlatform.source != null) return
    PopopxCameraGuardPlatform.source = object : PopopxCameraGuardSource {
      override val startupNote: String?
        get() = session?.startupNote

      override fun start(
        onAlert: (PopopxCameraGuardAlert) -> Unit,
        onFailure: (PopopxCameraGuardFailure) -> Unit,
      ) {
        startInternal(onAlert, onFailure)
      }

      override fun stop() {
        stopInternal()
      }
    }
  }

  private fun startInternal(
    onAlert: (PopopxCameraGuardAlert) -> Unit,
    onFailure: (PopopxCameraGuardFailure) -> Unit,
  ) {
    val context = appContext ?: return onFailure(PopopxCameraGuardFailure.NOT_REQUIRED)
    if (session != null) return // idempotent while running

    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
      PackageManager.PERMISSION_GRANTED
    if (!granted) {
      // Never raise the system prompt here: see PopopxCameraGuardFailure's header for the iOS reason.
      return onFailure(PopopxCameraGuardFailure.PERMISSION_DENIED)
    }
    if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) {
      return onFailure(PopopxCameraGuardFailure.NO_FRONT_CAMERA)
    }

    val created = Session(context, onAlert, onFailure) { session = null }
    session = created
    created.begin()
  }

  private fun stopInternal() {
    val closing = session ?: return
    session = null
    closing.teardown()
  }

  private class Session(
    private val context: Context,
    private val onAlert: (PopopxCameraGuardAlert) -> Unit,
    private val onFailure: (PopopxCameraGuardFailure) -> Unit,
    private val onClosed: () -> Unit,
  ) : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val mainHandler = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService =
      Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "popopx-vision-guard") }
    private val active = AtomicBoolean(true)
    private val failed = AtomicBoolean(false)

    private val glareDetector = PopopxGlareDetector()
    private var faceDetector: FaceDetector? = null
    private var faceBitmap: Bitmap? = null

    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null

    private var lastProcessedAt = 0L
    private var lastFaceSeenAt: Long? = null
    private var primaryLossReported = false
    private var lastReport: Pair<PopopxCameraGuardAlert, Long>? = null
    private var yPlaneBuffer = ByteArray(0)

    /** Null: everything this platform has is running. Constant for the session (see the object header). */
    val startupNote: String
      get() = PopopxCameraGuardPlatform.noObjectDetectionNote()

    fun begin() {
      registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
      val future = try {
        ProcessCameraProvider.getInstance(context)
      } catch (e: Exception) {
        fail(PopopxCameraGuardFailure.SESSION_UNAVAILABLE)
        return
      }
      future.addListener({
        if (!active.get()) return@addListener
        val cameraProvider = try {
          future.get()
        } catch (e: Exception) {
          fail(PopopxCameraGuardFailure.SESSION_UNAVAILABLE)
          return@addListener
        }
        val selector = CameraSelector.Builder()
          .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
          .build()
        val hasFront = try {
          cameraProvider.hasCamera(selector)
        } catch (e: Exception) {
          false
        }
        if (!hasFront) {
          fail(PopopxCameraGuardFailure.NO_FRONT_CAMERA)
          return@addListener
        }
        val useCase = ImageAnalysis.Builder()
          .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
          .setImageQueueDepth(1)
          .build()
          .also { it.setAnalyzer(analysisExecutor) { proxy -> analyze(proxy) } }
        try {
          cameraProvider.bindToLifecycle(this, selector, useCase)
        } catch (e: Exception) {
          useCase.clearAnalyzer()
          fail(PopopxCameraGuardFailure.SESSION_UNAVAILABLE)
          return@addListener
        }
        provider = cameraProvider
        analysis = useCase
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
      }, ContextCompat.getMainExecutor(context))
    }

    private fun fail(failure: PopopxCameraGuardFailure) {
      if (!failed.compareAndSet(false, true)) return
      active.set(false)
      teardownInternal()
      onClosed()
      mainHandler.post { onFailure(failure) }
    }

    fun teardown() {
      active.set(false)
      teardownInternal()
    }

    private fun teardownInternal() {
      registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
      registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
      registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
      val running = provider
      val useCase = analysis
      analysis = null
      provider = null
      if (useCase != null) {
        useCase.clearAnalyzer()
        if (running != null) {
          // Only this use case: unbindAll() would also drop a QR scanner bound by another screen.
          runCatching { running.unbind(useCase) }
        }
      }
      faceDetector = null
      faceBitmap = null
      analysisExecutor.shutdown()
    }

    // ——— One frame ———

    private fun analyze(proxy: ImageProxy) {
      try {
        if (!active.get()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastProcessedAt < FRAME_INTERVAL_MS) return
        lastProcessedAt = now

        val plane = popopxReadLumaPlane(proxy, yPlaneBuffer) ?: return
        yPlaneBuffer = plane.data
        val luma = plane.data
        val width = proxy.width
        val height = proxy.height
        val lumaStride = plane.stride

        val verdict = glareDetector.process(luma, width, height, lumaStride, videoRange = true)
        if (verdict.isGlare) report(PopopxCameraGuardAlert.LENS_GLARE)

        evaluateFaces(luma, width, height, lumaStride, proxy.imageInfo.rotationDegrees)
      } catch (e: Exception) {
        // A judgement failure is the engine's problem, not a user security event: no alert. But treat the
        // face feed as "temporarily out of service" so repeated failures are never misjudged as leaving.
        lastFaceSeenAt = SystemClock.elapsedRealtime()
      } finally {
        proxy.close()
      }
    }

    /**
     * Headcount on a rotated, downscaled RGB_565 copy of the luma plane. Rotation matters: the front camera
     * delivers landscape buffers while the phone (and this window) are portrait, and `FaceDetector` only
     * looks for upright frontal faces — feeding it a sideways image finds nothing and would turn the whole
     * watch into a no-op that still claims to run.
     */
    private fun evaluateFaces(luma: ByteArray, width: Int, height: Int, rowStride: Int, rotationDegrees: Int) {
      val quarter = ((rotationDegrees % 360) + 360) % 360
      val swap = quarter == 90 || quarter == 270
      val uprightWidth = if (swap) height else width
      val uprightHeight = if (swap) width else height
      if (uprightWidth <= 3 || uprightHeight <= 3) return
      val step = max(1, max(uprightWidth, uprightHeight) / TARGET_BITMAP_WIDTH)
      // FaceDetector requires even sides.
      val smallWidth = max(2, uprightWidth / step / 2 * 2)
      val smallHeight = max(2, uprightHeight / step / 2 * 2)
      if (smallWidth * step > uprightWidth || smallHeight * step > uprightHeight) return

      var bitmap = faceBitmap
      if (bitmap == null || bitmap.width != smallWidth || bitmap.height != smallHeight) {
        bitmap = Bitmap.createBitmap(smallWidth, smallHeight, Bitmap.Config.RGB_565)
        faceBitmap = bitmap
        faceDetector = FaceDetector(smallWidth, smallHeight, SECONDARY_FACE_COUNT)
      }
      val detector = faceDetector ?: return

      val pixels = IntArray(smallWidth * smallHeight)
      for (uy in 0 until smallHeight) {
        val sy = uy * step
        val rowBase = uy * smallWidth
        for (ux in 0 until smallWidth) {
          val sx = ux * step
          val sourceX: Int
          val sourceY: Int
          when (quarter) {
            90 -> { sourceX = sy; sourceY = height - 1 - sx }
            180 -> { sourceX = width - 1 - sx; sourceY = height - 1 - sy }
            270 -> { sourceX = width - 1 - sy; sourceY = sx }
            else -> { sourceX = sx; sourceY = sy }
          }
          val at = sourceY * rowStride + sourceX
          val luma8 = if (at in luma.indices) luma[at].toInt() and 0xff else 0
          pixels[rowBase + ux] = 0xff000000.toInt() or (luma8 shl 16) or (luma8 shl 8) or luma8
        }
      }
      bitmap.setPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight)

      val faces = arrayOfNulls<FaceDetector.Face>(SECONDARY_FACE_COUNT)
      val found = try {
        detector.findFaces(bitmap, faces)
      } catch (e: Exception) {
        lastFaceSeenAt = SystemClock.elapsedRealtime()
        return
      }
      val now = SystemClock.elapsedRealtime()
      if (found >= SECONDARY_FACE_COUNT) {
        report(PopopxCameraGuardAlert.SECONDARY_FACE)
      }
      if (found >= 1) {
        lastFaceSeenAt = now
        primaryLossReported = false
        return
      }
      val lastSeen = lastFaceSeenAt ?: return
      if (primaryLossReported) return
      if (now - lastSeen < PRIMARY_VIEWER_GRACE_MS) return
      primaryLossReported = true
      report(PopopxCameraGuardAlert.PRIMARY_VIEWER_LOST)
    }

    private fun report(alert: PopopxCameraGuardAlert) {
      val now = SystemClock.elapsedRealtime()
      val last = lastReport
      if (last != null && last.first == alert && now - last.second < REPEAT_SUPPRESSION_MS) return
      lastReport = alert to now
      mainHandler.post {
        // The window may have closed between judgement and delivery; a stale alert must not resurrect it.
        if (active.get()) onAlert(alert)
      }
    }
  }
}

/** One frame's Y plane, shaped for [PopopxGlareDetector]'s `process(luma, width, height, rowStride)` contract. */
internal class PopopxLumaPlane(val data: ByteArray, val stride: Int)

/**
 * Copies the Y plane of [proxy] into a luma grid. [reuse] lets a caller that reads every frame recycle one
 * array; it is returned (possibly newly allocated) as [PopopxLumaPlane.data]. Null when the frame cannot be
 * read — the detector and the QR scanner both treat that as "nothing seen this frame".
 */
internal fun popopxReadLumaPlane(proxy: ImageProxy, reuse: ByteArray = ByteArray(0)): PopopxLumaPlane? {
  if (proxy.planes.isEmpty()) return null
  val plane = proxy.planes[0]
  val width = proxy.width
  val height = proxy.height
  if (width <= 3 || height <= 3) return null
  val rowStride = plane.rowStride
  val pixelStride = plane.pixelStride
  if (pixelStride == 1) {
    val needed = rowStride * height
    val buffer = plane.buffer
    if (buffer.limit() < needed) return null
    val data = if (reuse.size >= needed) reuse else ByteArray(needed)
    buffer.position(0)
    buffer.get(data, 0, needed)
    return PopopxLumaPlane(data, rowStride)
  }
  // Rare: Y with an interleaved pixel stride; repack into the compact grid.
  val needed = width * height
  val packed = if (reuse.size >= needed) reuse else ByteArray(needed)
  val source = plane.buffer.duplicate()
  var index = 0
  for (y in 0 until height) {
    val row = y * rowStride
    for (x in 0 until width) {
      val at = row + x * pixelStride
      if (at >= source.limit()) return null
      packed[index] = source.get(at)
      index += 1
    }
  }
  return PopopxLumaPlane(packed, width)
}
