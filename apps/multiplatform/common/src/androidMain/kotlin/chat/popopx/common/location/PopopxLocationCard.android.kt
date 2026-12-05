package chat.popopx.common.location

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.androidAppContext
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.isInDarkTheme
import dev.icerock.moko.resources.compose.painterResource
import chat.popopx.res.*
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android twin of iOS `PopopxLocationSnapshotCache.render` (PopopxMessageBubble.swift:1520-1595):
 * a one-shot bitmap of the coordinate at a fixed "800 m wide" viewport, LRU-capped at 24, with no
 * interactive map in the list. Instead of `MKMapSnapshotter` this composes OSM slippy tiles at the
 * zoom whose ground resolution is closest to 800 m across the 244 dp card and draws the channel pin
 * dead centre (bottom of the pin = vertical centre, as on iOS).
 *
 * Tile style deviation, stated rather than hidden: OSM has no dark tile set, so dark mode keeps the
 * light tiles under a 22% black scrim instead of Apple's dark base map; the pin keeps the brand
 * colour in both themes (iOS indigo SMP / teal mesh — Android rows only render the SMP path).
 */
@Composable
actual fun PopopxLocationThumbnail(payload: PopopxLocationPayload) {
  val dark = isInDarkTheme()
  // PopopxBrand is a @Composable getter; the Canvas draw pass cannot read it, so it is captured here.
  val brand = PopopxBrand
  val key = payload.coordinateKey + if (dark) "|d" else "|l"
  val frame = androidx.compose.ui.platform.LocalDensity.current.run {
    val wPx = POPOPX_LOCATION_CARD_WIDTH.toPx()
    val hPx = POPOPX_LOCATION_CARD_THUMB_HEIGHT.toPx()
    androidx.compose.runtime.remember(key, wPx, hPx) {
      popopxCardFrame(payload.latitude, payload.longitude, wPx, hPx)
    }
  }
  LaunchedEffect(key) { PopopxLocationCardTiles.ensure(frame.tiles) }
  // Subscribed read: version flips on the main thread each time a fetched tile lands.
  val painted = PopopxLocationCardTiles.version.let { frame.tiles.any { tile -> PopopxLocationCardTiles.get(tile) != null } }
  val ink = if (dark) 0.16f else 0.08f
  Box(
    Modifier
      .fillMaxWidth()
      .height(POPOPX_LOCATION_CARD_THUMB_HEIGHT)
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(brand.copy(alpha = ink)),
  ) {
    if (painted) {
      Canvas(Modifier.fillMaxSize()) {
        // Reading the snapshot cell inside the draw pass keeps the canvas subscribed to tile arrivals.
        PopopxLocationCardTiles.version
        for (tile in frame.tiles) {
          val bitmap = PopopxLocationCardTiles.get(tile) ?: continue
          drawImage(
            bitmap,
            IntOffset(tile.leftPx.toInt(), tile.topPx.toInt()),
          )
        }
        if (dark) drawRect(Color.Black.copy(alpha = 0.22f))
        drawChannelPin(brand)
      }
    } else {
      Icon(
        painterResource(MR.images.ic_location_on),
        contentDescription = null,
        modifier = Modifier.size(PopopxSize.iconXl).align(Alignment.Center),
        tint = brand,
      )
    }
  }
}

/** `mappin.circle.fill`, 22 pt on iOS: brand disc + white hole + a short tail; bottom of tail at centre. */
private fun DrawScope.drawChannelPin(tint: Color) {
  val radius = 11.dp.toPx()
  val cx = size.width / 2f
  val bottom = size.height / 2f
  val cy = bottom - radius
  val tail = Path().apply {
    moveTo(cx - radius * 0.34f, cy + radius * 0.72f)
    lineTo(cx, bottom + radius * 0.28f)
    lineTo(cx + radius * 0.34f, cy + radius * 0.72f)
    close()
  }
  drawPath(tail, tint)
  drawCircle(tint, radius = radius, center = Offset(cx, cy))
  drawCircle(Color.White, radius = radius * 0.42f, center = Offset(cx, cy - radius * 0.12f))
}

private class PopopxCardTile(val z: Int, val x: Int, val y: Int, val leftPx: Float, val topPx: Float) {
  val cacheKey: String get() = "$z/$x/$y"
}

private class PopopxCardFrame(val tiles: List<PopopxCardTile>)

/**
 * The 800 m viewport from iOS (PopopxLocationSnapshotCache.spanMeters) as slippy-map arithmetic:
 * ground resolution at zoom z is 156543.03392·cosφ/2^z m/px, so the zoom that puts ~800 m across
 * the card is `floor(log2(156543.03392·cosφ / (800/widthPx)))`. Clamped to 2..17 — tiles stop at
 * 17 on the public server's useful detail and the card is a thumbnail, not the picker surface.
 */
