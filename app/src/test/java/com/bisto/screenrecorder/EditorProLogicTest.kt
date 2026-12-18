package com.bisto.screenrecorder

import com.bisto.screenrecorder.editor.VideoEditorPro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for the V3 pro editor (no Android runtime). */
class EditorProLogicTest {

    // ---- splitValidate ----

    @Test
    fun splitValidateAcceptsInteriorPoint() {
        assertNull(VideoEditorPro.splitValidate(10_000, 5_000))
        // Exactly the minimum part length on either side is fine.
        assertNull(VideoEditorPro.splitValidate(10_000, 500))
        assertNull(VideoEditorPro.splitValidate(10_000, 9_500))
        assertNull(VideoEditorPro.splitValidate(1_000, 500))
    }

    @Test
    fun splitValidateRejectsEdgesAndOutside() {
        assertTrue(VideoEditorPro.splitValidate(10_000, 0) != null)
        assertTrue(VideoEditorPro.splitValidate(10_000, 499) != null)
        assertTrue(VideoEditorPro.splitValidate(10_000, 9_501) != null)
        assertTrue(VideoEditorPro.splitValidate(10_000, 10_000) != null)
        assertTrue(VideoEditorPro.splitValidate(10_000, -1) != null)
        assertTrue(VideoEditorPro.splitValidate(10_000, 20_000) != null)
    }

    @Test
    fun splitValidateRejectsTooShortOrUnknownDuration() {
        assertTrue(VideoEditorPro.splitValidate(999, 500) != null)
        assertTrue(VideoEditorPro.splitValidate(0, 0) != null)
        assertTrue(VideoEditorPro.splitValidate(-5_000, 1_000) != null)
    }

    // ---- scaledPtsUs / supported speeds ----

    @Test
    fun scaledPtsUsScalesBySpeed() {
        assertEquals(500_000L, VideoEditorPro.scaledPtsUs(1_000_000, 2.0f))
        assertEquals(2_000_000L, VideoEditorPro.scaledPtsUs(1_000_000, 0.5f))
        // 1_000_000 / 1.5 = 666666.67, rounded to nearest microsecond.
        assertEquals(666_667L, VideoEditorPro.scaledPtsUs(1_000_000, 1.5f))
        assertEquals(1_000_000L, VideoEditorPro.scaledPtsUs(1_000_000, 1.0f))
        // Large timestamps keep microsecond precision (Double math).
        assertEquals(1_800_000_000L, VideoEditorPro.scaledPtsUs(3_600_000_000, 2.0f))
    }

    @Test
    fun scaledPtsUsClampsAndToleratesBadSpeed() {
        assertEquals(0L, VideoEditorPro.scaledPtsUs(0, 2.0f))
        assertEquals(0L, VideoEditorPro.scaledPtsUs(-50_000, 0.5f))
        assertEquals(1_000L, VideoEditorPro.scaledPtsUs(1_000, 0f))
        assertEquals(1_000L, VideoEditorPro.scaledPtsUs(1_000, -2.0f))
        assertEquals(1_000L, VideoEditorPro.scaledPtsUs(1_000, Float.NaN))
        assertEquals(1_000L, VideoEditorPro.scaledPtsUs(1_000, Float.POSITIVE_INFINITY))
    }

    @Test
    fun supportedSpeedsAreExactlyTheOfferedSet() {
        assertTrue(VideoEditorPro.isSupportedSpeed(0.5f))
        assertTrue(VideoEditorPro.isSupportedSpeed(1.5f))
        assertTrue(VideoEditorPro.isSupportedSpeed(2.0f))
        assertFalse(VideoEditorPro.isSupportedSpeed(1.0f))
        assertFalse(VideoEditorPro.isSupportedSpeed(0.25f))
        assertFalse(VideoEditorPro.isSupportedSpeed(3.0f))
        assertFalse(VideoEditorPro.isSupportedSpeed(0f))
        assertFalse(VideoEditorPro.isSupportedSpeed(Float.NaN))
    }

    // ---- gifFrameTimes ----

    @Test
    fun gifFrameTimesAt10Fps() {
        assertEquals(
            listOf(0L, 100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L, 900L),
            VideoEditorPro.gifFrameTimes(0, 1_000, 10),
        )
        // Start offset is preserved; last frame stays inside the window.
        assertEquals(
            listOf(2_000L, 2_100L, 2_200L),
            VideoEditorPro.gifFrameTimes(2_000, 250, 10),
        )
        // A window shorter than one interval still yields its first frame.
        assertEquals(listOf(500L), VideoEditorPro.gifFrameTimes(500, 50, 10))
    }

    @Test
    fun gifFrameTimesCapsAt300Frames() {
        // 30 s at 10 fps is exactly the cap.
        val thirtySeconds = VideoEditorPro.gifFrameTimes(0, 30_000, 10)
        assertEquals(300, thirtySeconds.size)
        assertEquals(29_900L, thirtySeconds.last())
        // Longer requests are truncated, not extended.
        val capped = VideoEditorPro.gifFrameTimes(1_000, 120_000, 10)
        assertEquals(VideoEditorPro.GIF_MAX_FRAMES, capped.size)
        assertEquals(1_000L, capped.first())
    }

