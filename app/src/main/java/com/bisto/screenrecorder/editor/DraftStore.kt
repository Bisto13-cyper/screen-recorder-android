package com.bisto.screenrecorder.editor

import android.content.Context
import com.bisto.screenrecorder.core.CrashLog
import java.io.File
import java.util.UUID

/**
 * Draft autosave for edit sessions: one JSON file per recording under
 * `filesDir/editor-drafts/<sanitized name>.json` (same sidecar pattern as
 * SmartStore's transcripts). Writes are atomic (unique temp file +
 * rename) so a crash mid-autosave cannot corrupt the previous draft.
 *
 * All operations are serialized on one lock: concurrent autosaves can
 * never interleave temp writes, and a clear can never race a save into
 * resurrecting a half-written draft (callers additionally queue their
 * save/clear intents in order — see EditorTab's draft mutex). Every
 * function is guarded and never throws — a failed autosave just means
 * no draft. Call off the main thread.
 */
object DraftStore {

    private const val DRAFTS_DIR = "editor-drafts"

    /** Serializes save/load/clear across every caller thread. */
    private val lock = Any()

    /** Save [session] as the draft for [recordingName]. True on success. */
    fun save(context: Context, recordingName: String,
             session: EditSession): Boolean = synchronized(lock) {
        var tmp: File? = null
        try {
            val file = draftFile(context, recordingName)
            file.parentFile?.mkdirs()
            // Unique temp name: a fixed ".tmp" let two overlapping
            // saves (or a save and a clear) clobber each other.
            val tmpFile = File(file.parentFile,
                file.name + "." + UUID.randomUUID() + ".tmp")
            tmp = tmpFile
            tmpFile.writeText(EditSessionCodec.encode(session))
            if (!tmpFile.renameTo(file)) {
                // Cross-filesystem fallback (should not happen in filesDir).
                file.writeText(tmpFile.readText())
            }
            true
        } catch (t: Throwable) {
            CrashLog.logError("DraftStore.save", t)
            false
        } finally {
            try { tmp?.delete() } catch (_: Throwable) {}
        }
    }

    /** The saved draft for [recordingName], or null when none/corrupt. */
    fun load(context: Context, recordingName: String): EditSession? =
        synchronized(lock) {
            try {
                val file = draftFile(context, recordingName)
                if (!file.isFile) null
                else EditSessionCodec.decode(file.readText())
            } catch (t: Throwable) {
                CrashLog.logError("DraftStore.load", t)
                null
            }
        }

    fun clear(context: Context, recordingName: String): Boolean =
        synchronized(lock) {
            try {
                val file = draftFile(context, recordingName)
                !file.exists() || file.delete()
            } catch (t: Throwable) {
                CrashLog.logError("DraftStore.clear", t)
                false
            }
        }

    fun hasDraft(context: Context, recordingName: String): Boolean =
        synchronized(lock) {
            try {
                draftFile(context, recordingName).isFile
            } catch (_: Throwable) {
                false
            }
        }

    private fun draftFile(context: Context, recordingName: String): File =
        File(File(context.filesDir, DRAFTS_DIR),
            sanitize(recordingName) + ".json")

    /** Filesystem-safe sidecar key (mirrors SmartStore's sanitizing). */
    fun sanitize(name: String): String {
        val cleaned = name.trim().map { ch ->
            if (ch.isLetterOrDigit() || ch == '.' || ch == '-' || ch == '_') ch
            else '_'
        }.joinToString("").trim('.', '_')
        return cleaned.ifBlank { "recording" }
    }
}
