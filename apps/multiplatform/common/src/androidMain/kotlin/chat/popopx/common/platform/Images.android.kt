package chat.popopx.common.platform

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.compose.ui.graphics.*
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.scale
import boofcv.android.ConvertBitmap
import boofcv.struct.image.GrayU8
import chat.popopx.common.R
import chat.popopx.common.helpers.toUri
import chat.popopx.common.views.helpers.decodeSampledBitmapFromByteArray
import chat.popopx.common.views.helpers.errorBitmap
import chat.popopx.common.views.helpers.getFileName
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import kotlin.math.min

private const val MAX_IMAGE_DIMENSION = 4320

actual fun base64ToBitmap(base64ImageString: String): ImageBitmap {
  val imageString = base64ImageString
    .removePrefix("data:image/png;base64,")
    .removePrefix("data:image/jpg;base64,")
  return try {
    val imageBytes = Base64.decode(imageString, Base64.NO_WRAP)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, options)
    if (options.outWidth <= 0 || options.outHeight <= 0 || options.outWidth > MAX_IMAGE_DIMENSION || options.outHeight > MAX_IMAGE_DIMENSION || options.outHeight > options.outWidth * 256) {
      return errorBitmap.asImageBitmap()
    }
    BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size).asImageBitmap()
  } catch (e: Exception) {
    Log.e(TAG, "base64ToBitmap error: $e")
    errorBitmap.asImageBitmap()
  }
}

actual fun decodeBase64Image(base64: String, width: Int): ImageBitmap? =
  try {
    decodeSampledBitmapFromByteArray(Base64.decode(base64, Base64.DEFAULT), width, width, MAX_IMAGE_DIMENSION).asImageBitmap()
  } catch (e: Exception) {
    Log.e(TAG, "decodeBase64Image error: $e")
    null
  }

// Inspired by https://github.com/MakeItEasyDev/Jetpack-Compose-Capture-Image-Or-Choose-from-Gallery
actual fun cropToSquare(image: ImageBitmap): ImageBitmap {
  var xOffset = 0
  var yOffset = 0
  val side = min(image.height, image.width)
  if (image.height < image.width) {
    xOffset = (image.width - side) / 2
  } else {
    yOffset = (image.height - side) / 2
  }
  return Bitmap.createBitmap(image.asAndroidBitmap(), xOffset, yOffset, side, side).asImageBitmap()
}

fun Bitmap.clipToCircle(): Bitmap {
  val circle = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
  val path = android.graphics.Path()
  path.addCircle(width / 2f, height / 2f, min(width, height) / 2f, android.graphics.Path.Direction.CCW)
  val canvas = android.graphics.Canvas(circle)
  canvas.clipPath(path)
  canvas.drawBitmap(this, 0f, 0f, null)
  return circle
}

actual fun compressImageData(bitmap: ImageBitmap, usePng: Boolean): ByteArrayOutputStream {
  val stream = ByteArrayOutputStream()
  bitmap.asAndroidBitmap().compress(if (!usePng) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 85, stream)
  return stream
}

actual fun GrayU8.toImageBitmap(): ImageBitmap = ConvertBitmap.grayToBitmap(this, Bitmap.Config.RGB_565).asImageBitmap()

actual fun ImageBitmap.hasAlpha(): Boolean = hasAlpha

// Mirrors iOS QRCode.swift:105-116: the code's centre carries a white circle of l + m (m = 0.005w)
// and on it icon-light at exactly l = w * size, so the rounded icon corners expose the white ring.
actual fun ImageBitmap.addLogo(size: Float): ImageBitmap = asAndroidBitmap().applyCanvas {
  val circle = width * (size + 0.005f)
  val edge = (width * size).toInt()
  val paint = android.graphics.Paint().apply {
    color = android.graphics.Color.WHITE
    isAntiAlias = true
  }
  drawCircle(width / 2f, height / 2f, circle / 2f, paint)
  val logo = androidAppContext.resources.getDrawable(R.drawable.icon_light_android_common, null).toBitmap()
  val left = (width - edge) / 2
  drawBitmap(logo, null, android.graphics.Rect(left, left, left + edge, left + edge), null)
}.asImageBitmap()

actual fun ImageBitmap.scale(width: Int, height: Int): ImageBitmap = asAndroidBitmap().scale(width, height).asImageBitmap()

actual fun isImage(uri: URI): Boolean =
  MimeTypeMap.getSingleton().getMimeTypeFromExtension(getFileName(uri)?.split(".")?.last())?.contains("image/") == true

actual fun isAnimImage(uri: URI, drawable: Any?): Boolean {
  val isAnimNewApi = Build.VERSION.SDK_INT >= 28 && drawable is AnimatedImageDrawable
  val isAnimOldApi = Build.VERSION.SDK_INT < 28 &&
      (getFileName(uri)?.endsWith(".gif") == true || getFileName(uri)?.endsWith(".webp") == true)
  return isAnimNewApi || isAnimOldApi
}

actual fun loadImageBitmap(inputStream: InputStream): ImageBitmap =
  BitmapFactory.decodeStream(inputStream).asImageBitmap()

actual fun resizeImageFileUri(uri: URI, maxSize: Int): String =
  imageFileDescriptor(uri)?.let { chatResizeImageFdUri(it, maxSize) } ?: ""

actual fun resizeImageFileData(uri: URI, maxSize: Int): String =
  imageFileDescriptor(uri)?.let { chatResizeImageFd(it, maxSize, -1) } ?: ""

private fun imageFileDescriptor(uri: URI): Int? =
  try {
    androidAppContext.contentResolver.openFileDescriptor(uri.toUri(), "r")?.detachFd()
  } catch (e: Exception) {
    Log.e(TAG, "imageFileDescriptor error: ${e.stackTraceToString()}")
    null
  }