    @Test
    fun gifFrameTimesRejectsInvalidInput() {
        assertEquals(emptyList<Long>(), VideoEditorPro.gifFrameTimes(0, 0, 10))
        assertEquals(emptyList<Long>(), VideoEditorPro.gifFrameTimes(0, -1_000, 10))
        assertEquals(emptyList<Long>(), VideoEditorPro.gifFrameTimes(0, 1_000, 0))
        assertEquals(emptyList<Long>(), VideoEditorPro.gifFrameTimes(0, 1_000, -10))
        // Negative start clamps to zero.
        assertEquals(
            listOf(0L, 100L),
            VideoEditorPro.gifFrameTimes(-500, 200, 10),
        )
    }

    // ---- gifSize ----

    @Test
    fun gifSizeDownscalesKeepingAspect() {
        assertEquals(480 to 270, VideoEditorPro.gifSize(1920, 1080, 480))
        assertEquals(480 to 1067, VideoEditorPro.gifSize(1080, 2400, 480))
        assertEquals(480 to 480, VideoEditorPro.gifSize(1000, 1000, 480))
        // Extreme aspect still yields at least 1 px of height.
        assertEquals(480 to 1, VideoEditorPro.gifSize(10_000, 10, 480))
    }

    @Test
    fun gifSizeNeverUpscales() {
        assertEquals(320 to 240, VideoEditorPro.gifSize(320, 240, 480))
        assertEquals(480 to 360, VideoEditorPro.gifSize(480, 360, 480))
    }

    @Test
    fun gifSizeRejectsInvalidInput() {
        assertEquals(0 to 0, VideoEditorPro.gifSize(0, 1080, 480))
        assertEquals(0 to 0, VideoEditorPro.gifSize(1920, 0, 480))
        assertEquals(0 to 0, VideoEditorPro.gifSize(-1920, 1080, 480))
        assertEquals(0 to 0, VideoEditorPro.gifSize(1920, 1080, 0))
    }

    // ---- mergeCompatible ----

    private fun videoSig(
        mime: String = "video/avc",
        width: Int = 1080,
        height: Int = 2400,
    ) = VideoEditorPro.TrackSig(mime, width, height, sampleRate = 0, channels = 0)

    private fun audioSig(
        mime: String = "audio/mp4a-latm",
        sampleRate: Int = 48_000,
        channels: Int = 2,
    ) = VideoEditorPro.TrackSig(mime, width = 0, height = 0, sampleRate, channels)

    @Test
    fun mergeCompatibleAcceptsIdenticalTracks() {
        assertTrue(VideoEditorPro.mergeCompatible(videoSig(), videoSig()))
        assertTrue(VideoEditorPro.mergeCompatible(audioSig(), audioSig()))
        // Mime comparison is case-insensitive.
        assertTrue(VideoEditorPro.mergeCompatible(videoSig("VIDEO/AVC"), videoSig()))
    }

    @Test
    fun mergeCompatibleRejectsCodecOrGeometryMismatch() {
        assertFalse(VideoEditorPro.mergeCompatible(videoSig(), videoSig("video/hevc")))
        assertFalse(VideoEditorPro.mergeCompatible(videoSig(), videoSig(width = 720)))
        assertFalse(VideoEditorPro.mergeCompatible(videoSig(), videoSig(height = 1920)))
        assertFalse(VideoEditorPro.mergeCompatible(videoSig(), audioSig()))
    }

    @Test
    fun mergeCompatibleRejectsAudioMismatch() {
        assertFalse(
            VideoEditorPro.mergeCompatible(audioSig(), audioSig(sampleRate = 44_100)))
        assertFalse(VideoEditorPro.mergeCompatible(audioSig(), audioSig(channels = 1)))
        assertFalse(VideoEditorPro.mergeCompatible(audioSig(), audioSig("audio/opus")))
    }

    @Test
    fun mergeCompatibleRejectsBlankMime() {
        assertFalse(VideoEditorPro.mergeCompatible(videoSig(""), videoSig("")))
        assertFalse(VideoEditorPro.mergeCompatible(videoSig(" "), videoSig()))
    }

    // ---- Output names ----

    @Test
    fun outputNamesDeriveFromDisplayName() {
        assertEquals("Game_part1.mp4", VideoEditorPro.partName("Game.mp4", 1))
        assertEquals("Game_part2.mp4", VideoEditorPro.partName("Game.mp4", 2))
        assertEquals("Game_merged.mp4", VideoEditorPro.mergedName("Game.mp4"))
        assertEquals("Game_0.5x.mp4", VideoEditorPro.speedName("Game.mp4", 0.5f))
        assertEquals("Game_1.5x.mp4", VideoEditorPro.speedName("Game.mp4", 1.5f))
        assertEquals("Game_2.0x.mp4", VideoEditorPro.speedName("Game.mp4", 2.0f))
        assertEquals("Game_gif.gif", VideoEditorPro.gifName("Game.mp4"))
        assertEquals("recording_part1.mp4", VideoEditorPro.partName(null, 1))
        assertEquals("recording_gif.gif", VideoEditorPro.gifName("  "))
    }
}
