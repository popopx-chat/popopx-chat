package chat.popopx.common.secure

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-math lens-glare hotspot detection, ported from
 * `apps/ios/Shared/Features/SecureEphemeral/PopopxGlareDetector.swift`.
 *
 * When someone holds a second phone aimed at the screen, the lens glass in the front camera throws back
 * one very small, very bright, round-edged highlight (a specular hotspot). This detector recognises only
 * that physical phenomenon — zero models, zero weights. The iOS file documents each threshold with its
 * physical reason; the numbers are kept identical here:
 *
 * - `lumaThreshold = 245`: lens glare hitting the sensor clips at the top, so real highlights only fall in
 *   the 245..255 band. The judgement acts on full-range Y (video range is converted first).
 * - `minimumAreaFraction = 0.0005` / `maximumAreaFraction = 0.035`: a spot smaller than the window is a
 *   hot pixel; a blown-out area bigger than the ceiling is a lamp, not someone photographing the screen.
 *   The asymmetry prefers a miss: a false positive destroys a top-secret message half-read.
 * - `minimumCircularity = 0.72` (C = 4πA/P², perimeter as an 8-connected chain: orthogonal 1, diagonal √2).
 *   Honest about what it separates: elongated/jagged shapes from round ones; it cannot separate a square
 *   from a disc.
 * - `consecutiveFramesToFire = 2`: a single bright frame may be someone turning around.
 * - `meanLumaSurgeDelta = 40` **together with** `surgeMinimumSaturation = 0.05`: a flash or fill light both
 *   jumps and clips; the room getting brighter only jumps (auto-exposure compresses the 245 band back).
 * - `surgeWarmupFrames = 10`: exposure/white-balance convergence steps in the first second are the
 *   camera's own doing.
 * - `maximumEdgeLength = 96`: connected components run on a downsampled grid only.
 *
 * Latching: `.glare` is returned exactly once, on the frame where the rule has just become satisfied.
 * `reset()` must be called every time the dialog opens and every time the message changes, otherwise the
 * latch left by the previous round swallows this round's first alert.
 *
 * Threading contract: not thread safe, and deliberately so. All state (mean baseline, streak, latch,
 * per-size buffers) may only be touched on one serial executor — the Android guard's single analysis
 * thread. Two interleaved frames would assemble a mask made of half of each frame, and "two consecutive
 * frames" on such an image is fake.
 *
 * Platform deviations from the iOS file, recorded rather than papered over:
 * - The input is already-extracted luma plane (`ByteArray` + row stride), because on Android the source is
 *   `ImageProxy`'s YUV_420_888 Y plane; the iOS BGRA/BT.601 branch has no consumer here.
 * - The box mean is computed with per-row/per-column sliding sums instead of `vImageBoxConvolve`; the tail
 *   shorter than a full cell takes the mean of its visible pixels (edge-extend differs by at most the tail
 *   width over the full width, as the iOS file itself bounds it).
 * - `ACCELERATION_FAILED` cannot occur (no vImage error path); the entry stays so a reader diffing the two
 *   files does not wonder where it went.
 */
class PopopxGlareConfiguration(
  val lumaThreshold: Int = 245,
  val minimumAreaFraction: Double = 0.0005,
  val maximumAreaFraction: Double = 0.035,
  val minimumCircularity: Double = 0.72,
  val consecutiveFramesToFire: Int = 2,
  val meanLumaSurgeDelta: Double = 40.0,
  val surgeMinimumSaturation: Double = 0.05,
  val surgeWarmupFrames: Int = 10,
  val maximumEdgeLength: Int = 96,
) {
  /** Same sanitising rules as the Swift init: illegal combinations can only ever cause "never fires". */
  internal fun sanitized(): PopopxGlareConfiguration = PopopxGlareConfiguration(
    lumaThreshold = lumaThreshold.coerceIn(0, 255),
    minimumAreaFraction = minimumAreaFraction.coerceIn(0.0, 1.0),
    maximumAreaFraction = maximumAreaFraction.coerceIn(0.0, 1.0),
    minimumCircularity = minimumCircularity.coerceIn(0.0, 1.0),
    consecutiveFramesToFire = max(1, consecutiveFramesToFire),
    meanLumaSurgeDelta = max(0.0, meanLumaSurgeDelta),
    surgeMinimumSaturation = surgeMinimumSaturation.coerceIn(0.0, 1.0),
    // 0 would judge surges before any baseline frame; the floor is 1, the default 10.
    surgeWarmupFrames = max(1, surgeWarmupFrames),
    // A grid too small averages the spot into a smear; 8 is the floor.
    maximumEdgeLength = max(8, maximumEdgeLength),
  )

  companion object {
    val DEFAULT = PopopxGlareConfiguration()
  }
}

