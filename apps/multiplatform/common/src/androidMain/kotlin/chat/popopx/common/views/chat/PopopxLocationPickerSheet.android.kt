package chat.popopx.common.views.chat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import chat.popopx.common.location.PopopxLocationPayload
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxRadiusSheet
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * The Android twin of `PopopxLocationPickerSheet.swift` (apps/ios/Shared/Features/ChatInfo, 790 lines):
 * a pin fixed in the centre of the stage, a draggable / pinchable map, the "send current precise
 * location" row, keyword search, and the footer readback. The model half is a line-by-line port of
 * `PopopxLocationPickerModel` so the two platforms cannot drift on the parts that matter:
 *
 * - Stage machine: idle → locating → ready, with denied / unavailable cards that replace the stage.
 * - The first fix decides the view (span = accuracy × 3 / 111320, clamped 0.002–0.02); later fixes
 *   only move the exact row, so the map is never snatched back while the user drags.
 * - 320 ms pan settle before reverse geocoding; 280 ms search debounce; 1e-6° "same point" tolerance
 *   and `programmaticCenter` suppression, so the geocode that fires after a programmatic camera move
 *   cannot wipe out the name just chosen.
 * - Zoom only ever changes from accuracy / selection / pinch; the model never re-scales on its own.
 *
 * The stage itself is a self-built OSM tile renderer (no osmdroid dependency: the Gradle remote is
 * not reachable from this host and the dependency could not be resolved). Tiles are fetched from
 * the standard OSM tile server with a descriptive User-Agent, kept in a 96-entry LRU, and drawn on
 * a Canvas; the attribution line OSM's policy requires is printed on the stage.
 */

data class PopopxLatLon(val latitude: Double, val longitude: Double)

/** iOS `PopopxPickedLocation`: the point on the page plus the accuracy that only holds on the GPS fix. */
data class PopopxPickedLocation(
  val latitude: Double,
  val longitude: Double,
  val name: String?,
  val address: String?,
  val accuracyMeters: Int?,
) {
  val payload: PopopxLocationPayload
    get() = PopopxLocationPayload(latitude, longitude, name, address)
}

/** iOS `PopopxNearbyPlace`: one list row — the reverse-geocoded current point or a search candidate. */
data class PopopxNearbyPlace(
  val title: String,
  val subtitle: String?,
  val latitude: Double,
  val longitude: Double,
) {
  val id: String get() = "$latitude,$longitude|$title"
  val coordinate: PopopxLatLon get() = PopopxLatLon(latitude, longitude)
}

// MARK: - System queries

/**
 * iOS `PopopxLocationLookup`: Geocoder wrappers. Neither function throws — with location it is
 * mostly "the network is slow", not "the user did something wrong", so callers carry on with what
 * the stage already shows (coordinates, empty results).
 */
object PopopxLocationLookup {
  fun place(context: Context, lat: Double, lon: Double): PopopxNearbyPlace? {
    val geocoder = Geocoder(context, Locale.getDefault())
    if (!Geocoder.isPresent()) return null
    val addresses = try {
      @Suppress("DEPRECATION")
      geocoder.getFromLocation(lat, lon, 1)
    } catch (e: Exception) {
      null
    } ?: return null
    return addresses.firstOrNull()?.let { popopxNearbyPlaceFromAddress(it, PopopxLatLon(lat, lon)) }
  }

  /**
   * Keyword search. `near` narrows the results to ±0.1° of the current view — the same box iOS
   * asks for with `MKCoordinateRegion(center, span 0.2)` (a span is the full width, so half is 0.1).
   * It is not a hard filter on either platform: the system decides.
   */
  fun search(context: Context, query: String, near: PopopxLatLon?): List<PopopxNearbyPlace> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return emptyList()
    val geocoder = Geocoder(context, Locale.getDefault())
    if (!Geocoder.isPresent()) return emptyList()
    val addresses = try {
      if (near != null) {
        val d = 0.1
        @Suppress("DEPRECATION")
        geocoder.getFromLocationName(
          trimmed, 8,
          near.latitude - d, near.longitude - d, near.latitude + d, near.longitude + d,
        )
      } else {
        @Suppress("DEPRECATION")
        geocoder.getFromLocationName(trimmed, 8)
      }
    } catch (e: Exception) {
      null
    } ?: return emptyList()
    return addresses.mapNotNull { address ->
      val coordinate = PopopxLatLon(address.latitude, address.longitude)
      popopxNearbyPlaceFromAddress(address, coordinate)
    }
  }
}

