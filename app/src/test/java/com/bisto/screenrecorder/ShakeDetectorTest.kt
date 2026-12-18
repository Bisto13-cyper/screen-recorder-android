package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.ShakeDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class ShakeDetectorTest {

    private val g = ShakeDetector.GRAVITY_MS2

    /**
     * One hard swing as a real sensor stream sees it: a ~3.1g peak along x
     * (alternating direction per swing), then the trough back near 1g that
     * re-arms the detector for the next peak. Returns the peak's result.
     */
    private fun swing(detector: ShakeDetector, nowMs: Long, sign: Float = 1f): Boolean {
        val result = detector.onSample(sign * 3.1f * g, 0f, 0f, nowMs)
        detector.onSample(0f, 0f, g, nowMs + 50L) // trough
        return result
    }

    @Test
    fun stillPhoneNeverTriggers() {
        val detector = ShakeDetector()
        // Resting on a table: gravity on z only, sampled for 10 seconds.
        var now = 0L
        while (now <= 10_000L) {
            assertFalse(detector.onSample(0f, 0f, g, now))
            now += 20L
        }
    }

    @Test
    fun slowMovementNeverTriggers() {
        val detector = ShakeDetector()
        // Slowly tilting/rotating: gravity vector rotates between axes,
        // magnitude stays ~1g, well under the 2.7g threshold.
        var now = 0L
        while (now <= 5_000L) {
            val angle = now / 5_000.0 * Math.PI * 2
            assertFalse(
                detector.onSample(
                    (g * sin(angle)).toFloat(),
                    0f,
                    (g * cos(angle)).toFloat(),
                    now,
                ),
            )
            now += 20L
        }
        // Gentle walking-like bounce (~1.4g peaks) also stays under.
        now = 10_000L
        while (now <= 15_000L) {
            assertFalse(detector.onSample(0f, 0f, 1.4f * g, now))
            now += 100L
        }
    }

    @Test
    fun strongRepeatedShakesTriggerOnThirdPeak() {
        val detector = ShakeDetector()
        assertFalse(swing(detector, 0L, sign = 1f))
        assertFalse(swing(detector, 200L, sign = -1f))
        assertTrue(swing(detector, 400L, sign = 1f))
    }

    @Test
    fun singleJoltDoesNotTrigger() {
        val detector = ShakeDetector()
        // One hard knock (e.g. putting the phone down), then stillness.
        assertFalse(detector.onSample(4f * g, 0f, 0f, 0L))
        var now = 100L
        while (now <= 3_000L) {
            assertFalse(detector.onSample(0f, 0f, g, now))
            now += 100L
        }
    }

    @Test
    fun sustainedHighGCountsAsOnePeak() {
        val detector = ShakeDetector()
        // Above threshold continuously for 500ms (samples every 10ms):
        // debounce must collapse this into a single peak, not a shake.
        var now = 0L
        while (now <= 500L) {
            // Sustained peak sample directly (swing() would add a trough
            // that re-arms, modelling repeated swings instead).
            assertFalse(detector.onSample(3.1f * g, 0f, 0f, now))
            now += 10L
        }
    }

    @Test
    fun peaksSpreadBeyondWindowDoNotTrigger() {
        val detector = ShakeDetector() // window 1200ms, needs 3 peaks
        assertFalse(swing(detector, 0L))
        assertFalse(swing(detector, 700L, sign = -1f))
        // First peak has expired by now: only 2 peaks inside the window.
        assertFalse(swing(detector, 1_400L))
    }

    @Test
    fun cooldownSuppressesRetriggerThenAllowsAgain() {
        val detector = ShakeDetector()
        assertFalse(swing(detector, 0L))
        assertFalse(swing(detector, 200L, sign = -1f))
        assertTrue(swing(detector, 400L))

        // Tail of the same shake, inside the 2s cooldown: no re-trigger,
        // and these peaks must not accumulate towards the next gesture.
        assertFalse(swing(detector, 600L, sign = -1f))
        assertFalse(swing(detector, 800L))
        assertFalse(swing(detector, 1_000L, sign = -1f))
        assertFalse(swing(detector, 2_300L)) // still cooling down (until 2400)

        // After cooldown a fresh shake triggers normally.
        assertFalse(swing(detector, 2_500L))
        assertFalse(swing(detector, 2_700L, sign = -1f))
        assertTrue(swing(detector, 2_900L))
    }

    @Test
    fun resetClearsPartialGestureAndCooldown() {
        val detector = ShakeDetector()
        assertFalse(swing(detector, 0L))
        assertFalse(swing(detector, 200L, sign = -1f))
        detector.reset()
        // The two pre-reset peaks are forgotten.
        assertFalse(swing(detector, 400L))
        assertFalse(swing(detector, 600L, sign = -1f))
        assertTrue(swing(detector, 800L))

        // Reset also clears the cooldown.
        detector.reset()
        assertFalse(swing(detector, 900L))
        assertFalse(swing(detector, 1_100L, sign = -1f))
        assertTrue(swing(detector, 1_300L))
    }

    @Test
    fun customThresholdAndCountAreRespected() {
        // Gentler threshold, only 2 swings needed.
        val detector = ShakeDetector(thresholdG = 2.0f, requiredShakes = 2)
        assertFalse(detector.onSample(2.2f * g, 0f, 0f, 0L))
        detector.onSample(0f, 0f, g, 50L) // trough re-arms
        assertTrue(detector.onSample(-2.2f * g, 0f, 0f, 200L))
    }
}
