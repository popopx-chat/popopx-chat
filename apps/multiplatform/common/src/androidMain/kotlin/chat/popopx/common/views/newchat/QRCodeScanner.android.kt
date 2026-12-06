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
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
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
import chat.popopx.common.ui.theme.DEFAULT_PADDING_HALF
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import com.google.common.util.concurrent.ListenableFuture
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.*

// Adapted from learntodroid - https://gist.github.com/learntodroid/8f839be0b29d0378f843af70607bd7f5

/** 4 glare judgements per second: enough to catch a lamp swing, cheap enough beside the QR pass. */
private const val GLARE_INTERVAL_MS = 250L

@Composable
actual fun QRCodeScanner(
  showQRCodeScanner: MutableState<Boolean>,
  padding: PaddingValues,
  onBarcode: suspend (String) -> Boolean
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val preview = remember { mutableStateOf<Preview?>(null) }
  val contactLink = remember { mutableStateOf("") }
  val checkingLink = remember { mutableStateOf(false) }

  val cameraProviderFuture by produceState<ListenableFuture<ProcessCameraProvider>?>(initialValue = null) {
    value = ProcessCameraProvider.getInstance(context)
  }

  DisposableEffect(lifecycleOwner) {
    onDispose {
      cameraProviderFuture?.get()?.unbindAll()
    }
  }

  val scope = rememberCoroutineScope()
  // "Pick a QR from the gallery": the same static decode a photo of a Mac's QR needs — the camera
  // path cannot see a screenshot. GetContent opens the system picker and grants one read.
  val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
    if (uri != null) {
      scope.launch {
        val text = withContext(Dispatchers.IO) { decodeQrFromUri(context, uri) }
        if (text == null) {
          showToast(generalGetString(MR.strings.qr_gallery_not_found))
        } else if (onBarcode(text)) {
          showQRCodeScanner.value = false
        }
      }
    }
  }

  Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    val cameraPermissionState = rememberPermissionState(permission = Manifest.permission.CAMERA)
    val modifier = Modifier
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
        modifier = modifier
      ) { previewView ->
        val cameraSelector: CameraSelector = CameraSelector.Builder()
          .requireLensFacing(CameraSelector.LENS_FACING_BACK)
          .build()
        val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
        cameraProviderFuture?.addListener({
          preview.value = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
          }
          val detector: QrCodeDetector<GrayU8> = FactoryFiducial.qrcode(null, GrayU8::class.java)
          var glareCheckedAt = 0L
          suspend fun getQR(imageProxy: ImageProxy) {
            if (checkingLink.value) return
            checkingLink.value = true

            detector.process(imageProxyToGrayU8(imageProxy))
            val found = detector.detections
            val qr = found.firstOrNull()
            if (qr != null) {
              if (qr.message != contactLink.value) {
                // Make sure link is new and not a repeat if that link was handled successfully
                if (onBarcode(qr.message)) {
                  contactLink.value = qr.message
                }
                // just some delay to not spam endlessly with alert in case the user scan something wrong, and it fails fast
                // (for example, scan user's address while verifying contact code - it prevents alert spam)
                delay(1000)
              }
            }
            checkingLink.value = false
            imageProxy.close()
          }

          val imageAnalyzer = ImageAnalysis.Analyzer { proxy ->
            // Glare runs here, on the camera executor, before the QR pass switches to the main thread:
            // the detector is CPU work and must never sit on the UI thread at camera frame rates.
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
            withApi { getQR(proxy) }
          }
          val imageAnalysis: ImageAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setImageQueueDepth(1)
            .build()
            .also { it.setAnalyzer(cameraExecutor, imageAnalyzer) }
          try {
            cameraProviderFuture?.get()?.unbindAll()
            cameraProviderFuture?.get()?.bindToLifecycle(lifecycleOwner, cameraSelector, preview.value, imageAnalysis)
          } catch (e: Exception) {
            Log.d(TAG, "CameraPreview: ${e.localizedMessage}")
          }
        }, ContextCompat.getMainExecutor(context))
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
        TextButton(onClick = { galleryLauncher.launch("image/*") }) {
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
private fun imageProxyToGrayU8(img: ImageProxy) : GrayU8? {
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
