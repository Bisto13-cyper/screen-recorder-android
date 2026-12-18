package com.bisto.screenrecorder

import com.bisto.screenrecorder.editor.CropAspect
import com.bisto.screenrecorder.editor.CropGeometry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for crop/resize geometry (no Android runtime). */
class CropGeometryTest {

    // ---- CropAspect ----

    @Test
    fun aspectLabelsAndRatios() {
        assertEquals("Original", CropAspect.ORIGINAL.label)
        assertEquals(0, CropAspect.ORIGINAL.ratioW)
        assertEquals(0, CropAspect.ORIGINAL.ratioH)
        assertEquals("9:16", CropAspect.VERTICAL_9_16.label)
        assertEquals(9, CropAspect.VERTICAL_9_16.ratioW)
        assertEquals(16, CropAspect.VERTICAL_9_16.ratioH)
        assertEquals("1:1", CropAspect.SQUARE_1_1.label)
        assertEquals(1, CropAspect.SQUARE_1_1.ratioW)
        assertEquals(1, CropAspect.SQUARE_1_1.ratioH)
        assertEquals("4:3", CropAspect.FOUR_3.label)
        assertEquals(4, CropAspect.FOUR_3.ratioW)
        assertEquals(3, CropAspect.FOUR_3.ratioH)
        assertEquals("16:9", CropAspect.WIDE_16_9.label)
        assertEquals(16, CropAspect.WIDE_16_9.ratioW)
        assertEquals(9, CropAspect.WIDE_16_9.ratioH)
    }

    // ---- cropRect: exact fits ----

    @Test
    fun cropRectOriginalKeepsWholeFrame() {
        assertArrayEquals(
            intArrayOf(0, 0, 1920, 1080),
            CropGeometry.cropRect(1920, 1080, CropAspect.ORIGINAL),
        )
        assertArrayEquals(
            intArrayOf(0, 0, 1080, 2400),
            CropGeometry.cropRect(1080, 2400, CropAspect.ORIGINAL),
        )
    }

    @Test
    fun cropRectMatchingAspectKeepsWholeFrame() {
        assertArrayEquals(
            intArrayOf(0, 0, 1920, 1080),
            CropGeometry.cropRect(1920, 1080, CropAspect.WIDE_16_9),
        )
        // 1080x1920 is exactly 9:16.
        assertArrayEquals(
            intArrayOf(0, 0, 1080, 1920),
            CropGeometry.cropRect(1080, 1920, CropAspect.VERTICAL_9_16),
        )
        assertArrayEquals(
            intArrayOf(0, 0, 1440, 1080),
            CropGeometry.cropRect(1440, 1080, CropAspect.FOUR_3),
        )
        assertArrayEquals(
            intArrayOf(0, 0, 1000, 1000),
            CropGeometry.cropRect(1000, 1000, CropAspect.SQUARE_1_1),
        )
    }

    // ---- cropRect: centered crops ----

    @Test
    fun cropRectCropsWidthFromLandscape() {
        // Square from 16:9: full height, centered horizontally.
        assertArrayEquals(
            intArrayOf(420, 0, 1080, 1080),
            CropGeometry.cropRect(1920, 1080, CropAspect.SQUARE_1_1),
        )
        // 4:3 from 16:9: 1440x1080.
        assertArrayEquals(
            intArrayOf(240, 0, 1440, 1080),
            CropGeometry.cropRect(1920, 1080, CropAspect.FOUR_3),
        )
        // 9:16 from 16:9: 1080 * 9/16 = 607.5, floored to even 606.
        assertArrayEquals(
            intArrayOf(657, 0, 606, 1080),
            CropGeometry.cropRect(1920, 1080, CropAspect.VERTICAL_9_16),
        )
    }

    @Test
    fun cropRectCropsHeightFromPortrait() {
        // 16:9 from a tall phone recording: 1080 * 9/16 = 607.5 -> 606.
        assertArrayEquals(
            intArrayOf(0, 897, 1080, 606),
            CropGeometry.cropRect(1080, 2400, CropAspect.WIDE_16_9),
        )
        // Square from portrait.
        assertArrayEquals(
            intArrayOf(0, 660, 1080, 1080),
            CropGeometry.cropRect(1080, 2400, CropAspect.SQUARE_1_1),
        )
        // 4:3 from portrait: 1080 * 3/4 = 810.
        assertArrayEquals(
            intArrayOf(0, 795, 1080, 810),
            CropGeometry.cropRect(1080, 2400, CropAspect.FOUR_3),
        )
        // 9:16 from taller-than-9:16 portrait: 1080 * 16/9 = 1920.
        assertArrayEquals(
            intArrayOf(0, 240, 1080, 1920),
            CropGeometry.cropRect(1080, 2400, CropAspect.VERTICAL_9_16),
        )
    }