/**
 * iOS `PopopxNearbyPlace(placemark:coordinate:)` + `popopxAddress(excluding:)`: title from the
 * name / road / city ladder, subtitle assembled large-to-small without the part that repeats the
 * title. A placemark with no usable title is dropped — a row reading "(0.000000, 0.000000)" (or
 * one blank line) is worse than no results at all.
 */
private fun popopxNearbyPlaceFromAddress(address: Address, coordinate: PopopxLatLon): PopopxNearbyPlace? {
  if (!coordinate.latitude.isFinite() || !coordinate.longitude.isFinite()) return null
  if (coordinate.latitude !in -90.0..90.0 || coordinate.longitude !in -180.0..180.0) return null
  val title = listOf(address.featureName, address.thoroughfare, address.locality)
    .mapNotNull { it?.trim() }
    .firstOrNull { it.isNotEmpty() }
    ?: return null
  val parts = mutableListOf<String>()
  listOf(address.subAdminArea, address.locality, address.subLocality, address.thoroughfare).forEach { piece0 ->
    val piece = piece0?.trim() ?: return@forEach
    if (piece.isEmpty() || piece == title || parts.contains(piece)) return@forEach
    parts.add(piece)
  }
  return PopopxNearbyPlace(
    title = title,
    subtitle = parts.takeIf { it.isNotEmpty() }?.joinToString(", "),
    latitude = coordinate.latitude,
    longitude = coordinate.longitude,
  )
}

// MARK: - Location

/**
 * iOS `PopopxLocationTracker`: a thin shell over the platform location source whose callbacks land
 * on the main thread. Android has no When-In-Use concept; the permission gate is the runtime
 * FINE/COARSE check in [PopopxLocationPickerModel.start].
 */
class PopopxLocationTracker(
  context: Context,
  private val onUpdate: (PopopxLatLon, Int) -> Unit,
  private val onFailure: () -> Unit,
) : LocationListener {
  private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
  private var started = false

  fun start() {
    if (started) return
    val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
      .filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
    if (providers.isEmpty()) {
      onFailure()
      return
    }
    // The cached fix is the platform analogue of CoreLocation's cached callback: a first paint
    // without waiting for a cold GPS start. Streaming updates still follow and take over.
    val lastKnown = providers
      .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
      .maxByOrNull { it.time }
    lastKnown?.let { emit(it) }
    providers.forEach { provider ->
      runCatching { manager.requestLocationUpdates(provider, 1000L, 0f, this, Looper.getMainLooper()) }
    }
    started = true
  }

  fun stop() {
    if (!started) return
    runCatching { manager.removeUpdates(this) }
    started = false
  }

  override fun onLocationChanged(location: Location) = emit(location)

  private fun emit(location: Location) {
    val accuracy = location.accuracy
    // A negative number = this fix failed (indoors, cold start); showing "accuracy ±-1 m" is a bug report, not a UI.
    if (!accuracy.isFinite() || accuracy < 0f) return
    onUpdate(PopopxLatLon(location.latitude, location.longitude), accuracy.roundToInt())
  }

  // The no-op half of the listener: a provider coming and going mid-session is not this page's story.
  override fun onProviderEnabled(provider: String) {}
  override fun onProviderDisabled(provider: String) {}
  @Deprecated("Deprecated in the framework")
  override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
}

// MARK: - State

/**
 * iOS `PopopxLocationPickerModel`, same stage machine and same three debounce rules. The view only
 * reads it; the only view-owned writes are [query] and [zoom] (the latter from the pinch gesture).
 */
class PopopxLocationPickerModel(private val context: Context) {
  enum class Stage { IDLE, LOCATING, READY, DENIED, UNAVAILABLE }

  var stage by mutableStateOf(Stage.IDLE)
    private set
  var center by mutableStateOf<PopopxLatLon?>(null)
    private set

  /** Camera zoom. Its only writers are the gesture layer and [setCenter]; nothing re-scales on its own. */
  var zoom by mutableStateOf(14.5f)

  var accuracyMeters by mutableStateOf<Int?>(null)
    private set
  var isPanning by mutableStateOf(false)
    private set
  var results by mutableStateOf<List<PopopxNearbyPlace>>(emptyList())
    private set
  var isSearching by mutableStateOf(false)
    private set

