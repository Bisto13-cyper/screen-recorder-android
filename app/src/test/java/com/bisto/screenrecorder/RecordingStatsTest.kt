package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.RecordingStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingStatsTest {
    @Test fun achievedFpsAndDropped() {
        val s = RecordingStats(durationMs = 10_000, framesForwarded = 540, targetFps = 60)
        assertEquals(54.0, s.achievedFps, 0.01)
        assertEquals(60L, s.estimatedDropped)
        assertTrue(s.summary().contains("54.0 fps"))
    }
    @Test fun zeroFramesUnavailable() {
        val s = RecordingStats(5_000, 0, 30)
        assertEquals(0.0, s.achievedFps, 0.0)
        assertTrue(s.summary().contains("unavailable"))
    }
    @Test fun overTargetNoNegativeDropped() {
        assertEquals(0L, RecordingStats(1_000, 120, 60).estimatedDropped)
    }
}
