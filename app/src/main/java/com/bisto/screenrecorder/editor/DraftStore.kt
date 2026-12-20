package com.bisto.screenrecorder.editor

import android.content.Context
import com.bisto.screenrecorder.core.CrashLog
import java.io.File

/**
 * Draft autosave for edit sessions: one JSON file per recording under
 * `filesDir/editor-drafts/<sanitized name>.json` (same sidecar pattern as
 * SmartStore's transcripts). Writes are atomic (temp file + rename) so a
 * crash mid-autosave cannot corrupt the previous draft. Every function is
 * guarded and never throws — a failed autosave just means no draft.
 * Call off the main thread.
 */
object DraftStore {

    private const val DRAFTS_DIR = "editor-drafts"

    /** Save [session] as the draft for [recordingName]. True on success. */
    fun save(context: Context, recordingName: String,
             session: EditSession): Boolean = try {
        val file = draftFile(context, recordingName)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(EditSessionCodec.encode(session))
        if (!tmp.renameTo(file)) {
            // Cross-filesystem fallback (should not happen in filesDir).
            file.writeText(tmp.readText())
            tmp.delete()
        }
        true
    } catch (t: Throwable) {
        CrashLog.logError("DraftStore.save", t)
        false
    }

    /** The saved draft for [recordingName], or null when none/corrupt. */
    fun load(context: Context, recordingName: String): EditSession? = try {
        val file = draftFile(context, recordingName)
        if (!file.isFile) null
        else EditSessionCodec.decode(file.readText())
    } catch (t: Throwable) {
        CrashLog.logError("DraftStore.load", t)
        null
    }

    fun clear(context: Context, recordingName: String): Boolean = try {
        val file = draftFile(context, recordingName)
        !file.exists() || file.delete()
    } catch (t: Throwable) {
        CrashLog.logError("DraftStore.clear", t)
        false
    }

    fun hasDraft(context: Context, recordingName: String): Boolean = try {
        draftFile(context, recordingName).isFile
    } catch (_: Throwable) {
        false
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