  /** The search field; the view binds it directly. Everything else is `private set`. */
  var query by mutableStateOf("")

  /** Set while the runtime permission dialog is the only thing standing between the page and a fix. */
  var needsPermission by mutableStateOf(false)
    private set

  private var placeName by mutableStateOf<String?>(null)
  private var placeAddress by mutableStateOf<String?>(null)
  private var currentFix: PopopxLatLon? = null
  private var programmaticCenter: PopopxLatLon? = null
  private var settleJob: Job? = null
  private var labelJob: Job? = null
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private val tracker = PopopxLocationTracker(
    context,
    onUpdate = { fix, accuracy -> apply(fix, accuracy) },
    onFailure = { applyUnavailable() },
  )

  /**
   * The point the pin currently points at. Coordinate, name and accuracy are stated together —
   * "accuracy" only holds while the pin still sits on the GPS point.
   */
  val selection: PopopxPickedLocation?
    get() {
      val c = center ?: return null
      val onFix = onCurrentFix
      return PopopxPickedLocation(
        latitude = c.latitude,
        longitude = c.longitude,
        name = placeName,
        address = placeAddress,
        accuracyMeters = if (onFix) accuracyMeters else null,
      )
    }

  /**
   * The point used by the "send current precise location" row: the map does not move, the newest
   * GPS point in hand is handed straight over. Once the pin has been dragged away the row carries
   * no place name — that is another place's name, and sticking it onto a GPS point would lie.
   */
  val exactLocation: PopopxPickedLocation?
    get() {
      val fix = currentFix ?: return null
      val onFix = onCurrentFix
      return PopopxPickedLocation(
        latitude = fix.latitude,
        longitude = fix.longitude,
        name = if (onFix) placeName else null,
        address = if (onFix) placeAddress else null,
        accuracyMeters = accuracyMeters,
      )
    }

  /** The payload handed to the send chain; while nothing is fixed yet the send key stays greyed out. */
  val payload: PopopxLocationPayload?
    get() = selection?.payload

  private val onCurrentFix: Boolean
    get() {
      val c = center ?: return false
      val fix = currentFix ?: return false
      return nearlyEqual(c, fix)
    }

  // MARK: Lifecycle

  fun start() {
    if (stage != Stage.IDLE) return
    if (!locationServicesEnabled()) {
      stage = Stage.UNAVAILABLE
      return
    }
    if (hasLocationPermission()) {
      stage = Stage.LOCATING
      tracker.start()
    } else {
      stage = Stage.LOCATING
      needsPermission = true
    }
  }

  fun onPermissionResult(granted: Boolean) {
    needsPermission = false
    if (granted) {
      if (stage == Stage.READY) return
      stage = Stage.LOCATING
      tracker.start()
    } else {
      tracker.stop()
      stage = Stage.DENIED
    }
  }

  /** Closing the page must reach here: if location never stops, the battery cost stays on this session. */
  fun stop() {
    settleJob?.cancel()
    labelJob?.cancel()
    tracker.stop()
    scope.cancel()
  }

  // MARK: Camera

  fun cameraChanged(newCenter: PopopxLatLon) {
    if (programmaticCenter != null) {
      val target = programmaticCenter
      programmaticCenter = null
      // It is the camera we wrote ourselves and the map is settling back to the origin: do not
      // wipe out the place name just chosen.
      if (target != null && nearlyEqual(newCenter, target)) return
    }
    isPanning = true
    setCenter(newCenter, name = null, address = null, spanDelta = null)
    settleJob?.cancel()
    settleJob = scope.launch {
      // Ask for the address only after it settles: hitting the geocoder on every frame of a
      // continuous drag has no benefit beyond setting off the platform's rate limit.
      delay(320)
      isPanning = false
      refreshLabel()
    }
  }

  fun select(place: PopopxNearbyPlace) {
    setCenter(place.coordinate, name = place.title, address = place.subtitle, spanDelta = FOCUS_SPAN)
    settleJob?.cancel()
    isPanning = false
  }

  fun recenter() {
    val fix = currentFix ?: return
    setCenter(fix, name = null, address = null, spanDelta = spanForAccuracy(accuracyMeters))
    refreshLabel()
  }

  fun isSelected(place: PopopxNearbyPlace): Boolean {
    val c = center ?: return false
    return nearlyEqual(c, place.coordinate)
  }

