package com.bisto.screenrecorder.editor

import kotlin.math.floor

/**
 * Crop aspect choices for [Transcode.cropResize].
 *
 * [ratioW]/[ratioH] are the width:height ratio of the crop rectangle.
 * [ORIGINAL] has no fixed ratio (0:0 sentinel): the whole frame is kept,
 * only trimmed down to even dimensions (H.264 requires even width/height
 * for the usual 4:2:0 chroma subsampling).
 */
enum class CropAspect(val label: String, val ratioW: Int, val ratioH: Int) {
    ORIGINAL("Original", 0, 0),
    VERTICAL_9_16("9:16", 9, 16),
    SQUARE_1_1("1:1", 1, 1),
    FOUR_3("4:3", 4, 3),
    WIDE_16_9("16:9", 16, 9),
}

/**
 * Pure crop/resize geometry for the transcode editor. No Android types, so
 * this is unit-testable on the JVM (see CropGeometryTest).
 *
 * Conventions shared by both functions:
 * - Dimensions are always even (floored, never rounded up past the source)
 *   and never upscale beyond the crop rectangle.
 * - Invalid source dimensions (<= 0, or too small to hold a 2x2 even crop)
 *   yield a zero rectangle / (0, 0) size instead of throwing.
 * - Coordinates are in *display* space: callers dealing with rotated
 *   recordings pass display width/height (swapped for 90/270 rotation
 *   metadata) and map the rectangle back to stored pixels themselves.
 */
object CropGeometry {

    /**
     * Centered crop rectangle for [aspect] inside a [srcW]x[srcH] frame,
     * as `intArrayOf(x, y, width, height)`.
     *
     * The rectangle is the largest one of the requested aspect that fits
     * the frame, with width/height floored to even numbers (so the aspect
     * may be off by a pixel or two), centered on both axes. [x]/[y] may be
     * odd when the source dimension is odd; only the size is guaranteed
     * even, which is what the encoder needs.
     *
     * [CropAspect.ORIGINAL] keeps the full frame, floored to even size.
     * Returns `intArrayOf(0, 0, 0, 0)` when no even crop of at least 2x2
     * fits (non-positive or 1-px source dimension).
     */
    fun cropRect(srcW: Int, srcH: Int, aspect: CropAspect): IntArray {
        if (srcW < 2 || srcH < 2) return intArrayOf(0, 0, 0, 0)
        val cropW: Int
        val cropH: Int
        if (aspect == CropAspect.ORIGINAL) {
            cropW = evenFloor(srcW)
            cropH = evenFloor(srcH)
        } else if (srcW.toLong() * aspect.ratioH > srcH.toLong() * aspect.ratioW) {
            // Source is wider than the target aspect: height is the limit.
            cropH = evenFloor(srcH)
            cropW = evenFloor(cropH.toLong() * aspect.ratioW / aspect.ratioH)
        } else {
            // Source is taller (or exactly the target aspect): width limits.
            cropW = evenFloor(srcW)
            cropH = evenFloor(cropW.toLong() * aspect.ratioH / aspect.ratioW)
        }
        // Extreme aspects on small frames can floor a side to 0; a 2-px
        // sliver is the smallest encodable crop and still fits here
        // because both source dimensions are >= 2.
        val w = cropW.coerceIn(2, evenFloor(srcW))
        val h = cropH.coerceIn(2, evenFloor(srcH))
        return intArrayOf((srcW - w) / 2, (srcH - h) / 2, w, h)
    }

    /**
     * Encoder output size for cropping [srcW]x[srcH] to [aspect] and then
     * downscaling so the long edge is at most [maxLongEdge].
     *
     * - Never upscales beyond the crop rectangle: a cap larger than the
     *   crop (or [maxLongEdge] <= 0, meaning "no cap") returns the crop
     *   size unchanged.
     * - Both dimensions are floored to even numbers and kept >= 2, so the
     *   result can be a pixel or two under the exact aspect. A positive
     *   [maxLongEdge] below 2 is treated as 2.
     * - (0, 0) when the source has no valid crop (see [cropRect]).
     */
    fun outputSize(
        srcW: Int,
        srcH: Int,
        aspect: CropAspect,
        maxLongEdge: Int,
    ): Pair<Int, Int> {
        val rect = cropRect(srcW, srcH, aspect)
        val cropW = rect[2]
        val cropH = rect[3]
        if (cropW <= 0 || cropH <= 0) return 0 to 0
        val longEdge = maxOf(cropW, cropH)
        if (maxLongEdge <= 0 || maxLongEdge >= longEdge) return cropW to cropH
        val cap = maxLongEdge.coerceAtLeast(2)
        val scale = cap.toDouble() / longEdge.toDouble()
        val outW = evenFloor(floor(cropW * scale).toInt()).coerceAtLeast(2)
        val outH = evenFloor(floor(cropH * scale).toInt()).coerceAtLeast(2)
        // Flooring can only shrink, but clamp anyway so the no-upscale
        // guarantee does not depend on floating-point behaviour.
        return minOf(outW, cropW) to minOf(outH, cropH)
    }

    /**
     * Normalized viewport size (width fraction, height fraction of the
     * source frame) for auto-zoom: the largest crop of the target aspect
     * shrunk by [zoom] (1 = no zoom, 2 = half width/height, i.e. 2x
     * magnification when stretched back to the output size).
     *
     * [aspectRatio] is *target aspect / source aspect* (1 = output keeps
     * the source aspect, the auto-zoom export case). A wider target
     * (ratio > 1) crops height first: fractions are (1, 1/ratio) before
     * zoom; a taller target crops width: (ratio, 1). Invalid inputs are
     * sanitized rather than throwing: a non-finite or non-positive
     * [aspectRatio] means 1, and [zoom] is clamped to 1..4 (zooming out
     * past the full frame is not possible).
     */
    fun zoomViewportSize(aspectRatio: Float, zoom: Float): Pair<Float, Float> {
        val ratio = if (aspectRatio.isFinite() && aspectRatio > 0f) {
            aspectRatio.coerceIn(0.1f, 10f)
        } else {
            1f
        }
        val safeZoom = if (zoom.isFinite()) zoom.coerceIn(1f, 4f) else 1f
        val baseW = minOf(1f, ratio)
        val baseH = minOf(1f, 1f / ratio)
        return (baseW / safeZoom) to (baseH / safeZoom)
    }

    /** Largest even number <= [value] (value is non-negative here). */
    private fun evenFloor(value: Int): Int = value - (value and 1)

    private fun evenFloor(value: Long): Int =
        evenFloor(value.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
}
