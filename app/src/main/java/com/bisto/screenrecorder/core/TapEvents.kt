package com.bisto.screenrecorder.core

import android.content.Context
import java.io.File
import java.util.Locale

/**
 * One tap captured during a recording, for auto-zoom export.
 *
 * [timeMs] is milliseconds from the start of the recording on the same
 * pause-aware elapsed clock the overlay timer shows (paused time does not
 * count, matching the video timeline). [xNorm]/[yNorm] are the tap centre
 * normalized to 0..1 in display space (0,0 = top-left). They come from the
 * tapped element's bounds centre — see TouchIndicatorService for why that
 * is an approximation of the fingertip, not the fingertip itself.
 */
data class TapEvent(
    val timeMs: Long,
    val xNorm: Float,
    val yNorm: Float,
) {
    /** Clamped copy: non-negative time, coordinates inside the frame. */
    fun sanitized(): TapEvent = TapEvent(
        timeMs = timeMs.coerceAtLeast(0),
        xNorm = if (xNorm.isFinite()) xNorm.coerceIn(0f, 1f) else 0.5f,
        yNorm = if (yNorm.isFinite()) yNorm.coerceIn(0f, 1f) else 0.5f,
    )
}

/**
 * Tap sidecar store for auto-zoom, mirroring [BookmarkStore]: one JSON
 * file per recording in `filesDir/taps/<sanitized recording name>.json`,
 * keyed by recording *name*, never touching the video file, no storage
 * permission needed. Renaming inside the app should migrate the sidecar
 * via [renameRecording] (same caveat as bookmarks: renaming outside the
 * app orphans it).
 *
 * ## Why there is a "pending" file
 * The touch-indicator service knows a recording is running and its elapsed
 * time, but [RecorderState] does not expose the in-progress file name —
 * `lastSavedName` only appears once the recording is saved. So during a
 * recording taps accumulate in memory and are flushed (throttled) to
 * `filesDir/taps/_pending.json`; when the saved name appears,
 * [finishSession] moves them to that recording's sidecar. If the process
 * dies mid-recording the pending file survives and the editor can rescue
 * it via [loadForRecording], which only claims it when its session start
 * is close to the recording's MediaStore date-added time (the pending
 * entry is created at encoding start), so taps are not silently attached
 * to an unrelated recording.
 *
 * All IO is guarded and thread-safe (one lock around the in-memory
 * session and every file operation): failures return an empty list /
 * false / 0 instead of throwing. Taps are a convenience for one export
 * feature, never a reason to crash a recording. Writes go through a
 * temp file + rename so a crash mid-flush cannot corrupt the sidecar.
 *
 * The JSON is encoded/decoded by hand (no org.json) so the pure helpers
 * [encodeTaps]/[decodeTaps]/[decodeStartedAtWallMs] run in plain JVM
 * unit tests. Format:
 * `{"version":1,"startedAtWallMs":123,"taps":[{"t":1000,"x":0.5,"y":0.25}]}`
 * A bare array of tap objects is also accepted when decoding.
 */
object TapEventStore {

    private const val DIR_NAME = "taps"
    private const val PENDING_FILE_NAME = "_pending.json"

    /** Hard cap so a tap-happy session cannot grow the sidecar unbounded. */
    const val MAX_TAPS = 2_000

    /** Minimum gap between pending-file flushes while recording. */
    private const val FLUSH_THROTTLE_MS = 500L

    /**
     * How close (ms) a pending session's start must be to a recording's
     * date-added time for [loadForRecording] to claim it. The pending
     * MediaStore entry is created seconds after the tap session begins
     * (countdown excluded: the session begins when recording starts), so
     * a minute is generous without reaching neighbouring recordings in
     * normal use.
     */
    private const val CLAIM_WINDOW_MS = 60_000L

    private val lock = Any()

    // In-memory session state, guarded by [lock].
    private var sessionActive = false
    private var sessionStartedAtWallMs = 0L
    private val sessionTaps = mutableListOf<TapEvent>()
    private var lastFlushAtMs = 0L

    // ---- Recording session (called by TouchIndicatorService) ----

    /**
     * Start collecting taps for a new recording. Any previous unclaimed
     * pending file is discarded: it belonged to a recording whose name
     * never arrived, and keeping it risks attaching those taps to this
     * recording. (The editor rescue path runs before the next recording
     * in normal use.)
     */
    fun beginSession(context: Context) {
        synchronized(lock) {
            sessionActive = true
            sessionStartedAtWallMs = System.currentTimeMillis()
            sessionTaps.clear()
            lastFlushAtMs = 0L
            try {
                pendingFile(context).delete()
            } catch (_: Throwable) {
                // Best effort; finishSession overwrites/deletes anyway.
            }
        }
    }

