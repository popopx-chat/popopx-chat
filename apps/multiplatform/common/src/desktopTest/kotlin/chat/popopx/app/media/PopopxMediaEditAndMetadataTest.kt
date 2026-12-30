package chat.popopx.app.media

import chat.popopx.common.media.PopopxMetadataSanitizer
import chat.popopx.common.media.PopopxMp4MetadataSanitizer
import chat.popopx.common.media.edit.PopopxEditGeometry
import chat.popopx.common.media.edit.PopopxEditPoint
import chat.popopx.common.media.edit.PopopxImageEditPlan
import chat.popopx.common.media.edit.PopopxCropRatio
import chat.popopx.common.media.edit.PopopxCropRect
import chat.popopx.common.media.edit.PopopxDoodleStroke
import chat.popopx.common.media.edit.PopopxEraseStroke
import chat.popopx.common.media.edit.PopopxMosaicMode
import chat.popopx.common.media.edit.PopopxMosaicRenderer
import chat.popopx.common.media.edit.PopopxMosaicStroke
import chat.popopx.common.media.edit.PopopxMosaicStrokePixels
import chat.popopx.common.media.edit.PopopxPixelPoint
import chat.popopx.common.media.edit.PopopxPixelRect
import chat.popopx.common.media.edit.PopopxResolvedLayer
import chat.popopx.common.media.edit.PopopxTextAnnotation
import chat.popopx.common.media.edit.PopopxTrimRangeMs
import chat.popopx.common.media.edit.PopopxVideoEditPlan
import chat.popopx.common.media.edit.popopxDeleteMediaEditTemp
import chat.popopx.common.media.edit.popopxExportEditedImage
import chat.popopx.common.media.edit.popopxIsMediaEditTemp
import chat.popopx.common.media.edit.popopxSanitizeImageFile
import chat.popopx.common.media.edit.resolveImageComposition
import com.popopxchat.popopx.withTempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PopopxMediaEditAndMetadataTest {
  // MARK: - Geometry

  @Test
  fun rotationMovesPointsCropStrokesAndTextTogether() {
    assertEquals(PopopxEditPoint(1f, 0f), PopopxEditGeometry.rotatePoint(PopopxEditPoint(0f, 0f), 1))
    assertEquals(PopopxEditPoint(1f, 1f), PopopxEditGeometry.rotatePoint(PopopxEditPoint(0f, 0f), 2))
    assertEquals(PopopxEditPoint(0f, 1f), PopopxEditGeometry.rotatePoint(PopopxEditPoint(0f, 0f), 3))
    val topLeft = PopopxEditPoint(0f, 0f)
    for (turn in 0..3) {
      val once = PopopxEditGeometry.rotatePoint(topLeft, 1)
      assertEquals(PopopxEditGeometry.rotatePoint(topLeft, turn + 1), PopopxEditGeometry.rotatePoint(once, turn))
    }
    val crop = PopopxCropRect(0.1f, 0.2f, 0.6f, 0.7f)
    var rotated = crop
    repeat(4) { rotated = PopopxEditGeometry.rotateCrop(rotated, 1) }
    assertEquals(crop.left, rotated.left, 1e-4f)
    assertEquals(crop.top, rotated.top, 1e-4f)
    assertEquals(crop.right, rotated.right, 1e-4f)
    assertEquals(crop.bottom, rotated.bottom, 1e-4f)

    val plan = PopopxImageEditPlan(
      crop = crop,
      doodles = listOf(PopopxDoodleStroke(listOf(PopopxEditPoint(0.2f, 0.3f)))),
      mosaics = listOf(PopopxMosaicStroke(listOf(PopopxEditPoint(0.4f, 0.5f)))),
      texts = listOf(PopopxTextAnnotation("t1", "hi", 0.25f, 0.75f, rotationDegrees = 15f)),
    )
    var turned = plan.rotatedClockwise()
    assertEquals(1, turned.rotationQuarterTurns)
    assertEquals(PopopxEditGeometry.rotateCrop(crop, 1), turned.crop)
    assertEquals(PopopxEditGeometry.rotatePoint(PopopxEditPoint(0.2f, 0.3f), 1), turned.doodles[0].points[0])
    assertEquals(PopopxEditGeometry.rotatePoint(PopopxEditPoint(0.4f, 0.5f), 1), turned.mosaics[0].points[0])
    val text = turned.texts[0]
    val expectedTextPoint = PopopxEditGeometry.rotatePoint(PopopxEditPoint(0.25f, 0.75f), 1)
    assertEquals(expectedTextPoint.x, text.x, 1e-4f)
    assertEquals(expectedTextPoint.y, text.y, 1e-4f)
    assertEquals(105f, text.rotationDegrees, 1e-4f)

    repeat(3) { turned = turned.rotatedClockwise() }
    assertEquals(0, turned.rotationQuarterTurns)
    assertEquals(crop.left, turned.crop.left, 1e-4f)
    assertEquals(plan.doodles[0].points[0].x, turned.doodles[0].points[0].x, 1e-4f)
    assertEquals(15f, turned.texts[0].rotationDegrees, 1e-4f)
  }

  @Test
  fun ratioCropAccountsForImageAspectAndStaysInsideTheImage() {
    val square = PopopxEditGeometry.cropForRatio(400, 300, PopopxCropRatio.SQUARE)
    assertEquals(0.75f, square.width, 1e-4f)
    assertEquals(1f, square.height, 1e-4f)
    assertEquals(0.125f, square.left, 1e-4f)
    assertEquals(0.875f, square.right, 1e-4f)
    assertEquals(PopopxPixelRect(50, 0, 300, 300), PopopxEditGeometry.cropToPixels(square, 400, 300))

    val fullFourThree = PopopxEditGeometry.cropForRatio(400, 300, PopopxCropRatio.FOUR_THREE)
    assertEquals(0f, fullFourThree.left, 1e-5f)
    assertEquals(1f, fullFourThree.right, 1e-5f)
    assertEquals(0f, fullFourThree.top, 1e-5f)
    assertEquals(1f, fullFourThree.bottom, 1e-5f)

    val wide = PopopxEditGeometry.cropForRatio(400, 300, PopopxCropRatio.SIXTEEN_NINE)
    assertEquals(1f, wide.width, 1e-4f)
    assertEquals(0.75f, wide.height, 1e-4f)
    assertEquals(0.125f, wide.top, 1e-4f)
    assertEquals(0.875f, wide.bottom, 1e-4f)
    val widePixels = PopopxEditGeometry.cropToPixels(wide, 400, 300)
    assertEquals(PopopxPixelRect(0, 38, 400, 225), widePixels)
    assertEquals(1.7778f, widePixels.width.toFloat() / widePixels.height, 1e-3f)

    assertEquals(PopopxCropRect.FULL, PopopxEditGeometry.cropForRatio(400, 300, PopopxCropRatio.FREE))
    val clamped = PopopxEditGeometry.cropForRatio(400, 300, PopopxCropRatio.SQUARE, centerX = 0.99f, centerY = -5f)
    assertTrue(clamped.left >= 0f && clamped.right <= 1f)
    assertTrue(clamped.top >= 0f && clamped.bottom <= 1f)
    assertEquals(1f, clamped.right, 1e-4f)
    assertEquals(0.25f, clamped.left, 1e-4f)
    assertEquals(0f, clamped.top, 1e-4f)
  }

  @Test
  fun cropMappingAndBezierFlatteningStayInBounds() {
    val crop = PopopxCropRect(0.25f, 0.25f, 0.75f, 0.75f)
    val start = PopopxEditGeometry.fromCropNormalized(0f, 0f, crop)
    assertEquals(0.25f, start.x, 1e-4f)
    assertEquals(0.25f, start.y, 1e-4f)
    val center = PopopxEditGeometry.fromCropNormalized(0.5f, 0.5f, crop)
    assertEquals(0.5f, center.x, 1e-4f)
    assertEquals(0.5f, center.y, 1e-4f)
    val back = PopopxEditGeometry.toCropNormalized(PopopxEditPoint(0.75f, 0.75f), crop)
    assertEquals(1f, back.x, 1e-4f)
    assertEquals(1f, back.y, 1e-4f)

    val line = PopopxEditGeometry.flattenStroke(listOf(PopopxEditPoint(0f, 0f), PopopxEditPoint(1f, 1f)), 4)
    assertEquals(2, line.size)
    val curve = PopopxEditGeometry.flattenStroke(
      listOf(PopopxEditPoint(0f, 0f), PopopxEditPoint(0.5f, 1f), PopopxEditPoint(1f, 0f)),
      stepsPerSegment = 8,
    )
    assertEquals(9, curve.size)
    assertEquals(PopopxEditPoint(0f, 0f), curve.first())
    assertEquals(1f, curve.last().x, 1e-4f)
    assertEquals(0f, curve.last().y, 1e-4f)
    assertTrue(curve.any { it.y > 0.4f })
    assertTrue(PopopxEditGeometry.flattenStroke(emptyList()).isEmpty())
  }

  // MARK: - Composition

  @Test
  fun compositionUsesCropCoordinatesAndOrdersLayersBackToFront() {
    val plan = PopopxImageEditPlan(
      crop = PopopxCropRect(0.25f, 0f, 0.75f, 1f),
      cropRatio = PopopxCropRatio.SQUARE,
      texts = listOf(PopopxTextAnnotation("t", "label", 0.5f, 0.5f, scale = 2f, textSize = 0.1f)),
      doodles = listOf(
        PopopxDoodleStroke(
          points = listOf(PopopxEditPoint(0.25f, 0f), PopopxEditPoint(0.75f, 1f)),
          colorArgb = 0xFF112233.toInt(),
          width = 0.02f,
        )
      ),
      mosaics = listOf(
        PopopxMosaicStroke(points = listOf(PopopxEditPoint(0.5f, 0.5f)), mode = PopopxMosaicMode.BLUR, size = 0.1f)
      ),
    )
    val composition = resolveImageComposition(plan, orientedWidth = 1000, orientedHeight = 500, maxDimension = 500)
    assertEquals(PopopxPixelRect(250, 0, 500, 500), composition.cropPixels)
    assertEquals(500, composition.outputWidth)
    assertEquals(500, composition.outputHeight)
    assertEquals(3, composition.layers.size)
    val mosaic = composition.layers[0] as PopopxResolvedLayer.Mosaic
    assertEquals(PopopxMosaicMode.BLUR, mosaic.stroke.mode)
    assertEquals(PopopxPixelPoint(250f, 250f), mosaic.stroke.points[0])
    assertEquals(25f, mosaic.stroke.radiusPx, 1e-3f)
    val doodle = composition.layers[1] as PopopxResolvedLayer.Doodle
    assertEquals(PopopxPixelPoint(0f, 0f), doodle.points.first())
    assertEquals(PopopxPixelPoint(500f, 500f), doodle.points.last())
    assertEquals(10f, doodle.strokeWidthPx, 1e-3f)
    assertEquals(0xFF112233.toInt(), doodle.colorArgb)
    val text = composition.layers[2] as PopopxResolvedLayer.Text
    assertEquals(PopopxPixelPoint(250f, 250f), text.center)
    assertEquals(100f, text.textSizePx, 1e-3f)
    assertEquals("label", text.annotation.text)
  }

  @Test
  fun compositionHandlesRotationAndOutputScaling() {
    val plan = PopopxImageEditPlan(
      rotationQuarterTurns = 1,
      crop = PopopxCropRect(0f, 0f, 1f, 1f),
      doodles = listOf(PopopxDoodleStroke(listOf(PopopxEditPoint(0.1f, 0.2f)), width = 0.01f)),
    )
    // The rotated image is 500 x 1000 (the original was 1000 x 500); maxDimension 250 scales by 0.5.
    val composition = resolveImageComposition(plan, orientedWidth = 500, orientedHeight = 1000, maxDimension = 250)
    assertEquals(1, composition.rotationQuarterTurns)
    assertEquals(125, composition.outputWidth)
    assertEquals(250, composition.outputHeight)
    val doodle = composition.layers.single() as PopopxResolvedLayer.Doodle
    assertEquals(12.5f, doodle.points[0].x, 1e-3f)
    assertEquals(50f, doodle.points[0].y, 1e-3f)
    assertEquals(1.25f, doodle.strokeWidthPx, 1e-3f)
  }

  @Test
  fun compositionEnforcesSelectedAspectRatioFromExactImageDimensions() {
    // A preview-scaled crop can be a pixel off a 1:1 ratio; export resolves it against the real size.
    val plan = PopopxImageEditPlan(
      crop = PopopxCropRect(0f, 0.126f, 1f, 0.874f),
      cropRatio = PopopxCropRatio.SQUARE,
    )
    val composition = resolveImageComposition(plan, orientedWidth = 2400, orientedHeight = 3200, maxDimension = 2048)
    assertEquals(PopopxPixelRect(0, 400, 2400, 2400), composition.cropPixels)
    assertEquals(2048, composition.outputWidth)
    assertEquals(2048, composition.outputHeight)
  }

  // MARK: - Mosaic kernels

  @Test
  fun pixelateMasksOnlyTheBrushAndAveragesWholeBlocks() {
    val width = 8
    val height = 8
    val pixels = IntArray(width * height) { index ->
      val x = index % width
      val y = index / width
      if ((x + y) % 2 == 0) 0xFFFF0000.toInt() else 0xFF0000FF.toInt()
    }
    assertContentEquals(pixels, PopopxMosaicRenderer.apply(pixels, width, height, emptyList()))
    val stroke = PopopxMosaicStrokePixels(
      points = listOf(PopopxPixelPoint(4f, 4f)),
      radiusPx = 2f,
      mode = PopopxMosaicMode.PIXELATE,
    )
    val mask = PopopxMosaicRenderer.brushMask(stroke.points, stroke.radiusPx, width, height)
    assertTrue(mask[4 * width + 4])
    assertFalse(mask[0])
    val result = PopopxMosaicRenderer.apply(pixels, width, height, listOf(stroke))
    // Centre is masked and receives the average of its 3x3 block (aligned block size = round(2*1.4)=3).
    val blockAverage = averageOf(pixels, width, height, 3, 3, 6, 6)
    assertEquals(blockAverage, result[4 * width + 4])
    assertFalse(result.contentEquals(pixels))
    // Every unmasked pixel stays untouched.
    for (i in pixels.indices) if (!mask[i]) assertEquals(pixels[i], result[i])
  }

  @Test
  fun blurSoftensOnlyMaskedPixelsAndLeavesTheRestIntact() {
    val width = 5
    val height = 1
    val pixels = intArrayOf(
      0xFF000000.toInt(),
      0xFF000000.toInt(),
      0xFFFFFFFF.toInt(),
      0xFF000000.toInt(),
      0xFF000000.toInt(),
    )
    val mask = BooleanArray(width) { it == 2 }
    val blurred = PopopxMosaicRenderer.gaussianBlur(
      pixels,
      width,
      height,
      PopopxPixelRect(0, 0, width, height),
      radius = 1,
      mask = mask,
    )
    assertEquals(pixels[0], blurred[0])
    assertEquals(pixels[1], blurred[1])
    assertEquals(pixels[3], blurred[3])
    assertEquals(pixels[4], blurred[4])
    val centre = blurred[2]
    assertTrue(centre != pixels[2])
    val red = (centre ushr 16) and 0xFF
    assertTrue(red in 1..254)

    val allMask = BooleanArray(width) { true }
    val all = PopopxMosaicRenderer.gaussianBlur(
      pixels.copyOf(),
      width,
      height,
      PopopxPixelRect(0, 0, width, height),
      radius = 1,
      mask = null,
    )
    assertEquals(0, (all[0] ushr 16) and 0xFF)
    assertEquals(0, (all[4] ushr 16) and 0xFF)
    val fullMask = PopopxMosaicRenderer.gaussianBlur(
      pixels.copyOf(),
      width,
      height,
      PopopxPixelRect(0, 0, width, height),
      radius = 1,
      mask = allMask,
    )
    assertContentEquals(all, fullMask)
  }

  @Test
  fun brushMaskFollowsSegmentsAndTransformsToPixels() {
    val mask = PopopxMosaicRenderer.brushMask(
      listOf(PopopxPixelPoint(1f, 5f), PopopxPixelPoint(9f, 5f)),
      radiusPx = 1f,
      width = 12,
      height = 10,
    )
    assertTrue(mask[5 * 12 + 5])
    assertFalse(mask[1 * 12 + 5])
    val plan = PopopxImageEditPlan(
      mosaics = listOf(
        PopopxMosaicStroke(
          points = listOf(PopopxEditPoint(0.25f, 0.25f), PopopxEditPoint(0.75f, 0.25f)),
          size = 0.2f,
        )
      )
    )
    val composition = resolveImageComposition(plan, 100, 100, maxDimension = 100)
    val stroke = (composition.layers.single() as PopopxResolvedLayer.Mosaic).stroke
    assertEquals(10f, stroke.radiusPx, 1e-3f)
    assertEquals(PopopxPixelPoint(25f, 25f), stroke.points[0])
    assertEquals(PopopxPixelPoint(75f, 25f), stroke.points[1])
  }

  private fun averageOf(
    pixels: IntArray,
    width: Int,
    height: Int,
    left: Int,
    top: Int,
    right: Int,
    bottom: Int,
  ): Int {
    var a = 0L
    var r = 0L
    var g = 0L
    var b = 0L
    var count = 0L
    for (y in top until minOf(bottom, height)) for (x in left until minOf(right, width)) {
      val color = pixels[y * width + x]
      a += (color ushr 24) and 0xFF
      r += (color ushr 16) and 0xFF
      g += (color ushr 8) and 0xFF
      b += color and 0xFF
      count += 1
    }
    return (((a / count).toInt() and 0xFF) shl 24) or
      (((r / count).toInt() and 0xFF) shl 16) or
      (((g / count).toInt() and 0xFF) shl 8) or
      ((b / count).toInt() and 0xFF)
  }

  // MARK: - Metadata sanitizer

  private fun jpegSegment(marker: Int, payload: ByteArray): ByteArray =
    concat(
      raw(0xFF, marker and 0xFF),
      raw((payload.size + 2) shr 8 and 0xFF, (payload.size + 2) and 0xFF),
      payload,
    )

  private fun sampleJpeg(extraSegments: Array<ByteArray> = emptyArray()): ByteArray {
    val jfif = jpegSegment(0xE0, concat(ascii("JFIF"), raw(0, 1, 1, 0, 0, 1, 0, 1, 0, 0)))
    val app1Exif = jpegSegment(
      0xE1,
      concat(ascii("Exif"), raw(0, 0, 0x4D, 0x4D), ascii("GPSLatitude=31.23;Model=PHONE-9;DateTime=2026:01:02 03:04:05")),
    )
    val app1Xmp = jpegSegment(0xE1, concat(ascii("http://ns.adobe.com/xap/1.0/"), raw(0), ascii("<x:xmpmeta>GPS</x:xmpmeta>")))
    val app13 = jpegSegment(0xED, ascii("Photoshop 3.0 IPTC"))
    val comment = jpegSegment(0xFE, ascii("device fingerprint"))
    val app0Jfxx = jpegSegment(0xE0, concat(ascii("JFXX"), raw(0, 0x10)))
    val app2Icc = jpegSegment(0xE2, concat(ascii("ICC_PROFILE"), raw(0, 1, 1), ascii("icc-bytes")))
    val app2Other = jpegSegment(0xE2, ascii("MPF"))
    val sosHeader = raw(0xFF, 0xDA, 0x00, 0x0C, 0x03, 0x01, 0x00, 0x02, 0x11, 0x03, 0x11, 0x00, 0x3F, 0x00)
    val entropy = ByteArray(32) { (it * 3 + 1).toByte() }
    return concat(
      raw(0xFF, 0xD8),
      jfif,
      app1Exif,
      app1Xmp,
      app13,
      comment,
      app0Jfxx,
      app2Icc,
      app2Other,
      *extraSegments,
      sosHeader,
      entropy,
      raw(0xFF, 0xD9),
    )
  }

  @Test
  fun jpegSanitizerDropsLocationDeviceTimeAndKeepsFramingAndIcc() {
    val source = sampleJpeg()
    assertTrue(PopopxMetadataSanitizer.hasPrivateMetadata(source))
    assertTrue(PopopxMetadataSanitizer.isJpeg(source))
    val clean = PopopxMetadataSanitizer.sanitize(source)
    assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(clean))
    assertFalse(indexOfBytes(clean, ascii("Exif")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("GPSLatitude")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("xmpmeta")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("device fingerprint")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("JFXX")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("MPF")) >= 0)
    assertTrue(indexOfBytes(clean, ascii("JFIF")) >= 0)
    assertTrue(indexOfBytes(clean, ascii("ICC_PROFILE")) >= 0)
    val sosIndex = indexOfBytes(clean, raw(0xFF, 0xDA))
    assertTrue(sosIndex > 0)
    assertContentEquals(source.copyOfRange(source.size - 34, source.size), clean.copyOfRange(clean.size - 34, clean.size))
    assertContentEquals(clean, PopopxMetadataSanitizer.sanitize(clean))
  }

  @Test
  fun pngSanitizerRemovesTextExifAndTimeChunksOnly() {
    fun be32(value: Int) = raw(
      value ushr 24 and 0xFF,
      value ushr 16 and 0xFF,
      value ushr 8 and 0xFF,
      value and 0xFF,
    )
    fun chunk(type: String, payload: ByteArray): ByteArray =
      concat(be32(payload.size), ascii(type), payload, raw(1, 2, 3, 4))
    val ihdr = chunk("IHDR", ByteArray(13) { it.toByte() })
    val text = chunk("tEXt", concat(ascii("Comment"), raw(0), ascii("GPS 31.23 device PHONE-9")))
    val ztxt = chunk("zTXt", concat(ascii("Raw profile"), raw(0, 0), ascii("exif")))
    val itxt = chunk("iTXt", ascii("XML:com.adobe.xmp"))
    val exif = chunk("eXIf", ascii("MM GPS Model DateTime"))
    val time = chunk("tIME", raw(7, 234, 1, 2, 3, 4, 5))
    val idat = chunk("IDAT", raw(0x78, 0x9C, 0x03, 0x00, 0x00, 0x00, 0x00, 0x01))
    val iend = chunk("IEND", ByteArray(0))
    val source = concat(raw(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), ihdr, text, ztxt, itxt, exif, time, idat, iend)
    assertTrue(PopopxMetadataSanitizer.isPng(source))
    assertTrue(PopopxMetadataSanitizer.hasPrivateMetadata(source))
    val clean = PopopxMetadataSanitizer.sanitize(source)
    assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(clean))
    assertContentEquals(
      concat(raw(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), ihdr, idat, iend),
      clean,
    )
    assertContentEquals(clean, PopopxMetadataSanitizer.sanitize(clean))
  }

  @Test
  fun webpSanitizerDropsExifXmpAndClearsFeatureBits() {
    fun le32(value: Int) = raw(value and 0xFF, value shr 8 and 0xFF, value shr 16 and 0xFF, value shr 24 and 0xFF)
    fun riffChunk(fourcc: String, payload: ByteArray): ByteArray {
      val padding = if (payload.size % 2 == 1) raw(0) else ByteArray(0)
      return concat(ascii(fourcc), le32(payload.size), payload, padding)
    }
    val vp8x = riffChunk("VP8X", concat(raw(0x08 or 0x04 or 0x10), ByteArray(9)))
    val exif = riffChunk("EXIF", ascii("MM GPS 31.23 PHONE-9"))
    val xmp = riffChunk("XMP ", ascii("<xmp>location</xmp>"))
    val vp8 = riffChunk("VP8 ", raw(1, 2, 3, 4, 5))
    val payload = concat(ascii("WEBP"), vp8x, exif, xmp, vp8)
    val source = concat(ascii("RIFF"), le32(payload.size), payload)
    assertTrue(PopopxMetadataSanitizer.isWebp(source))
    assertTrue(PopopxMetadataSanitizer.hasPrivateMetadata(source))
    val clean = PopopxMetadataSanitizer.sanitize(source)
    assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(clean))
    assertFalse(indexOfBytes(clean, ascii("EXIF")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("XMP ")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("PHONE-9")) >= 0)
    assertTrue(indexOfBytes(clean, ascii("VP8 ")) >= 0)
    // RIFF size matches the new file length minus the 8-byte RIFF header.
    val riffSize = (clean[4].toInt() and 0xFF) or
      ((clean[5].toInt() and 0xFF) shl 8) or
      ((clean[6].toInt() and 0xFF) shl 16) or
      ((clean[7].toInt() and 0xFF) shl 24)
    assertEquals(clean.size - 8, riffSize)
    // VP8X flag byte sits at chunk payload offset 8 (4 fourcc + 4 size + 0).
    val vp8xFlags = clean[12 + 8].toInt() and 0xFF
    assertEquals(0, vp8xFlags and 0x08)
    assertEquals(0, vp8xFlags and 0x04)
    assertEquals(0x10, vp8xFlags and 0x10)
    assertContentEquals(clean, PopopxMetadataSanitizer.sanitize(clean))
  }

  @Test
  fun gifSanitizerRemovesCommentAndXmpExtensionsButKeepsFrames() {
    val header = concat(ascii("GIF89a"), raw(0x10, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00))
    val comment = concat(raw(0x21, 0xFE), raw(7), ascii("PHONE-9"), raw(0))
    val xmp = concat(
      raw(0x21, 0xFF, 0x0B),
      ascii("XMP DataXMP"),
      raw(5),
      ascii("xmp!!"),
      raw(0),
    )
    val control = concat(raw(0x21, 0xF9, 0x04), raw(0, 10, 0, 0), raw(0))
    val frame = concat(
      raw(0x2C, 0, 0, 0, 0, 0x10, 0, 0x10, 0, 0),
      raw(2),
      raw(2, 0x4C, 0x01),
      raw(0),
    )
    val trailer = raw(0x3B)
    val source = concat(header, comment, xmp, control, frame, trailer)
    assertTrue(PopopxMetadataSanitizer.isGif(source))
    assertTrue(PopopxMetadataSanitizer.hasPrivateMetadata(source))
    val clean = PopopxMetadataSanitizer.sanitize(source)
    assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(clean))
    assertContentEquals(concat(header, control, frame, trailer), clean)
    assertFalse(indexOfBytes(clean, ascii("PHONE-9")) >= 0)
    assertFalse(indexOfBytes(clean, ascii("XMP DataXMP")) >= 0)
    assertContentEquals(clean, PopopxMetadataSanitizer.sanitize(clean))
  }

  @Test
  fun mp4SanitizerClearsMuxerTimesAndMetadataBoxesWithoutTouchingMediaData() {
    withTempDir { dir ->
      fun u32(value: Int): ByteArray = raw(
        value ushr 24 and 0xFF,
        value ushr 16 and 0xFF,
        value ushr 8 and 0xFF,
        value and 0xFF,
      )
      fun box(type: String, payload: ByteArray): ByteArray = concat(u32(payload.size + 8), ascii(type), payload)
      val mvhdTimes = raw(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88)
      val tkhdTimes = raw(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
      val mdhdTimes = raw(0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28)
      val mvhd = box("mvhd", concat(raw(0, 0, 0, 0), mvhdTimes, raw(0, 0, 0, 1)))
      val tkhd = box("tkhd", concat(raw(1, 0, 0, 7), tkhdTimes, raw(0, 0, 0, 0)))
      val mdhd = box("mdhd", concat(raw(0, 0, 0, 0), mdhdTimes, raw(0, 0, 0, 5)))
      val meta = box("meta", concat(ascii("com.android.version"), raw(0), ascii("12")))
      val udta = box("udta", ascii("location=+31.23+121.47"))
      val moov = box("moov", concat(mvhd, box("trak", concat(tkhd, box("mdia", mdhd))), meta, udta))
      val mdatPayload = concat(ascii("RAW-SAMPLES"), box("moov", box("meta", ascii("keep-inside-mdat"))))
      val ftyp = box("ftyp", concat(ascii("mp42"), raw(0, 0, 0, 0), ascii("isommp42")))
      val source = concat(ftyp, box("mdat", mdatPayload), moov)
      val clip = File(dir.toFile(), "clip.mp4")
      clip.writeBytes(source)
      val metaHeaderAt = indexOfBytes(source, concat(u32(meta.size), ascii("meta")))
      assertTrue(metaHeaderAt >= 0)

      assertTrue(PopopxMp4MetadataSanitizer.sanitizeFile(clip))
      val clean = clip.readBytes()
      assertEquals(source.size, clean.size)
      val samplesAt = indexOfBytes(clean, ascii("RAW-SAMPLES"))
      assertContentEquals(mdatPayload, clean.copyOfRange(samplesAt, samplesAt + mdatPayload.size))
      assertEquals("free", String(clean, metaHeaderAt + 4, 4, Charsets.ISO_8859_1))
      for (index in metaHeaderAt + 8 until metaHeaderAt + meta.size) assertEquals(0, clean[index].toInt())
      assertFalse(indexOfBytes(clean, ascii("com.android.version")) >= 0)
      assertFalse(indexOfBytes(clean, ascii("location=+31.23")) >= 0)
      assertFalse(indexOfBytes(clean, mvhdTimes) >= 0)
      assertFalse(indexOfBytes(clean, tkhdTimes) >= 0)
      assertFalse(indexOfBytes(clean, mdhdTimes) >= 0)
      assertTrue(indexOfBytes(clean, ascii("keep-inside-mdat")) >= 0)

      assertTrue(PopopxMp4MetadataSanitizer.sanitizeFile(clip))
      assertContentEquals(clean, clip.readBytes())

      val bad = File(dir.toFile(), "bad.mp4")
      bad.writeBytes(ascii("notmp4"))
      assertFalse(PopopxMp4MetadataSanitizer.sanitizeFile(bad))
      assertContentEquals(ascii("notmp4"), bad.readBytes())
    }
  }

  @Test
  fun unknownFormatIsReturnedUnchanged() {
    val bytes = concat(ascii("HEIC"), raw(1, 2, 3, 4, 5))
    assertFalse(PopopxMetadataSanitizer.isJpeg(bytes))
    assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(bytes))
    assertContentEquals(bytes, PopopxMetadataSanitizer.sanitize(bytes))
  }

  // MARK: - Video plan

  @Test
  fun videoPlanNormalizesTrimAndComputesMilliseconds() {
    val plan = PopopxVideoEditPlan(trimStartFraction = 0.8f, trimEndFraction = 0.2f, rotationQuarterTurns = 5, muted = true)
    val normalized = plan.normalized()
    assertEquals(0.2f, normalized.trimStartFraction, 1e-5f)
    assertEquals(0.8f, normalized.trimEndFraction, 1e-5f)
    assertEquals(1, normalized.rotationQuarterTurns)
    assertTrue(normalized.muted)
    assertEquals(2_000L, normalized.trimStartMs(10_000L))
    assertEquals(8_000L, normalized.trimEndMs(10_000L))
    assertEquals(6_000L, normalized.trimDurationMs(10_000L))
    assertFalse(PopopxVideoEditPlan().normalized().let { it.trimStartFraction != 0f || it.trimEndFraction != 1f })
    assertTrue(PopopxVideoEditPlan().isEmpty)
    assertFalse(normalized.isEmpty)

    val tiny = PopopxVideoEditPlan(trimStartFraction = 0.99f, trimEndFraction = 0.99f).normalized()
    assertTrue(tiny.trimEndFraction - tiny.trimStartFraction >= PopopxVideoEditPlan.MIN_TRIM_FRACTION - 1e-5f)
    assertTrue(tiny.trimStartFraction >= 0f && tiny.trimEndFraction <= 1f)
  }

  @Test
  fun videoTrimRangeClampsBoundsAndNeverReverses() {
    val clamped = PopopxVideoEditPlan(trimStartFraction = -2f, trimEndFraction = 3f).trimRangeMs(8_000L)
    assertEquals(0L, clamped.startMs)
    assertEquals(8_000L, clamped.endMs)

    val reversed = PopopxVideoEditPlan(trimStartFraction = 0.9f, trimEndFraction = 0.1f).trimRangeMs(10_000L)
    assertEquals(1_000L, reversed.startMs)
    assertEquals(9_000L, reversed.endMs)
    assertTrue(reversed.startMs <= reversed.endMs)

    val emptyDuration = PopopxVideoEditPlan(trimStartFraction = 0.5f, trimEndFraction = 0.5f).trimRangeMs(0L)
    assertEquals(0L, emptyDuration.startMs)
    assertEquals(0L, emptyDuration.endMs)
    assertEquals(0L, emptyDuration.durationMs)
    val negativeDuration = PopopxVideoEditPlan(trimStartFraction = 0.5f, trimEndFraction = 0.9f).trimRangeMs(-500L)
    assertEquals(PopopxTrimRangeMs(0L, 0L), negativeDuration)
  }

  @Test
  fun videoTrimRangeProtectsMinimumDurationForShortAndLongClips() {
    val nearEnd = PopopxVideoEditPlan(trimStartFraction = 0.999f, trimEndFraction = 1f)
    for (duration in listOf(1L, 50L, 199L, 200L, 1_000L, 5_000L, 10_000L, 100_000L)) {
      val range = nearEnd.trimRangeMs(duration)
      assertTrue(range.startMs in 0L..duration, "start out of bounds for $duration")
      assertTrue(range.endMs in 0L..duration, "end out of bounds for $duration")
      assertTrue(range.endMs > range.startMs, "trim collapsed for $duration")
      assertTrue(
        range.durationMs >= minOf(duration, PopopxVideoEditPlan.MIN_TRIM_DURATION_MS),
        "minimum duration not protected for $duration: $range",
      )
      assertTrue(
        range.durationMs >= minOf(duration, (PopopxVideoEditPlan.MIN_TRIM_FRACTION * duration).toLong()),
        "fractional minimum not protected for $duration: $range",
      )
      assertEquals(range.startMs, nearEnd.trimStartMs(duration))
      assertEquals(range.endMs, nearEnd.trimEndMs(duration))
      assertEquals(range.durationMs, nearEnd.trimDurationMs(duration))
    }

    val nearStart = PopopxVideoEditPlan(trimStartFraction = 0f, trimEndFraction = 0.001f)
    val startRange = nearStart.trimRangeMs(1_000L)
    assertEquals(PopopxTrimRangeMs(0L, 200L), startRange)

    assertEquals(1f, PopopxVideoEditPlan.minimumTrimFraction(0L), 1e-5f)
    assertEquals(1f, PopopxVideoEditPlan.minimumTrimFraction(100L), 1e-5f)
    assertEquals(0.2f, PopopxVideoEditPlan.minimumTrimFraction(1_000L), 1e-5f)
    assertEquals(0.02f, PopopxVideoEditPlan.minimumTrimFraction(10_000L), 1e-5f)
  }

  // MARK: - Desktop actual smoke tests

  @Test
  fun desktopExportEditedImageWritesTempFileCleanOfMetadata() {
    withTempDir { dir ->
      val sourceFile = File(dir.toFile(), "source.png")
      val image = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB)
      val graphics = image.createGraphics()
      graphics.color = Color.RED
      graphics.fillRect(0, 0, 100, 100)
      graphics.color = Color.BLUE
      graphics.fillRect(100, 0, 100, 100)
      graphics.dispose()
      ImageIO.write(image, "png", sourceFile)

      val plan = PopopxImageEditPlan(
        rotationQuarterTurns = 1,
        crop = PopopxCropRect(0f, 0f, 0.5f, 1f),
        mosaics = listOf(PopopxMosaicStroke(listOf(PopopxEditPoint(0.5f, 0.5f)), mode = PopopxMosaicMode.PIXELATE)),
        doodles = listOf(PopopxDoodleStroke(listOf(PopopxEditPoint(0.1f, 0.1f), PopopxEditPoint(0.8f, 0.8f)))),
        texts = listOf(PopopxTextAnnotation("a", "秘密", 0.5f, 0.5f)),
      )
      val exported = popopxExportEditedImage(sourceFile.toURI(), plan, maxDimension = 512)
      val uri = assertNotNull(exported, "desktop export should produce a temp file")
      assertTrue(popopxIsMediaEditTemp(uri))
      val exportedFile = File(uri)
      assertTrue(exportedFile.isFile && exportedFile.length() > 0L)
      val resultImage = ImageIO.read(exportedFile)
      assertNotNull(resultImage)
      // Rotated 200x100 -> 100x200; cropped left half -> 50x200.
      assertEquals(50, resultImage!!.width)
      assertEquals(200, resultImage.height)
      val exportedBytes = exportedFile.readBytes()
      assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(exportedBytes))
      popopxDeleteMediaEditTemp(uri)
      assertFalse(exportedFile.exists())
    }
  }

  @Test
  fun desktopExportAppliesAiTagErasureBeforeCompositingAndStripsMetadata() {
    withTempDir { dir ->
      val sourceFile = File(dir.toFile(), "badge.png")
      val image = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB)
      val graphics = image.createGraphics()
      graphics.color = Color(200, 40, 60)
      graphics.fillRect(0, 0, 200, 100)
      graphics.color = Color.WHITE
      graphics.fillRect(120, 30, 50, 30)
      graphics.dispose()
      ImageIO.write(image, "png", sourceFile)

      val plan = PopopxImageEditPlan(
        erasures = listOf(
          PopopxEraseStroke(
            points = listOf(PopopxEditPoint(0.56f, 0.45f), PopopxEditPoint(0.90f, 0.45f)),
            size = 0.60f,
          ),
        ),
      )
      val exported = popopxExportEditedImage(sourceFile.toURI(), plan, maxDimension = 512)
      val uri = assertNotNull(exported, "desktop export with erasure should produce a temp file")
      assertTrue(popopxIsMediaEditTemp(uri))
      val exportedFile = File(uri)
      val result = assertNotNull(ImageIO.read(exportedFile))
      assertEquals(200, result.width)
      assertEquals(100, result.height)
      for (point in listOf(125 to 35, 145 to 45, 168 to 58)) {
        val rgb = Color(result.getRGB(point.first, point.second))
        assertTrue(rgb.red > 160 && rgb.green < 90 && rgb.blue < 110, "ai badge pixel ${point.first},${point.second} should be filled from surrounding red background: $rgb")
      }
      val untouched = Color(result.getRGB(20, 20))
      assertEquals(200, untouched.red)
      assertEquals(40, untouched.green)
      assertEquals(60, untouched.blue)
      val bytes = exportedFile.readBytes()
      assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(bytes))
      popopxDeleteMediaEditTemp(uri)
      assertFalse(exportedFile.exists())
    }
  }

  @Test
  fun desktopSanitizeImageFileStripsPrivateJpegMetadata() {
    withTempDir { dir ->
      val sourceFile = File(dir.toFile(), "photo.jpg")
      val source = sampleJpeg()
      sourceFile.writeBytes(source)
      val clean = popopxSanitizeImageFile(sourceFile.toURI())
      assertNotNull(clean)
      assertTrue(popopxIsMediaEditTemp(clean!!.toURI()))
      val bytes = clean.readBytes()
      assertTrue(PopopxMetadataSanitizer.isJpeg(bytes))
      assertFalse(PopopxMetadataSanitizer.hasPrivateMetadata(bytes))
      assertFalse(indexOfBytes(bytes, ascii("GPSLatitude")) >= 0)
      assertTrue(indexOfBytes(bytes, ascii("JFIF")) >= 0)
      popopxDeleteMediaEditTemp(clean.toURI())
      assertFalse(clean.exists())
    }
  }

  private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
    outer@ for (start in 0..haystack.size - needle.size) {
      for (offset in needle.indices) if (haystack[start + offset] != needle[offset]) continue@outer
      return start
    }
    return -1
  }
}
