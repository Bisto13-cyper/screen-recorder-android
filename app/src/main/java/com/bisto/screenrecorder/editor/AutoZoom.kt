package com.bisto.screenrecorder.editor

import com.bisto.screenrecorder.core.TapEvent

/** Where a [ZoomKeyframe] came from: a captured tap or the editor UI. */
enum class ZoomKeyframeSource { TAP, MANUAL }

/**
 * One auto-zoom focus point: at [timeMs] the camera should be fully
 * zoomed to [zoom]x centred as close to ([centerX], [centerY]) as the
 * frame edges allow (normalized display coordinates, 0..1), and stay
 * there for [holdMs] before easing back out (or panning to the next
 * keyframe when segments merge — see [AutoZoomPlan]).
 */
data class ZoomKeyframe(
    val timeMs: Long,
    val centerX: Float,
    val centerY: Float,
    val zoom: Float,
    val holdMs: Long,
    val source: ZoomKeyframeSource,
) {
    /** Clamped copy: non-negative time/hold, centre in frame, zoom 1..4. */
    fun sanitized(): ZoomKeyframe = ZoomKeyframe(
        timeMs = timeMs.coerceAtLeast(0),
        centerX = if (centerX.isFinite()) centerX.coerceIn(0f, 1f) else 0.5f,
        centerY = if (centerY.isFinite()) centerY.coerceIn(0f, 1f) else 0.5f,
        zoom = if (zoom.isFinite()) zoom.coerceIn(1f, 4f) else 1f,
        holdMs = holdMs.coerceIn(0, AutoZoom.MAX_HOLD_MS),
        source = source,
    )
}

/**
 * A normalized crop rectangle in display space: [left]/[top] are the
 * top-left corner as fractions of the frame size, [width]/[height] the
 * size as fractions. Always fully inside the unit square. The full
 * frame is (0, 0, 1, 1) when the output keeps the source aspect.
 */
data class ZoomViewport(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val centerX: Float get() = left + width / 2f
    val centerY: Float get() = top + height / 2f

    /** Magnification relative to the unzoomed crop of the same aspect. */
    val zoom: Float get() = if (width > 0f) 1f / width else 1f

    companion object {
        val FULL_FRAME = ZoomViewport(0f, 0f, 1f, 1f)
    }
}

/**
 * Pure auto-zoom planning: turns captured taps plus manual keyframes
 * into a camera path ([AutoZoomPlan.viewportAt]) the transcode export
 * samples once per frame. No Android types, so this is unit-testable on
 * the JVM (see AutoZoomTest).
 *
 * Camera model, per merged segment of keyframes:
 * - ease in over [DEFAULT_EASE_IN_MS] ending exactly at the first
 *   keyframe's time (zoom 1 -> keyframe zoom, centre frame-centre ->
 *   keyframe centre), so the tap moment itself is fully zoomed;
 * - hold each keyframe for its hold duration; between keyframes of the
 *   same segment the camera *pans* (centre and zoom interpolate with
 *   smoothstep over the gap) instead of zooming out and back in;
 * - ease out over [DEFAULT_EASE_OUT_MS] after the last keyframe's hold.
 *
 * Keyframes merge into one segment when the next keyframe starts before
 * the previous segment could finish easing out *and* ease back in
 * (`next.time <= last.time + hold + easeOut + easeIn`) — overlapping or
 * near taps therefore never cause zoom flicker. Near-duplicate taps
 * (within [MIN_KEYFRAME_GAP_MS] of the previous keyframe) are dropped
 * so the camera never tries to pan in a few frames.
 */
object AutoZoom {

    const val DEFAULT_EASE_IN_MS = 400L
    const val DEFAULT_HOLD_MS = 900L
    const val DEFAULT_EASE_OUT_MS = 500L
    const val MAX_HOLD_MS = 10_000L

    /** Taps closer together than this collapse into one keyframe. */
    const val MIN_KEYFRAME_GAP_MS = 200L

    /**
     * Minimum pan duration between keyframes of one segment. When the
     * gap after a hold is shorter than this, the pan starts before the
     * hold would have ended instead of whip-panning to the next tap.
     */
    const val MIN_PAN_MS = 600L

    /** Zoom choices offered in the editor. */
    val ZOOM_LEVELS: List<Float> = listOf(1.5f, 2f, 2.5f)

    /** Hold-duration choices offered in the editor. */
    val HOLD_CHOICES_MS: List<Long> = listOf(600L, 900L, 1_500L, 2_500L)