  /** Called by the view's 280 ms debounce; a cancelled call leaves [isSearching] false via `finally`. */
  suspend fun runSearch() {
    val text = query.trim()
    if (text.isEmpty()) {
      results = emptyList()
      isSearching = false
      return
    }
    isSearching = true
    try {
      val found = withContext(Dispatchers.IO) { PopopxLocationLookup.search(context, text, center) }
      results = found
    } finally {
      isSearching = false
    }
  }

  // MARK: Internals

  private fun apply(fix: PopopxLatLon, accuracy: Int) {
    stage = Stage.READY
    accuracyMeters = accuracy
    val isFirstFix = currentFix == null
    currentFix = fix
    // Later fixes only move the "current exact location" row; they do not snatch away the view the user is looking at.
    if (!isFirstFix && center != null) return
    setCenter(fix, name = null, address = null, spanDelta = spanForAccuracy(accuracy))
    refreshLabel()
  }

  private fun applyUnavailable() {
    tracker.stop()
    stage = Stage.UNAVAILABLE
  }

  private fun setCenter(newCenter: PopopxLatLon, name: String?, address: String?, spanDelta: Double?) {
    center = newCenter
    placeName = name
    placeAddress = address
    if (spanDelta != null) {
      programmaticCenter = newCenter
      zoom = zoomForDelta(spanDelta)
    }
  }

  private fun refreshLabel() {
    val target = center ?: return
    labelJob?.cancel()
    labelJob = scope.launch {
      val found = withContext(Dispatchers.IO) {
        PopopxLocationLookup.place(context, target.latitude, target.longitude)
      } ?: return@launch
      val current = center ?: return@launch
      if (!nearlyEqual(current, target)) return@launch
      placeName = found.title
      placeAddress = found.subtitle
    }
  }

  private fun hasLocationPermission(): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

  private fun locationServicesEnabled(): Boolean {
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    return if (Build.VERSION.SDK_INT >= 28) {
      manager.isLocationEnabled
    } else {
      manager.isProviderEnabled(LocationManager.GPS_PROVIDER) || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }
  }

  companion object {
    private const val FOCUS_SPAN = 0.0025

    /** 1e-6 degrees ≈ 0.1 m. This tolerance is what separates a programmatic camera from a user drag. */
    fun nearlyEqual(lhs: PopopxLatLon, rhs: PopopxLatLon): Boolean =
      abs(lhs.latitude - rhs.latitude) < 0.000001 && abs(lhs.longitude - rhs.longitude) < 0.000001

    /**
     * The first fix gives a region just large enough for the accuracy circle, and later fixes do
     * not change it — every time the view rescales itself, the map looks as though it were breathing.
     */
    fun spanForAccuracy(meters: Int?): Double {
      val width = (meters ?: 30).toDouble() * 3.0 / 111_320.0
      return width.coerceIn(0.002, 0.02)
    }

    fun zoomForDelta(delta: Double): Float = (ln(360.0 / delta) / ln(2.0)).toFloat()
  }
}

// MARK: - Map stage

private class PopopxMapFrame(
  val left: Double,
  val top: Double,
  val tileZ: Int,
  val tilePx: Double,
  val tileCount: Int,
  val xRange: IntRange,
  val yRange: IntRange,
)

private fun popopxMapFrame(center: PopopxLatLon, zoom: Float, width: Double, height: Double): PopopxMapFrame {
  val worldSize = 256.0 * 2.0.pow(zoom.toDouble())
  val cx = popopxLonToWorldX(center.longitude, worldSize)
  val cy = popopxLatToWorldY(center.latitude, worldSize)
  val left = cx - width / 2.0
  val top = cy - height / 2.0
  val tileZ = zoom.roundToInt().coerceIn(2, 19)
  val tilePx = 256.0 * 2.0.pow((zoom - tileZ).toDouble())
  val tileCount = 1 shl tileZ
  return PopopxMapFrame(
    left = left,
    top = top,
    tileZ = tileZ,
    tilePx = tilePx,
    tileCount = tileCount,
    xRange = floor(left / tilePx).toInt()..floor((left + width) / tilePx).toInt(),
    yRange = floor(top / tilePx).toInt()..floor((top + height) / tilePx).toInt(),
  )
}

private fun popopxLonToWorldX(lon: Double, worldSize: Double): Double = (lon + 180.0) / 360.0 * worldSize

