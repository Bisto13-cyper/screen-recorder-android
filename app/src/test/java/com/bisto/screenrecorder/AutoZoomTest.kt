package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.TapEvent
import com.bisto.screenrecorder.core.TapEventStore
import com.bisto.screenrecorder.editor.AutoZoom
import com.bisto.screenrecorder.editor.CropGeometry
import com.bisto.screenrecorder.editor.ZoomKeyframe
import com.bisto.screenrecorder.editor.ZoomKeyframeSource
import com.bisto.screenrecorder.editor.ZoomViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Pure-logic tests for auto-zoom: keyframe building/merging, viewport
 * interpolation, edge clamping, and the tap sidecar codec (no Android
 * runtime — TapEventStore's file IO is not exercised here).
 */
class AutoZoomTest {

    private fun tap(timeMs: Long, x: Float = 0.5f, y: Float = 0.5f) =
        TapEvent(timeMs, x, y)

    private fun assertViewport(
        expected: ZoomViewport,
        actual: ZoomViewport,
        delta: Float = 0.001f,
    ) {
        assertEquals("left", expected.left, actual.left, delta)
        assertEquals("top", expected.top, actual.top, delta)
        assertEquals("width", expected.width, actual.width, delta)
        assertEquals("height", expected.height, actual.height, delta)
    }

    private fun assertInsideFrame(viewport: ZoomViewport) {
        assertTrue("left >= 0: $viewport", viewport.left >= 0f)
        assertTrue("top >= 0: $viewport", viewport.top >= 0f)
        assertTrue("right <= 1: $viewport", viewport.left + viewport.width <= 1.001f)
        assertTrue("bottom <= 1: $viewport", viewport.top + viewport.height <= 1.001f)
        assertTrue("positive size: $viewport",
            viewport.width > 0f && viewport.height > 0f)
    }

    // ---- smoothstep ----

    @Test
    fun smoothstepEndpointsMidpointAndClamping() {
        assertEquals(0f, AutoZoom.smoothstep(0f), 0.0001f)
        assertEquals(1f, AutoZoom.smoothstep(1f), 0.0001f)
        assertEquals(0.5f, AutoZoom.smoothstep(0.5f), 0.0001f)
        assertEquals(0f, AutoZoom.smoothstep(-2f), 0.0001f)
        assertEquals(1f, AutoZoom.smoothstep(3f), 0.0001f)
        assertEquals(0f, AutoZoom.smoothstep(Float.NaN), 0.0001f)
        var previous = 0f
        for (i in 0..20) {
            val value = AutoZoom.smoothstep(i / 20f)
            assertTrue("monotonic at $i", value >= previous)
            previous = value
        }
    }

    // ---- Empty plan / unzoomed crop ----

    @Test
    fun emptyPlanIsAlwaysFullFrame() {
        val plan = AutoZoom.plan(emptyList())
        assertTrue(plan.isEmpty)
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(0))
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(60_000))
    }

    @Test
    fun aspectRatioCropsUnzoomedViewport() {
        val plan = AutoZoom.plan(emptyList())
        // Target wider than source (ratio 2): full width, half height.
        assertViewport(
            ZoomViewport(0f, 0.25f, 1f, 0.5f),
            plan.viewportAt(0, aspectRatio = 2f),
        )
        // Target taller than source (ratio 0.5): half width, full height.
        assertViewport(
            ZoomViewport(0.25f, 0f, 0.5f, 1f),
            plan.viewportAt(0, aspectRatio = 0.5f),
        )
        // Invalid ratios fall back to keeping the source aspect.
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(0, 0f))
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(0, Float.NaN))
    }

    @Test
    fun zoomViewportSizeSanitizesInputs() {
        assertEquals(0.5f to 0.5f, CropGeometry.zoomViewportSize(1f, 2f))
        assertEquals(1f to 1f, CropGeometry.zoomViewportSize(1f, 0.5f)) // no zoom-out
        assertEquals(0.25f to 0.25f, CropGeometry.zoomViewportSize(1f, 99f)) // cap 4x
        assertEquals(1f to 1f, CropGeometry.zoomViewportSize(Float.NaN, Float.NaN))
        val (w, h) = CropGeometry.zoomViewportSize(16f / 9f, 2f)
        assertEquals(0.5f, w, 0.001f)
        assertEquals(0.5f * 9f / 16f, h, 0.001f)
    }

    // ---- Single tap camera path ----

    @Test
    fun singleTapEasesInHoldsAndEasesOut() {
        // Tap at 5s, centre (0.25, 0.75), 2x, default 400/900/500 timing.
        val plan = AutoZoom.plan(listOf(tap(5_000, 0.25f, 0.75f)), zoom = 2f)

        // Well before ease-in starts (4.6s) and after ease-out (6.4s).
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(0))
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(4_599))
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(6_400))
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(60_000))

        // At the tap moment and through the hold: fully zoomed, centred
        // on the tap (0.25/0.75 with a 0.5-size viewport needs no clamp).
        val zoomed = ZoomViewport(0f, 0.5f, 0.5f, 0.5f)
        assertViewport(zoomed, plan.viewportAt(5_000))
        assertViewport(zoomed, plan.viewportAt(5_450))
        assertViewport(zoomed, plan.viewportAt(5_900)) // hold ends

        // Mid ease-in / ease-out: partially zoomed, centre part-way.
        val easingIn = plan.viewportAt(4_800)
        assertTrue("easing in zoom ${easingIn.zoom}",
            easingIn.zoom > 1f && easingIn.zoom < 2f)
        assertTrue("easing in centre x ${easingIn.centerX}",
            easingIn.centerX > 0.25f && easingIn.centerX < 0.5f)
        val easingOut = plan.viewportAt(6_150)
        assertTrue("easing out zoom ${easingOut.zoom}",
            easingOut.zoom > 1f && easingOut.zoom < 2f)

        // Zoom grows monotonically through the ease-in.
        var previousZoom = 1f
        for (t in 4_600..5_000 step 50) {
            val zoom = plan.viewportAt(t.toLong()).zoom
            assertTrue("zoom monotonic at $t: $zoom", zoom >= previousZoom - 0.001f)
            previousZoom = zoom
        }
    }

    @Test
    fun zoomLevelAndHoldChoicesTakeEffect() {
        val gentle = AutoZoom.plan(listOf(tap(5_000)), zoom = 1.5f, holdMs = 600)
        assertEquals(1.5f, gentle.viewportAt(5_000).zoom, 0.001f)
        // Hold over at 5.6s, ease-out done by 6.1s.
        assertViewport(ZoomViewport.FULL_FRAME, gentle.viewportAt(6_100))

        val strong = AutoZoom.plan(listOf(tap(5_000)), zoom = 2.5f, holdMs = 2_500)
        assertEquals(2.5f, strong.viewportAt(5_000).zoom, 0.001f)
        assertEquals(2.5f, strong.viewportAt(7_500).zoom, 0.001f)
        assertViewport(ZoomViewport.FULL_FRAME, strong.viewportAt(8_000))
    }

    @Test
    fun tapNearStartIsAlreadyZoomingAtZero() {
        // Tap at 200ms with a 400ms ease-in: at t=0 the camera is
        // half-way in rather than jump-cutting at the first frame.
        val plan = AutoZoom.plan(listOf(tap(200)), zoom = 2f)
        val atZero = plan.viewportAt(0)
        assertTrue("zoom at 0: ${atZero.zoom}", atZero.zoom > 1f && atZero.zoom < 2f)
        assertEquals(2f, plan.viewportAt(200).zoom, 0.001f)
    }

    // ---- Edge clamping ----

    @Test
    fun edgeTapsClampViewportInsideFrame() {
        val plan = AutoZoom.plan(
            listOf(tap(5_000, 0.02f, 0.98f)), zoom = 2.5f)
        val viewport = plan.viewportAt(5_000)
        assertInsideFrame(viewport)
        // Clamped to the corner, tap still inside the viewport.
        assertEquals(0f, viewport.left, 0.001f)
        assertEquals(1f, viewport.top + viewport.height, 0.001f)
        assertTrue(0.02f in viewport.left..(viewport.left + viewport.width))
        assertTrue(0.98f in viewport.top..(viewport.top + viewport.height))
    }

    @Test
    fun viewportAlwaysInsideFrameAcrossPath() {
        val plan = AutoZoom.plan(
            listOf(
                tap(1_000, 0f, 0f), tap(2_500, 1f, 1f),
                tap(9_000, 1f, 0f), tap(10_000, 0f, 1f),
            ),
            zoom = 2.5f,
        )
        for (t in 0..12_000 step 37) {
            assertInsideFrame(plan.viewportAt(t.toLong()))
            assertInsideFrame(plan.viewportAt(t.toLong(), aspectRatio = 1.78f))
            assertInsideFrame(plan.viewportAt(t.toLong(), aspectRatio = 0.56f))
        }
    }

    // ---- Merging / panning ----

    @Test
    fun nearTapsMergeAndPanWithoutZoomingOut() {
        // Taps 1s apart: hold 900 + ease-out 500 would overlap the next
        // ease-in, so the camera stays zoomed and pans between them.
        val plan = AutoZoom.plan(
            listOf(tap(5_000, 0.25f, 0.5f), tap(6_000, 0.75f, 0.5f)),
            zoom = 2f,
        )
        assertEquals(2, plan.keyframes.size)
        assertEquals(0.25f, plan.viewportAt(5_000).centerX, 0.001f)
        assertEquals(0.75f, plan.viewportAt(6_000).centerX, 0.001f)
        // Between the taps the zoom never drops and the centre pans.
        for (t in 5_000..6_000 step 50) {
            val viewport = plan.viewportAt(t.toLong())
            assertTrue("stays zoomed at $t: ${viewport.zoom}",
                viewport.zoom > 1.99f)
            assertTrue("centre between taps at $t: ${viewport.centerX}",
                viewport.centerX in 0.24f..0.76f)
        }
        // Still zoomed through the second hold, out by 6.9+0.5=7.4s.
        assertEquals(2f, plan.viewportAt(6_900).zoom, 0.001f)
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(7_400))
    }

    @Test
    fun overlappingHoldsPanImmediately() {
        // Second tap lands inside the first hold: camera starts panning
        // right away and arrives exactly at the second tap.
        val plan = AutoZoom.plan(
            listOf(tap(5_000, 0.25f, 0.5f), tap(5_500, 0.75f, 0.5f)),
            zoom = 2f, holdMs = 900,
        )
        assertEquals(0.25f, plan.viewportAt(5_000).centerX, 0.001f)
        val midway = plan.viewportAt(5_250)
        assertTrue("panning midway: ${midway.centerX}",
            midway.centerX > 0.25f && midway.centerX < 0.75f)
        assertEquals(0.75f, plan.viewportAt(5_500).centerX, 0.001f)
        assertEquals(2f, midway.zoom, 0.001f)
    }

    @Test
    fun distantTapsZoomOutBetween() {
        val plan = AutoZoom.plan(
            listOf(tap(5_000), tap(15_000)), zoom = 2f)
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(10_000))
        assertEquals(2f, plan.viewportAt(5_000).zoom, 0.001f)
        assertEquals(2f, plan.viewportAt(15_000).zoom, 0.001f)
    }

    @Test
    fun nearDuplicateTapsCollapse() {
        val keyframes = AutoZoom.keyframesFromTaps(
            listOf(tap(5_000, 0.2f), tap(5_100, 0.8f), tap(5_150, 0.9f),
                tap(6_000, 0.5f)),
            zoom = 2f, holdMs = 900,
        )
        assertEquals(2, keyframes.size)
        assertEquals(5_000L, keyframes[0].timeMs)
        assertEquals(0.2f, keyframes[0].centerX, 0.001f) // first tap wins
        assertEquals(6_000L, keyframes[1].timeMs)
    }

    @Test
    fun unsortedTapsAreSorted() {
        val plan = AutoZoom.plan(listOf(tap(9_000), tap(3_000)), zoom = 2f)
        assertEquals(listOf(3_000L, 9_000L), plan.keyframes.map { it.timeMs })
    }

    // ---- Manual keyframes ----

    @Test
    fun manualKeyframesWorkWithoutTaps() {
        val manual = ZoomKeyframe(
            timeMs = 4_000, centerX = 0.75f, centerY = 0.25f,
            zoom = 2.5f, holdMs = 1_500, source = ZoomKeyframeSource.MANUAL,
        )
        val plan = AutoZoom.plan(emptyList(), manual = listOf(manual))
        assertTrue(!plan.isEmpty)
        val viewport = plan.viewportAt(4_000)
        assertEquals(2.5f, viewport.zoom, 0.001f)
        assertEquals(0.75f, viewport.centerX, 0.001f)
        assertEquals(0.25f, viewport.centerY, 0.001f)
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(6_000))
    }

    @Test
    fun manualKeyframeWinsOverSimultaneousTap() {
        val manual = ZoomKeyframe(
            timeMs = 5_050, centerX = 0.8f, centerY = 0.8f,
            zoom = 1.5f, holdMs = 900, source = ZoomKeyframeSource.MANUAL,
        )
        val plan = AutoZoom.plan(
            listOf(tap(5_000, 0.2f, 0.2f)), manual = listOf(manual), zoom = 2f)
        assertEquals(1, plan.keyframes.size)
        assertEquals(ZoomKeyframeSource.MANUAL, plan.keyframes[0].source)
        assertEquals(1.5f, plan.viewportAt(5_050).zoom, 0.001f)
    }

    @Test
    fun manualAndTapSegmentsBothZoom() {
        val manual = ZoomKeyframe(
            timeMs = 12_000, centerX = 0.5f, centerY = 0.5f,
            zoom = 2f, holdMs = 900, source = ZoomKeyframeSource.MANUAL,
        )
        val plan = AutoZoom.plan(
            listOf(tap(3_000)), manual = listOf(manual), zoom = 2f)
        assertEquals(2f, plan.viewportAt(3_000).zoom, 0.001f)
        assertViewport(ZoomViewport.FULL_FRAME, plan.viewportAt(7_500))
        assertEquals(2f, plan.viewportAt(12_000).zoom, 0.001f)
    }

    // ---- Sanitizing ----

    @Test
    fun invalidInputsAreSanitizedNotThrown() {
        val plan = AutoZoom.plan(
            listOf(
                TapEvent(-500, -3f, 7f),
                TapEvent(5_000, Float.NaN, Float.POSITIVE_INFINITY),
            ),
            zoom = 99f, holdMs = -1,
        )
        assertEquals(2, plan.keyframes.size)
        assertEquals(0L, plan.keyframes[0].timeMs)
        assertEquals(0f, plan.keyframes[0].centerX, 0.001f)
        assertEquals(1f, plan.keyframes[0].centerY, 0.001f)
        assertEquals(4f, plan.keyframes[0].zoom, 0.001f) // clamped to 4x
        assertEquals(0.5f, plan.keyframes[1].centerX, 0.001f) // NaN -> centre
        for (t in 0..8_000 step 113) assertInsideFrame(plan.viewportAt(t.toLong()))
    }

    @Test
    fun continuityAcrossWholePath() {
        // No jump cuts: centre/zoom move by small steps frame to frame.
        val plan = AutoZoom.plan(
            listOf(tap(2_000, 0.2f, 0.3f), tap(3_200, 0.8f, 0.7f),
                tap(9_000, 0.5f, 0.5f)),
            zoom = 2.5f,
        )
        var previous = plan.viewportAt(0)
        for (t in 33..11_000 step 33) { // ~30 fps sampling
            val current = plan.viewportAt(t.toLong())
            assertTrue("centre jump at $t",
                abs(current.centerX - previous.centerX) < 0.08f &&
                    abs(current.centerY - previous.centerY) < 0.08f)
            assertTrue("zoom jump at $t",
                abs(current.zoom - previous.zoom) < 0.25f)
            previous = current
        }
    }

    // ---- Tap sidecar codec ----

    @Test
    fun tapCodecRoundTrips() {
        val taps = listOf(
            TapEvent(1_000, 0.25f, 0.75f),
            TapEvent(2_500, 0.1234f, 0.9876f),
            TapEvent(60_000, 0f, 1f),
        )
        val json = TapEventStore.encodeTaps(taps, startedAtWallMs = 1_700_000_000_000)
        assertEquals(1_700_000_000_000L, TapEventStore.decodeStartedAtWallMs(json))
        val decoded = TapEventStore.decodeTaps(json)
        assertEquals(taps.size, decoded.size)
        for ((expected, actual) in taps.zip(decoded)) {
            assertEquals(expected.timeMs, actual.timeMs)
            assertEquals(expected.xNorm, actual.xNorm, 0.0001f)
            assertEquals(expected.yNorm, actual.yNorm, 0.0001f)
        }
    }

    @Test
    fun tapCodecSortsAndClamps() {
        val json = TapEventStore.encodeTaps(
            listOf(TapEvent(9_000, 2f, -1f), TapEvent(1_000, 0.5f, 0.5f)),
            startedAtWallMs = 42,
        )
        val decoded = TapEventStore.decodeTaps(json)
        assertEquals(listOf(1_000L, 9_000L), decoded.map { it.timeMs })
        assertEquals(1f, decoded[1].xNorm, 0.0001f)
        assertEquals(0f, decoded[1].yNorm, 0.0001f)
    }

    @Test
    fun tapCodecToleratesGarbageAndBareArrays() {
        assertTrue(TapEventStore.decodeTaps("").isEmpty())
        assertTrue(TapEventStore.decodeTaps("not json at all").isEmpty())
        assertTrue(TapEventStore.decodeTaps("{\"version\":1,\"taps\":[]}").isEmpty())
        assertEquals(null, TapEventStore.decodeStartedAtWallMs("{}"))

        // Bare array form, unknown fields, one malformed entry skipped.
        val decoded = TapEventStore.decodeTaps(
            """[{"t":100,"x":0.5,"y":0.5,"extra":"ignored"},
                {"t":"oops","x":0.1,"y":0.1},
                {"t":200,"x":0.25,"y":0.75}]""",
        )
        assertEquals(listOf(100L, 200L), decoded.map { it.timeMs })
    }

    @Test
    fun envelopeIsNotMistakenForFirstTap() {
        val json = TapEventStore.encodeTaps(
            listOf(TapEvent(1_000, 0.5f, 0.5f)), startedAtWallMs = 7)
        // Exactly one tap, not the envelope + the tap.
        assertEquals(1, TapEventStore.decodeTaps(json).size)
    }
}