    /**
     * Keyframes for captured [taps] at a uniform [zoom]/[holdMs],
     * sanitized, sorted, near-duplicates collapsed (the first of a
     * near-duplicate cluster wins: it is the tap that started the
     * gesture the viewer should see zoomed).
     */
    fun keyframesFromTaps(
        taps: List<TapEvent>,
        zoom: Float,
        holdMs: Long,
    ): List<ZoomKeyframe> {
        val sorted = taps.map { it.sanitized() }.sortedBy { it.timeMs }
        val result = mutableListOf<ZoomKeyframe>()
        for (tap in sorted) {
            val previous = result.lastOrNull()
            if (previous != null &&
                tap.timeMs - previous.timeMs < MIN_KEYFRAME_GAP_MS
            ) {
                continue
            }
            result += ZoomKeyframe(
                timeMs = tap.timeMs,
                centerX = tap.xNorm,
                centerY = tap.yNorm,
                zoom = zoom,
                holdMs = holdMs,
                source = ZoomKeyframeSource.TAP,
            ).sanitized()
        }
        return result
    }

    /**
     * Build a plan from captured [taps] (uniform [zoom]/[holdMs]) plus
     * [manual] keyframes (their own zoom/hold). When a manual keyframe
     * and a tap land within [MIN_KEYFRAME_GAP_MS], the manual one wins —
     * the user placed it deliberately.
     */
    fun plan(
        taps: List<TapEvent>,
        manual: List<ZoomKeyframe> = emptyList(),
        zoom: Float = 2f,
        holdMs: Long = DEFAULT_HOLD_MS,
        easeInMs: Long = DEFAULT_EASE_IN_MS,
        easeOutMs: Long = DEFAULT_EASE_OUT_MS,
    ): AutoZoomPlan {
        val combined = (keyframesFromTaps(taps, zoom, holdMs) +
            manual.map { it.sanitized() })
            .sortedWith(
                compareBy<ZoomKeyframe> { it.timeMs }
                    .thenBy { if (it.source == ZoomKeyframeSource.MANUAL) 0 else 1 },
            )
        val merged = mutableListOf<ZoomKeyframe>()
        for (keyframe in combined) {
            val previous = merged.lastOrNull()
            if (previous != null &&
                keyframe.timeMs - previous.timeMs < MIN_KEYFRAME_GAP_MS
            ) {
                // Same moment: keep the manual keyframe when there is one.
                if (previous.source != ZoomKeyframeSource.MANUAL &&
                    keyframe.source == ZoomKeyframeSource.MANUAL
                ) {
                    merged[merged.lastIndex] = keyframe
                }
                continue
            }
            merged += keyframe
        }
        return AutoZoomPlan(merged, easeInMs, easeOutMs)
    }

    /** Smoothstep easing: 0 at 0, 1 at 1, zero slope at both ends. */
    fun smoothstep(t: Float): Float {
        val x = if (t.isFinite()) t.coerceIn(0f, 1f) else 0f
        return x * x * (3f - 2f * x)
    }
}

/**
 * An immutable camera path. [keyframes] are the focus points (sorted,
 * sanitized); [viewportAt] evaluates the path at any time. Construct
 * via [AutoZoom.plan] for tap/manual merging, or directly with
 * pre-built keyframes.
 */
