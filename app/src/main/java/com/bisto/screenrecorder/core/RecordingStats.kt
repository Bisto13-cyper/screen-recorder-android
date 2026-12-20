package com.bisto.screenrecorder.core

import kotlin.math.max
import kotlin.math.roundToInt

/** Post-recording stats (1.5.0). Frames counted at the GL tee when present;
 *  dropped estimate compares achieved vs target fps (static screens deliver
 *  fewer frames legitimately, so it is an estimate, labelled as such). */
data class RecordingStats(
    val durationMs: Long,
    val framesForwarded: Long,
    val targetFps: Int,
) {
    val achievedFps: Double =
        if (durationMs > 0 && framesForwarded > 0)
            framesForwarded * 1000.0 / durationMs else 0.0
    val estimatedDropped: Long =
        if (targetFps > 0 && durationMs > 0)
            max(0L, (targetFps * durationMs / 1000.0).roundToInt() - framesForwarded)
        else 0L
    fun summary(): String = if (framesForwarded > 0)
        "%.1f fps achieved (target %d) · ~%d frames not delivered".format(
            achievedFps, targetFps, estimatedDropped)
    else "Frame stats unavailable for this capture path"
}

/**
 * Excludes frames forwarded while paused from the stats: the GL tee
 * keeps forwarding during a pause, but the recorded duration excludes
 * paused time, so counting those frames would inflate achieved fps.
 * Snapshot the tee counter on pause, fold the delta in on resume;
 * [effectiveFrames] also handles stopping while still paused. Pure.
 */
class PausedFrameCounter {
    private var pausedFrames: Long = 0L
    private var framesAtPauseStart: Long? = null

    fun reset() {
        pausedFrames = 0L
        framesAtPauseStart = null
    }

    fun onPause(totalFrames: Long) {
        if (framesAtPauseStart == null) framesAtPauseStart = totalFrames
    }

    fun onResume(totalFrames: Long) {
        framesAtPauseStart?.let { start ->
            pausedFrames += (totalFrames - start).coerceAtLeast(0L)
        }
        framesAtPauseStart = null
    }

    /** [totalFrames] minus every frame forwarded while paused. */
    fun effectiveFrames(totalFrames: Long): Long {
        val inCurrentPause = framesAtPauseStart?.let { start ->
            (totalFrames - start).coerceAtLeast(0L)
        } ?: 0L
        return (totalFrames - pausedFrames - inCurrentPause)
            .coerceAtLeast(0L)
    }
}
