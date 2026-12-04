package chat.popopx.common.platform

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap

actual fun savePopopxImageToPhotoLibrary(image: ImageBitmap): Boolean {
  return try {
    val bitmap = image.asAndroidBitmap()
    val stamp = System.currentTimeMillis()
    val name = "POPOPX-profile-card-$stamp.png"
    val values = ContentValues().apply {
      put(MediaStore.Images.Media.DATE_TAKEN, stamp)
      put(MediaStore.Images.Media.MIME_TYPE, "image/png")
      put(MediaStore.MediaColumns.DISPLAY_NAME, name)
      put(MediaStore.MediaColumns.TITLE, name)
    }
    val resolver = androidAppContext.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
      ?: return false
    resolver.openOutputStream(uri)?.use { stream ->
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
    } ?: return false
  } catch (e: Exception) {
    Log.e(TAG, "savePopopxImageToPhotoLibrary failed: ${e.stackTraceToString()}")
    false
  }
}