class AutoZoomPlan(
    keyframes: List<ZoomKeyframe>,
    easeInMs: Long = AutoZoom.DEFAULT_EASE_IN_MS,
    easeOutMs: Long = AutoZoom.DEFAULT_EASE_OUT_MS,
) {
    val keyframes: List<ZoomKeyframe> =
        keyframes.map { it.sanitized() }.sortedBy { it.timeMs }
    val easeInMs: Long = easeInMs.coerceIn(0, 5_000)
    val easeOutMs: Long = easeOutMs.coerceIn(0, 5_000)

    val isEmpty: Boolean get() = keyframes.isEmpty()

    /**
     * One merged zoom segment: keyframes close enough that the camera
     * stays zoomed (panning between them) instead of easing out/in.
     * [startMs] is when easing in begins, [endMs] when easing out ends.
     */
    private class Segment(val frames: List<ZoomKeyframe>) {
        val first: ZoomKeyframe get() = frames.first()
        val last: ZoomKeyframe get() = frames.last()
    }

    private val segments: List<Segment> = run {
        val result = mutableListOf<MutableList<ZoomKeyframe>>()
        for (keyframe in this.keyframes) {
            val current = result.lastOrNull()
            val previous = current?.lastOrNull()
            val merges = previous != null &&
                keyframe.timeMs <=
                previous.timeMs + previous.holdMs + this.easeOutMs + this.easeInMs
            if (current != null && merges) {
                current += keyframe
            } else {
                result += mutableListOf(keyframe)
            }
        }
        result.map { Segment(it) }
    }

    /**
     * The crop viewport at [timeMs]. [aspectRatio] is target aspect /
     * source aspect (1 = keep source aspect; see
     * [CropGeometry.zoomViewportSize]). Outside every segment this is
     * the unzoomed crop for that aspect, centred. The rectangle is
     * always inside the unit square: near an edge the centre is clamped
     * so the viewport stops at the frame boundary (the tap stays inside
     * the viewport, just off-centre).
     */
    fun viewportAt(timeMs: Long, aspectRatio: Float = 1f): ZoomViewport {
        val (centerX, centerY, zoom) = cameraAt(timeMs)
        val (width, height) = CropGeometry.zoomViewportSize(aspectRatio, zoom)
        val left = (centerX - width / 2f).coerceIn(0f, 1f - width)
        val top = (centerY - height / 2f).coerceIn(0f, 1f - height)
        return ZoomViewport(left, top, width, height)
    }

    /**
     * Camera centre + zoom at [timeMs] before edge clamping. Full frame
     * (0.5, 0.5, 1) outside segments. Continuous everywhere by
     * construction: ease-in ends where the first hold begins, pans join
     * keyframes, ease-out starts where the last hold ends.
     */
    private fun cameraAt(timeMs: Long): Triple<Float, Float, Float> {
        val segment = segments.firstOrNull { seg ->
            timeMs >= seg.first.timeMs - easeInMs &&
                timeMs <= seg.last.timeMs + seg.last.holdMs + easeOutMs
        } ?: return Triple(0.5f, 0.5f, 1f)

        val first = segment.first
        val last = segment.last
        return when {
            timeMs < first.timeMs -> {
                // Ease in, finishing exactly at the first keyframe.
                val p = AutoZoom.smoothstep(
                    progress(timeMs, first.timeMs - easeInMs, easeInMs),
                )
                Triple(
                    lerp(0.5f, first.centerX, p),
                    lerp(0.5f, first.centerY, p),
                    lerp(1f, first.zoom, p),
                )
            }
            timeMs > last.timeMs + last.holdMs -> {
                // Ease out after the last hold.
                val p = AutoZoom.smoothstep(
                    progress(timeMs, last.timeMs + last.holdMs, easeOutMs),
                )
                Triple(
                    lerp(last.centerX, 0.5f, p),
                    lerp(last.centerY, 0.5f, p),
                    lerp(last.zoom, 1f, p),
                )
            }
            else -> {
                // Zoomed: hold on a keyframe, or pan between two.
                val frames = segment.frames
                var index = 0
                while (index < frames.lastIndex &&
                    timeMs >= frames[index + 1].timeMs
                ) {
                    index++
                }
                val current = frames[index]
                val next = frames.getOrNull(index + 1)
                    ?: return Triple(current.centerX, current.centerY, current.zoom)
                // Pan to the next keyframe, arriving exactly at its
                // time. The pan starts when this hold ends, but at
                // least MIN_PAN_MS before the next keyframe (starting
                // early, inside the hold, rather than whip-panning),
                // and never before this keyframe's own moment — when
                // taps are very frequent the camera simply starts
                // moving immediately instead of jump-cutting at the
                // next tap. Before the pan starts, hold still.
                val panStart = maxOf(
                    current.timeMs,
                    minOf(
                        current.timeMs + current.holdMs,
                        next.timeMs - AutoZoom.MIN_PAN_MS,
                    ),
                )
                if (timeMs <= panStart) {
                    Triple(current.centerX, current.centerY, current.zoom)
                } else {
                    val span = next.timeMs - panStart
                    val p = if (span <= 0) {
                        1f
                    } else {
                        AutoZoom.smoothstep(
                            (timeMs - panStart).toFloat() / span.toFloat(),
                        )
                    }
                    Triple(
                        lerp(current.centerX, next.centerX, p),
                        lerp(current.centerY, next.centerY, p),
                        lerp(current.zoom, next.zoom, p),
                    )
                }
            }
        }
    }

    /** (time - start) / duration as 0..1; zero duration means "done". */
    private fun progress(timeMs: Long, startMs: Long, durationMs: Long): Float =
        if (durationMs <= 0) {
            if (timeMs >= startMs) 1f else 0f
        } else {
            (timeMs - startMs).toFloat() / durationMs.toFloat()
        }

    private fun lerp(from: Float, to: Float, p: Float): Float =
        from + (to - from) * p
}
