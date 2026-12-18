package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.core.ModePreset
import com.bisto.screenrecorder.core.Quality
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.Resolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingSettingsTest {

    @Test
    fun presetsConfigureAudioAndCapture() {
        val gaming = RecordingSettings().applyPreset(ModePreset.GAMING)
        assertEquals(AudioSource.INTERNAL, gaming.audioSource)
        assertEquals(60, gaming.fps)
        assertEquals(Quality.HIGH, gaming.quality)

        val silent = RecordingSettings().applyPreset(ModePreset.SILENT)
        assertEquals(AudioSource.NONE, silent.audioSource)
        assertEquals(0, silent.countdownSec)

        val tutorial = RecordingSettings().applyPreset(ModePreset.TUTORIAL)
        assertEquals(AudioSource.BOTH, tutorial.audioSource)
    }

    @Test
    fun encodeSizeScalesLongEdgeAndStaysEven() {
        val settings = RecordingSettings(resolution = Resolution.P720)
        // Portrait phone 1080x2400 -> long edge 1280, aspect preserved.
        val (w, h) = settings.encodeSize(1080, 2400)
        assertEquals(1280, h)
        assertEquals(576, w)
        assertTrue(w % 2 == 0 && h % 2 == 0)
    }

    @Test
    fun encodeSizeNeverUpscales() {
        val settings = RecordingSettings(resolution = Resolution.P1080)
        val (w, h) = settings.encodeSize(720, 1280)
        assertEquals(720, w)
        assertEquals(1280, h)
    }

    @Test
    fun encodeSizeNativeKeepsDisplay() {
        val settings = RecordingSettings(resolution = Resolution.NATIVE)
        assertEquals(1080 to 2400, settings.encodeSize(1080, 2400))
    }

    @Test
    fun fallbackBitrateScalesWithQualityAndSize() {
        val low = RecordingSettings.fallbackBitrate(1920, 1080, 30, Quality.LOW)
        val balanced = RecordingSettings.fallbackBitrate(1920, 1080, 30, Quality.BALANCED)
        val high = RecordingSettings.fallbackBitrate(1920, 1080, 30, Quality.HIGH)
        assertTrue(low < balanced && balanced < high)
        assertTrue(high in 1_000_000..50_000_000)
        // 60fps needs more than 30fps.
        assertTrue(
            RecordingSettings.fallbackBitrate(1920, 1080, 60, Quality.BALANCED) > balanced)
        // Invalid input is 0, not a crash.
        assertEquals(0, RecordingSettings.fallbackBitrate(0, 1080, 30, Quality.HIGH))
    }

    @Test
    fun formatDuration() {
        assertEquals("00:00", Format.duration(0))
        assertEquals("01:05", Format.duration(65_000))
        assertEquals("1:02:03", Format.duration(3_723_000))
        assertEquals("00:00", Format.duration(-5))
    }

    @Test
    fun formatBytes() {
        assertEquals("512 B", Format.bytes(512))
        assertEquals("1.0 KB", Format.bytes(1024))
        assertEquals("1.5 MB", Format.bytes(1536 * 1024))
        assertEquals("?", Format.bytes(-1))
    }

    @Test
    fun formatBitrate() {
        assertEquals("—", Format.bitrate(0))
        assertEquals("128 kbps", Format.bitrate(128_000))
        assertEquals("8.0 Mbps", Format.bitrate(8_000_000))
    }

    @Test
    fun kotlinMixFallbackSoftClips() {
        val loud = ShortArray(4) { 30_000 }
        val mixed = NativeCore.mixPcmFallback(loud, loud, 1f, 1f)
        // Soft clipping: result saturates below full scale, never wraps negative.
        assertTrue(mixed.all { it > 20_000 })
        // Length is max of inputs; silence + signal passes through (clipped).
        val a = shortArrayOf(1000, -1000)
        val b = ShortArray(0)
        assertEquals(2, NativeCore.mixPcmFallback(a, b, 1f, 1f).size)
    }

    @Test
    fun sanitizeFilenameFallback() {
        // Without the .so on the unit-test JVM this exercises the fallback.
        assertEquals("recording", NativeCore.sanitizeFilenameSafe("   "))
        assertTrue("/" !in NativeCore.sanitizeFilenameSafe("a/b:c"))
    }
}
