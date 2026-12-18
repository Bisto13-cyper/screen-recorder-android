package com.bisto.screenrecorder.core

import android.content.Context
import java.io.File

/**
 * Sidecar persistence for V4 "smart" data, keyed by recording display name
 * (same scheme as [BookmarkStore], whose [BookmarkStore.sanitizeFileName] is
 * reused so a recording's sidecars always agree on the file name):
 *
 * - transcripts: `filesDir/transcripts/<sanitized name>.json`
 *   ([TranscriptCodec.encodeSegments] output)
 * - metadata:    `filesDir/smartmeta/<sanitized name>.json`
 *   ([SmartMetaCodec.encode] output: tags + chapters + energy)
 *
 * Renaming a recording outside the app orphans its sidecars; renaming inside
 * the app migrates both via [renameRecording].
 *
 * All IO is guarded and never throws: smart data is a convenience, never a
 * reason to crash. Failures return false / empty.
 */
object SmartStore {

    private const val TRANSCRIPTS_DIR = "transcripts"
    private const val META_DIR = "smartmeta"

    /**
     * Persist [segments] for [recordingName]. Saving an empty transcript
     * deletes the sidecar instead of writing an empty file. True on success.
     */
    fun saveTranscript(
        context: Context,
        recordingName: String,
        segments: List<TranscriptSegment>,
    ): Boolean = try {
        val file = transcriptFile(context, recordingName)
        if (segments.isEmpty()) {
            !file.isFile || file.delete()
        } else {
            file.parentFile?.mkdirs()
            file.writeText(TranscriptCodec.encodeSegments(segments))
            true
        }
    } catch (_: Throwable) {
        false
    }

    /** Transcript for [recordingName], sorted by start. Empty if none/corrupt. */
    fun loadTranscript(context: Context, recordingName: String): List<TranscriptSegment> = try {
        val file = transcriptFile(context, recordingName)
        if (file.isFile) TranscriptCodec.decodeSegments(file.readText()) else emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    /** True when a non-empty transcript is stored for [recordingName]. */
    fun hasTranscript(context: Context, recordingName: String): Boolean =
        loadTranscript(context, recordingName).isNotEmpty()

    /** Delete the transcript sidecar. True if a file was removed. */
    fun deleteTranscript(context: Context, recordingName: String): Boolean = try {
        val file = transcriptFile(context, recordingName)
        file.isFile && file.delete()
    } catch (_: Throwable) {
        false
    }

    /**
     * Persist [meta] for [recordingName]. Saving an empty [SmartMeta] deletes
     * the sidecar instead of writing an empty file. True on success.
     */
    fun saveMeta(context: Context, recordingName: String, meta: SmartMeta): Boolean = try {
        val file = metaFile(context, recordingName)
        if (meta.isEmpty) {
            !file.isFile || file.delete()
        } else {
            file.parentFile?.mkdirs()
            file.writeText(SmartMetaCodec.encode(meta))
            true
        }
    } catch (_: Throwable) {
        false
    }

    /** Metadata for [recordingName]; an empty [SmartMeta] if none/corrupt. */
    fun loadMeta(context: Context, recordingName: String): SmartMeta = try {
        val file = metaFile(context, recordingName)
        if (file.isFile) SmartMetaCodec.decode(file.readText()) else SmartMeta()
    } catch (_: Throwable) {
        SmartMeta()
    }

    /**
     * Replace only the tags of [recordingName]'s metadata, preserving its
     * chapters and energy. Tags are trimmed, blanks and duplicates dropped.
     * True on success.
     */
    fun updateTags(context: Context, recordingName: String, tags: List<String>): Boolean = try {
        val cleaned = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        saveMeta(context, recordingName, loadMeta(context, recordingName).copy(tags = cleaned))
    } catch (_: Throwable) {
        false
    }

    /**
     * Move both sidecars (transcript + metadata) when a recording is renamed
     * inside the app. True when every existing sidecar was moved; false when
     * neither sidecar exists or a move failed.
     */
    fun renameRecording(context: Context, oldName: String, newName: String): Boolean = try {
        val transcriptMoved = moveSidecar(
            transcriptFile(context, oldName), transcriptFile(context, newName)
        )
        val metaMoved = moveSidecar(
            metaFile(context, oldName), metaFile(context, newName)
        )
        // null = sidecar did not exist; success needs >= 1 moved, none failed.
        val results = listOfNotNull(transcriptMoved, metaMoved)
        results.isNotEmpty() && results.all { it }
    } catch (_: Throwable) {
        false
    }

    /**
     * Every stored transcript, keyed by sanitized base name (file name without
     * the `.json` suffix, e.g. `"REC_20261218.mp4"`). Empty/corrupt sidecars
     * are skipped. For cross-recording transcript search.
     */
    fun allTranscripts(context: Context): Map<String, List<TranscriptSegment>> = try {
        val dir = File(context.filesDir, TRANSCRIPTS_DIR)
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?: return emptyMap()
        val result = LinkedHashMap<String, List<TranscriptSegment>>()
        for (file in files.sortedBy { it.name }) {
            val segments = try {
                TranscriptCodec.decodeSegments(file.readText())
            } catch (_: Throwable) {
                emptyList()
            }
            if (segments.isNotEmpty()) {
                result[file.name.removeSuffix(".json")] = segments
            }
        }
        result
    } catch (_: Throwable) {
        emptyMap()
    }

    // ---- Internals ----

    private fun transcriptFile(context: Context, recordingName: String): File =
        File(
            File(context.filesDir, TRANSCRIPTS_DIR),
            BookmarkStore.sanitizeFileName(recordingName) + ".json",
        )

    private fun metaFile(context: Context, recordingName: String): File =
        File(
            File(context.filesDir, META_DIR),
            BookmarkStore.sanitizeFileName(recordingName) + ".json",
        )

    /** True = moved (or already in place), false = failed, null = no source file. */
    private fun moveSidecar(from: File, to: File): Boolean? = try {
        when {
            !from.isFile -> null
            from.absolutePath == to.absolutePath -> true
            else -> {
                to.parentFile?.mkdirs()
                if (from.renameTo(to)) {
                    true
                } else {
                    // Cross-filesystem fallback (should not happen in filesDir).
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
