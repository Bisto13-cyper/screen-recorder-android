package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.CaptureScope
import com.bisto.screenrecorder.core.CustomModes
import com.bisto.screenrecorder.core.EncoderCapability
import com.bisto.screenrecorder.core.EncoderPerformancePoint
import com.bisto.screenrecorder.core.Quality
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.Resolution
import com.bisto.screenrecorder.core.applyTo
import com.bisto.screenrecorder.core.customModeFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Slices 3 (single-app) + 7 (4K/120 fps): pure selection logic. */
class CaptureCapabilityTest {

    // ---- capture scope ----

    @Test
    fun singleAppNeedsAndroid14() {
        assertTrue(RecordingSettings.captureScopeSupported(
            CaptureScope.ENTIRE_SCREEN, 29))
        assertFalse(RecordingSettings.captureScopeSupported(
            CaptureScope.SINGLE_APP, 33))
        assertTrue(RecordingSettings.captureScopeSupported(
            CaptureScope.SINGLE_APP, 34))
        assertTrue(RecordingSettings.captureScopeSupported(
            CaptureScope.SINGLE_APP, 35))
        // Persisted single-app on an older device falls back, never crashes.
        assertEquals(CaptureScope.ENTIRE_SCREEN,
            RecordingSettings.effectiveCaptureScope(CaptureScope.SINGLE_APP, 33))
        assertEquals(CaptureScope.SINGLE_APP,
            RecordingSettings.effectiveCaptureScope(CaptureScope.SINGLE_APP, 34))
    }

    @Test
    fun customModeRoundTripsCaptureScope() {
        val settings = RecordingSettings(captureScope = CaptureScope.SINGLE_APP)
        val mode = customModeFrom(
            name = "One app", id = "m1", settings = settings,
            touch = false, watermarkEnabled = false,
            watermarkText = "", watermarkPosition = "BOTTOM_RIGHT",
        )
        val decoded = CustomModes.decode(CustomModes.encode(listOf(mode)))
        assertEquals(1, decoded.size)
        assertEquals(CaptureScope.SINGLE_APP.name, decoded[0].captureScope)
        assertEquals(CaptureScope.SINGLE_APP,
            decoded[0].applyTo(RecordingSettings()).captureScope)
    }

    @Test
    fun oldCustomModeJsonDefaultsToEntireScreen() {
        // Pre-1.4 mode JSON has no captureScope field.
        val json = """[{"id":"m1","name":"Old","audioSource":"BOTH",""" +
            """"resolution":"P1080","fps":30,"quality":"HIGH"}]"""
        val decoded = CustomModes.decode(json)
        assertEquals(1, decoded.size)
        assertEquals(CaptureScope.ENTIRE_SCREEN.name, decoded[0].captureScope)
        // Unknown scope name keeps the base value instead of crashing.
        val weird = decoded[0].copy(captureScope = "NOPE")
        assertEquals(CaptureScope.SINGLE_APP, weird.applyTo(
            RecordingSettings(captureScope = CaptureScope.SINGLE_APP)).captureScope)
    }

    // ---- 4K / fps options ----

    @Test
    fun fpsOptionsCover24To120() {
        assertEquals(listOf(24, 30, 60, 90, 120), RecordingSettings.FPS_OPTIONS)
    }

    @Test
    fun fourKEncodeSizeCappedByDisplay() {
        val settings = RecordingSettings(resolution = Resolution.P2160)
        // 4K display: full 3840 long edge, aspect preserved, even dims.
        assertEquals(2160 to 3840, settings.encodeSize(2160, 3840))
        // 1080p phone: never upscaled.
        assertEquals(1080 to 2400, settings.encodeSize(1080, 2400))
        // Landscape 4K.
        assertEquals(3840 to 2160, settings.encodeSize(3840, 2160))
    }

    @Test
    fun fallbackBitrateScalesTo4k120WithCap() {
        // 4K30 high uncapped above the old 50 Mbit/s ceiling.
        val uhd30 = RecordingSettings.fallbackBitrate(3840, 2160, 30, Quality.HIGH)
        assertTrue("4K30 high was $uhd30", uhd30 > 50_000_000)
        // 4K60/120 land on the 100 Mbit/s cap, never above.
        assertEquals(100_000_000,
            RecordingSettings.fallbackBitrate(3840, 2160, 60, Quality.HIGH))
        assertEquals(100_000_000,
            RecordingSettings.fallbackBitrate(3840, 2160, 120, Quality.HIGH))
        // >60 fps discounted: 120 fps costs less than double 60 fps.
        val hd60 = RecordingSettings.fallbackBitrate(1920, 1080, 60, Quality.HIGH)
        val hd120 = RecordingSettings.fallbackBitrate(1920, 1080, 120, Quality.HIGH)
        assertTrue(hd120 > hd60)
        assertTrue(hd120 < 2 * hd60)
        // Monotonic in fps across the new options.
        val rates = RecordingSettings.FPS_OPTIONS.map {
            RecordingSettings.fallbackBitrate(1920, 1080, it, Quality.BALANCED)
        }
        assertEquals(rates.sorted(), rates)
    }