    /**
     * Append one tap to the active session and flush the pending file
     * (throttled to [FLUSH_THROTTLE_MS]; [finishSession] and [flush]
     * always write). No-op returning false when no session is active or
     * the [MAX_TAPS] cap is reached. Safe to call from any thread.
     */
    fun recordTap(context: Context, event: TapEvent): Boolean {
        synchronized(lock) {
            if (!sessionActive || sessionTaps.size >= MAX_TAPS) return false
            sessionTaps += event.sanitized()
            val now = System.currentTimeMillis()
            if (now - lastFlushAtMs >= FLUSH_THROTTLE_MS) {
                writePendingLocked(context)
                lastFlushAtMs = now
            }
            return true
        }
    }

    /** Force the pending file to disk (e.g. when recording pauses). */
    fun flush(context: Context) {
        synchronized(lock) {
            if (!sessionActive) return
            writePendingLocked(context)
            lastFlushAtMs = System.currentTimeMillis()
        }
    }

    /**
     * The recording was saved as [recordingName]: move the session taps
     * into that recording's sidecar (or delete the pending file when no
     * taps were captured, so an empty sidecar never shadows the editor's
     * rescue check). Returns how many taps were stored.
     */
    fun finishSession(context: Context, recordingName: String): Int {
        synchronized(lock) {
            val taps = sessionTaps.toList()
            val startedAt = sessionStartedAtWallMs
            val wasActive = sessionActive
            clearSessionLocked()
            return try {
                if (taps.isEmpty()) {
                    // Only delete the pending file when it is ours; an
                    // orphaned pending file from a dead process belongs
                    // to the editor rescue path, not to this call.
                    if (wasActive) pendingFile(context).delete()
                    0
                } else {
                    val target = fileFor(context, recordingName)
                    writeAtomically(target, encodeTaps(taps, startedAt))
                    pendingFile(context).delete()
                    taps.size
                }
            } catch (_: Throwable) {
                // The pending file (if the flush landed) still holds the
                // taps for the editor rescue path; never crash on save.
                0
            }
        }
    }

    /** The recording failed/was discarded: drop its taps entirely. */
    fun discardSession(context: Context) {
        synchronized(lock) {
            clearSessionLocked()
            try {
                pendingFile(context).delete()
            } catch (_: Throwable) {
            }
        }
    }

    /** True while a tap session is collecting (diagnostics/tests). */
    fun isSessionActive(): Boolean = synchronized(lock) { sessionActive }

    // ---- Editor / library side ----