enum class PopopxGlareReason {
  /** A consecutive-frame circular overexposed spot — the lens of the phone aimed at the screen. */
  HOTSPOT,

  /** The whole-frame mean surged within one frame and a sufficiently large area of it is clipped. */
  LUMA_SURGE,
}

/** The quantified evidence of the frame at the moment of judgement — measurements of this frame only. */
class PopopxGlareEvidence(
  val reason: PopopxGlareReason,
  val hotspotCount: Int,
  val largestAreaFraction: Double,
  val bestCircularity: Double,
  val meanLuma: Double,
  val saturatedFraction: Double,
  val previousMeanLuma: Double?,
)

sealed class PopopxGlareVerdict {
  object Clear : PopopxGlareVerdict()
  class Glare(val evidence: PopopxGlareEvidence) : PopopxGlareVerdict()

  val isGlare: Boolean get() = this is Glare
}

/** Why a frame was not detected; `CLEAR` means "looked, and the picture is clean", these mean "could not look". */
enum class PopopxGlareSkipReason {
  /** The luma plane description is inconsistent (stride shorter than width, or short buffer). */
  UNSUPPORTED_PIXEL_FORMAT,
  BASE_ADDRESS_UNAVAILABLE,
  /** Degenerate width/height (≤ 3): there is no such thing as a grid. */
  EMPTY_FRAME,
  ACCELERATION_FAILED,
}

class PopopxGlareDetector(configuration: PopopxGlareConfiguration = PopopxGlareConfiguration.DEFAULT) {
  private val settings = configuration.sanitized()

  /** Full-range cutoff: "luma > threshold" folded into `raw >= cutoff`. */
  private val fullRangeCutoff: Int = settings.lumaThreshold + 1

  /** Video-range: raw v = 16 + f·219/255, so the 245 line folds back to 227 (rounded down, then +1). */
  private val videoRangeCutoff: Int =
    floor(16.0 + settings.lumaThreshold.toDouble() * 219.0 / 255.0).toInt() + 1

  /** The most recent "could not look" reason; nil after a frame has been successfully analysed. */
  var lastSkipReason: PopopxGlareSkipReason? = null
    private set

  // Frame-size derived quantities (recomputed only when the size changes).
  private var frameWidth = 0
  private var frameHeight = 0
  private var stride = 1
  private var kernelSize = 1
  private var gridWidth = 0
  private var gridHeight = 0
  private var cellCount = 0

  // Buffers, reused every frame; reallocated only when the size changes.
  private var mask = ByteArray(0)
  private var smoothed = ByteArray(0)
  private var rowPrefix = IntArray(0)
  private var colPrefix = IntArray(0)
  private var grid = ByteArray(0)
  private var labels = IntArray(0)
  private var boundary = ByteArray(0)
  private var unionParent = IntArray(0)
  private var blobArea = IntArray(0)
  private var blobPerimeter = IntArray(0)
  private val histogram = IntArray(256)

  // Inter-frame history.
  private var previousMeanLuma: Double? = null
  private var hotspotStreak = 0
  private var episodeReported = false

  /** Successfully analysed frames only (refused frames gave no luminance and are not counted). */
  private var analyzedFrames = 0

  /** Clears the inter-frame history; call on every dialog open and every message change. */
  fun reset() {
    previousMeanLuma = null
    hotspotStreak = 0
    episodeReported = false
    analyzedFrames = 0
  }