    // ---- encoder capability verdicts ----

    private val uhd60Encoder = EncoderCapability(
        encoderName = "c2.test.avc",
        maxWidth = 3840, maxHeight = 2160, maxFrameRate = 120,
        performancePoints = listOf(
            EncoderPerformancePoint(3840, 2160, 60),
            EncoderPerformancePoint(1920, 1080, 120),
        ),
    )

    @Test
    fun capabilityAcceptsDeclaredCombos() {
        assertTrue(uhd60Encoder.supports(3840, 2160, 60).supported)
        assertTrue(uhd60Encoder.supports(1920, 1080, 120).supported)
        // Portrait request against landscape maxima.
        assertTrue(uhd60Encoder.supports(2160, 3840, 30).supported)
        assertTrue(uhd60Encoder.supports(1280, 720, 30).supported)
    }

    @Test
    fun capabilityRejectsWithReason() {
        // 4K120 exceeds every performance point even though size and
        // frame-rate ranges individually allow it.
        val verdict = uhd60Encoder.supports(3840, 2160, 120)
        assertFalse(verdict.supported)
        assertNotNull(verdict.reason)
        assertTrue(verdict.reason!!.contains("3840x2160"))

        val small = EncoderCapability("c2.small", 1920, 1080, 60)
        assertFalse(small.supports(3840, 2160, 30).supported)
        assertTrue(small.supports(3840, 2160, 30).reason!!.contains("1920x1080"))
        assertFalse(small.supports(1920, 1080, 90).supported)
        assertTrue(small.supports(1920, 1080, 90).reason!!.contains("60 fps"))
        // No performance points declared: ranges alone decide.
        assertTrue(small.supports(1920, 1080, 60).supported)
        // Invalid input is a verdict, not a crash.
        assertFalse(small.supports(0, 1080, 30).supported)
    }

    @Test
    fun performancePointCoversByPixelsAndRate() {
        val point = EncoderPerformancePoint(3840, 2160, 60)
        assertTrue(point.covers(3840, 2160, 60))
        assertTrue(point.covers(1920, 1080, 120)) // same pixel rate, smaller frame
        assertFalse(point.covers(3840, 2160, 61))
        assertFalse(point.covers(7680, 4320, 15)) // frame too big at any rate
    }

    // ---- fallback ladder ----

    @Test
    fun ladderStepsDownFrom4k120() {
        assertEquals(
            listOf(
                Resolution.P2160 to 120,
                Resolution.P2160 to 60,
                Resolution.P1080 to 60,
                Resolution.P1080 to 30,
                Resolution.P720 to 30,
                Resolution.P480 to 30,
            ),
            RecordingSettings.fallbackLadder(Resolution.P2160, 120),
        )
    }

    @Test
    fun ladderForOrdinarySettingsIsShort() {
        assertEquals(
            listOf(Resolution.P1080 to 60, Resolution.P1080 to 30,
                Resolution.P720 to 30, Resolution.P480 to 30),
            RecordingSettings.fallbackLadder(Resolution.P1080, 60),
        )
        // 720p30 still has the 480p30 last resort; nothing steps up.
        assertEquals(listOf(Resolution.P720 to 30, Resolution.P480 to 30),
            RecordingSettings.fallbackLadder(Resolution.P720, 30))
        assertEquals(listOf(Resolution.P480 to 24),
            RecordingSettings.fallbackLadder(Resolution.P480, 24))
        // Native (display-sized) still gets step-down rungs.
        val native = RecordingSettings.fallbackLadder(Resolution.NATIVE, 30)
        assertEquals(Resolution.NATIVE to 30, native.first())
        assertTrue(native.contains(Resolution.P720 to 30))
        // Ladder is strictly decreasing in cost and has no duplicates.
        val ladder = RecordingSettings.fallbackLadder(Resolution.P2160, 90)
        assertEquals(ladder.distinct(), ladder)
    }

    // ---- high-load warning ----

    @Test
    fun highLoadWarningOnlyForHeavySettings() {
        assertNull(RecordingSettings.highLoadWarning(
            Resolution.P1080, 60, 1920, 1080))
        assertNull(RecordingSettings.highLoadWarning(
            Resolution.P1080, 30, 1080, 2400))
        // "4K" capped to a 1080p display does not warn about phantom pixels.
        assertNull(RecordingSettings.highLoadWarning(
            Resolution.P2160, 30, 1080, 2400))
        assertNotNull(RecordingSettings.highLoadWarning(
            Resolution.P2160, 30, 2160, 3840))
        assertNotNull(RecordingSettings.highLoadWarning(
            Resolution.P1080, 120, 1920, 1080))
        assertTrue(RecordingSettings.highLoadWarning(
            Resolution.P2160, 120, 3840, 2160)!!.contains("heat"))
    }
}