private fun popopxCardFrame(latitude: Double, longitude: Double, widthPx: Float, heightPx: Float): PopopxCardFrame {
  val cosine = cos(latitude * PI / 180).coerceAtLeast(0.01)
  val metersPerPixel = POPOPX_CARD_SPAN_METERS / widthPx
  val zoom = floor(log2(156543.03392 * cosine / metersPerPixel)).toInt().coerceIn(2, 17)
  val world = 256.0 * 2.0.pow(zoom)
  val centerX = (longitude + 180.0) / 360.0 * world
  val sinLat = sin(latitude * PI / 180).coerceIn(-0.9999, 0.9999)
  val centerY = (0.5 - ln((1 + sinLat) / (1 - sinLat)) / (4 * PI)) * world
  val left = centerX - widthPx / 2.0
  val top = centerY - heightPx / 2.0
  val count = 1 shl zoom
  val tiles = mutableListOf<PopopxCardTile>()
  val tx0 = floor(left / 256.0).toInt()
  val tx1 = floor((left + widthPx) / 256.0).toInt()
  val ty0 = floor(top / 256.0).toInt()
  val ty1 = floor((top + heightPx) / 256.0).toInt()
  for (ty in ty0..ty1) {
    if (ty < 0 || ty >= count) continue
    for (tx in tx0..tx1) {
      val wrapped = ((tx % count) + count) % count
      tiles += PopopxCardTile(
        z = zoom,
        x = wrapped,
        y = ty,
        leftPx = (tx * 256 - left).toFloat(),
        topPx = (ty * 256 - top).toFloat(),
      )
    }
  }
  return PopopxCardFrame(tiles)
}

private const val POPOPX_CARD_SPAN_METERS = 800.0

/** Process-wide LRU(24) of card tiles — the same cap and reasoning as `PopopxLocationSnapshotCache.capacity`. */
private object PopopxLocationCardTiles {
  var version by mutableStateOf(0)
    private set
  private const val CAPACITY = 24

  // Access-ordered map with hand-rolled eviction: subclassing LinkedHashMap trips the same K2
  // compiler bug documented in PopopxLocationPickerSheet.android.kt.
  private val cache = LinkedHashMap<String, ImageBitmap>(CAPACITY, 0.75f, true)
  private val pending = HashSet<String>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  fun get(tile: PopopxCardTile): ImageBitmap? = synchronized(cache) { cache[tile.cacheKey] }

  fun ensure(tiles: List<PopopxCardTile>) {
    synchronized(cache) {
      for (tile in tiles) {
        val key = tile.cacheKey
        if (cache.containsKey(key) || !pending.add(key)) continue
        scope.launch {
          val image = fetch(tile)
          synchronized(cache) {
            pending.remove(key)
            if (image != null) {
              cache[key] = image
              while (cache.size > CAPACITY) {
                val eldest = cache.entries.iterator()
                if (eldest.hasNext()) {
                  eldest.next()
                  eldest.remove()
                }
              }
            }
          }
          if (image != null) withContext(Dispatchers.Main) { version++ }
        }
      }
    }
  }

  private fun fetch(tile: PopopxCardTile): ImageBitmap? = try {
    val connection = URL("https://tile.openstreetmap.org/${tile.z}/${tile.x}/${tile.y}.png").openConnection() as HttpURLConnection
    connection.connectTimeout = 8_000
    connection.readTimeout = 8_000
    // Same identifying UA the picker sends (the tile policy requires a real client identity).
    connection.setRequestProperty("User-Agent", "POPOPX-Android/1.3 (chat.popopx; location card)")
    val bytes = connection.inputStream.use { it.readBytes() }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
  } catch (e: Exception) {
    null
  }
}

/**
 * `MKMapItem.openInMaps(walking)`: Android's equivalent is the `geo:` intent with the place name as
 * the query label. If no map app answers, fall back to the OSM web page in a browser.
 */
actual fun popopxOpenLocationNavigation(latitude: Double, longitude: Double, label: String) {
  val context = androidAppContext
  val geo = Uri.parse("geo:$latitude,$longitude?q=$latitude,$longitude(${Uri.encode(label)})")
  try {
    context.startActivity(Intent(Intent.ACTION_VIEW, geo).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  } catch (e: ActivityNotFoundException) {
    runCatching {
      context.startActivity(
        Intent(
          Intent.ACTION_VIEW,
          Uri.parse("https://www.openstreetmap.org/?mlat=$latitude&mlon=$longitude#map=15/$latitude/$longitude"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      )
    }
  }
}
