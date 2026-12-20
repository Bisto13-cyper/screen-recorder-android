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