  /**
   * Process one luma plane. [luma] holds unsigned Y values (0..255). [videoRange] selects the conversion
   * `(v-16)·255/219` for both the mean and the clipping line — without it the 245 line can never light up
   * on the most common camera output (video-range Y tops out at 235).
   */
  fun process(luma: ByteArray, width: Int, height: Int, rowStride: Int = width, videoRange: Boolean = false): PopopxGlareVerdict {
    if (width <= 3 || height <= 3) return refuse(PopopxGlareSkipReason.EMPTY_FRAME)
    if (rowStride < width || luma.size < rowStride * height) {
      return refuse(PopopxGlareSkipReason.UNSUPPORTED_PIXEL_FORMAT)
    }
    prepare(width, height)

    val cutoff = if (videoRange) videoRangeCutoff else fullRangeCutoff

    // 1) One histogram scan yields both the mean and the overexposure ratio (before thresholding).
    histogram.fill(0)
    var index = 0
    for (y in 0 until height) {
      val row = y * rowStride
      for (x in 0 until width) {
        histogram[luma[row + x].toInt() and 0xff] += 1
        index += 1
      }
    }
    var weighted = 0.0
    var clipped = 0.0
    var counted = 0.0
    for (value in 0 until 256) {
      val occurrences = histogram[value]
      if (occurrences == 0) continue
      weighted += value.toDouble() * occurrences
      counted += occurrences
      if (value >= cutoff) clipped += occurrences
    }
    if (counted <= 0.0 || index <= 0) return refuse(PopopxGlareSkipReason.EMPTY_FRAME)
    val rawMean = weighted / counted
    val meanLuma = if (videoRange) {
      ((rawMean - 16.0) * 255.0 / 219.0).coerceIn(0.0, 255.0)
    } else {
      rawMean.coerceIn(0.0, 255.0)
    }
    val saturatedFraction = clipped / counted

    // 2) Threshold into our own mask (compact row stride = width).
    for (y in 0 until height) {
      val row = y * rowStride
      val out = y * width
      for (x in 0 until width) {
        val value = luma[row + x].toInt() and 0xff
        mask[out + x] = if (value >= cutoff) 255.toByte() else 0
      }
    }

    // 3) Integer mean downsampling + "more than half" re-threshold → the grid.
    reduceMaskToGrid()
    // 4) Connected components + area window + circularity.
    val hotspots = analyseBlobs()

    // 5) The two rules + the latch. The surge rule needs "jumped enough", "clipped widely enough" and
    // "past the first few frames" at once; each of the three alone has known false-positive sources.
    val surgeArmed = analyzedFrames > settings.surgeWarmupFrames
    val previous = previousMeanLuma
    val surged = surgeArmed && previous != null &&
      meanLuma - previous >= settings.meanLumaSurgeDelta &&
      saturatedFraction >= settings.surgeMinimumSaturation

    if (hotspots.count > 0) hotspotStreak += 1 else hotspotStreak = 0
    // The latch is released only by "this frame has no evidence at all"; a spot still present, or a surge
    // still in progress, does not release it — releasing would repeat the receipt every frame.
    if (hotspots.count == 0 && !surged) episodeReported = false
    lastSkipReason = null
    previousMeanLuma = meanLuma
    analyzedFrames += 1

    if (!episodeReported) {
      if (hotspotStreak >= settings.consecutiveFramesToFire) {
        episodeReported = true
        return PopopxGlareVerdict.Glare(
          evidence(PopopxGlareReason.HOTSPOT, hotspots, meanLuma, saturatedFraction, previous)
        )
      }
      if (surged) {
        episodeReported = true
        return PopopxGlareVerdict.Glare(
          evidence(PopopxGlareReason.LUMA_SURGE, hotspots, meanLuma, saturatedFraction, previous)
        )
      }
    }
    return PopopxGlareVerdict.Clear
  }

  private fun evidence(
    reason: PopopxGlareReason,
    hotspots: HotspotSummary,
    meanLuma: Double,
    saturatedFraction: Double,
    previousMeanLuma: Double?,
  ) = PopopxGlareEvidence(
    reason = reason,
    hotspotCount = hotspots.count,
    largestAreaFraction = hotspots.largestAreaFraction,
    bestCircularity = hotspots.bestCircularity,
    meanLuma = meanLuma,
    saturatedFraction = saturatedFraction,
    previousMeanLuma = previousMeanLuma,
  )

