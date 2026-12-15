package chat.popopx.common.business

import android.graphics.BitmapFactory
import chat.popopx.common.net.PopopxHttpPolicy
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val COVER_CONNECT_TIMEOUT_MS = 5_000
private const val COVER_READ_TIMEOUT_MS = 10_000
private const val COVER_MAXIMUM_BYTES = 2 * 1024 * 1024

@Composable
actual fun PopopxRemoteImage(url: String, modifier: Modifier, contentScale: ContentScale) {
  val bitmap by produceState<ImageBitmap?>(initialValue = null, url) {
    value = if (coverUrlAllowed(url)) withContext(Dispatchers.IO) { fetchCover(url) } else null
  }
  val loaded = bitmap
  if (loaded != null) {
    Image(bitmap = loaded, contentDescription = null, modifier = modifier, contentScale = contentScale)
  }
}

private fun coverUrlAllowed(raw: String): Boolean {
  val trimmed = raw.trim()
  if (trimmed.isEmpty() || trimmed.length > 500 || trimmed.any { it.isWhitespace() }) return false
  val url = try {
    URL(trimmed)
  } catch (e: Exception) {
    return false
  }
  if (!PopopxHttpPolicy.urlAllowed(url.protocol, url.host)) return false
  if (!url.userInfo.isNullOrEmpty()) return false
  return true
}

private fun fetchCover(raw: String): ImageBitmap? = try {
  val connection = (URL(raw.trim()).openConnection() as HttpURLConnection).run {
    connectTimeout = COVER_CONNECT_TIMEOUT_MS
    readTimeout = COVER_READ_TIMEOUT_MS
    instanceFollowRedirects = false
    setRequestProperty("Accept", "image/*")
    this
  }
  try {
    if (connection.responseCode in 200..299) {
      val bytes = connection.inputStream.use { readCoverBounded(it) }
      if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() else null
    } else {
      null
    }
  } finally {
    connection.disconnect()
  }
} catch (e: Exception) {
  null
}

private fun readCoverBounded(stream: InputStream): ByteArray? {
  val out = ByteArrayOutputStream()
  val buffer = ByteArray(16 * 1024)
  while (true) {
    val read = stream.read(buffer)
    if (read < 0) break
    out.write(buffer, 0, read)
    if (out.size() > COVER_MAXIMUM_BYTES) return null
  }
  return out.toByteArray()
}
