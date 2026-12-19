package com.popopxchat.popopx

import chat.popopx.common.secure.PopopxGlareDetector
import chat.popopx.common.secure.PopopxGlareReason
import chat.popopx.common.secure.PopopxGlareSkipReason
import chat.popopx.common.secure.PopopxGlareVerdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Synthetic frames against the ported iOS contract (245 clipping line, two consecutive frames to fire,
// 0.0005..0.035 area gate, one report per episode). A judgement failure here is a silent security hole:
// the guard would keep "running" and never interrupt.
class PopopxGlareDetectorTest {
  private val width = 160
  private val height = 120

  /** Background frame with an optional clipped disc in the middle; luma units are raw Y values. */
  private fun frame(background: Int = 50, spotRadius: Int = 0, spotValue: Int = 252): ByteArray {
    val data = ByteArray(width * height) { background.toByte() }
    if (spotRadius > 0) {
      val cx = width / 2
      val cy = height / 2
      for (y in 0 until height) {
        for (x in 0 until width) {
          val dx = x - cx
          val dy = y - cy
          if (dx * dx + dy * dy <= spotRadius * spotRadius) {
            data[y * width + x] = spotValue.toByte()
          }
        }
      }
    }
    return data
  }

  private fun PopopxGlareDetector.feed(luma: ByteArray, videoRange: Boolean = false): PopopxGlareVerdict =
    process(luma, width, height, width, videoRange)

  @Test
  fun clippedSpotFiresOnTheSecondConsecutiveFrame() {
    val detector = PopopxGlareDetector()
    val spot = frame(spotRadius = 8)
    assertFalse(detector.feed(spot).isGlare)
    val verdict = detector.feed(spot)
    assertTrue(verdict.isGlare)
    val evidence = assertNotNull((verdict as PopopxGlareVerdict.Glare).evidence)
    assertEquals(PopopxGlareReason.HOTSPOT, evidence.reason)
    assertTrue(evidence.hotspotCount >= 1)
    assertTrue(evidence.largestAreaFraction in 0.0005..0.035)
  }

  @Test
  fun brightnessAloneNeverFires() {
    val detector = PopopxGlareDetector()
    val bright = frame(background = 250)
    // The whole frame is clipped, which is too large to be a lens spot and has no surge (delta 0).
    repeat(6) {
      assertFalse(detector.feed(bright).isGlare)
    }
  }

  @Test
  fun spotLargerThanTheGateIsIgnored() {
    val detector = PopopxGlareDetector()
    val huge = frame(spotRadius = 60)
    repeat(6) {
      assertFalse(detector.feed(huge).isGlare)
    }
  }

  @Test
  fun lumaSurgeFiresOnlyAfterTheWarmup() {
    val detector = PopopxGlareDetector()
    val dim = frame(background = 50)
    val saturated = frame(background = 250)
    // Warmup frames: the first bright frame inside the warmup must not fire.
    assertFalse(detector.feed(saturated).isGlare)
    repeat(11) { assertFalse(detector.feed(dim).isGlare) }
    val verdict = detector.feed(saturated)
    assertTrue(verdict.isGlare)
    assertEquals(PopopxGlareReason.LUMA_SURGE, (verdict as PopopxGlareVerdict.Glare).evidence.reason)
  }

  @Test
  fun videoRangeLowersTheClippingLine() {
    val dim = frame(background = 50)
    val videoBright = frame(background = 230)

    val video = PopopxGlareDetector()
    assertFalse(video.feed(videoBright, videoRange = true).isGlare)
    repeat(11) { assertFalse(video.feed(dim, videoRange = true).isGlare) }
    assertTrue(video.feed(videoBright, videoRange = true).isGlare)

    // Control: the same sequence on a full-range assumption never clips at 230, so no surge fires.
    val full = PopopxGlareDetector()
    assertFalse(full.feed(videoBright).isGlare)
    repeat(11) { assertFalse(full.feed(dim).isGlare) }
    assertFalse(full.feed(videoBright).isGlare)
  }

  @Test
  fun episodeReportsOnceAndReleasesWhenTheSpotLeaves() {
    val detector = PopopxGlareDetector()
    val spot = frame(spotRadius = 8)
    val clear = frame()
    assertFalse(detector.feed(spot).isGlare)
    assertTrue(detector.feed(spot).isGlare)
    // The spot is still on screen: the latch keeps the episode from narrating every frame.
    assertFalse(detector.feed(spot).isGlare)
    assertFalse(detector.feed(spot).isGlare)
    // Evidence gone → the next episode can fire again.
    assertFalse(detector.feed(clear).isGlare)
    assertFalse(detector.feed(spot).isGlare)
    assertTrue(detector.feed(spot).isGlare)
  }

  @Test
  fun resetForgetsTheStreak() {
    val detector = PopopxGlareDetector()
    val spot = frame(spotRadius = 8)
    assertFalse(detector.feed(spot).isGlare)
    detector.reset()
    assertFalse(detector.feed(spot).isGlare)
    assertTrue(detector.feed(spot).isGlare)
  }

  @Test
  fun unreadableFramesRefuseAndResetHistory() {
    val detector = PopopxGlareDetector()
    val spot = frame(spotRadius = 8)
    assertFalse(detector.feed(spot).isGlare)

    val short = ByteArray(width * (height - 1)) { 50 }
    assertFalse(detector.feed(short).isGlare)
    assertEquals(PopopxGlareSkipReason.UNSUPPORTED_PIXEL_FORMAT, detector.lastSkipReason)

    // The streak was forgotten by the refusal: one spot frame is not enough again.
    assertFalse(detector.feed(spot).isGlare)
    assertTrue(detector.feed(spot).isGlare)
  }

  @Test
  fun degenerateFrameIsRefusedAsEmpty() {
    val detector = PopopxGlareDetector()
    assertFalse(detector.process(ByteArray(9), 3, 3).isGlare)
    assertEquals(PopopxGlareSkipReason.EMPTY_FRAME, detector.lastSkipReason)
  }

  @Test
  fun strideIsHonoured() {
    val detector = PopopxGlareDetector()
    val padded = width + 12
    fun paddedSpot(): ByteArray {
      val data = ByteArray(padded * height) { 50 }
      val cx = width / 2
      val cy = height / 2
      for (y in 0 until height) {
        for (x in 0 until width) {
          val dx = x - cx
          val dy = y - cy
          if (dx * dx + dy * dy <= 64) data[y * padded + x] = 252.toByte()
        }
      }
      return data
    }
    val spot = paddedSpot()
    assertFalse(detector.process(spot, width, height, padded).isGlare)
    assertTrue(detector.process(spot, width, height, padded).isGlare)
  }
}
