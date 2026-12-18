package com.bisto.screenrecorder.core

import android.content.Context
import java.io.File

/** A named point inside a recording, e.g. "the boss fight starts here". */
data class Bookmark(val atMs: Long, val label: String)

/**
 * Bookmarks are stored as a sidecar JSON file per recording in
 * `filesDir/bookmarks/<sanitized recording name>.json`, so they never touch
 * the video file itself and need no storage permission. They are keyed by
 * recording *name* (MediaStore URIs are not stable across devices/restores),
 * which means renaming a recording outside the app orphans its bookmarks;
 * renaming inside the app migrates them via [renameRecording].
 *
 * All IO is guarded: failures return an empty list / false instead of
 * throwing, because bookmarks are a convenience, never a reason to crash.
 *
 * The JSON is encoded/decoded by hand (no org.json) so the pure helpers
 * [encodeBookmarks]/[decodeBookmarks] run in plain JVM unit tests.
 */
object BookmarkStore {

    private const val DIR_NAME = "bookmarks"
    private const val MAX_FILE_NAME_LENGTH = 100

    /**
     * Add a bookmark at [atMs]. A blank [label] becomes "Bookmark mm:ss".
     * Adding at a position that already has a bookmark updates its label
     * (when a non-blank label is given) instead of duplicating it.
     * Returns the full updated list, sorted by position.
     */
    fun add(
        context: Context,
        recordingName: String,
        atMs: Long,
        label: String = "",
    ): List<Bookmark> {
        val position = atMs.coerceAtLeast(0)
        val effectiveLabel = label.trim().ifBlank { "Bookmark ${Format.duration(position)}" }
        val current = list(context, recordingName)
        val updated = if (current.any { it.atMs == position }) {
            current.map { if (it.atMs == position) it.copy(label = effectiveLabel) else it }
        } else {
            (current + Bookmark(position, effectiveLabel)).sortedBy { it.atMs }
        }
        write(context, recordingName, updated)
        return updated
    }

    /** All bookmarks for [recordingName], sorted by position. Empty on any error. */
    fun list(context: Context, recordingName: String): List<Bookmark> = try {
        val file = fileFor(context, recordingName)
        if (file.isFile) decodeBookmarks(file.readText()) else emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    /** Remove the bookmark at exactly [atMs]. Returns the updated list. */
    fun remove(context: Context, recordingName: String, atMs: Long): List<Bookmark> {
        val updated = list(context, recordingName).filter { it.atMs != atMs }
        write(context, recordingName, updated)
        return updated
    }

    /** Delete all bookmarks for [recordingName]. True if a file was removed. */
    fun clear(context: Context, recordingName: String): Boolean = try {
        val file = fileFor(context, recordingName)
        file.isFile && file.delete()
    } catch (_: Throwable) {
        false
    }

    /** Move the sidecar file when a recording is renamed inside the app. */
    fun renameRecording(context: Context, oldName: String, newName: String): Boolean = try {
        val from = fileFor(context, oldName)
        val to = fileFor(context, newName)
        when {
            !from.isFile -> false
            from.absolutePath == to.absolutePath -> true
            else -> {
                to.parentFile?.mkdirs()
                if (from.renameTo(to)) true
                else {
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

    // ---- Pure helpers (unit-testable, no Android) ----

    /**
     * Turn a recording display name into a safe sidecar file name:
     * anything outside [A-Za-z0-9._-] becomes '_', leading/trailing dots
     * and spaces are trimmed, length is capped, blank falls back to
     * "recording". The ".json" suffix is added by the caller.
     */
    fun sanitizeFileName(recordingName: String): String {
        val cleaned = recordingName
            .map { ch ->
                if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                    ch == '.' || ch == '_' || ch == '-'
                ) ch else '_'
            }
            .joinToString("")
            .trim('.', ' ', '_')
            .take(MAX_FILE_NAME_LENGTH)
            .trimEnd('.', ' ')
        return cleaned.ifBlank { "recording" }
    }

    /** `[{"atMs":1234,"label":"..."}, ...]`, sorted by position. */
    fun encodeBookmarks(bookmarks: List<Bookmark>): String =
        bookmarks.sortedBy { it.atMs }.joinToString(
            separator = ",", prefix = "[", postfix = "]"
        ) { bookmark ->
            "{\"atMs\":${bookmark.atMs},\"label\":\"${escapeJson(bookmark.label)}\"}"
        }

    /**
     * Tolerant inverse of [encodeBookmarks]: malformed entries are skipped,
     * unknown fields ignored, result sorted by position. Never throws.
     */
    fun decodeBookmarks(json: String): List<Bookmark> {
        val result = mutableListOf<Bookmark>()
        var i = 0
        while (i < json.length) {
            if (json[i] != '{') {
                i++
                continue
            }
            val end = matchingBrace(json, i)
            if (end < 0) break
            parseBookmarkObject(json.substring(i, end + 1))?.let { result += it }
            i = end + 1
        }
        return result.sortedBy { it.atMs }
    }

    // ---- Internals ----

    private fun fileFor(context: Context, recordingName: String): File =
        File(File(context.filesDir, DIR_NAME), sanitizeFileName(recordingName) + ".json")

    private fun write(context: Context, recordingName: String, bookmarks: List<Bookmark>) {
        try {
            val file = fileFor(context, recordingName)
            file.parentFile?.mkdirs()
            file.writeText(encodeBookmarks(bookmarks))
        } catch (_: Throwable) {
            // Bookmarks are best-effort; losing a write must not crash the UI.
        }
    }

    private fun escapeJson(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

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

    private fun parseBookmarkObject(obj: String): Bookmark? {
        val atMs = Regex(""""atMs"\s*:\s*(-?\d+)""")
            .find(obj)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val label = parseJsonStringField(obj, "label") ?: ""
        return Bookmark(atMs.coerceAtLeast(0), label)
    }

    /** Read a `"key":"value"` string field, unescaping JSON escapes. */
    private fun parseJsonStringField(obj: String, key: String): String? {
        val keyIndex = obj.indexOf("\"$key\"")
        if (keyIndex < 0) return null
        var i = obj.indexOf(':', keyIndex + key.length + 2)
        if (i < 0) return null
        i++
        while (i < obj.length && obj[i].isWhitespace()) i++
        if (i >= obj.length || obj[i] != '"') return null
        i++
        val out = StringBuilder()
        while (i < obj.length) {
            val ch = obj[i]
            when {
                ch == '"' -> return out.toString()
                ch == '\\' && i + 1 < obj.length -> {
                    when (val esc = obj[i + 1]) {
                        '"' -> { out.append('"'); i += 2 }
                        '\\' -> { out.append('\\'); i += 2 }
                        '/' -> { out.append('/'); i += 2 }
                        'n' -> { out.append('\n'); i += 2 }
                        'r' -> { out.append('\r'); i += 2 }
                        't' -> { out.append('\t'); i += 2 }
                        'b' -> { out.append('\b'); i += 2 }
                        'f' -> { out.append('\u000C'); i += 2 }
                        'u' -> {
                            val hex = obj.substring(i + 2, minOf(i + 6, obj.length))
                            val code = hex.toIntOrNull(16)
                            if (code != null && hex.length == 4) {
                                out.append(code.toChar()); i += 6
                            } else {
                                out.append('u'); i += 2
                            }
                        }
                        else -> { out.append(esc); i += 2 }
                    }
                }
                else -> { out.append(ch); i++ }
            }
        }
        return null // unterminated string
    }
}