    /** All taps stored for [recordingName], sorted by time. Empty on error. */
    fun list(context: Context, recordingName: String): List<TapEvent> {
        synchronized(lock) {
            return try {
                val file = fileFor(context, recordingName)
                if (file.isFile) decodeTaps(file.readText()) else emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }

    /**
     * Taps for the editor: the recording's own sidecar when present,
     * otherwise a rescued pending session whose start is within
     * [CLAIM_WINDOW_MS] of [dateAddedSec] (MediaStore seconds; pass 0
     * when unknown, which disables claiming). A claimed pending file is
     * moved into the recording's sidecar so the rescue happens once.
     * Never claims while a recording session is actively collecting —
     * that pending file belongs to the recording in progress.
     */
    fun loadForRecording(
        context: Context,
        recordingName: String,
        dateAddedSec: Long,
    ): List<TapEvent> {
        synchronized(lock) {
            val existing = try {
                val file = fileFor(context, recordingName)
                if (file.isFile) decodeTaps(file.readText()) else emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
            if (existing.isNotEmpty() || sessionActive || dateAddedSec <= 0) {
                return existing
            }
            return try {
                val pending = pendingFile(context)
                if (!pending.isFile) return emptyList()
                val json = pending.readText()
                val startedAt = decodeStartedAtWallMs(json)
                    ?: pending.lastModified().takeIf { it > 0 }
                    ?: return emptyList()
                val deltaMs = kotlin.math.abs(startedAt - dateAddedSec * 1000)
                if (deltaMs > CLAIM_WINDOW_MS) return emptyList()
                val taps = decodeTaps(json)
                if (taps.isEmpty()) return emptyList()
                // Claim it: move into the named sidecar, drop pending.
                writeAtomically(fileFor(context, recordingName), json)
                pending.delete()
                taps
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }

    /** Delete all taps for [recordingName]. True if a file was removed. */
    fun clear(context: Context, recordingName: String): Boolean {
        synchronized(lock) {
            return try {
                val file = fileFor(context, recordingName)
                file.isFile && file.delete()
            } catch (_: Throwable) {
                false
            }
        }
    }

    /** Move the sidecar file when a recording is renamed inside the app. */
    fun renameRecording(context: Context, oldName: String, newName: String): Boolean {
        synchronized(lock) {
            return try {
                val from = fileFor(context, oldName)
                val to = fileFor(context, newName)
                when {
                    !from.isFile -> false
                    from.absolutePath == to.absolutePath -> true
                    else -> {
                        to.parentFile?.mkdirs()
                        if (from.renameTo(to)) true
                        else {
                            to.writeText(from.readText())
                            from.delete()
                            true
                        }
                    }
                }
            } catch (_: Throwable) {
                false
            }
        }
    }

    // ---- Pure helpers (unit-testable, no Android) ----

    /**
     * Encode [taps] (sorted, sanitized, capped at [MAX_TAPS]) with the
     * session start wall-clock time. Coordinates use 4 decimal places —
     * sub-pixel precision even on a 2400px-tall display.
     */
    fun encodeTaps(taps: List<TapEvent>, startedAtWallMs: Long): String {
        val body = taps.map { it.sanitized() }
            .sortedBy { it.timeMs }
            .take(MAX_TAPS)
            .joinToString(separator = ",") { tap ->
                "{\"t\":${tap.timeMs}," +
                    "\"x\":${formatNorm(tap.xNorm)}," +
                    "\"y\":${formatNorm(tap.yNorm)}}"
            }
        return "{\"version\":1,\"startedAtWallMs\":${startedAtWallMs.coerceAtLeast(0)}," +
            "\"taps\":[$body]}"
    }

    /**
     * Tolerant inverse of [encodeTaps]: malformed entries are skipped,
     * unknown fields ignored, values clamped, result sorted by time and
     * capped at [MAX_TAPS]. Never throws.
     */
    fun decodeTaps(json: String): List<TapEvent> {
        val result = mutableListOf<TapEvent>()
        var i = 0
        while (i < json.length && result.size < MAX_TAPS) {
            if (json[i] != '{') {
                i++
                continue
            }
            val end = matchingBrace(json, i)
            if (end < 0) break
            val obj = json.substring(i, end + 1)
            parseTapObject(obj)?.let { result += it }
            // Step one char in, not past the object: the outer envelope
            // object contains the tap objects nested inside it.
            i++
        }
        return result.sortedBy { it.timeMs }
    }

    /** The `startedAtWallMs` envelope field, or null when absent/invalid. */
    fun decodeStartedAtWallMs(json: String): Long? =
        Regex(""""startedAtWallMs"\s*:\s*(-?\d+)""")
            .find(json)?.groupValues?.get(1)?.toLongOrNull()
            ?.takeIf { it > 0 }

    // ---- Internals ----

    private fun clearSessionLocked() {
        sessionActive = false
        sessionStartedAtWallMs = 0L
        sessionTaps.clear()
        lastFlushAtMs = 0L
    }

    private fun fileFor(context: Context, recordingName: String): File =
        File(
            File(context.filesDir, DIR_NAME),
            BookmarkStore.sanitizeFileName(recordingName) + ".json",
        )

    private fun pendingFile(context: Context): File =
        File(File(context.filesDir, DIR_NAME), PENDING_FILE_NAME)

    private fun writePendingLocked(context: Context) {
        try {
            writeAtomically(
                pendingFile(context),
                encodeTaps(sessionTaps, sessionStartedAtWallMs),
            )
        } catch (_: Throwable) {
            // In-memory taps survive; finishSession writes them directly.
        }
    }

    /** Write via a sibling temp file + rename; throws on IO failure. */
    private fun writeAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            // Rename can fail on some filesystems when the target exists;
            // fall back to a direct write rather than losing the taps.
            target.writeText(text)
            temp.delete()
        }
    }

    private fun formatNorm(value: Float): String =
        String.format(Locale.US, "%.4f", value.coerceIn(0f, 1f))

    /** Index of the '}' matching the '{' at [start], respecting strings. */
    private fun matchingBrace(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            when {
                escaped -> escaped = false
                inString && ch == '\\' -> escaped = true
                ch == '"' -> inString = !inString
                !inString && ch == '{' -> depth++
                !inString && ch == '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun parseTapObject(obj: String): TapEvent? {
        // The envelope object also reaches here; it has no "t" field at
        // its own level... but its nested taps do, and the regex would
        // find the first one. Reject objects containing a nested "taps"
        // array so the envelope is not mistaken for its first tap.
        if (obj.contains("\"taps\"")) return null
        val timeMs = Regex(""""t"\s*:\s*(-?\d+)""")
            .find(obj)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val x = Regex(""""x"\s*:\s*(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)""")
            .find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: return null
        val y = Regex(""""y"\s*:\s*(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)""")
            .find(obj)?.groupValues?.get(1)?.toFloatOrNull() ?: return null
        return TapEvent(timeMs, x, y).sanitized()
    }
}