private fun popopxWorldXToLon(x: Double, worldSize: Double): Double = x / worldSize * 360.0 - 180.0

private fun popopxLatToWorldY(lat: Double, worldSize: Double): Double {
  val rad = lat.coerceIn(-85.05112878, 85.05112878) * PI / 180.0
  return (1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * worldSize
}

private fun popopxWorldYToLat(y: Double, worldSize: Double): Double {
  val n = PI - 2.0 * PI * y / worldSize
  return 180.0 / PI * atan((exp(n) - exp(-n)) / 2.0)
}

/**
 * The stage's tile store: a 96-entry LRU keyed `z/x/y`, fetched off the main thread from the standard
 * OSM tile server with a descriptive User-Agent (the tile policy requires one), redrawn once a
 * download lands. Six-ish tiles are visible per frame, so a session warms a few dozen entries.
 */
private class PopopxTileCache {
  var version by mutableStateOf(0)
    private set
  // Access-ordered map with hand-rolled eviction: subclassing LinkedHashMap here trips a compiler bug.
  private val cache = LinkedHashMap<String, ImageBitmap>(96, 0.75f, true)
  private val pending = HashSet<String>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  fun get(z: Int, x: Int, y: Int): ImageBitmap? = synchronized(cache) { cache["$z/$x/$y"] }

  fun request(z: Int, x: Int, y: Int) {
    val key = "$z/$x/$y"
    synchronized(cache) {
      if (cache.containsKey(key) || !pending.add(key)) return
    }
    scope.launch {
      val image = fetch(z, x, y)
      synchronized(cache) {
        pending.remove(key)
        if (image != null) {
          cache[key] = image
          while (cache.size > 96) {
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

  private fun fetch(z: Int, x: Int, y: Int): ImageBitmap? {
    var conn: HttpURLConnection? = null
    return try {
      conn = (URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection).apply {
        connectTimeout = 8_000
        readTimeout = 8_000
        setRequestProperty("User-Agent", "POPOPX-Android/1.3 (chat.popopx; location picker)")
      }
      conn.inputStream.use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
    } catch (e: Exception) {
      null
    } finally {
      conn?.disconnect()
    }
  }
}

@Composable
private fun PopopxLocationMap(model: PopopxLocationPickerModel, modifier: Modifier = Modifier) {
  val tiles = remember { PopopxTileCache() }
  val background = PopopxFieldSurface
  var mapSize by remember { mutableStateOf(IntSize.Zero) }
  val center = model.center
  val zoom = model.zoom
  val tileVersion = tiles.version

  // Warm the tiles the viewport needs; this restarts on every drag frame and the cache dedupes.
  LaunchedEffect(center, zoom, mapSize) {
    val c = center ?: return@LaunchedEffect
    if (mapSize.width <= 0 || mapSize.height <= 0) return@LaunchedEffect
    val frame = popopxMapFrame(c, zoom, mapSize.width.toDouble(), mapSize.height.toDouble())
    for (ty in frame.yRange) {
      if (ty < 0 || ty >= frame.tileCount) continue
      for (tx in frame.xRange) {
        tiles.request(frame.tileZ, ((tx % frame.tileCount) + frame.tileCount) % frame.tileCount, ty)
      }
    }
  }

  Canvas(
    modifier
      .fillMaxSize()
      .onSizeChanged { mapSize = it }
      .pointerInput(Unit) {
        detectTransformGestures { centroid, pan, gestureZoom, _ ->
          val c = model.center ?: return@detectTransformGestures
          val oldZoom = model.zoom
          val zoomDelta = (ln(gestureZoom.toDouble()) / ln(2.0)).toFloat()
          val newZoom = (oldZoom + zoomDelta).coerceIn(2.5f, 19f)
          val factor = 2.0.pow((newZoom - oldZoom).toDouble())
          val worldSize = 256.0 * 2.0.pow(oldZoom.toDouble())
          val w = size.width.toDouble()
          val h = size.height.toDouble()
          val left = popopxLonToWorldX(c.longitude, worldSize) - w / 2.0
          val top = popopxLatToWorldY(c.latitude, worldSize) - h / 2.0
          // Anchor the pinch on the centroid, then apply the drag translation.
          val pointX = (left + centroid.x) * factor - centroid.x - pan.x
          val pointY = (top + centroid.y) * factor - centroid.y - pan.y
          val newWorldSize = worldSize * factor
          val newCx = pointX + w / 2.0
          val newCy = pointY + h / 2.0
          val lon = popopxWorldXToLon(((newCx % newWorldSize) + newWorldSize) % newWorldSize, newWorldSize)
          val lat = popopxWorldYToLat(newCy.coerceIn(0.0, newWorldSize), newWorldSize)
          if (newZoom != oldZoom) model.zoom = newZoom
          model.cameraChanged(PopopxLatLon(lat, lon))
        }
      }
  ) {
    // Reading the tile version here is the draw-phase subscription: a landed download repaints.
    if (tileVersion >= 0) Unit
    drawRect(background)
    val c = center ?: return@Canvas
    val frame = popopxMapFrame(c, zoom, size.width.toDouble(), size.height.toDouble())
    for (ty in frame.yRange) {
      if (ty < 0 || ty >= frame.tileCount) continue
      for (tx in frame.xRange) {
        val wrappedX = ((tx % frame.tileCount) + frame.tileCount) % frame.tileCount
        val image = tiles.get(frame.tileZ, wrappedX, ty) ?: continue
        val side = frame.tilePx.roundToInt()
        drawImage(
          image,
          dstOffset = IntOffset(
            (tx * frame.tilePx - frame.left).roundToInt(),
            (ty * frame.tilePx - frame.top).roundToInt(),
          ),
          dstSize = IntSize(side, side),
        )
      }
    }
  }
}


// MARK: - Sheet

private const val POPOPX_OSM_ATTRIBUTION = "© OpenStreetMap contributors"

/**
 * The sheet layout (`PopopxLocationPickerSheet.body`): grabber, title bar, a 232dp stage, search and
 * the list taking the remaining space, and a send bar that does not participate in compression.
 * [onDismiss] never fires from the sheet itself — the Dialog host owns back / outside-tap dismissal,
 * the way the iOS sheet's own drag is owned by the presentation controller.
 */
@Composable
fun PopopxLocationPickerSheet(
  onDismiss: () -> Unit,
  onSend: (PopopxLocationPayload) -> Unit,
) {
  val context = LocalContext.current
  val haptics = LocalHapticFeedback.current
  val model = remember { PopopxLocationPickerModel(context.applicationContext) }
  val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
    val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
      grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    model.onPermissionResult(granted)
  }
  LaunchedEffect(Unit) {
    model.start()
    if (model.needsPermission) {
      permissionLauncher.launch(
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
      )
    }
  }
  DisposableEffect(Unit) {
    onDispose { model.stop() }
  }
  // Query only 280 ms after typing stops; a later query's effect cancels this one before it searches.
  LaunchedEffect(model.query) {
    delay(280)
    model.runSearch()
  }
  val maxSheetHeight = (LocalConfiguration.current.screenHeightDp * 0.86f).dp

  Column(
    Modifier
      .fillMaxWidth()
      .heightIn(max = maxSheetHeight)
      .clip(RoundedCornerShape(topStart = PopopxRadiusSheet, topEnd = PopopxRadiusSheet))
      .background(PopopxSurface)
  ) {
    Box(Modifier.fillMaxWidth().padding(top = PopopxSpace.xs), contentAlignment = Alignment.Center) {
      Box(Modifier.width(PopopxSpace.xl).height(PopopxSpace.xxs).background(PopopxSeparator, CircleShape))
    }
    Column(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.xs, bottom = PopopxSpace.s),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
    ) {
      Text(stringResource(MR.strings.plus_panel_location), style = PopopxTypeScale.title2, color = MaterialTheme.colors.onBackground)
      Text(stringResource(MR.strings.location_picker_subtitle), style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
    }

    val stage = model.stage
    if (stage == PopopxLocationPickerModel.Stage.DENIED || stage == PopopxLocationPickerModel.Stage.UNAVAILABLE) {
      PopopxLocationDeniedCard(
        stage = stage,
        onOpenSettings = {
          runCatching { context.startActivity(popopxAppSettingsIntent(context)) }
        },
        modifier = Modifier
          .fillMaxWidth()
          .height(232.dp)
          .padding(horizontal = PopopxSpace.m),
      )
    } else {
      Box(
        Modifier
          .fillMaxWidth()
          .height(232.dp)
          .padding(horizontal = PopopxSpace.m)
      ) {
        Box(
          Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(PopopxRadiusCard))
            .border(PopopxSize.hairline, PopopxSeparator, RoundedCornerShape(PopopxRadiusCard))
        ) {
          PopopxLocationStage(model, Modifier.fillMaxSize())
        }
      }
    }

    // Search field.
    Row(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.s)
        .clip(RoundedCornerShape(PopopxRadiusControl))
        .background(PopopxFieldSurface)
        .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Icon(
        painterResource(MR.images.ic_search),
        contentDescription = stringResource(MR.strings.location_search_places),
        tint = PopopxLabelHint,
        modifier = Modifier.size(PopopxSize.iconM)
      )
      Spacer(Modifier.width(PopopxSpace.xs))
      Box(Modifier.weight(1f)) {
        if (model.query.isEmpty()) {
          Text(stringResource(MR.strings.location_search_prompt), style = PopopxTypeScale.body, color = PopopxLabelHint)
        }
        BasicTextField(
          value = model.query,
          onValueChange = { model.query = it },
          singleLine = true,
          textStyle = PopopxTypeScale.body.copy(color = MaterialTheme.colors.onBackground),
          cursorBrush = SolidColor(PopopxBrand),
          modifier = Modifier.fillMaxWidth(),
        )
      }
    }

    val exact = model.exactLocation
    val queryTrimmed = model.query.trim()
    LazyColumn(
      Modifier
        .fillMaxWidth()
        .weight(1f, fill = false)
        .padding(top = PopopxSpace.xxs)
    ) {
      if (exact != null) {
        item(key = "exact") {
          PopopxLocationExactRow(exact) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            model.stop()
            onSend(exact.payload)
          }
        }
      }
      if (model.isSearching) {
        item(key = "searching") {
          Text(
            stringResource(MR.strings.location_searching),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.secondary,
            modifier = Modifier.padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs)
          )
        }
      } else if (queryTrimmed.isNotEmpty() && model.results.isEmpty()) {
        item(key = "empty") {
          Text(
            stringResource(MR.strings.location_empty),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.secondary,
            modifier = Modifier.padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs)
          )
        }
      } else {
        items(model.results, key = { it.id }) { place ->
          PopopxLocationPlaceRow(
            place = place,
            selected = model.isSelected(place),
            onClick = {
              haptics.performHapticFeedback(HapticFeedbackType.LongPress)
              model.select(place)
            },
          )
        }
      }
    }

    // Footer: the readback of what will actually go out, then the send key.
    Column(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.xs, bottom = PopopxSpace.s)
    ) {
      model.payload?.displayName?.let {
        Text(
          it,
          style = PopopxTypeScale.micro,
          color = PopopxLabelHint,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }
      val enabled = model.payload != null
      Row(
        Modifier
          .fillMaxWidth()
          .padding(top = PopopxSpace.xs)
          .height(PopopxSize.control)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(if (enabled) PopopxBrand else PopopxSeparator)
          .clickable(enabled = enabled) {
            val payload = model.payload ?: return@clickable
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            model.stop()
            onSend(payload)
          },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(painterResource(MR.images.ic_send), null, Modifier.size(PopopxSize.iconM), tint = PopopxOnBrand)
        Spacer(Modifier.width(PopopxSpace.xs))
        Text(stringResource(MR.strings.location_send), style = PopopxTypeScale.headline, color = PopopxOnBrand)
      }
    }
  }
}

