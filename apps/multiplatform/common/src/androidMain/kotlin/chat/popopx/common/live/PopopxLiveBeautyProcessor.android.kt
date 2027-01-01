package chat.popopx.common.live

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.ProcessingException
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import chat.popopx.common.media.pipeline.PopopxAudioCodec
import chat.popopx.common.media.pipeline.PopopxHardwareEncodeSpec
import chat.popopx.common.media.pipeline.PopopxVideoCodec
import chat.popopx.common.platform.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Pure native OpenGL ES beauty pipeline. Camera frames enter through an external OES texture, one shader pass
 * produces the beautified frame, and that same texture is drawn into both the PreviewView output surface and the
 * MediaCodec input surface so the encoded stream is identical to the host preview.
 */
internal class LiveBeautyProcessor(
  initialSettings: PopopxLiveBeautySettings,
  initialBitrateBps: Int,
  private val preferredCodec: PopopxVideoCodec = PopopxVideoCodec.H264,
  private val frameRate: Int,
  private val shortEdge: Int,
  private val assembler: PopopxLiveSegmentAssembler,
  private val captureWallOffsetUs: Long,
) : SurfaceProcessor {
  private val handlerThread = object : HandlerThread("PopopxBeautyGL") {
    override fun onLooperPrepared() {
      runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
    }
  }.apply { start() }
  private val handler = Handler(handlerThread.looper)
  val executor: Executor = Executor { command -> handler.post(command) }

  private val uniformSync = PopopxLiveBeautyUniformSync(initialSettings)
  @Volatile private var targetBitrateBps: Int = initialBitrateBps.coerceIn(BEAUTY_MIN_BITRATE_BPS, BEAUTY_MAX_BITRATE_BPS)
  @Volatile private var released: Boolean = false
  private val releaseRequested = AtomicBoolean(false)
  private var failed = false
  private var cleanedUp = false

  private val pendingInputs = mutableSetOf<BeautyInput>()
  private var currentInput: BeautyInput? = null
  private var previewSink: BeautyPreviewSink? = null
  private var encoder: BeautyVideoEncoder? = null
  private var encoderUnavailable = false
  private var encoderSizeKey: Long = 0L

  private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
  private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
  private var eglConfig: EGLConfig? = null
  private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var glReady = false

  private var glProgram = 0
  private var positionHandle = -1
  private var texCoordHandle = -1
  private var uTextureLoc = -1
  private var uTexMatrixLoc = -1
  private var uTexelSizeLoc = -1
  private var uSmoothLoc = -1
  private var uWhitenLoc = -1
  private var uRosyLoc = -1

  private var copy2dProgram = 0
  private var c2PositionHandle = -1
  private var c2TexCoordHandle = -1
  private var c2TextureLoc = -1
  private var c2TexMatrixLoc = -1

  private val fboIds = IntArray(FBO_SLOTS)
  private val fboTextures = IntArray(FBO_SLOTS)
  private var beautyFboTexture = 0
  private var fboWidth = 0
  private var fboHeight = 0
  private var fboEnabled = false
  private var fenceSupported = false
  private var encodeWorker: BeautyEncodeWorker? = null
  private var encoderBusySlot = -1
  private var activeEncodeJobId = 0L
  private var nextEncodeJobId = 0L
  private var encodeGeneration = 0L
  private var encodeWorkerUnavailable = false
  private var loggedWorkerUnavailable = false
  private var currentEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private val identityMatrix = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

  private val positionBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD_POSITIONS.size * 4)
    .order(ByteOrder.nativeOrder())
    .asFloatBuffer()
    .apply {
      put(QUAD_POSITIONS)
      position(0)
    }
  private val texCoordBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD_TEX_COORDS.size * 4)
    .order(ByteOrder.nativeOrder())
    .asFloatBuffer()
    .apply {
      put(QUAD_TEX_COORDS)
      position(0)
    }
  private var quadPositionVbo = 0
  private var quadTexCoordVbo = 0
  private val rawTexMatrix = FloatArray(16)
  private val updatedTexMatrix = FloatArray(16)

  private val minFrameIntervalNs: Long = 1_000_000_000L / frameRate.coerceIn(1, BEAUTY_MAX_FRAME_RATE)
  private val swapIntervalApplied: MutableSet<EGLSurface> =
    java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
  private val segmentDurationUs: Long = LIVE_SEGMENT_DURATION_MS * 1_000L
  private var nextSyncAtUs = Long.MIN_VALUE
  private var lastEncodedNs = 0L
  private var lastEncodedPtsUs = 0L
  private var loggedSyncFailure = false
  private var loggedPreviewDrawFailure = false
  private var loggedEncoderSwapFailure = false
  private var loggedFrameError = false

  private var framesTotal = 0L
  private var encodedFramesTotal = 0L
  private var windowFrames = 0L
  private var windowRenderSamples = 0L
  private var windowPipelineSumMs = 0.0
  private var windowPipelineMaxMs = 0.0
  private var windowGpuSumMs = 0.0
  private var windowGpuMaxMs = 0.0
  private var windowOver4Ms = 0L
  private var windowStartedAtMs = 0L
  private var windowPreviewDrawNs = 0L
  private var windowPreviewSwapNs = 0L
  private var windowPreviewCount = 0L
  private var windowEncoderDrawNs = 0L
  private var windowEncoderSwapNs = 0L
  private var windowEncoderCount = 0L
  private var windowFboNs = 0L
  private var windowFboCount = 0L
  private var windowBackpressureSkips = 0L
  private var pendingEncodedFrames = 0
  private var lastEncodedSubmitNs = 0L
  private var lastEncoderSwapElapsedNs = 0L
  private var skipNextEncodeForBackpressure = false
  private var smoothedInputIntervalNs = minFrameIntervalNs
  private var lastFrameArrivalNs = 0L

  fun setBeautySettings(settings: PopopxLiveBeautySettings) {
    if (uniformSync.update(settings)) {
      Log.w(
        "POPOPX_LIVE",
        "beauty_settings smooth=${fmt(settings.smooth)} whiten=${fmt(settings.whiten)} rosy=${fmt(settings.rosy)}",
      )
    }
  }

  fun updateTargetBitrate(bitrateBps: Int) {
    val clean = bitrateBps.coerceIn(BEAUTY_MIN_BITRATE_BPS, BEAUTY_MAX_BITRATE_BPS)
    if (targetBitrateBps == clean) return
    targetBitrateBps = clean
    if (released) return
    handler.post {
      encoder?.updateTargetBitrate(clean)
    }
  }

  fun release() {
    if (!releaseRequested.compareAndSet(false, true)) return
    released = true
    runCatching { handler.post { cleanupGlThread() } }
  }

  override fun onInputSurface(request: SurfaceRequest) {
    if (released || failed) {
      runCatching { request.willNotProvideSurface() }
      return
    }
    if (!ensureGl()) {
      runCatching { request.willNotProvideSurface() }
      fail("beauty_gl_init_failed")
      throw ProcessingException()
    }
    val width = request.resolution.width
    val height = request.resolution.height
    if (width <= 0 || height <= 0) {
      runCatching { request.willNotProvideSurface() }
      fail("beauty_input_size_invalid size=${width}x$height")
      throw ProcessingException()
    }
    currentInput?.let { old ->
      runCatching { old.surfaceTexture.setOnFrameAvailableListener(null) }
    }
    val textureId = createExternalTexture()
    if (textureId == 0) {
      runCatching { request.willNotProvideSurface() }
      fail("beauty_input_texture_failed")
      throw ProcessingException()
    }
    val surfaceTexture = try {
      SurfaceTexture(textureId).apply { setDefaultBufferSize(width, height) }
    } catch (t: Throwable) {
      deleteTexture(textureId)
      runCatching { request.willNotProvideSurface() }
      fail("beauty_surface_texture_failed error=${t::class.simpleName}")
      throw ProcessingException()
    }
    val surface = try {
      Surface(surfaceTexture)
    } catch (t: Throwable) {
      runCatching { surfaceTexture.release() }
      deleteTexture(textureId)
      runCatching { request.willNotProvideSurface() }
      fail("beauty_input_surface_failed error=${t::class.simpleName}")
      throw ProcessingException()
    }
    val input = BeautyInput(request, textureId, surfaceTexture, surface, width, height)
    pendingInputs.add(input)
    currentInput = input
    surfaceTexture.setOnFrameAvailableListener(SurfaceTexture.OnFrameAvailableListener { onFrameAvailable(input) }, handler)
    Log.w("POPOPX_LIVE", "beauty_input_ready size=${width}x$height texture=$textureId")
    request.provideSurface(surface, executor, Consumer<SurfaceRequest.Result> { result ->
      Log.w("POPOPX_LIVE", "beauty_input_release code=${result.resultCode} input=${input.width}x${input.height}")
      val posted = handler.post { releaseInputResources(input) }
      if (!posted) releaseInputResources(input)
    })
  }

  override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
    if (released || failed) {
      closeOutputOnly(surfaceOutput)
      return
    }
    if (!ensureGl()) {
      closeOutputOnly(surfaceOutput)
      fail("beauty_gl_init_failed")
      throw ProcessingException()
    }
    previewSink?.let { closePreviewSink(it) }
    val outputSurface = runCatching {
      surfaceOutput.getSurface(executor, Consumer<SurfaceOutput.Event> { event ->
        if (event.eventCode == SurfaceOutput.Event.EVENT_REQUEST_CLOSE) {
          Log.w("POPOPX_LIVE", "beauty_output_close_event")
          closePreviewSinkFor(surfaceOutput)
        }
      })
    }.getOrNull()
    if (outputSurface == null) {
      Log.w("POPOPX_LIVE", "beauty_output_surface_unavailable")
      closeOutputOnly(surfaceOutput)
      return
    }
    val config = eglConfig
    val eglSurface = if (config != null) runCatching {
      EGL14.eglCreateWindowSurface(eglDisplay, config, outputSurface, intArrayOf(EGL14.EGL_NONE), 0)
    }.getOrNull() else null
    if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
      Log.w("POPOPX_LIVE", "beauty_output_egl_failed error=${EGL14.eglGetError()}")
      closeOutputOnly(surfaceOutput)
      return
    }
    val declared = surfaceOutput.size
    val queriedWidth = IntArray(1)
    val queriedHeight = IntArray(1)
    runCatching { EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, queriedWidth, 0) }
    runCatching { EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, queriedHeight, 0) }
    val width = if (queriedWidth[0] > 0) queriedWidth[0] else declared.width
    val height = if (queriedHeight[0] > 0) queriedHeight[0] else declared.height
    if (width <= 0 || height <= 0) {
      Log.w("POPOPX_LIVE", "beauty_output_size_invalid size=${width}x$height")
      runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
      closeOutputOnly(surfaceOutput)
      return
    }
    val sink = BeautyPreviewSink(surfaceOutput, eglSurface, width, height)
    previewSink = sink
    Log.w("POPOPX_LIVE", "beauty_output_ready size=${width}x$height")
  }

  private fun ensureGl(): Boolean {
    if (glReady) return true
    if (failed) return false
    return runCatching { initGl() }.getOrElse { t ->
      Log.w("POPOPX_LIVE", "beauty_gl_init_failed error=${t::class.simpleName} message=${t.message}")
      teardownEglOnly()
      false
    }
  }

  private fun initGl(): Boolean {
    val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    if (display == EGL14.EGL_NO_DISPLAY) {
      Log.w("POPOPX_LIVE", "beauty_egl_no_display error=${EGL14.eglGetError()}")
      return false
    }
    val version = IntArray(2)
    if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
      Log.w("POPOPX_LIVE", "beauty_egl_init_failed error=${EGL14.eglGetError()}")
      return false
    }
    eglDisplay = display
    val config = chooseEglConfig(display)
    if (config == null) {
      Log.w("POPOPX_LIVE", "beauty_egl_no_config error=${EGL14.eglGetError()}")
      teardownEglOnly()
      return false
    }
    eglConfig = config
    val context = createEglContext(display, config, EGL14.EGL_NO_CONTEXT)
    if (context == null || context == EGL14.EGL_NO_CONTEXT) {
      Log.w("POPOPX_LIVE", "beauty_egl_context_failed error=${EGL14.eglGetError()}")
      teardownEglOnly()
      return false
    }
    eglContext = context
    val pbuffer = EGL14.eglCreatePbufferSurface(
      display,
      config,
      intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
      0,
    )
    if (pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE) {
      Log.w("POPOPX_LIVE", "beauty_egl_pbuffer_failed error=${EGL14.eglGetError()}")
      teardownEglOnly()
      return false
    }
    pbufferSurface = pbuffer
    if (!makeCurrent(pbuffer)) {
      Log.w("POPOPX_LIVE", "beauty_egl_make_current_failed error=${EGL14.eglGetError()}")
      teardownEglOnly()
      return false
    }
    if (!initProgram()) {
      teardownEglOnly()
      return false
    }
    initQuadBuffers()
    val glVersion = runCatching { GLES20.glGetString(GLES20.GL_VERSION) }.getOrNull().orEmpty()
    fenceSupported = glVersion.startsWith("OpenGL ES 3") && probeFenceSupport()
    glReady = true
    Log.w(
      "POPOPX_LIVE",
      "beauty_processor_ready gl_renderer=${GLES20.glGetString(GLES20.GL_RENDERER)} " +
        "gl_version=$glVersion fence=${if (fenceSupported) 1 else 0} thread=${Thread.currentThread().name} " +
        "frame_rate=${frameRate.coerceIn(1, BEAUTY_MAX_FRAME_RATE)} short_edge=${shortEdge}",
    )
    return true
  }

  private fun createEglContext(display: EGLDisplay, config: EGLConfig, shareContext: EGLContext): EGLContext? {
    for (version in intArrayOf(3, 2)) {
      val context = EGL14.eglCreateContext(
        display,
        config,
        shareContext,
        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, version, EGL14.EGL_NONE),
        0,
      )
      if (context != null && context != EGL14.EGL_NO_CONTEXT) return context
    }
    return null
  }

  private fun probeFenceSupport(): Boolean {
    val fence = runCatching { GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0) }.getOrDefault(0L)
    if (fence == 0L) return false
    return runCatching {
      GLES30.glDeleteSync(fence)
      true
    }.getOrDefault(false)
  }

  private fun createGpuFence(): Long {
    if (!fenceSupported) return 0L
    return runCatching { GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0) }.getOrDefault(0L)
  }

  private fun deleteGpuFence(fence: Long) {
    if (fence == 0L) return
    runCatching { GLES30.glDeleteSync(fence) }
  }

  private fun makeCurrent(surface: EGLSurface): Boolean {
    if (surface == currentEglSurface) return true
    if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) return false
    currentEglSurface = surface
    // Block-on-vsync would serialize preview against the display refresh rate; swaps must never wait for vsync.
    if (swapIntervalApplied.add(surface)) {
      runCatching { EGL14.eglSwapInterval(eglDisplay, 0) }
    }
    return true
  }

  private fun forceMakeCurrent(surface: EGLSurface): Boolean {
    val ok = runCatching { EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext) }.getOrDefault(false)
    if (ok) {
      currentEglSurface = surface
      if (swapIntervalApplied.add(surface)) {
        runCatching { EGL14.eglSwapInterval(eglDisplay, 0) }
      }
    } else {
      currentEglSurface = EGL14.EGL_NO_SURFACE
    }
    return ok
  }

  private fun chooseEglConfig(display: EGLDisplay): EGLConfig? {
    val attempts = listOf(
      intArrayOf(
        EGL14.EGL_RED_SIZE, 8,
        EGL14.EGL_GREEN_SIZE, 8,
        EGL14.EGL_BLUE_SIZE, 8,
        EGL14.EGL_ALPHA_SIZE, 8,
        EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
        EGL14.EGL_NONE,
      ),
      intArrayOf(
        EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
        EGL14.EGL_NONE,
      ),
      intArrayOf(
        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
        EGL14.EGL_NONE,
      ),
    )
    for (attribs in attempts) {
      val configs = arrayOfNulls<EGLConfig>(1)
      val count = IntArray(1)
      if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, configs.size, count, 0) && count[0] > 0) {
        configs[0]?.let { return it }
      }
    }
    return null
  }

  private fun initQuadBuffers() {
    if (quadPositionVbo != 0 && quadTexCoordVbo != 0) return
    drainGlErrors()
    val ids = IntArray(2)
    GLES20.glGenBuffers(2, ids, 0)
    if (ids[0] == 0 || ids[1] == 0) {
      if (ids[0] != 0 || ids[1] != 0) runCatching { GLES20.glDeleteBuffers(2, ids, 0) }
      Log.w("POPOPX_LIVE", "beauty_quad_vbo_unavailable fallback_cpu=1")
      return
    }
    quadPositionVbo = ids[0]
    quadTexCoordVbo = ids[1]
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadPositionVbo)
    positionBuffer.position(0)
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, QUAD_POSITIONS.size * 4, positionBuffer, GLES20.GL_STATIC_DRAW)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadTexCoordVbo)
    texCoordBuffer.position(0)
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, QUAD_TEX_COORDS.size * 4, texCoordBuffer, GLES20.GL_STATIC_DRAW)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    val err = GLES20.glGetError()
    if (err != GLES20.GL_NO_ERROR) {
      Log.w("POPOPX_LIVE", "beauty_quad_vbo_failed error=$err fallback_cpu=1")
      deleteQuadBuffers()
    }
  }

  private fun deleteQuadBuffers() {
    if (quadPositionVbo == 0 && quadTexCoordVbo == 0) return
    val ids = intArrayOf(quadPositionVbo, quadTexCoordVbo)
    runCatching { GLES20.glDeleteBuffers(2, ids, 0) }
    quadPositionVbo = 0
    quadTexCoordVbo = 0
  }

  private fun drainGlErrors() {
    runCatching {
      while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
        // Drain stale error flags so buffer creation errors are attributed correctly.
      }
    }
  }

  private fun drawQuad(positionHandle: Int, texCoordHandle: Int) {
    val useVbo = quadPositionVbo != 0 && quadTexCoordVbo != 0
    if (useVbo) {
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadPositionVbo)
      GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, 0)
      GLES20.glEnableVertexAttribArray(positionHandle)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadTexCoordVbo)
      GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, 0)
      GLES20.glEnableVertexAttribArray(texCoordHandle)
    } else {
      positionBuffer.position(0)
      GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
      GLES20.glEnableVertexAttribArray(positionHandle)
      texCoordBuffer.position(0)
      GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
      GLES20.glEnableVertexAttribArray(texCoordHandle)
    }
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    GLES20.glDisableVertexAttribArray(positionHandle)
    GLES20.glDisableVertexAttribArray(texCoordHandle)
    if (useVbo) GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
  }

  private fun initProgram(): Boolean {
    val program = linkProgram(PopopxLiveBeautyShader.FRAGMENT_SOURCE) ?: return false
    positionHandle = GLES20.glGetAttribLocation(program, PopopxLiveBeautyShader.ATTRIB_POSITION)
    texCoordHandle = GLES20.glGetAttribLocation(program, PopopxLiveBeautyShader.ATTRIB_TEX_COORD)
    uTextureLoc = GLES20.glGetUniformLocation(program, PopopxLiveBeautyShader.UNIFORM_TEXTURE)
    uTexMatrixLoc = GLES20.glGetUniformLocation(program, PopopxLiveBeautyShader.UNIFORM_TEX_MATRIX)
    uTexelSizeLoc = GLES20.glGetUniformLocation(program, PopopxLiveBeautyShader.UNIFORM_TEXEL_SIZE)
    uSmoothLoc = GLES20.glGetUniformLocation(program, PopopxLiveBeautyShader.UNIFORM_SMOOTH)
    uWhitenLoc = GLES20.glGetUniformLocation(program, PopopxLiveBeautyShader.UNIFORM_WHITEN)
    uRosyLoc = GLES20.glGetUniformLocation(program, PopopxLiveBeautyShader.UNIFORM_ROSY)
    if (
      positionHandle < 0 || texCoordHandle < 0 || uTextureLoc < 0 || uTexMatrixLoc < 0 ||
      uTexelSizeLoc < 0 || uSmoothLoc < 0 || uWhitenLoc < 0 || uRosyLoc < 0
    ) {
      Log.w(
        "POPOPX_LIVE",
        "beauty_program_binding_invalid pos=$positionHandle tex=$texCoordHandle sampler=$uTextureLoc " +
          "matrix=$uTexMatrixLoc texel=$uTexelSizeLoc smooth=$uSmoothLoc whiten=$uWhitenLoc rosy=$uRosyLoc",
      )
      runCatching { GLES20.glDeleteProgram(program) }
      return false
    }
    glProgram = program
    initFboPrograms()
    return true
  }

  private fun initFboPrograms() {
    val c2 = linkProgram(PopopxLiveBeautyShader.COPY_FRAGMENT_SOURCE)
    if (c2 == null) {
      Log.w("POPOPX_LIVE", "beauty_fbo_program_unavailable direct_fallback=1")
      return
    }
    copy2dProgram = c2
    c2PositionHandle = GLES20.glGetAttribLocation(c2, PopopxLiveBeautyShader.ATTRIB_POSITION)
    c2TexCoordHandle = GLES20.glGetAttribLocation(c2, PopopxLiveBeautyShader.ATTRIB_TEX_COORD)
    c2TextureLoc = GLES20.glGetUniformLocation(c2, PopopxLiveBeautyShader.UNIFORM_TEXTURE)
    c2TexMatrixLoc = GLES20.glGetUniformLocation(c2, PopopxLiveBeautyShader.UNIFORM_TEX_MATRIX)
    if (
      c2PositionHandle < 0 || c2TexCoordHandle < 0 || c2TextureLoc < 0 || c2TexMatrixLoc < 0
    ) {
      Log.w("POPOPX_LIVE", "beauty_fbo_program_binding_invalid direct_fallback=1")
      runCatching { GLES20.glDeleteProgram(copy2dProgram) }
      copy2dProgram = 0
      return
    }
    fboEnabled = true
  }

  private fun linkProgram(fragmentSource: String): Int? {
    val vertex = compileShader(GLES20.GL_VERTEX_SHADER, PopopxLiveBeautyShader.VERTEX_SOURCE)
    if (vertex == 0) return null
    val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
    if (fragment == 0) {
      runCatching { GLES20.glDeleteShader(vertex) }
      return null
    }
    val program = GLES20.glCreateProgram()
    if (program == 0) {
      runCatching { GLES20.glDeleteShader(vertex) }
      runCatching { GLES20.glDeleteShader(fragment) }
      return null
    }
    GLES20.glAttachShader(program, vertex)
    GLES20.glAttachShader(program, fragment)
    GLES20.glBindAttribLocation(program, ATTRIB_POSITION_INDEX, PopopxLiveBeautyShader.ATTRIB_POSITION)
    GLES20.glBindAttribLocation(program, ATTRIB_TEX_COORD_INDEX, PopopxLiveBeautyShader.ATTRIB_TEX_COORD)
    GLES20.glLinkProgram(program)
    val status = IntArray(1)
    GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
    runCatching { GLES20.glDeleteShader(vertex) }
    runCatching { GLES20.glDeleteShader(fragment) }
    if (status[0] == 0) {
      Log.w("POPOPX_LIVE", "beauty_program_link_failed log=${GLES20.glGetProgramInfoLog(program)}")
      runCatching { GLES20.glDeleteProgram(program) }
      return null
    }
    return program
  }

  private fun compileShader(type: Int, source: String): Int {
    val shader = GLES20.glCreateShader(type)
    if (shader == 0) {
      Log.w("POPOPX_LIVE", "beauty_shader_create_failed type=$type error=${GLES20.glGetError()}")
      return 0
    }
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] == 0) {
      Log.w("POPOPX_LIVE", "beauty_shader_compile_failed type=$type log=${GLES20.glGetShaderInfoLog(shader)}")
      runCatching { GLES20.glDeleteShader(shader) }
      return 0
    }
    return shader
  }

  private fun createExternalTexture(): Int {
    val ids = IntArray(1)
    GLES20.glGenTextures(1, ids, 0)
    val id = ids[0]
    if (id == 0) return 0
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    return id
  }

  private fun deleteTexture(textureId: Int) {
    if (textureId == 0 || !glReady) return
    runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
  }

  private fun onFrameAvailable(input: BeautyInput) {
    if (released || failed || currentInput !== input) return
    if (!ensureGl()) {
      fail("beauty_gl_init_failed")
      return
    }
    val frameStartNs = SystemClock.elapsedRealtimeNanos()
    try {
      input.surfaceTexture.updateTexImage()
    } catch (t: Throwable) {
      if (!loggedFrameError) {
        loggedFrameError = true
        Log.w("POPOPX_LIVE", "beauty_update_tex_failed error=${t::class.simpleName}")
      }
      return
    }
    input.surfaceTexture.getTransformMatrix(rawTexMatrix)
    val uniforms = uniformSync.current()
    var gpuDrawNs = 0L
    var pipelineNs = 0L
    val sink = previewSink
    if (sink != null && !sink.closed) {
      runCatching { sink.output.updateTransformMatrix(updatedTexMatrix, rawTexMatrix) }
        .onFailure { updatedTexMatrix.fill(0f); updatedTexMatrix[0] = 1f; updatedTexMatrix[5] = 1f; updatedTexMatrix[10] = 1f; updatedTexMatrix[15] = 1f }
      val beautySize = scaleToPreset(sink.width, sink.height, shortEdge)
      val beautyWidth = beautySize.first
      val beautyHeight = beautySize.second
      val fboActive: Boolean
      var fboSlot = -1
      var frameFence = 0L
      var fboNs = 0L
      if (fboEnabled && beautyWidth >= 16 && beautyHeight >= 16 &&
        ensureFboTargets(beautyWidth, beautyHeight)
      ) {
        fboSlot = if (encoderBusySlot == 0) 1 else 0
        val renderedTexture = fboTextures[fboSlot]
        beautyFboTexture = renderedTexture
        val fboStartNs = SystemClock.elapsedRealtimeNanos()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[fboSlot])
        drawBeauty(input, uniforms, updatedTexMatrix, fboWidth, fboHeight, fboWidth, fboHeight)
        // Non-blocking flush: the encoder worker waits on this frame's GPU fence before sampling the shared texture.
        frameFence = createGpuFence()
        GLES20.glFlush()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        fboNs = SystemClock.elapsedRealtimeNanos() - fboStartNs
        windowFboNs += fboNs
        windowFboCount++
        gpuDrawNs += fboNs
        pipelineNs += fboNs
        fboActive = true
      } else {
        fboActive = false
      }
      val pvDrawStartNs = SystemClock.elapsedRealtimeNanos()
      if (makeCurrent(sink.eglSurface)) {
        if (fboActive) {
          drawCopy2d(beautyFboTexture, sink.width, sink.height)
        } else {
          drawBeauty(input, uniforms, updatedTexMatrix, sink.width, sink.height)
        }
        val pvDrawEndNs = SystemClock.elapsedRealtimeNanos()
        val pvDrawNs = pvDrawEndNs - pvDrawStartNs
        windowPreviewDrawNs += pvDrawNs
        windowPreviewCount++
        gpuDrawNs += pvDrawNs
        if (!EGL14.eglSwapBuffers(eglDisplay, sink.eglSurface) && !loggedPreviewDrawFailure) {
          loggedPreviewDrawFailure = true
          Log.w("POPOPX_LIVE", "beauty_preview_swap_failed error=${EGL14.eglGetError()}")
        }
        val pvEndNs = SystemClock.elapsedRealtimeNanos()
        windowPreviewSwapNs += pvEndNs - pvDrawEndNs
        pipelineNs += pvEndNs - pvDrawStartNs
      } else if (!loggedPreviewDrawFailure) {
        loggedPreviewDrawFailure = true
        Log.w("POPOPX_LIVE", "beauty_preview_make_current_failed error=${EGL14.eglGetError()}")
        pipelineNs += SystemClock.elapsedRealtimeNanos() - pvDrawStartNs
      }

      val nowNs = SystemClock.elapsedRealtimeNanos()
      val arrivals = lastFrameArrivalNs
      val frameIntervalNs = if (arrivals != 0L) nowNs - arrivals else minFrameIntervalNs
      if (arrivals != 0L) {
        val interval = frameIntervalNs.coerceIn(1_000_000L, 200_000_000L)
        smoothedInputIntervalNs = (smoothedInputIntervalNs * 7 + interval) / 8
      }
      lastFrameArrivalNs = nowNs
      val highRateInput = smoothedInputIntervalNs < minFrameIntervalNs * 3L / 4L
      val encodeDue = !highRateInput || lastEncodedNs == 0L || nowNs - lastEncodedNs >= minFrameIntervalNs - 3_000_000L
      if (encodeDue) {
        val activeEncoder = ensureEncoder()
        if (activeEncoder != null) {
          drainCodecOutput(activeEncoder.codec, assembler, TAG_VIDEO, TAG_VIDEO_CONFIG) {
            onEncoderFrameReleased()
          }
          val worker = if (fenceSupported && fboActive && fboSlot >= 0) ensureEncodeWorker() else null
          val workerBusyNow = worker != null && encoderBusySlot >= 0
          val pendingUnreleased = workerBusyNow || pendingEncodedFrames > 0
          val pendingAgeNs = if (pendingUnreleased && lastEncodedSubmitNs > 0L) nowNs - lastEncodedSubmitNs else 0L
          val skipForBackpressure = workerBusyNow || PopopxLiveBeautyBackpressurePolicy.shouldSkipEncode(
            previousEncodeUnreleased = pendingUnreleased,
            frameIntervalNs = frameIntervalNs,
            pendingAgeNs = pendingAgeNs,
            pendingFrames = pendingEncodedFrames + if (workerBusyNow) 1 else 0,
            swapStalled = skipNextEncodeForBackpressure,
          )
          if (skipForBackpressure) {
            skipNextEncodeForBackpressure = false
            windowBackpressureSkips += 1
            deleteGpuFence(frameFence)
            frameFence = 0L
            drainCodecOutput(activeEncoder.codec, assembler, TAG_VIDEO, TAG_VIDEO_CONFIG) {
              onEncoderFrameReleased()
            }
          } else {
            val ptsUs = max(captureWallOffsetUs + nowNs / 1_000L, lastEncodedPtsUs + 1L)
            requestSyncFrameIfNeeded(activeEncoder, ptsUs)
            if (worker != null) {
              val fence = frameFence
              frameFence = 0L
              val jobId = nextEncodeJobId + 1L
              nextEncodeJobId = jobId
              activeEncodeJobId = jobId
              encoderBusySlot = fboSlot
              lastEncodedNs = nowNs
              lastEncodedPtsUs = ptsUs
              lastEncodedSubmitNs = nowNs
              val job = BeautyEncodeJob(
                jobId = jobId,
                generation = encodeGeneration,
                slot = fboSlot,
                texture = fboTextures[fboSlot],
                width = activeEncoder.width,
                height = activeEncoder.height,
                ptsUs = ptsUs,
                fence = fence,
                eglSurface = activeEncoder.eglSurface,
              )
              if (!worker.submit(job)) {
                deleteGpuFence(fence)
                if (activeEncodeJobId == jobId) {
                  activeEncodeJobId = 0L
                  if (encoderBusySlot == fboSlot) encoderBusySlot = -1
                }
              }
            } else {
              deleteGpuFence(frameFence)
              frameFence = 0L
              val encDrawStartNs = SystemClock.elapsedRealtimeNanos()
              var swapped = false
              if (makeCurrent(activeEncoder.eglSurface)) {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, activeEncoder.eglSurface, ptsUs * 1_000L)
                if (fboActive) {
                  drawCopy2d(beautyFboTexture, activeEncoder.width, activeEncoder.height)
                } else {
                  drawBeauty(input, uniforms, updatedTexMatrix, activeEncoder.width, activeEncoder.height)
                }
                val encDrawEndNs = SystemClock.elapsedRealtimeNanos()
                val encDrawNs = encDrawEndNs - encDrawStartNs
                windowEncoderDrawNs += encDrawNs
                windowEncoderCount++
                gpuDrawNs += encDrawNs
                swapped = EGL14.eglSwapBuffers(eglDisplay, activeEncoder.eglSurface)
                val encEndNs = SystemClock.elapsedRealtimeNanos()
                lastEncoderSwapElapsedNs = encEndNs - encDrawEndNs
                windowEncoderSwapNs += lastEncoderSwapElapsedNs
                pipelineNs += encEndNs - encDrawStartNs
              } else {
                if (!loggedEncoderSwapFailure) {
                  loggedEncoderSwapFailure = true
                  Log.w("POPOPX_LIVE", "beauty_encoder_make_current_failed error=${EGL14.eglGetError()}")
                }
                pipelineNs += SystemClock.elapsedRealtimeNanos() - encDrawStartNs
              }
              if (swapped) {
                lastEncodedNs = nowNs
                lastEncodedPtsUs = ptsUs
                lastEncodedSubmitNs = SystemClock.elapsedRealtimeNanos()
                encodedFramesTotal++
                pendingEncodedFrames += 1
                if (lastEncoderSwapElapsedNs >= ENCODER_SWAP_STALL_NS) {
                  skipNextEncodeForBackpressure = true
                }
              } else if (!loggedEncoderSwapFailure) {
                loggedEncoderSwapFailure = true
                Log.w("POPOPX_LIVE", "beauty_encoder_swap_failed error=${EGL14.eglGetError()}")
              }
              assembler.recordVideoFrame(swapped)
              drainCodecOutput(activeEncoder.codec, assembler, TAG_VIDEO, TAG_VIDEO_CONFIG) {
                onEncoderFrameReleased()
              }
            }
          }
        }
      }
      deleteGpuFence(frameFence)
    }
    framesTotal++
    windowFrames++
    if (pipelineNs > 0L) {
      val pipelineMs = pipelineNs / 1_000_000.0
      val gpuMs = gpuDrawNs / 1_000_000.0
      windowRenderSamples++
      windowPipelineSumMs += pipelineMs
      if (pipelineMs > windowPipelineMaxMs) windowPipelineMaxMs = pipelineMs
      windowGpuSumMs += gpuMs
      if (gpuMs > windowGpuMaxMs) windowGpuMaxMs = gpuMs
      if (gpuDrawNs > RENDER_BUDGET_NS) windowOver4Ms++
    }
    val nowMs = SystemClock.elapsedRealtime()
    if (windowStartedAtMs == 0L) windowStartedAtMs = nowMs
    if (nowMs - windowStartedAtMs >= STATS_WINDOW_MS) {
      val elapsedSec = (nowMs - windowStartedAtMs) / 1000.0
      val fps = if (elapsedSec > 0.0) windowFrames / elapsedSec else 0.0
      val pipelineAvgMs = if (windowRenderSamples > 0) windowPipelineSumMs / windowRenderSamples else 0.0
      val gpuAvgMs = if (windowRenderSamples > 0) windowGpuSumMs / windowRenderSamples else 0.0
      val pvDrawMs = if (windowPreviewCount > 0) windowPreviewDrawNs / (windowPreviewCount * 1_000_000.0) else 0.0
      val pvSwapMs = if (windowPreviewCount > 0) windowPreviewSwapNs / (windowPreviewCount * 1_000_000.0) else 0.0
      val encDrawMs = if (windowEncoderCount > 0) windowEncoderDrawNs / (windowEncoderCount * 1_000_000.0) else 0.0
      val encSwapMs = if (windowEncoderCount > 0) windowEncoderSwapNs / (windowEncoderCount * 1_000_000.0) else 0.0
      val fboMs = if (windowFboCount > 0) windowFboNs / (windowFboCount * 1_000_000.0) else 0.0
      Log.w(
        "POPOPX_LIVE",
        "beauty_stats frames=$framesTotal encoded=$encodedFramesTotal fps=${fmt(fps)} " +
          "gpu_draw_ms_avg=${fmt(gpuAvgMs)} gpu_draw_ms_max=${fmt(windowGpuMaxMs)} over4ms=$windowOver4Ms " +
          "pipeline_ms_avg=${fmt(pipelineAvgMs)} pipeline_ms_max=${fmt(windowPipelineMaxMs)} " +
          "fbo_ms=${fmt(fboMs)} pv_draw_ms=${fmt(pvDrawMs)} pv_swap_ms=${fmt(pvSwapMs)} " +
          "enc_draw_ms=${fmt(encDrawMs)} enc_swap_ms=${fmt(encSwapMs)} bp_skips=$windowBackpressureSkips " +
          "pending_enc=$pendingEncodedFrames smooth=${fmt(uniforms.uSmooth)} whiten=${fmt(uniforms.uWhiten)} " +
          "rosy=${fmt(uniforms.uRosy)} preview=${sink != null} encode=${encoder != null} " +
          "frame_ms=${fmt((nowNsDelta(frameStartNs)) / 1_000_000.0)}",
      )
      windowFrames = 0
      windowRenderSamples = 0
      windowPipelineSumMs = 0.0
      windowPipelineMaxMs = 0.0
      windowGpuSumMs = 0.0
      windowGpuMaxMs = 0.0
      windowOver4Ms = 0
      windowPreviewDrawNs = 0L
      windowPreviewSwapNs = 0L
      windowPreviewCount = 0L
      windowEncoderDrawNs = 0L
      windowEncoderSwapNs = 0L
      windowEncoderCount = 0L
      windowFboNs = 0L
      windowFboCount = 0L
      windowBackpressureSkips = 0L
      windowStartedAtMs = nowMs
    }
  }

  private fun nowNsDelta(startNs: Long): Long = max(0L, SystemClock.elapsedRealtimeNanos() - startNs)

  private fun onEncoderFrameReleased() {
    if (pendingEncodedFrames > 0) pendingEncodedFrames -= 1
  }

  private fun ensureFboTargets(width: Int, height: Int): Boolean {
    if (!fboEnabled) return false
    if (fboWidth == width && fboHeight == height && fboIds[0] != 0 && fboTextures[0] != 0) return true
    deleteFboTargets()
    val textures = IntArray(FBO_SLOTS)
    GLES20.glGenTextures(FBO_SLOTS, textures, 0)
    if (textures.any { it == 0 }) {
      runCatching { GLES20.glDeleteTextures(FBO_SLOTS, textures, 0) }
      Log.w("POPOPX_LIVE", "beauty_fbo_texture_failed error=${GLES20.glGetError()}")
      return false
    }
    for (texture in textures) {
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
      GLES20.glTexImage2D(
        GLES20.GL_TEXTURE_2D,
        0,
        GLES20.GL_RGBA,
        width,
        height,
        0,
        GLES20.GL_RGBA,
        GLES20.GL_UNSIGNED_BYTE,
        null,
      )
    }
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    val fbos = IntArray(FBO_SLOTS)
    GLES20.glGenFramebuffers(FBO_SLOTS, fbos, 0)
    if (fbos.any { it == 0 }) {
      runCatching { GLES20.glDeleteFramebuffers(FBO_SLOTS, fbos, 0) }
      runCatching { GLES20.glDeleteTextures(FBO_SLOTS, textures, 0) }
      Log.w("POPOPX_LIVE", "beauty_fbo_create_failed error=${GLES20.glGetError()}")
      return false
    }
    var complete = true
    for (slot in 0 until FBO_SLOTS) {
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbos[slot])
      GLES20.glFramebufferTexture2D(
        GLES20.GL_FRAMEBUFFER,
        GLES20.GL_COLOR_ATTACHMENT0,
        GLES20.GL_TEXTURE_2D,
        textures[slot],
        0,
      )
      val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
      if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
        complete = false
        Log.w("POPOPX_LIVE", "beauty_fbo_incomplete slot=$slot status=$status")
        break
      }
    }
    if (!complete) {
      runCatching { GLES20.glDeleteFramebuffers(FBO_SLOTS, fbos, 0) }
      runCatching { GLES20.glDeleteTextures(FBO_SLOTS, textures, 0) }
      return false
    }
    for (slot in 0 until FBO_SLOTS) {
      fboIds[slot] = fbos[slot]
      fboTextures[slot] = textures[slot]
    }
    beautyFboTexture = textures[0]
    fboWidth = width
    fboHeight = height
    Log.w("POPOPX_LIVE", "beauty_fbo_ready slots=$FBO_SLOTS size=${width}x$height")
    return true
  }

  private fun deleteFboTargets() {
    invalidateEncodeWorkerJobs()
    if (fboIds.any { it != 0 }) {
      runCatching { GLES20.glDeleteFramebuffers(FBO_SLOTS, fboIds, 0) }
    }
    if (fboTextures.any { it != 0 }) {
      runCatching { GLES20.glDeleteTextures(FBO_SLOTS, fboTextures, 0) }
    }
    fboIds.fill(0)
    fboTextures.fill(0)
    beautyFboTexture = 0
    fboWidth = 0
    fboHeight = 0
  }

  private fun drawCopy2d(
    sourceTexture: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    targetFbo: Int = 0,
  ) {
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
    GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    GLES20.glUseProgram(copy2dProgram)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sourceTexture)
    GLES20.glUniform1i(c2TextureLoc, 0)
    GLES20.glUniformMatrix4fv(c2TexMatrixLoc, 1, false, identityMatrix, 0)
    drawFullScreenQuad(c2PositionHandle, c2TexCoordHandle)
  }

  private fun drawFullScreenQuad(positionHandle: Int, texCoordHandle: Int) {
    drawQuad(positionHandle, texCoordHandle)
  }

  private fun drawBeauty(
    input: BeautyInput,
    uniforms: PopopxLiveBeautyUniforms,
    texMatrix: FloatArray,
    viewportWidth: Int,
    viewportHeight: Int,
    texelWidth: Int = input.width,
    texelHeight: Int = input.height,
  ) {
    GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    GLES20.glUseProgram(glProgram)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.textureId)
    GLES20.glUniform1i(uTextureLoc, 0)
    GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
    GLES20.glUniform2f(uTexelSizeLoc, 1f / texelWidth.coerceAtLeast(1), 1f / texelHeight.coerceAtLeast(1))
    GLES20.glUniform1f(uSmoothLoc, uniforms.uSmooth)
    GLES20.glUniform1f(uWhitenLoc, uniforms.uWhiten)
    GLES20.glUniform1f(uRosyLoc, uniforms.uRosy)
    drawQuad(positionHandle, texCoordHandle)
  }

  private fun requestSyncFrameIfNeeded(activeEncoder: BeautyVideoEncoder, ptsUs: Long) {
    if (nextSyncAtUs == Long.MIN_VALUE || ptsUs >= nextSyncAtUs) {
      val requested = runCatching {
        val params = Bundle()
        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        activeEncoder.codec.setParameters(params)
        true
      }.getOrDefault(false)
      if (!requested && !loggedSyncFailure) {
        loggedSyncFailure = true
        Log.w("POPOPX_LIVE", "beauty_sync_request_failed pts_us=$ptsUs")
      }
      nextSyncAtUs = ptsUs + segmentDurationUs
    }
  }

  private fun ensureEncoder(): BeautyVideoEncoder? {
    val sink = previewSink ?: return null
    if (sink.closed) return null
    if (encoderUnavailable) return null
    val sizeKey = (sink.width.toLong() shl 32) or (sink.height.toLong() and 0xFFFFFFFFL)
    if (encoder != null && encoderSizeKey == sizeKey) return encoder
    encoder?.let { finishEncoder(it) }
    encoderSizeKey = sizeKey
    val (encWidth, encHeight) = scaleToPreset(sink.width, sink.height, shortEdge)
    if (encWidth < 16 || encHeight < 16) {
      encoderUnavailable = true
      Log.w("POPOPX_LIVE", "beauty_encoder_invalid_size=${encWidth}x$encHeight source=${sink.width}x${sink.height}")
      return null
    }
    val created = createSurfaceVideoEncoder(
      preferred = preferredCodec,
      width = encWidth,
      height = encHeight,
      bitrateBps = targetBitrateBps,
      frameRate = frameRate.coerceIn(1, BEAUTY_MAX_FRAME_RATE),
      assembler = assembler,
      display = eglDisplay,
      config = eglConfig ?: return null,
    )
    if (created == null) {
      encoderUnavailable = true
      Log.w("POPOPX_LIVE", "beauty_encoder_none size=${encWidth}x$encHeight bitrate=$targetBitrateBps")
      return null
    }
    encoder = created
    encodeGeneration += 1L
    encodeWorker?.allowedGeneration = encodeGeneration
    encoderBusySlot = -1
    activeEncodeJobId = 0L
    lastEncodedNs = 0L
    pendingEncodedFrames = 0
    lastEncodedSubmitNs = 0L
    lastEncoderSwapElapsedNs = 0L
    skipNextEncodeForBackpressure = false
    nextSyncAtUs = Long.MIN_VALUE
    Log.w("POPOPX_LIVE", "beauty_encoder_ready size=${created.width}x${created.height} mime=${created.mime}")
    return created
  }

  private fun ensureEncodeWorker(): BeautyEncodeWorker? {
    if (encodeWorkerUnavailable) return null
    encodeWorker?.let { return if (it.isReady) it else null }
    val worker = runCatching {
      BeautyEncodeWorker(
        display = eglDisplay,
        config = eglConfig ?: return@runCatching null,
        sharedContext = eglContext,
        mainHandler = handler,
        initialGeneration = encodeGeneration,
        onResult = { jobId, generation, slot, swapped, drawNs, swapNs ->
          onEncodeJobDone(jobId, generation, slot, swapped, drawNs, swapNs)
        },
      )
    }.getOrNull()
    if (worker == null || !worker.isReady) {
      worker?.shutdownBlocking()
      encodeWorkerUnavailable = true
      if (!loggedWorkerUnavailable) {
        loggedWorkerUnavailable = true
        Log.w("POPOPX_LIVE", "beauty_encode_worker_unavailable fallback=sync")
      }
      return null
    }
    encodeWorker = worker
    Log.w("POPOPX_LIVE", "beauty_encode_worker_started generation=$encodeGeneration")
    return worker
  }

  private fun invalidateEncodeWorkerJobs() {
    val worker = encodeWorker
    encodeGeneration += 1L
    if (worker != null) worker.allowedGeneration = encodeGeneration
    val hadActive = encoderBusySlot >= 0 || activeEncodeJobId != 0L
    if (hadActive && worker != null) worker.barrierBlocking()
    encoderBusySlot = -1
    activeEncodeJobId = 0L
  }

  private fun onEncodeJobDone(
    jobId: Long,
    generation: Long,
    slot: Int,
    swapped: Boolean,
    drawNs: Long,
    swapNs: Long,
  ) {
    if (cleanedUp) return
    if (generation != encodeGeneration || jobId != activeEncodeJobId) return
    if (encoderBusySlot == slot) encoderBusySlot = -1
    activeEncodeJobId = 0L
    val activeEncoder = encoder
    if (activeEncoder == null) return
    if (swapped) {
      windowEncoderDrawNs += drawNs
      windowEncoderSwapNs += swapNs
      windowEncoderCount++
      lastEncoderSwapElapsedNs = swapNs
      encodedFramesTotal++
      pendingEncodedFrames += 1
      if (swapNs >= ENCODER_SWAP_STALL_NS) skipNextEncodeForBackpressure = true
    } else if (!loggedEncoderSwapFailure) {
      loggedEncoderSwapFailure = true
      Log.w("POPOPX_LIVE", "beauty_encode_worker_swap_failed error=${EGL14.eglGetError()}")
    }
    assembler.recordVideoFrame(swapped)
    drainCodecOutput(activeEncoder.codec, assembler, TAG_VIDEO, TAG_VIDEO_CONFIG) {
      onEncoderFrameReleased()
    }
  }

  private fun finishEncoder(active: BeautyVideoEncoder) {
    if (encoder === active) encoder = null
    invalidateEncodeWorkerJobs()
    encodeWorker?.releaseCurrentBlocking()
    if (glReady) {
      runCatching {
        forceMakeCurrent(pbufferSurface)
        if (active.eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, active.eglSurface)
      }
      swapIntervalApplied.remove(active.eglSurface)
    }
    encoderBusySlot = -1
    activeEncodeJobId = 0L
    pendingEncodedFrames = 0
    val signaled = runCatching {
      active.codec.signalEndOfInputStream()
      true
    }.getOrDefault(false)
    if (signaled) {
      val deadline = SystemClock.elapsedRealtime() + 800L
      while (SystemClock.elapsedRealtime() < deadline) {
        if (drainCodecOutput(active.codec, assembler, TAG_VIDEO, TAG_VIDEO_CONFIG) { onEncoderFrameReleased() }) break
        runCatching { Thread.sleep(2L) }
      }
    }
    runCatching { active.codec.stop() }
    runCatching { active.codec.release() }
    runCatching { active.inputSurface.release() }
    Log.w("POPOPX_LIVE", "beauty_encoder_stopped size=${active.width}x${active.height} signaled=$signaled")
  }

  private fun closePreviewSinkFor(output: SurfaceOutput) {
    val sink = previewSink
    if (sink != null && sink.output === output) {
      closePreviewSink(sink)
    }
  }

  private fun closePreviewSink(sink: BeautyPreviewSink) {
    if (sink.closed) return
    sink.closed = true
    if (previewSink === sink) previewSink = null
    if (glReady) {
      runCatching {
        forceMakeCurrent(pbufferSurface)
        if (sink.eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, sink.eglSurface)
      }
      swapIntervalApplied.remove(sink.eglSurface)
      if (currentEglSurface == sink.eglSurface) currentEglSurface = EGL14.EGL_NO_SURFACE
    }
    if (!sink.outputClosed) {
      sink.outputClosed = true
      runCatching { sink.output.close() }
    }
  }

  private fun closeOutputOnly(output: SurfaceOutput) {
    runCatching { output.close() }
  }

  private fun releaseInputResources(input: BeautyInput) {
    val first = synchronized(input) {
      if (input.released) false else {
        input.released = true
        true
      }
    }
    if (!first) return
    runCatching { input.surfaceTexture.setOnFrameAvailableListener(null) }
    if (currentInput === input) currentInput = null
    pendingInputs.remove(input)
    if (glReady && input.textureId != 0) {
      runCatching { GLES20.glDeleteTextures(1, intArrayOf(input.textureId), 0) }
      input.textureId = 0
    }
    runCatching { input.surface.release() }
    runCatching { input.surfaceTexture.release() }
  }

  private fun fail(reason: String) {
    if (failed) return
    failed = true
    Log.w("POPOPX_LIVE", reason)
  }

  private fun cleanupGlThread() {
    if (cleanedUp) return
    cleanedUp = true
    if (glReady) {
      runCatching { forceMakeCurrent(pbufferSurface) }
    }
    currentInput = null
    pendingInputs.toList().forEach { input ->
      runCatching { input.surfaceTexture.setOnFrameAvailableListener(null) }
      runCatching { input.request.invalidate() }
      releaseInputResources(input)
    }
    pendingInputs.clear()
    previewSink?.let { closePreviewSink(it) }
    encoder?.let { finishEncoder(it) }
    if (glReady) {
      runCatching { forceMakeCurrent(pbufferSurface) }
      deleteFboTargets()
    }
    deleteQuadBuffers()
    encodeWorker?.shutdownBlocking()
    encodeWorker = null
    if (copy2dProgram != 0) {
      runCatching { GLES20.glDeleteProgram(copy2dProgram) }
      copy2dProgram = 0
    }
    if (glProgram != 0) {
      runCatching { GLES20.glDeleteProgram(glProgram) }
      glProgram = 0
    }
    teardownEglOnly()
    runCatching { handlerThread.quitSafely() }
    Log.w("POPOPX_LIVE", "beauty_processor_released frames=$framesTotal encoded=$encodedFramesTotal")
  }

  private fun teardownEglOnly() {
    encodeWorker?.shutdownBlocking()
    encodeWorker = null
    val display = eglDisplay
    if (display != EGL14.EGL_NO_DISPLAY) {
      if (
        (quadPositionVbo != 0 || quadTexCoordVbo != 0) &&
        eglContext != EGL14.EGL_NO_CONTEXT &&
        pbufferSurface != EGL14.EGL_NO_SURFACE
      ) {
        runCatching {
          EGL14.eglMakeCurrent(display, pbufferSurface, pbufferSurface, eglContext)
          deleteQuadBuffers()
        }
      }
      deleteQuadBuffers()
      runCatching { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
      if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
        runCatching { EGL14.eglDestroySurface(display, pbufferSurface) }
      }
      if (eglContext != EGL14.EGL_NO_CONTEXT) {
        runCatching { EGL14.eglDestroyContext(display, eglContext) }
      }
      runCatching { EGL14.eglTerminate(display) }
    }
    eglDisplay = EGL14.EGL_NO_DISPLAY
    eglContext = EGL14.EGL_NO_CONTEXT
    eglConfig = null
    pbufferSurface = EGL14.EGL_NO_SURFACE
    currentEglSurface = EGL14.EGL_NO_SURFACE
    swapIntervalApplied.clear()
    fboIds.fill(0)
    fboTextures.fill(0)
    beautyFboTexture = 0
    fboWidth = 0
    fboHeight = 0
    encoderBusySlot = -1
    activeEncodeJobId = 0L
    glReady = false
    fboEnabled = false
    fenceSupported = false
  }

  private class BeautyInput(
    val request: SurfaceRequest,
    var textureId: Int,
    val surfaceTexture: SurfaceTexture,
    val surface: Surface,
    val width: Int,
    val height: Int,
  ) {
    @Volatile var released: Boolean = false
  }

  private class BeautyPreviewSink(
    val output: SurfaceOutput,
    val eglSurface: EGLSurface,
    val width: Int,
    val height: Int,
  ) {
    var closed = false
    var outputClosed = false
  }


  private companion object {
    const val EGL_OPENGL_ES2_BIT = 4
    const val ATTRIB_POSITION_INDEX = 0
    const val ATTRIB_TEX_COORD_INDEX = 1
    const val FBO_SLOTS = 2
    const val RENDER_BUDGET_NS = 4_000_000L
    const val ENCODER_SWAP_STALL_NS = 4_000_000L
    const val STATS_WINDOW_MS = 2_000L
    val QUAD_POSITIONS = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    val QUAD_TEX_COORDS = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
  }
}

