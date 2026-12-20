package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.PausedFrameCounter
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

    @Test fun pausedFramesExcluded() {
        val counter = PausedFrameCounter()
        // 100 frames, pause (tee forwards 50 more), resume, +100.
        assertEquals(100L, counter.effectiveFrames(100))
        counter.onPause(100)
        assertEquals(100L, counter.effectiveFrames(150)) // stop while paused
        counter.onResume(150)
        assertEquals(200L, counter.effectiveFrames(250))
        // Second pause accumulates.
        counter.onPause(250)
        counter.onResume(280)
        assertEquals(220L, counter.effectiveFrames(300))
        // Double pause/resume are harmless; reset clears.
        counter.onPause(300); counter.onPause(310); counter.onResume(320)
        assertEquals(220L, counter.effectiveFrames(320))
        counter.reset()
        assertEquals(320L, counter.effectiveFrames(320))
    }
}