private fun popopxAppSettingsIntent(context: Context): Intent =
  Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

@Composable
private fun PopopxLocationDeniedCard(
  stage: PopopxLocationPickerModel.Stage,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier
      .clip(RoundedCornerShape(PopopxRadiusCard))
      .background(PopopxFieldSurface)
      .padding(PopopxSpace.s),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Text(stringResource(MR.strings.location_denied_title), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
    Text(
      stringResource(
        if (stage == PopopxLocationPickerModel.Stage.DENIED) MR.strings.location_stage_denied
        else MR.strings.location_stage_unavailable
      ),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.secondary
    )
    Row(
      Modifier
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxSurface)
        .clickable(onClick = onOpenSettings)
        .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
    ) {
      Text(stringResource(MR.strings.location_open_settings), style = PopopxTypeScale.headline, color = PopopxBrand)
    }
  }
}

@Composable
private fun PopopxLocationStage(model: PopopxLocationPickerModel, modifier: Modifier = Modifier) {
  val haptics = LocalHapticFeedback.current
  Box(modifier) {
    PopopxLocationMap(model, Modifier.fillMaxSize())

    // The centre pin: the pin tip sits in the exact centre of the stage, which is to say on `model.center`.
    val pinScale by animateFloatAsState(
      targetValue = if (model.isPanning) 1.12f else 1f,
      animationSpec = spring(dampingRatio = 0.7f, stiffness = 700f),
    )
    Box(
      Modifier
        .align(Alignment.Center)
        .offset(y = (-17).dp)
        .graphicsLayer {
          scaleX = pinScale
          scaleY = pinScale
          transformOrigin = TransformOrigin(0.5f, 1f)
        }
        .size(34.dp),
      contentAlignment = Alignment.Center
    ) {
      Box(Modifier.offset(y = 12.dp).size(18.dp).background(Color.White, CircleShape))
      Icon(
        painterResource(MR.images.ic_location_on),
        contentDescription = stringResource(MR.strings.location_selected_pin),
        tint = PopopxBrand,
        modifier = Modifier.size(34.dp)
      )
    }

    Box(
      Modifier
        .align(Alignment.BottomEnd)
        .padding(PopopxSpace.xs)
        .size(PopopxSize.hitTarget)
        .clip(CircleShape)
        .background(PopopxBrand)
        .clickable {
          haptics.performHapticFeedback(HapticFeedbackType.LongPress)
          model.recenter()
        },
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painterResource(MR.images.ic_location_on),
        contentDescription = stringResource(MR.strings.location_recenter),
        tint = PopopxOnBrand,
        modifier = Modifier.size(PopopxSize.iconXl)
      )
    }

    // The tile source's policy requires this line; the iOS stage carries Apple's map attribution likewise.
    Text(
      POPOPX_OSM_ATTRIBUTION,
      style = PopopxTypeScale.micro,
      color = PopopxLabelHint,
      modifier = Modifier
        .align(Alignment.BottomStart)
        .padding(PopopxSpace.xxs)
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxSurface.copy(alpha = 0.85f))
        .padding(horizontal = PopopxSpace.xxs, vertical = 1.dp)
    )

    if (model.stage == PopopxLocationPickerModel.Stage.LOCATING) {
      // Before the first fix the stage has no tiles yet, so "still looking" has to be said clearly.
      Box(
        Modifier
          .matchParentSize()
          .background(PopopxSurface.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center
      ) {
        Row(
          Modifier
            .clip(RoundedCornerShape(PopopxRadiusChip))
            .background(PopopxSurface)
            .padding(horizontal = PopopxSpace.xs, vertical = PopopxSpace.xxs),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
        ) {
          Icon(painterResource(MR.images.ic_location_on), null, Modifier.size(PopopxSize.iconS), tint = PopopxLabelHint)
          Text(stringResource(MR.strings.location_stage_locating), style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
        }
      }
    }
  }
}