    @Test
    fun cropRectCropsHeightFromSquareSource() {
        // 16:9 from square: width limits, 1000 * 9/16 = 562.5 -> 562.
        assertArrayEquals(
            intArrayOf(0, 219, 1000, 562),
            CropGeometry.cropRect(1000, 1000, CropAspect.WIDE_16_9),
        )
        // 9:16 from square: height limits, 1000 * 9/16 = 562.5 -> 562.
        assertArrayEquals(
            intArrayOf(219, 0, 562, 1000),
            CropGeometry.cropRect(1000, 1000, CropAspect.VERTICAL_9_16),
        )
    }

    // ---- cropRect: odd / tiny / invalid sources ----

    @Test
    fun cropRectFloorsOddDimensionsToEven() {
        assertArrayEquals(
            intArrayOf(0, 0, 1918, 1078),
            CropGeometry.cropRect(1919, 1079, CropAspect.ORIGINAL),
        )
        // Odd height limits a square crop: 1079 -> 1078.
        assertArrayEquals(
            intArrayOf(421, 0, 1078, 1078),
            CropGeometry.cropRect(1920, 1079, CropAspect.SQUARE_1_1),
        )
    }

    @Test
    fun cropRectTinySourcesStillYieldEvenCrop() {
        assertArrayEquals(
            intArrayOf(0, 0, 2, 2),
            CropGeometry.cropRect(3, 3, CropAspect.SQUARE_1_1),
        )
        assertArrayEquals(
            intArrayOf(0, 0, 2, 2),
            CropGeometry.cropRect(2, 2, CropAspect.WIDE_16_9),
        )
        // Extreme aspect on a short frame: width would floor to 0,
        // clamped to the smallest encodable sliver.
        val sliver = CropGeometry.cropRect(100, 2, CropAspect.VERTICAL_9_16)
        assertEquals(2, sliver[2])
        assertEquals(2, sliver[3])
    }

    @Test
    fun cropRectRejectsInvalidSources() {
        for (aspect in CropAspect.values()) {
            assertArrayEquals(
                intArrayOf(0, 0, 0, 0), CropGeometry.cropRect(0, 1080, aspect))
            assertArrayEquals(
                intArrayOf(0, 0, 0, 0), CropGeometry.cropRect(1920, 0, aspect))
            assertArrayEquals(
                intArrayOf(0, 0, 0, 0), CropGeometry.cropRect(-1920, 1080, aspect))
            assertArrayEquals(
                intArrayOf(0, 0, 0, 0), CropGeometry.cropRect(1, 1080, aspect))
            assertArrayEquals(
                intArrayOf(0, 0, 0, 0), CropGeometry.cropRect(1920, 1, aspect))
        }
    }

    @Test
    fun cropRectAlwaysEvenCenteredAndInside() {
        val sources = listOf(
            1920 to 1080, 1080 to 2400, 1366 to 768, 800 to 600,
            720 to 1280, 333 to 777, 3840 to 2160, 640 to 480,
        )
        for ((srcW, srcH) in sources) {
            for (aspect in CropAspect.values()) {
                val (x, y, w, h) = CropGeometry.cropRect(srcW, srcH, aspect)
                assertTrue("$aspect $srcW x $srcH: even w", w % 2 == 0)
                assertTrue("$aspect $srcW x $srcH: even h", h % 2 == 0)
                assertTrue("$aspect $srcW x $srcH: positive", w >= 2 && h >= 2)
                assertTrue("$aspect $srcW x $srcH: inside x", x >= 0 && x + w <= srcW)
                assertTrue("$aspect $srcW x $srcH: inside y", y >= 0 && y + h <= srcH)
                // Centered within a pixel on both axes.
                assertTrue("$aspect $srcW x $srcH: centered x",
                    kotlin.math.abs(srcW - w - 2 * x) <= 1)
                assertTrue("$aspect $srcW x $srcH: centered y",
                    kotlin.math.abs(srcH - h - 2 * y) <= 1)
                if (aspect != CropAspect.ORIGINAL) {
                    // Aspect off by at most the even-flooring error.
                    val error = kotlin.math.abs(
                        w.toLong() * aspect.ratioH - h.toLong() * aspect.ratioW)
                    assertTrue(
                        "$aspect $srcW x $srcH: aspect error $error",
                        error <= maxOf(aspect.ratioW, aspect.ratioH) * 2L,
                    )
                }
            }
        }
    }

    // ---- outputSize ----

