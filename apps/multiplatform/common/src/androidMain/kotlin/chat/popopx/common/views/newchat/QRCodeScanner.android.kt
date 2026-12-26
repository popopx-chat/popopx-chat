package chat.popopx.common.views.newchat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import boofcv.abst.fiducial.QrCodeDetector
import boofcv.alg.color.ColorFormat
import boofcv.android.ConvertCameraImage
import boofcv.factory.fiducial.FactoryFiducial
import boofcv.struct.image.GrayU8
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.showToast
import chat.popopx.common.secure.PopopxGlareDetector
import chat.popopx.common.secure.popopxReadLumaPlane
import chat.popopx.common.ui.components.POPOPX_ASYNC_ACTION_TIMEOUT_MS
import chat.popopx.common.ui.theme.DEFAULT_PADDING_HALF
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassMaterial
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import com.google.common.util.concurrent.ListenableFuture
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

// Adapted from learntodroid - https://gist.github.com/learntodroid/8f839be0b29d0378f843af70607bd7f5

/** 4 glare judgements per second: enough to catch a lamp swing, cheap enough beside the QR pass. */
private const val GLARE_INTERVAL_MS = 250L

private enum class QrScanOutcome { Success, Refused, TimedOut, Failed }

/**
 * One scan session: the atomic admission lock, the scan-session token that invalidates a callback
 * after the scanner is dismissed or re-armed, the rejected code still filling the viewfinder, and
 * the currently attached camera analysis used to pause and resume frame handling.
 */
private class QrScanRuntime {
  val isProcessing = AtomicBoolean(false)
  val rejectedCode = AtomicReference<String?>(null)
  val session = AtomicLong(0L)

  @Volatile var analysis: ImageAnalysis? = null

  @Volatile var resumeAnalyzer: (() -> Unit)? = null
}