private const val BEAUTY_MIN_BITRATE_BPS = 200_000
private const val BEAUTY_MAX_BITRATE_BPS = 12_000_000
private const val BEAUTY_MAX_FRAME_RATE = 30

private data class BeautyEncodeJob(
  val jobId: Long,
  val generation: Long,
  val slot: Int,
  val texture: Int,
  val width: Int,
  val height: Int,
  val ptsUs: Long,
  val fence: Long,
  val eglSurface: EGLSurface,
)

private class BeautyEncodeWorker(
  private val display: EGLDisplay,
  private val config: EGLConfig,
  private val sharedContext: EGLContext,
  private val mainHandler: Handler,
  initialGeneration: Long,
  private val onResult: (Long, Long, Int, Boolean, Long, Long) -> Unit,
) {
  @Volatile var allowedGeneration: Long = initialGeneration
  @Volatile private var ready = false
  @Volatile private var stopping = false
  private var workerContext: EGLContext = EGL14.EGL_NO_CONTEXT
  private var workerPbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
  private var currentSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var program = 0
  private var positionHandle = -1
  private var texCoordHandle = -1
  private var textureLoc = -1
  private var texMatrixLoc = -1
  private var loggedFailure = false
  private val swapIntervalApplied: MutableSet<EGLSurface> =
    java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
  private val positionBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
    .order(ByteOrder.nativeOrder())
    .asFloatBuffer()
    .apply {
      put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
      position(0)
    }
  private val texCoordBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
    .order(ByteOrder.nativeOrder())
    .asFloatBuffer()
    .apply {
      put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
      position(0)
    }
  private var positionVbo = 0
  private var texCoordVbo = 0
  private val identityMatrix = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
  private val thread = object : HandlerThread("PopopxBeautyEncode") {
    override fun onLooperPrepared() {
      runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
    }
  }
  private val handler: Handler
  private val initLatch = CountDownLatch(1)

  val isReady: Boolean get() = ready

  init {
    thread.start()
    handler = Handler(thread.looper)
    val ok = runCatching {
      val posted = handler.post {
        try {
          initOnWorker()
        } finally {
          initLatch.countDown()
        }
      }
      posted && initLatch.await(2_000L, TimeUnit.MILLISECONDS) && ready
    }.getOrDefault(false)
    if (!ok) {
      stopping = true
      ready = false
      runCatching { handler.post { teardownWorkerGl() } }
      runCatching { thread.quitSafely() }
    }
  }

  fun submit(job: BeautyEncodeJob): Boolean {
    if (!ready || stopping) return false
    return runCatching { handler.post { handleJob(job) } }.getOrDefault(false)
  }

  fun barrierBlocking(timeoutMs: Long = 2_000L) {
    if (!ready || stopping) return
    if (Thread.currentThread() === thread) return
    val latch = CountDownLatch(1)
    val posted = runCatching { handler.post { latch.countDown() } }.getOrDefault(false)
    if (!posted) return
    if (!runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
      Log.w("POPOPX_LIVE", "beauty_encode_worker_barrier_timeout")
    }
  }

  fun releaseCurrentBlocking(timeoutMs: Long = 1_500L) {
    if (!ready || stopping) return
    if (Thread.currentThread() === thread) {
      releaseCurrentOnWorker()
      return
    }
    val latch = CountDownLatch(1)
    val posted = runCatching {
      handler.post {
        releaseCurrentOnWorker()
        latch.countDown()
      }
    }.getOrDefault(false)
    if (posted) runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
  }

  fun shutdownBlocking(timeoutMs: Long = 1_500L) {
    if (stopping && !thread.isAlive) return
    val wasReady = ready
    stopping = true
    ready = false
    if (wasReady && Thread.currentThread() !== thread) {
      val latch = CountDownLatch(1)
      val posted = runCatching {
        handler.post {
          teardownWorkerGl()
          latch.countDown()
        }
      }.getOrDefault(false)
      if (posted) runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }
    runCatching { thread.quitSafely() }
    if (Thread.currentThread() !== thread) runCatching { thread.join(500L) }
  }

  private fun initOnWorker() {
    try {
      val context = createWorkerContext() ?: throw IllegalStateException("context")
      workerContext = context
      val pbuffer = EGL14.eglCreatePbufferSurface(
        display,
        config,
        intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
        0,
      )
      if (pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE) throw IllegalStateException("pbuffer")
      workerPbuffer = pbuffer
      if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) throw IllegalStateException("make_current")
      currentSurface = pbuffer
      if (!initCopyProgram()) throw IllegalStateException("program")
      ready = true
      Log.w("POPOPX_LIVE", "beauty_encode_worker_ready thread=${Thread.currentThread().name}")
    } catch (t: Throwable) {
      Log.w("POPOPX_LIVE", "beauty_encode_worker_init_failed error=${t::class.simpleName} message=${t.message}")
      teardownWorkerGl()
      ready = false
    }
  }

  private fun createWorkerContext(): EGLContext? {
    for (version in intArrayOf(3, 2)) {
      val context = EGL14.eglCreateContext(
        display,
        config,
        sharedContext,
        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, version, EGL14.EGL_NONE),
        0,
      )
      if (context != null && context != EGL14.EGL_NO_CONTEXT) return context
    }
    return null
  }

  private fun initCopyProgram(): Boolean {
    val vertex = compileShader(GLES20.GL_VERTEX_SHADER, PopopxLiveBeautyShader.VERTEX_SOURCE)
    if (vertex == 0) return false
    val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, PopopxLiveBeautyShader.COPY_FRAGMENT_SOURCE)
    if (fragment == 0) {
      runCatching { GLES20.glDeleteShader(vertex) }
      return false
    }
    val linked = GLES20.glCreateProgram()
    if (linked == 0) {
      runCatching { GLES20.glDeleteShader(vertex) }
      runCatching { GLES20.glDeleteShader(fragment) }
      return false
    }
    GLES20.glAttachShader(linked, vertex)
    GLES20.glAttachShader(linked, fragment)
    GLES20.glBindAttribLocation(linked, 0, PopopxLiveBeautyShader.ATTRIB_POSITION)
    GLES20.glBindAttribLocation(linked, 1, PopopxLiveBeautyShader.ATTRIB_TEX_COORD)
    GLES20.glLinkProgram(linked)
    val status = IntArray(1)
    GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, status, 0)
    runCatching { GLES20.glDeleteShader(vertex) }
    runCatching { GLES20.glDeleteShader(fragment) }
    if (status[0] == 0) {
      Log.w("POPOPX_LIVE", "beauty_encode_worker_link_failed log=${GLES20.glGetProgramInfoLog(linked)}")
      runCatching { GLES20.glDeleteProgram(linked) }
      return false
    }
    program = linked
    positionHandle = GLES20.glGetAttribLocation(linked, PopopxLiveBeautyShader.ATTRIB_POSITION)
    texCoordHandle = GLES20.glGetAttribLocation(linked, PopopxLiveBeautyShader.ATTRIB_TEX_COORD)
    textureLoc = GLES20.glGetUniformLocation(linked, PopopxLiveBeautyShader.UNIFORM_TEXTURE)
    texMatrixLoc = GLES20.glGetUniformLocation(linked, PopopxLiveBeautyShader.UNIFORM_TEX_MATRIX)
    if (positionHandle < 0 || texCoordHandle < 0 || textureLoc < 0 || texMatrixLoc < 0) return false
    initQuadBuffers()
    return true
  }

  private fun initQuadBuffers() {
    if (positionVbo != 0 && texCoordVbo != 0) return
    runCatching { while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {} }
    val ids = IntArray(2)
    GLES20.glGenBuffers(2, ids, 0)
    if (ids[0] == 0 || ids[1] == 0) {
      if (ids[0] != 0 || ids[1] != 0) runCatching { GLES20.glDeleteBuffers(2, ids, 0) }
      Log.w("POPOPX_LIVE", "beauty_encode_worker_vbo_unavailable fallback_cpu=1")
      return
    }
    positionVbo = ids[0]
    texCoordVbo = ids[1]
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, positionVbo)
    positionBuffer.position(0)
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 8 * 4, positionBuffer, GLES20.GL_STATIC_DRAW)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, texCoordVbo)
    texCoordBuffer.position(0)
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 8 * 4, texCoordBuffer, GLES20.GL_STATIC_DRAW)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    val err = GLES20.glGetError()
    if (err != GLES20.GL_NO_ERROR) {
      Log.w("POPOPX_LIVE", "beauty_encode_worker_vbo_failed error=$err fallback_cpu=1")
      deleteQuadBuffers()
    }
  }

  private fun deleteQuadBuffers() {
    if (positionVbo == 0 && texCoordVbo == 0) return
    val ids = intArrayOf(positionVbo, texCoordVbo)
    runCatching { GLES20.glDeleteBuffers(2, ids, 0) }
    positionVbo = 0
    texCoordVbo = 0
  }

  private fun compileShader(type: Int, source: String): Int {
    val shader = GLES20.glCreateShader(type)
    if (shader == 0) return 0
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] == 0) {
      Log.w("POPOPX_LIVE", "beauty_encode_worker_shader_failed log=${GLES20.glGetShaderInfoLog(shader)}")
      runCatching { GLES20.glDeleteShader(shader) }
      return 0
    }
    return shader
  }

  private fun handleJob(job: BeautyEncodeJob) {
    var fence = job.fence
    if (stopping || job.generation != allowedGeneration) {
      releaseFence(fence)
      return
    }
    var swapped = false
    var drawNs = 0L
    var swapNs = 0L
    try {
      if (!EGL14.eglMakeCurrent(display, job.eglSurface, job.eglSurface, workerContext)) {
        if (!loggedFailure) {
          loggedFailure = true
          Log.w("POPOPX_LIVE", "beauty_encode_worker_make_current_failed error=${EGL14.eglGetError()}")
        }
      } else {
        currentSurface = job.eglSurface
        if (swapIntervalApplied.add(job.eglSurface)) {
          runCatching { EGL14.eglSwapInterval(display, 0) }
        }
        if (fence != 0L) {
          runCatching { GLES30.glWaitSync(fence, 0, GLES30.GL_TIMEOUT_IGNORED) }
          runCatching { GLES30.glDeleteSync(fence) }
          fence = 0L
        }
        if (stopping || job.generation != allowedGeneration) return
        EGLExt.eglPresentationTimeANDROID(display, job.eglSurface, job.ptsUs * 1_000L)
        val drawStartNs = SystemClock.elapsedRealtimeNanos()
        drawCopy(job.texture, job.width, job.height)
        val drawEndNs = SystemClock.elapsedRealtimeNanos()
        drawNs = drawEndNs - drawStartNs
        swapped = EGL14.eglSwapBuffers(display, job.eglSurface)
        val swapEndNs = SystemClock.elapsedRealtimeNanos()
        swapNs = swapEndNs - drawEndNs
        if (!swapped && !loggedFailure) {
          loggedFailure = true
          Log.w("POPOPX_LIVE", "beauty_encode_worker_swap_failed_on_worker error=${EGL14.eglGetError()}")
        }
      }
    } catch (t: Throwable) {
      if (!loggedFailure) {
        loggedFailure = true
        Log.w("POPOPX_LIVE", "beauty_encode_worker_error error=${t::class.simpleName}")
      }
    } finally {
      releaseFence(fence)
    }
    if (!stopping && job.generation == allowedGeneration) {
      mainHandler.post { onResult(job.jobId, job.generation, job.slot, swapped, drawNs, swapNs) }
    }
  }

  private fun releaseFence(fence: Long) {
    if (fence == 0L) return
    runCatching { GLES30.glDeleteSync(fence) }
  }

  private fun drawCopy(texture: Int, width: Int, height: Int) {
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    GLES20.glViewport(0, 0, width, height)
    GLES20.glUseProgram(program)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
    GLES20.glUniform1i(textureLoc, 0)
    GLES20.glUniformMatrix4fv(texMatrixLoc, 1, false, identityMatrix, 0)
    val useVbo = positionVbo != 0 && texCoordVbo != 0
    if (useVbo) {
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, positionVbo)
      GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, 0)
      GLES20.glEnableVertexAttribArray(positionHandle)
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, texCoordVbo)
      GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, 0)
      GLES20.glEnableVertexAttribArray(texCoordHandle)
    } else {
      positionBuffer.position(0)
      GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
      GLES20.glEnableVertexAttribArray(positionHandle)
      texCoordBuffer.position(0)
      GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
      GLES20.glEnableVertexAttribArray(texCoordHandle)
    }
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    GLES20.glDisableVertexAttribArray(positionHandle)
    GLES20.glDisableVertexAttribArray(texCoordHandle)
    if (useVbo) GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
  }

  private fun releaseCurrentOnWorker() {
    if (workerContext == EGL14.EGL_NO_CONTEXT || workerPbuffer == EGL14.EGL_NO_SURFACE) return
    runCatching { EGL14.eglMakeCurrent(display, workerPbuffer, workerPbuffer, workerContext) }
    currentSurface = workerPbuffer
  }

  private fun teardownWorkerGl() {
    if (workerContext != EGL14.EGL_NO_CONTEXT && workerPbuffer != EGL14.EGL_NO_SURFACE) {
      runCatching { EGL14.eglMakeCurrent(display, workerPbuffer, workerPbuffer, workerContext) }
    }
    deleteQuadBuffers()
    if (program != 0) {
      runCatching { GLES20.glDeleteProgram(program) }
      program = 0
    }
    if (workerContext != EGL14.EGL_NO_CONTEXT) {
      runCatching { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
      if (workerPbuffer != EGL14.EGL_NO_SURFACE) {
        runCatching { EGL14.eglDestroySurface(display, workerPbuffer) }
      }
      runCatching { EGL14.eglDestroyContext(display, workerContext) }
    } else if (workerPbuffer != EGL14.EGL_NO_SURFACE) {
      runCatching { EGL14.eglDestroySurface(display, workerPbuffer) }
    }
    workerPbuffer = EGL14.EGL_NO_SURFACE
    workerContext = EGL14.EGL_NO_CONTEXT
    currentSurface = EGL14.EGL_NO_SURFACE
  }
}