  private fun prepare(width: Int, height: Int) {
    if (width == frameWidth && height == frameHeight) return
    frameWidth = width
    frameHeight = height
    val longest = max(width, height)
    var step = ceil(longest.toDouble() / settings.maximumEdgeLength).toInt()
    if (step < 1) step = 1
    if (step % 2 == 0) step += 1
    stride = step
    var kernel = min(step, max(1, min(width, height)))
    if (kernel % 2 == 0) kernel -= 1
    kernelSize = max(1, kernel)
    gridWidth = (width + stride - 1) / stride
    gridHeight = (height + stride - 1) / stride
    cellCount = gridWidth * gridHeight
    mask = ByteArray(width * height)
    smoothed = ByteArray(if (kernelSize > 1) width * height else 0)
    rowPrefix = IntArray(width + 1)
    colPrefix = IntArray(if (kernelSize > 1) height + 1 else 0)
    grid = ByteArray(cellCount)
    labels = IntArray(cellCount)
    boundary = ByteArray(cellCount)
    unionParent = IntArray(cellCount + 1)
    blobArea = IntArray(cellCount + 1)
    blobPerimeter = IntArray(cellCount + 1)
  }

  /**
   * Box integer mean + "more than half" re-threshold, folding the mask into the grid. The sampling centre
   * is `col*stride + stride/2`, one-to-one with an odd kernel's coverage; the tail shorter than a full
   * cell takes the mean of its visible pixels (the iOS edge-extend bound applies).
   */
  private fun reduceMaskToGrid() {
    val sampling: ByteArray
    if (kernelSize > 1) {
      val half = kernelSize / 2
      // Horizontal pass with edge-clamped windows, via per-row prefix sums.
      for (y in 0 until frameHeight) {
        val rowStart = y * frameWidth
        rowPrefix[0] = 0
        for (x in 0 until frameWidth) {
          rowPrefix[x + 1] = rowPrefix[x] + (mask[rowStart + x].toInt() and 0xff)
        }
        for (x in 0 until frameWidth) {
          val lo = max(0, x - half)
          val hi = min(frameWidth - 1, x + half)
          smoothed[rowStart + x] = ((rowPrefix[hi + 1] - rowPrefix[lo]) / kernelSize).toByte()
        }
      }
      // Vertical pass.
      for (x in 0 until frameWidth) {
        colPrefix[0] = 0
        for (y in 0 until frameHeight) {
          colPrefix[y + 1] = colPrefix[y] + (smoothed[y * frameWidth + x].toInt() and 0xff)
        }
        for (y in 0 until frameHeight) {
          val lo = max(0, y - half)
          val hi = min(frameHeight - 1, y + half)
          smoothed[y * frameWidth + x] = ((colPrefix[hi + 1] - colPrefix[lo]) / kernelSize).toByte()
        }
      }
      sampling = smoothed
    } else {
      sampling = mask
    }
    var cell = 0
    for (row in 0 until gridHeight) {
      val centerY = min(row * stride + stride / 2, frameHeight - 1)
      val rowStart = centerY * frameWidth
      for (column in 0 until gridWidth) {
        val centerX = min(column * stride + stride / 2, frameWidth - 1)
        grid[cell] = if ((sampling[rowStart + centerX].toInt() and 0xff) >= GRID_HALF_POINT) 255.toByte() else 0
        cell += 1
      }
    }
  }