@Composable
actual fun QRCodeScanner(
  showQRCodeScanner: MutableState<Boolean>,
  padding: PaddingValues,
  showFailureAlert: Boolean,
  onBarcode: suspend (String) -> Boolean,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val scope = rememberCoroutineScope()
  val currentOnBarcode by rememberUpdatedState(onBarcode)
  val currentShowFailureAlert by rememberUpdatedState(showFailureAlert)
  val runtime = remember { QrScanRuntime() }
  var processing by remember { mutableStateOf(false) }
  val previewView = remember { mutableStateOf<PreviewView?>(null) }
  val cameraExecutor = remember {
    Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "popopx-qr-scanner") }
  }

  val cameraProviderFuture by produceState<ListenableFuture<ProcessCameraProvider>?>(initialValue = null) {
    value = runCatching { ProcessCameraProvider.getInstance(context) }.getOrNull()
  }
  val cameraProvider by produceState<ProcessCameraProvider?>(initialValue = null, cameraProviderFuture) {
    val future = cameraProviderFuture ?: return@produceState
    value = suspendCancellableCoroutine { continuation ->
      future.addListener({
        if (continuation.isActive) {
          continuation.resume(runCatching { future.get() }.getOrNull())
        }
      }, ContextCompat.getMainExecutor(context))
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      runtime.session.incrementAndGet()
      runtime.isProcessing.set(false)
      runtime.rejectedCode.set(null)
      runtime.resumeAnalyzer = null
      runtime.analysis = null
      cameraExecutor.shutdown()
    }
  }

  // Closing or reopening the scanner is a new scan session: release a spent lock and forget the
  // code that failed in the previous session. A false transition also invalidates a late callback.
  LaunchedEffect(showQRCodeScanner.value) {
    runtime.session.incrementAndGet()
    runtime.isProcessing.set(false)
    runtime.rejectedCode.set(null)
    runtime.resumeAnalyzer = null
    runtime.analysis = null
    processing = false
  }

  suspend fun processScannedCode(code: String, sessionAtDetection: Long) {
    if (runtime.session.get() != sessionAtDetection) return
    processing = true
    var outcome = QrScanOutcome.Failed
    try {
      val result = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
        currentOnBarcode(code)
      }
      outcome = when (result) {
        null -> QrScanOutcome.TimedOut
        true -> QrScanOutcome.Success
        false -> QrScanOutcome.Refused
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Throwable) {
      Log.w(TAG, "QRCodeScanner parse failed: ${error.localizedMessage}")
      outcome = QrScanOutcome.Failed
    }
    if (runtime.session.get() != sessionAtDetection) return
    when (outcome) {
      QrScanOutcome.Success -> {
        runtime.session.incrementAndGet()
        runtime.isProcessing.set(false)
        runtime.rejectedCode.set(null)
        processing = false
        // A successful scan is spent: stop the camera and require a fresh scanner entry to scan again.
        showQRCodeScanner.value = false
      }
      QrScanOutcome.Refused, QrScanOutcome.TimedOut, QrScanOutcome.Failed -> {
        runtime.rejectedCode.set(code)
        runtime.isProcessing.set(false)
        processing = false
        if (showQRCodeScanner.value) runtime.resumeAnalyzer?.invoke()
        when {
          outcome == QrScanOutcome.TimedOut -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.qr_parse_timeout_title),
            text = generalGetString(MR.strings.qr_parse_timeout_text),
          )
          outcome == QrScanOutcome.Failed || currentShowFailureAlert -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.qr_parse_failed_title),
            text = generalGetString(MR.strings.qr_parse_failed_text),
          )
        }
      }
    }
  }

  // "Pick a QR from the gallery": the same static decode a photo of a Mac's QR needs — the camera
  // path cannot see a screenshot. GetContent opens the system picker and grants one read.
  val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
    if (uri != null && runtime.isProcessing.compareAndSet(false, true)) {
      val sessionAtPick = runtime.session.get()
      processing = true
      runtime.analysis?.let { runCatching { it.clearAnalyzer() } }
      scope.launch {
        val text = try {
          withContext(Dispatchers.IO) { decodeQrFromUri(context, uri) }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (error: Throwable) {
          Log.w(TAG, "QRCodeScanner gallery decode failed: ${error.localizedMessage}")
          null
        }
        if (runtime.session.get() != sessionAtPick) return@launch
        if (text == null) {
          runtime.isProcessing.set(false)
          processing = false
          runtime.resumeAnalyzer?.invoke()
          showToast(generalGetString(MR.strings.qr_gallery_not_found))
        } else {
          processScannedCode(text, sessionAtPick)
        }
      }
    }
  }

  Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    val cameraPermissionState = rememberPermissionState(permission = Manifest.permission.CAMERA)
    val frameModifier = Modifier
      .padding(padding)
      .clipToBounds()
      .sizeIn(maxWidth = 400.dp, maxHeight = 400.dp)
      .aspectRatio(1f)
    val showScanner = remember { showQRCodeScanner }
    // The lens-glare watch from the security suite, reused at the scanner: a phone held under a lamp or a
    // window washes the finder out, and the phrase explains why scanning is stalling instead of leaving the
    // user to guess. `glareAt` is posted from the camera executor thread (snapshot state is thread-safe);
    // every new sighting restarts the 2.5 s visibility window.
    val glareDetector = remember { PopopxGlareDetector() }
    var glareAt by remember { mutableStateOf(0L) }
    var glareVisible by remember { mutableStateOf(false) }
    LaunchedEffect(glareAt) {
      if (glareAt == 0L) return@LaunchedEffect
      glareVisible = true
      delay(2_500)
      glareVisible = false
    }
    if (showScanner.value && cameraPermissionState.status == PermissionStatus.Granted) {
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(frameModifier) {
          DisposableEffect(Unit) {
            onDispose { previewView.value = null }
          }
          AndroidView(
            factory = { AndroidViewContext ->
              PreviewView(AndroidViewContext).apply {
                this.scaleType = PreviewView.ScaleType.FILL_CENTER
                layoutParams = ViewGroup.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.MATCH_PARENT,
                )
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
              }
            },
            modifier = Modifier.fillMaxSize(),
            update = { previewView.value = it },
          )
          if (processing) {
            Box(
              Modifier
                .matchParentSize()
                .background(Color.Black.copy(alpha = 0.45f)),
              contentAlignment = Alignment.Center,
            ) {
              LiquidGlassSurface(
                material = LiquidGlassMaterial.Frosted,
                cornerRadius = 24.dp,
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 18.dp),
              ) {
                Column(
                  horizontalAlignment = Alignment.CenterHorizontally,
                  verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                  CircularProgressIndicator(color = MaterialTheme.colors.primary, strokeWidth = 3.dp)
                  Text(
                    stringResource(MR.strings.qr_parsing),
                    color = MaterialTheme.colors.onSurface,
                    style = MaterialTheme.typography.body2,
                  )
                }
              }
            }
          }
        }
        val preview = previewView.value
        val provider = cameraProvider
        if (preview != null && provider != null) {
          LaunchedEffect(preview, provider, lifecycleOwner) {
            val cameraSelector: CameraSelector = CameraSelector.Builder()
              .requireLensFacing(CameraSelector.LENS_FACING_BACK)
              .build()
            val detector: QrCodeDetector<GrayU8> = FactoryFiducial.qrcode(null, GrayU8::class.java)
            val analysis: ImageAnalysis = ImageAnalysis.Builder()
              .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
              .setImageQueueDepth(1)
              .build()
            var glareCheckedAt = 0L

            fun nextAnalyzer(): ImageAnalysis.Analyzer = ImageAnalysis.Analyzer { proxy ->
              try {
                if (runtime.analysis !== analysis || runtime.isProcessing.get()) return@Analyzer
                val now = System.currentTimeMillis()
                if (now - glareCheckedAt >= GLARE_INTERVAL_MS) {
                  glareCheckedAt = now
                  runCatching {
                    val plane = popopxReadLumaPlane(proxy) ?: return@runCatching
                    val verdict = glareDetector.process(
                      plane.data, proxy.width, proxy.height, plane.stride, videoRange = true,
                    )
                    if (verdict.isGlare) glareAt = System.currentTimeMillis()
                  }
                }
                val gray = imageProxyToGrayU8(proxy)
                if (gray != null) {
                  detector.process(gray)
                  val codes = detector.detections.map { it.message }.filter { it.isNotEmpty() }
                  if (codes.isEmpty()) {
                    runtime.rejectedCode.set(null)
                  } else {
                    val rejected = runtime.rejectedCode.get()
                    val code = codes.firstOrNull { it != rejected }
                    if (code != null && runtime.isProcessing.compareAndSet(false, true)) {
                      runtime.rejectedCode.set(null)
                      val sessionAtDetection = runtime.session.get()
                      // Stop frame handling before the callback runs; a failure re-attaches the analyzer.
                      runCatching { analysis.clearAnalyzer() }
                      scope.launch { processScannedCode(code, sessionAtDetection) }
                    }
                  }
                }
              } catch (error: Throwable) {
                Log.w(TAG, "QRCodeScanner frame failed: ${error.localizedMessage}")
              } finally {
                proxy.close()
              }
            }

            runtime.analysis = analysis
            runtime.resumeAnalyzer = {
              if (runtime.analysis === analysis && !runtime.isProcessing.get()) {
                runCatching { analysis.setAnalyzer(cameraExecutor, nextAnalyzer()) }
                  .onFailure { Log.d(TAG, "QRCodeScanner resume: ${it.localizedMessage}") }
              }
            }
            analysis.setAnalyzer(cameraExecutor, nextAnalyzer())
            val previewUseCase = Preview.Builder().build().also {
              it.setSurfaceProvider(preview.surfaceProvider)
            }
            try {
              provider.bindToLifecycle(lifecycleOwner, cameraSelector, previewUseCase, analysis)
            } catch (e: Exception) {
              Log.d(TAG, "CameraPreview: ${e.localizedMessage}")
              runtime.resumeAnalyzer = null
              runtime.analysis = null
              runCatching { analysis.clearAnalyzer() }
              return@LaunchedEffect
            }
            try {
              awaitCancellation()
            } finally {
              runtime.resumeAnalyzer = null
              if (runtime.analysis === analysis) runtime.analysis = null
              runCatching { analysis.clearAnalyzer() }
              runCatching { provider.unbind(previewUseCase, analysis) }
            }
          }
        }
        if (glareVisible) {
          Text(
            stringResource(MR.strings.qr_glare_hint),
            style = MaterialTheme.typography.caption,
            color = MaterialTheme.colors.error,
            maxLines = 2,
            modifier = Modifier.padding(top = DEFAULT_PADDING_HALF),
          )
        }
        TextButton(
          onClick = { galleryLauncher.launch("image/*") },
          enabled = !processing,
        ) {
          Icon(painterResource(MR.images.ic_photo_library), null)
          Spacer(Modifier.width(DEFAULT_PADDING_HALF))
          Text(stringResource(MR.strings.qr_gallery_pick))
        }
      }
    } else {
      val buttonColors = ButtonDefaults.buttonColors(
        backgroundColor = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.9f),
        contentColor = MaterialTheme.colors.primary,
        disabledBackgroundColor = MaterialTheme.colors.background.mixWith(MaterialTheme.colors.onBackground, 0.9f),
        disabledContentColor = MaterialTheme.colors.primary,
      )
      var permissionRequested by rememberSaveable { mutableStateOf(false) }
      val modifier = frameModifier
      when {
        cameraPermissionState.status is PermissionStatus.Denied && !permissionRequested && showScanner.value -> {
          LaunchedEffect(Unit) {
            permissionRequested = true
            cameraPermissionState.launchPermissionRequest()
          }
        }
        cameraPermissionState.status is PermissionStatus.Denied -> {
          Button({ cameraPermissionState.launchPermissionRequest() }, modifier = modifier, colors = buttonColors) {
            Icon(painterResource(MR.images.ic_camera_enhance), null)
            Spacer(Modifier.width(DEFAULT_PADDING_HALF))
            Text(stringResource(MR.strings.enable_camera_access))
          }
        }
        cameraPermissionState.status == PermissionStatus.Granted -> {
          Button({ showQRCodeScanner.value = true }, modifier = modifier, colors = buttonColors) {
            Icon(painterResource(MR.images.ic_qr_code), null)
            Spacer(Modifier.width(DEFAULT_PADDING_HALF))
            Text(stringResource(MR.strings.tap_to_scan))
          }
        }
        !LocalContext.current.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> {
          Button({  }, enabled = false, modifier = modifier, colors = buttonColors) {
            Text(stringResource(MR.strings.camera_not_available))
          }
        }
      }
    }
  }
}