internal class BeautyVideoEncoder(
  val codec: MediaCodec,
  val inputSurface: Surface,
  val eglSurface: EGLSurface,
  val width: Int,
  val height: Int,
  val mime: String,
  val name: String,
  initialBitrateBps: Int,
) {
  private var appliedBitrateBps = initialBitrateBps

  fun updateTargetBitrate(bitrateBps: Int) {
    val clean = bitrateBps.coerceIn(BEAUTY_MIN_BITRATE_BPS, BEAUTY_MAX_BITRATE_BPS)
    if (clean == appliedBitrateBps) return
    appliedBitrateBps = clean
    runCatching {
      val params = Bundle()
      params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clean)
      codec.setParameters(params)
    }
  }
}

private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)
private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)

private fun createSurfaceVideoEncoder(
  preferred: PopopxVideoCodec,
  width: Int,
  height: Int,
  bitrateBps: Int,
  frameRate: Int,
  assembler: PopopxLiveSegmentAssembler,
  display: EGLDisplay,
  config: EGLConfig,
): BeautyVideoEncoder? {
  val spec = PopopxHardwareEncodeSpec(
    videoCodec = preferred,
    audioCodec = PopopxAudioCodec.AAC_LC,
    width = width,
    height = height,
    bitrateBps = bitrateBps.coerceIn(200_000, 12_000_000),
    frameRate = frameRate.coerceIn(1, 30),
    gopSeconds = LIVE_GOP_SECONDS,
    audioBitrateBps = LIVE_AUDIO_BITRATE_BPS,
    audioSampleRateHz = LIVE_AUDIO_SAMPLE_RATE,
    audioChannelCount = LIVE_AUDIO_CHANNELS,
  )
  if (!spec.isValid()) {
    Log.w("POPOPX_LIVE", "beauty_encoder_spec_invalid size=${width}x$height bitrate=$bitrateBps fps=$frameRate")
    return null
  }
  val codecOrder = if (preferred == PopopxVideoCodec.HEVC) {
    listOf(PopopxVideoCodec.HEVC, PopopxVideoCodec.H264)
  } else {
    listOf(PopopxVideoCodec.H264, PopopxVideoCodec.HEVC)
  }
  val infos = codecInfos()
  for (option in codecOrder) {
    val matching = infos.filter { info ->
      info.isEncoder && info.supportedTypes.any { it.equals(option.mimeType, ignoreCase = true) }
    }
    val ordered = matching.filter { isHardwareCodec(it) } + matching.filterNot { isHardwareCodec(it) }
    if (ordered.isEmpty()) {
      Log.w("POPOPX_LIVE", "beauty_encoder_no_codec mime=${option.mimeType} codecs=${infos.size}")
    }
    for (info in ordered) {
      val caps = runCatching { info.getCapabilitiesForType(option.mimeType) }.getOrNull()
      val formats = caps?.colorFormats?.toList() ?: emptyList()
      if (!formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) {
        Log.w("POPOPX_LIVE", "beauty_encoder_no_surface name=${info.name} mime=${option.mimeType} formats=$formats")
        continue
      }
      val cbrSupported = runCatching {
        caps?.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
      }.getOrDefault(false)
      val codec = runCatching { MediaCodec.createByCodecName(info.name) }.getOrNull() ?: continue
      var inputSurface: Surface? = null
      var started = false
      try {
        val format = MediaFormat.createVideoFormat(option.mimeType, width, height).apply {
          setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
          setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
          setInteger(MediaFormat.KEY_FRAME_RATE, spec.frameRate)
          setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.gopSeconds)
          setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
          if (cbrSupported) {
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
          }
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        started = true
      } catch (t: Throwable) {
        Log.w("POPOPX_LIVE", "beauty_encoder_start_failed name=${info.name} error=${t::class.simpleName}")
      }
      if (!started || inputSurface == null) {
        runCatching { inputSurface?.release() }
        runCatching { codec.release() }
        continue
      }
      val eglSurface = runCatching {
        EGL14.eglCreateWindowSurface(display, config, inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
      }.getOrNull()
      if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
        Log.w("POPOPX_LIVE", "beauty_encoder_egl_failed name=${info.name} error=${EGL14.eglGetError()}")
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
        continue
      }
      Log.w(
        "POPOPX_LIVE",
        "video_encoder_selected name=${info.name} mime=${option.mimeType} color=surface " +
          "size=${width}x$height bitrate=${spec.bitrateBps} fps=${spec.frameRate} cbr=${if (cbrSupported) 1 else 0}",
      )
      return BeautyVideoEncoder(
        codec = codec,
        inputSurface = inputSurface,
        eglSurface = eglSurface,
        width = width,
        height = height,
        mime = option.mimeType,
        name = info.name,
        initialBitrateBps = spec.bitrateBps,
      )
    }
  }
  val fallback = runCatching {
    val codec = MediaCodec.createEncoderByType(PopopxVideoCodec.H264.mimeType)
    val format = MediaFormat.createVideoFormat(PopopxVideoCodec.H264.mimeType, width, height).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
      setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
      setInteger(MediaFormat.KEY_FRAME_RATE, spec.frameRate)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.gopSeconds)
      setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
    }
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    val surface = codec.createInputSurface()
    codec.start()
    val eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
    if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
      runCatching { codec.stop() }
      runCatching { codec.release() }
      runCatching { surface.release() }
      null
    } else {
      Log.w("POPOPX_LIVE", "video_encoder_selected name=platform mime=${PopopxVideoCodec.H264.mimeType} color=surface size=${width}x$height bitrate=${spec.bitrateBps}")
      BeautyVideoEncoder(
        codec = codec,
        inputSurface = surface,
        eglSurface = eglSurface,
        width = width,
        height = height,
        mime = PopopxVideoCodec.H264.mimeType,
        name = "platform",
        initialBitrateBps = spec.bitrateBps,
      )
    }
  }.getOrNull()
  return fallback
}

internal class LiveBeautyCameraEffect(
  executor: Executor,
  processor: SurfaceProcessor,
  errorListener: Consumer<Throwable>,
) : CameraEffect(CameraEffect.PREVIEW, executor, processor, errorListener)