@Composable
private fun PopopxLocationExactRow(exact: PopopxPickedLocation, onClick: () -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs)
      .heightIn(min = PopopxSize.hitTarget),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Icon(painterResource(MR.images.ic_location_on), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(stringResource(MR.strings.location_exact_row), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
        Text(exact.payload.coordinateString, style = PopopxTypeScale.micro, color = MaterialTheme.colors.secondary)
        exact.accuracyMeters?.let { meters ->
          Text("·", style = PopopxTypeScale.micro, color = MaterialTheme.colors.secondary)
          Text(stringResource(MR.strings.location_accuracy, meters), style = PopopxTypeScale.micro, color = MaterialTheme.colors.secondary)
        }
      }
    }
    Icon(painterResource(MR.images.ic_send), null, Modifier.size(PopopxSize.iconM), tint = PopopxBrand)
  }
}

@Composable
private fun PopopxLocationPlaceRow(place: PopopxNearbyPlace, selected: Boolean, onClick: () -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs)
      .heightIn(min = PopopxSize.hitTarget),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        place.title,
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
      place.subtitle?.let {
        Text(
          it,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.secondary,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
    if (selected) {
      Icon(painterResource(MR.images.ic_check), null, Modifier.size(PopopxSize.iconM), tint = PopopxBrand)
    } else {
      Box(Modifier.size(PopopxSize.iconM).border(PopopxSize.stroke, PopopxSeparator, CircleShape))
    }
  }
}