@SuppressLint("UnsafeOptInUsageError")
private fun imageProxyToGrayU8(img: ImageProxy): GrayU8? {
  val image = img.image
  if (image != null) {
    val outImg = GrayU8()
    ConvertCameraImage.imageToBoof(image, ColorFormat.GRAY, outImg, null)
    return outImg
  }
  return null
}

/** Static decode for a picked image: one bounded decode pass, same BoofCV detector as the camera. */
private fun decodeQrFromUri(context: Context, uri: Uri): String? = runCatching {
  val bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
    ?: return@runCatching null
  val detector: QrCodeDetector<GrayU8> = FactoryFiducial.qrcode(null, GrayU8::class.java)
  detector.process(bitmapToGrayU8(scaleDown(bitmap, 1600)))
  detector.detections.firstOrNull()?.message
}.getOrNull()

private fun scaleDown(bitmap: Bitmap, maxSide: Int): Bitmap {
  val longer = maxOf(bitmap.width, bitmap.height)
  if (longer <= maxSide) return bitmap
  val scale = maxSide.toFloat() / longer
  return Bitmap.createScaledBitmap(
    bitmap,
    (bitmap.width * scale).toInt().coerceAtLeast(1),
    (bitmap.height * scale).toInt().coerceAtLeast(1),
    true,
  )
}

private fun bitmapToGrayU8(bitmap: Bitmap): GrayU8 {
  val width = bitmap.width
  val height = bitmap.height
  val pixels = IntArray(width * height)
  bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
  val gray = GrayU8(width, height)
  for (i in pixels.indices) {
    val c = pixels[i]
    val luma = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
    gray.data[i] = luma.toByte()
  }
  return gray
}