  /** Two-pass union-find labelling → area and 8-connected chain perimeter per blob → window + circularity. */
  private fun analyseBlobs(): HotspotSummary {
    val summary = HotspotSummary()
    if (cellCount <= 0) return summary
    labels.fill(0)
    var nextLabel = 1

    for (row in 0 until gridHeight) {
      val rowStart = row * gridWidth
      for (column in 0 until gridWidth) {
        val i = rowStart + column
        if (grid[i].toInt() == 0) continue
        val above = if (row > 0) labels[i - gridWidth] else 0
        val behind = if (column > 0) labels[i - 1] else 0
        when {
          above == 0 && behind == 0 -> {
            labels[i] = nextLabel
            unionParent[nextLabel] = nextLabel
            nextLabel += 1
          }
          above == 0 -> labels[i] = behind
          behind == 0 -> labels[i] = above
          else -> {
            labels[i] = above
            merge(above, behind)
          }
        }
      }
    }

    for (i in 0 until cellCount) {
      val label = labels[i]
      if (label == 0) continue
      val root = root(label)
      labels[i] = root
      blobArea[root] += 1
    }

    // Perimeter as an 8-connected chain length: orthogonal step 1, diagonal step √2 (fixed point 1000/1414).
    // Counting border edges instead is an L1 metric that drops a disc's ceiling from 1 to π²/16 ≈ 0.62 and
    // would reject every real round spot while letting axis-aligned squares through — the rule inverted.
    boundary.fill(0)
    for (row in 0 until gridHeight) {
      val rowStart = row * gridWidth
      for (column in 0 until gridWidth) {
        val i = rowStart + column
        val label = labels[i]
        if (label == 0) continue
        val openUp = row == 0 || labels[i - gridWidth] != label
        val openDown = row == gridHeight - 1 || labels[i + gridWidth] != label
        val openLeft = column == 0 || labels[i - 1] != label
        val openRight = column == gridWidth - 1 || labels[i + 1] != label
        if (openUp || openDown || openLeft || openRight) boundary[i] = 1
      }
    }
    // Each adjacent pair of border cells is counted once: only forward directions, same label, so two
    // touching spots do not borrow perimeter from each other.
    for (row in 0 until gridHeight) {
      val rowStart = row * gridWidth
      for (column in 0 until gridWidth) {
        val i = rowStart + column
        if (boundary[i].toInt() == 0) continue
        val label = labels[i]
        var steps = 0
        if (column + 1 < gridWidth && boundary[i + 1].toInt() != 0 && labels[i + 1] == label) {
          steps += ORTHOGONAL_STEP
        }
        if (row + 1 < gridHeight) {
          if (boundary[i + gridWidth].toInt() != 0 && labels[i + gridWidth] == label) {
            steps += ORTHOGONAL_STEP
          }
          if (column > 0 && boundary[i + gridWidth - 1].toInt() != 0 && labels[i + gridWidth - 1] == label) {
            steps += DIAGONAL_STEP
          }
          if (column + 1 < gridWidth && boundary[i + gridWidth + 1].toInt() != 0 && labels[i + gridWidth + 1] == label) {
            steps += DIAGONAL_STEP
          }
        }
        blobPerimeter[label] += steps
      }
    }

    // Area ratio denominator is the grid's cell count: the grid tiles the whole frame, so cells/total is
    // exactly pixels/whole-frame pixels.
    val totalCells = gridWidth.toDouble() * gridHeight.toDouble()
    for (label in 1 until nextLabel) {
      val area = blobArea[label]
      blobArea[label] = 0
      val perimeter = blobPerimeter[label]
      blobPerimeter[label] = 0
      if (area <= 0 || perimeter <= 0) continue
      val fraction = area.toDouble() / totalCells
      if (fraction < settings.minimumAreaFraction || fraction > settings.maximumAreaFraction) continue
      val edges = perimeter.toDouble() / PERIMETER_UNIT
      val circularity = min(1.0, (4.0 * PI * area.toDouble()) / (edges * edges))
      if (circularity < settings.minimumCircularity) continue
      summary.count += 1
      summary.largestAreaFraction = max(summary.largestAreaFraction, fraction)
      summary.bestCircularity = max(summary.bestCircularity, circularity)
    }
    return summary
  }

  private fun root(label: Int): Int {
    var current = label
    while (unionParent[current] != current) {
      val grandparent = unionParent[unionParent[current]]
      unionParent[current] = grandparent
      current = grandparent
    }
    return current
  }

  private fun merge(first: Int, second: Int) {
    val firstRoot = root(first)
    val secondRoot = root(second)
    if (firstRoot == secondRoot) return
    // Larger root hangs under smaller: indices decrease monotonically, cycles are impossible.
    if (firstRoot < secondRoot) unionParent[secondRoot] = firstRoot else unionParent[firstRoot] = secondRoot
  }

  /**
   * A stretch of unreadable frames equals "this stretch was not seen": the consecutive-frame count must
   * rebuild, and the mean baseline cannot be faked with an old frame.
   */
  private fun refuse(reason: PopopxGlareSkipReason): PopopxGlareVerdict {
    lastSkipReason = reason
    reset()
    return PopopxGlareVerdict.Clear
  }

  private class HotspotSummary {
    var count = 0
    var largestAreaFraction = 0.0
    var bestCircularity = 0.0
  }

  private companion object {
    /** The mask holds only 0/255, so "more than half" = mean ≥ 127.5 → mean ≥ 128. */
    const val GRID_HALF_POINT = 128

    /** Perimeter fixed point: 1 cell edge = 1000; √2 ≈ 1414 (error ~0.00007, fifth decimal of C). */
    const val PERIMETER_UNIT = 1000.0
    const val ORTHOGONAL_STEP = 1000
    const val DIAGONAL_STEP = 1414
  }
}