    @Test
    fun outputSizeNoCapReturnsCropSize() {
        assertEquals(
            1920 to 1080,
            CropGeometry.outputSize(1920, 1080, CropAspect.WIDE_16_9, 0),
        )
        assertEquals(
            1920 to 1080,
            CropGeometry.outputSize(1920, 1080, CropAspect.WIDE_16_9, -1),
        )
        // Cap applies to the crop, not the source: vertical crop of a
        // landscape frame is 606x1080, whose long edge already fits.
        assertEquals(
            606 to 1080,
            CropGeometry.outputSize(1920, 1080, CropAspect.VERTICAL_9_16, 1080),
        )
        assertEquals(
            1080 to 1080,
            CropGeometry.outputSize(1920, 1080, CropAspect.SQUARE_1_1, 0),
        )
    }

    @Test
    fun outputSizeNeverUpscalesBeyondCrop() {
        assertEquals(
            640 to 360,
            CropGeometry.outputSize(640, 360, CropAspect.ORIGINAL, 1920),
        )
        assertEquals(
            640 to 360,
            CropGeometry.outputSize(640, 360, CropAspect.WIDE_16_9, 640),
        )
        // Even a huge cap returns the crop, not the source.
        assertEquals(
            606 to 1080,
            CropGeometry.outputSize(1920, 1080, CropAspect.VERTICAL_9_16, 7680),
        )
    }

    @Test
    fun outputSizeDownscalesKeepingAspect() {
        assertEquals(
            1280 to 720,
            CropGeometry.outputSize(1920, 1080, CropAspect.WIDE_16_9, 1280),
        )
        assertEquals(
            720 to 1280,
            CropGeometry.outputSize(1080, 1920, CropAspect.VERTICAL_9_16, 1280),
        )
        assertEquals(
            720 to 720,
            CropGeometry.outputSize(1920, 1080, CropAspect.SQUARE_1_1, 720),
        )
        // Crop first (606x1080), then scale by 720/1080: 404x720.
        assertEquals(
            404 to 720,
            CropGeometry.outputSize(1920, 1080, CropAspect.VERTICAL_9_16, 720),
        )
        // Portrait long edge is the height.
        assertEquals(
            540 to 1200,
            CropGeometry.outputSize(1080, 2400, CropAspect.ORIGINAL, 1200),
        )
    }

    @Test
    fun outputSizeFloorsToEven() {
        // 1000x562 capped at 500: height 281 floors to 280.
        assertEquals(
            500 to 280,
            CropGeometry.outputSize(1000, 562, CropAspect.ORIGINAL, 500),
        )
        // Odd cap: long edge floors to even under the cap.
        val (w, h) = CropGeometry.outputSize(1920, 1080, CropAspect.WIDE_16_9, 1279)
        assertTrue(w % 2 == 0 && h % 2 == 0)
        assertTrue(w <= 1279 && h <= 1279)
    }

    @Test
    fun outputSizeTinyCapClampsToMinimum() {
        // A positive cap below 2 is treated as 2, never 0 or odd.
        assertEquals(
            2 to 2,
            CropGeometry.outputSize(1920, 1080, CropAspect.SQUARE_1_1, 1),
        )
        val (w, h) = CropGeometry.outputSize(1920, 1080, CropAspect.WIDE_16_9, 16)
        assertEquals(16, w)
        assertEquals(8, h) // 1080 * 16/1920 = 9, floored to even
    }

    @Test
    fun outputSizeRejectsInvalidSources() {
        for (aspect in CropAspect.values()) {
            assertEquals(0 to 0, CropGeometry.outputSize(0, 1080, aspect, 720))
            assertEquals(0 to 0, CropGeometry.outputSize(1920, -1, aspect, 720))
            assertEquals(0 to 0, CropGeometry.outputSize(1, 1, aspect, 0))
        }
    }

    @Test
    fun outputSizeAlwaysEvenAndWithinCapAndCrop() {
        val sources = listOf(1920 to 1080, 1080 to 2400, 1366 to 768, 333 to 777)
        val caps = listOf(0, 240, 720, 1080, 1920, 7680)
        for ((srcW, srcH) in sources) {
            for (aspect in CropAspect.values()) {
                val crop = CropGeometry.cropRect(srcW, srcH, aspect)
                for (cap in caps) {
                    val (w, h) = CropGeometry.outputSize(srcW, srcH, aspect, cap)
                    assertTrue("$aspect cap=$cap: even", w % 2 == 0 && h % 2 == 0)
                    assertTrue("$aspect cap=$cap: positive", w >= 2 && h >= 2)
                    assertTrue("$aspect cap=$cap: no upscale",
                        w <= crop[2] && h <= crop[3])
                    if (cap >= 2) {
                        assertTrue("$aspect cap=$cap: within cap",
                            maxOf(w, h) <= cap)
                    }
                }
            }
        }
    }
}
